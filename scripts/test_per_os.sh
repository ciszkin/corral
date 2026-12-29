#!/usr/bin/env bash
# corral per-OS bundle suite driver (row 111).
#
# Builds each per-OS installer zip from the source tree, verifies its .sha256 sidecar, checks the
# stable internal jar names and that the UI jar carries only that OS's Skiko native, then extracts
# the zip and runs the existing install and wrapper suites from the extracted bundle. Each leg is
# independent; rows that need a capability this host lacks (for example real cmd.exe or symlinks)
# already print loud named skips inside those suites -- this driver never hides one.
#
# The optional `bridge` leg (item 65) is the transition-only cross-platform bundle: one UI jar
# carrying BOTH linux-x64 and windows-x64 Skiko natives, emitted as the legacy flat
# dist/corral-<version>.zip that pre-per-OS appliers request. It is not part of the default run.
#
# Usage: scripts/test_per_os.sh [--no-build] [linux] [windows] [bridge]
#   --no-build  use the already-staged dist/corral-<version>-<os>.zip (or dist/corral-<version>.zip
#               for the bridge leg) + .sha256 (CI builds them in its explicit leg steps first);
#               default builds each leg via make-installer.sh --zip
# Source-tree only; writes only under dist/, corral-installer/ and a temp dir, and removes the temp.
set -u

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
REPO_ROOT=$(cd "$SCRIPT_DIR/.." && pwd)
NO_BUILD=0
OSES=()
for arg in "$@"; do
  case "$arg" in
    --no-build) NO_BUILD=1;;
    linux|windows|bridge) OSES+=("$arg");;
    -h|--help) echo "Usage: scripts/test_per_os.sh [--no-build] [linux] [windows] [bridge]"; exit 0;;
    *) echo "unknown option: $arg" >&2; exit 2;;
  esac
done
[ "${#OSES[@]}" -gt 0 ] || OSES=(linux windows)

pass=0; fail=0
check() { # check <name> <cmd...>
  local name="$1"; shift
  if "$@"; then printf 'ok %d %s\n' "$((++pass))" "$name"
  else printf 'FAIL %d %s\n' "$((++fail))" "$name"; fi
}

command -v unzip >/dev/null 2>&1 || { echo "ERROR: unzip is required" >&2; exit 1; }
if [ "$NO_BUILD" = 0 ]; then
  command -v zip >/dev/null 2>&1 \
    || { echo "ERROR: zip is required to assemble the per-OS installer archives" >&2; exit 1; }
fi

expected_native() {
  case "$1" in
    linux) printf '%s\n' 'libskiko-linux-x64.so';;
    windows) printf '%s\n' 'skiko-windows-x64.dll';;
    bridge) printf '%s\n' 'libskiko-linux-x64.so' 'skiko-windows-x64.dll';;
    *) return 1;;
  esac
}
jar_natives() { # jar_natives <jar> — sorted native-entry basenames (.so/.dll/.dylib)
  local jar=$1
  [ -f "$jar" ] || return 1
  unzip -Z1 "$jar" 2>/dev/null | sed 's|.*/||' | grep -E '\.(so|dll|dylib)$' | LC_ALL=C sort || true
}
jar_version() { # jar_version <jar>
  local jar=$1 v
  v=$(unzip -p "$jar" corral-version 2>/dev/null | tr -d '\r\n') || return 1
  [ -n "$v" ] || return 1
  printf '%s' "$v"
}
# suite_ok_label <log> — explicit pass count; never tail -1, which can print a bash "Killed" notice
suite_ok_label() {
  local n
  n=$(grep -c '^ok ' "$1" 2>/dev/null || true)
  printf '%s ok' "${n:-0}"
}

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

if [ "$NO_BUILD" = 1 ]; then
  VERSION=$(jar_version "$REPO_ROOT/corral-installer/corral-daemon-all.jar" 2>/dev/null || true)
  if [ -z "$VERSION" ]; then
    VERSION=$(jar_version "$REPO_ROOT/corral-daemon/build/libs/corral-daemon-all.jar" 2>/dev/null || true)
  fi
  if [ -z "$VERSION" ]; then
    echo "ERROR: could not read the staged jar version; build the legs with make-installer.sh first" >&2
    exit 1
  fi
fi

