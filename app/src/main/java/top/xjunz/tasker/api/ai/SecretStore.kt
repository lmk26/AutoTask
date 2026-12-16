/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.api.ai

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Wraps secrets (currently just the AI API key) with an AES-GCM key that
 * lives inside the Android Keystore, so the plaintext never touches
 * SharedPreferences and cannot be extracted from a backup or a rooted
 * filesystem dump - the key material is non-exportable hardware-backed
 * (or at worst software-backed) Keystore state.
 *
 * Uses only platform APIs, no extra dependency:
 * - key alias secured in `AndroidKeyStore`
 * - AES/GCM/NoPadding, 128-bit tag, random IV stored alongside the ciphertext
 *
 * On any Keystore failure (some ancient/odd devices) [encrypt] returns null
 * and the caller may decide to fall back or refuse to save.
 *
 * @author chenyubo10665 2026/11/01
 */
object SecretStore {

    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "autotask.ai.secret"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128
    private const val SEPARATOR = ":"

    private fun keyStore(): KeyStore =
        KeyStore.getInstance(KEYSTORE).apply { load(null) }

    private fun secretKey(): SecretKey {
        val ks = keyStore()
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    /**
     * Encrypts [plain] and returns `base64(iv):base64(cipher)`, or null when
     * the Keystore is unavailable on this device.
     */
    fun encrypt(plain: String): String? {
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val iv = cipher.iv
            val enc = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            Base64.encodeToString(iv, Base64.NO_WRAP) + SEPARATOR +
                Base64.encodeToString(enc, Base64.NO_WRAP)
        }.getOrNull()
    }

    /** Reverses [encrypt]; returns null when the payload is malformed or the key is gone. */
    fun decrypt(payload: String?): String? {
        if (payload.isNullOrBlank()) return null
        val parts = payload.split(SEPARATOR)
        if (parts.size != 2) return null
        return runCatching {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val enc = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(enc), Charsets.UTF_8)
        }.getOrNull()
    }

    /**
     * True when the value stored at [key] is still legible, i.e. the Keystore
     * key was not lost (app data restored onto another device, key reset...).
     */
    fun canDecrypt(payload: String?): Boolean = decrypt(payload) != null
}
