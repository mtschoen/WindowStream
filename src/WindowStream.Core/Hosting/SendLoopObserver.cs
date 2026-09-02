using WindowStream.Core.Observability;

namespace WindowStream.Core.Hosting;

/// <summary>
/// Attaches a continuation that reports a background send loop ending while the
/// coordinator is still running. Without it a faulted loop is invisible until the
/// launcher awaits it at shutdown, which is far too late to be diagnostic.
/// </summary>
public static class SendLoopObserver
{
    public static Task Observe(
        Task loopTask,
        string loopName,
        Diagnostics diagnostics,
        CancellationToken cancellationToken)
    {
        ArgumentNullException.ThrowIfNull(loopTask);
        ArgumentNullException.ThrowIfNull(diagnostics);

        return loopTask.ContinueWith(
            completedLoop =>
            {
                if (cancellationToken.IsCancellationRequested)
                {
                    return;
                }

                var error = completedLoop.Exception?.GetBaseException().Message;
                diagnostics.Report(new PipelineEvent.SendLoopEnded(loopName, error));
            },
            CancellationToken.None,
            TaskContinuationOptions.ExecuteSynchronously,
            TaskScheduler.Default);
    }
}
