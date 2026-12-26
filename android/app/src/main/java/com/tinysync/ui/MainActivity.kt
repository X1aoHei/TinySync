package com.tinysync.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.LruCache
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.tinysync.network.ChatDirection
import com.tinysync.network.ChatItem
import com.tinysync.network.ChatItemKind
import com.tinysync.network.ConnectionState
import com.tinysync.network.DEFAULT_HTTPS_PORT
import com.tinysync.network.DiscoveredPc
import com.tinysync.network.LanDiscovery
import com.tinysync.network.TransferState
import com.tinysync.network.parseQrConnectPayload
import com.tinysync.service.TinySyncService
import com.tinysync.thermal.ThermalGuard
import com.tinysync.thermal.ThermalState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val TIME_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("HH:mm:ss", Locale.getDefault())

private data class PendingSharePayload(
    val text: String? = null,
    val uris: List<Uri> = emptyList(),
)

class MainActivity : ComponentActivity() {

    private lateinit var discovery: LanDiscovery
    private val boundService = MutableStateFlow<TinySyncService?>(null)
    private val pendingShare = MutableStateFlow<PendingSharePayload?>(null)
    private var pendingQrConnect: Pair<DiscoveredPc, String?>? = null
    private var isServiceBound = false

    private val thumbnailCache: LruCache<String, ImageBitmap> = run {
        val maxMemoryBytes = Runtime.getRuntime().maxMemory().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val cacheSize = minOf(maxMemoryBytes / 8, 24 * 1024 * 1024).coerceAtLeast(4 * 1024 * 1024)
        object : LruCache<String, ImageBitmap>(cacheSize) {
            override fun sizeOf(key: String, value: ImageBitmap): Int {
                return value.width * value.height * 4
            }
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Permission result handled gracefully; foreground service still functions */ }

    private val qrScannerLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents ?: return@registerForActivityResult
        val parsed = parseQrConnectPayload(contents)
        if (parsed == null) {
            Toast.makeText(this, "无效的 TinySync 二维码", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        val (pc, qrToken) = parsed
        val svc = boundService.value ?: TinySyncService.activeInstance
        if (svc != null) {
            svc.client.connect(pc, qrToken)
        } else {
            pendingQrConnect = pc to qrToken
        }
    }

    private fun launchQrScanner() {
        val options = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt("对准电脑端 TinySync 二维码")
            setBeepEnabled(false)
            setOrientationLocked(false)
        }
        qrScannerLauncher.launch(options)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? TinySyncService.LocalBinder ?: return
            val svc = binder.getService()
            boundService.value = svc
            pendingQrConnect?.let { (pc, token) ->
                pendingQrConnect = null
                svc.client.connect(pc, token)
            }
            flushPendingShareIfConnected(svc)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            boundService.value = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestNotificationPermissionIfNeeded()
        isServiceBound = bindService(
            Intent(this, TinySyncService::class.java),
            serviceConnection,
            Context.BIND_AUTO_CREATE,
        )

        discovery = LanDiscovery(lifecycleScope)

        handleShareIntent(intent)

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                val lifecycleOwner = LocalLifecycleOwner.current
                var isForeground by remember {
                    mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
                }
                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        when (event) {
                            Lifecycle.Event.ON_START -> isForeground = true
                            Lifecycle.Event.ON_STOP -> isForeground = false
                            else -> Unit
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                }

                val service by boundService.collectAsState()
                val sharePayload by pendingShare.collectAsState()

                val fallbackConnectionFlow = remember { MutableStateFlow<ConnectionState>(ConnectionState.Disconnected) }
                val fallbackChatItemsFlow = remember { MutableStateFlow<List<ChatItem>>(emptyList()) }
                val fallbackTransferProgressFlow = remember { MutableStateFlow<Map<String, Long>>(emptyMap()) }
                val fallbackThermalFlow = remember { MutableStateFlow(ThermalState()) }

                val connectionStateFlow = service?.client?.connectionState ?: fallbackConnectionFlow
                val chatItemsFlow = service?.client?.chatItems ?: fallbackChatItemsFlow
                val transferProgressFlow = service?.client?.transferProgress ?: fallbackTransferProgressFlow
                val thermalFlow = service?.thermalGuard?.state ?: fallbackThermalFlow

                val connectionState by connectionStateFlow.collectAsState()

                // Start LAN UDP discovery ONLY while Activity is in foreground AND not connected
                val shouldDiscover = isForeground && connectionState !is ConnectionState.Connected
                LaunchedEffect(shouldDiscover) {
                    if (shouldDiscover) {
                        discovery.start()
                    } else {
                        discovery.stop()
                    }
                }

                // Clear session-scoped thumbnail cache on disconnect
                LaunchedEffect(connectionState) {
                    if (connectionState !is ConnectionState.Connected) {
                        thumbnailCache.evictAll()
                    }
                }

                // Auto-flush queued system share items once session connects
                LaunchedEffect(connectionState, service, sharePayload) {
                    val svc = service ?: return@LaunchedEffect
                    if (connectionState is ConnectionState.Connected && sharePayload != null) {
                        flushPendingShareIfConnected(svc)
                    }
                }

                val filePickerLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenMultipleDocuments()
                ) { uris ->
                    val svc = service ?: return@rememberLauncherForActivityResult
                    uris.forEach { uri ->
                        svc.client.uploadFile(uri, contentResolver)
                    }
                }

                TinySyncRootScreen(
                    devicesFlow = discovery.devices,
                    connectionState = connectionState,
                    chatItemsFlow = chatItemsFlow,
                    transferProgressFlow = transferProgressFlow,
                    thermalFlow = thermalFlow,
                    hasPendingShare = sharePayload != null,
                    thumbnailCache = thumbnailCache,
                    onConnectPc = { pc, qrToken ->
                        service?.client?.connect(pc, qrToken)
                    },
                    onScanQrCode = {
                        launchQrScanner()
                    },
                    onDisconnect = {
                        service?.client?.disconnect(sendClose = true)
                    },
                    onSendText = { text ->
                        service?.client?.sendClipboardText(text, source = "manual")
                    },
                    onPickFiles = {
                        filePickerLauncher.launch(arrayOf("*/*"))
                    },
                    onDownloadFile = { fileId ->
                        service?.client?.downloadFile(fileId)
                    },
                    onRetryUpload = { fileId ->
                        service?.client?.retryUpload(fileId, contentResolver)
                    },
                    onThresholdChange = { newThreshold ->
                        service?.thermalGuard?.setThreshold(newThreshold)
                    },
                    onManualResume = {
                        service?.manualResumeOverheat()
                    },
                    onDismissPendingShare = {
                        pendingShare.value = null
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        discovery.stop()
        thumbnailCache.evictAll()
        if (isServiceBound) {
            runCatching { unbindService(serviceConnection) }
            isServiceBound = false
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        val action = intent?.action ?: return
        val payload = when (action) {
            Intent.ACTION_SEND -> {
                val streamUri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                if (streamUri != null) {
                    PendingSharePayload(uris = listOf(streamUri))
                } else if (!text.isNullOrBlank()) {
                    PendingSharePayload(text = text)
                } else {
                    null
                }
            }

            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?.filterNotNull()
                    .orEmpty()
                if (uris.isNotEmpty()) PendingSharePayload(uris = uris) else null
            }

            else -> null
        } ?: return

        pendingShare.value = payload
        boundService.value?.let { flushPendingShareIfConnected(it) }
    }

    private fun flushPendingShareIfConnected(svc: TinySyncService) {
        if (!svc.client.isConnected()) return
        val payload = pendingShare.value ?: return
        pendingShare.value = null

        payload.text?.takeIf { it.isNotBlank() }?.let { text ->
            svc.client.sendClipboardText(text, source = "manual")
        }
        payload.uris.forEach { uri ->
            svc.client.uploadFile(uri, contentResolver)
        }
        Toast.makeText(this, "已开始发送分享内容", Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun TinySyncRootScreen(
    devicesFlow: StateFlow<List<DiscoveredPc>>,
    connectionState: ConnectionState,
    chatItemsFlow: StateFlow<List<ChatItem>>,
    transferProgressFlow: StateFlow<Map<String, Long>>,
    thermalFlow: StateFlow<ThermalState>,
    hasPendingShare: Boolean,
    thumbnailCache: LruCache<String, ImageBitmap>,
    onConnectPc: (DiscoveredPc, String?) -> Unit,
    onScanQrCode: () -> Unit,
    onDisconnect: () -> Unit,
    onSendText: (String) -> Unit,
    onPickFiles: () -> Unit,
    onDownloadFile: (String) -> Unit,
    onRetryUpload: (String) -> Unit,
    onThresholdChange: (Float) -> Unit,
    onManualResume: () -> Unit,
    onDismissPendingShare: () -> Unit,
) {
    var showThermalConfig by remember { mutableStateOf(false) }
    var showManualConnectDialog by remember { mutableStateOf(false) }

    Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF020617)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            // Top Bar
            TopHeaderBar(
                connectionState = connectionState,
                thermalFlow = thermalFlow,
                onOpenThermalConfig = { showThermalConfig = true },
                onDisconnect = onDisconnect,
            )

            Spacer(modifier = Modifier.height(10.dp))

            // Overheat Hard-Breaker Alert Banner (scoped thermal collection)
            OverheatBanner(
                thermalFlow = thermalFlow,
                onManualResume = onManualResume,
            )

            // Main Content: Seamless transition between Discovery and Session Chat Stream
            when (connectionState) {
                is ConnectionState.Connected -> {
                    SessionChatStream(
                        modifier = Modifier.weight(1f),
                        chatItemsFlow = chatItemsFlow,
                        transferProgressFlow = transferProgressFlow,
                        thumbnailCache = thumbnailCache,
                        onSendText = onSendText,
                        onPickFiles = onPickFiles,
                        onDownloadFile = onDownloadFile,
                        onRetryUpload = onRetryUpload,
                    )
                }

                else -> {
                    DiscoveryScreen(
                        modifier = Modifier.weight(1f),
                        devicesFlow = devicesFlow,
                        connectionState = connectionState,
                        hasPendingShare = hasPendingShare,
                        onConnectPc = { pc -> onConnectPc(pc, null) },
                        onScanQrCode = onScanQrCode,
                        onOpenManualConnect = { showManualConnectDialog = true },
                        onDismissPendingShare = onDismissPendingShare,
                    )
                }
            }
        }
    }

    if (showThermalConfig) {
        ThermalThresholdDialog(
            thermalFlow = thermalFlow,
            onDismiss = { showThermalConfig = false },
            onSave = {
                onThresholdChange(it)
                showThermalConfig = false
            },
        )
    }

    if (showManualConnectDialog) {
        ManualConnectDialog(
            onDismiss = { showManualConnectDialog = false },
            onConnect = { pc, token ->
                showManualConnectDialog = false
                onConnectPc(pc, token)
            },
        )
    }
}

@Composable
private fun TopHeaderBar(
    connectionState: ConnectionState,
    thermalFlow: StateFlow<ThermalState>,
    onOpenThermalConfig: () -> Unit,
    onDisconnect: () -> Unit,
) {
    val thermal by thermalFlow.collectAsState()
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            when (connectionState) {
                is ConnectionState.Connected -> {
                    Text(
                        text = connectionState.pc.deviceName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "已连接 · 短码 ${connectionState.sasCode}",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF86EFAC),
                    )
                }

                else -> {
                    Text(
                        text = "TinySync",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    )
                    Text(
                        text = "局域网文件与剪贴板助手",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF94A3B8),
                    )
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            AssistChip(
                onClick = onOpenThermalConfig,
                label = {
                    val tempStr = if (thermal.temperatureC > 0f) "${"%.1f".format(thermal.temperatureC)}°C" else "--.-°C"
                    Text(
                        text = "$tempStr / ${"%.0f".format(thermal.thresholdC)}°C",
                        color = if (thermal.isOverheatTripped) Color(0xFFFDA4AF) else Color(0xFF86EFAC),
                        style = MaterialTheme.typography.labelMedium,
                    )
                },
            )

            if (connectionState is ConnectionState.Connected) {
                Spacer(modifier = Modifier.width(6.dp))
                IconButton(onClick = onDisconnect) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "断开连接",
                        tint = Color(0xFFFDA4AF),
                    )
                }
            }
        }
    }
}

