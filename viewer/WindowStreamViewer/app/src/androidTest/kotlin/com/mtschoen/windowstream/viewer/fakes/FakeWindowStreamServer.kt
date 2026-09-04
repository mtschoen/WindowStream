package com.mtschoen.windowstream.viewer.fakes

import android.util.Log
import com.mtschoen.windowstream.viewer.control.ControlMessage
import com.mtschoen.windowstream.viewer.control.LengthPrefixFraming
import com.mtschoen.windowstream.viewer.control.ProtocolSerialization
import com.mtschoen.windowstream.viewer.control.WindowDescriptor
import com.mtschoen.windowstream.viewer.transport.PacketHeader
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.time.Duration.Companion.seconds

/**
 * Minimal fake server that speaks the WindowStream control protocol over TCP and
 * sends a pre-recorded H.264 Annex-B stream over UDP to the viewer's UDP receive port.
 *
 * The client connects and performs the HELLO/SERVER_HELLO handshake, sending an initial
 * [ControlMessage.ViewerReady] with port 0. The test's [com.mtschoen.windowstream.viewer.transport.UdpTransportReceiver]
 * then binds a UDP port and sends a second [ControlMessage.ViewerReady] with the bound port.
 * Once received, the fake server resolves [viewerUdpPortDeferred] and begins streaming UDP frames.
 * When the client sends [ControlMessage.OpenStream], the fake server responds with [ControlMessage.StreamStarted].
 *
 * The control coroutine sends periodic [ControlMessage.Heartbeat] messages so the viewer's
 * 6-second heartbeat-silence-timeout does not close the TCP control socket during the test.
 *
 * @param frames                Annex-B NAL unit byte arrays produced by [RecordedH264Stream].
 * @param viewerUdpPortDeferred Deferred resolved to the viewer's UDP receive port after the
 *                              viewer's [com.mtschoen.windowstream.viewer.transport.UdpTransportReceiver]
 *                              has called [com.mtschoen.windowstream.viewer.transport.UdpTransportReceiver.start].
 * @param streamId              Stream identifier reported in [ControlMessage.StreamStarted].
 * @param width                 Frame width in pixels.
 * @param height                Frame height in pixels.
 * @param framesPerSecond       Nominal frame rate used for presentation timestamps.
 */
