package com.easycolab.tv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class EasyColabTvService : Service() {

    companion object {
        const val ACTION_START = "com.easycolab.tv.action.START"
        const val ACTION_RESTART_PORT = "com.easycolab.tv.action.RESTART_PORT"
        const val ACTION_STOP = "com.easycolab.tv.action.STOP"
        private const val CHANNEL_ID = "easycolab_tv_service"
        private const val NOTIFICATION_ID = 4108

        fun start(context: Context, port: Int = -1) {
            val intent = Intent(context, EasyColabTvService::class.java).apply {
                action = ACTION_START
                if (port in 1024..65535) putExtra("port", port)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun restartWithPort(context: Context, port: Int) {
            val intent = Intent(context, EasyColabTvService::class.java).apply {
                action = ACTION_RESTART_PORT
                putExtra("port", port)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, EasyColabTvService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lockSync = Any()
    private var observerJob: Job? = null
    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopServiceAndServer()
            return START_NOT_STICKY
        }

        val requestedPort = intent?.getIntExtra("port", -1) ?: -1
        val displayPort = requestedPort.takeIf { it in 1024..65535 }
            ?: TvPanelPortConfig.loadPreferredPort(applicationContext)
        val initialNotif = buildNotification(TvPanelUiState(serverRunning = true), displayPort)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, initialNotif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, initialNotif)
        }

        acquireLocks()

        serviceScope.launch {
            val started = runCatching {
                TvPanelServerHost.ensureStarted(
                    applicationContext,
                    requestedPort,
                    forceRebind = intent?.action == ACTION_RESTART_PORT
                )
            }
            if (started.isFailure) {
                Log.e("EasyColabTvService", "Could not start the local panel server.", started.exceptionOrNull())
                stopServiceAndServer()
                return@launch
            }
            val actualPort = started.getOrDefault(TvPanelServerHost.activePort)
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, buildNotification(TvPanelServerHost.uiState().value, actualPort))
            observeStateForNotification()
        }

        return START_STICKY
    }

    override fun onTimeout(startId: Int) {
        stopServiceAndServer()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopServiceAndServer()
    }

    override fun onDestroy() {
        observerJob?.cancel()
        TvPanelServerHost.stop(applicationContext)
        releaseLocks()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireLocks() {
        synchronized(lockSync) {
            runCatching {
                if (cpuWakeLock == null) {
                    val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    cpuWakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EasyColab:TvWake")?.apply {
                        setReferenceCounted(false)
                    }
                }
                if (cpuWakeLock?.isHeld == false) cpuWakeLock?.acquire()
            }

            runCatching {
                if (wifiLock == null) {
                    val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    @Suppress("DEPRECATION")
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wifiLock = wm?.createWifiLock(mode, "EasyColab:TvWifi")?.apply {
                        setReferenceCounted(false)
                    }
                }
                if (wifiLock?.isHeld == false) wifiLock?.acquire()
            }
        }
    }

    private fun releaseLocks() {
        synchronized(lockSync) {
            runCatching { if (cpuWakeLock?.isHeld == true) cpuWakeLock?.release() }
            cpuWakeLock = null
            runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
            wifiLock = null
        }
    }

    private fun observeStateForNotification() {
        observerJob?.cancel()
        observerJob = serviceScope.launch {
            TvPanelServerHost.uiState().collectLatest { st ->
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIFICATION_ID, buildNotification(st, TvPanelServerHost.activePort))
            }
        }
    }

    private fun stopServiceAndServer() {
        observerJob?.cancel()
        TvPanelServerHost.stop(applicationContext)
        releaseLocks()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildNotification(st: TvPanelUiState, port: Int): Notification {
        val url = TvNetworkUtils.primaryPanelUrl(port)
        val statusText = when {
            st.waking -> "Starting Colab runtime…"
            st.connected -> "Connected: ${st.gpu.ifEmpty { "Colab" }} · $url"
            else -> "Panel available: $url"
        }

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, EasyColabTvService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            "Durdur",
            stopPending
        ).build()

        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("EasyColab TV Panel Sunucusu")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(stopAction)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "EasyColab TV Sunucu",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps the local LAN panel server running in the background."
            setShowBadge(false)
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
    }
}
