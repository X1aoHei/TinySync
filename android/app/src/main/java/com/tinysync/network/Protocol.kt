package com.tinysync.network

import android.net.Uri
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

const val PROTOCOL_VERSION = "tinysync/1"
const val DEFAULT_UDP_PORT = 45888
const val DEFAULT_HTTPS_PORT = 45889
const val AUTO_DOWNLOAD_LIMIT_BYTES = 50L * 1024L * 1024L

@Serializable
data class BeaconPacket(
    val protocol: String,
    val type: String,
    val deviceId: String,
    val deviceName: String,
    val platform: String,
    val httpsPort: Int,
    val certFingerprint: String,
)

@Serializable
data class HandshakeRequest(
    val deviceId: String,
    val deviceName: String,
    val clientNonce: String,
    val qrToken: String? = null,
)

@Serializable
data class HandshakeResponse(
    val accepted: Boolean,
    val serverNonce: String,
    val sasCode: String,
    val sessionToken: String? = null,
)

@Serializable
data class WsEnvelope(
    val id: String,
    val type: String,
    val timestamp: Long,
    val payload: JsonObject,
)

@Serializable
data class ClipboardTextPayload(
    val text: String,
    val source: String = "manual", // "auto" | "manual"
)

@Serializable
data class ClipboardImagePayload(
    val fileId: String,
    val mime: String,
    val size: Long,
    val width: Int = 0,
    val height: Int = 0,
)

@Serializable
data class FileOfferPayload(
    val fileId: String,
    val name: String,
    val size: Long,
    val mime: String,
    val sha256: String? = null,
    val autoDownload: Boolean,
)

@Serializable
data class FileStatusPayload(
    val fileId: String,
    val state: String,
    val transferredBytes: Long,
    val temperatureC: Float? = null,
)

@Serializable
data class ThermalPausePayload(
    val temperatureC: Float,
    val thresholdC: Float,
    val reason: String,
)

enum class TransferState(val wireValue: String) {
    OFFERED("offered"),
    PREVIEW_READY("preview_ready"),
    DOWNLOADING("downloading"),
    UPLOADING("uploading"),
    PAUSED_USER("paused_user"),
    PAUSED_OVERHEAT("paused_overheat"),
    COMPLETED("completed"),
    CANCELLED("cancelled"),
    ERROR("error");

    companion object {
        fun fromWire(value: String): TransferState =
            entries.firstOrNull { it.wireValue == value } ?: ERROR
    }
}

enum class ChatDirection {
    INCOMING,
    OUTGOING,
}

enum class ChatItemKind {
    TEXT,
    IMAGE,
    FILE,
    SYSTEM,
}

/**
 * In-memory session chat stream item (cleared immediately on disconnect).
 */
data class ChatItem(
    val id: String,
    val direction: ChatDirection,
    val kind: ChatItemKind,
    val timestamp: Long,
    val text: String? = null,
    val fileId: String? = null,
    val fileName: String? = null,
    val fileSize: Long? = null,
    val mimeType: String? = null,
    val autoDownload: Boolean = false,
    val transferState: TransferState? = null,
    val transferredBytes: Long = 0L,
    val localFilePath: String? = null,
    val previewLocalPath: String? = null,
    val sourceUri: String? = null,
    val errorMessage: String? = null,
)

data class DiscoveredPc(
    val ip: String,
    val port: Int,
    val deviceId: String,
    val deviceName: String,
    val certFingerprint: String,
)

sealed class ConnectionState {
    data object Disconnected : ConnectionState()
    data class Connecting(val pc: DiscoveredPc, val sasCode: String? = null) : ConnectionState()
    data class Connected(
        val pc: DiscoveredPc,
        val sasCode: String,
        val connectedAtMs: Long,
    ) : ConnectionState()
    data class Error(val message: String) : ConnectionState()
}

