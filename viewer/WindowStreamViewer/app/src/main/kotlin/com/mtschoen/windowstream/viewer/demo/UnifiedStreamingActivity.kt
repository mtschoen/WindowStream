package com.mtschoen.windowstream.viewer.demo

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.mtschoen.windowstream.viewer.connection.ConnectionDirective
import com.mtschoen.windowstream.viewer.connection.ConnectionEndpoint
import com.mtschoen.windowstream.viewer.connection.ConnectionEvent
import com.mtschoen.windowstream.viewer.connection.ConnectionState
import com.mtschoen.windowstream.viewer.connection.ConnectionStatusText
import com.mtschoen.windowstream.viewer.connection.ConnectionSupervisor
import com.mtschoen.windowstream.viewer.connection.DiscoveredServer
import com.mtschoen.windowstream.viewer.connection.ManualEndpointParseResult
import com.mtschoen.windowstream.viewer.connection.ManualEndpointParser
import com.mtschoen.windowstream.viewer.connection.WindowReopenPlan
import com.mtschoen.windowstream.viewer.connection.WindowReopenPlanner
import com.mtschoen.windowstream.viewer.control.ControlMessage
import com.mtschoen.windowstream.viewer.control.DisplayCapabilities
import com.mtschoen.windowstream.viewer.control.MultiStreamControlClient
import com.mtschoen.windowstream.viewer.control.MultiStreamControlConnection
import com.mtschoen.windowstream.viewer.control.StreamLifecycleEvent
import com.mtschoen.windowstream.viewer.control.WindowDescriptor
import com.mtschoen.windowstream.viewer.observability.StreamRowState
import com.mtschoen.windowstream.viewer.decoder.MediaCodecDecoder
import com.mtschoen.windowstream.viewer.discovery.NetworkServiceDiscoveryClient
import com.mtschoen.windowstream.viewer.discovery.ServerInformation
import com.mtschoen.windowstream.viewer.observability.Diagnostics
import com.mtschoen.windowstream.viewer.observability.PipelineEvent
import com.mtschoen.windowstream.viewer.transport.EncodedFrame
import com.mtschoen.windowstream.viewer.transport.UdpTransportReceiver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.InetAddress
import kotlin.coroutines.cancellation.CancellationException

/**
 * Unified streaming activity that combines server discovery, window browsing,
 * and multi-panel streaming into a single activity.
 *
 * Features:
 * - Discovers servers via mDNS for the whole session, auto-connecting to the first one found
 * - Persistent sliding window drawer ([WindowDrawerOverlay]) for browsing and
 *   opening/closing windows, picking a server, or typing an address directly
 * - Tab bar for switching between open streams with close (×) buttons
 * - One [MultiStreamControlConnection] per server session, replaced on reconnect
 *
 * Connection policy lives in [ConnectionSupervisor], which is pure Kotlin and unit-tested.
 * This activity is the wiring: it runs the [ConnectionDirective]s the supervisor returns
 * (open a socket, wait out a backoff delay, tear a session down) and feeds the results back
 * as [ConnectionEvent]s. Nothing here decides when or where to reconnect.
 *
 * Intent extras (all optional — defaults to auto-discovery):
 * - `streamHost: String` + `streamPort: Int` - connect directly to that address; it is treated
 *   as a manually entered endpoint, so it is retried verbatim rather than via rediscovery
 * - `selectedWindowIds: LongArray` - auto-open these windows after the first connect
 *
 * This file is over the project's soft 500-line guideline because it is a single Android
 * lifecycle host: layout construction, surface/decoder lifecycle, and input routing all have to
 * live with the Activity instance. The testable logic has been pulled out instead, into
 * `connection/`, [PanelSurfaceLifecycle], [KeyEventTranslator], and [StallBannerHelper].
 */
class UnifiedStreamingActivity : Activity() {

    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val surfaceLock = Mutex()

    private val connectionSupervisor = ConnectionSupervisor(
        currentTimeMilliseconds = { System.currentTimeMillis() }
    )

    // These are written from the UI thread and from several IO coroutines (discovery, the connect
    // attempt, the session's own collectors), so every one of them is @Volatile: without it a
    // writer's update can sit in a core-local cache and a reader can act on a stale connection or
    // a scope that has already been cancelled.

    /** Scope for everything tied to ONE server session; cancelled when that session ends. */
    @Volatile
    private var sessionScope: CoroutineScope? = null
    @Volatile
    private var retryJob: Job? = null
    private val serverRemovalJobs: MutableMap<String, Job> = mutableMapOf()
    @Volatile
    private var discoveryClient: NetworkServiceDiscoveryClient? = null
    @Volatile
    private var discoveryJob: Job? = null
    @Volatile
    private var hasCompletedInitialConnect: Boolean = false

    /**
     * The id of the connect attempt most recently issued via [ConnectionDirective.Connect].
     * A connect coroutine compares its own attempt id against this before acting on its result:
     * a mismatch means a newer attempt has already superseded it, so its outcome must never
     * control [connection] or [sessionScope] - otherwise a slow, stale attempt finishing after a
     * faster newer one could silently swap out the live session for a dead socket.
     */
    @Volatile
    private var latestConnectAttemptId: Long = 0

    /**
     * Native handles of the windows that were open when the last session ended, used to reopen
     * them once a server comes back. Handles rather than window ids, because a restarted
     * coordinator assigns fresh ids.
     */
    @Volatile
    private var previousWindowHandles: List<Long> = emptyList()

    /**
     * The server [previousWindowHandles] were captured against. A reopen plan built from those
     * handles is only safe to replay if the server being reconnected to is this same one: window
     * handles are meaningless off the server that issued them. See
     * [ConnectionEndpoint.representSameServer].
     */
    @Volatile
    private var previousSessionEndpoint: ConnectionEndpoint? = null

    /** The endpoint of the session currently live, used to fill in [previousSessionEndpoint]. */
    @Volatile
    private var activeSessionEndpoint: ConnectionEndpoint? = null

