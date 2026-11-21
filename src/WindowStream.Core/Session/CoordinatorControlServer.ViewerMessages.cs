using System.Net;
using WindowStream.Core.Hosting;
using WindowStream.Core.Protocol;

namespace WindowStream.Core.Session;

// Viewer message dispatch: the receive loop and the handlers for open-stream and focus requests.
public sealed partial class CoordinatorControlServer
{
    async Task RunViewerReceiveLoopAsync(IControlChannel channel, CancellationToken cancellationToken)
    {
        while (!cancellationToken.IsCancellationRequested)
        {
            var message = await channel.ReceiveAsync(cancellationToken).ConfigureAwait(false);
            switch (message)
            {
                case ListWindowsMessage:
                    await channel.SendAsync(
                        new WindowSnapshotMessage(_getCurrentWindows()),
                        cancellationToken).ConfigureAwait(false);
                    break;
                case ViewerReadyMessage viewerReady:
                    var viewerAddress = channel.RemoteIpAddress;
                    if (viewerAddress is not null)
                    {
                        var endpoint = new IPEndPoint(viewerAddress, viewerReady.ViewerUdpPort);
                        lock (_stateLock)
                        {
                            _activeViewerEndpoint = endpoint;
                        }
                        ViewerConnected?.Invoke(this, new ViewerConnectedEventArguments(endpoint.ToString()));
                    }
                    break;
                case OpenStreamMessage openStream:
                    await HandleOpenStreamAsync(channel, openStream, cancellationToken).ConfigureAwait(false);
                    break;
                case CloseStreamMessage closeStream:
                    await _supervisor.StopStreamAsync(closeStream.StreamId).ConfigureAwait(false);
                    break;
                case PauseStreamMessage pauseStream:
                    await _sendWorkerCommand(pauseStream.StreamId, WorkerCommandTag.Pause).ConfigureAwait(false);
                    break;
                case ResumeStreamMessage resumeStream:
                    await _sendWorkerCommand(resumeStream.StreamId, WorkerCommandTag.Resume).ConfigureAwait(false);
                    break;
                case RequestKeyframeMessage requestKeyframe:
                    await _sendWorkerCommand(requestKeyframe.StreamId, WorkerCommandTag.RequestKeyframe).ConfigureAwait(false);
                    break;
                case FocusWindowMessage focusWindow:
                    HandleFocusWindow(focusWindow);
                    break;
                case KeyEventMessage keyEvent:
                    _injectKeyForStream(keyEvent.StreamId, keyEvent);
                    break;
                case MouseEventMessage mouseEvent:
                    _injectMouseForStream(mouseEvent.StreamId, mouseEvent);
                    break;
                case HeartbeatMessage:
                    channel.NotifyHeartbeatReceived();
                    break;
            }
        }
    }

    async Task HandleOpenStreamAsync(
        IControlChannel channel,
        OpenStreamMessage openStream,
        CancellationToken cancellationToken)
    {
        await Console.Error.WriteLineAsync($"[openstream] handling windowId={openStream.WindowId}").ConfigureAwait(false);
        var hwnd = _resolveWindowIdToHwnd(openStream.WindowId);
        if (hwnd is null)
        {
            await Console.Error.WriteLineAsync($"[openstream] hwnd resolution returned null for windowId={openStream.WindowId}").ConfigureAwait(false);
            await channel.SendAsync(
                new ErrorMessage(
                    ProtocolErrorCode.WindowNotFound,
                    $"window {openStream.WindowId} not found"),
                cancellationToken).ConfigureAwait(false);
            return;
        }

        await Console.Error.WriteLineAsync($"[openstream] resolved windowId={openStream.WindowId} -> hwnd={hwnd.Value}; resolving encoder options").ConfigureAwait(false);
        var encoderOptions = _resolveWindowIdToEncoderOptions(openStream.WindowId);
        if (encoderOptions is null)
        {
            await Console.Error.WriteLineAsync($"[openstream] encoder options NULL for windowId={openStream.WindowId} hwnd={hwnd.Value}").ConfigureAwait(false);
            await channel.SendAsync(
                new ErrorMessage(
                    ProtocolErrorCode.WindowNotFound,
                    $"window {openStream.WindowId} encoder options unavailable"),
                cancellationToken).ConfigureAwait(false);
            return;
        }

        await Console.Error.WriteLineAsync($"[openstream] encoder options resolved; calling supervisor.StartStreamAsync (hwnd={hwnd.Value})").ConfigureAwait(false);
        StreamHandle handle;
        try
        {
            handle = await _supervisor.StartStreamAsync(
                openStream.WindowId, hwnd.Value, encoderOptions, cancellationToken).ConfigureAwait(false);
        }
        catch (EncoderCapacityException exception)
        {
            await Console.Error.WriteLineAsync($"[openstream] encoder capacity exception: {exception.Message}").ConfigureAwait(false);
            await channel.SendAsync(
                new ErrorMessage(ProtocolErrorCode.EncoderCapacity, exception.Message),
                cancellationToken).ConfigureAwait(false);
            return;
        }
        await Console.Error.WriteLineAsync($"[openstream] supervisor returned handle; sending StreamStarted (streamId={handle.StreamId})").ConfigureAwait(false);

        lock (_stateLock)
        {
            _streamIdToWindowId[handle.StreamId] = openStream.WindowId;
        }

        await channel.SendAsync(
            new StreamStartedMessage(
                StreamId: handle.StreamId,
                WindowId: openStream.WindowId,
                Codec: "h264",
                Width: encoderOptions.WidthPixels,
                Height: encoderOptions.HeightPixels,
                FramesPerSecond: encoderOptions.FramesPerSecond),
            cancellationToken).ConfigureAwait(false);
    }

    void HandleFocusWindow(FocusWindowMessage focusWindow)
    {
        ulong windowId;
        lock (_stateLock)
        {
            if (!_streamIdToWindowId.TryGetValue(focusWindow.StreamId, out windowId))
            {
                return;
            }
        }

        var hwnd = _resolveWindowIdToHwnd(windowId);
        if (hwnd is null)
        {
            return;
        }

        _focusRelay.BringToForeground(hwnd.Value);
    }
}