@Composable
private fun OverheatBanner(
    thermalFlow: StateFlow<ThermalState>,
    onManualResume: () -> Unit,
) {
    val thermal by thermalFlow.collectAsState()
    if (!thermal.isOverheatTripped) return

    Card(
        colors = CardDefaults.cardColors(containerColor = Color(0xFF4C0519)),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 10.dp),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = null,
                    tint = Color(0xFFFDA4AF),
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "Wi-Fi 过热硬熔断已触发",
                    color = Color(0xFFFDA4AF),
                    fontWeight = FontWeight.Bold,
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "当前温度 ${"%.1f".format(thermal.temperatureC)}°C，已自动暂停文件传输并保留断点。请待降温至 ${"%.1f".format(thermal.thresholdC - ThermalGuard.HYSTERESIS_C)}°C 以下后手动继续。",
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFFFECDD3),
            )
            Spacer(modifier = Modifier.height(8.dp))
            Button(
                onClick = onManualResume,
                enabled = thermal.canManualResume,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFFE11D48),
                    disabledContainerColor = Color(0xFF881337),
                ),
            ) {
                Text(
                    if (thermal.canManualResume) "温度已回落，手动继续传输" else "正在降温中...",
                    color = Color.White,
                )
            }
        }
    }
}

@Composable
private fun DiscoveryScreen(
    modifier: Modifier,
    devicesFlow: StateFlow<List<DiscoveredPc>>,
    connectionState: ConnectionState,
    hasPendingShare: Boolean,
    onConnectPc: (DiscoveredPc) -> Unit,
    onScanQrCode: () -> Unit,
    onOpenManualConnect: () -> Unit,
    onDismissPendingShare: () -> Unit,
) {
    val devices by devicesFlow.collectAsState()
    Column(modifier = modifier.fillMaxWidth()) {
        if (hasPendingShare) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "有待发送的系统分享内容，连接电脑后将自动发送",
                        color = Color(0xFF93C5FD),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onDismissPendingShare) {
                        Text("取消", color = Color(0xFF94A3B8))
                    }
                }
            }
        }

        if (connectionState is ConnectionState.Connecting) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0F172A)),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(22.dp),
                        strokeWidth = 2.5.dp,
                        color = Color(0xFF38BDF8),
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(
                            text = "正在连接 ${connectionState.pc.deviceName}...",
                            color = Color.White,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = connectionState.sasCode?.let { "安全短码：$it · 正在建立 WSS 通道" }
                                ?: "请在电脑端核对安全短码并点击「允许」",
                            color = Color(0xFF94A3B8),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        } else if (connectionState is ConnectionState.Error) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF3B0764)),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
            ) {
                Text(
                    text = connectionState.message,
                    color = Color(0xFFF5D0FE),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }

        // Prominent quick-connect actions: QR Scanner + Manual Connect
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = onScanQrCode,
                enabled = connectionState !is ConnectionState.Connecting,
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0284C7)),
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
            ) {
                Icon(
                    imageVector = AppIcons.QrCodeScanner,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "扫码连接",
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            OutlinedButton(
                onClick = onOpenManualConnect,
                enabled = connectionState !is ConnectionState.Connecting,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
            ) {
                Icon(AppIcons.Link, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("手动连接")
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        Text(
            text = "已发现的局域网电脑（UDP 45888）",
            style = MaterialTheme.typography.labelLarge,
            color = Color(0xFF94A3B8),
        )

        Spacer(modifier = Modifier.height(10.dp))

        if (devices.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(Color(0xFF0F172A), RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "正在搜索同局域网的 Windows 电脑...",
                        color = Color(0xFF94A3B8),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "也可点击上方「扫码连接」或「手动连接」直连电脑",
                        color = Color(0xFF64748B),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(devices, key = { it.deviceId }) { pc ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF0F172A)),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = pc.deviceName,
                                    color = Color.White,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${pc.ip}:${pc.port}",
                                    color = Color(0xFF94A3B8),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Button(
                                onClick = { onConnectPc(pc) },
                                enabled = connectionState !is ConnectionState.Connecting,
                            ) {
                                Text("连接")
                            }
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        val context = LocalContext.current
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .clickable { openRepoUrl(context) }
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = AppIcons.Link,
                contentDescription = null,
                tint = Color(0xFF64748B),
                modifier = Modifier.size(14.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = "GitHub · github.com/X1aoHei/TinySync",
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF64748B),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private const val REPO_URL = "https://github.com/X1aoHei/TinySync"

private fun openRepoUrl(context: Context) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(REPO_URL)).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching {
        context.startActivity(intent)
    }.onFailure {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("TinySync GitHub", REPO_URL))
        Toast.makeText(context, "已复制仓库地址：$REPO_URL", Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun SessionChatStream(
    modifier: Modifier,
    chatItemsFlow: StateFlow<List<ChatItem>>,
    transferProgressFlow: StateFlow<Map<String, Long>>,
    thumbnailCache: LruCache<String, ImageBitmap>,
    onSendText: (String) -> Unit,
    onPickFiles: () -> Unit,
    onDownloadFile: (String) -> Unit,
    onRetryUpload: (String) -> Unit,
) {
    val chatItems by chatItemsFlow.collectAsState()
    val listState = rememberLazyListState()

    LaunchedEffect(chatItems.size) {
        if (chatItems.isNotEmpty()) {
            listState.animateScrollToItem(chatItems.lastIndex)
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(vertical = 4.dp),
        ) {
            items(
                items = chatItems,
                key = { it.id },
                contentType = { it.kind },
            ) { item ->
                ChatItemRow(
                    item = item,
                    transferProgressFlow = transferProgressFlow,
                    thumbnailCache = thumbnailCache,
                    onDownloadFile = onDownloadFile,
                    onRetryUpload = onRetryUpload,
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        ChatInputBar(
            onPickFiles = onPickFiles,
            onSendText = onSendText,
        )
    }
}

@Composable
private fun ChatInputBar(
    onPickFiles: () -> Unit,
    onSendText: (String) -> Unit,
) {
    var inputText by remember { mutableStateOf("") }

    // Bottom Input Bar: File Picker + Text Input + Send
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFF0F172A), RoundedCornerShape(16.dp))
            .padding(horizontal = 6.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onPickFiles) {
            Icon(
                imageVector = AppIcons.AttachFile,
                contentDescription = "选择文件",
                tint = Color(0xFF38BDF8),
            )
        }

        OutlinedTextField(
            value = inputText,
            onValueChange = { inputText = it },
            placeholder = { Text("输入文本或粘贴链接发送给电脑...", style = MaterialTheme.typography.bodySmall) },
            modifier = Modifier.weight(1f),
            maxLines = 3,
            singleLine = false,
        )

        Spacer(modifier = Modifier.width(4.dp))

        IconButton(
            onClick = {
                val trimmed = inputText.trim()
                if (trimmed.isNotEmpty()) {
                    onSendText(trimmed)
                    inputText = ""
                }
            },
            enabled = inputText.isNotBlank(),
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.Send,
                contentDescription = "发送",
                tint = if (inputText.isNotBlank()) Color(0xFF818CF8) else Color(0xFF475569),
            )
        }
    }
}

@Composable
private fun ChatItemRow(
    item: ChatItem,
    transferProgressFlow: StateFlow<Map<String, Long>>,
    thumbnailCache: LruCache<String, ImageBitmap>,
    onDownloadFile: (String) -> Unit,
    onRetryUpload: (String) -> Unit,
) {
    val context = LocalContext.current

    if (item.kind == ChatItemKind.SYSTEM) {
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Text(
                text = item.text.orEmpty(),
                style = MaterialTheme.typography.labelSmall,
                color = Color(0xFF94A3B8),
                modifier = Modifier
                    .background(Color(0xFF0F172A), RoundedCornerShape(999.dp))
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            )
        }
        return
    }

    val isOutgoing = item.direction == ChatDirection.OUTGOING
    val align = if (isOutgoing) Alignment.CenterEnd else Alignment.CenterStart

    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = align) {
        when (item.kind) {
            ChatItemKind.TEXT -> {
                val bgColor = if (isOutgoing) Color(0xFF312E81) else Color(0xFF1E293B)
                Card(
                    colors = CardDefaults.cardColors(containerColor = bgColor),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.widthIn(max = 300.dp),
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = item.text.orEmpty(),
                            color = Color.White,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = formatTime(item.timestamp),
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF94A3B8),
                            )
                            Icon(
                                imageVector = AppIcons.ContentCopy,
                                contentDescription = "复制",
                                tint = Color(0xFF94A3B8),
                                modifier = Modifier
                                    .size(16.dp)
                                    .clickable {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        cm.setPrimaryClip(ClipData.newPlainText("TinySync", item.text.orEmpty()))
                                        Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
                                    },
                            )
                        }
                    }
                }
            }

            ChatItemKind.FILE, ChatItemKind.IMAGE -> {
                FileTransferCard(
                    item = item,
                    isOutgoing = isOutgoing,
                    transferProgressFlow = transferProgressFlow,
                    thumbnailCache = thumbnailCache,
                    onDownloadFile = onDownloadFile,
                    onRetryUpload = onRetryUpload,
                )
            }

            ChatItemKind.SYSTEM -> Unit
        }
    }
}