    private data class PanelState(
        val windowId: ULong,
        val streamId: Int,
        val surfaceView: SurfaceView,
        val tabView: LinearLayout,
        val decoder: MediaCodecDecoder? = null,
        val pipelineScope: CoroutineScope? = null
    )

    @Volatile
    private var connection: MultiStreamControlConnection? = null
    private val panels: MutableList<PanelState> = mutableListOf()
    private var activeIndex: Int = -1
    private var lowLatencyWifiLock: WifiManager.WifiLock? = null

    // Live window catalogue from the server.
    private val windowCatalogue = MutableStateFlow<Map<ULong, WindowDescriptor>>(emptyMap())
    private val openWindowIds = MutableStateFlow<Set<ULong>>(emptySet())

    private lateinit var surfaceContainer: FrameLayout
    private lateinit var tabBar: LinearLayout
    private lateinit var statusLabel: TextView
    private lateinit var stallBanner: TextView
    private lateinit var drawerOverlay: WindowDrawerOverlay
    private lateinit var observabilityOverlay: ObservabilityOverlay
    private lateinit var inputProxyView: InputProxyView
    private lateinit var inputPreviewTextView: TextView
    private lateinit var connectionStatusChip: TextView

    private val preferences: SharedPreferences by lazy {
        getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildLayout()
        acquireWifiLock()

        val app = applicationContext as com.mtschoen.windowstream.viewer.app.WindowStreamViewerApplication
        val reducer = com.mtschoen.windowstream.viewer.observability.ViewerStateReducer()
        activityScope.launch {
            app.inAppBufferTree.events.collect { event ->
                event.pipelineEvent?.let { reducer.apply(it) }
                val currentState = reducer.state
                runOnUiThread {
                    observabilityOverlay.appendEvent(event)
                    observabilityOverlay.renderState(currentState)
                    val activeStreamId = panels.getOrNull(activeIndex)?.streamId
                    val activeStreamRow: StreamRowState? = activeStreamId?.let { currentState.streams[it] }
                    updateStallBanner(activeStreamRow)
                }
            }
        }

        observeConnectionState()
        startDiscovery()

        val directHost: String? = intent.getStringExtra("streamHost")
        val directPort: Int = intent.getIntExtra("streamPort", -1)
        if (directHost != null && directPort > 0) {
            statusLabel.text = "Connecting to $directHost:$directPort…"
            dispatch(ConnectionEvent.UserEnteredManualEndpoint("$directHost:$directPort"))
        } else {
            statusLabel.text = "Searching for servers. Tap ≡ to enter an address instead."
        }
    }

    // ─── Connection supervision ──────────────────────────────────────────────

    /** Applies [event] to the supervisor and runs whatever it asks for. */
    @Synchronized
    private fun dispatch(event: ConnectionEvent) {
        for (directive in connectionSupervisor.handle(event)) {
            execute(directive)
        }
    }

    private fun execute(directive: ConnectionDirective) {
        when (directive) {
            is ConnectionDirective.Connect -> beginConnectAttempt(directive.endpoint, directive.attemptId)
            is ConnectionDirective.ScheduleRetry -> scheduleRetry(directive)
            is ConnectionDirective.ScheduleServerRemoval -> scheduleServerRemoval(directive)
            is ConnectionDirective.TearDownConnection -> tearDownSession(directive.reason)
            ConnectionDirective.RestartDiscovery -> restartDiscovery()
        }
    }

    private fun observeConnectionState() {
        activityScope.launch {
            connectionSupervisor.state.collect { connectionState ->
                runOnUiThread {
                    renderConnectionChip(connectionState)
                    drawerOverlay.updateConnectionState(connectionState)
                }
            }
        }
        activityScope.launch {
            connectionSupervisor.servers.collect { servers ->
                runOnUiThread { drawerOverlay.updateServers(servers) }
            }
        }
    }

    /**
     * Starts mDNS discovery and keeps it running for the whole session. There is deliberately no
     * discovery timeout: a server that is not up yet, or that is restarting, simply turns up
     * later, and manual entry stays available meanwhile.
     */
    /**
     * Tears the current mDNS browse down and starts a fresh one.
     *
     * A force-killed server sends no goodbye packet, so NsdManager still believes the service is
     * present and will not re-announce it to the existing browse. A new browse with a new
     * listener is the only thing that resolves the restarted server's new ephemeral port.
     */
    private fun restartDiscovery() {
        Log.i(TAG, "restarting mDNS discovery")
        discoveryClient?.stop()
        discoveryJob?.cancel()
        startDiscovery()
    }

    private fun startDiscovery() {
        val client = NetworkServiceDiscoveryClient(applicationContext)
        discoveryClient = client
        Diagnostics.report(PipelineEvent.DiscoveryStarted)
        discoveryJob = activityScope.launch {
            client
                .discover(activityScope) { serviceName ->
                    dispatch(ConnectionEvent.ServerLost(serviceName))
                }
                .collect { information: ServerInformation ->
                    val address: String = information.host.hostAddress ?: information.hostname
                    Diagnostics.report(
                        PipelineEvent.DiscoveryResultReceived(
                            hostname = information.hostname,
                            address = address,
                            port = information.controlPort
                        )
                    )
                    dispatch(
                        ConnectionEvent.ServerDiscovered(
                            DiscoveredServer(
                                serviceName = information.serviceName,
                                hostname = information.hostname,
                                address = address,
                                controlPort = information.controlPort
                            )
                        )
                    )
                }
        }
    }

