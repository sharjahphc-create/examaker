package com.example.core.network

import com.example.core.model.ExamServerEndpoint
import com.example.core.model.JsonSerialization
import java.net.URI
import java.net.URLDecoder

private data class QrJsonPayload(
    val host: String? = null,
    val port: Int? = null,
    val joinCode: String? = null,
    val code: String? = null,
    val fingerprint: String? = null,
    val fp: String? = null,
)

object QrPayloadParser {
    fun parse(raw: String): ExamServerEndpoint? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        return if (trimmed.startsWith("{")) {
            parseJson(trimmed)
        } else {
            parseUri(trimmed)
        }
    }

    private fun parseJson(raw: String): ExamServerEndpoint? {
        val parsed = JsonSerialization.fromJson<QrJsonPayload>(raw) ?: return null
        val host = parsed.host?.trim().orEmpty()
        val port = parsed.port ?: return null
        val code = (parsed.joinCode ?: parsed.code)?.trim().orEmpty()
        val fp = (parsed.fingerprint ?: parsed.fp)?.trim()?.takeIf { it.isNotEmpty() }
        return validate(host, port, code, fp, joinedViaQr = true)
    }

    private fun parseUri(raw: String): ExamServerEndpoint? {
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        if (!uri.scheme.equals("exammaker", ignoreCase = true)) return null

        val params = uri.rawQuery.orEmpty()
            .split("&")
            .mapNotNull { pair ->
                val idx = pair.indexOf('=')
                if (idx <= 0) null else {
                    val key = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                    val value = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                    key to value
                }
            }
            .toMap()

        val host = (params["host"] ?: uri.host).orEmpty().trim()
        val port = (params["port"]?.toIntOrNull() ?: uri.port).takeIf { it > 0 } ?: return null
        val code = (params["code"] ?: params["joinCode"]).orEmpty().trim()
        val fp = (params["fp"] ?: params["fingerprint"])?.trim()?.takeIf { it.isNotEmpty() }
        return validate(host, port, code, fp, joinedViaQr = true)
    }

    fun validateManual(host: String, portText: String, joinCode: String): ExamServerEndpoint? {
        val port = portText.trim().toIntOrNull() ?: return null
        return validate(host.trim(), port, joinCode.trim(), certFingerprint = null, joinedViaQr = false)
    }

    private fun validate(
        host: String,
        port: Int,
        joinCode: String,
        certFingerprint: String?,
        joinedViaQr: Boolean,
    ): ExamServerEndpoint? {
        if (host.isEmpty() || joinCode.isEmpty() || port !in 1..65535) return null
        return ExamServerEndpoint(
            host = host,
            port = port,
            joinCode = joinCode,
            certFingerprint = certFingerprint,
            joinedViaQr = joinedViaQr,
        )
    }
}
