package com.mtschoen.windowstream.viewer.decoder

import android.media.MediaFormat
import android.os.Build
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test

class LowLatencyDecoderKeyTest {

    @Test
    fun `sets the low latency key on Android 11 and newer`() {
        val mediaFormat = mockk<MediaFormat>(relaxed = true)

        applyLowLatencyKeyIfSupported(mediaFormat, lowLatencyMode = 1, androidApiLevel = Build.VERSION_CODES.R)

        verify(exactly = 1) {
            mediaFormat.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
    }

    @Test
    fun `skips the unsupported low latency key below Android 11`() {
        val mediaFormat = mockk<MediaFormat>(relaxed = true)

        applyLowLatencyKeyIfSupported(mediaFormat, lowLatencyMode = 1, androidApiLevel = Build.VERSION_CODES.Q)

        verify(exactly = 0) {
            mediaFormat.setInteger(any(), any())
        }
    }
}
