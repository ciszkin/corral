#!/usr/bin/env bash
# corral make-installer.sh — build the daemon + ui jars and mirror every shipped scripts/ artifact
# into corral-installer/, verifying content, exec bits, and jar freshness.
# Usage: scripts/make-installer.sh [--check | --zip] [--os linux|windows|bridge]
#   --os <os>  select the packaging leg (linux, windows, or the transition-only bridge leg, which
#              packs both linux-x64 and windows-x64 Skiko natives); default: this build host's OS
#   (default)  ./gradlew :corral-daemon:shadowJar :corral-ui:shadowJar, then copy the jars + scripts/ files
#   --check    verify only, copy nothing; exit non-zero listing any drift
#              (compares each bundle jar to the build jar when present, verifies stable jar names,
#              version agreement, the selected OS leg's Skiko native entries, and any dist zip/sidecar
#              for that leg when present)
#   --zip      build + mirror as the default, then write dist/corral-<version>-<os>.zip and its
#              .sha256. With --os bridge the archive is the legacy flat name dist/corral-<version>.zip
#              (+ .sha256), which pre-per-OS appliers request. The <version> is read from the built
#              jars' own corral-version resource — the string they report — so the archive name can
#              never drift from the jars.
# Source-tree only. Writes only under corral-installer/, corral-daemon/build/, corral-ui/build/,
# and dist/ (with --zip).
set -u

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
REPO_ROOT=$(cd "$SCRIPT_DIR/.." && pwd)
BUNDLE="$REPO_ROOT/corral-installer"
BUILD_JAR="$REPO_ROOT/corral-daemon/build/libs/corral-daemon-all.jar"
BUNDLE_JAR="$BUNDLE/corral-daemon-all.jar"
UI_BUILD_JAR="$REPO_ROOT/corral-ui/build/libs/corral-ui-all.jar"
UI_BUNDLE_JAR="$BUNDLE/corral-ui-all.jar"

# scripts/ files that are NOT shipped in the bundle:
#   make-installer.sh  the mirroring tool itself (source-tree only)
#   cutover.md         the long internal checklist, untracked in git: it stays a source-tree doc, and
#                      the bundle ships the tracked repo-root CUTOVER.md instead (see below)
# Dev-only artifacts an operator does not need (A8 F5): the four suites, the fake binaries they drive
# and the test-only fixtures. The published v0.1.4 zip shipped all of them — 28 entries, and unzip
# printed them onto a stranger's disk. They stay in the repo, where CI and the suites read them.
DEV_ONLY="test_install.sh test_e2e.sh test_wrapper.sh test_demo.sh test_per_os.sh fake-adb fake-emulator"
EXCLUDE="make-installer.sh cutover.md $DEV_ONLY"

CHECK=0
MAKE_ZIP=0
OS=""
OS_EXPLICIT=0
while [ $# -gt 0 ]; do
  case "$1" in
    --check) CHECK=1; shift;;
    --zip) MAKE_ZIP=1; shift;;
    --os)
      [ $# -ge 2 ] || { echo "ERROR: --os needs linux, windows or bridge" >&2; exit 2; }
      OS=$2; shift 2;;
    --os=*) OS=${1#--os=}; shift;;
    -h|--help) echo "Usage: scripts/make-installer.sh [--check|--zip] [--os linux|windows|bridge]"; exit 0;;
    "") shift;;
    *) echo "unknown option: $1" >&2; exit 2;;
  esac
done
if [ "$CHECK" = 1 ] && [ "$MAKE_ZIP" = 1 ]; then
  echo "ERROR: --check and --zip are mutually exclusive" >&2
  exit 2
fi
OS=$(printf '%s' "$OS" | tr 'A-Z' 'a-z')
if [ -z "$OS" ]; then
  case "$(uname -s 2>/dev/null)" in
    Linux*) OS=linux;;
    MINGW*|MSYS*|CYGWIN*) OS=windows;;
    *) echo "ERROR: cannot determine the host OS from uname; pass --os linux|windows|bridge" >&2; exit 1;;
  esac
else
  OS_EXPLICIT=1
