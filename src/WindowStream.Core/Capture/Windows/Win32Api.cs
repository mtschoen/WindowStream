#if WINDOWS
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text;

namespace WindowStream.Core.Capture.Windows;

public sealed class Win32Api : IWin32Api
{
    const int WindowStyleIndex = -16;
    const int ExtendedWindowStyleIndex = -20;
    const uint OwnerWindowRelationship = 4;

    delegate bool EnumWindowsProcedure(IntPtr windowHandle, IntPtr parameter);

    [DllImport("user32.dll")]
    [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
    static extern bool EnumWindows(EnumWindowsProcedure procedure, IntPtr parameter);

    [DllImport("user32.dll", EntryPoint = "IsWindowVisible")]
    [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
    static extern bool IsWindowVisibleExtern(IntPtr windowHandle);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
    static extern int GetWindowTextLength(IntPtr windowHandle);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
    static extern int GetWindowText(IntPtr windowHandle, StringBuilder builder, int maximumCount);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
    static extern int GetClassName(IntPtr windowHandle, StringBuilder builder, int maximumCount);

    [DllImport("user32.dll", EntryPoint = "GetWindowLongW")]
    [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
    static extern int GetWindowLong32(IntPtr windowHandle, int index);

    [DllImport("user32.dll", EntryPoint = "GetWindowLongPtrW")]
    [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
    static extern IntPtr GetWindowLongPtr64(IntPtr windowHandle, int index);

    [DllImport("user32.dll")]
    [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
    static extern IntPtr GetWindow(IntPtr windowHandle, uint relationship);

    [DllImport("user32.dll")]
    [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
    static extern bool GetClientRect(IntPtr windowHandle, out NativeRect rect);

    [DllImport("user32.dll")]
    [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
    static extern uint GetWindowThreadProcessId(IntPtr windowHandle, out uint processIdentifier);

    [DllImport("user32.dll")]
    [DefaultDllImportSearchPaths(DllImportSearchPath.System32)]
    static extern bool GetWindowRect(IntPtr windowHandle, out NativeRect rect);

    [StructLayout(LayoutKind.Sequential)]
    struct NativeRect { public int left, top, right, bottom; }

    public IEnumerable<IntPtr> EnumerateTopLevelWindowHandles()
    {
        var handles = new List<IntPtr>();
        EnumWindows((windowHandle, _) => { handles.Add(windowHandle); return true; }, IntPtr.Zero);
        return handles;
    }

    public bool IsWindowVisible(IntPtr handle) => IsWindowVisibleExtern(handle);

    public string GetWindowTitle(IntPtr handle)
    {
        var length = GetWindowTextLength(handle);
        if (length <= 0) return string.Empty;
        var buffer = new StringBuilder(length + 1);
        _ = GetWindowText(handle, buffer, buffer.Capacity);
        return buffer.ToString();
    }

    public string GetWindowClassName(IntPtr handle)
    {
        var buffer = new StringBuilder(256);
        _ = GetClassName(handle, buffer, buffer.Capacity);
        return buffer.ToString();
    }

    public uint GetWindowStyle(IntPtr handle) =>
        unchecked((uint)GetWindowLongPointer(handle, WindowStyleIndex).ToInt64());

    public uint GetWindowExtendedStyle(IntPtr handle) =>
        unchecked((uint)GetWindowLongPointer(handle, ExtendedWindowStyleIndex).ToInt64());

    public bool HasOwnerWindow(IntPtr handle) =>
        GetWindow(handle, OwnerWindowRelationship) != IntPtr.Zero;

    static IntPtr GetWindowLongPointer(IntPtr handle, int index) =>
        IntPtr.Size == 8
            ? GetWindowLongPtr64(handle, index)
            : new IntPtr(GetWindowLong32(handle, index));

    public (int processIdentifier, string processName) GetWindowProcess(IntPtr handle)
    {
        _ = GetWindowThreadProcessId(handle, out var processIdentifier);
        try
        {
            using var process = Process.GetProcessById((int)processIdentifier);
            return ((int)processIdentifier, process.ProcessName);
        }
#pragma warning disable CA1031 // best-effort process-name lookup; process may have exited between enumeration and query
        catch
        {
            return ((int)processIdentifier, string.Empty);
        }
#pragma warning restore CA1031
    }

    public (int widthPixels, int heightPixels) GetWindowSize(IntPtr handle)
    {
        if (!GetWindowRect(handle, out var rect))
        {
            return (0, 0);
        }
        return (rect.right - rect.left, rect.bottom - rect.top);
    }

    public (int widthPixels, int heightPixels) GetWindowClientSize(IntPtr handle)
    {
        if (!GetClientRect(handle, out var rect))
        {
            return (0, 0);
        }

        return (rect.right - rect.left, rect.bottom - rect.top);
    }
}
#endif
