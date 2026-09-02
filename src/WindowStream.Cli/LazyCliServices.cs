using WindowStream.Core.Capture;
using WindowStream.Core.Session;

namespace WindowStream.Cli;

/// <summary>
/// Defers construction of the wrapped <see cref="ICliServices"/> until a member is first
/// accessed, so command-line parsing (including `--help` and parse errors) never triggers
/// service construction. This matters on target frameworks where the default services are
/// unavailable: <see cref="CliServices.CreateDefault"/> throws
/// <see cref="PlatformNotSupportedException"/> unconditionally outside the Windows target.
/// </summary>
public sealed class LazyCliServices : ICliServices
{
    readonly Lazy<ICliServices> _lazyInner;

    public LazyCliServices(Func<ICliServices> factory)
    {
        ArgumentNullException.ThrowIfNull(factory);
        _lazyInner = new Lazy<ICliServices>(factory);
    }

    public IWindowCaptureSource CaptureSource => _lazyInner.Value.CaptureSource;
    public ISessionHostLauncher HostLauncher => _lazyInner.Value.HostLauncher;
    public TextWriter Output => _lazyInner.Value.Output;
}
