// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import android.content.Context
import com.ybblab.ddremote.vault.KeystoreVault
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Runs the bundled easytier-core for the host with no TUN, private mode, KCP and QUIC proxies and automatic
 * multi-threading. The phone's current Wi-Fi IPv4 is published as a proxy network so controllers on the same
 * EasyTier network can reach the normal LAN listener after LAN direct fails. This is a separate upstream program
 * (LGPL-3.0); the core never creates a system VPN interface.
 */
class EasyTierManager(private val context: Context) {
    data class Config(val enabled: Boolean, val networkName: String, val hasSecret: Boolean, val peers: List<String>)

    data class State(
        val enabled: Boolean = false,
        val networkName: String = "",
        val hasSecret: Boolean = false,
        val peers: List<String> = emptyList(),
        val status: String = "stopped",
        val lastError: String = "",
        val linkedAddress: String = "",
    )

    private val prefs = context.getSharedPreferences("easytier", Context.MODE_PRIVATE)
    private val vault by lazy { KeystoreVault(File(context.noBackupFilesDir, "vault"), "easytier") }
    private val _state = MutableStateFlow(State())
    val state = _state.asStateFlow()
    private val lock = Any()
    private var secret = ""
    private var networkAddress: String? = null
    private var process: Process? = null
    private var workDir: File? = null
    private var generation = 0L

    init {
        val peers = prefs.getString(KEY_PEERS, "")?.split('\n')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        secret = runCatching { vault.openText(prefs.getString(KEY_SECRET, "") ?: "") }.getOrNull().orEmpty()
        _state.value = State(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            networkName = prefs.getString(KEY_NAME, "") ?: "",
            hasSecret = secret.isNotEmpty(),
            peers = peers,
        )
    }

    val enabled: Boolean get() = _state.value.enabled

    /** Saves settings and applies them. A blank [newSecret] keeps the saved secret when one exists. */
    fun update(enabled: Boolean, networkName: String, newSecret: String?, peers: List<String>): String? {
        val name = networkName.trim()
        val nextSecret = newSecret?.takeIf { it.isNotEmpty() } ?: secret
        val normalized = normalizePeers(peers) ?: return "invalid_peers"
        synchronized(lock) {
            if (enabled) {
                if (name.isEmpty() || name.codePointCount(0, name.length) > 64 || name.any { it == '\n' || it == '\r' || it == '\u0000' }) return "invalid_network_name"
                if (nextSecret.isEmpty() || nextSecret.codePointCount(0, nextSecret.length) > 128 || nextSecret.any { it == '\n' || it == '\r' || it == '\u0000' }) return "invalid_network_secret"
                if (normalized.isEmpty()) return "invalid_peers"
            } else {
                if (name.length > 64 || nextSecret.length > 128) return "invalid_config"
            }
            val sealed = if (nextSecret.isEmpty()) "" else runCatching { vault.sealText(nextSecret) }.getOrNull() ?: return "save_failed"
            if (!prefs.edit()
                    .putBoolean(KEY_ENABLED, enabled)
                    .putString(KEY_NAME, name)
                    .putString(KEY_SECRET, sealed)
                    .putString(KEY_PEERS, normalized.joinToString("\n"))
                    .commit()
            ) return "save_failed"
            secret = nextSecret
            _state.value = _state.value.copy(
                enabled = enabled, networkName = name, hasSecret = nextSecret.isNotEmpty(), peers = normalized,
            )
            if (!enabled) stopLocked()
            else restartLocked()
        }
        return null
    }

    /** Called by the app when the active Wi-Fi address changes. */
    fun updateNetwork(address: String?) {
        val v4 = address?.trim()?.takeIf { isIPv4(it) }
        synchronized(lock) {
            if (networkAddress == v4) return
            networkAddress = v4
            if (_state.value.enabled) restartLocked()
        }
    }

    fun start() {
        synchronized(lock) {
            if (!_state.value.enabled) return
            if (process?.isAlive == true) return
            restartLocked()
        }
    }

    fun stop() {
        synchronized(lock) { stopLocked() }
    }

