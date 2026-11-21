#if WINDOWS
using System.Collections.Concurrent;
using System.Diagnostics;
using System.Diagnostics.CodeAnalysis;
using System.Net;
using System.Threading.Channels;
using WindowStream.Core.Capture.Windows;
using WindowStream.Core.Discovery;
using WindowStream.Core.Encode;
using WindowStream.Core.Observability;
using WindowStream.Core.Protocol;
using WindowStream.Core.Session;
using WindowStream.Core.Session.Adapters;
using WindowStream.Core.Session.Input;

namespace WindowStream.Core.Hosting;

/// <summary>
/// Production wiring for the v2 coordinator. Composes
/// <see cref="WindowEnumerator"/>, <see cref="WindowIdentityRegistry"/>,
/// <see cref="WorkerSupervisor"/>, <see cref="StreamRouter"/>,
/// <see cref="LoadShedder"/>, <see cref="FocusRelay"/>, the
/// <see cref="CoordinatorControlServer"/>, and the UDP fragmenter into a
/// single launch-and-serve entry point. Replaces the v1 SessionHost wiring.
/// </summary>
[ExcludeFromCodeCoverage(Justification = "Production composition; exercised by Phase 4 integration tests.")]
public sealed class CoordinatorLauncher : ISessionHostLauncher
{
    readonly int _tcpPort;
    readonly Diagnostics _diagnostics;

    public CoordinatorLauncher(int tcpPort, Diagnostics diagnostics)
    {
        _tcpPort = tcpPort;
        _diagnostics = diagnostics ?? throw new ArgumentNullException(nameof(diagnostics));
    }

    public async Task LaunchAsync(CancellationToken cancellationToken)
    {
        var captureSource = new WgcCaptureSource();
        var registry = new WindowIdentityRegistry();

        ConcurrentDictionary<ulong, long> windowIdToHwnd = new();
        ConcurrentDictionary<ulong, WindowDescriptor> windowIdToDescriptor = new();
        ConcurrentDictionary<int, ulong> streamIdToWindowId = new();

        await using var supervisor = new WorkerSupervisor(
            CreateWorkerLauncher(), maximumConcurrentStreams: 8);

        var routerOutput = Channel.CreateUnbounded<TaggedChunk>();
        var shedderOutput = Channel.CreateBounded<TaggedChunk>(
            new BoundedChannelOptions(64) { FullMode = BoundedChannelFullMode.DropOldest });
        var shedder = new LoadShedder(routerOutput, shedderOutput, perStreamMaximumQueueDepth: 8);

        await using var udpSender = new UdpVideoSenderAdapter();
        await udpSender.BindAsync(new IPEndPoint(IPAddress.Any, 0), cancellationToken)
            .ConfigureAwait(false);

        var focusRelay = new FocusRelay(new ForegroundWindowApi());

        Func<ulong, long?> resolveHwnd = windowId =>
            windowIdToHwnd.TryGetValue(windowId, out var handle) ? handle : null;

        Func<ulong, EncoderOptions?> resolveEncoderOptions = windowId =>
            ResolveEncoderOptionsFromDescriptor(windowId, windowIdToDescriptor);

        // udpSender/supervisor are await-using disposables shared with these control-server
        // delegates (and the Task.Run loops below); all run during the server's active phase
        // and are disposed only after the loops drain at scope exit. The analyzer cannot
        // prove this; per feedback_inspections_refactor_over_suppress (sanctioned Task.Run case).
        // ReSharper disable AccessToDisposedClosure
        // The control server disposes the acceptor too; the adapter's dispose is idempotent, and
        // this outer declaration still releases it if the control server's teardown throws before reaching it.
        await using var tcpAcceptor = new TcpConnectionAcceptorAdapter(TimeProvider.System);
        await using var controlServer = new CoordinatorControlServer(
            options: CreateCoordinatorOptions(),
            tcpAcceptor: tcpAcceptor,
            supervisor: supervisor,
            windowCallbacks: new CoordinatorWindowCallbacks(
                GetCurrentWindows: () => windowIdToDescriptor.Values.ToArray(),
                ResolveWindowIdToHwnd: resolveHwnd,
                ResolveWindowIdToEncoderOptions: resolveEncoderOptions,
                GetUdpPort: () => udpSender.LocalPort),
            viewerActions: CreateViewerActions(
                supervisor, focusRelay, streamIdToWindowId, resolveHwnd, cancellationToken),
            timeProvider: TimeProvider.System);

        var router = CreateStreamRouter(routerOutput, controlServer);

        AttachSupervisorHandlers(supervisor, router, streamIdToWindowId, cancellationToken);
        AttachViewerHandlers(controlServer);

        // Spin up loops: load shedder, fragmenter+UDP sender, window enumerator, watchdog ticker.
        var (shedderLoop, fragmenterLoop) = StartSendLoops(
            shedder, shedderOutput, udpSender, controlServer, cancellationToken);

        var enumerationLoop = Task.Run(
            () => CoordinatorWindowEnumerationLoop.RunAsync(
                captureSource, registry, controlServer,
                new WindowCatalogue(windowIdToHwnd, windowIdToDescriptor),
                _diagnostics, cancellationToken),
            cancellationToken);
        var watchdogLoop = Task.Run(() => RunWatchdogLoopAsync(router, cancellationToken), cancellationToken);
        // ReSharper restore AccessToDisposedClosure

        // mDNS advertise — instance name = MachineName, version=2 per spec.
        var advertisementOptions = CreateAdvertisementOptions();
#pragma warning disable CA2000 // ownership of MakaretuMulticastServiceHost transfers to ServerAdvertiser which is await-using
        await using var advertiser = new ServerAdvertiser(new MakaretuMulticastServiceHost());
#pragma warning restore CA2000

        var controlServerTask = controlServer.RunAsync(_tcpPort, cancellationToken);
        // The acceptor is bound after RunAsync triggers StartListening — wait one
        // turn for that to settle, then read the assigned port.
        // (RunAsync calls tcpAcceptor.StartListening synchronously before its
        // async accept loop, so TcpPort is valid immediately.)
        await advertiser.StartAsync(advertisementOptions, controlServer.TcpPort, cancellationToken)
            .ConfigureAwait(false);

        _diagnostics.Report(new PipelineEvent.Listening(controlServer.TcpPort, udpSender.LocalPort));

        await AwaitShutdownAsync(
            controlServerTask, shedderLoop, fragmenterLoop, enumerationLoop, watchdogLoop)
            .ConfigureAwait(false);
    }