for os in "${OSES[@]}"; do
  echo "=== per-OS bundle: $os ==="
  if [ "$NO_BUILD" = 0 ]; then
    if ! bash "$REPO_ROOT/scripts/make-installer.sh" --zip --os "$os" >"$TMP/build-$os.log" 2>&1; then
      echo "ERROR: make-installer.sh --zip --os $os failed:" >&2
      sed -n '1,120p' "$TMP/build-$os.log" >&2
      exit 1
    fi
    VERSION=$(jar_version "$REPO_ROOT/corral-installer/corral-daemon-all.jar" 2>/dev/null || true)
    if [ -z "$VERSION" ]; then
      echo "ERROR: could not read the built jar version after make-installer.sh --zip --os $os" >&2
      exit 1
    fi
  fi
  if [ "$os" = bridge ]; then
    ZIP="$REPO_ROOT/dist/corral-$VERSION.zip"
  else
    ZIP="$REPO_ROOT/dist/corral-$VERSION-$os.zip"
  fi
  SHA="$ZIP.sha256"
  ZIP_NAME=$(basename "$ZIP")
  check "$os leg: dist zip exists" test -f "$ZIP"
  check "$os leg: .sha256 sidecar exists" test -f "$SHA"
  check "$os leg: checksum verifies the archive" bash -c \
    "( cd '$REPO_ROOT/dist' && sha256sum -c '$ZIP_NAME.sha256' >/dev/null 2>&1 )"

  entries=$(unzip -Z1 "$ZIP" 2>/dev/null || true)
  for stable in corral-daemon-all.jar corral-ui-all.jar install.sh corral adb-wrapper; do
    check "$os leg: zip root carries the stable entry $stable" \
      bash -c "printf '%s\n' \"\$1\" | grep -qx '$stable'" _ "$entries"
  done

  LEG="$TMP/$os"
  mkdir -p "$LEG"
  check "$os leg: archive extracts" unzip -q "$ZIP" -d "$LEG"
  expected=$(expected_native "$os")
  expected_label=$(printf '%s' "$expected" | tr '\n' ' ' | sed 's/ $//')
  actual_natives=$(jar_natives "$LEG/corral-ui-all.jar")
  check "$os leg: UI jar carries only $expected_label" test "$actual_natives" = "$expected"
  # The daemon is OS-agnostic and carries the sqlite-jdbc driver for its own supported OSes; it
  # must carry no Skiko native at all and is byte-identical in both zips (asserted below).
  check "$os leg: daemon jar carries no Skiko native" \
    test -z "$(unzip -Z1 "$LEG/corral-daemon-all.jar" 2>/dev/null | sed 's|.*/||' | grep -iE 'skiko.*\.(so|dll|dylib)$' || true)"
  check "$os leg: both jars report the same corral-version" \
    bash -c "[ \"\$(unzip -p '$LEG/corral-daemon-all.jar' corral-version | tr -d '\\r\\n')\" = '$VERSION' ] && [ \"\$(unzip -p '$LEG/corral-ui-all.jar' corral-version | tr -d '\\r\\n')\" = '$VERSION' ]"
  sha256sum "$LEG/corral-daemon-all.jar" | cut -d' ' -f1 > "$TMP/daemon-$os.sha"
  sha256sum "$ZIP" | cut -d' ' -f1 > "$TMP/zip-$os.sha"

  # The extracted zip is an operator bundle and ships no suites (F5). Copy the suites and the
  # test-only legacy fixtures into the TEMP extraction only, so the existing suites run against
  # this leg's bundle jars + scripts without changing what the zip contains.
  cp "$REPO_ROOT/scripts/test_install.sh" "$LEG/test_install.sh"
  cp "$REPO_ROOT/scripts/test_wrapper.sh" "$LEG/test_wrapper.sh"
  mkdir -p "$LEG/tests"
  cp -R "$REPO_ROOT/tests/fixtures" "$LEG/tests/fixtures"
  chmod +x "$LEG/test_install.sh" "$LEG/test_wrapper.sh"

  CORRAL_PER_OS_LEG="$os" bash "$LEG/test_install.sh" >"$TMP/install-$os.log" 2>&1; install_rc=$?
  if [ "$install_rc" -ne 0 ]; then
    grep '^FAIL' "$TMP/install-$os.log" >&2 || tail -40 "$TMP/install-$os.log" >&2
  fi
  check "$os leg: extracted-bundle install suite exits 0 (exit $install_rc, $(suite_ok_label "$TMP/install-$os.log"))" \
    test "$install_rc" -eq 0

  CORRAL_PER_OS_LEG="$os" bash "$LEG/test_wrapper.sh" >"$TMP/wrapper-$os.log" 2>&1; wrapper_rc=$?
  if [ "$wrapper_rc" -ne 0 ]; then
    grep '^FAIL' "$TMP/wrapper-$os.log" >&2 || tail -40 "$TMP/wrapper-$os.log" >&2
  fi
  check "$os leg: extracted-bundle wrapper suite exits 0 (exit $wrapper_rc, $(suite_ok_label "$TMP/wrapper-$os.log"))" \
    test "$wrapper_rc" -eq 0
