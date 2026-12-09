# Gotchas, debugging and diagnostics

Linked from AGENTS.md.

## Gotchas: capture target selection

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
  issue but affects test cleanup - snapshot existing PIDs, kill new ones in `finally`.

## Gotchas: Galaxy XR

- **`android.software.xr.immersive` is not a runtime feature.** It is only the manifest `<uses-feature>` filter; `PackageManager.hasSystemFeature`
  returns false for it on the Galaxy XR. The device reports `android.software.xr.api.spatial` (=3) and `android.software.xr.api.openxr`. Gate
  immersive affordances on `LocalSpatialCapabilities` / `SpatialCapabilities`, or on `android.software.xr.api.spatial` if a static check is needed.
- **Radio parks off-head.** HMD Wi-Fi stops routing packets when the proximity sensor reports "off face." Wear it or block the sensor with a card to
  keep it alive during multi-minute tests. Don't leave the card there long - thermal risk.
- **Wi-Fi after OS update.** Toggle Wi-Fi off/on once after a big update - the driver can be wedged with a valid IP but no actual traffic.
- **adb over Wi-Fi across sleep** - connection may drop when HMD sleeps. Reconnect with `adb connect <ip>:5555` after waking.
- **Never leave a codec attached to a destroyed surface.** Once the BufferQueue force-disconnects `API_MEDIA`, the decoder dequeues from a dead
  surface and dies with `err 0x80000000 ... while in state STARTED` within a few hundred milliseconds. Whether the replacement surface arrives
  first is a race, so the codec must be released in the surface-destroyed callback rather than re-pointed afterwards. Related: a `MediaCodec`
  callback runs on the main looper, so an `IllegalStateException` escaping one kills the process. Every codec call inside a callback (and inside
  the decode job) is guarded in `MediaCodecDecoder`.

## Debugging tips

- Server has `Console.Error.WriteLine` diagnostics for capture/encode pump lifecycle, VIEWER_READY registration, per-chunk send counts.
  Redirect `2>&1` to capture.
- Viewer logs - filter with:

  ```bash
  adb logcat -d --pid=$(adb shell pidof com.mtschoen.windowstream.viewer) \
      -s WindowStreamDemo:V MediaCodec:V MediaCodecDecoder:V FRAMECOUNT:V *:E
  ```

  The `FRAMECOUNT` tag emits one line per frame at `stage=reasm` (reassembler complete) and `stage=dec` (output buffer rendered); pair with server
  stderr `[FRAMECOUNT]` lines (`stage=enc`/`stage=frag`) to measure pipeline-depth latency. PTS in microseconds is the join key across server/viewer.
- Frame flow check: `adb shell cat /proc/net/dev | grep wlan0` and watch RX bytes climb; steady 0 → server isn't actually sending → likely
  VIEWER_READY / endpoint issue.

## Diagnostics: pipeline state and JSONL logs

Both apps emit typed `PipelineEvent`s through a `Diagnostics` façade. State boards and event logs live in-app; a rotating JSONL file log persists for
7 days.

**Server file log:** `%LOCALAPPDATA%\WindowStream\logs\server-YYYY-MM-DD.jsonl`. Open via the dashboard's "Open log folder" button, or grep with `jq`:

```bash
jq 'select(.EventType=="WorkerSpawnFailed")' server-2026-05-17.jsonl
```

**Viewer file log:** `<app-external-files>/logs/viewer-YYYY-MM-DD.jsonl`.
Pull via `adb pull /storage/emulated/0/Android/data/com.mtschoen.windowstream.viewer/files/logs/`.

**What's NOT in the pipeline event stream:** `[FRAMECOUNT]` per-frame markers stay on stderr / logcat - they would flood the in-app buffer + balloon
the file. The diagnostic boundary is *stage transitions and errors*, not per-frame.

**Transport events:** `UdpSendFailed` (Warning) carries the stream id, the socket error code, and the message for a datagram the server could not
send. It is rate-limited to one report per failure burst: the first failure is reported, and further failures stay suppressed until a send succeeds,
because a viewer that has stopped listening fails every send. `SendLoopEnded` (Error) fires if the shedder or fragmenter loop ends while the
coordinator is still running; that is always a bug, since a black screen is the only other symptom. `FrameDropped` (Warning) carries the stream id,
the frame's byte length, and the reason the fragmenter refused it; the send loop drops that one frame and carries on with the next.
