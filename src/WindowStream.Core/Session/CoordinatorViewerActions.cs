using WindowStream.Core.Hosting;
using WindowStream.Core.Protocol;
using WindowStream.Core.Session.Input;

namespace WindowStream.Core.Session;

/// <summary>
/// Actions the <see cref="CoordinatorControlServer"/> performs on behalf of the viewer:
/// worker commands, window focus and input injection.
/// </summary>
public sealed record CoordinatorViewerActions(
    Func<int, WorkerCommandTag, Task> SendWorkerCommand,
    FocusRelay FocusRelay,
    Action<int, KeyEventMessage> InjectKeyForStream,
    Action<int, MouseEventMessage> InjectMouseForStream);
