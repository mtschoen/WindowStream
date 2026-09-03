#if WINDOWS
using System.IO.Pipes;
using WindowStream.Core.Capture;
using WindowStream.Core.Capture.Detection;
using WindowStream.Core.Capture.Windows;
using WindowStream.Core.Encode;
using WindowStream.Core.Hosting;

namespace WindowStream.Cli.Commands;

public static class WorkerCommandHandler
{
    public static async Task<int> ExecuteAsync(WorkerArguments arguments, CancellationToken cancellationToken)
    {
        try
        {
            using var pipe = new NamedPipeClientStream(
                serverName: ".",
                pipeName: arguments.PipeName,
                direction: PipeDirection.InOut,
                options: PipeOptions.Asynchronous);
            await pipe.ConnectAsync(cancellationToken).ConfigureAwait(false);

            using var lifecycle = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
            var pauseLock = new object();
            var paused = false;

            using var pipeWriteLock = new SemaphoreSlim(1, 1);

            // lifecycle/pipe/encoder/sourceMonitor are deliberately shared across
            // WriteStatusGuardedAsync and the Task.Run loops below (commandReaderTask,
            // encodeOutputTask, monitorTickTask) and the main flow; every one of these
            // tasks is awaited (the WhenAll drain below) before the enclosing
            // using/await-using disposes them. The analyzer cannot prove the
            // bounded-shutdown drain completes first; per feedback_inspections_refactor_over_suppress.
            // ReSharper disable AccessToDisposedClosure
            async Task WriteStatusGuardedAsync(WorkerStatusFrame status)
            {
                await pipeWriteLock.WaitAsync(lifecycle.Token).ConfigureAwait(false);
                try { await WorkerChunkPipe.WriteStatusAsync(pipe, status, lifecycle.Token).ConfigureAwait(false); }
                finally { pipeWriteLock.Release(); }
            }

            using var deviceManager = new Direct3D11DeviceManager();
            await using var encoder = new FFmpegNvencEncoder();
            encoder.Configure(arguments.EncoderOptions, deviceManager);

            var captureSource = new WgcCaptureSource();

            var commandReaderTask = Task.Run(async () =>
            {
                try
                {
                    while (!lifecycle.Token.IsCancellationRequested)
                    {
                        var command = await WorkerChunkPipe.ReadCommandAsync(pipe, lifecycle.Token).ConfigureAwait(false);
                        switch (command.Tag)
                        {
                            case WorkerCommandTag.Pause:
                                lock (pauseLock) paused = true;
                                break;
                            case WorkerCommandTag.Resume:
                                lock (pauseLock) paused = false;
                                encoder.RequestKeyframe();
                                break;
                            case WorkerCommandTag.RequestKeyframe:
                                encoder.RequestKeyframe();
                                break;
                            case WorkerCommandTag.Shutdown:
                                await lifecycle.CancelAsync().ConfigureAwait(false);
                                return;
                        }
                    }
                }
                catch (OperationCanceledException) { /* cooperative cancellation - normal shutdown path */ }
                catch (EndOfStreamException) { await lifecycle.CancelAsync().ConfigureAwait(false); }
            }, lifecycle.Token);

            var encodeOutputTask = Task.Run(async () =>
            {
                try
                {
                    await foreach (var chunk in encoder.EncodedChunks.WithCancellation(lifecycle.Token).ConfigureAwait(false))
                    {
                        var frame = new WorkerChunkFrame(
                            PresentationTimestampMicroseconds: (ulong)chunk.PresentationTimestampMicroseconds,
                            IsKeyframe: chunk.IsKeyframe,
                            Payload: chunk.Payload.ToArray());
                        await pipeWriteLock.WaitAsync(lifecycle.Token).ConfigureAwait(false);
                        try { await WorkerChunkPipe.WriteChunkAsync(pipe, frame, lifecycle.Token).ConfigureAwait(false); }
                        finally { pipeWriteLock.Release(); }
                    }
                }
                catch (OperationCanceledException) { /* cooperative cancellation - normal shutdown path */ }
#pragma warning disable CA1031 // encode-output boundary: report cause then end the loop
                catch (Exception encodeException)
                {
                    try
                    {
                        await WriteStatusGuardedAsync(new WorkerStatusFrame(
                            WorkerStatusKind.EncodeError, StallCause.SourceStalled, 0U, encodeException.Message)).ConfigureAwait(false);
                    }
                    catch { /* pipe gone */ }
                    await lifecycle.CancelAsync().ConfigureAwait(false);
                }
#pragma warning restore CA1031
            }, lifecycle.Token);

            await using var capture = captureSource.Start(
                arguments.Hwnd,
                new CaptureOptions(TargetFramesPerSecond: arguments.EncoderOptions.FramesPerSecond, IncludeCursor: false),
                sharedDeviceManager: deviceManager,
                sharedFrameTexturePool: encoder,
                lifecycle.Token);

            var sourceMonitor = new SourceFrameMonitor(TimeProvider.System, SourceFrameMonitorOptions.Default);
            sourceMonitor.Start();

            var monitorTickTask = Task.Run(async () =>
            {
                using var timer = new PeriodicTimer(TimeSpan.FromMilliseconds(250));
                try
                {
                    while (await timer.WaitForNextTickAsync(lifecycle.Token).ConfigureAwait(false))
                    {
                        // Evaluate() only ever returns Stalled or None; resume is detected on the next
                        // delivered frame (RecordFrame in the frame loop), not on a tick.
                        if (sourceMonitor.Evaluate() == StallTransition.Stalled)
                        {
                            await WriteStatusGuardedAsync(new WorkerStatusFrame(
                                WorkerStatusKind.SourceStalled, sourceMonitor.LastStallCause,
                                checked((uint)sourceMonitor.LastFrameAgeMilliseconds), string.Empty)).ConfigureAwait(false);
                        }
                    }
                }
                catch (OperationCanceledException) { /* cooperative cancellation - normal shutdown path */ }
            }, lifecycle.Token);
            // ReSharper restore AccessToDisposedClosure

            try
            {
                await foreach (var captured in capture.Frames.WithCancellation(lifecycle.Token).ConfigureAwait(false))
                {
                    if (sourceMonitor.RecordFrame() == StallTransition.Resumed)
                    {
                        await WriteStatusGuardedAsync(new WorkerStatusFrame(
                            WorkerStatusKind.SourceResumed, StallCause.SourceStalled,
                            checked((uint)sourceMonitor.LastSilenceDurationMilliseconds), string.Empty)).ConfigureAwait(false);
                    }
                    bool currentlyPaused;
                    lock (pauseLock) currentlyPaused = paused;
                    if (currentlyPaused)
                    {
                        // Return the acquired pool frame so the encoder doesn't leak
                        // its AVFrame across the pause window. Without this the
                        // pool slot stays held until the worker exits and a
                        // subsequent resume's EncodeAsync would fail to find a
                        // matching dictionary entry (Gitea #6).
                        encoder.ReleaseFrameTexture(captured.NativeTexturePointer, captured.TextureArrayIndex);
                        continue;
                    }
                    await encoder.EncodeAsync(captured, lifecycle.Token).ConfigureAwait(false);
                }
            }
            catch (OperationCanceledException) { /* cooperative cancellation - normal shutdown path */ }
#pragma warning disable CA1031 // worker capture-failure boundary: logs the exception then shuts down the worker process
            catch (Exception captureException)
            {
                try
                {
                    await WriteStatusGuardedAsync(new WorkerStatusFrame(
                        WorkerStatusKind.CaptureError, StallCause.SourceStalled, 0U, captureException.Message)).ConfigureAwait(false);
                }
                catch { /* pipe may already be torn down; stderr below remains the fallback */ }
                await Console.Error.WriteLineAsync($"[worker] capture failed: {captureException}").ConfigureAwait(false);
                await lifecycle.CancelAsync().ConfigureAwait(false);
                // CancellationToken.None intentional: token is already cancelled; we want the 2-second wall-clock timeout regardless
                try { await Task.WhenAll(commandReaderTask, encodeOutputTask, monitorTickTask).WaitAsync(TimeSpan.FromSeconds(2), CancellationToken.None).ConfigureAwait(false); } catch { /* graceful-shutdown drain; tasks already cancelled */ }
                return 2;
            }
#pragma warning restore CA1031

            await lifecycle.CancelAsync().ConfigureAwait(false);
            // CancellationToken.None intentional: token is already cancelled; we want the 2-second wall-clock timeout regardless
#pragma warning disable CA1031, RCS1075 // graceful-shutdown drain; tasks already cancelled, any residual exception is ignorable
            try { await Task.WhenAll(commandReaderTask, encodeOutputTask, monitorTickTask).WaitAsync(TimeSpan.FromSeconds(2), CancellationToken.None).ConfigureAwait(false); } catch { /* graceful-shutdown drain; tasks already cancelled */ }
#pragma warning restore CA1031, RCS1075
            return 0;
        }
#pragma warning disable CA1031 // top-level worker guard: logs unexpected fault and returns non-zero exit code
        catch (Exception unexpected)
        {
            await Console.Error.WriteLineAsync($"[worker] unexpected: {unexpected}").ConfigureAwait(false);
            return 3;
        }
#pragma warning restore CA1031
    }
}
#endif
