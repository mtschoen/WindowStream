package com.mtschoen.windowstream.viewer.control

import com.mtschoen.windowstream.viewer.observability.InAppBufferTree
import com.mtschoen.windowstream.viewer.observability.PipelineEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import timber.log.Timber
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Unit tests for [MultiStreamControlClient] and [MultiStreamControlConnection] using a
 * real loopback TCP socket pair as the fake server.
 */
class MultiStreamControlClientTest {

    private val capabilities = DisplayCapabilities(3840, 2160, listOf("h264"))

    private fun loopbackAddress(): String =
        InetAddress.getLoopbackAddress().hostAddress ?: "127.0.0.1"

    /**
     * Polls until [condition] holds, failing with [description] if it never does.
     *
     * Needed because [TransportFailureReporter.report] emits the error to `incoming` and only
     * then closes the socket. A collector resumed on another dispatcher thread can therefore
     * observe the failure while the close is still pending, so asserting on the close the instant
     * the error arrives is a race: it passes on an idle machine and loses under load. Polling for
     * the side effect is the ordering-safe form, and it costs nothing in the common case where
     * the close has already happened by the first check.
     */
    private suspend fun awaitCondition(
        description: String,
        timeout: Duration = 10.seconds,
        condition: () -> Boolean
    ) {
        try {
            withTimeout(timeout) {
                while (!condition()) {
                    delay(10.milliseconds)
                }
            }
        } catch (timedOut: TimeoutCancellationException) {
            throw AssertionError("timed out after $timeout waiting for $description", timedOut)
        }
    }

    /** Creates a [MultiStreamControlClient] configured for the loopback server [port]. */
    private fun clientFor(
        port: Int,
        heartbeatSchedulerFactory: () -> HeartbeatScheduler = {
            HeartbeatScheduler(
                sendInterval = 60.seconds,
                silenceTimeout = 120.seconds,
                currentTimeMilliseconds = { System.currentTimeMillis() }
            )
        }
    ) = MultiStreamControlClient(
        host = loopbackAddress(),
        port = port,
        displayCapabilities = capabilities,
        heartbeatSchedulerFactory = heartbeatSchedulerFactory
    )

    // ─── Helper: fake server that performs the initial handshake ──────────────────

    /**
     * Writes a length-prefixed JSON [message] to [output].
     */
    private fun writeMessage(output: java.io.OutputStream, message: ControlMessage) {
        val payload = ProtocolSerialization.json
            .encodeToString(ControlMessage.serializer(), message)
            .toByteArray(Charsets.UTF_8)
        LengthPrefixFraming.writeFrame(output, payload)
    }

    /**
     * Reads and decodes the next length-prefixed JSON message from [input].
     */
    private fun readMessage(input: java.io.InputStream): ControlMessage {
        val frame = LengthPrefixFraming.readFrame(input) ?: error("server read EOF")
        return ProtocolSerialization.json
            .decodeFromString(ControlMessage.serializer(), String(frame, Charsets.UTF_8))
    }

    /**
     * Opens a server socket, accepts one client, completes the HELLO → SERVER_HELLO →
     * VIEWER_READY handshake, then invokes [serverBlock] with the established socket.
     *
     * Returns the [Job] and the bound port.
     */
    private fun startFakeServer(
        scope: CoroutineScope,
        serverHello: ControlMessage.ServerHello = ControlMessage.ServerHello(
            serverVersion = 2,
            udpPort = 5000,
            windows = emptyList()
        ),
        serverBlock: suspend (socket: Socket, input: java.io.InputStream, output: java.io.OutputStream) -> Unit
    ): Pair<ServerSocket, Job> {
        val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val clientSocketHolder = java.util.concurrent.atomic.AtomicReference<Socket>()
        val job = scope.launch(Dispatchers.IO) {
            try {
                val clientSocket: Socket = serverSocket.accept()
                clientSocketHolder.set(clientSocket)
                clientSocket.use { socket ->
                    val input = socket.getInputStream()
                    val output = socket.getOutputStream()
                    // Consume HELLO
                    readMessage(input)
                    // Send SERVER_HELLO
                    writeMessage(output, serverHello)
                    // Consume VIEWER_READY
                    readMessage(input)
                    serverBlock(socket, input, output)
                }
            } catch (_: Exception) {
            }
        }
        job.invokeOnCompletion {
            runCatching { clientSocketHolder.get()?.close() }
            runCatching { serverSocket.close() }
        }
        return serverSocket to job
    }


    // ─── Test socket and stream helpers ──────────────────────────────────────────

    /**
     * An [InputStream] fed from a queue, so a test can supply exactly the frames the client
     * should read and then park the reader thread the way a live but idle socket would.
     * Push [signalEndOfStream] to let the reader loop exit cleanly at teardown.
     */
    private class QueueBackedInputStream : java.io.InputStream() {
        private val queuedBytes = java.util.concurrent.LinkedBlockingQueue<Int>()
        private var reachedEnd = false

