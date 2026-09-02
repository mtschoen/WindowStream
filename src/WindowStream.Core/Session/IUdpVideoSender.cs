using System.Net;

namespace WindowStream.Core.Session;

public interface IUdpVideoSender : IVideoPacketSender, IAsyncDisposable
{
    int LocalPort { get; }
    Task BindAsync(IPEndPoint localEndpoint, CancellationToken cancellationToken);
}
