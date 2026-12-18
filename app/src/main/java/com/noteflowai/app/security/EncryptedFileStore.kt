package com.noteflowai.app.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import com.noteflowai.app.data.AtomicJsonFile
import java.io.File
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed AES-256-GCM at-rest file encryption for sensitive local JSON/text
 * stores (`notes/`, `chats/`, `search_index/`, `rag_self_improve/`).
 *
 * Envelope format: `"NFSE01:" + Base64(iv[12] || ciphertext || gcmTag[16])`
 * where `"NFSE01:" + iv` is authenticated via GCM AAD.
 *
 * Backwards-compatible: [readText] transparently reads both encrypted `NFSE01:`
 * envelopes and legacy plaintext files so existing user data migrates seamlessly
 * on next save.
 */
object EncryptedFileStore {

    private const val TAG = "EncryptedFileStore"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "noteflow_file_at_rest_v1"
    internal const val ENVELOPE_PREFIX = "NFSE01:"
    private const val IV_LENGTH_BYTES = 12
    private const val GCM_TAG_BITS = 128

    @Volatile
    private var cachedKey: SecretKey? = null

    @Volatile
    internal var testKeyOverride: SecretKey? = null

    private fun getOrCreateKey(): SecretKey? {
        testKeyOverride?.let { return it }
        cachedKey?.let { return it }
        return synchronized(this) {
            cachedKey?.let { return@synchronized it }
            try {
                val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
                val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
                if (existing != null) {
                    cachedKey = existing
                    return@synchronized existing
                }
                val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
                val spec = KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
                keyGen.init(spec)
                val created = keyGen.generateKey()
                cachedKey = created
                created
            } catch (_: Throwable) {
                // AndroidKeyStore unavailable (pure JVM unit tests).
                null
            }
        }
    }

    /**
     * Encrypt [plaintext] with AES-256-GCM and write atomically to [file].
     * On JVM unit tests without AndroidKeyStore (and no [testKeyOverride]), writes plaintext.
     */
    fun writeText(file: File, plaintext: String): Boolean {
        val key = getOrCreateKey() ?: return AtomicJsonFile.write(file, plaintext)
        val encrypted = encryptToEnvelope(plaintext, key)
        return AtomicJsonFile.write(file, encrypted)
    }

    /**
     * Read [file], transparently decrypting `NFSE01:` envelopes or returning legacy plaintext.
     */
    fun readText(file: File): String {
        val raw = file.readText(Charsets.UTF_8)
        if (!raw.startsWith(ENVELOPE_PREFIX)) return raw
        val key = getOrCreateKey()
            ?: throw IllegalStateException("Cannot decrypt ${file.name}: AndroidKeyStore unavailable")
        return decryptEnvelope(raw, key)
    }

    internal fun encryptToEnvelope(plaintext: String, key: SecretKey): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        require(iv.size == IV_LENGTH_BYTES) { "Unexpected GCM IV length: ${iv.size}" }
        cipher.updateAAD(ENVELOPE_PREFIX.toByteArray(Charsets.US_ASCII))
        cipher.updateAAD(iv)
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
        val encoded = Base64.getEncoder().encodeToString(combined)
        return ENVELOPE_PREFIX + encoded
    }

    internal fun decryptEnvelope(envelope: String, key: SecretKey): String {
        require(envelope.startsWith(ENVELOPE_PREFIX)) { "Invalid envelope prefix" }
        val payload = Base64.getDecoder().decode(envelope.substring(ENVELOPE_PREFIX.length).trim())
        require(payload.size > IV_LENGTH_BYTES) { "Truncated encrypted payload" }
        val iv = payload.copyOfRange(0, IV_LENGTH_BYTES)
        val ciphertext = payload.copyOfRange(IV_LENGTH_BYTES, payload.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(ENVELOPE_PREFIX.toByteArray(Charsets.US_ASCII))
        cipher.updateAAD(iv)
        val plainBytes = cipher.doFinal(ciphertext)
        return String(plainBytes, Charsets.UTF_8)
    }
}
