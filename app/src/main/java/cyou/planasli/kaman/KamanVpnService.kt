package cyou.planasli.kaman

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Kaman tunnel service.
 *
 * One TUN device for the whole session; the UDP socket and the
 * cryptographic session can be replaced underneath it (reconnect,
 * network change, key rotation) without dropping the tunnel.
 */
class KamanVpnService : VpnService() {

    companion object {
        private const val TAG = "KamanVPN"
        const val ACTION_CONNECT = "cyou.planasli.kaman.CONNECT"
        const val ACTION_DISCONNECT = "cyou.planasli.kaman.DISCONNECT"
        const val EXTRA_LINK = "link"
        private const val CHANNEL_ID = "kaman_tunnel"
        private const val NOTIFICATION_ID = 77
        private const val KEEPALIVE_SECONDS = 20L
        private const val DEAD_PEER_MS = 75_000L
        private const val REHANDSHAKE_MINUTES = 8L

        fun start(context: Context, link: String) {
            val intent = Intent(context, KamanVpnService::class.java)
                .setAction(ACTION_CONNECT)
                .putExtra(EXTRA_LINK, link)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, KamanVpnService::class.java)
                .setAction(ACTION_DISCONNECT)
            context.startService(intent)
        }
    }

    private val running = AtomicBoolean(false)
    private val rxBytes = AtomicLong(0)
    private val txBytes = AtomicLong(0)

    @Volatile private var link: KamanLink? = null
    @Volatile private var tun: ParcelFileDescriptor? = null
    @Volatile private var socket: DatagramSocket? = null
    @Volatile private var session: Session? = null
    @Volatile private var pending: Protocol.PendingHandshake? = null
    @Volatile private var serverAddress: InetSocketAddress? = null
    @Volatile private var reconnectRequested = false
    @Volatile private var lastReconnectAt = 0L

    private var scheduler: ScheduledExecutorService? = null
    private var workerThreads = mutableListOf<Thread>()
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var sawFirstNetwork = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                shutdown(userInitiated = true)
                return START_NOT_STICKY
            }
            ACTION_CONNECT -> {
                val raw = intent.getStringExtra(EXTRA_LINK)
                if (raw.isNullOrBlank()) {
                    shutdown(userInitiated = true)
                    return START_NOT_STICKY
                }
                if (running.get()) {
                    // Already up (or coming up): ignore duplicate taps.
                    return START_STICKY
                }
                val parsed = try {
                    KamanLink.parse(raw)
                } catch (e: Exception) {
                    Status.update {
                        it.copy(state = TunnelState.ERROR, message = e.message ?: "لینک معتبر نیست")
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }
                link = parsed
                startTunnel(parsed)
            }
            else -> {
                // Restarted by the system with no intent: nothing to resume
                // safely without a link, so stop cleanly.
                if (!running.get()) stopSelf()
            }
        }
        return START_STICKY
    }

    override fun onRevoke() {
        shutdown(userInitiated = true)
        super.onRevoke()
    }

    override fun onDestroy() {
        shutdown(userInitiated = false)
        super.onDestroy()
    }

    private fun startTunnel(parsed: KamanLink) {
        running.set(true)
        rxBytes.set(0)
        txBytes.set(0)
        Status.update {
            TunnelStatus(
                state = TunnelState.CONNECTING,
                message = "در حال اتصال…",
                serverName = parsed.name,
                endpoint = "${parsed.server}:${parsed.port}",
                tunnelIp = parsed.ip
            )
        }
        startForeground(NOTIFICATION_ID, buildNotification("در حال اتصال به ${parsed.name}…"))

        // Handshake FIRST, TUN only after the server answers. Establishing
        // the TUN before the handshake blackholes every app's traffic
        // (including the user's SSH terminal) while connecting/retrying,
        // and if the server never answers the phone stays offline.
        // Once established, the TUN stays up across reconnects.
        spawn("kaman-manager") { managerLoop(parsed) }
    }

    /** Establishes the TUN device once, after the first handshake. */
    @Synchronized
    private fun ensureTun(parsed: KamanLink): Boolean {
        if (tun != null) return true
        val descriptor = try {
            Builder()
                .setSession("Kaman · ${parsed.name}")
                .setMtu(parsed.mtu)
                .addAddress(parsed.ip, 24)
                .addRoute("0.0.0.0", 0)
                .addDnsServer(parsed.dns)
                .apply {
                    // Blackhole IPv6 so nothing leaks outside the tunnel.
                    try { addRoute("::", 0) } catch (_: Exception) { }
                    try { addDisallowedApplication(packageName) } catch (_: Exception) { }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        setMetered(false)
                    }
                }
                .establish()
        } catch (e: Exception) {
            Log.e(TAG, "establish failed", e)
            null
        } ?: return false
        tun = descriptor

        scheduler = Executors.newScheduledThreadPool(2)
        scheduler?.scheduleWithFixedDelay(
            { safeTick() }, KEEPALIVE_SECONDS, KEEPALIVE_SECONDS, TimeUnit.SECONDS
        )
        scheduler?.scheduleWithFixedDelay(
            { safeRehandshake() }, REHANDSHAKE_MINUTES, REHANDSHAKE_MINUTES, TimeUnit.MINUTES
        )
        registerNetworkCallback()
        spawn("kaman-tun-reader") { tunReaderLoop(descriptor) }
        return true
    }

    /**
     * Owns the UDP socket lifecycle: connect, handshake, watch for a
     * dead peer or a reconnect request, then rebuild with backoff.
     * The TUN device stays up across all of it.
     */
    private fun managerLoop(parsed: KamanLink) {
        var backoffMs = 1_000L
        while (running.get()) {
            try {
                val address = InetSocketAddress(
                    InetAddress.getByName(parsed.server), parsed.port
                )
                serverAddress = address
                val sock = DatagramSocket()
                if (!protect(sock)) {
                    Log.w(TAG, "protect() returned false")
                }
                sock.connect(address)
                sock.soTimeout = 1_000
                socket = sock

                val established = handshake(sock, parsed)
                if (established == null) {
                    sock.close()
                    socket = null
                    if (!running.get()) break
                    Status.update {
                        it.copy(
                            state = TunnelState.RECONNECTING,
                            message = "سرور جواب نداد؛ تلاش دوباره…"
                        )
                    }
                    sleepInterruptibly(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
                    continue
                }
                session = established
                if (!ensureTun(parsed)) {
                    Status.update {
                        it.copy(state = TunnelState.ERROR, message = "ساخت تونل ناموفق بود؛ مجوز VPN را بررسی کن")
                    }
                    running.set(false)
                    try { sock.close() } catch (_: Exception) { }
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    break
                }
                backoffMs = 1_000L
                reconnectRequested = false
                Status.update {
                    it.copy(
                        state = TunnelState.CONNECTED,
                        message = "شما محافظت می‌شوید",
                        connectedSince = System.currentTimeMillis()
                    )
                }
                updateNotification("متصل به ${parsed.name} · ${parsed.server}:${parsed.port}")

                netReaderLoop(sock) // blocks until socket dies / reconnect

                session = null
                pending = null
                try { sock.close() } catch (_: Exception) { }
                if (socket === sock) socket = null
                if (!running.get()) break
                Status.update {
                    it.copy(state = TunnelState.RECONNECTING, message = "اتصال قطع شد؛ در حال وصل‌شدن دوباره…")
                }
                sleepInterruptibly(800)
            } catch (e: Exception) {
                if (!running.get()) break
                Log.w(TAG, "manager loop error", e)
                Status.update {
                    it.copy(
                        state = TunnelState.RECONNECTING,
                        message = "خطای شبکه؛ تلاش دوباره…"
                    )
                }
                sleepInterruptibly(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
            }
        }
    }

    /** Sends msg1 (fresh ephemeral each try) and waits for msg2. */
    private fun handshake(sock: DatagramSocket, parsed: KamanLink): Session? {
        repeat(3) {
            if (!running.get()) return null
            val (msg1, pend) = Protocol.buildMsg1(parsed.privateKey, parsed.serverKey)
            pending = pend
            try {
                sock.send(DatagramPacket(msg1, msg1.size))
            } catch (e: Exception) {
                Log.w(TAG, "msg1 send failed", e)
                return null
            }
            val deadline = System.currentTimeMillis() + 3_000
            val buffer = ByteArray(2048)
            while (running.get() && System.currentTimeMillis() < deadline) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    sock.receive(packet)
                    val data = packet.data.copyOf(packet.length)
                    val (sess, assignedIp) = Protocol.finishMsg2(data, pend)
                    if (assignedIp != parsed.ip) {
                        Log.w(TAG, "server assigned $assignedIp, link says ${parsed.ip}")
                    }
                    pending = null
                    return sess
                } catch (e: java.net.SocketTimeoutException) {
                    // keep waiting until deadline
                } catch (e: Exception) {
                    // Not our msg2 (stale/forged packet): keep waiting.
                    Log.d(TAG, "ignoring packet during handshake: ${e.message}")
                }
            }
        }
        pending = null
        return null
    }

    private fun netReaderLoop(sock: DatagramSocket) {
        val tunOut = FileOutputStream(tun!!.fileDescriptor)
        val buffer = ByteArray(65535)
        while (running.get() && socket === sock && !reconnectRequested) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                sock.receive(packet)
                val data = packet.data.copyOf(packet.length)

                // A re-handshake may be in flight on this socket.
                val pend = pending
                if (pend != null && (session == null ||
                        !data.copyOfRange(0, Protocol.SESSION_ID_LEN).contentEquals(session!!.id))
                ) {
                    try {
                        val (sess, _) = Protocol.finishMsg2(data, pend)
                        session = sess
                        pending = null
                        Log.i(TAG, "session keys rotated")
                        continue
                    } catch (_: Exception) {
                        // fall through to normal data handling
                    }
                }

                val sess = session ?: continue
                if (data.size < Protocol.SESSION_ID_LEN) continue
                if (!data.copyOfRange(0, Protocol.SESSION_ID_LEN).contentEquals(sess.id)) continue
                val (type, payload) = try {
                    sess.open(data)
                } catch (_: Exception) {
                    continue // forged / replayed / corrupted: drop silently
                }
                if (type == Protocol.PKT_DATA && payload.isNotEmpty()) {
                    tunOut.write(payload)
                    rxBytes.addAndGet(payload.size.toLong())
                    publishStats()
                }
            } catch (e: java.net.SocketTimeoutException) {
                // Periodic wake-up to notice reconnect requests / dead peer.
                val sess = session
                if (sess != null &&
                    System.currentTimeMillis() - sess.lastRxAt > DEAD_PEER_MS
                ) {
                    Log.w(TAG, "dead peer, reconnecting")
                    return
                }
            } catch (e: Exception) {
                if (running.get()) Log.w(TAG, "net reader error", e)
                return
            }
        }
    }

    private fun tunReaderLoop(descriptor: ParcelFileDescriptor) {
        val tunIn = FileInputStream(descriptor.fileDescriptor)
        val buffer = ByteArray(32767)
        while (running.get()) {
            val length = try {
                tunIn.read(buffer)
            } catch (e: Exception) {
                if (running.get()) Log.w(TAG, "tun read error", e)
                break
            }
            if (length <= 0) {
                if (length < 0) break
                continue
            }
            val sess = session
            val sock = socket
            val parsed = link
            if (sess == null || sock == null || parsed == null) {
                continue // not connected yet: drop, upper layers retry
            }
            try {
                val sealed = sess.seal(
                    Protocol.PKT_DATA, buffer.copyOf(length), parsed.pad
                )
                sock.send(DatagramPacket(sealed, sealed.size))
                txBytes.addAndGet(length.toLong())
                publishStats()
            } catch (e: Exception) {
                Log.d(TAG, "send failed: ${e.message}")
                reconnectRequested = true
            }
        }
    }

    private fun safeTick() {
        try {
            val sess = session ?: return
            val sock = socket ?: return
            val parsed = link ?: return
            if (!running.get()) return
            val sealed = sess.seal(Protocol.PKT_KEEPALIVE, ByteArray(0), parsed.pad)
            sock.send(DatagramPacket(sealed, sealed.size))
        } catch (e: Exception) {
            Log.d(TAG, "keepalive failed: ${e.message}")
            reconnectRequested = true
        }
    }

    private fun safeRehandshake() {
        try {
            val sock = socket ?: return
            val parsed = link ?: return
            if (!running.get() || session == null) return
            val (msg1, pend) = Protocol.buildMsg1(parsed.privateKey, parsed.serverKey)
            pending = pend
            sock.send(DatagramPacket(msg1, msg1.size))
            // netReaderLoop swaps the session when msg2 arrives. If it
            // never arrives, the dead-peer check triggers a reconnect.
            scheduler?.schedule({
                if (pending === pend) {
                    pending = null
                    Log.w(TAG, "re-handshake timed out")
                }
            }, 10, TimeUnit.SECONDS)
        } catch (e: Exception) {
            Log.d(TAG, "re-handshake failed: ${e.message}")
        }
    }

    private fun registerNetworkCallback() {
        try {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!sawFirstNetwork) {
                        sawFirstNetwork = true
                        return
                    }
                    // Wi-Fi <-> mobile switch: rebuild the socket so the
                    // tunnel roams instead of dying silently. Debounced.
                    val now = System.currentTimeMillis()
                    if (running.get() && session != null && now - lastReconnectAt > 3_000) {
                        lastReconnectAt = now
                        Log.i(TAG, "network changed, roaming")
                        reconnectRequested = true
                        try { socket?.close() } catch (_: Exception) { }
                    }
                }
            }
            networkCallback = callback
            cm.registerDefaultNetworkCallback(callback)
        } catch (e: Exception) {
            Log.w(TAG, "network callback failed", e)
        }
    }

    private fun publishStats() {
        Status.update { it.copy(rxBytes = rxBytes.get(), txBytes = txBytes.get()) }
    }

    private fun sleepInterruptibly(ms: Long) {
        var remaining = ms
        while (remaining > 0 && running.get()) {
            val step = remaining.coerceAtMost(200)
            try { Thread.sleep(step) } catch (_: InterruptedException) { return }
            remaining -= step
        }
    }

    private fun spawn(name: String, block: () -> Unit) {
        val thread = Thread(block, name).apply { isDaemon = true; start() }
        synchronized(workerThreads) { workerThreads.add(thread) }
    }

    @Synchronized
    private fun shutdown(userInitiated: Boolean) {
        if (!running.getAndSet(false)) {
            // Still make sure the foreground state is cleaned up.
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) { }
            stopSelf()
            return
        }
        // Best-effort goodbye so the server drops the session at once.
        try {
            val sess = session
            val sock = socket
            val parsed = link
            if (sess != null && sock != null && parsed != null) {
                val sealed = sess.seal(Protocol.PKT_CLOSE, ByteArray(0), parsed.pad)
                sock.send(DatagramPacket(sealed, sealed.size))
            }
        } catch (_: Exception) { }

        session = null
        pending = null
        try { socket?.close() } catch (_: Exception) { }
        socket = null
        try { tun?.close() } catch (_: Exception) { }
        tun = null
        scheduler?.shutdownNow()
        scheduler = null
        networkCallback?.let {
            try {
                getSystemService(ConnectivityManager::class.java)
                    ?.unregisterNetworkCallback(it)
            } catch (_: Exception) { }
        }
        networkCallback = null
        sawFirstNetwork = false
        synchronized(workerThreads) {
            workerThreads.forEach { it.interrupt() }
            workerThreads.clear()
        }
        Status.update {
            TunnelStatus(
                state = TunnelState.DISCONNECTED,
                message = if (userInitiated) "قطع شد" else ""
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildNotification(text: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            manager.getNotificationChannel(CHANNEL_ID) == null
        ) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Kaman", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, KamanVpnService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        @Suppress("DEPRECATION")
        val builder: Notification.Builder =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, CHANNEL_ID)
            } else {
                Notification.Builder(this)
            }
        return builder
            .setSmallIcon(R.drawable.ic_power)
            .setContentTitle("Kaman")
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, "قطع اتصال", stopIntent)
            .build()
    }

    private fun updateNotification(text: String) {
        try {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(text))
        } catch (_: Exception) { }
    }
}
