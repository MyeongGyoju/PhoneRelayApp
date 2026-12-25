package com.phonerelay.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.util.concurrent.atomic.AtomicLong

class RelayService : Service() {

    companion object {
        const val ACTION_START = "com.phonerelay.app.START"
        const val ACTION_STOP = "com.phonerelay.app.STOP"
        const val ACTION_RESET_NETWORK = "com.phonerelay.app.RESET_NETWORK"
        const val ACTION_SET_PREFER_CELLULAR = "com.phonerelay.app.SET_PREFER_CELLULAR"

        const val EXTRA_PORT = "extra_port"
        const val EXTRA_PREFER_CELLULAR = "extra_prefer_cellular"

        private const val PREFS_NAME = "phone_relay_prefs"
        private const val KEY_PORT = "port"
        private const val KEY_PREFER_CELLULAR = "prefer_cellular"
        private const val KEY_DESIRED_RUNNING = "desired_running"

        private const val CHANNEL_ID = "phone_relay_channel_v7_nio"
        private const val NOTIFICATION_ID = 1080

        @Volatile
        var currentServer: RelayServer? = null
            private set

        @Volatile
        var currentCellularNetwork: Network? = null
            private set

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var activePort: Int = 1080
            private set

        @Volatile
        var activePreferCellular: Boolean = true
            private set

        @Volatile
        var lastStatusMessage: String = "대기 중 (무로그 Zero-Log 엔진)"
            private set

        @Volatile
        var cellularLostDuringRun: Boolean = false
            private set

        val networkChangeSeq = AtomicLong(0)
        val statusVersion = AtomicLong(0)

        fun setStatusMessage(msg: String) {
            lastStatusMessage = msg
            statusVersion.incrementAndGet()
        }

        fun loadSavedPort(context: Context): Int {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getInt(KEY_PORT, 1080).coerceIn(1, 65535)
        }

        fun loadSavedPreferCellular(context: Context): Boolean {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getBoolean(KEY_PREFER_CELLULAR, true)
        }

        fun saveSettings(context: Context, port: Int, preferCellular: Boolean) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_PORT, port.coerceIn(1, 65535))
                .putBoolean(KEY_PREFER_CELLULAR, preferCellular)
                .apply()
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var connectivityManager: ConnectivityManager? = null
    private var cellularCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        activePort = loadSavedPort(this)
        activePreferCellular = loadSavedPreferCellular(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_DESIRED_RUNNING, false)
                    .apply()
                stopRelay()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESET_NETWORK -> {
                currentServer?.resetNetworkState()
                unregisterCellularNetwork()
                if (activePreferCellular) {
                    registerCellularNetwork()
                }
                networkChangeSeq.incrementAndGet()
                updateNotification("포트 $activePort 가동 중 · 네트워크 재연결")
            }
            ACTION_SET_PREFER_CELLULAR -> {
                val prefer = intent.getBooleanExtra(EXTRA_PREFER_CELLULAR, true)
                activePreferCellular = prefer
                saveSettings(this, activePort, prefer)
                if (prefer) {
                    registerCellularNetwork()
                    setStatusMessage("LTE/5G 전용 바인딩 활성화")
                } else {
                    unregisterCellularNetwork()
                    setStatusMessage("시스템 기본 라우팅 사용 중")
                }
                currentServer?.resetNetworkState()
                networkChangeSeq.incrementAndGet()
            }
            ACTION_START -> {
                val port = intent.getIntExtra(EXTRA_PORT, activePort).coerceIn(1, 65535)
                val prefer = intent.getBooleanExtra(EXTRA_PREFER_CELLULAR, activePreferCellular)
                activePort = port
                activePreferCellular = prefer
                saveSettings(this, port, prefer)
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_DESIRED_RUNNING, true)
                    .apply()
                startRelay(port)
            }
            null -> {
                // 시스템이 START_STICKY로 재시작한 경우 저장된 설정 복원
                val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val desired = prefs.getBoolean(KEY_DESIRED_RUNNING, false)
                activePort = loadSavedPort(this)
                activePreferCellular = loadSavedPreferCellular(this)
                if (desired && !isRunning) {
                    startRelay(activePort)
                } else if (!desired && !isRunning) {
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val desired = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_DESIRED_RUNNING, false)
        if (isRunning && desired) {
            try {
                val restart = Intent(applicationContext, RelayService::class.java).apply {
                    action = ACTION_START
                    putExtra(EXTRA_PORT, activePort)
                    putExtra(EXTRA_PREFER_CELLULAR, activePreferCellular)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(restart)
                } else {
                    startService(restart)
                }
            } catch (_: Throwable) {
                // Android 12+ 백그라운드 제한 예외 방어
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun startRelay(port: Int) {
        if (isRunning) {
            updateNotification("포트 $port 가동 중 (epoll · 최대 ${RelayServer.MAX_CONNECTIONS})")
            return
        }

        val notif = buildNotification("포트 $port 가동 준비 중...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }

        acquireWakeLock()

        if (activePreferCellular) {
            registerCellularNetwork()
        } else {
            unregisterCellularNetwork()
        }

        val server = RelayServer(
            port = port,
            preferCellularProvider = { activePreferCellular },
            networkProvider = { if (activePreferCellular) currentCellularNetwork else null },
            onStatusEvent = { msg -> setStatusMessage(msg) }
        )

        try {
            server.start()
            currentServer = server
            isRunning = true
            cellularLostDuringRun = false
            updateNotification("포트 $port 가동 중 (SOCKS5 / HTTPS / HTTP)")
            setStatusMessage("v7.0 NIO(epoll) 엔진 가동 · 포트 $port")
        } catch (e: Throwable) {
            setStatusMessage("시작 실패: ${e.message ?: "포트 충돌 또는 권한 오류"}")
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_DESIRED_RUNNING, false)
                .apply()
            stopRelay()
            stopSelf()
        }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "PhoneRelay::EpollRelayWakeLock"
                ).apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire()
            }
        } catch (_: Throwable) {
        }
    }

    private fun registerCellularNetwork() {
        if (cellularCallback != null) return
        try {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()

            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val wasLost = cellularLostDuringRun
                    currentCellularNetwork = network
                    cellularLostDuringRun = false
                    if (wasLost) {
                        // 데이터 재연결(아이피 변경) 직후 DNS/좀비 세션 자동 정리
                        currentServer?.resetNetworkState()
                        setStatusMessage("모바일 데이터 재연결 완료 · 새 IP 확인 중")
                    } else {
                        setStatusMessage("LTE/5G 망 바인딩 완료")
                    }
                    networkChangeSeq.incrementAndGet()
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    if (currentCellularNetwork == network) {
                        networkChangeSeq.incrementAndGet()
                    }
                }

                override fun onLost(network: Network) {
                    if (currentCellularNetwork == network) {
                        currentCellularNetwork = null
                        cellularLostDuringRun = true
                        setStatusMessage("모바일 데이터 연결 대기 중...")
                        networkChangeSeq.incrementAndGet()
                    }
                }
            }
            cellularCallback = callback
            connectivityManager?.requestNetwork(req, callback)
        } catch (e: Throwable) {
            setStatusMessage("모바일망 요청 실패: ${e.message}")
        }
    }

    private fun unregisterCellularNetwork() {
        cellularCallback?.let {
            try {
                connectivityManager?.unregisterNetworkCallback(it)
            } catch (_: Throwable) {
            }
        }
        cellularCallback = null
        currentCellularNetwork = null
    }

    private fun stopRelay() {
        isRunning = false
        currentServer?.stop()
        currentServer = null
        unregisterCellularNetwork()

        wakeLock?.let {
            try {
                if (it.isHeld) it.release()
            } catch (_: Throwable) {
            }
        }
        wakeLock = null

        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        setStatusMessage("중지됨")
    }

    private fun updateNotification(text: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, buildNotification(text))
        } catch (_: Throwable) {
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "PhoneRelay v7.0 중계 엔진",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "SOCKS5 / HTTP 네트워크 중계 포그라운드 서비스"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingOpen = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, RelayService::class.java).apply {
            action = ACTION_STOP
        }
        val pendingStop = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("PhoneRelay v7.0")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentIntent(pendingOpen)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "정지", pendingStop)
            .build()
    }

    override fun onDestroy() {
        stopRelay()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