/**
 * Parses either a `tinysync://connect?ip=...&port=...&fp=...&token=...` URI
 * or a JSON object QR payload into (DiscoveredPc, qrToken).
 */
fun parseQrConnectPayload(raw: String): Pair<DiscoveredPc, String?>? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null

    if (trimmed.startsWith("tinysync://", ignoreCase = true)) {
        val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return null
        val ip = uri.getQueryParameter("ip")?.trim().orEmpty()
        val port = uri.getQueryParameter("port")?.toIntOrNull() ?: DEFAULT_HTTPS_PORT
        val fp = uri.getQueryParameter("fp")?.trim().orEmpty()
        val token = uri.getQueryParameter("token")?.trim()?.takeIf { it.isNotEmpty() }
        val name = uri.getQueryParameter("name")?.trim()?.takeIf { it.isNotEmpty() } ?: "Windows PC ($ip)"
        if (ip.isEmpty() || fp.isEmpty()) return null
        val pc = DiscoveredPc(
            ip = ip,
            port = port,
            deviceId = "qr-$ip-$port",
            deviceName = name,
            certFingerprint = fp,
        )
        return pc to token
    }

    if (trimmed.startsWith("{")) {
        val obj = runCatching { Json.decodeFromString<JsonObject>(trimmed) }.getOrNull() ?: return null
        val ip = obj["ip"]?.jsonPrimitive?.content?.trim().orEmpty()
        val port = obj["port"]?.jsonPrimitive?.intOrNull ?: DEFAULT_HTTPS_PORT
        val fp = (obj["fp"] ?: obj["certFingerprint"])?.jsonPrimitive?.content?.trim().orEmpty()
        val token = (obj["token"] ?: obj["qrToken"])?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
        val name = obj["deviceName"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() } ?: "Windows PC ($ip)"
        if (ip.isEmpty() || fp.isEmpty()) return null
        val pc = DiscoveredPc(
            ip = ip,
            port = port,
            deviceId = "qr-$ip-$port",
            deviceName = name,
            certFingerprint = fp,
        )
        return pc to token
    }

    return null
}

/**
 * Computes the same 4-digit SAS code as the Windows Rust server.
 */
fun computeSasCode(certFingerprint: String, clientNonce: String, serverNonce: String): String {
    val digest = MessageDigest.getInstance("SHA-256").apply {
        update(certFingerprint.toByteArray(Charsets.UTF_8))
        update(clientNonce.toByteArray(Charsets.UTF_8))
        update(serverNonce.toByteArray(Charsets.UTF_8))
    }.digest()
    val value = (((digest[0].toInt() and 0xFF) shl 8) or (digest[1].toInt() and 0xFF)) % 10000
    return value.toString().padStart(4, '0')
}

/**
 * Builds an OkHttpClient derived from [baseClient] (reusing its dispatcher thread pool and
 * connection pool) that trusts ONLY the ephemeral self-signed TLS certificate whose SHA-256
 * fingerprint matches the discovered or QR-scanned PC fingerprint.
 */
fun buildPinnedOkHttpClient(
    expectedFingerprint: String,
    baseClient: OkHttpClient,
): OkHttpClient {
    val normalizedExpected = expectedFingerprint.trim().uppercase()

    val trustManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val leaf = chain?.firstOrNull()
                ?: throw SecurityException("Empty server certificate chain")
            val sha256 = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
            val actual = "SHA256:" + sha256.joinToString("") { "%02X".format(it) }
            if (actual != normalizedExpected) {
                throw SecurityException("TLS fingerprint mismatch: expected=$normalizedExpected actual=$actual")
            }
        }
    }

    val sslContext = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf(trustManager), SecureRandom())
    }

    return baseClient.newBuilder()
        .sslSocketFactory(sslContext.socketFactory, trustManager)
        .hostnameVerifier { _, _ -> true } // Verified strictly via pinned SHA-256 fingerprint
        .build()
}
