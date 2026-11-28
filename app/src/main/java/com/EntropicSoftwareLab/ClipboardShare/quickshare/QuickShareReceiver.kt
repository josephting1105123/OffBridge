package com.EntropicSoftwareLab.ClipboardShare.quickshare

import com.EntropicSoftwareLab.ClipboardShare.Ports
import com.EntropicSoftwareLab.ClipboardShare.transport.TransportDiag
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * TCP server on [Ports.QUICK_SHARE] accepting Quick Share connections over LAN. Receive only.
 * NSD advertisement lives separately in [QuickShareNsdAdvertiser].
 */
class QuickShareReceiver(
    private val listener: QuickShareListener,
    private val sinkFactory: () -> QuickShareSink,
    private val requestedPort: Int = Ports.QUICK_SHARE,
    private val isDiscoverable: () -> Boolean = { true },
    private val usableSpaceBytes: () -> Long = { 0L },
) {
    /** A live connection and the socket under it, which the owner may close to cancel. */
    private class Active(val connection: QuickShareConnection, val socket: Socket) {
        @Volatile var reader: Thread? = null
    }

    private val active = ConcurrentHashMap<String, Active>()
    // When each host last raised prompts that were never accepted. Survives stop/start.
    private val unaccepted = ConcurrentHashMap<InetAddress, List<Long>>()
    @Volatile private var serverSocket: ServerSocket? = null
    private var watchdog: ScheduledExecutorService? = null
    private var acceptThread: Thread? = null

    @Volatile var lastBindError: String? = null
        private set

    val isAlive: Boolean get() = serverSocket?.isClosed == false

    /** The bound TCP port, or null while stopped. */
    val port: Int? get() = serverSocket?.takeUnless { it.isClosed }?.localPort

    fun socketFor(sessionId: String): Socket? = active[sessionId]?.socket

    fun connection(sessionId: String): QuickShareConnection? = active[sessionId]?.connection

    @Synchronized
    fun start() {
        if (isAlive) return
        stop() // clears out whatever a dead accept loop left behind
        val server = try {
            // No reuseAddress: on Windows (host unit tests) it would let two sockets share the port.
            ServerSocket().apply { bind(InetSocketAddress(requestedPort)) }
        } catch (e: Exception) {
            lastBindError = e.message ?: e.toString()
            quickShareLog("QuickShare: bind of TCP $requestedPort failed (${e.message}); not visible to Quick Share")
            return
        }
        lastBindError = null
        serverSocket = server
        watchdog = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "quickshare-watchdog").apply { isDaemon = true }
        }.also {
            // Only ever closes sockets, so one stuck connection can't delay the others.
            it.scheduleWithFixedDelay(::closeOverdue, 1, 1, TimeUnit.SECONDS)
        }
        acceptThread = thread(isDaemon = true, name = "quickshare-accept") { acceptLoop(server) }
    }

    @Synchronized
    fun stop() {
        val server = serverSocket
        serverSocket = null
        runCatching { server?.close() }
        watchdog?.shutdownNow()
        watchdog = null
        val open = active.values.toList()
        open.forEach {
            // Close only: telling the sender could block the caller (often the UI thread).
            it.connection.abort(QuickShareOutcome.Failed("Quick Share was turned off"))
        }
        // The readers delete their part files on the way out. They are daemon threads, so on app
        // exit they only get to if we wait. One deadline for all of them.
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WORKER_JOIN_TIMEOUT_MS)
        open.forEach {
            val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (left > 0) runCatching { it.reader?.join(left) }
        }
        runCatching { acceptThread?.join(WORKER_JOIN_TIMEOUT_MS) }
        acceptThread = null
    }

    /** Closes any open Quick Share sockets when discoverability is turned off. */
    fun closeOpenConnections(reason: String = "Device is not discoverable") {
        active.values.toList().forEach {
            runCatching { it.connection.abort(QuickShareOutcome.Failed(reason)) }
        }
    }

    private fun acceptLoop(server: ServerSocket) {
        try {
            while (!server.isClosed) {
                admit(server.accept())
            }
        } catch (e: Exception) {
            if (serverSocket === server) quickShareLog("QuickShare: accept loop stopped: ${e.message}")
        } finally {
            runCatching { server.close() }
        }
    }

    private fun admit(socket: Socket) {
        if (!isDiscoverable()) {
            runCatching { socket.close() }
            return
        }
        val address: InetAddress = socket.inetAddress ?: run {
            runCatching { socket.close() }
            return
        }
        // Nothing is authenticated at this point, so limit how much one host, or all of them, can hold open.
        // A stranger who keeps raising prompts nobody accepts stops being heard for a while.
        if (recentUnaccepted(address).size >= MAX_UNACCEPTED_OFFERS || active.size >= MAX_CONNECTIONS ||
            active.values.count { it.socket.inetAddress == address } >= MAX_CONNECTIONS_PER_HOST
        ) {
            runCatching { socket.close() }
            return
        }
        val connection = try {
            socket.tcpNoDelay = true
            QuickShareConnection(
                input = BufferedInputStream(socket.getInputStream(), 64 * 1024),
                output = socket.getOutputStream(),
                closeTransport = { runCatching { socket.close() } },
                listener = countingListener(address),
                sink = sinkFactory(),
                usableSpaceBytes = usableSpaceBytes,
            )
        } catch (e: Exception) {
            runCatching { socket.close() }
            return
        }
        val entry = Active(connection, socket)
        active[connection.sessionId] = entry
        // A separate ticker, because a keep-alive write can block if the sender stops reading.
        val ticker = thread(isDaemon = true, name = "quickshare-keepalive") {
            try {
                while (!socket.isClosed) {
                    Thread.sleep(TICK_MS)
                    connection.tick()
                }
            } catch (_: InterruptedException) {
            }
        }
        val reader = thread(start = false, isDaemon = true, name = "quickshare-connection") {
            try {
                connection.run()
            } finally {
                ticker.interrupt()
                active.remove(connection.sessionId)
            }
        }
        entry.reader = reader
        reader.start()
    }

    private fun recentUnaccepted(host: InetAddress): List<Long> {
        val now = System.nanoTime()
        return unaccepted[host].orEmpty().filter { now - it < UNACCEPTED_WINDOW_NANOS }
    }

    /** [listener], plus a note of each offer from [host] that ended without being accepted. */
    private fun countingListener(host: InetAddress) = object : QuickShareListener {
        @Volatile private var offered = false

        override fun onOffer(connection: QuickShareConnection, offer: QuickShareOffer) {
            offered = true
            listener.onOffer(connection, offer)
        }

        override fun onProgress(connection: QuickShareConnection, progress: QuickShareProgress) =
            listener.onProgress(connection, progress)

        override fun onFinished(connection: QuickShareConnection, outcome: QuickShareOutcome) {
            if (connection.wasAccepted) {
                unaccepted.remove(host)
            } else if (offered && serverSocket != null) { // not when we are the ones shutting down
                unaccepted[host] = recentUnaccepted(host) + System.nanoTime()
            }
            listener.onFinished(connection, outcome)
        }
    }

    private fun closeOverdue() {
        active.values.forEach {
            // abort() records the outcome before closing the socket, so the reader thread can't
            // report the resulting I/O error first.
            if (it.connection.isOverdue()) runCatching { it.connection.abort(QuickShareOutcome.TimedOut) }
        }
    }

    private companion object {
        const val MAX_CONNECTIONS = 4
        const val MAX_CONNECTIONS_PER_HOST = 2
        const val TICK_MS = 1_000L
        const val MAX_UNACCEPTED_OFFERS = 3
        val UNACCEPTED_WINDOW_NANOS = TimeUnit.MINUTES.toNanos(10)
        const val WORKER_JOIN_TIMEOUT_MS = 500L
    }
}
