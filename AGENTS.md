# WindowStream

## Repository layout

- `src/WindowStream.Core/` — multi-targeted library (`net10.0`, `net10.0-windows10.0.19041.0`). Protocol, session, discovery, capture/encode interfaces.
- `src/WindowStreamServer/` — .NET MAUI picker GUI (Windows target in v1).
- `src/WindowStream.Cli/` — headless console application.
- `tests/WindowStream.Core.Tests/` — unit tests (xUnit, Coverlet).
- `tests/WindowStream.Integration.Tests/` — capture/encode smoke tests, Windows-only.

## Architecture (server-side pipeline)

After the GPU-resident refactor, captured frames stay on the GPU all the way through the encoder. Only the encoded H.264 bitstream is read back to
managed memory for the socket:

```text
[ WGC ] -> D3D11 BGRA texture
              |
              v   D3D11VideoProcessorColorConverter (VideoProcessorBlt)
[ NV12 D3D11 texture ] (from FFmpeg hw_frames_ctx pool)
              |
              v   FFmpeg D3D11VA hwaccel (h264_nvenc)
[ NVENC ] -> H.264 AVPacket bytes
              |
              v
[ NalFragmenter ] -> UDP socket
```

Composition root: `WorkerCommandHandler` constructs a single `Direct3D11DeviceManager` per worker process and shares it with both `WgcCaptureSource`
and `FFmpegNvencEncoder`. The shared device must be created with `D3D11_CREATE_DEVICE_VIDEO_SUPPORT` (the manager handles this). There is no `sws_scale`
and no per-frame CPU staging readback on the encode path — both are deliberately gone post-M4.

`[FRAMECOUNT]` instrumentation: the server emits `stage=convert` (in `WgcFrameConverter`) and `stage=enc` (in `FFmpegNvencEncoder`); the viewer emits
`stage=reasm`, `stage=dec`, and `stage=present` (the last via a `Choreographer.postFrameCallback` in `MediaCodecDecoder`, timestamping actual scanout
rather than buffer-release). All five share the same `ptsUs` axis (microseconds since capture start, threaded through `CapturedFrame`, encoder pts, and
the H.264 frame PTS) and `wallMs` axis (Unix-epoch ms), so end-to-end cap → present joins are exact per-frame.

### FFmpeg / OBS dependency

The encoder uses FFmpeg's D3D11VA hwaccel for `h264_nvenc`. This requires **FFmpeg 5.x or newer** (`AV_HWDEVICE_TYPE_D3D11VA` and `AV_PIX_FMT_D3D11`
must be exported). OBS Studio ships FFmpeg 6.x in `bin/64bit/`, which is fine. If you replace the OBS-bundled DLLs with a custom build, verify those two
symbols are exported.

### Design notes (folklore worth preserving)

- **WGC frame surface lifetime.** `Direct3D11CaptureFrame` reuses textures within the framepool, so the converter must complete `VideoProcessorBlt`
  before returning from `OnFrameArrived`. `WgcFrameConverter.Convert` runs synchronously in the callback by construction, which preserves the
  invariant — keep it that way.
