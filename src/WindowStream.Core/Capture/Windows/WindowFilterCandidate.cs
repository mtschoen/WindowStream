namespace WindowStream.Core.Capture.Windows;

/// <summary>
/// The Win32 properties of one top-level window that <see cref="WindowEnumerationFilters"/> inspects.
/// </summary>
readonly struct WindowFilterCandidate
{
    public required bool IsVisible { get; init; }
    public required string Title { get; init; }
    public required string ClassName { get; init; }
    public required int WidthPixels { get; init; }
    public required int HeightPixels { get; init; }
    public required uint WindowStyle { get; init; }
    public required uint ExtendedWindowStyle { get; init; }
    public required bool HasOwner { get; init; }
    public required int ClientWidthPixels { get; init; }
    public required int ClientHeightPixels { get; init; }
}
