package com.mtschoen.windowstream.viewer.demo

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.util.StateSet
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.mtschoen.windowstream.viewer.connection.ConnectionEndpoint
import com.mtschoen.windowstream.viewer.connection.ConnectionState
import com.mtschoen.windowstream.viewer.connection.ConnectionStatusText
import com.mtschoen.windowstream.viewer.connection.DiscoveredServer
import com.mtschoen.windowstream.viewer.connection.ManualEndpointParseResult
import com.mtschoen.windowstream.viewer.connection.ManualEndpointParser
import com.mtschoen.windowstream.viewer.control.ControlMessage
import com.mtschoen.windowstream.viewer.control.WindowDescriptor
import com.mtschoen.windowstream.viewer.observability.Diagnostics
import com.mtschoen.windowstream.viewer.observability.PipelineEvent
import com.mtschoen.windowstream.viewer.observability.StreamRowState
import com.mtschoen.windowstream.viewer.xr.HoverFocusAffordance

/**
 * Encapsulates the 2D View-based streaming presentation: tab bar, surface container,
 * drawer overlay, soft keyboard, and input dispatching.
 */
class TwoDimensionalStreamingShell(
    private val context: Context,
    private val drawerOverlay: WindowDrawerOverlay,
    private val observabilityOverlay: ObservabilityOverlay,
    private val onWindowToggled: (windowId: ULong, isCurrentlyOpen: Boolean) -> Unit,
    private val onWindowCloseRequested: (windowId: ULong) -> Unit,
    private val onPanelSelected: (windowId: ULong, streamId: Int) -> Unit,
    private val onToggleImmersiveRequested: () -> Unit,
    private val onSendKeyEvent: (ControlMessage.KeyEvent) -> Unit,
    private val onSendMouseEvent: (ControlMessage.MouseEvent) -> Unit,
    private val onSurfaceCreated: (windowId: ULong, surface: Surface) -> Unit,
    private val onSurfaceDestroyed: (windowId: ULong) -> Unit,
    private val isXrAvailable: Boolean = true,
) {
    private data class PanelState(
        val windowId: ULong,
        val streamId: Int,
        val surfaceView: SurfaceView,
        val tabView: LinearLayout,
        val tabButton: TextView,
    )

    private val panels: MutableList<PanelState> = mutableListOf()
    private var activeIndex: Int = -1

    private var windowCatalogue: Map<ULong, WindowDescriptor> = emptyMap()
    private var openWindowIds: Set<ULong> = emptySet()

    private val surfaceContainer: FrameLayout
    private val tabBar: LinearLayout
    private val statusLabel: TextView
    private val stallBanner: TextView
    private val connectionStatusChip: TextView
    private val inputProxyView: InputProxyView
    private val inputPreviewTextView: TextView

    val rootView: FrameLayout

    private var longPressDetected: Boolean = false
    private var touchDownTimestampMilliseconds: Long = 0

    init {
        tabBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.rgb(25, 25, 35))
            gravity = Gravity.CENTER_VERTICAL
        }

        val tabBarHeightPixels = dpToPx(HoverFocusAffordance.RECOMMENDED_TARGET_DP)

        connectionStatusChip = TextView(context).apply {
            text = "⬤ …"
            setTextColor(Color.rgb(180, 180, 190))
            textSize = 10f
            setPadding(dpToPx(6), 0, dpToPx(4), 0)
            gravity = Gravity.CENTER
            maxWidth = dpToPx(CONNECTION_CHIP_MAXIMUM_WIDTH_DP)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            applyTabTargetSize(this)
            layoutParams = createTabControlLayoutParams()
        }

        val drawerToggle = TextView(context).apply {
            text = "≡"
            setTextColor(Color.WHITE)
            textSize = 22f
            setPadding(dpToPx(10), 0, dpToPx(8), 0)
            gravity = Gravity.CENTER
            isClickable = true
            applyInteractiveTabControlAffordance(this)
            layoutParams = createTabControlLayoutParams()
            setOnClickListener { drawerOverlay.toggle() }
        }

        val addButton = TextView(context).apply {
            text = "+"
            setTextColor(Color.rgb(130, 180, 255))
            textSize = 22f
            setPadding(dpToPx(8), 0, dpToPx(6), 0)
            gravity = Gravity.CENTER
            isClickable = true
            applyInteractiveTabControlAffordance(this)
            layoutParams = createTabControlLayoutParams()
            setOnClickListener { drawerOverlay.show() }
        }

        val keyboardToggle = TextView(context).apply {
            text = "⌨"
            setTextColor(Color.rgb(200, 200, 220))
            textSize = 16f
            setPadding(dpToPx(4), 0, dpToPx(4), 0)
            gravity = Gravity.CENTER
            isClickable = true
            applyInteractiveTabControlAffordance(this)
            layoutParams = createTabControlLayoutParams()
            setOnClickListener { toggleSoftKeyboard() }
        }

        val observabilityToggle = TextView(context).apply {
            text = "ℹ"
            setTextColor(Color.rgb(130, 200, 130))
            textSize = 18f
            setPadding(dpToPx(4), 0, dpToPx(8), 0)
            gravity = Gravity.CENTER
            isClickable = true
            applyInteractiveTabControlAffordance(this)
            layoutParams = createTabControlLayoutParams()
            setOnClickListener { observabilityOverlay.toggle() }
        }

        val immersiveToggle = TextView(context).apply {
            text = "⛶"
            setTextColor(Color.rgb(130, 200, 255))
            textSize = 18f
            setPadding(dpToPx(4), 0, dpToPx(10), 0)
            gravity = Gravity.CENTER
            isClickable = true
            applyInteractiveTabControlAffordance(this)
            layoutParams = createTabControlLayoutParams()
            setOnClickListener { onToggleImmersiveRequested() }
        }

        val tabBarWithControls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.rgb(25, 25, 35))
            addView(connectionStatusChip)
            addView(drawerToggle)
            addView(HorizontalScrollView(context).apply {
                addView(tabBar)
                layoutParams = createTabControlLayoutParams(width = 0, weight = 1f)
            })
            addView(addButton)
            addView(keyboardToggle)
            addView(observabilityToggle)
            if (isXrAvailable) {
                addView(immersiveToggle)
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                tabBarHeightPixels,
                Gravity.TOP,
            )
        }

        surfaceContainer = FrameLayout(context)

        statusLabel = TextView(context).apply {
            setTextColor(Color.rgb(180, 180, 190))
            textSize = 16f
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        stallBanner = TextView(context).apply {
            setBackgroundColor(Color.argb(204, 34, 34, 34))
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(dpToPx(8), dpToPx(6), dpToPx(8), dpToPx(6))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            ).also { it.topMargin = tabBarHeightPixels }
        }

        inputProxyView = InputProxyView(context).apply {
            alpha = 0f
            layoutParams = FrameLayout.LayoutParams(1, 1, Gravity.START or Gravity.BOTTOM)
            onTextCommitted = { text ->
                val activeStreamId = panels.getOrNull(activeIndex)?.streamId
                if (activeStreamId != null) {
                    val translator = KeyEventTranslator(activeStreamId)
                    text.forEach { character ->
                        translator.unicodeKeyPair(character).forEach { onSendKeyEvent(it) }
                    }
                    appendPreview(text)
                }
            }
            onDeleteRequested = { beforeLength ->
                val activeStreamId = panels.getOrNull(activeIndex)?.streamId
                if (activeStreamId != null) {
                    val translator = KeyEventTranslator(activeStreamId)
                    repeat(beforeLength) {
                        translator.backspaceKeyPair().forEach { onSendKeyEvent(it) }
                    }
                    trimPreview(beforeLength)
                }
            }
        }

        inputPreviewTextView = TextView(context).apply {
            setBackgroundColor(Color.argb(200, 0, 0, 0))
            setTextColor(Color.WHITE)
            textSize = 22f
            setPadding(dpToPx(12), dpToPx(8), dpToPx(12), dpToPx(8))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            )
        }

        rootView = FrameLayout(context).apply {
            fitsSystemWindows = true
            setBackgroundColor(Color.BLACK)
            addView(surfaceContainer, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ))
            addView(statusLabel)
            addView(tabBarWithControls)
            addView(stallBanner)
            addView(inputProxyView)
            addView(inputPreviewTextView)
            addView(drawerOverlay.rootView)
            addView(observabilityOverlay.rootView)
        }
    }

    fun addPanel(windowId: ULong, streamId: Int, title: String) {
        if (panels.any { it.windowId == windowId }) return
        val index = panels.size
        val surfaceView = createPanelSurfaceView(windowId)
        val (tabView, tabButton) = createTabView(index, windowId, title)
        surfaceContainer.addView(surfaceView)
        tabBar.addView(tabView)

        panels.add(PanelState(
            windowId = windowId,
            streamId = streamId,
            surfaceView = surfaceView,
            tabView = tabView,
            tabButton = tabButton,
        ))

        if (panels.size == 1) {
            switchToPanel(0)
        } else {
            surfaceView.visibility = View.GONE
        }

        statusLabel.visibility = View.GONE
    }

    fun removePanelByWindowId(windowId: ULong) {
        val index = panels.indexOfFirst { it.windowId == windowId }
        if (index >= 0) removePanelAt(index)
    }

    fun removeAllPanels() {
        while (panels.isNotEmpty()) {
            removePanelAt(panels.size - 1)
        }
        statusLabel.visibility = View.VISIBLE
    }

    private fun removePanelAt(index: Int) {
        if (index < 0 || index >= panels.size) return
        val panel = panels[index]
        surfaceContainer.removeView(panel.surfaceView)
        tabBar.removeView(panel.tabView)
        panels.removeAt(index)

        if (panels.isEmpty()) {
            activeIndex = -1
        } else if (index <= activeIndex) {
            activeIndex = (activeIndex - 1).coerceAtLeast(0)
            switchToPanel(activeIndex)
        }
        updateTabHighlights()
    }

    fun switchToPanel(newIndex: Int) {
        if (newIndex < 0 || newIndex >= panels.size) return
        val previousIndex = activeIndex
        activeIndex = newIndex

        if (previousIndex in panels.indices) {
            panels[previousIndex].surfaceView.visibility = View.GONE
        }
        val currentPanel = panels[newIndex]
        currentPanel.surfaceView.visibility = View.VISIBLE
        updateTabHighlights()

        onPanelSelected(currentPanel.windowId, currentPanel.streamId)
    }

    fun getActiveStreamId(): Int? = panels.getOrNull(activeIndex)?.streamId

    fun getActiveSurface(): Surface? {
        val active = panels.getOrNull(activeIndex) ?: return null
        val holder = active.surfaceView.holder
        return if (holder.surface.isValid) holder.surface else null
    }

    fun updateCatalogue(catalogue: Map<ULong, WindowDescriptor>, openIds: Set<ULong>) {
        windowCatalogue = catalogue
        openWindowIds = openIds
        drawerOverlay.updateCatalogue(catalogue, openIds)
        panels.forEachIndexed { index, panel ->
            val title = catalogue[panel.windowId]?.let { descriptor ->
                val label = descriptor.title.ifBlank { descriptor.processName }
                if (label.length > MAX_TAB_LABEL_LENGTH) label.take(MAX_TAB_LABEL_LENGTH) + "…" else label
            } ?: "Window ${index + 1}"
            panel.tabButton.text = title
        }
    }

    fun updateServers(servers: List<DiscoveredServer>) {
        drawerOverlay.updateServers(servers)
    }

    fun updateConnectionState(connectionState: ConnectionState) {
        renderConnectionChip(connectionState)
        drawerOverlay.updateConnectionState(connectionState)
    }

    fun updateStallBanner(streamRowState: StreamRowState?) {
        if (streamRowState?.isStalled == true) {
            stallBanner.text = "Source not rendering" + stallCauseSuffix(streamRowState.stallCause)
            stallBanner.visibility = View.VISIBLE
        } else {
            stallBanner.visibility = View.GONE
        }
    }

    fun setStatusText(text: String, isVisible: Boolean) {
        statusLabel.text = text
        statusLabel.visibility = if (isVisible) View.VISIBLE else View.GONE
    }

    fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val isDown = when (event.action) {
            KeyEvent.ACTION_DOWN -> true
            KeyEvent.ACTION_UP -> false
            else -> return false
        }
        val activeStreamId = panels.getOrNull(activeIndex)?.streamId ?: return false
        val translator = KeyEventTranslator(activeStreamId)
        val controlMessage = translator.translate(
            androidKeyCode = event.keyCode,
            unicodeChar = event.unicodeChar,
            isDown = isDown,
        ) ?: return false
        onSendKeyEvent(controlMessage)
        return true
    }

    private fun renderConnectionChip(connectionState: ConnectionState) {
        connectionStatusChip.text = "⬤ " + ConnectionStatusText.describe(connectionState)
        connectionStatusChip.setTextColor(
            when (connectionState) {
                is ConnectionState.Connected -> Color.rgb(80, 200, 80)
                is ConnectionState.Connecting, is ConnectionState.Discovering ->
                    Color.rgb(200, 200, 120)
                is ConnectionState.Reconnecting, is ConnectionState.Failed ->
                    Color.rgb(200, 120, 120)
            }
        )
    }

    private fun createPanelSurfaceView(windowId: ULong): SurfaceView =
        SurfaceView(context).apply {
            // The literal SDK_INT check (rather than relying solely on retainPanelSurfaceWhileAttached's
            // internal androidApiLevel guard) is what satisfies retainPanelSurfaceWhileAttached's
            // @RequiresApi(34) contract - see that function's doc comment for why.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                retainPanelSurfaceWhileAttached(this, Build.VERSION.SDK_INT)
            }
            val tabBarHeightPixels = dpToPx(HoverFocusAffordance.RECOMMENDED_TARGET_DP)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ).also { it.topMargin = tabBarHeightPixels }
            visibility = View.VISIBLE
            holder.addCallback(createSurfaceCallback(windowId))
            setOnTouchListener { view, event ->
                handlePanelTouch(windowId, view, event)
            }
        }

    private fun createSurfaceCallback(windowId: ULong): SurfaceHolder.Callback =
        object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                val panelIndex = panels.indexOfFirst { it.windowId == windowId }
                Diagnostics.report(PipelineEvent.SurfaceCreated(panelIndex))
                if (holder.surface.isValid) {
                    onSurfaceCreated(windowId, holder.surface)
                }
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                Diagnostics.report(
                    PipelineEvent.SurfaceDestroyed(
                        panels.indexOfFirst { it.windowId == windowId },
                        reasonHint = "lifecycle",
                    )
                )
                onSurfaceDestroyed(windowId)
            }
        }

    private fun createTabView(
        index: Int,
        windowId: ULong,
        initialTitle: String,
    ): Pair<LinearLayout, TextView> {
        val tabButton = TextView(context).apply {
            text = if (initialTitle.length > MAX_TAB_LABEL_LENGTH) initialTitle.take(MAX_TAB_LABEL_LENGTH) + "…" else initialTitle
            setTextColor(Color.WHITE)
            textSize = 13f
            maxLines = 1
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpToPx(12), 0, dpToPx(12), 0)
            isClickable = true
            applyInteractiveTabControlAffordance(this)
            layoutParams = createTabControlLayoutParams()
            setOnClickListener {
                val panelIndex = panels.indexOfFirst { it.windowId == windowId }
                if (panelIndex >= 0) switchToPanel(panelIndex)
            }
        }

        val closeButton = TextView(context).apply {
            text = "×"
            setTextColor(Color.rgb(200, 100, 100))
            textSize = 18f
            gravity = Gravity.CENTER
            isClickable = true
            applyInteractiveTabControlAffordance(this)
            layoutParams = createTabControlLayoutParams(
                width = dpToPx(HoverFocusAffordance.RECOMMENDED_TARGET_DP),
            )
            setOnClickListener { onWindowCloseRequested(windowId) }
        }

        val tabContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT,
            )
            addView(tabButton)
            addView(closeButton)
        }

        return Pair(tabContainer, tabButton)
    }

    private fun updateTabHighlights() {
        panels.forEachIndexed { index, panel ->
            val targetColor = if (index == activeIndex) TAB_ACTIVE_COLOR else TAB_INACTIVE_COLOR
            val currentColor = panel.tabButton.tag as? Int ?: TAB_INACTIVE_COLOR
            if (currentColor != targetColor) {
                ValueAnimator.ofObject(ArgbEvaluator(), currentColor, targetColor).apply {
                    duration = TAB_ANIMATION_DURATION_MILLISECONDS
                    addUpdateListener { animator ->
                        val color = animator.animatedValue as Int
                        panel.tabButton.setBackgroundColor(color)
                    }
                    start()
                }
                panel.tabButton.tag = targetColor
            }
        }
    }

    @Suppress("ClickableViewAccessibility")
    private fun handlePanelTouch(windowId: ULong, view: View, event: MotionEvent): Boolean {
        val panel = panels.firstOrNull { it.windowId == windowId } ?: return false
        val normalizedX: Float = (event.x / view.width.toFloat()).coerceIn(0f, 1f)
        val normalizedY: Float = (event.y / view.height.toFloat()).coerceIn(0f, 1f)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                longPressDetected = false
                touchDownTimestampMilliseconds = System.currentTimeMillis()
                sendMouseEvent(panel.streamId, normalizedX, normalizedY, MOUSE_EVENT_MOVE, 0, 0)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!longPressDetected) {
                    val elapsed = System.currentTimeMillis() - touchDownTimestampMilliseconds
                    if (elapsed > LONG_PRESS_THRESHOLD_MILLISECONDS) {
                        longPressDetected = true
                        toggleSoftKeyboard()
                        return true
                    }
                }
                sendMouseEvent(panel.streamId, normalizedX, normalizedY, MOUSE_EVENT_MOVE, 0, 0)
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (longPressDetected) return true
                val elapsed = System.currentTimeMillis() - touchDownTimestampMilliseconds
                if (elapsed < TAP_THRESHOLD_MILLISECONDS) {
                    sendMouseEvent(panel.streamId, normalizedX, normalizedY, MOUSE_EVENT_BUTTON_DOWN, MOUSE_BUTTON_LEFT, 0)
                    sendMouseEvent(panel.streamId, normalizedX, normalizedY, MOUSE_EVENT_BUTTON_UP, MOUSE_BUTTON_LEFT, 0)
                } else {
                    sendMouseEvent(panel.streamId, normalizedX, normalizedY, MOUSE_EVENT_BUTTON_UP, MOUSE_BUTTON_LEFT, 0)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> return true
        }
        return false
    }

    private fun sendMouseEvent(
        streamId: Int,
        normalizedX: Float,
        normalizedY: Float,
        eventType: Int,
        buttonFlags: Int,
        scrollDelta: Int,
    ) {
        val message = ControlMessage.MouseEvent(
            streamId = streamId,
            normalizedX = normalizedX,
            normalizedY = normalizedY,
            eventType = eventType,
            buttonFlags = buttonFlags,
            scrollDelta = scrollDelta,
        )
        onSendMouseEvent(message)
    }

    private fun toggleSoftKeyboard() {
        val inputMethodManager = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        if (inputProxyView.hasFocus()) {
            inputMethodManager.hideSoftInputFromWindow(inputProxyView.windowToken, 0)
            inputProxyView.clearFocus()
            inputPreviewTextView.visibility = View.GONE
            inputPreviewTextView.text = ""
        } else {
            inputProxyView.requestFocus()
            inputMethodManager.showSoftInput(inputProxyView, InputMethodManager.SHOW_IMPLICIT)
            inputPreviewTextView.visibility = View.VISIBLE
        }
    }

    private fun appendPreview(text: String) {
        val combined = inputPreviewTextView.text.toString() + text
        inputPreviewTextView.text = if (combined.length > PREVIEW_MAX_CHARS) combined.takeLast(PREVIEW_MAX_CHARS) else combined
    }

    private fun trimPreview(count: Int) {
        val current = inputPreviewTextView.text.toString()
        inputPreviewTextView.text = current.substring(0, (current.length - count).coerceAtLeast(0))
    }

    private fun createTabControlLayoutParams(
        width: Int = LinearLayout.LayoutParams.WRAP_CONTENT,
        weight: Float = 0f,
    ): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            width,
            LinearLayout.LayoutParams.MATCH_PARENT,
            weight,
        ).also { layoutParameters ->
            layoutParameters.marginEnd = dpToPx(HoverFocusAffordance.RECOMMENDED_SPACING_DP)
        }

    private fun applyTabTargetSize(view: View) {
        val targetPixels = dpToPx(HoverFocusAffordance.RECOMMENDED_TARGET_DP)
        view.minimumWidth = targetPixels
        view.minimumHeight = targetPixels
    }

    private fun applyInteractiveTabControlAffordance(view: View) {
        applyTabTargetSize(view)
        view.isFocusable = true
        view.foreground = createHoverFocusRippleDrawable()
    }

    private fun createHoverFocusRippleDrawable(): StateListDrawable =
        StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_hovered),
                createOutlinedRippleDrawable(),
            )
            addState(
                intArrayOf(android.R.attr.state_focused),
                createOutlinedRippleDrawable(),
            )
            addState(StateSet.WILD_CARD, createRippleDrawable())
        }

    private fun createOutlinedRippleDrawable(): LayerDrawable =
        LayerDrawable(
            arrayOf(
                createRippleDrawable(),
                GradientDrawable().apply {
                    setColor(Color.TRANSPARENT)
                    setStroke(
                        dpToPx(HoverFocusAffordance.BORDER_WIDTH_DP),
                        HoverFocusAffordance.OUTLINE_COLOR_ARGB.toInt(),
                    )
                },
            ),
        )

    private fun dpToPx(dp: Int): Int = dpToPx(dp.toFloat())

    private fun dpToPx(dp: Float): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp,
            context.resources.displayMetrics,
        ).toInt()

    private fun createRippleDrawable(): RippleDrawable =
        RippleDrawable(
            ColorStateList.valueOf(Color.argb(40, 255, 255, 255)),
            null,
            GradientDrawable().apply { setColor(Color.WHITE) },
        )

    companion object {
        private const val MAX_TAB_LABEL_LENGTH = 25
        private const val PREVIEW_MAX_CHARS = 80
        private const val CONNECTION_CHIP_MAXIMUM_WIDTH_DP = 150

        private val TAB_ACTIVE_COLOR: Int = Color.rgb(50, 70, 120)
        private val TAB_INACTIVE_COLOR: Int = Color.TRANSPARENT
        private const val TAB_ANIMATION_DURATION_MILLISECONDS: Long = 200

        private const val MOUSE_EVENT_MOVE = 0
        private const val MOUSE_EVENT_BUTTON_DOWN = 1
        private const val MOUSE_EVENT_BUTTON_UP = 2
        private const val MOUSE_EVENT_SCROLL = 3
        private const val MOUSE_BUTTON_LEFT = 1

        private const val TAP_THRESHOLD_MILLISECONDS = 250L
        private const val LONG_PRESS_THRESHOLD_MILLISECONDS = 500L
    }
}
