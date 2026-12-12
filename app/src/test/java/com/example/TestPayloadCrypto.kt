package com.example

import com.example.core.security.CryptoUnavailableException
import com.example.core.security.PayloadCrypto

class TestPayloadCrypto(
    private val keystoreAvailable: Boolean = true,
    private val hardwareBacked: Boolean = false,
) : PayloadCrypto {

    override fun isKeystoreReady(): Boolean = keystoreAvailable

    override fun isKeyInsideSecureHardware(): Boolean = keystoreAvailable && hardwareBacked

    override fun encrypt(plaintext: String): String {
        if (!keystoreAvailable) {
            throw CryptoUnavailableException("Simulated AndroidKeyStore unavailable in unit test")
        }
        return "ENC:$plaintext"
    }

    override fun decrypt(ciphertext: String): String? {
        if (!keystoreAvailable) {
            throw CryptoUnavailableException("Simulated AndroidKeyStore unavailable in unit test")
        }
        return if (ciphertext.startsWith("ENC:")) ciphertext.removePrefix("ENC:") else null
    }
}
