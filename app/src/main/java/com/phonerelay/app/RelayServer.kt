package com.phonerelay.app

import android.net.Network
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import java.io.ByteArrayOutputStream
import java.io.FileDescriptor
import java.io.IOException
import java.net.IDN
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.CancelledKeyException
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

/**
 * 연결된 클라이언트 디바이스별 실시간 통계 (메모리 누수 방지용 자동 정리 포함)
 */
data class DeviceInfo(
    val ip: String,
    val activeSessions: Int,
    val totalSessions: Long,
    val bytesUp: Long,
    val bytesDown: Long,
    val lastSeenMs: Long,
    val firstSeenMs: Long
)

/**
 * PhoneRelay v7.0 - 단일 스레드 비동기 NIO(epoll Selector) 무누수 네트워크 중계 엔진
 *
 * 원본 Python v7.0 (phon_relay_main.py) 1:1 완전 포팅:
 * 1. 단일 스레드 Selector(Android Linux epoll) + 최대 300세션(1초 대기큐) FD 고갈 방어
 * 2. TTL(60s) / 최대 1000개 다중 IP DNS 캐시 + IPv4/IPv6 자동 폴백 (LTE/5G 망 강제 바인딩)
 * 3. Half-Close(10s 타임아웃) 지원 및 에러/타임아웃 시 SO_LINGER=0 abort(RST) 즉시 회수
 * 4. 추적/홉 헤더 18종 전면 제거 + Plain HTTP Connection: close 강제 + 상대경로/IPv6 파싱 완비
 * 5. 커널 Keep-Alive 세부 튜닝 (TCP_NODELAY=1, KEEPIDLE=30, KEEPINTVL=10, KEEPCNT=3) 및 무로그(Zero-Log) 설계
 */