    /**
     * Runs one connect attempt, identified by [attemptId] (see [latestConnectAttemptId]). A
     * superseded attempt is deliberately NOT cancelled: the handshake blocks on socket reads that
     * do not unwind on cancellation, so cancelling would strand an open socket. Instead the
     * attempt runs to completion and closes its own connection once it sees a newer attempt has
     * already taken over.
     */
    private fun beginConnectAttempt(endpoint: ConnectionEndpoint, attemptId: Long) {
        latestConnectAttemptId = attemptId
        retryJob?.cancel()
        retryJob = null
        activityScope.launch {
            runOnUiThread { statusLabel.text = "Connecting to ${endpoint.displayName}…" }
            try {
                connectToServer(endpoint, attemptId)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                synchronized(this@UnifiedStreamingActivity) {
                    val currentState: ConnectionState = connectionSupervisor.state.value
                    if (currentState !is ConnectionState.Connecting ||
                        currentState.endpoint != endpoint ||
                        attemptId != latestConnectAttemptId
                    ) {
                        Log.i(TAG, "discarding failure from a superseded attempt at ${endpoint.displayName}")
                        return@launch
                    }
                    Diagnostics.report(
                        PipelineEvent.TcpConnectFailed(
                            host = endpoint.host,
                            port = endpoint.port,
                            cause = throwable
                        )
                    )
                    dispatch(
                        ConnectionEvent.ConnectFailed(
                            endpoint,
                            attemptId,
                            throwable.message ?: "connect failed"
                        )
                    )
                }
            }
        }
    }

    private fun scheduleRetry(directive: ConnectionDirective.ScheduleRetry) {
        Diagnostics.report(
            PipelineEvent.ReconnectScheduled(
                attemptNumber = directive.attemptNumber,
                delayMs = directive.delayMilliseconds
            )
        )
        retryJob?.cancel()
        retryJob = activityScope.launch {
            delay(directive.delayMilliseconds)
            dispatch(ConnectionEvent.RetryTimerElapsed)
        }
    }

    @Synchronized
    private fun scheduleServerRemoval(directive: ConnectionDirective.ScheduleServerRemoval) {
        serverRemovalJobs.remove(directive.serviceName)?.cancel()
        serverRemovalJobs[directive.serviceName] = activityScope.launch {
            delay(directive.delayMilliseconds)
            dispatch(ConnectionEvent.ServerRemovalConfirmed(directive.serviceName))
        }
    }

    /**
     * Closes the current server session: cancels its collectors, closes the control connection,
     * and removes every panel and decoder hanging off it. Remembers which windows were open so
     * they can be reopened once a server is reachable again.
     */
    private fun tearDownSession(reason: String) {
        Log.i(TAG, "tearing down session: $reason")
        // Reopening only makes sense on the same machine; a deliberate server switch starts clean.
        // Read through the StateFlows rather than the `panels` list: this runs off the UI thread,
        // and a StateFlow read is an immutable snapshot where iterating `panels` would race.
        previousWindowHandles = if (reason == ConnectionSupervisor.SWITCHING_SERVERS_REASON) {
            emptyList()
        } else {
            openWindowIds.value.mapNotNull { windowCatalogue.value[it]?.hwnd }
        }
        // Remembered alongside the handles above so a later reconnect can tell whether it landed
        // on the same physical server; see [previousSessionEndpoint].
        previousSessionEndpoint = activeSessionEndpoint
        activeSessionEndpoint = null
        val closingConnection: MultiStreamControlConnection? = connection
        val closingScope: CoroutineScope? = sessionScope
        connection = null
        sessionScope = null
        runOnUiThread {
            removeAllPanels()
            statusLabel.text = "Disconnected ($reason). Reconnecting…"
        }
        // Cancel from activityScope, not here: this usually runs INSIDE the session scope (the
        // failure observer is one of its coroutines), and cancelling the scope you are running in
        // only happens to work while nothing after this point suspends. Hoisting it removes that
        // standing trap for whoever edits this next.
        activityScope.launch {
            closingScope?.cancel()
            runCatching { closingConnection?.close() }
        }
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

    // ─── Layout ──────────────────────────────────────────────────────────────

    private fun buildLayout() {
        // Tab bar (horizontal scrolling)
        tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.rgb(25, 25, 35))
            gravity = Gravity.CENTER_VERTICAL
        }

        val tabBarHeightPx = dpToPx(TAB_BAR_HEIGHT_DP)

        // Connection status chip — small dot+text showing connected/disconnected.
        connectionStatusChip = TextView(this).apply {
            text = "⬤ …"
            setTextColor(Color.rgb(180, 180, 190))
            textSize = 10f
            setPadding(dpToPx(6), 0, dpToPx(4), 0)
            gravity = Gravity.CENTER
            // Bounded so a long status such as "reconnecting in 10s" cannot squeeze the tabs out.
            maxWidth = dpToPx(CONNECTION_CHIP_MAXIMUM_WIDTH_DP)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
        }

        // Hamburger / drawer toggle button
        val drawerToggle = TextView(this).apply {
            text = "≡"
            setTextColor(Color.WHITE)
            textSize = 22f
            setPadding(dpToPx(10), 0, dpToPx(8), 0)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            foreground = createRippleDrawable()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
            setOnClickListener { drawerOverlay.toggle() }
        }

        // "+" add window button
        val addButton = TextView(this).apply {
            text = "+"
            setTextColor(Color.rgb(130, 180, 255))
            textSize = 22f
            setPadding(dpToPx(8), 0, dpToPx(6), 0)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            foreground = createRippleDrawable()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
            setOnClickListener { drawerOverlay.show() }
        }

        // "⌨" keyboard toggle button
        val keyboardToggle = TextView(this).apply {
            text = "⌨"
            setTextColor(Color.rgb(200, 200, 220))
            textSize = 16f
            setPadding(dpToPx(4), 0, dpToPx(4), 0)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            foreground = createRippleDrawable()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
            setOnClickListener { toggleSoftKeyboard() }
        }

        // "ℹ" observability overlay toggle button
        observabilityOverlay = ObservabilityOverlay(this)
        val observabilityToggle = TextView(this).apply {
            text = "ℹ"
            setTextColor(Color.rgb(130, 200, 130))
            textSize = 18f
            setPadding(dpToPx(4), 0, dpToPx(10), 0)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            foreground = createRippleDrawable()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
            setOnClickListener { observabilityOverlay.toggle() }
        }

