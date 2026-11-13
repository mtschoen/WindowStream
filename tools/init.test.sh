#!/usr/bin/env bash
# Regression test for init.sh: every project-scoped command must run in the repository root,
# even when the script is launched by absolute path from another directory. Runs a copy of
# init.sh in a temp repository mirror with fake dotnet, aislop and provisioner commands.
set -euo pipefail

source_directory="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
work_directory="$(mktemp -d)"
trap 'rm -rf "$work_directory"' EXIT

mkdir -p "$work_directory/repo" "$work_directory/bin" "$work_directory/elsewhere"
cp "$source_directory/../init.sh" "$work_directory/repo/init.sh"
event_log="$work_directory/events.log"

for command_name in dotnet aislop schoen-lab-onboard; do
  cat > "$work_directory/bin/$command_name" <<FAKE
#!/usr/bin/env bash
case "\$*" in --version*) echo 0.0.0; exit 0 ;; esac
echo "$command_name \$* cwd=\$(pwd -P)" >> "$event_log"
FAKE
  chmod +x "$work_directory/bin/$command_name"
done

(cd "$work_directory/elsewhere" && PATH="$work_directory/bin:$PATH" bash "$work_directory/repo/init.sh" >/dev/null)

expected_directory="$(cd "$work_directory/repo" && pwd -P)"
for command_name in aislop schoen-lab-onboard; do
  grep -q "^$command_name .* cwd=$expected_directory\$" "$event_log" \
    || { echo "FAIL: $command_name did not run in the repository root" >&2; cat "$event_log" >&2; exit 1; }
done
echo "PASS: project-scoped commands run in the repository root"

mkdir -p "$work_directory/repo/src"
for help_flag in --help -h; do
  (cd "$work_directory/repo/src" && bash ../init.sh "$help_flag" >"$work_directory/help.out" 2>"$work_directory/help.err") \
    || { echo "FAIL: subdirectory-relative $help_flag invocation failed" >&2; cat "$work_directory/help.err" >&2; exit 1; }
  grep -q '^# Usage:' "$work_directory/help.out" \
    || { echo "FAIL: $help_flag did not print usage" >&2; exit 1; }
  [ ! -s "$work_directory/help.err" ] \
    || { echo "FAIL: $help_flag wrote to stderr" >&2; cat "$work_directory/help.err" >&2; exit 1; }
done
echo "PASS: help works when invoked by relative path from a subdirectory"
