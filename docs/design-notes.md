# Design notes

Server pipeline internals, invariants, stall detection and DPI handling. Linked from AGENTS.md.

## FFmpeg / OBS dependency

The encoder uses FFmpeg's D3D11VA hwaccel for `h264_nvenc`. This requires **FFmpeg 5.x or newer** (`AV_HWDEVICE_TYPE_D3D11VA` and `AV_PIX_FMT_D3D11`
must be exported). OBS Studio ships FFmpeg 6.x in `bin/64bit/`, which is fine. If you replace the OBS-bundled DLLs with a custom build, verify those two
symbols are exported.

## Design notes

- **WGC frame surface lifetime.** `Direct3D11CaptureFrame` reuses textures within the framepool, so the converter must complete `VideoProcessorBlt`
  before returning from `OnFrameArrived`. `WgcFrameConverter.Convert` runs synchronously in the callback by construction, which preserves the
  invariant - keep it that way.
- **D3D11 device sharing.** The shared `ID3D11Device` satisfies three consumers (WGC via the WinRT `IDirect3DDevice` wrapper, the D3D11 video processor,
  and FFmpeg's `AVHWDeviceContext` of type D3D11VA). Feature levels must align across all three. `Direct3D11DeviceManager`'s device-creation flags exist
  for this reason - don't strip `D3D11_CREATE_DEVICE_VIDEO_SUPPORT`.
- **FFmpeg hwaccel error messages are silent.** `hw_frames_ctx` misconfiguration surfaces as `AVERROR(EINVAL)` with no contextual message, and the
  failure typically appears at the first `avcodec_send_frame` rather than at `avcodec_open2` - i.e. "encoder opened fine, then died on frame 1". When
  debugging a fresh hwaccel setup, reach for the canonical FFmpeg sample (`doc/examples/hw_decode.c` plus the NVENC patterns in `libavcodec/nvenc.c`)
  before assuming the WindowStream wiring is wrong.
- **NV12 pool BindFlags.** For NVENC encoding, the pool textures must carry `D3D11_BIND_RENDER_TARGET` (and `D3D11_BIND_SHADER_RESOURCE` so the same
  texture also serves as the video-processor input view). `NvencCodecContextBuilder.CreateHardwareFramesContext` sets this explicitly - the default D3D11VA
  `BindFlags` (decoder + shader resource) cause `E_INVALIDARG` on `av_hwframe_ctx_init` because NVENC rejects decode-only bind flags.
- **The wire packet header is 28 bytes, and both fragment counters are 16-bit.** Layout, all big-endian: `[0,4)` magic `WSTR`, `[4,8)` streamId,
  `[8,12)` sequence, `[12,20)` presentation timestamp in microseconds, `[20]` flags, `[21]` reserved zero, `[22,24)` fragmentIndex, `[24,26)`
  fragmentTotal, `[26,28)` reserved zero. With a 1200-byte payload cap that carries a NAL unit up to `65535 * 1200` bytes, roughly 78 MB. `PacketHeader.cs` and the
  viewer's `PacketHeader.kt` mirror this layout; a change to either is a wire break that has to land on both sides at once.
- **A UDP send can fail on Windows even though UDP is connectionless.** When a datagram draws an ICMP port-unreachable reply, Windows latches the
  error onto the sending socket and throws `SocketException` WSAECONNRESET (10054) on that socket's NEXT send. The Galaxy XR viewer produces exactly
  that reply whenever its app leaves the TOP process state (minimize, off-head), so an unguarded minimize would end the fragmenter loop and black out
  every stream with nothing logged. Two defences, keep both: `UdpVideoSenderAdapter` clears
  `SIO_UDP_CONNRESET` at bind time so the socket stops surfacing the ICMP reply at all, and `FragmenterSendLoop` guards each send and reports
  `UdpSendFailed` instead of unwinding. `OperationCanceledException` is the only exit path a send loop may have, and `SendLoopObserver` reports
  `SendLoopEnded` if one ends anyway while the coordinator is still up.
- **Window catalogue eligibility.** `WindowEnumerator` lists only visible, titled, non-system windows that are plausible application surfaces:
  exclude `WS_EX_TOOLWINDOW`, windows with neither `WS_CAPTION` nor `WS_EX_APPWINDOW`, owned `WS_POPUP` windows, and client areas below 64x64
  physical pixels. The minimum-size gate deliberately uses `GetClientRect`; the `WindowInformation` dimensions sent to viewers remain the outer
  `GetWindowRect` dimensions. Keep the fake-window rejection matrix in `WindowEnumeratorTests` synchronized with these rules.
- **Fragment reassembly concurrency and eviction resilience.** Both `FragmentReassembler` (Kotlin viewer) and `NalReassembler` (C# server)
  are accessed concurrently by incoming packet ingestion and periodic timeout-eviction sweeps. All mutable state operations (`offer` and
  `evictTimedOut` in Kotlin; `Offer` and `PurgeExpired` in C#) must execute under a dedicated synchronization monitor to prevent
  `ConcurrentModificationException` during collection traversal. In addition, `UdpTransportReceiver` guards periodic eviction passes so any
  unexpected reassembler exception reports `PipelineEvent.UdpReceiverFailed` via `Diagnostics` rather than terminating the background eviction loop.

## Open future work

- **CUDA filter chain.** When on-GPU scaling becomes a need (e.g. a resolution-adaptive ladder), the next addition is a `scale_cuda` filter inserted
  between the converter and NVENC. This requires adding a CUDA hwaccel device alongside the D3D11VA one and using `hwmap` / `hwupload` to bridge them.
- **AMD AMF encoder.** `Direct3D11DeviceManager` is intentionally encoder-agnostic. An `AmfVideoEncoder` would consume the same manager-owned device
  and accept the same texture-bearing `CapturedFrame`, with AMF's analogue of `hw_frames_ctx` for its surface pool.
- **Cross-process texture sharing.** The v2 coordinator/worker split currently exchanges encoded bitstream chunks between processes. If we ever want to
  share captured textures across processes, that requires `KeyedMutex` + shared handles - significantly more work, not done.

## Source stall detection

Two complementary detectors watch for source windows that stop producing frames:

- **`SourceFrameMonitor`** (worker-side, primary): watches real WGC frame cadence after eight frames establish it. Its silence cliff is
  `max(1000 ms, 3 * rolling-p90 frame interval)`, so recurring 2 to 3 s gaps from an irregular 1 Hz source remain healthy while a much longer silence
  reports `SOURCE_STALLED`. A resume event reports the full interval from the last delivered frame through the returning frame.
- **`ChunkCadenceWatchdog`** (coordinator-side, safety net): watches chunk arrival on the pipe with a 12 s fallback floor and is suppressed after the
  worker self-reports a stall. If it detects a silent worker first, its resume event likewise reports the full last-chunk-to-returning-chunk interval.

Both surface `PipelineEvent.SourceStalled` / `PipelineEvent.SourceResumed` through the `Diagnostics` facade, and send `STREAM_STALLED` /
`STREAM_RESUMED` control messages to the viewer. The viewer banners the stall per-stream (portable) or per-panel (GXR). `StallCause` values:
`NEVER_STARTED`, `SOURCE_STALLED`, `WORKER_SILENT`. A stall is NOT a `STREAM_STOPPED`: the stream stays alive and may resume.

## WGC frame-delivery probe

`tools/frame-delivery-probe/` measures WGC frame delivery by window state (foreground, occluded, minimized, offscreen). Validates the stall-detector
thresholds. See `tools/frame-delivery-probe/README.md`.

## DPI handling

Server-side responsibility. Read source window DPI via `GetDpiForWindow`, configure the encoder to match WGC's physical output, and advertise
`width`/`height` as physical pixels in `STREAM_STARTED`. `dpiScale` is optional informational metadata. `GetWindowRect`/`GetClientRect` differ
from WGC's actual captured frame size by a few pixels (window chrome, shadows, DPI rounding), so probe WGC for one frame and configure the
encoder from the real `CapturedFrame` dimensions rather than the window rect. Expect per-platform tuning (Windows WinForms/WPF/MAUI/Qt all
handle scaling differently; macOS has its own backing-scale-factor weirdness; cross-platform consistency is a v2 concern).
