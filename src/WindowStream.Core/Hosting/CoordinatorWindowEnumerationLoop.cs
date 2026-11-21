#if WINDOWS
using WindowStream.Core.Capture;
using WindowStream.Core.Capture.Windows;
using WindowStream.Core.Observability;
using WindowStream.Core.Protocol;
using WindowStream.Core.Session;

namespace WindowStream.Core.Hosting;

/// <summary>
/// Polls the capture source for top-level windows and keeps the coordinator's window tables,
/// the connected viewer and the diagnostics in step with what appears, changes and disappears.
/// </summary>
static class CoordinatorWindowEnumerationLoop
{
    public static async Task RunAsync(
        WgcCaptureSource captureSource,
        WindowIdentityRegistry registry,
        CoordinatorControlServer controlServer,
        WindowCatalogue catalogue,
        Diagnostics diagnostics,
        CancellationToken cancellationToken)
    {
        var windowIdToHwnd = catalogue.WindowIdToHwnd;
        var windowIdToDescriptor = catalogue.WindowIdToDescriptor;
        using var timer = new PeriodicTimer(TimeSpan.FromMilliseconds(500));
        try
        {
            while (await timer.WaitForNextTickAsync(cancellationToken).ConfigureAwait(false))
            {
                List<WindowInformation> snapshot;
                try
                {
                    snapshot = captureSource.ListWindows().ToList();
                }
#pragma warning disable CA1031 // intentional catch-all in enumeration loop; exception is reported and loop continues
                catch (Exception enumerationException)
                {
                    diagnostics.Report(new PipelineEvent.EnumerationFailed(enumerationException));
                    continue;
                }
#pragma warning restore CA1031

                foreach (var enumerationEvent in registry.Diff(snapshot))
                {
                    switch (enumerationEvent)
                    {
                        case WindowAppeared appeared:
                            windowIdToHwnd[appeared.WindowId] = appeared.Information.Handle.Value;
                            var descriptor = new WindowDescriptor(
                                WindowId: appeared.WindowId,
                                Hwnd: appeared.Information.Handle.Value,
                                ProcessId: 0,
                                ProcessName: appeared.Information.ProcessName,
                                Title: appeared.Information.Title,
                                PhysicalWidth: appeared.Information.WidthPixels,
                                PhysicalHeight: appeared.Information.HeightPixels);
                            windowIdToDescriptor[appeared.WindowId] = descriptor;
                            controlServer.NotifyWindowAppeared(descriptor);
                            diagnostics.Report(new PipelineEvent.WindowAppeared(
                                appeared.WindowId,
                                appeared.Information.Title,
                                appeared.Information.ProcessName,
                                appeared.Information.WidthPixels,
                                appeared.Information.HeightPixels));
                            break;
                        case WindowDisappeared gone:
                            windowIdToHwnd.TryRemove(gone.WindowId, out var _);
                            windowIdToDescriptor.TryRemove(gone.WindowId, out var _);
                            controlServer.NotifyWindowDisappeared(gone.WindowId);
                            diagnostics.Report(new PipelineEvent.WindowDisappeared(gone.WindowId));
                            break;
                        case WindowChanged changed:
                            if (windowIdToDescriptor.TryGetValue(changed.WindowId, out var existing))
                            {
                                var updated = existing with
                                {
                                    Title = changed.NewTitle ?? existing.Title,
                                    PhysicalWidth = changed.NewWidthPixels ?? existing.PhysicalWidth,
                                    PhysicalHeight = changed.NewHeightPixels ?? existing.PhysicalHeight
                                };
                                windowIdToDescriptor[changed.WindowId] = updated;
                            }
                            controlServer.NotifyWindowChanged(
                                changed.WindowId,
                                changed.NewTitle,
                                changed.NewWidthPixels,
                                changed.NewHeightPixels);
                            diagnostics.Report(new PipelineEvent.WindowChanged(
                                changed.WindowId,
                                changed.NewTitle,
                                changed.NewWidthPixels,
                                changed.NewHeightPixels));
                            break;
                    }
                }
            }
        }
        catch (OperationCanceledException)
        {
            // Normal shutdown.
        }
    }
}
#endif
