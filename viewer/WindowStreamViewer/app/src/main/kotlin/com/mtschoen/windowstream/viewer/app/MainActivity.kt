package com.mtschoen.windowstream.viewer.app

import android.content.Context
import android.content.SharedPreferences
import android.net.wifi.WifiManager
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.Surface
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.xr.compose.platform.LocalSpatialCapabilities
import androidx.xr.compose.platform.requestFullSpace
import androidx.xr.compose.platform.requestHomeSpace
import com.mtschoen.windowstream.viewer.BuildConfig
import com.mtschoen.windowstream.viewer.connection.ConnectionDirective
import com.mtschoen.windowstream.viewer.connection.ConnectionEndpoint
import com.mtschoen.windowstream.viewer.connection.ConnectionEvent
import com.mtschoen.windowstream.viewer.connection.ConnectionState
import com.mtschoen.windowstream.viewer.connection.ConnectionSupervisor
import com.mtschoen.windowstream.viewer.connection.DiscoveredServer
import com.mtschoen.windowstream.viewer.connection.ManualEndpointParseResult
import com.mtschoen.windowstream.viewer.connection.ManualEndpointParser
import com.mtschoen.windowstream.viewer.connection.WindowReopenPlanner
import com.mtschoen.windowstream.viewer.control.ControlMessage
import com.mtschoen.windowstream.viewer.control.DisplayCapabilities
import com.mtschoen.windowstream.viewer.control.MultiStreamControlClient
import com.mtschoen.windowstream.viewer.control.MultiStreamControlConnection
import com.mtschoen.windowstream.viewer.control.StreamLifecycleEvent
import com.mtschoen.windowstream.viewer.control.WindowDescriptor
import com.mtschoen.windowstream.viewer.decoder.DecoderStartAttempt
import com.mtschoen.windowstream.viewer.decoder.DecoderStartResult
import com.mtschoen.windowstream.viewer.decoder.MediaCodecDecoder
import com.mtschoen.windowstream.viewer.decoder.SurfaceCreatedPlan
import com.mtschoen.windowstream.viewer.decoder.SurfaceTransitionPlanner
import com.mtschoen.windowstream.viewer.demo.KeyEventTranslator
import com.mtschoen.windowstream.viewer.demo.ObservabilityOverlay
import com.mtschoen.windowstream.viewer.demo.TwoDimensionalStreamingShell
import com.mtschoen.windowstream.viewer.demo.WindowDrawerOverlay
import com.mtschoen.windowstream.viewer.discovery.NetworkServiceDiscoveryClient
import com.mtschoen.windowstream.viewer.observability.Diagnostics
import com.mtschoen.windowstream.viewer.observability.PipelineEvent
import com.mtschoen.windowstream.viewer.observability.ViewerStateReducer
import com.mtschoen.windowstream.viewer.transport.EncodedFrame
import com.mtschoen.windowstream.viewer.transport.StreamMultiplexer
import com.mtschoen.windowstream.viewer.transport.UdpTransportReceiver
import com.mtschoen.windowstream.viewer.xr.SpatialWindowManager
import com.mtschoen.windowstream.viewer.xr.SpatialWindowManagerScene
import com.mtschoen.windowstream.viewer.xr.XrPanelSink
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
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unified WindowStream Viewer Activity.
 *
 * Hosts both the 2D Home Space window presentation and the 3D Spatial Window Manager
 * presentation inside a single Activity.
 *
 * Mode transitions (entering / exiting immersive mode via requestFullSpace / requestHomeSpace)
 * keep the same MultiStreamControlConnection, stream, and UDP transport receiver alive.
 * The old presentation destroys its output surface and the new one creates another, so the
 * codec is released with the dying surface and a fresh decoder is started on the new one;
 * neither a reconnect nor an OPEN_STREAM is involved.
 */
open class MainActivity : ComponentActivity() {

    private class WindowRuntime(
        val sink: XrPanelSink,
        val pipelineScope: CoroutineScope,
    ) {
        @Volatile var streamId: Int? = null
        @Volatile var decoder: MediaCodecDecoder? = null
        @Volatile var latestWidth: Int = 1920
        @Volatile var latestHeight: Int = 1080
        @Volatile var hasOutputSurface: Boolean = false
        private val isDecoderStartInFlight = AtomicBoolean(false)

        /** A live decoder exists or one is being started; no second start may begin. */
        val isDecoderPresent: Boolean
            get() = isDecoderStartInFlight.get() || decoder?.isAlive == true

        fun beginDecoderStart(): Boolean = isDecoderStartInFlight.compareAndSet(false, true)

        fun endDecoderStart() {
            isDecoderStartInFlight.set(false)
        }
    }

