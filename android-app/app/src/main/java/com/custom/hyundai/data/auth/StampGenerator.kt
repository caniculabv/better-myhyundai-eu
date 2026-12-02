package com.custom.hyundai.data.auth

import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Generates EU Hyundai `Stamp` headers (Classic SPA `prd.eu-ccapi.hyundai.com:8080`)
 * and `X-Fingerprint` HMAC-SHA256 headers (OneApp / CCI `cci-api-eu.hyundai.com`).
 */
object StampGenerator {

    const val HYUNDAI_APP_ID = "014d2225-8495-4735-812d-2616334fd15d"
    const val HYUNDAI_CCSP_SERVICE_ID = "6d477c38-3ca4-4cf3-9557-2a1929a94654"

    const val ONEAPP_CLIENT_ID = "4f4953b5-02e1-4dbc-8599-87e983ee1be5"
    const val ONEAPP_PACKAGE_ID = "com.hyundai.oneapp.eu"
    const val ONEAPP_CLIENT_NAME = "HyundaiEU"
    const val ONEAPP_CLIENT_VERSION = "1.4.0"
    const val ONEAPP_OS_CODE = "android"
    const val ONEAPP_OS_VERSION = "14"
    const val ONEAPP_DEVICE_MODEL = "SM-S918B"
    const val ONEAPP_USER_AGENT = "okhttp/4.12.0"

    const val DEFAULT_CFB_BASE64 = "RFtoRq/vDXJmRndoZaZQyfOot7OrIqGVFj96iY2WL3yyH5Z/pUvlUhqmCxD2t+D65SQ="
    private val defaultCfbBytes: ByteArray = Base64.getDecoder().decode(DEFAULT_CFB_BASE64)

    private val fingerprintKeyPieces = listOf("OsZDfDuCyVX", "yfqjCoA2JbX", "2MrLpGwNBC")

    /**
     * Generates the XOR-obfuscated Base64 `Stamp` header required by `prd.eu-ccapi.hyundai.com:8080`.
     * Supports an optional Base64 seed override from [CredentialStore.getStampSeed].
     */
    fun generateSpaStamp(
        epochSeconds: Long = Instant.now().epochSecond,
        stampSeedBase64: String? = null,
    ): String {
        val cfb = if (!stampSeedBase64.isNullOrBlank()) {
            runCatching { Base64.getDecoder().decode(stampSeedBase64.trim()) }
                .getOrElse { defaultCfbBytes }
        } else {
            defaultCfbBytes
        }
        val raw = "$HYUNDAI_APP_ID:$epochSeconds".toByteArray(StandardCharsets.UTF_8)
        val length = minOf(raw.size, cfb.size)
        val xored = ByteArray(length) { index ->
            (raw[index].toInt() xor cfb[index].toInt()).toByte()
        }
        return Base64.getEncoder().encodeToString(xored)
    }

    /**
     * Builds signed OneApp/CCI headers (`X-Timestamp` + `X-Fingerprint`) for `cci-api-eu.hyundai.com`.
     */
    fun buildCciSignedHeaders(
        deviceId: String,
        body: String = "",
        locale: String = "en",
        timestampMs: Long = Instant.now().toEpochMilli(),
    ): Map<String, String> {
        val tzOffset = currentEuTimezoneOffset()
        val requestId = "${UUID.randomUUID().toString().replace("-", "").take(24).uppercase()}_" +
            "${deviceId.replace("-", "")}_AOS"

        val headers = linkedMapOf(
            "client-id" to ONEAPP_PACKAGE_ID,
            "client-name" to ONEAPP_CLIENT_NAME,
            "client-version" to ONEAPP_CLIENT_VERSION,
            "client-os-code" to ONEAPP_OS_CODE,
            "client-os-version" to ONEAPP_OS_VERSION,
            "client-device-id" to deviceId,
            "client-device-model" to ONEAPP_DEVICE_MODEL,
            "client-notification-provider-type" to "FCM",
            "locale" to locale.uppercase(),
            "timezone" to tzOffset,
            "App-Request-Id" to requestId,
            "X-Brand" to "Hyundai",
            "X-Region" to "eu",
            "User-Agent" to ONEAPP_USER_AGENT,
            "Accept" to "*/*",
            "Accept-Language" to locale.lowercase(),
            "X-Timestamp" to timestampMs.toString(),
        )
        headers["X-Fingerprint"] = computeXFingerprint(headers, body)
        return headers
    }

    fun computeXFingerprint(headers: Map<String, String>, body: String = ""): String {
        val lower = headers.entries.associate { (k, v) -> k.lowercase() to v }
        val identity = listOf("client-id", "client-name", "client-version", "client-os-code")
            .joinToString(separator = "") { lower[it].orEmpty() }

        val strippedBody = body.replace(Regex("[ \\t\\n\\x0B\\f\\r]+"), "")
        val message = identity +
            lower["client-os-version"].orEmpty() +
            lower["x-timestamp"].orEmpty() +
            strippedBody

        val key = identity + fingerprintKeyPieces.joinToString(separator = "")
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(message.toByteArray(StandardCharsets.UTF_8))
            .joinToString(separator = "") { "%02x".format(it) }
    }

    private fun currentEuTimezoneOffset(): String {
        val offset = Instant.now().atZone(ZoneId.of("Europe/Berlin")).offset
        val formatted = DateTimeFormatter.ofPattern("xxx").format(offset)
        return if (formatted == "Z") "+00:00" else formatted
    }
}
