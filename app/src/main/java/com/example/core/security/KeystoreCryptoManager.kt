package com.example.core.security

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec

class CryptoUnavailableException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

interface PayloadCrypto {
    fun isKeystoreReady(): Boolean
    fun isKeyInsideSecureHardware(): Boolean
    fun encrypt(plaintext: String): String
    fun decrypt(ciphertext: String): String?
}

/**
 * Encrypts sensitive exam payloads and local queue rows using an AES-256-GCM key
 * held in the Android Keystore.
 *
 * Fails closed: if AndroidKeyStore is unavailable or key generation/encryption fails,
 * throws [CryptoUnavailableException] rather than falling back to an unbacked key.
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

    override fun isKeystoreReady(): Boolean = runCatching { getOrCreateKey() }.isSuccess

    override fun isKeyInsideSecureHardware(): Boolean = runCatching {
        val key = getOrCreateKey()
        val factory = SecretKeyFactory.getInstance(key.algorithm, ANDROID_KEYSTORE)
        val info = factory.getKeySpec(key, KeyInfo::class.java) as KeyInfo
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            info.securityLevel == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT ||
                info.securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX
        } else {
            @Suppress("DEPRECATION")
            info.isInsideSecureHardware
        }
    }.getOrDefault(false)

    private fun getOrCreateKey(): SecretKey {
        try {
            val keystore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = keystore.getKey(keyAlias, null) as? SecretKey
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
        } catch (t: Throwable) {
            throw CryptoUnavailableException(
                "Android Keystore is unavailable on this device; exam data cannot be stored safely.",
                t,
            )
        }
    }

    override fun encrypt(plaintext: String): String {
        try {
            val key = getOrCreateKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val cipherBytes = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
            val dataB64 = Base64.encodeToString(cipherBytes, Base64.NO_WRAP)
            return "$ivB64$IV_SEPARATOR$dataB64"
        } catch (e: CryptoUnavailableException) {
            throw e
        } catch (t: Throwable) {
            throw CryptoUnavailableException("Failed to encrypt exam data with Android Keystore.", t)
        }
    }

    override fun decrypt(ciphertext: String): String? {
        val parts = ciphertext.split(IV_SEPARATOR, limit = 2)
        if (parts.size != 2) return null
        val key = getOrCreateKey()
        return runCatching {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val data = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
            String(cipher.doFinal(data), Charsets.UTF_8)
        }.getOrNull()
    }
}