    static WorkerProcessLauncher CreateWorkerLauncher()
    {
        var executablePath = Process.GetCurrentProcess().MainModule?.FileName
                             ?? throw new InvalidOperationException("could not determine current executable path");
        return new WorkerProcessLauncher(executablePath);
    }

    static CoordinatorOptions CreateCoordinatorOptions() => new CoordinatorOptions(
        HeartbeatIntervalMilliseconds: 2000,
        HeartbeatTimeoutMilliseconds: 10000,
        ServerVersion: 2,
        MaximumConcurrentStreams: 8);

    static AdvertisementOptions CreateAdvertisementOptions() => new AdvertisementOptions(
        Hostname: Environment.MachineName,
        ProtocolMajorVersion: 2,
        ProtocolRevision: 0);

    // Spin up the load shedder and the fragmenter+UDP sender loops.
    (Task ShedderLoop, Task FragmenterLoop) StartSendLoops(
        LoadShedder shedder,
        Channel<TaggedChunk> shedderOutput,
        UdpVideoSenderAdapter udpSender,
        CoordinatorControlServer controlServer,
        CancellationToken cancellationToken)
    {
        var fragmenterSendLoop = new FragmenterSendLoop(
            shedderOutput.Reader, udpSender, () => controlServer.ActiveViewerEndpoint, _diagnostics);
        var shedderLoop = Task.Run(() => shedder.RunAsync(cancellationToken), cancellationToken);
        var fragmenterLoop = Task.Run(
            () => fragmenterSendLoop.RunAsync(cancellationToken),
            cancellationToken);

        // Both loops carry every stream's bytes; an early exit is silent otherwise.
        // CA2025: the observer only reads the completed loop's status, it does not touch the
        // disposables the loop closed over, and both loops are drained before scope exit.
#pragma warning disable CA2025
        _ = SendLoopObserver.Observe(shedderLoop, "shedder", _diagnostics, cancellationToken);
        _ = SendLoopObserver.Observe(fragmenterLoop, "fragmenter", _diagnostics, cancellationToken);
#pragma warning restore CA2025
        return (shedderLoop, fragmenterLoop);
    }

