/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.engine

import org.fcitx.fcitx5.android.lib.sync.crypto.Session
import org.fcitx.fcitx5.android.lib.sync.protocol.FrameCodec
import org.fcitx.fcitx5.android.lib.sync.protocol.FrameType
import org.fcitx.fcitx5.android.lib.sync.protocol.SecureChannel
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentHashMap

/**
 * The TCP side of a round.
 *
 * Plain blocking sockets with a read timeout: a sync round is a short,
 * user-initiated exchange, and the timeout is what stops a half-open
 * connection from hanging the UI forever.
 */
object SyncNet {

    /** Preferred port; the listener walks up the range when it is taken. */
    const val DEFAULT_PORT = 45871
    const val LAST_PORT = 45880

    const val CONNECT_TIMEOUT_MS = 6_000
    const val HANDSHAKE_TIMEOUT_MS = 10_000
    const val TRANSFER_TIMEOUT_MS = 60_000

    /** Upper bound on [SyncServer.stop] waiting for an in-flight commit. */
    const val STOP_JOIN_TIMEOUT_MS = 5_000L

    fun configure(socket: Socket, timeoutMs: Int) {
        socket.tcpNoDelay = true
        socket.soTimeout = timeoutMs
    }

    fun channelFor(socket: Socket): SecureChannel =
        SecureChannel(socket.getInputStream(), socket.getOutputStream())

    /**
     * Binds the first free port in [DEFAULT_PORT]..[LAST_PORT].
     *
     * @throws IOException when the whole range is in use.
     */
    fun bind(rangeStart: Int = DEFAULT_PORT, rangeEnd: Int = LAST_PORT): Pair<ServerSocket, Int> {
        for (port in rangeStart..rangeEnd) {
            try {
                val socket = ServerSocket()
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(port))
                return socket to port
            } catch (e: IOException) {
                // Port busy: try the next one. Only the last failure matters.
                if (port == rangeEnd) throw e
            }
        }
        throw IOException("没有可用端口 ($rangeStart-$rangeEnd)")
    }
}

/**
 * Lets a UI session stop a blocking client round by closing its active socket.
 * The token also handles cancellation racing with socket creation.
 */
class RoundCancellation {
    private val monitor = Any()
    private var cancelled = false
    private var socket: Socket? = null

    fun attach(socket: Socket) {
        val closeImmediately = synchronized(monitor) {
            if (cancelled) true else {
                this.socket = socket
                false
            }
        }
        if (closeImmediately) {
            runCatching { socket.close() }
            throw IOException("同步会话已取消")
        }
    }

    fun detach(socket: Socket) {
        synchronized(monitor) {
            if (this.socket === socket) this.socket = null
        }
    }

    fun cancel() {
        val active = synchronized(monitor) {
            cancelled = true
            socket.also { socket = null }
        }
        runCatching { active?.close() }
    }
}

/**
 * Accepts one round at a time and runs it on its own thread.
 *
 * Only one round runs at a time on purpose: two concurrent rounds would
 * interleave baseline updates, and the plan's optimistic-concurrency rule is
 * a second line of defence, not the first.
 *
 * Pairing shares the listener. The first frame decides what the connection is
 * — PAIR_HELLO for pairing, HELLO for a round — so a device that is waiting
 * for a joiner does not need a second port and a second advertisement.
 */