    private val connectionSupervisor = ConnectionSupervisor(
        currentTimeMilliseconds = { System.currentTimeMillis() }
    )

    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var sessionScope: CoroutineScope? = null
    @Volatile
    private var discoveryJob: Job? = null
    @Volatile
    private var retryJob: Job? = null
    private val serverRemovalJobs = mutableMapOf<String, Job>()
    @Volatile
    private var latestConnectAttemptId: Long = 0L
    @Volatile
    private var hasCompletedInitialConnect: Boolean = false

    @Volatile
    private var connection: MultiStreamControlConnection? = null
    @Volatile
    private var activeSessionEndpoint: ConnectionEndpoint? = null
    @Volatile
    private var previousSessionWindowHandles: List<Long> = emptyList()
    @Volatile
    private var previousSessionEndpoint: ConnectionEndpoint? = null

    private val multiplexer = StreamMultiplexer()
    @Volatile
    private var sharedUdpReceiver: UdpTransportReceiver? = null

    private val windowManager = SpatialWindowManager()
    private val windowCatalogue = MutableStateFlow<Map<ULong, WindowDescriptor>>(emptyMap())
    private val runtimes = ConcurrentHashMap<ULong, WindowRuntime>()
    private val pendingCloseJobs = ConcurrentHashMap<ULong, Job>()

    private var lowLatencyWifiLock: WifiManager.WifiLock? = null
    private lateinit var preferences: SharedPreferences
    private lateinit var observabilityOverlay: ObservabilityOverlay
    private lateinit var drawerOverlay: WindowDrawerOverlay
    private lateinit var twoDimensionalShell: TwoDimensionalStreamingShell

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        acquireWifiLock()
        preferences = getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

        observabilityOverlay = ObservabilityOverlay(this)
        drawerOverlay = WindowDrawerOverlay(
            context = this,
            initialManualEndpointText = preferences.getString(KEY_LAST_MANUAL_ENDPOINT, "") ?: "",
            onWindowToggled = { windowId, isCurrentlyOpen ->
                if (isCurrentlyOpen) closeWindow(windowId) else openWindow(windowId)
            },
            onServerSelected = { serviceName ->
                drawerOverlay.hide()
                dispatch(ConnectionEvent.UserSelectedServer(serviceName))
            },
            onManualEndpointSubmitted = { rawText ->
                if (ManualEndpointParser.parse(rawText) is ManualEndpointParseResult.Parsed) {
                    preferences.edit().putString(KEY_LAST_MANUAL_ENDPOINT, rawText).apply()
                }
                drawerOverlay.hide()
                dispatch(ConnectionEvent.UserEnteredManualEndpoint(rawText))
            },
            onRetryRequested = {
                dispatch(ConnectionEvent.UserRetried)
            }
        )

        twoDimensionalShell = TwoDimensionalStreamingShell(
            context = this,
            drawerOverlay = drawerOverlay,
            observabilityOverlay = observabilityOverlay,
            onWindowToggled = { windowId, isCurrentlyOpen ->
                if (isCurrentlyOpen) closeWindow(windowId) else openWindow(windowId)
            },
            onWindowCloseRequested = { windowId -> closeWindow(windowId) },
            onPanelSelected = { windowId, streamId -> handlePanelSelected(windowId, streamId) },
            onToggleImmersiveRequested = { toggleImmersive() },
            onSendKeyEvent = { keyEvent -> sendControlMessage(keyEvent) },
            onSendMouseEvent = { mouseEvent -> sendControlMessage(mouseEvent) },
            onSurfaceCreated = { windowId, surface -> handleSurfaceCreated(windowId, surface) },
            onSurfaceDestroyed = { windowId -> handleSurfaceDestroyed(windowId) },
            isXrAvailable = (BuildConfig.FLAVOR == "gxr"),
        )

        val app = applicationContext as? WindowStreamViewerApplication
        val reducer = ViewerStateReducer()
        if (app != null) {
            activityScope.launch {
                app.inAppBufferTree.events.collect { event ->
                    event.pipelineEvent?.let { reducer.apply(it) }
                    val currentState = reducer.state
                    runOnUiThread {
                        observabilityOverlay.appendEvent(event)
                        observabilityOverlay.renderState(currentState)
                        val activeStreamId = twoDimensionalShell.getActiveStreamId()
                        val activeStreamRow = activeStreamId?.let { currentState.streams[it] }
                        twoDimensionalShell.updateStallBanner(activeStreamRow)
                    }
                }
            }
        }

