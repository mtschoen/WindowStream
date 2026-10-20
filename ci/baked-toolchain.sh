#!/usr/bin/env bash
# Report which requested CI toolchains the fleet Linux runner image already
# carries at its manifest pin, so a workflow can skip the step that would
# download them (schoen-lab#3353). This is the repository-local copy of
# schoen-lab's ci/baked-toolchain.sh without its uv mode, whose required
# version lives in the monorepo's runner manifest.
#
# Usage: ci/baked-toolchain.sh TOOL... where each TOOL is one of node,
# python, shellcheck and markdownlint_cli2. It writes TOOL=true|false to $GITHUB_OUTPUT for each one. A baked
# node or python is also prepended to $GITHUB_PATH, as actions/setup-node and
# actions/setup-python would do. Outside the fleet image (no image.env, or an
# image built before a tool was baked) every tool reports false and the
# workflow's own setup step runs as before. A probe counts only when its
# command exits zero and prints the pinned version (markdownlint_cli2 is the
# exception: it exits 2 without files, so only its banner counts).
set -euo pipefail

image_env=${FLEET_IMAGE_ENV:-/usr/local/share/fleet-runner/image.env}
: "${GITHUB_OUTPUT:?}" "${GITHUB_PATH:?}"

if [[ -f "$image_env" ]]; then
  # shellcheck source=/dev/null
  source "$image_env"
fi

version_output() {
  local output
  output="$("$@" 2> /dev/null)" || return 1
  printf '%s\n' "$output"
}

baked() {
  local version
  case "$1" in
    node)
      local node_bin="/opt/fleet/node-${FLEET_NODE_VERSION:-}/bin"
      [[ -n "${FLEET_NODE_VERSION:-}" ]] \
        && version="$(version_output "$node_bin/node" --version)" \
        && [[ "$version" == "v$FLEET_NODE_VERSION" ]] \
        && printf '%s\n' "$node_bin" >> "$GITHUB_PATH"
      ;;
    python)
      local python_bin="/opt/fleet/python-${FLEET_PYTHON_VERSION:-}/bin"
      [[ -n "${FLEET_PYTHON_VERSION:-}" ]] \
        && version="$(version_output "$python_bin/python" --version)" \
        && [[ "$version" == "Python $FLEET_PYTHON_VERSION" ]] \
        && printf '%s\n' "$python_bin" >> "$GITHUB_PATH"
      ;;
    shellcheck)
      [[ -n "${SHELLCHECK_MAJOR:-}" ]] \
        && version="$(version_output shellcheck --version)" \
        && [[ "$version" == *"version: $SHELLCHECK_MAJOR."* ]]
      ;;
    markdownlint_cli2)
      # `markdownlint-cli2 --help` prints the banner but exits 2, so the
      # banner on its first line is the whole probe.
      [[ -n "${MARKDOWNLINT_CLI2_VERSION:-}" ]] \
        && command -v markdownlint-cli2 > /dev/null \
        && version="$(markdownlint-cli2 --help 2>&1 | head -n 1 || true)" \
        && [[ "$version" == "markdownlint-cli2 v$MARKDOWNLINT_CLI2_VERSION "* ]]
      ;;
    *)
      printf 'unknown toolchain: %s\n' "$1" >&2
      exit 2
      ;;
  esac
}

if [[ $# -eq 0 ]]; then
  printf 'usage: %s TOOL...\n' "$0" >&2
  exit 2
fi
for tool in "$@"; do
  if baked "$tool"; then
    state=true
  else
    state=false
  fi
  printf '%s=%s\n' "$tool" "$state" >> "$GITHUB_OUTPUT"
  printf 'baked %s: %s\n' "$tool" "$state"
done