class RelayServer(
    val port: Int,
    private val preferCellularProvider: () -> Boolean,
    private val networkProvider: () -> Network?,
    private val onStatusEvent: ((String) -> Unit)? = null
) {
    companion object {
        const val HOST = "0.0.0.0"
        const val MAX_CONNECTIONS = 300
        const val MAX_WAIT_QUEUE = 200
        const val BUFFER_SIZE = 64 * 1024
        const val MAX_PENDING_BYTES = 256 * 1024
        const val MAX_HEADER_BYTES = 65_536
        const val BACKLOG = 512

        const val SEMAPHORE_WAIT_MS = 1_000L
        const val HANDSHAKE_TIMEOUT_MS = 8_000L
        const val CONNECT_TIMEOUT_MS = 10_000L
        const val IDLE_TIMEOUT_MS = 180_000L
        const val HALF_CLOSE_TIMEOUT_MS = 10_000L
        const val FLUSH_CLOSE_TIMEOUT_MS = 3_000L
        const val DNS_CACHE_TTL_MS = 60_000L
        const val DNS_CACHE_MAX = 1_000
        const val DEVICE_STALE_PRUNE_MS = 5 * 60_000L

        // Linux kernel TCP Keep-Alive constants (ARM/ARM64/x86/x86_64 공통 ABI)
        private const val TCP_KEEPIDLE = 4
        private const val TCP_KEEPINTVL = 5
        private const val TCP_KEEPCNT = 6

        private val WHITESPACE_REGEX = Regex("\\s+")

        private val HOP_AND_LEAK_HEADERS = setOf(
            "proxy-connection", "proxy-authorization", "proxy-authenticate",
            "connection", "keep-alive", "te", "trailers", "upgrade",
            "x-forwarded-for", "x-forwarded-host", "x-forwarded-proto",
            "x-real-ip", "via", "forwarded", "cf-connecting-ip",
            "true-client-ip", "client-ip", "x-proxyuser-ip"
        )

        private val SOCKS5_OK = byteArrayOf(0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0)
        private val SOCKS5_CONN_REFUSED = byteArrayOf(0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0)
        private val SOCKS5_CMD_UNSUPPORTED = byteArrayOf(0x05, 0x07, 0x00, 0x01, 0, 0, 0, 0, 0, 0)
        private val SOCKS5_ATYP_UNSUPPORTED = byteArrayOf(0x05, 0x08, 0x00, 0x01, 0, 0, 0, 0, 0, 0)
        private val SOCKS5_NO_ACCEPTABLE_METHOD = byteArrayOf(0x05, 0xFF.toByte())
        private val SOCKS5_NO_AUTH = byteArrayOf(0x05, 0x00)

        private val HTTP_200_ESTABLISHED =
            "HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1)
        private val HTTP_502_BAD_GATEWAY =
            "HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1)
    }

    private enum class State {
        DETECT_PROTOCOL,
        SOCKS5_NMETHODS,
        SOCKS5_METHODS,
        SOCKS5_REQ_HEADER,
        SOCKS5_ADDR_IPV4,
        SOCKS5_ADDR_DOMAIN_LEN,
        SOCKS5_ADDR_DOMAIN,
        SOCKS5_ADDR_IPV6,
        SOCKS5_PORT,
        HTTP_READ_HEADERS,
        RESOLVING_DNS,
        CONNECTING_REMOTE,
        RELAYING,
        CLOSING_AFTER_FLUSH,
        CLOSED
    }

    private enum class Protocol {
        UNKNOWN,
        SOCKS5,
        HTTP_CONNECT,
        HTTP_PLAIN
    }

    private data class DnsCacheEntry(
        val expiresAtMs: Long,
        val addresses: List<InetAddress>
    )

    private data class WaitingClient(
        val channel: SocketChannel,
        val clientIp: String,
        val deadlineMs: Long
    )

    private class DeviceStats(
        val ip: String,
        val firstSeenMs: Long
    ) {
        val activeSessions = AtomicInteger(0)
        val totalSessions = AtomicLong(0)
        val bytesUp = AtomicLong(0)
        val bytesDown = AtomicLong(0)
        val lastSeenMs = AtomicLong(firstSeenMs)
    }

    /**
     * 비동기 쓰기 큐 (ByteArray 청크 기반, 메모리 상한 제어 + 복사 최소화)
     */
    private class PendingWriteQueue {
        private val chunks = ArrayDeque<ByteBuffer>()
        var totalBytes: Int = 0
            private set

        fun isEmpty(): Boolean = totalBytes == 0

        fun enqueue(data: ByteArray, offset: Int = 0, length: Int = data.size) {
            if (length <= 0) return
            val copy = data.copyOfRange(offset, offset + length)
            chunks.addLast(ByteBuffer.wrap(copy))
            totalBytes += length
        }

        /**
         * 채널로 가능한 만큼 비블로킹 write. IOException은 상위에서 abort 처리.
         */
        fun flushTo(channel: SocketChannel): Int {
            var writtenTotal = 0
            while (chunks.isNotEmpty()) {
                val buf = chunks.peekFirst() ?: break
                val before = buf.remaining()
                val n = channel.write(buf)
                if (n > 0) {
                    writtenTotal += n
                    totalBytes -= n
                }
                if (buf.hasRemaining()) {
                    // 커널 송신 버퍼 가득 참
                    break
                } else {
                    if (before == 0 || !buf.hasRemaining()) {
                        chunks.pollFirst()
                    }
                }
            }
            return writtenTotal
        }

        fun clear() {
            chunks.clear()
            totalBytes = 0
        }
    }

    private class Session(
        val clientChannel: SocketChannel,
        val clientKey: SelectionKey,
        val clientIp: String,
        val createdAtMs: Long
    ) {
        var state: State = State.DETECT_PROTOCOL
        var protocol: Protocol = Protocol.UNKNOWN

        var remoteChannel: SocketChannel? = null
        var remoteKey: SelectionKey? = null

        var targetHost: String = ""
        var targetPort: Int = 0
        var candidateTargets: List<InetAddress> = emptyList()
        var nextTargetIndex: Int = 0
        var perTryTimeoutMs: Long = 4_000L
        var dnsFromCache: Boolean = false

        var fixedNeed: Int = 0
        var fixedBuf: ByteArrayOutputStream? = null
        var headerBuf: ByteArrayOutputStream? = null
        var headerCrLfState: Int = 0
        var rebuiltHttpPayload: ByteArray? = null

        val clientOut = PendingWriteQueue()
        val remoteOut = PendingWriteQueue()

        var clientEofIn: Boolean = false
        var remoteEofIn: Boolean = false
        var clientFinSent: Boolean = false
        var remoteFinSent: Boolean = false

        var clientLastActivityMs: Long = createdAtMs
        var remoteLastActivityMs: Long = createdAtMs
        var phaseDeadlineMs: Long = createdAtMs + HANDSHAKE_TIMEOUT_MS
        var halfCloseDeadlineMs: Long = 0L

        @Volatile
        var dnsGeneration: Int = 0
    }

    // ---- 런타임 상태 ----
    private var selector: Selector? = null
    private var serverChannel: ServerSocketChannel? = null
    private var loopThread: Thread? = null
    private var dnsExecutor: ThreadPoolExecutor? = null

    private val eventQueue = ConcurrentLinkedQueue<() -> Unit>()
    private val activeSessionsSet = HashSet<Session>()
    private val waitQueue = ArrayDeque<WaitingClient>()

    // Python 3.7+ dict 삽입 순서 유지와 동일 (accessOrder = false)
    private val dnsCache = LinkedHashMap<String, DnsCacheEntry>(128, 0.75f, false)
    private val devicesMap = ConcurrentHashMap<String, DeviceStats>()

    private var lastPruneMs: Long = 0L
    private var startedAtWallMs: Long = 0L
    private var cachedDnsSize = AtomicInteger(0)

    // 외부(UI) 조회용 원자적 지표
    val activeSessions = AtomicInteger(0)
    val totalSessions = AtomicLong(0)
    val totalBytesUp = AtomicLong(0)
    val totalBytesDown = AtomicLong(0)
    val waitingClients = AtomicInteger(0)

    val dnsCacheSize: Int
        get() = cachedDnsSize.get()

    val uptimeMs: Long
        get() = if (isRunning && startedAtWallMs > 0L) max(0L, System.currentTimeMillis() - startedAtWallMs) else 0L

    @Volatile
    var isRunning: Boolean = false
        private set

    fun start() {
        if (isRunning) return

        val sel = Selector.open()
        val ssc = ServerSocketChannel.open()
        try {
            ssc.configureBlocking(false)
            ssc.socket().reuseAddress = true
            ssc.bind(InetSocketAddress(HOST, port), BACKLOG)
            ssc.register(sel, SelectionKey.OP_ACCEPT)
        } catch (e: Throwable) {
            try { ssc.close() } catch (_: Throwable) {}
            try { sel.close() } catch (_: Throwable) {}
            throw e
        }

        selector = sel
        serverChannel = ssc
        startedAtWallMs = System.currentTimeMillis()
        isRunning = true

        val dnsThreadIdx = AtomicInteger(1)
        dnsExecutor = ThreadPoolExecutor(
            2,
            8,
            30L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(256),
            ThreadFactory { r ->
                Thread(r, "PhoneRelay-DNS-${dnsThreadIdx.getAndIncrement()}").apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY - 1
                }
            }
        ) { _, _ ->
            // 큐 포화 시 거부된 작업은 무시하지 않고 타임아웃으로 정리되도록 둠
        }

        val thread = Thread({ runEventLoop(sel, ssc) }, "PhoneRelay-EpollLoop").apply {
            isDaemon = false
            priority = Thread.NORM_PRIORITY
        }
        loopThread = thread
        thread.start()
        onStatusEvent?.invoke("v7.0 NIO(epoll) 엔진 가동 (0.0.0.0:$port)")
    }

    fun stop() {
        if (!isRunning && loopThread == null) return
        isRunning = false
        val sel = selector
        val lt = loopThread
        if (sel != null) {
            eventQueue.offer { shutdownOnLoop() }
            try { sel.wakeup() } catch (_: Throwable) {}
        }
        if (lt != null && Thread.currentThread() !== lt) {
            try { lt.join(2_000L) } catch (_: InterruptedException) {}
        }
        if (lt == null || !lt.isAlive) {
            shutdownResources()
        }
        loopThread = null
        onStatusEvent?.invoke("엔진 안전 종료 완료")
    }

    fun resetNetworkState() {
        val sel = selector ?: return
        if (!isRunning) return
        eventQueue.offer {
            val closedCount = activeSessionsSet.size
            dnsCache.clear()
            cachedDnsSize.set(0)
            val snapshot = activeSessionsSet.toList()
            for (s in snapshot) {
                closeSession(s, abort = true)
            }
            while (waitQueue.isNotEmpty()) {
                val w = waitQueue.pollFirst() ?: break
                safeCloseChannel(w.channel, abort = true)
            }
            waitingClients.set(0)
            onStatusEvent?.invoke("DNS 캐시 초기화 및 기존 세션 ${closedCount}개 정리 완료")
        }
        try { sel.wakeup() } catch (_: Throwable) {}
    }

    fun getConnectedDevices(): List<DeviceInfo> {
        val nowWall = System.currentTimeMillis()
        val list = ArrayList<DeviceInfo>(devicesMap.size)
        for (entry in devicesMap.values) {
            val active = entry.activeSessions.get()
            val last = entry.lastSeenMs.get()
            if (active == 0 && (nowWall - last) > DEVICE_STALE_PRUNE_MS) continue
            list.add(
                DeviceInfo(
                    ip = entry.ip,
                    activeSessions = active,
                    totalSessions = entry.totalSessions.get(),
                    bytesUp = entry.bytesUp.get(),
                    bytesDown = entry.bytesDown.get(),
                    lastSeenMs = last,
                    firstSeenMs = entry.firstSeenMs
                )
            )
        }
        list.sortWith(compareByDescending<DeviceInfo> { it.activeSessions }.thenByDescending { it.lastSeenMs })
        return list
    }

    fun clearDeviceStats() {
        val it = devicesMap.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.value.activeSessions.get() <= 0) {
                it.remove()
            }
        }
    }

    // ============================================================
    // 단일 스레드 Selector (epoll) 메인 루프
    // ============================================================
    private fun runEventLoop(sel: Selector, ssc: ServerSocketChannel) {
        val sharedReadBuf = ByteBuffer.allocate(BUFFER_SIZE)
        try {
            while (isRunning) {
                drainEventQueue()
                val now = SystemClock.elapsedRealtime()
                promoteWaitQueue(sel, now)
                checkTimeoutsAndPrune(now)

                val waitMs = computeNextSelectTimeoutMs(now)
                try {
                    sel.select(waitMs)
                } catch (_: IOException) {
                    if (!isRunning) break
                } catch (_: Throwable) {
                    if (!isRunning) break
                }

                drainEventQueue()

                val selectedKeys = sel.selectedKeys()
                if (selectedKeys.isNotEmpty()) {
                    val iter = selectedKeys.iterator()
                    while (iter.hasNext()) {
                        val key = iter.next()
                        iter.remove()
                        if (!key.isValid) continue
                        try {
                            when (val att = key.attachment()) {
                                null -> {
                                    if (key.isAcceptable) handleAccept(sel, ssc)
                                }
                                is Session -> {
                                    if (key === att.clientKey) {
                                        handleClientEvent(att, key, sharedReadBuf)
                                    } else if (key === att.remoteKey) {
                                        handleRemoteEvent(att, key, sharedReadBuf)
                                    }
                                }
                            }
                        } catch (_: CancelledKeyException) {
                            (key.attachment() as? Session)?.let { closeSession(it, abort = true) }
                        } catch (_: Throwable) {
                            (key.attachment() as? Session)?.let { closeSession(it, abort = true) }
                        }
                    }
                }
            }
        } finally {
            shutdownOnLoop()
            shutdownResources()
        }
    }

    private fun drainEventQueue() {
        while (true) {
            val task = eventQueue.poll() ?: break
            try {
                task()
            } catch (_: Throwable) {
            }
        }
    }

    private fun shutdownOnLoop() {
        val snapshot = activeSessionsSet.toList()
        for (s in snapshot) {
            closeSession(s, abort = true)
        }
        activeSessionsSet.clear()
        activeSessions.set(0)

        while (waitQueue.isNotEmpty()) {
            val w = waitQueue.pollFirst() ?: break
            safeCloseChannel(w.channel, abort = true)
        }
        waitingClients.set(0)
        dnsCache.clear()
        cachedDnsSize.set(0)

        try { serverChannel?.close() } catch (_: Throwable) {}
        serverChannel = null
    }

    private fun shutdownResources() {
        try { serverChannel?.close() } catch (_: Throwable) {}
        serverChannel = null
        try { selector?.close() } catch (_: Throwable) {}
        selector = null
        try { dnsExecutor?.shutdownNow() } catch (_: Throwable) {}
        dnsExecutor = null
        isRunning = false
    }

    private fun computeNextSelectTimeoutMs(now: Long): Long {
        if (activeSessionsSet.isEmpty() && waitQueue.isEmpty()) {
            return 5_000L
        }
        var nextDeadline = now + 1_000L
        waitQueue.peekFirst()?.let {
            if (it.deadlineMs < nextDeadline) nextDeadline = it.deadlineMs
        }
        for (s in activeSessionsSet) {
            val d = when (s.state) {
                State.RELAYING -> {
                    val idleClient = s.clientLastActivityMs + IDLE_TIMEOUT_MS
                    val idleRemote = s.remoteLastActivityMs + IDLE_TIMEOUT_MS
                    var m = min(idleClient, idleRemote)
                    if (s.halfCloseDeadlineMs > 0L && s.halfCloseDeadlineMs < m) {
                        m = s.halfCloseDeadlineMs
                    }
                    m
                }
                else -> s.phaseDeadlineMs
            }
            if (d < nextDeadline) nextDeadline = d
        }
        return max(50L, min(1_000L, nextDeadline - now))
    }

    // ============================================================
    // Accept & Semaphore(300, 1s wait)
    // ============================================================
    private fun handleAccept(sel: Selector, ssc: ServerSocketChannel) {
        val now = SystemClock.elapsedRealtime()
        // 한 틱에 쌓인 연결을 일괄 수용
        for (i in 0 until 64) {
            val ch = try {
                ssc.accept()
            } catch (_: IOException) {
                break
            } ?: break

            try {
                ch.configureBlocking(false)
                tuneSocket(ch)
                val clientIp = extractClientIp(ch)

                if (activeSessionsSet.size < MAX_CONNECTIONS && waitQueue.isEmpty()) {
                    registerNewSession(sel, ch, clientIp, now)
                } else if (waitQueue.size < MAX_WAIT_QUEUE) {
                    waitQueue.addLast(WaitingClient(ch, clientIp, now + SEMAPHORE_WAIT_MS))
                    waitingClients.set(waitQueue.size)
                } else {
                    safeCloseChannel(ch, abort = true)
                }
            } catch (_: Throwable) {
                safeCloseChannel(ch, abort = true)
            }
        }
    }

    private fun promoteWaitQueue(sel: Selector, now: Long) {
        while (waitQueue.isNotEmpty()) {
            val head = waitQueue.peekFirst() ?: break
            if (!head.channel.isOpen || now >= head.deadlineMs) {
                waitQueue.pollFirst()
                safeCloseChannel(head.channel, abort = true)
                continue
            }
            if (activeSessionsSet.size < MAX_CONNECTIONS) {
                waitQueue.pollFirst()
                try {
                    registerNewSession(sel, head.channel, head.clientIp, now)
                } catch (_: Throwable) {
                    safeCloseChannel(head.channel, abort = true)
                }
            } else {
                break
            }
        }
        waitingClients.set(waitQueue.size)
    }

    private fun registerNewSession(sel: Selector, ch: SocketChannel, clientIp: String, now: Long) {
        val key = ch.register(sel, SelectionKey.OP_READ)
        val session = Session(ch, key, clientIp, now)
        key.attach(session)
        activeSessionsSet.add(session)
        activeSessions.set(activeSessionsSet.size)
        totalSessions.incrementAndGet()

        val nowWall = System.currentTimeMillis()
        val dev = devicesMap.getOrPut(clientIp) { DeviceStats(clientIp, nowWall) }
        dev.activeSessions.incrementAndGet()
        dev.totalSessions.incrementAndGet()
        dev.lastSeenMs.set(nowWall)
    }

    private fun extractClientIp(ch: SocketChannel): String {
        return try {
            val addr = ch.remoteAddress as? InetSocketAddress ?: return "unknown"
            val host = addr.address?.hostAddress ?: addr.hostString ?: "unknown"
            val pct = host.indexOf('%')
            if (pct >= 0) host.substring(0, pct) else host
        } catch (_: Throwable) {
            "unknown"
        }
    }

    // ============================================================
    // 타임아웃 & 오래된 디바이스 통계 정리
    // ============================================================
    private fun checkTimeoutsAndPrune(now: Long) {
        var expired: ArrayList<Session>? = null
        var retryConnect: ArrayList<Session>? = null

        for (s in activeSessionsSet) {
            when (s.state) {
                State.RELAYING -> {
                    if (s.halfCloseDeadlineMs > 0L && now >= s.halfCloseDeadlineMs) {
                        if (expired == null) expired = ArrayList()
                        expired.add(s)
                    } else if (now >= s.clientLastActivityMs + IDLE_TIMEOUT_MS && !s.clientEofIn) {
                        if (expired == null) expired = ArrayList()
                        expired.add(s)
                    } else if (now >= s.remoteLastActivityMs + IDLE_TIMEOUT_MS && !s.remoteEofIn) {
                        if (expired == null) expired = ArrayList()
                        expired.add(s)
                    } else if (s.clientEofIn && s.remoteEofIn && s.clientOut.isEmpty() && s.remoteOut.isEmpty()) {
                        if (expired == null) expired = ArrayList()
                        expired.add(s)
                    }
                }
                State.CONNECTING_REMOTE -> {
                    if (now >= s.phaseDeadlineMs) {
                        if (retryConnect == null) retryConnect = ArrayList()
                        retryConnect.add(s)
                    }
                }
                State.CLOSED -> {
                    if (expired == null) expired = ArrayList()
                    expired.add(s)
                }
                else -> {
                    if (now >= s.phaseDeadlineMs) {
                        if (expired == null) expired = ArrayList()
                        expired.add(s)
                    }
                }
            }
        }

        if (retryConnect != null) {
            for (s in retryConnect) {
                if (s.state != State.CONNECTING_REMOTE) continue
                tryNextRemoteTarget(s)
            }
        }
        if (expired != null) {
            for (s in expired) {
                if (s.state == State.CLOSED) continue
                val graceful = s.state == State.RELAYING &&
                    s.clientEofIn && s.remoteEofIn &&
                    s.clientOut.isEmpty() && s.remoteOut.isEmpty()
                closeSession(s, abort = !graceful)
            }
        }

        // 30초마다 만료 DNS 캐시 & 비활성 디바이스 통계 정리 (메모리 누수 0%)
        if (now - lastPruneMs >= 30_000L) {
            lastPruneMs = now
            val dnsIt = dnsCache.entries.iterator()
            while (dnsIt.hasNext()) {
                if (dnsIt.next().value.expiresAtMs <= now) {
                    dnsIt.remove()
                }
            }
            cachedDnsSize.set(dnsCache.size)

            val nowWall = System.currentTimeMillis()
            val devIt = devicesMap.entries.iterator()
            while (devIt.hasNext()) {
                val stats = devIt.next().value
                if (stats.activeSessions.get() <= 0 && (nowWall - stats.lastSeenMs.get()) > DEVICE_STALE_PRUNE_MS) {
                    devIt.remove()
                }
            }
        }
    }

    // ============================================================
    // 클라이언트 / 원격 채널 이벤트 핸들러
    // ============================================================
    private fun handleClientEvent(s: Session, key: SelectionKey, readBuf: ByteBuffer) {
        val now = SystemClock.elapsedRealtime()

        if (key.isWritable) {
            flushClientOut(s, now)
            if (s.state == State.CLOSED) return
        }

        if (key.isValid && key.isReadable) {
            if (s.state == State.RELAYING) {
                readRelayDirection(s, fromClient = true, readBuf = readBuf, now = now)
            } else if (s.state != State.CLOSING_AFTER_FLUSH &&
                s.state != State.RESOLVING_DNS &&
                s.state != State.CONNECTING_REMOTE
            ) {
                readHandshakeData(s, readBuf, now)
            }
        }

        if (s.state != State.CLOSED) {
            updateInterestOps(s)
        }
    }

    private fun handleRemoteEvent(s: Session, key: SelectionKey, readBuf: ByteBuffer) {
        val now = SystemClock.elapsedRealtime()

        if (s.state == State.CONNECTING_REMOTE && key.isConnectable) {
            val remote = s.remoteChannel ?: run {
                tryNextRemoteTarget(s)
                return
            }
            val finished = try {
                remote.finishConnect()
            } catch (_: Throwable) {
                tryNextRemoteTarget(s)
                return
            }
            if (finished) {
                onRemoteConnected(s, now)
            }
            return
        }

        if (key.isValid && key.isWritable) {
            flushRemoteOut(s, now)
            if (s.state == State.CLOSED) return
        }

        if (key.isValid && key.isReadable && s.state == State.RELAYING) {
            readRelayDirection(s, fromClient = false, readBuf = readBuf, now = now)
        }

        if (s.state != State.CLOSED) {
            updateInterestOps(s)
        }
    }

    // ============================================================
    // 핸드셰이크 비블로킹 상태 머신 (SOCKS5 / HTTPS CONNECT / Plain HTTP)
    // ============================================================
    private fun readHandshakeData(s: Session, readBuf: ByteBuffer, now: Long) {
        readBuf.clear()
        val n = try {
            s.clientChannel.read(readBuf)
        } catch (_: IOException) {
            closeSession(s, abort = true)
            return
        }
        if (n < 0) {
            closeSession(s, abort = true)
            return
        }
        if (n == 0) return

        s.clientLastActivityMs = now
        readBuf.flip()
        val bytes = ByteArray(readBuf.remaining())
        readBuf.get(bytes)

        var offset = 0
        while (offset < bytes.size && s.state != State.CLOSED &&
            s.state != State.RESOLVING_DNS &&
            s.state != State.CONNECTING_REMOTE &&
            s.state != State.CLOSING_AFTER_FLUSH
        ) {
            when (s.state) {
                State.DETECT_PROTOCOL -> {
                    val first = bytes[offset]
                    offset++
                    if (first == 0x05.toByte()) {
                        s.protocol = Protocol.SOCKS5
                        prepareFixedRead(s, 1, State.SOCKS5_NMETHODS)
                    } else {
                        s.protocol = Protocol.UNKNOWN
                        val hb = ByteArrayOutputStream(1024)
                        hb.write(first.toInt() and 0xFF)
                        s.headerBuf = hb
                        s.headerCrLfState = 0
                        s.state = State.HTTP_READ_HEADERS
                    }
                }
                State.SOCKS5_NMETHODS -> {
                    offset = consumeFixed(s, bytes, offset) { data ->
                        val nMethods = data[0].toInt() and 0xFF
                        if (nMethods == 0) {
                            enqueueClientAndClose(s, SOCKS5_NO_ACCEPTABLE_METHOD, now)
                        } else {
                            prepareFixedRead(s, nMethods, State.SOCKS5_METHODS)
                        }
                    }
                }
                State.SOCKS5_METHODS -> {
                    offset = consumeFixed(s, bytes, offset) { methods ->
                        if (!methods.any { it == 0x00.toByte() }) {
                            enqueueClientAndClose(s, SOCKS5_NO_ACCEPTABLE_METHOD, now)
                        } else {
                            s.clientOut.enqueue(SOCKS5_NO_AUTH)
                            prepareFixedRead(s, 4, State.SOCKS5_REQ_HEADER)
                        }
                    }
                }
                State.SOCKS5_REQ_HEADER -> {
                    offset = consumeFixed(s, bytes, offset) { req ->
                        val ver = req[0].toInt() and 0xFF
                        val cmd = req[1].toInt() and 0xFF
                        val atyp = req[3].toInt() and 0xFF
                        if (ver != 0x05 || cmd != 0x01) {
                            enqueueClientAndClose(s, SOCKS5_CMD_UNSUPPORTED, now)
                            return@consumeFixed
                        }
                        when (atyp) {
                            0x01 -> prepareFixedRead(s, 4, State.SOCKS5_ADDR_IPV4)
                            0x03 -> prepareFixedRead(s, 1, State.SOCKS5_ADDR_DOMAIN_LEN)
                            0x04 -> prepareFixedRead(s, 16, State.SOCKS5_ADDR_IPV6)
                            else -> enqueueClientAndClose(s, SOCKS5_ATYP_UNSUPPORTED, now)
                        }
                    }
                }
                State.SOCKS5_ADDR_IPV4 -> {
                    offset = consumeFixed(s, bytes, offset) { rawIp ->
                        val host = try {
                            Inet4Address.getByAddress(rawIp).hostAddress
                        } catch (_: Throwable) {
                            null
                        }
                        if (host.isNullOrEmpty()) {
                            closeSession(s, abort = true)
                        } else {
                            s.targetHost = host
                            prepareFixedRead(s, 2, State.SOCKS5_PORT)
                        }
                    }
                }
                State.SOCKS5_ADDR_DOMAIN_LEN -> {
                    offset = consumeFixed(s, bytes, offset) { lenByte ->
                        val len = lenByte[0].toInt() and 0xFF
                        if (len == 0) {
                            closeSession(s, abort = true)
                        } else {
                            prepareFixedRead(s, len, State.SOCKS5_ADDR_DOMAIN)
                        }
                    }
                }
                State.SOCKS5_ADDR_DOMAIN -> {
                    offset = consumeFixed(s, bytes, offset) { domainRaw ->
                        val host = try {
                            val rawStr = String(domainRaw, StandardCharsets.UTF_8)
                            IDN.toASCII(rawStr, IDN.ALLOW_UNASSIGNED)
                        } catch (_: Throwable) {
                            try {
                                String(domainRaw, StandardCharsets.ISO_8859_1)
                            } catch (_: Throwable) {
                                null
                            }
                        }
                        if (host.isNullOrEmpty()) {
                            closeSession(s, abort = true)
                        } else {
                            s.targetHost = host
                            prepareFixedRead(s, 2, State.SOCKS5_PORT)
                        }
                    }
                }
                State.SOCKS5_ADDR_IPV6 -> {
                    offset = consumeFixed(s, bytes, offset) { rawIp ->
                        val host = try {
                            Inet6Address.getByAddress(rawIp).hostAddress
                        } catch (_: Throwable) {
                            null
                        }
                        if (host.isNullOrEmpty()) {
                            closeSession(s, abort = true)
                        } else {
                            s.targetHost = host
                            prepareFixedRead(s, 2, State.SOCKS5_PORT)
                        }
                    }
                }
                State.SOCKS5_PORT -> {
                    offset = consumeFixed(s, bytes, offset) { rawPort ->
                        val port = ((rawPort[0].toInt() and 0xFF) shl 8) or (rawPort[1].toInt() and 0xFF)
                        if (port !in 1..65535) {
                            closeSession(s, abort = true)
                        } else {
                            s.targetPort = port
                            startDnsAndConnect(s, s.targetHost, port, now)
                        }
                    }
                }
                State.HTTP_READ_HEADERS -> {
                    offset = consumeHttpHeaders(s, bytes, offset, now)
                }
                else -> break
            }
        }
    }

    private fun prepareFixedRead(s: Session, count: Int, nextState: State) {
        s.fixedNeed = count
        s.fixedBuf = ByteArrayOutputStream(count)
        s.state = nextState
    }

    private fun consumeFixed(
        s: Session,
        data: ByteArray,
        startOffset: Int,
        onComplete: (ByteArray) -> Unit
    ): Int {
        val buf = s.fixedBuf ?: ByteArrayOutputStream(s.fixedNeed).also { s.fixedBuf = it }
        val remain = s.fixedNeed - buf.size()
        val take = min(remain, data.size - startOffset)
        buf.write(data, startOffset, take)
        val newOffset = startOffset + take
        if (buf.size() >= s.fixedNeed) {
            val result = buf.toByteArray()
            s.fixedBuf = null
            s.fixedNeed = 0
            onComplete(result)
        }
        return newOffset
    }

    private fun consumeHttpHeaders(s: Session, data: ByteArray, startOffset: Int, now: Long): Int {
        val hb = s.headerBuf ?: return data.size
        var idx = startOffset
        var crlf = s.headerCrLfState
        var foundEnd = false

        while (idx < data.size) {
            val b = data[idx].toInt() and 0xFF
            hb.write(b)
            idx++
            if (hb.size() > MAX_HEADER_BYTES) {
                closeSession(s, abort = true)
                return data.size
            }
            crlf = when {
                crlf == 0 && b == 13 -> 1
                crlf == 1 && b == 10 -> 2
                crlf == 2 && b == 13 -> 3
                crlf == 3 && b == 10 -> 4
                b == 13 -> 1
                else -> 0
            }
            if (crlf == 4) {
                foundEnd = true
                break
            }
        }
        s.headerCrLfState = crlf

        if (!foundEnd) return idx

        val rawBytes = hb.toByteArray()
        s.headerBuf = null
        val headerEnd = rawBytes.size - 4
        if (headerEnd <= 0) {
            closeSession(s, abort = true)
            return data.size
        }

        val bodyPart = if (idx < data.size) data.copyOfRange(idx, data.size) else ByteArray(0)
        val headersStr = String(rawBytes, 0, headerEnd, StandardCharsets.ISO_8859_1)
        val lineBreakIdx = headersStr.indexOf("\r\n")
        val firstLine = if (lineBreakIdx >= 0) headersStr.substring(0, lineBreakIdx) else headersStr
        val parts = firstLine.trim().split(WHITESPACE_REGEX)
        if (parts.size < 2) {
            closeSession(s, abort = true)
            return data.size
        }

        val method = parts[0].uppercase(Locale.US)
        val target = parts[1]

        if (method == "CONNECT") {
            val parsed = parseHostPort(target, 443)
            if (parsed == null) {
                closeSession(s, abort = true)
                return data.size
            }
            s.protocol = Protocol.HTTP_CONNECT
            s.targetHost = parsed.first
            s.targetPort = parsed.second
            startDnsAndConnect(s, parsed.first, parsed.second, now)
        } else {
            val (cleanedHeaders, hostHeader) = cleanHttpHeaders(headersStr)
            val parsedHostPort: Pair<String, Int>?
            val path: String

            if (target.startsWith("http://", ignoreCase = true)) {
                val urlBody = target.substring(7)
                val slashIdx = urlBody.indexOf('/')
                val hostPart = if (slashIdx >= 0) urlBody.substring(0, slashIdx) else urlBody
                path = if (slashIdx >= 0) urlBody.substring(slashIdx) else "/"
                parsedHostPort = parseHostPort(hostPart, 80)
            } else if (target.startsWith("/") && !hostHeader.isNullOrEmpty()) {
                path = target
                parsedHostPort = parseHostPort(hostHeader, 80)
            } else {
                closeSession(s, abort = true)
                return data.size
            }

            if (parsedHostPort == null) {
                closeSession(s, abort = true)
                return data.size
            }

            val rebuiltHead = buildString(256) {
                append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
                for (h in cleanedHeaders) {
                    append(h).append("\r\n")
                }
                append("\r\n")
            }.toByteArray(StandardCharsets.ISO_8859_1)

            val payload = if (bodyPart.isEmpty()) {
                rebuiltHead
            } else {
                ByteArray(rebuiltHead.size + bodyPart.size).also {
                    System.arraycopy(rebuiltHead, 0, it, 0, rebuiltHead.size)
                    System.arraycopy(bodyPart, 0, it, rebuiltHead.size, bodyPart.size)
                }
            }

            s.protocol = Protocol.HTTP_PLAIN
            s.targetHost = parsedHostPort.first
            s.targetPort = parsedHostPort.second
            s.rebuiltHttpPayload = payload
            startDnsAndConnect(s, parsedHostPort.first, parsedHostPort.second, now)
        }
        return data.size
    }

    private fun parseHostPort(rawTarget: String, defaultPort: Int): Pair<String, Int>? {
        val target = rawTarget.trim()
        if (target.isEmpty()) return null
        val host: String
        val port: Int
        if (target.startsWith("[")) {
            val endIdx = target.indexOf(']')
            if (endIdx == -1) return null
            host = target.substring(1, endIdx)
            val rest = target.substring(endIdx + 1)
            port = when {
                rest.isEmpty() -> defaultPort
                rest.startsWith(":") -> rest.substring(1).toIntOrNull() ?: return null
                else -> return null
            }
        } else {
            val colonIdx = target.lastIndexOf(':')
            if (colonIdx >= 0) {
                host = target.substring(0, colonIdx)
                port = target.substring(colonIdx + 1).toIntOrNull() ?: return null
            } else {
                host = target
                port = defaultPort
            }
        }
        if (host.isEmpty() || port !in 1..65535) return null
        return host to port
    }

    private fun cleanHttpHeaders(headersStr: String): Pair<List<String>, String?> {
        val lines = headersStr.split("\r\n")
        val cleaned = ArrayList<String>(lines.size + 1)
        var hostHeader: String? = null
        for (i in 1 until lines.size) {
            val line = lines[i]
            val colon = line.indexOf(':')
            if (line.isEmpty() || colon <= 0) continue
            val lowerName = line.substring(0, colon).trim().lowercase(Locale.US)
            if (lowerName == "host") {
                hostHeader = line.substring(colon + 1).trim()
            }
            if (lowerName in HOP_AND_LEAK_HEADERS) continue
            cleaned.add(line)
        }
        // 1요청-1연결 강제로 다중 도메인 Keep-Alive 꼬임 원천 차단
        cleaned.add("Connection: close")
        return cleaned to hostHeader
    }

    // ============================================================
    // 비동기 DNS 해석 (60초 TTL, 최대 1000개) + 다중 IP 폴백 연결
    // ============================================================
    private fun startDnsAndConnect(s: Session, rawHost: String, port: Int, now: Long) {
        val host = rawHost.trim('[', ']')
        s.targetHost = host
        s.targetPort = port

        // 1) IP 리터럴이면 DNS 스레드 없이 즉시 연결
        val literal = tryParseIpLiteral(host)
        if (literal != null) {
            beginConnectTargets(s, listOf(literal), fromCache = false, now = now)
            return
        }

        // 2) DNS 캐시 조회 (selector 스레드 전용, 락 없음)
        val cached = dnsCache[host]
        if (cached != null && cached.expiresAtMs > now && cached.addresses.isNotEmpty()) {
            beginConnectTargets(s, cached.addresses, fromCache = true, now = now)
            return
        }

        // 3) 네트워크 바인딩 검사 (엄격 LTE/5G 모드일 때 Wi-Fi 누수 차단)
        val preferCell = preferCellularProvider()
        val net = if (preferCell) networkProvider() else null
        if (preferCell && net == null) {
            failConnect(s, now)
            return
        }

        val exec = dnsExecutor
        if (exec == null || exec.isShutdown) {
            failConnect(s, now)
            return
        }

        s.state = State.RESOLVING_DNS
        s.phaseDeadlineMs = now + HANDSHAKE_TIMEOUT_MS
        val gen = ++s.dnsGeneration

        exec.execute {
            val resolved: List<InetAddress> = try {
                val arr = if (net != null) net.getAllByName(host) else InetAddress.getAllByName(host)
                dedupeAddresses(arr)
            } catch (_: Throwable) {
                emptyList()
            }

            eventQueue.offer {
                if (s.state != State.RESOLVING_DNS || s.dnsGeneration != gen) return@offer
                val finishNow = SystemClock.elapsedRealtime()
                if (resolved.isEmpty()) {
                    failConnect(s, finishNow)
                } else {
                    if (dnsCache.size >= DNS_CACHE_MAX) {
                        val oldestKey = dnsCache.keys.iterator()
                        if (oldestKey.hasNext()) {
                            oldestKey.next()
                            oldestKey.remove()
                        }
                    }
                    dnsCache[host] = DnsCacheEntry(finishNow + DNS_CACHE_TTL_MS, resolved)
                    cachedDnsSize.set(dnsCache.size)
                    beginConnectTargets(s, resolved, fromCache = false, now = finishNow)
                }
            }
            try { selector?.wakeup() } catch (_: Throwable) {}
        }
    }

    private fun dedupeAddresses(arr: Array<InetAddress>): List<InetAddress> {
        val seen = HashSet<String>(arr.size)
        val out = ArrayList<InetAddress>(arr.size)
        for (addr in arr) {
            val key = "${addr.javaClass.name}:${addr.hostAddress}"
            if (seen.add(key)) {
                out.add(addr)
            }
        }
        return out
    }

    private fun tryParseIpLiteral(host: String): InetAddress? {
        if (host.isEmpty()) return null
        // IPv4 빠른 판별
        val parts = host.split('.')
        if (parts.size == 4) {
            val bytes = ByteArray(4)
            for (i in 0 until 4) {
                val p = parts[i]
                if (p.isEmpty() || p.length > 3) return null
                val v = p.toIntOrNull() ?: return null
                if (v !in 0..255) return null
                bytes[i] = v.toByte()
            }
            return try { InetAddress.getByAddress(bytes) } catch (_: Throwable) { null }
        }
        // IPv6 판별 (':' 포함 시에만 파싱)
        if (host.contains(':') && host.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) {
            return try { InetAddress.getByName(host) } catch (_: Throwable) { null }
        }
        return null
    }

    private fun beginConnectTargets(s: Session, targets: List<InetAddress>, fromCache: Boolean, now: Long) {
        s.candidateTargets = targets
        s.nextTargetIndex = 0
        s.dnsFromCache = fromCache
        s.perTryTimeoutMs = max(4_000L, CONNECT_TIMEOUT_MS / min(targets.size, 3))
        s.state = State.CONNECTING_REMOTE
        tryNextRemoteTarget(s, now)
    }

    private fun tryNextRemoteTarget(s: Session, now: Long = SystemClock.elapsedRealtime()) {
        // 기존 시도 중인 원격 채널 정리
        s.remoteKey?.let {
            try { it.cancel() } catch (_: Throwable) {}
            s.remoteKey = null
        }
        s.remoteChannel?.let {
            safeCloseChannel(it, abort = true)
            s.remoteChannel = null
        }

        val sel = selector ?: run {
            closeSession(s, abort = true)
            return
        }

        val preferCell = preferCellularProvider()
        val net = if (preferCell) networkProvider() else null
        if (preferCell && net == null) {
            failConnect(s, now)
            return
        }

        while (s.nextTargetIndex < s.candidateTargets.size) {
            val addr = s.candidateTargets[s.nextTargetIndex++]
            var ch: SocketChannel? = null
            try {
                ch = SocketChannel.open()
                // 반드시 non-blocking 전환 및 connect 전에 Network 바인딩 수행
                if (net != null) {
                    net.bindSocket(ch.socket())
                }
                ch.configureBlocking(false)
                tuneSocket(ch)

                val connected = ch.connect(InetSocketAddress(addr, s.targetPort))
                s.remoteChannel = ch
                s.remoteLastActivityMs = now
                s.phaseDeadlineMs = now + s.perTryTimeoutMs
                if (connected) {
                    val key = ch.register(sel, SelectionKey.OP_READ, s)
                    s.remoteKey = key
                    onRemoteConnected(s, now)
                    return
                } else {
                    val key = ch.register(sel, SelectionKey.OP_CONNECT, s)
                    s.remoteKey = key
                    return
                }
            } catch (_: Throwable) {
                safeCloseChannel(ch, abort = true)
                s.remoteChannel = null
                s.remoteKey = null
            }
        }

        // 모든 IP 연결 실패 시 캐시 무효화 (원본 Python과 동일)
        dnsCache.remove(s.targetHost)
        cachedDnsSize.set(dnsCache.size)
        failConnect(s, now)
    }

    private fun failConnect(s: Session, now: Long) {
        when (s.protocol) {
            Protocol.SOCKS5 -> enqueueClientAndClose(s, SOCKS5_CONN_REFUSED, now)
            Protocol.HTTP_CONNECT, Protocol.HTTP_PLAIN -> enqueueClientAndClose(s, HTTP_502_BAD_GATEWAY, now)
            Protocol.UNKNOWN -> closeSession(s, abort = true)
        }
    }

    private fun onRemoteConnected(s: Session, now: Long) {
        s.candidateTargets = emptyList()
        s.state = State.RELAYING
        s.clientLastActivityMs = now
        s.remoteLastActivityMs = now
        s.halfCloseDeadlineMs = 0L

        when (s.protocol) {
            Protocol.SOCKS5 -> s.clientOut.enqueue(SOCKS5_OK)
            Protocol.HTTP_CONNECT -> s.clientOut.enqueue(HTTP_200_ESTABLISHED)
            Protocol.HTTP_PLAIN -> {
                s.rebuiltHttpPayload?.let {
                    s.remoteOut.enqueue(it)
                    s.rebuiltHttpPayload = null
                }
            }
            Protocol.UNKNOWN -> {
                closeSession(s, abort = true)
                return
            }
        }
        flushClientOut(s, now)
        flushRemoteOut(s, now)
        if (s.state != State.CLOSED) {
            updateInterestOps(s)
        }
    }

    // ============================================================
    // 양방향 무손실 스트리밍 파이프 (Half-Close + 백프레셔 + abort)
    // ============================================================
    private fun readRelayDirection(s: Session, fromClient: Boolean, readBuf: ByteBuffer, now: Long) {
        val src = if (fromClient) s.clientChannel else s.remoteChannel ?: return
        val dstQueue = if (fromClient) s.remoteOut else s.clientOut

        readBuf.clear()
        val n = try {
            src.read(readBuf)
        } catch (_: IOException) {
            closeSession(s, abort = true)
            return
        }

        if (n < 0) {
            if (fromClient) {
                s.clientEofIn = true
                if (s.remoteOut.isEmpty()) {
                    sendHalfClose(s, toRemote = true)
                }
                if (!s.remoteEofIn && s.halfCloseDeadlineMs == 0L) {
                    s.halfCloseDeadlineMs = now + HALF_CLOSE_TIMEOUT_MS
                }
            } else {
                s.remoteEofIn = true
                if (s.clientOut.isEmpty()) {
                    sendHalfClose(s, toRemote = false)
                }
                if (!s.clientEofIn && s.halfCloseDeadlineMs == 0L) {
                    s.halfCloseDeadlineMs = now + HALF_CLOSE_TIMEOUT_MS
                }
            }
            if (s.clientEofIn && s.remoteEofIn && s.clientOut.isEmpty() && s.remoteOut.isEmpty()) {
                closeSession(s, abort = false)
            }
            return
        }

        if (n == 0) return

        readBuf.flip()
        val arr = readBuf.array()
        dstQueue.enqueue(arr, 0, n)

        val nowWall = System.currentTimeMillis()
        if (fromClient) {
            s.clientLastActivityMs = now
            totalBytesUp.addAndGet(n.toLong())
            devicesMap[s.clientIp]?.let {
                it.bytesUp.addAndGet(n.toLong())
                it.lastSeenMs.set(nowWall)
            }
            flushRemoteOut(s, now)
        } else {
            s.remoteLastActivityMs = now
            totalBytesDown.addAndGet(n.toLong())
            devicesMap[s.clientIp]?.let {
                it.bytesDown.addAndGet(n.toLong())
                it.lastSeenMs.set(nowWall)
            }
            flushClientOut(s, now)
        }
    }

    private fun flushClientOut(s: Session, now: Long) {
        if (s.clientOut.isEmpty()) return
        try {
            val written = s.clientOut.flushTo(s.clientChannel)
            if (written > 0) s.clientLastActivityMs = now
        } catch (_: IOException) {
            closeSession(s, abort = true)
            return
        }
        if (s.clientOut.isEmpty()) {
            if (s.state == State.CLOSING_AFTER_FLUSH) {
                closeSession(s, abort = false)
                return
            }
            if (s.remoteEofIn && !s.clientFinSent) {
                sendHalfClose(s, toRemote = false)
            }
            if (s.clientEofIn && s.remoteEofIn && s.remoteOut.isEmpty()) {
                closeSession(s, abort = false)
            }
        }
    }

    private fun flushRemoteOut(s: Session, now: Long) {
        val remote = s.remoteChannel ?: return
        if (s.remoteOut.isEmpty()) return
        try {
            val written = s.remoteOut.flushTo(remote)
            if (written > 0) s.remoteLastActivityMs = now
        } catch (_: IOException) {
            closeSession(s, abort = true)
            return
        }
        if (s.remoteOut.isEmpty()) {
            if (s.clientEofIn && !s.remoteFinSent) {
                sendHalfClose(s, toRemote = true)
            }
            if (s.clientEofIn && s.remoteEofIn && s.clientOut.isEmpty()) {
                closeSession(s, abort = false)
            }
        }
    }

    private fun sendHalfClose(s: Session, toRemote: Boolean) {
        try {
            if (toRemote) {
                if (!s.remoteFinSent) {
                    s.remoteChannel?.shutdownOutput()
                    s.remoteFinSent = true
                }
            } else {
                if (!s.clientFinSent) {
                    s.clientChannel.shutdownOutput()
                    s.clientFinSent = true
                }
            }
        } catch (_: Throwable) {
            if (toRemote) s.remoteFinSent = true else s.clientFinSent = true
        }
    }

    private fun updateInterestOps(s: Session) {
        if (s.state == State.CLOSED) return

        // Client key ops
        if (s.clientKey.isValid) {
            var ops = 0
            if (!s.clientOut.isEmpty()) {
                ops = ops or SelectionKey.OP_WRITE
            }
            val canReadClient = when (s.state) {
                State.RELAYING -> !s.clientEofIn && s.remoteOut.totalBytes < MAX_PENDING_BYTES
                State.RESOLVING_DNS, State.CONNECTING_REMOTE, State.CLOSING_AFTER_FLUSH -> false
                else -> true
            }
            if (canReadClient) {
                ops = ops or SelectionKey.OP_READ
            }
            setKeyOps(s.clientKey, ops)
        }

        // Remote key ops
        val rk = s.remoteKey
        if (rk != null && rk.isValid) {
            val ops = when (s.state) {
                State.CONNECTING_REMOTE -> SelectionKey.OP_CONNECT
                State.RELAYING -> {
                    var o = 0
                    if (!s.remoteOut.isEmpty()) {
                        o = o or SelectionKey.OP_WRITE
                    }
                    if (!s.remoteEofIn && s.clientOut.totalBytes < MAX_PENDING_BYTES) {
                        o = o or SelectionKey.OP_READ
                    }
                    o
                }
                else -> 0
            }
            setKeyOps(rk, ops)
        }
    }

    private fun setKeyOps(key: SelectionKey, newOps: Int) {
        try {
            if (key.interestOps() != newOps) {
                key.interestOps(newOps)
            }
        } catch (_: CancelledKeyException) {
        }
    }

    private fun enqueueClientAndClose(s: Session, data: ByteArray, now: Long) {
        s.clientOut.enqueue(data)
        s.state = State.CLOSING_AFTER_FLUSH
        s.phaseDeadlineMs = now + FLUSH_CLOSE_TIMEOUT_MS
        flushClientOut(s, now)
        if (s.state != State.CLOSED) {
            updateInterestOps(s)
        }
    }

    private fun closeSession(s: Session, abort: Boolean) {
        if (s.state == State.CLOSED) return
        s.state = State.CLOSED
        s.dnsGeneration++
        s.fixedBuf = null
        s.headerBuf = null
        s.rebuiltHttpPayload = null
        s.candidateTargets = emptyList()
        s.clientOut.clear()
        s.remoteOut.clear()

        try { s.clientKey.cancel() } catch (_: Throwable) {}
        safeCloseChannel(s.clientChannel, abort = abort)

        s.remoteKey?.let {
            try { it.cancel() } catch (_: Throwable) {}
            s.remoteKey = null
        }
        s.remoteChannel?.let {
            safeCloseChannel(it, abort = abort)
            s.remoteChannel = null
        }

        if (activeSessionsSet.remove(s)) {
            activeSessions.set(activeSessionsSet.size)
            devicesMap[s.clientIp]?.let {
                val remain = it.activeSessions.decrementAndGet()
                if (remain < 0) it.activeSessions.set(0)
                it.lastSeenMs.set(System.currentTimeMillis())
            }
        }
    }

    // ============================================================
    // 소켓 커널 최적화 및 안전 회수
    // ============================================================
    private fun tuneSocket(channel: SocketChannel) {
        val socket = channel.socket() ?: return
        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            // 모바일 망 전환(LTE<->5G) 시 죽은 소켓 60초 내 자동 정리 (30s / 10s / 3)
            val fd = extractFileDescriptor(channel, socket)
            if (fd != null) {
                try { Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPIDLE, 30) } catch (_: Throwable) {}
                try { Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPINTVL, 10) } catch (_: Throwable) {}
                try { Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPCNT, 3) } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {
        }
    }

    private fun extractFileDescriptor(channel: SocketChannel, socket: Socket): FileDescriptor? {
        try {
            val m = channel.javaClass.getMethod("getFD")
            val fd = m.invoke(channel)
            if (fd is FileDescriptor) return fd
        } catch (_: Throwable) {
        }
        try {
            val m = socket.javaClass.getMethod("getFileDescriptor\$")
            val fd = m.invoke(socket)
            if (fd is FileDescriptor) return fd
        } catch (_: Throwable) {
        }
        return null
    }

    private fun safeCloseChannel(channel: SocketChannel?, abort: Boolean) {
        if (channel == null) return
        try {
            if (abort) {
                try {
                    channel.socket()?.setSoLinger(true, 0)
                } catch (_: Throwable) {
                }
            }
            if (channel.isOpen) {
                channel.close()
            }
        } catch (_: Throwable) {
        }
    }
}
