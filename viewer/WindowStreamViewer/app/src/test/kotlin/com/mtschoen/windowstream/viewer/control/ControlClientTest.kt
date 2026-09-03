package com.mtschoen.windowstream.viewer.control

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ControlClientTest {

    private fun loopbackAddress(): String =
        InetAddress.getLoopbackAddress().hostAddress ?: "127.0.0.1"

    private fun framedMessage(message: ControlMessage): ByteArray =
        ByteArrayOutputStream().also { output ->
            val payload = ProtocolSerialization.json
                .encodeToString(ControlMessage.serializer(), message)
                .toByteArray(Charsets.UTF_8)
            LengthPrefixFraming.writeFrame(output, payload)
        }.toByteArray()

    @Test
    fun `sends HELLO on connect and receives SERVER_HELLO`() = runBlocking {
        val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port: Int = serverSocket.localPort
        val serverJob: Job = launch(Dispatchers.IO) {
            val clientConnection: Socket = serverSocket.accept()
            clientConnection.use { socket ->
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                val helloBytes: ByteArray = LengthPrefixFraming.readFrame(input) ?: error("no hello")
                val helloJson = String(helloBytes, Charsets.UTF_8)
                assertTrue(helloJson.contains("HELLO"))
                val serverHelloPayload: String = ProtocolSerialization.json.encodeToString(
                    ControlMessage.serializer(),
                    ControlMessage.ServerHello(serverVersion = 2, udpPort = 0, windows = emptyList())
                )
                LengthPrefixFraming.writeFrame(output, serverHelloPayload.toByteArray(Charsets.UTF_8))
            }
        }
        val client = ControlClient(
            host = loopbackAddress(),
            port = port,
            displayCapabilities = DisplayCapabilities(3840, 2160, listOf("h264"))
        )
        val scope = CoroutineScope(Dispatchers.IO)
        val connection = client.connect(scope)
        val firstMessage: ControlMessage = withTimeout(2.seconds) { connection.incoming.first() }
        assertTrue(firstMessage is ControlMessage.ServerHello)
        connection.close()
        serverJob.cancelAndJoin()
        serverSocket.close()
    }

    @Test
    fun `send writes a framed message to the server`() = runBlocking {
        val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port: Int = serverSocket.localPort
        val receivedMessages: MutableList<String> = mutableListOf()
        val serverJob: Job = launch(Dispatchers.IO) {
            val clientConnection: Socket = serverSocket.accept()
            clientConnection.use { socket ->
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                // Read HELLO
                LengthPrefixFraming.readFrame(input) ?: error("no hello")
                // Send SERVER_HELLO back
                val serverHelloPayload: String = ProtocolSerialization.json.encodeToString(
                    ControlMessage.serializer(),
                    ControlMessage.ServerHello(serverVersion = 2, udpPort = 0, windows = emptyList())
                )
                LengthPrefixFraming.writeFrame(output, serverHelloPayload.toByteArray(Charsets.UTF_8))
                // Read the next message sent by client
                val nextFrame: ByteArray = LengthPrefixFraming.readFrame(input) ?: error("no next frame")
                receivedMessages.add(String(nextFrame, Charsets.UTF_8))
            }
        }
        val client = ControlClient(
            host = loopbackAddress(),
            port = port,
            displayCapabilities = DisplayCapabilities(1920, 1080, listOf("h265"))
        )
        val scope = CoroutineScope(Dispatchers.IO)
        val connection = client.connect(scope)
        // Wait for SERVER_HELLO (replay = 1 on incoming guarantees we don't miss it)
        withTimeout(2.seconds) { connection.incoming.first() }
        // Send a message from client to server
        connection.send(ControlMessage.RequestKeyframe(streamId = 3))
        serverJob.join()
        connection.close()
        serverSocket.close()
        assertTrue(receivedMessages.isNotEmpty())
        assertTrue(receivedMessages[0].contains("REQUEST_KEYFRAME"))
    }

    @Test
    fun `emits TRANSPORT_FAILURE when server sends malformed data`() = runBlocking {
        val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port: Int = serverSocket.localPort
        val serverJob: Job = launch(Dispatchers.IO) {
            val clientConnection: Socket = serverSocket.accept()
            clientConnection.use { socket ->
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                // Read HELLO
                LengthPrefixFraming.readFrame(input)
                val serverHelloPayload: String = ProtocolSerialization.json.encodeToString(
                    ControlMessage.serializer(),
                    ControlMessage.ServerHello(serverVersion = 2, udpPort = 0, windows = emptyList())
                )
                LengthPrefixFraming.writeFrame(output, serverHelloPayload.toByteArray(Charsets.UTF_8))
                // Write negative-length prefix — triggers MalformedFrameException (non-null message)
                output.write(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
                output.flush()
            }
        }
        val client = ControlClient(
            host = loopbackAddress(),
            port = port,
            displayCapabilities = DisplayCapabilities(1920, 1080, listOf("h264")),
            heartbeatSchedulerFactory = {
                HeartbeatScheduler(
                    sendInterval = 60.seconds,
                    silenceTimeout = 120.seconds,
                    currentTimeMilliseconds = { System.currentTimeMillis() }
                )
            }
        )
        val scope = CoroutineScope(Dispatchers.IO)
        val connection = client.connect(scope)
        val errorMessage: ControlMessage = withTimeout(2.seconds) {
            connection.incoming.filter { it is ControlMessage.ErrorMessage }.first()
        }
        assertTrue(errorMessage is ControlMessage.ErrorMessage)
        assertEquals("TRANSPORT_FAILURE", (errorMessage as ControlMessage.ErrorMessage).code)
        connection.close()
        serverJob.join()
        serverSocket.close()
    }

    @Test
    fun `TRANSPORT_FAILURE uses fallback text when throwable has null message`() = runBlocking {
        // Build a mock socket whose input stream delivers a SERVER_HELLO handshake and then
        // throws RuntimeException() (null message) once the reader loop keeps reading.
        val helloOutput = ByteArrayOutputStream()
        val serverHelloPayload: ByteArray = ProtocolSerialization.json.encodeToString(
            ControlMessage.serializer(),
            ControlMessage.ServerHello(serverVersion = 2, udpPort = 0, windows = emptyList())
        ).toByteArray(Charsets.UTF_8)
        val framedServerHello = ByteArrayOutputStream().also {
            LengthPrefixFraming.writeFrame(it, serverHelloPayload)
        }.toByteArray()
        val mockSocket = mockk<Socket>(relaxed = true)
        val mockOutput = mockk<OutputStream>(relaxed = true)
        every { mockSocket.getOutputStream() } returns mockOutput
        every { mockSocket.getInputStream() } answers {
            // Deliver the handshake frame, then throw RuntimeException() (null message) on the
            // reader loop's next read.
            val handshakeInput = ByteArrayInputStream(framedServerHello)
            object : java.io.InputStream() {
                override fun read(): Int {
                    val value = handshakeInput.read()
                    if (value == -1) throw RuntimeException()
                    return value
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val count = handshakeInput.read(buffer, offset, length)
                    if (count == -1) throw RuntimeException()
                    return count
                }
            }
        }
        every { mockOutput.write(any<Int>()) } answers { helloOutput.write(firstArg<Int>()) }
        every { mockOutput.write(any<ByteArray>()) } answers { helloOutput.write(firstArg<ByteArray>()) }
        every { mockOutput.write(any<ByteArray>(), any<Int>(), any<Int>()) } answers {
            helloOutput.write(firstArg<ByteArray>(), secondArg<Int>(), thirdArg<Int>())
        }
        every { mockOutput.flush() } returns Unit

        val client = ControlClient(
            host = "127.0.0.1",
            port = 0,
            displayCapabilities = DisplayCapabilities(1920, 1080, listOf("h264")),
            heartbeatSchedulerFactory = {
                HeartbeatScheduler(
                    sendInterval = 60.seconds,
                    silenceTimeout = 120.seconds,
                    currentTimeMilliseconds = { System.currentTimeMillis() }
                )
            },
            socketFactory = { _, _ -> mockSocket }
        )
        val scope = CoroutineScope(Dispatchers.IO)
        val connection = client.connect(scope)
        val errorMessage: ControlMessage = withTimeout(2.seconds) {
            connection.incoming.filter { it is ControlMessage.ErrorMessage }.first()
        }
        assertTrue(errorMessage is ControlMessage.ErrorMessage)
        assertEquals("TRANSPORT_FAILURE", (errorMessage as ControlMessage.ErrorMessage).code)
        assertEquals("io error", (errorMessage as ControlMessage.ErrorMessage).message)
        connection.close()
    }

    @Test
    fun `emits HEARTBEAT_TIMEOUT and closes when heartbeat scheduler fires timeout`() = runBlocking {
        val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port: Int = serverSocket.localPort
        var clientSocketRef: Socket? = null
        val serverJob: Job = launch(Dispatchers.IO) {
            val clientConnection: Socket = serverSocket.accept()
            clientSocketRef = clientConnection
            clientConnection.use { socket ->
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                // Read HELLO
                LengthPrefixFraming.readFrame(input)
                // Send SERVER_HELLO
                val serverHelloPayload: String = ProtocolSerialization.json.encodeToString(
                    ControlMessage.serializer(),
                    ControlMessage.ServerHello(serverVersion = 2, udpPort = 0, windows = emptyList())
                )
                LengthPrefixFraming.writeFrame(output, serverHelloPayload.toByteArray(Charsets.UTF_8))
                // Keep server alive but don't send any more messages (simulate silence)
                // Wait until the client closes the connection
                try { input.read() } catch (_: Exception) { }
            }
        }
        // Use a scheduler with very short timeout to trigger quickly. The clock is an
        // AtomicLong (not a plain var) so the write from this test coroutine is guaranteed
        // to be visible to the heartbeat scheduler's IO-dispatched coroutine; it is state-driven
        // (advanced once, deliberately, by set()), never derived from how many times it is read.
        val timeoutClock = java.util.concurrent.atomic.AtomicLong(0L)
        val client = ControlClient(
            host = loopbackAddress(),
            port = port,
            displayCapabilities = DisplayCapabilities(1920, 1080, listOf("h264")),
            heartbeatSchedulerFactory = {
                HeartbeatScheduler(
                    sendInterval = 100.milliseconds,
                    silenceTimeout = 300.milliseconds,
                    currentTimeMilliseconds = { timeoutClock.get() }
                )
            }
        )
        val scope = CoroutineScope(Dispatchers.IO)
        val connection = client.connect(scope)
        // Wait for SERVER_HELLO
        withTimeout(2.seconds) { connection.incoming.first { it is ControlMessage.ServerHello } }
        val errorDeferred = scope.async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            connection.incoming.filter { it is ControlMessage.ErrorMessage }.first()
        }
        // Advance fake time past timeout threshold so scheduler fires timeout on next tick
        timeoutClock.set(400L)
        // Await HEARTBEAT_TIMEOUT error message from incoming
        val errorMessage: ControlMessage = withTimeout(5.seconds) { errorDeferred.await() }
        assertTrue(errorMessage is ControlMessage.ErrorMessage)
        assertEquals("HEARTBEAT_TIMEOUT", (errorMessage as ControlMessage.ErrorMessage).code)
        connection.close()
        clientSocketRef?.close()
        serverSocket.close()
        serverJob.cancelAndJoin()
    }

    @Test
    fun `heartbeat scheduler sends heartbeat frames to server`() = runBlocking {
        val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port: Int = serverSocket.localPort
        val receivedFrames: MutableList<String> = mutableListOf()
        val serverJob: Job = launch(Dispatchers.IO) {
            val clientConnection: Socket = serverSocket.accept()
            clientConnection.use { socket ->
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                // Read HELLO
                LengthPrefixFraming.readFrame(input)
                // Send SERVER_HELLO
                val serverHelloPayload: String = ProtocolSerialization.json.encodeToString(
                    ControlMessage.serializer(),
                    ControlMessage.ServerHello(serverVersion = 2, udpPort = 0, windows = emptyList())
                )
                LengthPrefixFraming.writeFrame(output, serverHelloPayload.toByteArray(Charsets.UTF_8))
                // Read the heartbeat frame the client sends
                val heartbeatFrame: ByteArray = LengthPrefixFraming.readFrame(input) ?: error("no heartbeat")
                receivedFrames.add(String(heartbeatFrame, Charsets.UTF_8))
            }
        }
        // Use short send interval so heartbeat fires quickly. AtomicLong for the same
        // cross-thread visibility reason as the timeout test above.
        val heartbeatClock = java.util.concurrent.atomic.AtomicLong(0L)
        val client = ControlClient(
            host = loopbackAddress(),
            port = port,
            displayCapabilities = DisplayCapabilities(1920, 1080, listOf("h264")),
            heartbeatSchedulerFactory = {
                HeartbeatScheduler(
                    sendInterval = 100.milliseconds,
                    silenceTimeout = 60.seconds,
                    currentTimeMilliseconds = { heartbeatClock.get() }
                )
            }
        )
        val scope = CoroutineScope(Dispatchers.IO)
        val connection = client.connect(scope)
        // Wait for SERVER_HELLO
        withTimeout(2.seconds) { connection.incoming.first() }
        // Advance time past the send interval to trigger heartbeat on next scheduler tick
        heartbeatClock.set(500L)
        withTimeout(5.seconds) { serverJob.join() }
        connection.close()
        serverSocket.close()
        assertTrue(receivedFrames.isNotEmpty())
        assertTrue(receivedFrames[0].contains("HEARTBEAT"))
    }

    @Test
    fun `connect rejects mismatched server version and closes socket`() = runBlocking {
        val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val clientSocketClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        val serverJob: Job = launch(Dispatchers.IO) {
            serverSocket.accept().use { socket ->
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                LengthPrefixFraming.readFrame(input) ?: error("no hello")
                val serverHelloPayload: String = ProtocolSerialization.json.encodeToString(
                    ControlMessage.serializer(),
                    ControlMessage.ServerHello(serverVersion = 1, udpPort = 0, windows = emptyList())
                )
                LengthPrefixFraming.writeFrame(output, serverHelloPayload.toByteArray(Charsets.UTF_8))
                clientSocketClosed.set(input.read() == -1)
            }
        }
        val client = ControlClient(
            host = loopbackAddress(),
            port = serverSocket.localPort,
            displayCapabilities = DisplayCapabilities(1920, 1080, listOf("h264"))
        )

        val exception = org.junit.jupiter.api.assertThrows<IllegalStateException> {
            client.connect(CoroutineScope(Dispatchers.IO))
        }

        assertEquals("server version 1 does not match viewer version 2", exception.message)
        withTimeout(2.seconds) { serverJob.join() }
        assertTrue(clientSocketClosed.get())
        serverSocket.close()
    }

    @Test
    fun `connect rejects invalid handshake responses and closes each socket`() = runBlocking {
        val cases = listOf(
            ByteArray(0) to "server closed connection before SERVER_HELLO",
            framedMessage(ControlMessage.ErrorMessage("VERSION_MISMATCH", "upgrade required")) to
                "server rejected connection with error: VERSION_MISMATCH: upgrade required",
            framedMessage(ControlMessage.Heartbeat) to "expected SERVER_HELLO but got Heartbeat"
        )

        for ((response, expectedMessage) in cases) {
            val socket = mockk<Socket>(relaxed = true)
            every { socket.getInputStream() } returns ByteArrayInputStream(response)
            every { socket.getOutputStream() } returns ByteArrayOutputStream()
            val client = ControlClient(
                host = "127.0.0.1",
                port = 0,
                displayCapabilities = DisplayCapabilities(1920, 1080, listOf("h264")),
                socketFactory = { _, _ -> socket }
            )

            val exception = org.junit.jupiter.api.assertThrows<RuntimeException> {
                client.connect(CoroutineScope(Dispatchers.IO))
            }

            assertEquals(expectedMessage, exception.message)
            verify(exactly = 1) { socket.close() }
        }
    }

    @Test
    fun `reader forwards messages received after server hello`() = runBlocking {
        val inputBytes = framedMessage(
            ControlMessage.ServerHello(serverVersion = 2, udpPort = 0, windows = emptyList())
        ) + framedMessage(ControlMessage.Heartbeat)
        val socket = mockk<Socket>(relaxed = true)
        every { socket.getInputStream() } returns ByteArrayInputStream(inputBytes)
        every { socket.getOutputStream() } returns ByteArrayOutputStream()
        val client = ControlClient(
            host = "127.0.0.1",
            port = 0,
            displayCapabilities = DisplayCapabilities(1920, 1080, listOf("h264")),
            socketFactory = { _, _ -> socket }
        )

        val connection = client.connect(CoroutineScope(Dispatchers.IO))

        assertEquals(ControlMessage.Heartbeat, withTimeout(2.seconds) {
            connection.incoming.first { it is ControlMessage.Heartbeat }
        })
        connection.close()
    }

    @Test
    fun `connect throws SocketTimeoutException and closes socket when server is silent during handshake`() = runBlocking {
        val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val clientSocketClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        val serverJob: Job = launch(Dispatchers.IO) {
            serverSocket.accept().use { socket ->
                val input = socket.getInputStream()
                LengthPrefixFraming.readFrame(input) ?: error("no hello")
                // Stay silent without closing or sending SERVER_HELLO
                clientSocketClosed.set(input.read() == -1)
            }
        }
        val client = ControlClient(
            host = loopbackAddress(),
            port = serverSocket.localPort,
            displayCapabilities = DisplayCapabilities(1920, 1080, listOf("h264")),
            handshakeTimeoutMilliseconds = 150
        )

        org.junit.jupiter.api.assertThrows<SocketTimeoutException> {
            client.connect(CoroutineScope(Dispatchers.IO))
        }

        withTimeout(2.seconds) { serverJob.join() }
        assertTrue(clientSocketClosed.get())
        serverSocket.close()
    }

    @Test
    fun `connect configures handshake read timeout and resets it after successful handshake`() = runBlocking {
        val inputBytes = framedMessage(
            ControlMessage.ServerHello(serverVersion = 2, udpPort = 0, windows = emptyList())
        )
        val socket = mockk<Socket>(relaxed = true)
        every { socket.getInputStream() } returns ByteArrayInputStream(inputBytes)
        every { socket.getOutputStream() } returns ByteArrayOutputStream()
        val client = ControlClient(
            host = "127.0.0.1",
            port = 0,
            displayCapabilities = DisplayCapabilities(1920, 1080, listOf("h264")),
            handshakeTimeoutMilliseconds = 3_000,
            socketFactory = { _, _ -> socket }
        )

        val connection = client.connect(CoroutineScope(Dispatchers.IO))
        verifyOrder {
            socket.soTimeout = 3_000
            socket.soTimeout = 0
        }
        connection.close()
    }
}


