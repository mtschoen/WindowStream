#!/usr/bin/env bash
# Runs the Android viewer's instrumented tests on one physically attached device.
set -euo pipefail

repository_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
viewer_directory="$repository_root/viewer/WindowStreamViewer"

adb_binary=""
if [[ -n "${ANDROID_HOME:-}" ]]; then
  for candidate in "$ANDROID_HOME/platform-tools/adb" "$ANDROID_HOME/platform-tools/adb.exe"; do
    if [[ -x "$candidate" ]]; then
      adb_binary="$candidate"
      break
    fi
  done
fi
if [[ -z "$adb_binary" ]]; then
  adb_binary="$(command -v adb || true)"
fi
if [[ -z "$adb_binary" ]]; then
  echo "error: adb not found. Set ANDROID_HOME to an Android SDK or put adb on PATH." >&2
  exit 1
fi

if [[ -z "${ANDROID_SERIAL:-}" ]]; then
  attached="$("$adb_binary" devices | tr -d '\r' | tail -n +2 | awk 'NF')"
  ready_serials="$(printf '%s\n' "$attached" | awk '$2 == "device" {print $1}')"
  ready_count="$(printf '%s\n' "$ready_serials" | awk 'NF' | wc -l | tr -d ' ')"
  if [[ "$ready_count" -ne 1 ]]; then
    echo "error: expected exactly one attached device in state 'device', found $ready_count." >&2
    echo "adb sees:" >&2
    if [[ -n "$attached" ]]; then
      printf '%s\n' "$attached" | sed 's/^/  /' >&2
    else
      echo "  (nothing)" >&2
    fi
    echo "Set ANDROID_SERIAL to choose a device; 'unauthorized' means accept the USB debugging prompt on the phone." >&2
    exit 1
  fi
  ANDROID_SERIAL="$ready_serials"
fi
export ANDROID_SERIAL

device_state="$("$adb_binary" -s "$ANDROID_SERIAL" get-state 2>&1 | tr -d '\r' || true)"
if [[ "$device_state" != "device" ]]; then
  echo "error: device '$ANDROID_SERIAL' is not usable (adb get-state: $device_state)." >&2
  exit 1
fi

device_model="$("$adb_binary" -s "$ANDROID_SERIAL" shell getprop ro.product.model | tr -d '\r')"
device_api="$("$adb_binary" -s "$ANDROID_SERIAL" shell getprop ro.build.version.sdk | tr -d '\r')"
echo "device: $ANDROID_SERIAL ($device_model, API $device_api)"

if command -v flock >/dev/null 2>&1; then
  # Contract: the lock lives directly in /tmp (sticky, mode 1777), so only its creator or root can
  # replace it, and the kernel refuses planted symlinks and foreign O_CREAT opens there. The
  # creator is trusted. The fd is read-only so a second user can lock a file the first user created.
  lock_file="/tmp/windowstream-device-test-$ANDROID_SERIAL.lock"
  if [[ -L "$lock_file" || ( -e "$lock_file" && ! -f "$lock_file" ) ]]; then
    echo "error: $lock_file is a symlink or not a regular file; refusing to use it as a lock." >&2
    exit 1
  fi
  if [[ ! -e "$lock_file" ]]; then
    ( umask 022; : >>"$lock_file" ) 2>/dev/null || true
  fi
  if [[ -L "$lock_file" || ! -f "$lock_file" ]]; then
    echo "error: could not create a regular lock file at $lock_file." >&2
    exit 1
  fi
  exec 9<"$lock_file"
  if ! flock -n 9; then
    echo "waiting for another device-test run on $ANDROID_SERIAL to finish ($lock_file)"
    flock 9
  fi
else
  echo "flock not available; not locking the device against concurrent runs"
fi

# Every machine has its own debug keystore, so installing over a build made elsewhere fails
# with INSTALL_FAILED_UPDATE_INCOMPATIBLE and instrumentation would silently run the old build.
for package in com.mtschoen.windowstream.viewer.test com.mtschoen.windowstream.viewer; do
  "$adb_binary" -s "$ANDROID_SERIAL" uninstall "$package" >/dev/null 2>&1 || true
done

cd "$viewer_directory"
./gradlew :app:connectedPortableDebugAndroidTest "$@"
