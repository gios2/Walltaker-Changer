package com.gios.walltakerchanger

import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** Owns one connection; callbacks and retries from retired sockets cannot restart it. */
internal class ReconnectingWebSocket(
    private val factory: WebSocket.Factory,
    private val request: Request,
    private val postDelayed: (Runnable, Long) -> Unit,
    private val removeCallback: (Runnable) -> Unit,
    private val now: () -> Long,
    private val listener: WebSocketListener,
    private val onRetry: (Long) -> Unit
) {
    private val lock = Any()
    private var running = false
    private var attempt: Any? = null
    private var socket: WebSocket? = null
    private var retry: Runnable? = null
    private var openedAt: Long? = null
    private var retryDelay = INITIAL_RETRY_MS

    fun start() = synchronized(lock) {
        if (running) return@synchronized
        running = true
        connect()
    }

    fun stop() = synchronized(lock) {
        running = false
        attempt = null
        retry?.let(removeCallback)
        retry = null
        socket?.cancel()
        socket = null
    }

    private fun connect() {
        val token = Any()
        attempt = token
        openedAt = null
        val newSocket = factory.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = synchronized(lock) {
                if (attempt !== token) {
                    webSocket.cancel()
                    return@synchronized
                }
                openedAt = now()
                listener.onOpen(webSocket, response)
            }

            override fun onMessage(webSocket: WebSocket, text: String) = synchronized(lock) {
                if (attempt === token) listener.onMessage(webSocket, text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = synchronized(lock) {
                if (attempt !== token) return@synchronized
                // Complete the peer's close handshake so onClosed can schedule recovery.
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = synchronized(lock) {
                if (attempt !== token) return@synchronized
                listener.onClosed(webSocket, code, reason)
                scheduleRetry()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = synchronized(lock) {
                if (attempt !== token) return@synchronized
                listener.onFailure(webSocket, t, response)
                scheduleRetry()
            }
        })
        if (attempt === token) socket = newSocket else newSocket.cancel()
    }

    private fun scheduleRetry() {
        attempt = null
        socket = null
        if (!running || retry != null) return
        // A brief successful handshake must not reset backoff during a disconnect loop.
        if (openedAt?.let { now() - it >= STABLE_CONNECTION_MS } == true) {
            retryDelay = INITIAL_RETRY_MS
        }
        val delay = retryDelay
        retryDelay = (retryDelay * 2).coerceAtMost(MAX_RETRY_MS)
        val task = object : Runnable {
            override fun run() = synchronized(lock) {
                if (!running || retry !== this) return@synchronized
                retry = null
                connect()
            }
        }
        retry = task
        onRetry(delay)
        postDelayed(task, delay)
    }

    private companion object {
        const val INITIAL_RETRY_MS = 10_000L
        const val MAX_RETRY_MS = 120_000L
        const val STABLE_CONNECTION_MS = 30_000L
    }
}