fi
case "$OS" in
  linux|windows|bridge) ;;
  *) echo "ERROR: unknown OS '$OS' (supported: linux, windows, bridge)" >&2; exit 2;;
esac

if [ "$CHECK" = 1 ]; then
  [ -d "$BUNDLE" ] || { echo "ERROR: bundle not found: $BUNDLE" >&2; exit 1; }
else
  mkdir -p "$BUNDLE" || { echo "ERROR: cannot create bundle: $BUNDLE" >&2; exit 1; }
fi

drift=0

same_mode() { # same_mode <a> <b> — same executability (all three exec bits)
  [ "$([ -x "$1" ] && echo x)" = "$([ -x "$2" ] && echo x)" ]
}

mirror() { # mirror <src> <name> — copy if needed (default) and report identical/UPDATED
  local src=$1 name=$2 dest="$BUNDLE/$2" label
  if [ ! -f "$dest" ]; then
    label="UPDATED (missing)"
  elif cmp -s "$src" "$dest" && same_mode "$src" "$dest"; then
    label="identical"
  else
    label="UPDATED"
  fi
  if [ "$CHECK" = 0 ] && [ "$label" != "identical" ]; then
    cp -p "$src" "$dest" || { echo "ERROR: copy failed: $name" >&2; exit 1; }
    cmp -s "$src" "$dest" && same_mode "$src" "$dest" \
      || { echo "ERROR: post-copy mismatch: $name" >&2; exit 1; }
  fi
  printf '%s -> %s\n' "$name" "$label"
  [ "$label" = "identical" ] || drift=1
}

need_unzip() {
  command -v unzip >/dev/null 2>&1 \
    || { echo "ERROR: unzip not installed (needed to verify corral-rules inside the jar)" >&2; exit 1; }
}

rules_ok() { # rules_ok <jar> — the embedded rules carry all four gate/identity keys
  local jar=$1 k body
  [ -f "$jar" ] || return 1
  body=$(unzip -p "$jar" corral-rules 2>/dev/null) || return 1
  for k in readonly= valueflags= shell_skip= init_floor=; do
    case "$body" in *"$k"*) ;; *) return 1;; esac
  done
}

jar_version() { # jar_version <jar> — the /corral-version text the build stamps, CR/LF stripped
  local jar=$1 v
  [ -f "$jar" ] || return 1
  v=$(unzip -p "$jar" corral-version 2>/dev/null | tr -d '\r\n') || return 1
  [ -n "$v" ] || return 1
  printf '%s' "$v"
}

jar_manifest_version() { # jar_manifest_version <jar> — the Implementation-Version attribute
  local jar=$1 v
  [ -f "$jar" ] || return 1
  v=$(unzip -p "$jar" META-INF/MANIFEST.MF 2>/dev/null | tr -d '\r' | sed -n 's/^Implementation-Version: //p' | head -1) || return 1
  [ -n "$v" ] || return 1
  printf '%s' "$v"
}

jar_natives() { # jar_natives <jar> — sorted native-entry basenames (.so/.dll/.dylib)
  local jar=$1
  [ -f "$jar" ] || return 1
  unzip -Z1 "$jar" 2>/dev/null | sed 's|.*/||' | grep -E '\.(so|dll|dylib)$' | LC_ALL=C sort || true
}

expected_native() { # expected_native <os> — sorted native-entry basenames for that leg
  case "$1" in
    linux) printf '%s\n' 'libskiko-linux-x64.so';;
    windows) printf '%s\n' 'skiko-windows-x64.dll';;
    # The transition bridge leg: both desktop natives, linux first (LC_ALL=C sort order).
    bridge) printf '%s\n' 'libskiko-linux-x64.so' 'skiko-windows-x64.dll';;
    *) return 1;;
  esac
}

expected_native_list() { # expected_native_list <os> — one-line form for messages
  expected_native "$1" | tr '\n' ' ' | sed 's/ $//'
}

