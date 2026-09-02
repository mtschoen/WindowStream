using WindowStream.Cli;
using Xunit;

namespace WindowStream.Core.Tests.Cli;

public sealed class LazyCliServicesTests
{
    [Fact]
    public void Constructor_NullFactory_Throws()
    {
        Assert.Throws<ArgumentNullException>(() => new LazyCliServices(null!));
    }

    [Fact]
    public void Constructing_DoesNotInvokeFactory()
    {
        var factoryInvoked = false;

        _ = new LazyCliServices(() =>
        {
            factoryInvoked = true;
            return new FakeCliServices();
        });

        Assert.False(factoryInvoked, "constructing LazyCliServices must not construct the inner services");
    }

    [Fact]
    public void CaptureSource_InvokesFactory_AndForwardsToInner()
    {
        var fake = new FakeCliServices();
        var services = new LazyCliServices(() => fake);

        Assert.Same(fake.CaptureSource, services.CaptureSource);
    }

    [Fact]
    public void HostLauncher_InvokesFactory_AndForwardsToInner()
    {
        var fake = new FakeCliServices();
        var services = new LazyCliServices(() => fake);

        Assert.Same(fake.HostLauncher, services.HostLauncher);
    }

    [Fact]
    public void Output_InvokesFactory_AndForwardsToInner()
    {
        var fake = new FakeCliServices();
        var services = new LazyCliServices(() => fake);

        Assert.Same(fake.Output, services.Output);
    }

    [Fact]
    public void Factory_InvokedOnlyOnce_AcrossMultipleMemberAccesses()
    {
        var factoryCallCount = 0;
        var fake = new FakeCliServices();
        var services = new LazyCliServices(() =>
        {
            factoryCallCount++;
            return fake;
        });

        _ = services.CaptureSource;
        _ = services.HostLauncher;
        _ = services.Output;

        Assert.Equal(1, factoryCallCount);
    }
}
