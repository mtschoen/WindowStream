#if WINDOWS
using System.Collections.Concurrent;
using WindowStream.Core.Protocol;

namespace WindowStream.Core.Hosting;

/// <summary>
/// The live window tables the coordinator shares between its enumeration loop and the control server.
/// </summary>
readonly record struct WindowCatalogue(
    ConcurrentDictionary<ulong, long> WindowIdToHwnd,
    ConcurrentDictionary<ulong, WindowDescriptor> WindowIdToDescriptor);
#endif
