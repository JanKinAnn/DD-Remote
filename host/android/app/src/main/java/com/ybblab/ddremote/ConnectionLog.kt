// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.ybblab.ddremote.vault.Sealer
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.io.Writer
import java.security.MessageDigest
import java.time.ZoneId
import java.util.Base64
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

/**
 * What happened to this phone remotely, for its owner to look back on: each time a controller connected, for how
 * long and by which route, which apps it opened, and every pairing, refusal and removal.
 *
 * The record is one JSON object per line in the app's private files, each line encrypted by [cipher] (AES-GCM under
 * a data key that only the phone's Keystore can unwrap), so a copy of the file says nothing off this phone. The app
 * only ever appends to it and has no way to delete or change an entry. Each entry carries the hash of the one
 * before it, so an entry changed or taken out from the middle shows as a broken chain ([intact]); a line that
 * does not decrypt breaks it too. The file grows by appending records and has no age or size cutoff.
 */
class ConnectionLog(
    private val file: File,
    private val seal: ((ByteArray) -> ByteArray)? = null,
    private val cipher: Sealer? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** The kinds of entry, as written in the file. */
    object Type {
        const val SESSION_START = "session_start"
        const val SESSION_END = "session_end"
        const val ROUTE = "route"
        const val APP = "app"
        const val PAIRED = "paired"
        const val PAIR_REFUSED = "pair_refused"
        const val REMOVED = "removed"
        const val REMOVED_ALL = "removed_all"
        const val UNLOCKED = "unlocked"
        const val UNLOCK_FAILED = "unlock_failed"
        /** The access password was set ("set") or changed ("changed"), in field "action". */
        const val PASSWORD = "password"
        const val SERVICE_START = "service_start"
        const val SERVICE_STOP = "service_stop"
        const val AUTH_FAILED = "auth_failed"
        const val LEAK_DETECTED = "leak_detected"
        /**
         * An app on the virtual screen started ("active" true) or stopped using the camera, microphone or location
         * ("kind"), with its "package" and "label", the "sessions" connected at that moment and, at the end,
         * "durationMs".
         */
        const val SENSITIVE_USE = "sensitive_use"
        /**
         * An app on the virtual screen used a permission ("kind": contacts, sms, clipboard…) "count" times between
         * "firstMs" and "lastMs", with its "package" and "label" and the "sessions" connected when it was reported.
         */
        const val APP_ACCESS = "app_access"
    }

    data class Entry(val seq: Long, val timeMs: Long, val type: String, val data: JSONObject)

    private var lastSeq = 0L
    private var lastHash = ""
    private var loaded = false
    private val warmUpMonitor = Any()
    private var digestBuilder = LogDigest.Builder()
    private var appendedDuringWarmUp: MutableList<Entry>? = null
    private val _version = MutableStateFlow(0L)
    private val _intactState = MutableStateFlow<Boolean?>(null)

    /** Goes up with every new entry, so a page showing the record knows to read it again. */
    val version: StateFlow<Long> = _version.asStateFlow()

    /** Cached integrity verdict from the single-pass warm-up; null until checked. */
    val intactState: StateFlow<Boolean?> = _intactState.asStateFlow()

    init {
        runCatching {
            readTailLines(1).lastOrNull()?.let { line ->
                decode(line)?.let {
                    lastSeq = it.optLong("seq")
                    lastHash = it.optString("hash")
                }
            }
        }
        _version.value = lastSeq
    }

    /** Indexes and verifies the existing journal while allowing new entries to be appended. */
    fun warmUp() = synchronized(warmUpMonitor) {
        val end = synchronized(this) snapshot@{
            if (loaded) return@snapshot null
            appendedDuringWarmUp = ArrayList()
            file.length()
        } ?: return@synchronized
        val builder = LogDigest.Builder()
        val ok = try {
            readAndVerify(end) { builder.add(it) }
        } catch (error: Exception) {
            synchronized(this) { appendedDuringWarmUp = null }
            throw error
        }
        synchronized(this) {
            appendedDuringWarmUp.orEmpty().forEach(builder::add)
            appendedDuringWarmUp = null
            digestBuilder = builder
            loaded = true
            _intactState.value = ok
        }
    }

    /** One window of the list, newest first; [next] continues with older records, null at the end. */
    data class Page(val groups: List<LogDigest.Group>, val next: LogDigest.Position?)

    /** Shows a recent preview while the background pass indexes and verifies the complete journal. */
    fun recentPreview(limit: Int): Page? {
        val end = synchronized(this) { if (loaded) return null else file.length() }
        val builder = LogDigest.Builder()
        readTailLines(RECENT_RECORDS, end).mapNotNull(::decodeEntry).forEach(builder::add)
        val groups = LogDigest.group(builder.slice(null, RECENT_RECORDS), ZoneId.systemDefault())
        return Page(groups.take(limit), next = null)
    }

    /**
     * Up to [limit] groups older than [before], of the kind [filter] picks, matching every word of [query] and,
     * when [from] and [until] are given, from that span of time (until exclusive). A group is never cut between
     * two pages.
     */
    suspend fun page(
        before: LogDigest.Position?,
        limit: Int,
        filter: Int,
        query: String,
        from: Long? = null,
        until: Long? = null,
    ): Page {
        require(limit > 0)
        warmUp()
        val terms = query.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
        val zone = ZoneId.systemDefault()
        val groups = ArrayList<LogDigest.Group>(limit)
        var open: ArrayList<LogDigest.Row>? = null
        var cursor = listOfNotNull(before, until?.let { LogDigest.Position(it, Long.MIN_VALUE) }).minOrNull()
        while (true) {
            currentCoroutineContext().ensureActive()
            val batch = synchronized(this) { digestBuilder.slice(cursor, QUERY_BATCH, includeEvents = terms.isNotEmpty()) }
            for (row in batch) {
                val item = row.item
                if (from != null && item.timeMs < from) {
                    open?.let { groups.add(LogDigest.Group(it)) }
                    return Page(groups, null)
                }
                if (!LogDigest.passes(item, filter)) continue
                if (terms.isNotEmpty() && !LogDigest.matches(item, terms, LogDigest.day(item.timeMs, zone).toString())) continue
                val preview = if (item is LogDigest.Item.Use && item.events.isNotEmpty()) row.copy(item = item.copy(events = emptyList())) else row
                val current = open
                if (current != null && LogDigest.joins(current.last().item, item, zone)) {
                    current.add(preview)
                    continue
                }
                if (current != null) groups.add(LogDigest.Group(current))
                if (groups.size == limit) return Page(groups, groups.last().rows.last().position)
                open = arrayListOf(preview)
            }
            if (batch.size < QUERY_BATCH) {
                open?.let { groups.add(LogDigest.Group(it)) }
                return Page(groups, null)
            }
            cursor = batch.last().position
        }
    }

    /** The days that have records of the kind [filter] picks, newest first, for jumping to a day or month. */
    fun days(filter: Int): List<java.time.LocalDate> {
        warmUp()
        return synchronized(this) { digestBuilder.days(filter, ZoneId.systemDefault()) }
    }

    fun useBySession(session: String): LogDigest.Item.Use? {
        warmUp()
        return synchronized(this) { digestBuilder.use(session) }
    }

    fun useCountSince(timeMs: Long): Int {
        warmUp()
        return synchronized(this) { digestBuilder.useCountSince(timeMs) }
    }

    fun deviceHistory(deviceId: String): LogDigest.DeviceHistory {
        warmUp()
        return synchronized(this) { digestBuilder.deviceHistory(deviceId) }
    }

    @Synchronized
    fun append(type: String, fields: JSONObject = JSONObject()): Entry {
        val seq = lastSeq + 1
        val time = clock()
        val body = JSONObject().put("v", FORMAT).put("seq", seq).put("time", time).put("type", type)
        fields.keys().forEach { key -> body.put(key, fields.get(key)) }
        body.put("prev", lastHash)
        val hash = hashEntry(body.toString())
        val line = encode(body.put("hash", hash).toString())
        file.parentFile?.mkdirs()
        RandomAccessFile(file, "rw").use { output ->
            val start = output.length()
            output.seek(start)
            try {
                output.write((line + "\n").toByteArray(Charsets.UTF_8))
            } catch (error: IOException) {
                runCatching { output.setLength(start) }.exceptionOrNull()?.let(error::addSuppressed)
                throw error
            }
        }
        lastSeq = seq
        lastHash = hash
        val entry = Entry(seq, time, type, body)
        if (loaded) digestBuilder.add(entry) else appendedDuringWarmUp?.add(entry)
        _version.value = seq
        return entry
    }

    /** Every entry, oldest first. */
    fun entries(): List<Entry> = buildList {
        readLines(synchronized(this@ConnectionLog) { file.length() }) { line ->
            decodeEntry(line)?.let(::add)
        }
    }

    /** Verifies the records from the earliest retained entry, including pre-upgrade journals. */
    fun intact(): Boolean = readAndVerify(synchronized(this) { file.length() }) {}

    fun writeExport(out: Writer) {
        readLines(synchronized(this) { file.length() }) { line ->
            decode(line)?.let { out.append(it.toString()).append('\n') }
        }
    }

    private fun readAndVerify(end: Long, onEntry: (Entry) -> Unit): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        var previousHash: String? = null
        var previousSeq: Long? = null
        var okay = true
        readLines(end) { line ->
            val entry = decodeEntry(line)
            if (entry == null) {
                okay = false
                return@readLines
            }
            if (okay) {
                val hash = entry.data.remove("hash") as? String
                okay = hash != null &&
                    (previousHash == null || entry.data.optString("prev") == previousHash) &&
                    (previousSeq == null || entry.seq == previousSeq!! + 1) &&
                    MessageDigest.isEqual(hashEntry(entry.data.toString(), digest).toByteArray(Charsets.US_ASCII),
                        hash.toByteArray(Charsets.US_ASCII))
                entry.data.put("hash", hash)
                previousHash = hash
                previousSeq = entry.seq
            }
            onEntry(entry)
        }
        return okay
    }

    private fun decodeEntry(line: String): Entry? {
        val obj = decode(line) ?: return null
        return runCatching { Entry(obj.getLong("seq"), obj.getLong("time"), obj.getString("type"), obj) }.getOrNull()
    }

    /** Reads a stable prefix without holding the append lock. Records always use a single LF delimiter. */
    private fun readLines(end: Long, consume: (String) -> Unit) {
        if (end == 0L) return
        val input = object : FilterInputStream(file.inputStream()) {
            private var remaining = end
            override fun read(): Int {
                if (remaining == 0L) return -1
                return super.read().also { if (it >= 0) remaining-- }
            }
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (remaining == 0L) return -1
                return super.read(bytes, offset, minOf(length.toLong(), remaining).toInt()).also { if (it > 0) remaining -= it }
            }
        }
        input.bufferedReader().useLines { lines ->
            lines.filter { it.isNotBlank() }.forEach(consume)
        }
    }

    private fun encode(json: String): String {
        val box = cipher ?: return json
        val raw = json.toByteArray(Charsets.UTF_8)
        val compressed = ByteArrayOutputStream().apply { DeflaterOutputStream(this).use { it.write(raw) } }.toByteArray()
        return if (compressed.size + 1 < raw.size) {
            COMPRESSED_PREFIX + Base64.getEncoder().encodeToString(box.seal(compressed))
        } else box.sealText(json)
    }

    private fun decode(line: String): JSONObject? = runCatching {
        val json = when {
            cipher == null -> line
            line.startsWith(COMPRESSED_PREFIX) -> {
                val bytes = cipher.open(Base64.getDecoder().decode(line.drop(1)))
                InflaterInputStream(bytes.inputStream()).bufferedReader().use { it.readText() }
            }
            else -> cipher.openText(line)
        }
        JSONObject(json)
    }.getOrNull()

    /** Reads complete trailing records without walking the full journal or including a concurrent append. */
    private fun readTailLines(limit: Int, end: Long = file.length()): List<String> {
        if (end == 0L) return emptyList()
        return RandomAccessFile(file, "r").use { input ->
            var size = minOf(end, 8_192).toInt()
            while (true) {
                val offset = end - size
                val tail = ByteArray(size)
                input.seek(offset)
                input.readFully(tail)
                val lines = tail.toString(Charsets.UTF_8).splitToSequence('\n')
                    .drop(if (offset == 0L) 0 else 1).filter { it.isNotBlank() }.toList()
                if (lines.size >= limit || offset == 0L) return lines.takeLast(limit)
                size = minOf(end, size * 2L).toInt()
            }
            @Suppress("UNREACHABLE_CODE")
            emptyList()
        }
    }

    private fun hashEntry(text: String, digest: MessageDigest = MessageDigest.getInstance("SHA-256")): String {
        val raw = text.toByteArray(Charsets.UTF_8)
        val bytes = seal?.invoke(raw) ?: run {
            digest.reset()
            digest.digest(raw)
        }
        return toHex(bytes)
    }

    companion object {
        const val FORMAT = 1
        private const val QUERY_BATCH = 128
        private const val RECENT_RECORDS = 256
        private const val COMPRESSED_PREFIX = "~"
        private val HEX = "0123456789abcdef".toCharArray()

        fun device(device: PairingRegistry.TrustedDevice): JSONObject = JSONObject()
            .put("id", device.id).put("name", device.name).put("platform", device.platform)
            .put("model", device.model).put("os", device.os).put("client", device.client)

        private fun toHex(bytes: ByteArray): String {
            val chars = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                chars[i * 2] = HEX[v ushr 4]
                chars[i * 2 + 1] = HEX[v and 0x0F]
            }
            return String(chars)
        }
    }
}
