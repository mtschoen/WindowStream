# WindowStream

## Repository layout

- `src/WindowStream.Core/` - multi-targeted library (`net10.0`, `net10.0-windows10.0.19041.0`). Protocol, session, discovery, capture/encode interfaces.
- `src/WindowStreamServer/` - .NET MAUI picker GUI (Windows target in v1).
- `src/WindowStream.Cli/` - headless console application.
- `tests/WindowStream.Core.Tests/` - unit tests (xUnit, Coverlet).
- `tests/WindowStream.Integration.Tests/` - capture/encode smoke tests, Windows-only.

## Architecture (server-side pipeline)

Captured frames stay on the GPU all the way through the encoder. Only the encoded H.264 bitstream is read back to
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
and no per-frame CPU staging readback.

`[FRAMECOUNT]` instrumentation: the server emits `stage=convert` (in `WgcFrameConverter`) and `stage=enc` (in `FFmpegNvencEncoder`); the viewer emits
`stage=reasm`, `stage=dec`, and `stage=present` (the last via a `Choreographer.postFrameCallback` in `MediaCodecDecoder`, timestamping actual scanout
rather than buffer-release). All five share the same `ptsUs` axis (microseconds since capture start, threaded through `CapturedFrame`, encoder pts, and
the H.264 frame PTS) and `wallMs` axis (Unix-epoch ms), so end-to-end cap → present joins are exact per-frame.

## Invariants (details in `docs/design-notes.md`)

- `WgcFrameConverter.Convert` must finish `VideoProcessorBlt` synchronously inside `OnFrameArrived` (WGC reuses pool textures).
- The shared `ID3D11Device` keeps `D3D11_CREATE_DEVICE_VIDEO_SUPPORT`; NV12 pool textures keep `D3D11_BIND_RENDER_TARGET` and `D3D11_BIND_SHADER_RESOURCE`.
- The wire packet header is 28 bytes with 16-bit fragment counters; `PacketHeader.cs` and the viewer's `PacketHeader.kt` change together or not at all.
- `UdpVideoSenderAdapter` clears `SIO_UDP_CONNRESET` and `FragmenterSendLoop` guards every send; keep both.
- `FragmentReassembler` (Kotlin) and `NalReassembler` (C#) mutate state only under their synchronization monitor.
- Viewer connection death is latching state (`MultiStreamControlConnection.failure`), and every control-plane write goes through `TransportFailureReporter` (`docs/viewer-connection.md`).

## Reference docs

Read on demand:

- `docs/design-notes.md` - FFmpeg/OBS dependency, design notes, open future work, stall detection, DPI handling, WGC probe.
- `docs/demo-and-latency.md` - running the demo, latency-clock test, baselines, A/B env vars, server and viewer setup.
- `docs/gotchas-and-debugging.md` - capture-target and Galaxy XR gotchas, logcat, JSONL diagnostics.
- `docs/viewer-connection.md` - viewer discovery, reconnect and failure-handling rules.
- `docs/testing.md` - CI scope, device tests, fixtures and test-matrix notes.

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
- Full words in identifiers - `maximum`, `configuration`, `sequence`, `arguments` (no `max`, `cfg`, `seq`, `args`).
- `async`/`await` for I/O; `CancellationToken` threaded through public async methods.
- Commit messages in imperative mood. Small, frequent commits.

## Dependency report

Generate with:

```bash
python tools/report-dependencies.py
```

Reads every csproj and the viewer's `libs.versions.toml`, emits a markdown snapshot of production + test packages with resolved versions. The csprojs
and version catalog are the source of truth; don't hand-maintain a separate doc.

## Toolchain and runtime dependencies

- **FFmpeg native DLLs** - copied from `$(ProgramFiles)\obs-studio\bin\64bit\` if OBS is installed. Install OBS Studio OR set `WINDOWSTREAM_SKIP_NVENC=1` to skip encoder-dependent tests.
- **MAUI and .NET 10** - the whole solution targets .NET 10. `WindowStreamServer` targets `net10.0-windows10.0.19041.0` and the rest of the solution
  is `net10.0[;-windows10.0.19041.0]`. Don't try to force the server to `net10.0-windows` - MAUI will refuse.
- **Android SDK** - only `android-36` is installed; `compileSdk`/`targetSdk` are pinned to 36 accordingly. If you add emulator integration work,
  pre-download system images with `sdkmanager` before fanning out agents.

## Coverage gate configuration

- **.NET (Coverlet)** - set `<CollectCoverage>true</CollectCoverage>` and thresholds directly in each test csproj. On .NET 10 SDK, a
  `Directory.Build.props` `<PropertyGroup Condition="'$(IsTestProject)' == 'true'">` block silently disables collection because `IsTestProject` isn't
  set early enough for VSTest. Don't revert to the conditional form.
- **Kotlin (Kover)** - `viewer/WindowStreamViewer/app/build.gradle.kts` uses `useJacoco()` because the default IntelliJ engine counts synthetic
  kotlinx-serialization `$$serializer` / `$Companion` branches as uncovered. Class exclusions are documented inline with rationale; each new exclusion
  should get a rationale.
- **Coroutine idiom gotcha** - `while (isActive) { delay() }` creates an unreachable while-false branch under cooperative cancellation. Prefer
  restructuring to `while (true) { delay(); … }` over adding a Kover exclusion.

## Quality gate: aislop

This project uses **aislop** as a deterministic quality gate for AI-written code (narrative comments, swallowed exceptions, `as any`, dead stubs,
oversized functions, etc.) across TS/JS, Python, Go, Rust, Ruby, PHP, Java, and C#.

`aislop` is installed globally on this machine (pinned to the fork `mtschoen/aislop`, which adds C#/roslynator support). Call the installed binary
directly - do NOT use `npx aislop`, which pulls upstream from npm with no C# support:

- **Before declaring work complete**, run `aislop scan .` and address findings.
- **Before committing**, run `aislop scan --staged` (staged files only).
- `aislop fix` auto-clears mechanical issues (formatting, unused imports, dead code); `aislop fix --claude` hands the rest back with full context.
- `aislop ci .` is the gate - exits non-zero if the score drops below the threshold in `.aislop/config.yml`. Treat a failing gate like a failing test.

To refresh the pinned binary:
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
