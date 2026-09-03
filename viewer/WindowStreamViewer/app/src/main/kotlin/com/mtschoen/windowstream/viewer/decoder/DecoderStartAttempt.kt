package com.mtschoen.windowstream.viewer.decoder

import com.mtschoen.windowstream.viewer.observability.PipelineEvent

object DecoderStartAttempt {
    fun run(
        streamId: Int,
        width: Int,
        height: Int,
        reportEvent: (PipelineEvent) -> Unit,
        startDecoder: () -> Unit,
    ): DecoderStartResult {
        reportEvent(PipelineEvent.DecoderStarting(streamId, width, height))
        return try {
            startDecoder()
            reportEvent(PipelineEvent.DecoderStarted(streamId))
            DecoderStartResult.Started
        } catch (throwable: Throwable) {
            reportEvent(PipelineEvent.DecoderStartFailed(streamId, width, height, throwable))
            DecoderStartResult.Failed(throwable)
        }
    }
}