        fun push(data: ByteArray) {
            data.forEach { queuedBytes.put(it.toInt() and 0xFF) }
        }

        fun signalEndOfStream() {
            queuedBytes.put(END_OF_STREAM)
        }

        override fun read(): Int {
            if (reachedEnd) return END_OF_STREAM
            val value: Int = queuedBytes.take()
            if (value == END_OF_STREAM) {
                reachedEnd = true
                return END_OF_STREAM
            }
            return value
        }

        private companion object {
            const val END_OF_STREAM = -1
        }
    }

    /**
     * An [OutputStream] that accepts [framesBeforeFailure] complete frames and then fails
     * every write, reproducing a server that died after the handshake. Frames are counted by
     * [flush], which [LengthPrefixFraming.writeFrame] calls exactly once per frame.
     */
    private class BrokenPipeOutputStream(
        private val framesBeforeFailure: Int
    ) : java.io.OutputStream() {
        private val completedFrames = java.util.concurrent.atomic.AtomicInteger(0)
        val failedWriteAttempts = java.util.concurrent.atomic.AtomicInteger(0)

        private fun failIfBroken() {
            if (completedFrames.get() >= framesBeforeFailure) {
                failedWriteAttempts.incrementAndGet()
                throw java.net.SocketException("Broken pipe")
            }
        }

        override fun write(byteValue: Int) = failIfBroken()

        override fun write(buffer: ByteArray, offset: Int, length: Int) = failIfBroken()

        override fun flush() {
            completedFrames.incrementAndGet()
        }
    }

    /** A [Socket] backed by the streams above; never actually connected. */
    private class FakeSocket(
        private val fakeInput: java.io.InputStream,
        private val fakeOutput: java.io.OutputStream
    ) : Socket() {
        val closeCount = java.util.concurrent.atomic.AtomicInteger(0)
        override fun getInputStream(): java.io.InputStream = fakeInput
        override fun getOutputStream(): java.io.OutputStream = fakeOutput
        // An unconnected Socket throws here; the client sets this right after connecting.
        override fun setTcpNoDelay(on: Boolean) = Unit
        override fun close() {
            closeCount.incrementAndGet()
        }
    }

    private fun frameBytesOf(message: ControlMessage): ByteArray {
        val buffer = java.io.ByteArrayOutputStream()
        writeMessage(buffer, message)
        return buffer.toByteArray()
    }

    // ─── Tests ────────────────────────────────────────────────────────────────────

    @Test
    fun `connect returns correct serverHello fields and viewerUdpPort`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        val expectedHello = ControlMessage.ServerHello(
            serverVersion = 2,
            udpPort = 5500,
            windows = listOf(
                WindowDescriptor(
                    windowId = 99u,
                    hwnd = 1234L,
                    processId = 100,
                    processName = "notepad",
                    title = "Untitled",
                    physicalWidth = 800,
                    physicalHeight = 600
                )
            )
        )
        val (serverSocket, serverJob) = startFakeServer(scope, serverHello = expectedHello) { _, _, _ ->
            // server stays open until client closes
            delay(2000)
        }

        val connection = withTimeout(3.seconds) {
            clientFor(serverSocket.localPort).connect(scope)
        }

        assertEquals(2, connection.serverHello.serverVersion)
        assertEquals(5500, connection.serverHello.udpPort)
        assertEquals(1, connection.serverHello.windows.size)
        assertEquals(99u.toULong(), connection.serverHello.windows[0].windowId)
        // viewerUdpPort property must be accessible (port 0 when transport layer hasn't bound)
        assertEquals(0, connection.viewerUdpPort)