- **D3D11 device sharing.** The shared `ID3D11Device` satisfies three consumers (WGC via the WinRT `IDirect3DDevice` wrapper, the D3D11 video processor,
  and FFmpeg's `AVHWDeviceContext` of type D3D11VA). Feature levels must align across all three. `Direct3D11DeviceManager`'s device-creation flags exist
  for this reason — don't strip `D3D11_CREATE_DEVICE_VIDEO_SUPPORT`.
- **FFmpeg hwaccel error messages are silent.** `hw_frames_ctx` misconfiguration surfaces as `AVERROR(EINVAL)` with no contextual message, and the
  failure typically appears at the first `avcodec_send_frame` rather than at `avcodec_open2` — i.e. "encoder opened fine, then died on frame 1". When
  debugging a fresh hwaccel setup, reach for the canonical FFmpeg sample (`doc/examples/hw_decode.c` plus the NVENC patterns in `libavcodec/nvenc.c`)
  before assuming the WindowStream wiring is wrong.
- **NV12 pool BindFlags.** For NVENC encoding, the pool textures must carry `D3D11_BIND_RENDER_TARGET` (and `D3D11_BIND_SHADER_RESOURCE` so the same
  texture also serves as the video-processor input view). `NvencCodecContextBuilder.CreateHardwareFramesContext` sets this explicitly — the default D3D11VA
  `BindFlags` (decoder + shader resource) cause `E_INVALIDARG` on `av_hwframe_ctx_init` because NVENC rejects decode-only bind flags.
- **The wire packet header is 28 bytes, and both fragment counters are 16-bit.** Layout, all big-endian: `[0,4)` magic `WSTR`, `[4,8)` streamId,
  `[8,12)` sequence, `[12,20)` presentation timestamp in microseconds, `[20]` flags, `[21]` reserved zero, `[22,24)` fragmentIndex, `[24,26)`
  fragmentTotal, `[26,28)` reserved zero. With a 1200-byte payload cap that carries a NAL unit up to `65535 * 1200` bytes, roughly 78 MB. Byte-wide
  counters capped one NAL unit at 307,200 bytes, which an ordinary text-heavy 2208x1200 keyframe exceeds (issue #46). `PacketHeader.cs` and the
  viewer's `PacketHeader.kt` mirror this layout; a change to either is a wire break that has to land on both sides at once.
- **A UDP send can fail on Windows even though UDP is connectionless.** When a datagram draws an ICMP port-unreachable reply, Windows latches the
  error onto the sending socket and throws `SocketException` WSAECONNRESET (10054) on that socket's NEXT send. The Galaxy XR viewer produces exactly
  that reply whenever its app leaves the TOP process state (minimize, off-head), so a routine minimize used to end the fragmenter loop and black out
  every stream until the server was restarted, with nothing logged (issue #41). Two defences, keep both: `UdpVideoSenderAdapter` clears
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

### Open future work

- **CUDA filter chain.** When on-GPU scaling becomes a need (e.g. a resolution-adaptive ladder), the next addition is a `scale_cuda` filter inserted
  between the converter and NVENC. This requires adding a CUDA hwaccel device alongside the D3D11VA one and using `hwmap` / `hwupload` to bridge them.
- **AMD AMF encoder.** `Direct3D11DeviceManager` is intentionally encoder-agnostic. An `AmfVideoEncoder` would consume the same manager-owned device
  and accept the same texture-bearing `CapturedFrame`, with AMF's analogue of `hw_frames_ctx` for its surface pool.
- **Cross-process texture sharing.** The v2 coordinator/worker split currently exchanges encoded bitstream chunks between processes. If we ever want to
  share captured textures across processes, that requires `KeyedMutex` + shared handles — significantly more work, not done.

## Build

```bash
dotnet restore
dotnet build
```

### Building on Linux

Only a slice of the solution targets Linux. `WindowStreamServer`, `WindowStream.Server.Tests`, and `WindowStream.Integration.Tests` are Windows-only
(WGC capture, D3D11, MAUI) and are skipped entirely on Linux - do not attempt to build or test them there. The cross-platform slice:

```bash
dotnet build src/WindowStream.Core
dotnet build src/WindowStream.Cli -f net10.0
dotnet test tests/WindowStream.Core.Tests
```

`Directory.Build.props` sets `EnableWindowsTargeting` on non-Windows hosts, so `net10.0-windows10.0.19041.0` targets restore without a per-run `-p:`
override; build only the `net10.0` target framework of `WindowStream.Cli` (`-f net10.0`) since the Windows-flavored build still requires Windows APIs at
run time even though it restores and compiles.

The Android viewer needs `ANDROID_HOME` set to a local Android SDK install (`compileSdk 36`, matching `compileSdk`/`targetSdk` in
`viewer/WindowStreamViewer/app/build.gradle.kts`). The app module declares `sourceCompatibility`/`targetCompatibility`/`jvmTarget` 17, but that is the
bytecode target, not a required toolchain: any JDK the Gradle wrapper accepts will do. On chonkers only Adoptium **JDK 21** works, because the `java`
on PATH is 26 and Android Studio's bundled JBR is 25, and Gradle 8.11.1 rejects both - the JBR rejection in particular surfaces as a failure whose
entire "What went wrong" body is the string `25.0.3`. Build and verify both flavors:

```bash
cd viewer/WindowStreamViewer
./gradlew :app:compilePortableDebugKotlin :app:compileGxrDebugKotlin \
  :app:compilePortableDebugAndroidTestKotlin :app:compileGxrDebugAndroidTestKotlin \
  :app:testPortableDebugUnitTest :app:testGxrDebugUnitTest :app:koverVerify
```

`minSdk` is set per flavor: `portable` reaches down to **29** so it installs on pre-API-30 phones (a Galaxy S9 on Android 10 is the reference device),
while `gxr` stays at **34** because Jetpack XR only exists there. Anything in `src/main/` that touches an API above 29 therefore needs a runtime guard
even though `compileSdk` is 36.

## Test (100% line + branch coverage gate)

```bash
dotnet test
```

Coverage thresholds are enforced via Coverlet in `tests/WindowStream.Core.Tests/WindowStream.Core.Tests.csproj` and will fail the build below 100% line
or branch coverage. Native I/O wrappers (D3D11 COM, FFmpeg, raw sockets) are excluded via `[ExcludeFromCodeCoverage]` with inline rationale; integration
tests cover those paths.

## Conventions

- One type per file.
- Nullable reference types enabled everywhere.
- Full words in identifiers — `maximum`, `configuration`, `sequence`, `arguments` (no `max`, `cfg`, `seq`, `args`).
- `async`/`await` for I/O; `CancellationToken` threaded through public async methods.
- Commit messages in imperative mood. Small, frequent commits.

## Running the demo end-to-end

### Fast path: HMD-camera latency-clock test

For the standard latency measurement (cold start, with HMD on but nothing else running):

```cmd
tools\latency-test
```

(`tools\latency-test.bat` is a one-line wrapper that invokes `tools\record-latency-clock.ps1` with `-ExecutionPolicy Bypass`. Args are forwarded —
e.g. `tools\latency-test -Duration 5 -Hwnd 12345`.)

The script handles adb wifi connect, source-window detection, server launch, and a 4-second frame-flow probe before asking you to go on-head.
Diagnostics on every common failure mode (no HMD, no source window, WGC capture failed, network blocked).

`-Gxr` measures the immersive (Full Space) path and **requires an operator step**: `MainActivity` always starts as a 2D Home Space window, and Full
Space is reachable only through the tab bar's `⛶` toggle, so the step-6 gate makes you type `immersive` to confirm you entered it rather than
accepting a reflex ENTER. That gate is deliberate — the alternative is a run that silently records the 2D path and labels it immersive, which would
corrupt the 2D-vs-immersive comparison this file is built on. Without `-Gxr` the run measures the portable `DemoActivity` path.

### Latency baseline & ground truth metrics

Below is the durable ground truth and software-level end-to-end latency baseline for the GPU-resident pipeline (established on Quest 3 / Galaxy XR):

- **Ground Truth Photon-to-Photon Latency** (Camera-based ground truth via `SpatialExternalSurface` / XR compositor):
  - **p0 (Min)**: **12 ms** (~2 frames at 165 Hz; OCR shows 1-frame delta but shutter catches mid-digit-transition so true floor is ~2 frames)
  - **p50 (Median)**: **17 ms** (~1 frame at 60 fps / ~2.8 frames at 165 Hz)
  - **p95**: **34 ms**
  - **Steady-State Range**: 12–17 ms
- **Windowed vs immersive, back to back (Galaxy XR, measured 2026-09-02 on the same 165 Hz latency-clock source, WGC at 55 fps)**:
  2D Home Space panel p0 **18 ms**, p50 **48 ms**, p95 **97 ms**; immersive Full Space p0 **6 ms**, p50 **24 ms**, p95 **73 ms**. The in-app
  `convert` -> `present` pipeline is the same in both (immersive p50 20 ms), so the roughly 24 ms gap is the SurfaceFlinger + XR compositor hop
  that only the camera sees. This is the number behind the 2D-by-default / immersive-on-demand split. Methodology notes: pass the clock page's
  RENDER fps to `analyze-latency-video.py --clock-rate` (read it off the `-frame.jpg`; 60 vs 165 changes every number 2.75x), filter OCR misreads
  (implausible deltas) before quoting percentiles, and remember that a 165 Hz counter sampled by a 55 fps capture adds about 9 ms of apparent
  latency that is not in the pipeline. The 2026-08-30 windowed run (p50 33 ms on a 60 Hz source) is not directly comparable for that reason.
- **Software-Level End-to-End Latency** (`convert` to `present` timestamps):
  - **p0 (Min)**: **12 ms** (≈2 frames at 165 Hz)
  - **p50 (Median)**: **24 ms** (4 frames at 165 Hz; improved from 28 ms after UDP transport fix, 2026-05-28)
  - **p95**: **73 ms** (occasional compositor hitches; steady-state p95 clusters near 40 ms)

### Low-latency A/B settings

The current low-latency defaults can be changed independently with environment variables. Invalid numeric server values fall back to their defaults.

| Variable | Component | Default | Effect |
| --- | --- | --- | --- |
| `WINDOWSTREAM_NVENC_SURFACES` | Server | `1` | Sets the NVENC input-surface queue size from 1 to 64. |
| `WINDOWSTREAM_NVENC_TUNE` | Server | `ull` | Sets the FFmpeg NVENC `tune` option, such as `ll` or `ull`. |
| `WINDOWSTREAM_NVENC_GOP` | Server | `30` | Sets the encoder GOP length from 1 to 600 frames. |
| `WINDOWSTREAM_NVENC_FPS` | Server | `60` | Sets the encoder frame rate from 1 to 240; bitrate scales with this value. |
| `WINDOWSTREAM_MEDIACODEC_LOW_LATENCY` | Viewer build | `1` | Set to `0` to disable `MediaFormat.KEY_LOW_LATENCY`; other values enable it. |

Server settings are read when a stream and encoder are configured. For example, this PowerShell session compares the default single-surface queue
against four surfaces:

```powershell
$env:WINDOWSTREAM_NVENC_SURFACES = '4'
dotnet run --project src/WindowStream.Cli -f net10.0-windows10.0.19041.0 -- serve
```

Android applications cannot receive a practical per-launch shell environment override, so the viewer variable is captured in `BuildConfig` when
Gradle builds the APK. Rebuild and reinstall the viewer for each side of that comparison:

```bash
WINDOWSTREAM_MEDIACODEC_LOW_LATENCY=0 ./gradlew :app:assemblePortableDebug
```

The manual recipe below is the fallback when the script itself is broken or you want to test something the script doesn't cover.

### Server side (Windows)

1. Install OBS Studio (provides FFmpeg native DLLs) OR manually drop `avcodec-61.dll`, `avutil-59.dll`, `swscale-8.dll`, `swresample-5.dll`,
   `zlib.dll`, `libx264-164.dll` next to the CLI output.
2. **Network profile must be `Private`** on the LAN adapter — Windows Firewall blocks outbound mDNS multicast on `Public`, so the viewer never
   discovers the server:

   ```powershell
   Set-NetConnectionProfile -Name <ssid> -NetworkCategory Private
   ```

3. The server does not add firewall rules itself. Add them once from an elevated PowerShell, scoped to the binary so they survive the
   per-session ephemeral ports (use the CLI exe path you actually run; `dotnet run` executes `windowstream.exe` from the build output):

   ```powershell
   New-NetFirewallRule -DisplayName WindowStream-CLI -Direction Inbound -Program <path>\windowstream.exe -Action Allow -Profile Any
   ```

   Per-port rules are the fallback when a binary rule is impractical:

   ```powershell
   New-NetFirewallRule -DisplayName WindowStream-Session-TCP-<port> -Direction Inbound -LocalPort <tcpPort> -Protocol TCP -Action Allow -Profile Any
   New-NetFirewallRule -DisplayName WindowStream-Session-UDP-<port> -Direction Inbound -LocalPort <udpPort> -Protocol UDP -Action Allow -Profile Any
   ```

   (OS assigns ports per session. `/wrap` removes `WindowStream-Session-*` rules
   at session end.)
4. Start the server (v2 coordinator — `serve` takes no `--hwnd` arg; the viewer picks the window remotely via OPEN_STREAM):

   ```bash
   dotnet run --project src/WindowStream.Cli -f net10.0-windows10.0.19041.0 -- serve
   ```

   The coordinator advertises via mDNS as `<MachineName>._windowstream._tcp` and lists capturable windows in `ServerHello`; the viewer drives
   selection (multi-server, multi-window). Pre-fetch HWNDs from the host with `list` if you want to bypass the picker via the
   `selectedWindowHwnds` adb intent extra below:

   ```bash
   dotnet run --project src/WindowStream.Cli -f net10.0-windows10.0.19041.0 -- list
   # pick HWNDs with active content and even width/height (NV12 needs even
   # dims; sws_scale is gone post-M4, but odd-dim hasn't been re-verified
   # against the GPU video processor + NVENC path — pick even for safety).
   ```

5. Note the IP (your LAN address) and the TCP port in the server banner.

### Viewer side — two Gradle flavors

Build the flavor you want. APK paths changed with the portable-flavor split (commit `211bc15`); the pre-flavor `app-debug.apk` no longer exists.

**Portable flavor** (Quest 3, phones, tablets, Fold, Galaxy XR as 2D window):

```bash
./gradlew :app:assemblePortableDebug
adb install -r viewer/WindowStreamViewer/app/build/outputs/apk/portable/debug/app-portable-debug.apk
# Launcher: tap the WindowStream Viewer icon → auto-connects to the first discovered server. The drawer (≡ in the tab bar)
# holds a Servers section (tap to connect or switch), a manual host:port field, a Retry control, and the window list.
# Or bypass the picker (adb-only) with explicit IP:
adb shell am start -n com.mtschoen.windowstream.viewer/.demo.DemoActivity \
    --es streamHost <pc-lan-ip> --ei streamPort <tcpPort>
# Bypass picker and target one or more HWNDs (one shared control session):
adb shell am start -n com.mtschoen.windowstream.viewer/.demo.DemoActivity \
    --es streamHost <pc-lan-ip> --ei streamPort <tcpPort> \
    --ela selectedWindowHwnds <hwnd1>,<hwnd2>
# DemoActivity resolves each HWND to a v2 windowId via ServerHello.windows.
# Multi-server via adb:
adb shell am start -n com.mtschoen.windowstream.viewer/.demo.DemoActivity \
    --esa streamHosts "<ip1>,<ip2>" --eia streamPorts "<port1>,<port2>"
```

**GXR flavor** (Samsung Galaxy XR / Android XR: 2D Home Space window by default, immersive **spatial window manager** on demand):

```bash
./gradlew :app:assembleGxrDebug
adb install -r viewer/WindowStreamViewer/app/build/outputs/apk/gxr/debug/app-gxr-debug.apk
# Launch (icon-tap, or via adb). Opens as a 2D Home Space window; the tab bar's immersive toggle enters Full Space:
adb shell am start -n com.mtschoen.windowstream.viewer/.app.MainActivity
# Optional: skip discovery / auto-spawn windows by HWND:
adb shell am start -n com.mtschoen.windowstream.viewer/.app.MainActivity \
    --es streamHost <pc-lan-ip> --ei streamPort <tcpPort> \
    --ela selectedWindowHwnds <hwnd1>,<hwnd2>
```

`MainActivity` (the launcher for both flavors) is ONE activity with two presentations. It starts as a 2D Home Space window (the tabbed
shell: server list, manual `host:port`, Retry, window drawer). The tab bar's immersive toggle calls `requestFullSpace()`; the drawer's
**Exit Immersive** calls `requestHomeSpace()`. The presentation follows `LocalSpatialCapabilities.isSpatialUiEnabled`: in Full Space it renders
the spatial window manager (persistent **drawer** panel listing capturable windows, placed 1 m out on a 35-degree bearing to the user's left and
yawed back to face them - pose math and the yaw-sign derivation live in `DrawerPlacement` - plus a connection status line and a **Retry**
control so a dropped connection is recoverable without leaving Full Space; each picked window is its own movable `SpatialExternalSurface`
panel with a **chrome bar**: close, minimize/restore, resize). The control connection, UDP receiver, multiplexer, decoders, and connection
supervisor keep running across the switch. The decoder does not: the dying presentation's surface is destroyed, so its codec is released with it
(`handleSurfaceDestroyed` stops the decoder and clears `runtime.decoder`), and the new presentation's surface starts a fresh decoder plus a
keyframe request (`handleSurfaceCreated` -> `startDecoderForStream`). `MediaCodecDecoder.setOutputSurface` stays the fast path only while the
codec is still alive. Either way a switch costs no reconnect and no `OPEN_STREAM`; the stream, the multiplexer flow, the sink, and the per-window
pipeline scope all survive. `SurfaceTransitionPlanner` holds that decision as pure, unit-tested logic.
Minimize pauses the stream and shrinks the panel (surface stays mounted); resize is viewer-side panel scaling. Architecture:
`SpatialWindowManager` holds pure panel state (unit-tested); the Activity owns per-window runtime resources; `SpatialWindowManagerScene` renders
the Compose-for-XR scene and `TwoDimensionalStreamingShell` the 2D views (both coverage-excluded). Jetpack XR `1.0.0-alpha13`.
**HMD-verified 2026-08-30** (Galaxy XR: launch as 2D window, connect, open a window, toggle into Full Space and back with one control connection
and no stream restart; logcat shows `SurfaceDestroyed`/`SurfaceCreated` and one decoder cycle at each switch). The multi-panel spatial window
manager itself was HMD-verified 2026-05-29 (2 windows streaming concurrently). Every chrome and drawer control is a 56 dp target with a hover/focus outline (#32,
HMD-verified 2026-09-02): the outline fires for the controller and hand ray only (gaze hover is system-drawn), and it is one mid grey,
`HoverFocusAffordance.OUTLINE_COLOR_ARGB`, tuned to clear 3:1 against both the dark panel surface and the light primary fill, because
a ring in either neighbour's colour vanished against it on-head; the unit test pins both ratios. Resize is still stepped shrink/grow
buttons that ride on the chrome bar and jump away from the pointer; drag-to-resize is
[#61](https://gitea.fleet.sticktoitive.net/schoen/WindowStream/issues/61).

Force-stop any flavor with:

```bash
adb shell am force-stop com.mtschoen.windowstream.viewer
```

### Gotchas — capture target selection

- **Static windows emit ≤1 frame.** WGC only delivers frames on content change. Notepad with no typing + no cursor = one frame then silence. Pick a
  window with active content (terminal with spinner, video player, editor with cursor) or v1.x will need to enable cursor capture / timed RedrawWindow.
- **Background browser/game windows self-throttle, and it is TIME-PROGRESSIVE.** A Chromium/Electron/game window that animates via requestAnimationFrame
  keeps feeding WGC only while it keeps painting. Once backgrounded/occluded for a while it stops: measured (spike `wgc-frame-delivery-map`) ~full rate at
  6s background but **1 frame then silence at 30s** background. This starves capture identically to a static window. For Edge `--app` capture targets
  (e.g. integration tests) pass the anti-throttle flags `--disable-background-timer-throttling --disable-backgrounding-occluded-windows
  --disable-renderer-backgrounding --disable-features=CalculateNativeWinOcclusion`. For arbitrary production targets we cannot relaunch with flags;
  the shipped `SourceFrameMonitor` (worker-side cadence detector) and `ChunkCadenceWatchdog` (coordinator safety net) detect the stall and surface
  `STREAM_STALLED` / `STREAM_RESUMED` to the viewer, which banners it per-panel. (Minimized = 0 frames always; offscreen-but-not-minimized
  composes fine.)
- **Windows 11 Store-packaged apps** (Notepad, Terminal) use a launcher process that exits immediately; `Process.Start` returns a stub. Not a demo
  issue but affects test cleanup — snapshot existing PIDs, kill new ones in `finally`.

### Gotchas — Galaxy XR

- **`android.software.xr.immersive` is not a runtime feature.** It is only the manifest `<uses-feature>` filter; `PackageManager.hasSystemFeature`
  returns false for it on the Galaxy XR. The device reports `android.software.xr.api.spatial` (=3) and `android.software.xr.api.openxr`. Gate
  immersive affordances on `LocalSpatialCapabilities` / `SpatialCapabilities`, or on `android.software.xr.api.spatial` if a static check is needed.
- **Radio parks off-head.** HMD Wi-Fi stops routing packets when the proximity sensor reports "off face." Wear it or block the sensor with a card to
  keep it alive during multi-minute tests. Don't leave the card there long — thermal risk.
- **Wi-Fi after OS update.** Toggle Wi-Fi off/on once after a big update — the driver can be wedged with a valid IP but no actual traffic.
- **adb over Wi-Fi across sleep** — connection may drop when HMD sleeps. Reconnect with `adb connect <ip>:5555` after waking.
- **Never leave a codec attached to a destroyed surface.** Once the BufferQueue force-disconnects `API_MEDIA`, the decoder dequeues from a dead
  surface and dies with `err 0x80000000 ... while in state STARTED` within a few hundred milliseconds. Whether the replacement surface arrives
  first is a race, so the codec must be released in the surface-destroyed callback rather than re-pointed afterwards. Related: a `MediaCodec`
  callback runs on the main looper, so an `IllegalStateException` escaping one kills the process. Every codec call inside a callback (and inside
  the decode job) is guarded in `MediaCodecDecoder`.

### Debugging tips

- Server has `Console.Error.WriteLine` diagnostics for capture/encode pump lifecycle, VIEWER_READY registration, per-chunk send counts.
  Redirect `2>&1` to capture.
- Viewer logs — filter with:

  ```bash
  adb logcat -d --pid=$(adb shell pidof com.mtschoen.windowstream.viewer) \
      -s WindowStreamDemo:V MediaCodec:V MediaCodecDecoder:V FRAMECOUNT:V *:E
  ```

  The `FRAMECOUNT` tag emits one line per frame at `stage=reasm` (reassembler complete) and `stage=dec` (output buffer rendered); pair with server
  stderr `[FRAMECOUNT]` lines (`stage=enc`/`stage=frag`) to measure pipeline-depth latency. PTS in microseconds is the join key across server/viewer.
- Frame flow check: `adb shell cat /proc/net/dev | grep wlan0` and watch RX bytes climb; steady 0 → server isn't actually sending → likely
  VIEWER_READY / endpoint issue.

### Diagnostics — pipeline state + JSONL logs

Both apps emit typed `PipelineEvent`s through a `Diagnostics` façade. State boards and event logs live in-app; a rotating JSONL file log persists for
7 days.

**Server file log:** `%LOCALAPPDATA%\WindowStream\logs\server-YYYY-MM-DD.jsonl`. Open via the dashboard's "Open log folder" button, or grep with `jq`:

```bash
jq 'select(.EventType=="WorkerSpawnFailed")' server-2026-05-17.jsonl
```

**Viewer file log:** `<app-external-files>/logs/viewer-YYYY-MM-DD.jsonl`.
Pull via `adb pull /storage/emulated/0/Android/data/com.mtschoen.windowstream.viewer/files/logs/`.

**What's NOT in the pipeline event stream:** `[FRAMECOUNT]` per-frame markers stay on stderr / logcat — they would flood the in-app buffer + balloon
the file. The diagnostic boundary is *stage transitions and errors*, not per-frame.

**Transport events:** `UdpSendFailed` (Warning) carries the stream id, the socket error code, and the message for a datagram the server could not
send. It is rate-limited to one report per failure burst: the first failure is reported, and further failures stay suppressed until a send succeeds,
because a viewer that has stopped listening fails every send. `SendLoopEnded` (Error) fires if the shedder or fragmenter loop ends while the
coordinator is still running; that is always a bug, since a black screen is the only other symptom. `FrameDropped` (Warning) carries the stream id,
the frame's byte length, and the reason the fragmenter refused it; the send loop drops that one frame and carries on with the next.

### Source stall detection

Two complementary detectors watch for source windows that stop producing frames:

- **`SourceFrameMonitor`** (worker-side, primary): watches real WGC frame cadence after eight frames establish it. Its silence cliff is
  `max(1000 ms, 3 * rolling-p90 frame interval)`, so recurring 2 to 3 s gaps from an irregular 1 Hz source remain healthy while a much longer silence
  reports `SOURCE_STALLED`. A resume event reports the full interval from the last delivered frame through the returning frame.
- **`ChunkCadenceWatchdog`** (coordinator-side, safety net): watches chunk arrival on the pipe with a 12 s fallback floor and is suppressed after the
  worker self-reports a stall. If it detects a silent worker first, its resume event likewise reports the full last-chunk-to-returning-chunk interval.

Both surface `PipelineEvent.SourceStalled` / `PipelineEvent.SourceResumed` through the `Diagnostics` facade, and send `STREAM_STALLED` /
`STREAM_RESUMED` control messages to the viewer. The viewer banners the stall per-stream (portable) or per-panel (GXR). `StallCause` values:
`NEVER_STARTED`, `SOURCE_STALLED`, `WORKER_SILENT`. A stall is NOT a `STREAM_STOPPED`: the stream stays alive and may resume.

## Dependency report

Generate with:

```bash
python tools/report-dependencies.py
```

Reads every csproj and the viewer's `libs.versions.toml`, emits a markdown snapshot of production + test packages with resolved versions. The csprojs
and version catalog are the source of truth; don't hand-maintain a separate doc.

## WGC frame-delivery probe

`tools/frame-delivery-probe/` measures WGC frame delivery by window state (foreground, occluded, minimized, offscreen). Validates the stall-detector
thresholds. See `tools/frame-delivery-probe/README.md`.

## Viewer connection robustness

The viewer's connection policy lives in `viewer/.../viewer/connection/`, is pure Kotlin (no Android, no sockets, no sleeping), and is
unit-tested at 100%. `MainActivity` (and its backward-compatible alias `UnifiedStreamingActivity`) runs the `ConnectionDirective`s the supervisor
returns and feeds results back as `ConnectionEvent`s across both 2D Home Space and 3D spatial presentations.

- **Discovery runs for the whole session, with no timeout.** A server that is not up yet simply turns up later. The drawer's manual `host:port` field
  is the escape hatch meanwhile; the last value entered is persisted in SharedPreferences.
- **Reconnect goes back through mDNS, never through a cached port.** The coordinator's TCP control port is ephemeral (`tcpPort 0`) and changes on
  every server restart, so a cached `host:port` for a discovered server is always stale. Manually entered endpoints are the exception: they pin the
  supervisor and are retried verbatim.
- **A connection loss invalidates every discovered entry, and restarts the mDNS browse.** A force-killed server sends no mDNS goodbye, so NsdManager
  never fires `onServiceLost` and will not re-announce the same instance name to the existing browse. Without both halves of this the viewer dials the
  dead port forever (observed on device 2026-08-27: `TcpConnecting port=61568` while the restarted server was on 64877, then silence). After a loss,
  entries stay LISTED but are STALE, and only a resolve that happened after the loss may be dialed - so a fresh `DiscoveryResultReceived` is what
  actually triggers the next dial; the backoff timer just keeps the state machine ticking. A connect *failure* does not invalidate anything: that
  resolve is still current, so the same address is retried.
- **Backoff** is 1 s, 2 s, 4 s, 8 s, capped at 10 s, with unlimited attempts while the activity lives.
- **Server preference** holds for 15 s after a drop: only the same TXT-record hostname is accepted, so a restarting server is not abandoned for a
  neighbouring machine. After that window any discovered server will do.
- **Two identifiers per server, deliberately.** The mDNS instance name keys the discovered-server list because that is what NsdManager reports on
  `onServiceLost`; the TXT-record hostname drives reconnect preference because it survives a restart while the instance name can be renamed by mDNS
  conflict resolution. Service loss is debounced ~2 s, since NsdManager flaps lost/found.
- **Connection loss is detected** from the `TRANSPORT_FAILURE` and `HEARTBEAT_TIMEOUT` error codes `MultiStreamControlClient` emits on its `incoming`
  flow. Losing the connection tears the whole session down (its scope, collectors, panels, and decoders) and reconnects.
- **Connection death is LATCHING state, not an event.** `MultiStreamControlConnection.failure` is a `StateFlow` and is the signal to reconnect off.
  The `incoming` flow has `replay = 0`, so an emission with no subscriber is discarded: a server that hangs up right after SERVER_HELLO reports
  before the activity has wired up its observer, and a fire-and-forget event would be lost for good, stranding the viewer Connected to a dead socket
  with Retry ghosted and auto-connect blocked. Never make this an event again, and route new death paths (heartbeat timeout included) through the
  reporter so they latch too.
- **Every control-plane write must funnel through `TransportFailureReporter`.** A dead socket throws `SocketException: Broken pipe` out of
  `LengthPrefixFraming.writeFrame`, and the heartbeat runs in a coroutine launched into the activity scope: an uncaught throw there reaches Android's
  default handler and **kills the viewer process** (it did, until 2026-08-27). The reporter emits one `TRANSPORT_FAILURE`, closes the socket, and
  no-ops thereafter, because a dead socket fails the reader, the heartbeat, and every pending send at once. Writes rethrow after reporting, so
  callers of `send` get a clean failure. If you add a new control-plane write, it needs the same treatment.
- **A clean server shutdown is EOF, not an exception.** `readFrame` returns null and the reader loop exits normally, so that path reports the loss
  explicitly. Deliberate closes arrive as `CancellationException` instead, which is rethrown rather than reported.
- **The server's ERROR carries no windowId**, so a refused OPEN_STREAM is correlated by request order: the coordinator answers requests in order, and
  the reader retires each request from an explicit FIFO as it routes the answer. (The id IS interpolated into the human-readable message, but parsing
  prose is not a correlation strategy.) Picking "some registered mailbox" instead handed window N's refusal to window 1, which consumed it as its own
  answer and left window N parked forever - reachable any time several windows are opened at once, as reconnect now does.
- **Every dial needs a connect timeout.** `Socket(InetAddress, port)` blocks for as long as the OS keeps retrying the SYN, and Windows Firewall drops
  packets to a closed port silently rather than refusing them - so a dial at a dead port hung forever with no failure, no backoff, and no next attempt.
  `TimeoutAwareSocketFactory` uses `connect(SocketAddress, timeout)` with a 5 s default instead. Hostname resolution happens in the
  `InetSocketAddress` constructor and is NOT covered by that timeout (irrelevant for the IP literals mDNS supplies).
- **Windows are reopened by native handle**, not by window id: a restarted coordinator assigns fresh ids. Windows that no longer exist are skipped
  and counted in the `WindowsReopened` event.
- **The active viewer connection owns every stream it opens.** When that control connection ends, `CoordinatorControlServer` stops all of its active
  workers with `StreamStoppedReason.ViewerDisconnected` before releasing the one-viewer slot. A reconnect opens replacement streams by native
  window handle, so workers never survive for adoption by a later connection.
- **Diagnostics:** `ConnectionLost`, `ReconnectScheduled`, `Reconnected`, and `WindowsReopened` flow through the `Diagnostics` facade like every other
  `PipelineEvent`, so they land in the in-app event log, the state board, and the JSONL file log.

## Testing

Integration tests are the authoritative signal. If an integration test is slow, speed up the setup — do NOT replace it with a unit-level mock that
pretends to verify behavior. Shared fixtures and warm external state are the levers. The general `fast-tests` skill covers cross-project patterns.

Project-specific test notes:

- **CI covers the viewer's compile and unit tests, but never runs the instrumented ones.** `.gitea/workflows/ci.yml`'s `Viewer (Android/Gradle)` job
  compile-checks both flavors' main and androidTest source sets, runs both unit-test tasks, and enforces `koverVerify` — but the runner has no device,
  so `LoopbackEndToEndTest` is compiled and never executed. That gap is not theoretical: it hid an `ECONNREFUSED` regression that unit tests,
  `koverVerify`, the CI job and two reviews all passed, and only an emulator run caught. If your change touches `src/androidTest/`, run
  it yourself with the wrapper:

  ```bash
  tools/device-test.sh
  ```

  The job targets the fleet's `linux-android` runner label (JDK 17, `ANDROID_HOME` with `platforms;android-36`, `build-tools;36.0.0`,
  and `platform-tools`, and a mounted `GRADLE_USER_HOME`). A read-only preflight step verifies those inputs before launching
  Gradle and installs nothing at run time (note: the current runner image still lacks `platform-tools`, tracked in schoen-lab#5114,
  so the preflight rejects unprovisioned runs until that producer image update lands).

- **`tools/device-test.sh` runs the instrumented tests on one attached phone.** The Galaxy S9 on llamabox (API 29) is the reference device; any attached
  phone on API 29 or newer works on a dev machine. The wrapper exists because every machine has its own debug keystore: it uninstalls both viewer
  packages first, since an install over a build signed elsewhere fails and `am instrument` would then run the old build. It also locks the device
  against concurrent runs where `flock` exists. The test does not need the screen awake, so the wrapper leaves device power settings alone.

- **Loopback tests must agree on an address family.** `InetAddress.getLoopbackAddress()` resolves to the IPv6 `::1` on API 36, so a fake server bound
  with it while the client dials the `127.0.0.1` literal is refused outright, and UDP sent to it never reaches an IPv4-bound receiver — silently.
  `FakeWindowStreamServer.IPV4_LOOPBACK` exists so the bind sites and the test's dial cannot drift apart; use it rather than a fresh literal.
- **Integration tests live at `tests/WindowStream.Integration.Tests/`**, `#if WINDOWS`-gated or skipped when hardware is absent (no NVIDIA driver →
  NVENC init skips; no mDNS loopback → that test skips).
- **Notepad cleanup** — Windows 11's Store-packaged Notepad makes `Process.Start("notepad.exe")` return a launcher that exits immediately. Use the
  PID-snapshot pattern in `WgcCaptureSourceSmokeTests` — snapshot existing notepad PIDs, kill any new ones with `entireProcessTree: true` in `finally`.
  Don't regress this.
- **Shared fixtures for CLI+loopback** — when adding more integration tests around `SessionHost`, put them in one xUnit `[Collection]` with an
  `IAsyncLifetime` class fixture that boots the stack once. Per-test cost drops from seconds to milliseconds.
- **Android emulator** — prefer a persistent AVD over Gradle Managed Devices for rapid iteration. GMD is fine for CI; it is expensive locally because
  of per-run cold boot.
- **DPI test matrix** — the server handles DPI internally (`GetDpiForWindow` + physical-pixel encoding per the protocol's DPI handling section).
  Integration tests must cover at least 100% / 125% / 150% / 175% scaling.

## Toolchain and runtime dependencies

- **FFmpeg native DLLs** — v1 stopgap copies them from `$(ProgramFiles)\obs-studio\bin\64bit\` if OBS is installed. Replace with a BtbN-builds
  MSBuild downloader target (planned follow-up). Until then, install OBS Studio OR set `WINDOWSTREAM_SKIP_NVENC=1` to skip encoder-dependent tests.
- **MAUI and .NET 10** — the whole solution targets .NET 10. `WindowStreamServer` targets `net10.0-windows10.0.19041.0` and the rest of the solution
  is `net10.0[;-windows10.0.19041.0]`. Don't try to force the server to `net10.0-windows` — MAUI will refuse.
- **Android SDK** — only `android-36` is installed; `compileSdk`/`targetSdk` are pinned to 36 accordingly. If you add emulator integration work,
  pre-download system images with `sdkmanager` before fanning out agents.

## DPI handling

Server-side responsibility. Read source window DPI via `GetDpiForWindow`, configure the encoder to match WGC's physical output, and advertise
`width`/`height` as physical pixels in `STREAM_STARTED`. `dpiScale` is optional informational metadata. `GetWindowRect`/`GetClientRect` differ
from WGC's actual captured frame size by a few pixels (window chrome, shadows, DPI rounding), so probe WGC for one frame and configure the
encoder from the real `CapturedFrame` dimensions rather than the window rect. Expect per-platform tuning (Windows WinForms/WPF/MAUI/Qt all
handle scaling differently; macOS has its own backing-scale-factor weirdness; cross-platform consistency is a v2 concern).

## Coverage gate configuration

- **.NET (Coverlet)** — set `<CollectCoverage>true</CollectCoverage>` and thresholds directly in each test csproj. On .NET 10 SDK, a
  `Directory.Build.props` `<PropertyGroup Condition="'$(IsTestProject)' == 'true'">` block silently disables collection because `IsTestProject` isn't
  set early enough for VSTest. Don't revert to the conditional form.
- **Kotlin (Kover)** — `viewer/WindowStreamViewer/app/build.gradle.kts` uses `useJacoco()` because the default IntelliJ engine counts synthetic
  kotlinx-serialization `$$serializer` / `$Companion` branches as uncovered. Class exclusions are documented inline with rationale; each new exclusion
  should get a rationale.
- **Coroutine idiom gotcha** — `while (isActive) { delay() }` creates an unreachable while-false branch under cooperative cancellation. Prefer
  restructuring to `while (true) { delay(); … }` over adding a Kover exclusion.

## Quality gate: aislop

This project uses **aislop** as a deterministic quality gate for AI-written code (narrative comments, swallowed exceptions, `as any`, dead stubs,
oversized functions, etc.) across TS/JS, Python, Go, Rust, Ruby, PHP, Java, and C#.

`aislop` is installed globally on this machine (pinned to the fork `mtschoen/aislop`, which adds C#/roslynator support). Call the installed binary
directly — do NOT use `npx aislop`, which pulls upstream from npm with no C# support:

- **Before declaring work complete**, run `aislop scan .` and address findings.
- **Before committing**, run `aislop scan --staged` (staged files only).
- `aislop fix` auto-clears mechanical issues (formatting, unused imports, dead code); `aislop fix --claude` hands the rest back with full context.
- `aislop ci .` is the gate — exits non-zero if the score drops below the threshold in `.aislop/config.yml`. Treat a failing gate like a failing test.

To refresh the pinned binary after new commits land on the fork branch:
`pnpm add -g --allow-build=aislop "github:mtschoen/aislop#feat/csharp-support"`

## Quality gate: JetBrains InspectCode

CI's `Build + Test (Windows)` job runs `jb inspectcode` over `WindowStream.sln` at the fleet pin (resolved from the runner tool store, never
installed at job time) and gates the report with `ci/inspect-gate.ps1`. The gate counts findings under `src/` and `tests/` by rule and fails on any
rule above its allowance in `$Baseline`; the baseline is a worklist of known residuals, so lower it in the same commit that fixes one. It is
PowerShell because the Windows runner has no python. `jb` is only reliable here on Windows (the MAUI server cannot load elsewhere); a Linux run
over `WindowStream.Core`, `WindowStream.Cli` and `WindowStream.Core.Tests` reproduces most findings.

## Cleaning the working tree

`git clean -ffxd` must always be safe to run: it is the check that a checkout still matches a fresh clone, so nothing unrecoverable may live in the
working tree. Every file is either tracked and pushed, or reproducible by re-running a tool. There is no exclude list, because an exclude list leaves
the tree unequal to a fresh clone (defeating the reason for cleaning), and Git offers no mechanism to protect an untracked in-tree file from `clean`
regardless (aliases cannot shadow built-in commands, there is no pre-clean hook, and `-x` overrides `.git/info/exclude`). `.maintenance.json` is
tracked because nothing regenerates its record of actioned and rejected maintenance findings.

What a clean removes in this repository and how each comes back:

| Removed | Restored by |
| --- | --- |
| `bin/` and `obj/` under `src/`, `tests/`, and `tools/frame-delivery-probe/` | `dotnet restore` (`init.ps1` / `init.sh`), then `dotnet build` |
| `viewer/WindowStreamViewer/.gradle/`, `.kotlin/`, `build/`, `app/build/`, `local.properties` | Gradle build (`./gradlew`) or Android Studio sync |
| `tests/**/coverage.cobertura.xml`, `tests/**/coverage.json`, `TestResults/` | `dotnet test` |
| `.claude/AISLOP.md`, `.claude/CLAUDE.md` | `aislop hook install claude --project` (`init.ps1` / `init.sh`) |
| `.claude/settings.local.json` | Re-granted as needed, or re-applied by `schoen-lab-onboard apply auto-memory` (`init.ps1` / `init.sh`) |
| `.aislop/history.jsonl`, `.aislop/session.jsonl`, `.claude/*.sarif`, `.claude/logs/`, `.ruff_cache/`, `.vs/`, `.vscode/`, `.idea/` | Re-running `aislop`, `jb inspectcode`, or opening the IDE |
| `tools/feasibility-recording-*`, `tools/.latency-test-config.json` | Re-running `tools/record-latency-clock.ps1` (`tools\latency-test`) |

### Getting back to work after a clean

From PowerShell (Windows):

```powershell
git clean -ffxd && .\init.ps1          # restore NuGet packages + agent instruction files
git clean -ffxd && .\init.ps1 -Build   # also build WindowStream.sln (Release)
```

From `cmd.exe` (Windows), use `init.bat`, which forwards every argument to `init.ps1` (keep the `.\` prefix: on a machine with
`NoDefaultCurrentDirectoryInExePath=1`, `cmd.exe` does not search the working directory and a bare `init.bat` fails as "not recognized"):

```bat
git clean -ffxd && .\init.bat
git clean -ffxd && .\init.bat -Build
```

From bash (Linux):

```bash
git clean -ffxd && ./init.sh           # restore cross-platform .NET slice + agent instruction files
git clean -ffxd && ./init.sh --build   # also build the cross-platform .NET slice (Release)
```

If `schoen-lab-onboard` (or the `schoen-lab` fallback) is on `PATH`, the init script invokes `apply auto-memory` to re-apply the project-scope
settings that a clean removes from `.claude/settings.local.json`. It is safe to skip when neither command is installed.

Prerequisites checked but not installed - Windows: `.NET 10 SDK` (`dotnet`), `aislop`. Linux: `.NET 10 SDK` (`dotnet`), `aislop`.
