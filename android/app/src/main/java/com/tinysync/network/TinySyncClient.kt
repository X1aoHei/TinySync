package com.tinysync.network

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.tinysync.thermal.ThermalState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import okhttp3.Call
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.BufferedSink
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Manages the 1-to-1 TinySync session:
 * - Pinned-TLS Handshake (`POST /api/v1/session/request`) with 4-digit SAS verification
 * - Control-plane WSS (`WSS /api/v1/ws?token=...`)
 * - Resumable 64KB chunked HTTPS file downloads (`Range`) and uploads (`HEAD` + `PUT Content-Range`)
 * - Overheat hard-trip cancellation & manual resume
 * - Memory-only chat stream (cleared immediately on disconnect)
 */
class TinySyncClient(
    private val context: Context,
    private val scope: CoroutineScope,
    private val isOverheatTripped: () -> Boolean,
) {
    companion object {
        private const val CHUNK_SIZE_BYTES = 64 * 1024 // 64 KB streaming buffer
        private const val LOCAL_PROGRESS_INTERVAL_MS = 300L
        private const val WSS_PROGRESS_INTERVAL_MS = 1_000L
        private const val PREVIEW_CACHE_MAX_BYTES = 80L * 1024L * 1024L
        private const val MAX_CHAT_ITEMS = 200
        private const val ORPHAN_PART_TTL_MS = 24L * 60L * 60L * 1000L
        private const val PREFS_NAME = "tinysync_client_prefs"
        private const val KEY_DEVICE_ID = "device_id"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }

    private data class UploadRecord(
        val fileId: String,
        val uri: Uri,
        val name: String,
        val size: Long,
        val mime: String,
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val deviceId: String by lazy {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.getString(KEY_DEVICE_ID, null) ?: UUID.randomUUID().toString().also { generated ->
            prefs.edit().putString(KEY_DEVICE_ID, generated).apply()
        }
    }

    private val deviceName: String = listOf(Build.MANUFACTURER, Build.MODEL)
        .filter { it.isNotBlank() }
        .joinToString(" ")
        .ifBlank { "Android Device" }

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _chatItems = MutableStateFlow<List<ChatItem>>(emptyList())
    val chatItems: StateFlow<List<ChatItem>> = _chatItems.asStateFlow()

    private val _transferProgress = MutableStateFlow<Map<String, Long>>(emptyMap())
    val transferProgress: StateFlow<Map<String, Long>> = _transferProgress.asStateFlow()

    private val baseHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS) // Covers 45s desktop handshake approval window
        .writeTimeout(60, TimeUnit.SECONDS)
        .pingInterval(30, TimeUnit.SECONDS) // Low-frequency heartbeat to save Wi-Fi power/heat
        .build()

    @Volatile
    private var httpClient: OkHttpClient? = null

    @Volatile
    private var activePc: DiscoveredPc? = null

    @Volatile
    private var sessionToken: String? = null

    @Volatile
    private var currentSasCode: String? = null

    private val sessionEpoch = AtomicLong(0L)
    private val handshakeCall = AtomicReference<Call?>(null)
    private val activeSocketRef = AtomicReference<WebSocket?>(null)

    @Volatile
    private var connectJob: Job? = null

    private val activeCalls = ConcurrentHashMap<String, Call>()
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val previewCalls = ConcurrentHashMap<String, Call>()
    private val previewJobs = ConcurrentHashMap<String, Job>()
    private val pendingDownloadOffers = ConcurrentHashMap<String, FileOfferPayload>()
    private val pendingUploadRecords = ConcurrentHashMap<String, UploadRecord>()

    init {
        scope.launch(Dispatchers.IO) {
            clearPreviewCacheDir()
            pruneOrphanPartFiles()
        }
    }

    fun isConnected(): Boolean = _connectionState.value is ConnectionState.Connected

    /**
     * Connects to a discovered or QR-scanned Windows PC.
     * Performs pinned-TLS handshake, verifies 4-digit SAS code, and opens WSS control channel.
     */
    fun connect(pc: DiscoveredPc, qrToken: String? = null) {
        disconnect(sendClose = false)
        val myEpoch = sessionEpoch.incrementAndGet()
        _connectionState.value = ConnectionState.Connecting(pc)

        connectJob = scope.launch(Dispatchers.IO) {
            var client: OkHttpClient? = null
            try {
                client = buildPinnedOkHttpClient(pc.certFingerprint, baseHttpClient)
                val clientNonce = UUID.randomUUID().toString()
                val reqPayload = HandshakeRequest(
                    deviceId = deviceId,
                    deviceName = deviceName,
                    clientNonce = clientNonce,
                    qrToken = qrToken,
                )

                val request = Request.Builder()
                    .url("https://${pc.ip}:${pc.port}/api/v1/session/request")
                    .post(json.encodeToString(reqPayload).toRequestBody(JSON_MEDIA_TYPE))
                    .build()

                val call = client.newCall(request)
                handshakeCall.set(call)
                val handshakeResp = try {
                    call.execute().use { resp ->
                        val bodyStr = resp.body?.string().orEmpty()
                        if (resp.code == 409) {
                            client.connectionPool.evictAll()
                            if (sessionEpoch.get() == myEpoch) {
                                _connectionState.value = ConnectionState.Error("电脑端已有其他活跃会话（仅支持 1 对 1 连接）")
                            }
                            return@launch
                        }
                        if (!resp.isSuccessful) {
                            client.connectionPool.evictAll()
                            val msg = if (resp.code == 403) "电脑端拒绝或超时未确认连接请求" else "握手失败（HTTP ${resp.code}）"
                            if (sessionEpoch.get() == myEpoch) {
                                _connectionState.value = ConnectionState.Error(msg)
                            }
                            return@launch
                        }
                        json.decodeFromString<HandshakeResponse>(bodyStr)
                    }
                } finally {
                    handshakeCall.compareAndSet(call, null)
                }

                if (sessionEpoch.get() != myEpoch) {
                    client.connectionPool.evictAll()
                    return@launch
                }

                if (!handshakeResp.accepted || handshakeResp.sessionToken.isNullOrBlank()) {
                    client.connectionPool.evictAll()
                    _connectionState.value = ConnectionState.Error("电脑端未批准本次会话")
                    return@launch
                }

                val expectedSas = computeSasCode(
                    certFingerprint = pc.certFingerprint,
                    clientNonce = clientNonce,
                    serverNonce = handshakeResp.serverNonce,
                )
                if (expectedSas != handshakeResp.sasCode) {
                    client.connectionPool.evictAll()
                    _connectionState.value = ConnectionState.Error("安全短码（SAS）校验不匹配，已终止连接")
                    return@launch
                }

                if (sessionEpoch.get() != myEpoch) {
                    client.connectionPool.evictAll()
                    return@launch
                }

                httpClient = client
                activePc = pc
                sessionToken = handshakeResp.sessionToken
                currentSasCode = handshakeResp.sasCode

                if (sessionEpoch.get() != myEpoch) {
                    if (httpClient === client) {
                        httpClient = null
                        activePc = null
                        sessionToken = null
                        currentSasCode = null
                    }
                    client.connectionPool.evictAll()
                    return@launch
                }

                _connectionState.value = ConnectionState.Connecting(pc, handshakeResp.sasCode)

                openWebSocket(client, pc, handshakeResp.sessionToken, handshakeResp.sasCode, myEpoch)
            } catch (e: CancellationException) {
                client?.connectionPool?.evictAll()
                throw e
            } catch (e: SecurityException) {
                client?.connectionPool?.evictAll()
                if (sessionEpoch.get() == myEpoch) {
                    _connectionState.value = ConnectionState.Error("TLS 证书指纹校验失败：${e.message}")
                }
            } catch (e: Exception) {
                client?.connectionPool?.evictAll()
                if (sessionEpoch.get() == myEpoch) {
                    _connectionState.value = ConnectionState.Error("连接失败：${e.message ?: e.javaClass.simpleName}")
                }
            }
        }
    }

    private fun openWebSocket(
        client: OkHttpClient,
        pc: DiscoveredPc,
        token: String,
        sasCode: String,
        myEpoch: Long,
    ) {
        if (sessionEpoch.get() != myEpoch) {
            client.connectionPool.evictAll()
            return
        }
        val wsUrl = "wss://${pc.ip}:${pc.port}/api/v1/ws?token=${Uri.encode(token)}"
        val wsRequest = Request.Builder().url(wsUrl).build()

        val ws = client.newWebSocket(wsRequest, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (sessionEpoch.get() != myEpoch) {
                    webSocket.close(1000, "Stale session")
                    return
                }
                _connectionState.value = ConnectionState.Connected(
                    pc = pc,
                    sasCode = sasCode,
                    connectedAtMs = System.currentTimeMillis(),
                )
                appendSystemMessage("已连接到 ${pc.deviceName} · 安全短码 $sasCode")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (sessionEpoch.get() != myEpoch) return
                scope.launch(Dispatchers.IO) {
                    if (!isActive || sessionEpoch.get() != myEpoch) return@launch
                    handleIncomingWsMessage(text, myEpoch)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (sessionEpoch.get() != myEpoch) return
                if (sessionEpoch.compareAndSet(myEpoch, myEpoch + 1)) {
                    activeSocketRef.compareAndSet(webSocket, null)
                    cleanupSessionState(nextState = ConnectionState.Disconnected)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (sessionEpoch.get() != myEpoch) return
                if (sessionEpoch.compareAndSet(myEpoch, myEpoch + 1)) {
                    activeSocketRef.compareAndSet(webSocket, null)
                    val wasConnecting = _connectionState.value is ConnectionState.Connecting
                    val next = if (wasConnecting) {
                        ConnectionState.Error("WSS 连接失败：${t.message ?: t.javaClass.simpleName}")
                    } else {
                        ConnectionState.Disconnected
                    }
                    cleanupSessionState(nextState = next)
                }
            }
        })

        activeSocketRef.set(ws)
        if (sessionEpoch.get() != myEpoch) {
            activeSocketRef.compareAndSet(ws, null)
            ws.close(1000, "Stale session")
            client.connectionPool.evictAll()
        }
    }

    /**
     * Disconnects the active session and clears the in-memory chat stream.
     */
    fun disconnect(sendClose: Boolean = true) {
        sessionEpoch.incrementAndGet()
        handshakeCall.getAndSet(null)?.cancel()
        connectJob?.cancel()
        connectJob = null

        if (sendClose) {
            sendEnvelope("session.close", JsonObject(emptyMap()))
        }

        val oldWs = activeSocketRef.getAndSet(null)
        oldWs?.close(1000, "User disconnected")
        cleanupSessionState(nextState = ConnectionState.Disconnected)
    }

    /**
     * Tears down the active session and shuts down the shared [baseHttpClient] executor
     * and connection pool on [Dispatchers.IO]. Called from [com.tinysync.service.TinySyncService.onDestroy].
     */
    fun shutdown() {
        disconnect(sendClose = false)
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { baseHttpClient.dispatcher.executorService.shutdown() }
            runCatching { baseHttpClient.connectionPool.evictAll() }
        }
    }

    private fun cleanupSessionState(nextState: ConnectionState) {
        cancelAllTransferCallsAndJobs()
        pendingDownloadOffers.clear()
        pendingUploadRecords.clear()
        _transferProgress.value = emptyMap()
        _chatItems.value = emptyList() // Memory-only stream: always cleared on disconnect
        activePc = null
        sessionToken = null
        currentSasCode = null
        val clientToCleanup = httpClient
        httpClient = null
        _connectionState.value = nextState

        scope.launch(Dispatchers.IO) {
            clearPreviewCacheDir()
            runCatching { clientToCleanup?.dispatcher?.cancelAll() }
            runCatching { clientToCleanup?.connectionPool?.evictAll() }
        }
    }

    private fun cancelAllTransferCallsAndJobs() {
        activeCalls.values.forEach { runCatching { it.cancel() } }
        activeCalls.clear()
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        previewCalls.values.forEach { runCatching { it.cancel() } }
        previewCalls.clear()
        previewJobs.values.forEach { it.cancel() }
        previewJobs.clear()
    }

    /**
     * Sends clipboard or typed text to PC over WSS and appends to in-memory chat stream.
     */
    fun sendClipboardText(text: String, source: String = "manual"): Boolean {
        if (text.isEmpty() || !isConnected()) return false
        val payload = ClipboardTextPayload(text = text, source = source)
        val envId = sendEnvelope("clipboard.text", json.encodeToJsonElement(payload).jsonObject) ?: return false
        appendChatItem(
            ChatItem(
                id = envId,
                direction = ChatDirection.OUTGOING,
                kind = ChatItemKind.TEXT,
                timestamp = System.currentTimeMillis(),
                text = text,
            )
        )
        return true
    }

    private suspend fun handleIncomingWsMessage(raw: String, myEpoch: Long) {
        if (sessionEpoch.get() != myEpoch) return
        val env = runCatching { json.decodeFromString<WsEnvelope>(raw) }.getOrNull() ?: return

        when (env.type) {
            "clipboard.text" -> {
                val payload = runCatching {
                    json.decodeFromJsonElement<ClipboardTextPayload>(env.payload)
                }.getOrNull() ?: return

                withContext(Dispatchers.Main) {
                    if (sessionEpoch.get() != myEpoch) return@withContext
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("TinySync", payload.text))
                }

                if (sessionEpoch.get() != myEpoch) return
                appendChatItem(
                    ChatItem(
                        id = env.id,
                        direction = ChatDirection.INCOMING,
                        kind = ChatItemKind.TEXT,
                        timestamp = env.timestamp,
                        text = payload.text,
                    )
                )
            }

            "clipboard.image" -> {
                val img = runCatching {
                    json.decodeFromJsonElement<ClipboardImagePayload>(env.payload)
                }.getOrNull() ?: return

                if (sessionEpoch.get() != myEpoch) return
                val ext = mimeToExtension(img.mime)
                val autoDownload = img.size <= AUTO_DOWNLOAD_LIMIT_BYTES
                val offer = FileOfferPayload(
                    fileId = img.fileId,
                    name = "clipboard_${img.fileId.take(8)}.$ext",
                    size = img.size,
                    mime = img.mime,
                    autoDownload = autoDownload,
                )
                handleIncomingFileOffer(env.id, env.timestamp, offer, forceImageKind = true)
            }

            "file.offer" -> {
                val offer = runCatching {
                    json.decodeFromJsonElement<FileOfferPayload>(env.payload)
                }.getOrNull() ?: return
                if (sessionEpoch.get() != myEpoch) return
                handleIncomingFileOffer(env.id, env.timestamp, offer, forceImageKind = false)
            }

            "file.status" -> {
                val status = runCatching {
                    json.decodeFromJsonElement<FileStatusPayload>(env.payload)
                }.getOrNull() ?: return
                if (sessionEpoch.get() != myEpoch) return
                val mappedState = TransferState.fromWire(status.state)
                val existingItem = _chatItems.value.firstOrNull { it.fileId == status.fileId }
                val mergedBytes = maxOf(
                    currentTransferredBytes(status.fileId),
                    status.transferredBytes,
                )
                if ((mappedState == TransferState.DOWNLOADING || mappedState == TransferState.UPLOADING) &&
                    existingItem?.transferState == mappedState
                ) {
                    updateTransferProgress(status.fileId, mergedBytes)
                } else {
                    if (mappedState == TransferState.DOWNLOADING || mappedState == TransferState.UPLOADING) {
                        updateTransferProgress(status.fileId, mergedBytes)
                    } else {
                        clearTransferProgress(status.fileId)
                    }
                    updateChatItemByFileId(status.fileId) { item ->
                        item.copy(
                            transferState = mappedState,
                            transferredBytes = mergedBytes,
                        )
                    }
                }
            }

            "ping" -> {
                if (sessionEpoch.get() != myEpoch) return
                sendEnvelope("pong", JsonObject(emptyMap()))
            }

            "session.close" -> {
                if (sessionEpoch.get() != myEpoch) return
                disconnect(sendClose = false)
            }
        }
    }

    private fun handleIncomingFileOffer(
        msgId: String,
        timestamp: Long,
        offer: FileOfferPayload,
        forceImageKind: Boolean,
    ) {
        pendingDownloadOffers[offer.fileId] = offer

        val isImage = forceImageKind || isImageOffer(offer.mime, offer.name)
        val overheat = isOverheatTripped()

        if (isImage) {
            // Preview-first flow for incoming images: never auto-export to public MediaStore.
            appendChatItem(
                ChatItem(
                    id = msgId,
                    direction = ChatDirection.INCOMING,
                    kind = ChatItemKind.IMAGE,
                    timestamp = timestamp,
                    fileId = offer.fileId,
                    fileName = offer.name,
                    fileSize = offer.size,
                    mimeType = offer.mime,
                    autoDownload = false,
                    transferState = TransferState.OFFERED,
                    transferredBytes = 0L,
                )
            )

            if (!overheat && offer.size <= AUTO_DOWNLOAD_LIMIT_BYTES) {
                fetchImagePreview(offer.fileId)
            }
            return
        }

        // Never auto-download files: wait for explicit user tap on the download button.
        appendChatItem(
            ChatItem(
                id = msgId,
                direction = ChatDirection.INCOMING,
                kind = ChatItemKind.FILE,
                timestamp = timestamp,
                fileId = offer.fileId,
                fileName = offer.name,
                fileSize = offer.size,
                mimeType = offer.mime,
                autoDownload = false,
                transferState = TransferState.OFFERED,
                transferredBytes = 0L,
            )
        )
    }

    /**
     * Fetches an incoming image into the temporary session-scoped `preview_cache` directory
     * without saving to public MediaStore, then marks the item `PREVIEW_READY`.
     */
    private fun fetchImagePreview(fileId: String) {
        val pc = activePc ?: return
        val token = sessionToken ?: return
        val client = httpClient ?: return
        val offer = pendingDownloadOffers[fileId] ?: return
        val myEpoch = sessionEpoch.get()

        if (isOverheatTripped()) return
        if (previewJobs[fileId]?.isActive == true || activeJobs[fileId]?.isActive == true) return

        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            if (!isActive || sessionEpoch.get() != myEpoch) return@launch
            val cacheDir = getPreviewCacheDir()
            val safeName = sanitizeFileName(offer.name)
            val cacheFile = File(cacheDir, "${fileId}_$safeName")
            val tmpFile = File(cacheDir, "${fileId}_$safeName.tmp")

            val req = Request.Builder()
                .url("https://${pc.ip}:${pc.port}/api/v1/files/${Uri.encode(fileId)}")
                .header("Authorization", "Bearer $token")
                .build()

            val call = client.newCall(req)
            previewCalls[fileId] = call

            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IOException("HTTP ${resp.code}")
                    }
                    val body = resp.body ?: throw IOException("Empty response body")
                    var totalWritten = 0L

                    tmpFile.outputStream().use { out ->
                        body.byteStream().use { input ->
                            val buffer = ByteArray(CHUNK_SIZE_BYTES)
                            while (isActive && sessionEpoch.get() == myEpoch && !isOverheatTripped()) {
                                val read = input.read(buffer)
                                if (read == -1) break
                                out.write(buffer, 0, read)
                                totalWritten += read
                            }
                        }
                    }

                    if (!isActive || sessionEpoch.get() != myEpoch || isOverheatTripped() ||
                        (offer.size > 0L && totalWritten < offer.size)
                    ) {
                        tmpFile.delete()
                        return@launch
                    }

                    if (!tmpFile.renameTo(cacheFile)) {
                        Files.move(tmpFile.toPath(), cacheFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }
                    trimPreviewCache()

                    if (!isActive || sessionEpoch.get() != myEpoch) {
                        cacheFile.delete()
                        return@launch
                    }

                    updateChatItemByFileId(fileId) { item ->
                        if (item.transferState == TransferState.COMPLETED) {
                            item.copy(previewLocalPath = cacheFile.absolutePath)
                        } else {
                            item.copy(
                                previewLocalPath = cacheFile.absolutePath,
                                transferState = TransferState.PREVIEW_READY,
                                transferredBytes = totalWritten,
                                errorMessage = null,
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                tmpFile.delete()
                throw e
            } catch (_: Exception) {
                tmpFile.delete()
                // Preview fetch is best-effort; item stays OFFERED so user can still explicitly download.
            } finally {
                previewCalls.remove(fileId)
                previewJobs.remove(fileId)
            }
        }

        previewJobs[fileId] = job
        job.start()
    }

    /**
     * Resumable streaming download (`GET /api/v1/files/{fileId}` with `Range: bytes=<offset>-`).
     * For images with a complete session preview cache file, exports directly to MediaStore with zero network transfer.
     * Otherwise streams in 64KB chunks into a `.part` file and exports on completion.
     */
    fun downloadFile(fileId: String) {
        val offer = pendingDownloadOffers[fileId] ?: return
        if (activeJobs[fileId]?.isActive == true) return
        val myEpoch = sessionEpoch.get()

        // Fast-path: if a complete preview cache file already exists on disk, stream directly to MediaStore
        val existingPreviewFile = _chatItems.value
            .firstOrNull { it.fileId == fileId }
            ?.previewLocalPath
            ?.let { File(it) }
        if (existingPreviewFile != null && existingPreviewFile.exists() &&
            (offer.size <= 0L || existingPreviewFile.length() >= offer.size)
        ) {
            val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                if (!isActive || sessionEpoch.get() != myEpoch) return@launch
                try {
                    val savedLocation = finalizePartFile(
                        sourceFile = existingPreviewFile,
                        originalName = offer.name,
                        mimeType = offer.mime,
                        deleteSourceOnSuccess = false,
                    )
                    if (!isActive || sessionEpoch.get() != myEpoch) return@launch
                    val finalSize = if (offer.size > 0L) offer.size else existingPreviewFile.length()
                    pendingDownloadOffers.remove(fileId)
                    clearTransferProgress(fileId)
                    updateChatItemByFileId(fileId) {
                        it.copy(
                            transferState = TransferState.COMPLETED,
                            transferredBytes = finalSize,
                            localFilePath = savedLocation,
                            errorMessage = null,
                        )
                    }
                    sendFileStatus(fileId, TransferState.COMPLETED, finalSize)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!isActive || sessionEpoch.get() != myEpoch) return@launch
                    clearTransferProgress(fileId)
                    updateChatItemByFileId(fileId) {
                        it.copy(
                            transferState = TransferState.ERROR,
                            errorMessage = e.message ?: "保存到本地失败",
                        )
                    }
                    sendFileStatus(fileId, TransferState.ERROR, currentTransferredBytes(fileId))
                } finally {
                    activeJobs.remove(fileId)
                }
            }
            activeJobs[fileId] = job
            job.start()
            return
        }

        // Cancel any in-flight preview fetch before starting full download
        previewCalls.remove(fileId)?.cancel()
        previewJobs.remove(fileId)?.cancel()

        val pc = activePc ?: return
        val token = sessionToken ?: return
        val client = httpClient ?: return

        if (isOverheatTripped()) {
            val partLen = getPartFile(offer.name, fileId).takeIf { it.exists() }?.length() ?: 0L
            clearTransferProgress(fileId)
            updateChatItemByFileId(fileId) {
                it.copy(transferState = TransferState.PAUSED_OVERHEAT, transferredBytes = partLen, errorMessage = null)
            }
            sendFileStatus(fileId, TransferState.PAUSED_OVERHEAT, partLen)
            return
        }

        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            if (!isActive || sessionEpoch.get() != myEpoch) return@launch
            val partFile = getPartFile(offer.name, fileId)
            val existingOffset = if (partFile.exists()) partFile.length() else 0L

            try {
                // Already fully downloaded on disk
                if (offer.size > 0 && existingOffset >= offer.size) {
                    val previewPath = ensureImagePreviewCopy(fileId, offer, partFile)
                    val savedLocation = finalizePartFile(partFile, offer.name, offer.mime)
                    if (!isActive || sessionEpoch.get() != myEpoch) return@launch
                    pendingDownloadOffers.remove(fileId)
                    clearTransferProgress(fileId)
                    updateChatItemByFileId(fileId) {
                        it.copy(
                            transferState = TransferState.COMPLETED,
                            transferredBytes = offer.size,
                            localFilePath = savedLocation,
                            previewLocalPath = it.previewLocalPath ?: previewPath,
                            errorMessage = null,
                        )
                    }
                    sendFileStatus(fileId, TransferState.COMPLETED, offer.size)
                    return@launch
                }

                updateTransferProgress(fileId, existingOffset)
                updateChatItemByFileId(fileId) {
                    it.copy(
                        transferState = TransferState.DOWNLOADING,
                        transferredBytes = existingOffset,
                        errorMessage = null,
                    )
                }
                sendFileStatus(fileId, TransferState.DOWNLOADING, existingOffset)

                val reqBuilder = Request.Builder()
                    .url("https://${pc.ip}:${pc.port}/api/v1/files/${Uri.encode(fileId)}")
                    .header("Authorization", "Bearer $token")
                if (existingOffset > 0L) {
                    reqBuilder.header("Range", "bytes=$existingOffset-")
                }

                val call = client.newCall(reqBuilder.build())
                activeCalls[fileId] = call

                call.execute().use { resp ->
                    if (resp.code != 200 && resp.code != 206) {
                        throw IOException("HTTP ${resp.code}")
                    }
                    val body = resp.body ?: throw IOException("Empty response body")
                    val startOffset = if (resp.code == 206) existingOffset else 0L
                    var totalWritten = startOffset
                    var lastLocalProgressMs = 0L
                    var lastWssProgressMs = 0L

                    RandomAccessFile(partFile, "rw").use { raf ->
                        if (startOffset == 0L) {
                            raf.setLength(0L)
                        }
                        raf.seek(startOffset)

                        body.byteStream().use { input ->
                            val buffer = ByteArray(CHUNK_SIZE_BYTES)
                            while (isActive && sessionEpoch.get() == myEpoch && !isOverheatTripped()) {
                                val read = input.read(buffer)
                                if (read == -1) break
                                raf.write(buffer, 0, read)
                                totalWritten += read

                                val now = System.currentTimeMillis()
                                if (now - lastLocalProgressMs >= LOCAL_PROGRESS_INTERVAL_MS) {
                                    lastLocalProgressMs = now
                                    updateTransferProgress(fileId, totalWritten)
                                }
                                if (now - lastWssProgressMs >= WSS_PROGRESS_INTERVAL_MS) {
                                    lastWssProgressMs = now
                                    sendFileStatus(fileId, TransferState.DOWNLOADING, totalWritten)
                                }
                            }
                        }
                    }

                    if (!isActive || sessionEpoch.get() != myEpoch) return@launch

                    if (isOverheatTripped()) {
                        // Keep .part file intact for manual resume after cooldown
                        clearTransferProgress(fileId)
                        updateChatItemByFileId(fileId) {
                            it.copy(
                                transferState = TransferState.PAUSED_OVERHEAT,
                                transferredBytes = totalWritten,
                            )
                        }
                        return@launch
                    }

                    if (offer.size > 0 && totalWritten < offer.size) {
                        throw IOException("连接提前中断（已接收 $totalWritten / ${offer.size} 字节）")
                    }

                    val previewPath = ensureImagePreviewCopy(fileId, offer, partFile)
                    val savedLocation = finalizePartFile(partFile, offer.name, offer.mime)
                    if (!isActive || sessionEpoch.get() != myEpoch) return@launch
                    pendingDownloadOffers.remove(fileId)
                    clearTransferProgress(fileId)
                    updateChatItemByFileId(fileId) {
                        it.copy(
                            transferState = TransferState.COMPLETED,
                            transferredBytes = totalWritten,
                            localFilePath = savedLocation,
                            previewLocalPath = it.previewLocalPath ?: previewPath,
                            errorMessage = null,
                        )
                    }
                    sendFileStatus(fileId, TransferState.COMPLETED, totalWritten)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isActive || sessionEpoch.get() != myEpoch) return@launch
                val currentLen = if (partFile.exists()) partFile.length() else existingOffset
                clearTransferProgress(fileId)
                if (isOverheatTripped() || isItemOverheatPaused(fileId)) {
                    updateChatItemByFileId(fileId) {
                        it.copy(
                            transferState = TransferState.PAUSED_OVERHEAT,
                            transferredBytes = currentLen,
                        )
                    }
                } else {
                    updateChatItemByFileId(fileId) {
                        it.copy(
                            transferState = TransferState.ERROR,
                            transferredBytes = currentLen,
                            errorMessage = e.message ?: "下载失败",
                        )
                    }
                    sendFileStatus(fileId, TransferState.ERROR, currentLen)
                }
            } finally {
                activeCalls.remove(fileId)
                activeJobs.remove(fileId)
            }
        }

        activeJobs[fileId] = job
        job.start()
    }

    /**
     * Resumable streaming upload (`file.offer` over WSS -> `HEAD /api/v1/uploads/{fileId}` -> `PUT` with `Content-Range`).
     */
    fun uploadFile(uri: Uri, contentResolver: ContentResolver) {
        if (!isConnected()) return
        val myEpoch = sessionEpoch.get()

        scope.launch(Dispatchers.IO) {
            if (!isActive || sessionEpoch.get() != myEpoch) return@launch
            val meta = queryUriMetadata(uri, contentResolver)
            if (!isActive || sessionEpoch.get() != myEpoch) return@launch
            val fileId = UUID.randomUUID().toString()
            val autoDownload = false
            val record = UploadRecord(
                fileId = fileId,
                uri = uri,
                name = meta.name,
                size = meta.size,
                mime = meta.mime,
            )
            pendingUploadRecords[fileId] = record

            val overheat = isOverheatTripped()
            val kind = if (isImageOffer(meta.mime, meta.name)) {
                ChatItemKind.IMAGE
            } else {
                ChatItemKind.FILE
            }

            appendChatItem(
                ChatItem(
                    id = UUID.randomUUID().toString(),
                    direction = ChatDirection.OUTGOING,
                    kind = kind,
                    timestamp = System.currentTimeMillis(),
                    fileId = fileId,
                    fileName = meta.name,
                    fileSize = meta.size,
                    mimeType = meta.mime,
                    autoDownload = autoDownload,
                    transferState = if (overheat) TransferState.PAUSED_OVERHEAT else TransferState.UPLOADING,
                    transferredBytes = 0L,
                    sourceUri = uri.toString(),
                )
            )

            val offer = FileOfferPayload(
                fileId = fileId,
                name = meta.name,
                size = meta.size,
                mime = meta.mime,
                autoDownload = autoDownload,
            )
            sendEnvelope("file.offer", json.encodeToJsonElement(offer).jsonObject)

            if (overheat) {
                sendFileStatus(fileId, TransferState.PAUSED_OVERHEAT, 0L)
            } else {
                executeUpload(record, contentResolver)
            }
        }
    }

    fun retryUpload(fileId: String, contentResolver: ContentResolver) {
        val record = pendingUploadRecords[fileId] ?: return
        executeUpload(record, contentResolver)
    }

    private fun executeUpload(record: UploadRecord, contentResolver: ContentResolver) {
        val pc = activePc ?: return
        val token = sessionToken ?: return
        val client = httpClient ?: return
        val myEpoch = sessionEpoch.get()

        if (isOverheatTripped()) {
            val bytes = currentTransferredBytes(record.fileId)
            clearTransferProgress(record.fileId)
            updateChatItemByFileId(record.fileId) {
                it.copy(transferState = TransferState.PAUSED_OVERHEAT, transferredBytes = bytes, errorMessage = null)
            }
            sendFileStatus(record.fileId, TransferState.PAUSED_OVERHEAT, bytes)
            return
        }

        if (activeJobs[record.fileId]?.isActive == true) return

        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            if (!isActive || sessionEpoch.get() != myEpoch) return@launch
            val uploadUrl = "https://${pc.ip}:${pc.port}/api/v1/uploads/${Uri.encode(record.fileId)}"
            var currentOffset = 0L

            try {
                // Step 1: Query server's received byte offset via HEAD
                val headReq = Request.Builder()
                    .url(uploadUrl)
                    .head()
                    .header("Authorization", "Bearer $token")
                    .build()
                val headCall = client.newCall(headReq)
                activeCalls[record.fileId] = headCall

                currentOffset = headCall.execute().use { resp ->
                    if (resp.isSuccessful) {
                        resp.header("X-Upload-Offset")?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                    } else {
                        0L
                    }
                }

                if (!isActive || sessionEpoch.get() != myEpoch) return@launch

                if (record.size > 0 && currentOffset >= record.size) {
                    pendingUploadRecords.remove(record.fileId)
                    clearTransferProgress(record.fileId)
                    updateChatItemByFileId(record.fileId) {
                        it.copy(
                            transferState = TransferState.COMPLETED,
                            transferredBytes = record.size,
                            errorMessage = null,
                        )
                    }
                    sendFileStatus(record.fileId, TransferState.COMPLETED, record.size)
                    return@launch
                }

                updateTransferProgress(record.fileId, currentOffset)
                updateChatItemByFileId(record.fileId) {
                    it.copy(
                        transferState = TransferState.UPLOADING,
                        transferredBytes = currentOffset,
                        errorMessage = null,
                    )
                }
                sendFileStatus(record.fileId, TransferState.UPLOADING, currentOffset)

                // Step 2: Stream PUT with Content-Range in 64KB chunks
                val startOffset = currentOffset
                val totalSize = record.size
                val remaining = if (totalSize > 0) (totalSize - startOffset).coerceAtLeast(0L) else -1L
                val mediaType = record.mime.toMediaTypeOrNull() ?: "application/octet-stream".toMediaType()

                val streamingBody = object : RequestBody() {
                    override fun contentType(): MediaType = mediaType
                    override fun contentLength(): Long = remaining
                    override fun isOneShot(): Boolean = true

                    override fun writeTo(sink: BufferedSink) {
                        val input = contentResolver.openInputStream(record.uri)
                            ?: throw IOException("无法读取所选文件")
                        input.use { stream ->
                            if (startOffset > 0L) {
                                val seeked = if (stream is FileInputStream) {
                                    runCatching {
                                        stream.channel.position(startOffset)
                                        true
                                    }.getOrDefault(false)
                                } else {
                                    false
                                }
                                if (!seeked) {
                                    skipFully(stream, startOffset)
                                }
                            }
                            val buffer = ByteArray(CHUNK_SIZE_BYTES)
                            var sent = startOffset
                            var lastLocalProgressMs = 0L
                            var lastWssProgressMs = 0L

                            while (isActive && sessionEpoch.get() == myEpoch && !isOverheatTripped()) {
                                val read = stream.read(buffer)
                                if (read == -1) break
                                sink.write(buffer, 0, read)
                                sent += read
                                currentOffset = sent

                                val now = System.currentTimeMillis()
                                if (now - lastLocalProgressMs >= LOCAL_PROGRESS_INTERVAL_MS) {
                                    lastLocalProgressMs = now
                                    updateTransferProgress(record.fileId, sent)
                                }
                                if (now - lastWssProgressMs >= WSS_PROGRESS_INTERVAL_MS) {
                                    lastWssProgressMs = now
                                    sendFileStatus(record.fileId, TransferState.UPLOADING, sent)
                                }
                            }
                            sink.flush()
                            if (isOverheatTripped()) {
                                throw IOException("Overheat hard-trip")
                            }
                        }
                    }
                }

                val putBuilder = Request.Builder()
                    .url(uploadUrl)
                    .put(streamingBody)
                    .header("Authorization", "Bearer $token")
                    .header("X-File-Name", Uri.encode(record.name))

                if (totalSize > 0) {
                    val endByte = (totalSize - 1).coerceAtLeast(startOffset)
                    putBuilder.header("Content-Range", "bytes $startOffset-$endByte/$totalSize")
                }

                val putCall = client.newCall(putBuilder.build())
                activeCalls[record.fileId] = putCall

                putCall.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IOException("上传失败（HTTP ${resp.code}）")
                    }
                }

                if (!isActive || sessionEpoch.get() != myEpoch) return@launch

                val finalBytes = if (totalSize > 0) totalSize else currentOffset
                pendingUploadRecords.remove(record.fileId)
                clearTransferProgress(record.fileId)
                updateChatItemByFileId(record.fileId) {
                    it.copy(
                        transferState = TransferState.COMPLETED,
                        transferredBytes = finalBytes,
                        errorMessage = null,
                    )
                }
                sendFileStatus(record.fileId, TransferState.COMPLETED, finalBytes)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isActive || sessionEpoch.get() != myEpoch) return@launch
                clearTransferProgress(record.fileId)
                if (isOverheatTripped() || isItemOverheatPaused(record.fileId)) {
                    updateChatItemByFileId(record.fileId) {
                        it.copy(
                            transferState = TransferState.PAUSED_OVERHEAT,
                            transferredBytes = maxOf(it.transferredBytes, currentOffset),
                        )
                    }
                } else {
                    updateChatItemByFileId(record.fileId) {
                        it.copy(
                            transferState = TransferState.ERROR,
                            transferredBytes = maxOf(it.transferredBytes, currentOffset),
                            errorMessage = e.message ?: "上传失败",
                        )
                    }
                    sendFileStatus(record.fileId, TransferState.ERROR, currentOffset)
                }
            } finally {
                activeCalls.remove(record.fileId)
                activeJobs.remove(record.fileId)
            }
        }

        activeJobs[record.fileId] = job
        job.start()
    }

    /**
     * Invoked immediately when ThermalGuard triggers a Wi-Fi Overheat Hard-Breaker trip.
     * Cancels all active OkHttp file transfer calls (keeping .part files intact), marks active
     * items as `paused_overheat`, and notifies the PC over WSS.
     */
    fun onOverheatHardTrip(state: ThermalState) {
        val affectedIds = LinkedHashSet<String>()
        affectedIds.addAll(activeCalls.keys)
        affectedIds.addAll(activeJobs.keys)
        _chatItems.value.forEach { item ->
            if (item.fileId != null &&
                (item.transferState == TransferState.DOWNLOADING || item.transferState == TransferState.UPLOADING)
            ) {
                affectedIds.add(item.fileId)
            }
        }

        // Immediately cancel all active OkHttp calls & coroutines (never delete .part files)
        cancelAllTransferCallsAndJobs()

        if (affectedIds.isNotEmpty()) {
            val progressSnapshot = _transferProgress.value
            _chatItems.update { list ->
                list.map { item ->
                    if (item.fileId != null && item.fileId in affectedIds) {
                        val bytes = maxOf(item.transferredBytes, progressSnapshot[item.fileId] ?: 0L)
                        item.copy(
                            transferState = TransferState.PAUSED_OVERHEAT,
                            transferredBytes = bytes,
                        )
                    } else {
                        item
                    }
                }
            }
            _transferProgress.update { map -> map - affectedIds }
        }

        if (isConnected()) {
            val pausePayload = ThermalPausePayload(
                temperatureC = state.temperatureC,
                thresholdC = state.thresholdC,
                reason = state.tripReason ?: "battery_threshold",
            )
            sendEnvelope("thermal.pause", json.encodeToJsonElement(pausePayload).jsonObject)

            affectedIds.forEach { fileId ->
                sendFileStatus(
                    fileId = fileId,
                    state = TransferState.PAUSED_OVERHEAT,
                    transferredBytes = currentTransferredBytes(fileId),
                    temperatureC = state.temperatureC,
                )
            }

            appendSystemMessage(
                "设备温度达到 ${"%.1f".format(state.temperatureC)}°C，已触发 Wi-Fi 过热硬熔断并暂停文件传输"
            )
        }
    }

    /**
     * Manually resumes all `paused_overheat` downloads and uploads from their saved offsets
     * after the user taps "继续传输" once temperature has cooled down.
     */
    fun resumeOverheatPausedTransfers() {
        if (isOverheatTripped() || !isConnected()) return

        val pausedItems = _chatItems.value.filter {
            it.fileId != null && it.transferState == TransferState.PAUSED_OVERHEAT
        }
        if (pausedItems.isEmpty()) return

        appendSystemMessage("温度已回落，正在断点续传 ${pausedItems.size} 个文件...")

        pausedItems.forEach { item ->
            val fileId = item.fileId ?: return@forEach
            when (item.direction) {
                ChatDirection.INCOMING -> downloadFile(fileId)
                ChatDirection.OUTGOING -> {
                    val record = pendingUploadRecords[fileId]
                    if (record != null) {
                        executeUpload(record, context.contentResolver)
                    }
                }
            }
        }
    }

    private fun sendFileStatus(
        fileId: String,
        state: TransferState,
        transferredBytes: Long,
        temperatureC: Float? = null,
    ) {
        val payload = FileStatusPayload(
            fileId = fileId,
            state = state.wireValue,
            transferredBytes = transferredBytes,
            temperatureC = temperatureC,
        )
        sendEnvelope("file.status", json.encodeToJsonElement(payload).jsonObject)
    }

    private fun sendEnvelope(type: String, payload: JsonObject): String? {
        val ws = activeSocketRef.get() ?: return null
        val id = UUID.randomUUID().toString()
        val envelope = WsEnvelope(
            id = id,
            type = type,
            timestamp = System.currentTimeMillis(),
            payload = payload,
        )
        val ok = ws.send(json.encodeToString(envelope))
        return if (ok) id else null
    }

    private fun appendChatItem(item: ChatItem) {
        _chatItems.update { list ->
            val updated = list + item
            if (updated.size > MAX_CHAT_ITEMS) updated.drop(updated.size - MAX_CHAT_ITEMS) else updated
        }
    }

    private fun updateTransferProgress(fileId: String, bytes: Long) {
        _transferProgress.update { map ->
            if (map[fileId] == bytes) map else map + (fileId to bytes)
        }
    }

    private fun clearTransferProgress(fileId: String) {
        _transferProgress.update { map ->
            if (fileId in map) map - fileId else map
        }
    }

    private fun appendSystemMessage(text: String) {
        appendChatItem(
            ChatItem(
                id = UUID.randomUUID().toString(),
                direction = ChatDirection.INCOMING,
                kind = ChatItemKind.SYSTEM,
                timestamp = System.currentTimeMillis(),
                text = text,
            )
        )
    }

    private fun updateChatItemByFileId(fileId: String, transform: (ChatItem) -> ChatItem) {
        _chatItems.update { list ->
            list.map { item ->
                if (item.fileId == fileId) transform(item) else item
            }
        }
    }

    private fun isItemOverheatPaused(fileId: String): Boolean =
        _chatItems.value.any { it.fileId == fileId && it.transferState == TransferState.PAUSED_OVERHEAT }

    private fun currentTransferredBytes(fileId: String): Long = maxOf(
        _transferProgress.value[fileId] ?: 0L,
        _chatItems.value.firstOrNull { it.fileId == fileId }?.transferredBytes ?: 0L,
    )

    private fun clearPreviewCacheDir() {
        runCatching { File(context.cacheDir, "preview_cache").deleteRecursively() }
    }

    private fun pruneOrphanPartFiles() {
        runCatching {
            val dir = getDownloadDir()
            val cutoff = System.currentTimeMillis() - ORPHAN_PART_TTL_MS
            dir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.endsWith(".part") && file.lastModified() < cutoff) {
                    file.delete()
                }
            }
        }
    }

    private fun getPreviewCacheDir(): File =
        File(context.cacheDir, "preview_cache").apply { mkdirs() }

    private fun ensureImagePreviewCopy(fileId: String, offer: FileOfferPayload, partFile: File): String? {
        if (!isImageOffer(offer.mime, offer.name)) return null
        val existing = _chatItems.value.firstOrNull { it.fileId == fileId }?.previewLocalPath
        if (!existing.isNullOrBlank() && File(existing).exists()) return existing
        return runCatching {
            val cacheFile = File(getPreviewCacheDir(), "${fileId}_${sanitizeFileName(offer.name)}")
            partFile.copyTo(cacheFile, overwrite = true)
            trimPreviewCache()
            cacheFile.absolutePath
        }.getOrNull()
    }

    private fun trimPreviewCache(maxBytes: Long = PREVIEW_CACHE_MAX_BYTES) {
        runCatching {
            val cacheDir = getPreviewCacheDir()
            val files = cacheDir.listFiles()
                ?.filter { it.isFile && !it.name.endsWith(".tmp") }
                ?: return
            var totalBytes = files.sumOf { it.length() }
            if (totalBytes <= maxBytes) return

            val sortedByOldest = files.sortedBy { it.lastModified() }
            for (file in sortedByOldest) {
                if (totalBytes <= maxBytes) break
                val len = file.length()
                if (file.delete()) {
                    totalBytes -= len
                }
            }
        }
    }

    private fun isImageOffer(mime: String, fileName: String): Boolean {
        if (mime.startsWith("image/", ignoreCase = true)) return true
        val lower = fileName.lowercase()
        return lower.endsWith(".png") ||
            lower.endsWith(".jpg") ||
            lower.endsWith(".jpeg") ||
            lower.endsWith(".webp") ||
            lower.endsWith(".gif") ||
            lower.endsWith(".bmp") ||
            lower.endsWith(".heic") ||
            lower.endsWith(".heif")
    }

    private fun getDownloadDir(): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
        return File(base, "TinySync").apply { mkdirs() }
    }

    private fun getPartFile(originalName: String, fileId: String): File {
        val safeName = sanitizeFileName(originalName)
        return File(getDownloadDir(), "$safeName.$fileId.part")
    }

    private fun finalizePartFile(
        sourceFile: File,
        originalName: String,
        mimeType: String,
        deleteSourceOnSuccess: Boolean = true,
    ): String {
        val safeName = sanitizeFileName(originalName)

        // Android 10+ (API 29+): export to public MediaStore (no storage permission needed)
        // Images -> Pictures/TinySync (visible in Gallery/Photos)
        // Other files -> Download/TinySync (visible in system Files/Downloads)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val isImage = isImageOffer(mimeType, safeName)

            val collection = if (isImage) {
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }
            val relDir = if (isImage) {
                "${Environment.DIRECTORY_PICTURES}/TinySync"
            } else {
                "${Environment.DIRECTORY_DOWNLOADS}/TinySync"
            }

            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType.ifBlank { "application/octet-stream" })
                put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }

            val itemUri = resolver.insert(collection, values)
            if (itemUri != null) {
                try {
                    resolver.openOutputStream(itemUri)?.use { out ->
                        sourceFile.inputStream().use { input ->
                            input.copyTo(out, bufferSize = 64 * 1024)
                        }
                    } ?: throw IOException("无法打开 MediaStore 输出流")

                    val readyValues = ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }
                    resolver.update(itemUri, readyValues, null, null)
                    if (deleteSourceOnSuccess) {
                        sourceFile.delete()
                    }
                    return itemUri.toString()
                } catch (e: Exception) {
                    runCatching { resolver.delete(itemUri, null, null) }
                    // Fall through to app-private fallback if MediaStore export fails
                }
            }
        }

        val dir = getDownloadDir()
        var target = File(dir, safeName)
        if (target.exists()) {
            val dot = safeName.lastIndexOf('.')
            val base = if (dot > 0) safeName.substring(0, dot) else safeName
            val ext = if (dot > 0) safeName.substring(dot) else ""
            var index = 1
            while (target.exists()) {
                target = File(dir, "$base ($index)$ext")
                index++
            }
        }
        if (deleteSourceOnSuccess) {
            if (!sourceFile.renameTo(target)) {
                Files.move(sourceFile.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } else {
            sourceFile.copyTo(target, overwrite = true)
        }
        return target.absolutePath
    }

    private fun sanitizeFileName(raw: String): String =
        raw.replace(Regex("[\\\\/:*?\"<>|\\r\\n]"), "_").trim().ifBlank { "file.bin" }

    private data class UriMetadata(val name: String, val size: Long, val mime: String)

    private fun queryUriMetadata(uri: Uri, contentResolver: ContentResolver): UriMetadata {
        var name = "shared_file"
        var size = -1L
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) {
                        cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { name = it }
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx)
                    }
                }
            }
        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        return UriMetadata(name = name, size = size, mime = mime)
    }

    private fun skipFully(stream: java.io.InputStream, bytesToSkip: Long) {
        if (bytesToSkip <= 0L) return
        var remaining = bytesToSkip
        var discard: ByteArray? = null
        while (remaining > 0L) {
            val skipped = stream.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val buf = discard ?: ByteArray(8192).also { discard = it }
                val read = stream.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (read == -1) {
                    throw EOFException("Unexpected EOF while skipping $bytesToSkip bytes ($remaining remaining)")
                }
                remaining -= read
            }
        }
    }

    private fun mimeToExtension(mime: String): String = when (mime.lowercase()) {
        "image/png" -> "png"
        "image/jpeg", "image/jpg" -> "jpg"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        else -> "bin"
    }
}
