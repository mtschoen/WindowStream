using WindowStream.Core.Capture.Detection;
using WindowStream.Core.Hosting;
using WindowStream.Core.Protocol;

namespace WindowStream.Core.Session;

// Server-initiated notifications to the active viewer channel (window changes, stream state).
public sealed partial class CoordinatorControlServer
{
    void OnStreamEnded(object? sender, StreamEndedEventArguments eventArguments)
    {
        IControlChannel? channel;
        lock (_stateLock)
        {
            _streamIdToWindowId.Remove(eventArguments.StreamId);
            channel = _activeChannel;
        }
        if (channel is null)
        {
            return;
        }
        _ = SendOnActiveChannelAsync(
            channel,
            new StreamStoppedMessage(eventArguments.StreamId, eventArguments.Reason));
    }

    public void NotifyWindowAppeared(WindowDescriptor window)
    {
        var channel = SnapshotActiveChannel();
        if (channel is null)
        {
            return;
        }
        _ = SendOnActiveChannelAsync(channel, new WindowAddedMessage(window));
    }

    public void NotifyWindowDisappeared(ulong windowId)
    {
        var channel = SnapshotActiveChannel();
        if (channel is null)
        {
            return;
        }
        _ = SendOnActiveChannelAsync(channel, new WindowRemovedMessage(windowId));
    }

    public void NotifyWindowChanged(ulong windowId, string? newTitle, int? newWidthPixels, int? newHeightPixels)
    {
        var channel = SnapshotActiveChannel();
        if (channel is null)
        {
            return;
        }
        _ = SendOnActiveChannelAsync(
            channel,
            new WindowUpdatedMessage(windowId, newTitle, newWidthPixels, newHeightPixels));
    }

    public void NotifyStreamStalled(int streamId, StallCause cause)
    {
        var channel = SnapshotActiveChannel();
        if (channel is null)
        {
            return;
        }
        _ = SendOnActiveChannelAsync(channel, new StreamStalledMessage(streamId, cause));
    }

    public void NotifyStreamResumed(int streamId)
    {
        var channel = SnapshotActiveChannel();
        if (channel is null)
        {
            return;
        }
        _ = SendOnActiveChannelAsync(channel, new StreamResumedMessage(streamId));
    }

    IControlChannel? SnapshotActiveChannel()
    {
        lock (_stateLock)
        {
            return _activeChannel;
        }
    }

    async Task SendOnActiveChannelAsync(IControlChannel channel, ControlMessage message)
    {
        var token = _lifecycleCancellation?.Token ?? CancellationToken.None;
        try
        {
            await channel.SendAsync(message, token).ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            // Shutdown raced the send.
        }
        catch (EndOfStreamException)
        {
            // Viewer disconnected mid-send.
        }
    }
}
