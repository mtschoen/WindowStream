#!/usr/bin/env bash
# Regression tests for tools/device-test.sh locking. Runs a copy of the wrapper inside a temp
# repository mirror with a fake SDK (ANDROID_HOME) and a fake gradlew, so no real device is touched.
# The harness owns SDK discovery: the wrapper reads only ANDROID_HOME and then PATH, so every
# invocation points ANDROID_HOME at the fake SDK and clears ANDROID_SDK_ROOT.
set -euo pipefail

source_directory="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
work_directory="$(mktemp -d)"
serial="fake-$$-$RANDOM"
lock_file="/tmp/windowstream-device-test-$serial.lock"
event_log="$work_directory/events.log"
background_processes=()

# shellcheck disable=SC2329 # invoked through the EXIT trap
cleanup() {
  local process
  for process in "${background_processes[@]:-}"; do
    [[ -n "$process" ]] || continue
    kill "$process" 2>/dev/null || true
    wait "$process" 2>/dev/null || true
  done
  rm -f "$lock_file"
  rm -rf "$work_directory"
}
trap cleanup EXIT

mkdir -p "$work_directory/repo/tools" "$work_directory/repo/viewer/WindowStreamViewer" "$work_directory/sdk/platform-tools"
cp "$source_directory/device-test.sh" "$work_directory/repo/tools/device-test.sh"
wrapper="$work_directory/repo/tools/device-test.sh"

cat > "$work_directory/sdk/platform-tools/adb" <<FAKE
#!/usr/bin/env bash
case "\$*" in
  *get-state*) echo device ;;
  *getprop*ro.product.model*) echo FakePhone ;;
  *getprop*) echo 29 ;;
  *uninstall*) echo "uninstall \$*" >> "$event_log" ;;
  devices) printf 'List of devices attached\n%s\tdevice\n' "$serial" ;;
esac
FAKE
cat > "$work_directory/repo/viewer/WindowStreamViewer/gradlew" <<FAKE
#!/usr/bin/env bash
echo "gradlew \$*" >> "$event_log"
FAKE
chmod +x "$work_directory/sdk/platform-tools/adb" "$work_directory/repo/viewer/WindowStreamViewer/gradlew"

# shellcheck disable=SC2329 # invoked through declare -f inside bash -c
run_wrapper() {
  env -u ANDROID_SDK_ROOT ANDROID_HOME="$work_directory/sdk" ANDROID_SERIAL="$serial" bash "$wrapper"
}

export work_directory serial wrapper

failures=0
report() {
  if [[ "$1" == "0" ]]; then echo "PASS: $2"; else echo "FAIL: $2"; failures=$((failures + 1)); fi
}
reset_state() {
  rm -f "$lock_file" "$event_log"
  : > "$event_log"
}

# (a) A symlink at the lock path is refused before any device mutation.
reset_state
target="$work_directory/symlink-target"
echo "untouched" > "$target"
ln -s "$target" "$lock_file"
outcome=0
symlink_output="$work_directory/symlink.out"
timeout 20 bash -c "$(declare -f run_wrapper); run_wrapper" >"$symlink_output" 2>&1 || outcome=$?
result=0
[[ "$outcome" -ne 0 && "$outcome" -ne 124 ]] || result=1
[[ "$(cat "$target")" == "untouched" ]] || result=1
[[ ! -s "$event_log" ]] || result=1
grep -q "symlink or not a regular file" "$symlink_output" || result=1
report "$result" "symlink at lock path is refused without mutation"

# (b) A second run waits for the holder, then proceeds without replacing the lock file.
reset_state
: >> "$lock_file"
inode_before="$(stat -c %i "$lock_file")"
( exec 8<"$lock_file"; flock 8; exec sleep 60 ) &
holder=$!
background_processes+=("$holder")
for _ in $(seq 1 100); do
  flock -n "$lock_file" true 2>/dev/null || break
  sleep 0.1
done
output_file="$work_directory/wrapper.out"
timeout 30 bash -c "$(declare -f run_wrapper); run_wrapper" > "$output_file" 2>&1 &
waiter=$!
background_processes+=("$waiter")
result=0
saw_message=0
for _ in $(seq 1 100); do
  if grep -q "waiting for another device-test run" "$output_file" 2>/dev/null; then saw_message=1; break; fi
  sleep 0.1
done
[[ "$saw_message" -eq 1 ]] || result=1
[[ ! -s "$event_log" ]] || result=1
kill "$holder" 2>/dev/null || true
wait "$holder" 2>/dev/null || true
wait_status=0
wait "$waiter" || wait_status=$?
[[ "$wait_status" -eq 0 ]] || result=1
grep -q "^uninstall" "$event_log" || result=1
grep -q "^gradlew" "$event_log" || result=1
[[ "$(stat -c %i "$lock_file")" == "$inode_before" ]] || result=1
report "$result" "contended run waits, then proceeds, lock inode unchanged"

# (c) An existing 0644 lock file owned by the caller is opened without truncation.
reset_state
printf 'keep-me' > "$lock_file"
chmod 0644 "$lock_file"
outcome=0
timeout 30 bash -c "$(declare -f run_wrapper); run_wrapper" >/dev/null 2>&1 || outcome=$?
result=0
[[ "$outcome" -eq 0 ]] || result=1
[[ "$(cat "$lock_file")" == "keep-me" ]] || result=1
report "$result" "existing 0644 lock file survives untruncated"

exit "$failures"