class SyncServer(
    private val port: Int,
    private val groupKey: ByteArray,
    private val engineFactory: () -> SyncEngine,
    private val onRound: (RoundReport) -> Unit = {},
    private val onError: (Throwable) -> Unit = {},
    private val pairingHost: PairingHost? = null,
    private val onPairing: (PairingHost.Outcome) -> Unit = {},
) {

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val running = AtomicBoolean(false)
    private val busy = AtomicBoolean(false)
    private val activeClients = ConcurrentHashMap.newKeySet<Socket>()

    /**
     * The accept thread while a round is actually running.
     *
     * [stop] waits on it so that a caller who shuts the server down and then
     * starts a new one cannot race the previous round's baseline commit, which
     * still holds the endpoint's round permit.
     */
    @Volatile
    private var busyThread: Thread? = null

    val boundPort: Int get() = serverSocket?.localPort ?: port

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(port))
        serverSocket = socket
        acceptThread = Thread({ acceptLoop(socket) }, "rime-lan-sync-server").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        activeClients.toList().forEach { client -> runCatching { client.close() } }
        acceptThread?.interrupt()
        // The client side returns as soon as it has DONE_ACK, while this
        // thread is still committing the baseline. Closing the socket above
        // makes its IO fail quickly; join so "stop then start" cannot overlap
        // two rounds on the same endpoint.
        busyThread?.takeIf { it !== Thread.currentThread() }?.let { thread ->
            runCatching { thread.join(SyncNet.STOP_JOIN_TIMEOUT_MS) }
        }
        busyThread = null
        acceptThread = null
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get()) {
            val client = try {
                socket.accept()
            } catch (e: IOException) {
                if (running.get()) onError(e)
                break
            }
            activeClients += client
            if (!running.get()) {
                activeClients -= client
                runCatching { client.close() }
                break
            }
            try {
                // The first frame is read under the shorter handshake timeout:
                // a connection that opens and says nothing must not tie up the
                // listener for a whole transfer window.
                SyncNet.configure(client, SyncNet.HANDSHAKE_TIMEOUT_MS)
                val first = FrameCodec.read(client.getInputStream())
                when {
                    first == null -> Unit
                    first.type == FrameType.PAIR_HELLO -> servePairing(client, first)
                    first.type == FrameType.HELLO -> serveRound(client, first)
                    else -> onError(IOException("未知的连接类型 ${first.type}"))
                }
            } catch (e: Throwable) {
                // A socket closed by stop() is the shutdown taking effect,
                // not a peer failure; reporting it would make every orderly
                // teardown look like an error.
                if (running.get()) onError(e)
            } finally {
                activeClients -= client
                runCatching { client.close() }
            }
        }
    }

    private fun servePairing(client: Socket, first: FrameCodec.Frame) {
        val host = pairingHost
        if (host == null) {
            val channel = SyncNet.channelFor(client)
            runCatching {
                channel.sendJson(
                    FrameType.PAIR_ERROR,
                    org.fcitx.fcitx5.android.lib.sync.protocol.PairError(
                        "no-pairing",
                        "本机没有开启配对",
                    ),
                )
            }
            onPairing(PairingHost.Outcome.Rejected("no-pairing", "本机没有开启配对"))
            return
        }
        onPairing(host.handle(client.getInputStream(), client.getOutputStream(), first))
    }

    private fun serveRound(client: Socket, first: FrameCodec.Frame) {
        if (!busy.compareAndSet(false, true)) {
            // A round is already running; refuse rather than interleave.
            return
        }
        busyThread = Thread.currentThread()
        try {
            SyncNet.configure(client, SyncNet.TRANSFER_TIMEOUT_MS)
            val report = engineFactory().runServer(SyncNet.channelFor(client), firstFrame = first)
            onRound(report)
        } finally {
            busyThread = null
            busy.set(false)
        }
    }
}

/**
 * Connects to a peer and runs one round as the coordinator.
 *
 * @param groupHandle sha256(groupId) prefix; a hint the peer uses to tell
 *   whether the caller is plausibly in its group. It carries no secret.
 */
fun runClientRound(
    host: String,
    port: Int,
    engine: SyncEngine,
    groupKey: ByteArray,
    groupHandle: String,
    decisions: Decisions = FollowPlan,
    onProgress: (SyncEngine.Progress) -> Unit = {},
    cancellation: RoundCancellation? = null,
): RoundReport {
    val socket = Socket()
    try {
        cancellation?.attach(socket)
        socket.use {
        SyncNet.configure(socket, SyncNet.TRANSFER_TIMEOUT_MS)
        socket.connect(InetSocketAddress(host, port), SyncNet.CONNECT_TIMEOUT_MS)
        val channel = SyncNet.channelFor(socket)
        return try {
            engine.runClient(channel, groupHandle, decisions, onProgress)
        } finally {
            runCatching { channel.close() }
        }
        }
    } finally {
        cancellation?.detach(socket)
        runCatching { socket.close() }
    }
}

/** sha256(groupId) prefix, the value both sides put in `sid`. */
fun groupHandleOf(groupId: String): String = Session.groupHandle(groupId)

/**
 * Connects to a peer and reads both manifests without writing anything.
 *
 * @see SyncEngine.runPreviewClient
 */
fun runPreviewRound(
    host: String,
    port: Int,
    engine: SyncEngine,
    groupHandle: String,
    onProgress: (SyncEngine.Progress) -> Unit = {},
    cancellation: RoundCancellation? = null,
): PreviewReport {
    val socket = Socket()
    try {
        cancellation?.attach(socket)
        socket.use {
        SyncNet.configure(socket, SyncNet.TRANSFER_TIMEOUT_MS)
        socket.connect(InetSocketAddress(host, port), SyncNet.CONNECT_TIMEOUT_MS)
        val channel = SyncNet.channelFor(socket)
        return try {
            engine.runPreviewClient(channel, groupHandle, onProgress)
        } finally {
            runCatching { channel.close() }
        }
        }
    } finally {
        cancellation?.detach(socket)
        runCatching { socket.close() }
    }
}