        val tabBarWithControls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.rgb(25, 25, 35))
            addView(connectionStatusChip)
            addView(drawerToggle)
            addView(HorizontalScrollView(context).apply {
                addView(tabBar)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            })
            addView(addButton)
            addView(keyboardToggle)
            addView(observabilityToggle)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                tabBarHeightPx,
                Gravity.TOP
            )
        }

        surfaceContainer = FrameLayout(this)

        statusLabel = TextView(this).apply {
            setTextColor(Color.rgb(180, 180, 190))
            textSize = 16f
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        drawerOverlay = WindowDrawerOverlay(
            context = this,
            initialManualEndpointText = preferences.getString(LAST_MANUAL_ENDPOINT_KEY, "").orEmpty(),
            onWindowToggled = { windowId, isCurrentlyOpen ->
                onDrawerWindowTapped(windowId, isCurrentlyOpen)
            },
            onServerSelected = { serviceName ->
                drawerOverlay.hide()
                dispatch(ConnectionEvent.UserSelectedServer(serviceName))
            },
            onManualEndpointSubmitted = { rawText ->
                // Only remember an address that actually parses, so a typo is not what greets the
                // user on next launch. The field still shows what they typed for this session.
                if (ManualEndpointParser.parse(rawText) is ManualEndpointParseResult.Parsed) {
                    preferences.edit().putString(LAST_MANUAL_ENDPOINT_KEY, rawText).apply()
                }
                drawerOverlay.hide()
                dispatch(ConnectionEvent.UserEnteredManualEndpoint(rawText))
            },
            onRetryRequested = { dispatch(ConnectionEvent.UserRetried) }
        )

        stallBanner = TextView(this).apply {
            setBackgroundColor(Color.argb(204, 34, 34, 34))
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(dpToPx(8), dpToPx(6), dpToPx(8), dpToPx(6))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            ).also { it.topMargin = tabBarHeightPx }
        }

        inputProxyView = InputProxyView(this).apply {
            alpha = 0f
            layoutParams = FrameLayout.LayoutParams(1, 1, Gravity.START or Gravity.BOTTOM)
            onTextCommitted = { text ->
                val activeStreamId = panels.getOrNull(activeIndex)?.streamId
                if (activeStreamId != null) {
                    val translator = KeyEventTranslator(activeStreamId)
                    text.forEach { character ->
                        translator.unicodeKeyPair(character).forEach { sendKeyEvent(it) }
                    }
                    appendPreview(text)
                }
            }
            onDeleteRequested = { beforeLength ->
                val activeStreamId = panels.getOrNull(activeIndex)?.streamId
                if (activeStreamId != null) {
                    val translator = KeyEventTranslator(activeStreamId)
                    repeat(beforeLength) {
                        translator.backspaceKeyPair().forEach { sendKeyEvent(it) }
                    }
                    trimPreview(beforeLength)
                }
            }
        }

        inputPreviewTextView = TextView(this).apply {
            setBackgroundColor(Color.argb(200, 0, 0, 0))
            setTextColor(Color.WHITE)
            textSize = 22f
            setPadding(dpToPx(12), dpToPx(8), dpToPx(12), dpToPx(8))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }

        val root = FrameLayout(this).apply {
            fitsSystemWindows = true
            setBackgroundColor(Color.BLACK)
            addView(surfaceContainer, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
            addView(statusLabel)
            addView(tabBarWithControls)
            addView(stallBanner)
            addView(inputProxyView)
            addView(inputPreviewTextView)
            addView(drawerOverlay.rootView)
            addView(observabilityOverlay.rootView)
        }
        setContentView(root)
    }

    // ─── Server session ──────────────────────────────────────────────────────

    private suspend fun connectToServer(endpoint: ConnectionEndpoint, attemptId: Long) {
        val client = MultiStreamControlClient(
            host = endpoint.host,
            port = endpoint.port,
            displayCapabilities = DisplayCapabilities(
                maximumWidth = 3840,
                maximumHeight = 2160,
                supportedCodecs = listOf("h264")
            )
        )
        val connectStart = System.nanoTime()
        Diagnostics.report(PipelineEvent.TcpConnecting(host = endpoint.host, port = endpoint.port))
        val liveConnection: MultiStreamControlConnection = client.connect(activityScope)
        val elapsedMs = (System.nanoTime() - connectStart) / 1_000_000
        Diagnostics.report(PipelineEvent.TcpConnected(durationMs = elapsedMs))

        // The handshake can outlive its usefulness (a newer attempt - against the same or a
        // different endpoint - was issued while it was in flight, or the supervisor transitioned
        // to a state that no longer expects this connection, such as Failed from invalid manual
        // entry). Drop it here, before anything is wired up, rather than clobbering or creating
        // a zombie session. Comparing attemptId rather than just the endpoint is what catches two
        // attempts against the identical endpoint racing each other, which endpoint equality
        // alone cannot tell apart; checking the supervisor's state verifies the supervisor is
        // still waiting for this connect attempt.
        // close() suspends, so it cannot run inside the monitor: decide under the lock, act after.
        val scope: CoroutineScope? = synchronized(this) {
            val currentState: ConnectionState = connectionSupervisor.state.value
            if (currentState !is ConnectionState.Connecting ||
                currentState.endpoint != endpoint ||
                attemptId != latestConnectAttemptId
            ) {
                null
            } else {
                CoroutineScope(SupervisorJob() + Dispatchers.IO).also { created ->
                    sessionScope = created
                    connection = liveConnection
                    activeSessionEndpoint = endpoint
                    dispatch(ConnectionEvent.ConnectSucceeded(endpoint, attemptId))
                }
            }
        }
        if (scope == null) {
            Log.i(TAG, "discarding superseded connection to ${endpoint.displayName}")
            runCatching { liveConnection.close() }
            return
        }

        // Seed window catalogue from ServerHello.
        val initialCatalogue = liveConnection.serverHello.windows.associateBy { it.windowId }
        windowCatalogue.value = initialCatalogue
        Diagnostics.report(PipelineEvent.ServerHelloReceived(
            windowCount = initialCatalogue.size,
            udpPort = liveConnection.serverHello.udpPort))

        runOnUiThread {
            statusLabel.text = if (initialCatalogue.isEmpty()) "No windows available"
            else "Tap ≡ or + to open a window"
            drawerOverlay.updateCatalogue(initialCatalogue, emptySet())
        }

        // Start collecting live window push events and watching for the connection dropping.
        scope.launch { collectWindowEvents(liveConnection, scope) }
        scope.launch { watchForConnectionLoss(liveConnection) }

        if (hasCompletedInitialConnect) {
            Diagnostics.report(PipelineEvent.Reconnected(hostname = endpoint.displayName))
            reopenPreviousWindows(endpoint, initialCatalogue, scope)
        } else {
            hasCompletedInitialConnect = true
            openIntentSelectedWindows(scope)
        }
    }

    /**
     * Turns the death of the control connection into a supervisor event.
     *
     * This observes the connection's LATCHED failure state rather than its `incoming` event flow.
     * `incoming` has replay = 0, so a server that hangs up immediately after SERVER_HELLO reports
     * before this collector is wired up and the event is dropped with nothing left to observe -
     * which stranded the viewer Connected to a dead socket, with Retry ghosted and auto-connect
     * blocked. A latched state is still there for a late subscriber.
     */
    private suspend fun watchForConnectionLoss(liveConnection: MultiStreamControlConnection) {
        val error: ControlMessage.ErrorMessage = liveConnection.failure.filterNotNull().first()
        Log.w(TAG, "connection lost: ${error.code} ${error.message}")
        Diagnostics.report(PipelineEvent.ConnectionLost(reason = error.code))
        dispatch(ConnectionEvent.ConnectionLost(error.code))
    }

    /** Auto-opens the windows named by the launch intent, on the first connect only. */
    private fun openIntentSelectedWindows(scope: CoroutineScope) {
        val selectedWindowIds: LongArray =
            intent.getLongArrayExtra("selectedWindowIds") ?: LongArray(0)
        for (rawId in selectedWindowIds) {
            // One coroutine per window: openWindow collects a stream's lifecycle flow for as
            // long as the stream lives, so opening them in sequence would stop after the first.
            scope.launch { openWindow(rawId.toULong(), scope) }
        }
    }

    /**
     * Best-effort restore of the windows that were open before the connection dropped.
     *
     * Only replayed when [endpoint] is the same server [previousWindowHandles] was captured
     * against: those handles are machine-local, so applying them against a different server's
     * catalogue could coincidentally match, and open, an unrelated window there. When the server
     * changed, this falls back to the fresh, empty-catalogue flow already rendered by the caller
     * (the window-picker drawer) instead of reopening anything automatically.
     */
    private fun reopenPreviousWindows(
        endpoint: ConnectionEndpoint,
        catalogue: Map<ULong, WindowDescriptor>,
        scope: CoroutineScope
    ) {
        val handles: List<Long> = previousWindowHandles
        val reconnectedToSameServer: Boolean =
            ConnectionEndpoint.representSameServer(previousSessionEndpoint, endpoint)
        previousWindowHandles = emptyList()
        previousSessionEndpoint = null
        if (handles.isEmpty()) {
            return
        }
        if (!reconnectedToSameServer) {
            Log.i(TAG, "reconnected to a different server; discarding the stale window-reopen plan")
        }
        val plan: WindowReopenPlan =
            WindowReopenPlanner.plan(handles, catalogue.values, reconnectedToSameServer)
        Diagnostics.report(
            PipelineEvent.WindowsReopened(
                reopenedCount = plan.windowIdsToReopen.size,
                missingCount = plan.missingWindowHandles.size
            )
        )
        for (windowId in plan.windowIdsToReopen) {
            scope.launch { openWindow(windowId, scope) }
        }
    }

    private suspend fun collectWindowEvents(
        liveConnection: MultiStreamControlConnection,
        scope: CoroutineScope
    ) {
        scope.launch {
            liveConnection.incoming.filterIsInstance<ControlMessage.WindowAdded>().collect { event ->
                windowCatalogue.value = windowCatalogue.value + (event.window.windowId to event.window)
                runOnUiThread { drawerOverlay.updateCatalogue(windowCatalogue.value, openWindowIds.value) }
            }
        }
        scope.launch {
            liveConnection.incoming.filterIsInstance<ControlMessage.WindowRemoved>().collect { event ->
                windowCatalogue.value = windowCatalogue.value - event.windowId
                runOnUiThread { drawerOverlay.updateCatalogue(windowCatalogue.value, openWindowIds.value) }
            }
        }
        scope.launch {
            liveConnection.incoming.filterIsInstance<ControlMessage.WindowUpdated>().collect { event ->
                val existing = windowCatalogue.value[event.windowId] ?: return@collect
                val updated = existing.copy(
                    title = event.title ?: existing.title,
                    physicalWidth = event.physicalWidth ?: existing.physicalWidth,
                    physicalHeight = event.physicalHeight ?: existing.physicalHeight
                )
                windowCatalogue.value = windowCatalogue.value + (event.windowId to updated)
                runOnUiThread { drawerOverlay.updateCatalogue(windowCatalogue.value, openWindowIds.value) }
            }
        }
    }

    // ─── Window open / close ─────────────────────────────────────────────────

    private fun onDrawerWindowTapped(windowId: ULong, isCurrentlyOpen: Boolean) {
        val scope: CoroutineScope = sessionScope ?: return
        scope.launch {
            if (isCurrentlyOpen) {
                closeWindow(windowId)
            } else {
                openWindow(windowId, scope)
            }
        }
    }

    /**
     * Sends OPEN_STREAM and collects that stream's lifecycle events until it ends. Callers must
     * give each window its own coroutine: this suspends for the whole life of the stream.
     */
    private suspend fun openWindow(windowId: ULong, scope: CoroutineScope) {
        val liveConnection = connection ?: return
        Diagnostics.report(PipelineEvent.OpenStreamSent(windowId = windowId))

        liveConnection.openStream(windowId, scope).collect { event ->
            when (event) {
                is StreamLifecycleEvent.Opened -> {
                    Diagnostics.report(PipelineEvent.StreamOpened(event.streamId, event.width, event.height))
                    runOnUiThread {
                        addPanel(windowId, event.streamId, event.width, event.height)
                        openWindowIds.value = openWindowIds.value + windowId
                        drawerOverlay.updateCatalogue(windowCatalogue.value, openWindowIds.value)
                        statusLabel.visibility = View.GONE
                    }
                }
                is StreamLifecycleEvent.Refused -> {
                    Diagnostics.report(PipelineEvent.StreamRefused(0, event.errorCode, event.message))
                    runOnUiThread {
                        statusLabel.text = "Stream refused: ${event.message}"
                        statusLabel.visibility = View.VISIBLE
                    }
                }
                is StreamLifecycleEvent.Stopped -> {
                    Diagnostics.report(PipelineEvent.StreamStopped(event.reason.streamId, event.reason.reason.name))
                    runOnUiThread {
                        removePanelByWindowId(windowId)
                        openWindowIds.value = openWindowIds.value - windowId
                        drawerOverlay.updateCatalogue(windowCatalogue.value, openWindowIds.value)
                        if (panels.isEmpty()) statusLabel.visibility = View.VISIBLE
                    }
                }
                is StreamLifecycleEvent.Stalled -> {
                    // A stall is not a stop: keep the panel and decoder; just record the state.
                    Diagnostics.report(PipelineEvent.SourceStalled(event.streamId, event.cause))
                }
                is StreamLifecycleEvent.Resumed -> {
                    Diagnostics.report(PipelineEvent.SourceResumed(event.streamId))
                }
            }
        }
    }

    private suspend fun closeWindow(windowId: ULong) {
        val panelIndex = panels.indexOfFirst { it.windowId == windowId }
        if (panelIndex < 0) return
        val panel = panels[panelIndex]
        Log.i(TAG, "closing stream for windowId=$windowId streamId=${panel.streamId}")
        // A dead socket throws here. The panel still has to come down, and the transport
        // failure is reported by the client itself, so swallowing it is right.
        runCatching { connection?.closeStream(panel.streamId) }
        // The StreamLifecycleEvent.Stopped handler in openWindow's collector will
        // call removePanelByWindowId — but we remove eagerly here too for responsiveness.
        runOnUiThread {
            removePanelAt(panelIndex)
            openWindowIds.value = openWindowIds.value - windowId
            drawerOverlay.updateCatalogue(windowCatalogue.value, openWindowIds.value)
            if (panels.isEmpty()) statusLabel.visibility = View.VISIBLE
        }
    }

    // ─── Panel management ────────────────────────────────────────────────────

    private fun addPanel(windowId: ULong, streamId: Int, width: Int, height: Int) {
        val index = panels.size
        val surfaceView = createPanelSurfaceView(windowId)
        val tabView = createTabView(index, windowId)
        surfaceContainer.addView(surfaceView)
        tabBar.addView(tabView)

        panels.add(PanelState(
            windowId = windowId,
            streamId = streamId,
            surfaceView = surfaceView,
            tabView = tabView
        ))

        // If this is the first panel, make it active.
        if (panels.size == 1) {
            switchToPanel(0)
        } else {
            surfaceView.visibility = View.GONE
        }

        // Kick off the decoder once the surface is ready.
        activityScope.launch {
            surfaceLock.withLock {
                if (surfaceView.holder.surface.isValid) {
                    startDecoderLocked(windowId, streamId, width, height, surfaceView.holder)
                }
                // Otherwise surfaceCreated callback will start it.
            }
        }
    }

    /**
     * Drops every panel, decoder, and tab. Called on the UI thread when a server session ends,
     * so the next session starts from a clean surface container rather than reusing surfaces
     * bound to a dead connection.
     */
    private fun removeAllPanels() {
        while (panels.isNotEmpty()) {
            removePanelAt(panels.size - 1)
        }
        openWindowIds.value = emptySet()
        windowCatalogue.value = emptyMap()
        drawerOverlay.updateCatalogue(emptyMap(), emptySet())
        statusLabel.visibility = View.VISIBLE
    }

    private fun removePanelByWindowId(windowId: ULong) {
        val index = panels.indexOfFirst { it.windowId == windowId }
        if (index >= 0) removePanelAt(index)
    }

    private fun removePanelAt(index: Int) {
        if (index < 0 || index >= panels.size) return
        val panel = panels[index]
        panel.decoder?.runCatching { stop() }
        panel.pipelineScope?.let { scope ->
            activityScope.launch { runCatching { scope.coroutineContext.job.cancelAndJoin() } }
        }
        surfaceContainer.removeView(panel.surfaceView)
        tabBar.removeView(panel.tabView)
        panels.removeAt(index)

        // Adjust activeIndex.
        if (panels.isEmpty()) {
            activeIndex = -1
        } else if (index <= activeIndex) {
            activeIndex = (activeIndex - 1).coerceAtLeast(0)
            switchToPanel(activeIndex)
        }
        updateTabHighlights()
    }

    private fun switchToPanel(newIndex: Int) {
        if (newIndex < 0 || newIndex >= panels.size) return
        val previousIndex = activeIndex
        activeIndex = newIndex

        // Hide previous, show new.
        if (previousIndex in panels.indices) {
            panels[previousIndex].surfaceView.visibility = View.GONE
            val previousStreamId = panels[previousIndex].streamId
            activityScope.launch { runCatching { connection?.pauseStream(previousStreamId) } }
        }
        panels[newIndex].surfaceView.visibility = View.VISIBLE
        val newStreamId = panels[newIndex].streamId
        activityScope.launch {
            runCatching { connection?.resumeStream(newStreamId) }
            runCatching { connection?.focusWindow(newStreamId) }
        }
        updateTabHighlights()
    }

    private fun updateTabHighlights() {
        panels.forEachIndexed { index, panel ->
            val targetColor = if (index == activeIndex) TAB_ACTIVE_COLOR else TAB_INACTIVE_COLOR
            val currentColor = panel.tabView.tag as? Int ?: TAB_INACTIVE_COLOR
            if (currentColor != targetColor) {
                ValueAnimator.ofObject(ArgbEvaluator(), currentColor, targetColor).apply {
                    duration = TAB_ANIMATION_DURATION_MILLISECONDS
                    addUpdateListener { animator ->
                        val color = animator.animatedValue as Int
                        panel.tabView.setBackgroundColor(color)
                    }
                    start()
                }
                panel.tabView.tag = targetColor
            }
        }
    }

    /**
     * Shows or hides the stall banner over the active panel based on the stream's
     * [StreamRowState.isStalled] flag. Must be called on the UI thread.
     */
    private fun updateStallBanner(activeStreamRow: StreamRowState?) {
        if (activeStreamRow?.isStalled == true) {
            stallBanner.text = "Source not rendering" + stallCauseSuffix(activeStreamRow.stallCause)
            stallBanner.visibility = View.VISIBLE
        } else {
            stallBanner.visibility = View.GONE
        }
    }

    // ─── Surface + Decoder ───────────────────────────────────────────────────

    // Surface callbacks are keyed by windowId, never by list position. A panel's index shifts
    // whenever an earlier panel is removed, so a captured index outlives its meaning and a
    // late-arriving surfaceDestroyed would tear down whichever panel had slid into that slot.
    // windowId is unique per panel and stable for its whole life.

    private fun createPanelSurfaceView(windowId: ULong): SurfaceView =
        SurfaceView(this).apply {
            retainPanelSurfaceWhileAttached(this, Build.VERSION.SDK_INT)
            val tabBarHeightPx = dpToPx(TAB_BAR_HEIGHT_DP)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ).also { it.topMargin = tabBarHeightPx }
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
                val panel = panels.getOrNull(panelIndex) ?: return
                activityScope.launch {
                    surfaceLock.withLock {
                        startDecoderLocked(windowId, panel.streamId, 0, 0, holder)
                    }
                }
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                Diagnostics.report(
                    PipelineEvent.SurfaceDestroyed(
                        panels.indexOfFirst { it.windowId == windowId },
                        reasonHint = "lifecycle"
                    )
                )
                activityScope.launch {
                    surfaceLock.withLock { tearDownDecoderLocked(windowId) }
                }
            }
        }

    private suspend fun startDecoderLocked(
        windowId: ULong, streamId: Int, width: Int, height: Int, holder: SurfaceHolder
    ) {
        val surface = holder.surface
        if (!surface.isValid) return
        val liveConnection = connection ?: return

        val udpReceiver = UdpTransportReceiver(
            bindAddress = InetAddress.getByName("0.0.0.0"),
            requestedPort = 0
        )
        val pipelineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val frames: Flow<EncodedFrame> = udpReceiver.start(pipelineScope)

        val openInstantNanos = System.nanoTime()
        val firstReportedFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        val instrumentedFrames: Flow<EncodedFrame> = frames.onEach {
            if (firstReportedFlag.compareAndSet(false, true)) {
                val delay = (System.nanoTime() - openInstantNanos) / 1_000_000
                Diagnostics.report(PipelineEvent.UdpFirstPacketReceived(streamId, delay))
            }
        }
        pipelineScope.launch {
            kotlinx.coroutines.delay(2000)
            if (!firstReportedFlag.get()) {
                Diagnostics.report(PipelineEvent.UdpStalled(streamId, 2000))
            }
        }
        Diagnostics.report(PipelineEvent.UdpBound(udpReceiver.boundPort))

        runCatching { liveConnection.send(ControlMessage.ViewerReady(viewerUdpPort = udpReceiver.boundPort)) }
        runCatching { liveConnection.requestKeyframe(streamId) }

        val resolvedWidth = if (width > 0) width else DEFAULT_SURFACE_DIMENSION
        val resolvedHeight = if (height > 0) height else DEFAULT_SURFACE_DIMENSION
        Diagnostics.report(PipelineEvent.DecoderStarting(streamId, resolvedWidth, resolvedHeight))

        val frameSink = DirectSurfaceFrameSink(surface)
        val decoder = MediaCodecDecoder(
            frameSink = frameSink,
            onKeyframeRequested = { runCatching { liveConnection.requestKeyframe(streamId) } },
            streamId = streamId
        )
        val panelIndex = panels.indexOfFirst { it.windowId == windowId }
        panels.getOrNull(panelIndex)?.decoder?.runCatching { stop() }
        if (panelIndex in panels.indices) {
            panels[panelIndex] = panels[panelIndex].copy(decoder = decoder, pipelineScope = pipelineScope)
        }
        try {
            decoder.start(pipelineScope, instrumentedFrames, resolvedWidth, resolvedHeight)
            Diagnostics.report(PipelineEvent.DecoderStarted(streamId))
        } catch (decoderException: Exception) {
            Diagnostics.report(PipelineEvent.DecoderFailed(streamId, decoderException))
        }
    }

    private suspend fun tearDownDecoderLocked(windowId: ULong) {
        val panelIndex = panels.indexOfFirst { it.windowId == windowId }
        val panel = panels.getOrNull(panelIndex) ?: return
        panel.decoder?.runCatching { stop() }
        if (panelIndex in panels.indices) {
            panels[panelIndex] = panels[panelIndex].copy(decoder = null, pipelineScope = null)
        }
        val scope = panel.pipelineScope ?: return
        runCatching { scope.coroutineContext.job.cancelAndJoin() }
    }

    // ─── Tab views ───────────────────────────────────────────────────────────

    private fun createTabView(index: Int, windowId: ULong): LinearLayout {
        val title = windowCatalogue.value[windowId]?.let { descriptor ->
            val label = descriptor.title.ifBlank { descriptor.processName }
            if (label.length > MAX_TAB_LABEL_LENGTH) label.take(MAX_TAB_LABEL_LENGTH) + "…" else label
        } ?: "Window ${index + 1}"

        val titleLabel = TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 13f
            maxLines = 1
            gravity = Gravity.CENTER_VERTICAL
        }

        val closeButton = TextView(this).apply {
            text = "×"
            setTextColor(Color.rgb(200, 100, 100))
            textSize = 18f
            setPadding(dpToPx(4), 0, dpToPx(2), 0)
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val panelIndex = panels.indexOfFirst { it.windowId == windowId }
                if (panelIndex >= 0) {
                    activityScope.launch { closeWindow(windowId) }
                }
            }
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dpToPx(8), 0, dpToPx(4), 0)
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            foreground = createRippleDrawable()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
            addView(titleLabel)
            addView(closeButton)
            setOnClickListener {
                val panelIndex = panels.indexOfFirst { it.windowId == windowId }
                if (panelIndex >= 0) switchToPanel(panelIndex)
            }
        }
    }

    // ─── Key event routing ───────────────────────────────────────────────────

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val isDown = when (event.action) {
            android.view.KeyEvent.ACTION_DOWN -> true
            android.view.KeyEvent.ACTION_UP -> false
            else -> return super.dispatchKeyEvent(event)
        }
        val activeStreamId = panels.getOrNull(activeIndex)?.streamId ?: return super.dispatchKeyEvent(event)
        val translator = KeyEventTranslator(activeStreamId)
        val controlMessage = translator.translate(
            androidKeyCode = event.keyCode,
            unicodeChar = event.unicodeChar,
            isDown = isDown
        ) ?: return super.dispatchKeyEvent(event)
        sendKeyEvent(controlMessage)
        return true
    }

    private fun sendKeyEvent(message: ControlMessage.KeyEvent) {
        activityScope.launch { runCatching { connection?.send(message) } }
    }

    // ─── Mouse / touch event routing ─────────────────────────────────────────

    private var longPressDetected: Boolean = false
    private var touchDownTimestampMilliseconds: Long = 0

    @Suppress("ClickableViewAccessibility") // SurfaceView is not a semantic UI widget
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
                    // Tap → left-click
                    sendMouseEvent(panel.streamId, normalizedX, normalizedY, MOUSE_EVENT_BUTTON_DOWN, MOUSE_BUTTON_LEFT, 0)
                    sendMouseEvent(panel.streamId, normalizedX, normalizedY, MOUSE_EVENT_BUTTON_UP, MOUSE_BUTTON_LEFT, 0)
                } else {
                    // Drag release
                    sendMouseEvent(panel.streamId, normalizedX, normalizedY, MOUSE_EVENT_BUTTON_UP, MOUSE_BUTTON_LEFT, 0)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                return true
            }
        }
        return false
    }

    private fun sendMouseEvent(
        streamId: Int,
        normalizedX: Float,
        normalizedY: Float,
        eventType: Int,
        buttonFlags: Int,
        scrollDelta: Int
    ) {
        val message = ControlMessage.MouseEvent(
            streamId = streamId,
            normalizedX = normalizedX,
            normalizedY = normalizedY,
            eventType = eventType,
            buttonFlags = buttonFlags,
            scrollDelta = scrollDelta
        )
        activityScope.launch { runCatching { connection?.send(message) } }
    }

    // ─── Soft keyboard ───────────────────────────────────────────────────────

    private fun toggleSoftKeyboard() {
        val inputMethodManager = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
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

    // ─── Wifi lock ───────────────────────────────────────────────────────────

    private fun acquireWifiLock() {
        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "UnifiedStreaming")
        lock.acquire()
        lowLatencyWifiLock = lock
        Diagnostics.report(PipelineEvent.WifiLockAcquired)
    }

    // ─── Lifecycle ───────────────────────────────────────────────────────────

    override fun onDestroy() {
        lowLatencyWifiLock?.runCatching {
            if (isHeld) {
                release()
                Diagnostics.report(PipelineEvent.WifiLockReleased)
            }
        }
        lowLatencyWifiLock = null
        panels.forEach { panel ->
            panel.decoder?.runCatching { stop() }
        }
        discoveryClient?.stop()
        discoveryClient = null
        discoveryJob = null
        sessionScope?.cancel()
        sessionScope = null
        activityScope.cancel()
        super.onDestroy()
    }

    private fun dpToPx(dp: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, dp.toFloat(), resources.displayMetrics
        ).toInt()

    private fun createRippleDrawable(): RippleDrawable =
        RippleDrawable(
            ColorStateList.valueOf(Color.argb(40, 255, 255, 255)),
            null,
            GradientDrawable().apply { setColor(Color.WHITE) }
        )

    private companion object {
        const val TAG = "UnifiedStreaming"
        const val PREFERENCES_NAME = "windowstream-viewer"
        const val LAST_MANUAL_ENDPOINT_KEY = "lastManualEndpoint"
        const val CONNECTION_CHIP_MAXIMUM_WIDTH_DP = 150

        const val TAB_BAR_HEIGHT_DP = 40
        const val MAX_TAB_LABEL_LENGTH = 25
        const val PREVIEW_MAX_CHARS = 80
        const val DEFAULT_SURFACE_DIMENSION = 1920

        val TAB_ACTIVE_COLOR: Int = Color.rgb(50, 70, 120)
        val TAB_INACTIVE_COLOR: Int = Color.TRANSPARENT
        const val TAB_ANIMATION_DURATION_MILLISECONDS: Long = 200

        // Mouse event types — must match MouseEventType on the server.
        const val MOUSE_EVENT_MOVE = 0
        const val MOUSE_EVENT_BUTTON_DOWN = 1
        const val MOUSE_EVENT_BUTTON_UP = 2
        const val MOUSE_EVENT_SCROLL = 3

        // Mouse button flags — must match MouseButton on the server.
        const val MOUSE_BUTTON_LEFT = 1

        // Touch timing thresholds.
        const val TAP_THRESHOLD_MILLISECONDS = 250L
        const val LONG_PRESS_THRESHOLD_MILLISECONDS = 500L
    }
}