@Composable
private fun FileTransferCard(
    item: ChatItem,
    isOutgoing: Boolean,
    transferProgressFlow: StateFlow<Map<String, Long>>,
    thumbnailCache: LruCache<String, ImageBitmap>,
    onDownloadFile: (String) -> Unit,
    onRetryUpload: (String) -> Unit,
) {
    val context = LocalContext.current
    val state = item.transferState ?: TransferState.OFFERED
    val liveProgressBytes by remember(item.fileId, transferProgressFlow) {
        transferProgressFlow.map { map -> item.fileId?.let { map[it] } }.distinctUntilChanged()
    }.collectAsState(initial = null)
    val transferredBytes = liveProgressBytes ?: item.transferredBytes
    val total = item.fileSize ?: 0L
    val progress = if (total > 0L) (transferredBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
    val isImage = item.kind == ChatItemKind.IMAGE
    val bgColor = if (isOutgoing) Color(0xFF1E1B4B) else Color(0xFF0F172A)

    var showFullscreenPreview by remember(item.id) { mutableStateOf(false) }

    val resolvedMediaPath = if (isImage) (item.previewLocalPath ?: item.localFilePath ?: item.sourceUri) else null
    val imageBitmap: ImageBitmap? = if (!resolvedMediaPath.isNullOrBlank()) {
        val loaded by produceState<ImageBitmap?>(
            initialValue = thumbnailCache.get(resolvedMediaPath),
            key1 = resolvedMediaPath,
        ) {
            val cached = thumbnailCache.get(resolvedMediaPath)
            if (cached != null) {
                value = cached
                return@produceState
            }
            val decoded = withContext(Dispatchers.IO) {
                decodeSampledImageBitmapFromPath(
                    context = context,
                    pathOrUri = resolvedMediaPath,
                    maxDim = 512,
                )
            }
            if (decoded != null) {
                thumbnailCache.put(resolvedMediaPath, decoded)
            }
            value = decoded
        }
        loaded
    } else {
        null
    }

    val canDownloadImage = !isOutgoing &&
        isImage &&
        item.fileId != null &&
        (state == TransferState.PREVIEW_READY || state == TransferState.OFFERED || state == TransferState.ERROR)

    val canTapDownloadFile = !isOutgoing &&
        !isImage &&
        item.fileId != null &&
        (state == TransferState.OFFERED || state == TransferState.ERROR)

    val canTapRetryUpload = isOutgoing &&
        item.fileId != null &&
        state == TransferState.ERROR

    Card(
        colors = CardDefaults.cardColors(containerColor = bgColor),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .widthIn(min = 240.dp, max = 310.dp)
            .then(
                if (canTapDownloadFile) Modifier.clickable { onDownloadFile(item.fileId!!) }
                else if (canTapRetryUpload) Modifier.clickable { onRetryUpload(item.fileId!!) }
                else Modifier
            ),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            if (isImage) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier
                            .background(Color(0xFF0C4A6E), RoundedCornerShape(999.dp))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = AppIcons.Image,
                            contentDescription = null,
                            tint = Color(0xFF7DD3FC),
                            modifier = Modifier.size(13.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = if (isOutgoing) "图片" else "图片预览",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFFBAE6FD),
                        )
                    }
                    Text(
                        text = formatTime(item.timestamp),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF94A3B8),
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))

                if (imageBitmap != null) {
                    Image(
                        bitmap = imageBitmap!!,
                        contentDescription = item.fileName ?: "图片预览",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 120.dp, max = 220.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { showFullscreenPreview = true },
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = if (isImage) AppIcons.Image else AppIcons.Description,
                    contentDescription = null,
                    tint = Color(0xFF38BDF8),
                    modifier = Modifier.size(28.dp),
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.fileName ?: if (isImage) "剪贴板截图" else "未知文件",
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = buildString {
                            append(if (total > 0) formatBytes(total) else "大小未知")
                            append(" · ")
                            append(transferStateLabel(state, progress))
                        },
                        color = transferStateColor(state),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            if (state == TransferState.DOWNLOADING || state == TransferState.UPLOADING || state == TransferState.PAUSED_OVERHEAT) {
                Spacer(modifier = Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth(),
                    color = if (state == TransferState.PAUSED_OVERHEAT) Color(0xFFF43F5E) else Color(0xFF38BDF8),
                    trackColor = Color(0xFF334155),
                )
                Spacer(modifier = Modifier.height(2.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "${formatBytes(transferredBytes)} / ${formatBytes(total)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF94A3B8),
                    )
                    Text(
                        text = "${(progress * 100).toInt()}%",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (state == TransferState.PAUSED_OVERHEAT) Color(0xFFFDA4AF) else Color(0xFF7DD3FC),
                    )
                }
            }

            if (canDownloadImage) {
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = { onDownloadFile(item.fileId!!) },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0284C7)),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(vertical = 6.dp),
                ) {
                    Icon(
                        imageVector = AppIcons.Download,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (state == TransferState.ERROR) "重试下载保存到相册" else "下载保存到相册",
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            } else if (canTapDownloadFile) {
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { onDownloadFile(item.fileId!!) },
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(vertical = 4.dp),
                ) {
                    Icon(AppIcons.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (state == TransferState.ERROR) "断点重试下载" else "点击开始下载")
                }
            } else if (canTapRetryUpload) {
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { onRetryUpload(item.fileId!!) },
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(vertical = 4.dp),
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("断点重试上传")
                }
            }

            if (!item.errorMessage.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = item.errorMessage,
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFFDA4AF),
                )
            }

            if (state == TransferState.COMPLETED && !item.localFilePath.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF052E16), RoundedCornerShape(8.dp))
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Default.CheckCircle,
                        contentDescription = null,
                        tint = Color(0xFF4ADE80),
                        modifier = Modifier.size(14.dp),
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = if (isImage) {
                            "已保存：Pictures/TinySync/${item.fileName.orEmpty()}"
                        } else {
                            "已保存：Downloads/TinySync/${item.fileName.orEmpty()}"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF86EFAC),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }

    if (showFullscreenPreview && imageBitmap != null) {
        val fullscreenBitmap by produceState<ImageBitmap?>(
            initialValue = imageBitmap,
            key1 = resolvedMediaPath,
        ) {
            if (resolvedMediaPath.isNullOrBlank()) return@produceState
            val highRes = withContext(Dispatchers.IO) {
                decodeSampledImageBitmapFromPath(
                    context = context,
                    pathOrUri = resolvedMediaPath,
                    maxDim = 1280,
                )
            }
            if (highRes != null) {
                value = highRes
            }
        }
        Dialog(
            onDismissRequest = { showFullscreenPreview = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.94f))
                    .clickable { showFullscreenPreview = false },
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = fullscreenBitmap ?: imageBitmap!!,
                    contentDescription = item.fileName ?: "全屏图片预览",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                )
                IconButton(
                    onClick = { showFullscreenPreview = false },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .statusBarsPadding()
                        .padding(12.dp)
                        .background(Color(0x88000000), RoundedCornerShape(999.dp)),
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "关闭预览",
                        tint = Color.White,
                    )
                }
            }
        }
    }
}

