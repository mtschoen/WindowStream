using WindowStream.Core.Capture.Windows;
using Xunit;

namespace WindowStream.Core.Tests.Capture.Windows;

public sealed class WindowEnumeratorTests
{
    sealed class FakeWin32Api : IWin32Api
    {
        public List<FakeWindow> Windows { get; } = new();

        public IEnumerable<IntPtr> EnumerateTopLevelWindowHandles()
        {
            foreach (var window in Windows)
            {
                yield return window.Handle;
            }
        }

        public bool IsWindowVisible(IntPtr handle) => Find(handle)?.Visible ?? false;
        public string GetWindowTitle(IntPtr handle) => Find(handle)?.Title ?? "";
        public string GetWindowClassName(IntPtr handle) => Find(handle)?.ClassName ?? "";
        public uint GetWindowStyle(IntPtr handle) => Find(handle)?.WindowStyle ?? 0;
        public uint GetWindowExtendedStyle(IntPtr handle) => Find(handle)?.ExtendedWindowStyle ?? 0;
        public bool HasOwnerWindow(IntPtr handle) => Find(handle)?.HasOwner ?? false;

        public (int processIdentifier, string processName) GetWindowProcess(IntPtr handle)
        {
            var window = Find(handle);
            return (window?.ProcessIdentifier ?? 0, window?.ProcessName ?? "");
        }

        public (int widthPixels, int heightPixels) GetWindowSize(IntPtr handle)
        {
            var window = Find(handle);
            return (window?.WidthPixels ?? 0, window?.HeightPixels ?? 0);
        }

        public (int widthPixels, int heightPixels) GetWindowClientSize(IntPtr handle)
        {
            var window = Find(handle);
            return (window?.ClientWidthPixels ?? 0, window?.ClientHeightPixels ?? 0);
        }

        FakeWindow? Find(IntPtr handle) => Windows.Find(window => window.Handle == handle);
    }

    sealed record FakeWindow(
        IntPtr Handle,
        bool Visible,
        string Title,
        string ClassName,
        int ProcessIdentifier,
        string ProcessName,
        int WidthPixels,
        int HeightPixels,
        uint WindowStyle,
        uint ExtendedWindowStyle,
        bool HasOwner,
        int ClientWidthPixels,
        int ClientHeightPixels);

    const uint CaptionStyle = 0x00C00000;
    const uint BorderStyle = 0x00800000;
    const uint DialogFrameStyle = 0x00400000;
    const uint PopupStyle = 0x80000000;
    const uint ToolWindowExtendedStyle = 0x00000080;
    const uint ApplicationWindowExtendedStyle = 0x00040000;

    static FakeWindow CreateWindow(IntPtr handle) => new(
        handle,
        Visible: true,
        Title: "Window",
        ClassName: "ApplicationClass",
        ProcessIdentifier: 100,
        ProcessName: "application",
        WidthPixels: 640,
        HeightPixels: 480,
        WindowStyle: CaptionStyle,
        ExtendedWindowStyle: 0,
        HasOwner: false,
        ClientWidthPixels: 620,
        ClientHeightPixels: 440);

    [Fact]
    public void Enumerate_RejectsEachNonStreamableWindowReason()
    {
        var api = new FakeWin32Api();
        api.Windows.AddRange(new[]
        {
            CreateWindow(new(1)) with { Visible = false },
            CreateWindow(new(2)) with { Title = " " },
            CreateWindow(new(3)) with { ClassName = "Progman" },
            CreateWindow(new(4)) with { WidthPixels = 0 },
            CreateWindow(new(5)) with { HeightPixels = 0 },
            CreateWindow(new(6)) with { ExtendedWindowStyle = ToolWindowExtendedStyle },
            CreateWindow(new(7)) with { WindowStyle = 0 },
            CreateWindow(new(8)) with { WindowStyle = CaptionStyle | PopupStyle, HasOwner = true },
            CreateWindow(new(9)) with { ClientWidthPixels = 63 },
            CreateWindow(new(10)) with { ClientHeightPixels = 63 },
            CreateWindow(new(11)) with { WindowStyle = BorderStyle },
            CreateWindow(new(12)) with { WindowStyle = DialogFrameStyle },
            CreateWindow(new(13)),
        });

        var windows = new WindowEnumerator(api).EnumerateWindows().ToList();

        Assert.Equal(13, windows.Single().Handle.Value);
    }

    [Theory]
    [InlineData("Shell_TrayWnd")]
    [InlineData("WorkerW")]
    [InlineData("Windows.UI.Core.CoreWindow")]
    [InlineData("ApplicationFrameWindow")]
    public void Enumerate_RejectsEveryExcludedClass(string excludedClassName)
    {
        var api = new FakeWin32Api();
        api.Windows.Add(CreateWindow(new(1)) with { ClassName = excludedClassName });

        Assert.Empty(new WindowEnumerator(api).EnumerateWindows());
    }

    [Fact]
    public void Enumerate_AcceptsEachSupportedEligibilityAlternativeAndBoundary()
    {
        var api = new FakeWin32Api();
        api.Windows.AddRange(new[]
        {
            CreateWindow(new(1)) with { ClientWidthPixels = 64, ClientHeightPixels = 64 },
            CreateWindow(new(2)) with
            {
                WindowStyle = 0,
                ExtendedWindowStyle = ApplicationWindowExtendedStyle,
            },
            CreateWindow(new(3)) with { HasOwner = true },
            CreateWindow(new(4)) with
            {
                WindowStyle = BorderStyle,
                ExtendedWindowStyle = ApplicationWindowExtendedStyle,
            },
        });

        var handles = new WindowEnumerator(api)
            .EnumerateWindows()
            .Select(window => window.Handle.Value)
            .ToList();

        Assert.Equal(new long[] { 1, 2, 3, 4 }, handles);
    }

    [Fact]
    public void Enumerate_ReturnsHandleAndDimensions()
    {
        var api = new FakeWin32Api();
        api.Windows.Add(CreateWindow(new(42)) with
        {
            Title = "T",
            ProcessIdentifier = 10,
            ProcessName = "proc",
            WidthPixels = 1024,
            HeightPixels = 768,
        });
        var enumerator = new WindowEnumerator(api);

        var information = enumerator.EnumerateWindows().Single();
        Assert.Equal(42, information.Handle.Value);
        Assert.Equal(1024, information.WidthPixels);
        Assert.Equal(768, information.HeightPixels);
        Assert.Equal("proc", information.ProcessName);
    }

    [Fact]
    public void Constructor_NullApi_Throws()
    {
        Assert.Throws<ArgumentNullException>(() => new WindowEnumerator(null!));
    }
}