class FakeWindowStreamServer(
    private val frames: List<ByteArray>,
    private val viewerUdpPortDeferred: CompletableDeferred<Int>,
    private val streamId: Int = 1,
    private val width: Int = 320,
    private val height: Int = 240,
    private val framesPerSecond: Int = 60
) {
    private lateinit var controlListener: ServerSocket
    private lateinit var udpSocket: DatagramSocket
    private var controlJob: Job? = null
    private var videoJob: Job? = null

    val fakeWindowId: ULong = 1uL

    val controlPort: Int get() = controlListener.localPort

    private fun decodeMessage(frame: ByteArray): ControlMessage =
        ProtocolSerialization.json.decodeFromString(
            ControlMessage.serializer(),
            String(frame, Charsets.UTF_8),
        )

    private fun writeMessage(output: OutputStream, writeLock: Any, message: ControlMessage) {
        val payload = ProtocolSerialization.json
            .encodeToString(ControlMessage.serializer(), message)
            .toByteArray(Charsets.UTF_8)
        synchronized(writeLock) { LengthPrefixFraming.writeFrame(output, payload) }
    }

    fun start(scope: CoroutineScope) {
        // Bind IPv4 loopback explicitly, for the same reason the UDP target below does:
        // InetAddress.getLoopbackAddress() returns ::1 on API 36, so binding it here left the
        // control listener on IPv6 while the test dials the 127.0.0.1 literal, and every connect
        // was refused. Keep this literal and the test's host in agreement.
        controlListener = ServerSocket(0, 1, InetAddress.getByName(IPV4_LOOPBACK))
        udpSocket = DatagramSocket()

        controlJob = scope.launch(Dispatchers.IO) {
            val client: Socket = controlListener.accept()
            val input = client.getInputStream()
            val output = client.getOutputStream()
            val writeLock = Any()

            // Read the viewer's HELLO frame.
            val helloFrame = LengthPrefixFraming.readFrame(input) ?: return@launch
            val helloMessage = decodeMessage(helloFrame)
            require(helloMessage is ControlMessage.Hello) {
                "expected HELLO but got ${helloMessage::class.simpleName}"
            }

            // v2 ServerHello: advertise a single fake window.
            val fakeWindow = WindowDescriptor(
                windowId = fakeWindowId,
                hwnd = 1L,
                processId = 0,
                processName = "fake",
                title = "fake-window",
                physicalWidth = width,
                physicalHeight = height
            )
            writeMessage(
                output,
                writeLock,
                ControlMessage.ServerHello(
                    serverVersion = 2,
                    udpPort = 0,
                    windows = listOf(fakeWindow)
                )
            )
            Log.i("FakeWindowStreamServer", "Sent ServerHello v2 (1 window, udpPort placeholder=0)")

            // Send periodic heartbeats so the viewer's 6-second silence-timeout does not close
            // the TCP socket before the test assertion completes.
            val heartbeatJob = launch(Dispatchers.IO) {
                while (isActive) {
                    delay(2_000)
                    runCatching {
                        writeMessage(output, writeLock, ControlMessage.Heartbeat)
                    }
                }
            }

            try {
                while (isActive) {
                    val frame = LengthPrefixFraming.readFrame(input) ?: break
                    when (val message = decodeMessage(frame)) {
                        is ControlMessage.ViewerReady -> {
                            if (message.viewerUdpPort > 0) {
                                viewerUdpPortDeferred.complete(message.viewerUdpPort)
                            }
                        }
                        is ControlMessage.OpenStream -> {
                            require(message.windowId == fakeWindowId)
                            writeMessage(
                                output,
                                writeLock,
                                ControlMessage.StreamStarted(
                                    streamId = streamId,
                                    windowId = fakeWindowId,
                                    codec = "h264",
                                    width = width,
                                    height = height,
                                    framesPerSecond = framesPerSecond,
                                )
                            )
                        }
                        is ControlMessage.RequestKeyframe,
                        ControlMessage.Heartbeat -> Unit
                        else -> error("unexpected viewer message: ${message::class.simpleName}")
                    }
                }
            } catch (ignored: Exception) {
                // Socket may close when the test calls fakeServer.close().
            } finally {
                heartbeatJob.cancel()
                runCatching { client.close() }
            }
        }

        videoJob = scope.launch(Dispatchers.IO) {
            // Wait for the viewer's UDP receiver to bind.
            val viewerUdpPort: Int = withTimeoutOrNull(10.seconds) {
                viewerUdpPortDeferred.await()
            } ?: error("Timed out waiting for viewer UDP port (video job)")

            // Use explicit IPv4 loopback so the datagram reaches the viewer's IPv4 DatagramSocket
            // (bound to 0.0.0.0). InetAddress.getLoopbackAddress() returns ::1 on API 36 which
            // is IPv6 and is dropped by an IPv4-only receiver socket.
            val targetAddress: InetAddress = InetAddress.getByName(IPV4_LOOPBACK)

            // Stream the NAL units in a continuous loop so the decoder always receives a fresh
            // SPS + PPS + IDR keyframe sequence on each pass, even if the first pass was missed
            // because MediaCodec initialisation had not completed before the initial frames arrived.
            // Each pass advances the sequence counter to keep presentation timestamps monotonic.
            var sequence: Long = 0
            var pass = 0
            while (isActive) {
                Log.i("FakeWindowStreamServer", "Starting pass $pass - sending ${frames.size} NAL units to ${targetAddress.hostAddress}:$viewerUdpPort (sequence starts at $sequence)")
                for (nalBytes in frames) {
                    if (!isActive) break
                    emitFragmented(nalBytes, sequence, targetAddress, viewerUdpPort)
                    sequence++
                    delay(1_000L / framesPerSecond)
                }
                Log.i("FakeWindowStreamServer", "Finished pass $pass")
                pass++
            }
        }
    }

    private fun emitFragmented(nalBytes: ByteArray, sequence: Long, target: InetAddress, viewerUdpPort: Int) {
        val maximumPayload: Int = PacketHeader.MAXIMUM_PAYLOAD_BYTE_LENGTH
        val fragmentCount: Int = ((nalBytes.size + maximumPayload - 1) / maximumPayload).coerceAtLeast(1)
        if (sequence == 0L || sequence % 10 == 0L) {
            Log.i("FakeWindowStreamServer", "Sending sequence=$sequence nalSize=${nalBytes.size} fragments=$fragmentCount")
        }
        for (fragmentIndex in 0 until fragmentCount) {
            val start: Int = fragmentIndex * maximumPayload
            val end: Int = minOf(nalBytes.size, start + maximumPayload)
            val slice: ByteArray = nalBytes.copyOfRange(start, end)
            val isLast: Boolean = fragmentIndex == fragmentCount - 1
            // The NAL unit type is encoded in the low 5 bits of the first byte after the start code.
            // Handle both 4-byte (00 00 00 01) and 3-byte (00 00 01) Annex-B start codes.
            val isFourByteStartCode: Boolean = nalBytes.size > 3 &&
                nalBytes[0] == 0.toByte() && nalBytes[1] == 0.toByte() &&
                nalBytes[2] == 0.toByte() && nalBytes[3] == 1.toByte()
            val nalHeaderOffset: Int = if (isFourByteStartCode) 4 else 3
            val nalUnitType: Int = if (nalBytes.size > nalHeaderOffset) {
                nalBytes[nalHeaderOffset].toInt() and 0x1F
            } else {
                0
            }
            val isIdrFrame: Boolean = nalUnitType == 5
            val flags: Int = (if (isIdrFrame) PacketHeader.FLAG_IDR_FRAME else 0) or
                (if (isLast) PacketHeader.FLAG_LAST_FRAGMENT else 0)
            val datagram: ByteArray = buildPacket(sequence, flags, fragmentIndex, fragmentCount, slice)
            runCatching {
                udpSocket.send(DatagramPacket(datagram, datagram.size, target, viewerUdpPort))
            }
        }
    }

    private fun buildPacket(
        sequence: Long,
        flags: Int,
        fragmentIndex: Int,
        fragmentTotal: Int,
        payload: ByteArray
    ): ByteArray {
        val buffer = ByteArray(PacketHeader.HEADER_BYTE_LENGTH + payload.size)
        // Magic: 'W' 'S' 'T' 'R'
        buffer[0] = 0x57; buffer[1] = 0x53; buffer[2] = 0x54; buffer[3] = 0x52
        writeInt(buffer, 4, streamId)
        writeInt(buffer, 8, sequence.toInt())
        writeLong(buffer, 12, sequence * (1_000_000L / framesPerSecond))
        buffer[20] = flags.toByte()
        // byte 21 and bytes 26 to 27 are reserved - left as zero
        writeUnsignedShort(buffer, 22, fragmentIndex)
        writeUnsignedShort(buffer, 24, fragmentTotal)
        System.arraycopy(payload, 0, buffer, PacketHeader.HEADER_BYTE_LENGTH, payload.size)
        return buffer
    }

    private fun writeUnsignedShort(buffer: ByteArray, offset: Int, value: Int) {
        buffer[offset] = ((value ushr 8) and 0xFF).toByte()
        buffer[offset + 1] = (value and 0xFF).toByte()
    }

    private fun writeInt(buffer: ByteArray, offset: Int, value: Int) {
        buffer[offset] = ((value ushr 24) and 0xFF).toByte()
        buffer[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        buffer[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        buffer[offset + 3] = (value and 0xFF).toByte()
    }

    private fun writeLong(buffer: ByteArray, offset: Int, value: Long) {
        for (index in 0 until 8) {
            buffer[offset + index] = ((value ushr ((7 - index) * 8)) and 0xFFL).toByte()
        }
    }

    fun close() {
        controlJob?.cancel()
        videoJob?.cancel()
        runCatching { controlListener.close() }
        runCatching { udpSocket.close() }
    }

    companion object {
        /**
         * Both sockets bind and target this literal rather than
         * [InetAddress.getLoopbackAddress], which resolves to the IPv6 ::1 on API 36. The
         * viewer's UDP receiver binds an IPv4 wildcard, and the control test dials the IPv4
         * literal, so an IPv6 loopback silently drops datagrams and refuses connects.
         */
        const val IPV4_LOOPBACK: String = "127.0.0.1"
    }
}
