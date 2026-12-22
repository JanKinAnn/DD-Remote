// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.vault

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Encrypts and authenticates small records. [open] throws [GeneralSecurityException] for anything it did not seal. */
interface Sealer {
    fun seal(plain: ByteArray): ByteArray
    fun open(sealed: ByteArray): ByteArray

    fun sealText(text: String): String = Base64.getEncoder().encodeToString(seal(text.toByteArray(Charsets.UTF_8)))

    fun openText(sealed: String): String = try {
        String(open(Base64.getDecoder().decode(sealed.trim())), Charsets.UTF_8)
    } catch (error: IllegalArgumentException) {
        throw GeneralSecurityException("not sealed", error)
    }
}

/**
 * AES-256-GCM with a fresh 96-bit nonce per record, bound to [label] as associated data so a record sealed for one
 * store cannot be passed off as another's. Layout: version byte, nonce, ciphertext with its 128-bit tag.
 */
class AeadBox(private val key: SecretKey, label: String) : Sealer {
    private val aad = "ddremote/$label/v$VERSION".toByteArray(Charsets.UTF_8)

    override fun seal(plain: ByteArray): ByteArray {
        // The provider draws the nonce itself: Android Keystore refuses one chosen by the caller.
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, key)
            updateAAD(aad)
        }
        val body = cipher.doFinal(plain)
        val nonce = cipher.iv
        check(nonce != null && nonce.size == NONCE_BYTES) { "unexpected nonce" }
        return byteArrayOf(VERSION.toByte()) + nonce + body
    }

    override fun open(sealed: ByteArray): ByteArray {
        if (sealed.size < 1 + NONCE_BYTES + TAG_BITS / 8 || sealed[0] != VERSION.toByte()) {
            throw GeneralSecurityException("unknown record")
        }
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, sealed, 1, NONCE_BYTES))
            updateAAD(aad)
        }
        return cipher.doFinal(sealed, 1 + NONCE_BYTES, sealed.size - 1 - NONCE_BYTES)
    }

    companion object {
        const val VERSION = 1
        const val NONCE_BYTES = 12
        const val TAG_BITS = 128
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

/**
 * Envelope encryption for what DD-Remote keeps on disk, the standard Android Keystore pattern:
 *
 * - a 256-bit AES key made inside Android Keystore (StrongBox when the phone has one, otherwise the TEE). It never
 *   leaves the secure hardware; the app can only ask it to wrap and unwrap;
 * - per store, a random 256-bit data key that this Keystore key wraps. Only the wrapped form is written, to
 *   `<dir>/<name>.key`; the clear data key lives in this process's memory, so sealing every log line stays fast.
 *
 * A copy of the app's files (a backup, a forensic image, another app with root) is ciphertext without the
 * phone's secure hardware. When the Keystore key is gone (the app was reinstalled, or the files came from another
 * phone) the old data key cannot be unwrapped: a new one replaces it and what the old one sealed reads as damaged.
 */
class KeystoreVault(private val dir: File, private val name: String) : Sealer {
    @Volatile private var cachedBox: AeadBox? = null

    private fun box(): AeadBox = cachedBox ?: synchronized(this) {
        cachedBox ?: AeadBox(dataKey(), name).also { cachedBox = it }
    }

    override fun seal(plain: ByteArray): ByteArray = box().seal(plain)
    override fun open(sealed: ByteArray): ByteArray = box().open(sealed)

    private fun dataKey(): SecretKey = synchronized(LOCK) {
        val file = File(dir, "$name.key")
        val wrapper = AeadBox(masterKey(), "wrap/$name")
        if (file.isFile) {
            // Never overwrite an existing wrapped key on transient Keystore/HAL errors:
            // replacing it would permanently orphan every record sealed with the original key.
            return SecretKeySpec(wrapper.open(file.readBytes()), "AES")
        }
        val raw = ByteArray(32).also(SecureRandom()::nextBytes)
        dir.mkdirs()
        val temporary = File.createTempFile("$name-", ".tmp", dir)
        try {
            temporary.writeBytes(wrapper.seal(raw))
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
        SecretKeySpec(raw, "AES")
    }

    companion object {
        private const val KEYSTORE = "AndroidKeyStore"
        private const val MASTER_ALIAS = "ddremote-vault"
        private val LOCK = Any()

        private fun masterKey(): SecretKey {
            val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
            (store.getKey(MASTER_ALIAS, null) as? SecretKey)?.let { return it }
            // Prefer TEE over StrongBox: OEM StrongBox KeyMint HALs can fail transiently on decrypt or AES-256.
            return generate(strongBox = false)
        }

        private fun generate(strongBox: Boolean): SecretKey =
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).apply {
                init(
                    KeyGenParameterSpec.Builder(MASTER_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setKeySize(256)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setIsStrongBoxBacked(strongBox)
                        .build(),
                )
            }.generateKey()
    }
}
