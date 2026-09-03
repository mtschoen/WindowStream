package com.mtschoen.windowstream.viewer.decoder

sealed class DecoderStartResult {
    data object Started : DecoderStartResult()
    data class Failed(val cause: Throwable) : DecoderStartResult()
}
