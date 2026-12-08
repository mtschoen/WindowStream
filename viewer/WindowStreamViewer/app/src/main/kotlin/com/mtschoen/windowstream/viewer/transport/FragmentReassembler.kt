package com.mtschoen.windowstream.viewer.transport

class FragmentReassembler(
    private val timeoutMilliseconds: Long = 500,
    private val maxPartialFrames: Int = DEFAULT_MAX_PARTIAL_FRAMES,
    private val currentTimeMilliseconds: () -> Long = { System.currentTimeMillis() }
) {
    private data class PartialFrame(
        val streamId: Int,
        val sequence: Long,
        val presentationTimestampMicroseconds: Long,
        val fragmentTotal: Int,
        val fragments: MutableMap<Int, ByteArray> = HashMap(),
        val isIdrFrame: Boolean,
        val createdAtMilliseconds: Long
    )

    private val partialsByKey: MutableMap<Long, PartialFrame> = LinkedHashMap()
    private val synchronizationMonitor = Any()

    private fun keyFor(streamId: Int, sequence: Long): Long =
        (streamId.toLong() shl 32) or (sequence and 0xFFFF_FFFFL)

    fun offer(header: PacketHeader): EncodedFrame? = synchronized(synchronizationMonitor) {
        val key: Long = keyFor(header.streamId, header.sequence)
        var partial: PartialFrame? = partialsByKey[key]
        if (partial == null) {
            if (partialsByKey.size >= maxPartialFrames) {
                val oldestKey = partialsByKey.keys.iterator().next()
                partialsByKey.remove(oldestKey)
            }
            partial = PartialFrame(
                streamId = header.streamId,
                sequence = header.sequence,
                presentationTimestampMicroseconds = header.presentationTimestampMicroseconds,
                fragmentTotal = header.fragmentTotal,
                isIdrFrame = header.isIdrFrame,
                createdAtMilliseconds = currentTimeMilliseconds()
            ).also { partialsByKey[key] = it }
        } else if (partial.fragmentTotal != header.fragmentTotal
            || partial.presentationTimestampMicroseconds != header.presentationTimestampMicroseconds
            || partial.isIdrFrame != header.isIdrFrame
        ) {
            return@synchronized null
        }

        if (partial.fragments.containsKey(header.fragmentIndex)) {
            return@synchronized null
        }
        val payloadCopy = ByteArray(header.payloadLength)
        header.copyPayloadInto(payloadCopy, 0)
        partial.fragments[header.fragmentIndex] = payloadCopy

        if (partial.fragments.size < partial.fragmentTotal) return@synchronized null

        partialsByKey.remove(key)
        val totalLength: Int = partial.fragments.values.sumOf { it.size }
        val combined = ByteArray(totalLength)
        var writeOffset = 0
        for (index in 0 until partial.fragmentTotal) {
            val bytes: ByteArray = partial.fragments.getValue(index)
            System.arraycopy(bytes, 0, combined, writeOffset, bytes.size)
            writeOffset += bytes.size
        }
        EncodedFrame(
            streamId = partial.streamId,
            sequence = partial.sequence,
            presentationTimestampMicroseconds = partial.presentationTimestampMicroseconds,
            isIdrFrame = partial.isIdrFrame,
            payload = combined
        )
    }

    fun evictTimedOut(): List<Long> = synchronized(synchronizationMonitor) {
        val now: Long = currentTimeMilliseconds()
        val evictedSequences: MutableList<Long> = mutableListOf()
        val iterator = partialsByKey.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now - entry.value.createdAtMilliseconds >= timeoutMilliseconds) {
                evictedSequences.add(entry.value.sequence)
                iterator.remove()
            }
        }
        evictedSequences
    }

    companion object {
        const val DEFAULT_MAX_PARTIAL_FRAMES: Int = 64
    }
}

