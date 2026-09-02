using Microsoft.Extensions.Logging;
using Moq;
using WindowStream.Core.Hosting;
using WindowStream.Core.Observability;
using Xunit;

namespace WindowStream.Core.Tests.Hosting;

public sealed class SendLoopObserverTests
{
    static Diagnostics CreateDiagnostics(List<PipelineEvent> reportedEvents)
    {
        var loggerMock = new Mock<ILogger>();
        loggerMock.Setup(logger => logger.IsEnabled(It.IsAny<LogLevel>())).Returns(true);
        Diagnostics diagnostics = new(loggerMock.Object);
        diagnostics.Subscribe(reportedEvents.Add);
        return diagnostics;
    }

    [Fact]
    public async Task ReportsTheFailureMessageWhenTheLoopFaults()
    {
        List<PipelineEvent> reportedEvents = new();
        var faultedLoop = Task.FromException(new InvalidOperationException("loop exploded"));

        await SendLoopObserver.Observe(
            faultedLoop, "fragmenter", CreateDiagnostics(reportedEvents), CancellationToken.None);

        var ended = Assert.IsType<PipelineEvent.SendLoopEnded>(Assert.Single(reportedEvents));
        Assert.Equal("fragmenter", ended.Loop);
        Assert.Equal("loop exploded", ended.Error);
        Assert.Equal(Severity.Error, ended.Severity);
    }

    [Fact]
    public async Task ReportsWithoutAnErrorWhenTheLoopCompletesCleanly()
    {
        List<PipelineEvent> reportedEvents = new();

        await SendLoopObserver.Observe(
            Task.CompletedTask, "shedder", CreateDiagnostics(reportedEvents), CancellationToken.None);

        var ended = Assert.IsType<PipelineEvent.SendLoopEnded>(Assert.Single(reportedEvents));
        Assert.Equal("shedder", ended.Loop);
        Assert.Null(ended.Error);
    }

    [Fact]
    public async Task StaysSilentWhenTheLoopEndsBecauseOfShutdown()
    {
        List<PipelineEvent> reportedEvents = new();
        using CancellationTokenSource cancellation = new();
        await cancellation.CancelAsync();

        await SendLoopObserver.Observe(
            Task.CompletedTask, "fragmenter", CreateDiagnostics(reportedEvents), cancellation.Token);

        Assert.Empty(reportedEvents);
    }
}
