#!/usr/bin/env bash
# init.sh - restore this checkout to a working state after `git clean -ffxd`.
#
# A deep clean removes everything not tracked, which is safe by design - but two
# things do not come back on their own: the NuGet restore, and the agent
# instruction files the aislop installer generates. This does both for the
# cross-platform .NET slice (WindowStreamServer, WindowStream.Server.Tests, and
# WindowStream.Integration.Tests are Windows-only), and reports any prerequisite
# it cannot install for you.
#
# Usage:
#   git clean -ffxd && ./init.sh
#   git clean -ffxd && ./init.sh --build    # also build the cross-platform .NET slice
#
# Safe to run at any time; every step is idempotent.
# Windows equivalent: init.ps1 / init.bat

set -eu
set -o pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# Project-scoped commands (aislop, the provisioner) act on the current directory, so run
# everything from this checkout no matter where the script was invoked from.
cd "$ROOT"
BUILD=0

for arg in "$@"; do
    case "$arg" in
        --build) BUILD=1 ;;
        -h|--help) sed -n '2,16p' "$ROOT/init.sh"; exit 0 ;;
        *) echo "unknown flag: $arg" >&2; exit 2 ;;
    esac
done

missing=()
completed=()

have() { command -v "$1" >/dev/null 2>&1; }

echo "Checking prerequisites..."

dotnet_available=0
if have dotnet && dotnet_version="$(dotnet --version 2>/dev/null)"; then
    printf '  %-20s %s\n' "dotnet SDK" "$dotnet_version"
    dotnet_available=1
else
    printf '  %-20s %s\n' "dotnet SDK" "MISSING"
    missing+=("dotnet SDK (10.x matching global.json) - https://dotnet.microsoft.com/download")
fi

if have aislop; then
    printf '  %-20s %s\n' "aislop" "$(aislop --version 2>/dev/null)"
    aislop_available=1
else
    printf '  %-20s %s\n' "aislop" "missing"
    missing+=("aislop - see the quality gate section of AGENTS.md for the pinned install command")
    aislop_available=0
fi

echo

if [ "$dotnet_available" -eq 0 ]; then
    echo "Cannot continue without the dotnet SDK." >&2
    if [ "${#missing[@]}" -gt 0 ]; then
        echo
        echo "Missing prerequisites (install manually):" >&2
        for item in "${missing[@]}"; do
            echo "  - $item" >&2
        done
    fi
    exit 1
fi

echo "Restoring NuGet packages (cross-platform slice)..."
dotnet restore "$ROOT/src/WindowStream.Core/WindowStream.Core.csproj"
dotnet restore "$ROOT/src/WindowStream.Cli/WindowStream.Cli.csproj"
dotnet restore "$ROOT/tests/WindowStream.Core.Tests/WindowStream.Core.Tests.csproj"
dotnet restore "$ROOT/tools/frame-delivery-probe/FrameDeliveryProbe.csproj"
completed+=("NuGet packages restored (cross-platform slice)")

if [ "$aislop_available" -eq 1 ]; then
    echo
    echo "Restoring agent instruction files..."
    aislop hook install claude --project
    completed+=(".claude/AISLOP.md and .claude/CLAUDE.md restored")

    # The installer rewrites the tracked .claude/settings.json with LF endings, which can
    # leave git status reporting it modified with no content diff. Restore the file only in
    # that exact case - never when there is a real staged or unstaged content change.
    settings_path=".claude/settings.json"
    if git -C "$ROOT" ls-files --error-unmatch -- "$settings_path" >/dev/null 2>&1 \
        && git -C "$ROOT" diff --quiet -- "$settings_path" \
        && git -C "$ROOT" diff --cached --quiet -- "$settings_path" \
        && [ -n "$(git -C "$ROOT" status --porcelain -- "$settings_path")" ]; then
        git -C "$ROOT" restore -- "$settings_path"
        echo "Normalized line endings the installer left in .claude/settings.json."
    fi
else
    echo
    echo "Skipping agent instruction files: aislop is not installed."
    echo "Install the pinned fork binary (see AGENTS.md), then run: aislop hook install claude --project"
fi

# Optional. A clean removes .claude/settings.local.json, which can hold project-scope
# settings written by external provisioning tooling rather than by hand. If that tooling
# is on PATH, let it re-apply its own settings; otherwise this is skipped and nothing
# here depends on it. Never probe the bare `onboard` name, which collides with the GNOME
# on-screen keyboard binary on Debian and Ubuntu.
provisioner=""
for candidate in schoen-lab-onboard schoen-lab; do
    if have "$candidate"; then provisioner="$candidate"; break; fi
done

if [ -n "$provisioner" ]; then
    echo
    echo "Re-applying provisioned project settings..."
    if "$provisioner" apply auto-memory; then
        completed+=("Project-scope provisioned settings re-applied")
    else
        echo "$provisioner apply auto-memory failed; continuing." >&2
    fi
fi

if [ "$BUILD" -eq 1 ]; then
    echo
    echo "Building cross-platform .NET slice (Release)..."
    dotnet build "$ROOT/src/WindowStream.Core/WindowStream.Core.csproj" -c Release --no-restore
    dotnet build "$ROOT/src/WindowStream.Cli/WindowStream.Cli.csproj" -f net10.0 -c Release --no-restore
    dotnet build "$ROOT/tests/WindowStream.Core.Tests/WindowStream.Core.Tests.csproj" -c Release --no-restore
    completed+=("Cross-platform .NET slice built (Release)")
fi

echo
echo "Done."
for step in "${completed[@]}"; do
    echo "  $step"
done

if [ "${#missing[@]}" -gt 0 ]; then
    echo
    echo "Missing prerequisites (install manually):"
    for item in "${missing[@]}"; do
        echo "  - $item"
    done
fi

if [ "$BUILD" -eq 0 ]; then
    echo
    echo "Next: ./init.sh --build, or dotnet test tests/WindowStream.Core.Tests for the unit test suite."
fi
