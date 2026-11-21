using System.Net;
using WindowStream.Core.Encode;
using WindowStream.Core.Hosting;
using WindowStream.Core.Protocol;
using WindowStream.Core.Session.Input;

namespace WindowStream.Core.Session;

/// <summary>
/// v2 coordinator control server. One viewer at a time multiplexes any number
/// of streams (subject to <see cref="CoordinatorOptions.MaximumConcurrentStreams"/>)
/// over a single TCP connection. The coordinator delegates encoder lifecycles to
/// the supplied <see cref="WorkerSupervisor"/>, focus to <see cref="Input.FocusRelay"/>,
/// and key injection to the caller-supplied action.
/// </summary>
public sealed partial class CoordinatorControlServer : IAsyncDisposable
{
    readonly CoordinatorOptions _options;
    readonly ITcpConnectionAcceptor _tcpAcceptor;
    readonly WorkerSupervisor _supervisor;
    readonly Func<WindowDescriptor[]> _getCurrentWindows;
    readonly Func<ulong, long?> _resolveWindowIdToHwnd;
    readonly Func<ulong, EncoderOptions?> _resolveWindowIdToEncoderOptions;
    readonly Func<int> _getUdpPort;
    readonly Func<int, WorkerCommandTag, Task> _sendWorkerCommand;
    readonly FocusRelay _focusRelay;
    readonly Action<int, KeyEventMessage> _injectKeyForStream;
    readonly Action<int, MouseEventMessage> _injectMouseForStream;
    readonly TimeProvider _timeProvider;

    readonly object _stateLock = new object();
    readonly Dictionary<int, ulong> _streamIdToWindowId = new Dictionary<int, ulong>();
    CancellationTokenSource? _lifecycleCancellation;
    IControlChannel? _activeChannel;
    IPEndPoint? _activeViewerEndpoint;
    bool _disposed;

    public event EventHandler<ViewerConnectedEventArguments>? ViewerConnected;

    public event EventHandler<ViewerDisconnectedEventArguments>? ViewerDisconnected;

    public int TcpPort => _tcpAcceptor.LocalPort;

    internal bool HasActiveChannel
    {
        get
        {
            lock (_stateLock)
            {
                return _activeChannel is not null;
            }
        }
    }

    public IPEndPoint? ActiveViewerEndpoint
    {
        get
        {
            lock (_stateLock)
            {
                return _activeViewerEndpoint;
            }
        }
    }

    public CoordinatorControlServer(
        CoordinatorOptions options,
        ITcpConnectionAcceptor tcpAcceptor,
        WorkerSupervisor supervisor,
        CoordinatorWindowCallbacks windowCallbacks,
        CoordinatorViewerActions viewerActions,
        TimeProvider timeProvider)
    {
        ArgumentNullException.ThrowIfNull(windowCallbacks);
        ArgumentNullException.ThrowIfNull(viewerActions);
        _options = options ?? throw new ArgumentNullException(nameof(options));
        _tcpAcceptor = tcpAcceptor ?? throw new ArgumentNullException(nameof(tcpAcceptor));
        _supervisor = supervisor ?? throw new ArgumentNullException(nameof(supervisor));
        _getCurrentWindows = windowCallbacks.GetCurrentWindows ?? throw new ArgumentNullException(nameof(windowCallbacks));
        _resolveWindowIdToHwnd = windowCallbacks.ResolveWindowIdToHwnd ?? throw new ArgumentNullException(nameof(windowCallbacks));
        _resolveWindowIdToEncoderOptions = windowCallbacks.ResolveWindowIdToEncoderOptions ?? throw new ArgumentNullException(nameof(windowCallbacks));
        _getUdpPort = windowCallbacks.GetUdpPort ?? throw new ArgumentNullException(nameof(windowCallbacks));
        _sendWorkerCommand = viewerActions.SendWorkerCommand ?? throw new ArgumentNullException(nameof(viewerActions));
        _focusRelay = viewerActions.FocusRelay ?? throw new ArgumentNullException(nameof(viewerActions));
        _injectKeyForStream = viewerActions.InjectKeyForStream ?? throw new ArgumentNullException(nameof(viewerActions));
        _injectMouseForStream = viewerActions.InjectMouseForStream ?? throw new ArgumentNullException(nameof(viewerActions));
        _timeProvider = timeProvider ?? throw new ArgumentNullException(nameof(timeProvider));

        _supervisor.StreamEnded += OnStreamEnded;
    }

    public Task RunAsync(int requestedTcpPort, CancellationToken cancellationToken)
    {
        _lifecycleCancellation = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        _tcpAcceptor.StartListening(requestedTcpPort);
        return RunAcceptLoopAsync(_lifecycleCancellation.Token);
    }

