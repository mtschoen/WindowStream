package com.mtschoen.windowstream.viewer

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mtschoen.windowstream.viewer.control.ControlMessage
import com.mtschoen.windowstream.viewer.control.DisplayCapabilities
import com.mtschoen.windowstream.viewer.control.MultiStreamControlClient
import com.mtschoen.windowstream.viewer.control.MultiStreamControlConnection
import com.mtschoen.windowstream.viewer.control.StreamLifecycleEvent
import com.mtschoen.windowstream.viewer.decoder.MediaCodecDecoder
import com.mtschoen.windowstream.viewer.fakes.FakeWindowStreamServer
import com.mtschoen.windowstream.viewer.fakes.RecordedH264Stream
import com.mtschoen.windowstream.viewer.fakes.TestFrameSink
import com.mtschoen.windowstream.viewer.transport.StreamMultiplexer
import com.mtschoen.windowstream.viewer.transport.UdpTransportReceiver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.time.Duration.Companion.seconds

/**
 * End-to-end loopback test that verifies the full viewer pipeline decodes and renders frames
 * from a pre-recorded H.264 Annex-B bitstream served by a local fake WindowStream server.
 */
@RunWith(AndroidJUnit4::class)
class LoopbackEndToEndTest {

    @Test
    fun textureSinkReportsFramesRenderedForRecordedH264() = runBlocking {
        val assetContext = InstrumentationRegistry.getInstrumentation().context
        val frames = assetContext.assets.open("sample-h264.bin").use { inputStream ->
            RecordedH264Stream.loadAnnexBFrames(inputStream)
        }
        assertTrue(
            "test asset should contain at least 30 NAL units, got ${frames.size}",
            frames.size >= 30
        )

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var fakeServer: FakeWindowStreamServer? = null
        var connection: MultiStreamControlConnection? = null
        var receiver: UdpTransportReceiver? = null
        var decoder: MediaCodecDecoder? = null
        var routingJob: Job? = null

        try {
            withTimeout(30.seconds) {
                // Resolved by the custom socketFactory after the UDP receive socket is bound.
                // FakeWindowStreamServer awaits this before sending any UDP frames.
                val viewerUdpPortDeferred: CompletableDeferred<Int> = CompletableDeferred()

                val server = FakeWindowStreamServer(
                    frames = frames,
                    viewerUdpPortDeferred = viewerUdpPortDeferred,
                    width = 320,
                    height = 240,
                    framesPerSecond = 60
                )
                fakeServer = server
                server.start(scope)

                val sink = TestFrameSink()

                val conn = MultiStreamControlClient(
                    host = FakeWindowStreamServer.IPV4_LOOPBACK,
                    port = server.controlPort,
                    displayCapabilities = DisplayCapabilities(1920, 1080, listOf("h264")),
                ).connect(scope)
                connection = conn

                val recv = UdpTransportReceiver(
                    bindAddress = InetAddress.getByName(FakeWindowStreamServer.IPV4_LOOPBACK),
                    requestedPort = 0,
                    emissionCapacity = 256,
                    socketFactory = { address ->
                        DatagramSocket(address).also { socket ->
                            socket.receiveBufferSize = 2 * 1024 * 1024
                            viewerUdpPortDeferred.complete(socket.localPort)
                        }
                    },
                )
                receiver = recv

                val multiplexer = StreamMultiplexer()
                val receiverFrames = recv.start(scope)
                conn.send(ControlMessage.ViewerReady(recv.boundPort))
                routingJob = scope.launch { receiverFrames.collect { multiplexer.route(it) } }

                val openEvent = conn.openStream(server.fakeWindowId, scope).first()
                assertTrue(
                    "expected Opened event, got ${openEvent::class.simpleName}",
                    openEvent is StreamLifecycleEvent.Opened
                )
                val opened = openEvent as StreamLifecycleEvent.Opened

                val dec = MediaCodecDecoder(
                    frameSink = sink,
                    onKeyframeRequested = { conn.requestKeyframe(opened.streamId) },
                    streamId = opened.streamId,
                    codecName = "c2.android.avc.decoder",
                    outputToSurface = false,
                )
                decoder = dec
                conn.requestKeyframe(opened.streamId)
                dec.start(scope, multiplexer.flowFor(opened.streamId), opened.width, opened.height)

                Log.i("LoopbackE2E", "Pipeline connected. Waiting for 30 decoded frames...")
                var lastLogged = 0L
                while (sink.framesRenderedCount.get() < 30) {
                    val now = System.currentTimeMillis()
                    if (now - lastLogged >= 2000) {
                        Log.i("LoopbackE2E", "framesRenderedCount=${sink.framesRenderedCount.get()}")
                        lastLogged = now
                    }
                    delay(100)
                }

                Log.i("LoopbackE2E", "Done. framesRenderedCount=${sink.framesRenderedCount.get()}")
                assertTrue(sink.framesRenderedCount.get() >= 30)
            }
        } finally {
            runCatching { decoder?.stop() }
            runCatching { receiver?.close() }
            runCatching { connection?.close() }
            runCatching { fakeServer?.close() }
            routingJob?.cancel()
            scope.cancel()
        }
    }
}
