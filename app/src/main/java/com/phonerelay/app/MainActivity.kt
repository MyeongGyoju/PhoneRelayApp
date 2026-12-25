package com.phonerelay.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private lateinit var tvEngineBadge: TextView
    private lateinit var tvUptime: TextView
    private lateinit var tvEngineMessage: TextView

    private lateinit var btnStart: MaterialButton
    private lateinit var btnStop: MaterialButton
    private lateinit var btnChangeIp: MaterialButton
    private lateinit var btnRefreshIpOnly: MaterialButton
    private lateinit var btnBattery: MaterialButton
    private lateinit var btnDataSettings: MaterialButton

    private lateinit var tvNetworkType: TextView
    private lateinit var tvPublicIp: TextView
    private lateinit var tvIpDiff: TextView
    private lateinit var tvCarrierIface: TextView
    private lateinit var tvBindingState: TextView
    private lateinit var tvBandwidth: TextView
    private lateinit var tvAddresses: TextView
    private lateinit var btnCopyAddress: TextView

    private lateinit var tvDeviceCount: TextView
    private lateinit var btnClearDevices: TextView
    private lateinit var layoutDevices: LinearLayout

    private lateinit var tvStatActive: TextView
    private lateinit var tvStatTotal: TextView
    private lateinit var tvStatTraffic: TextView
    private lateinit var tvStatDns: TextView

    private lateinit var etPort: EditText
    private lateinit var cbPreferCellular: CheckBox
    private lateinit var tvBatteryStatus: TextView

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private val isFetchingIp = AtomicBoolean(false)

    private var lastPublicIp: String? = null
    private var previousPublicIp: String? = null
    private var lastNetworkSeq: Long = -1L
    private var awaitingReconnectIpCheck: Boolean = false
    private var lastDeviceRenderKey: String = ""
    private var lastPrimaryAddressToCopy: String? = null
    private var isRestoringChecks: Boolean = false

    private val uiUpdater = object : Runnable {
        override fun run() {
            updateDashboard()
            handler.postDelayed(this, 1500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        bindViews()
        restoreSavedConfig()
        setupListeners()
        requestNotificationPermissionIfNeeded()
        fetchPublicIpAsync(markComparison = false)
    }

    private fun bindViews() {
        tvEngineBadge = findViewById(R.id.tvEngineBadge)
        tvUptime = findViewById(R.id.tvUptime)
        tvEngineMessage = findViewById(R.id.tvEngineMessage)

        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)
        btnChangeIp = findViewById(R.id.btnChangeIp)
        btnRefreshIpOnly = findViewById(R.id.btnRefreshIpOnly)
        btnBattery = findViewById(R.id.btnBattery)
        btnDataSettings = findViewById(R.id.btnDataSettings)

        tvNetworkType = findViewById(R.id.tvNetworkType)
        tvPublicIp = findViewById(R.id.tvPublicIp)
        tvIpDiff = findViewById(R.id.tvIpDiff)
        tvCarrierIface = findViewById(R.id.tvCarrierIface)
        tvBindingState = findViewById(R.id.tvBindingState)
        tvBandwidth = findViewById(R.id.tvBandwidth)
        tvAddresses = findViewById(R.id.tvAddresses)
        btnCopyAddress = findViewById(R.id.btnCopyAddress)

        tvDeviceCount = findViewById(R.id.tvDeviceCount)
        btnClearDevices = findViewById(R.id.btnClearDevices)
        layoutDevices = findViewById(R.id.layoutDevices)

        tvStatActive = findViewById(R.id.tvStatActive)
        tvStatTotal = findViewById(R.id.tvStatTotal)
        tvStatTraffic = findViewById(R.id.tvStatTraffic)
        tvStatDns = findViewById(R.id.tvStatDns)

        etPort = findViewById(R.id.etPort)
        cbPreferCellular = findViewById(R.id.cbPreferCellular)
        tvBatteryStatus = findViewById(R.id.tvBatteryStatus)
    }

    private fun restoreSavedConfig() {
        isRestoringChecks = true
        val savedPort = if (RelayService.isRunning) RelayService.activePort else RelayService.loadSavedPort(this)
        val savedPrefer = if (RelayService.isRunning) RelayService.activePreferCellular else RelayService.loadSavedPreferCellular(this)
        etPort.setText(savedPort.toString())
        cbPreferCellular.isChecked = savedPrefer
        isRestoringChecks = false
    }

    private fun setupListeners() {
        btnStart.setOnClickListener {
            val port = etPort.text.toString().toIntOrNull()
            if (port == null || port !in 1..65535) {
                Toast.makeText(this, "올바른 포트 번호(1~65535)를 입력하세요.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val prefer = cbPreferCellular.isChecked
            RelayService.saveSettings(this, port, prefer)
            val startIntent = Intent(this, RelayService::class.java).apply {
                action = RelayService.ACTION_START
                putExtra(RelayService.EXTRA_PORT, port)
                putExtra(RelayService.EXTRA_PREFER_CELLULAR, prefer)
            }
            ContextCompat.startForegroundService(this, startIntent)
            handler.postDelayed({
                updateDashboard()
                fetchPublicIpAsync(markComparison = false)
            }, 350L)
        }

        btnStop.setOnClickListener {
            val stopIntent = Intent(this, RelayService::class.java).apply {
                action = RelayService.ACTION_STOP
            }
            startService(stopIntent)
            handler.postDelayed({ updateDashboard() }, 250L)
        }

        btnChangeIp.setOnClickListener {
            performIpChange()
        }

        btnRefreshIpOnly.setOnClickListener {
            fetchPublicIpAsync(markComparison = true)
        }

        tvPublicIp.setOnClickListener {
            val ip = lastPublicIp
            if (!ip.isNullOrEmpty()) {
                copyToClipboard("공인 IP", ip)
            }
        }

        btnCopyAddress.setOnClickListener {
            val addr = lastPrimaryAddressToCopy
            if (!addr.isNullOrEmpty()) {
                copyToClipboard("프록시 주소", addr)
            } else {
                Toast.makeText(this, "복사할 활성 테더링/네트워크 주소가 없습니다.", Toast.LENGTH_SHORT).show()
            }
        }

        btnClearDevices.setOnClickListener {
            RelayService.currentServer?.clearDeviceStats()
            lastDeviceRenderKey = ""
            renderDevices()
            Toast.makeText(this, "종료된 디바이스 기록을 비웠습니다.", Toast.LENGTH_SHORT).show()
        }

        cbPreferCellular.setOnCheckedChangeListener { _, isChecked ->
            if (isRestoringChecks) return@setOnCheckedChangeListener
            val port = etPort.text.toString().toIntOrNull()?.coerceIn(1, 65535) ?: 1080
            RelayService.saveSettings(this, port, isChecked)
            if (RelayService.isRunning) {
                val intent = Intent(this, RelayService::class.java).apply {
                    action = RelayService.ACTION_SET_PREFER_CELLULAR
                    putExtra(RelayService.EXTRA_PREFER_CELLULAR, isChecked)
                }
                startService(intent)
            }
            handler.postDelayed({
                updateDashboard()
                fetchPublicIpAsync(markComparison = true)
            }, 300L)
        }

        btnBattery.setOnClickListener {
            requestIgnoreBatteryOptimization()
        }

        btnDataSettings.setOnClickListener {
            NetworkUtils.openMobileDataSettings(this)
        }
    }

    override fun onResume() {
        super.onResume()
        lastDeviceRenderKey = ""
        updateBatteryStatus()
        updateDashboard()
        if (awaitingReconnectIpCheck) {
            awaitingReconnectIpCheck = false
            handler.postDelayed({ fetchPublicIpAsync(markComparison = true) }, 800L)
        }
        handler.post(uiUpdater)
    }

    override fun onPause() {
        handler.removeCallbacks(uiUpdater)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(uiUpdater)
        bgExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun performIpChange() {
        btnChangeIp.isEnabled = false
        btnChangeIp.text = "↻ 데이터 재연결 / IP 변경 중..."
        if (!lastPublicIp.isNullOrEmpty()) {
            previousPublicIp = lastPublicIp
        }
        tvIpDiff.text = "기존 DNS/세션 정리 및 데이터 재연결 시도 중..."
        tvIpDiff.setTextColor(Color.parseColor("#38BDF8"))

        if (RelayService.isRunning) {
            val resetIntent = Intent(this, RelayService::class.java).apply {
                action = RelayService.ACTION_RESET_NETWORK
            }
            startService(resetIntent)
        }

        bgExecutor.execute {
            val method = NetworkUtils.tryRotateIp(applicationContext)
            if (method != IpRotateMethod.MANUAL_SETTINGS) {
                try { Thread.sleep(2800) } catch (_: InterruptedException) {}
                val strict = cbPreferCellular.isChecked
                val net = if (strict) RelayService.currentCellularNetwork else null
                val newIp = NetworkUtils.fetchPublicIp(net, strictCellular = strict)
                runOnUiThread {
                    btnChangeIp.isEnabled = true
                    btnChangeIp.text = "↻ 아이피 바꾸기 (데이터 재연결)"
                    applyPublicIpResult(newIp, markComparison = true)
                    Toast.makeText(
                        this,
                        "${method.label} 완료 · ${newIp ?: "네트워크 재연결 대기 중"}",
                        Toast.LENGTH_LONG
                    ).show()
                    updateDashboard()
                }
            } else {
                runOnUiThread {
                    awaitingReconnectIpCheck = true
                    btnChangeIp.isEnabled = true
                    btnChangeIp.text = "↻ 아이피 바꾸기 (데이터 재연결)"
                    tvIpDiff.text = "모바일 데이터를 3초간 껐다 켜고 돌아오면 새 IP를 자동 확인합니다."
                    tvIpDiff.setTextColor(Color.parseColor("#FACC15"))
                    Toast.makeText(
                        this,
                        "DNS/세션 초기화 완료! 모바일 데이터를 잠깐 껐다 켜세요.",
                        Toast.LENGTH_LONG
                    ).show()
                    NetworkUtils.openMobileDataSettings(this)
                }
            }
        }
    }

    private fun fetchPublicIpAsync(markComparison: Boolean) {
        if (!isFetchingIp.compareAndSet(false, true)) return
        btnRefreshIpOnly.isEnabled = false
        btnRefreshIpOnly.text = "..."
        bgExecutor.execute {
            val strict = cbPreferCellular.isChecked
            val net = if (strict) RelayService.currentCellularNetwork else null
            val ip = NetworkUtils.fetchPublicIp(net, strictCellular = strict)
            runOnUiThread {
                isFetchingIp.set(false)
                btnRefreshIpOnly.isEnabled = true
                btnRefreshIpOnly.text = "조회"
                applyPublicIpResult(ip, markComparison)
            }
        }
    }

    private fun applyPublicIpResult(newIp: String?, markComparison: Boolean) {
        if (newIp == null) {
            val strict = cbPreferCellular.isChecked
            val cellMissing = strict && RelayService.currentCellularNetwork == null
            tvPublicIp.text = if (cellMissing) "모바일망 대기" else "조회 실패"
            tvIpDiff.text = if (cellMissing) {
                "LTE/5G 연결을 기다리는 중 (Wi-Fi 누수 차단)"
            } else {
                "네트워크 연결 상태를 확인하세요"
            }
            tvIpDiff.setTextColor(Color.parseColor("#F87171"))
            return
        }

        val old = if (markComparison) (previousPublicIp ?: lastPublicIp) else lastPublicIp
        if (markComparison && !old.isNullOrEmpty()) {
            if (old != newIp) {
                tvIpDiff.text = "IP 변경됨: $old → $newIp"
                tvIpDiff.setTextColor(Color.parseColor("#4ADE80"))
                previousPublicIp = old
            } else {
                tvIpDiff.text = "이전 IP와 동일 ($newIp) · 데이터를 3초 이상 끄고 다시 켜세요"
                tvIpDiff.setTextColor(Color.parseColor("#FACC15"))
            }
        } else {
            tvIpDiff.text = "데이터 재연결 시 자동으로 새 IP를 감지합니다"
            tvIpDiff.setTextColor(Color.parseColor("#64748B"))
        }
        lastPublicIp = newIp
        tvPublicIp.text = newIp
    }

    private fun updateDashboard() {
        val running = RelayService.isRunning
        val server = RelayService.currentServer

        // 1) 상단 배지 & 실행/정지 버튼 상태
        if (running) {
            tvEngineBadge.text = "● 가동 중"
            tvEngineBadge.setTextColor(Color.parseColor("#4ADE80"))
            tvUptime.text = NetworkUtils.formatUptime(server?.uptimeMs ?: 0L)
            btnStart.isEnabled = false
            btnStart.alpha = 0.45f
            btnStop.isEnabled = true
            btnStop.alpha = 1.0f
            etPort.isEnabled = false
        } else {
            tvEngineBadge.text = "● 중지됨"
            tvEngineBadge.setTextColor(Color.parseColor("#F87171"))
            tvUptime.text = "00:00"
            btnStart.isEnabled = true
            btnStart.alpha = 1.0f
            btnStop.isEnabled = false
            btnStop.alpha = 0.45f
            etPort.isEnabled = true
        }
        tvEngineMessage.text = RelayService.lastStatusMessage

        // 2) 실시간 네트워크 상태
        val preferCell = cbPreferCellular.isChecked
        val snap = NetworkUtils.getNetworkSnapshot(this, RelayService.currentCellularNetwork, preferCell)
        tvNetworkType.text = snap.activeTypeLabel
        tvNetworkType.setTextColor(
            Color.parseColor(
                when {
                    !snap.hasInternet -> "#F87171"
                    snap.activeTypeLabel.contains("5G") -> "#4ADE80"
                    snap.activeTypeLabel.contains("LTE") -> "#38BDF8"
                    else -> "#FACC15"
                }
            )
        )
        tvCarrierIface.text = "${snap.carrierName} · ${snap.interfaceName}"

        when {
            preferCell && snap.isBoundToCellular -> {
                tvBindingState.text = if (snap.isWifiConnected) {
                    "LTE/5G 전용 (Wi-Fi 누수 차단)"
                } else {
                    "LTE/5G 전용 바인딩됨"
                }
                tvBindingState.setTextColor(Color.parseColor("#4ADE80"))
            }
            preferCell && !snap.isBoundToCellular -> {
                tvBindingState.text = if (running) "LTE/5G 대기 중 (누수 차단)" else "실행 시 LTE/5G 전용 바인딩"
                tvBindingState.setTextColor(Color.parseColor("#FACC15"))
            }
            else -> {
                tvBindingState.text = "시스템 기본 라우팅 (Python 동일)"
                tvBindingState.setTextColor(Color.parseColor("#38BDF8"))
            }
        }
        tvBandwidth.text = "↓ ${NetworkUtils.formatBandwidth(snap.downBandwidthMbps)} / ↑ ${NetworkUtils.formatBandwidth(snap.upBandwidthMbps)}"

        // 네트워크 변경 감지 시 자동으로 공인 IP 재조회
        val seq = RelayService.networkChangeSeq.get()
        if (lastNetworkSeq != -1L && seq != lastNetworkSeq) {
            lastNetworkSeq = seq
            if (snap.hasInternet) {
                fetchPublicIpAsync(markComparison = true)
            }
        } else if (lastNetworkSeq == -1L) {
            lastNetworkSeq = seq
        }

        // 3) 로컬 프록시 접속 주소 목록
        val port = etPort.text.toString().toIntOrNull()?.coerceIn(1, 65535) ?: 1080
        val addrs = NetworkUtils.getLocalIpv4Addresses()
        if (addrs.isEmpty()) {
            tvAddresses.text = "활성 IP가 없습니다. 핫스팟 또는 USB 테더링을 켜세요."
            lastPrimaryAddressToCopy = null
        } else {
            val preferred = addrs.firstOrNull { (label, _) ->
                label.startsWith("핫스팟") || label.startsWith("USB")
            } ?: addrs.first()
            lastPrimaryAddressToCopy = "${preferred.second}:$port"
            tvAddresses.text = addrs.joinToString("\n") { (label, ip) ->
                "$label  $ip:$port"
            }
        }

        // 4) 엔진 지표 (2x2)
        val active = server?.activeSessions?.get() ?: 0
        val waiting = server?.waitingClients?.get() ?: 0
        val total = server?.totalSessions?.get() ?: 0L
        val upBytes = server?.totalBytesUp?.get() ?: 0L
        val downBytes = server?.totalBytesDown?.get() ?: 0L
        val dnsCount = server?.dnsCacheSize ?: 0

        tvStatActive.text = if (waiting > 0) {
            "$active / ${RelayServer.MAX_CONNECTIONS} (대기 $waiting)"
        } else {
            "$active / ${RelayServer.MAX_CONNECTIONS}"
        }
        tvStatTotal.text = total.toString()
        tvStatTraffic.text = "↑ ${NetworkUtils.formatBytes(upBytes)}  ↓ ${NetworkUtils.formatBytes(downBytes)}"
        tvStatDns.text = "$dnsCount / ${RelayServer.DNS_CACHE_MAX}"

        // 5) 연결된 디바이스 목록
        renderDevices()
    }

    private fun renderDevices() {
        val devices = RelayService.currentServer?.getConnectedDevices().orEmpty()
        val activeDeviceCount = devices.count { it.activeSessions > 0 }
        tvDeviceCount.text = if (activeDeviceCount > 0 || devices.isEmpty()) {
            "${activeDeviceCount}대 연결"
        } else {
            "활성 0대 (최근 ${devices.size})"
        }
        tvDeviceCount.setTextColor(
            Color.parseColor(if (activeDeviceCount > 0) "#4ADE80" else "#94A3B8")
        )

        val renderKey = buildString {
            for (d in devices) {
                append(d.ip).append(':').append(d.activeSessions).append(':')
                    .append(d.totalSessions).append(':').append(d.bytesUp / 1024)
                    .append(':').append(d.bytesDown / 1024).append(':')
                    .append((System.currentTimeMillis() - d.lastSeenMs) / 5000)
                    .append('|')
            }
        }
        if (renderKey == lastDeviceRenderKey && layoutDevices.childCount > 0) return
        lastDeviceRenderKey = renderKey

        layoutDevices.removeAllViews()
        if (devices.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = "현재 프록시에 연결된 디바이스가 없습니다.\n핫스팟/USB 테더링 후 위 주소로 연결하세요."
                setTextColor(Color.parseColor("#64748B"))
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(18), dp(12), dp(18))
                setBackgroundResource(R.drawable.bg_sub_tile)
            }
            layoutDevices.addView(emptyTv)
            return
        }

        for ((index, dev) in devices.withIndex()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_sub_tile)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                if (index > 0) lp.topMargin = dp(8)
                layoutParams = lp
            }

            val topLine = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val isActive = dev.activeSessions > 0
            val ipTv = TextView(this).apply {
                text = "${if (isActive) "●" else "○"}  ${dev.ip}"
                setTextColor(Color.parseColor(if (isActive) "#F8FAFC" else "#94A3B8"))
                textSize = 14f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val sessionBadge = TextView(this).apply {
                text = if (isActive) "활성 ${dev.activeSessions} · 누적 ${dev.totalSessions}" else "대기 · 누적 ${dev.totalSessions}"
                setTextColor(Color.parseColor(if (isActive) "#4ADE80" else "#64748B"))
                textSize = 11f
            }
            topLine.addView(ipTv)
            topLine.addView(sessionBadge)

            val bottomLine = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.topMargin = dp(4)
                layoutParams = lp
            }
            val trafficTv = TextView(this).apply {
                text = "↑ ${NetworkUtils.formatBytes(dev.bytesUp)}   ↓ ${NetworkUtils.formatBytes(dev.bytesDown)}"
                setTextColor(Color.parseColor("#38BDF8"))
                textSize = 11f
                typeface = Typeface.MONOSPACE
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val timeTv = TextView(this).apply {
                text = NetworkUtils.formatRelativeTime(dev.lastSeenMs)
                setTextColor(Color.parseColor("#64748B"))
                textSize = 11f
            }
            bottomLine.addView(trafficTv)
            bottomLine.addView(timeTv)

            row.addView(topLine)
            row.addView(bottomLine)
            layoutDevices.addView(row)
        }
    }

    private fun updateBatteryStatus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val ignored = pm.isIgnoringBatteryOptimizations(packageName)
            tvBatteryStatus.text = if (ignored) "해제됨 ✓ (자동 종료 방지)" else "미해제 (자동 종료 위험)"
            tvBatteryStatus.setTextColor(Color.parseColor(if (ignored) "#4ADE80" else "#FACC15"))
        } else {
            tvBatteryStatus.text = "해당 없음"
            tvBatteryStatus.setTextColor(Color.parseColor("#94A3B8"))
        }
    }

    private fun requestIgnoreBatteryOptimization() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                Toast.makeText(this, "이미 배터리 최적화 제외 상태입니다.", Toast.LENGTH_SHORT).show()
                updateBatteryStatus()
                return
            }
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Throwable) {
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "$label 복사됨: $text", Toast.LENGTH_SHORT).show()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    1001
                )
            }
        }
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }
}
