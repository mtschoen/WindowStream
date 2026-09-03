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

    public static bool PassesFilters(
        bool isVisible,
        string title,
        string className,
        int widthPixels,
        int heightPixels,
        uint windowStyle,
        uint extendedWindowStyle,
        bool hasOwner,
        int clientWidthPixels,
        int clientHeightPixels)
    {
        if (!isVisible) return false;
        if (string.IsNullOrWhiteSpace(title)) return false;
        if (ExcludedClassNames.Contains(className)) return false;
        if (widthPixels <= 0) return false;
        if (heightPixels <= 0) return false;
        if ((extendedWindowStyle & ToolWindowExtendedStyle) != 0) return false;

        var hasCaption = (windowStyle & CaptionStyle) == CaptionStyle;
        var isApplicationWindow = (extendedWindowStyle & ApplicationWindowExtendedStyle) != 0;
        if (!hasCaption && !isApplicationWindow) return false;

        var isPopup = (windowStyle & PopupStyle) != 0;
        if (hasOwner && isPopup) return false;
        if (clientWidthPixels < MinimumClientDimensionPixels) return false;
        if (clientHeightPixels < MinimumClientDimensionPixels) return false;
        return true;
    }
}