done

if [ "${#OSES[@]}" -gt 1 ] && [ -f "$TMP/daemon-linux.sha" ] && [ -f "$TMP/daemon-windows.sha" ]; then
  check "both legs ship the identical OS-agnostic daemon jar" \
    cmp -s "$TMP/daemon-linux.sha" "$TMP/daemon-windows.sha"
  check "linux and windows zips are distinct archives" \
    bash -c "[ \"\$(cat '$TMP/zip-linux.sha')\" != \"\$(cat '$TMP/zip-windows.sha')\" ]"
fi

# Workflow validation (row 111): one tag carries both legs, and both zips + both sidecars are
# checked before the release summary / publish step.
CI_WF="$REPO_ROOT/.github/workflows/ci.yml"
RELEASE_WF="$REPO_ROOT/.github/workflows/release.yml"
check "ci/release: both workflows build both OS legs" bash -c \
  "grep -qF 'for os in linux windows; do' '$CI_WF' && grep -qF 'for os in linux windows; do' '$RELEASE_WF'"
check "release: publish uploads both zips and both sidecars from the one tag" bash -c \
  "grep -qF '\"\$LINUX_ZIP\" \"\$LINUX_ZIP.sha256\"' '$RELEASE_WF' && grep -qF '\"\$WINDOWS_ZIP\" \"\$WINDOWS_ZIP.sha256\"' '$RELEASE_WF'"
check "release: staged summary verifies both OS assets and sidecars before publish" bash -c \
  "grep -qF 'missing staging checksum \$ZIP.sha256' '$RELEASE_WF' && grep -qF 'Both OS assets and both sidecars are staged' '$RELEASE_WF'"
check "docs: README and CUTOVER name both per-OS assets" bash -c \
  "grep -qF 'corral-<version>-linux.zip' '$REPO_ROOT/README.md' && grep -qF 'corral-<version>-windows.zip' '$REPO_ROOT/README.md' && grep -qF 'corral-<version>-linux.zip' '$REPO_ROOT/CUTOVER.md' && grep -qF 'corral-<version>-windows.zip' '$REPO_ROOT/CUTOVER.md'"
check "item65: ci/release build the bridge leg separately and gate its natives" bash -c \
  "grep -qF -- '--os bridge' '$CI_WF' && grep -qF -- '--os bridge' '$RELEASE_WF' && grep -qF -- '-Pcorral.targetOs=bridge' '$CI_WF' && grep -qF -- '-Pcorral.targetOs=bridge' '$RELEASE_WF'"
check "item65: release ships the bridge only behind the explicit ship_bridge input (default false)" bash -c \
  "grep -qF 'ship_bridge:' '$RELEASE_WF' && grep -A4 'ship_bridge:' '$RELEASE_WF' | grep -qF 'default: false' && grep -qF \"if: env.SHIP_BRIDGE == 'true'\" '$RELEASE_WF'"
check "item65: both per-OS suites accept CORRAL_PER_OS_LEG=bridge with both desktop natives" bash -c \
  "grep -F 'bridge) expected_native=' '$REPO_ROOT/scripts/test_install.sh' | grep -qF 'libskiko-linux-x64.so skiko-windows-x64.dll' && grep -F 'bridge) expected_native=' '$REPO_ROOT/scripts/test_wrapper.sh' | grep -qF 'libskiko-linux-x64.so skiko-windows-x64.dll'"
check "item65: CUTOVER documents the legacy flat bridge and the versions it covers" bash -c \
  "grep -qF 'corral-<version>.zip' '$REPO_ROOT/CUTOVER.md' && grep -qF '0.1.10 and older' '$REPO_ROOT/CUTOVER.md' && grep -qF 'transition-only' '$REPO_ROOT/CUTOVER.md'"

printf '\n%d passed, %d failed\n' "$pass" "$fail"
exit "$fail"
