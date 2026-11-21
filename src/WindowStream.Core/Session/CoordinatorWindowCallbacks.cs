using WindowStream.Core.Protocol;
using WindowStream.Core.Encode;

namespace WindowStream.Core.Session;

/// <summary>
/// Window catalogue lookups the <see cref="CoordinatorControlServer"/> needs from its host.
/// </summary>
public sealed record CoordinatorWindowCallbacks(
    Func<WindowDescriptor[]> GetCurrentWindows,
    Func<ulong, long?> ResolveWindowIdToHwnd,
    Func<ulong, EncoderOptions?> ResolveWindowIdToEncoderOptions,
    Func<int> GetUdpPort);