    // Wait for the control server to stop, then drain the background loops so cancellation
    // propagates cleanly.
    static async Task AwaitShutdownAsync(Task controlServerTask, params Task[] backgroundLoops)
    {
        await DrainAsync(controlServerTask).ConfigureAwait(false);
        foreach (var loop in backgroundLoops)
        {
            await DrainAsync(loop).ConfigureAwait(false);
        }
    }

    static CoordinatorViewerActions CreateViewerActions(
        WorkerSupervisor supervisor,
        FocusRelay focusRelay,
        ConcurrentDictionary<int, ulong> streamIdToWindowId,
        Func<ulong, long?> resolveHwnd,
        CancellationToken cancellationToken)
    {
        // supervisor is an await-using disposable in LaunchAsync that outlives these delegates.
        // ReSharper disable AccessToDisposedClosure
        return new CoordinatorViewerActions(
            SendWorkerCommand: async (streamId, tag) =>
            {
                var pipe = supervisor.GetPipe(streamId);
                if (pipe is not null)
                {
                    await WorkerChunkPipe.WriteCommandAsync(
                        pipe, new WorkerCommandFrame(tag), cancellationToken).ConfigureAwait(false);
                }
            },
            FocusRelay: focusRelay,
            InjectKeyForStream: (streamId, message) =>
            {
                BringStreamWindowToForeground(streamId, streamIdToWindowId, resolveHwnd, focusRelay);
                Win32InputInjector.InjectKey(message.KeyCode, message.IsUnicode, message.IsDown);
            },
            InjectMouseForStream: (streamId, message) =>
            {
                BringStreamWindowToForeground(streamId, streamIdToWindowId, resolveHwnd, focusRelay);
                // Convert normalized [0,1] coordinates to Win32 absolute [0, 65535].
                var absoluteX = (int)(message.NormalizedX * 65535);
                var absoluteY = (int)(message.NormalizedY * 65535);
                Win32InputInjector.InjectMouse(absoluteX, absoluteY, message.EventType, message.ButtonFlags, message.ScrollDelta);
            });
        // ReSharper restore AccessToDisposedClosure
    }

    static void BringStreamWindowToForeground(
        int streamId,
        ConcurrentDictionary<int, ulong> streamIdToWindowId,
        Func<ulong, long?> resolveHwnd,
        FocusRelay focusRelay)
    {
        if (streamIdToWindowId.TryGetValue(streamId, out var windowId))
        {
            var hwnd = resolveHwnd(windowId);
            if (hwnd is not null)
            {
                focusRelay.BringToForeground(hwnd.Value);
            }
        }
    }

    StreamRouter CreateStreamRouter(
        Channel<TaggedChunk> routerOutput,
        CoordinatorControlServer controlServer)
    {
        return new StreamRouter(
            routerOutput,
            onStatus: (streamId, status) =>
            {
                switch (status.Kind)
                {
                    case WorkerStatusKind.SourceStalled:
                        _diagnostics.Report(new PipelineEvent.SourceStalled(streamId, status.Cause, status.ElapsedMilliseconds));
                        controlServer.NotifyStreamStalled(streamId, status.Cause);
                        break;
                    case WorkerStatusKind.SourceResumed:
                        _diagnostics.Report(new PipelineEvent.SourceResumed(streamId, status.ElapsedMilliseconds));
                        controlServer.NotifyStreamResumed(streamId);
                        break;
                    case WorkerStatusKind.CaptureError:
                        _diagnostics.Report(new PipelineEvent.CaptureErrorReported(streamId, status.Message));
                        break;
                    case WorkerStatusKind.EncodeError:
                        _diagnostics.Report(new PipelineEvent.EncodeErrorReported(streamId, status.Message));
                        break;
                }
            },
            onWatchdogStalled: (streamId, cause) =>
            {
                _diagnostics.Report(new PipelineEvent.SourceStalled(streamId, cause, 0));
                controlServer.NotifyStreamStalled(streamId, cause);
            },
            onWatchdogResumed: (streamId, stalledForMilliseconds) =>
            {
                _diagnostics.Report(new PipelineEvent.SourceResumed(streamId, stalledForMilliseconds));
                controlServer.NotifyStreamResumed(streamId);
            },
            timeProvider: TimeProvider.System);
    }

