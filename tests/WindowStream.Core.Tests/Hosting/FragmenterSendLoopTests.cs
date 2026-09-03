using System.Net;
using System.Net.Sockets;
using System.Threading.Channels;
using Microsoft.Extensions.Logging;
using Moq;
using WindowStream.Core.Hosting;
using WindowStream.Core.Observability;
using WindowStream.Core.Session;
using WindowStream.Core.Transport;
using Xunit;

namespace WindowStream.Core.Tests.Hosting;

public sealed class FragmenterSendLoopTests
{
    static readonly IPEndPoint ViewerEndpoint = new IPEndPoint(IPAddress.Loopback, 51000);

    // Sends every packet through a caller-supplied verdict, so a single failure, a burst
    // of failures, and a recovery can each be scripted by attempt number.
    sealed class ScriptedPacketSender : IVideoPacketSender
    {
        readonly Func<int, Exception?> _failureForAttempt;

        public ScriptedPacketSender(Func<int, Exception?> failureForAttempt)
        {
            _failureForAttempt = failureForAttempt;
        }

        public int AttemptCount { get; private set; }

        public List<FragmentedPacket> DeliveredPackets { get; } = new List<FragmentedPacket>();

        public Task SendPacketAsync(FragmentedPacket packet, IPEndPoint destination, CancellationToken cancellationToken)
        {
            cancellationToken.ThrowIfCancellationRequested();
            AttemptCount++;
            var failure = _failureForAttempt(AttemptCount);
            if (failure is not null)
            {
                return Task.FromException(failure);
            }

            DeliveredPackets.Add(packet);
            return Task.CompletedTask;
        }
    }

    static TaggedChunk Chunk(int streamId, ulong presentationTimestampMicroseconds)
        => new TaggedChunk(
            streamId,
            new WorkerChunkFrame(presentationTimestampMicroseconds, IsKeyframe: false, Payload: new byte[] { 0x01, 0x02 }));

    static Diagnostics CreateDiagnostics(List<PipelineEvent> reportedEvents)
    {
        var loggerMock = new Mock<ILogger>();
        loggerMock.Setup(logger => logger.IsEnabled(It.IsAny<LogLevel>())).Returns(true);
        Diagnostics diagnostics = new(loggerMock.Object);
        diagnostics.Subscribe(reportedEvents.Add);
        return diagnostics;
    }

    // Completing the writer up front makes the run deterministic: the loop drains every
    // buffered chunk and then exits on channel completion, with no polling.
    static async Task DrainAsync(
        Channel<TaggedChunk> chunks,
        ScriptedPacketSender sender,
        Func<IPEndPoint?> resolveDestination,
        Diagnostics diagnostics)
    {
        chunks.Writer.Complete();
        FragmenterSendLoop loop = new(chunks.Reader, sender, resolveDestination, diagnostics);
        using CancellationTokenSource cancellation = new(TimeSpan.FromSeconds(10));
        await loop.RunAsync(cancellation.Token);
    }

    [Fact]
    public async Task SendsEveryChunkToTheActiveViewer()
    {
        var chunks = Channel.CreateUnbounded<TaggedChunk>();
        ScriptedPacketSender sender = new(_ => null);
        List<PipelineEvent> reportedEvents = new();

        await chunks.Writer.WriteAsync(Chunk(1, 100));
        await chunks.Writer.WriteAsync(Chunk(1, 200));
        await DrainAsync(chunks, sender, () => ViewerEndpoint, CreateDiagnostics(reportedEvents));

        Assert.Equal(2, sender.DeliveredPackets.Count);
        Assert.Equal(0u, sender.DeliveredPackets[0].Header.Sequence);
        Assert.Equal(1u, sender.DeliveredPackets[1].Header.Sequence);
        Assert.Empty(reportedEvents);
    }

    [Fact]
    public async Task DropsChunksWhileNoViewerIsConnected()
    {
        var chunks = Channel.CreateUnbounded<TaggedChunk>();
        ScriptedPacketSender sender = new(_ => null);
        List<PipelineEvent> reportedEvents = new();

        await chunks.Writer.WriteAsync(Chunk(1, 100));
        await DrainAsync(chunks, sender, () => null, CreateDiagnostics(reportedEvents));

        Assert.Equal(0, sender.AttemptCount);
        Assert.Empty(reportedEvents);
    }

    [Fact]
    public async Task KeepsSendingAfterOneConnectionResetAndReportsItOnce()
    {
        var chunks = Channel.CreateUnbounded<TaggedChunk>();
        ScriptedPacketSender sender = new(attempt =>
            attempt == 1 ? new SocketException((int)SocketError.ConnectionReset) : null);
        List<PipelineEvent> reportedEvents = new();

        await chunks.Writer.WriteAsync(Chunk(7, 100));
        await chunks.Writer.WriteAsync(Chunk(7, 200));
        await chunks.Writer.WriteAsync(Chunk(7, 300));
        await DrainAsync(chunks, sender, () => ViewerEndpoint, CreateDiagnostics(reportedEvents));

        Assert.Equal(3, sender.AttemptCount);
        Assert.Equal(2, sender.DeliveredPackets.Count);

        var failure = Assert.IsType<PipelineEvent.UdpSendFailed>(Assert.Single(reportedEvents));
        Assert.Equal(7, failure.StreamId);
        Assert.Equal((int)SocketError.ConnectionReset, failure.SocketErrorCode);
        Assert.Equal(Severity.Warning, failure.Severity);
        Assert.NotEmpty(failure.Message);
    }

