package com.mtschoen.windowstream.viewer.control

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException

class TransportFailureReporterTest {

    private fun reporterWith(
        incoming: MutableSharedFlow<ControlMessage>,
        closeConnection: () -> Unit = {}
    ) = TransportFailureReporter(incoming = incoming, closeConnection = closeConnection)

    /** Replay lets the assertions read what was emitted without racing a live collector. */
    private fun replayingFlow() = MutableSharedFlow<ControlMessage>(replay = 8)

    @Test
    fun `first report emits TRANSPORT_FAILURE with the cause message and closes the connection`() =
        runBlocking {
            val incoming = replayingFlow()
            var closeCount = 0
            val reporter = reporterWith(incoming) { closeCount++ }

            assertTrue(reporter.report(IOException("Broken pipe")))

            val emitted = incoming.replayCache
            assertEquals(1, emitted.size)
            val error = emitted.single() as ControlMessage.ErrorMessage
            assertEquals("TRANSPORT_FAILURE", error.code)
            assertEquals("Broken pipe", error.message)
            assertEquals(1, closeCount)
        }

    @Test
    fun `later reports are ignored so a burst of failing writes reports once`() = runBlocking {
        val incoming = replayingFlow()
        var closeCount = 0
        val reporter = reporterWith(incoming) { closeCount++ }

        assertTrue(reporter.report(IOException("Broken pipe")))
        assertFalse(reporter.report(IOException("Broken pipe")))
        assertFalse(reporter.report(IOException("Connection reset")))

        assertEquals(1, incoming.replayCache.size)
        assertEquals(1, closeCount)
    }

    @Test
    fun `a cause with no message still produces a usable failure message`() = runBlocking {
        val incoming = replayingFlow()
        val reporter = reporterWith(incoming)

        reporter.report(IOException())

        val error = incoming.replayCache.single() as ControlMessage.ErrorMessage
        assertEquals("io error", error.message)
    }

    @Test
    fun `a close that itself fails does not mask the report`() = runBlocking {
        val incoming = replayingFlow()
        val reporter = reporterWith(incoming) { throw IOException("already closed") }

        assertTrue(reporter.report(IOException("Broken pipe")))

        val error = incoming.replayCache.single() as ControlMessage.ErrorMessage
        assertEquals("TRANSPORT_FAILURE", error.code)
    }

    @Test
    fun `the emitted message is visible to a live subscriber`() = runBlocking {
        val incoming = MutableSharedFlow<ControlMessage>(replay = 1)
        val reporter = reporterWith(incoming)

        reporter.report(IOException("Broken pipe"))

        val received: List<ControlMessage> = incoming.replayCache.toList()
        assertEquals(TransportFailureReporter.TRANSPORT_FAILURE_CODE, (received.single() as ControlMessage.ErrorMessage).code)
    }

    /**
     * The regression this exists for: `incoming` has replay = 0, so a report with no subscriber
     * yet is dropped and can never be observed again. A server that hangs up right after
     * SERVER_HELLO does exactly that, and the viewer was left Connected to a dead socket for the
     * rest of its life. The latched state has to survive for whoever subscribes next.
     */
    @Test
    fun `the failure is still observable by a subscriber that arrives afterwards`() = runBlocking {
        // replay = 0, exactly as the real connection is configured, and nobody is collecting.
        val incoming = MutableSharedFlow<ControlMessage>(replay = 0)
        val reporter = reporterWith(incoming)

        reporter.report(IOException("Broken pipe"))

        val latched: ControlMessage.ErrorMessage? = reporter.failure.value
        assertNotNull(latched, "the failure must outlive an emission nobody was listening for")
        assertEquals("TRANSPORT_FAILURE", latched?.code)
    }

    @Test
    fun `failure is null while the connection is healthy`() {
        assertNull(reporterWith(replayingFlow()).failure.value)
    }

    @Test
    fun `a heartbeat timeout latches under its own code`() = runBlocking {
        val incoming = replayingFlow()
        val reporter = reporterWith(incoming)

        reporter.report(TransportFailureReporter.HEARTBEAT_TIMEOUT_CODE, "server silent > 6s")

        assertEquals("HEARTBEAT_TIMEOUT", reporter.failure.value?.code)
        assertEquals("server silent > 6s", reporter.failure.value?.message)
    }

    @Test
    fun `the first failure wins and later ones do not overwrite it`() = runBlocking {
        val reporter = reporterWith(replayingFlow())

        reporter.report(IOException("Broken pipe"))
        reporter.report(TransportFailureReporter.HEARTBEAT_TIMEOUT_CODE, "server silent > 6s")

        assertEquals("TRANSPORT_FAILURE", reporter.failure.value?.code)
    }
}
