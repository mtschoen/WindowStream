# Running the demo and latency measurement

Demo recipes, latency baselines, A/B settings and viewer flavors. Linked from AGENTS.md.

## Running the demo end-to-end

## Fast path: HMD-camera latency-clock test

For the standard latency measurement (cold start, with HMD on but nothing else running):

```cmd
tools\latency-test
```

(`tools\latency-test.bat` is a one-line wrapper that invokes `tools\record-latency-clock.ps1` with `-ExecutionPolicy Bypass`. Args are forwarded -
e.g. `tools\latency-test -Duration 5 -Hwnd 12345`.)

The script handles adb wifi connect, source-window detection, server launch, and a 4-second frame-flow probe before asking you to go on-head.
Diagnostics on every common failure mode (no HMD, no source window, WGC capture failed, network blocked).

`-Gxr` measures the immersive (Full Space) path and **requires an operator step**: `MainActivity` always starts as a 2D Home Space window, and Full
Space is reachable only through the tab bar's `⛶` toggle, so the step-6 gate makes you type `immersive` to confirm you entered it rather than
accepting a reflex ENTER. That gate is deliberate - the alternative is a run that silently records the 2D path and labels it immersive, which would
corrupt the 2D-vs-immersive comparison this file is built on. Without `-Gxr` the run measures the portable `DemoActivity` path.

## Latency baseline and ground truth metrics

Below is the durable ground truth and software-level end-to-end latency baseline for the GPU-resident pipeline (established on Quest 3 / Galaxy XR):

- **Ground Truth Photon-to-Photon Latency** (Camera-based ground truth via `SpatialExternalSurface` / XR compositor):
  - **p0 (Min)**: **12 ms** (~2 frames at 165 Hz; OCR shows 1-frame delta but shutter catches mid-digit-transition so true floor is ~2 frames)
  - **p50 (Median)**: **17 ms** (~1 frame at 60 fps / ~2.8 frames at 165 Hz)
  - **p95**: **34 ms**
  - **Steady-State Range**: 12-17 ms
- **Windowed vs immersive, back to back (Galaxy XR, measured on the same 165 Hz latency-clock source, WGC at 55 fps)**:
  2D Home Space panel p0 **18 ms**, p50 **48 ms**, p95 **97 ms**; immersive Full Space p0 **6 ms**, p50 **24 ms**, p95 **73 ms**. The in-app
  `convert` -> `present` pipeline is the same in both (immersive p50 20 ms), so the roughly 24 ms gap is the SurfaceFlinger + XR compositor hop
  that only the camera sees. This is the number behind the 2D-by-default / immersive-on-demand split. Methodology notes: pass the clock page's
  RENDER fps to `analyze-latency-video.py --clock-rate` (read it off the `-frame.jpg`; 60 vs 165 changes every number 2.75x), filter OCR misreads
  (implausible deltas) before quoting percentiles, and remember that a 165 Hz counter sampled by a 55 fps capture adds about 9 ms of apparent
  latency that is not in the pipeline.
- **Software-Level End-to-End Latency** (`convert` to `present` timestamps):
  - **p0 (Min)**: **12 ms** (≈2 frames at 165 Hz)
  - **p50 (Median)**: **24 ms** (4 frames at 165 Hz)
  - **p95**: **73 ms** (occasional compositor hitches; steady-state p95 clusters near 40 ms)

## Low-latency A/B settings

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

## Server side (Windows)

1. Install OBS Studio (provides FFmpeg native DLLs) OR manually drop `avcodec-61.dll`, `avutil-59.dll`, `swscale-8.dll`, `swresample-5.dll`,
   `zlib.dll`, `libx264-164.dll` next to the CLI output.
2. **Network profile must be `Private`** on the LAN adapter - Windows Firewall blocks outbound mDNS multicast on `Public`, so the viewer never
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

   (OS assigns ports per session.)
4. Start the server (v2 coordinator - `serve` takes no `--hwnd` arg; the viewer picks the window remotely via OPEN_STREAM):

   ```bash
   dotnet run --project src/WindowStream.Cli -f net10.0-windows10.0.19041.0 -- serve
   ```

   The coordinator advertises via mDNS as `<MachineName>._windowstream._tcp` and lists capturable windows in `ServerHello`; the viewer drives
   selection (multi-server, multi-window). Pre-fetch HWNDs from the host with `list` if you want to bypass the picker via the
   `selectedWindowHwnds` adb intent extra below:

   ```bash
   dotnet run --project src/WindowStream.Cli -f net10.0-windows10.0.19041.0 -- list
   # pick HWNDs with active content and even width/height (NV12 needs even
   # dims; odd dimensions have not been verified
   # against the GPU video processor + NVENC path - pick even for safety).
   ```

5. Note the IP (your LAN address) and the TCP port in the server banner.

## Viewer side: two Gradle flavors

Build the flavor you want.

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
the Compose-for-XR scene and `TwoDimensionalStreamingShell` the 2D views (both coverage-excluded). Jetpack XR `1.0.0-alpha13`. Every chrome and drawer control is a 56 dp target with a hover/focus outline: the outline fires for the controller and hand ray only (gaze hover is system-drawn), and it is one mid grey,
`HoverFocusAffordance.OUTLINE_COLOR_ARGB`, tuned to clear 3:1 against both the dark panel surface and the light primary fill, because
a ring in either neighbour's colour vanished against it on-head; the unit test pins both ratios. Resize is stepped shrink/grow
buttons on the chrome bar (drag-to-resize is tracked in [issue 61](https://gitea.fleet.sticktoitive.net/schoen/WindowStream/issues/61)).

Force-stop any flavor with:

```bash
adb shell am force-stop com.mtschoen.windowstream.viewer
```