    [Fact]
    public async Task ReportsOnlyOncePerFailureBurst()
    {
        var chunks = Channel.CreateUnbounded<TaggedChunk>();
        ScriptedPacketSender sender = new(_ => new SocketException((int)SocketError.ConnectionReset));
        List<PipelineEvent> reportedEvents = new();

        await chunks.Writer.WriteAsync(Chunk(1, 100));
        await chunks.Writer.WriteAsync(Chunk(1, 200));
        await chunks.Writer.WriteAsync(Chunk(1, 300));
        await DrainAsync(chunks, sender, () => ViewerEndpoint, CreateDiagnostics(reportedEvents));

        Assert.Equal(3, sender.AttemptCount);
        Assert.Empty(sender.DeliveredPackets);
        Assert.Single(reportedEvents);
    }

    [Fact]
    public async Task ReportsAgainAfterASuccessfulSendSeparatesTwoBursts()
    {
        var chunks = Channel.CreateUnbounded<TaggedChunk>();
        ScriptedPacketSender sender = new(attempt =>
            attempt == 2 ? null : new SocketException((int)SocketError.ConnectionReset));
        List<PipelineEvent> reportedEvents = new();

        await chunks.Writer.WriteAsync(Chunk(1, 100));
        await chunks.Writer.WriteAsync(Chunk(1, 200));
        await chunks.Writer.WriteAsync(Chunk(1, 300));
        await DrainAsync(chunks, sender, () => ViewerEndpoint, CreateDiagnostics(reportedEvents));

        Assert.Equal(2, reportedEvents.Count);
        Assert.All(reportedEvents, reported => Assert.IsType<PipelineEvent.UdpSendFailed>(reported));
    }

    [Fact]
    public async Task ReportsADisposedSocketWithoutASocketErrorCode()
    {
        var chunks = Channel.CreateUnbounded<TaggedChunk>();
        ScriptedPacketSender sender = new(_ => new ObjectDisposedException("UdpClient"));
        List<PipelineEvent> reportedEvents = new();

        await chunks.Writer.WriteAsync(Chunk(3, 100));
        await DrainAsync(chunks, sender, () => ViewerEndpoint, CreateDiagnostics(reportedEvents));

        var failure = Assert.IsType<PipelineEvent.UdpSendFailed>(Assert.Single(reportedEvents));
        Assert.Equal(3, failure.StreamId);
        Assert.Equal(0, failure.SocketErrorCode);
    }

    [Fact]
    public async Task CancellationEndsTheLoopWithoutThrowing()
    {
        var chunks = Channel.CreateUnbounded<TaggedChunk>();
        ScriptedPacketSender sender = new(_ => null);
        List<PipelineEvent> reportedEvents = new();

        FragmenterSendLoop loop = new(
            chunks.Reader, sender, () => ViewerEndpoint, CreateDiagnostics(reportedEvents));
        using CancellationTokenSource cancellation = new();
        var runTask = loop.RunAsync(cancellation.Token);

        await cancellation.CancelAsync();
        await runTask;

        Assert.True(runTask.IsCompletedSuccessfully);
        Assert.Empty(reportedEvents);
    }

    [Fact]
    public async Task DropsAFrameTooLargeToFragmentAndKeepsSendingTheNextChunk()
    {
        var chunks = Channel.CreateUnbounded<TaggedChunk>();
        ScriptedPacketSender sender = new(_ => null);
        List<PipelineEvent> reportedEvents = new();

        // One fragment past the wire limit on fragmentTotal, so the fragmenter refuses the frame.
        var oversizedPayload = new byte[(ushort.MaxValue + 1) * PacketHeader.MaximumPayloadByteLength];
        await chunks.Writer.WriteAsync(
            new TaggedChunk(5, new WorkerChunkFrame(100, IsKeyframe: true, Payload: oversizedPayload)));
        await chunks.Writer.WriteAsync(Chunk(5, 200));
        await DrainAsync(chunks, sender, () => ViewerEndpoint, CreateDiagnostics(reportedEvents));

        Assert.Single(sender.DeliveredPackets);
        Assert.Equal(200ul, sender.DeliveredPackets[0].Header.PresentationTimestampMicroseconds);

        var dropped = Assert.IsType<PipelineEvent.FrameDropped>(Assert.Single(reportedEvents));
        Assert.Equal(5, dropped.StreamId);
        Assert.Equal(oversizedPayload.Length, dropped.ByteLength);
        Assert.Equal(Severity.Warning, dropped.Severity);
        Assert.NotEmpty(dropped.Reason);
    }

    [Fact]
    public void ConstructorRejectsNullDependencies()
    {
        var chunks = Channel.CreateUnbounded<TaggedChunk>();
        ScriptedPacketSender sender = new(_ => null);
        Diagnostics diagnostics = CreateDiagnostics(new List<PipelineEvent>());

        Assert.Throws<ArgumentNullException>(
            () => new FragmenterSendLoop(null!, sender, () => ViewerEndpoint, diagnostics));
        Assert.Throws<ArgumentNullException>(
            () => new FragmenterSendLoop(chunks.Reader, null!, () => ViewerEndpoint, diagnostics));
        Assert.Throws<ArgumentNullException>(
            () => new FragmenterSendLoop(chunks.Reader, sender, null!, diagnostics));
        Assert.Throws<ArgumentNullException>(
            () => new FragmenterSendLoop(chunks.Reader, sender, () => ViewerEndpoint, null!));
    }
}
