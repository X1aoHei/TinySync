package com.tinysync.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.tinysync.network.ConnectionState
import com.tinysync.network.TinySyncClient
import com.tinysync.thermal.ThermalGuard
import com.tinysync.thermal.ThermalState
import com.tinysync.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Foreground Service (`dataSync`) that owns the active [TinySyncClient] and [ThermalGuard]
 * so WSS control connections and resumable HTTPS file transfers survive backgrounding.
 *
 * Displays a persistent notification with live connection status + battery temperature
 * and two quick actions: 「发送剪贴板」 and 「断开」.
 */
class TinySyncService : Service() {

    companion object {
        const val ACTION_START = "com.tinysync.action.START"
        const val ACTION_DISCONNECT = "com.tinysync.action.DISCONNECT"
        const val ACTION_SEND_CLIPBOARD = "com.tinysync.action.SEND_CLIPBOARD"
        const val EXTRA_CLIPBOARD_TEXT = "extra_clipboard_text"

        private const val CHANNEL_SESSION = "tinysync_session"
        private const val CHANNEL_OVERHEAT = "tinysync_overheat"
        private const val NOTIFICATION_ID = 1001
        private const val OVERHEAT_NOTIFICATION_ID = 1002
        private const val TEMP_NOTIFY_THROTTLE_MS = 5_000L

        @Volatile
        var activeInstance: TinySyncService? = null
            private set

        fun start(context: Context) {
            val intent = Intent(context, TinySyncService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun sendClipboardText(context: Context, text: String): Boolean {
            val instance = activeInstance
            if (instance != null && instance.client.isConnected()) {
                return instance.client.sendClipboardText(text, source = "manual")
            }
            return false
        }
    }

    inner class LocalBinder : Binder() {
        fun getService(): TinySyncService = this@TinySyncService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    lateinit var thermalGuard: ThermalGuard
        private set

    lateinit var client: TinySyncClient
        private set

    private var isForegroundStarted = false

    private val notificationManager: NotificationManager by lazy {
        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }

    private val openAppPendingIntent: PendingIntent by lazy {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private val sendClipboardPendingIntent: PendingIntent by lazy {
        val sendClipboardIntent = Intent(this, ClipboardProxyActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        PendingIntent.getActivity(
            this,
            1,
            sendClipboardIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private val disconnectPendingIntent: PendingIntent by lazy {
        val disconnectIntent = Intent(this, TinySyncService::class.java).apply {
            action = ACTION_DISCONNECT
        }
        PendingIntent.getService(
            this,
            2,
            disconnectIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        createNotificationChannels()

        thermalGuard = ThermalGuard(this) { trippedState ->
            client.onOverheatHardTrip(trippedState)
            postOverheatAlertNotification(trippedState)
        }

        client = TinySyncClient(
            context = applicationContext,
            scope = serviceScope,
            isOverheatTripped = { thermalGuard.state.value.isOverheatTripped },
        )

        thermalGuard.start()
        observeNotificationUpdates()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                client.disconnect(sendClose = true)
                cancelOverheatNotification()
                demoteFromForeground()
                return START_NOT_STICKY
            }

            ACTION_SEND_CLIPBOARD -> {
                val text = intent.getStringExtra(EXTRA_CLIPBOARD_TEXT)
                if (!text.isNullOrBlank()) {
                    client.sendClipboardText(text, source = "manual")
                }
            }

            ACTION_START -> {
                val conn = client.connectionState.value
                if (conn is ConnectionState.Connecting || conn is ConnectionState.Connected) {
                    ensureForeground()
                } else {
                    // Satisfy startForegroundService() contract if state flipped before onStartCommand ran
                    ensureForeground()
                    demoteFromForeground()
                    return START_NOT_STICKY
                }
            }
        }

        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        client.disconnect(sendClose = true)
        cancelOverheatNotification()
        demoteFromForeground()
    }

    override fun onDestroy() {
        activeInstance = null
        cancelOverheatNotification()
        client.shutdown()
        thermalGuard.stop()
        serviceScope.cancel()
        super.onDestroy()
    }

    fun manualResumeOverheat(): Boolean {
        val resumed = thermalGuard.manualResumeIfSafe()
        if (resumed) {
            cancelOverheatNotification()
            client.resumeOverheatPausedTransfers()
        }
        return resumed
    }

    private fun observeNotificationUpdates() {
        serviceScope.launch {
            var lastConnKey: String? = null
            var lastTripped: Boolean? = null
            var prevOverheatTripped = false
            var lastNotifiedHalfDeg: Int? = null
            var lastNotifyElapsedMs = 0L

            combine(client.connectionState, thermalGuard.state) { conn, thermal ->
                conn to thermal
            }.collect { (conn, thermal) ->
                if (prevOverheatTripped && !thermal.isOverheatTripped) {
                    cancelOverheatNotification()
                }
                prevOverheatTripped = thermal.isOverheatTripped

                val shouldRunForeground = conn is ConnectionState.Connecting || conn is ConnectionState.Connected
                if (shouldRunForeground) {
                    promoteToForeground()
                } else {
                    if (isForegroundStarted) {
                        demoteFromForeground()
                    }
                    lastConnKey = null
                    lastTripped = null
                    lastNotifiedHalfDeg = null
                    lastNotifyElapsedMs = 0L
                    return@collect
                }

                val connKey = when (conn) {
                    is ConnectionState.Connected -> "connected:${conn.pc.deviceName}"
                    is ConnectionState.Connecting -> "connecting:${conn.pc.deviceName}"
                    is ConnectionState.Error -> "error"
                    ConnectionState.Disconnected -> "disconnected"
                }
                val halfDeg = (thermal.temperatureC * 2f).roundToInt()
                val now = SystemClock.elapsedRealtime()

                val stateChanged = connKey != lastConnKey || thermal.isOverheatTripped != lastTripped
                val tempChangedEnough = halfDeg != lastNotifiedHalfDeg &&
                    (now - lastNotifyElapsedMs) >= TEMP_NOTIFY_THROTTLE_MS

                if (stateChanged || tempChangedEnough) {
                    lastConnKey = connKey
                    lastTripped = thermal.isOverheatTripped
                    lastNotifiedHalfDeg = halfDeg
                    lastNotifyElapsedMs = now

                    notificationManager.notify(
                        NOTIFICATION_ID,
                        buildSessionNotification(formatStatusLine(conn, thermal)),
                    )
                }
            }
        }
    }

    private fun promoteToForeground() {
        if (isForegroundStarted) return
        val startIntent = Intent(this, TinySyncService::class.java).apply {
            action = ACTION_START
        }
        runCatching {
            ContextCompat.startForegroundService(this, startIntent)
        }.onFailure {
            runCatching { startService(startIntent) }
        }
        ensureForeground()
    }

    private fun demoteFromForeground() {
        if (isForegroundStarted) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            isForegroundStarted = false
        }
        stopSelf()
    }

    private fun ensureForeground() {
        if (isForegroundStarted) return
        val statusLine = formatStatusLine(client.connectionState.value, thermalGuard.state.value)
        val notification = buildSessionNotification(statusLine)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        isForegroundStarted = true
    }

    private fun formatStatusLine(conn: ConnectionState, thermal: ThermalState): String {
        val tempText = if (thermal.temperatureC > 0f) {
            "${"%.1f".format(thermal.temperatureC)}°C"
        } else {
            "--.-°C"
        }
        val overheatSuffix = if (thermal.isOverheatTripped) " · 过热已暂停" else ""
        return when (conn) {
            is ConnectionState.Connected -> "已连接 ${conn.pc.deviceName} · $tempText$overheatSuffix"
            is ConnectionState.Connecting -> "正在连接 ${conn.pc.deviceName}... · $tempText"
            is ConnectionState.Error -> "连接异常 · $tempText"
            ConnectionState.Disconnected -> "局域网待机中 · $tempText"
        }
    }

    private fun buildSessionNotification(statusLine: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_SESSION)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("TinySync")
            .setContentText(statusLine)
            .setContentIntent(openAppPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_menu_send, "发送剪贴板", sendClipboardPendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "断开", disconnectPendingIntent)
            .build()
    }

    private fun postOverheatAlertNotification(state: ThermalState) {
        val coolTarget = state.thresholdC - ThermalGuard.HYSTERESIS_C
        val body = "设备温度达到 ${"%.1f".format(state.temperatureC)}°C，为保护 Wi-Fi 硬件已自动暂停文件传输，请待降温至 ${"%.1f".format(coolTarget)}°C 以下后手动继续。"

        val alert = NotificationCompat.Builder(this, CHANNEL_OVERHEAT)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("Wi-Fi 过热硬熔断已触发")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openAppPendingIntent)
            .setAutoCancel(true)
            .build()

        notificationManager.notify(OVERHEAT_NOTIFICATION_ID, alert)
    }

    private fun cancelOverheatNotification() {
        notificationManager.cancel(OVERHEAT_NOTIFICATION_ID)
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val sessionChannel = NotificationChannel(
                CHANNEL_SESSION,
                "TinySync 连接状态",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "常驻显示局域网连接状态与机身温度"
                setShowBadge(false)
            }
            val overheatChannel = NotificationChannel(
                CHANNEL_OVERHEAT,
                "Wi-Fi 过热硬熔断告警",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "设备触发过热保护暂停传输时的强提醒"
            }
            notificationManager.createNotificationChannel(sessionChannel)
            notificationManager.createNotificationChannel(overheatChannel)
        }
    }
}
