namespace WindowStream.Core.Protocol;

public enum StreamStoppedReason
{
    ClosedByViewer,
    ViewerDisconnected,
    WindowGone,
    EncoderFailed,
    CaptureFailed,
    StreamHung,
    ServerShutdown
}
