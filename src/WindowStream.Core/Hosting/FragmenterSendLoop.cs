using System.Net;
using System.Net.Sockets;
using System.Threading.Channels;
using WindowStream.Core.Observability;
using WindowStream.Core.Session;
using WindowStream.Core.Transport;

namespace WindowStream.Core.Hosting;

/// <summary>
/// Drains shed chunks, fragments each into wire packets, and sends them to the active
/// viewer. A send failure never ends the loop: Windows raises WSAECONNRESET on a UDP
/// socket whose earlier datagram drew an ICMP port-unreachable reply, and letting that
/// escape blacked out every stream for the lifetime of the process (issue #41). A chunk
/// the fragmenter refuses is dropped and reported the same way, for the same reason
/// (issue #46). Cancellation is the only exit path.
/// </summary>
public sealed class FragmenterSendLoop
{
    readonly ChannelReader<TaggedChunk> _chunkReader;
    readonly IVideoPacketSender _packetSender;
    readonly Func<IPEndPoint?> _resolveDestination;
    readonly Diagnostics _diagnostics;

    int _sequence;
    bool _sendFailureReported;

    public FragmenterSendLoop(
        ChannelReader<TaggedChunk> chunkReader,
        IVideoPacketSender packetSender,
        Func<IPEndPoint?> resolveDestination,
        Diagnostics diagnostics)
    {
        ArgumentNullException.ThrowIfNull(chunkReader);
        ArgumentNullException.ThrowIfNull(packetSender);
        ArgumentNullException.ThrowIfNull(resolveDestination);
        ArgumentNullException.ThrowIfNull(diagnostics);

        _chunkReader = chunkReader;
        _packetSender = packetSender;
        _resolveDestination = resolveDestination;
        _diagnostics = diagnostics;
    }

    public async Task RunAsync(CancellationToken cancellationToken)
    {
        try
        {
            await foreach (var chunk in _chunkReader.ReadAllAsync(cancellationToken).ConfigureAwait(false))
            {
                var destination = _resolveDestination();
                if (destination is null)
                {
                    continue;
                }

                var currentSequence = Interlocked.Increment(ref _sequence) - 1;
                await SendOneChunkAsync(chunk, currentSequence, destination, cancellationToken)
                    .ConfigureAwait(false);
            }
        }
        catch (OperationCanceledException)
        {
            // Normal shutdown - cancellation is the only exit path for this loop.
        }
    }

    async Task SendOneChunkAsync(
        TaggedChunk chunk,
        int sequence,
        IPEndPoint destination,
        CancellationToken cancellationToken)
    {
        var nalUnit = chunk.Frame.Payload;
        IEnumerable<FragmentedPacket> packets;
        try
        {
            packets = NalFragmenter.Fragment(
                streamId: chunk.StreamId,
                sequence: sequence,
                presentationTimestampMicroseconds: (long)chunk.Frame.PresentationTimestampMicroseconds,
                isIdrFrame: chunk.Frame.IsKeyframe,
                nalUnit: nalUnit);
        }
        catch (ArgumentException argumentException)
        {
            _diagnostics.Report(
                new PipelineEvent.FrameDropped(chunk.StreamId, nalUnit.Length, argumentException.Message));
            return;
        }

        foreach (var packet in packets)
        {
            await SendOnePacketAsync(chunk.StreamId, packet, destination, cancellationToken)
                .ConfigureAwait(false);
        }
    }

    async Task SendOnePacketAsync(
        int streamId,
        FragmentedPacket packet,
        IPEndPoint destination,
        CancellationToken cancellationToken)
    {
        try
        {
            await _packetSender.SendPacketAsync(packet, destination, cancellationToken).ConfigureAwait(false);
            _sendFailureReported = false;
        }
        catch (SocketException socketException)
        {
            ReportSendFailure(streamId, (int)socketException.SocketErrorCode, socketException.Message);
        }
        catch (ObjectDisposedException disposedException)
        {
            ReportSendFailure(streamId, 0, disposedException.Message);
        }
    }

    void ReportSendFailure(int streamId, int socketErrorCode, string message)
    {
        if (_sendFailureReported)
        {
            return;
        }

        _sendFailureReported = true;
        _diagnostics.Report(new PipelineEvent.UdpSendFailed(streamId, socketErrorCode, message));
    }
}
