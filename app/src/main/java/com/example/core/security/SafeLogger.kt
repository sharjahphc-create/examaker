package com.example.core.security

import android.util.Log

/**
 * Defensive logging wrapper. Never pass PINs, session tokens, keys, or exam answers to logging.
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
        input.replace(Regex("(?i)(pin|token|password|secret)=[^&\\s,;]+"), "$1=[REDACTED]")
}