    // Hook supervisor stream lifecycle for routing and diagnostics.
    void AttachSupervisorHandlers(
        WorkerSupervisor supervisor,
        StreamRouter router,
        ConcurrentDictionary<int, ulong> streamIdToWindowId,
        CancellationToken cancellationToken)
    {
        supervisor.StreamStarted += (sender, arguments) =>
        {
            streamIdToWindowId[arguments.StreamId] = arguments.WindowId;
            _ = router.ReadFromPipeAsync(arguments.StreamId, arguments.Pipe, cancellationToken);
            _diagnostics.Report(new PipelineEvent.WorkerSpawned(arguments.StreamId, arguments.WorkerProcessId));
        };
        supervisor.StreamEnded += (_, arguments) =>
        {
            streamIdToWindowId.TryRemove(arguments.StreamId, out var _);
            _diagnostics.Report(new PipelineEvent.StreamStopped(arguments.StreamId, arguments.Reason.ToString()));
        };
    }

    // Subscribe to viewer connect/disconnect events from the control server.
    void AttachViewerHandlers(CoordinatorControlServer controlServer)
    {
        controlServer.ViewerConnected += (_, arguments) =>
        {
            _diagnostics.Report(new PipelineEvent.ViewerAccepted(arguments.Endpoint));
        };
        controlServer.ViewerDisconnected += (_, arguments) =>
        {
            _diagnostics.Report(new PipelineEvent.ViewerDisconnected(arguments.Endpoint, arguments.Reason));
        };
    }

    static async Task RunWatchdogLoopAsync(StreamRouter router, CancellationToken cancellationToken)
    {
        using var timer = new PeriodicTimer(TimeSpan.FromMilliseconds(500));
        try
        {
            while (await timer.WaitForNextTickAsync(cancellationToken).ConfigureAwait(false))
            {
                router.EvaluateWatchdogs();
            }
        }
        catch (OperationCanceledException)
        {
            // Normal shutdown - cancellation is the expected exit path for this loop.
        }
    }

    static async Task DrainAsync(Task loop)
    {
        try
        {
            await loop.ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            // Normal shutdown.
        }
    }

    /// <summary>
    /// Fast path: use the dimensions already known from window enumeration instead of
    /// doing a WGC capture probe. A probe-based approach blocks the control server's TCP
    /// reader thread for up to 5 seconds per window, causing OPEN_STREAM requests to pile
    /// up and hang the viewer.
    /// </summary>
    static EncoderOptions? ResolveEncoderOptionsFromDescriptor(
        ulong windowId,
        ConcurrentDictionary<ulong, WindowDescriptor> windowIdToDescriptor)
    {
        if (!windowIdToDescriptor.TryGetValue(windowId, out var descriptor))
        {
            return null;
        }

        // NV12 requires even dimensions — round DOWN.
        var physicalWidth = descriptor.PhysicalWidth - (descriptor.PhysicalWidth % 2);
        var physicalHeight = descriptor.PhysicalHeight - (descriptor.PhysicalHeight % 2);
        if (physicalWidth <= 0 || physicalHeight <= 0)
        {
            return null;
        }

        var environmentSettings = EncoderEnvironmentSettings.Load(
            Environment.GetEnvironmentVariable);
        var framesPerSecond = environmentSettings.FramesPerSecond;
        var bitrateBitsPerSecond = 6_000_000 * framesPerSecond / 30;

        return new EncoderOptions(
            widthPixels: physicalWidth,
            heightPixels: physicalHeight,
            framesPerSecond: framesPerSecond,
            bitrateBitsPerSecond: bitrateBitsPerSecond,
            groupOfPicturesLength: environmentSettings.GroupOfPicturesLength,
            safetyKeyframeIntervalSeconds: 1);
    }
}
#endif
