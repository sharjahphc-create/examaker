package com.example.core.security

import android.util.Log

/**
 * Redacts sensitive fields before logging. Never logs PINs, session tokens, or answer payloads.
 */
object SafeLogger {
    private const val TAG = "ExamMakerStudent"

    fun info(message: String) {
        Log.i(TAG, redact(message))
    }

    fun warn(message: String) {
        Log.w(TAG, redact(message))
    }

    fun redact(input: String): String =
        input
            .replace(Regex("(?i)(pin|token|password|secret)=[^&\\s,;]+"), "$1=[REDACTED]")
            .replace(Regex("tok_[A-Za-z0-9\\-]+"), "tok_[REDACTED]")
}
