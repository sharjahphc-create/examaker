package com.example.core.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

interface PayloadCrypto {
    val isHardwareKeystoreBacked: Boolean
    fun encrypt(plaintext: String): String
    fun decrypt(ciphertext: String): String?
}

/**
 * Encrypts sensitive exam payloads and local queue rows using an AES-256-GCM key
 * stored in the Android Keystore when available on device.
 *
 * When running in local JVM unit tests (where AndroidKeyStore is absent), falls back
 * to an in-memory ephemeral AES key rather than claiming Keystore backing.
 */
class KeystoreCryptoManager(
    private val keyAlias: String = "exammaker_student_local_aes_key",
) : PayloadCrypto {

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_LENGTH_BITS = 128
        private const val IV_SEPARATOR = ":"
    }

    private var ephemeralTestKey: SecretKey? = null

    override val isHardwareKeystoreBacked: Boolean
        get() = runCatching { KeyStore.getInstance(ANDROID_KEYSTORE) }.isSuccess

    private fun getOrCreateKey(): SecretKey {
        val keystore = runCatching {
            KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        }.getOrNull()

        if (keystore != null) {
            val existing = runCatching { keystore.getKey(keyAlias, null) as? SecretKey }.getOrNull()
            if (existing != null) return existing

            val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                keyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            keyGen.init(spec)
            return keyGen.generateKey()
        }

        // Ephemeral fallback strictly for JVM/Robolectric tests without AndroidKeyStore
        return ephemeralTestKey ?: run {
            val keyGen = KeyGenerator.getInstance("AES")
            keyGen.init(256)
            val generated = SecretKeySpec(keyGen.generateKey().encoded, "AES")
            ephemeralTestKey = generated
            generated
        }
    }

    override fun encrypt(plaintext: String): String {
        val key = getOrCreateKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val cipherBytes = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
        val dataB64 = Base64.encodeToString(cipherBytes, Base64.NO_WRAP)
        return "$ivB64$IV_SEPARATOR$dataB64"
    }

    override fun decrypt(ciphertext: String): String? {
        val parts = ciphertext.split(IV_SEPARATOR, limit = 2)
        if (parts.size != 2) return null
        return runCatching {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val data = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
            String(cipher.doFinal(data), Charsets.UTF_8)
        }.getOrNull()
    }
}
