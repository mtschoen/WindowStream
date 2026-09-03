package com.mtschoen.windowstream.viewer.decoder

import com.mtschoen.windowstream.viewer.observability.PipelineEvent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow

class DecoderStartAttemptTest {
    @Test
    fun `throwing decoder start is reported and does not escape`() {
        val events = mutableListOf<PipelineEvent>()
        val cause = IllegalArgumentException("BAD_VALUE")

        val result = assertDoesNotThrow<DecoderStartResult> {
            DecoderStartAttempt.run(
                streamId = 5,
                width = 58,
                height = 40,
                reportEvent = events::add,
                startDecoder = { throw cause },
            )
        }

        assertEquals(DecoderStartResult.Failed(cause), result)
        assertEquals(PipelineEvent.DecoderStarting(5, 58, 40), events[0])
        assertEquals(PipelineEvent.DecoderStartFailed(5, 58, 40, cause), events[1])
        assertEquals(2, events.size)
    }

    @Test
    fun `successful decoder start reports started`() {
        val events = mutableListOf<PipelineEvent>()

        val result = DecoderStartAttempt.run(6, 1920, 1080, events::add) { }

        assertEquals(DecoderStartResult.Started, result)
        assertEquals(
            listOf(PipelineEvent.DecoderStarting(6, 1920, 1080), PipelineEvent.DecoderStarted(6)),
            events,
        )
    }
}
