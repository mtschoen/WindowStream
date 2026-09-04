package com.mtschoen.windowstream.viewer.demo

import android.os.Build
import android.view.SurfaceView
import androidx.annotation.RequiresApi

/**
 * Uses attachment lifecycle on Android 14+, leaving older platform defaults unchanged.
 *
 * Callers must gate the call itself behind a literal `Build.VERSION.SDK_INT` check (see
 * [TwoDimensionalStreamingShell]'s call site): Android Lint's NewApi analysis cannot trace an
 * injected [androidApiLevel] parameter back to `Build.VERSION.SDK_INT`, so without
 * [RequiresApi] here plus a literal check at the call site it flags
 * [SurfaceView.setSurfaceLifecycle] (added in API 34) once the portable flavor's minSdk drops
 * below that. [androidApiLevel] stays a parameter (rather than reading `Build.VERSION.SDK_INT`
 * directly) purely so this decision is unit-testable on the JVM.
 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
internal fun retainPanelSurfaceWhileAttached(
    surfaceView: SurfaceView,
    androidApiLevel: Int,
) {
    if (androidApiLevel < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        return
    }

    surfaceView.setSurfaceLifecycle(SurfaceView.SURFACE_LIFECYCLE_FOLLOWS_ATTACHMENT)
}
