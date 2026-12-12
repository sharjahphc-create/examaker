package com.example.core.network

import com.example.core.model.ExamServerEndpoint
import com.example.core.model.JsonSerialization
import java.net.URI
import java.net.URLDecoder

private data class QrJsonPayload(
    val v: Int? = 1,
    val host: String? = null,
    val port: Int? = null,
    val joinCode: String? = null,
    val code: String? = null,
    val fingerprint: String? = null,
    val fp: String? = null,
    val pk: String? = null,
)

sealed interface QrParseResult {
    data class Parsed(val endpoint: ExamServerEndpoint) : QrParseResult
    data object UnsupportedVersion : QrParseResult
    data object InvalidFormat : QrParseResult
}

object QrPayloadParser {
    const val SUPPORTED_QR_VERSION = 1
    private val HEX_64_REGEX = Regex("^[0-9a-fA-F]{64}$")

    fun parseResult(raw: String): QrParseResult {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return QrParseResult.InvalidFormat

        return if (trimmed.startsWith("{")) {
            parseJson(trimmed)
        } else {
            parseUri(trimmed)
        }
    }

    fun parse(raw: String): ExamServerEndpoint? =
        (parseResult(raw) as? QrParseResult.Parsed)?.endpoint

    private fun parseJson(raw: String): QrParseResult {
        val parsed = JsonSerialization.fromJson<QrJsonPayload>(raw) ?: return QrParseResult.InvalidFormat
        val version = parsed.v ?: SUPPORTED_QR_VERSION
        if (version != SUPPORTED_QR_VERSION) return QrParseResult.UnsupportedVersion

        val host = parsed.host?.trim().orEmpty()
        val port = parsed.port ?: return QrParseResult.InvalidFormat
        val code = (parsed.joinCode ?: parsed.code)?.trim().orEmpty()
        val fp = normalizeFingerprint(parsed.fingerprint ?: parsed.fp)
        val pk = parsed.pk?.trim()?.takeIf { it.isNotEmpty() }
        val endpoint = validate(host, port, code, fp, joinedViaQr = true, qrVersion = version, pk = pk)
            ?: return QrParseResult.InvalidFormat
        return QrParseResult.Parsed(endpoint)
    }

    private fun parseUri(raw: String): QrParseResult {
        val uri = runCatching { URI(raw) }.getOrNull() ?: return QrParseResult.InvalidFormat
        if (!uri.scheme.equals("exammaker", ignoreCase = true)) return QrParseResult.InvalidFormat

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

        val versionParam = params["v"]
        val version = if (versionParam != null) {
            versionParam.toIntOrNull() ?: return QrParseResult.UnsupportedVersion
        } else {
            SUPPORTED_QR_VERSION
        }
        if (version != SUPPORTED_QR_VERSION) {
            return QrParseResult.UnsupportedVersion
        }

        val host = (params["host"] ?: uri.host).orEmpty().trim()
        val port = (params["port"]?.toIntOrNull() ?: uri.port).takeIf { it > 0 }
            ?: return QrParseResult.InvalidFormat
        val code = (params["code"] ?: params["joinCode"]).orEmpty().trim()
        val rawFp = params["fp"] ?: params["fingerprint"]
        val fp = if (rawFp != null) {
            normalizeFingerprint(rawFp) ?: return QrParseResult.InvalidFormat
        } else {
            null
        }
        val pk = params["pk"]?.trim()?.takeIf { it.isNotEmpty() }

        val endpoint = validate(host, port, code, fp, joinedViaQr = true, qrVersion = version, pk = pk)
            ?: return QrParseResult.InvalidFormat
        return QrParseResult.Parsed(endpoint)
    }

    fun validateManual(host: String, portText: String, joinCode: String): ExamServerEndpoint? {
        val port = portText.trim().toIntOrNull() ?: return null
        return validate(
            host = host.trim(),
            port = port,
            joinCode = joinCode.trim(),
            certFingerprint = null,
            joinedViaQr = false,
            qrVersion = SUPPORTED_QR_VERSION,
            pk = null,
        )
    }

    private fun normalizeFingerprint(raw: String?): String? {
        val trimmed = raw?.trim()?.removePrefix("SHA256:")?.removePrefix("sha256:") ?: return null
        return if (HEX_64_REGEX.matches(trimmed)) trimmed.lowercase() else null
    }

    private fun validate(
        host: String,
        port: Int,
        joinCode: String,
        certFingerprint: String?,
        joinedViaQr: Boolean,
        qrVersion: Int,
        pk: String?,
    ): ExamServerEndpoint? {
        if (host.isEmpty() || joinCode.isEmpty() || port !in 1..65535) return null
        return ExamServerEndpoint(
            host = host,
            port = port,
            joinCode = joinCode,
            certFingerprint = certFingerprint,
            joinedViaQr = joinedViaQr,
            qrVersion = qrVersion,
            receiptPublicKeyBase64Url = pk,
        )
    }
}