    async Task RunAcceptLoopAsync(CancellationToken cancellationToken)
    {
        try
        {
            while (!cancellationToken.IsCancellationRequested)
            {
                var channel = await _tcpAcceptor.AcceptAsync(cancellationToken).ConfigureAwait(false);

                bool busy;
                lock (_stateLock)
                {
                    busy = _activeChannel is not null;
                    if (!busy)
                    {
                        _activeChannel = channel;
                    }
                }

                if (busy)
                {
                    await SendViewerBusyAndCloseAsync(channel, cancellationToken).ConfigureAwait(false);
                    continue;
                }

                _ = ServeViewerAsync(channel, cancellationToken).ContinueWith(faulted =>
                {
                    if (faulted.Exception is not null)
                    {
                        Console.Error.WriteLine($"[serve] ServeViewerAsync faulted: {faulted.Exception}");
                    }
                }, CancellationToken.None, TaskContinuationOptions.OnlyOnFaulted, TaskScheduler.Default);
            }
        }
        catch (OperationCanceledException)
        {
            // Lifecycle cancelled - normal shutdown.
        }
    }

    static async Task SendViewerBusyAndCloseAsync(IControlChannel channel, CancellationToken cancellationToken)
    {
        try
        {
            using var shortTimeout = new CancellationTokenSource(TimeSpan.FromSeconds(2));
            using var linked = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken, shortTimeout.Token);
            await channel.SendAsync(
                new ErrorMessage(ProtocolErrorCode.ViewerBusy, "a viewer is already connected"),
                linked.Token).ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            // Best effort.
        }
        finally
        {
            await channel.DisposeAsync().ConfigureAwait(false);
        }
    }

    async Task ServeViewerAsync(IControlChannel channel, CancellationToken cancellationToken)
    {
        try
        {
            var firstMessage = await channel.ReceiveAsync(cancellationToken).ConfigureAwait(false);
            if (firstMessage is not HelloMessage)
            {
                await channel.SendAsync(
                    new ErrorMessage(ProtocolErrorCode.MalformedMessage, "expected HELLO"),
                    cancellationToken).ConfigureAwait(false);
                return;
            }

            await channel.SendAsync(
                new ServerHelloMessage(
                    ServerVersion: _options.ServerVersion,
                    UdpPort: _getUdpPort(),
                    Windows: _getCurrentWindows()),
                cancellationToken).ConfigureAwait(false);

            using var viewerCancellation = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
            var heartbeatTask = RunHeartbeatAsync(channel, viewerCancellation.Token);

            try
            {
                await RunViewerReceiveLoopAsync(channel, viewerCancellation.Token).ConfigureAwait(false);
            }
            finally
            {
                await viewerCancellation.CancelAsync().ConfigureAwait(false);
                try
                {
                    await heartbeatTask.ConfigureAwait(false);
                }
                catch (OperationCanceledException)
                {
                    // Normal shutdown - heartbeat is cancelled when viewer disconnects.
                }
            }
        }
        catch (OperationCanceledException)
        {
            // Viewer or lifecycle cancelled.
        }
        catch (EndOfStreamException)
        {
            // Viewer disconnected.
        }
        finally
        {
            await StopViewerStreamsAsync().ConfigureAwait(false);

            IPEndPoint? disconnectedEndpoint;
            lock (_stateLock)
            {
                disconnectedEndpoint = _activeViewerEndpoint;
                _activeViewerEndpoint = null;
                _activeChannel = null;
            }
            if (disconnectedEndpoint is not null)
            {
                ViewerDisconnected?.Invoke(this, new ViewerDisconnectedEventArguments(disconnectedEndpoint.ToString()));
            }
            await channel.DisposeAsync().ConfigureAwait(false);
        }
    }

    async Task StopViewerStreamsAsync()
    {
        int[] streamIds;
        lock (_stateLock)
        {
            streamIds = _streamIdToWindowId.Keys.ToArray();
        }

        foreach (var streamId in streamIds)
        {
            await _supervisor.StopStreamAsync(
                streamId,
                StreamStoppedReason.ViewerDisconnected).ConfigureAwait(false);
        }
    }

    async Task RunHeartbeatAsync(IControlChannel channel, CancellationToken cancellationToken)
    {
        var interval = TimeSpan.FromMilliseconds(_options.HeartbeatIntervalMilliseconds);
        var timeout = TimeSpan.FromMilliseconds(_options.HeartbeatTimeoutMilliseconds);
        using var timer = new PeriodicTimer(interval, _timeProvider);
        try
        {
            while (await timer.WaitForNextTickAsync(cancellationToken).ConfigureAwait(false))
            {
                await channel.SendAsync(HeartbeatMessage.Instance, cancellationToken).ConfigureAwait(false);
                if (_timeProvider.GetUtcNow() - channel.LastHeartbeatReceived > timeout)
                {
                    await channel.DisposeAsync().ConfigureAwait(false);
                    return;
                }
            }
        }
        catch (OperationCanceledException)
        {
            // Heartbeat loop cancelled.
        }
    }

    public async ValueTask DisposeAsync()
    {
        if (_disposed) return;
        _disposed = true;

        _supervisor.StreamEnded -= OnStreamEnded;

        if (_lifecycleCancellation is not null) await _lifecycleCancellation.CancelAsync().ConfigureAwait(false);

        IControlChannel? channelToClose;
        lock (_stateLock)
        {
            channelToClose = _activeChannel;
            _activeChannel = null;
            _activeViewerEndpoint = null;
        }
        if (channelToClose is not null)
        {
            await channelToClose.DisposeAsync().ConfigureAwait(false);
        }

        await _tcpAcceptor.DisposeAsync().ConfigureAwait(false);
        _lifecycleCancellation?.Dispose();
    }
}