private fun decodeSampledImageBitmapFromPath(
    context: Context,
    pathOrUri: String,
    maxDim: Int,
): ImageBitmap? {
    val isContentUri = pathOrUri.startsWith("content://", ignoreCase = true)
    return decodeSampledImageBitmap(
        context = context,
        localPath = if (isContentUri) null else pathOrUri,
        contentUriStr = if (isContentUri) pathOrUri else null,
        maxDim = maxDim,
    )
}

private fun decodeSampledImageBitmap(
    context: Context,
    localPath: String?,
    contentUriStr: String?,
    maxDim: Int = 512,
): ImageBitmap? {
    fun calculateInSampleSize(width: Int, height: Int): Int {
        if (width <= 0 || height <= 0) return 1
        var sampleSize = 1
        while (width / sampleSize > maxDim || height / sampleSize > maxDim) {
            sampleSize *= 2
        }
        return sampleSize
    }

    if (!localPath.isNullOrBlank()) {
        val file = File(localPath)
        if (file.exists()) {
            return runCatching {
                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(localPath, boundsOpts)
                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = calculateInSampleSize(boundsOpts.outWidth, boundsOpts.outHeight)
                }
                BitmapFactory.decodeFile(localPath, decodeOpts)?.asImageBitmap()
            }.getOrNull()
        }
    }

    if (!contentUriStr.isNullOrBlank()) {
        return runCatching {
            val uri = Uri.parse(contentUriStr)
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, boundsOpts)
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(boundsOpts.outWidth, boundsOpts.outHeight)
            }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)?.asImageBitmap()
            }
        }.getOrNull()
    }

    return null
}

