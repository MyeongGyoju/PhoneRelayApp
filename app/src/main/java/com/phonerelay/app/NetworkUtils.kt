package com.phonerelay.app

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import android.telephony.TelephonyManager
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.util.Locale

data class NetworkSnapshot(
    val activeTypeLabel: String,
    val isCellularConnected: Boolean,
    val isWifiConnected: Boolean,
    val isBoundToCellular: Boolean,
    val carrierName: String,
    val interfaceName: String,
    val downBandwidthMbps: Double,
    val upBandwidthMbps: Double,
    val hasInternet: Boolean
)

enum class IpRotateMethod(val label: String) {
    ROOT_DATA("모바일 데이터 자동 재연결 (루팅)"),
    ROOT_AIRPLANE("비행기 모드 자동 전환 (루팅)"),
    SECURE_AIRPLANE("비행기 모드 자동 전환 (ADB 권한)"),
    MANUAL_SETTINGS("모바일 데이터 설정 화면 안내")
}

object NetworkUtils {

    /**
     * 현재 스마트폰의 실시간 네트워크 상태 스냅샷을 조회합니다. (위험 권한 불필요)
     */
    fun getNetworkSnapshot(
        context: Context,
        cellularNetwork: Network?,
        preferCellular: Boolean
    ): NetworkSnapshot {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager

        val carrier = try {
            val name = tm?.networkOperatorName?.trim().orEmpty()
            if (name.isNotEmpty()) name else "알 수 없음"
        } catch (_: Throwable) {
            "알 수 없음"
        }

        val activeNet = cm.activeNetwork
        val activeCaps = activeNet?.let { cm.getNetworkCapabilities(it) }
        val isWifi = activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true

        val cellCaps = cellularNetwork?.let { cm.getNetworkCapabilities(it) }
        val hasCell = cellCaps != null && cellCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)

        // 엄격 LTE/5G 모드이고 모바일망이 살아 있으면 모바일망 기준 정보 표시
        val targetNet = if (preferCellular && cellularNetwork != null) cellularNetwork else activeNet
        val targetCaps = if (preferCellular && cellCaps != null) cellCaps else activeCaps

        val iface = try {
            targetNet?.let { cm.getLinkProperties(it)?.interfaceName }.orEmpty()
        } catch (_: Throwable) {
            ""
        }

        val typeLabel = when {
            targetCaps == null -> "연결 없음"
            targetCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> {
                detectCellularGeneration(tm)
            }
            targetCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            targetCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "이더넷"
            targetCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            else -> "기타 네트워크"
        }

        val downMbps = (targetCaps?.linkDownstreamBandwidthKbps ?: 0) / 1000.0
        val upMbps = (targetCaps?.linkUpstreamBandwidthKbps ?: 0) / 1000.0
        val hasInternet = targetCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true

