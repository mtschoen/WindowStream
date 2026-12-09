# Testing notes

Linked from AGENTS.md.

Integration tests are the authoritative signal. If an integration test is slow, speed up the setup - do NOT replace it with a unit-level mock that
pretends to verify behavior. Shared fixtures and warm external state are the levers. The general `fast-tests` skill covers cross-project patterns.

Project-specific test notes:

- **CI covers the viewer's compile and unit tests, but never runs the instrumented ones.** `.gitea/workflows/ci.yml`'s `Viewer (Android/Gradle)` job
  compile-checks both flavors' main and androidTest source sets, runs both unit-test tasks, and enforces `koverVerify` - but the runner has no device,
  so `LoopbackEndToEndTest` is compiled and never executed. If your change touches `src/androidTest/`, run
  it yourself with the wrapper:

  ```bash
  tools/device-test.sh
  ```

  The job targets the fleet's `linux-android` runner label (JDK 17, `ANDROID_HOME` with `platforms;android-36`, `build-tools;36.0.0`,
  and `platform-tools`, and a mounted `GRADLE_USER_HOME`). A read-only preflight step verifies those inputs before launching
  Gradle and installs nothing at run time.

- **`tools/device-test.sh` runs the instrumented tests on one attached phone.** The Galaxy S9 on llamabox (API 29) is the reference device; any attached
  phone on API 29 or newer works on a dev machine. The wrapper exists because every machine has its own debug keystore: it uninstalls both viewer
  packages first, since an install over a build signed elsewhere fails and `am instrument` would then run the old build. It also locks the device
  against concurrent runs where `flock` exists. The test does not need the screen awake, so the wrapper leaves device power settings alone.

- **Loopback tests must agree on an address family.** `InetAddress.getLoopbackAddress()` resolves to the IPv6 `::1` on API 36, so a fake server bound
  with it while the client dials the `127.0.0.1` literal is refused outright, and UDP sent to it never reaches an IPv4-bound receiver - silently.
  `FakeWindowStreamServer.IPV4_LOOPBACK` exists so the bind sites and the test's dial cannot drift apart; use it rather than a fresh literal.
- **Integration tests live at `tests/WindowStream.Integration.Tests/`**, `#if WINDOWS`-gated or skipped when hardware is absent (no NVIDIA driver →
  NVENC init skips; no mDNS loopback → that test skips).
- **Notepad cleanup** - Windows 11's Store-packaged Notepad makes `Process.Start("notepad.exe")` return a launcher that exits immediately. Use the
  PID-snapshot pattern in `WgcCaptureSourceSmokeTests` - snapshot existing notepad PIDs, kill any new ones with `entireProcessTree: true` in `finally`.
  Don't regress this.
- **Shared fixtures for CLI+loopback** - when adding more integration tests around `SessionHost`, put them in one xUnit `[Collection]` with an
  `IAsyncLifetime` class fixture that boots the stack once. Per-test cost drops from seconds to milliseconds.
- **Android emulator** - prefer a persistent AVD over Gradle Managed Devices for rapid iteration. GMD is fine for CI; it is expensive locally because
  of per-run cold boot.
- **DPI test matrix** - the server handles DPI internally (`GetDpiForWindow` + physical-pixel encoding per the protocol's DPI handling section).
  Integration tests must cover at least 100% / 125% / 150% / 175% scaling.