@Composable
private fun ThermalThresholdDialog(
    thermalFlow: StateFlow<ThermalState>,
    onDismiss: () -> Unit,
    onSave: (Float) -> Unit,
) {
    val thermal by thermalFlow.collectAsState()
    var sliderVal by remember { mutableFloatStateOf(thermal.thresholdC) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Wi-Fi 过热硬熔断阈值") },
        text = {
            Column {
                Text("达到该温度将立即中断文件传输：${"%.0f".format(sliderVal)}°C")
                Spacer(modifier = Modifier.height(8.dp))
                Slider(
                    value = sliderVal,
                    onValueChange = { sliderVal = it },
                    valueRange = ThermalGuard.MIN_THRESHOLD_C..ThermalGuard.MAX_THRESHOLD_C,
                    steps = 6,
                )
                Text(
                    text = "可调范围 38°C ~ 45°C，降温 2°C 后支持手动断点续传。",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF94A3B8),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(sliderVal) }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun ManualConnectDialog(
    onDismiss: () -> Unit,
    onConnect: (DiscoveredPc, String?) -> Unit,
) {
    var qrInput by remember { mutableStateOf("") }
    var ipPortInput by remember { mutableStateOf("") }
    var fingerprintInput by remember { mutableStateOf("") }
    var tokenInput by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("手动连接 / 粘贴二维码 URI") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = qrInput,
                    onValueChange = {
                        qrInput = it
                        errorMsg = null
                    },
                    label = { Text("二维码 URI（优先）") },
                    placeholder = { Text("tinysync://connect?ip=...&port=...&fp=SHA256:...") },
                    singleLine = true,
                )

                Text(
                    text = "— 或手动填写 —",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF94A3B8),
                )

                OutlinedTextField(
                    value = ipPortInput,
                    onValueChange = {
                        ipPortInput = it
                        errorMsg = null
                    },
                    label = { Text("IP:Port") },
                    placeholder = { Text("192.168.1.10:45889") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = fingerprintInput,
                    onValueChange = {
                        fingerprintInput = it
                        errorMsg = null
                    },
                    label = { Text("证书指纹 (SHA256:...)") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = tokenInput,
                    onValueChange = { tokenInput = it },
                    label = { Text("一次性 Token（可选）") },
                    singleLine = true,
                )

                if (errorMsg != null) {
                    Text(
                        text = errorMsg!!,
                        color = Color(0xFFFDA4AF),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val trimmedQr = qrInput.trim()
                if (trimmedQr.isNotEmpty()) {
                    val parsed = parseQrConnectPayload(trimmedQr)
                    if (parsed != null) {
                        onConnect(parsed.first, parsed.second)
                    } else {
                        errorMsg = "无法解析二维码 URI，请确认包含 ip 与 fp 参数"
                    }
                    return@TextButton
                }

                val parts = ipPortInput.trim().split(":")
                val ip = parts.getOrNull(0)?.trim().orEmpty()
                val port = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: DEFAULT_HTTPS_PORT
                val fp = fingerprintInput.trim()
                if (ip.isEmpty() || fp.isEmpty()) {
                    errorMsg = "请输入有效的 IP 与 SHA256 证书指纹"
                    return@TextButton
                }
                val pc = DiscoveredPc(
                    ip = ip,
                    port = port,
                    deviceId = "manual-$ip-$port",
                    deviceName = "Windows PC ($ip)",
                    certFingerprint = fp,
                )
                onConnect(pc, tokenInput.trim().takeIf { it.isNotEmpty() })
            }) { Text("连接") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

private fun transferStateLabel(state: TransferState, progress: Float): String = when (state) {
    TransferState.OFFERED -> "等待下载"
    TransferState.PREVIEW_READY -> "仅预览 · 未保存到本地"
    TransferState.DOWNLOADING -> "下载中 ${(progress * 100).toInt()}%"
    TransferState.UPLOADING -> "上传中 ${(progress * 100).toInt()}%"
    TransferState.PAUSED_USER -> "已暂停"
    TransferState.PAUSED_OVERHEAT -> "过热硬熔断已暂停"
    TransferState.COMPLETED -> "已完成"
    TransferState.CANCELLED -> "已取消"
    TransferState.ERROR -> "传输中断"
}

private fun transferStateColor(state: TransferState): Color = when (state) {
    TransferState.COMPLETED -> Color(0xFF86EFAC)
    TransferState.PAUSED_OVERHEAT, TransferState.ERROR -> Color(0xFFFDA4AF)
    TransferState.PREVIEW_READY, TransferState.DOWNLOADING, TransferState.UPLOADING -> Color(0xFF7DD3FC)
    else -> Color(0xFF94A3B8)
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return "${"%.1f".format(kb)} KB"
    val mb = kb / 1024.0
    if (mb < 1024.0) return "${"%.1f".format(mb)} MB"
    val gb = mb / 1024.0
    return "${"%.2f".format(gb)} GB"
}

private fun formatTime(timestampMs: Long): String {
    return Instant.ofEpochMilli(timestampMs)
        .atZone(ZoneId.systemDefault())
        .format(TIME_FORMATTER)
}