    private fun restartLocked() {
        stopLocked()
        val cfg = _state.value
        if (!cfg.enabled) return
        val bin = File(context.applicationInfo.nativeLibraryDir, "libeasytier.so")
        if (!bin.isFile) {
            publishState(cfg, "unavailable", "easytier_missing", "")
            return
        }
        val addr = networkAddress
        if (addr.isNullOrEmpty()) {
            publishState(cfg, "error", "wifi_unavailable", "")
            return
        }
        val runDir = File(context.noBackupFilesDir, "easytier-run").apply { mkdirs() }
        workDir = runDir
        if (!nodePortAvailable(NODE_PORT)) {
            // The node port is part of the address users configure on the other side; never silently move it.
            publishState(cfg, "error", "port_11010_conflict", "")
            return
        }
        val config = File(runDir, "et-" + java.util.UUID.randomUUID() + ".toml")
        val text = buildString {
            append("instance_name = \"dd-remote\"\nhostname = \"dd-remote\"\ndhcp = true\n")
            append("rpc_portal = \"127.0.0.1:0\"\n")
            append("[network_identity]\nnetwork_name = \"").append(tomlEscape(cfg.networkName)).append("\"\n")
            append("network_secret = \"").append(tomlEscape(secret)).append("\"\n")
            for (peer in cfg.peers) append("[[peer]]\nuri = \"").append(tomlEscape(peer)).append("\"\n")
        }
        val ok = runCatching {
            config.writeText(text, Charsets.UTF_8)
            config.setReadable(false, false)
            config.setReadable(true, true)
            config.setWritable(false, false)
            config.setWritable(true, true)
        }.isSuccess
        if (!ok) {
            config.delete()
            publishState(cfg, "error", "config_write_failed", "")
            return
        }
        val args = listOf(
            bin.absolutePath, "-c", config.absolutePath, "--no-tun", "--private-mode", "true",
            "--enable-kcp-proxy", "--enable-quic-proxy", "--multi-thread", "--disable-ipv6",
            "--rpc-portal", "127.0.0.1:0", "--console-log-level", "off",
            "-n", "$addr/32", "-l", "tcp://0.0.0.0:$NODE_PORT", "-l", "udp://0.0.0.0:$NODE_PORT",
        )
        val started = runCatching {
            ProcessBuilder(args).apply {
                // Keep Android's runtime variables; no secret is placed in the environment or arguments.
                environment()["TMPDIR"] = context.cacheDir.absolutePath
                directory(runDir)
                redirectErrorStream(true)
            }.start()
        }.getOrNull()
        if (started == null) {
            config.delete()
            publishState(cfg, "error", "start_failed", "")
            return
        }
        val gen = ++generation
        process = started
        publishState(cfg, "starting", "", addr)
        Thread({
            runCatching {
                started.inputStream.use { input ->
                    val buffer = ByteArray(4096)
                    while (input.read(buffer) >= 0) { /* drain, never persist raw output or secrets */ }
                }
            }
        }, "easytier-output").apply { isDaemon = true; start() }
        Thread({
            val code = runCatching { started.waitFor() }.getOrDefault(-1)
            synchronized(lock) {
                if (generation != gen || process !== started) return@Thread
                process = null
                config.delete()
                val current = _state.value
                if (current.enabled && networkAddress != null && !Thread.currentThread().isInterrupted) {
                    _state.value = current.copy(status = "error", lastError = "process_exited")
                } else {
                    _state.value = current.copy(status = "stopped", lastError = "", linkedAddress = "")
                }
            }
        }, "easytier-wait").apply { isDaemon = true; start() }
        Thread({
            runCatching { Thread.sleep(900) }
            synchronized(lock) {
                if (generation == gen && process === started && started.isAlive) {
                    _state.value = _state.value.copy(status = "running", lastError = "")
                } else if (generation == gen && process === started) {
                    // The process ended within the startup window; report it once and do not leave it hanging.
                    process = null
                    config.delete()
                    _state.value = _state.value.copy(status = "error", lastError = "process_exited")
                }
            }
        }, "easytier-ready").apply { isDaemon = true; start() }
    }

