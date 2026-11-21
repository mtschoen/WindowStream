namespace WindowStream.Core.Capture.Windows;

static class WindowEnumerationFilters
{
    const uint CaptionStyle = 0x00C00000;
    const uint PopupStyle = 0x80000000;
    const uint ToolWindowExtendedStyle = 0x00000080;
    const uint ApplicationWindowExtendedStyle = 0x00040000;
    const int MinimumClientDimensionPixels = 64;

    public static readonly IReadOnlySet<string> ExcludedClassNames =
        new HashSet<string>(StringComparer.Ordinal)
        {
            "Progman",
            "Shell_TrayWnd",
            "WorkerW",
            "Windows.UI.Core.CoreWindow",
            "ApplicationFrameWindow",
        };

    public static bool PassesFilters(WindowFilterCandidate candidate)
    {
        if (!candidate.IsVisible) return false;
        if (string.IsNullOrWhiteSpace(candidate.Title)) return false;
        if (ExcludedClassNames.Contains(candidate.ClassName)) return false;
        if (candidate.WidthPixels <= 0) return false;
        if (candidate.HeightPixels <= 0) return false;
        if ((candidate.ExtendedWindowStyle & ToolWindowExtendedStyle) != 0) return false;

        var hasCaption = (candidate.WindowStyle & CaptionStyle) == CaptionStyle;
        var isApplicationWindow = (candidate.ExtendedWindowStyle & ApplicationWindowExtendedStyle) != 0;
        if (!hasCaption && !isApplicationWindow) return false;

        var isPopup = (candidate.WindowStyle & PopupStyle) != 0;
        if (candidate.HasOwner && isPopup) return false;
        if (candidate.ClientWidthPixels < MinimumClientDimensionPixels) return false;
        if (candidate.ClientHeightPixels < MinimumClientDimensionPixels) return false;
        return true;
    }
}