        connection.close()
        serverJob.cancelAndJoin()
        serverSocket.close()
    }

    @Test
    fun `openStream returns Opened when server replies STREAM_STARTED`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        val (serverSocket, serverJob) = startFakeServer(scope) { _, input, output ->
            // Receive OPEN_STREAM
            val openStream = readMessage(input)
            assertTrue(openStream is ControlMessage.OpenStream)
            val windowId = (openStream as ControlMessage.OpenStream).windowId
            // Reply STREAM_STARTED
            writeMessage(
                output,
                ControlMessage.StreamStarted(
                    streamId = 10,
                    windowId = windowId,
                    codec = "h264",
                    width = 1920,
                    height = 1080,
                    framesPerSecond = 60
                )
            )
            delay(2000)
        }

        val connection = withTimeout(3.seconds) {
            clientFor(serverSocket.localPort).connect(scope)
        }

        val lifecycleFlow = connection.openStream(windowId = 1u, scope = scope)
        val event = withTimeout(3.seconds) { lifecycleFlow.first() }

        assertTrue(event is StreamLifecycleEvent.Opened)
        val opened = event as StreamLifecycleEvent.Opened
        assertEquals(10, opened.streamId)
        assertEquals(1u.toULong(), opened.windowId)
        assertEquals(1920, opened.width)
        assertEquals(1080, opened.height)
        assertEquals(60, opened.framesPerSecond)

        connection.close()
        serverJob.cancelAndJoin()
        serverSocket.close()
    }

    @Test
    fun `two parallel openStream calls get distinct streamIds`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        val (serverSocket, serverJob) = startFakeServer(scope) { _, input, output ->
            // Handle first OPEN_STREAM
            val first = readMessage(input) as ControlMessage.OpenStream
            writeMessage(
                output,
                ControlMessage.StreamStarted(
                    streamId = 1,
                    windowId = first.windowId,
                    codec = "h264",
                    width = 800,
                    height = 600,
                    framesPerSecond = 30
                )
            )
            // Handle second OPEN_STREAM
            val second = readMessage(input) as ControlMessage.OpenStream
            writeMessage(
                output,
                ControlMessage.StreamStarted(
                    streamId = 2,
                    windowId = second.windowId,
                    codec = "h264",
                    width = 1280,
                    height = 720,
                    framesPerSecond = 60
                )
            )
            delay(2000)
        }

        val connection = withTimeout(3.seconds) {
            clientFor(serverSocket.localPort).connect(scope)
        }

        val flowOne = connection.openStream(windowId = 10u, scope = scope)
        // Stagger slightly so server sees requests in order
        val flowTwo = connection.openStream(windowId = 20u, scope = scope)

        val eventOne = withTimeout(3.seconds) { flowOne.first() }
        val eventTwo = withTimeout(3.seconds) { flowTwo.first() }

        assertTrue(eventOne is StreamLifecycleEvent.Opened)
        assertTrue(eventTwo is StreamLifecycleEvent.Opened)
        val openedOne = eventOne as StreamLifecycleEvent.Opened
        val openedTwo = eventTwo as StreamLifecycleEvent.Opened

        // Each openStream should get a response matching its own windowId
        assertEquals(10u.toULong(), openedOne.windowId)
        assertEquals(20u.toULong(), openedTwo.windowId)
        // And they should have different streamIds
        assertTrue(openedOne.streamId != openedTwo.streamId)

        connection.close()
        serverJob.cancelAndJoin()
        serverSocket.close()
    }

    @Test
    fun `StreamStopped from server causes lifecycle flow to emit Stopped then complete`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        val (serverSocket, serverJob) = startFakeServer(scope) { _, input, output ->
            // Handle OPEN_STREAM
            val open = readMessage(input) as ControlMessage.OpenStream
            writeMessage(
                output,
                ControlMessage.StreamStarted(
                    streamId = 7,
                    windowId = open.windowId,
                    codec = "h264",
                    width = 1920,
                    height = 1080,
                    framesPerSecond = 60
                )
            )
            // Consume CLOSE_STREAM sent by client
            readMessage(input)
            // Server sends STREAM_STOPPED
            writeMessage(
                output,
                ControlMessage.StreamStopped(
                    streamId = 7,
                    reason = StreamStoppedReason.ClosedByViewer
                )
            )
            delay(1000)
        }

        val connection = withTimeout(3.seconds) {
            clientFor(serverSocket.localPort).connect(scope)
        }

        val lifecycleFlow = connection.openStream(windowId = 5u, scope = scope)

        // Wait for Opened
        val opened = withTimeout(3.seconds) { lifecycleFlow.first() }
        assertTrue(opened is StreamLifecycleEvent.Opened)

        // Close the stream
        connection.closeStream(streamId = 7)

        // Collect the Stopped event (flow should also complete)
        val events = withTimeout(3.seconds) { lifecycleFlow.take(1).toList() }
        assertEquals(1, events.size)
        val stopped = events[0]
        assertTrue(stopped is StreamLifecycleEvent.Stopped)
        val stoppedEvent = stopped as StreamLifecycleEvent.Stopped
        assertEquals(7, stoppedEvent.reason.streamId)
        assertEquals(StreamStoppedReason.ClosedByViewer, stoppedEvent.reason.reason)

        connection.close()
        serverJob.cancelAndJoin()
        serverSocket.close()
    }

    @Test
    fun `StreamStalled then StreamResumed flow without closing the mailbox`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        val (serverSocket, serverJob) = startFakeServer(scope) { _, input, output ->
            val open = readMessage(input) as ControlMessage.OpenStream
            writeMessage(
                output,
                ControlMessage.StreamStarted(
                    streamId = 11,
                    windowId = open.windowId,
                    codec = "h264",
                    width = 1920,
                    height = 1080,
                    framesPerSecond = 60
                )
            )
            // Wait for a client-sent trigger before emitting stall/resume. This guarantees the
            // client has processed STREAM_STARTED and registered its per-stream mailbox, so the
            // test is deterministic rather than racing the mailbox registration.
            readMessage(input)
            // Source stalls, then recovers - both must reach the still-open mailbox.
            writeMessage(output, ControlMessage.StreamStalled(streamId = 11, cause = StallCause.SourceStalled))
            writeMessage(output, ControlMessage.StreamResumed(streamId = 11))
            delay(1000)
        }

        val connection = withTimeout(3.seconds) {
            clientFor(serverSocket.localPort).connect(scope)
        }

        val lifecycleFlow = connection.openStream(windowId = 5u, scope = scope)

        // Wait for Opened (mailbox is now registered), then trigger the server's stall/resume.
        val opened = withTimeout(3.seconds) { lifecycleFlow.first() }
        assertTrue(opened is StreamLifecycleEvent.Opened)
        connection.requestKeyframe(streamId = 11)

        // Stalled then Resumed - the mailbox is never closed by a stall, so both flow through.
        val events = withTimeout(3.seconds) { lifecycleFlow.take(2).toList() }
        assertEquals(2, events.size)

        val stalled = events[0]
        assertTrue(stalled is StreamLifecycleEvent.Stalled)
        stalled as StreamLifecycleEvent.Stalled
        assertEquals(11, stalled.streamId)
        assertEquals(StallCause.SourceStalled, stalled.cause)

        val resumed = events[1]
        assertTrue(resumed is StreamLifecycleEvent.Resumed)
        assertEquals(11, (resumed as StreamLifecycleEvent.Resumed).streamId)

        connection.close()
        serverJob.cancelAndJoin()
        serverSocket.close()
    }

    @Test
    fun `ErrorMessage from server for OPEN_STREAM causes lifecycle flow to emit Refused`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        val (serverSocket, serverJob) = startFakeServer(scope) { _, input, output ->
            // Consume OPEN_STREAM
            readMessage(input)
            // Reply with an error (encoder at capacity)
            writeMessage(
                output,
                ControlMessage.ErrorMessage(
                    code = "EncoderCapacity",
                    message = "encoder at maximum stream count"
                )
            )
            delay(1000)
        }

        val connection = withTimeout(3.seconds) {
            clientFor(serverSocket.localPort).connect(scope)
        }

        val lifecycleFlow = connection.openStream(windowId = 3u, scope = scope)
        val event = withTimeout(3.seconds) { lifecycleFlow.first() }

        assertTrue(event is StreamLifecycleEvent.Refused)
        val refused = event as StreamLifecycleEvent.Refused
        assertEquals("EncoderCapacity", refused.errorCode)
        assertEquals("encoder at maximum stream count", refused.message)

        connection.close()
        serverJob.cancelAndJoin()
        serverSocket.close()
    }

    @Test
    fun `default constructor parameters work with a real loopback server`() = runBlocking {
        // Exercises the default heartbeatSchedulerFactory and socketFactory code paths
        // that remain uncovered when all other tests supply their own factories.
        val scope = CoroutineScope(Dispatchers.IO)
        val (serverSocket, serverJob) = startFakeServer(scope) { _, _, _ ->
            delay(500)
        }

        // Use the 3-param constructor — heartbeatSchedulerFactory and socketFactory are defaults
        val client = MultiStreamControlClient(
            host = loopbackAddress(),
            port = serverSocket.localPort,
            displayCapabilities = capabilities
        )
        val connection = withTimeout(3.seconds) { client.connect(scope) }
        assertEquals(2, connection.serverHello.serverVersion)

        connection.close()
        serverJob.cancelAndJoin()
        serverSocket.close()
    }

    @Test
    fun `send transmits arbitrary messages to the server`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        val receivedAfterHandshake: MutableList<ControlMessage> = mutableListOf()
        val (serverSocket, serverJob) = startFakeServer(scope) { _, input, _ ->
            // Read one message the client sends after handshake
            val message = readMessage(input)
            receivedAfterHandshake.add(message)
        }

        val connection = withTimeout(3.seconds) {
            clientFor(serverSocket.localPort).connect(scope)
        }

        connection.send(ControlMessage.ListWindows)

        serverJob.join()
        serverSocket.close()
        connection.close()

        assertEquals(1, receivedAfterHandshake.size)
        assertTrue(receivedAfterHandshake[0] is ControlMessage.ListWindows)
    }

    @Test
    fun `pauseStream sends PAUSE_STREAM to server`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        val received: MutableList<ControlMessage> = mutableListOf()
        val (serverSocket, serverJob) = startFakeServer(scope) { _, input, _ ->
            received.add(readMessage(input))
        }

        val connection = withTimeout(3.seconds) {
            clientFor(serverSocket.localPort).connect(scope)
        }
        connection.pauseStream(streamId = 4)

        serverJob.join()
        serverSocket.close()
        connection.close()

        assertEquals(1, received.size)
        assertTrue(received[0] is ControlMessage.PauseStream)
        assertEquals(4, (received[0] as ControlMessage.PauseStream).streamId)
    }

    @Test
    fun `resumeStream sends RESUME_STREAM to server`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        val received: MutableList<ControlMessage> = mutableListOf()
        val (serverSocket, serverJob) = startFakeServer(scope) { _, input, _ ->
            received.add(readMessage(input))
        }

        val connection = withTimeout(3.seconds) {
            clientFor(serverSocket.localPort).connect(scope)
        }
        connection.resumeStream(streamId = 5)

        serverJob.join()
        serverSocket.close()
        connection.close()

        assertEquals(1, received.size)
        assertTrue(received[0] is ControlMessage.ResumeStream)
        assertEquals(5, (received[0] as ControlMessage.ResumeStream).streamId)
    }

    @Test
    fun `focusWindow sends FOCUS_WINDOW to server`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        val received: MutableList<ControlMessage> = mutableListOf()
        val (serverSocket, serverJob) = startFakeServer(scope) { _, input, _ ->
            received.add(readMessage(input))
        }

        val connection = withTimeout(3.seconds) {
            clientFor(serverSocket.localPort).connect(scope)
        }
        connection.focusWindow(streamId = 6)

        serverJob.join()
        serverSocket.close()
        connection.close()

        assertEquals(1, received.size)
        assertTrue(received[0] is ControlMessage.FocusWindow)
        assertEquals(6, (received[0] as ControlMessage.FocusWindow).streamId)
    }

    @Test
    fun `sendKeyEvent sends KEY_EVENT to server`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        val received: MutableList<ControlMessage> = mutableListOf()
        val (serverSocket, serverJob) = startFakeServer(scope) { _, input, _ ->
            received.add(readMessage(input))
        }

        val connection = withTimeout(3.seconds) {
            clientFor(serverSocket.localPort).connect(scope)
        }
        connection.sendKeyEvent(streamId = 7, keyCode = 65, isUnicode = false, isDown = true)

        serverJob.join()
        serverSocket.close()
        connection.close()

        assertEquals(1, received.size)
        val keyEvent = received[0]
        assertTrue(keyEvent is ControlMessage.KeyEvent)
        keyEvent as ControlMessage.KeyEvent
        assertEquals(7, keyEvent.streamId)
        assertEquals(65, keyEvent.keyCode)
        assertEquals(false, keyEvent.isUnicode)
        assertEquals(true, keyEvent.isDown)
    }

    @Test
    fun `requestKeyframe sends REQUEST_KEYFRAME to server`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        val received: MutableList<ControlMessage> = mutableListOf()
        val (serverSocket, serverJob) = startFakeServer(scope) { _, input, _ ->
            received.add(readMessage(input))
        }

        val connection = withTimeout(3.seconds) {
            clientFor(serverSocket.localPort).connect(scope)
        }
        connection.requestKeyframe(streamId = 8)

        serverJob.join()
        serverSocket.close()
        connection.close()

        assertEquals(1, received.size)
        assertTrue(received[0] is ControlMessage.RequestKeyframe)
        assertEquals(8, (received[0] as ControlMessage.RequestKeyframe).streamId)
    }

    @Test
    fun `transport failure emits TRANSPORT_FAILURE to incoming`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        val subscriberReadyGate = CompletableDeferred<Unit>()
        val (serverSocket, serverJob) = startFakeServer(scope) { _, _, output ->
            subscriberReadyGate.await()
            output.write(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
            output.flush()
            delay(1000)
        }

        val connection = withTimeout(3.seconds) {
            clientFor(
                port = serverSocket.localPort,
                heartbeatSchedulerFactory = {
                    HeartbeatScheduler(
                        sendInterval = 60.seconds,
                        silenceTimeout = 120.seconds,
                        currentTimeMilliseconds = { System.currentTimeMillis() }
                    )
                }
            ).connect(scope)
        }

        // UNDISPATCHED runs first() synchronously until it suspends with the
        // SharedFlow subscription installed. Only then release the fake server.
        val errorDeferred = scope.async(start = CoroutineStart.UNDISPATCHED) {
            connection.incoming
                .filter { it is ControlMessage.ErrorMessage }
                .first()
        }
        subscriberReadyGate.complete(Unit)

        val errorMessage = withTimeout(3.seconds) { errorDeferred.await() }
        assertTrue(errorMessage is ControlMessage.ErrorMessage)
        assertEquals("TRANSPORT_FAILURE", (errorMessage as ControlMessage.ErrorMessage).code)

        connection.close()
        serverJob.cancelAndJoin()
        serverSocket.close()
    }

    @Test
    fun `non-routed server messages are emitted on incoming`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        val subscriberReadyGate = CompletableDeferred<Unit>()
        val (serverSocket, serverJob) = startFakeServer(scope) { _, _, output ->
            subscriberReadyGate.await()
            writeMessage(
                output,
                ControlMessage.WindowAdded(
                    window = WindowDescriptor(
                        windowId = 55u,
                        hwnd = 0L,
                        processId = 0,
                        processName = "explorer",
                        title = "Desktop",
                        physicalWidth = 1920,
                        physicalHeight = 1080
                    )
                )
            )
            delay(1000)
        }

        val connection = withTimeout(3.seconds) {
            clientFor(serverSocket.localPort).connect(scope)
        }

        val messageDeferred = scope.async(start = CoroutineStart.UNDISPATCHED) {
            connection.incoming
                .filter { it is ControlMessage.WindowAdded }
                .first()
        }
        subscriberReadyGate.complete(Unit)

        val message = withTimeout(3.seconds) { messageDeferred.await() }
        assertTrue(message is ControlMessage.WindowAdded)
        assertEquals(55u.toULong(), (message as ControlMessage.WindowAdded).window.windowId)

        connection.close()
        serverJob.cancelAndJoin()
        serverSocket.close()
    }

    @Test
    fun `heartbeat timeout emits HEARTBEAT_TIMEOUT on incoming`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        val fakeInput = QueueBackedInputStream()
        fakeInput.push(
            frameBytesOf(
                ControlMessage.ServerHello(serverVersion = 2, udpPort = 5000, windows = emptyList())
            )
        )
        val fakeOutput = java.io.ByteArrayOutputStream()
        val fakeSocket = FakeSocket(fakeInput, fakeOutput)

        val heartbeatClockMilliseconds = java.util.concurrent.atomic.AtomicLong(0)
        val client = MultiStreamControlClient(
            host = "unused",
            port = 0,
            displayCapabilities = capabilities,
            heartbeatSchedulerFactory = {
                HeartbeatScheduler(
                    sendInterval = 100.milliseconds,
                    silenceTimeout = 300.milliseconds,
                    currentTimeMilliseconds = { heartbeatClockMilliseconds.get() }
                )
            },
            socketFactory = { _, _ -> fakeSocket }
        )

        try {
            val connection = client.connect(scope)

            val errorDeferred = scope.async(start = CoroutineStart.UNDISPATCHED) {
                connection.incoming.filter { it is ControlMessage.ErrorMessage }.first()
            }
            // Advance fake time repeatedly after the replay-zero SharedFlow has a subscriber so
            // that regardless of whether HeartbeatScheduler.run() initialized before or after this point,
            // the clock advances past the silence timeout relative to its initial read.
            withTimeout(5.seconds) {
                while (!errorDeferred.isCompleted) {
                    heartbeatClockMilliseconds.addAndGet(500)
                    delay(20)
                }
            }

            val error = errorDeferred.await()
            assertTrue(error is ControlMessage.ErrorMessage)
            assertEquals("HEARTBEAT_TIMEOUT", (error as ControlMessage.ErrorMessage).code)

            connection.close()
        } finally {
            fakeInput.signalEndOfStream()
            scope.cancel()
        }
    }


    @Test
    fun `connect emits TcpConnectFailed when socketFactory throws`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        val tree = InAppBufferTree(replay = 16)
        Timber.plant(tree)
        val connectError = IOException("connection refused")
        val client = MultiStreamControlClient(
            host = "127.0.0.1",
            port = 9,
            displayCapabilities = capabilities,
            socketFactory = { _, _ -> throw connectError }
        )

        var caughtException: Throwable? = null
        try {
            client.connect(scope)
        } catch (exception: Exception) {
            caughtException = exception
        }

        // Collect from replay buffer before uprooting the tree.
        val event = withTimeout(1.seconds) {
            tree.events.first { it.pipelineEvent is PipelineEvent.TcpConnectFailed }
        }
        Timber.uproot(tree)

        assertTrue(caughtException is IOException)
        assertEquals("connection refused", caughtException?.message)
        val tcpFailed = event.pipelineEvent as PipelineEvent.TcpConnectFailed
        assertEquals("127.0.0.1", tcpFailed.host)
        assertEquals(9, tcpFailed.port)
        // The reported cause is the same instance thrown by the socketFactory.
        assertEquals(connectError, tcpFailed.cause)
    }

    // ─── Write-side transport failure ─────────────────────────────────────────────
    //
    // Killing the server mid-stream makes the next control-plane WRITE throw
    // (SocketException: Broken pipe), which used to escape the heartbeat coroutine and
    // take the viewer process down with it. These tests drive that path through a fake
    // socket whose output stream fails after the handshake.

    /**
     * Drives a heartbeat write into a dead socket and asserts the failure is reported as a
     * TRANSPORT_FAILURE rather than escaping the coroutine.
     *
     * The heartbeat clock is injected and frozen so the heartbeat cannot fire until the test
     * has subscribed to [MultiStreamControlConnection.incoming]; nothing here asserts on
     * elapsed wall-clock time.
     */
    @Test
    fun `heartbeat write failure emits TRANSPORT_FAILURE once without crashing the scope`() =
        runBlocking {
            val uncaughtFailures = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
            val exceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
                uncaughtFailures.add(throwable)
            }
            val scope = CoroutineScope(
                Dispatchers.IO + kotlinx.coroutines.SupervisorJob() + exceptionHandler
            )

            val fakeInput = QueueBackedInputStream()
            fakeInput.push(
                frameBytesOf(
                    ControlMessage.ServerHello(serverVersion = 2, udpPort = 5000, windows = emptyList())
                )
            )
            // HELLO and VIEWER_READY complete the handshake; the heartbeat is the third frame.
            val fakeOutput = BrokenPipeOutputStream(framesBeforeFailure = 2)
            val fakeSocket = FakeSocket(fakeInput, fakeOutput)

            val heartbeatClockMilliseconds = java.util.concurrent.atomic.AtomicLong(0)
            val client = MultiStreamControlClient(
                host = "unused",
                port = 0,
                displayCapabilities = capabilities,
                heartbeatSchedulerFactory = {
                    HeartbeatScheduler(
                        sendInterval = 2.seconds,
                        silenceTimeout = 120.seconds,
                        currentTimeMilliseconds = { heartbeatClockMilliseconds.get() }
                    )
                },
                socketFactory = { _, _ -> fakeSocket }
            )

            try {
                val connection = client.connect(scope)

                val errors = java.util.concurrent.CopyOnWriteArrayList<ControlMessage.ErrorMessage>()
                val collectorJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    connection.incoming
                        .filter { it is ControlMessage.ErrorMessage }
                        .collect { errors.add(it as ControlMessage.ErrorMessage) }
                }

                // Subscribed: advance fake time repeatedly so the heartbeat interval elapses
                // relative to HeartbeatScheduler.run()'s initial clock read.
                withTimeout(10.seconds) {
                    while (errors.none { it.code == "TRANSPORT_FAILURE" }) {
                        heartbeatClockMilliseconds.addAndGet(3_000)
                        delay(20)
                    }
                }

                // A user-initiated send after the socket is dead fails cleanly for its caller
                // and does not report a second transport failure.
                val sendResult = runCatching {
                    connection.send(ControlMessage.RequestKeyframe(streamId = 1))
                }
                assertTrue(sendResult.isFailure, "send on a dead socket should fail its caller")
                assertTrue(sendResult.exceptionOrNull() is IOException)

                assertEquals(
                    1,
                    errors.count { it.code == "TRANSPORT_FAILURE" },
                    "TRANSPORT_FAILURE should be reported once, not once per failed write"
                )
                awaitCondition("the socket to be closed once") {
                    fakeSocket.closeCount.get() == 1
                }
                assertTrue(
                    uncaughtFailures.isEmpty(),
                    "no exception may escape the scope, got: $uncaughtFailures"
                )

                collectorJob.cancelAndJoin()
            } finally {
                fakeInput.signalEndOfStream()
                scope.cancel()
            }
            Unit
        }

    /**
     * Two windows opened at once, the second refused. The server's ERROR carries no windowId, so
     * it is correlated by request order; routing it to "some registered mailbox" instead handed
     * window 2's refusal to window 1, which consumed it as its own answer, dropped its real
     * STREAM_STARTED, and left window 2 waiting forever. Reopening N windows after a reconnect
     * does exactly this, so it matters.
     */
    @Test
    fun `a refusal answers the window that was refused, not the first one pending`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        val firstWindowId = 11UL
        val secondWindowId = 22UL

        // Which OPEN_STREAM the server saw first. The two client coroutines race to write, so the
        // test reads the order off the wire rather than assuming one.
        val answeredFirst = CompletableDeferred<ULong>()

        val (serverSocket, serverJob) = startFakeServer(scope) { _, input, output ->
            // Both OPEN_STREAMs arrive before either is answered, which is what makes the
            // mailboxes overlap and the correlation matter.
            val firstRequest = readMessage(input) as ControlMessage.OpenStream
            val secondRequest = readMessage(input) as ControlMessage.OpenStream
            answeredFirst.complete(firstRequest.windowId)

            // The first request succeeds, the second is refused - in request order, as the
            // coordinator answers them.
            writeMessage(
                output,
                ControlMessage.StreamStarted(
                    streamId = 1,
                    windowId = firstRequest.windowId,
                    width = 1920,
                    height = 1080,
                    framesPerSecond = 60,
                    codec = "h264"
                )
            )
            writeMessage(
                output,
                ControlMessage.ErrorMessage(
                    "WINDOW_NOT_FOUND",
                    "window ${secondRequest.windowId} not found"
                )
            )
            delay(5_000)
        }

        try {
            val connection = clientFor(serverSocket.localPort).connect(scope)

            val firstEvent = scope.async {
                withTimeout(10.seconds) { connection.openStream(firstWindowId, scope).first() }
            }
            val secondEvent = scope.async {
                withTimeout(10.seconds) { connection.openStream(secondWindowId, scope).first() }
            }

            val eventsByWindowId: Map<ULong, StreamLifecycleEvent> = mapOf(
                firstWindowId to firstEvent.await(),
                secondWindowId to secondEvent.await()
            )
            val openedWindowId: ULong = withTimeout(10.seconds) { answeredFirst.await() }
            val refusedWindowId: ULong =
                if (openedWindowId == firstWindowId) secondWindowId else firstWindowId

            val opened = eventsByWindowId.getValue(openedWindowId)
            val refused = eventsByWindowId.getValue(refusedWindowId)

            assertTrue(
                opened is StreamLifecycleEvent.Opened,
                "window $openedWindowId was answered first and should be Opened, got $opened"
            )
            assertEquals(openedWindowId, (opened as StreamLifecycleEvent.Opened).windowId)
            assertTrue(
                refused is StreamLifecycleEvent.Refused,
                "window $refusedWindowId was the refused one, got $refused"
            )
            assertEquals("WINDOW_NOT_FOUND", (refused as StreamLifecycleEvent.Refused).errorCode)
        } finally {
            serverJob.cancel()
            runCatching { serverSocket.close() }
            scope.cancel()
        }
        Unit
    }

    /**
     * A server shut down cleanly gives the reader EOF rather than an exception. That is still a
     * loss from the viewer's side, so it must report TRANSPORT_FAILURE instead of going quiet
     * until the heartbeat notices seconds later.
     */
    @Test
    fun `a clean server close reports TRANSPORT_FAILURE from the reader`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        val fakeInput = QueueBackedInputStream()
        fakeInput.push(
            frameBytesOf(
                ControlMessage.ServerHello(serverVersion = 2, udpPort = 5000, windows = emptyList())
            )
        )
        val fakeOutput = BrokenPipeOutputStream(framesBeforeFailure = Int.MAX_VALUE)
        val fakeSocket = FakeSocket(fakeInput, fakeOutput)

        val client = MultiStreamControlClient(
            host = "unused",
            port = 0,
            displayCapabilities = capabilities,
            heartbeatSchedulerFactory = {
                HeartbeatScheduler(
                    sendInterval = 600.seconds,
                    silenceTimeout = 1_200.seconds,
                    currentTimeMilliseconds = { 0L }
                )
            },
            socketFactory = { _, _ -> fakeSocket }
        )

        try {
            val connection = client.connect(scope)
            val failure = scope.async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(10.seconds) {
                    connection.incoming.filter { it is ControlMessage.ErrorMessage }.first()
                }
            }
            // The server hangs up.
            fakeInput.signalEndOfStream()

            val error = failure.await() as ControlMessage.ErrorMessage
            assertEquals("TRANSPORT_FAILURE", error.code)
            awaitCondition("the socket to be closed once") {
                fakeSocket.closeCount.get() == 1
            }
        } finally {
            scope.cancel()
        }
        Unit
    }

    /**
     * openStream sends OPEN_STREAM from inside its own coroutine. On a dead socket that write
     * throws, which must surface as a Refused event rather than an uncaught failure.
     */
    @Test
    fun `openStream on a dead socket refuses the stream instead of crashing the scope`() =
        runBlocking {
            val uncaughtFailures = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
            val exceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
                uncaughtFailures.add(throwable)
            }
            val scope = CoroutineScope(
                Dispatchers.IO + kotlinx.coroutines.SupervisorJob() + exceptionHandler
            )

            val fakeInput = QueueBackedInputStream()
            fakeInput.push(
                frameBytesOf(
                    ControlMessage.ServerHello(serverVersion = 2, udpPort = 5000, windows = emptyList())
                )
            )
            val fakeOutput = BrokenPipeOutputStream(framesBeforeFailure = 2)
            val fakeSocket = FakeSocket(fakeInput, fakeOutput)

            val client = MultiStreamControlClient(
                host = "unused",
                port = 0,
                displayCapabilities = capabilities,
                heartbeatSchedulerFactory = {
                    HeartbeatScheduler(
                        sendInterval = 600.seconds,
                        silenceTimeout = 1_200.seconds,
                        currentTimeMilliseconds = { 0L }
                    )
                },
                socketFactory = { _, _ -> fakeSocket }
            )

            try {
                val connection = client.connect(scope)
                val event: StreamLifecycleEvent = withTimeout(10.seconds) {
                    connection.openStream(windowId = 7UL, scope = scope).first()
                }
                assertTrue(event is StreamLifecycleEvent.Refused, "expected Refused but got $event")
                assertEquals("TRANSPORT_FAILURE", (event as StreamLifecycleEvent.Refused).errorCode)
                assertTrue(
                    uncaughtFailures.isEmpty(),
                    "no exception may escape the scope, got: $uncaughtFailures"
                )
            } finally {
                fakeInput.signalEndOfStream()
                scope.cancel()
            }
            Unit
        }
}