natives_ok() { # natives_ok <jar> <os> — the jar carries exactly the selected leg's native set
  local jar=$1 os=$2 expected actual
  expected=$(expected_native "$os") || return 1
  actual=$(jar_natives "$jar") || return 1
  [ "$actual" = "$expected" ]
}

if [ "$CHECK" = 0 ]; then
  if [ "$OS_EXPLICIT" = 1 ]; then
    (cd "$REPO_ROOT" && ./gradlew :corral-daemon:shadowJar :corral-ui:shadowJar -Pcorral.targetOs="$OS") \
      || { echo "ERROR: shadowJar failed" >&2; exit 1; }
  else
    (cd "$REPO_ROOT" && ./gradlew :corral-daemon:shadowJar :corral-ui:shadowJar) \
      || { echo "ERROR: shadowJar failed" >&2; exit 1; }
  fi
  [ -f "$BUILD_JAR" ] || { echo "ERROR: jar not built: $BUILD_JAR" >&2; exit 1; }
  [ -f "$UI_BUILD_JAR" ] || { echo "ERROR: jar not built: $UI_BUILD_JAR" >&2; exit 1; }
fi

for src in "$SCRIPT_DIR"/*; do
  [ -f "$src" ] || continue
  name=$(basename "$src")
  case " $EXCLUDE " in *" $name "*) continue;; esac
  mirror "$src" "$name"
done

# Repo README (first-class mirrored artifact, not a scripts/ entry): the bundle ships
# no docs of its own, so this carries the emulator API, boot gate and lease semantics.
[ -f "$REPO_ROOT/README.md" ] || { echo "ERROR: missing $REPO_ROOT/README.md" >&2; exit 1; }
mirror "$REPO_ROOT/README.md" "README.md"

# Repo SECURITY.md: the guide links [SECURITY.md](SECURITY.md) from its Updates section, so the
# bundle must carry it beside the guide — a link a bundle-only reader cannot open is a break (the
# same class the missing cutover doc was). The release workflow stages the whole bundle dir.
[ -f "$REPO_ROOT/SECURITY.md" ] || { echo "ERROR: missing $REPO_ROOT/SECURITY.md" >&2; exit 1; }
mirror "$REPO_ROOT/SECURITY.md" "SECURITY.md"

# The bundle redistributes the Apache-2.0 jars and scripts, so the license and NOTICE travel with
# it (the pre-2e2eb643 zip carried LICENSE; mirror both tracked repo-root files).
for doc in LICENSE NOTICE; do
  [ -f "$REPO_ROOT/$doc" ] || { echo "ERROR: missing $REPO_ROOT/$doc" >&2; exit 1; }
  mirror "$REPO_ROOT/$doc" "$doc"
done

# The agent skill: the bundle ships it so a coding agent on the target host can read how to USE
# Corral (the same file install.sh puts at ~/.agents/skills/corral on every host, creating that
# directory when it is absent, and links ~/.claude/skills/corral at it). Nested —
# the skill convention is one directory per skill, SKILL.md inside, named for the skill.
[ -f "$REPO_ROOT/skills/corral/SKILL.md" ] || { echo "ERROR: missing $REPO_ROOT/skills/corral/SKILL.md" >&2; exit 1; }
mkdir -p "$BUNDLE/skills/corral"
mirror "$REPO_ROOT/skills/corral/SKILL.md" "skills/corral/SKILL.md"

# The two legacy SKILL.md fixtures are test-only inputs: test_install.sh reads their bytes, and
# install.sh only carries their sha256. They live under tests/fixtures/ with a README that says so,
# and they are NOT mirrored into the bundle (A8 F5): nothing an operator runs reads them, and a
# bundle-only reader could mistake one for current guidance (both predate the heartbeat, the TTL knob
# and the SIGKILL wording fix). The bytes are pinned by LEGACY_SKILL_SHA and must not change — do not
# add a header to the markdown files.
# A bundle built before this change carries the suites, the fake binaries and the tests/ tree; a
# rebuild must leave none of them, and --check must say so instead of silently passing a stale bundle.
prune() { # prune <name> <why> — remove a dev-only entry (build) or report it (--check)
  local path="$BUNDLE/$1"
  [ -e "$path" ] || return 0
  if [ "$CHECK" = 1 ]; then
    printf '%s -> STALE (%s)\n' "$1" "$2"
    drift=1
  else
    rm -rf "$path" || { echo "ERROR: cannot remove $path" >&2; exit 1; }
    printf '%s -> removed (%s)\n' "$1" "$2"
  fi
}
for name in $DEV_ONLY legacy-skill-pass47.md legacy-skill-pass48.md; do
  prune "$name" 'dev-only, not shipped'
done
prune tests 'test-only fixtures, not shipped'

# The shipped cutover document is the TRACKED repo-root CUTOVER.md. scripts/cutover.md (the long
# internal checklist) is NOT in git, so a bundle built from it is empty in CI and in the release
# workflow — and the README's [CUTOVER.md](CUTOVER.md#updates) link then goes nowhere again. It ships
# under the name and the case the README links to, so the link resolves in an extracted bundle.
[ -f "$REPO_ROOT/CUTOVER.md" ] || { echo "ERROR: missing $REPO_ROOT/CUTOVER.md" >&2; exit 1; }

# Older bundles carried the checklist as a lowercase `cutover.md` (hand-mirrored, and stale). Remove
# it before mirroring: two cutover documents confuse a bundle-only reader, and on a case-insensitive
# filesystem the lowercase name would capture the mirror below. --check reports it as drift.
if ls "$BUNDLE" 2>/dev/null | grep -qx 'cutover.md'; then
  if [ "$CHECK" = 1 ]; then
    printf 'cutover.md -> STALE (a lowercase copy ships beside CUTOVER.md)\n'
    drift=1
  else
    rm -f "$BUNDLE/cutover.md" || { echo "ERROR: cannot remove $BUNDLE/cutover.md" >&2; exit 1; }
    printf 'cutover.md -> removed\n'
  fi
fi

mirror "$REPO_ROOT/CUTOVER.md" "CUTOVER.md"

if [ "$CHECK" = 0 ]; then
  mirror "$BUILD_JAR" "corral-daemon-all.jar"
  mirror "$UI_BUILD_JAR" "corral-ui-all.jar"
  need_unzip
  rules_ok "$BUNDLE_JAR" || { echo "ERROR: $BUNDLE_JAR corral-rules missing gate keys" >&2; exit 1; }
  natives_ok "$UI_BUNDLE_JAR" "$OS" \
    || { echo "ERROR: $UI_BUNDLE_JAR native entries [$(jar_natives "$UI_BUNDLE_JAR" | tr '\n' ' ' | sed 's/ $//')] do not match $OS (expected [$(expected_native_list "$OS")])" >&2; exit 1; }
elif [ ! -f "$BUNDLE_JAR" ]; then
  printf 'corral-daemon-all.jar -> UPDATED (missing)\n'
  drift=1
elif [ -f "$BUILD_JAR" ]; then
  if cmp -s "$BUILD_JAR" "$BUNDLE_JAR"; then
    printf 'corral-daemon-all.jar -> identical\n'
  else
    printf 'corral-daemon-all.jar -> UPDATED (stale vs build)\n'
    drift=1
  fi
else
  need_unzip
  if rules_ok "$BUNDLE_JAR"; then
    printf 'corral-daemon-all.jar -> present (rules ok)\n'
  else
    printf 'corral-daemon-all.jar -> UPDATED (rules missing keys)\n'
    drift=1
  fi
fi

# UI jar: no embedded rules to check, so compare against the build jar when one is present.
if [ "$CHECK" = 1 ]; then
  if [ ! -f "$UI_BUNDLE_JAR" ]; then
    printf 'corral-ui-all.jar -> UPDATED (missing)\n'
    drift=1
  elif [ -f "$UI_BUILD_JAR" ]; then
    if cmp -s "$UI_BUILD_JAR" "$UI_BUNDLE_JAR"; then
      printf 'corral-ui-all.jar -> identical\n'
    else
      printf 'corral-ui-all.jar -> UPDATED (stale vs build)\n'
      drift=1
    fi
  else
    printf 'corral-ui-all.jar -> present\n'
  fi
  if [ -f "$UI_BUNDLE_JAR" ]; then
    need_unzip
    if natives_ok "$UI_BUNDLE_JAR" "$OS"; then
      printf 'corral-ui-all.jar -> native entries ok (%s)\n' "$OS"
    else
      printf 'corral-ui-all.jar -> UPDATED (native entries [%s], expected [%s] for %s)\n' \
        "$(jar_natives "$UI_BUNDLE_JAR" | tr '\n' ' ' | sed 's/ $//')" "$(expected_native_list "$OS")" "$OS"
      drift=1
    fi
  fi
fi

# Both legs use the same version wiring: stable jar names and one version stamp. Compare the two
# jars' corral-version resources and Implementation-Version attributes whenever both are present.
if [ "$CHECK" = 1 ] && [ -f "$BUNDLE_JAR" ] && [ -f "$UI_BUNDLE_JAR" ]; then
  need_unzip
  DV=$(jar_version "$BUNDLE_JAR" || true)
  UIV=$(jar_version "$UI_BUNDLE_JAR" || true)
  DM=$(jar_manifest_version "$BUNDLE_JAR" || true)
  UIM=$(jar_manifest_version "$UI_BUNDLE_JAR" || true)
  if [ -z "$DV" ] || [ -z "$UIV" ] || [ "$DV" != "$UIV" ] || [ -z "$DM" ] || [ "$DM" != "$DV" ] || [ "$UIM" != "$UIV" ]; then
    printf 'version stamp -> UPDATED (corral-version %s/%s, Implementation-Version %s/%s)\n' "$DV" "$UIV" "$DM" "$UIM"
    drift=1
  fi
fi

check_dist_leg() { # check_dist_leg <version> <os> — verify dist zip sidecar + native/stable names when present
  local version=$1 os=$2 dist="$REPO_ROOT/dist"
  local base="corral-$version-$os"
  # The bridge leg is emitted under the legacy flat name pre-per-OS appliers request.
  [ "$os" = bridge ] && base="corral-$version"
  local zip_name="$base.zip" sha_name="$base.zip.sha256"
  local zip="$dist/$zip_name" sha="$dist/$sha_name"
  if [ ! -f "$zip" ] && [ ! -f "$sha" ]; then
    return 0
  fi
  if [ ! -f "$zip" ]; then
    printf 'dist/%s -> UPDATED (sidecar exists without the archive)\n' "$zip_name"
    drift=1
    return 0
  fi
  if [ ! -f "$sha" ]; then
    printf 'dist/%s -> UPDATED (missing sidecar .sha256)\n' "$zip_name"
    drift=1
  elif ( cd "$dist" && sha256sum -c "$sha_name" >/dev/null 2>&1 ); then
    printf 'dist/%s -> checksum ok\n' "$zip_name"
  else
    printf 'dist/%s -> UPDATED (sha256 mismatch or malformed sidecar)\n' "$zip_name"
    drift=1
  fi
  need_unzip
  local entries
  if ! entries=$(unzip -Z1 "$zip" 2>/dev/null); then
    printf 'dist/%s -> UPDATED (unreadable zip archive)\n' "$zip_name"
    drift=1
    return 0
  fi
  local name
  for name in corral-daemon-all.jar corral-ui-all.jar install.sh; do
    if ! printf '%s\n' "$entries" | grep -qx "$name"; then
      printf 'dist/%s -> UPDATED (missing stable entry %s at zip root)\n' "$zip_name" "$name"
      drift=1
    fi
  done
  local tmp
  tmp=$(mktemp)
  if unzip -p "$zip" corral-ui-all.jar > "$tmp" 2>/dev/null; then
    if ! natives_ok "$tmp" "$os"; then
      printf 'dist/%s -> UPDATED (corral-ui-all.jar native entries [%s], expected [%s] for %s)\n' \
        "$zip_name" "$(jar_natives "$tmp" | tr '\n' ' ' | sed 's/ $//')" "$(expected_native_list "$os")" "$os"
      drift=1
    fi
  else
    printf 'dist/%s -> UPDATED (corral-ui-all.jar unreadable inside the zip)\n' "$zip_name"
    drift=1
  fi
  rm -f "$tmp"
}

if [ "$CHECK" = 1 ] && [ -f "$BUNDLE_JAR" ]; then
  CHECK_VERSION=$(jar_version "$BUNDLE_JAR" || true)
  if [ -n "$CHECK_VERSION" ]; then
    check_dist_leg "$CHECK_VERSION" "$OS"
  fi
fi

if [ "$MAKE_ZIP" = 1 ]; then
  need_unzip
  command -v zip >/dev/null 2>&1 \
    || { echo "ERROR: zip not installed (needed to assemble the installer archive)" >&2; exit 1; }
  VERSION=$(jar_version "$BUNDLE_JAR") \
    || { echo "ERROR: $BUNDLE_JAR has no readable corral-version resource" >&2; exit 1; }
  UI_VERSION=$(jar_version "$UI_BUNDLE_JAR") \
    || { echo "ERROR: $UI_BUNDLE_JAR has no readable corral-version resource" >&2; exit 1; }
  [ "$UI_VERSION" = "$VERSION" ] \
    || { echo "ERROR: the jars disagree: corral-daemon-all.jar reports $VERSION, corral-ui-all.jar reports $UI_VERSION" >&2; exit 1; }
  natives_ok "$UI_BUNDLE_JAR" "$OS" \
    || { echo "ERROR: $UI_BUNDLE_JAR native entries [$(jar_natives "$UI_BUNDLE_JAR" | tr '\n' ' ')] do not match $OS" >&2; exit 1; }
  DIST="$REPO_ROOT/dist"
  mkdir -p "$DIST" || { echo "ERROR: cannot create $DIST" >&2; exit 1; }
  ZIP_BASE="corral-$VERSION-$OS"
  # Legacy-named flat bridge: pre-per-OS appliers fetch corral-<version>.zip, not -bridge.zip.
  [ "$OS" = bridge ] && ZIP_BASE="corral-$VERSION"
  ZIP_REL="dist/$ZIP_BASE.zip"
  SHA_REL="dist/$ZIP_BASE.zip.sha256"
  ZIP_ABS="$REPO_ROOT/$ZIP_REL"
  SHA_ABS="$REPO_ROOT/$SHA_REL"
  rm -f "$ZIP_ABS" "$SHA_ABS"
  # Reproducible archive: fixed mtime, sorted entry order, -X (drop extra attributes), -9.
  find "$BUNDLE" -type f -exec touch -h -t 198001010000.00 {} + 2>/dev/null || true
  ( cd "$BUNDLE" && find . -type f | sed 's|^\./||' | LC_ALL=C sort | zip -X -9 -q "$ZIP_ABS" -@ ) \
    || { echo "ERROR: zip failed: $ZIP_ABS" >&2; exit 1; }
  ( cd "$DIST" && sha256sum "$ZIP_BASE.zip" > "$ZIP_BASE.zip.sha256" ) \
    || { echo "ERROR: checksum failed: $SHA_ABS" >&2; exit 1; }
  echo "Built $ZIP_REL"
  echo "Wrote $SHA_REL"
fi

if [ "$CHECK" = 1 ]; then
  # On a Windows host a locally rebuilt jar is NOT byte-comparable with the CI-built one: the Kotlin
  # compiler's class output differs run-to-run there (bytecode-identical, byte-different), so --check
  # reports drift that has nothing to do with the bundle. Name it where the drift is read.
  case "$(uname -s 2>/dev/null)" in
    MINGW*|MSYS*|CYGWIN*)
      echo "note: on Windows, jars rebuilt locally are not byte-comparable with CI-built jars (Kotlin" >&2
      echo "      compiler class output differs run-to-run); treat jar drift here as expected, and verify" >&2
      echo "      --check on the Linux host that builds the release artifact." >&2
      ;;
  esac
  [ "$drift" = 0 ] || { echo "bundle drift detected" >&2; exit 1; }
  echo "bundle up to date"
fi
