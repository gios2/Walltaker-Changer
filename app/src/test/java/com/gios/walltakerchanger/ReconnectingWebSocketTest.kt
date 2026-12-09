package com.gios.walltakerchanger

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ReconnectingWebSocketTest {
    private val request = Request.Builder().url("https://example.com/cable").build()
    private val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
        .code(101).message("Switching Protocols").build()
    private val connections = mutableListOf<FakeSocket>()
    private val tasks = linkedMapOf<Runnable, Long>()
    private var time = 0L
    private var messages = 0
    private var opens = 0

    private fun connection() = ReconnectingWebSocket(
        factory = WebSocket.Factory { _, listener ->
            FakeSocket(listener).also { connections.add(it) }
        },
        request = request,
        postDelayed = { task, delay -> tasks[task] = delay },
        removeCallback = { tasks.remove(it) },
        now = { time },
        listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { opens++ }
            override fun onMessage(webSocket: WebSocket, text: String) { messages++ }
        },
        onRetry = {}
    )

    private fun runRetry() {
        val task = tasks.keys.first()
        tasks.remove(task)
        task.run()
    }

    @Test
    fun healthySocketStaysOpenWithoutPeriodicReconnects() {
        val connection = connection()
        connection.start()
        val socket = connections.single()
        socket.listener.onOpen(socket, response)
        repeat(12) {
            time += 10_000
            socket.listener.onMessage(socket, "heartbeat")
            connection.start()
        }
        assertEquals(1, connections.size)
        assertEquals(12, messages)
        assertTrue(tasks.isEmpty())
        assertFalse(socket.cancelled)
    }

    @Test
    fun stoppingCancelsRetryAndEvenAnAlreadyDequeuedRetryCannotReconnect() {
        val connection = connection()
        connection.start()
        val socket = connections.single()
        socket.fail()
        val oldRetry = tasks.keys.single()
        connection.stop()
        assertTrue(tasks.isEmpty())
        connection.start()
        oldRetry.run()
        assertEquals(2, connections.size)
        assertFalse(connections.last().cancelled)
    }

    @Test
    fun callbacksFromRetiredSocketCannotDeliverUpdatesOrScheduleRetries() {
        val connection = connection()
        connection.start()
        val oldSocket = connections.single()
        connection.stop()
        connection.start()
        oldSocket.listener.onOpen(oldSocket, response)
        oldSocket.listener.onMessage(oldSocket, "stale update")
        oldSocket.listener.onClosed(oldSocket, 1000, "old close")
        oldSocket.fail()
        assertTrue(oldSocket.cancelled)
        assertEquals(0, opens)
        assertEquals(0, messages)
        assertTrue(tasks.isEmpty())
        assertFalse(connections.last().cancelled)
    }

    @Test
    fun failureOnlyReconnectsTheAffectedLink() {
        connection().start()
        connection().start()
        val healthySocket = connections[0]
        connections[1].fail()
        assertEquals(10_000L, tasks.values.single())
        runRetry()
        assertEquals(3, connections.size)
        assertFalse(healthySocket.cancelled)
        assertNull(healthySocket.closeCode)
    }

    @Test
    fun duplicateFailureCallbacksScheduleOneRetry() {
        connection().start()
        val socket = connections.single()
        socket.fail()
        socket.fail()
        socket.listener.onClosed(socket, 1001, "going away")
        assertEquals(1, tasks.size)
        runRetry()
        assertEquals(2, connections.size)
        socket.fail()
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun serverCloseIsAcknowledgedAndReconnected() {
        connection().start()
        val socket = connections.single()
        socket.listener.onClosing(socket, 1001, "server restart")
        assertEquals(1001, socket.closeCode)
        assertTrue(tasks.isEmpty())
        socket.listener.onClosed(socket, 1001, "server restart")
        assertEquals(10_000L, tasks.values.single())
    }

    @Test
    fun repeatedShortConnectionsBackOffAndStableConnectionResetsDelay() {
        connection().start()
        for (delay in listOf(10_000L, 20_000L, 40_000L, 80_000L, 120_000L, 120_000L)) {
            val socket = connections.last()
            socket.listener.onOpen(socket, response)
            time += 1_000
            socket.fail()
            assertEquals(delay, tasks.values.single())
            runRetry()
        }
        val socket = connections.last()
        socket.listener.onOpen(socket, response)
        time += 30_000
        socket.fail()
        assertEquals(10_000L, tasks.values.single())
    }

    private inner class FakeSocket(val listener: WebSocketListener) : WebSocket {
        var cancelled = false
        var closeCode: Int? = null
        fun fail() = listener.onFailure(this, IOException("connection lost"), null)
        override fun request() = request
        override fun queueSize() = 0L
        override fun send(text: String) = true
        override fun send(bytes: ByteString) = true
        override fun close(code: Int, reason: String?): Boolean {
            closeCode = code
            return true
        }
        override fun cancel() { cancelled = true }
    }
}
