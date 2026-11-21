#if WINDOWS
using Windows.Graphics.Capture;

namespace WindowStream.Core.Capture.Windows;

/// <summary>
/// The window being captured: its handle and the WinRT capture item created for it.
/// </summary>
public readonly record struct WgcCaptureTarget(WindowHandle Handle, GraphicsCaptureItem Item);
#endif
