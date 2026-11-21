namespace WindowStream.Core.Capture;

/// <summary>
/// Pixel dimensions, row stride and pixel format of a captured frame. Unvalidated;
/// <see cref="CapturedFrame"/> checks the values when it builds a frame from them.
/// </summary>
public readonly record struct FrameLayout
{
    public FrameLayout(int widthPixels, int heightPixels, int rowStrideBytes, PixelFormat pixelFormat)
    {
        WidthPixels = widthPixels;
        HeightPixels = heightPixels;
        RowStrideBytes = rowStrideBytes;
        PixelFormat = pixelFormat;
    }

    public int WidthPixels { get; }

    public int HeightPixels { get; }

    public int RowStrideBytes { get; }

    public PixelFormat PixelFormat { get; }
}
