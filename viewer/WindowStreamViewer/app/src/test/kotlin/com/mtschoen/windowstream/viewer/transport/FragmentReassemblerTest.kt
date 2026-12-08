package com.mtschoen.windowstream.viewer.transport

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class FragmentReassemblerTest {
    private fun makePacket(
        streamId: Int,
        sequence: Long,
        presentationTimestampMicroseconds: Long,
        flags: Int,
        fragmentIndex: Int,
        fragmentTotal: Int,
        payload: ByteArray
    ): ByteArray {
        val buffer = ByteArray(PacketHeader.HEADER_BYTE_LENGTH + payload.size)
        buffer[0] = 0x57; buffer[1] = 0x53; buffer[2] = 0x54; buffer[3] = 0x52
        writeInt(buffer, 4, streamId)
        writeInt(buffer, 8, sequence.toInt())
        writeLong(buffer, 12, presentationTimestampMicroseconds)
        buffer[20] = flags.toByte()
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
        for (byteIndex in 0 until 8) {
            buffer[offset + byteIndex] = ((value ushr ((7 - byteIndex) * 8)) and 0xFFL).toByte()
        }
    }

    @Test
    fun `single fragment reassembles immediately`() {
        var now = 0L
        val reassembler = FragmentReassembler(timeoutMilliseconds = 500) { now }
        val packet: ByteArray = makePacket(
            streamId = 1, sequence = 10, presentationTimestampMicroseconds = 100,
            flags = PacketHeader.FLAG_IDR_FRAME or PacketHeader.FLAG_LAST_FRAGMENT,
            fragmentIndex = 0, fragmentTotal = 1,
            payload = byteArrayOf(1, 2, 3)
        )
        val frame: EncodedFrame? = reassembler.offer(PacketHeader.parse(packet, packet.size))
        assertEquals(1, frame?.streamId)
        assertEquals(10L, frame?.sequence)
        assertEquals(true, frame?.isIdrFrame)
        assertEquals(listOf<Byte>(1, 2, 3), frame?.payload?.toList())
    }

    @Test
    fun `three fragments reassemble in order`() {
        var now = 0L
        val reassembler = FragmentReassembler(timeoutMilliseconds = 500) { now }
        val sequences = intArrayOf(0, 1, 2)
        var completed: EncodedFrame? = null
        for (fragmentIndex in sequences) {
            val isLast: Boolean = fragmentIndex == 2
            val flags: Int = if (isLast) PacketHeader.FLAG_LAST_FRAGMENT else 0
            val packet: ByteArray = makePacket(
                streamId = 2, sequence = 99, presentationTimestampMicroseconds = 500,
                flags = flags, fragmentIndex = fragmentIndex, fragmentTotal = 3,
                payload = byteArrayOf((10 + fragmentIndex).toByte(), (20 + fragmentIndex).toByte())
            )
            val result: EncodedFrame? = reassembler.offer(PacketHeader.parse(packet, packet.size))
            if (result != null) completed = result
        }
        assertEquals(listOf<Byte>(10, 20, 11, 21, 12, 22), completed?.payload?.toList())
    }

    @Test
    fun `out of order fragments still reassemble`() {
        var now = 0L
        val reassembler = FragmentReassembler(timeoutMilliseconds = 500) { now }
        val indexes = intArrayOf(2, 0, 1)
        var completed: EncodedFrame? = null
        for (fragmentIndex in indexes) {
            val isLast: Boolean = fragmentIndex == 2
            val flags: Int = if (isLast) PacketHeader.FLAG_LAST_FRAGMENT else 0
            val packet: ByteArray = makePacket(
                streamId = 2, sequence = 50, presentationTimestampMicroseconds = 0,
                flags = flags, fragmentIndex = fragmentIndex, fragmentTotal = 3,
                payload = byteArrayOf((100 + fragmentIndex).toByte())
            )
            val result: EncodedFrame? = reassembler.offer(PacketHeader.parse(packet, packet.size))
            if (result != null) completed = result
        }
        assertEquals(listOf<Byte>(100, 101, 102), completed?.payload?.toList())
    }

    @Test
    fun `duplicate fragment is idempotent`() {
        var now = 0L
        val reassembler = FragmentReassembler(timeoutMilliseconds = 500) { now }
        val firstPacket: ByteArray = makePacket(
            streamId = 1, sequence = 5, presentationTimestampMicroseconds = 0,
            flags = 0, fragmentIndex = 0, fragmentTotal = 2,
            payload = byteArrayOf(0x01)
        )
        val firstDuplicate: ByteArray = firstPacket.copyOf()
        val lastPacket: ByteArray = makePacket(
            streamId = 1, sequence = 5, presentationTimestampMicroseconds = 0,
            flags = PacketHeader.FLAG_LAST_FRAGMENT, fragmentIndex = 1, fragmentTotal = 2,
            payload = byteArrayOf(0x02)
        )
        assertNull(reassembler.offer(PacketHeader.parse(firstPacket, firstPacket.size)))
        assertNull(reassembler.offer(PacketHeader.parse(firstDuplicate, firstDuplicate.size)))
        val frame: EncodedFrame? = reassembler.offer(PacketHeader.parse(lastPacket, lastPacket.size))
        assertEquals(listOf<Byte>(0x01, 0x02), frame?.payload?.toList())
    }

    @Test
    fun `incomplete reassembly is evicted after timeout`() {
        var now = 0L
        val reassembler = FragmentReassembler(timeoutMilliseconds = 500) { now }
        val partialPacket: ByteArray = makePacket(
            streamId = 1, sequence = 7, presentationTimestampMicroseconds = 0,
            flags = 0, fragmentIndex = 0, fragmentTotal = 3,
            payload = byteArrayOf(1)
        )
        reassembler.offer(PacketHeader.parse(partialPacket, partialPacket.size))
        now = 501
        val evicted: List<Long> = reassembler.evictTimedOut()
        assertEquals(listOf(7L), evicted)
    }

    @Test
    fun `interleaved streams are kept separate`() {
        var now = 0L
        val reassembler = FragmentReassembler(timeoutMilliseconds = 500) { now }
        val firstStreamPart1: ByteArray = makePacket(1, 1, 0, 0, 0, 2, byteArrayOf(0x0A))
        val secondStreamPart1: ByteArray = makePacket(2, 1, 0, 0, 0, 2, byteArrayOf(0x0B))
        val firstStreamPart2: ByteArray = makePacket(1, 1, 0, PacketHeader.FLAG_LAST_FRAGMENT, 1, 2, byteArrayOf(0x1A))
        val secondStreamPart2: ByteArray = makePacket(2, 1, 0, PacketHeader.FLAG_LAST_FRAGMENT, 1, 2, byteArrayOf(0x1B))
        assertNull(reassembler.offer(PacketHeader.parse(firstStreamPart1, firstStreamPart1.size)))
        assertNull(reassembler.offer(PacketHeader.parse(secondStreamPart1, secondStreamPart1.size)))
        val frameStreamOne: EncodedFrame? = reassembler.offer(PacketHeader.parse(firstStreamPart2, firstStreamPart2.size))
        val frameStreamTwo: EncodedFrame? = reassembler.offer(PacketHeader.parse(secondStreamPart2, secondStreamPart2.size))
        assertEquals(listOf<Byte>(0x0A, 0x1A), frameStreamOne?.payload?.toList())
        assertEquals(listOf<Byte>(0x0B, 0x1B), frameStreamTwo?.payload?.toList())
    }

    @Test
    fun `three hundred fragments reassemble byte exact`() {
        var now = 0L
        val reassembler = FragmentReassembler(timeoutMilliseconds = 500) { now }
        val fragmentTotal = 300
        var completed: EncodedFrame? = null
        for (fragmentIndex in 0 until fragmentTotal) {
            val isLast: Boolean = fragmentIndex == fragmentTotal - 1
            val flags: Int = if (isLast) PacketHeader.FLAG_LAST_FRAGMENT else 0
            val packet: ByteArray = makePacket(
                streamId = 4, sequence = 77, presentationTimestampMicroseconds = 1234,
                flags = flags, fragmentIndex = fragmentIndex, fragmentTotal = fragmentTotal,
                payload = byteArrayOf((fragmentIndex % 251).toByte())
            )
            val result: EncodedFrame? = reassembler.offer(PacketHeader.parse(packet, packet.size))
            if (result != null) completed = result
        }
        val expected: List<Byte> = (0 until fragmentTotal).map { (it % 251).toByte() }
        assertEquals(expected, completed?.payload?.toList())
        assertEquals(4, completed?.streamId)
        assertEquals(77L, completed?.sequence)
    }

    @Test
    fun `evictTimedOut returns empty list when nothing has timed out`() {
        var now = 0L
        val reassembler = FragmentReassembler(timeoutMilliseconds = 500) { now }
        val partialPacket: ByteArray = makePacket(
            streamId = 1, sequence = 9, presentationTimestampMicroseconds = 0,
            flags = 0, fragmentIndex = 0, fragmentTotal = 2,
            payload = byteArrayOf(1)
        )
        reassembler.offer(PacketHeader.parse(partialPacket, partialPacket.size))
        now = 499 // still within timeout window
        val evicted: List<Long> = reassembler.evictTimedOut()
        assertEquals(emptyList<Long>(), evicted)
    }

    @Test
    fun `exceeding maxPartialFrames evicts oldest incomplete sequence`() {
        var now = 0L
        val reassembler = FragmentReassembler(timeoutMilliseconds = 500, maxPartialFrames = 2) { now }
        val packetSeq1Part0 = makePacket(1, 101, 0, 0, 0, 2, byteArrayOf(1))
        val packetSeq2Part0 = makePacket(1, 102, 0, 0, 0, 2, byteArrayOf(2))
        val packetSeq3Part0 = makePacket(1, 103, 0, 0, 0, 2, byteArrayOf(3))
        val packetSeq1Part1 = makePacket(1, 101, 0, PacketHeader.FLAG_LAST_FRAGMENT, 1, 2, byteArrayOf(11))
        val packetSeq2Part1 = makePacket(1, 102, 0, PacketHeader.FLAG_LAST_FRAGMENT, 1, 2, byteArrayOf(12))
        val packetSeq3Part1 = makePacket(1, 103, 0, PacketHeader.FLAG_LAST_FRAGMENT, 1, 2, byteArrayOf(13))

        // Offer first fragment of 3 different sequences with maxPartialFrames = 2
        assertNull(reassembler.offer(PacketHeader.parse(packetSeq1Part0, packetSeq1Part0.size)))
        assertNull(reassembler.offer(PacketHeader.parse(packetSeq2Part0, packetSeq2Part0.size)))
        // Offering seq 3 should evict seq 1 (the oldest)
        assertNull(reassembler.offer(PacketHeader.parse(packetSeq3Part0, packetSeq3Part0.size)))

        // Completing seq 2 and seq 3 should succeed
        val frame2 = reassembler.offer(PacketHeader.parse(packetSeq2Part1, packetSeq2Part1.size))
        val frame3 = reassembler.offer(PacketHeader.parse(packetSeq3Part1, packetSeq3Part1.size))
        assertEquals(listOf<Byte>(2, 12), frame2?.payload?.toList())
        assertEquals(listOf<Byte>(3, 13), frame3?.payload?.toList())

        // Sending fragment 1 for seq 1 cannot complete it because fragment 0 was evicted earlier
        assertNull(reassembler.offer(PacketHeader.parse(packetSeq1Part1, packetSeq1Part1.size)))
    }


    @Test
    fun `conflicting fragmentTotal for existing partial sequence is rejected`() {
        var now = 0L
        val reassembler = FragmentReassembler(timeoutMilliseconds = 500) { now }
        val firstPacket = makePacket(1, 55, 0, 0, 0, 3, byteArrayOf(1))
        val conflictingPacket = makePacket(1, 55, 0, 0, 1, 4, byteArrayOf(2))
        val secondPacket = makePacket(1, 55, 0, 0, 1, 3, byteArrayOf(2))
        val thirdPacket = makePacket(1, 55, 0, PacketHeader.FLAG_LAST_FRAGMENT, 2, 3, byteArrayOf(3))

        assertNull(reassembler.offer(PacketHeader.parse(firstPacket, firstPacket.size)))
        // Conflicting total 4 != 3 is rejected and returns null
        assertNull(reassembler.offer(PacketHeader.parse(conflictingPacket, conflictingPacket.size)))
        assertNull(reassembler.offer(PacketHeader.parse(secondPacket, secondPacket.size)))
        val frame = reassembler.offer(PacketHeader.parse(thirdPacket, thirdPacket.size))
        assertEquals(listOf<Byte>(1, 2, 3), frame?.payload?.toList())
    }

    @Test
    fun `conflicting presentation timestamp for existing partial sequence is rejected`() {
        val now = 0L
        val reassembler = FragmentReassembler(timeoutMilliseconds = 500) { now }
        val firstPacket = makePacket(1, 56, 1000, 0, 0, 2, byteArrayOf(1))
        val conflictingPacket = makePacket(1, 56, 2000, PacketHeader.FLAG_LAST_FRAGMENT, 1, 2, byteArrayOf(9))
        val secondPacket = makePacket(1, 56, 1000, PacketHeader.FLAG_LAST_FRAGMENT, 1, 2, byteArrayOf(2))

        assertNull(reassembler.offer(PacketHeader.parse(firstPacket, firstPacket.size)))
        // A fragment whose timestamp contradicts the buffered frame is dropped, not stored
        assertNull(reassembler.offer(PacketHeader.parse(conflictingPacket, conflictingPacket.size)))
        val frame = reassembler.offer(PacketHeader.parse(secondPacket, secondPacket.size))
        assertEquals(1000L, frame?.presentationTimestampMicroseconds)
        assertEquals(listOf<Byte>(1, 2), frame?.payload?.toList())
    }

    @Test
    fun `conflicting idr flag for existing non-idr partial sequence is rejected`() {
        val now = 0L
        val reassembler = FragmentReassembler(timeoutMilliseconds = 500) { now }
        val firstPacket = makePacket(1, 57, 0, 0, 0, 2, byteArrayOf(1))
        val conflictingPacket = makePacket(
            1, 57, 0, PacketHeader.FLAG_IDR_FRAME or PacketHeader.FLAG_LAST_FRAGMENT, 1, 2, byteArrayOf(9)
        )
        val secondPacket = makePacket(1, 57, 0, PacketHeader.FLAG_LAST_FRAGMENT, 1, 2, byteArrayOf(2))

        assertNull(reassembler.offer(PacketHeader.parse(firstPacket, firstPacket.size)))
        assertNull(reassembler.offer(PacketHeader.parse(conflictingPacket, conflictingPacket.size)))
        val frame = reassembler.offer(PacketHeader.parse(secondPacket, secondPacket.size))
        assertEquals(false, frame?.isIdrFrame)
        assertEquals(listOf<Byte>(1, 2), frame?.payload?.toList())
    }

    @Test
    fun `conflicting non-idr flag for existing idr partial sequence is rejected`() {
        val now = 0L
        val reassembler = FragmentReassembler(timeoutMilliseconds = 500) { now }
        val firstPacket = makePacket(1, 58, 0, PacketHeader.FLAG_IDR_FRAME, 0, 2, byteArrayOf(1))
        val conflictingPacket = makePacket(1, 58, 0, PacketHeader.FLAG_LAST_FRAGMENT, 1, 2, byteArrayOf(9))
        val secondPacket = makePacket(
            1, 58, 0, PacketHeader.FLAG_IDR_FRAME or PacketHeader.FLAG_LAST_FRAGMENT, 1, 2, byteArrayOf(2)
        )

        assertNull(reassembler.offer(PacketHeader.parse(firstPacket, firstPacket.size)))
        assertNull(reassembler.offer(PacketHeader.parse(conflictingPacket, conflictingPacket.size)))
        val frame = reassembler.offer(PacketHeader.parse(secondPacket, secondPacket.size))
        assertEquals(true, frame?.isIdrFrame)
        assertEquals(listOf<Byte>(1, 2), frame?.payload?.toList())
    }

    @Test
    fun `sparse fragment storage handles single fragment with large fragmentTotal without memory explosion`() {
        var now = 0L
        val reassembler = FragmentReassembler(timeoutMilliseconds = 500) { now }
        val packet = makePacket(1, 999, 0, 0, 0, 65535, byteArrayOf(42))
        assertNull(reassembler.offer(PacketHeader.parse(packet, packet.size)))
    }

    @Test
    fun `offer and eviction hold the shared monitor while consulting the clock`() {
        val monitorOwnership = mutableListOf<Boolean>()
        lateinit var reassembler: FragmentReassembler
        reassembler = FragmentReassembler(timeoutMilliseconds = 500) {
            val monitorField = FragmentReassembler::class.java.getDeclaredField("synchronizationMonitor")
            monitorField.isAccessible = true
            val monitor = monitorField.get(reassembler)
            monitorOwnership += Thread.holdsLock(monitor)
            0L
        }
        val partialPacket = makePacket(1, 700, 0, 0, 0, 2, byteArrayOf(1))

        assertNull(reassembler.offer(PacketHeader.parse(partialPacket, partialPacket.size)))
        assertEquals(emptyList<Long>(), reassembler.evictTimedOut())

        assertEquals(listOf(true, true), monitorOwnership)
    }
}


