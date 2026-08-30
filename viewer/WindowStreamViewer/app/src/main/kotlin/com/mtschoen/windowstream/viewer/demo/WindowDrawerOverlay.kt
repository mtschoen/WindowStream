package com.mtschoen.windowstream.viewer.demo

import android.animation.ObjectAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.mtschoen.windowstream.viewer.connection.ConnectionEndpoint
import com.mtschoen.windowstream.viewer.connection.ConnectionState
import com.mtschoen.windowstream.viewer.connection.ConnectionStatusText
import com.mtschoen.windowstream.viewer.connection.DiscoveredServer
import com.mtschoen.windowstream.viewer.control.WindowDescriptor

/**
 * Sliding drawer overlay with two sections.
 *
 * The Servers section lists every server mDNS currently sees, plus a manual `host:port` field
 * and a retry control. Tapping a server connects to it, or switches to it from another server.
 * The Windows section shows the live window catalogue from the connected server; tapping a
 * window toggles its stream open or closed.
 *
 * Controls never appear or disappear on transient state: the retry button and the manual entry
 * field are always laid out, and are ghosted when they do not apply.
 *
 * All mutations ([updateCatalogue], [updateServers], [updateConnectionState]) must be called
 * from the main thread.
 */
class WindowDrawerOverlay(
    context: Context,
    initialManualEndpointText: String,
    private val onWindowToggled: (windowId: ULong, isCurrentlyOpen: Boolean) -> Unit,
    private val onServerSelected: (serviceName: String) -> Unit,
    private val onManualEndpointSubmitted: (rawText: String) -> Unit,
    private val onRetryRequested: () -> Unit
) {

    /** The root view to add to the activity's layout. */
    val rootView: FrameLayout

    private val drawerPanel: LinearLayout
    private val serverListContainer: LinearLayout
    private val windowListContainer: LinearLayout
    private val connectionStatusLabel: TextView
    private val manualEndpointField: EditText
    private val retryButton: TextView
    private val scrim: View
    private var isVisible: Boolean = false

    // Snapshot of current catalogue and open-stream state.
    private var catalogue: Map<ULong, WindowDescriptor> = emptyMap()
    private var openWindowIds: Set<ULong> = emptySet()
    private var discoveredServers: List<DiscoveredServer> = emptyList()
    private var connectionState: ConnectionState = ConnectionState.Discovering

    init {
        val displayMetrics = context.resources.displayMetrics
        fun dpToPx(dp: Int): Int =
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp.toFloat(), displayMetrics).toInt()

        val drawerWidthPx = dpToPx(DRAWER_WIDTH_DP)

        // Semi-transparent scrim behind the drawer.
        scrim = View(context).apply {
            setBackgroundColor(Color.argb(120, 0, 0, 0))
            visibility = View.GONE
            isClickable = true
            setOnClickListener { hide() }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        serverListContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        connectionStatusLabel = TextView(context).apply {
            setTextColor(Color.rgb(160, 160, 170))
            textSize = 12f
            setPadding(dpToPx(12), dpToPx(2), dpToPx(12), dpToPx(6))
        }

        manualEndpointField = EditText(context).apply {
            setText(initialManualEndpointText)
            hint = "host:port"
            setHintTextColor(Color.rgb(110, 110, 120))
            setTextColor(Color.WHITE)
            textSize = 14f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            setBackgroundColor(Color.rgb(40, 40, 52))
            setPadding(dpToPx(8), dpToPx(6), dpToPx(8), dpToPx(6))
        }

        val connectButton = createDrawerButton(context, "Connect", ::dpToPx) {
            onManualEndpointSubmitted(manualEndpointField.text.toString())
        }

        retryButton = createDrawerButton(context, "Retry", ::dpToPx) { onRetryRequested() }

        val manualEntryRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpToPx(12), dpToPx(4), dpToPx(12), dpToPx(4))
            addView(manualEndpointField, LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ))
            addView(connectButton)
            addView(retryButton)
        }

        windowListContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dpToPx(6), 0, dpToPx(6))
        }

        val drawerContent = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(createSectionHeader(context, "Servers", ::dpToPx))
            addView(serverListContainer, matchWidthWrapHeight())
            addView(connectionStatusLabel, matchWidthWrapHeight())
            addView(manualEntryRow, matchWidthWrapHeight())
            addView(createSectionHeader(context, "Windows", ::dpToPx))
            addView(windowListContainer, matchWidthWrapHeight())
        }

        val scrollView = ScrollView(context).apply {
            addView(drawerContent, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }

        drawerPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(25, 25, 35))
            addView(scrollView, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0, 1f
            ))
            layoutParams = FrameLayout.LayoutParams(
                drawerWidthPx,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.START
            )
            translationX = -drawerWidthPx.toFloat()
            elevation = 8f
        }

        rootView = FrameLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(scrim)
            addView(drawerPanel)
        }

        rebuildServerList()
        renderConnectionState()
        rebuildWindowList()
    }

    fun show() {
        if (isVisible) return
        isVisible = true
        scrim.visibility = View.VISIBLE
        val drawerWidthPx = drawerPanel.layoutParams.width
        ObjectAnimator.ofFloat(drawerPanel, "translationX", -drawerWidthPx.toFloat(), 0f)
            .apply { duration = ANIMATION_DURATION_MILLISECONDS; start() }
    }

    fun hide() {
        if (!isVisible) return
        isVisible = false
        val drawerWidthPx = drawerPanel.layoutParams.width
        ObjectAnimator.ofFloat(drawerPanel, "translationX", 0f, -drawerWidthPx.toFloat())
            .apply {
                duration = ANIMATION_DURATION_MILLISECONDS
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        scrim.visibility = View.GONE
                    }
                })
                start()
            }
    }

    fun toggle() {
        if (isVisible) hide() else show()
    }

    /**
     * Replaces the displayed window catalogue and marks [openIds] as currently streaming.
     * Call this from the main thread.
     */
    fun updateCatalogue(windows: Map<ULong, WindowDescriptor>, openIds: Set<ULong>) {
        catalogue = windows
        openWindowIds = openIds
        rebuildWindowList()
    }

    /** Updates only the set of open window IDs without changing the catalogue. */
    fun updateOpenWindows(openIds: Set<ULong>) {
        openWindowIds = openIds
        rebuildWindowList()
    }

    /** Replaces the list of servers mDNS currently sees. */
    fun updateServers(servers: List<DiscoveredServer>) {
        discoveredServers = servers
        rebuildServerList()
    }

    /** Updates the status line, the retry control, and which server row reads as connected. */
    fun updateConnectionState(state: ConnectionState) {
        connectionState = state
        renderConnectionState()
        rebuildServerList()
    }

    /** The text currently in the manual entry field. */
    fun manualEndpointText(): String = manualEndpointField.text.toString()

    private fun renderConnectionState() {
        connectionStatusLabel.text = ConnectionStatusText.describe(connectionState)
        val retryApplies: Boolean = ConnectionStatusText.isRetryable(connectionState)
        retryButton.isEnabled = retryApplies
        retryButton.alpha = if (retryApplies) 1f else GHOSTED_ALPHA
    }

    /** The hostname of the server currently connected to, or null when not connected. */
    private fun connectedHostname(): String? {
        val state = connectionState
        if (state !is ConnectionState.Connected) return null
        val endpoint = state.endpoint
        if (endpoint !is ConnectionEndpoint.Discovered) return null
        return endpoint.hostname
    }

    private fun rebuildServerList() {
        val context = serverListContainer.context
        serverListContainer.removeAllViews()
        if (discoveredServers.isEmpty()) {
            serverListContainer.addView(TextView(context).apply {
                text = "No servers found yet. Enter an address below to connect directly."
                setTextColor(Color.GRAY)
                textSize = 13f
                setPadding(32, 16, 32, 16)
            })
            return
        }
        val connectedHostname: String? = connectedHostname()
        for (server in discoveredServers) {
            serverListContainer.addView(
                createServerRow(context, server, server.hostname == connectedHostname)
            )
        }
    }

    private fun createServerRow(
        context: Context,
        server: DiscoveredServer,
        isConnected: Boolean
    ): View {
        val hostnameLabel = TextView(context).apply {
            text = server.hostname
            setTextColor(Color.WHITE)
            textSize = 16f
            maxLines = 1
        }

        val addressLabel = TextView(context).apply {
            text = "${server.address}:${server.controlPort}"
            setTextColor(Color.rgb(160, 160, 170))
            textSize = 12f
            maxLines = 1
        }

        val statusIndicator = View(context).apply {
            setBackgroundColor(if (isConnected) Color.rgb(80, 200, 80) else Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(6, LinearLayout.LayoutParams.MATCH_PARENT).apply {
                setMargins(0, 4, 16, 4)
            }
        }

        val textColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(hostnameLabel, matchWidthWrapHeight())
            addView(addressLabel, matchWidthWrapHeight())
        }

        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(20, 16, 32, 16)
            setBackgroundColor(if (isConnected) Color.rgb(35, 45, 55) else Color.TRANSPARENT)
            isClickable = true
            isFocusable = true
            foreground = createRippleDrawable()
            addView(statusIndicator)
            addView(textColumn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            setOnClickListener {
                Log.i(TAG, "server tapped: serviceName=${server.serviceName} isConnected=$isConnected")
                onServerSelected(server.serviceName)
            }
        }
    }

    private fun rebuildWindowList() {
        windowListContainer.removeAllViews()
        val sortedWindows = catalogue.values
            .sortedWith(compareBy({ it.processName }, { it.title }))

        if (sortedWindows.isEmpty()) {
            val emptyLabel = TextView(windowListContainer.context).apply {
                text = "No windows available"
                setTextColor(Color.GRAY)
                textSize = 15f
                setPadding(32, 24, 32, 24)
            }
            windowListContainer.addView(emptyLabel)
            return
        }

        for (window in sortedWindows) {
            val isOpen = window.windowId in openWindowIds
            val row = createWindowRow(windowListContainer.context, window, isOpen)
            windowListContainer.addView(row)
        }
    }

    private fun createWindowRow(context: Context, window: WindowDescriptor, isOpen: Boolean): View {
        val titleLabel = TextView(context).apply {
            text = window.title.ifBlank { "(untitled)" }
            setTextColor(Color.WHITE)
            textSize = 16f
            maxLines = 1
        }

        val detailLabel = TextView(context).apply {
            text = "${window.processName}  ${window.physicalWidth}×${window.physicalHeight}"
            setTextColor(Color.rgb(160, 160, 170))
            textSize = 12f
            maxLines = 1
        }

        val statusIndicator = View(context).apply {
            setBackgroundColor(if (isOpen) Color.rgb(80, 200, 80) else Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(6, LinearLayout.LayoutParams.MATCH_PARENT).apply {
                setMargins(0, 4, 16, 4)
            }
        }

        val textColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleLabel, matchWidthWrapHeight())
            addView(detailLabel, matchWidthWrapHeight())
        }

        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(20, 16, 32, 16)
            setBackgroundColor(if (isOpen) Color.rgb(35, 45, 55) else Color.TRANSPARENT)
            isClickable = true
            isFocusable = true
            foreground = createRippleDrawable()
            addView(statusIndicator)
            addView(textColumn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            setOnClickListener {
                Log.i(TAG, "window tapped: windowId=${window.windowId} title=${window.title} isCurrentlyOpen=$isOpen")
                onWindowToggled(window.windowId, isOpen)
            }
        }
    }

    private fun createSectionHeader(
        context: Context,
        label: String,
        dpToPx: (Int) -> Int
    ): TextView = TextView(context).apply {
        text = label
        setTextColor(Color.WHITE)
        textSize = 18f
        setPadding(dpToPx(12), dpToPx(10), dpToPx(12), dpToPx(6))
    }

    private fun createDrawerButton(
        context: Context,
        label: String,
        dpToPx: (Int) -> Int,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        text = label
        setTextColor(Color.rgb(130, 180, 255))
        textSize = 14f
        gravity = Gravity.CENTER
        setPadding(dpToPx(10), dpToPx(6), dpToPx(10), dpToPx(6))
        isClickable = true
        isFocusable = true
        foreground = createRippleDrawable()
        setOnClickListener { onClick() }
    }

    private fun createRippleDrawable(): RippleDrawable = RippleDrawable(
        ColorStateList.valueOf(Color.argb(40, 255, 255, 255)),
        null,
        GradientDrawable().apply { setColor(Color.WHITE) }
    )

    private fun matchWidthWrapHeight(): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    )

    private companion object {
        const val TAG = "WindowDrawer"
        const val DRAWER_WIDTH_DP = 300
        const val ANIMATION_DURATION_MILLISECONDS: Long = 250
        const val GHOSTED_ALPHA = 0.4f
    }
}