        return NetworkSnapshot(
            activeTypeLabel = typeLabel,
            isCellularConnected = hasCell || (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true),
            isWifiConnected = isWifi,
            isBoundToCellular = preferCellular && hasCell,
            carrierName = carrier,
            interfaceName = if (iface.isNotEmpty()) iface else "-",
            downBandwidthMbps = downMbps,
            upBandwidthMbps = upMbps,
            hasInternet = hasInternet
        )
    }

    @Suppress("DEPRECATION")
    private fun detectCellularGeneration(tm: TelephonyManager?): String {
        if (tm == null) return "모바일 데이터"
        return try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                tm.dataNetworkType
            } else {
                tm.networkType
            }
            when (type) {
                TelephonyManager.NETWORK_TYPE_NR -> "5G (NR)"
                TelephonyManager.NETWORK_TYPE_LTE -> "LTE (4G)"
                TelephonyManager.NETWORK_TYPE_HSPAP,
                TelephonyManager.NETWORK_TYPE_HSPA,
                TelephonyManager.NETWORK_TYPE_HSDPA,
                TelephonyManager.NETWORK_TYPE_HSUPA,
                TelephonyManager.NETWORK_TYPE_UMTS,
                TelephonyManager.NETWORK_TYPE_EVDO_0,
                TelephonyManager.NETWORK_TYPE_EVDO_A,
                TelephonyManager.NETWORK_TYPE_EVDO_B -> "3G"
                TelephonyManager.NETWORK_TYPE_EDGE,
                TelephonyManager.NETWORK_TYPE_GPRS,
                TelephonyManager.NETWORK_TYPE_CDMA -> "2G"
                else -> "모바일 데이터"
            }
        } catch (_: SecurityException) {
            "모바일 데이터 (LTE/5G)"
        } catch (_: Throwable) {
            "모바일 데이터"
        }
    }

    /**
     * 스마트폰의 활성 IPv4 인터페이스 목록(핫스팟, USB 테더링, Wi-Fi 등)을 반환합니다.
     */
    fun getLocalIpv4Addresses(): List<Pair<String, String>> {
        val result = mutableListOf<Pair<String, String>>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                val name = intf.name
                val addrs = intf.inetAddresses
                for (addr in addrs) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        val label = when {
                            name.startsWith("ap") || name.startsWith("swlan") -> "핫스팟 ($name)"
                            name.startsWith("rndis") || name.startsWith("ncm") -> "USB 테더링 ($name)"
                            name.startsWith("wlan") -> "Wi-Fi ($name)"
                            name.startsWith("rmnet") || name.startsWith("ccmni") -> "모바일망 ($name)"
                            else -> name
                        }
                        result.add(label to ip)
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return result
    }

    /**
     * 외부 공인 IP를 조회합니다. (preferCellular ON일 때 Wi-Fi 누수 방지)
     */
    fun fetchPublicIp(network: Network?, strictCellular: Boolean): String? {
        if (strictCellular && network == null) return null
        val endpoints = listOf(
            "https://api.ipify.org",
            "https://ifconfig.me/ip",
            "https://icanhazip.com"
        )
        for (ep in endpoints) {
            var conn: HttpURLConnection? = null
            try {
                val url = URL(ep)
                conn = (if (network != null) network.openConnection(url) else url.openConnection()) as HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.useCaches = false
                conn.setRequestProperty("Connection", "close")
                if (conn.responseCode == 200) {
                    val ip = BufferedReader(InputStreamReader(conn.inputStream)).use {
                        it.readLine()?.trim()
                    }
                    if (!ip.isNullOrEmpty() && ip.length <= 45 && !ip.contains('<')) {
                        return ip
                    }
                }
            } catch (_: Throwable) {
            } finally {
                try { conn?.disconnect() } catch (_: Throwable) {}
            }
        }
        return null
    }

    /**
     * 모바일 데이터를 잠깐 끊었다 연결(루팅: svc data -> 비행기 모드, ADB: WRITE_SECURE_SETTINGS) 시도.
     * 성공한 방식(IpRotateMethod)을 반환합니다.
     */
    fun tryRotateIp(context: Context): IpRotateMethod {
        if (tryCycleMobileDataRoot()) return IpRotateMethod.ROOT_DATA
        if (tryCycleAirplaneModeRoot()) return IpRotateMethod.ROOT_AIRPLANE
        if (tryCycleAirplaneModeSecure(context)) return IpRotateMethod.SECURE_AIRPLANE
        return IpRotateMethod.MANUAL_SETTINGS
    }

    private fun tryCycleMobileDataRoot(): Boolean {
        return try {
            val cmd = "svc data disable && sleep 3 && svc data enable"
            val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            proc.waitFor() == 0
        } catch (_: Throwable) {
            false
        }
    }

    private fun tryCycleAirplaneModeRoot(): Boolean {
        return try {
            val cmd = "settings put global airplane_mode_on 1 && " +
                "am broadcast -a android.intent.action.AIRPLANE_MODE --ez state true && " +
                "sleep 3 && " +
                "settings put global airplane_mode_on 0 && " +
                "am broadcast -a android.intent.action.AIRPLANE_MODE --ez state false"
            val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            proc.waitFor() == 0
        } catch (_: Throwable) {
            false
        }
    }

    private fun tryCycleAirplaneModeSecure(context: Context): Boolean {
        return try {
            val cr = context.contentResolver
            Settings.Global.putInt(cr, Settings.Global.AIRPLANE_MODE_ON, 1)
            context.sendBroadcast(Intent(Intent.ACTION_AIRPLANE_MODE_CHANGED).putExtra("state", true))
            Thread.sleep(3000)
            Settings.Global.putInt(cr, Settings.Global.AIRPLANE_MODE_ON, 0)
            context.sendBroadcast(Intent(Intent.ACTION_AIRPLANE_MODE_CHANGED).putExtra("state", false))
            true
        } catch (_: SecurityException) {
            false
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 비루팅 일반 앱에서 사용자가 데이터를 껐다 켤 수 있도록 모바일 데이터/네트워크 설정 화면을 엽니다.
     */
    fun openMobileDataSettings(context: Context) {
        val candidates = listOf(
            Intent(Settings.ACTION_DATA_ROAMING_SETTINGS),
            Intent(Settings.ACTION_NETWORK_OPERATOR_SETTINGS),
            Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS),
            Intent(Settings.ACTION_WIRELESS_SETTINGS)
        )
        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return
            } catch (_: Throwable) {
            }
        }
    }

    fun formatBytes(bytes: Long): String {
        return when {
            bytes < 1024L -> "$bytes B"
            bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
            else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
        }
    }

    fun formatUptime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }

    fun formatRelativeTime(timestampMs: Long): String {
        val diffSec = ((System.currentTimeMillis() - timestampMs) / 1000L).coerceAtLeast(0L)
        return when {
            diffSec < 5L -> "방금"
            diffSec < 60L -> "${diffSec}초 전"
            diffSec < 3600L -> "${diffSec / 60L}분 전"
            else -> "${diffSec / 3600L}시간 전"
        }
    }

    fun formatBandwidth(mbps: Double): String {
        return if (mbps <= 0.0) "-" else String.format(Locale.US, "%.1f Mbps", mbps)
    }
}
