using System.Net;
using WindowStream.Core.Transport;

namespace WindowStream.Core.Session;

/// <summary>
/// Narrow send-only view of a video packet transport. The fragmenter loop depends on
/// this rather than on the full <see cref="IUdpVideoSender"/> so that its failure
/// handling can be exercised without a bound socket.
/// </summary>
public interface IVideoPacketSender
{
    Task SendPacketAsync(FragmentedPacket packet, IPEndPoint destination, CancellationToken cancellationToken);
}
