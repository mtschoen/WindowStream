package com.mtschoen.windowstream.viewer.decoder

import android.media.MediaFormat
import android.os.Build

/**
 * MediaFormat.KEY_LOW_LATENCY was added in API 30 (Android 11), so referencing it once minSdk
 * drops below 30 for the portable flavor trips Android Lint's NewApi check. Skipping the call
 * below API 30 costs nothing in practice: the platform's MediaCodec simply ignores format keys
 * it does not recognize, so this key was already a no-op on pre-R decoders.
 */
internal fun applyLowLatencyKeyIfSupported(
    mediaFormat: MediaFormat,
    lowLatencyMode: Int,
    androidApiLevel: Int,
) {
    if (androidApiLevel < Build.VERSION_CODES.R) {
        return
    }

    mediaFormat.setInteger(MediaFormat.KEY_LOW_LATENCY, lowLatencyMode)
}