    /** Checks that both TCP and UDP on the fixed node port can be bound before starting EasyTier. */
    private fun nodePortAvailable(port: Int): Boolean {
        var tcp: ServerSocket? = null
        var udp: DatagramSocket? = null
        return try {
            tcp = ServerSocket()
            tcp.reuseAddress = false
            tcp.bind(InetSocketAddress("0.0.0.0", port))
            udp = DatagramSocket(null)
            udp.reuseAddress = false
            udp.bind(InetSocketAddress("0.0.0.0", port))
            true
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { tcp?.close() }
            runCatching { udp?.close() }
        }
    }

    private fun stopLocked() {
        generation++
        val p = process
        process = null
        if (p != null) {
            runCatching { p.destroy() }
            runCatching { if (!p.waitFor(1200, TimeUnit.MILLISECONDS)) p.destroyForcibly() }
            runCatching { p.waitFor(800, TimeUnit.MILLISECONDS) }
        }
        workDir?.listFiles()?.filter { it.name.startsWith("et-") && it.name.endsWith(".toml") }?.forEach { it.delete() }
        val current = _state.value
        if (current.status != "unavailable") {
            _state.value = current.copy(status = "stopped", lastError = "", linkedAddress = "")
        } else {
            _state.value = current.copy(linkedAddress = "")
        }
    }

    private fun publishState(cfg: State, status: String, error: String, linked: String) {
        _state.value = cfg.copy(status = status, lastError = error, linkedAddress = linked)
    }

    private fun normalizePeers(peers: List<String>): List<String>? {
        val out = LinkedHashSet<String>()
        for (raw in peers) {
            for (piece in raw.split('\n', '\r', ',')) {
                val item = piece.trim()
                if (item.isEmpty()) continue
                val normalized = normalizePeer(item) ?: return null
                out.add(normalized)
            }
        }
        return if (out.size <= 16) out.toList() else null
    }

    private fun normalizePeer(raw: String): String? {
        if (raw.any { it.code < 0x20 || it.code == 0x7f || it == ' ' }) return null
        var scheme = "tcp"
        var hostPort = raw
        val sep = raw.indexOf("://")
        if (sep >= 0) {
            scheme = raw.substring(0, sep).lowercase()
            hostPort = raw.substring(sep + 3)
        }
        if (scheme !in setOf("tcp", "udp", "ws", "wss", "quic", "wg")) return null
        hostPort = hostPort.trimEnd('/')
        if (hostPort.isEmpty() || hostPort.contains('/') || hostPort.contains('%')) return null
        var host = hostPort
        var port = ""
        if (hostPort.startsWith("[")) {
            val end = hostPort.indexOf(']')
            if (end < 0) return null
            host = hostPort.substring(0, end + 1)
            val rest = hostPort.substring(end + 1)
            if (rest.isNotEmpty()) {
                if (!rest.startsWith(":")) return null
                port = rest.substring(1)
            }
        } else if (hostPort.lastIndexOf(':') >= 0) {
            val i = hostPort.lastIndexOf(':')
            host = hostPort.substring(0, i)
            port = hostPort.substring(i + 1)
        }
        if (host.isEmpty() || host == "[]") return null
        if (port.isEmpty()) port = "11010"
        val n = port.toIntOrNull() ?: return null
        if (n !in 1..65535) return null
        return "$scheme://$host:$n"
    }

    private fun isIPv4(value: String): Boolean {
        val parts = value.split('.')
        if (parts.size != 4) return false
        return parts.all { part -> part.isNotEmpty() && part.length <= 3 && part.all { it.isDigit() } && (part.toIntOrNull() ?: 256) in 0..255 }
    }

    private fun tomlEscape(value: String): String = buildString {
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append("\\u").append(ch.code.toString(16).padStart(4, '0')) else append(ch)
            }
        }
    }

    companion object {
        private const val NODE_PORT = 11010
        private const val KEY_ENABLED = "enabled"
        private const val KEY_NAME = "network_name"
        private const val KEY_SECRET = "secret_sealed"
        private const val KEY_PEERS = "peers"
    }
}