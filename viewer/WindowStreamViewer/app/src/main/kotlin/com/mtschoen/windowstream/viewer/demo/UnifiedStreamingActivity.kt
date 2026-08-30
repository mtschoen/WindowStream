package com.mtschoen.windowstream.viewer.demo

import com.mtschoen.windowstream.viewer.app.MainActivity

/**
 * Backward-compatible entry point that subclasses [MainActivity].
 *
 * All streaming features (2D shell, spatial window manager, connection supervisor,
 * and dynamic surface swapping) are unified in [MainActivity].
 */
open class UnifiedStreamingActivity : MainActivity()