        activityScope.launch {
            connectionSupervisor.state.collect { state ->
                runOnUiThread {
                    twoDimensionalShell.updateConnectionState(state)
                    when (state) {
                        is ConnectionState.Connected -> {
                            twoDimensionalShell.setStatusText("", false)
                        }
                        is ConnectionState.Connecting -> {
                            twoDimensionalShell.setStatusText("Connecting to ${state.endpoint.displayName}…", true)
                        }
                        is ConnectionState.Reconnecting -> {
                            twoDimensionalShell.setStatusText("Reconnecting… (attempt ${state.attemptNumber})", true)
                        }
                        is ConnectionState.Discovering -> {
                            twoDimensionalShell.setStatusText("Searching for WindowStream server…", true)
                        }
                        is ConnectionState.Failed -> {
                            twoDimensionalShell.setStatusText("Connection failed: ${state.reason}", true)
                        }
                    }
                }
            }
        }

        activityScope.launch {
            connectionSupervisor.servers.collect { servers ->
                runOnUiThread {
                    twoDimensionalShell.updateServers(servers)
                }
            }
        }

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                val spatialCapabilities = LocalSpatialCapabilities.current
                val isSpatialUiEnabled = spatialCapabilities.isSpatialUiEnabled

                Box(modifier = Modifier.fillMaxSize()) {
                    if (isSpatialUiEnabled) {
                        WindowManagerSpatialScene()
                    } else {
                        AndroidView(
                            factory = { twoDimensionalShell.rootView },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }

        handleIntentOrStartDiscovery()
    }

    @Composable
    private fun WindowManagerSpatialScene() {
        val catalogue by windowCatalogue.collectAsState()
        val panels by windowManager.panels.collectAsState()
        val connectionState by connectionSupervisor.state.collectAsState()
        SpatialWindowManagerScene(
            windowCatalogue = catalogue,
            panels = panels,
            connectionState = connectionState,
            onSpawn = { windowId -> openWindow(windowId) },
            onClose = { windowId -> requestCloseWindow(windowId) },
            onUndoClose = { windowId -> undoCloseWindow(windowId) },
            onCommitClose = { windowId -> commitCloseWindow(windowId) },
            onToggleMinimize = { windowId -> toggleMinimize(windowId) },
            onAdjustScale = { windowId, delta -> windowManager.adjustScale(windowId, delta) },
            onSurfaceProvided = { windowId, surface -> handleSurfaceCreated(windowId, surface) },
            onSurfaceDestroyed = { windowId -> handleSurfaceDestroyed(windowId) },
            onRequestHomeSpace = { exitImmersive() },
            onRetryRequested = { dispatch(ConnectionEvent.UserRetried) },
        )
    }

    private fun handleIntentOrStartDiscovery() {
        val intentHost: String? = intent.getStringExtra("streamHost")
        val intentPort: Int = intent.getIntExtra("streamPort", -1)
        if (intentHost != null && intentPort > 0) {
            dispatch(ConnectionEvent.UserEnteredManualEndpoint("$intentHost:$intentPort"))
            return
        }
        startDiscovery()
    }

    // ─── Connection Supervision & Directives ─────────────────────────────────

    private fun dispatch(event: ConnectionEvent) {
        val directives: List<ConnectionDirective> = connectionSupervisor.handle(event)
        for (directive in directives) {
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

    private fun startDiscovery() {
        if (discoveryJob?.isActive == true) return
        val discoveryClient = NetworkServiceDiscoveryClient(applicationContext)
        Diagnostics.report(PipelineEvent.DiscoveryStarted)
        discoveryJob = activityScope.launch {
            discoveryClient.discover(activityScope).collect { server ->
                Diagnostics.report(
                    PipelineEvent.DiscoveryResultReceived(
                        hostname = server.hostname,
                        address = server.host.hostAddress ?: server.hostname,
                        port = server.controlPort,
                    )
                )
                val discovered = DiscoveredServer(
                    serviceName = server.hostname,
                    hostname = server.hostname,
                    address = server.host.hostAddress ?: server.hostname,
                    controlPort = server.controlPort,
                )
                dispatch(ConnectionEvent.ServerDiscovered(discovered))
            }
        }
    }

    private fun restartDiscovery() {
        discoveryJob?.cancel()
        discoveryJob = null
        startDiscovery()
    }

    private fun scheduleRetry(directive: ConnectionDirective.ScheduleRetry) {
        Diagnostics.report(
            PipelineEvent.ReconnectScheduled(
                attemptNumber = directive.attemptNumber,
                delayMs = directive.delayMilliseconds,
            )
        )
        retryJob?.cancel()
        retryJob = activityScope.launch {
            delay(directive.delayMilliseconds)
            dispatch(ConnectionEvent.RetryTimerElapsed)
        }
    }

    private fun scheduleServerRemoval(directive: ConnectionDirective.ScheduleServerRemoval) {
        serverRemovalJobs[directive.serviceName]?.cancel()
        serverRemovalJobs[directive.serviceName] = activityScope.launch {
            delay(directive.delayMilliseconds)
            dispatch(ConnectionEvent.ServerRemovalConfirmed(directive.serviceName))
        }
    }

    private fun beginConnectAttempt(endpoint: ConnectionEndpoint, attemptId: Long) {
        retryJob?.cancel()
        latestConnectAttemptId = attemptId
        activityScope.launch {
            connectToServer(endpoint, attemptId)
        }
    }

    private suspend fun connectToServer(endpoint: ConnectionEndpoint, attemptId: Long) {
        val client = MultiStreamControlClient(
            host = endpoint.host,
            port = endpoint.port,
            displayCapabilities = DisplayCapabilities(
                maximumWidth = 3840,
                maximumHeight = 2160,
                supportedCodecs = listOf("h264"),
            ),
        )
        Diagnostics.report(PipelineEvent.TcpConnecting(host = endpoint.host, port = endpoint.port))
        val connectStartNanos: Long = System.nanoTime()
        val liveConnection: MultiStreamControlConnection = try {
            client.connect(activityScope)
        } catch (throwable: Throwable) {
            Log.e(TAG, "connect failed to ${endpoint.displayName}", throwable)
            Diagnostics.report(
                PipelineEvent.TcpConnectFailed(
                    host = endpoint.host,
                    port = endpoint.port,
                    cause = throwable,
                )
            )
            dispatch(ConnectionEvent.ConnectFailed(endpoint, attemptId, throwable.message ?: "Connection error"))
            return
        }

        val connectDurationMs: Long = (System.nanoTime() - connectStartNanos) / 1_000_000L
        Diagnostics.report(PipelineEvent.TcpConnected(durationMs = connectDurationMs))

        val scope: CoroutineScope? = synchronized(this) {
            val currentState: ConnectionState = connectionSupervisor.state.value
            if (currentState !is ConnectionState.Connecting ||
                currentState.endpoint != endpoint ||
                attemptId != latestConnectAttemptId
            ) {
                null
            } else {
                CoroutineScope(SupervisorJob(activityScope.coroutineContext.job) + Dispatchers.IO).also { created ->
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

        val catalogue = liveConnection.serverHello.windows.associateBy { it.windowId }
        windowCatalogue.value = catalogue
        Diagnostics.report(
            PipelineEvent.ServerHelloReceived(
                liveConnection.serverHello.windows.size,
                liveConnection.serverHello.udpPort,
            )
        )

        runOnUiThread {
            twoDimensionalShell.updateCatalogue(catalogue, windowManager.openWindowIds.value)
        }

        startSharedTransport(liveConnection, scope)
        collectWindowEvents(liveConnection, scope)
        scope.launch { watchForConnectionLoss(liveConnection) }

        if (hasCompletedInitialConnect) {
            Diagnostics.report(PipelineEvent.Reconnected(hostname = endpoint.displayName))
            reopenPreviousWindows(endpoint, catalogue, scope)
        } else {
            hasCompletedInitialConnect = true
            openIntentSelectedWindows(catalogue)
        }
    }

    private suspend fun startSharedTransport(liveConnection: MultiStreamControlConnection, scope: CoroutineScope) {
        val receiver = UdpTransportReceiver(
            bindAddress = InetAddress.getByName("0.0.0.0"),
            requestedPort = 0,
            emissionCapacity = MULTIPLEX_EMISSION_CAPACITY,
        )
        sharedUdpReceiver = receiver
        val frames: Flow<EncodedFrame> = receiver.start(scope)
        Diagnostics.report(PipelineEvent.UdpBound(receiver.boundPort))
        liveConnection.send(ControlMessage.ViewerReady(viewerUdpPort = receiver.boundPort))
        scope.launch {
            frames.collect { frame -> multiplexer.route(frame) }
        }
    }

    private fun collectWindowEvents(liveConnection: MultiStreamControlConnection, scope: CoroutineScope) {
        scope.launch {
            liveConnection.incoming.filterIsInstance<ControlMessage.WindowAdded>().collect { event ->
                windowCatalogue.value = windowCatalogue.value + (event.window.windowId to event.window)
                runOnUiThread {
                    twoDimensionalShell.updateCatalogue(windowCatalogue.value, windowManager.openWindowIds.value)
                }
            }
        }
        scope.launch {
            liveConnection.incoming.filterIsInstance<ControlMessage.WindowRemoved>().collect { event ->
                pendingCloseJobs.remove(event.windowId)?.cancel()
                windowCatalogue.value = windowCatalogue.value - event.windowId
                runOnUiThread {
                    twoDimensionalShell.updateCatalogue(windowCatalogue.value, windowManager.openWindowIds.value)
                }
                closeWindow(event.windowId)
            }
        }
        scope.launch {
            liveConnection.incoming.filterIsInstance<ControlMessage.WindowUpdated>().collect { event ->
                val existing: WindowDescriptor = windowCatalogue.value[event.windowId] ?: return@collect
                val updated: WindowDescriptor = existing.copy(
                    title = event.title ?: existing.title,
                    physicalWidth = event.physicalWidth ?: existing.physicalWidth,
                    physicalHeight = event.physicalHeight ?: existing.physicalHeight,
                )
                windowCatalogue.value = windowCatalogue.value + (event.windowId to updated)
                if (event.physicalWidth != null && event.physicalHeight != null) {
                    windowManager.updateDimensions(event.windowId, event.physicalWidth!!, event.physicalHeight!!)
                }
                runOnUiThread {
                    twoDimensionalShell.updateCatalogue(windowCatalogue.value, windowManager.openWindowIds.value)
                }
            }
        }
    }

    private suspend fun watchForConnectionLoss(liveConnection: MultiStreamControlConnection) {
        val error: ControlMessage.ErrorMessage = liveConnection.failure.filterNotNull().first()
        Log.w(TAG, "connection lost: ${error.code} - ${error.message}")
        Diagnostics.report(PipelineEvent.ConnectionLost(reason = error.code))
        dispatch(ConnectionEvent.ConnectionLost(error.code))
    }

    private fun openIntentSelectedWindows(catalogue: Map<ULong, WindowDescriptor>) {
        val targetHwnds: LongArray? = intent.getLongArrayExtra("selectedWindowHwnds")
        if (targetHwnds != null && targetHwnds.isNotEmpty()) {
            for (hwnd in targetHwnds) {
                catalogue.values.firstOrNull { it.hwnd == hwnd }?.let { window ->
                    openWindow(window.windowId)
                }
            }
            return
        }

        val selectedWindowIds: LongArray? = intent.getLongArrayExtra("selectedWindowIds")
        if (selectedWindowIds != null && selectedWindowIds.isNotEmpty()) {
            for (rawId in selectedWindowIds) {
                val windowId = rawId.toULong()
                if (catalogue.containsKey(windowId)) {
                    openWindow(windowId)
                }
            }
        }
    }

    private fun reopenPreviousWindows(
        endpoint: ConnectionEndpoint,
        catalogue: Map<ULong, WindowDescriptor>,
        scope: CoroutineScope,
    ) {
        val handles: List<Long> = previousSessionWindowHandles
        val reconnectedToSameServer: Boolean = previousSessionEndpoint?.let {
            ConnectionEndpoint.representSameServer(it, endpoint)
        } ?: false
        previousSessionWindowHandles = emptyList()
        previousSessionEndpoint = null

        if (handles.isEmpty()) {
            return
        }
        if (!reconnectedToSameServer) {
            Log.i(TAG, "reconnected to a different server; discarding the stale window-reopen plan")
            return
        }

        val reopenPlan = WindowReopenPlanner.plan(
            previousWindowHandles = handles,
            catalogue = catalogue.values,
            reconnectedToSameServer = reconnectedToSameServer,
        )

        Diagnostics.report(
            PipelineEvent.WindowsReopened(
                reopenedCount = reopenPlan.windowIdsToReopen.size,
                missingCount = reopenPlan.missingWindowHandles.size,
            )
        )

        for (windowId in reopenPlan.windowIdsToReopen) {
            openWindow(windowId)
        }
    }

    private fun tearDownSession(reason: String) {
        Log.i(TAG, "tearing down session: $reason")
        previousSessionWindowHandles = if (reason == ConnectionSupervisor.SWITCHING_SERVERS_REASON) {
            emptyList()
        } else {
            runtimes.keys.mapNotNull { windowCatalogue.value[it]?.hwnd }
        }
        previousSessionEndpoint = activeSessionEndpoint

        val liveConnection = connection
        connection = null
        activeSessionEndpoint = null
        val closingScope = sessionScope
        sessionScope = null

        val runtimesToTeardown = runtimes.toMap()
        runtimes.clear()
        pendingCloseJobs.values.forEach { it.cancel() }
        pendingCloseJobs.clear()
        runtimesToTeardown.forEach { (_, runtime) ->
            runtime.decoder?.runCatching { stop() }
            runCatching { runtime.pipelineScope.coroutineContext.job.cancel() }
        }

        sharedUdpReceiver?.runCatching { close() }
        sharedUdpReceiver = null

        runOnUiThread {
            twoDimensionalShell.removeAllPanels()
            windowManager.removeAllPanels()
            twoDimensionalShell.setStatusText("Disconnected ($reason). Reconnecting…", true)
        }

        activityScope.launch {
            runtimesToTeardown.forEach { (_, runtime) ->
                runtime.streamId?.let { runCatching { multiplexer.closeStream(it) } }
            }
            closingScope?.cancel()
            runCatching { liveConnection?.close() }
        }
    }

    // ─── Window & Stream Lifecycle ───────────────────────────────────────────

    private fun openWindow(windowId: ULong) {
        if (windowManager.isPendingClose(windowId)) {
            undoCloseWindow(windowId)
            return
        }
        val liveConnection = connection ?: return
        val currentSessionScope = sessionScope ?: return
        if (runtimes.containsKey(windowId)) return
        val sink = XrPanelSink()
        val pipelineScope = CoroutineScope(SupervisorJob(currentSessionScope.coroutineContext.job) + Dispatchers.IO)
        runtimes[windowId] = WindowRuntime(sink = sink, pipelineScope = pipelineScope)
        currentSessionScope.launch { runStreamPipeline(windowId, liveConnection, pipelineScope) }
    }

    private suspend fun runStreamPipeline(
        windowId: ULong,
        liveConnection: MultiStreamControlConnection,
        pipelineScope: CoroutineScope,
    ) {
        val runtime = runtimes[windowId] ?: return
        Diagnostics.report(PipelineEvent.OpenStreamSent(windowId))
        liveConnection.openStream(windowId, pipelineScope).collect { event ->
            when (event) {
                is StreamLifecycleEvent.Opened -> {
                    Log.i(TAG, "stream opened: streamId=${event.streamId} ${event.width}x${event.height}")
                    Diagnostics.report(PipelineEvent.StreamOpened(event.streamId, event.width, event.height))
                    runtime.streamId = event.streamId
                    runtime.latestWidth = event.width
                    runtime.latestHeight = event.height
                    val title: String = windowCatalogue.value[windowId]?.let { it.title.ifBlank { it.processName } }
                        ?: "Window $windowId"

                    runOnUiThread {
                        twoDimensionalShell.addPanel(windowId, event.streamId, title)
                        windowManager.addPanel(
                            windowId = windowId,
                            streamId = event.streamId,
                            title = title,
                            contentWidthPixels = event.width,
                            contentHeightPixels = event.height,
                        )
                        twoDimensionalShell.updateCatalogue(windowCatalogue.value, windowManager.openWindowIds.value)
                    }
                    startDecoderForStream(
                        windowId = windowId,
                        streamId = event.streamId,
                        width = event.width,
                        height = event.height,
                        liveConnection = liveConnection,
                        pipelineScope = pipelineScope,
                    )
                }
                is StreamLifecycleEvent.Refused -> {
                    Log.e(TAG, "stream refused: ${event.errorCode} - ${event.message}")
                    Diagnostics.report(PipelineEvent.StreamRefused(0, event.errorCode, event.message))
                    teardownRuntime(windowId)
                }
                is StreamLifecycleEvent.Stopped -> {
                    Log.i(TAG, "stream stopped: ${event.reason.reason}")
                    Diagnostics.report(PipelineEvent.StreamStopped(runtime.streamId ?: 0, event.reason.reason.name))
                    runOnUiThread {
                        twoDimensionalShell.removePanelByWindowId(windowId)
                        windowManager.removePanel(windowId)
                        twoDimensionalShell.updateCatalogue(windowCatalogue.value, windowManager.openWindowIds.value)
                    }
                    teardownRuntime(windowId)
                }
                is StreamLifecycleEvent.Stalled -> {
                    Log.i(TAG, "source stalled: streamId=${event.streamId} cause=${event.cause}")
                    Diagnostics.report(PipelineEvent.SourceStalled(event.streamId, event.cause))
                    runOnUiThread {
                        windowManager.setStalled(event.streamId, true, event.cause)
                    }
                }
                is StreamLifecycleEvent.Resumed -> {
                    Log.i(TAG, "source resumed: streamId=${event.streamId}")
                    Diagnostics.report(PipelineEvent.SourceResumed(event.streamId))
                    runOnUiThread {
                        windowManager.setStalled(event.streamId, false, null)
                    }
                }
            }
        }
    }

    /**
     * Creates and starts one decoder for an open stream. Used both when the stream first
     * opens and when a new output surface arrives after the previous codec was released.
     * [MediaCodecDecoder.start] blocks in the sink until a surface is available, so the
     * caller must have published the surface first.
     */
    private suspend fun startDecoderForStream(
        windowId: ULong,
        streamId: Int,
        width: Int,
        height: Int,
        liveConnection: MultiStreamControlConnection,
        pipelineScope: CoroutineScope,
    ) {
        val runtime = runtimes[windowId] ?: return
        if (!runtime.beginDecoderStart()) return

        val decoder = MediaCodecDecoder(
            frameSink = runtime.sink,
            onKeyframeRequested = { runCatching { liveConnection.requestKeyframe(streamId) } },
            streamId = streamId,
        )
        try {
            val frames: Flow<EncodedFrame> = multiplexer.flowFor(streamId)
            liveConnection.requestKeyframe(streamId)
            runtime.decoder = decoder
            val result = DecoderStartAttempt.run(
                streamId = streamId,
                width = width,
                height = height,
                reportEvent = Diagnostics::report,
            ) {
                decoder.start(pipelineScope, frames, width, height)
            }
            if (result is DecoderStartResult.Failed) {
                activityScope.launch {
                    runOnUiThread {
                        twoDimensionalShell.removePanelByWindowId(windowId)
                        windowManager.removePanel(windowId)
                        twoDimensionalShell.updateCatalogue(windowCatalogue.value, windowManager.openWindowIds.value)
                    }
                    runCatching { liveConnection.closeStream(streamId) }
                    teardownRuntime(windowId)
                }
                return
            }
        } finally {
            runtime.endDecoderStart()
        }

        // The surface can be destroyed while the codec is being created; never leave a
        // codec attached to a surface that is already gone.
        if (runtime.decoder !== decoder || !runtime.hasOutputSurface) {
            decoder.runCatching { stop() }
            if (runtime.decoder === decoder) {
                runtime.decoder = null
            }
        }
    }

    private fun requestCloseWindow(windowId: ULong) {
        val runtime = runtimes[windowId] ?: return
        val streamId: Int? = runtime.streamId
        windowManager.markPendingClose(windowId)
        activityScope.launch {
            if (streamId != null) {
                runCatching { connection?.pauseStream(streamId) }
            }
        }
        pendingCloseJobs.remove(windowId)?.cancel()
        val job = activityScope.launch {
            delay(CLOSE_UNDO_TIMEOUT_MS)
            commitCloseWindow(windowId)
        }
        pendingCloseJobs[windowId] = job
    }

    private fun undoCloseWindow(windowId: ULong) {
        pendingCloseJobs.remove(windowId)?.cancel()
        val runtime = runtimes[windowId] ?: return
        val streamId: Int? = runtime.streamId
        val wasMinimized = windowManager.isMinimized(windowId)
        windowManager.cancelPendingClose(windowId)
        activityScope.launch {
            if (streamId != null && !wasMinimized) {
                runCatching { connection?.resumeStream(streamId) }
            }
        }
    }

    private fun commitCloseWindow(windowId: ULong) {
        pendingCloseJobs.remove(windowId)?.cancel()
        closeWindow(windowId)
    }

    private fun closeWindow(windowId: ULong) {
        val runtime = runtimes[windowId] ?: return
        val streamId: Int? = runtime.streamId
        runOnUiThread {
            twoDimensionalShell.removePanelByWindowId(windowId)
            windowManager.removePanel(windowId)
            twoDimensionalShell.updateCatalogue(windowCatalogue.value, windowManager.openWindowIds.value)
        }
        activityScope.launch {
            if (streamId != null) {
                runCatching { connection?.closeStream(streamId) }
            }
            teardownRuntime(windowId)
        }
    }

    private fun toggleMinimize(windowId: ULong) {
        val nowMinimized: Boolean = windowManager.toggleMinimize(windowId) ?: return
        val streamId: Int = runtimes[windowId]?.streamId ?: return
        activityScope.launch {
            if (nowMinimized) {
                runCatching { connection?.pauseStream(streamId) }
            } else {
                runCatching { connection?.resumeStream(streamId) }
            }
        }
    }

    private fun handlePanelSelected(windowId: ULong, streamId: Int) {
        runtimes.forEach { (otherWindowId, otherRuntime) ->
            val otherStreamId = otherRuntime.streamId ?: return@forEach
            if (otherWindowId != windowId) {
                activityScope.launch { runCatching { connection?.pauseStream(otherStreamId) } }
            }
        }
        activityScope.launch {
            runCatching {
                connection?.resumeStream(streamId)
                connection?.focusWindow(streamId)
            }
        }
    }

    private fun handleSurfaceCreated(windowId: ULong, surface: Surface) {
        val runtime = runtimes[windowId] ?: return
        val streamId: Int? = runtime.streamId
        val plan: SurfaceCreatedPlan = SurfaceTransitionPlanner.planForSurfaceCreated(
            isStreamOpen = streamId != null,
            isDecoderPresent = runtime.isDecoderPresent,
        )
        runtime.hasOutputSurface = true
        // Publish before starting anything: the sink channel is conflated, so a decoder
        // that reaches acquireSurface afterwards still receives this surface.
        runtime.sink.provideSurfaceFromXrSystem(surface)
        when (plan) {
            SurfaceCreatedPlan.PROVIDE_SURFACE_ONLY -> Unit
            SurfaceCreatedPlan.RETARGET_LIVE_DECODER -> runtime.decoder?.setOutputSurface(surface)
            SurfaceCreatedPlan.START_FRESH_DECODER -> streamId?.let { restartDecoder(windowId, runtime, it) }
        }
        if (plan.requestsKeyframe) {
            streamId?.let { openStreamId ->
                activityScope.launch {
                    runCatching { connection?.requestKeyframe(openStreamId) }
                }
            }
        }
    }

    private fun restartDecoder(windowId: ULong, runtime: WindowRuntime, streamId: Int) {
        val liveConnection = connection ?: return
        runtime.pipelineScope.launch {
            startDecoderForStream(
                windowId = windowId,
                streamId = streamId,
                width = runtime.latestWidth,
                height = runtime.latestHeight,
                liveConnection = liveConnection,
                pipelineScope = runtime.pipelineScope,
            )
        }
    }

    private fun handleSurfaceDestroyed(windowId: ULong) {
        val runtime = runtimes[windowId] ?: return
        runtime.hasOutputSurface = false
        val plan = SurfaceTransitionPlanner.planForSurfaceDestroyed(isDecoderPresent = runtime.decoder != null)
        if (plan.releasesDecoder) {
            // A codec left attached to a destroyed surface dies within a few hundred
            // milliseconds, so release it here instead of re-pointing it later. The stream,
            // the multiplexer flow, the sink and the pipeline scope all stay alive.
            val dyingDecoder: MediaCodecDecoder? = runtime.decoder
            runtime.decoder = null
            dyingDecoder?.runCatching { stop() }
        }
        runtime.sink.releaseSurface()
    }

    private suspend fun teardownRuntime(windowId: ULong) {
        pendingCloseJobs.remove(windowId)?.cancel()
        val runtime = runtimes.remove(windowId) ?: return
        runtime.streamId?.let { multiplexer.closeStream(it) }
        runtime.decoder?.runCatching { stop() }
        runCatching { runtime.pipelineScope.coroutineContext.job.cancelAndJoin() }
    }

    // ─── Mode Switching ──────────────────────────────────────────────────────

    private fun toggleImmersive() {
        activityScope.launch {
            try {
                // Resume any streams that were paused in 2D mode so all spatial panels stream concurrently
                runtimes.values.forEach { runtime ->
                    runtime.streamId?.let { sid ->
                        runCatching { connection?.resumeStream(sid) }
                    }
                }
                requestFullSpace()
            } catch (throwable: Throwable) {
                Log.e(TAG, "requestFullSpace failed", throwable)
            }
        }
    }

    private fun exitImmersive() {
        activityScope.launch {
            try {
                requestHomeSpace()
            } catch (throwable: Throwable) {
                Log.e(TAG, "requestHomeSpace failed", throwable)
            }
        }
    }

    // ─── Input Dispatching ───────────────────────────────────────────────────

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (twoDimensionalShell.dispatchKeyEvent(event)) {
            return true
        }
        val isDown = when (event.action) {
            KeyEvent.ACTION_DOWN -> true
            KeyEvent.ACTION_UP -> false
            else -> return super.dispatchKeyEvent(event)
        }
        val targetStreamId = twoDimensionalShell.getActiveStreamId()
            ?: runtimes.values.firstOrNull()?.streamId
            ?: return super.dispatchKeyEvent(event)

        val translator = KeyEventTranslator(targetStreamId)
        val controlMessage = translator.translate(
            androidKeyCode = event.keyCode,
            unicodeChar = event.unicodeChar,
            isDown = isDown,
        )
        if (controlMessage != null) {
            sendControlMessage(controlMessage)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun sendControlMessage(message: ControlMessage) {
        activityScope.launch {
            runCatching { connection?.send(message) }
        }
    }

    // ─── Wifi Lock & Lifecycle Cleanup ───────────────────────────────────────

    private fun acquireWifiLock() {
        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "WindowStreamViewer")
        lock.acquire()
        lowLatencyWifiLock = lock
        Diagnostics.report(PipelineEvent.WifiLockAcquired)
    }

    override fun onDestroy() {
        lowLatencyWifiLock?.runCatching {
            if (isHeld) {
                release()
                Diagnostics.report(PipelineEvent.WifiLockReleased)
            }
        }
        lowLatencyWifiLock = null

        discoveryJob?.cancel()
        retryJob?.cancel()
        serverRemovalJobs.values.forEach { it.cancel() }
        serverRemovalJobs.clear()

        tearDownSession("activity destroyed")
        activityScope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "WindowStreamMain"
        const val PREFERENCES_NAME = "windowstream_viewer_preferences"
        const val KEY_LAST_MANUAL_ENDPOINT = "last_manual_endpoint"
        const val MULTIPLEX_EMISSION_CAPACITY = 256
        const val CLOSE_UNDO_TIMEOUT_MS = 5000L
    }
}
