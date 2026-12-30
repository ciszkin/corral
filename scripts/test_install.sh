#!/usr/bin/env bash
# corral install/uninstall sandbox suite (L3): everything runs under a temp HOME with fake
# java/adb/systemctl, so the real host (~/.corral, ~/.gradle, ~/bin, SDK, systemd) is never touched.
# Runs from the source tree (builds the jar) or from the deployed bundle (jar beside this script).
set -u

SELF=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
if [ -f "$SELF/corral-daemon-all.jar" ] && [ -f "$SELF/install.sh" ]; then
  SRC="$SELF"; ROOT=""; JAR="$SELF/corral-daemon-all.jar"; UI_JAR="$SELF/corral-ui-all.jar"; BUILD=0
else
  SRC="$SELF"; ROOT=$(cd "$SELF/.." && pwd); JAR="$ROOT/corral-daemon/build/libs/corral-daemon-all.jar"; UI_JAR="$ROOT/corral-ui/build/libs/corral-ui-all.jar"; BUILD=1
fi
# The real host OS for per-OS packaging rows. Resolve it BEFORE the STUB's POSIX `uname` shadows the
# command below: make-installer's default leg and Gradle's default leg both follow the actual host.
case "$(uname -s 2>/dev/null)" in
  Linux*) HOST_OS=linux;;
  MINGW*|MSYS*|CYGWIN*) HOST_OS=windows;;
  *) HOST_OS="";;
esac
OTHER_OS=""
case "$HOST_OS" in linux) OTHER_OS=windows;; windows) OTHER_OS=linux;; esac

pass=0; fail=0
check() { # check <name> <cmd...>
  local name="$1"; shift
  if "$@"; then printf 'ok %d %s\n' "$((++pass))" "$name"
  else printf 'FAIL %d %s\n' "$((++fail))" "$name"; fi
}

# Build before touching HOME — gradle needs the real ~/.gradle cache.
if [ "$BUILD" = 1 ]; then
  (cd "$ROOT" && ./gradlew :corral-daemon:shadowJar :corral-ui:shadowJar >/dev/null 2>&1) || { echo "build failed"; exit 1; }
fi
[ -f "$JAR" ] || { echo "jar not found: $JAR (build it or run beside corral-daemon-all.jar)"; exit 1; }
[ -f "$UI_JAR" ] || { echo "ui jar not found: $UI_JAR (build it or run beside corral-ui-all.jar)"; exit 1; }

# Row 111: the per-OS bundle driver exports the leg it extracted. Verify the bundle carries the
# stable jar names and that the UI jar has only that OS's Skiko native and no foreign OS native.
# Without the env var this is the unchanged host path.
if [ -n "${CORRAL_PER_OS_LEG:-}" ]; then
  case "$CORRAL_PER_OS_LEG" in
    linux) expected_native=libskiko-linux-x64.so;;
    windows) expected_native=skiko-windows-x64.dll;;
    bridge) expected_native=$(printf '%s\n' libskiko-linux-x64.so skiko-windows-x64.dll);;
    *) echo "ERROR: unknown CORRAL_PER_OS_LEG=$CORRAL_PER_OS_LEG" >&2; exit 2;;
  esac
  check "111 leg $CORRAL_PER_OS_LEG: stable jar names present" \
    bash -c "[ -f '$JAR' ] && [ -f '$UI_JAR' ]"
  bundle_natives=$(unzip -Z1 "$UI_JAR" 2>/dev/null | sed 's|.*/||' | grep -E '\.(so|dll|dylib)$' | LC_ALL=C sort || true)
  check "111 leg $CORRAL_PER_OS_LEG: corral-ui-all.jar carries only $expected_native" test "$bundle_natives" = "$expected_native"
  check "111 leg $CORRAL_PER_OS_LEG: daemon jar carries no Skiko native" \
    test -z "$(unzip -Z1 "$JAR" 2>/dev/null | sed 's|.*/||' | grep -iE 'skiko.*\.(so|dll|dylib)$' || true)"
fi

REAL_HOME="${HOME:-}"
TMP=$(mktemp -d)
TMPHOME="$TMP/home"
mkdir -p "$TMPHOME"
cleanup() { rm -rf "$TMP"; }
trap cleanup EXIT

# --- guard rails: every path we assert on is under the temp HOME, never the real one ---
case "$TMPHOME" in
  "$REAL_HOME"|"$REAL_HOME"/*) echo "refusing: sandbox HOME is inside the real HOME" >&2; exit 1;;
esac
[ "$TMPHOME" != "$REAL_HOME" ] || { echo "refusing: sandbox HOME equals real HOME" >&2; exit 1; }

# --- fakes: java 17, SDK adb, systemctl stub (PATH-first) ---
STUB="$TMP/stub"
SDK="$TMPHOME/Android/Sdk/platform-tools"
FAKE_ADB="$SDK/adb"
FAKE_JAVA="$STUB/java"
mkdir -p "$STUB" "$SDK" "$TMPHOME/bin"
printf '%s\n' '#!/bin/sh' 'echo "fake-sdk-adb $@"' > "$FAKE_ADB"
printf '%s\n' '#!/bin/sh' 'echo "openjdk version \"17.0.12\" 2024-07-16" >&2' 'exit 0' > "$FAKE_JAVA"
printf '%s\n' '#!/bin/sh' "echo \"systemctl \$*\" >> \"$TMP/systemctl.log\"" 'exit 0' > "$STUB/systemctl"
# Pin the platform to POSIX for the whole suite so a run on a Windows host still exercises the
# Linux path; the Windows section below overrides this with its own MINGW `uname` first on PATH.
printf '%s\n' '#!/bin/sh' 'echo "Linux"' > "$STUB/uname"
# Row 110: answers-file mode checks need a POSIX `stat -c %a` even on a Windows host where chmod is
# a no-op and every file reads 644. The stub delegates to the real stat unless a row explicitly asks
# for a simulated mode (CORRAL_TEST_ANSWERS_MODE); no production code reads that variable.
REAL_STAT=$(command -v stat 2>/dev/null || true)
if [ -n "$REAL_STAT" ]; then
  cat > "$STUB/stat" <<EOF
#!/bin/sh
if [ "\$1" = "-c" ] && [ "\$2" = "%a" ] && [ -n "\${CORRAL_TEST_ANSWERS_MODE:-}" ]; then
  printf '%s\n' "\$CORRAL_TEST_ANSWERS_MODE"
  exit 0
fi
exec "$REAL_STAT" "\$@"
EOF
  chmod +x "$STUB/stat"
fi
chmod +x "$FAKE_ADB" "$FAKE_JAVA" "$STUB/systemctl" "$STUB/uname"
# Registry stub (Task 5): every simulated-Windows install must resolve reg.exe to this suite's stub,
# never the host's C:\Windows\System32\reg.exe, or a row would write the operator's real HKCU
# Uninstall key. It logs every invocation to $REG_LOG (default $TMP/reg.log) and keeps the values in
# a TSV store ($REG_STORE) so rows and Task 6's uninstall ownership check can read them back.
# Installed into $STUB right here (the backstop on every row's PATH from the first install) and
# copied into every Windows stub dir by ps_stub (F1 audit below).
cat > "$TMP/reg-stub.sh" <<EOF
#!/bin/sh
REGLOG=\${REG_LOG:-$TMP/reg.log}
STORE=\${REG_STORE:-$TMP/reg-store.tsv}
REGCOUNT=\${REG_COUNT_FILE:-$TMP/reg-add-count}
printf '%s\n' "\$0 \$*" >> "\$REGLOG"
cmd=\${1:-}
[ \$# -gt 0 ] && shift
case "\$cmd" in
  add|set)
    key=\${1:-}; [ \$# -gt 0 ] && shift
    name=""; type=""; data=""
    while [ \$# -gt 0 ]; do
      case "\$1" in
        /v) name=\${2:-}; shift 2 2>/dev/null || break;;
        /t) type=\${2:-}; shift 2 2>/dev/null || break;;
        /d) data=\${2:-}; shift 2 2>/dev/null || break;;
        /f) shift;;
        *) shift;;
      esac
    done
    if [ "\${REG_FAIL:-0}" = 1 ]; then
      echo "ERROR: Access is denied." >&2
      exit 1
    fi
    cnt=0
    [ -f "\$REGCOUNT" ] && cnt=\$(cat "\$REGCOUNT" 2>/dev/null)
    cnt=\$((cnt + 1))
    printf '%s\n' "\$cnt" > "\$REGCOUNT"
    if [ -n "\${REG_FAIL_AT:-}" ] && [ "\$cnt" = "\${REG_FAIL_AT}" ]; then
      echo "ERROR: Access is denied." >&2
      exit 1
    fi
    [ -f "\$STORE" ] || : > "\$STORE"
    _RK="\$key" _RN="\$name" awk -F '\t' 'BEGIN{k=ENVIRON["_RK"]; n=ENVIRON["_RN"]} !(\$1 == k && \$2 == n)' "\$STORE" > "\$STORE.tmp" && mv -f "\$STORE.tmp" "\$STORE"
    printf '%s\t%s\t%s\t%s\n' "\$key" "\$name" "\$type" "\$data" >> "\$STORE"
    exit 0;;
  query)
    key=\${1:-}; [ \$# -gt 0 ] && shift
    want=""
    while [ \$# -gt 0 ]; do
      case "\$1" in
        /v) want=\${2:-}; shift 2 2>/dev/null || break;;
        *) shift;;
      esac
    done
    if [ "\${REG_QUERY_FAIL:-0}" = 1 ]; then
      echo "ERROR: Access is denied." >&2
      exit 1
    fi
    if [ ! -f "\$STORE" ]; then
      echo "ERROR: The system was unable to find the specified registry key or value." >&2
      exit 1
    fi
    if [ -n "\$want" ]; then
      _RK="\$key" _RN="\$want" awk -F '\t' 'BEGIN{k=ENVIRON["_RK"]; n=ENVIRON["_RN"]} \$1 == k && \$2 == n { f = 1 } END { exit !f }' "\$STORE" || {
        echo "ERROR: The system was unable to find the specified registry key or value." >&2
        exit 1
      }
    else
      _RK="\$key" awk -F '\t' 'BEGIN{k=ENVIRON["_RK"]} \$1 == k { f = 1 } END { exit !f }' "\$STORE" || {
        echo "ERROR: The system was unable to find the specified registry key or value." >&2
        exit 1
      }
    fi
    case "\$key" in
      HKCU\\\\*) printf 'HKEY_CURRENT_USER%s\n' "\${key#HKCU}";;
      HKLM\\\\*) printf 'HKEY_LOCAL_MACHINE%s\n' "\${key#HKLM}";;
      *) printf '%s\n' "\$key";;
    esac
    if [ -n "\$want" ]; then
      _RK="\$key" _RN="\$want" awk -F '\t' 'BEGIN{k=ENVIRON["_RK"]; n=ENVIRON["_RN"]} \$1 == k && \$2 == n { printf "    %s    %s    %s\n", \$2, \$3, \$4 }' "\$STORE"
    else
      _RK="\$key" awk -F '\t' 'BEGIN{k=ENVIRON["_RK"]} \$1 == k { printf "    %s    %s    %s\n", \$2, \$3, \$4 }' "\$STORE"
    fi
    exit 0;;
  delete)
    key=\${1:-}; [ \$# -gt 0 ] && shift
    if [ "\${REG_DELETE_FAIL:-0}" = 1 ] || [ ! -f "\$STORE" ] || \
       ! _RK="\$key" awk -F '\t' 'BEGIN{k=ENVIRON["_RK"]} \$1 == k { f = 1 } END { exit !f }' "\$STORE"; then
      echo "ERROR: The system was unable to find the specified registry key or value." >&2
      exit 1
    fi
    _RK="\$key" awk -F '\t' 'BEGIN{k=ENVIRON["_RK"]} \$1 != k' "\$STORE" > "\$STORE.tmp" && mv -f "\$STORE.tmp" "\$STORE"
    echo "The operation completed successfully."
    exit 0;;
esac
exit 0
EOF
chmod +x "$TMP/reg-stub.sh"
cp "$TMP/reg-stub.sh" "$STUB/reg.exe"; chmod +x "$STUB/reg.exe"
: > "$TMPHOME/.bashrc"

# Sandbox the child env: HOME is both exported and passed via --home (belt and braces).
# The host's own shells are resolved BEFORE $STUB shadows them (it carries a powershell.exe now, see
# ps_stub). Only the deliberate, read-only quoting round-trips below use them, and only with
# HOST_SHELL_TESTS=1: by default this suite never creates a real powershell.exe (F1).
REAL_POWERSHELL=$(command -v powershell.exe 2>/dev/null || true)
REAL_CMD=$(command -v cmd.exe 2>/dev/null || true)
# Row 109: the interactive CLI tests need a real JVM, not the fake `java` the STUB puts on PATH.
REAL_JAVA=""
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then REAL_JAVA="$JAVA_HOME/bin/java"; fi
if [ -z "$REAL_JAVA" ]; then REAL_JAVA=$(command -v java 2>/dev/null || true); fi
export HOME="$TMPHOME"
unset ANDROID_HOME ANDROID_SDK_ROOT JAVA_HOME
# A CORRAL_REAL_ADB in the caller's environment would make the installed wrapper exec the host's real
# adb instead of the sandbox's fake, so every wrapper row here would silently test the wrong binary.
unset CORRAL_REAL_ADB
export PATH="$STUB:$PATH"

install_run() {
  bash "$SRC/install.sh" --java "$FAKE_JAVA" --adb "$FAKE_ADB" --jar "$JAR" --home "$TMPHOME" --no-suggest
}
install_run_suggest() {
  bash "$SRC/install.sh" --java "$FAKE_JAVA" --adb "$FAKE_ADB" --jar "$JAR" --home "$TMPHOME"
}
uninstall_run() { bash "$SRC/install.sh" --home "$TMPHOME" --uninstall; }

dump_on_fail() { [ "$1" -eq 0 ] || { echo "--- log ---"; sed -n '1,80p' "$2"; }; }

UNIT="$TMPHOME/.config/systemd/user/corral.service"
RULES="$TMPHOME/.config/corral/rules"
DAEMON_ENV="$TMPHOME/.config/corral/daemon.env"
ACCESS="$TMPHOME/.config/corral/access"
GATE="$TMPHOME/.gradle/init.d/corral-gate.gradle.kts"
# The shipped skill: beside install.sh in a bundle, at the repo root in a source checkout.
SKILL_SRC="$SRC/skills/corral/SKILL.md"; [ -f "$SKILL_SRC" ] || SKILL_SRC="$ROOT/skills/corral/SKILL.md"
SKILL_DST="$TMPHOME/.agents/skills/corral/SKILL.md"

# A directory link, the shape install.sh makes for ~/.claude/skills/corral. MSYS `ln -s` copies the
# directory instead unless winsymlinks is set (a copy goes stale and uninstall never removes it), so a
# real symlink is tried first and a junction second; false only when this host can make neither, and
# every row that needs one then skips LOUDLY.
make_dir_link() { # make_dir_link <target> <link>; false when this host cannot make a symlink
  rm -rf "$2"
  ln -s "$1" "$2" 2>/dev/null
  [ -L "$2" ] && return 0
  rm -rf "$2"
  if command -v cmd.exe >/dev/null 2>&1 && command -v cygpath >/dev/null 2>&1; then
    # A directory junction is not a symlink to Windows, but MSYS treats it as one and `rm -f` still
    # removes the link alone. This host cannot create a real symlink without elevation.
    cmd.exe //c mklink //J "$(cygpath -w "$2")" "$(cygpath -w "$1")" >/dev/null 2>&1
    [ -L "$2" ] && return 0
    rm -rf "$2"
  fi
  return 1
}

# Every synthetic bundle below is a stand-in for a real release bundle, and a real bundle ships the
# agent skill (make-installer.sh refuses to build one without it). install.sh now installs the skill
# on every host, so a bundle missing skills/corral/SKILL.md is an INCOMPLETE bundle and the run stops
# with an ERROR — the same way it already stops for a missing corral-rules or adb-wrapper. This helper
# keeps the hand-built bundles honest in one place.
bundle_skill() { # bundle_skill <bundle-dir>
  mkdir -p "$1/skills/corral"
  cp "$SKILL_SRC" "$1/skills/corral/SKILL.md"
}

# ===== first install =====
install_run >"$TMP/install1.log" 2>&1; rc=$?
dump_on_fail "$rc" "$TMP/install1.log"
check "9.0 install exits 0" test "$rc" -eq 0

# Row 86: the one credential channel. Both tokens, 43-char base64url, never in daemon.env/the unit.
check "row86: access file created by the installer" test -f "$ACCESS"
check "row86: access file carries both 43-char base64url tokens" bash -c \
  "sed -n 's/^CORRAL_RULE_TOKEN=//p' '$ACCESS' | head -1 | grep -Eq '^[A-Za-z0-9_-]{43}\$' && sed -n 's/^CORRAL_MONITOR_TOKEN=//p' '$ACCESS' | head -1 | grep -Eq '^[A-Za-z0-9_-]{43}\$'"
check "row86: the installer guards the access file's 0600 mode (umask + chmod)" bash -c \
  "grep -q 'umask 077' '$SRC/install.sh' && grep -q 'chmod 600 \"\$ACCESS_FILE\"' '$SRC/install.sh'"
check "row86: access tokens never reach daemon.env or the unit" bash -c \
  "! grep -q 'CORRAL_RULE_TOKEN\\|CORRAL_MONITOR_TOKEN' '$DAEMON_ENV' 2>/dev/null && ! grep -q 'CORRAL_RULE_TOKEN\\|CORRAL_MONITOR_TOKEN' '$UNIT' 2>/dev/null"
check "row86: the summary names the access file" grep -q '^Access file: ~/.config/corral/access' "$TMP/install1.log"
rule_token_before=$(sed -n 's/^CORRAL_RULE_TOKEN=//p' "$ACCESS" | head -1)
monitor_token_before=$(sed -n 's/^CORRAL_MONITOR_TOKEN=//p' "$ACCESS" | head -1)

# 9.1 unit file
check "9.1 unit file installed" test -f "$UNIT"
# A8 F3: the unit no longer names one absolute JDK. It sets PATH (verified JDK first, then SDKMAN!'s
# stable `current` link, then ~/bin and the system dirs) and ExecStart runs `env java` through it,
# so changing the SDKMAN! default or upgrading the JDK does not need a reinstall. The F3 rows below
# pin that shape and the upgrade case; this one pins that the detected java is what PATH starts with.
check "9.1 unit puts the verified java's dir first on the daemon's PATH" \
  grep -qF "Environment=PATH=$STUB:" "$UNIT"
check "9.1 unit does not bake an absolute JDK path into ExecStart" bash -c \
  "! sed -n 's/^ExecStart=//p' '$UNIT' | grep -qF '$FAKE_JAVA'"

# 9.2 PATH shims
check "9.2 ~/bin/adb installed + executable" test -x "$TMPHOME/bin/adb"
check "9.2 ~/bin/corral installed + executable" test -x "$TMPHOME/bin/corral"
check "9.2 ~/bin/adb is the corral wrapper" grep -q 'corral adb wrapper' "$TMPHOME/bin/adb"

# 90: a fresh host gets the skill. The owner reversed the old "never create ~/.agents from nothing"
# guard — a clean machine, the launch's new user, was left with no skill after the one-command
# install. This sandbox has no ~/.agents at all, so every row here is the new-user path: the install
# creates the tree, lands the file with its recorded hash, and links Claude Code's directory at it.
check "90 skill: a fresh host (no ~/.agents) gets the skill installed" bash -c \
  "[ -f '$SKILL_DST' ] && cmp -s '$SKILL_SRC' '$SKILL_DST'"
check "90 skill: the fresh host's copy carries its recorded hash" bash -c \
  "[ \"\$(sha256sum '$SKILL_DST' | cut -d' ' -f1)\" = \"\$(cat '$SKILL_DST.sha')\" ]"
check "90 skill: the install says it installed the skill and names both harness paths" bash -c \
  "grep -qF 'Installed the corral agent skill' '$TMP/install1.log' && grep -qF '~/.claude/skills/corral/' '$TMP/install1.log'"
check "90 skill: no 'Agent skill not installed' line survives on a fresh host" bash -c \
  "! grep -q 'Agent skill not installed' '$TMP/install1.log'"
if [ -L "$TMPHOME/.claude/skills/corral" ]; then
  check "90 skill: the install links ~/.claude/skills/corral at the installed skill" bash -c \
    "[ -L '$TMPHOME/.claude/skills/corral' ] && grep -qF 'name: corral' '$TMPHOME/.claude/skills/corral/SKILL.md'"
  check "90 skill: and its summary names the link it created" grep -qF \
    'Linked the corral agent skill for Claude Code (~/.claude/skills/corral -> ~/.agents/skills/corral)' \
    "$TMP/install1.log"
else
  echo "skip 90 skill: this host can create neither a symlink nor a junction; the Claude link has no row here" >&2
  check "90 skill: with no link possible the install says so and prints the manual command" bash -c \
    "grep -qF 'could not link ~/.claude/skills/corral' '$TMP/install1.log' && grep -qF 'ln -s ~/.agents/skills/corral ~/.claude/skills/corral' '$TMP/install1.log'"
fi

# 9.4 SDK shim
check "9.4 SDK adb is now the corral wrapper" grep -q 'corral adb wrapper' "$SDK/adb"
check "9.4 SDK adb.real keeps the original binary" grep -q 'fake-sdk-adb' "$SDK/adb.real"
check "9.4 .bashrc exports CORRAL_REAL_ADB to adb.real" grep -q 'CORRAL_REAL_ADB.*adb\.real' "$TMPHOME/.bashrc"

# 9.5 gradle gate
check "9.5 gradle gate installed" test -f "$GATE"
check "9.5 gradle-tasks installed" test -f "$TMPHOME/.config/corral/gradle-tasks"
check "9.5 gate placeholder substituted" bash -c "! grep -q '@CORRAL_SHIM@' '$GATE'"
check "9.5 gate points at the sandbox corral shim" grep -qF "$TMPHOME/bin/corral" "$GATE"

# 9.6 rules installed only when absent
check "9.6 rules installed" test -f "$RULES"
printf '\n# sandbox sentinel edit\n' >> "$RULES"

# 9.9 optional EnvironmentFile: the generated unit carries it; daemon.env installed absent-only
check "9.9 unit carries optional EnvironmentFile line" grep -q '^EnvironmentFile=-.*daemon.env' "$UNIT"
check "9.9 daemon.env created on install" test -f "$DAEMON_ENV"
printf '\n# sandbox daemon.env sentinel edit\n' >> "$DAEMON_ENV"

# ===== review 42 §1: the jars are replaced by rename, never rewritten in place =====
# `cp` onto a live jar rewrites the same inode, so a running JVM reads new bytes at old offsets and
# turns into a live zombie. Pin the mechanism in the shipped installer (a future edit that puts a
# plain `cp "$JAR"` back fails here even if behaviour happened to pass) and pin it on disk: a re-run
# must give the installed jar a NEW inode and still the source's bytes.
jar_cp=$(grep -nE 'cp[[:space:]]+"\$(JAR|UI_JAR)"' "$SRC/install.sh" || true)
check "jars: no in-place cp onto a live jar in install.sh (review 42 §1)" test -z "$jar_cp"
replace_sites=$(grep -c 'replace_file "\$JAR"\|replace_file "\$UI_JAR"' "$SRC/install.sh")
check "jars: all three jar install sites go through replace_file" test "$replace_sites" -eq 3

# ===== 9.3 idempotence: second install =====
# 90: the first run already placed the skill, so this re-run takes the sidecar branch — it must
# REFRESH a copy of ours that nobody edited, never report it as freshly installed — and the rows
# below still pin both the bytes and the atomic mechanism. Battle D1a: identical bytes are never
# renamed (a rename onto the jar a daemon holds open fails on Windows), so a same-jar re-run is a
# true no-op with the SAME inode; a genuinely changed jar must still land by rename, never an
# in-place cp (review 42 §1), and that is pinned immediately after with a stale jar.
jar_inode_before=$(ls -i "$TMPHOME/.corral/corral-daemon-all.jar" | cut -d' ' -f1)
install_run >"$TMP/install2.log" 2>&1; rc2=$?
dump_on_fail "$rc2" "$TMP/install2.log"
check "9.3 re-run install exits 0" test "$rc2" -eq 0
check "9.3 a re-run with the same jar is a true no-op: not renamed (same inode)" test \
  "$jar_inode_before" = "$(ls -i "$TMPHOME/.corral/corral-daemon-all.jar" | cut -d' ' -f1)"
check "9.3 the installed jar is the source jar" cmp -s "$JAR" "$TMPHOME/.corral/corral-daemon-all.jar"
check "9.3 no replacement temp file is left behind" bash -c \
  "! ls '$TMPHOME/.corral' | grep -q '\.new\.'"
# A different jar still goes through the temp-file rename (review 42 §1: an in-place cp of a new
# payload leaves a live daemon serving dead offsets), so this corrupts the installed copy and
# requires a new inode plus the bundle's bytes back.
printf '\nstale-jar-bytes\n' >> "$TMPHOME/.corral/corral-daemon-all.jar"
stale_inode=$(ls -i "$TMPHOME/.corral/corral-daemon-all.jar" | cut -d' ' -f1)
install_run >"$TMP/install2b.log" 2>&1; rc2b=$?
dump_on_fail "$rc2b" "$TMP/install2b.log"
check "9.3 a changed jar is still replaced by rename (new inode)" test \
  "$stale_inode" != "$(ls -i "$TMPHOME/.corral/corral-daemon-all.jar" | cut -d' ' -f1)"
check "9.3 ... and holds the bundle's bytes again" cmp -s "$JAR" "$TMPHOME/.corral/corral-daemon-all.jar"
check "44 skill: lands at ~/.agents/skills/corral/SKILL.md" test -f "$SKILL_DST"
check "44 skill: byte-identical to the shipped copy" cmp -s "$SKILL_SRC" "$SKILL_DST"
check "48 skill: install records the shipped copy's hash beside the skill" bash -c \
  "[ -f '$SKILL_DST.sha' ] && [ \"\$(sha256sum '$SKILL_DST' | cut -d' ' -f1)\" = \"\$(cat '$SKILL_DST.sha')\" ] && [ \"\$(sha256sum '$SKILL_SRC' | cut -d' ' -f1)\" = \"\$(cat '$SKILL_DST.sha')\" ]"
check "90 skill: the re-run refreshes our unchanged copy instead of reinstalling it" bash -c \
  "grep -qF 'Refreshed the corral agent skill' '$TMP/install2.log' && ! grep -qF 'Installed the corral agent skill' '$TMP/install2.log' && grep -qF '~/.claude/skills/corral/' '$TMP/install2.log'"
check "44 skill: no replacement temp file is left behind" bash -c \
  "[ -f '$SKILL_DST' ] && ! ls '$TMPHOME/.agents/skills/corral' | grep -q '\.new\.'"
check "44 skill: install goes through replace_file, never cp in place" bash -c \
  "grep -qF 'replace_file \"\$SKILL_SRC\" \"\$SKILL_DST\"' '$SRC/install.sh' && ! grep -qF 'cp \"\$SKILL_SRC\"' '$SRC/install.sh'"
check "9.6 user rules edit survives re-run" grep -q 'sandbox sentinel edit' "$RULES"
check "9.9 daemon.env edit survives re-run" grep -q 'sandbox daemon.env sentinel edit' "$DAEMON_ENV"
check "9.3 artifacts intact after re-run" bash -c \
  "[ -f '$UNIT' ] && [ -x '$TMPHOME/bin/adb' ] && grep -q 'corral adb wrapper' '$TMPHOME/bin/adb' && [ -f '$SDK/adb.real' ]"
# Row 86 migration: re-running the installer must never clobber a rotated token; a missing line is
# the only thing it may fill.
check "row86: a re-install preserves both existing tokens" bash -c \
  "[ \"\$(sed -n 's/^CORRAL_RULE_TOKEN=//p' '$ACCESS' | head -1)\" = '$rule_token_before' ] && [ \"\$(sed -n 's/^CORRAL_MONITOR_TOKEN=//p' '$ACCESS' | head -1)\" = '$monitor_token_before' ]"
grep -v '^CORRAL_MONITOR_TOKEN=' "$ACCESS" > "$ACCESS.tmp" && mv "$ACCESS.tmp" "$ACCESS"
install_run >"$TMP/install2c.log" 2>&1; rc2c=$?
dump_on_fail "$rc2c" "$TMP/install2c.log"
check "row86: a missing token line is filled on the next install" bash -c \
  "sed -n 's/^CORRAL_MONITOR_TOKEN=//p' '$ACCESS' | head -1 | grep -Eq '^[A-Za-z0-9_-]{43}\$'"
check "row86: ... while the surviving rule token stays byte-identical" bash -c \
  "[ \"\$(sed -n 's/^CORRAL_RULE_TOKEN=//p' '$ACCESS' | head -1)\" = '$rule_token_before' ]"

# row59 F3: an upgrade whose previous install had no access file creates it and says token mode is
# now on — device hosts and remote consoles need the daemon host's rule token copied over.
check "row59: a fresh install does not print the token-mode upgrade notice" bash -c \
  "! grep -qF '==> NOTICE: this upgrade created' '$TMP/install1.log' && ! grep -qF 'Device hosts need the rule token (CORRAL_RULE_TOKEN)' '$TMP/install1.log'"
check "row59: a re-run with an existing access file does not repeat the token-mode upgrade notice" bash -c \
  "! grep -qF '==> NOTICE: this upgrade created' '$TMP/install2c.log' && ! grep -qF 'Device hosts need the rule token (CORRAL_RULE_TOKEN)' '$TMP/install2c.log'"
rm -f "$ACCESS"
install_run >"$TMP/install2d.log" 2>&1; rc2d=$?
dump_on_fail "$rc2d" "$TMP/install2d.log"
check "row59: an upgrade that creates the access file exits 0" test "$rc2d" -eq 0
check "row59: ... prints the token-mode upgrade notice with the unambiguous role-token wording" bash -c \
  "grep -qF '==> NOTICE: this upgrade created ~/.config/corral/access' '$TMP/install2d.log' && grep -qF 'Device hosts need the rule token (CORRAL_RULE_TOKEN); remote consoles need the monitor token (CORRAL_MONITOR_TOKEN).' '$TMP/install2d.log'"
check "row59: the upgrade-created access file carries both tokens again" bash -c \
  "test -f '$ACCESS' && sed -n 's/^CORRAL_RULE_TOKEN=//p' '$ACCESS' | head -1 | grep -Eq '^[A-Za-z0-9_-]{43}\$' && sed -n 's/^CORRAL_MONITOR_TOKEN=//p' '$ACCESS' | head -1 | grep -Eq '^[A-Za-z0-9_-]{43}\$'"

# row59 F4: a blank CORRAL_MONITOR_TOKEN line is replaced in place, not left beside a second line.
rule_token_up=$(sed -n 's/^CORRAL_RULE_TOKEN=//p' "$ACCESS" | head -1)
sed 's/^CORRAL_MONITOR_TOKEN=.*/CORRAL_MONITOR_TOKEN=/' "$ACCESS" > "$ACCESS.tmp"
cat "$ACCESS.tmp" > "$ACCESS"; rm -f "$ACCESS.tmp"
before_lines=$(wc -l < "$ACCESS" | tr -d ' ')
install_run >"$TMP/install2e.log" 2>&1; rc2e=$?
dump_on_fail "$rc2e" "$TMP/install2e.log"
check "row59: re-install exits 0" test "$rc2e" -eq 0
check "row59: a blank CORRAL_MONITOR_TOKEN line is filled in place (exactly one line)" bash -c \
  "[ \"\$(grep -c '^CORRAL_MONITOR_TOKEN=' '$ACCESS')\" -eq 1 ] && [ \"\$(wc -l < '$ACCESS' | tr -d ' ')\" -eq '$before_lines' ]"
check "row59: the refilled monitor token is valid and the rule token is untouched" bash -c \
  "sed -n 's/^CORRAL_MONITOR_TOKEN=//p' '$ACCESS' | head -1 | grep -Eq '^[A-Za-z0-9_-]{43}\$' && [ \"\$(sed -n 's/^CORRAL_RULE_TOKEN=//p' '$ACCESS' | head -1)\" = '$rule_token_up' ]"

# ===== review 43 §2: the shims are replaced by rename, never rewritten under a running call =====
# bash reads a script as it runs and resumes at the SAME byte offset after each top-level command, so
# `cp` onto an installed shim makes a call parked in its gate `curl` resume in the NEW file at the OLD
# offset: a garbled line, and often rc=0 with adb never run. Measured on the pre-change installer
# (6bc9a83): `~/bin/adb: line 121: les}: command not found`, rc=0, no adb output. The static guards
# pin the mechanism; the live probe below reproduces the hazard and fails against a `cp`-in-place
# installer.
shim_cp=$(grep -nE 'cp[[:space:]]+"\$SCRIPT_DIR/(adb-wrapper|corral)"' "$SRC/install.sh" || true)
check "shims: no in-place cp of the wrapper or the corral shim (review 43 §2)" test -z "$shim_cp"
check "shims: ~/bin/adb, ~/bin/corral and the SDK adb all go through replace_file" \
  test "$(grep -cE 'replace_file "\$SCRIPT_DIR/(adb-wrapper|corral)"' "$SRC/install.sh")" -eq 3
check "shims: every shim replace sets mode 755 on the temp file before the rename" \
  test "$(grep -cE 'replace_file "\$SCRIPT_DIR/(adb-wrapper|corral)"[^|]*" 755' "$SRC/install.sh")" -eq 3
check "shims: the installed SDK adb shim is executable" test -x "$SDK/adb"

# The live probe, on its own sandbox: install, then a call parks inside its gate `curl` while a
# re-install from a "next release" bundle adds 60 comment lines to the wrapper (any real edit shifts
# the offsets the same way). A rename leaves that call on the old inode and it completes normally.
FL="$TMP/home-inflight"; SDK_FL="$FL/Android/Sdk/platform-tools"; FL_STUB="$TMP/flstub"
mkdir -p "$SDK_FL" "$FL/bin" "$FL_STUB"; : > "$FL/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "inflight-adb $@"' > "$SDK_FL/adb"; chmod +x "$SDK_FL/adb"
env HOME="$FL" PATH="$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" --adb "$SDK_FL/adb" \
  --jar "$JAR" --no-ui --home "$FL" >"$TMP/inflight-install.log" 2>&1; rcf=$?
dump_on_fail "$rcf" "$TMP/inflight-install.log"
check "shims: the probe sandbox installs" test "$rcf" -eq 0

FL_BUNDLE="$TMP/inflight-bundle"; mkdir -p "$FL_BUNDLE"
cp "$SRC/install.sh" "$SRC/corral" "$SRC/corral.service" "$SRC/corral-gate.gradle.kts" \
   "$SRC/corral-rules" "$FL_BUNDLE/"
bundle_skill "$FL_BUNDLE"
{ head -1 "$SRC/adb-wrapper"; for i in $(seq 1 60); do echo "# next release marker $i"; done; \
  tail -n +2 "$SRC/adb-wrapper"; } > "$FL_BUNDLE/adb-wrapper"
chmod +x "$FL_BUNDLE/adb-wrapper"
check "shims: the next-release wrapper is a valid, shifted copy" \
  bash -c "[ \"\$(wc -c < '$FL_BUNDLE/adb-wrapper')\" -gt \"\$(wc -c < '$SRC/adb-wrapper')\" ] && bash -n '$FL_BUNDLE/adb-wrapper'"

# The gate answer stays pending until the probe lets it through: `$TMP/inflight-parked` is touched by
# the stub the moment the wrapper is inside its lease check, and the re-install runs while it waits.
cat > "$FL_STUB/curl" <<EOF
#!/bin/sh
: > "$TMP/inflight-parked"
while [ ! -e "$TMP/inflight-allow" ]; do sleep 0.05; done
printf '{"allowed":true}\n'
printf '\n200'
EOF
chmod +x "$FL_STUB/curl"

env HOME="$FL" CORRAL_OWNER=inflight PATH="$FL_STUB:$STUB:$PATH" \
  "$FL/bin/adb" -s fakeA shell echo hi >"$TMP/inflight-call.log" 2>&1 &
call_pid=$!
for _ in $(seq 1 200); do [ -e "$TMP/inflight-parked" ] && break; sleep 0.05; done
parked=0; [ -e "$TMP/inflight-parked" ] && parked=1
check "shims: the adb call reached its gate check (probe is genuinely in flight)" test "$parked" -eq 1
env HOME="$FL" PATH="$STUB:$PATH" bash "$FL_BUNDLE/install.sh" --java "$FAKE_JAVA" \
  --adb "$SDK_FL/adb" --jar "$JAR" --no-ui --home "$FL" >"$TMP/inflight-reinstall.log" 2>&1; rcr=$?
check "shims: the re-install that replaces the wrapper mid-call exits 0" test "$rcr" -eq 0
: > "$TMP/inflight-allow"     # let the parked gate check answer
wait "$call_pid"; call_rc=$?
echo "--- in-flight call output (review 43 §2 probe) ---"
cat "$TMP/inflight-call.log"
echo "rc=$call_rc"
check "shims: the in-flight call does not resume in the new file (no garbled line)" \
  bash -c "! grep -qE 'command not found|syntax error|unexpected' '$TMP/inflight-call.log'"
check "shims: the in-flight call still ran the real adb" \
  grep -qx 'inflight-adb -s fakeA shell echo hi' "$TMP/inflight-call.log"
check "shims: the in-flight call exits 0 for the right reason (adb ran)" test "$call_rc" -eq 0
check "shims: ~/bin/adb now holds the new wrapper, executable, no temp file left" bash -c \
  "grep -q 'next release marker 60' '$FL/bin/adb' && [ -x '$FL/bin/adb' ] && ! ls '$FL/bin' | grep -q '\.new\.'"
check "shims: the SDK adb shim was replaced the same way" bash -c \
  "grep -q 'next release marker 60' '$SDK_FL/adb' && [ -x '$SDK_FL/adb' ] && ! ls '$SDK_FL' | grep -q '\.new\.'"

# ===== review 43 §2: a failed replace after the adb stash gives the real adb back =====
# The stash-then-shim order means a failure between the two would leave the SDK with NO adb at all.
# Fault-inject exactly that: the temp-file rename is refused (a full disk, or the class of failure the
# replace is there to survive), while the stash to adb.real and the restore from it both go through.
# The install must refuse, put the real adb back byte for byte, leave no temp file, and say so.
SF_STUB="$TMP/shimfailstub"; mkdir -p "$SF_STUB"
REAL_MV2=$(command -v mv)
printf '%s\n' '#!/bin/sh' \
  'for a in "$@"; do case "$a" in */platform-tools/adb.new.*) echo "mv: cannot move $a: No space left on device" >&2; exit 1;; esac; done' \
  "exec $REAL_MV2 \"\$@\"" > "$SF_STUB/mv"
chmod +x "$SF_STUB/mv"
SF_HOME="$TMP/home-shimfail"; SDK_SF="$SF_HOME/Android/Sdk/platform-tools"
mkdir -p "$SDK_SF" "$SF_HOME/bin"; : > "$SF_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "shimfail-real-adb $@"' > "$SDK_SF/adb"; chmod +x "$SDK_SF/adb"
SF_SHA=$(sha256sum "$SDK_SF/adb" | cut -d' ' -f1)
env HOME="$SF_HOME" PATH="$SF_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$SDK_SF/adb" --jar "$JAR" --no-ui --home "$SF_HOME" >"$TMP/shimfail.log" 2>&1; rcsf=$?
check "SDK shim replace fails: the install refuses (non-zero)" test "$rcsf" -ne 0
check "SDK shim replace fails: says the shim was not installed and the real adb was restored" bash -c \
  "grep -q 'failed to install the SDK adb shim at $SDK_SF/adb; restored the real adb' '$TMP/shimfail.log'"
check "SDK shim replace fails: the real adb is back, byte for byte, and executable" bash -c \
  "[ \"\$(sha256sum '$SDK_SF/adb' | cut -d' ' -f1)\" = '$SF_SHA' ] && [ -x '$SDK_SF/adb' ]"
check "SDK shim replace fails: adb.real was consumed by the restore (no second copy left)" \
  test ! -e "$SDK_SF/adb.real"
check "SDK shim replace fails: no temp file is left in the SDK dir" bash -c \
  "! ls '$SDK_SF' | grep -q '\.new\.'"
check "SDK shim replace fails: no install summary claims success" bash -c \
  "! grep -q '==> Installed' '$TMP/shimfail.log'"
check "SDK shim replace fails: it says absolute-path adb calls are not gated" \
  grep -q 'NOT lease-gated' "$TMP/shimfail.log"

# 9.7/9.8 uninstall
skill_before=0; [ -f "$SKILL_DST" ] && skill_before=1
uninstall_run >"$TMP/uninstall.log" 2>&1; rcu=$?
dump_on_fail "$rcu" "$TMP/uninstall.log"
check "9.7 uninstall exits 0" test "$rcu" -eq 0
check "9.7 unit file removed" test ! -e "$UNIT"
check "9.7 ~/bin/adb removed" test ! -e "$TMPHOME/bin/adb"
check "9.7 ~/bin/corral removed" test ! -e "$TMPHOME/bin/corral"
check "9.7 ~/.corral removed" test ! -e "$TMPHOME/.corral"
check "9.7 gradle gate removed" test ! -e "$GATE"
check "9.7 gradle-tasks removed" test ! -e "$TMPHOME/.config/corral/gradle-tasks"
check "9.7 rules removed" test ! -e "$RULES"
check "9.7 daemon.env removed" test ! -e "$DAEMON_ENV"
check "44 skill: uninstall removes the installed copy" bash -c \
  "[ '$skill_before' = 1 ] && [ ! -e '$SKILL_DST' ] && [ ! -e '$SKILL_DST.sha' ] && grep -qF 'the corral agent skill' '$TMP/uninstall.log'"
# 90: uninstall owes the tree it created the same care as ~/bin. This sandbox's ~/.agents exists only
# because the install made it, our skill was the only thing in it, so it goes — and the summary names
# it under Removed rather than leaving an empty ~/.agents/skills behind for every fresh host.
check "90 skill: uninstall takes the ~/.agents tree it created once it is empty" bash -c \
  "[ ! -e '$TMPHOME/.agents/skills' ] && [ ! -e '$TMPHOME/.agents' ]"
check "90 skill: and names ~/.agents/skills under Removed" bash -c \
  "grep '^Removed:' '$TMP/uninstall.log' | grep -qF '~/.agents/skills'"
check "90 skill: uninstall removes the Claude Code link it installed" bash -c \
  "[ ! -e '$TMPHOME/.claude/skills/corral' ] && [ ! -L '$TMPHOME/.claude/skills/corral' ]"
check "9.8 SDK adb restored from adb.real" grep -q 'fake-sdk-adb' "$SDK/adb"
check "9.8 adb.real consumed" test ! -e "$SDK/adb.real"

# ===== 90: uninstall must never empty somebody else's ~/.agents/skills =====
# The installer creates that directory on a fresh host, so uninstall has to be as careful with it as
# with ~/bin: our skill and our link go, a directory still holding another skill stays exactly as it
# is, and the summary says so under "Left alone" instead of quietly deleting the host's skills or
# quietly leaving a half-emptied tree unmentioned.
TMPHOME_FS="$TMP/home-foreign-skill"; SDK_FS="$TMPHOME_FS/Android/Sdk/platform-tools"
FS_SKILL="$TMPHOME_FS/.agents/skills/corral/SKILL.md"
mkdir -p "$SDK_FS" "$TMPHOME_FS/bin"; : > "$TMPHOME_FS/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "fs-sdk-adb $@"' > "$SDK_FS/adb"; chmod +x "$SDK_FS/adb"
env HOME="$TMPHOME_FS" PATH="$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$SDK_FS/adb" --jar "$JAR" --no-ui --home "$TMPHOME_FS" >"$TMP/fs-install.log" 2>&1; rcfsi=$?
dump_on_fail "$rcfsi" "$TMP/fs-install.log"
check "90 skill: the fresh sandbox starts with our skill installed" bash -c \
  "[ -f '$FS_SKILL' ] && grep -qF 'Installed the corral agent skill' '$TMP/fs-install.log'"
mkdir -p "$TMPHOME_FS/.agents/skills/other"
printf 'another skill\n' > "$TMPHOME_FS/.agents/skills/other/SKILL.md"
env HOME="$TMPHOME_FS" PATH="$STUB:$PATH" bash "$SRC/install.sh" --home "$TMPHOME_FS" --uninstall \
  >"$TMP/fs-uninstall.log" 2>&1; rcfsu=$?
dump_on_fail "$rcfsu" "$TMP/fs-uninstall.log"
check "90 skill: our skill is removed even when another skill shares the directory" bash -c \
  "[ ! -e '$FS_SKILL' ] && grep -qF 'another skill' '$TMPHOME_FS/.agents/skills/other/SKILL.md'"
check "90 skill: the other skill's directory is untouched" bash -c \
  "[ -d '$TMPHOME_FS/.agents/skills/other' ] && [ ! -L '$TMPHOME_FS/.agents/skills/other' ]"
check "90 skill: a non-empty ~/.agents/skills survives and is named under Left alone" bash -c \
  "grep -q '^Left alone (~/.agents/skills is not empty, still holding: other;' '$TMP/fs-uninstall.log' && grep -qF '$TMPHOME_FS/.agents/skills' '$TMP/fs-uninstall.log'"
check "90 skill: the Removed: line never claims ~/.agents/skills was removed" bash -c \
  "! grep '^Removed:' '$TMP/fs-uninstall.log' | grep -qF '~/.agents/skills,'"
check "90 skill: the link into the removed skill does not dangle" bash -c \
  "[ ! -e '$TMPHOME_FS/.claude/skills/corral' ] && [ ! -L '$TMPHOME_FS/.claude/skills/corral' ]"

# ===== --home differs from the exported HOME: rc line must use the absolute target =====
# This block proves the --home override wins over $HOME without betting the reviewer's dotfiles:
# the "real" HOME here is a scratch dir (CORRAL_TEST_HOME to reuse an existing one), so the test
# asserts on a throwaway .bashrc. Pass CORRAL_TEST_HOME= (empty) to point it at the real HOME —
# only for a deliberate manual run.
TMPHOME2="$TMP/home2"
REALHOME2="${CORRAL_TEST_HOME:-$TMP/realhome}"
SDK2="$TMPHOME2/Android/Sdk/platform-tools"
FAKE_ADB2="$SDK2/adb"
mkdir -p "$SDK2" "$TMPHOME2/bin" "$REALHOME2"
printf '%s\n' '#!/bin/sh' 'echo "fake-sdk-adb2 $@"' > "$FAKE_ADB2"
chmod +x "$FAKE_ADB2"
: > "$TMPHOME2/.bashrc"
: > "$REALHOME2/.bashrc"
REAL_BASHRC="$REALHOME2/.bashrc"
real_bashrc_before=$(sha256sum "$REAL_BASHRC" 2>/dev/null || echo missing)

HOME="$REALHOME2" bash "$SRC/install.sh" --java "$FAKE_JAVA" --adb "$FAKE_ADB2" \
  --jar "$JAR" --home "$TMPHOME2" >"$TMP/install-override.log" 2>&1
rco=$?
dump_on_fail "$rco" "$TMP/install-override.log"
check "install with --home != HOME exits 0" test "$rco" -eq 0
check "rc PATH line uses the absolute --home target" \
  grep -qF "export PATH=\"$TMPHOME2/bin:" "$TMPHOME2/.bashrc"
check "the differed HOME's .bashrc is untouched by --home override" test "$real_bashrc_before" = "$(sha256sum "$REAL_BASHRC" 2>/dev/null || echo missing)"

# the PATH stub proved the real systemd session was never addressed
check "systemctl stub handled daemon-reload (real session untouched)" test -s "$TMP/systemctl.log"

# ===== UI component: --ui/--no-ui, observer seeding, absent-only edits, bundle default =====
TMPHOME3="$TMP/home3"
SDK3="$TMPHOME3/Android/Sdk/platform-tools"
FAKE_ADB3="$SDK3/adb"
mkdir -p "$SDK3" "$TMPHOME3/bin"
printf '%s\n' '#!/bin/sh' 'echo "fake-sdk-adb3 $@"' > "$FAKE_ADB3"
chmod +x "$FAKE_ADB3"
: > "$TMPHOME3/.bashrc"
UNIT3="$TMPHOME3/.config/systemd/user/corral.service"
DESKTOP3="$TMPHOME3/.local/share/applications/corral-ui.desktop"
export CORRAL_UI_JAR="$UI_JAR"

ui_run() { bash "$SRC/install.sh" --java "$FAKE_JAVA" --adb "$FAKE_ADB3" --jar "$JAR" --home "$TMPHOME3" "$@"; }

# exactly one observer Environment= line with <value>, and it sits in [Service] (before [Install])
obs_is() {
  [ "$(grep -c '^Environment=CORRAL_SCREENSHOT_OBSERVERS=' "$1")" = 1 ] || return 1
  grep -q "^Environment=CORRAL_SCREENSHOT_OBSERVERS=$2\$" "$1" || return 1
  awk '/^\[Install\]/ { exit } /^Environment=CORRAL_SCREENSHOT_OBSERVERS=/ { found=1 } END { exit !found }' "$1"
}

# systemd ignores Environment= outside [Service]; catch that when the tool is available
verify_unit() {
  command -v systemd-analyze >/dev/null 2>&1 || return 0
  ! systemd-analyze verify "$1" 2>&1 | grep -qiE 'unknown key|invalid'
}

# a malformed .desktop silently disappears from the app grid; validate when the tool is available
verify_desktop() {
  command -v desktop-file-validate >/dev/null 2>&1 || return 0
  desktop-file-validate "$1"
}

ui_run --no-ui >"$TMP/ui-no.log" 2>&1; rcui=$?
dump_on_fail "$rcui" "$TMP/ui-no.log"
check "--no-ui installs neither" bash -c \
  "[ ! -e '$TMPHOME3/.corral/corral-ui-all.jar' ] && [ ! -e '$TMPHOME3/bin/corral-ui' ] && ! grep -q 'CORRAL_SCREENSHOT_OBSERVERS' '$UNIT3'"
check "--no-ui installs no launcher" test ! -e "$DESKTOP3"

# explicit --ui with a missing jar must fail before touching anything
env CORRAL_UI_JAR=/no/such.jar bash "$SRC/install.sh" --java "$FAKE_JAVA" --adb "$FAKE_ADB3" \
  --jar "$JAR" --home "$TMPHOME3" --ui >"$TMP/ui-missing.log" 2>&1; rcm=$?
check "--ui with a missing jar exits non-zero" test "$rcm" -ne 0
check "--ui with a missing jar installs neither" bash -c \
  "[ ! -e '$TMPHOME3/.corral/corral-ui-all.jar' ] && [ ! -e '$TMPHOME3/bin/corral-ui' ] && ! grep -q 'CORRAL_SCREENSHOT_OBSERVERS' '$UNIT3'"

ui_run --ui >"$TMP/ui-yes.log" 2>&1; rcui=$?
dump_on_fail "$rcui" "$TMP/ui-yes.log"
check "ui jar + shim installed with --ui" bash -c \
  "[ -f '$TMPHOME3/.corral/corral-ui-all.jar' ] && [ -x '$TMPHOME3/bin/corral-ui' ]"
check "observer line seeded in [Service] when ui installs" obs_is "$UNIT3" corral-ui
check "generated unit passes systemd-analyze verify" verify_unit "$UNIT3"
check "Corral launcher installed with --ui" bash -c \
  "[ -f '$DESKTOP3' ] && grep -q '^Name=Corral' '$DESKTOP3' && grep -q '^StartupWMClass=dev-corral-ui-CorralUiKt' '$DESKTOP3'"
check "launcher icon installed and referenced" bash -c \
  "[ -f '$TMPHOME3/.local/share/icons/corral.png' ] && grep -qF 'Icon=$TMPHOME3/.local/share/icons/corral.png' '$DESKTOP3'"
check "launcher passes desktop-file-validate" verify_desktop "$DESKTOP3"

# §1 of the 0.1.7 live report: Exec used to be `"$JAVA_BIN" -jar …`, so GNOME Resources and any
# task manager that groups apps by executable NAME attributed every JVM on the host to Corral (7 GB
# of Gradle daemons shown under an idle 87 MB Corral). Exec must name our own script instead — an
# ABSOLUTE path, because the graphical session's PATH need not carry ~/bin.
check "launcher Exec is the absolute ~/bin/corral-ui script, not a java binary" bash -c \
  "[ \"\$(sed -n 's/^Exec=//p' '$DESKTOP3')\" = '\"$TMPHOME3/bin/corral-ui\"' ] && ! grep -q '^Exec=.*java' '$DESKTOP3'"
# …and that script must run the JDK install.sh verified, not whichever `java` the session PATH
# resolves (a silent regression: the installer pins a JDK for a reason).
check "installed corral-ui shim names the detected java" bash -c \
  "grep -qF '\${CORRAL_JAVA:-$FAKE_JAVA}' '$TMPHOME3/bin/corral-ui' && ! grep -q '@CORRAL_JAVA@' '$TMPHOME3/bin/corral-ui'"
mkdir -p "$TMP/no-java"
check "installed corral-ui shim runs with the sandbox HOME and no java on PATH" bash -c \
  "env HOME='$TMPHOME3' PATH='$TMP/no-java' '${BASH:-/bin/bash}' '$TMPHOME3/bin/corral-ui' 2>&1 | grep -q 'openjdk version'"

# simulate a user edit, then reinstall --ui: the edit must survive verbatim, once, in [Service]
grep -v '^Environment=CORRAL_SCREENSHOT_OBSERVERS=' "$UNIT3" > "$UNIT3.tmp"; mv "$UNIT3.tmp" "$UNIT3"
printf 'Environment=CORRAL_SCREENSHOT_OBSERVERS=custom-name\n' >> "$UNIT3"
ui_run --ui >"$TMP/ui-custom.log" 2>&1; rcui=$?
dump_on_fail "$rcui" "$TMP/ui-custom.log"
check "existing custom observer edit survives --ui reinstall" obs_is "$UNIT3" custom-name

# an emptied value means "observers off": it is present, so it must survive rather than re-seed
grep -v '^Environment=CORRAL_SCREENSHOT_OBSERVERS=' "$UNIT3" > "$UNIT3.tmp"; mv "$UNIT3.tmp" "$UNIT3"
printf 'Environment=CORRAL_SCREENSHOT_OBSERVERS=\n' >> "$UNIT3"
ui_run --ui >"$TMP/ui-empty.log" 2>&1; rcui=$?
dump_on_fail "$rcui" "$TMP/ui-empty.log"
check "emptied observer line survives --ui reinstall" obs_is "$UNIT3" ""

# --no-ui carries the edit too, and does not remove already-installed artifacts (that's --uninstall)
ui_run --no-ui >"$TMP/ui-carry.log" 2>&1; rcui=$?
dump_on_fail "$rcui" "$TMP/ui-carry.log"
check "custom observer edit survives --no-ui reinstall" obs_is "$UNIT3" ""
check "--no-ui leaves already-installed ui artifacts alone" bash -c \
  "[ -f '$TMPHOME3/.corral/corral-ui-all.jar' ] && [ -x '$TMPHOME3/bin/corral-ui' ]"

mkdir -p "$TMPHOME3/.config/corral"
printf '{}\n' > "$TMPHOME3/.config/corral/ui.conf"
bash "$SRC/install.sh" --home "$TMPHOME3" --uninstall >"$TMP/ui-uninstall.log" 2>&1; rcui=$?
dump_on_fail "$rcui" "$TMP/ui-uninstall.log"
check "uninstall removes ui artifacts" bash -c \
  "[ ! -e '$TMPHOME3/.corral/corral-ui-all.jar' ] && [ ! -e '$TMPHOME3/bin/corral-ui' ]"
check "uninstall removes the launcher" test ! -e "$DESKTOP3"
check "uninstall removes the shim the launcher's Exec ran" test ! -e "$TMPHOME3/bin/corral-ui"
check "uninstall removes the launcher icon" test ! -e "$TMPHOME3/.local/share/icons/corral.png"
check "uninstall removes client prefs ui.conf" test ! -e "$TMPHOME3/.config/corral/ui.conf"

# no CORRAL_UI_JAR and no jar beside install.sh: --ui must fall back to the source-tree build
if [ "$BUILD" = 1 ]; then
  env -u CORRAL_UI_JAR bash "$SRC/install.sh" --java "$FAKE_JAVA" --adb "$FAKE_ADB3" --jar "$JAR" \
    --home "$TMPHOME3" --ui >"$TMP/ui-fallback.log" 2>&1; rcf=$?
  dump_on_fail "$rcf" "$TMP/ui-fallback.log"
  check "source-tree --ui falls back to the build jar" bash -c \
    "[ -f '$TMPHOME3/.corral/corral-ui-all.jar' ] && [ -x '$TMPHOME3/bin/corral-ui' ]"
fi

# bundle simulation: install.sh + both jars in one dir; default auto must pick the ui jar up
BUNDLE3="$TMP/bundle3"; TMPHOME4="$TMP/home4"; SDK4="$TMPHOME4/Android/Sdk/platform-tools"; FAKE_ADB4="$SDK4/adb"
mkdir -p "$BUNDLE3" "$SDK4" "$TMPHOME4/bin"
cp "$SRC/install.sh" "$SRC/adb-wrapper" "$SRC/corral" "$SRC/corral-ui" "$SRC/corral.service" \
   "$SRC/corral-gate.gradle.kts" "$SRC/corral-rules" "$SRC/corral.png" "$BUNDLE3/"
cp "$JAR" "$BUNDLE3/corral-daemon-all.jar"; cp "$UI_JAR" "$BUNDLE3/corral-ui-all.jar"
bundle_skill "$BUNDLE3"
chmod +x "$BUNDLE3/corral-ui" "$BUNDLE3/adb-wrapper" "$BUNDLE3/corral"
printf '%s\n' '#!/bin/sh' 'echo "fake-sdk-adb4 $@"' > "$FAKE_ADB4"
chmod +x "$FAKE_ADB4"
: > "$TMPHOME4/.bashrc"
env -u CORRAL_UI_JAR HOME="$TMPHOME" bash "$BUNDLE3/install.sh" --java "$FAKE_JAVA" --adb "$FAKE_ADB4" \
  --jar "$BUNDLE3/corral-daemon-all.jar" --home "$TMPHOME4" >"$TMP/bundle-ui.log" 2>&1; rcb=$?
dump_on_fail "$rcb" "$TMP/bundle-ui.log"
check "bundle-mode default installs ui when jar present" bash -c \
  "[ -f '$TMPHOME4/.corral/corral-ui-all.jar' ] && [ -x '$TMPHOME4/bin/corral-ui' ]"
check "bundle-mode observer seeded in [Service]" obs_is "$TMPHOME4/.config/systemd/user/corral.service" corral-ui
check "bundle-mode installs the launcher too" test -f "$TMPHOME4/.local/share/applications/corral-ui.desktop"

# a changed bundle png must refresh the installed icon on upgrade (the sidecar marks ours as pristine)
printf 'changed-icon\n' > "$BUNDLE3/corral.png"
env -u CORRAL_UI_JAR HOME="$TMPHOME" bash "$BUNDLE3/install.sh" --java "$FAKE_JAVA" --adb "$FAKE_ADB4" \
  --jar "$BUNDLE3/corral-daemon-all.jar" --home "$TMPHOME4" >"$TMP/bundle-refresh.log" 2>&1; rcr=$?
dump_on_fail "$rcr" "$TMP/bundle-refresh.log"
check "reinstall refreshes the installed icon when the bundle png changes" \
  cmp -s "$BUNDLE3/corral.png" "$TMPHOME4/.local/share/icons/corral.png"

# a user-replaced icon must survive uninstall (absent-only install promises never to clobber it)
printf 'user-icon\n' > "$TMPHOME4/.local/share/icons/corral.png"
env -u CORRAL_UI_JAR bash "$BUNDLE3/install.sh" --home "$TMPHOME4" --uninstall >"$TMP/bundle-uninstall.log" 2>&1; rcbu=$?
dump_on_fail "$rcbu" "$TMP/bundle-uninstall.log"
check "uninstall keeps a user-replaced icon" grep -q 'user-icon' "$TMPHOME4/.local/share/icons/corral.png"

# a pre-sidecar install whose icon already equals the bundle's: install adopts it (writes the
# sidecar), so uninstall then owns it and removes it
TMPHOME5="$TMP/home5"; mkdir -p "$TMPHOME5/.local/share/icons"
printf 'changed-icon\n' > "$TMPHOME5/.local/share/icons/corral.png"
env -u CORRAL_UI_JAR HOME="$TMPHOME" bash "$BUNDLE3/install.sh" --java "$FAKE_JAVA" --adb "$FAKE_ADB4" \
  --jar "$BUNDLE3/corral-daemon-all.jar" --home "$TMPHOME5" >"$TMP/bundle-adopt.log" 2>&1; rca=$?
dump_on_fail "$rca" "$TMP/bundle-adopt.log"
check "install adopts a pre-sidecar icon equal to the bundle (writes the sidecar)" \
  test -f "$TMPHOME5/.local/share/icons/corral.png.sha"
env -u CORRAL_UI_JAR bash "$BUNDLE3/install.sh" --home "$TMPHOME5" --uninstall >"$TMP/bundle-adopt-uninstall.log" 2>&1; rcau=$?
dump_on_fail "$rcau" "$TMP/bundle-adopt-uninstall.log"
check "uninstall removes an adopted icon" test ! -e "$TMPHOME5/.local/share/icons/corral.png"

# ===== --home isolation: adb resolution must never reach outside the install root =====
# A decoy adb OUTSIDE every sandbox stands in for the user's real ~/bin/adb. Under --home the
# installer must only use an SDK inside the root (or an explicit --adb); it must never fall back
# to this decoy, because install_sdk_shim overwrites whichever adb it resolves.
DECDIR="$TMP/ambient-bin"; DECOY="$DECDIR/adb"
mkdir -p "$DECDIR"
printf '%s\n' '#!/bin/sh' 'echo "decoy-adb $@"' > "$DECOY"; chmod +x "$DECOY"
DECOY_SHA=$(sha256sum "$DECOY" | cut -d' ' -f1)

# isolate_home <home> [args...]: run the installer with --home and the ambient decoy first on PATH.
isolate_home() {
  local h="$1"; shift
  env HOME="$TMPHOME" PATH="$DECDIR:$STUB:$PATH" \
    bash "$SRC/install.sh" --java "$FAKE_JAVA" --jar "$JAR" --no-ui --home "$h" "$@"
}

# 1 + 4: a sandbox with its own SDK, decoy also on PATH -> decoy untouched, in-root SDK used/shimmed.
TMPHOME6="$TMP/home6"; SB6_SDK="$TMPHOME6/Android/Sdk/platform-tools"
mkdir -p "$SB6_SDK" "$TMPHOME6/bin"
printf '%s\n' '#!/bin/sh' 'echo "sandbox-adb6 $@"' > "$SB6_SDK/adb"; chmod +x "$SB6_SDK/adb"
: > "$TMPHOME6/.bashrc"
isolate_home "$TMPHOME6" >"$TMP/iso-sdk.log" 2>&1; rc6=$?
dump_on_fail "$rc6" "$TMP/iso-sdk.log"
check "sandboxed install with --home does not write outside the sandbox" bash -c \
  "[ '$rc6' -eq 0 ] && [ -x '$TMPHOME6/bin/adb' ] && grep -q 'corral adb wrapper' '$TMPHOME6/bin/adb' && grep -q 'corral adb wrapper' '$SB6_SDK/adb' && grep -q 'sandbox-adb6' '$SB6_SDK/adb.real' && [ \"\$(sha256sum '$DECOY' | cut -d' ' -f1)\" = '$DECOY_SHA' ] && [ ! -e '$DECOY.real' ]"
check "sandboxed install uses an SDK inside the sandbox" grep -qF "Using adb: $SB6_SDK/adb" "$TMP/iso-sdk.log"

# 2: an empty sandbox with only the out-of-sandbox decoy available must be a loud, early refusal.
TMPHOME7="$TMP/home7"; mkdir -p "$TMPHOME7/bin"; : > "$TMPHOME7/.bashrc"
isolate_home "$TMPHOME7" >"$TMP/iso-refuse.log" 2>&1; rc7=$?
check "sandboxed install refuses an out-of-sandbox adb" bash -c \
  "[ '$rc7' -ne 0 ] && grep -q -- '--adb' '$TMP/iso-refuse.log' && [ \"\$(sha256sum '$DECOY' | cut -d' ' -f1)\" = '$DECOY_SHA' ] && [ ! -e '$DECOY.real' ] && [ ! -e '$TMPHOME7/.corral' ] && [ ! -e '$TMPHOME7/bin/adb' ]"

# 3: an explicit --adb inside the sandbox is honoured.
TMPHOME8="$TMP/home8"; SB8_TOOL="$TMPHOME8/tools"
mkdir -p "$SB8_TOOL" "$TMPHOME8/bin"
printf '%s\n' '#!/bin/sh' 'echo "explicit-adb8 $@"' > "$SB8_TOOL/adb"; chmod +x "$SB8_TOOL/adb"
isolate_home "$TMPHOME8" --adb "$SB8_TOOL/adb" >"$TMP/iso-explicit.log" 2>&1; rc8=$?
dump_on_fail "$rc8" "$TMP/iso-explicit.log"
check "sandboxed install honours an explicit --adb" bash -c \
  "[ '$rc8' -eq 0 ] && [ -x '$TMPHOME8/bin/adb' ] && grep -q 'explicit-adb8' '$SB8_TOOL/adb.real' && [ \"\$(sha256sum '$DECOY' | cut -d' ' -f1)\" = '$DECOY_SHA' ]"

# 5: regression guard — without --home, an adb on PATH is still DETECTED (it is named), but it is not
# an SDK's, so the F4 preflight refuses to rewrite it before any write. Before that preflight existed
# this run went on and shimmed it — the half-install A8 F4 is about.
TMPHOME9="$TMP/home9"; PATHDIR="$TMP/path-bin"; mkdir -p "$TMPHOME9" "$PATHDIR"
printf '%s\n' '#!/bin/sh' 'echo "path-adb9 $@"' > "$PATHDIR/adb"; chmod +x "$PATHDIR/adb"
: > "$TMPHOME9/.bashrc"
env HOME="$TMPHOME9" PATH="$PATHDIR:$STUB:$PATH" bash "$SRC/install.sh" \
  --java "$FAKE_JAVA" --jar "$JAR" --no-ui >"$TMP/iso-nohome.log" 2>&1; rc9=$?
dump_on_fail "$rc9" "$TMP/iso-nohome.log"
check "a normal install detects a PATH adb but refuses to shim one outside an SDK (F4)" bash -c \
  "[ '$rc9' -ne 0 ] && grep -qF 'Using adb: $PATHDIR/adb' '$TMP/iso-nohome.log' && grep -qF 'is not in an Android SDK' '$TMP/iso-nohome.log' && [ ! -e '$PATHDIR/adb.real' ] && grep -q 'path-adb9' '$PATHDIR/adb'"

# ===== closing protection-state claim: report what is TRUE after the attempt =====
# The installer must never say "shim is active" unless the adb it resolved really is the wrapper.
# A sandbox run that needs no systemd/systemctl: --home keeps everything under the temp root.
shim_sandbox() { # shim_sandbox <home> [args...]
  local h="$1"; shift
  env HOME="$TMPHOME" PATH="$STUB:$PATH" \
    bash "$SRC/install.sh" --java "$FAKE_JAVA" --jar "$JAR" --no-ui --home "$h" "$@"
}

# 1: no adb resolvable at all. The old code requested SHIM=1, printed the warning, shimmed nothing,
# then still claimed the shim was active. Reproduce faithfully: no --home (the --home sandbox refuses
# a missing adb before the closing message), default shim, and a PATH of only the tools install.sh needs
# so the host's own /usr/bin/adb cannot leak in.
CORETOOLS="$TMP/coretools"; mkdir -p "$CORETOOLS"
# Wrapper scripts, NOT symlinks: an MSYS symlink to /usr/bin/<tool> makes the child resolve that
# POSIX path as its own image and fail to find its runtime DLLs on a real Windows host ("error while
# loading shared libraries: ?") — the tool never runs, so the row failed for a reason that has
# nothing to do with install.sh. A one-line exec wrapper behaves identically on Linux and MSYS.
for t in dirname sed head awk grep cp chmod mkdir cut sha256sum readlink mv rm cat; do
  p=$(command -v "$t") && printf '#!/bin/sh\nexec "%s" "$@"\n' "$p" > "$CORETOOLS/$t" && chmod +x "$CORETOOLS/$t"
done
BASH_BIN=$(command -v bash)
TMPHOME10="$TMP/home10"; mkdir -p "$TMPHOME10/bin"; : > "$TMPHOME10/.bashrc"
env HOME="$TMPHOME10" PATH="$CORETOOLS:$STUB" \
  "$BASH_BIN" "$SRC/install.sh" --java "$FAKE_JAVA" --jar "$JAR" --no-ui >"$TMP/claim-noadb.log" 2>&1; rc10=$?
dump_on_fail "$rc10" "$TMP/claim-noadb.log"
check "no adb found -> does NOT claim the shim is active, and says absolute-path calls are not gated" \
  bash -c "[ '$rc10' -eq 0 ] && ! grep -qi 'shim is active' '$TMP/claim-noadb.log' && grep -qi 'absolute-path adb calls are NOT lease-gated' '$TMP/claim-noadb.log'"

# 2: a real adb inside the root is shimmed -> the claim is made, and scoped to the SDK path.
TMPHOME11="$TMP/home11"; SDK11="$TMPHOME11/Android/Sdk/platform-tools"
mkdir -p "$SDK11" "$TMPHOME11/bin"; : > "$TMPHOME11/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "sandbox-adb11 $@"' > "$SDK11/adb"; chmod +x "$SDK11/adb"
shim_sandbox "$TMPHOME11" >"$TMP/claim-active.log" 2>&1; rc11=$?
dump_on_fail "$rc11" "$TMP/claim-active.log"
check "shim actually installed -> claims active, scoped to the SDK platform-tools path" bash -c \
  "[ '$rc11' -eq 0 ] && grep -qi 'shim is active' '$TMP/claim-active.log' && grep -q 'corral adb wrapper' '$SDK11/adb' && grep -qi 'platform-tools path is lease-gated' '$TMP/claim-active.log'"

# 3: a shim left by a previous install (wrapper already at the adb path) still counts as active.
TMPHOME12="$TMP/home12"; SDK12="$TMPHOME12/Android/Sdk/platform-tools"
mkdir -p "$SDK12" "$TMPHOME12/bin"; : > "$TMPHOME12/.bashrc"
cp "$SRC/adb-wrapper" "$SDK12/adb"; chmod +x "$SDK12/adb"
printf '%s\n' '#!/bin/sh' 'echo "previous-real-adb12 $@"' > "$SDK12/adb.real"; chmod +x "$SDK12/adb.real"
shim_sandbox "$TMPHOME12" >"$TMP/claim-rerun.log" 2>&1; rc12=$?
dump_on_fail "$rc12" "$TMP/claim-rerun.log"
check "a shim left by a previous install still counts as active" bash -c \
  "[ '$rc12' -eq 0 ] && grep -qi 'shim is active' '$TMP/claim-rerun.log' && grep -q 'previous-real-adb12' '$SDK12/adb.real'"

# 4: --no-sdk-shim opts out -> never claims active, even with a real adb in the root.
TMPHOME13="$TMP/home13"; SDK13="$TMPHOME13/Android/Sdk/platform-tools"
mkdir -p "$SDK13" "$TMPHOME13/bin"; : > "$TMPHOME13/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "sandbox-adb13 $@"' > "$SDK13/adb"; chmod +x "$SDK13/adb"
shim_sandbox "$TMPHOME13" --no-sdk-shim >"$TMP/claim-noshim.log" 2>&1; rc13=$?
dump_on_fail "$rc13" "$TMP/claim-noshim.log"
check "--no-sdk-shim -> never claims active" bash -c \
  "[ '$rc13' -eq 0 ] && ! grep -qi 'shim is active' '$TMP/claim-noshim.log'"

# 5: an incomplete bundle must be refused BEFORE any mutation: the adb-wrapper pre-check runs before
# the shim stash, so the real adb at the SDK path is never even moved aside.
BROKEN="$TMP/broken-bundle"; mkdir -p "$BROKEN"
cp "$SRC/install.sh" "$BROKEN/install.sh"
TMPHOME14="$TMP/home14"; SDK14="$TMPHOME14/Android/Sdk/platform-tools"
mkdir -p "$SDK14" "$TMPHOME14/bin"; : > "$TMPHOME14/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "broken-adb14 $@"' > "$SDK14/adb"; chmod +x "$SDK14/adb"
env HOME="$TMPHOME" PATH="$STUB:$PATH" \
  "$BASH_BIN" "$BROKEN/install.sh" --java "$FAKE_JAVA" --jar "$JAR" --no-ui --home "$TMPHOME14" >"$TMP/claim-shimfail.log" 2>&1; rc14=$?
dump_on_fail "$rc14" "$TMP/claim-shimfail.log"
check "incomplete bundle -> refused before any mutation (real adb never stashed aside)" bash -c \
  "[ '$rc14' -ne 0 ] && grep -qi 'adb-wrapper missing from the bundle' '$TMP/claim-shimfail.log' && ! grep -qi 'shim is active' '$TMP/claim-shimfail.log' && ! grep -qi 'Ensured SDK adb shim' '$TMP/claim-shimfail.log' && ! grep -qi 'Stashed real adb' '$TMP/claim-shimfail.log' && grep -q 'broken-adb14' '$SDK14/adb' && [ ! -e '$SDK14/adb.real' ]"

# 6: the reviewer's data-loss scenario. A wrapper sits at adb_path with NO adb.real; an incomplete
# bundle makes the earlier cp fail. The old rollback's `rm -f` deleted the only adb on the system —
# the pre-check must leave it byte-for-byte intact. This row fails on 2d948e2.
BROKEN2="$TMP/broken-bundle2"; mkdir -p "$BROKEN2"
cp "$SRC/install.sh" "$BROKEN2/install.sh"
TMPHOME15="$TMP/home15"; SDK15="$TMPHOME15/Android/Sdk/platform-tools"
mkdir -p "$SDK15" "$TMPHOME15/bin"; : > "$TMPHOME15/.bashrc"
cp "$SRC/adb-wrapper" "$SDK15/adb"; chmod +x "$SDK15/adb"   # previous install; adb.real deliberately absent
before_sha=$(sha256sum "$SDK15/adb" | cut -d' ' -f1)
env HOME="$TMPHOME" PATH="$STUB:$PATH" \
  "$BASH_BIN" "$BROKEN2/install.sh" --java "$FAKE_JAVA" --jar "$JAR" --no-ui --home "$TMPHOME15" >"$TMP/claim-nodelete.log" 2>&1; rc15=$?
dump_on_fail "$rc15" "$TMP/claim-nodelete.log"
check "failed shim install keeps an existing wrapper with no adb.real byte-for-byte intact" bash -c \
  "[ '$rc15' -ne 0 ] && [ -f '$SDK15/adb' ] && [ \"\$(sha256sum '$SDK15/adb' | cut -d' ' -f1)\" = '$before_sha' ] && grep -q 'corral adb wrapper' '$SDK15/adb' && [ ! -e '$SDK15/adb.real' ] && ! grep -qi 'shim is active' '$TMP/claim-nodelete.log'"

# 7: row 81 follow-up — the installer's half of the same data-loss bug. install_sdk_shim used to
# `mv "$adb_path" "$adb_path.real"` unconditionally, so an adb.real already beside the adb (an
# explicit --adb into a directory that is not Corral's, or an SDK whose .real belongs to the
# operator) was silently destroyed. The daemon half (SdkShim.kt) parks it as
# adb.real.corral-backup(.N); the installer must use the same name, never overwrite an earlier
# stash, and uninstall must keep and name the bytes it cannot put back. Red on base: the planted
# bytes are gone and adb.real holds only the new binary.
TMPHOME16="$TMP/home16"; SDK81="$TMPHOME16/Android/Sdk/platform-tools"
mkdir -p "$SDK81" "$TMPHOME16/bin"; : > "$TMPHOME16/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "foreign-adb-real81 $@"' > "$SDK81/adb.real"
printf '%s\n' '#!/bin/sh' 'echo "sdk-adb81 $@"' > "$SDK81/adb"
chmod +x "$SDK81/adb.real" "$SDK81/adb"
foreign81_sha=$(sha256sum "$SDK81/adb.real" | cut -d' ' -f1)
shim_sandbox "$TMPHOME16" --adb "$SDK81/adb" >"$TMP/adbreal81.log" 2>&1; rc81=$?
dump_on_fail "$rc81" "$TMP/adbreal81.log"
check "a foreign adb.real is kept as adb.real.corral-backup (bytes intact) and the shim still installs" bash -c \
  "[ '$rc81' -eq 0 ] && [ -f '$SDK81/adb.real.corral-backup' ] && [ \"\$(sha256sum '$SDK81/adb.real.corral-backup' | cut -d' ' -f1)\" = '$foreign81_sha' ] && grep -q 'sdk-adb81' '$SDK81/adb.real' && grep -q 'corral adb wrapper' '$SDK81/adb' && grep -qF '$SDK81/adb.real.corral-backup' '$TMP/adbreal81.log'"
check "the install summary names the kept adb.real and its backup path" bash -c \
  "grep -qF 'Stashed real adb as $SDK81/adb.real' '$TMP/adbreal81.log' && grep -qF 'an adb.real already there was NOT overwritten; kept as $SDK81/adb.real.corral-backup' '$TMP/adbreal81.log' && grep -qF 'An adb.real already at $SDK81/adb.real was not overwritten; it is kept as $SDK81/adb.real.corral-backup' '$TMP/adbreal81.log'"
# A later install (an SDK update puts a new real adb back at adb, and a new .real beside it) must not
# overwrite the stash just made: the next name is .corral-backup.1, the same numbering SdkShim uses.
printf '%s\n' '#!/bin/sh' 'echo "sdk-adb81b $@"' > "$SDK81/adb"
printf '%s\n' '#!/bin/sh' 'echo "foreign-adb-real81b $@"' > "$SDK81/adb.real"
chmod +x "$SDK81/adb" "$SDK81/adb.real"
foreign81b_sha=$(sha256sum "$SDK81/adb.real" | cut -d' ' -f1)
shim_sandbox "$TMPHOME16" --adb "$SDK81/adb" >"$TMP/adbreal81b.log" 2>&1; rc81b=$?
dump_on_fail "$rc81b" "$TMP/adbreal81b.log"
check "a second install numbers the next stash (.1) and never overwrites the earlier one" bash -c \
  "[ '$rc81b' -eq 0 ] && [ \"\$(sha256sum '$SDK81/adb.real.corral-backup' | cut -d' ' -f1)\" = '$foreign81_sha' ] && [ \"\$(sha256sum '$SDK81/adb.real.corral-backup.1' | cut -d' ' -f1)\" = '$foreign81b_sha' ] && grep -q 'sdk-adb81b' '$SDK81/adb.real' && grep -qF '$SDK81/adb.real.corral-backup.1' '$TMP/adbreal81b.log'"
# Uninstall puts the real adb back and must NOT delete the stashes: they are the operator's bytes,
# not ours. It names them, because a file nobody knows about is the same loss one step later.
env HOME="$TMPHOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" --home "$TMPHOME16" --uninstall >"$TMP/adbreal81-uninstall.log" 2>&1; rc81u=$?
dump_on_fail "$rc81u" "$TMP/adbreal81-uninstall.log"
check "uninstall restores adb.real but keeps both foreign stashes byte-for-byte" bash -c \
  "[ '$rc81u' -eq 0 ] && grep -q 'sdk-adb81b' '$SDK81/adb' && [ ! -e '$SDK81/adb.real' ] && [ \"\$(sha256sum '$SDK81/adb.real.corral-backup' | cut -d' ' -f1)\" = '$foreign81_sha' ] && [ \"\$(sha256sum '$SDK81/adb.real.corral-backup.1' | cut -d' ' -f1)\" = '$foreign81b_sha' ]"
check "uninstall names where the kept adb.real stashes are" bash -c \
  "grep -qF '$SDK81/adb.real.corral-backup' '$TMP/adbreal81-uninstall.log' && grep -qF '$SDK81/adb.real.corral-backup.1' '$TMP/adbreal81-uninstall.log'"

# 8: the TRACKED .gitignore (not .git/info/exclude) must ignore both generated trees for every clone.
# `git check-ignore -q` only takes one path per call, so assert each — this fails if either entry is gone.
if [ "$BUILD" = 1 ]; then
  check "tracked .gitignore ignores corral-installer/ and dist/" bash -c \
    "git -C '$ROOT' check-ignore -q corral-installer/x && git -C '$ROOT' check-ignore -q dist/y"
fi

# ===== A8 (roadmap row 93): the friction the v0.1.4 dry run hit in a clean sandbox =====
# Every row below is a defect a stranger met with the published zip, and the fix that must stay.
# The dry-run report is /Documents/Corral/dist/a8-dryrun.md; the fix is the 0.1.5 patch.

# F1 — the installer wrote ~/bin but never said to put it on PATH, so a fresh shell found no
# `corral`, and an SDK-first PATH left the ungated adb in front. The closing summary must name what
# it installed (by absolute path) and print the exact one-line export for the shell in front of the
# operator — never a guessed rc file (the rc it really appended to is named instead).
check "F1: the summary names the installed CLI and wrapper by absolute path" bash -c \
  "grep -qF '$TMPHOME/bin/corral' '$TMP/install1.log' && grep -qF '$TMPHOME/bin/adb' '$TMP/install1.log'"
check "F1: the summary prints the exact one-line PATH export for this install" grep -qxF \
  "  export PATH=\"$TMPHOME/bin:\$PATH\"" "$TMP/install1.log"
check "F1: the PATH line says the wrapper has to precede the SDK (or adb is the ungated one)" \
  grep -qF 'ahead of the Android SDK' "$TMP/install1.log"
check "F1: the summary names the rc file it really appended the line to" grep -qF \
  "appended to $TMPHOME/.bashrc" "$TMP/install1.log"

# F2 — the closing smoke check hardcoded 8798, so a daemon on another CORRAL_PORT was probed on a
# port nothing listens on. The daemon resolves CORRAL_PORT as daemon.env > inherited env > 8798, so
# the smoke check mirrors that order; the line also announces the port it is about to curl.
check "F2: the default smoke check names 8798" grep -qF \
  'curl -s http://127.0.0.1:8798/api/devices' "$TMP/install1.log"
check "F2: the smoke line announces the port it probes" grep -qF '(daemon port 8798)' "$TMP/install1.log"

F2_HOME="$TMP/home-f2"; F2_SDK="$F2_HOME/Android/Sdk/platform-tools"
mkdir -p "$F2_SDK" "$F2_HOME/bin" "$F2_HOME/.config/corral"; : > "$F2_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "f2-adb $@"' > "$F2_SDK/adb"; chmod +x "$F2_SDK/adb"
printf 'CORRAL_PORT=9123\n' > "$F2_HOME/.config/corral/daemon.env"
# The installing shell exports a DIFFERENT port on purpose: daemon.env wins for the daemon
# (DaemonConfig.get), so it has to win for the smoke check too or the message is a guess.
env HOME="$F2_HOME" PATH="$STUB:$PATH" CORRAL_PORT=9126 bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$F2_SDK/adb" --jar "$JAR" --no-ui --home "$F2_HOME" >"$TMP/f2-file.log" 2>&1; rcf2=$?
dump_on_fail "$rcf2" "$TMP/f2-file.log"
check "F2: daemon.env's CORRAL_PORT is the port the smoke check probes (it beats the shell)" bash -c \
  "[ '$rcf2' -eq 0 ] && grep -qF 'curl -s http://127.0.0.1:9123/api/devices' '$TMP/f2-file.log' && grep -qF '(daemon port 9123)' '$TMP/f2-file.log' && ! grep -q '9126' '$TMP/f2-file.log'"
F2B_HOME="$TMP/home-f2b"; F2B_SDK="$F2B_HOME/Android/Sdk/platform-tools"
mkdir -p "$F2B_SDK" "$F2B_HOME/bin"; : > "$F2B_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "f2b-adb $@"' > "$F2B_SDK/adb"; chmod +x "$F2B_SDK/adb"
env HOME="$F2B_HOME" PATH="$STUB:$PATH" CORRAL_PORT=9125 bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$F2B_SDK/adb" --jar "$JAR" --no-ui --home "$F2B_HOME" >"$TMP/f2-env.log" 2>&1; rcf2b=$?
dump_on_fail "$rcf2b" "$TMP/f2-env.log"
check "F2: with no daemon.env value, the shell's CORRAL_PORT is the one the smoke check probes" bash -c \
  "[ '$rcf2b' -eq 0 ] && grep -qF 'curl -s http://127.0.0.1:9125/api/devices' '$TMP/f2-env.log' && grep -qF '(daemon port 9125)' '$TMP/f2-env.log'"

# F3 — the unit pinned the absolute JDK path detected at install time, so changing the SDKMAN!
# default or upgrading that JDK broke `systemctl --user start corral` until a reinstall. The unit
# now sets PATH itself (the verified JDK first, SDKMAN!'s stable `current` link next, then ~/bin and
# the system dirs) and ExecStart runs `env java` through it. `unit_java` runs exactly what systemd
# would exec, resolved against the unit's own PATH — and the fake java says which FILE ran, so the
# row cannot be satisfied by the host's /usr/bin/java further down that PATH.
unit_java() { # unit_java <unit> — run the java the unit would exec, with the unit's own PATH
  local ex path word
  ex=$(sed -n 's/^ExecStart=//p' "$1")
  path=$(sed -n 's/^Environment=PATH=//p' "$1")
  word=${ex%% *}
  case "$word" in */env|env) word=${ex#* }; word=${word%% *};; esac
  env -i PATH="$path" "$word" -version 2>&1
}
f3_java() { # f3_java <file> <tag> — a Java 17 that says which file answered
  printf '%s\n' '#!/bin/sh' 'echo "openjdk version \"17.0.12\" 2024-07-16" >&2' \
    "echo \"a8-f3-java-$2\" >&2" 'exit 0' > "$1"
  chmod +x "$1"
}
F3_HOME="$TMP/home-f3"; F3_SDK="$F3_HOME/Android/Sdk/platform-tools"
F3_JAVA="$F3_HOME/.sdkman/candidates/java"; F3_OLD="$F3_JAVA/17.0.13-tem"; F3_NEW="$F3_JAVA/21.0.1-tem"
mkdir -p "$F3_SDK" "$F3_HOME/bin" "$F3_OLD/bin" "$F3_NEW/bin"; : > "$F3_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "f3-adb $@"' > "$F3_SDK/adb"; chmod +x "$F3_SDK/adb"
f3_java "$F3_OLD/bin/java" old; f3_java "$F3_NEW/bin/java" new
ln -s "$F3_OLD" "$F3_JAVA/current" 2>/dev/null || true   # what a SDKMAN! host looks like
env HOME="$F3_HOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" --java "$F3_OLD/bin/java" \
  --adb "$F3_SDK/adb" --jar "$JAR" --no-ui --home "$F3_HOME" >"$TMP/f3-install.log" 2>&1; rcf3=$?
dump_on_fail "$rcf3" "$TMP/f3-install.log"
F3_UNIT="$F3_HOME/.config/systemd/user/corral.service"
check "F3: the sandbox installs against a SDKMAN! version dir" test "$rcf3" -eq 0
check "F3: ExecStart runs java through the unit's PATH, not one absolute JDK path" bash -c \
  "grep -qE '^ExecStart=([^ ]*/)?env java -Xms24m' '$F3_UNIT' && ! sed -n 's/^ExecStart=//p' '$F3_UNIT' | grep -qF '$F3_OLD/bin/java'"
check "F3: Linux corral.service passes --enable-native-access=ALL-UNNAMED" \
  grep -qF -- '--enable-native-access=ALL-UNNAMED' "$F3_UNIT"
check "F3: the unit's PATH starts with the JDK this install verified" grep -qF \
  "Environment=PATH=$F3_OLD/bin:$F3_HOME/.sdkman/candidates/java/current/bin:" "$F3_UNIT"
check "F3: that PATH carries SDKMAN!'s stable current link (a default change is followed)" \
  grep -qF "$F3_HOME/.sdkman/candidates/java/current/bin" "$F3_UNIT"
unit_java "$F3_UNIT" >"$TMP/f3-before.log" 2>&1
check "F3: the unit's java resolves now — the verified JDK answers" grep -q 'a8-f3-java-old' "$TMP/f3-before.log"
# `sdk upgrade`: the default moves to the new version and the old version dir is deleted — the dry
# run's exact F3 (the unit kept naming the deleted dir, so the service would not start).
if ln -sfn "$F3_NEW" "$F3_JAVA/current" 2>/dev/null && [ -L "$F3_JAVA/current" ] && [ -e "$F3_JAVA/current/bin/java" ]; then
  rm -rf "$F3_OLD"
  unit_java "$F3_UNIT" >"$TMP/f3-after.log" 2>&1
  check "F3: after the upgrade deleted the pinned JDK, the unit's java still resolves — the new one, no reinstall" \
    grep -q 'a8-f3-java-new' "$TMP/f3-after.log"
  sed -n 's/^ExecStart=//p' "$F3_UNIT" > "$TMP/f3-exec.log"
  check "F3: the upgrade did not leave the unit naming a dead java as its exec" bash -c \
    "! grep -qF '$F3_OLD/bin/java' '$TMP/f3-exec.log'"
else
  echo "skip F3 (host-conditioned): this host cannot re-point the SDKMAN! current symlink; the upgrade row has no case here" >&2
fi

# F4 — with a JDK but no SDK, a foreign /usr/bin/adb first on PATH made the install write the skill,
# console, launcher and icons and then die on `mv /usr/bin/adb`. The preflight must refuse BEFORE the
# first write and name the path. HOME here IS the sandbox ($F4_HOME): the fall-through to PATH only
# happens without --home, and its systemctl is the stub — the real home is never addressed.
F4_HOME="$TMP/home-f4"; F4_STUB="$TMP/f4stub"
mkdir -p "$F4_HOME" "$F4_STUB"
printf '%s\n' '#!/bin/sh' 'echo "foreign-adb $@"' > "$F4_STUB/adb"; chmod +x "$F4_STUB/adb"
f4_sha=$(sha256sum "$F4_STUB/adb" | cut -d' ' -f1)
env HOME="$F4_HOME" PATH="$F4_STUB:$CORETOOLS:$STUB" \
  "$BASH_BIN" "$SRC/install.sh" --java "$FAKE_JAVA" --jar "$JAR" --no-ui >"$TMP/f4-foreign.log" 2>&1; rcf4=$?
dump_on_fail "$rcf4" "$TMP/f4-foreign.log"
check "F4: an adb outside the SDK is refused (non-zero) instead of half-installing" test "$rcf4" -ne 0
check "F4: the refusal names the path it will not rewrite" grep -qF "$F4_STUB/adb" "$TMP/f4-foreign.log"
check "F4: the refusal says that adb is not an SDK's and offers both ways out" bash -c \
  "grep -q 'is not in an Android SDK' '$TMP/f4-foreign.log' && grep -q -- '--adb' '$TMP/f4-foreign.log' && grep -q -- '--no-sdk-shim' '$TMP/f4-foreign.log'"
check "F4: the refusal states plainly that nothing was installed" grep -qF 'NOTHING was installed' "$TMP/f4-foreign.log"
check "F4: nothing was written — no ~/bin, no ~/.corral, no skill, no gate, no config" bash -c \
  "[ ! -e '$F4_HOME/bin' ] && [ ! -e '$F4_HOME/.corral' ] && [ ! -e '$F4_HOME/.agents' ] && [ ! -e '$F4_HOME/.gradle' ] && [ ! -e '$F4_HOME/.config' ] && [ ! -e '$F4_HOME/.local' ]"
check "F4: the foreign adb is byte-for-byte untouched (never moved aside)" bash -c \
  "[ \"\$(sha256sum '$F4_STUB/adb' | cut -d' ' -f1)\" = '$f4_sha' ] && [ ! -e '$F4_STUB/adb.real' ]"
check "F4: the run never printed the install banner" bash -c \
  "! grep -q 'Installing to' '$TMP/f4-foreign.log'"

# F4b: an SDK adb the install cannot write is the same half-install one step later, so it is refused
# by the same preflight. Skipped LOUDLY when the chmod does not bite (root): a root run would prove
# nothing about the refusal.
F4B_HOME="$TMP/home-f4b"; F4B_SDK="$F4B_HOME/Android/Sdk/platform-tools"
mkdir -p "$F4B_SDK" "$F4B_HOME/bin"; : > "$F4B_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "f4b-adb $@"' > "$F4B_SDK/adb"; chmod +x "$F4B_SDK/adb"
chmod a-w "$F4B_SDK"
if [ -w "$F4B_SDK" ]; then
  echo "skip F4b (host-conditioned): $F4B_SDK is still writable (running as root, or a host whose chmod cannot deny write such as Windows); the unwritable-SDK row has no case here" >&2
else
  env HOME="$F4B_HOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
    --adb "$F4B_SDK/adb" --jar "$JAR" --no-ui --home "$F4B_HOME" >"$TMP/f4b-unwritable.log" 2>&1; rcf4b=$?
  chmod u+w "$F4B_SDK"
  dump_on_fail "$rcf4b" "$TMP/f4b-unwritable.log"
  check "F4b: an unwritable SDK dir is refused before any write" bash -c \
    "[ '$rcf4b' -ne 0 ] && grep -q 'cannot write' '$TMP/f4b-unwritable.log' && grep -qF '$F4B_SDK' '$TMP/f4b-unwritable.log' && ! grep -q 'Installing to' '$TMP/f4b-unwritable.log' && [ ! -e '$F4B_HOME/.corral' ]"
fi

# F5 — the published zip shipped its own suites, their fake binaries and the test-only fixtures:
# unzip printed 28 dev-shaped entries onto a stranger's disk. make-installer.sh must assemble an
# operator-only bundle. The real script is driven against a synthetic repo whose scripts/ dir holds
# a dev file: --check copies nothing and needs no Gradle build, so it exercises the real copy list.
if [ "$BUILD" != 1 ]; then
  echo "skip F5: the bundle builder is source-tree only (a deployed bundle ships no make-installer.sh)" >&2
else
  MI="$TMP/mini"; MI_B="$MI/corral-installer"
  mkdir -p "$MI/scripts" "$MI/skills/corral" "$MI_B/skills/corral"
  cp "$SRC/make-installer.sh" "$SRC/install.sh" "$MI/scripts/"
  for dev in test_install.sh test_e2e.sh test_wrapper.sh test_demo.sh fake-adb fake-emulator; do
    printf '#!/bin/sh\n# dev-only\n' > "$MI/scripts/$dev"; chmod +x "$MI/scripts/$dev"
  done
  cp "$ROOT/README.md" "$ROOT/SECURITY.md" "$ROOT/CUTOVER.md" "$ROOT/LICENSE" "$ROOT/NOTICE" "$MI/"
  cp "$ROOT/skills/corral/SKILL.md" "$MI/skills/corral/"
  cp "$MI/scripts/install.sh" "$MI/README.md" "$MI/SECURITY.md" "$MI/CUTOVER.md" "$MI/LICENSE" "$MI/NOTICE" "$MI_B/"
  cp "$MI/skills/corral/SKILL.md" "$MI_B/skills/corral/"
  cp "$JAR" "$MI_B/corral-daemon-all.jar"; cp "$UI_JAR" "$MI_B/corral-ui-all.jar"
  bash "$MI/scripts/make-installer.sh" --check --os "$HOST_OS" >"$TMP/f5-clean.log" 2>&1; clean_rc=$?
  check "F5: a clean synthetic bundle (no dev files) passes --check" bash -c \
    "[ '$clean_rc' -eq 0 ] && grep -q 'bundle up to date' '$TMP/f5-clean.log' && grep -qF 'native entries ok ($HOST_OS)' '$TMP/f5-clean.log'"
  check "row59 F5: LICENSE and NOTICE are mirrored into the bundle" bash -c \
    "cmp -s '$MI/LICENSE' '$MI_B/LICENSE' && cmp -s '$MI/NOTICE' '$MI_B/NOTICE'"
  # Row 111: --check --os names the leg; feeding it the other OS's jar fails on the native entries.
  bash "$MI/scripts/make-installer.sh" --check --os "$OTHER_OS" >"$TMP/f5-wrong-os.log" 2>&1; wrong_rc=$?
  check "row111: --check --os $OTHER_OS rejects the $HOST_OS native jar by name" bash -c \
    "[ '$wrong_rc' -ne 0 ] && grep -q 'native entries' '$TMP/f5-wrong-os.log' && grep -qF 'for $OTHER_OS' '$TMP/f5-wrong-os.log'"
  # Item 65: --os accepts the transition-only bridge leg, but that leg needs BOTH desktop natives
  # in one jar, so the synthetic host single-native jar must fail --check naming bridge.
  bash "$MI/scripts/make-installer.sh" --check --os bridge >"$TMP/f5-bridge-missing.log" 2>&1; bridge_missing_rc=$?
  check "item65: --check --os bridge rejects a single-native jar, naming bridge" bash -c \
    "[ '$bridge_missing_rc' -ne 0 ] && grep -q 'native entries' '$TMP/f5-bridge-missing.log' && grep -qF 'for bridge' '$TMP/f5-bridge-missing.log'"
  bash "$MI/scripts/make-installer.sh" --check --os macos >"$TMP/f5-bad-os.log" 2>&1; bad_os_rc=$?
  check "item65: --os still rejects an unsupported leg (macos)" bash -c \
    "[ '$bad_os_rc' -eq 2 ] && grep -qF \"unknown OS 'macos'\" '$TMP/f5-bad-os.log'"
  printf '#!/bin/sh\n' > "$MI_B/test_install.sh"
  printf '#!/bin/sh\n' > "$MI_B/fake-adb"
  mkdir -p "$MI_B/tests/fixtures"; printf '# stale\n' > "$MI_B/tests/fixtures/legacy-skill-pass47.md"
  bash "$MI/scripts/make-installer.sh" --check --os "$HOST_OS" >"$TMP/f5-dirty.log" 2>&1; dirty_rc=$?
  check "F5: dev-only suites, fake binaries and fixtures in a bundle fail --check, named" bash -c \
    "[ '$dirty_rc' -ne 0 ] && grep -q 'test_install.sh -> STALE' '$TMP/f5-dirty.log' && grep -q 'fake-adb -> STALE' '$TMP/f5-dirty.log' && grep -q 'tests -> STALE' '$TMP/f5-dirty.log'"
  # Review 60 + row 111: the installer zip name derives from the version the built jars report
  # (their corral-version resource) and the per-OS asset suffix, not from a separate git describe.
  # Drive the real --zip path in the synthetic repo: jars already staged, a no-op gradlew, and a
  # zip stub that touches the archive.
  mkdir -p "$MI/corral-daemon/build/libs" "$MI/corral-ui/build/libs" "$TMP/fakebin"
  cp "$JAR" "$MI/corral-daemon/build/libs/corral-daemon-all.jar"
  cp "$UI_JAR" "$MI/corral-ui/build/libs/corral-ui-all.jar"
  printf '%s\n' '#!/bin/sh' 'exit 0' > "$MI/gradlew"; chmod +x "$MI/gradlew"
  cat > "$TMP/fakebin/zip" <<'EOS'
#!/bin/sh
for a in "$@"; do
  case "$a" in
    -*) ;;
    *) : > "$a" ;;
  esac
done
cat >/dev/null
exit 0
EOS
  chmod +x "$TMP/fakebin/zip"
  jar_ver=$(unzip -p "$MI/corral-daemon/build/libs/corral-daemon-all.jar" corral-version | tr -d '\r\n')
  PATH="$TMP/fakebin:$PATH" bash "$MI/scripts/make-installer.sh" --zip --os "$HOST_OS" >"$TMP/f5-zip.log" 2>&1; zip_rc=$?
  if [ "$zip_rc" -ne 0 ]; then sed -n '1,80p' "$TMP/f5-zip.log" >&2; fi
  check "row60/111: make-installer --zip names the archive from corral-version and the OS leg" bash -c \
    "[ '$zip_rc' -eq 0 ] && [ -n '$jar_ver' ] && grep -qF 'Built dist/corral-$jar_ver-$HOST_OS.zip' '$TMP/f5-zip.log' && [ -f '$MI/dist/corral-$jar_ver-$HOST_OS.zip' ]"
  check "row111: make-installer --zip writes a matching .sha256 sidecar for that leg" bash -c \
    "[ -f '$MI/dist/corral-$jar_ver-$HOST_OS.zip.sha256' ] && ( cd '$MI/dist' && sha256sum -c 'corral-$jar_ver-$HOST_OS.zip.sha256' >/dev/null 2>&1 )"
  # Row 111 task 4: --check --os verifies that leg's sidecar. Remove it and the check must fail
  # naming the missing sidecar (the synthetic zip is a stub, so skip the unreadable-archive noise).
  rm -f "$MI/dist/corral-$jar_ver-$HOST_OS.zip.sha256"
  bash "$MI/scripts/make-installer.sh" --check --os "$HOST_OS" >"$TMP/f5-missing-sha.log" 2>&1; nosha_rc=$?
  check "row111: --check --os fails when the leg's dist zip has no .sha256 sidecar" bash -c \
    "[ '$nosha_rc' -ne 0 ] && grep -q 'missing sidecar .sha256' '$TMP/f5-missing-sha.log'"
  # Item 65: drive the bridge leg through --zip in the synthetic repo. The jar must list BOTH
  # desktop natives; add stub entries with the JDK jar tool (only entry names are gated).
  BRIDGE_JAR="$TMP/bridge-ui.jar"
  cp "$UI_JAR" "$BRIDGE_JAR"
  NATIVE_DIR="$TMP/bridge-native"; mkdir -p "$NATIVE_DIR"
  printf 'bridge-stub\n' > "$NATIVE_DIR/libskiko-linux-x64.so"
  printf 'bridge-stub\n' > "$NATIVE_DIR/skiko-windows-x64.dll"
  if ! ( cd "$NATIVE_DIR" && jar uf "$BRIDGE_JAR" libskiko-linux-x64.so skiko-windows-x64.dll ) >/dev/null 2>&1; then
    echo "note: item65 bridge --zip row skipped (could not synthesize a two-native jar with jar uf)" >&2
  else
    cp "$BRIDGE_JAR" "$MI/corral-ui/build/libs/corral-ui-all.jar"
    rm -rf "$MI/dist"
    PATH="$TMP/fakebin:$PATH" bash "$MI/scripts/make-installer.sh" --zip --os bridge >"$TMP/f5-bridge-zip.log" 2>&1; bridge_zip_rc=$?
    if [ "$bridge_zip_rc" -ne 0 ]; then sed -n '1,80p' "$TMP/f5-bridge-zip.log" >&2; fi
    check "item65: --zip --os bridge writes the legacy flat dist/corral-<version>.zip (no -bridge suffix)" bash -c \
      "[ '$bridge_zip_rc' -eq 0 ] && grep -qF 'Built dist/corral-$jar_ver.zip' '$TMP/f5-bridge-zip.log' && [ -f '$MI/dist/corral-$jar_ver.zip' ] && [ ! -e '$MI/dist/corral-$jar_ver-bridge.zip' ]"
    check "item65: the bridge --zip writes a matching legacy flat .sha256 sidecar" bash -c \
      "[ '$bridge_zip_rc' -eq 0 ] && [ -f '$MI/dist/corral-$jar_ver.zip.sha256' ] && ( cd '$MI/dist' && sha256sum -c 'corral-$jar_ver.zip.sha256' >/dev/null 2>&1 )"
    # --check --os bridge must verify that same legacy flat archive + sidecar; removing the flat
    # sidecar must fail naming dist/corral-<version>.zip (not a -bridge.zip name).
    rm -f "$MI/dist/corral-$jar_ver.zip.sha256"
    bash "$MI/scripts/make-installer.sh" --check --os bridge >"$TMP/f5-bridge-nosha.log" 2>&1; bridge_nosha_rc=$?
    check "item65: --check --os bridge verifies the legacy flat archive's .sha256 sidecar" bash -c \
      "[ '$bridge_nosha_rc' -ne 0 ] && grep -qF 'dist/corral-$jar_ver.zip -> UPDATED (missing sidecar .sha256)' '$TMP/f5-bridge-nosha.log'"
  fi
  if [ -d "$ROOT/corral-installer" ]; then
    # The bundle this machine actually built: no dev-shaped entry may be in it.
    stale=""
    for dev in test_install.sh test_e2e.sh test_wrapper.sh test_demo.sh fake-adb fake-emulator; do
      [ -e "$ROOT/corral-installer/$dev" ] && stale="$stale $dev"
    done
    [ -d "$ROOT/corral-installer/tests" ] && stale="$stale tests/"
    check "F5: the built bundle carries no dev-only entry$stale" test -z "$stale"
  else
    echo "skip F5: no corral-installer/ built here yet; run scripts/make-installer.sh and the bundle is re-checked" >&2
  fi
fi

# ===== bundle: corral.ico =====================================================================
# The Windows app icon: a real multi-frame ICO (16/32/48/256 px) mirrored from scripts/ beside
# install.sh so the installer (and a bundle-only reader) finds it next to the script. The mirror
# row runs only from a source checkout with a built bundle; the shape row runs in both layouts
# (a deployed bundle carries corral.ico at its root).
if [ -n "$ROOT" ] && [ -f "$SRC/make-installer.sh" ]; then
  if [ -d "$ROOT/corral-installer" ]; then
    check "bundle: corral.ico is mirrored" cmp -s "$SRC/corral.ico" "$ROOT/corral-installer/corral.ico"
  else
    echo "skip bundle: no corral-installer/ built here yet; run scripts/make-installer.sh and the corral.ico mirror is re-checked" >&2
  fi
else
  echo "skip bundle: the bundle builder is source-tree only (a deployed bundle ships no make-installer.sh)" >&2
fi
check "bundle: corral.ico ships beside install.sh as a multi-frame ICO" bash -c \
  "[ -f '$SRC/corral.ico' ] && [ \"\$(od -An -tx1 -N6 '$SRC/corral.ico' | tr -d ' \\n')\" = '000001000400' ]"

# ===== Windows platform: install .bat shims, skip systemd, report honestly =====
# install.sh detects Windows from `uname -s`; a stubbed `uname` first on PATH is how this suite tells
# it MINGW*. This is a SIMULATION of Windows (Git Bash semantics); only a real Windows box can truly
# verify cmd.exe/PowerShell behaviour.
WIN_STUB="$TMP/winstub"; mkdir -p "$WIN_STUB"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$WIN_STUB/uname"
# PowerShell stub for the daemon-stop path: it emulates the two commands install.sh runs. PS_TABLE
# holds "<pid>|<process name> <command line>" per line. A query prints "in <pid>" when the process's
# JAR ARGUMENT (its -jar operand, else the token naming the daemon jar) is under $CORRAL_INSTALL_ROOT
# or the install's $CORRAL_DAEMON_HOME, "out <pid>" when that path is absolute and under neither, and
# "rel <pid>" when it is not absolute — the same three-way decision install.sh makes. Stop-Process -Id
# removes the pids given. The emulation reads the FILTER off the query command itself (the java
# family, whether path separators are normalised, and the root), so an installer that stops asking
# for any of them fails these rows.
# PS_KILL_FAIL=1 leaves them alive (a stop that did not work); PS_QUERY_FAIL=1 fails every query;
# PS_QUERY_FAIL_AT=<n> fails only the n-th query (a transient failure); PS_LIMIT_FAIL=1 fails the
# install-time Get/Set-ScheduledTask ExecutionTimeLimit update (the task itself is still created).
#
# THE GUARD (row 30, F1): this stub REFUSES to stop a pid that is not in the table, that arrives with
# no CORRAL_INSTALL_ROOT at all, or whose JAR (not whose command line) is not under that root — and
# records the refusal in $PS_ESCAPES with the reason. install.sh passes the root to the STOP as well
# as to the query, so the guard runs on a REAL installer uninstall, not only in the self-test below;
# the suite asserts $PS_ESCAPES stays empty, so even if install.sh regressed to a bare file-name
# match, or dropped the root from the stop, the suite fails instead of terminating a daemon.
cat > "$TMP/powershell-stub.sh" <<EOF
#!/bin/sh
TABLE=\${PS_TABLE:-$TMP/win-procs}
PSLOG=\${PS_LOG:-$TMP/powershell.log}
KILLED=\${PS_KILLED:-$TMP/powershell-killed}
QCOUNT=\${PS_QUERY_COUNT:-$TMP/powershell-queries}
ESCAPES=\${PS_ESCAPES:-$TMP/powershell-escapes}
SHORTCUTS=\${PS_SHORTCUTS:-$TMP/ps-shortcuts.tsv}
JARNAME=\${CORRAL_DAEMON_JAR:-corral-daemon-all.jar}
printf '%s\n' "\$*" >> "\$PSLOG"
cmd="\$*"
norm() { printf '%s' "\$1" | tr '\134' '/' | tr 'A-Z' 'a-z'; }
# The jar a process actually RUNS: its -jar operand, else the token naming the daemon jar. Empty
# when the command line merely mentions the jar somewhere else (a -D value, a classpath entry whose
# token does not end in the name). This is the same rule install.sh's query applies, so a row that
# plants the root in a non-jar token must be tagged "out", not "in".
jarof() { # jarof <command line> <jar name>
  _c="\$1"; _j=""
  case "\$_c" in
    *" -jar "*)
      _r="\${_c#* -jar }"; _j="\${_r%% *}";;
    *)
      for _t in \$_c; do
        case "\$_t" in *"/\$2") _j="\$_t"; break;; esac
      done;;
  esac
  _j="\${_j#\\"}"
  _j="\${_j%\\"}"
  printf '%s' "\$_j"
}
case "\$cmd" in
  *CreateShortcut*Save*)
    # Task 5 app registration: record the shortcut path and fields in a TSV table so uninstall rows
    # (Task 6) can check ownership without a real WScript.Shell. The full command is already logged.
    dest=Desktop
    case "\$cmd" in *"GetFolderPath('Programs')"*) dest=Programs;; esac
    [ "\${PS_CREATE_FAIL:-0}" = 1 ] && exit 1
    [ "\${PS_CREATE_FAIL_DESKTOP:-0}" = 1 ] && [ "\$dest" = Desktop ] && exit 1
    tgt=\$(printf '%s\n' "\$cmd" | sed -n "s/.*TargetPath = '\([^']*\)'.*/\1/p")
    ico=\$(printf '%s\n' "\$cmd" | sed -n "s/.*IconLocation = '\([^']*\)'.*/\1/p")
    wd=\$(printf '%s\n' "\$cmd" | sed -n "s/.*WorkingDirectory = '\([^']*\)'.*/\1/p")
    printf '%s\tCorral.lnk\t%s\t%s\t%s\n' "\$dest" "\$tgt" "\$ico" "\$wd" >> "\$SHORTCUTS"
    exit 0;;
  *CreateShortcut*TargetPath*)
    # Task 6 unregistration: READ a shortcut's TargetPath (the CreateShortcut call has .TargetPath
    # but no .Save()). Prints the target for the destination's most recent row, nothing when absent.
    [ "\${PS_READ_FAIL:-0}" = 1 ] && exit 1
    dest=Desktop
    case "\$cmd" in *"GetFolderPath('Programs')"*) dest=Programs;; esac
    if [ -f "\$SHORTCUTS" ]; then
      awk -F '\t' -v d="\$dest" '\$1 == d { t = \$3; f = 1 } END { if (f && t != "") print t }' "\$SHORTCUTS" 2>/dev/null
    fi
    exit 0;;
  *Remove-Item*)
    # Task 6 unregistration: Corral.lnk removal drops the destination's row(s); the folder-only
    # removal (no Corral.lnk in the command) removes the Corral folder only when empty, i.e. no
    # Programs shortcut rows remain, and prints RMDIR-OK only when it did so.
    dest=Desktop
    case "\$cmd" in *"GetFolderPath('Programs')"*) dest=Programs;; esac
    case "\$cmd" in
      *Corral.lnk*)
        [ "\${PS_REMOVE_FAIL:-0}" = 1 ] && exit 1
        if [ -f "\$SHORTCUTS" ]; then
          awk -F '\t' -v d="\$dest" '\$1 != d' "\$SHORTCUTS" > "\$SHORTCUTS.tmp" && mv -f "\$SHORTCUTS.tmp" "\$SHORTCUTS"
        fi
        exit 0;;
      *)
        if [ -f "\$SHORTCUTS" ] && awk -F '\t' '\$1 == "Programs" { f = 1 } END { exit !f }' "\$SHORTCUTS" 2>/dev/null; then
          exit 0
        fi
        printf 'RMDIR-OK\n'
        exit 0;;
    esac;;
  *Stop-Process*)
    ids=\${cmd#*Stop-Process -Id }; ids=\${ids%% *}
    printf 'stop root=%s\n' "\${CORRAL_INSTALL_ROOT:-<unset>}" >> "\$PSLOG"
    r=\$(norm "\${CORRAL_INSTALL_ROOT:-}"); r=\${r%/}
    for id in \$(printf '%s' "\$ids" | tr ',' ' '); do
      line=\$(grep "^\$id|" "\$TABLE" 2>/dev/null)
      if [ -z "\$line" ]; then
        printf 'refused pid %s: it is not in the suite sandbox table\n' "\$id" >> "\$ESCAPES"
        continue
      fi
      if [ -z "\$r" ]; then
        printf 'refused pid %s: the stop carried no CORRAL_INSTALL_ROOT, so no root could bound it\n' "\$id" >> "\$ESCAPES"
        continue
      fi
      jn=\$(norm "\$(jarof "\$(printf '%s' "\${line#*|}" | tr '\134' '/')" "\$JARNAME")")
      case "\$jn" in
        "\$r"/*) ;;
        *) printf 'refused pid %s: its jar is not under the install root %s\n' "\$id" "\$CORRAL_INSTALL_ROOT" >> "\$ESCAPES"
           continue;;
      esac
      [ "\${PS_KILL_FAIL:-0}" = 1 ] && continue
      if [ -f "\$TABLE" ]; then grep -v "^\$id|" "\$TABLE" > "\$TABLE.tmp" 2>/dev/null; mv "\$TABLE.tmp" "\$TABLE"; fi
      printf '%s\n' "\$id" >> "\$KILLED"
    done;;
  *Get-CimInstance*)
    [ "\${PS_QUERY_FAIL:-0}" = 1 ] && exit 1
    qn=0
    [ -f "\$QCOUNT" ] && qn=\$(cat "\$QCOUNT")
    qn=\$((qn + 1))
    printf '%s\n' "\$qn" > "\$QCOUNT"
    [ "\${PS_QUERY_FAIL_AT:-0}" = "\$qn" ] && exit 1
    [ -n "\${CORRAL_DAEMON_JAR:-}" ] || exit 0
    [ -f "\$TABLE" ] || exit 0
    names=java.exe
    case "\$cmd" in *javaw*) names="java.exe javaw.exe";; esac
    normf=0
    case "\$cmd" in *Replace*) normf=1;; esac
    want=\$CORRAL_DAEMON_JAR
    [ "\$normf" = 1 ] && want=\$(printf '%s' "\$want" | tr '\134' '/')
    r=\$(norm "\${CORRAL_INSTALL_ROOT:-}"); r=\${r%/}
    ch=\$(norm "\${CORRAL_DAEMON_HOME:-}"); ch=\${ch%/}
    [ -n "\$ch" ] || ch="\$r/.corral"
    [ -n "\$r" ] || r=':no-install-root:'
    # WHICH decision does the installer ask for? The jar-argument rule needs the -jar operand AND the
    # install's own jar directory; a query carrying neither is the whole-command-line match this fix
    # replaced, and the stub then answers THAT — so a regression is visible in the suite instead of
    # being papered over by a smarter stub. The mode is logged, and a row asserts it is "jar".
    jarq=0
    case "\$cmd" in *CORRAL_DAEMON_HOME*) case "\$cmd" in *"-jar"*) jarq=1;; esac;; esac
    if [ "\$jarq" = 1 ]; then printf 'query mode=jar\n' >> "\$PSLOG"
    else printf 'query mode=whole-line\n' >> "\$PSLOG"; fi
    while IFS='|' read -r pid rest; do
      [ -n "\$rest" ] || continue
      ok=0
      for n in \$names; do [ "\${rest%% *}" = "\$n" ] && ok=1; done
      [ "\$ok" = 1 ] || continue
      cl=\$rest
      [ "\$normf" = 1 ] && cl=\$(printf '%s' "\$cl" | tr '\134' '/')
      case "\$cl" in *"\$want"*)
        if [ "\$jarq" = 1 ]; then
          jn=\$(norm "\$(jarof "\$cl" "\$want")")
          case "\$jn" in
            /*|[a-z]:/*)
              case "\$jn" in
                "\$ch"/*|"\$r"/*) printf 'in %s\n' "\$pid";;
                *) printf 'out %s\n' "\$pid";;
              esac;;
            *) printf 'rel %s\n' "\$pid";;
          esac
        else
          case "\$(norm "\$cl")" in
            *"\$r"/*) printf 'in %s\n' "\$pid";;
            *) printf 'out %s\n' "\$pid";;
          esac
        fi;;
      esac
    done < "\$TABLE";;
  *Get-ScheduledTask*)
    if [ "\${PS_LIMIT_FAIL:-0}" = 1 ]; then printf 'Access is denied.\r\n' >&2; exit 1; fi
    exit 0;;
esac
exit 0
EOF
chmod +x "$TMP/powershell-stub.sh"
# One copy per stub directory (F1): the defect was that ONLY two dirs carried a powershell.exe, so
# every other Windows run resolved the host's real one and its uninstall path killed the operator's
# daemon. ps_stub puts a copy in EVERY dir below, and $STUB (always on PATH second) is the backstop.
# The audit block at the end of this suite fails if a stub dir is ever added without one.
reg_stub() { # reg_stub <dir>...: mirror ps_stub for reg.exe (Task 5 app registration)
  local d
  for d in "$@"; do
    mkdir -p "$d"
    cp "$TMP/reg-stub.sh" "$d/reg.exe" && chmod +x "$d/reg.exe"
  done
}
ps_stub() { # ps_stub <dir>...
  local d
  for d in "$@"; do
    mkdir -p "$d"
    cp "$TMP/powershell-stub.sh" "$d/powershell.exe" && chmod +x "$d/powershell.exe"
  done
  reg_stub "$@"
}
ps_stub "$STUB" "$FL_STUB" "$SF_STUB"
: > "$TMP/powershell-escapes"
# rm stub: models a daemon still holding ~/.corral (Windows "Device or resource busy"). Every other
# path is delegated to the real rm, so the rest of the uninstall behaves normally.
REAL_RM=$(command -v rm)
cat > "$TMP/rm-stub-holder.sh" <<EOF
#!/bin/sh
for a in "\$@"; do
  case "\$a" in *.corral) echo "rm: cannot remove '\$a': Device or resource busy" >&2; exit 1;; esac
done
exec "$REAL_RM" "\$@"
EOF
chmod +x "$TMP/rm-stub-holder.sh"
mkdir -p "$TMP/rm-stub"; cp "$TMP/rm-stub-holder.sh" "$TMP/rm-stub/rm"
# A successful schtasks stub: the existing Windows scenarios must exercise the Scheduled Task path
# (its own /sc onlogon create, then /run). Individual task rows below use their own stubs to force
# the refusal and error-line cases.
cat > "$WIN_STUB/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$TMP/win-schtasks.log"
echo 'SUCCESS: The scheduled task "CorralDaemon" has successfully been created.'
exit 0
EOF
chmod +x "$WIN_STUB/uname" "$WIN_STUB/schtasks"
ps_stub "$WIN_STUB"
# Render a path the way install.sh's win_path does (cygpath on a real Git Bash, plain otherwise).
# Defined here, before the early Windows rows (row 36 lock, row 114) that compare rendered paths;
# the later Scheduled Task rows reuse it.
winp() { cygpath -w "$1" 2>/dev/null || printf '%s' "$1"; }

TMPHOME_W="$TMP/home-win"; SDK_W="$TMPHOME_W/Android/Sdk/platform-tools"
mkdir -p "$SDK_W" "$TMPHOME_W/bin"; : > "$TMPHOME_W/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "win-sdk-adb $@"' > "$SDK_W/adb"; chmod +x "$SDK_W/adb"
WIN_ADB_SHA=$(sha256sum "$SDK_W/adb" | cut -d' ' -f1)
UNIT_W="$TMPHOME_W/.config/systemd/user/corral.service"
sc_before=$(wc -l < "$TMP/systemctl.log" 2>/dev/null || echo 0)

env HOME="$TMPHOME_W" PATH="$WIN_STUB:$STUB:$PATH" \
  bash "$SRC/install.sh" --java "$FAKE_JAVA" --adb "$SDK_W/adb" --jar "$JAR" --no-ui --home "$TMPHOME_W" \
  >"$TMP/win-install.log" 2>&1; rcw=$?
dump_on_fail "$rcw" "$TMP/win-install.log"
sc_after=$(wc -l < "$TMP/systemctl.log" 2>/dev/null || echo 0)

check "win: install exits 0" test "$rcw" -eq 0
check "win: corral.bat installed verbatim" bash -c \
  "[ -f '$TMPHOME_W/bin/corral.bat' ] && cmp -s '$SRC/corral.bat' '$TMPHOME_W/bin/corral.bat'"
check "win: adb-wrapper.bat installed verbatim" bash -c \
  "[ -f '$TMPHOME_W/bin/adb-wrapper.bat' ] && cmp -s '$SRC/adb-wrapper.bat' '$TMPHOME_W/bin/adb-wrapper.bat'"
# F2 regression: the POSIX corral/adb scripts must NOT land on the Windows user PATH
check "win: POSIX corral/adb shims are NOT installed (F2)" bash -c \
  "[ ! -e '$TMPHOME_W/bin/corral' ] && [ ! -e '$TMPHOME_W/bin/adb' ]"
check "win: no systemd unit generated" test ! -e "$UNIT_W"
check "win: systemctl never invoked" test "$sc_before" = "$sc_after"
# the SDK shim is the same POSIX-on-the-adb-path defect, so Windows must not install it either
check "win: SDK adb left untouched (no POSIX wrapper on the adb path)" \
  test "$(sha256sum "$SDK_W/adb" | cut -d' ' -f1)" = "$WIN_ADB_SHA"
# honest reporting: platform, the not-done lines, and no claim of an absent shim/unit/launcher
check "win: output states the platform" grep -q 'platform: Windows' "$TMP/win-install.log"
check "win: output says the POSIX shim and systemd unit were NOT done and no console was installed" bash -c \
  "grep -q 'no POSIX corral/adb shim' '$TMP/win-install.log' && grep -q 'no systemd unit' '$TMP/win-install.log' && grep -q 'no corral-ui console' '$TMP/win-install.log' && [ ! -e '$TMPHOME_W/bin/corral-ui.bat' ]"
check "win: never claims a shim/unit that does not exist" bash -c \
  "! grep -qi 'shim is active' '$TMP/win-install.log' && ! grep -q 'Installed: corral-ui (~/bin/corral-ui' '$TMP/win-install.log'"
check "win: gate points at the .bat shim" grep -qF "$TMPHOME_W/bin/corral.bat" "$TMPHOME_W/.gradle/init.d/corral-gate.gradle.kts"
# the install above already replaced the jar with a working rename: it must be the real file, and
# nothing temp is left beside it
check "win: daemon jar installed" cmp -s "$JAR" "$TMPHOME_W/.corral/corral-daemon-all.jar"
check "win: no jar temp file left behind" bash -c "! ls '$TMPHOME_W/.corral' | grep -q '\.new\.'"

# ===== row 31 / F2: an UNCHANGED .bat twin is never rewritten, and the summary says so ==========
# cmd.exe does not keep a batch file's handle open: it re-opens the file by NAME and resumes at the
# saved byte offset, so rewriting corral.bat under an in-flight `corral devices` makes that call
# execute a stale-offset line (QA pass 43 §5 F2, measured on this box: `'C:\Program' is not
# recognized`, rc=9009, CLI work already done; the same race against adb-wrapper.bat turned a
# successful adb call's rc from 0 into 1). A temp+rename does NOT help — cmd.exe lands on the new
# file either way — so an unchanged twin must not be written at all: same inode, same mtime.
# Identity is read with `stat -c '%i %Y'` (inode + mtime; coreutils ships in Git Bash and the QA
# itself used the inode column to prove `mv -f` was atomic). The inode IS available on this host, so
# no mtime-only fallback is used; mtime is the column that separates "no write" from the old
# in-place `cp` (which keeps the inode and rewrites the bytes), the inode is what proves a changed
# twin was written by rename in (b).
bat_cp=$(grep -nE '^[[:space:]]*cp[[:space:]]+"\$SCRIPT_DIR/(corral|adb-wrapper)\.bat"' "$SRC/install.sh" || true)
check "bat freeze: no plain cp of a .bat twin in install.sh (the pre-change write)" test -z "$bat_cp"
check "bat freeze: both twins go through the cmp-guarded bat_install" \
  test "$(grep -cE '^[[:space:]]*bat_install (corral|adb-wrapper)\.bat' "$SRC/install.sh")" -eq 2
check "bat freeze: the skip is a byte comparison against the bundle, not a date or size guess" \
  grep -qF '[ -f "$dst" ] && cmp -s "$src" "$dst"' "$SRC/install.sh"

stat_bat() { stat -c '%i %Y' "$1" 2>/dev/null; }
stat_ino() { stat -c '%i' "$1" 2>/dev/null; }
# (a) the install above wrote both twins because they were absent. A second install of the SAME
# bundle must not touch them: not their bytes (obviously), and not their inode or mtime either.
BAT_BEFORE_C=$(stat_bat "$TMPHOME_W/bin/corral.bat")
BAT_BEFORE_A=$(stat_bat "$TMPHOME_W/bin/adb-wrapper.bat")
sleep 1   # the mtime column has 1s resolution; without this a `cp` could land inside the same second
env HOME="$TMPHOME_W" PATH="$WIN_STUB:$STUB:$PATH" \
  bash "$SRC/install.sh" --java "$FAKE_JAVA" --adb "$SDK_W/adb" --jar "$JAR" --no-ui --home "$TMPHOME_W" \
  >"$TMP/win-reinstall.log" 2>&1; rcwr=$?
dump_on_fail "$rcwr" "$TMP/win-reinstall.log"
check "bat freeze: the unchanged re-install exits 0" test "$rcwr" -eq 0
check "bat freeze: the unchanged corral.bat is NOT rewritten (same inode + mtime)" \
  test "$(stat_bat "$TMPHOME_W/bin/corral.bat")" = "$BAT_BEFORE_C"
check "bat freeze: the unchanged adb-wrapper.bat is NOT rewritten (same inode + mtime)" \
  test "$(stat_bat "$TMPHOME_W/bin/adb-wrapper.bat")" = "$BAT_BEFORE_A"
check "bat freeze: both twins still hold the bundle's bytes" bash -c \
  "cmp -s '$SRC/corral.bat' '$TMPHOME_W/bin/corral.bat' && cmp -s '$SRC/adb-wrapper.bat' '$TMPHOME_W/bin/adb-wrapper.bat'"
check "bat freeze: the install line names BOTH twins as Unchanged" \
  grep -q '^Unchanged: corral.bat, adb-wrapper.bat (' "$TMP/win-reinstall.log"
check "bat freeze: the closing summary names BOTH twins as Unchanged" \
  grep -q '^Unchanged Windows shims: corral.bat, adb-wrapper.bat (' "$TMP/win-reinstall.log"
check "bat freeze: the summary does NOT claim it installed a twin it did not write" bash -c \
  "! grep -qE '^(Installed: corral\.bat|Installed Windows shims)' '$TMP/win-reinstall.log'"

# (b) a release that REALLY edits a twin: the bytes differ, so the write is deliberate and must land
# — atomically (no caller can ever see a half-written file) — while the twin that did not change is
# still untouched, and the summary names both facts plus the one window that remains: a call already
# in flight ACROSS that write. Refusing instead (the other option the owner left open) would leave
# the box permanently unable to receive a changed twin, so it is not what this implements; the
# `--refuse` alternative would have to fail here, which is why (b) asserts the write.
BAT_BUNDLE="$TMP/bat-bundle"; mkdir -p "$BAT_BUNDLE"
cp "$SRC/install.sh" "$SRC/corral.bat" "$SRC/adb-wrapper.bat" "$SRC/corral-gate.gradle.kts" \
   "$SRC/corral-rules" "$SRC/corral" "$SRC/adb-wrapper" "$SRC/corral.service" "$BAT_BUNDLE/"
bundle_skill "$BAT_BUNDLE"
printf 'rem next release marker: a changed twin\r\n' >> "$BAT_BUNDLE/corral.bat"
check "bat changed: the next-release corral.bat really differs from the installed one" bash -c \
  "! cmp -s '$BAT_BUNDLE/corral.bat' '$TMPHOME_W/bin/corral.bat'"
BAT_C_BEFORE=$(stat_bat "$TMPHOME_W/bin/corral.bat")
BAT_C_INO=$(stat_ino "$TMPHOME_W/bin/corral.bat")
BAT_A_BEFORE=$(stat_bat "$TMPHOME_W/bin/adb-wrapper.bat")
sleep 1
env HOME="$TMPHOME_W" PATH="$WIN_STUB:$STUB:$PATH" \
  bash "$BAT_BUNDLE/install.sh" --java "$FAKE_JAVA" --adb "$SDK_W/adb" --jar "$JAR" --no-ui \
  --home "$TMPHOME_W" >"$TMP/win-batchanged.log" 2>&1; rcb=$?
dump_on_fail "$rcb" "$TMP/win-batchanged.log"
check "bat changed: the install exits 0" test "$rcb" -eq 0
check "bat changed: the new corral.bat is installed byte-for-byte" \
  cmp -s "$BAT_BUNDLE/corral.bat" "$TMPHOME_W/bin/corral.bat"
check "bat changed: it was written by RENAME, not in place (inode changed)" \
  test "$(stat_ino "$TMPHOME_W/bin/corral.bat")" != "$BAT_C_INO"
check "bat changed: it is newer than the run that skipped it (mtime moved)" \
  test "$(stat_bat "$TMPHOME_W/bin/corral.bat")" != "$BAT_C_BEFORE"
check "bat changed: no half-written temp file is left beside it" bash -c \
  "! ls '$TMPHOME_W/bin' | grep -q '\.new\.'"
check "bat changed: the twin that did NOT change is still untouched (same inode + mtime)" \
  test "$(stat_bat "$TMPHOME_W/bin/adb-wrapper.bat")" = "$BAT_A_BEFORE"
check "bat changed: the summary names exactly the one that was written" bash -c \
  "grep -q '^Installed: corral.bat (' '$TMP/win-batchanged.log' && ! grep -q 'corral.bat, adb-wrapper.bat' '$TMP/win-batchanged.log'"
check "bat changed: the summary names exactly the one that was unchanged" \
  grep -q '^Unchanged: adb-wrapper.bat (' "$TMP/win-batchanged.log"
# The WARNING is the ONLY user-facing mitigation for the one window left, so it must be true and
# actionable for THIS run: name what an in-flight caller may have seen, tell the user to distrust and
# re-run that call, and never advise a re-install — that runs AFTER the write and protects nothing.
check "bat changed: the summary says so and names the narrow in-flight window, for that twin only" bash -c \
  "grep -q '^WARNING: rewrote corral.bat ' '$TMP/win-batchanged.log' && ! grep -q '^WARNING: rewrote adb-wrapper.bat' '$TMP/win-batchanged.log' && grep -q 'in flight ACROSS this write' '$TMP/win-batchanged.log' && grep -q \"'is not recognized', rc 9009\" '$TMP/win-batchanged.log' && grep -q 'cannot be trusted' '$TMP/win-batchanged.log' && grep -q 're-run that call now' '$TMP/win-batchanged.log' && ! grep -q 're-run with no corral' '$TMP/win-batchanged.log'"

# (c) a failed twin write is still checked: non-zero, the file named, nothing half-written, and no
# install summary claiming success. The rename is refused exactly as Windows refuses a locked file;
# the jar's own replace is untouched, so the refusal is the .bat step's alone.
BATFAIL_STUB="$TMP/batfailstub"; mkdir -p "$BATFAIL_STUB"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$BATFAIL_STUB/uname"; chmod +x "$BATFAIL_STUB/uname"
cp "$TMP/powershell-stub.sh" "$BATFAIL_STUB/powershell.exe"; chmod +x "$BATFAIL_STUB/powershell.exe"
cp "$WIN_STUB/schtasks" "$BATFAIL_STUB/schtasks"; chmod +x "$BATFAIL_STUB/schtasks"
REAL_MV_BAT=$(command -v mv)
printf '%s\n' '#!/bin/sh' \
  'for a in "$@"; do case "$a" in *.bat.new.*) echo "mv: cannot move $a: Permission denied" >&2; exit 1;; esac; done' \
  "exec $REAL_MV_BAT \"\$@\"" > "$BATFAIL_STUB/mv"
chmod +x "$BATFAIL_STUB/mv"
# $SRC's corral.bat is the ORIGINAL while the installed one carries (b)'s marker: the bytes differ,
# so this run must attempt the write and be refused.
BAT_FAIL_SHA=$(sha256sum "$TMPHOME_W/bin/corral.bat" | cut -d' ' -f1)
env HOME="$TMPHOME_W" PATH="$BATFAIL_STUB:$STUB:$PATH" \
  bash "$SRC/install.sh" --java "$FAKE_JAVA" --adb "$SDK_W/adb" --jar "$JAR" --no-ui --home "$TMPHOME_W" \
  >"$TMP/win-batfail.log" 2>&1; rcbf=$?
check "bat write fails: the install refuses (non-zero)" test "$rcbf" -ne 0
check "bat write fails: the message says the file was NOT replaced, naming it" \
  grep -q 'corral.bat was NOT replaced' "$TMP/win-batfail.log"
check "bat write fails: the refusal also names the path it could not install" \
  grep -qF "ERROR: cannot install $TMPHOME_W/bin/corral.bat." "$TMP/win-batfail.log"
check "bat write fails: the installed twin is untouched (byte-identical, no partial file)" bash -c \
  "[ \"\$(sha256sum '$TMPHOME_W/bin/corral.bat' | cut -d' ' -f1)\" = '$BAT_FAIL_SHA' ] && ! ls '$TMPHOME_W/bin' | grep -q '\.new\.'"
check "bat write fails: no install summary is printed" bash -c \
  "! grep -q '==> Installed to' '$TMP/win-batfail.log'"

# ===== Windows + a running daemon (review 42 §1, row 33 F4): the jar cannot be replaced, so the
# install must NOT claim success — but it must not be a no-op upgrade either. A running JVM holds its
# jar open on Windows and the rename is refused; the `mv` stub below refuses ONLY the daemon jar,
# exactly as the OS does. The run continues: the shims and the gradle gate are installed, the
# Scheduled Task definition is refreshed, `/run` is NOT attempted (the running daemon holds the port,
# so a second JVM would only fail to bind), the summary names the jar as the one failure and what was
# refreshed, and the exit code is non-zero.
LOCK_STUB="$TMP/lockstub"; mkdir -p "$LOCK_STUB"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$LOCK_STUB/uname"
cat > "$LOCK_STUB/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$TMP/lock-schtasks.log"
echo 'SUCCESS: The scheduled task "CorralDaemon" has successfully been created.'
exit 0
EOF
REAL_MV=$(command -v mv)
cat > "$LOCK_STUB/mv" <<EOF
#!/bin/sh
for a in "\$@"; do
  case "\$a" in */corral-daemon-all.jar)
    echo "mv: cannot move '\$a': Device or resource busy" >&2; exit 1;;
  esac
done
exec "$REAL_MV" "\$@"
EOF
chmod +x "$LOCK_STUB/uname" "$LOCK_STUB/mv" "$LOCK_STUB/schtasks"
ps_stub "$LOCK_STUB"
: > "$TMP/lock-schtasks.log"
LOCK_HOME="$TMP/home-lock"; SDK_LOCK="$LOCK_HOME/Android/Sdk/platform-tools"
mkdir -p "$SDK_LOCK" "$LOCK_HOME/bin" "$LOCK_HOME/.corral"; : > "$LOCK_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "lock-sdk-adb $@"' > "$SDK_LOCK/adb"; chmod +x "$SDK_LOCK/adb"
printf 'old daemon jar\n' > "$LOCK_HOME/.corral/corral-daemon-all.jar"
lock_inode=$(ls -i "$LOCK_HOME/.corral/corral-daemon-all.jar" | cut -d' ' -f1)
lock_sha=$(sha256sum "$LOCK_HOME/.corral/corral-daemon-all.jar" | cut -d' ' -f1)
env HOME="$LOCK_HOME" PATH="$LOCK_STUB:$STUB:$PATH" \
  bash "$SRC/install.sh" --java "$FAKE_JAVA" --adb "$SDK_LOCK/adb" --jar "$JAR" --no-ui --home "$LOCK_HOME" \
  >"$TMP/lock-install.log" 2>&1; rcl=$?
check "locked jar: install refuses (non-zero), it does not report success" test "$rcl" -ne 0
check "locked jar: says the jar was NOT replaced" grep -q 'corral-daemon-all.jar was NOT replaced' "$TMP/lock-install.log"
check "locked jar: says the old daemon is still running the old jar and serving it" bash -c \
  "grep -q 'still running the OLD jar' '$TMP/lock-install.log' && grep -q 'still serving the previous version' '$TMP/lock-install.log'"
check "locked jar: names the command that unblocks a re-run" grep -q 'schtasks /end /tn CorralDaemon' "$TMP/lock-install.log"
check "locked jar: the previous jar is untouched (same inode, same bytes)" bash -c \
  "[ \"\$(ls -i '$LOCK_HOME/.corral/corral-daemon-all.jar' | cut -d' ' -f1)\" = '$lock_inode' ] && [ \"\$(sha256sum '$LOCK_HOME/.corral/corral-daemon-all.jar' | cut -d' ' -f1)\" = '$lock_sha' ]"
check "locked jar: the temp file is cleaned up" bash -c "! ls '$LOCK_HOME/.corral' | grep -q '\.new\.'"
# F4: the refusal no longer aborts the run — everything independent of the jar is still refreshed.
check "locked jar: the Windows shims were still installed (F4: the run continued)" bash -c \
  "cmp -s '$SRC/corral.bat' '$LOCK_HOME/bin/corral.bat' && cmp -s '$SRC/adb-wrapper.bat' '$LOCK_HOME/bin/adb-wrapper.bat'"
check "locked jar: the gradle gate was still installed (F4)" test -s "$LOCK_HOME/.gradle/init.d/corral-gate.gradle.kts"
check "locked jar: the Scheduled Task definition was refreshed (F4)" \
  grep -q '/create /tn CorralDaemon' "$TMP/lock-schtasks.log"
check "locked jar: no second daemon was started (/run not attempted)" bash -c \
  "! grep -q '/run /tn CorralDaemon' '$TMP/lock-schtasks.log'"
check "locked jar: the summary names the jar as the one thing NOT refreshed (F4)" \
  grep -q '^==> Install INCOMPLETE — corral-daemon-all.jar was NOT refreshed$' "$TMP/lock-install.log"
check "locked jar: the summary names what WAS refreshed (F4)" bash -c \
  "grep -q '^Refreshed by this run: the Windows shims' '$TMP/lock-install.log' && grep -q 'the CorralDaemon Scheduled Task' '$TMP/lock-install.log'"
check "locked jar: the task line says refreshed but not started (F4)" \
  grep -q 'refreshed (auto-starts at logon) but NOT started by this run' "$TMP/lock-install.log"
check "locked jar: the run still exits before claiming a completed upgrade" bash -c \
  "! grep -q '^==> Installed\. Smoke-test:' '$TMP/lock-install.log'"

# ===== row 36 (review 44 §4): the CONSOLE jar gets the same treatment. A running console holds its
# jar open on Windows exactly as a running daemon does. The stub refuses the rename of the jar(s)
# named by LOCK_DAEMON_TOO, so one scenario can hold both and another only the console. The run must
# continue past the refusal(s) — shims, gradle gate and Scheduled Task — and name EVERY jar left
# behind in one INCOMPLETE summary, exiting non-zero.
UI_LOCK_STUB="$TMP/uilockstub"; mkdir -p "$UI_LOCK_STUB"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$UI_LOCK_STUB/uname"
cat > "$UI_LOCK_STUB/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$TMP/uilock-schtasks.log"
echo 'SUCCESS: The scheduled task "CorralDaemon" has successfully been created.'
exit 0
EOF
cat > "$UI_LOCK_STUB/mv" <<EOF
#!/bin/sh
for a in "\$@"; do
  case "\$a" in
    */corral-ui-all.jar)
      echo "mv: cannot move '\$a': Device or resource busy" >&2; exit 1;;
    */corral-daemon-all.jar)
      if [ "\${LOCK_DAEMON_TOO:-1}" = 1 ]; then
        echo "mv: cannot move '\$a': Device or resource busy" >&2; exit 1
      fi;;
  esac
done
exec "$REAL_MV" "\$@"
EOF
chmod +x "$UI_LOCK_STUB/uname" "$UI_LOCK_STUB/mv" "$UI_LOCK_STUB/schtasks"
ps_stub "$UI_LOCK_STUB"
mk_ui_lock_home() { # mk_ui_lock_home <home>
  local h="$1" sdk="$1/Android/Sdk/platform-tools"
  mkdir -p "$sdk" "$h/bin" "$h/.corral"; : > "$h/.bashrc"
  printf '%s\n' '#!/bin/sh' 'echo "uilock-sdk-adb $@"' > "$sdk/adb"; chmod +x "$sdk/adb"
  printf 'old daemon jar\n' > "$h/.corral/corral-daemon-all.jar"
  printf 'old console jar\n' > "$h/.corral/corral-ui-all.jar"
}
UI_LOCK_HOME="$TMP/home-uilock"; mk_ui_lock_home "$UI_LOCK_HOME"
ui_lock_inode=$(ls -i "$UI_LOCK_HOME/.corral/corral-ui-all.jar" | cut -d' ' -f1)
ui_lock_sha=$(sha256sum "$UI_LOCK_HOME/.corral/corral-ui-all.jar" | cut -d' ' -f1)
: > "$TMP/uilock-schtasks.log"
env HOME="$UI_LOCK_HOME" PATH="$UI_LOCK_STUB:$STUB:$PATH" LOCK_DAEMON_TOO=1 \
  bash "$SRC/install.sh" --java "$FAKE_JAVA" --adb "$UI_LOCK_HOME/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --ui --home "$UI_LOCK_HOME" >"$TMP/uilock-install.log" 2>&1; rcuil=$?
check "console jar locked: the install exits non-zero" test "$rcuil" -ne 0
check "console jar locked: it does not claim to have installed the console jar" bash -c \
  "! grep -q '^Installed: corral-ui jar' '$TMP/uilock-install.log'"
check "console jar locked: says the console jar was NOT replaced, on the console's own terms" bash -c \
  "grep -q 'corral-ui-all.jar was NOT replaced' '$TMP/uilock-install.log' && grep -q 'running console on Windows keeps its jar open' '$TMP/uilock-install.log'"
check "console jar locked: the previous console jar is untouched (same inode, same bytes)" bash -c \
  "[ \"\$(ls -i '$UI_LOCK_HOME/.corral/corral-ui-all.jar' | cut -d' ' -f1)\" = '$ui_lock_inode' ] && [ \"\$(sha256sum '$UI_LOCK_HOME/.corral/corral-ui-all.jar' | cut -d' ' -f1)\" = '$ui_lock_sha' ]"
check "console jar locked: no half-written temp file is left beside either jar" bash -c \
  "! ls '$UI_LOCK_HOME/.corral' | grep -q '\.new\.'"
check "console jar locked: the run CONTINUED to the shims, gate and task" bash -c \
  "cmp -s '$SRC/corral.bat' '$UI_LOCK_HOME/bin/corral.bat' && test -s '$UI_LOCK_HOME/.gradle/init.d/corral-gate.gradle.kts' && grep -q '/create /tn CorralDaemon' '$TMP/uilock-schtasks.log'"
check "console jar locked: no second daemon was started (/run not attempted)" bash -c \
  "! grep -q '/run /tn CorralDaemon' '$TMP/uilock-schtasks.log'"
check "console jar locked: ONE summary names BOTH jars as NOT refreshed" \
  grep -q '^==> Install INCOMPLETE — corral-daemon-all.jar and corral-ui-all.jar were NOT refreshed$' "$TMP/uilock-install.log"
check "console jar locked: the summary lists both jar paths under NOT refreshed:" bash -c \
  "sed -n '/^NOT refreshed:/,/^Everything else is current/p' '$TMP/uilock-install.log' | grep -q 'corral-daemon-all.jar' && sed -n '/^NOT refreshed:/,/^Everything else is current/p' '$TMP/uilock-install.log' | grep -q 'corral-ui-all.jar'"
check "console jar locked: the summary names both remedies (stop the daemon, quit the console)" bash -c \
  "grep -q 'schtasks /end /tn CorralDaemon' '$TMP/uilock-install.log' && grep -q 'quit the Corral console' '$TMP/uilock-install.log'"
check "console jar locked: the run does not print a completed-install summary" bash -c \
  "! grep -q '^==> Installed\. Smoke-test:' '$TMP/uilock-install.log'"

# Console jar ONLY: the daemon jar was refreshed, so the task may be started; the summary must be
# singular, still name the console, and the exit still non-zero.
UI_ONLY_HOME="$TMP/home-uionly"; mk_ui_lock_home "$UI_ONLY_HOME"
: > "$TMP/uilock-schtasks.log"
env HOME="$UI_ONLY_HOME" PATH="$UI_LOCK_STUB:$STUB:$PATH" LOCK_DAEMON_TOO=0 \
  bash "$SRC/install.sh" --java "$FAKE_JAVA" --adb "$UI_ONLY_HOME/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --ui --home "$UI_ONLY_HOME" >"$TMP/uionly-install.log" 2>&1; rcuio=$?
check "console jar only: the install exits non-zero" test "$rcuio" -ne 0
check "console jar only: the summary names only the console jar" \
  grep -q '^==> Install INCOMPLETE — corral-ui-all.jar was NOT refreshed$' "$TMP/uionly-install.log"
check "console jar only: only the console jar is listed as not refreshed" bash -c \
  "sed -n '/^NOT refreshed:/,/^Everything else is current/p' '$TMP/uionly-install.log' | grep -q 'corral-ui-all.jar' && ! sed -n '/^NOT refreshed:/,/^Everything else is current/p' '$TMP/uionly-install.log' | grep -q 'corral-daemon-all.jar'"
check "console jar only: the daemon jar WAS refreshed and the task started" bash -c \
  "cmp -s '$JAR' '$UI_ONLY_HOME/.corral/corral-daemon-all.jar' && grep -q '/run /tn CorralDaemon' '$TMP/uilock-schtasks.log'"
check "console jar only: the trust line does not say the task was not started" bash -c \
  "! grep -q 'definition refreshed; NOT started' '$TMP/uionly-install.log'"
# Row 114: a locked console jar must not stop the Windows console launcher from being written or
# refreshed against the stable installed jar path; the launcher is independent of the jar lock.
check "console jar locked: the Windows console launcher is still written against the stable jar path" bash -c \
  "[ -f '$UI_LOCK_HOME/bin/corral-ui.bat' ] && grep -qF 'start \"\" \"$(winp "$FAKE_JAVA")\" -jar \"$(winp "$UI_LOCK_HOME/.corral/corral-ui-all.jar")\" %*' '$UI_LOCK_HOME/bin/corral-ui.bat'"
check "console jar only: the Windows console launcher is written against the stable jar path" bash -c \
  "[ -f '$UI_ONLY_HOME/bin/corral-ui.bat' ] && grep -qF 'start \"\" \"$(winp "$FAKE_JAVA")\" -jar \"$(winp "$UI_ONLY_HOME/.corral/corral-ui-all.jar")\" %*' '$UI_ONLY_HOME/bin/corral-ui.bat'"

# ===== POSIX byte-for-byte guard: the Linux path must not change =====
# Compare the current installer against the pre-change installer (the commit this row branched from,
# ee9cc77) on identical POSIX sandboxes: same exit code, same messages, same installed files/content.
# Reusing one sandbox path keeps absolute paths identical so hashes and messages are comparable.
# The skip is LOUD: a silent skip would leave every Linux user unguarded without anyone noticing.
if [ "$BUILD" != 1 ]; then
  echo "skip: POSIX byte-for-byte guard needs the source tree + git history (a deployed bundle has neither)"
elif ! git -C "$ROOT" cat-file -e ee9cc77:scripts/install.sh 2>/dev/null; then
  echo "skip: POSIX byte-for-byte guard — base commit ee9cc77 is not in this clone, so the Linux path is"
  echo "      UNGUARDED here; CI must check out with actions/checkout fetch-depth: 0."
else
  # Each installer runs from its own bundle dir with identical sibling assets, so SCRIPT_DIR is
  # analogous and the only difference is install.sh itself.
  for label in pre new; do
    mkdir -p "$TMP/posix-$label-bundle"
    cp "$SRC/adb-wrapper" "$SRC/corral" "$SRC/corral.service" "$SRC/corral-gate.gradle.kts" \
       "$SRC/corral-rules" "$TMP/posix-$label-bundle/"
    bundle_skill "$TMP/posix-$label-bundle"
  done
  git -C "$ROOT" show ee9cc77:scripts/install.sh > "$TMP/posix-pre-bundle/install.sh"
  cp "$SRC/install.sh" "$TMP/posix-new-bundle/install.sh"

  CMP_HOME="$TMP/cmp-home"
  posix_snapshot() { # posix_snapshot <bundle-dir> <label> [extra installer args...]
    local bundle="$1" label="$2"; shift 2
    rm -rf "$CMP_HOME"
    mkdir -p "$CMP_HOME/Android/Sdk/platform-tools" "$CMP_HOME/bin"
    printf '%s\n' '#!/bin/sh' 'echo "cmp-adb $@"' > "$CMP_HOME/Android/Sdk/platform-tools/adb"
    chmod +x "$CMP_HOME/Android/Sdk/platform-tools/adb"
    : > "$CMP_HOME/.bashrc"
    env HOME="$CMP_HOME" PATH="$STUB:$PATH" bash "$bundle/install.sh" --java "$FAKE_JAVA" \
      --adb "$CMP_HOME/Android/Sdk/platform-tools/adb" --jar "$JAR" --no-ui --home "$CMP_HOME" "$@" \
      > "$TMP/$label.log" 2>&1
    echo "$?" > "$TMP/$label.rc"
    # ~/.agents and ~/.claude are this change's deliberate POSIX delta — a fresh host now gets the
    # skill and the Claude Code link — and are pinned by the row-90 rows above, so they are the one
    # thing this guard does not compare. Everything else must still match byte for byte.
    # A8 F3 is the second deliberate delta: the generated unit used to bake in one absolute JDK path,
    # and now carries a PATH plus `env java` — a shape the pre-change installer CANNOT produce from the
    # same template, so a byte comparison of that one file compares nothing. The new shape and the
    # upgrade case are pinned by the F3 rows above instead.
    ( cd "$CMP_HOME" && find . -type f | sort \
        | grep -vE '^\./(\.agents|\.claude)/|^\./\.config/systemd/user/corral\.service$|^\./\.config/corral/access$' \
        | xargs sha256sum ) > "$TMP/$label.files"
  }
  posix_snapshot "$TMP/posix-pre-bundle" posix-pre
  posix_snapshot "$TMP/posix-new-bundle" posix-new --no-suggest
  check "POSIX: exit code matches the pre-change installer" cmp -s "$TMP/posix-pre.rc" "$TMP/posix-new.rc"
  # The closing hint is deliberately rewritten (review 44 §5: the old one pointed at a checklist the
  # guide no longer has). Everything else stays byte-pinned, including the whole install summary
  # around it. BOTH hint pairs — the pre-change pair and the new pair — are deleted from BOTH sides,
  # so the hint is pinned by its own assertion in the docs block below; nothing about it may be left
  # unpinned. The same for the agent-skill block: row 90 deliberately flipped it on POSIX (a fresh
  # host now gets the skill and the ~/.claude link instead of the old honesty line), so those lines
  # are deleted from both sides and pinned by the row-90 rows above; every other line must match.
  # A8 F1/F2 add the "what landed + the PATH line" block and the port-bearing smoke header; they are
  # deleted from both sides here and pinned by the F1/F2 rows above, which read the same emitter.
  # Row 81's installer half rewrites the stash account ("or replaced a stale one" was the falsehood):
  # the new wording and the backup-file lines are pinned by the row-81 rows further up, so they are
  # dropped from both sides here like every other deliberate delta.
  # No alternative may contain the sed address delimiter `/`: a `/` ends the address early, sed then
  # fails on BOTH sides and two empty files compare equal — the guard would pass vacuously (the
  # non-empty check below is what makes that loud instead).
  drop_re='^\(Cutover checklist (\|then verify a gradle installDebug\|Adoption guide (\|Then verify: corral doctor\|Agent skill not installed: no ~\|Installed the corral agent skill (\|Linked the corral agent skill for Claude Code (\|Left alone (not a symlink into ~\|Access file: \|==> Installed to \|  CLI + adb wrapper: \|  console: \|  daemon jar: \|PATH: put \|  export PATH=\|  (appended to \|  ([^ ]* already contain it\|  (there is no \|==> Installed. Smoke-test\|Stashed real adb as \|  an adb.real already there was NOT overwritten\|  An adb.real already at \)'
  sed -e "/$drop_re/d" "$TMP/posix-pre.log" > "$TMP/posix-pre.log.cmp"
  sed -e "/$drop_re/d" "$TMP/posix-new.log" > "$TMP/posix-new.log.cmp"
  check "POSIX: the filtered logs both have content (a broken filter cannot pass the next row vacuously)" \
    bash -c "[ -s '$TMP/posix-pre.log.cmp' ] && [ -s '$TMP/posix-new.log.cmp' ]"
  check "POSIX: every message matches the pre-change installer (byte-for-byte, minus the rewritten guide hint)" \
    cmp -s "$TMP/posix-pre.log.cmp" "$TMP/posix-new.log.cmp"
  check "POSIX: installed files + contents match the pre-change installer" cmp -s "$TMP/posix-pre.files" "$TMP/posix-new.files"
fi

# ===== POSIX guard, second scenario: an SDK at the Windows location must not change POSIX (SF1) ==
# The guard above always puts the SDK at the classic $HOME/Android/Sdk path AND passes --adb, so it
# never exercises adb DETECTION — which is exactly the code this change touched. With an SDK (only)
# under $HOME/AppData/Local/Android/Sdk, no --adb and no SDK on PATH, detection decides everything:
# the change's parent (f4f2270) refuses (rc=1, nothing written), while HEAD without the IS_WINDOWS
# gate resolves that adb, wraps it with install_sdk_shim and exits 0 — a Linux behaviour change no
# row above would have caught. The reference is the parent commit, and the parity claim is the full
# one (exit code, messages and installed file set): the POSIX refusal text is the parent's verbatim,
# because only the Windows branch may name the Windows SDK location. The skip is LOUD, as above.
if [ "$BUILD" != 1 ]; then
  echo "skip: POSIX AppData-path guard needs the source tree + git history (a deployed bundle has neither)"
elif ! git -C "$ROOT" cat-file -e f4f2270:scripts/install.sh 2>/dev/null; then
  echo "skip: POSIX AppData-path guard — parent commit f4f2270 is not in this clone, so the Windows"
  echo "      SDK location is UNGUARDED on POSIX here; CI must check out with fetch-depth: 0."
else
  for label in adpre adnew; do
    mkdir -p "$TMP/appdata-$label-bundle"
    cp "$SRC/adb-wrapper" "$SRC/corral" "$SRC/corral.service" "$SRC/corral-gate.gradle.kts" \
       "$SRC/corral-rules" "$TMP/appdata-$label-bundle/"
    bundle_skill "$TMP/appdata-$label-bundle"
  done
  git -C "$ROOT" show f4f2270:scripts/install.sh > "$TMP/appdata-adpre-bundle/install.sh"
  cp "$SRC/install.sh" "$TMP/appdata-adnew-bundle/install.sh"

  # The sandbox's ONLY adb sits at the AppData path, spelled the POSIX way (`adb`, because ADB_NAMES
  # on POSIX is `adb` alone). One sandbox path, reused, so both runs name identical absolute paths.
  AD_HOME="$TMP/appdata-home"
  AD_ADB="$AD_HOME/AppData/Local/Android/Sdk/platform-tools/adb"
  appdata_snapshot() { # appdata_snapshot <bundle-dir> <label>
    rm -rf "$AD_HOME"
    mkdir -p "$AD_HOME/AppData/Local/Android/Sdk/platform-tools" "$AD_HOME/bin"
    printf '%s\n' '#!/bin/sh' 'echo "appdata-adb $@"' > "$AD_ADB"
    chmod +x "$AD_ADB"
    : > "$AD_HOME/.bashrc"
    env HOME="$AD_HOME" PATH="$STUB:$PATH" bash "$1/install.sh" --java "$FAKE_JAVA" --jar "$JAR" \
      --no-ui --home "$AD_HOME" > "$TMP/$2.log" 2>&1
    echo "$?" > "$TMP/$2.rc"
    ( cd "$AD_HOME" && find . -type f | sort | xargs sha256sum ) > "$TMP/$2.files"
  }
  appdata_snapshot "$TMP/appdata-adpre-bundle" ad-pre
  appdata_snapshot "$TMP/appdata-adnew-bundle" ad-new
  # Discriminating rows: each fails the moment the AppData candidate resolves on POSIX.
  check "POSIX+AppData SDK: both refuse the out-of-tree adb — HEAD's exit code is the parent's (rc=1)" \
    bash -c "[ \"\$(cat '$TMP/ad-pre.rc')\" = 1 ] && cmp -s '$TMP/ad-pre.rc' '$TMP/ad-new.rc'"
  check "POSIX+AppData SDK: HEAD's refusal message is the parent's, byte-for-byte" \
    cmp -s "$TMP/ad-pre.log" "$TMP/ad-new.log"
  check "POSIX+AppData SDK: HEAD's file set + hashes are the parent's (nothing resolved, nothing shimmed)" \
    cmp -s "$TMP/ad-pre.files" "$TMP/ad-new.files"
  check "POSIX+AppData SDK: HEAD never gets as far as USING or shimming that adb" bash -c \
    "! grep -q 'Using adb' '$TMP/ad-new.log' && ! grep -q 'Ensured SDK adb shim' '$TMP/ad-new.log'"
  # Guard rows: true of both installers, and they define what "refused" has to mean — a refusal that
  # stopped being a refusal fails here even though both installers would agree with each other.
  check "POSIX+AppData SDK: the refusal is the adb one, and it offers --adb" bash -c \
    "grep -q 'refusing to shim one from outside' '$TMP/ad-new.log' && grep -q -- '--adb' '$TMP/ad-new.log' && grep -q -- '--adb' '$TMP/ad-pre.log'"
  check "POSIX+AppData SDK: the AppData adb is left as a real adb (no adb.real, no wrapper over it)" \
    bash -c "[ ! -e '$AD_ADB.real' ] && grep -q 'appdata-adb' '$AD_ADB' && ! grep -q 'corral adb wrapper' '$AD_ADB'"
  check "POSIX+AppData SDK: nothing was installed into the sandbox by the refused run" \
    bash -c "[ ! -e '$AD_HOME/.corral' ] && [ ! -e '$AD_HOME/bin/adb' ] && [ ! -e '$AD_HOME/bin/corral' ]"
fi

# ===== ROW 87: --client is the device host (gates + record file, never a daemon) =================
# A device host reaches a daemon on another machine, so the install lands the CLI + adb shims, the
# daemon jar, the gradle gate/rules and ~/.config/corral/url — and NONE of the daemon host's parts
# (unit, console, daemon.env, observer seeding). The record file belongs to Corral and is always
# rewritten; the rc exports are grep-guarded like the PATH/CORRAL_REAL_ADB lines.
CLIENT_HOME="$TMP/home-client"; CLIENT_SDK="$CLIENT_HOME/Android/Sdk/platform-tools"
mkdir -p "$CLIENT_SDK" "$CLIENT_HOME/bin"; : > "$CLIENT_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "client-sdk-adb $@"' > "$CLIENT_SDK/adb"; chmod +x "$CLIENT_SDK/adb"
client_run() {
  env HOME="$CLIENT_HOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" \
    --java "$FAKE_JAVA" --adb "$CLIENT_SDK/adb" --jar "$JAR" --home "$CLIENT_HOME" \
    --client --url "http://corral-lab:8798" "$@"
}
client_run >"$TMP/client1.log" 2>&1; rc_client=$?
dump_on_fail "$rc_client" "$TMP/client1.log"
check "87 client: install exits 0 and writes the shims, jar, gate and rules" bash -c \
  "[ '$rc_client' -eq 0 ] && [ -x '$CLIENT_HOME/bin/adb' ] && [ -x '$CLIENT_HOME/bin/corral' ] && [ -f '$CLIENT_HOME/.corral/corral-daemon-all.jar' ] && [ -f '$CLIENT_HOME/.gradle/init.d/corral-gate.gradle.kts' ] && [ -f '$CLIENT_HOME/.config/corral/rules' ]"

check "87 client: the record file is exactly CORRAL_URL and the two-line tcp socket (no //)" bash -c \
  "printf 'CORRAL_URL=http://corral-lab:8798\nADB_SERVER_SOCKET=tcp:corral-lab:5037\n' | cmp -s - '$CLIENT_HOME/.config/corral/url'"

# The two exports are grep-guarded: a re-run adds no second line for either.
client_run >"$TMP/client2.log" 2>&1; rc_client2=$?
dump_on_fail "$rc_client2" "$TMP/client2.log"
check "87 client: .bashrc exports CORRAL_URL and ADB_SERVER_SOCKET once each after a re-run" bash -c \
  "[ '$rc_client2' -eq 0 ] && [ \"\$(grep -c '^export CORRAL_URL=' '$CLIENT_HOME/.bashrc')\" -eq 1 ] && [ \"\$(grep -c '^export ADB_SERVER_SOCKET=' '$CLIENT_HOME/.bashrc')\" -eq 1 ]"

check "87 client: no systemd unit, no console and no daemon.env" bash -c \
  "[ ! -e '$CLIENT_HOME/.config/systemd/user/corral.service' ] && [ ! -e '$CLIENT_HOME/bin/corral-ui' ] && [ ! -e '$CLIENT_HOME/.corral/corral-ui-all.jar' ] && [ ! -e '$CLIENT_HOME/.local/share/applications/corral-ui.desktop' ] && [ ! -e '$CLIENT_HOME/.config/corral/daemon.env' ]"

# Either half of the pair alone is a usage error, never a half install.
client_usage_rc() {
  env HOME="$CLIENT_HOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" --home "$CLIENT_HOME" "$@" \
    >/dev/null 2>&1; echo $?
}
rc_client_no_url=$(client_usage_rc --client)
rc_url_no_client=$(client_usage_rc --url http://corral-lab:8798)
check "87 client: --client without --url and --url without --client both refuse with rc 2" bash -c \
  "[ '$rc_client_no_url' -eq 2 ] && [ '$rc_url_no_client' -eq 2 ]"

# A scheme-less --url is normalized before either the record file or the rc lines are written; a
# value that is still unusable after http:// is refused (never written as a garbage host).
CLIENT_NORM_HOME="$TMP/home-client-normalize"; CLIENT_NORM_SDK="$CLIENT_NORM_HOME/Android/Sdk/platform-tools"
mkdir -p "$CLIENT_NORM_SDK" "$CLIENT_NORM_HOME/bin"; : > "$CLIENT_NORM_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "norm-sdk-adb $@"' > "$CLIENT_NORM_SDK/adb"; chmod +x "$CLIENT_NORM_SDK/adb"
env HOME="$CLIENT_NORM_HOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$CLIENT_NORM_SDK/adb" --jar "$JAR" --home "$CLIENT_NORM_HOME" \
  --client --url "corral-lab:8798" >"$TMP/client-normalize.log" 2>&1; rc_norm=$?
dump_on_fail "$rc_norm" "$TMP/client-normalize.log"
check "87 client: a scheme-less --url is written with http:// in the record and the rc export" bash -c \
  "[ '$rc_norm' -eq 0 ] && printf 'CORRAL_URL=http://corral-lab:8798\nADB_SERVER_SOCKET=tcp:corral-lab:5037\n' | cmp -s - '$CLIENT_NORM_HOME/.config/corral/url' && grep -qx 'export CORRAL_URL=\"http://corral-lab:8798\"' '$CLIENT_NORM_HOME/.bashrc'"

CLIENT_BAD_HOME="$TMP/home-client-badurl"; mkdir -p "$CLIENT_BAD_HOME/bin"
rc_bad_url=$(env HOME="$CLIENT_BAD_HOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" --home "$CLIENT_BAD_HOME" \
  --client --url "fd00::5:8798" >"$TMP/client-badurl.log" 2>&1; echo $?)
check "87 client: an unusable --url is refused with rc 2 and writes nothing" bash -c \
  "[ '$rc_bad_url' -eq 2 ] && grep -q 'not a usable URL' '$TMP/client-badurl.log' && [ ! -e '$CLIENT_BAD_HOME/.config/corral/url' ] && [ ! -e '$CLIENT_BAD_HOME/.corral/corral-daemon-all.jar' ]"

# A loopback --url needs an explicit socket: deriving tcp:127.0.0.1:5037 would point adb at THIS
# machine's own server, not the tunnel/forward to the daemon host.
rc_client_loop_nosock=$(env HOME="$CLIENT_HOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" \
  --home "$CLIENT_HOME" --client --url "http://127.0.0.1:8798" >"$TMP/client-loop-nosock.log" 2>&1; echo $?)
check "87 client: a loopback --url without --adb-socket refuses with rc 2" bash -c \
  "[ '$rc_client_loop_nosock' -eq 2 ] && grep -q 'needs --adb-socket' '$TMP/client-loop-nosock.log'"

CLIENT_LO_HOME="$TMP/home-client-loop"; CLIENT_LO_SDK="$CLIENT_LO_HOME/Android/Sdk/platform-tools"
mkdir -p "$CLIENT_LO_SDK" "$CLIENT_LO_HOME/bin"; : > "$CLIENT_LO_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "loop-sdk-adb $@"' > "$CLIENT_LO_SDK/adb"; chmod +x "$CLIENT_LO_SDK/adb"
env HOME="$CLIENT_LO_HOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$CLIENT_LO_SDK/adb" --jar "$JAR" --home "$CLIENT_LO_HOME" \
  --client --url "http://127.0.0.1:8798" --adb-socket "tcp:127.0.0.1:15037" \
  >"$TMP/client-loop.log" 2>&1; rc_client_loop=$?
dump_on_fail "$rc_client_loop" "$TMP/client-loop.log"
check "87 client: a loopback --url with --adb-socket writes that socket to the record and the rc" bash -c \
  "[ '$rc_client_loop' -eq 0 ] && printf 'CORRAL_URL=http://127.0.0.1:8798\nADB_SERVER_SOCKET=tcp:127.0.0.1:15037\n' | cmp -s - '$CLIENT_LO_HOME/.config/corral/url' && grep -qx 'export ADB_SERVER_SOCKET=\"tcp:127.0.0.1:15037\"' '$CLIENT_LO_HOME/.bashrc'"

# Coexistence: a normal host install first (its own sandbox), then a client install over it. The
# client install must proceed, leave the unit byte-identical and say the daemon is untouched.
COEX_HOME="$TMP/home-client-coexist"; COEX_SDK="$COEX_HOME/Android/Sdk/platform-tools"
mkdir -p "$COEX_SDK" "$COEX_HOME/bin"; : > "$COEX_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "coexist-sdk-adb $@"' > "$COEX_SDK/adb"; chmod +x "$COEX_SDK/adb"
env HOME="$COEX_HOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$COEX_SDK/adb" --jar "$JAR" --no-ui --home "$COEX_HOME" \
  >"$TMP/client-coexist-host.log" 2>&1; rc_coexist_host=$?
COEX_UNIT="$COEX_HOME/.config/systemd/user/corral.service"
unit_sha_before=$(sha256sum "$COEX_UNIT" 2>/dev/null | cut -d' ' -f1)
env HOME="$COEX_HOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --jar "$JAR" --home "$COEX_HOME" --client --url "http://corral-lab:8798" \
  >"$TMP/client-coexist.log" 2>&1; rc_coexist=$?
unit_sha_after=$(sha256sum "$COEX_UNIT" 2>/dev/null | cut -d' ' -f1)
dump_on_fail "$rc_coexist_host" "$TMP/client-coexist-host.log"
dump_on_fail "$rc_coexist" "$TMP/client-coexist.log"
check "87 client: beside a host install it proceeds, leaves the unit byte-identical and says so" bash -c \
  "[ '$rc_coexist_host' -eq 0 ] && [ -n '$unit_sha_before' ] && [ '$rc_coexist' -eq 0 ] && [ '$unit_sha_before' = '$unit_sha_after' ] && grep -q 'Host install detected' '$TMP/client-coexist.log' && grep -q 'daemon left untouched' '$TMP/client-coexist.log'"

# Client uninstall beside a host install: the shims, gate and jar are shared, so removing them takes
# the host's PATH adb/corral too. The summary must say that honestly in ONE line, while the host's
# own unit and daemon.env stay byte-identical — never silently lose the entry points.
env HOME="$COEX_HOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" --home "$COEX_HOME" --client --uninstall \
  >"$TMP/client-coexist-uninstall.log" 2>&1; rc_coexist_un=$?
unit_sha_after_un=$(sha256sum "$COEX_UNIT" 2>/dev/null | cut -d' ' -f1)
dump_on_fail "$rc_coexist_un" "$TMP/client-coexist-uninstall.log"
check "87 client uninstall beside a host: the honest line names the removed shared pieces and the untouched daemon" bash -c \
  "[ '$rc_coexist_un' -eq 0 ] && grep -q '^Note: this host also runs a daemon, left untouched' '$TMP/client-coexist-uninstall.log' && grep -qF 'removed ~/bin/adb (the adb wrapper), ~/bin/corral, the gradle gate' '$TMP/client-coexist-uninstall.log' && ! grep '^Note:' '$TMP/client-coexist-uninstall.log' | grep -q 'the CLI jar' && grep -qF 'restored the SDK adb shim from adb.real' '$TMP/client-coexist-uninstall.log' && grep -qF 'PATH-side adb and corral entry points are gone' '$TMP/client-coexist-uninstall.log'"
check "87 client uninstall beside a host: the host's unit and daemon.env survive byte-identical" bash -c \
  "[ -n '$unit_sha_before' ] && [ '$unit_sha_before' = '$unit_sha_after_un' ] && [ -f '$COEX_HOME/.config/corral/daemon.env' ]"
check "87 client uninstall beside a host: the shared client pieces go but the daemon's jar is kept and named" bash -c \
  "[ ! -e '$COEX_HOME/bin/adb' ] && [ ! -e '$COEX_HOME/bin/corral' ] && [ ! -e '$COEX_HOME/.gradle/init.d/corral-gate.gradle.kts' ] && [ ! -e '$COEX_HOME/.config/corral/url' ] && [ -f '$COEX_HOME/.corral/corral-daemon-all.jar' ] && grep -qF 'Left in place (the daemon on this host runs it): ~/.corral/corral-daemon-all.jar' '$TMP/client-coexist-uninstall.log' && ! grep '^Removed:' '$TMP/client-coexist-uninstall.log' | grep -q 'corral-daemon-all.jar'"

# Idempotence of the whole client install: rc 0, no duplicate exports, the record file still two lines.
client_run >"$TMP/client3.log" 2>&1; rc_client3=$?
dump_on_fail "$rc_client3" "$TMP/client3.log"
check "87 client: a re-run is idempotent (rc 0, one export each, the record still two lines)" bash -c \
  "[ '$rc_client3' -eq 0 ] && [ \"\$(grep -c '^export CORRAL_URL=' '$CLIENT_HOME/.bashrc')\" -eq 1 ] && [ \"\$(grep -c '^export ADB_SERVER_SOCKET=' '$CLIENT_HOME/.bashrc')\" -eq 1 ] && [ \"\$(wc -l < '$CLIENT_HOME/.config/corral/url')\" -eq 2 ]"

# A new --url on a re-run must not leave the old export in force: the installer owns its exact
# `export NAME="..."` spelling, so it rewrites a differing line and names file, old and new.
client_run --url "http://new-lab:8798" >"$TMP/client-rerun-url.log" 2>&1; rc_client_rerun=$?
dump_on_fail "$rc_client_rerun" "$TMP/client-rerun-url.log"
check "87 client re-run: a new URL rewrites both rc exports and the record" bash -c \
  "[ '$rc_client_rerun' -eq 0 ] && grep -qx 'export CORRAL_URL=\"http://new-lab:8798\"' '$CLIENT_HOME/.bashrc' && grep -qx 'export ADB_SERVER_SOCKET=\"tcp:new-lab:5037\"' '$CLIENT_HOME/.bashrc' && [ \"\$(grep -c '^export CORRAL_URL=' '$CLIENT_HOME/.bashrc')\" -eq 1 ] && printf 'CORRAL_URL=http://new-lab:8798\nADB_SERVER_SOCKET=tcp:new-lab:5037\n' | cmp -s - '$CLIENT_HOME/.config/corral/url'"
check "87 client re-run: the warning names the rc file, the old value and the new value" bash -c \
  "grep -qF 'WARNING: $CLIENT_HOME/.bashrc exported an old CORRAL_URL (http://corral-lab:8798); rewriting it to the new value (http://new-lab:8798)' '$TMP/client-rerun-url.log' && grep -qF 'WARNING: $CLIENT_HOME/.bashrc exported an old ADB_SERVER_SOCKET (tcp:corral-lab:5037); rewriting it to the new value (tcp:new-lab:5037)' '$TMP/client-rerun-url.log'"

# The record file must bracket an IPv6 host. A separate sandbox keeps CLIENT_HOME's record intact.
# [::1] is loopback, so it also needs an explicit tunnel socket.
CLIENT6_HOME="$TMP/home-client-ipv6"; CLIENT6_SDK="$CLIENT6_HOME/Android/Sdk/platform-tools"
mkdir -p "$CLIENT6_SDK" "$CLIENT6_HOME/bin"; : > "$CLIENT6_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "client6-sdk-adb $@"' > "$CLIENT6_SDK/adb"; chmod +x "$CLIENT6_SDK/adb"
env HOME="$CLIENT6_HOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$CLIENT6_SDK/adb" --jar "$JAR" --home "$CLIENT6_HOME" \
  --client --url "http://[::1]:8798" --adb-socket "tcp:[::1]:15037" \
  >"$TMP/client6.log" 2>&1; rc_client6=$?
dump_on_fail "$rc_client6" "$TMP/client6.log"
check "87 client: an IPv6 --url and --adb-socket stay bracketed in the record file" bash -c \
  "[ '$rc_client6' -eq 0 ] && printf 'CORRAL_URL=http://[::1]:8798\nADB_SERVER_SOCKET=tcp:[::1]:15037\n' | cmp -s - '$CLIENT6_HOME/.config/corral/url'"

# ===== ROW 87: --client --uninstall removes only the device host's own artifacts =================
# The unit is not part of a device host. Check its absence BEFORE and AFTER, so a stray create or an
# over-broad host uninstall cannot pass unnoticed.
check "87 client uninstall: no systemd unit before the uninstall" test ! -e "$CLIENT_HOME/.config/systemd/user/corral.service"
env HOME="$CLIENT_HOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" --home "$CLIENT_HOME" --client --uninstall \
  >"$TMP/client-uninstall.log" 2>&1; rc_client_un=$?
dump_on_fail "$rc_client_un" "$TMP/client-uninstall.log"
check "87 client uninstall: exits 0 and removes the shims, gate files, record file and CLI jar" bash -c \
  "[ '$rc_client_un' -eq 0 ] && [ ! -e '$CLIENT_HOME/bin/adb' ] && [ ! -e '$CLIENT_HOME/bin/corral' ] && [ ! -e '$CLIENT_HOME/.gradle/init.d/corral-gate.gradle.kts' ] && [ ! -e '$CLIENT_HOME/.config/corral/gradle-tasks' ] && [ ! -e '$CLIENT_HOME/.config/corral/url' ] && [ ! -e '$CLIENT_HOME/.corral/corral-daemon-all.jar' ]"
check "87 client uninstall: the CORRAL_URL/ADB_SERVER_SOCKET rc exports are gone (PATH/CORRAL_REAL_ADB stay)" bash -c \
  "[ \"\$(grep -cE '^export (CORRAL_URL|ADB_SERVER_SOCKET)=' '$CLIENT_HOME/.bashrc')\" -eq 0 ] && grep -q '^export PATH=' '$CLIENT_HOME/.bashrc'"
check "87 client uninstall: the SDK adb shim is restored to the real binary" bash -c \
  "grep -q 'client-sdk-adb' '$CLIENT_SDK/adb' && [ ! -e '$CLIENT_SDK/adb.real' ]"
check "87 client uninstall: the rules file is still present and named under Left in place" bash -c \
  "[ -f '$CLIENT_HOME/.config/corral/rules' ] && grep -q '^Left in place' '$TMP/client-uninstall.log' && grep -qF '$CLIENT_HOME/.config/corral/rules' '$TMP/client-uninstall.log'"
check "87 client uninstall: the systemd unit is still absent after the uninstall" test ! -e "$CLIENT_HOME/.config/systemd/user/corral.service"
# No host install means no coexistence: the honest Note must be absent, not merely accurate — a
# client-only machine must not be told a daemon's PATH entry points went.
check "87 client uninstall (no host): the coexistence Note line is absent" bash -c \
  "! grep -q '^Note: this host also runs a daemon' '$TMP/client-uninstall.log'"
env HOME="$CLIENT_HOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" --home "$CLIENT_HOME" --client --uninstall \
  >"$TMP/client-uninstall2.log" 2>&1; rc_client_un2=$?
dump_on_fail "$rc_client_un2" "$TMP/client-uninstall2.log"
check "87 client uninstall: a re-run is a clean no-op (rc 0, 'Removed: nothing')" bash -c \
  "[ '$rc_client_un2' -eq 0 ] && grep -q '^Removed: nothing' '$TMP/client-uninstall2.log'"

# An edited rules file is the operator's, exactly like a hand-written shim: it must survive and the
# summary must say so. A fresh sandbox so the byte-comparison branch is exercised from an install.
CLIENT_RU_HOME="$TMP/home-client-rules"; CLIENT_RU_SDK="$CLIENT_RU_HOME/Android/Sdk/platform-tools"
mkdir -p "$CLIENT_RU_SDK" "$CLIENT_RU_HOME/bin"; : > "$CLIENT_RU_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "client-ru-sdk-adb $@"' > "$CLIENT_RU_SDK/adb"; chmod +x "$CLIENT_RU_SDK/adb"
env HOME="$CLIENT_RU_HOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$CLIENT_RU_SDK/adb" --jar "$JAR" --home "$CLIENT_RU_HOME" \
  --client --url "http://corral-lab:8798" >"$TMP/client-rules-install.log" 2>&1; rc_client_ru=$?
dump_on_fail "$rc_client_ru" "$TMP/client-rules-install.log"
printf '\n# operator edit: devB is the flaky one\n' >> "$CLIENT_RU_HOME/.config/corral/rules"
env HOME="$CLIENT_RU_HOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" --home "$CLIENT_RU_HOME" --client --uninstall \
  >"$TMP/client-rules-uninstall.log" 2>&1; rc_client_ru_un=$?
dump_on_fail "$rc_client_ru_un" "$TMP/client-rules-uninstall.log"
check "87 client uninstall: an edited rules file survives and is named under Left in place" bash -c \
  "[ '$rc_client_ru_un' -eq 0 ] && grep -qF 'devB is the flaky one' '$CLIENT_RU_HOME/.config/corral/rules' && grep -q '^Left in place' '$TMP/client-rules-uninstall.log' && grep -qF '$CLIENT_RU_HOME/.config/corral/rules' '$TMP/client-rules-uninstall.log'"
check "87 client uninstall (edited rules): the other client artifacts are still removed" bash -c \
  "[ ! -e '$CLIENT_RU_HOME/bin/adb' ] && [ ! -e '$CLIENT_RU_HOME/bin/corral' ] && [ ! -e '$CLIENT_RU_HOME/.config/corral/url' ] && [ ! -e '$CLIENT_RU_HOME/.corral/corral-daemon-all.jar' ]"

# ===== ROW 87: a Windows device host installs the .bat twins and no Scheduled Task ===============
# The suite can only SIMULATE Windows through the MINGW `uname` stub. PATH here deliberately carries
# no System32, so `command -v schtasks` is false: this row proves the client install never needs or
# calls schtasks, and that it writes the record file instead of rc lines.
CLIENT_WIN_STUB="$TMP/client-winstub"; mkdir -p "$CLIENT_WIN_STUB"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$CLIENT_WIN_STUB/uname"; chmod +x "$CLIENT_WIN_STUB/uname"
ps_stub "$CLIENT_WIN_STUB"   # F1: every Windows stub dir keeps the suite away from the host's PowerShell
CLIENT_W_HOME="$TMP/home-client-win"; CLIENT_W_SDK="$CLIENT_W_HOME/Android/Sdk/platform-tools"
mkdir -p "$CLIENT_W_SDK" "$CLIENT_W_HOME/bin"; : > "$CLIENT_W_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "client-win-sdk-adb $@"' > "$CLIENT_W_SDK/adb"; chmod +x "$CLIENT_W_SDK/adb"
env HOME="$CLIENT_W_HOME" PATH="$CLIENT_WIN_STUB:$STUB:/usr/bin:/bin" bash "$SRC/install.sh" \
  --java "$FAKE_JAVA" --adb "$CLIENT_W_SDK/adb" --jar "$JAR" --home "$CLIENT_W_HOME" \
  --client --url "http://corral-lab:8798" >"$TMP/client-win.log" 2>&1; rc_client_win=$?
dump_on_fail "$rc_client_win" "$TMP/client-win.log"
check "87 client win: install exits 0 and installs the .bat twins, not the POSIX shims" bash -c \
  "[ '$rc_client_win' -eq 0 ] && [ -f '$CLIENT_W_HOME/bin/corral.bat' ] && [ -f '$CLIENT_W_HOME/bin/adb-wrapper.bat' ] && [ ! -e '$CLIENT_W_HOME/bin/corral' ] && [ ! -e '$CLIENT_W_HOME/bin/adb' ]"
check "87 client win: no Scheduled Task launcher, unit or daemon.env is created" bash -c \
  "[ ! -e '$CLIENT_W_HOME/bin/corral-daemon.bat' ] && [ ! -e '$CLIENT_W_HOME/.config/systemd/user/corral.service' ] && [ ! -e '$CLIENT_W_HOME/.config/corral/daemon.env' ]"
check "87 client win: no rc lines are written; the record file is the mechanism" bash -c \
  "[ ! -s '$CLIENT_W_HOME/.bashrc' ] && printf 'CORRAL_URL=http://corral-lab:8798\nADB_SERVER_SOCKET=tcp:corral-lab:5037\n' | cmp -s - '$CLIENT_W_HOME/.config/corral/url'"
check "87 client win: the gradle gate and rules are installed" bash -c \
  "[ -f '$CLIENT_W_HOME/.gradle/init.d/corral-gate.gradle.kts' ] && [ -f '$CLIENT_W_HOME/.config/corral/rules' ]"

# ===== ROW 87 (battle D1a): replace_file is idempotent — identical bytes are never renamed =====
# A re-install over a running daemon renames the jar onto an inode a JVM holds open; on Windows that
# rename fails "Device or resource busy", which aborted a client install in the battle test. The
# short-circuit means the SAME jar is not renamed at all. Fault-inject the refusal for jar temps only:
# every other mv works, so a completed run proves no jar rename was even attempted.
ID_STUB="$TMP/id-stub"; mkdir -p "$ID_STUB"
REAL_MV_ID=$(command -v mv)
printf '%s\n' '#!/bin/sh' \
  'for a in "$@"; do case "$a" in */corral-daemon-all.jar.new.*) echo "mv: cannot move $a: Device or resource busy" >&2; exit 1;; esac; done' \
  "exec $REAL_MV_ID \"\$@\"" > "$ID_STUB/mv"; chmod +x "$ID_STUB/mv"
ID_HOME="$TMP/home-idempotent"; ID_SDK="$ID_HOME/Android/Sdk/platform-tools"
mkdir -p "$ID_SDK" "$ID_HOME/bin"; : > "$ID_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "id-sdk-adb $@"' > "$ID_SDK/adb"; chmod +x "$ID_SDK/adb"
env HOME="$ID_HOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$ID_SDK/adb" --jar "$JAR" --no-ui --home "$ID_HOME" >"$TMP/id-first.log" 2>&1; rc_id1=$?
id_sha=$(sha256sum "$ID_HOME/.corral/corral-daemon-all.jar" | cut -d' ' -f1)
env HOME="$ID_HOME" PATH="$ID_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$ID_SDK/adb" --jar "$JAR" --no-ui --home "$ID_HOME" >"$TMP/id-second.log" 2>&1; rc_id2=$?
dump_on_fail "$rc_id1" "$TMP/id-first.log"
dump_on_fail "$rc_id2" "$TMP/id-second.log"
check "87 idempotent: a re-install with the identical jar succeeds though every jar rename is refused" \
  test "$rc_id2" -eq 0
check "87 idempotent: it does not report the jar as NOT refreshed" \
  bash -c "! grep -q 'was NOT refreshed' '$TMP/id-second.log'"
check "87 idempotent: the jar is byte-identical and no temp file is left" bash -c \
  "[ \"\$(sha256sum '$ID_HOME/.corral/corral-daemon-all.jar' | cut -d' ' -f1)\" = '$id_sha' ] && ! ls '$ID_HOME/.corral' | grep -q '\.new\.'"
# The short-circuit must not mask a lost exec bit: identical bytes PLUS a cleared +x is NOT
# "installed", so replace_file falls through to the temp-file rename and chmods the result 755. This
# drives the installer's OWN helper with the shim call's `755` mode. The payload has no shebang
# because MSYS derives executability from content (chmod is a no-op there), so a plain file is the
# only way to reach a non-executable destination; the probe below says whether the platform honours
# the mode, and the +x assertion is made only where it can hold.
printf 'x\n' > "$TMP/execprobe"; chmod 755 "$TMP/execprobe"
EXEC_PROBE=0; [ -x "$TMP/execprobe" ] && EXEC_PROBE=1
EB_DIR="$TMP/execbit"; mkdir -p "$EB_DIR"
REPLACE_HELPER=$(sed -n '/^replace_file()/,/^}/p' "$SRC/install.sh")
HELPER_OK=0; [ -n "$REPLACE_HELPER" ] && HELPER_OK=1
printf 'exec-bit payload\n' > "$EB_DIR/src"
cp "$EB_DIR/src" "$EB_DIR/dst"; chmod 644 "$EB_DIR/dst"       # identical bytes, no +x
nonx_inode=$(ls -i "$EB_DIR/dst" | awk '{print $1}')          # $1: tolerant of ls padding/format
( eval "$REPLACE_HELPER"; replace_file "$EB_DIR/src" "$EB_DIR/dst" "the exec-bit payload" 755 )
rc_idx=$?
post_inode=$(ls -i "$EB_DIR/dst" | awk '{print $1}')
if [ "$EXEC_PROBE" = 1 ]; then
  check "87 idempotent: an identical file that lost +x is still replaced and executable again" bash -c \
    "[ '$HELPER_OK' -eq 1 ] && [ '$rc_idx' -eq 0 ] && [ -x '$EB_DIR/dst' ] && cmp -s '$EB_DIR/src' '$EB_DIR/dst' && [ '$nonx_inode' != '$post_inode' ]"
else
  # This branch asserts the FALL-THROUGH, not a chmod: on a host where executability is derived from
  # content (MSYS ignores chmod), a plain payload can never become +x, so the only observable is that
  # the identical non-executable file went through the real replace (a short-circuit keeps the inode).
  check "87 idempotent: an identical non-exec file still goes through the real replace (fall-through, no chmod assertion)" bash -c \
    "[ '$HELPER_OK' -eq 1 ] && [ '$rc_idx' -eq 0 ] && cmp -s '$EB_DIR/src' '$EB_DIR/dst' && [ '$nonx_inode' != '$post_inode' ]"
fi

# ===== ROW 87 (battle D1b): a client install over a BUSY jar still installs everything =====
# Simulate Windows (the tolerance path) and a jar the daemon holds open: only the jar rename is
# refused. The installer must continue — record file, .bat shims, gate — keep the coexistence line,
# print the honest INCOMPLETE sentence and exit 1, never the battle test's clean abort with nothing.
BUSY_STUB="$TMP/busy-stub"; mkdir -p "$BUSY_STUB"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$BUSY_STUB/uname"; chmod +x "$BUSY_STUB/uname"
ps_stub "$BUSY_STUB"
REAL_MV_B=$(command -v mv)
printf '%s\n' '#!/bin/sh' \
  'for a in "$@"; do case "$a" in */corral-daemon-all.jar.new.*) echo "mv: cannot move $a: Device or resource busy" >&2; exit 1;; esac; done' \
  "exec $REAL_MV_B \"\$@\"" > "$BUSY_STUB/mv"; chmod +x "$BUSY_STUB/mv"
BUSY_HOME="$TMP/home-client-busy"; BUSY_SDK="$BUSY_HOME/Android/Sdk/platform-tools"
mkdir -p "$BUSY_SDK" "$BUSY_HOME/bin" "$BUSY_HOME/.corral" "$BUSY_HOME/.config/systemd/user"
: > "$BUSY_HOME/.bashrc"
: > "$BUSY_HOME/.config/systemd/user/corral.service"      # a host install coexists (detection signal)
printf 'OLD-DAEMON-JAR\n' > "$BUSY_HOME/.corral/corral-daemon-all.jar"   # different bytes: no short-circuit
printf '%s\n' '#!/bin/sh' 'echo "busy-sdk-adb $@"' > "$BUSY_SDK/adb"; chmod +x "$BUSY_SDK/adb"
env HOME="$BUSY_HOME" PATH="$BUSY_STUB:$STUB:/usr/bin:/bin" bash "$SRC/install.sh" \
  --java "$FAKE_JAVA" --adb "$BUSY_SDK/adb" --jar "$JAR" --home "$BUSY_HOME" \
  --client --url "http://corral-lab:8798" >"$TMP/client-busy.log" 2>&1; rc_busy=$?
dump_on_fail "$rc_busy" "$TMP/client-busy.log"
check "87 client busy jar: the run exits non-zero like the host path's incomplete case" test "$rc_busy" -eq 1
check "87 client busy jar: says Install INCOMPLETE naming corral-daemon-all.jar" \
  grep -q '==> Install INCOMPLETE — corral-daemon-all.jar was NOT refreshed' "$TMP/client-busy.log"
check "87 client busy jar: the record file, .bat shims, gate and rules are still installed" bash -c \
  "printf 'CORRAL_URL=http://corral-lab:8798\nADB_SERVER_SOCKET=tcp:corral-lab:5037\n' | cmp -s - '$BUSY_HOME/.config/corral/url' && [ -f '$BUSY_HOME/bin/corral.bat' ] && [ -f '$BUSY_HOME/bin/adb-wrapper.bat' ] && [ -f '$BUSY_HOME/.gradle/init.d/corral-gate.gradle.kts' ] && [ -f '$BUSY_HOME/.config/corral/rules' ]"
check "87 client busy jar: it keeps the Host-install-detected coexistence line" \
  grep -q 'Host install detected' "$TMP/client-busy.log"
check "87 client busy jar: the old jar is untouched and the summary marks it NOT refreshed" bash -c \
  "grep -qx 'OLD-DAEMON-JAR' '$BUSY_HOME/.corral/corral-daemon-all.jar' && grep -q 'daemon jar: .*corral-daemon-all.jar (NOT refreshed' '$TMP/client-busy.log'"

# ===== ROW 87 (battle D2): a jar that cannot be removed is not claimed =====
# The battle test printed "Removed: … corral-daemon-all.jar" while rm said "Device or resource busy".
# Fault-inject that failure: the jar must move to Left in place with its reason class, be absent from
# Removed and the coexistence note, while the pieces that really go still do.
RUN_STUB="$TMP/rm-busy-stub"; mkdir -p "$RUN_STUB"
REAL_RM=$(command -v rm)
printf '%s\n' '#!/bin/sh' \
  'for a in "$@"; do case "$a" in */corral-daemon-all.jar) echo "rm: cannot remove $a: Device or resource busy" >&2; exit 1;; esac; done' \
  "exec $REAL_RM \"\$@\"" > "$RUN_STUB/rm"; chmod +x "$RUN_STUB/rm"
RB_HOME="$TMP/home-rm-busy"; RB_SDK="$RB_HOME/Android/Sdk/platform-tools"
mkdir -p "$RB_SDK" "$RB_HOME/bin"; : > "$RB_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "rm-busy-sdk-adb $@"' > "$RB_SDK/adb"; chmod +x "$RB_SDK/adb"
env HOME="$RB_HOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$RB_SDK/adb" --jar "$JAR" --home "$RB_HOME" --client --url "http://corral-lab:8798" \
  >"$TMP/rm-busy-install.log" 2>&1; rc_rbi=$?
# No host install coexists here: the jar removal path is the original one, so the fault-injected
# refusal must still surface as Left in place with its reason class.
env HOME="$RB_HOME" PATH="$RUN_STUB:$STUB:$PATH" bash "$SRC/install.sh" --home "$RB_HOME" --client --uninstall \
  >"$TMP/rm-busy-uninstall.log" 2>&1; rc_rbu=$?
dump_on_fail "$rc_rbi" "$TMP/rm-busy-install.log"
dump_on_fail "$rc_rbu" "$TMP/rm-busy-uninstall.log"
check "87 uninstall busy jar: exits 0 and names it under Left in place with the reason class" bash -c \
  "[ '$rc_rbu' -eq 0 ] && grep -qF 'Left in place (could not remove it — held open by a running process): $RB_HOME/.corral/corral-daemon-all.jar' '$TMP/rm-busy-uninstall.log' && grep -qF 'uninstall INCOMPLETE: the CLI jar could not be removed (see the Left-in-place line above)' '$TMP/rm-busy-uninstall.log'"
check "87 uninstall busy jar: the jar is NOT claimed under Removed" bash -c \
  "! grep '^Removed:' '$TMP/rm-busy-uninstall.log' | grep -q 'corral-daemon-all.jar'"
check "87 uninstall busy jar: no coexistence Note is printed and the jar is not claimed" bash -c \
  "! grep -q '^Note: this host also runs a daemon' '$TMP/rm-busy-uninstall.log' && ! grep '^Removed:' '$TMP/rm-busy-uninstall.log' | grep -q 'corral-daemon-all.jar'"
check "87 uninstall busy jar: the jar is still on disk; what it could remove is gone" bash -c \
  "[ -f '$RB_HOME/.corral/corral-daemon-all.jar' ] && [ ! -e '$RB_HOME/bin/adb' ] && [ ! -e '$RB_HOME/.config/corral/url' ]"

# ===== uninstall provenance (POSIX): only remove shims whose content carries our marker =====
# The row-14 defect class: uninstall must never delete a file Corral did not install. Overwrite our
# own ~/bin/corral with a hand-written one and plant a user's ~/bin/adb; both must survive. UI on, so
# an untouched shim of ours (~/bin/corral-ui) is present to prove the marker path still removes ours.
TMPHOME_UP="$TMP/home-uninstall-posix"; SDK_UP="$TMPHOME_UP/Android/Sdk/platform-tools"
mkdir -p "$SDK_UP" "$TMPHOME_UP/bin"; : > "$TMPHOME_UP/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "up-sdk-adb $@"' > "$SDK_UP/adb"; chmod +x "$SDK_UP/adb"
env HOME="$TMPHOME_UP" PATH="$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$SDK_UP/adb" --jar "$JAR" --home "$TMPHOME_UP" >"$TMP/up-install.log" 2>&1; rci=$?
dump_on_fail "$rci" "$TMP/up-install.log"
printf '%s\n' '#!/bin/sh' 'echo mine' > "$TMPHOME_UP/bin/corral"
printf '%s\n' '#!/bin/sh' 'echo user-adb' > "$TMPHOME_UP/bin/adb"
env HOME="$TMPHOME_UP" PATH="$STUB:$PATH" bash "$SRC/install.sh" --home "$TMPHOME_UP" --uninstall \
  >"$TMP/up-uninstall.log" 2>&1; rcup=$?
dump_on_fail "$rcup" "$TMP/up-uninstall.log"
check "uninstall provenance: hand-written ~/bin/corral survives" bash -c \
  "[ -f '$TMPHOME_UP/bin/corral' ] && grep -q 'echo mine' '$TMPHOME_UP/bin/corral'"
check "uninstall provenance: user-planted ~/bin/adb survives" bash -c \
  "[ -f '$TMPHOME_UP/bin/adb' ] && grep -q 'echo user-adb' '$TMPHOME_UP/bin/adb'"
check "uninstall provenance: output says the unrecognised shims were left alone" bash -c \
  "grep -q 'Left alone' '$TMP/up-uninstall.log' && grep -qF '$TMPHOME_UP/bin/corral' '$TMP/up-uninstall.log' && grep -qF '$TMPHOME_UP/bin/adb' '$TMP/up-uninstall.log'"
check "uninstall provenance: our own files are still removed" bash -c \
  "[ ! -e '$TMPHOME_UP/.config/systemd/user/corral.service' ] && [ ! -e '$TMPHOME_UP/.corral' ]"
# The marker must MATCH our shipped shim, or the guard would silently never remove it.
check "uninstall provenance: an untouched shim of ours (~/bin/corral-ui) is still removed" bash -c \
  "[ ! -e '$TMPHOME_UP/bin/corral-ui' ] && grep -qF '~/bin/corral-ui' '$TMP/up-uninstall.log'"
# The summary must name the kept shims only under 'Left alone', never under 'Removed:'.
check "uninstall provenance: the Removed: line never claims the kept shims were removed" bash -c \
  "! grep '^Removed:' '$TMP/up-uninstall.log' | grep -qE '~/bin/(adb|corral),'"

# ===== 44: uninstall removes the skill ONLY while it is byte-identical to the shipped copy =====
# An agent may edit its skill; that edit belongs to the agent, exactly like a hand-written shim.
TMPHOME_SK="$TMP/home-skill-edit"; SDK_SK="$TMPHOME_SK/Android/Sdk/platform-tools"
mkdir -p "$SDK_SK" "$TMPHOME_SK/bin" "$TMPHOME_SK/.agents/skills"; : > "$TMPHOME_SK/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "sk-sdk-adb $@"' > "$SDK_SK/adb"; chmod +x "$SDK_SK/adb"
env HOME="$TMPHOME_SK" PATH="$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$SDK_SK/adb" --jar "$JAR" --home "$TMPHOME_SK" --no-ui >"$TMP/skill-install.log" 2>&1
dump_on_fail "$?" "$TMP/skill-install.log"
check "44 skill: the edited-skill sandbox got a skill to edit" grep -qF 'Installed the corral agent skill' \
  "$TMP/skill-install.log"
printf '\n# edited by the agent\n' >> "$TMPHOME_SK/.agents/skills/corral/SKILL.md"
env HOME="$TMPHOME_SK" PATH="$STUB:$PATH" bash "$SRC/install.sh" --home "$TMPHOME_SK" --uninstall \
  >"$TMP/skill-uninstall.log" 2>&1; rcsu=$?
dump_on_fail "$rcsu" "$TMP/skill-uninstall.log"
check "44 skill: uninstall keeps a skill the agent edited" grep -q 'edited by the agent' \
  "$TMPHOME_SK/.agents/skills/corral/SKILL.md"
check "44 skill: it says the edited skill was left alone" grep -q 'edited since install' \
  "$TMP/skill-uninstall.log"
check "44 skill: the Removed: line does not claim the edited skill" bash -c \
  "! grep '^Removed:' '$TMP/skill-uninstall.log' | grep -q 'agent skill'"
check "48 skill: a kept skill keeps its recorded hash" test -f "$TMPHOME_SK/.agents/skills/corral/SKILL.md.sha"

# ===== 48: uninstall after an update that changed the skill (the pass-48 defect) =====
# `corral update --apply` installs from the NEW bundle, so uninstall compares against a copy the user
# never had. Uninstall from v1 after v2 was applied must remove the v2 skill it recorded at install.
# Two minimal bundles: every file symlinked from $SRC, the skill their own.
mkskillbundle() { # mkskillbundle <dir> <skill text>
  local dir="$1" text="$2" f
  mkdir -p "$dir/skills/corral"
  for f in "$SRC"/*; do
    [ -d "$f" ] && continue
    ln -s "$f" "$dir/$(basename "$f")"
  done
  printf '%s\n' "$text" > "$dir/skills/corral/SKILL.md"
}
TMPHOME_V="$TMP/home-skill-update"; SDK_V="$TMPHOME_V/Android/Sdk/platform-tools"
mkdir -p "$SDK_V" "$TMPHOME_V/bin" "$TMPHOME_V/.agents/skills"; : > "$TMPHOME_V/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "v-sdk-adb $@"' > "$SDK_V/adb"; chmod +x "$SDK_V/adb"
BUNDLE_V1="$TMP/bundle-v1"; BUNDLE_V2="$TMP/bundle-v2"
mkskillbundle "$BUNDLE_V1" "# corral skill, v1"
mkskillbundle "$BUNDLE_V2" "# corral skill, v2"
env HOME="$TMPHOME_V" PATH="$STUB:$PATH" bash "$BUNDLE_V1/install.sh" --java "$FAKE_JAVA" \
  --adb "$SDK_V/adb" --jar "$JAR" --home "$TMPHOME_V" --no-ui >"$TMP/skill-v1-install.log" 2>&1; rcv1=$?
dump_on_fail "$rcv1" "$TMP/skill-v1-install.log"
check "48 skill: v1 installed its skill" grep -qF 'corral skill, v1' \
  "$TMPHOME_V/.agents/skills/corral/SKILL.md"
env HOME="$TMPHOME_V" PATH="$STUB:$PATH" bash "$BUNDLE_V2/install.sh" --java "$FAKE_JAVA" \
  --adb "$SDK_V/adb" --jar "$JAR" --home "$TMPHOME_V" --no-ui >"$TMP/skill-v2-install.log" 2>&1; rcv2=$?
dump_on_fail "$rcv2" "$TMP/skill-v2-install.log"
check "48 skill: the update's bundle replaced it with v2 and recorded v2's hash" bash -c \
  "grep -qF 'corral skill, v2' '$TMPHOME_V/.agents/skills/corral/SKILL.md' && [ \"\$(sha256sum '$TMPHOME_V/.agents/skills/corral/SKILL.md' | cut -d' ' -f1)\" = \"\$(cat '$TMPHOME_V/.agents/skills/corral/SKILL.md.sha')\" ]"
check "54 skill: an ours-and-unchanged skill is reported as refreshed, not installed" grep -qF \
  'Refreshed the corral agent skill' "$TMP/skill-v2-install.log"
env HOME="$TMPHOME_V" PATH="$STUB:$PATH" bash "$BUNDLE_V1/install.sh" --home "$TMPHOME_V" --uninstall \
  >"$TMP/skill-v1-uninstall.log" 2>&1; rcvu=$?
dump_on_fail "$rcvu" "$TMP/skill-v1-uninstall.log"
check "48 skill: uninstall from v1 removes the v2 skill (nobody edited it)" bash -c \
  "[ ! -e '$TMPHOME_V/.agents/skills/corral/SKILL.md' ] && [ ! -e '$TMPHOME_V/.agents/skills/corral/SKILL.md.sha' ]"
check "48 skill: and its summary names the skill as removed" bash -c \
  "grep '^Removed:' '$TMP/skill-v1-uninstall.log' | grep -q 'agent skill'"

# ===== 54: an update must not overwrite a skill an agent edited =====
# `corral update --apply` installs from a new bundle. Install uses the icon's three branches: ours
# and unchanged is refreshed, an equal copy is adopted by writing the sidecar, and anything else is
# an agent's edit that this installer must not throw away (review 49 §4).
TMPHOME_ED="$TMP/home-skill-edited-update"; SDK_ED="$TMPHOME_ED/Android/Sdk/platform-tools"
mkdir -p "$SDK_ED" "$TMPHOME_ED/bin" "$TMPHOME_ED/.agents/skills"; : > "$TMPHOME_ED/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "ed-sdk-adb $@"' > "$SDK_ED/adb"; chmod +x "$SDK_ED/adb"
BUNDLE_ED1="$TMP/bundle-ed1"; BUNDLE_ED2="$TMP/bundle-ed2"
mkskillbundle "$BUNDLE_ED1" "# corral skill, edited-v1"
mkskillbundle "$BUNDLE_ED2" "# corral skill, edited-v2"
SKILL_ED="$TMPHOME_ED/.agents/skills/corral/SKILL.md"
env HOME="$TMPHOME_ED" PATH="$STUB:$PATH" bash "$BUNDLE_ED1/install.sh" --java "$FAKE_JAVA" \
  --adb "$SDK_ED/adb" --jar "$JAR" --home "$TMPHOME_ED" --no-ui >"$TMP/ed-v1-install.log" 2>&1; rced1=$?
dump_on_fail "$rced1" "$TMP/ed-v1-install.log"
check "54 skill: v1 installed and recorded its hash" bash -c \
  "grep -qF 'Installed the corral agent skill' '$TMP/ed-v1-install.log' && [ -f '$SKILL_ED.sha' ] && [ \"\$(sha256sum '$SKILL_ED' | cut -d' ' -f1)\" = \"\$(cat '$SKILL_ED.sha')\" ]"
# A legacy install (or any install whose sidecar was lost) with the bundle's own bytes is adopted.
rm -f "$SKILL_ED.sha"
env HOME="$TMPHOME_ED" PATH="$STUB:$PATH" bash "$BUNDLE_ED1/install.sh" --java "$FAKE_JAVA" \
  --adb "$SDK_ED/adb" --jar "$JAR" --home "$TMPHOME_ED" --no-ui >"$TMP/ed-adopt.log" 2>&1; rceda=$?
dump_on_fail "$rceda" "$TMP/ed-adopt.log"
check "54 skill: an equal copy with no sidecar is adopted, not reported as installed" bash -c \
  "grep -qF 'Adopted the corral agent skill' '$TMP/ed-adopt.log' && [ -f '$SKILL_ED.sha' ] && [ \"\$(sha256sum '$SKILL_ED' | cut -d' ' -f1)\" = \"\$(cat '$SKILL_ED.sha')\" ]"
printf '\n# local note: devB is the flaky one, prefer devA\n' >> "$SKILL_ED"
# The v2 install is the `update --apply` case: a DIFFERENT bundle over the edited v1 file.
env HOME="$TMPHOME_ED" PATH="$STUB:$PATH" bash "$BUNDLE_ED2/install.sh" --java "$FAKE_JAVA" \
  --adb "$SDK_ED/adb" --jar "$JAR" --home "$TMPHOME_ED" --no-ui >"$TMP/ed-v2-install.log" 2>&1; rced2=$?
dump_on_fail "$rced2" "$TMP/ed-v2-install.log"
check "54 skill: the agent's edit survives a later bundle's install" bash -c \
  "grep -qF 'local note: devB is the flaky one' '$SKILL_ED' && grep -qF 'corral skill, edited-v1' '$SKILL_ED'"
check "54 skill: the later bundle did NOT overwrite the edit with v2" bash -c \
  "! grep -qF 'corral skill, edited-v2' '$SKILL_ED'"
check "54 skill: the summary names the edited skill under Left alone" bash -c \
  "grep -q 'Left alone' '$TMP/ed-v2-install.log' && grep -qF '$SKILL_ED' '$TMP/ed-v2-install.log' && grep -qF 'edited' '$TMP/ed-v2-install.log'"
check "59 skill: the install summary says how an edited copy rejoins updates" grep -qF \
  "Left alone (edited since install; delete it and re-run install.sh or corral update --apply to take updates again): $SKILL_ED" \
  "$TMP/ed-v2-install.log"
check "54 skill: no sidecar is left claiming the edited file is the bundle's copy" test ! -e "$SKILL_ED.sha"
env HOME="$TMPHOME_ED" PATH="$STUB:$PATH" bash "$BUNDLE_ED2/install.sh" --home "$TMPHOME_ED" --uninstall \
  >"$TMP/ed-uninstall.log" 2>&1; rcedu=$?
dump_on_fail "$rcedu" "$TMP/ed-uninstall.log"
check "54 skill: uninstall still keeps the edited skill when its sidecar is gone" bash -c \
  "grep -qF 'local note: devB is the flaky one' '$SKILL_ED' && grep -q 'edited since install' '$TMP/ed-uninstall.log'"

# ===== 58: a skill from a pass-47/48 install (no sidecar) is ours, not an edit =====
# Those releases shipped SKILL.md without `SKILL.md.sha`, so pass 50's third branch treated the file
# as agent-edited and never updated it again. The two fixture files are the exact copies from those
# releases; their bytes are the hashes install.sh ships as the legacy list.
legacy_skill_case() { # legacy_skill_case <label> <fixture>
  local label="$1" fixture="$2" home sdk bundle skill rc
  home="$TMP/home-legacy-$label"; sdk="$home/Android/Sdk/platform-tools"
  mkdir -p "$sdk" "$home/bin" "$home/.agents/skills"; : > "$home/.bashrc"
  printf '%s\n' '#!/bin/sh' 'echo "legacy-sdk-adb $@"' > "$sdk/adb"; chmod +x "$sdk/adb"
  bundle="$TMP/bundle-legacy-$label"; mkskillbundle "$bundle" "# corral skill, pre-sidecar"
  env HOME="$home" PATH="$STUB:$PATH" bash "$bundle/install.sh" --java "$FAKE_JAVA" \
    --adb "$sdk/adb" --jar "$JAR" --home "$home" --no-ui >"$TMP/legacy-$label-v0.log" 2>&1; rc=$?
  dump_on_fail "$rc" "$TMP/legacy-$label-v0.log"
  check "58 skill ($label): the sandbox starts from an installed skill" test "$rc" -eq 0
  skill="$home/.agents/skills/corral/SKILL.md"
  cp "$fixture" "$skill"; rm -f "$skill.sha"
  env HOME="$home" PATH="$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
    --adb "$sdk/adb" --jar "$JAR" --home "$home" --no-ui >"$TMP/legacy-$label-update.log" 2>&1; rc=$?
  dump_on_fail "$rc" "$TMP/legacy-$label-update.log"
  check "58 skill ($label): a sidecar-less legacy skill is refreshed, not left alone" bash -c \
    "grep -qF 'Refreshed the corral agent skill' '$TMP/legacy-$label-update.log' && ! grep -qF 'Left alone (edited since install' '$TMP/legacy-$label-update.log'"
  check "58 skill ($label): the refresh writes the current bundle's copy and sidecar" bash -c \
    "cmp -s '$SKILL_SRC' '$skill' && [ \"\$(sha256sum '$skill' | cut -d' ' -f1)\" = \"\$(cat '$skill.sha')\" ] && [ \"\$(cat '$skill.sha')\" = \"\$(sha256sum '$SKILL_SRC' | cut -d' ' -f1)\" ]"
  cp "$fixture" "$skill"; rm -f "$skill.sha"
  env HOME="$home" PATH="$STUB:$PATH" bash "$SRC/install.sh" --home "$home" --uninstall \
    >"$TMP/legacy-$label-uninstall.log" 2>&1; rc=$?
  dump_on_fail "$rc" "$TMP/legacy-$label-uninstall.log"
  check "58 skill ($label): uninstall removes a sidecar-less legacy skill as ours" \
    test ! -e "$skill"
  check "58 skill ($label): and names it as removed, not left alone" bash -c \
    "grep '^Removed:' '$TMP/legacy-$label-uninstall.log' | grep -q 'agent skill' && ! grep -q 'edited since install' '$TMP/legacy-$label-uninstall.log'"
}
for legacy in pass47 pass48; do
  case "$legacy" in
    pass47) legacy_sha=fcc57a4ee0147ab6ed8ae47fd42abed4185e33c41d16f21ac2bdec22dfbe2afd;;
    pass48) legacy_sha=cd5c665edf9a69537f6517044d2c82718ad834a3102ed1f0a536c2ecc6070914;;
  esac
  legacy_fixture="$SRC/tests/fixtures/legacy-skill-$legacy.md"
  [ -f "$legacy_fixture" ] || legacy_fixture="$ROOT/tests/fixtures/legacy-skill-$legacy.md"
  check "58 skill ($legacy): the fixture is the release's exact SKILL.md" bash -c \
    "[ \"\$(sha256sum '$legacy_fixture' | cut -d' ' -f1)\" = '$legacy_sha' ]"
  legacy_skill_case "$legacy" "$legacy_fixture"
done

# ===== 56: uninstall removes the Claude Code symlink only when it points at our skill =====
# The skill recommends ~/.claude/skills/corral -> ../../.agents/skills/corral (install.sh makes that
# link itself, row 90). If uninstall removes the target and leaves the link, Claude Code is left with
# a dangling skill (review 49 §5b). A real directory or a link into somewhere else is NOT ours: it
# survives and the summary names it. `make_dir_link` lives near the top of this file, so the
# fresh-host row can use it too.
skill_link_home() { # skill_link_home <home>: install with a skill and make ~/.claude/skills
  local home="$1" sdks="$1/Android/Sdk/platform-tools"
  mkdir -p "$sdks" "$1/bin" "$1/.agents/skills" "$1/.claude/skills"; : > "$1/.bashrc"
  printf '%s\n' '#!/bin/sh' "echo \"link-sdk-adb \$@\"" > "$sdks/adb"; chmod +x "$sdks/adb"
  env HOME="$1" PATH="$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
    --adb "$sdks/adb" --jar "$JAR" --home "$1" --no-ui >"$TMP/link-install-$(basename "$1").log" 2>&1
}
TMPHOME_CL="$TMP/home-claude-link"
skill_link_home "$TMPHOME_CL"
CL_LINK="$TMPHOME_CL/.claude/skills/corral"
if make_dir_link "$TMPHOME_CL/.agents/skills/corral" "$CL_LINK"; then
  env HOME="$TMPHOME_CL" PATH="$STUB:$PATH" bash "$SRC/install.sh" --home "$TMPHOME_CL" --uninstall \
    >"$TMP/link-uninstall.log" 2>&1; rccl=$?
  dump_on_fail "$rccl" "$TMP/link-uninstall.log"
  check "56 skill: uninstall removes a ~/.claude/skills/corral link into ~/.agents/skills/corral" bash -c \
    "[ ! -L '$CL_LINK' ] && [ ! -e '$CL_LINK' ]"
  check "56 skill: and its summary names the removed link" grep -qF \
    'the Claude Code skill symlink (~/.claude/skills/corral)' "$TMP/link-uninstall.log"
else
  echo "skip 56 skill: this host cannot create a symlink or junction; the removal branch was not exercised" >&2
  rm -rf "$CL_LINK"
fi
# The row-54 interaction: an edited skill is kept, so the link into it must be kept too (and named).
# Removing it would leave the edit on disk but severed from the only harness that reads
# ~/.claude/skills/corral. This row fails against the pre-fix code, which removed the link regardless.
TMPHOME_CLK="$TMP/home-claude-kept-skill-link"
skill_link_home "$TMPHOME_CLK"
CLK_LINK="$TMPHOME_CLK/.claude/skills/corral"
CLK_SKILL="$TMPHOME_CLK/.agents/skills/corral/SKILL.md"
printf '\n# edited by the agent\n' >> "$CLK_SKILL"
if make_dir_link "$TMPHOME_CLK/.agents/skills/corral" "$CLK_LINK"; then
  env HOME="$TMPHOME_CLK" PATH="$STUB:$PATH" bash "$SRC/install.sh" --home "$TMPHOME_CLK" --uninstall \
    >"$TMP/link-kept-skill-uninstall.log" 2>&1; rcclk=$?
  dump_on_fail "$rcclk" "$TMP/link-kept-skill-uninstall.log"
  check "56 skill: an edited skill keeps both the skill and the ~/.claude/skills/corral link" bash -c \
    "[ -f '$CLK_SKILL' ] && grep -q 'edited by the agent' '$CLK_SKILL' && [ -L '$CLK_LINK' ] && grep -q 'edited by the agent' '$CLK_LINK/SKILL.md'"
  check "56 skill: the summary names both the kept skill and kept link under Left alone, not Removed" bash -c \
    "grep -q 'edited since install' '$TMP/link-kept-skill-uninstall.log' && grep -qF '$CLK_SKILL' '$TMP/link-kept-skill-uninstall.log' && grep -qF '$CLK_LINK' '$TMP/link-kept-skill-uninstall.log' && ! grep '^Removed:' '$TMP/link-kept-skill-uninstall.log' | grep -qE 'agent skill|claude/skills/corral'"
else
  echo "skip 56 skill: this host cannot create a symlink or junction; the kept-skill link branch was not exercised" >&2
fi
# A real directory at that path belongs to the user: never removed, and named. install.sh made a link
# there (row 90), so this row removes it first to plant the case it is about.
TMPHOME_CLD="$TMP/home-claude-real-dir"
skill_link_home "$TMPHOME_CLD"
rm -f "$TMPHOME_CLD/.claude/skills/corral"
mkdir -p "$TMPHOME_CLD/.claude/skills/corral"; printf 'keep\n' > "$TMPHOME_CLD/.claude/skills/corral/README"
env HOME="$TMPHOME_CLD" PATH="$STUB:$PATH" bash "$SRC/install.sh" --home "$TMPHOME_CLD" --uninstall \
  >"$TMP/link-real-uninstall.log" 2>&1; rcclr=$?
dump_on_fail "$rcclr" "$TMP/link-real-uninstall.log"
check "56 skill: a real ~/.claude/skills/corral directory survives and is named under Left alone" bash -c \
  "[ -d '$TMPHOME_CLD/.claude/skills/corral' ] && grep -q keep '$TMPHOME_CLD/.claude/skills/corral/README' && grep -q 'Left alone' '$TMP/link-real-uninstall.log' && grep -qF '$TMPHOME_CLD/.claude/skills/corral' '$TMP/link-real-uninstall.log' && ! grep '^Removed:' '$TMP/link-real-uninstall.log' | grep -q 'claude/skills/corral'"
# A link that points somewhere else is not ours either.
TMPHOME_CLF="$TMP/home-claude-foreign-link"
skill_link_home "$TMPHOME_CLF"
mkdir -p "$TMPHOME_CLF/.claude/not-corral"
if make_dir_link "$TMPHOME_CLF/.claude/not-corral" "$TMPHOME_CLF/.claude/skills/corral"; then
  env HOME="$TMPHOME_CLF" PATH="$STUB:$PATH" bash "$SRC/install.sh" --home "$TMPHOME_CLF" --uninstall \
    >"$TMP/link-foreign-uninstall.log" 2>&1; rcclf=$?
  dump_on_fail "$rcclf" "$TMP/link-foreign-uninstall.log"
  check "56 skill: a foreign link survives and is named under Left alone" bash -c \
    "[ -L '$TMPHOME_CLF/.claude/skills/corral' ] && grep -q 'Left alone' '$TMP/link-foreign-uninstall.log' && grep -qF '$TMPHOME_CLF/.claude/skills/corral' '$TMP/link-foreign-uninstall.log'"
else
  echo "skip 56 skill: this host cannot create a symlink or junction; the foreign-link branch was not exercised" >&2
fi

# ===== Windows uninstall: remove our .bat shims, never the POSIX names, keep a user's files =====
# The exact QA repro: simulated-Windows install -> plant ~/bin/adb and a hand-edited corral.bat ->
# --uninstall -> both survive. Before the fix the POSIX list was rm -f'd unconditionally.
TMPHOME_WU="$TMP/home-win-uninstall"; SDK_WU="$TMPHOME_WU/Android/Sdk/platform-tools"
mkdir -p "$SDK_WU" "$TMPHOME_WU/bin"; : > "$TMPHOME_WU/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "winup-sdk-adb $@"' > "$SDK_WU/adb"; chmod +x "$SDK_WU/adb"
env HOME="$TMPHOME_WU" PATH="$WIN_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$SDK_WU/adb" --jar "$JAR" --no-ui --home "$TMPHOME_WU" >"$TMP/winup-install.log" 2>&1; rciw=$?
dump_on_fail "$rciw" "$TMP/winup-install.log"
printf '%s\n' '#!/bin/sh' 'echo user-win-adb' > "$TMPHOME_WU/bin/adb"
printf '@echo off\r\necho user corral\r\n' > "$TMPHOME_WU/bin/corral.bat"
env HOME="$TMPHOME_WU" PATH="$WIN_STUB:$STUB:$PATH" bash "$SRC/install.sh" --home "$TMPHOME_WU" --uninstall \
  >"$TMP/winup-uninstall.log" 2>&1; rcwu=$?
dump_on_fail "$rcwu" "$TMP/winup-uninstall.log"
check "win uninstall: exits 0" test "$rcwu" -eq 0
check "win uninstall: the user's ~/bin/adb (POSIX name) survives" bash -c \
  "[ -f '$TMPHOME_WU/bin/adb' ] && grep -q 'user-win-adb' '$TMPHOME_WU/bin/adb'"
check "win uninstall: the hand-edited corral.bat survives" bash -c \
  "[ -f '$TMPHOME_WU/bin/corral.bat' ] && grep -q 'user corral' '$TMPHOME_WU/bin/corral.bat'"
check "win uninstall: our adb-wrapper.bat is removed" test ! -e "$TMPHOME_WU/bin/adb-wrapper.bat"
# The operator's own ~/bin/adb is unrecognised, so the generic both-platform summary names it under
# "Left alone"; there is no longer a Windows-specific line claiming the POSIX names are never
# installed here (they are ours on an upgraded box, and uninstall now removes those — see below).
check "win uninstall: summary names the removed .bat shim and the kept foreign ~/bin/adb" bash -c \
  "grep -qF '~/bin/adb-wrapper.bat' '$TMP/winup-uninstall.log' && grep -q 'Left alone' '$TMP/winup-uninstall.log' && grep -qF '$TMPHOME_WU/bin/adb' '$TMP/winup-uninstall.log' && ! grep -q 'never installs here' '$TMP/winup-uninstall.log'"
# The Windows summary must name what it removed and never list the POSIX shims as removed.
check "win uninstall: the Removed: line names only the removed .bat shim" bash -c \
  "line=\$(grep '^Removed:' '$TMP/winup-uninstall.log'); printf '%s' \"\$line\" | grep -qF '~/bin/adb-wrapper.bat' && ! printf '%s' \"\$line\" | grep -qE '~/bin/(adb|corral),'"

# Windows normal uninstall: our own .bat shims go and the summary names them
env HOME="$TMPHOME_W" PATH="$WIN_STUB:$STUB:$PATH" bash "$SRC/install.sh" --home "$TMPHOME_W" --uninstall \
  >"$TMP/win-uninstall.log" 2>&1; rcuw=$?
dump_on_fail "$rcuw" "$TMP/win-uninstall.log"
check "win uninstall: our corral.bat + adb-wrapper.bat are removed" bash -c \
  "[ ! -e '$TMPHOME_W/bin/corral.bat' ] && [ ! -e '$TMPHOME_W/bin/adb-wrapper.bat' ]"
check "win uninstall: summary names both .bat shims" bash -c \
  "grep -qF '~/bin/corral.bat' '$TMP/win-uninstall.log' && grep -qF '~/bin/adb-wrapper.bat' '$TMP/win-uninstall.log'"

# ===== Windows: adb under the standard %LOCALAPPDATA%\Android\Sdk location (F-NEW-2) =====
# Helpers: the installer prints one daemon start line per shell, so read the CORRAL_ADB out of the
# printed line itself (same_file compares the value with the adb the installer resolved — it works
# whichever way the path is spelled, POSIX or Windows). Parsing is done with shell builtins on
# purpose: a regex argument containing a `"` is mangled by the MSYS runtime when it reaches git
# bash's native grep/sed, so a quoted-string pattern silently never matches on a real Windows host.
win_cmd_adb() { # win_cmd_adb <log>
  local line v
  while IFS= read -r line; do
    case "$line" in
      '  cmd.exe     set "CORRAL_ADB='*)
        v=${line#*CORRAL_ADB=}; printf '%s\n' "${v%%\"*}"; return 0;;
    esac
  done < "$1"
}
win_ps_adb() { # win_ps_adb <log>
  local line v
  while IFS= read -r line; do
    case "$line" in
      '  PowerShell  '*"CORRAL_ADB='"*)
        v=${line#*CORRAL_ADB=\'}; printf '%s\n' "${v%%\'*}"; return 0;;
    esac
  done < "$1"
}
has_both_shell_lines() { # has_both_shell_lines <log>
  local line cmd=0 ps=0
  while IFS= read -r line; do
    case "$line" in '  cmd.exe     set "CORRAL_ADB='*) cmd=1;; esac
    case "$line" in '  PowerShell  '*"CORRAL_ADB='"*) ps=1;; esac
  done < "$1"
  [ "$cmd" = 1 ] && [ "$ps" = 1 ]
}
same_file() { [ -n "$1" ] && [ -x "$1" ] && cmp -s "$1" "$2"; }
same_value() { [ -n "$1" ] && [ "$1" = "$2" ]; }

# A default Windows box keeps the SDK ONLY there, with ANDROID_HOME/ANDROID_SDK_ROOT unset and no
# adb on PATH: before this change the installer warned "no real adb found" and left CORRAL_ADB unset,
# so the daemon it told the operator to start could never see a device. No --adb and no --home here —
# this is the detection path a real operator hits.
WIN_APP_HOME="$TMP/home-win-appdata"; WIN_APP_SDK="$WIN_APP_HOME/AppData/Local/Android/Sdk"
WIN_APP_ADB="$WIN_APP_SDK/platform-tools/adb.exe"
mkdir -p "$WIN_APP_SDK/platform-tools" "$WIN_APP_HOME/bin"; : > "$WIN_APP_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "win-appdata-adb $@"' > "$WIN_APP_ADB"
chmod +x "$WIN_APP_ADB"

env HOME="$WIN_APP_HOME" PATH="$WIN_STUB:$STUB:$PATH" bash "$SRC/install.sh" \
  --java "$FAKE_JAVA" --jar "$JAR" --no-ui >"$TMP/win-appdata.log" 2>&1; rcapp=$?
dump_on_fail "$rcapp" "$TMP/win-appdata.log"
check "win appdata: install exits 0" test "$rcapp" -eq 0
check "win appdata: adb IS found at \$HOME/AppData/Local/Android/Sdk/platform-tools/adb.exe" \
  grep -qF "Using adb: $WIN_APP_ADB" "$TMP/win-appdata.log"
check "win appdata: the 'no real adb found' warning is ABSENT" \
  bash -c "! grep -q 'no real adb found' '$TMP/win-appdata.log'"
# the adb is threaded into the closing message the operator actually starts the daemon from
check "win appdata: the daemon start instruction carries CORRAL_ADB" \
  bash -c "grep -q 'CORRAL_ADB=' '$TMP/win-appdata.log'"
check "win appdata: CORRAL_ADB names the adb the installer resolved (same file, executable)" \
  same_file "$(win_cmd_adb "$TMP/win-appdata.log")" "$WIN_APP_ADB"
check "win appdata: the daemon instruction is printed for cmd.exe and PowerShell" \
  has_both_shell_lines "$TMP/win-appdata.log"
check "win appdata: both printed forms carry the SAME CORRAL_ADB value" \
  same_value "$(win_cmd_adb "$TMP/win-appdata.log")" "$(win_ps_adb "$TMP/win-appdata.log")"

# ===== Windows: --home stays confined away from the operator's AppData SDK (F-NEW-2) =====
# OP_SDK stands in for the operator's REAL %LOCALAPPDATA%\Android\Sdk. LOCALAPPDATA is pointed at it
# and it is handed to both installs; the sandbox has none, so a --home install must refuse rather
# than resolve (and, on POSIX, overwrite) an adb from outside the root.
OP_SDK="$TMP/operator-appdata"
mkdir -p "$OP_SDK/Android/Sdk/platform-tools"
printf '%s\n' '#!/bin/sh' 'echo "operator-adb $@"' > "$OP_SDK/Android/Sdk/platform-tools/adb.exe"
chmod +x "$OP_SDK/Android/Sdk/platform-tools/adb.exe"
OP_SDK_SHA=$(sha256sum "$OP_SDK/Android/Sdk/platform-tools/adb.exe" | cut -d' ' -f1)
OP_LOCALAPPDATA=$(cygpath -w "$OP_SDK" 2>/dev/null || printf '%s' "$OP_SDK")
REALISH_HOME="$TMP/operator-home"; mkdir -p "$REALISH_HOME"; : > "$REALISH_HOME/.bashrc"

WIN_CONF_HOME="$TMP/home-win-confined"; WIN_CONF_SDK="$WIN_CONF_HOME/AppData/Local/Android/Sdk"
mkdir -p "$WIN_CONF_SDK/platform-tools" "$WIN_CONF_HOME/bin"; : > "$WIN_CONF_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "win-confined-adb $@"' > "$WIN_CONF_SDK/platform-tools/adb.exe"
chmod +x "$WIN_CONF_SDK/platform-tools/adb.exe"
env HOME="$REALISH_HOME" PATH="$WIN_STUB:$STUB:$PATH" LOCALAPPDATA="$OP_LOCALAPPDATA" \
  bash "$SRC/install.sh" --java "$FAKE_JAVA" --jar "$JAR" --no-ui --home "$WIN_CONF_HOME" \
  >"$TMP/win-confined.log" 2>&1; rccf=$?
dump_on_fail "$rccf" "$TMP/win-confined.log"
check "win --home: an in-root AppData SDK is used, not the operator's" \
  grep -qF "Using adb: $WIN_CONF_SDK/platform-tools/adb.exe" "$TMP/win-confined.log"
check "win --home: the daemon line's CORRAL_ADB is that in-root adb.exe" \
  same_file "$(win_cmd_adb "$TMP/win-confined.log")" "$WIN_CONF_SDK/platform-tools/adb.exe"

WIN_EMPTY_HOME="$TMP/home-win-empty"; mkdir -p "$WIN_EMPTY_HOME/bin"; : > "$WIN_EMPTY_HOME/.bashrc"
env HOME="$REALISH_HOME" PATH="$WIN_STUB:$STUB:$PATH" LOCALAPPDATA="$OP_LOCALAPPDATA" \
  bash "$SRC/install.sh" --java "$FAKE_JAVA" --jar "$JAR" --no-ui --home "$WIN_EMPTY_HOME" \
  >"$TMP/win-confine-refuse.log" 2>&1; rcrf=$?
check "win --home: refuses to reach the operator's AppData SDK (exit non-zero)" test "$rcrf" -ne 0
# The POSIX analogue (:334-335) greps the refusal REASON. Assert it here too: without it any
# unrelated early failure (a missing jar, a bad --java) would pass all three rows below.
check "win --home: the refusal is the adb one and it offers --adb" bash -c \
  "[ '$rcrf' -ne 0 ] && grep -q -- '--adb' '$TMP/win-confine-refuse.log' && grep -q 'refusing to shim one from outside' '$TMP/win-confine-refuse.log' && grep -q 'looked in' '$TMP/win-confine-refuse.log'"
check "win --home: the outside SDK adb.exe is byte-for-byte untouched" \
  test "$OP_SDK_SHA" = "$(sha256sum "$OP_SDK/Android/Sdk/platform-tools/adb.exe" | cut -d' ' -f1)"
check "win --home: nothing at all was written into the empty sandbox" bash -c \
  "[ ! -e '$WIN_EMPTY_HOME/.corral' ] && [ ! -e '$WIN_EMPTY_HOME/bin/adb' ] && [ ! -e '$WIN_EMPTY_HOME/bin/corral.bat' ] && [ ! -e '$WIN_EMPTY_HOME/AppData' ]"

# ===== Windows uninstall of the legacy pre-.bat POSIX shims (F-NEW-1) =====
# A box installed BEFORE the .bat path still carries the bash `corral`/`adb`/`corral-ui` the old
# installer put on its PATH — the stray bash `adb` finding F2 was about. Uninstall used to gate those
# three names on IS_WINDOWS, so it never looked at them and left them forever. The sandbox really is
# an upgraded box: the POSIX installer writes the shims, then the uninstall runs as Windows.
legacy_posix_install() { # legacy_posix_install <home> <sdk-adb>
  env HOME="$1" PATH="$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" --adb "$2" \
    --jar "$JAR" --home "$1" --ui
}
legacy_win_uninstall() { # legacy_win_uninstall <home>
  env HOME="$1" PATH="$WIN_STUB:$STUB:$PATH" bash "$SRC/install.sh" --home "$1" --uninstall
}

WIN_LEG_HOME="$TMP/home-win-legacy"; WIN_LEG_SDK="$WIN_LEG_HOME/Android/Sdk/platform-tools"
mkdir -p "$WIN_LEG_SDK" "$WIN_LEG_HOME/bin"; : > "$WIN_LEG_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "legacy-sdk-adb $@"' > "$WIN_LEG_SDK/adb"; chmod +x "$WIN_LEG_SDK/adb"
legacy_posix_install "$WIN_LEG_HOME" "$WIN_LEG_SDK/adb" >"$TMP/win-legacy-posix.log" 2>&1; rclp=$?
dump_on_fail "$rclp" "$TMP/win-legacy-posix.log"
check "win legacy: the pre-change install really left bash adb/corral/corral-ui behind (markers)" bash -c \
  "[ -x '$WIN_LEG_HOME/bin/adb' ] && [ -x '$WIN_LEG_HOME/bin/corral' ] && [ -x '$WIN_LEG_HOME/bin/corral-ui' ] && grep -q 'corral adb wrapper' '$WIN_LEG_HOME/bin/adb' && grep -q 'dev.corral.CorralCli' '$WIN_LEG_HOME/bin/corral'"
legacy_win_uninstall "$WIN_LEG_HOME" >"$TMP/win-legacy-uninstall.log" 2>&1; rclu=$?
dump_on_fail "$rclu" "$TMP/win-legacy-uninstall.log"
check "win legacy: uninstall exits 0" test "$rclu" -eq 0
check "win legacy: the legacy bash ~/bin/adb carrying our marker IS removed" test ! -e "$WIN_LEG_HOME/bin/adb"
check "win legacy: the legacy bash ~/bin/corral carrying our marker IS removed" test ! -e "$WIN_LEG_HOME/bin/corral"
check "win legacy: the legacy bash ~/bin/corral-ui carrying our marker IS removed" test ! -e "$WIN_LEG_HOME/bin/corral-ui"
check "win legacy: the summary names the legacy shims under Removed:" bash -c \
  "line=\$(grep '^Removed:' '$TMP/win-legacy-uninstall.log'); printf '%s' \"\$line\" | grep -qF '~/bin/adb,' && printf '%s' \"\$line\" | grep -qF '~/bin/corral,' && printf '%s' \"\$line\" | grep -qF '~/bin/corral-ui,'"
check "win legacy: nothing is claimed to be 'never installs here' any more" \
  bash -c "! grep -q 'never installs here' '$TMP/win-legacy-uninstall.log'"

# The other half, and the P1 data-loss guard: an operator's OWN ~/bin/adb has no marker and must
# survive a Windows uninstall byte-for-byte while our legacy ~/bin/corral next to it does not.
WIN_FOR_HOME="$TMP/home-win-foreign"; WIN_FOR_SDK="$WIN_FOR_HOME/Android/Sdk/platform-tools"
mkdir -p "$WIN_FOR_SDK" "$WIN_FOR_HOME/bin"; : > "$WIN_FOR_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "foreign-sdk-adb $@"' > "$WIN_FOR_SDK/adb"; chmod +x "$WIN_FOR_SDK/adb"
legacy_posix_install "$WIN_FOR_HOME" "$WIN_FOR_SDK/adb" >"$TMP/win-foreign-posix.log" 2>&1; rcfp=$?
dump_on_fail "$rcfp" "$TMP/win-foreign-posix.log"
printf '%s\n' '#!/bin/sh' 'echo my-own-adb' > "$WIN_FOR_HOME/bin/adb"
chmod +x "$WIN_FOR_HOME/bin/adb"
FOREIGN_SHA=$(sha256sum "$WIN_FOR_HOME/bin/adb" | cut -d' ' -f1)
legacy_win_uninstall "$WIN_FOR_HOME" >"$TMP/win-foreign-uninstall.log" 2>&1; rcfu=$?
dump_on_fail "$rcfu" "$TMP/win-foreign-uninstall.log"
check "win foreign: uninstall exits 0" test "$rcfu" -eq 0
check "win foreign: the operator's own ~/bin/adb SURVIVES byte-for-byte" bash -c \
  "[ -f '$WIN_FOR_HOME/bin/adb' ] && [ \"\$(sha256sum '$WIN_FOR_HOME/bin/adb' | cut -d' ' -f1)\" = '$FOREIGN_SHA' ] && grep -q 'my-own-adb' '$WIN_FOR_HOME/bin/adb'"
check "win foreign: our legacy ~/bin/corral next to it is still removed" \
  test ! -e "$WIN_FOR_HOME/bin/corral"
check "win foreign: the kept file is named under 'Left alone', never under 'Removed:'" bash -c \
  "grep -q 'Left alone' '$TMP/win-foreign-uninstall.log' && grep -qF '$WIN_FOR_HOME/bin/adb' '$TMP/win-foreign-uninstall.log' && ! grep '^Removed:' '$TMP/win-foreign-uninstall.log' | grep -qF '~/bin/adb,'"

# ===== the shim markers really match the shipped shims (a guard that can fail) =====
# remove_shim deletes a file ONLY when its content carries its marker. If an edit to a shipped shim
# changes that string the marker stops matching in silence, and every legacy shim survives on both
# --uninstall and the Windows install — the "F2 never fixed" failure mode. Pin every marker to the
# file it is meant to recognise, so a shim edit has to update the marker on purpose.
check "markers: ~/bin/adb marker is in scripts/adb-wrapper" \
  grep -qF 'corral adb wrapper' "$SRC/adb-wrapper"
check "markers: ~/bin/corral marker is in scripts/corral" \
  grep -qF 'CORRAL_JAR:-$HOME/.corral/corral-daemon-all.jar' "$SRC/corral"
check "markers: ~/bin/corral-ui marker is in scripts/corral-ui" \
  grep -qF 'CORRAL_UI_JAR:-$HOME/.corral/corral-ui-all.jar' "$SRC/corral-ui"
check "markers: ~/bin/corral.bat marker is in scripts/corral.bat" \
  grep -qF 'dev.corral.CorralCli' "$SRC/corral.bat"
# Row 114: ~/bin/corral-ui.bat is generated per host, not a shipped file, so its marker is pinned
# to the constant install.sh writes into the generated launcher (the behavioural marker row is in
# the row-114 section below).
check "markers: MARKER_UI_BAT is defined for the generated Windows corral-ui.bat launcher" \
  grep -qF "MARKER_UI_BAT='rem corral ui launcher'" "$SRC/install.sh"

# ===== Windows INSTALL on an upgraded box: our legacy POSIX shims go, a foreign file stays (SF2) ==
# A box installed before the .bat path carries the bash adb/corral/corral-ui on its PATH. --uninstall
# dealt with them; a plain upgrade did not, so the stray bash `adb` finding F2 was about stayed in
# front of the real adb.exe for the life of the box. These sandboxes ARE such upgrades: the POSIX
# installer writes the shims, then the Windows installer runs over them.
WIN_UPG_HOME="$TMP/home-win-upgrade"; WIN_UPG_SDK="$WIN_UPG_HOME/Android/Sdk/platform-tools"
mkdir -p "$WIN_UPG_SDK" "$WIN_UPG_HOME/bin"; : > "$WIN_UPG_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "upg-sdk-adb $@"' > "$WIN_UPG_SDK/adb"; chmod +x "$WIN_UPG_SDK/adb"
legacy_posix_install "$WIN_UPG_HOME" "$WIN_UPG_SDK/adb" >"$TMP/win-upgrade-posix.log" 2>&1; rcup=$?
dump_on_fail "$rcup" "$TMP/win-upgrade-posix.log"
check "upgrade: the pre-change POSIX install left bash adb/corral/corral-ui behind (the hazard)" bash -c \
  "[ -x '$WIN_UPG_HOME/bin/adb' ] && [ -x '$WIN_UPG_HOME/bin/corral' ] && [ -x '$WIN_UPG_HOME/bin/corral-ui' ]"
env HOME="$WIN_UPG_HOME" PATH="$WIN_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$WIN_UPG_SDK/adb" --jar "$JAR" --no-ui --home "$WIN_UPG_HOME" >"$TMP/win-upgrade-install.log" 2>&1; rcwi=$?
dump_on_fail "$rcwi" "$TMP/win-upgrade-install.log"
check "upgrade: the Windows install exits 0" test "$rcwi" -eq 0
check "upgrade: the stale bash ~/bin/adb is GONE after the install (the F2 hazard)" \
  test ! -e "$WIN_UPG_HOME/bin/adb"
check "upgrade: the stale bash ~/bin/corral and ~/bin/corral-ui are gone too" bash -c \
  "[ ! -e '$WIN_UPG_HOME/bin/corral' ] && [ ! -e '$WIN_UPG_HOME/bin/corral-ui' ]"
check "upgrade: the install SAYS which legacy shims it removed" bash -c \
  "grep -q 'Removed legacy POSIX shims from an earlier corral install' '$TMP/win-upgrade-install.log' && grep -qF '~/bin/adb,' '$TMP/win-upgrade-install.log' && grep -qF '~/bin/corral-ui' '$TMP/win-upgrade-install.log'"
check "upgrade: the .bat shims are installed alongside" bash -c \
  "[ -f '$WIN_UPG_HOME/bin/corral.bat' ] && [ -f '$WIN_UPG_HOME/bin/adb-wrapper.bat' ]"

# The P1 data-loss half: an operator's OWN ~/bin/adb has no marker. It must survive the install
# byte-for-byte while our legacy ~/bin/corral next to it is removed, and the output must say so.
WIN_FORUP_HOME="$TMP/home-win-upgrade-foreign"; WIN_FORUP_SDK="$WIN_FORUP_HOME/Android/Sdk/platform-tools"
mkdir -p "$WIN_FORUP_SDK" "$WIN_FORUP_HOME/bin"; : > "$WIN_FORUP_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "forup-sdk-adb $@"' > "$WIN_FORUP_SDK/adb"; chmod +x "$WIN_FORUP_SDK/adb"
legacy_posix_install "$WIN_FORUP_HOME" "$WIN_FORUP_SDK/adb" >"$TMP/win-upgfor-posix.log" 2>&1; rcfp2=$?
dump_on_fail "$rcfp2" "$TMP/win-upgfor-posix.log"
printf '%s\n' '#!/bin/sh' 'echo my-own-adb' > "$WIN_FORUP_HOME/bin/adb"
chmod +x "$WIN_FORUP_HOME/bin/adb"
FORUP_SHA=$(sha256sum "$WIN_FORUP_HOME/bin/adb" | cut -d' ' -f1)
env HOME="$WIN_FORUP_HOME" PATH="$WIN_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$WIN_FORUP_SDK/adb" --jar "$JAR" --no-ui --home "$WIN_FORUP_HOME" >"$TMP/win-upgfor-install.log" 2>&1; rcwf=$?
dump_on_fail "$rcwf" "$TMP/win-upgfor-install.log"
check "upgrade+foreign: the Windows install exits 0" test "$rcwf" -eq 0
check "upgrade+foreign: the operator's own ~/bin/adb SURVIVES the install byte-for-byte" bash -c \
  "[ -f '$WIN_FORUP_HOME/bin/adb' ] && [ \"\$(sha256sum '$WIN_FORUP_HOME/bin/adb' | cut -d' ' -f1)\" = '$FORUP_SHA' ] && grep -q 'my-own-adb' '$WIN_FORUP_HOME/bin/adb'"
check "upgrade+foreign: our legacy ~/bin/corral next to it is still removed" \
  test ! -e "$WIN_FORUP_HOME/bin/corral"
check "upgrade+foreign: the install names the kept file AND warns it is still on the PATH" bash -c \
  "grep -q 'Left alone' '$TMP/win-upgfor-install.log' && grep -qF '$WIN_FORUP_HOME/bin/adb' '$TMP/win-upgfor-install.log' && grep -q 'WARNING' '$TMP/win-upgfor-install.log' && grep -q 'shadows/confuses the real adb.exe' '$TMP/win-upgfor-install.log'"
check "upgrade+foreign: the removed list names our corral shims, never the foreign ~/bin/adb" bash -c \
  "line=\$(grep 'Removed legacy POSIX shims' '$TMP/win-upgfor-install.log'); printf '%s' \"\$line\" | grep -qF '~/bin/corral,' && ! printf '%s' \"\$line\" | grep -qF '~/bin/adb,'"

# The strengthened ~/bin/corral marker must still spare an operator's own launcher: this one runs
# the very main class the old marker keyed on (the false positive the marker change exists to
# avoid), so this row FAILS against the FQN-only marker.
WIN_MARK_HOME="$TMP/home-win-marker"; WIN_MARK_SDK="$WIN_MARK_HOME/Android/Sdk/platform-tools"
mkdir -p "$WIN_MARK_SDK" "$WIN_MARK_HOME/bin"; : > "$WIN_MARK_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "mark-sdk-adb $@"' > "$WIN_MARK_SDK/adb"; chmod +x "$WIN_MARK_SDK/adb"
legacy_posix_install "$WIN_MARK_HOME" "$WIN_MARK_SDK/adb" >"$TMP/win-marker-posix.log" 2>&1; rcml=$?
dump_on_fail "$rcml" "$TMP/win-marker-posix.log"
printf '%s\n' '#!/bin/sh' 'exec java -cp "$HOME/.corral/corral-daemon-all.jar" dev.corral.CorralCli "$@"' \
  > "$WIN_MARK_HOME/bin/corral"
MARK_SHA=$(sha256sum "$WIN_MARK_HOME/bin/corral" | cut -d' ' -f1)
env HOME="$WIN_MARK_HOME" PATH="$WIN_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$WIN_MARK_SDK/adb" --jar "$JAR" --no-ui --home "$WIN_MARK_HOME" >"$TMP/win-marker-install.log" 2>&1
check "marker: a hand-written ~/bin/corral naming dev.corral.CorralCli SURVIVES (the FQN-only marker deleted it)" bash -c \
  "[ -f '$WIN_MARK_HOME/bin/corral' ] && [ \"\$(sha256sum '$WIN_MARK_HOME/bin/corral' | cut -d' ' -f1)\" = '$MARK_SHA' ]"
check "marker: the install reports it under 'Left alone'" bash -c \
  "grep -q 'Left alone' '$TMP/win-marker-install.log' && grep -qF '$WIN_MARK_HOME/bin/corral' '$TMP/win-marker-install.log'"

# ===== the printed start commands survive a real path (spaces + `&` + `'`); NIT 7 =====
# These two lines are the operator's only way to start the daemon with CORRAL_ADB on Windows, so
# their quoting has to hold for a real SDK path. The sandbox below puts the SDK under a directory
# whose name has a space, an `&` AND a `'`; the test then feeds the assignment from each printed
# line to the REAL shells on this host (cmd.exe through its command-line parser, PowerShell through
# -Command -) and requires the value that lands in the environment to be byte-exact. The SDK sits
# at the CLASSIC path on purpose: the row then isolates the quoting from adb detection, so it probes
# exactly the fix and not the Windows-location lookup the rows above already cover.
WIN_ESC_HOME="$TMP/home win's&esc"; WIN_ESC_ADB="$WIN_ESC_HOME/Android/Sdk/platform-tools/adb.exe"
mkdir -p "$WIN_ESC_HOME/Android/Sdk/platform-tools" "$WIN_ESC_HOME/bin"; : > "$WIN_ESC_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "esc-adb $@"' > "$WIN_ESC_ADB"; chmod +x "$WIN_ESC_ADB"
env HOME="$TMPHOME" PATH="$WIN_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --jar "$JAR" --no-ui --home "$WIN_ESC_HOME" >"$TMP/win-escape.log" 2>&1; rce=$?
dump_on_fail "$rce" "$TMP/win-escape.log"
check "escape: install with a space, an & and a ' in the SDK path exits 0" test "$rce" -eq 0
check "escape: adb is resolved from that path" grep -qF "Using adb: $WIN_ESC_ADB" "$TMP/win-escape.log"

# Read the assignment out of each printed line with shell builtins: a regex containing a `"` is
# mangled on the way to grep on a real Windows host (see the note on win_cmd_adb above).
win_cmd_assign() { # win_cmd_assign <log> -> the whole `set "CORRAL_ADB=..."` statement from the cmd.exe line
  local line v
  while IFS= read -r line; do
    case "$line" in
      '  cmd.exe     set "CORRAL_ADB='*)
        v=${line#"  cmd.exe     "}      # strip the printed prompt label, keep the statement
        printf '%s\n' "${v%% && *}"     # drop the ` && "java" ...` tail
        return 0;;
    esac
  done < "$1"
}
win_ps_assign() { # win_ps_assign <log> -> the `$env:CORRAL_ADB=...` assignment the PowerShell line uses
  local line v
  while IFS= read -r line; do
    case "$line" in
      '  PowerShell  '*"CORRAL_ADB="*'; & '*)
        v=${line#*CORRAL_ADB=}
        printf '%s\n' "\$env:CORRAL_ADB=${v%%; & *}"
        return 0;;
    esac
  done < "$1"
}
CMD_ASSIGN=$(win_cmd_assign "$TMP/win-escape.log")
PS_ASSIGN=$(win_ps_assign "$TMP/win-escape.log")
check "escape: a cmd.exe line is printed for that path" test -n "$CMD_ASSIGN"
check "escape: a PowerShell line is printed for that path" test -n "$PS_ASSIGN"
check "escape: the PowerShell paths are single-quoted, so a \$ in a path cannot expand" bash -c \
  "grep -qF \"; & '\" '$TMP/win-escape.log' && grep -q \"\\-jar '\" '$TMP/win-escape.log'"

# WIN_ESC_EXP is the same spelling the installer printed (win_path == cygpath -w here); on a host
# without cygpath both sides stay POSIX.
WIN_ESC_EXP=$(cygpath -w "$WIN_ESC_ADB" 2>/dev/null || printf '%s' "$WIN_ESC_ADB")
# These two rows feed the printed assignment to the HOST's cmd.exe/PowerShell and read the value
# back: the only proof the quoting survives a real parser. They are OPT-IN (HOST_SHELL_TESTS=1) and
# use the absolute paths captured before $STUB shadowed them, because the suite must never create a
# real powershell.exe on its own (F1: every un-stubbed powershell.exe was an uninstall that could
# kill the operator's daemon). The opt-in is LOUD, and the quoting itself is asserted above either
# way (a cmd.exe line is printed; the PowerShell paths are single-quoted).
# Row 113 nit: the audited skip lines for F3 and F4b above and the two host-shell round-trips below
# each label their row and classification. F3/F4b are host-conditioned (no POSIX symlink to
# re-point; chmod cannot deny write). A host-shell line prints host-conditioned when that shell is
# absent from the host, and opt-in when the shell is present but HOST_SHELL_TESTS is unset. F5 is
# source-tree-only and its skip lines stay unclassified; none of these lines weakens a check.
if [ -z "$REAL_CMD" ]; then
  echo "skip host-shell cmd.exe (host-conditioned): no real cmd.exe on PATH here; the cmd.exe round-trip has no case on this host" >&2
elif [ "${HOST_SHELL_TESTS:-0}" != 1 ]; then
  echo "skip host-shell cmd.exe (opt-in): the real cmd.exe round-trip needs HOST_SHELL_TESTS=1; the suite must never reach the host's shells (F1)" >&2
else
  cmd_env_value() { # cmd_env_value <set-statement> -> what a real cmd.exe stores, read back
    printf '%s\r\nset CORRAL_ADB\r\n' "$1" | "$REAL_CMD" 2>/dev/null | tr -d '\r' | while IFS= read -r l; do
      case "$l" in CORRAL_ADB=*) printf '%s\n' "${l#CORRAL_ADB=}";; esac
    done
  }
  check "escape: a REAL cmd.exe stores the exact path (spaces, & and ' intact)" \
    same_value "$(cmd_env_value "$CMD_ASSIGN")" "$WIN_ESC_EXP"
fi
if [ -z "$REAL_POWERSHELL" ]; then
  echo "skip host-shell powershell (host-conditioned): no real powershell.exe on PATH here; the PowerShell round-trip has no case on this host" >&2
elif [ "${HOST_SHELL_TESTS:-0}" != 1 ]; then
  echo "skip host-shell powershell (opt-in): the real PowerShell round-trip needs HOST_SHELL_TESTS=1; the suite must never create a real powershell.exe (F1)" >&2
else
  ps_env_value() { # ps_env_value <assignment> -> what a real PowerShell stores, read back
    printf '%s\n%s\n' "$1" '$env:CORRAL_ADB' | "$REAL_POWERSHELL" -NoProfile -Command - 2>/dev/null | tr -d '\r'
  }
  check "escape: a REAL PowerShell stores the exact path ('' round-trips, & and spaces intact)" \
    same_value "$(ps_env_value "$PS_ASSIGN")" "$WIN_ESC_EXP"
fi

# A path cmd.exe genuinely cannot spell (`%NAME%` is expanded before it looks at the quotes; there
# is no escape) must be SAID, not printed as a command that silently sets a different value.
WIN_UNS_HOME="$TMP/home win%TEMP%x"; WIN_UNS_ADB="$WIN_UNS_HOME/Android/Sdk/platform-tools/adb.exe"
mkdir -p "$WIN_UNS_HOME/Android/Sdk/platform-tools" "$WIN_UNS_HOME/bin"; : > "$WIN_UNS_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "uns-adb $@"' > "$WIN_UNS_ADB"; chmod +x "$WIN_UNS_ADB"
env HOME="$TMPHOME" PATH="$WIN_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --jar "$JAR" --no-ui --home "$WIN_UNS_HOME" >"$TMP/win-unspellable.log" 2>&1; rcu2=$?
dump_on_fail "$rcu2" "$TMP/win-unspellable.log"
check "escape: a %NAME% path prints WHY there is no cmd.exe line instead of a broken one" bash -c \
  "[ '$rcu2' -eq 0 ] && ! grep -q '^  cmd.exe     set' '$TMP/win-unspellable.log' && grep -q 'no line above' '$TMP/win-unspellable.log'"
check "escape: the PowerShell line is still printed for that path" \
  bash -c "grep -q '^  PowerShell  \$env:CORRAL_ADB=' '$TMP/win-unspellable.log'"

# ===== usage() documents where adb is looked for (NIT 6) =====
check "usage documents the Windows SDK location for --adb" bash -c \
  "bash '$SRC/install.sh' --help | grep -q 'AppData/Local/Android/Sdk'"
check "usage documents the --profile console alias for monitor" bash -c \
  "bash '$SRC/install.sh' --help | grep -q 'alias: --profile console'"

# ===== Windows: durable daemon via a per-user Scheduled Task =====
# Windows has no systemd. install.sh writes ~/bin/corral-daemon.bat (carrying CORRAL_ADB) and
# registers CorralDaemon, trying /sc onlogon and falling back to /sc once + /run when the token is
# UAC-filtered. schtasks is stubbed here: only a real Windows box can prove the task really
# survives a logout, so these rows pin the install's commands, claims and fallback, not the OS.

# Write a realistic `schtasks /query /tn CorralDaemon /fo LIST /v` dump (CRLF, space-padded
# values) for a schtasks stub to cat. Values captured from a medium-integrity token on the box.
win_query_dump() { # <file> <status> <last-run-time> <task-to-run> <schedule-type>
  {
    printf 'Folder: \\\n'
    printf 'HostName:                             WIN-G86E4BG8RLB\n'
    printf 'TaskName:                             \\CorralDaemon\n'
    printf 'Status:                               %s\n' "$2"
    printf 'Last Run Time:                        %s\n' "$3"
    printf 'Task To Run:                          %s\n' "$4"
    printf 'Schedule Type:                        %s\n' "$5"
  } | sed 's/$/\r/' > "$1"
}

# The same task in German: labels and status are translated, the task name is not. Used by the
# row-64 rows to prove a localized LIST dump cannot decide anything.
win_query_dump_de() { # <file> <status> <last-run-time> <task-to-run> <schedule-type>
  {
    printf 'Ordner: \\\n'
    printf 'Hostname:                             WIN-G86E4BG8RLB\n'
    printf 'Aufgabenname:                         \\CorralDaemon\n'
    printf 'Status:                               %s\n' "$2"
    printf 'Zuletzt ausgeführt:                   %s\n' "$3"
    printf 'Auszuführende Aufgabe:                %s\n' "$4"
    printf 'Zeitplan:                             %s\n' "$5"
  } | sed 's/$/\r/' > "$1"
}

# A realistic task XML: the element names are the same in every display language. Only the task's
# own data (the Command path) is localized by the operator.
win_task_xml() { # <file> <command>
  {
    printf '<?xml version="1.0" encoding="UTF-16"?>\r\n'
    printf '<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">\r\n'
    printf '  <RegistrationInfo>\r\n    <Author>WIN-G86E4BG8RLB\\ciszk</Author>\r\n  </RegistrationInfo>\r\n'
    printf '  <Actions Context="Author">\r\n    <Exec>\r\n      <Command>%s</Command>\r\n    </Exec>\r\n  </Actions>\r\n' "$2"
    printf '</Task>\r\n'
  } > "$1"
}
# The encoder real schtasks uses on this host: UTF-16 with a BOM. Falls back to UTF-8 + a BOM where
# iconv is absent, so the row still exercises the BOM strip.
win_task_xml_utf16() { # <file> <command>
  local tmp="$1.utf8"
  win_task_xml "$tmp" "$2"
  if command -v iconv >/dev/null 2>&1; then
    iconv -f UTF-8 -t UTF-16 < "$tmp" > "$1"
  else
    { printf '\357\273\277'; cat "$tmp"; } > "$1"
  fi
  rm -f "$tmp"
}
# The other encoding a Windows host can emit: UTF-8 with a leading BOM, as plain bytes.
win_task_xml_utf8bom() { # <file> <command>
  local tmp="$1.utf8"
  win_task_xml "$tmp" "$2"
  { printf '\357\273\277'; cat "$tmp"; } > "$1"
  rm -f "$tmp"
}
win_csv_row() { # <file> <task-name> <status>
  printf '"%s","N/A","%s"\r\n' "$2" "$3" > "$1"
}

# (a) happy path: onlogon works, task created, launcher carries CORRAL_ADB.
TASK_A_HOME="$TMP/home-task-a"; TASK_A_SDK="$TASK_A_HOME/Android/Sdk/platform-tools"
TASK_A_STUB="$TMP/taskstub-a"; TASK_A_LOG="$TMP/taskstub-a.log"
mkdir -p "$TASK_A_SDK" "$TASK_A_HOME/bin" "$TASK_A_STUB"; : > "$TASK_A_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "task-a-adb $@"' > "$TASK_A_SDK/adb"; chmod +x "$TASK_A_SDK/adb"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$TASK_A_STUB/uname"
cat > "$TASK_A_STUB/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$TASK_A_LOG"
echo 'SUCCESS: The scheduled task "CorralDaemon" has successfully been created.'
exit 0
EOF
chmod +x "$TASK_A_STUB/uname" "$TASK_A_STUB/schtasks"
ps_stub "$TASK_A_STUB"
: > "$TMP/powershell.log"
env HOME="$TASK_A_HOME" PATH="$TASK_A_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$TASK_A_SDK/adb" --jar "$JAR" --no-ui --home "$TASK_A_HOME" >"$TMP/task-a.log" 2>&1; rcta=$?
dump_on_fail "$rcta" "$TMP/task-a.log"
TASK_A_BAT="$TASK_A_HOME/bin/corral-daemon.bat"
TASK_A_DAEMON_LINE="\"%JAVAW%\" -Xms24m -Xmx64m -XX:+UseSerialGC -XX:MaxMetaspaceSize=64m -XX:ReservedCodeCacheSize=64m -XX:TieredStopAtLevel=1 --enable-native-access=ALL-UNNAMED -jar \"$(winp "$TASK_A_HOME/.corral/corral-daemon-all.jar")\" >> \"$(winp "$TASK_A_HOME/.corral/daemon.log")\" 2>&1"
check "task: Windows install exits 0" test "$rcta" -eq 0
check "task: ~/bin/corral-daemon.bat carries CORRAL_ADB (the adb the installer resolved)" \
  grep -qF "set \"CORRAL_ADB=$(winp "$TASK_A_SDK/adb")\"" "$TASK_A_BAT"
check "task: the launcher runs the daemon jar with the tuned JVM flags" bash -c \
  "grep -qF -- '-Xmx64m' '$TASK_A_BAT' && grep -qF -- 'corral-daemon-all.jar' '$TASK_A_BAT'"
check "task: launcher adds --enable-native-access=ALL-UNNAMED to the daemon flags" \
  grep -qF -- '--enable-native-access=ALL-UNNAMED' "$TASK_A_BAT"
check "task: launcher picks javaw.exe beside java.exe and falls back to java.exe when javaw is absent" bash -c \
  "grep -qF 'set \"JAVAW=%JAVA:java.exe=javaw.exe%\"' '$TASK_A_BAT' && grep -qF 'if not exist \"%JAVAW%\" set \"JAVAW=%JAVA%\"' '$TASK_A_BAT'"
check "task: launcher comment says RDP disconnect, not RDP logoff" bash -c \
  "grep -qF 'RDP disconnect does not kill the daemon' '$TASK_A_BAT' && ! grep -qF 'RDP logoff' '$TASK_A_BAT'"
check "task: launcher invokes %JAVAW% and appends stdout+stderr to the install home's .corral/daemon.log" bash -c \
  "grep -qF -- '$TASK_A_DAEMON_LINE' '$TASK_A_BAT' && ! grep -qF '\"%JAVA%\"' '$TASK_A_BAT' && ! grep -qF 'USERPROFILE%' '$TASK_A_BAT'"
check "task: generated launcher text is ASCII-only" bash -c \
  "[ -z \"\$(LC_ALL=C tr -d '\\000-\\177' < '$TASK_A_BAT')\" ]"
check "task: /create registers CorralDaemon for onlogon with the .bat as /tr" \
  grep -qF -- "/create /tn CorralDaemon /tr $(winp "$TASK_A_BAT") /sc onlogon /rl LIMITED /f" "$TASK_A_LOG"
check "task: successful /create sets Scheduled Task ExecutionTimeLimit to PT0S (no 72-hour timeout)" bash -c \
  "grep -qF \"Get-ScheduledTask -TaskName 'CorralDaemon'\" '$TMP/powershell.log' && grep -qF \"ExecutionTimeLimit = 'PT0S'\" '$TMP/powershell.log' && grep -qF \"Set-ScheduledTask -TaskName 'CorralDaemon'\" '$TMP/powershell.log'"
check "task: summary reports the task created and auto-starting" \
  grep -q 'Scheduled Task CorralDaemon created; auto-starts at logon' "$TMP/task-a.log"

# (b) the onlogon create is refused (UAC-filtered token): /sc once + /run must run instead,
#     and the operator must be given the exact elevated command for real auto-start.
TASK_B_HOME="$TMP/home-task-b"; TASK_B_SDK="$TASK_B_HOME/Android/Sdk/platform-tools"
TASK_B_STUB="$TMP/taskstub-b"; TASK_B_LOG="$TMP/taskstub-b.log"
mkdir -p "$TASK_B_SDK" "$TASK_B_HOME/bin" "$TASK_B_STUB"; : > "$TASK_B_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "task-b-adb $@"' > "$TASK_B_SDK/adb"; chmod +x "$TASK_B_SDK/adb"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$TASK_B_STUB/uname"
cat > "$TASK_B_STUB/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$TASK_B_LOG"
case " \$* " in
  *" /sc onlogon "*) echo "ERROR: Access is denied." >&2; exit 5;;
  *) echo 'SUCCESS: The scheduled task "CorralDaemon" has successfully been created.'; exit 0;;
esac
EOF
chmod +x "$TASK_B_STUB/uname" "$TASK_B_STUB/schtasks"
ps_stub "$TASK_B_STUB"
: > "$TMP/powershell.log"
env HOME="$TASK_B_HOME" PATH="$TASK_B_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$TASK_B_SDK/adb" --jar "$JAR" --no-ui --home "$TASK_B_HOME" >"$TMP/task-b.log" 2>&1; rctb=$?
dump_on_fail "$rctb" "$TMP/task-b.log"
TASK_B_BAT="$TASK_B_HOME/bin/corral-daemon.bat"
TASK_B_ELEV="schtasks /create /tn CorralDaemon /tr \"$(winp "$TASK_B_BAT")\" /sc onlogon /rl LIMITED /f"
check "task fallback: install exits 0" test "$rctb" -eq 0
check "task fallback: a /sc once create runs when onlogon is access-denied" \
  grep -qF -- "/create /tn CorralDaemon /tr $(winp "$TASK_B_BAT") /sc once /st 00:00 /rl LIMITED /f" "$TASK_B_LOG"
check "task fallback: schtasks /run starts the once task now" \
  grep -qF -- "/run /tn CorralDaemon" "$TASK_B_LOG"
check "task fallback: the once create also sets ExecutionTimeLimit PT0S" bash -c \
  "grep -qF \"ExecutionTimeLimit = 'PT0S'\" '$TMP/powershell.log' && grep -qF \"Set-ScheduledTask -TaskName 'CorralDaemon'\" '$TMP/powershell.log'"
check "task fallback: the exact elevated command for auto-start is PRINTED" \
  grep -qF -- "$TASK_B_ELEV" "$TMP/task-b.log"
check "task fallback: summary says NOT auto-starting" \
  grep -q 'NOT auto-starting' "$TMP/task-b.log"

# (b2) the task already exists and was created by an elevated token, so BOTH creates are refused
#      with "Access is denied.". The refusal proves only that this session cannot write: the task
#      must be READ BACK before the summary claims it exists, and its Status decides whether a
#      daemon may already be running. The stub answers /query in the real /fo LIST /v shape
#      (captured from a medium-integrity token on the Windows box; CRLF, padded values).
TASK_I_HOME="$TMP/home-task-i"; TASK_I_SDK="$TASK_I_HOME/Android/Sdk/platform-tools"
TASK_I_STUB="$TMP/taskstub-i"; TASK_I_LOG="$TMP/taskstub-i.log"; TASK_I_Q="$TMP/task-i-query.out"
mkdir -p "$TASK_I_SDK" "$TASK_I_HOME/bin" "$TASK_I_STUB"; : > "$TASK_I_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "task-i-adb $@"' > "$TASK_I_SDK/adb"; chmod +x "$TASK_I_SDK/adb"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$TASK_I_STUB/uname"
win_query_dump "$TASK_I_Q" Running '10/19/2026 7:00:03 PM' "$(winp "$TASK_I_HOME/bin/corral-daemon.bat")" 'One Time Only'
cat > "$TASK_I_STUB/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$TASK_I_LOG"
case " \$* " in
  *" /create "*) echo "ERROR: Access is denied." >&2; exit 5;;
  *" /query "*) cat "$TASK_I_Q"; exit 0;;
  *) exit 0;;
esac
EOF
chmod +x "$TASK_I_STUB/uname" "$TASK_I_STUB/schtasks"
ps_stub "$TASK_I_STUB"
: > "$TMP/powershell.log"
env HOME="$TASK_I_HOME" PATH="$TASK_I_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$TASK_I_SDK/adb" --jar "$JAR" --no-ui --home "$TASK_I_HOME" >"$TMP/task-i.log" 2>&1; rcti=$?
dump_on_fail "$rcti" "$TMP/task-i.log"
TASK_I_BAT="$TASK_I_HOME/bin/corral-daemon.bat"
check "task access-denied: install exits 0 with both creates attempted" bash -c \
  "[ '$rcti' -eq 0 ] && grep -qF -- '/sc onlogon' '$TASK_I_LOG' && grep -qF -- '/sc once' '$TASK_I_LOG'"
check "task access-denied: refused creates do not attempt to change the task's ExecutionTimeLimit" bash -c \
  "! grep -q 'Get-ScheduledTask' '$TMP/powershell.log'"
check "task access-denied: the task is READ BACK after both refusals (before and after)" bash -c \
  "[ \"\$(grep -cF -- '/query /tn CorralDaemon /fo LIST /v' '$TASK_I_LOG')\" -ge 2 ]"
check "task access-denied: the summary claims existence only from the read, with the real Status" bash -c \
  "grep -q 'A Scheduled Task CorralDaemon EXISTS (confirmed by schtasks /query; Status: Running)' '$TMP/task-i.log'"
check "task access-denied: the old unverified 'ALREADY EXISTS' / 'daemon was NOT started' wording is gone" bash -c \
  "! grep -q 'ALREADY EXISTS' '$TMP/task-i.log' && ! grep -q 'The daemon was NOT started' '$TMP/task-i.log' && ! grep -q 'was NOT created (schtasks failed)' '$TMP/task-i.log'"
check "task access-denied: it says what it did not do, and that a daemon may already be running" bash -c \
  "grep -q 'both /create attempts were refused (schtasks: Access is denied)' '$TMP/task-i.log' && grep -q 'Status Running means a daemon may already be serving from it; this run did not start it' '$TMP/task-i.log'"
check "task access-denied: 'left untouched' is a compared before/after claim" \
  grep -q 'The task was left untouched: Task To Run, Schedule Type, Status and Last Run Time are the same before and after' "$TMP/task-i.log"
check "task access-denied: the elevated remove and create commands are PRINTED" bash -c \
  "grep -qF 'schtasks /delete /tn CorralDaemon /f' '$TMP/task-i.log' && grep -qF 'schtasks /create /tn CorralDaemon /tr \"$(winp "$TASK_I_BAT")\" /sc onlogon /rl LIMITED /f' '$TMP/task-i.log'"

# (b2b) both creates refused AND the task cannot be read back: the summary must not invent an
#       existing task. It names the refusal and the failed read, and asks the operator to look.
TASK_L_HOME="$TMP/home-task-l"; TASK_L_SDK="$TASK_L_HOME/Android/Sdk/platform-tools"
TASK_L_STUB="$TMP/taskstub-l"; TASK_L_LOG="$TMP/taskstub-l.log"
mkdir -p "$TASK_L_SDK" "$TASK_L_HOME/bin" "$TASK_L_STUB"; : > "$TASK_L_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "task-l-adb $@"' > "$TASK_L_SDK/adb"; chmod +x "$TASK_L_SDK/adb"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$TASK_L_STUB/uname"
cat > "$TASK_L_STUB/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$TASK_L_LOG"
case " \$* " in
  *" /create "*) echo "ERROR: Access is denied." >&2; exit 5;;
  *" /query "*) echo "ERROR: The system cannot find the file specified." >&2; exit 1;;
  *) exit 0;;
esac
EOF
chmod +x "$TASK_L_STUB/uname" "$TASK_L_STUB/schtasks"
ps_stub "$TASK_L_STUB"
env HOME="$TASK_L_HOME" PATH="$TASK_L_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$TASK_L_SDK/adb" --jar "$JAR" --no-ui --home "$TASK_L_HOME" >"$TMP/task-l.log" 2>&1; rctl=$?
dump_on_fail "$rctl" "$TMP/task-l.log"
check "task access-denied+unreadable: /query is attempted and the install still exits 0" bash -c \
  "[ '$rctl' -eq 0 ] && grep -qF -- '/query /tn CorralDaemon /fo LIST /v' '$TASK_L_LOG'"
check "task access-denied+unreadable: no task IS claimed, and the failed read is named" bash -c \
  "grep -q 'could not be read back' '$TMP/task-l.log' && grep -q 'cannot say whether CorralDaemon exists' '$TMP/task-l.log' && ! grep -q 'EXISTS' '$TMP/task-l.log'"
check "task access-denied+unreadable: the delete command (which needs a known task) is NOT printed" bash -c \
  "! grep -qF 'schtasks /delete /tn CorralDaemon /f' '$TMP/task-l.log'"

# (b2c) the task's fields CHANGE between the two reads (its owner re-registered it mid-run): the
#       summary must say it cannot claim the task was untouched, and must not print the untouched
#       sentence. The second read is Ready rather than Running — the "not Running" sentence.
TASK_M_HOME="$TMP/home-task-m"; TASK_M_SDK="$TASK_M_HOME/Android/Sdk/platform-tools"
TASK_M_STUB="$TMP/taskstub-m"; TASK_M_LOG="$TMP/taskstub-m.log"
TASK_M_Q1="$TMP/task-m-query-1.out"; TASK_M_Q2="$TMP/task-m-query-2.out"; TASK_M_N="$TMP/task-m-query-count"
TASK_M_XML="$TMP/task-m-task.xml"; TASK_M_CSV="$TMP/task-m-tasks.csv"
mkdir -p "$TASK_M_SDK" "$TASK_M_HOME/bin" "$TASK_M_STUB"; : > "$TASK_M_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "task-m-adb $@"' > "$TASK_M_SDK/adb"; chmod +x "$TASK_M_SDK/adb"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$TASK_M_STUB/uname"
win_query_dump "$TASK_M_Q1" Running '10/19/2026 7:00:03 PM' "$(winp "$TASK_M_HOME/bin/corral-daemon.bat")" 'One Time Only'
win_query_dump "$TASK_M_Q2" Ready   '10/20/2026 1:05:11 PM' 'cmd /c exit 0' 'At logon time'
win_task_xml_utf16 "$TASK_M_XML" "$(winp "$TASK_M_HOME/bin/corral-daemon.bat")"
win_csv_row "$TASK_M_CSV" '\CorralDaemon' 'Wird ausgeführt'
cat > "$TASK_M_STUB/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$TASK_M_LOG"
case " \$* " in
  *" /create "*) echo "ERROR: Access is denied." >&2; exit 5;;
  *" /query /tn CorralDaemon /xml "*) cat "$TASK_M_XML"; exit 0;;
  *" /query /fo CSV /nh "*) cat "$TASK_M_CSV"; exit 0;;
  *" /query "*)
    n=\$(cat "$TASK_M_N" 2>/dev/null || echo 0); n=\$((n+1)); printf '%s\n' "\$n" > "$TASK_M_N"
    if [ "\$n" -eq 1 ]; then cat "$TASK_M_Q1"; else cat "$TASK_M_Q2"; fi; exit 0;;
  *) exit 0;;
esac
EOF
chmod +x "$TASK_M_STUB/uname" "$TASK_M_STUB/schtasks"
ps_stub "$TASK_M_STUB"
env HOME="$TASK_M_HOME" PATH="$TASK_M_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$TASK_M_SDK/adb" --jar "$JAR" --no-ui --home "$TASK_M_HOME" >"$TMP/task-m.log" 2>&1; rctm=$?
dump_on_fail "$rctm" "$TMP/task-m.log"
check "task changed: the summary WARNS, and never claims the task was left untouched" bash -c \
  "[ '$rctm' -eq 0 ] && grep -q 'WARNING: its Task To Run / Schedule Type / Status / Last Run Time changed between the two reads' '$TMP/task-m.log' && ! grep -q 'The task was left untouched' '$TMP/task-m.log'"
check "task changed: the AFTER read's non-Running Status gets the 'not Running' sentence" bash -c \
  "grep -q 'EXISTS (confirmed by schtasks /query; Status: Ready)' '$TMP/task-m.log' && grep -q 'The task is not Running now, and this run did not start it' '$TMP/task-m.log' && ! grep -q 'Status Running means' '$TMP/task-m.log'"

# (b2d) the BEFORE read fails but the AFTER read succeeds: existence is claimable, "left untouched"
#       is not. The two claims come from different reads and must not be conflated.
TASK_N_HOME="$TMP/home-task-n"; TASK_N_SDK="$TASK_N_HOME/Android/Sdk/platform-tools"
TASK_N_STUB="$TMP/taskstub-n"; TASK_N_LOG="$TMP/taskstub-n.log"
TASK_N_Q="$TMP/task-n-query.out"; TASK_N_N="$TMP/task-n-query-count"
TASK_N_XML="$TMP/task-n-task.xml"; TASK_N_CSV="$TMP/task-n-tasks.csv"
mkdir -p "$TASK_N_SDK" "$TASK_N_HOME/bin" "$TASK_N_STUB"; : > "$TASK_N_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "task-n-adb $@"' > "$TASK_N_SDK/adb"; chmod +x "$TASK_N_SDK/adb"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$TASK_N_STUB/uname"
win_query_dump "$TASK_N_Q" Ready '10/19/2026 7:00:03 PM' 'C:\Users\ciszk\bin\corral-daemon.bat' 'One Time Only'
printf '%s\n' 'FEHLER: Das System kann die angegebene Datei nicht finden.' > "$TASK_N_XML"
win_csv_row "$TASK_N_CSV" '\Microsoft\Windows\Defrag\ScheduledDefrag' 'Bereit'
cat > "$TASK_N_STUB/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$TASK_N_LOG"
case " \$* " in
  *" /create "*) echo "ERROR: Access is denied." >&2; exit 5;;
  *" /query /tn CorralDaemon /xml "*) cat "$TASK_N_XML"; exit 1;;
  *" /query /fo CSV /nh "*) cat "$TASK_N_CSV"; exit 0;;
  *" /query "*)
    n=\$(cat "$TASK_N_N" 2>/dev/null || echo 0); n=\$((n+1)); printf '%s\n' "\$n" > "$TASK_N_N"
    if [ "\$n" -eq 1 ]; then echo "ERROR: The system cannot find the file specified." >&2; exit 1; fi
    cat "$TASK_N_Q"; exit 0;;
  *) exit 0;;
esac
EOF
chmod +x "$TASK_N_STUB/uname" "$TASK_N_STUB/schtasks"
ps_stub "$TASK_N_STUB"
env HOME="$TASK_N_HOME" PATH="$TASK_N_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$TASK_N_SDK/adb" --jar "$JAR" --no-ui --home "$TASK_N_HOME" >"$TMP/task-n.log" 2>&1; rctn=$?
dump_on_fail "$rctn" "$TMP/task-n.log"
check "task unreadable-before: existence is still claimed from the successful AFTER read" bash -c \
  "[ '$rctn' -eq 0 ] && grep -q 'EXISTS (confirmed by schtasks /query; Status: Ready)' '$TMP/task-n.log'"
check "task unreadable-before: without a before read it does NOT claim the task was left untouched" bash -c \
  "grep -q 'The task could not be read before the attempt, so this run does not claim it was left untouched' '$TMP/task-n.log' && ! grep -q 'The task was left untouched' '$TMP/task-n.log'"

# (b2e) the onlogon create is refused but the /sc once fallback fails for a DIFFERENT reason: "both
#       attempts were refused with Access is denied" would be a claim about output nobody looked
#       at. The wording must say which refusal was seen and that the fallback failed otherwise.
TASK_O_HOME="$TMP/home-task-o"; TASK_O_SDK="$TASK_O_HOME/Android/Sdk/platform-tools"
TASK_O_STUB="$TMP/taskstub-o"; TASK_O_LOG="$TMP/taskstub-o.log"; TASK_O_Q="$TMP/task-o-query.out"
mkdir -p "$TASK_O_SDK" "$TASK_O_HOME/bin" "$TASK_O_STUB"; : > "$TASK_O_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "task-o-adb $@"' > "$TASK_O_SDK/adb"; chmod +x "$TASK_O_SDK/adb"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$TASK_O_STUB/uname"
win_query_dump "$TASK_O_Q" Ready '10/19/2026 7:00:03 PM' "$(winp "$TASK_O_HOME/bin/corral-daemon.bat")" 'One Time Only'
cat > "$TASK_O_STUB/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$TASK_O_LOG"
case " \$* " in
  *" /create "*)
    case " \$* " in
      *" /sc onlogon "*) echo "ERROR: Access is denied." >&2; exit 5;;
      *) echo "ERROR: The parameter is incorrect." >&2; exit 1;;
    esac;;
  *" /query "*) cat "$TASK_O_Q"; exit 0;;
  *) exit 0;;
esac
EOF
chmod +x "$TASK_O_STUB/uname" "$TASK_O_STUB/schtasks"
ps_stub "$TASK_O_STUB"
env HOME="$TASK_O_HOME" PATH="$TASK_O_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$TASK_O_SDK/adb" --jar "$JAR" --no-ui --home "$TASK_O_HOME" >"$TMP/task-o.log" 2>&1; rcto=$?
dump_on_fail "$rcto" "$TMP/task-o.log"
check "task one refusal: a fallback failure that is NOT a denial is not reported as one" bash -c \
  "[ '$rcto' -eq 0 ] && grep -q 'the /sc once fallback failed too, without an access-denied refusal' '$TMP/task-o.log' && ! grep -q 'both /create attempts were refused' '$TMP/task-o.log'"
check "task one refusal: the refusal that WAS observed is still named" bash -c \
  "grep -q 'the /sc onlogon create was refused (schtasks: Access is denied)' '$TMP/task-o.log' && grep -q 'The task was left untouched' '$TMP/task-o.log'"

# (b3) a create failure that is NOT access-denied: the specific "task exists" advice must not appear;
#      the generic wording stays, because nothing says an existing task could not be modified.
TASK_J_HOME="$TMP/home-task-j"; TASK_J_SDK="$TASK_J_HOME/Android/Sdk/platform-tools"
TASK_J_STUB="$TMP/taskstub-j"; TASK_J_LOG="$TMP/taskstub-j.log"
mkdir -p "$TASK_J_SDK" "$TASK_J_HOME/bin" "$TASK_J_STUB"; : > "$TASK_J_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "task-j-adb $@"' > "$TASK_J_SDK/adb"; chmod +x "$TASK_J_SDK/adb"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$TASK_J_STUB/uname"
cat > "$TASK_J_STUB/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$TASK_J_LOG"
case " \$* " in
  *" /create "*) echo "ERROR: something else" >&2; exit 1;;
  *) exit 0;;
esac
EOF
chmod +x "$TASK_J_STUB/uname" "$TASK_J_STUB/schtasks"
ps_stub "$TASK_J_STUB"
env HOME="$TASK_J_HOME" PATH="$TASK_J_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$TASK_J_SDK/adb" --jar "$JAR" --no-ui --home "$TASK_J_HOME" >"$TMP/task-j.log" 2>&1; rctj=$?
dump_on_fail "$rctj" "$TMP/task-j.log"
check "task non-access failure: install exits 0 with the generic wording" bash -c \
  "[ '$rctj' -eq 0 ] && grep -q 'Scheduled Task CorralDaemon was NOT created (schtasks failed)' '$TMP/task-j.log'"
check "task non-access failure: the access-denied advice (existing task, delete) is NOT printed" bash -c \
  "! grep -q 'ALREADY EXISTS' '$TMP/task-j.log' && ! grep -qF 'schtasks /delete /tn CorralDaemon /f' '$TMP/task-j.log'"

# (c) schtasks exits 0 but prints an error: that is FAILURE (exit code AND output), and the
#     summary must not claim a durable daemon.
TASK_C_HOME="$TMP/home-task-c"; TASK_C_SDK="$TASK_C_HOME/Android/Sdk/platform-tools"
TASK_C_STUB="$TMP/taskstub-c"; TASK_C_LOG="$TMP/taskstub-c.log"
mkdir -p "$TASK_C_SDK" "$TASK_C_HOME/bin" "$TASK_C_STUB"; : > "$TASK_C_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "task-c-adb $@"' > "$TASK_C_SDK/adb"; chmod +x "$TASK_C_SDK/adb"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$TASK_C_STUB/uname"
cat > "$TASK_C_STUB/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$TASK_C_LOG"
case " \$* " in
  *" /create "*) echo "ERROR: The parameter is incorrect." >&2; exit 0;;
  *) exit 0;;
esac
EOF
chmod +x "$TASK_C_STUB/uname" "$TASK_C_STUB/schtasks"
ps_stub "$TASK_C_STUB"
env HOME="$TASK_C_HOME" PATH="$TASK_C_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$TASK_C_SDK/adb" --jar "$JAR" --no-ui --home "$TASK_C_HOME" >"$TMP/task-c.log" 2>&1; rctc=$?
dump_on_fail "$rctc" "$TMP/task-c.log"
check "task error-line: install exits 0" test "$rctc" -eq 0
check "task error-line: exit 0 + an error line is treated as task creation FAILURE" \
  grep -q 'Scheduled Task CorralDaemon was NOT created' "$TMP/task-c.log"
check "task error-line: the summary does NOT claim a durable daemon" bash -c \
  "grep -q 'daemon was NOT started' '$TMP/task-c.log' && ! grep -q 'auto-starts at logon' '$TMP/task-c.log' && ! grep -q 'created and running' '$TMP/task-c.log'"

# (c2) a path that literally contains a space-delimited "error" segment must not be mistaken for a
#      schtasks error report: task_ok anchors error/failed to the START of a line, which a path can
#      never be. Before the narrowing this reported a successful create as a failure and skipped /run.
TASK_D_HOME="$TMP/home qa error home"; TASK_D_SDK="$TASK_D_HOME/Android/Sdk/platform-tools"
TASK_D_STUB="$TMP/taskstub-d"; TASK_D_LOG="$TMP/taskstub-d.log"
mkdir -p "$TASK_D_SDK" "$TASK_D_HOME/bin" "$TASK_D_STUB"; : > "$TASK_D_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "task-d-adb $@"' > "$TASK_D_SDK/adb"; chmod +x "$TASK_D_SDK/adb"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$TASK_D_STUB/uname"
cat > "$TASK_D_STUB/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$TASK_D_LOG"
printf 'SUCCESS: %s\n' "\$*"
exit 0
EOF
chmod +x "$TASK_D_STUB/uname" "$TASK_D_STUB/schtasks"
ps_stub "$TASK_D_STUB"
env HOME="$TASK_D_HOME" PATH="$TASK_D_STUB:$STUB:$PATH" PS_LIMIT_FAIL=1 bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$TASK_D_SDK/adb" --jar "$JAR" --no-ui --home "$TASK_D_HOME" >"$TMP/task-d.log" 2>&1; rctd=$?
dump_on_fail "$rctd" "$TMP/task-d.log"
check "task path: an 'error' path segment does not turn a successful create into a failure" bash -c \
  "[ '$rctd' -eq 0 ] && grep -q 'Scheduled Task CorralDaemon created; auto-starts at logon and is running now' '$TMP/task-d.log'"
check "task path: /create and /run are both attempted for that path" bash -c \
  "grep -qF -- '/create /tn CorralDaemon' '$TASK_D_LOG' && grep -qF -- '/run /tn CorralDaemon' '$TASK_D_LOG'"
check "task limit warning: a failed PowerShell set warns with its cause and leaves the install exit 0" bash -c \
  "grep -q 'WARNING: could not set Scheduled Task CorralDaemon' '$TMP/task-d.log' && grep -q 'ExecutionTimeLimit to PT0S' '$TMP/task-d.log' && grep -q 'Access is denied' '$TMP/task-d.log'"

# (d) uninstall deletes the task and the launcher, and names both in the Removed: summary.
# The daemon java survives /end on a real box; the stub table says ours is running so the new
# verification-and-stop path is what produces the "(daemon stopped)" claim.
TASK_A_BAT_BEFORE=0; [ -f "$TASK_A_BAT" ] && TASK_A_BAT_BEFORE=1
TASK_A_PROCS="$TMP/win-procs-a"
printf '%s\n' "111|java.exe -jar $(winp "$TASK_A_HOME/.corral/corral-daemon-all.jar")" > "$TASK_A_PROCS"
: > "$TMP/powershell-killed"; : > "$TMP/powershell.log"
env HOME="$TASK_A_HOME" PATH="$TASK_A_STUB:$STUB:$PATH" PS_TABLE="$TASK_A_PROCS" bash "$SRC/install.sh" --home "$TASK_A_HOME" --uninstall \
  >"$TMP/task-uninstall.log" 2>&1; rctu=$?
dump_on_fail "$rctu" "$TMP/task-uninstall.log"
check "task uninstall: exits 0" test "$rctu" -eq 0
check "task uninstall: /end runs BEFORE /delete (a deleted task cannot be ended)" bash -c \
  "awk '/\\/end \\/tn CorralDaemon/{e=NR} /\\/delete \\/tn CorralDaemon/{d=NR} END{exit !(e && d && e < d)}' '$TASK_A_LOG'"
check "task uninstall: the Scheduled Task is deleted" \
  grep -qF -- "/delete /tn CorralDaemon /f" "$TASK_A_LOG"
check "task uninstall: ~/bin/corral-daemon.bat (written by the install) is removed" bash -c \
  "[ '$TASK_A_BAT_BEFORE' = 1 ] && [ ! -e '$TASK_A_BAT' ]"
check "task uninstall: Removed: names the task and the .bat" bash -c \
  "line=\$(grep '^Removed:' '$TMP/task-uninstall.log'); printf '%s' \"\$line\" | grep -qF 'Scheduled Task CorralDaemon' && printf '%s' \"\$line\" | grep -qF '~/bin/corral-daemon.bat'"
check "task uninstall: Removed: names the stopped daemon when the process is verified gone" bash -c \
  "grep '^Removed:' '$TMP/task-uninstall.log' | grep -qF 'Scheduled Task CorralDaemon (daemon stopped)'"
check "task uninstall: the daemon java is stopped by PID after /end, and the table is empty" bash -c \
  "[ \"\$(cat '$TMP/powershell-killed')\" = 111 ] && [ ! -s '$TASK_A_PROCS' ]"

# (e) a box that never had the task: schtasks /delete fails, uninstall still exits 0 and does not
#     claim it removed a task. The log assertion is what makes these rows fail on the old installer,
#     which never called schtasks on uninstall at all.
TASK_E_HOME="$TMP/home-task-e"; TASK_E_STUB="$TMP/taskstub-e"; TASK_E_LOG="$TMP/taskstub-e.log"
mkdir -p "$TASK_E_HOME/bin" "$TASK_E_STUB"; : > "$TASK_E_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$TASK_E_STUB/uname"
cat > "$TASK_E_STUB/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$TASK_E_LOG"
case " \$* " in
  *" /delete "*) echo "ERROR: The system cannot find the task." >&2; exit 1;;
  *) exit 0;;
esac
EOF
chmod +x "$TASK_E_STUB/uname" "$TASK_E_STUB/schtasks"
ps_stub "$TASK_E_STUB"
env HOME="$TASK_E_HOME" PATH="$TASK_E_STUB:$STUB:$PATH" bash "$SRC/install.sh" --home "$TASK_E_HOME" --uninstall \
  >"$TMP/task-e-uninstall.log" 2>&1; rcte=$?
dump_on_fail "$rcte" "$TMP/task-e-uninstall.log"
check "task uninstall: no task present still exits 0 and /delete is attempted" bash -c \
  "[ '$rcte' -eq 0 ] && grep -qF -- '/delete /tn CorralDaemon /f' '$TASK_E_LOG'"
check "task uninstall: no task present is not claimed as removed" bash -c \
  "grep -qF -- '/delete /tn CorralDaemon /f' '$TASK_E_LOG' && ! grep '^Removed:' '$TMP/task-e-uninstall.log' | grep -q 'Scheduled Task CorralDaemon'"

# (e2) the task is deleted but /end fails (e.g. it was not running): the uninstall still exits 0,
#     reports the task removed, and must NOT claim the daemon was stopped.
TASK_G_HOME="$TMP/home-task-g"; TASK_G_STUB="$TMP/taskstub-g"; TASK_G_LOG="$TMP/taskstub-g.log"
mkdir -p "$TASK_G_HOME/bin" "$TASK_G_STUB"; : > "$TASK_G_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$TASK_G_STUB/uname"
cat > "$TASK_G_STUB/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$TASK_G_LOG"
case " \$* " in
  *" /end "*) echo "ERROR: The task is not running." >&2; exit 1;;
  *) echo 'SUCCESS: The scheduled task "CorralDaemon" has successfully been deleted.'; exit 0;;
esac
EOF
chmod +x "$TASK_G_STUB/uname" "$TASK_G_STUB/schtasks"
ps_stub "$TASK_G_STUB"
env HOME="$TASK_G_HOME" PATH="$TASK_G_STUB:$STUB:$PATH" bash "$SRC/install.sh" --home "$TASK_G_HOME" --uninstall \
  >"$TMP/task-g-uninstall.log" 2>&1; rctg=$?
dump_on_fail "$rctg" "$TMP/task-g-uninstall.log"
check "task uninstall: a failed /end still exits 0 and /delete is attempted" bash -c \
  "[ '$rctg' -eq 0 ] && grep -qF -- '/delete /tn CorralDaemon /f' '$TASK_G_LOG'"
check "task uninstall: a failed /end does not claim the daemon was stopped" bash -c \
  "line=\$(grep '^Removed:' '$TMP/task-g-uninstall.log'); printf '%s' \"\$line\" | grep -qF 'Scheduled Task CorralDaemon' && ! printf '%s' \"\$line\" | grep -q 'daemon stopped'"

# (e3) schtasks exits 0 but prints the error on STDERR: /end must capture both streams, or the
#     summary claims a stop that never happened. The old installer's `2>/dev/null` lost this line.
TASK_H_HOME="$TMP/home-task-h"; TASK_H_STUB="$TMP/taskstub-h"; TASK_H_LOG="$TMP/taskstub-h.log"
mkdir -p "$TASK_H_HOME/bin" "$TASK_H_STUB"; : > "$TASK_H_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$TASK_H_STUB/uname"
cat > "$TASK_H_STUB/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$TASK_H_LOG"
case " \$* " in
  *" /end "*) echo "ERROR: Access is denied." >&2; exit 0;;
  *) echo 'SUCCESS: The scheduled task "CorralDaemon" has successfully been deleted.'; exit 0;;
esac
EOF
chmod +x "$TASK_H_STUB/uname" "$TASK_H_STUB/schtasks"
ps_stub "$TASK_H_STUB"
env HOME="$TASK_H_HOME" PATH="$TASK_H_STUB:$STUB:$PATH" bash "$SRC/install.sh" --home "$TASK_H_HOME" --uninstall \
  >"$TMP/task-h-uninstall.log" 2>&1; rcth=$?
dump_on_fail "$rcth" "$TMP/task-h-uninstall.log"
check "task uninstall: a /end error on STDERR with exit 0 still exits 0 and /delete is attempted" bash -c \
  "[ '$rcth' -eq 0 ] && grep -qF -- '/delete /tn CorralDaemon /f' '$TASK_H_LOG'"
check "task uninstall: a /end error on STDERR with exit 0 is NOT claimed as a stopped daemon" bash -c \
  "line=\$(grep '^Removed:' '$TMP/task-h-uninstall.log'); printf '%s' \"\$line\" | grep -qF 'Scheduled Task CorralDaemon' && ! printf '%s' \"\$line\" | grep -q 'daemon stopped'"

# ===== ROW 62: the Scheduled Task object has the daemon's containment =====
# A sandbox is normally spelled HOME=<sandbox> --home <sandbox> (SANDBOX=0), and on a box with one
# Corral the one CorralDaemon task belongs to the operator's live install. Before this guard the
# uninstall ran /end + /delete and the install ran /create /f, so a sandbox stole the operator's task
# (the pass-50 QA gate did both to this box). Every stub below logs and would SUCCEED: a test that
# only checked failure would miss the silent repoint the guard exists to prevent.
task_stub_query() { # task_stub_query <dir> <log> <query-output-file> [exit-code]
  local dir="$1" log="$2" q="$3" qrc="${4:-0}"
  cat > "$dir/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$log"
case " \$* " in
  *" /query "*) cat "$q"; exit $qrc;;
  *" /create "*) echo 'SUCCESS: The scheduled task "CorralDaemon" has successfully been created.'; exit 0;;
  *" /end "*) exit 0;;
  *" /delete "*) echo 'SUCCESS: The scheduled task "CorralDaemon" has successfully been deleted.'; exit 0;;
  *" /run "*) exit 0;;
  *) exit 0;;
esac
EOF
  chmod +x "$dir/schtasks"
  printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$dir/uname"
  chmod +x "$dir/uname"
  ps_stub "$dir"
}
win_task_missing_action() { # win_task_missing_action <file>: a task whose Task To Run cannot be read
  {
    printf 'Folder: \\\n'
    printf 'TaskName:                             \\CorralDaemon\n'
    printf 'Status:                               Running\n'
  } | sed 's/$/\r/' > "$1"
}

# (g1) uninstall on a box whose CorralDaemon belongs to ANOTHER install: read it, do not touch it.
TASK_P_HOME="$TMP/home-task-p-foreign-uninstall"; TASK_P_STUB="$TMP/taskstub-p"
TASK_P_LOG="$TMP/taskstub-p.log"; TASK_P_Q="$TMP/task-p-query.out"
mkdir -p "$TASK_P_HOME/bin" "$TASK_P_HOME/.corral" "$TASK_P_STUB"; : > "$TASK_P_HOME/.bashrc"
win_query_dump "$TASK_P_Q" Running '10/19/2026 7:00:03 PM' 'C:\Users\ciszk\bin\corral-daemon.bat' 'At logon time'
task_stub_query "$TASK_P_STUB" "$TASK_P_LOG" "$TASK_P_Q"
: > "$TASK_P_LOG"
env HOME="$TASK_P_HOME" PATH="$TASK_P_STUB:$STUB:$PATH" bash "$SRC/install.sh" --home "$TASK_P_HOME" --uninstall \
  >"$TMP/task-p-uninstall.log" 2>&1; rctp=$?
dump_on_fail "$rctp" "$TMP/task-p-uninstall.log"
check "62 task: a sandbox uninstall reads the task action before deciding" bash -c \
  "[ '$rctp' -eq 0 ] && grep -qF -- '/query /tn CorralDaemon /fo LIST /v' '$TASK_P_LOG'"
check "62 task: a FOREIGN task is not ended and not deleted" bash -c \
  "! grep -qF -- '/end /tn CorralDaemon' '$TASK_P_LOG' && ! grep -qF -- '/delete /tn CorralDaemon' '$TASK_P_LOG'"
check "62 task: the uninstall names the foreign task and the path it actually runs" bash -c \
  "grep -q 'Left alone' '$TMP/task-p-uninstall.log' && grep -qF 'C:\\Users\\ciszk\\bin\\corral-daemon.bat' '$TMP/task-p-uninstall.log'"
check "62 task: the uninstall does not claim it removed the foreign task" bash -c \
  "! grep '^Removed:' '$TMP/task-p-uninstall.log' | grep -q 'Scheduled Task CorralDaemon'"

# (g2) install on that same kind of box: read it, do not repoint it, and say so.
TASK_Q_HOME="$TMP/home-task-q-foreign-install"; TASK_Q_SDK="$TASK_Q_HOME/Android/Sdk/platform-tools"
TASK_Q_STUB="$TMP/taskstub-q"; TASK_Q_LOG="$TMP/taskstub-q.log"; TASK_Q_Q="$TMP/task-q-query.out"
mkdir -p "$TASK_Q_SDK" "$TASK_Q_HOME/bin" "$TASK_Q_STUB"; : > "$TASK_Q_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "task-q-adb $@"' > "$TASK_Q_SDK/adb"; chmod +x "$TASK_Q_SDK/adb"
win_query_dump "$TASK_Q_Q" Running '10/19/2026 7:00:03 PM' 'C:\Users\ciszk\bin\corral-daemon.bat' 'At logon time'
task_stub_query "$TASK_Q_STUB" "$TASK_Q_LOG" "$TASK_Q_Q"
: > "$TASK_Q_LOG"
env HOME="$TASK_Q_HOME" PATH="$TASK_Q_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$TASK_Q_SDK/adb" --jar "$JAR" --no-ui --home "$TASK_Q_HOME" >"$TMP/task-q-install.log" 2>&1; rctq=$?
dump_on_fail "$rctq" "$TMP/task-q-install.log"
check "62 task: a sandbox install (HOME == --home) reads the task action and exits 0" bash -c \
  "[ '$rctq' -eq 0 ] && grep -qF -- '/query /tn CorralDaemon /fo LIST /v' '$TASK_Q_LOG'"
check "62 task: a FOREIGN task is not repointed, ended or deleted (no /create /f, no /run)" bash -c \
  "! grep -qF -- '/create /tn CorralDaemon' '$TASK_Q_LOG' && ! grep -qF -- '/run /tn CorralDaemon' '$TASK_Q_LOG' && ! grep -qF -- '/end /tn CorralDaemon' '$TASK_Q_LOG' && ! grep -qF -- '/delete /tn CorralDaemon' '$TASK_Q_LOG'"
check "62 task: the install says the box already has a CorralDaemon task for another install" bash -c \
  "grep -q 'already has a CorralDaemon task for another install' '$TMP/task-q-install.log' && grep -q 'did NOT repoint it' '$TMP/task-q-install.log'"
check "62 task: the install names the foreign path, and does not claim its daemon was started" bash -c \
  "grep -qF 'C:\\Users\\ciszk\\bin\\corral-daemon.bat' '$TMP/task-q-install.log' && grep -q \"this install's daemon was NOT started\" '$TMP/task-q-install.log' && ! grep -q 'auto-starts at logon' '$TMP/task-q-install.log'"
# The same sandbox's uninstall must leave the task definition alone too: the log that carried the
# install's /query gains no /end, /delete or /create for the foreign path.
env HOME="$TASK_Q_HOME" PATH="$TASK_Q_STUB:$STUB:$PATH" bash "$SRC/install.sh" --home "$TASK_Q_HOME" --uninstall \
  >"$TMP/task-q-uninstall.log" 2>&1; rctqu=$?
dump_on_fail "$rctqu" "$TMP/task-q-uninstall.log"
check "62 task: the same sandbox's uninstall leaves the foreign task's definition unchanged" bash -c \
  "[ '$rctqu' -eq 0 ] && ! grep -qF -- '/create /tn CorralDaemon' '$TASK_Q_LOG' && ! grep -qF -- '/end /tn CorralDaemon' '$TASK_Q_LOG' && ! grep -qF -- '/delete /tn CorralDaemon' '$TASK_Q_LOG' && grep -qF 'C:\\Users\\ciszk\\bin\\corral-daemon.bat' '$TMP/task-q-uninstall.log'"

# (g3) our own task is still refreshed on install and deleted on uninstall.
TASK_R_HOME="$TMP/home-task-r-ours"; TASK_R_SDK="$TASK_R_HOME/Android/Sdk/platform-tools"
TASK_R_STUB="$TMP/taskstub-r"; TASK_R_LOG="$TMP/taskstub-r.log"; TASK_R_Q="$TMP/task-r-query.out"
TASK_R_BAT="$TASK_R_HOME/bin/corral-daemon.bat"
mkdir -p "$TASK_R_SDK" "$TASK_R_HOME/bin" "$TASK_R_STUB"; : > "$TASK_R_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "task-r-adb $@"' > "$TASK_R_SDK/adb"; chmod +x "$TASK_R_SDK/adb"
win_query_dump "$TASK_R_Q" Running '10/19/2026 7:00:03 PM' "$(winp "$TASK_R_BAT")" 'At logon time'
task_stub_query "$TASK_R_STUB" "$TASK_R_LOG" "$TASK_R_Q"
: > "$TASK_R_LOG"
env HOME="$TASK_R_HOME" PATH="$TASK_R_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$TASK_R_SDK/adb" --jar "$JAR" --no-ui --home "$TASK_R_HOME" >"$TMP/task-r-install.log" 2>&1; rctr=$?
dump_on_fail "$rctr" "$TMP/task-r-install.log"
check "62 task: OUR task (this root's launcher) is still created/refreshed on install" bash -c \
  "[ '$rctr' -eq 0 ] && grep -qF -- '/create /tn CorralDaemon /tr $(winp "$TASK_R_BAT") /sc onlogon /rl LIMITED /f' '$TASK_R_LOG' && grep -q 'Scheduled Task CorralDaemon created; auto-starts at logon and is running now' '$TMP/task-r-install.log'"
env HOME="$TASK_R_HOME" PATH="$TASK_R_STUB:$STUB:$PATH" bash "$SRC/install.sh" --home "$TASK_R_HOME" --uninstall \
  >"$TMP/task-r-uninstall.log" 2>&1; rctru=$?
dump_on_fail "$rctru" "$TMP/task-r-uninstall.log"
check "62 task: OUR task is still ended and deleted on uninstall" bash -c \
  "[ '$rctru' -eq 0 ] && grep -qF -- '/end /tn CorralDaemon' '$TASK_R_LOG' && grep -qF -- '/delete /tn CorralDaemon /f' '$TASK_R_LOG' && grep '^Removed:' '$TMP/task-r-uninstall.log' | grep -q 'Scheduled Task CorralDaemon'"

# (g4) no task at all: unchanged behaviour (install creates one, uninstall still attempts the delete).
TASK_S_HOME="$TMP/home-task-s-absent"; TASK_S_SDK="$TASK_S_HOME/Android/Sdk/platform-tools"
TASK_S_STUB="$TMP/taskstub-s"; TASK_S_LOG="$TMP/taskstub-s.log"; TASK_S_Q="$TMP/task-s-query.out"
mkdir -p "$TASK_S_SDK" "$TASK_S_HOME/bin" "$TASK_S_STUB"; : > "$TASK_S_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "task-s-adb $@"' > "$TASK_S_SDK/adb"; chmod +x "$TASK_S_SDK/adb"
printf '%s\n' 'ERROR: The system cannot find the file specified.' > "$TASK_S_Q"
task_stub_query "$TASK_S_STUB" "$TASK_S_LOG" "$TASK_S_Q" 1
# A real box without the task fails the delete exactly as it fails the query; make that explicit so
# "unchanged behaviour" means the tolerated attempt, not a fabricated successful removal.
cat > "$TASK_S_STUB/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$TASK_S_LOG"
case " \$* " in
  *" /query "*) cat "$TASK_S_Q"; exit 1;;
  *" /delete "*) echo "ERROR: The system cannot find the task." >&2; exit 1;;
  *" /create "*) echo 'SUCCESS: The scheduled task "CorralDaemon" has successfully been created.'; exit 0;;
  *) exit 0;;
esac
EOF
chmod +x "$TASK_S_STUB/schtasks"
: > "$TASK_S_LOG"
env HOME="$TASK_S_HOME" PATH="$TASK_S_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$TASK_S_SDK/adb" --jar "$JAR" --no-ui --home "$TASK_S_HOME" >"$TMP/task-s-install.log" 2>&1; rcts=$?
dump_on_fail "$rcts" "$TMP/task-s-install.log"
check "62 task: a genuinely absent task still gets created on install" bash -c \
  "[ '$rcts' -eq 0 ] && grep -qF -- '/create /tn CorralDaemon' '$TASK_S_LOG' && grep -q 'Scheduled Task CorralDaemon created' '$TMP/task-s-install.log'"
env HOME="$TASK_S_HOME" PATH="$TASK_S_STUB:$STUB:$PATH" bash "$SRC/install.sh" --home "$TASK_S_HOME" --uninstall \
  >"$TMP/task-s-uninstall.log" 2>&1; rctsu=$?
dump_on_fail "$rctsu" "$TMP/task-s-uninstall.log"
check "62 task: a genuinely absent task still gets the tolerated delete attempt on uninstall" bash -c \
  "[ '$rctsu' -eq 0 ] && grep -qF -- '/delete /tn CorralDaemon /f' '$TASK_S_LOG' && ! grep '^Removed:' '$TMP/task-s-uninstall.log' | grep -q 'Scheduled Task CorralDaemon'"

# (g5) a task whose action cannot be read is NOT ours: never created over or deleted, and said.
TASK_T_HOME="$TMP/home-task-t-unreadable"; TASK_T_SDK="$TASK_T_HOME/Android/Sdk/platform-tools"
TASK_T_STUB="$TMP/taskstub-t"; TASK_T_LOG="$TMP/taskstub-t.log"; TASK_T_Q="$TMP/task-t-query.out"
mkdir -p "$TASK_T_SDK" "$TASK_T_HOME/bin" "$TASK_T_STUB"; : > "$TASK_T_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "task-t-adb $@"' > "$TASK_T_SDK/adb"; chmod +x "$TASK_T_SDK/adb"
win_task_missing_action "$TASK_T_Q"
task_stub_query "$TASK_T_STUB" "$TASK_T_LOG" "$TASK_T_Q"
: > "$TASK_T_LOG"
env HOME="$TASK_T_HOME" PATH="$TASK_T_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$TASK_T_SDK/adb" --jar "$JAR" --no-ui --home "$TASK_T_HOME" >"$TMP/task-t-install.log" 2>&1; rctt=$?
dump_on_fail "$rctt" "$TMP/task-t-install.log"
check "62 task: an UNREADABLE action is not created over, and is reported as unverified" bash -c \
  "[ '$rctt' -eq 0 ] && ! grep -qF -- '/create /tn CorralDaemon' '$TASK_T_LOG' && grep -q 'Task To Run could not be read' '$TMP/task-t-install.log'"
env HOME="$TASK_T_HOME" PATH="$TASK_T_STUB:$STUB:$PATH" bash "$SRC/install.sh" --home "$TASK_T_HOME" --uninstall \
  >"$TMP/task-t-uninstall.log" 2>&1; rcttu=$?
dump_on_fail "$rcttu" "$TMP/task-t-uninstall.log"
check "62 task: an UNREADABLE action is not ended or deleted, and is named under Left alone" bash -c \
  "[ '$rcttu' -eq 0 ] && ! grep -qF -- '/end /tn CorralDaemon' '$TASK_T_LOG' && ! grep -qF -- '/delete /tn CorralDaemon' '$TASK_T_LOG' && grep -q 'Left alone' '$TMP/task-t-uninstall.log' && grep -q 'could not be verified' '$TMP/task-t-uninstall.log'"

# ===== ROW 64: the ownership decision does not read a localized word =====
# schtasks prints its labels and its "cannot find" text in the Windows display language. The old
# check greps English, so on a German box it classes a MISSING task as unreadable (no autostart on a
# fresh install) and a FOREIGN task as absent (repointed by install, deleted by uninstall). The new
# check reads the action from the task's XML (`<Exec><Command>`) and absence from the query's exit
# code plus the task name in `/fo CSV /nh`; both are locale-independent. German is a fixture string,
# not a captured box — any translated locale exercises the same path.

# (h1) a missing task: the localized "not found" on stderr and a nonzero exit, with a successful CSV
#      listing that does not carry \CorralDaemon. Install must class it ABSENT and create/run it.
TASK_U_HOME="$TMP/home-task-u-localized-missing"; TASK_U_SDK="$TASK_U_HOME/Android/Sdk/platform-tools"
TASK_U_STUB="$TMP/taskstub-u"; TASK_U_LOG="$TMP/taskstub-u.log"; TASK_U_CSV="$TMP/task-u-tasks.csv"
mkdir -p "$TASK_U_SDK" "$TASK_U_HOME/bin" "$TASK_U_STUB"; : > "$TASK_U_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "task-u-adb $@"' > "$TASK_U_SDK/adb"; chmod +x "$TASK_U_SDK/adb"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$TASK_U_STUB/uname"
win_csv_row "$TASK_U_CSV" '\Microsoft\Windows\Defrag\ScheduledDefrag' 'Bereit'
cat > "$TASK_U_STUB/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$TASK_U_LOG"
case " \$* " in
  *" /query /fo CSV /nh "*) cat "$TASK_U_CSV"; exit 0;;
  *" /query "*) echo "FEHLER: Das System kann die angegebene Datei nicht finden." >&2; exit 1;;
  *" /create "*) echo 'ERFOLG: Die geplante Aufgabe "CorralDaemon" wurde erfolgreich erstellt.'; exit 0;;
  *" /run "*) exit 0;;
  *) exit 0;;
esac
EOF
chmod +x "$TASK_U_STUB/uname" "$TASK_U_STUB/schtasks"
ps_stub "$TASK_U_STUB"
: > "$TASK_U_LOG"
env HOME="$TASK_U_HOME" PATH="$TASK_U_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$TASK_U_SDK/adb" --jar "$JAR" --no-ui --home "$TASK_U_HOME" >"$TMP/task-u-install.log" 2>&1; rctu=$?
dump_on_fail "$rctu" "$TMP/task-u-install.log"
check "64 task: a NON-ENGLISH missing task is classed absent, so install creates and runs it" bash -c \
  "[ '$rctu' -eq 0 ] && grep -qF -- '/create /tn CorralDaemon' '$TASK_U_LOG' && grep -qF -- '/run /tn CorralDaemon' '$TASK_U_LOG' && grep -q 'Scheduled Task CorralDaemon created; auto-starts at logon and is running now' '$TMP/task-u-install.log'"
check "64 task: a non-English 'not found' is NOT classed unreadable (no 'NOT started' summary)" bash -c \
  "! grep -q \"This install's daemon was NOT started\" '$TMP/task-u-install.log' && ! grep -q 'Task To Run could not be read' '$TMP/task-u-install.log'"
check "64 task: absence is confirmed by the task-name listing, not by the localized message" bash -c \
  "grep -qF -- '/query /fo CSV /nh' '$TASK_U_LOG'"

# (h2) a foreign task on a localized box: German LIST labels (so the old check sees no task), a real
#      UTF-16 XML with the foreign Command (element names are not translated), and a CSV listing that
#      carries \CorralDaemon. Install must not repoint it; uninstall must not end or delete it.
TASK_V_HOME="$TMP/home-task-v-localized-foreign"; TASK_V_SDK="$TASK_V_HOME/Android/Sdk/platform-tools"
TASK_V_STUB="$TMP/taskstub-v"; TASK_V_LOG="$TMP/taskstub-v.log"
TASK_V_Q="$TMP/task-v-query.out"; TASK_V_XML="$TMP/task-v-task.xml"; TASK_V_CSV="$TMP/task-v-tasks.csv"
TASK_V_FOREIGN='C:\Users\ciszk\bin\corral-daemon.bat'
mkdir -p "$TASK_V_SDK" "$TASK_V_HOME/bin" "$TASK_V_STUB"; : > "$TASK_V_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "task-v-adb $@"' > "$TASK_V_SDK/adb"; chmod +x "$TASK_V_SDK/adb"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$TASK_V_STUB/uname"
win_query_dump_de "$TASK_V_Q" 'Wird ausgeführt' '19.10.2026 19:00:03' "$TASK_V_FOREIGN" 'Bei der Anmeldung'
win_task_xml_utf16 "$TASK_V_XML" "$TASK_V_FOREIGN"
win_csv_row "$TASK_V_CSV" '\CorralDaemon' 'Wird ausgeführt'
cat > "$TASK_V_STUB/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$TASK_V_LOG"
case " \$* " in
  *" /query /fo CSV /nh "*) cat "$TASK_V_CSV"; exit 0;;
  *" /query /tn CorralDaemon /xml "*) cat "$TASK_V_XML"; exit 0;;
  *" /query "*) cat "$TASK_V_Q"; exit 0;;
  *" /create "*) echo 'ERFOLG: Die geplante Aufgabe "CorralDaemon" wurde erfolgreich erstellt.'; exit 0;;
  *" /run "*) exit 0;;
  *" /end "*) exit 0;;
  *" /delete "*) echo 'ERFOLG: Die geplante Aufgabe "CorralDaemon" wurde erfolgreich gelöscht.'; exit 0;;
  *) exit 0;;
esac
EOF
chmod +x "$TASK_V_STUB/uname" "$TASK_V_STUB/schtasks"
ps_stub "$TASK_V_STUB"
: > "$TASK_V_LOG"
env HOME="$TASK_V_HOME" PATH="$TASK_V_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$TASK_V_SDK/adb" --jar "$JAR" --no-ui --home "$TASK_V_HOME" >"$TMP/task-v-install.log" 2>&1; rctv=$?
dump_on_fail "$rctv" "$TMP/task-v-install.log"
check "64 task: a FOREIGN task on a localized box is not repointed, ended or deleted by install" bash -c \
  "[ '$rctv' -eq 0 ] && ! grep -qF -- '/create /tn CorralDaemon' '$TASK_V_LOG' && ! grep -qF -- '/run /tn CorralDaemon' '$TASK_V_LOG' && ! grep -qF -- '/end /tn CorralDaemon' '$TASK_V_LOG' && ! grep -qF -- '/delete /tn CorralDaemon' '$TASK_V_LOG'"
check "64 task: the localized install names the foreign task, read from the un-translated XML" bash -c \
  "grep -q 'already has a CorralDaemon task for another install' '$TMP/task-v-install.log' && grep -qF 'C:\\Users\\ciszk\\bin\\corral-daemon.bat' '$TMP/task-v-install.log' && grep -qF -- '/query /tn CorralDaemon /xml' '$TASK_V_LOG'"
env HOME="$TASK_V_HOME" PATH="$TASK_V_STUB:$STUB:$PATH" bash "$SRC/install.sh" --home "$TASK_V_HOME" --uninstall \
  >"$TMP/task-v-uninstall.log" 2>&1; rctvu=$?
dump_on_fail "$rctvu" "$TMP/task-v-uninstall.log"
check "64 task: a FOREIGN task on a localized box is left alone by uninstall too" bash -c \
  "[ '$rctvu' -eq 0 ] && ! grep -qF -- '/end /tn CorralDaemon' '$TASK_V_LOG' && ! grep -qF -- '/delete /tn CorralDaemon' '$TASK_V_LOG' && grep -q 'Left alone' '$TMP/task-v-uninstall.log' && ! grep '^Removed:' '$TMP/task-v-uninstall.log' | grep -q 'Scheduled Task CorralDaemon'"

# ===== ROW 66: decode the task XML instead of deleting bytes =====
# Row 64 reads the action from `<Exec><Command>`, but its reader deleted every NUL and BOM byte in
# the text. That decodes ASCII only: on a non-ASCII install root (`Jürgen`, `Павел`) the command
# either is invalid UTF-8 (so the extraction empties and the task looks unreadable) or is
# valid-but-wrong (`ü` becomes the single byte `FC`), which no longer equals win_path's rendering
# and makes the task look foreign. A re-install then refuses to refresh or start its own task, and
# an uninstall keeps the task while deleting the launcher it points at. These rows name the
# launcher this root writes in each encoding schtasks emits; the task must class OURS.
task_own_case() { # task_own_case <label> <dir-name> <xml-writer>
  local label="$1" name="$2" writer="$3"
  local H="$TMP/home-$name" SDK="$TMP/home-$name/Android/Sdk/platform-tools"
  local ST="$TMP/taskstub-$name" LOG="$TMP/taskstub-$name.log"
  local Q="$TMP/task-$name-query.out" XML="$TMP/task-$name.xml" CSV="$TMP/task-$name.csv"
  local BAT="$H/bin/corral-daemon.bat" rc rcu
  local inst="$TMP/task-$name-install.log" un="$TMP/task-$name-uninstall.log"
  mkdir -p "$SDK" "$H/bin" "$ST"; : > "$H/.bashrc"
  printf '%s\n' '#!/bin/sh' "echo \"$name-adb \$@\"" > "$SDK/adb"; chmod +x "$SDK/adb"
  printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$ST/uname"
  # German LIST labels: the English `Task To Run:` fallback must not rescue a broken XML read, or
  # the row would pass without the decode it exists to pin.
  win_query_dump_de "$Q" 'Wird ausgeführt' '19.10.2026 19:00:03' "$(winp "$BAT")" 'Bei der Anmeldung'
  "$writer" "$XML" "$(winp "$BAT")"
  win_csv_row "$CSV" '\CorralDaemon' 'Running'
  cat > "$ST/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$LOG"
case " \$* " in
  *" /query /fo CSV /nh "*) cat "$CSV"; exit 0;;
  *" /query /tn CorralDaemon /xml "*) cat "$XML"; exit 0;;
  *" /query "*) cat "$Q"; exit 0;;
  *" /create "*) echo 'SUCCESS: The scheduled task "CorralDaemon" has successfully been created.'; exit 0;;
  *" /run "*) exit 0;;
  *" /end "*) exit 0;;
  *" /delete "*) echo 'SUCCESS: The scheduled task "CorralDaemon" was deleted.'; exit 0;;
  *) exit 0;;
esac
EOF
  chmod +x "$ST/uname" "$ST/schtasks"
  ps_stub "$ST"
  : > "$LOG"
  env HOME="$H" PATH="$ST:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
    --adb "$SDK/adb" --jar "$JAR" --no-ui --home "$H" >"$inst" 2>&1; rc=$?
  dump_on_fail "$rc" "$inst"
  check "66 task: $label names its OWN task, so install /creates and /runs it" bash -c \
    "[ '$rc' -eq 0 ] && grep -qF -- '/create /tn CorralDaemon' '$LOG' && grep -qF -- '/run /tn CorralDaemon' '$LOG'"
  check "66 task: $label is not misclassed unreadable or foreign" bash -c \
    "! grep -q 'Task To Run could not be read' '$inst' && ! grep -q 'another install' '$inst' && ! grep -q \"This install's daemon was NOT started\" '$inst'"
  env HOME="$H" PATH="$ST:$STUB:$PATH" bash "$SRC/install.sh" --home "$H" --uninstall >"$un" 2>&1; rcu=$?
  dump_on_fail "$rcu" "$un"
  check "66 task: $label is /end and /delete on uninstall, not left behind" bash -c \
    "[ '$rcu' -eq 0 ] && grep -qF -- '/end /tn CorralDaemon' '$LOG' && grep -qF -- '/delete /tn CorralDaemon' '$LOG' && grep '^Removed:' '$un' | grep -qF 'Scheduled Task CorralDaemon'"
}
task_own_case 'Jürgen (UTF-16LE with BOM)' 'w-Jürgen' win_task_xml_utf16
task_own_case 'Павел (UTF-16LE with BOM)' 'w-Павел' win_task_xml_utf16
task_own_case 'Павел (UTF-8 with BOM)' 'w-Павел-utf8bom' win_task_xml_utf8bom

# (k4) a UTF-16 XML the decoder cannot read (here iconv refuses, as it would be absent) is NOT
# guessed: install creates nothing and uninstall ends/deletes nothing, and both say unverified
# rather than foreign. The XML itself names this root's launcher, so a guess would class it ours.
DEC_HOME="$TMP/home-row66-undecodable"; DEC_SDK="$DEC_HOME/Android/Sdk/platform-tools"
DEC_ST="$TMP/taskstub-row66-undecodable"; DEC_LOG="$TMP/taskstub-row66-undecodable.log"
DEC_Q="$TMP/row66-undecodable-query.out"; DEC_XML="$TMP/row66-undecodable.xml"
DEC_CSV="$TMP/row66-undecodable.csv"; DEC_BAT="$DEC_HOME/bin/corral-daemon.bat"
mkdir -p "$DEC_SDK" "$DEC_HOME/bin" "$DEC_ST"; : > "$DEC_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "row66-undecodable-adb $@"' > "$DEC_SDK/adb"; chmod +x "$DEC_SDK/adb"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$DEC_ST/uname"
printf '%s\n' '#!/bin/sh' 'exit 1' > "$DEC_ST/iconv"
win_query_dump_de "$DEC_Q" 'Wird ausgeführt' '19.10.2026 19:00:03' "$(winp "$DEC_BAT")" 'Bei der Anmeldung'
win_task_xml_utf16 "$DEC_XML" "$(winp "$DEC_BAT")"
win_csv_row "$DEC_CSV" '\CorralDaemon' 'Wird ausgeführt'
cat > "$DEC_ST/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$DEC_LOG"
case " \$* " in
  *" /query /fo CSV /nh "*) cat "$DEC_CSV"; exit 0;;
  *" /query /tn CorralDaemon /xml "*) cat "$DEC_XML"; exit 0;;
  *" /query "*) cat "$DEC_Q"; exit 0;;
  *" /create "*) echo 'SUCCESS: The scheduled task "CorralDaemon" has successfully been created.'; exit 0;;
  *" /end "*) exit 0;;
  *" /delete "*) echo 'SUCCESS: The scheduled task "CorralDaemon" was deleted.'; exit 0;;
  *) exit 0;;
esac
EOF
chmod +x "$DEC_ST/uname" "$DEC_ST/iconv" "$DEC_ST/schtasks"
ps_stub "$DEC_ST"
: > "$DEC_LOG"
env HOME="$DEC_HOME" PATH="$DEC_ST:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$DEC_SDK/adb" --jar "$JAR" --no-ui --home "$DEC_HOME" >"$TMP/row66-undecodable-install.log" 2>&1; rcdec=$?
dump_on_fail "$rcdec" "$TMP/row66-undecodable-install.log"
check "66 task: an UNDECODABLE XML is not guessed ours, so install creates nothing" bash -c \
  "[ '$rcdec' -eq 0 ] && ! grep -qF -- '/create /tn CorralDaemon' '$DEC_LOG' && grep -q 'Task To Run could not be read' '$TMP/row66-undecodable-install.log'"
env HOME="$DEC_HOME" PATH="$DEC_ST:$STUB:$PATH" bash "$SRC/install.sh" --home "$DEC_HOME" --uninstall \
  >"$TMP/row66-undecodable-uninstall.log" 2>&1; rcdecu=$?
dump_on_fail "$rcdecu" "$TMP/row66-undecodable-uninstall.log"
check "66 task: an UNDECODABLE XML is not ended or deleted, and is reported unverified not foreign" bash -c \
  "[ '$rcdecu' -eq 0 ] && ! grep -qF -- '/end /tn CorralDaemon' '$DEC_LOG' && ! grep -qF -- '/delete /tn CorralDaemon' '$DEC_LOG' && grep -q 'could not be verified' '$TMP/row66-undecodable-uninstall.log' && ! grep -q 'another install' '$TMP/row66-undecodable-uninstall.log'"

# (f) POSIX is untouched: no Scheduled Task call and no daemon .bat.
POSIX_T_HOME="$TMP/home-posix-task"; POSIX_T_SDK="$POSIX_T_HOME/Android/Sdk/platform-tools"
POSIX_T_STUB="$TMP/posix-task-stub"; POSIX_T_LOG="$TMP/posix-schtasks.log"
mkdir -p "$POSIX_T_SDK" "$POSIX_T_HOME/bin" "$POSIX_T_STUB"; : > "$POSIX_T_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "posix-task-adb $@"' > "$POSIX_T_SDK/adb"; chmod +x "$POSIX_T_SDK/adb"
cat > "$POSIX_T_STUB/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$POSIX_T_LOG"
exit 0
EOF
: > "$POSIX_T_LOG"
chmod +x "$POSIX_T_STUB/schtasks"
ps_stub "$POSIX_T_STUB"
env HOME="$POSIX_T_HOME" PATH="$POSIX_T_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$POSIX_T_SDK/adb" --jar "$JAR" --no-ui --home "$POSIX_T_HOME" >"$TMP/posix-task.log" 2>&1; rcpt=$?
dump_on_fail "$rcpt" "$TMP/posix-task.log"
check "task: a POSIX install creates no task, no daemon .bat, and never calls schtasks" bash -c \
  "[ '$rcpt' -eq 0 ] && [ ! -e '$POSIX_T_HOME/bin/corral-daemon.bat' ] && [ ! -s '$POSIX_T_LOG' ]"

# (f1) a Windows --home run is a SANDBOX too: it must not create, replace or delete the Scheduled
#      Task, and must not print the elevated commands. On a box whose CorralDaemon was registered by
#      a non-elevated token the task is user-owned, so the old unconditional /create SUCCEEDED and
#      repointed the LIVE task at the sandbox launcher. HOME and --home differ here on purpose:
#      that difference is what sets SANDBOX=1.
TASK_K_HOME="$TMP/home-task-k"; TASK_K_SB="$TMP/home-task-k-sandbox"
TASK_K_SDK="$TASK_K_SB/Android/Sdk/platform-tools"
TASK_K_STUB="$TMP/taskstub-k"; TASK_K_LOG="$TMP/taskstub-k.log"
mkdir -p "$TASK_K_SDK" "$TASK_K_SB/bin" "$TASK_K_HOME" "$TASK_K_STUB"; : > "$TASK_K_SB/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "task-k-adb $@"' > "$TASK_K_SDK/adb"; chmod +x "$TASK_K_SDK/adb"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$TASK_K_STUB/uname"
cat > "$TASK_K_STUB/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$TASK_K_LOG"
echo 'SUCCESS: The scheduled task "CorralDaemon" has successfully been created.'
exit 0
EOF
chmod +x "$TASK_K_STUB/uname" "$TASK_K_STUB/schtasks"
ps_stub "$TASK_K_STUB"
: > "$TASK_K_LOG"
: > "$TMP/powershell.log"
env HOME="$TASK_K_HOME" PATH="$TASK_K_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$TASK_K_SDK/adb" --jar "$JAR" --no-ui --home "$TASK_K_SB" >"$TMP/task-k.log" 2>&1; rctk=$?
dump_on_fail "$rctk" "$TMP/task-k.log"
check "task sandbox: a Windows --home install exits 0 and never calls schtasks" bash -c \
  "[ '$rctk' -eq 0 ] && [ ! -s '$TASK_K_LOG' ]"
check "task sandbox: does not touch the live task's ExecutionTimeLimit (no PowerShell call)" bash -c \
  "! grep -q 'Get-ScheduledTask' '$TMP/powershell.log'"
check "task sandbox: it says no task was created/replaced/deleted and no daemon was started" bash -c \
  "grep -q 'sandbox: no Scheduled Task CorralDaemon was created, replaced or deleted' '$TMP/task-k.log' && grep -q 'This installer started no daemon either' '$TMP/task-k.log'"
check "task sandbox: the elevated schtasks advice is NOT printed (it would name the sandbox launcher)" bash -c \
  "! grep -qF 'schtasks /create' '$TMP/task-k.log' && ! grep -qF 'schtasks /delete' '$TMP/task-k.log' && ! grep -q 'auto-starts at logon' '$TMP/task-k.log'"
TASK_K_BAT="$TASK_K_SB/bin/corral-daemon.bat"
check "task sandbox: daemon.log is baked under the --home install, not %USERPROFILE%, and its folder exists" bash -c \
  "grep -qF -- '>> \"$(winp "$TASK_K_SB/.corral/daemon.log")\" 2>&1' '$TASK_K_BAT' && ! grep -qF 'USERPROFILE%' '$TASK_K_BAT' && [ -d '$TASK_K_SB/.corral' ]"

# (f2) the launcher write itself fails (ENOSPC here via /dev/full): the summary must name the WRITE
#      failure, not blame an unspellable path, and must still say no task/no daemon.
TASK_F_HOME="$TMP/home-task-f"; TASK_F_SDK="$TASK_F_HOME/Android/Sdk/platform-tools"
TASK_F_STUB="$TMP/taskstub-f"
mkdir -p "$TASK_F_SDK" "$TASK_F_HOME/bin" "$TASK_F_STUB"; : > "$TASK_F_HOME/.bashrc"
printf '%s\n' '#!/bin/sh' 'echo "task-f-adb $@"' > "$TASK_F_SDK/adb"; chmod +x "$TASK_F_SDK/adb"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$TASK_F_STUB/uname"
printf '%s\n' '#!/bin/sh' 'exit 0' > "$TASK_F_STUB/schtasks"
chmod +x "$TASK_F_STUB/uname" "$TASK_F_STUB/schtasks"
ps_stub "$TASK_F_STUB"
ln -s /dev/full "$TASK_F_HOME/bin/corral-daemon.bat"
env HOME="$TASK_F_HOME" PATH="$TASK_F_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$TASK_F_SDK/adb" --jar "$JAR" --no-ui --home "$TASK_F_HOME" >"$TMP/task-f.log" 2>&1; rctf=$?
dump_on_fail "$rctf" "$TMP/task-f.log"
check "task launcher: a failed write exits 0 and names the WRITE failure" bash -c \
  "[ '$rctf' -eq 0 ] && grep -q 'could NOT be written to' '$TMP/task-f.log' && grep -q '(the write failed)' '$TMP/task-f.log'"
check "task launcher: a failed write is not blamed on an unspellable path" bash -c \
  "! grep -q 'cannot spell' '$TMP/task-f.log'"
check "task launcher: a failed write still says no task was created and no daemon started" bash -c \
  "grep -q 'Scheduled Task was NOT created and the daemon was NOT started' '$TMP/task-f.log'"

# ===== Windows uninstall: only claim what was verified =====
# The real-box defect: /end kills the task's cmd.exe, not the java.exe it started, so the daemon
# keeps serving; rm -rf ~/.corral then fails on the held jar/DB ("Device or resource busy"), yet the
# old summary said "daemon stopped" and listed ~/.corral as removed. These rows drive the
# powershell stub's process table and the rm stub to pin what may be claimed.
win_new_home() { # win_new_home <name> -> an installed Windows sandbox printed on stdout
  local name="$1" h="$TMP/home-$1" sdk="$TMP/home-$1/Android/Sdk/platform-tools"
  mkdir -p "$sdk" "$h/bin"; : > "$h/.bashrc"
  printf '%s\n' '#!/bin/sh' "echo '$name-adb \$@'" > "$sdk/adb"; chmod +x "$sdk/adb"
  env HOME="$h" PATH="$WIN_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
    --adb "$sdk/adb" --jar "$JAR" --no-ui --home "$h" >"$TMP/$name-install.log" 2>&1
  printf '%s\n' "$h"
}
win_proc_line() { # win_proc_line <pid> <home> -> a process-table line for the daemon jar
  printf '%s|java.exe -jar %s\n' "$1" "$(winp "$2/.corral/corral-daemon-all.jar")"
}

# (a) the kill is attempted but the daemon survives (and still holds ~/.corral): the summary must
#     NOT say "daemon stopped" and must NOT list ~/.corral as removed; it must say what is true.
KILL_HOME=$(win_new_home kill-fail)
KILL_PROCS="$TMP/win-procs-killfail"; win_proc_line 111 "$KILL_HOME" > "$KILL_PROCS"
: > "$TMP/powershell-killed"; : > "$TMP/powershell.log"
env HOME="$KILL_HOME" PATH="$TMP/rm-stub:$WIN_STUB:$STUB:$PATH" PS_TABLE="$KILL_PROCS" PS_KILL_FAIL=1 \
  bash "$SRC/install.sh" --home "$KILL_HOME" --uninstall >"$TMP/killfail-uninstall.log" 2>&1; rckf=$?
dump_on_fail "$rckf" "$TMP/killfail-uninstall.log"
check "uninstall kill-fail: exits 0" test "$rckf" -eq 0
check "uninstall kill-fail: a stop was ATTEMPTED for the daemon pid" bash -c \
  "grep -q 'Stop-Process -Id 111' '$TMP/powershell.log'"
check "uninstall kill-fail: the summary does NOT claim the daemon stopped" bash -c \
  "! grep '^Removed:' '$TMP/killfail-uninstall.log' | grep -q 'daemon stopped'"
check "uninstall kill-fail: the summary says the daemon could NOT be stopped, with its PID" bash -c \
  "grep -q 'daemon process could NOT be stopped (still running: PID 111)' '$TMP/killfail-uninstall.log'"
check "uninstall kill-fail: ~/.corral is NOT listed as removed and its loss is reported" bash -c \
  "! grep '^Removed:' '$TMP/killfail-uninstall.log' | grep -qF '~/.corral' && grep -q '~/.corral could NOT be removed' '$TMP/killfail-uninstall.log' && grep -q 'Device or resource busy' '$TMP/killfail-uninstall.log' && [ -e '$KILL_HOME/.corral/corral-daemon-all.jar' ]"
check "uninstall kill-fail: the task itself is still named as removed" bash -c \
  "grep '^Removed:' '$TMP/killfail-uninstall.log' | grep -qF 'Scheduled Task CorralDaemon'"

# (b) the daemon is verified gone and ~/.corral is really gone: both claims are made.
OK_HOME=$(win_new_home stop-ok)
OK_PROCS="$TMP/win-procs-stopok"; win_proc_line 222 "$OK_HOME" > "$OK_PROCS"
: > "$TMP/powershell-killed"; : > "$TMP/powershell.log"
env HOME="$OK_HOME" PATH="$WIN_STUB:$STUB:$PATH" PS_TABLE="$OK_PROCS" \
  bash "$SRC/install.sh" --home "$OK_HOME" --uninstall >"$TMP/stopok-uninstall.log" 2>&1; rcso=$?
dump_on_fail "$rcso" "$TMP/stopok-uninstall.log"
check "uninstall stop-ok: exits 0" test "$rcso" -eq 0
check "uninstall stop-ok: the daemon java is stopped and gone (verified, not assumed)" bash -c \
  "[ \"\$(cat '$TMP/powershell-killed')\" = 222 ] && [ ! -s '$OK_PROCS' ]"
check "uninstall stop-ok: the summary claims the daemon stopped AND ~/.corral removed" bash -c \
  "line=\$(grep '^Removed:' '$TMP/stopok-uninstall.log'); printf '%s' \"\$line\" | grep -qF 'Scheduled Task CorralDaemon (daemon stopped)' && printf '%s' \"\$line\" | grep -qF '~/.corral'"
check "uninstall stop-ok: ~/.corral really is gone" test ! -e "$OK_HOME/.corral"

# (c) the daemon is gone but ~/.corral survives (e.g. another holder): the summary must not list it
#     as removed and must name what is left and the rm failure.
RM_HOME=$(win_new_home rm-fail)
RM_PROCS="$TMP/win-procs-rmfail"; win_proc_line 333 "$RM_HOME" > "$RM_PROCS"
: > "$TMP/powershell-killed"; : > "$TMP/powershell.log"
env HOME="$RM_HOME" PATH="$TMP/rm-stub:$WIN_STUB:$STUB:$PATH" PS_TABLE="$RM_PROCS" \
  bash "$SRC/install.sh" --home "$RM_HOME" --uninstall >"$TMP/rmfail-uninstall.log" 2>&1; rcrf=$?
dump_on_fail "$rcrf" "$TMP/rmfail-uninstall.log"
check "uninstall rm-fail: exits 0" test "$rcrf" -eq 0
check "uninstall rm-fail: ~/.corral is NOT listed as removed" bash -c \
  "! grep '^Removed:' '$TMP/rmfail-uninstall.log' | grep -qF '~/.corral'"
check "uninstall rm-fail: the summary names what survived and why" bash -c \
  "grep -q '~/.corral could NOT be removed (still holds: .*corral-daemon-all.jar' '$TMP/rmfail-uninstall.log' && grep -q 'Device or resource busy' '$TMP/rmfail-uninstall.log' && [ -e '$RM_HOME/.corral/corral-daemon-all.jar' ]"
check "uninstall rm-fail: the verified daemon stop is still claimed" bash -c \
  "grep '^Removed:' '$TMP/rmfail-uninstall.log' | grep -qF 'Scheduled Task CorralDaemon (daemon stopped)'"

# (d) no daemon process was running: nothing is killed, nothing false is claimed, exit 0.
NONE_HOME=$(win_new_home no-daemon)
NONE_PROCS="$TMP/win-procs-none"; : > "$NONE_PROCS"
: > "$TMP/powershell-killed"; : > "$TMP/powershell.log"
env HOME="$NONE_HOME" PATH="$WIN_STUB:$STUB:$PATH" PS_TABLE="$NONE_PROCS" \
  bash "$SRC/install.sh" --home "$NONE_HOME" --uninstall >"$TMP/nodaemon-uninstall.log" 2>&1; rcnone=$?
dump_on_fail "$rcnone" "$TMP/nodaemon-uninstall.log"
check "uninstall no-daemon: exits 0" test "$rcnone" -eq 0
check "uninstall no-daemon: no process is killed and no stop is claimed" bash -c \
  "[ ! -s '$TMP/powershell-killed' ] && ! grep -q 'Stop-Process' '$TMP/powershell.log' && ! grep '^Removed:' '$TMP/nodaemon-uninstall.log' | grep -q 'daemon stopped'"
check "uninstall no-daemon: the summary says nothing was running and names the task/.bat removed" bash -c \
  "line=\$(grep '^Removed:' '$TMP/nodaemon-uninstall.log'); printf '%s' \"\$line\" | grep -qF 'Scheduled Task CorralDaemon (no daemon process was running)' && printf '%s' \"\$line\" | grep -qF '~/bin/corral-daemon.bat' && printf '%s' \"\$line\" | grep -qF '~/.corral'"

# (e) targeting: an unrelated java (an IDE) and a corral-ui java must NOT be stopped; only the
#     process whose command line carries OUR daemon jar name is, and the match is by that name.
TGT_HOME=$(win_new_home targeted)
TGT_PROCS="$TMP/win-procs-targeted"
{
  win_proc_line 444 "$TGT_HOME"
  printf '%s\n' '555|java.exe -jar C:\\Program Files\\JetBrains\\idea_rt.jar'
  printf '%s\n' '666|java.exe -jar '"$(winp "$TGT_HOME/.corral/corral-ui-all.jar")"
} > "$TGT_PROCS"
: > "$TMP/powershell-killed"; : > "$TMP/powershell.log"
env HOME="$TGT_HOME" PATH="$WIN_STUB:$STUB:$PATH" PS_TABLE="$TGT_PROCS" \
  bash "$SRC/install.sh" --home "$TGT_HOME" --uninstall >"$TMP/targeted-uninstall.log" 2>&1; rctg2=$?
dump_on_fail "$rctg2" "$TMP/targeted-uninstall.log"
check "uninstall targeted: only our daemon pid is stopped; the IDE and corral-ui javas survive" bash -c \
  "[ \"\$(cat '$TMP/powershell-killed')\" = 444 ] && grep -q '^555|' '$TGT_PROCS' && grep -q '^666|' '$TGT_PROCS' && ! grep -q '^444|' '$TGT_PROCS'"
check "uninstall targeted: the query matched on the daemon jar name, never by port or all java" bash -c \
  "grep -q 'Get-CimInstance Win32_Process' '$TMP/powershell.log' && grep -q 'CORRAL_DAEMON_JAR' '$TMP/powershell.log' && ! grep -qi 'Get-Process -Name java' '$TMP/powershell.log' && ! grep -q '8798' '$TMP/powershell.log'"

# (f) the query itself fails: an empty answer is NOT evidence that nothing was running, so neither
#     false claim may appear; the summary says it could not verify.
Q_HOME=$(win_new_home query-fail)
Q_PROCS="$TMP/win-procs-qfail"; win_proc_line 777 "$Q_HOME" > "$Q_PROCS"
: > "$TMP/powershell-killed"; : > "$TMP/powershell.log"
env HOME="$Q_HOME" PATH="$TMP/rm-stub:$WIN_STUB:$STUB:$PATH" PS_TABLE="$Q_PROCS" PS_QUERY_FAIL=1 \
  bash "$SRC/install.sh" --home "$Q_HOME" --uninstall >"$TMP/qfail-uninstall.log" 2>&1; rcq=$?
dump_on_fail "$rcq" "$TMP/qfail-uninstall.log"
check "uninstall query-fail: exits 0" test "$rcq" -eq 0
check "uninstall query-fail: neither 'daemon stopped' nor 'no daemon process was running' is claimed" bash -c \
  "! grep -q 'daemon stopped' '$TMP/qfail-uninstall.log' && ! grep -q 'no daemon process was running' '$TMP/qfail-uninstall.log'"
check "uninstall query-fail: the summary says the stop could not be verified" bash -c \
  "grep -q 'could not verify whether the corral daemon process is still running' '$TMP/qfail-uninstall.log' && [ -e '$Q_HOME/.corral/corral-daemon-all.jar' ]"

# (g) the daemon's command line spells the jar path with FORWARD slashes (an MSYS `java -jar
#     C:/...` start) while the installer passes the win_path spelling with backslashes. A
#     separator-blind match misses it and the summary then claims "no daemon process was running"
#     while the daemon is alive — the false claim this whole path exists to remove. cygpath is
#     stubbed so the installer really does receive a backslash-spelled jar path on POSIX.
FW_STUB="$TMP/fwstub"; mkdir -p "$FW_STUB"
cp "$WIN_STUB/uname" "$WIN_STUB/schtasks" "$WIN_STUB/powershell.exe" "$FW_STUB/"
cat > "$FW_STUB/cygpath" <<'EOF'
#!/bin/sh
p=${2#/}
printf 'C:\\%s\n' "$(printf '%s' "$p" | tr '/' '\\')"
EOF
chmod +x "$FW_STUB/cygpath"
ps_stub "$FW_STUB"
FW_HOME=$(win_new_home fw-slash)
FW_POSIX_JAR="$FW_HOME/.corral/corral-daemon-all.jar"
FW_WIN_JAR="C:$(printf '%s' "$FW_POSIX_JAR" | tr '/' '\\')"
FW_FWD_JAR=${FW_WIN_JAR//\\//}
FW_PROCS="$TMP/win-procs-fwslash"
printf '%s\n' "888|java.exe -jar $FW_FWD_JAR" > "$FW_PROCS"
: > "$TMP/powershell-killed"; : > "$TMP/powershell.log"
env HOME="$FW_HOME" PATH="$FW_STUB:$STUB:$PATH" PS_TABLE="$FW_PROCS" \
  bash "$SRC/install.sh" --home "$FW_HOME" --uninstall >"$TMP/fw-uninstall.log" 2>&1; rcfw=$?
dump_on_fail "$rcfw" "$TMP/fw-uninstall.log"
check "uninstall forward-slash jar path: the daemon is matched and stopped" bash -c \
  "[ '$rcfw' -eq 0 ] && [ \"\$(cat '$TMP/powershell-killed')\" = 888 ] && [ ! -s '$FW_PROCS' ]"
check "uninstall forward-slash jar path: the summary never says no daemon process was running" bash -c \
  "grep '^Removed:' '$TMP/fw-uninstall.log' | grep -qF '(daemon stopped)' && ! grep -q 'no daemon process was running' '$TMP/fw-uninstall.log'"

# (h) the daemon runs as javaw.exe (corral-daemon.bat honours CORRAL_JAVA). A filter on java.exe
#     alone cannot see it, and the summary would again claim nothing was running.
JAVAW_HOME=$(win_new_home javaw)
JAVAW_PROCS="$TMP/win-procs-javaw"
printf '%s\n' "999|javaw.exe -jar $(winp "$JAVAW_HOME/.corral/corral-daemon-all.jar")" > "$JAVAW_PROCS"
: > "$TMP/powershell-killed"; : > "$TMP/powershell.log"
env HOME="$JAVAW_HOME" PATH="$WIN_STUB:$STUB:$PATH" PS_TABLE="$JAVAW_PROCS" \
  bash "$SRC/install.sh" --home "$JAVAW_HOME" --uninstall >"$TMP/javaw-uninstall.log" 2>&1; rcjw=$?
dump_on_fail "$rcjw" "$TMP/javaw-uninstall.log"
check "uninstall javaw: a javaw.exe daemon is matched and stopped" bash -c \
  "[ '$rcjw' -eq 0 ] && [ \"\$(cat '$TMP/powershell-killed')\" = 999 ] && [ ! -s '$JAVAW_PROCS' ]"
check "uninstall javaw: the summary never says no daemon process was running" bash -c \
  "grep '^Removed:' '$TMP/javaw-uninstall.log' | grep -qF '(daemon stopped)' && ! grep -q 'no daemon process was running' '$TMP/javaw-uninstall.log'"

# (h2) row 30 / F1: a daemon running from a jar COPIED OUTSIDE the install root is NOT ours. The
#      old rule matched the jar FILE NAME alone and stopped it — which on a box with one Corral is
#      the operator's live daemon, and is exactly how a `--home <sandbox> --uninstall` (and this
#      suite) killed it. The match is now confined to the install root: this process must be named,
#      left running, and never claimed as stopped.
CP_HOME=$(win_new_home copied-jar)
CP_PROCS="$TMP/win-procs-copied"; printf '%s\n' "4242|java.exe -jar $(winp "$TMP/copied/corral-daemon-all.jar")" > "$CP_PROCS"
: > "$TMP/powershell-killed"; : > "$TMP/powershell.log"
env HOME="$CP_HOME" PATH="$WIN_STUB:$STUB:$PATH" PS_TABLE="$CP_PROCS" \
  bash "$SRC/install.sh" --home "$CP_HOME" --uninstall >"$TMP/copied-uninstall.log" 2>&1; rccp=$?
dump_on_fail "$rccp" "$TMP/copied-uninstall.log"
check "uninstall copied jar OUTSIDE the root: the process is NOT stopped (it belongs to another install root)" bash -c \
  "[ '$rccp' -eq 0 ] && [ ! -s '$TMP/powershell-killed' ] && grep -q '^4242|' '$CP_PROCS'"
check "uninstall copied jar OUTSIDE the root: it says no daemon outside this install root was touched" \
  grep -q 'no daemon outside this install root was touched: PID 4242' "$TMP/copied-uninstall.log"
check "uninstall copied jar OUTSIDE the root: the summary never claims 'daemon stopped'" bash -c \
  "! grep -q 'daemon stopped' '$TMP/copied-uninstall.log' && grep '^Removed:' '$TMP/copied-uninstall.log' | grep -qF 'a daemon outside it was left untouched'"

# (h3) the fallback still exists: a jar COPIED to another directory INSIDE the install root is a
#      daemon of this install (an operator or a test copied it there), so it is matched by name and
#      stopped. This is what "keep the file-name match as a fallback" has to mean — confined.
CPIN_HOME=$(win_new_home copied-in-root)
CPIN_PROCS="$TMP/win-procs-copied-in"; printf '%s\n' "5150|java.exe -jar $(winp "$CPIN_HOME/tmp/corral-daemon-all.jar")" > "$CPIN_PROCS"
: > "$TMP/powershell-killed"; : > "$TMP/powershell.log"
env HOME="$CPIN_HOME" PATH="$WIN_STUB:$STUB:$PATH" PS_TABLE="$CPIN_PROCS" \
  bash "$SRC/install.sh" --home "$CPIN_HOME" --uninstall >"$TMP/copied-in-uninstall.log" 2>&1; rccin=$?
dump_on_fail "$rccin" "$TMP/copied-in-uninstall.log"
check "uninstall copied jar INSIDE the root: the daemon is matched by name and stopped" bash -c \
  "[ '$rccin' -eq 0 ] && [ \"\$(cat '$TMP/powershell-killed')\" = 5150 ] && [ ! -s '$CPIN_PROCS' ]"
check "uninstall copied jar INSIDE the root: the summary claims the verified stop" bash -c \
  "grep '^Removed:' '$TMP/copied-in-uninstall.log' | grep -qF '(daemon stopped)' && ! grep -q 'no daemon process was running' '$TMP/copied-in-uninstall.log'"

# (h4) row 30 finding 1: the advertised cross-root guard must be the guard that RUNS. The stub
#      HARD-REFUSES any Stop-Process that arrives without CORRAL_INSTALL_ROOT, so this row fails if
#      install.sh ever drops the variable from the stop call — the refusal is exercised by a real
#      installer uninstall, not only by the hand-written self-test at the end of this file.
WIRED_HOME=$(win_new_home wired-guard)
WIRED_PROCS="$TMP/win-procs-wired"; win_proc_line 6161 "$WIRED_HOME" > "$WIRED_PROCS"
# $TMP/powershell-escapes is NOT reset by these rows: it accumulates every refusal the whole suite
# makes, so the closing check ("no row ever asked to stop a daemon outside its sandbox") keeps its
# full meaning.
: > "$TMP/powershell-killed"; : > "$TMP/powershell.log"
env HOME="$WIRED_HOME" PATH="$WIN_STUB:$STUB:$PATH" PS_TABLE="$WIRED_PROCS" \
  bash "$SRC/install.sh" --home "$WIRED_HOME" --uninstall >"$TMP/wired-uninstall.log" 2>&1; rcwired=$?
dump_on_fail "$rcwired" "$TMP/wired-uninstall.log"
check "daemon guard: a REAL uninstall's stop call passes CORRAL_INSTALL_ROOT (a rootless stop is refused, not performed)" bash -c \
  "[ '$rcwired' -eq 0 ] && [ \"\$(cat '$TMP/powershell-killed')\" = 6161 ] && [ ! -s '$TMP/powershell-escapes' ]"
check "daemon guard: the stop invocation itself carried the install root, not '<unset>'" bash -c \
  "grep -q '^stop root=.' '$TMP/powershell.log' && ! grep -q '^stop root=<unset>' '$TMP/powershell.log'"

# (h5) row 30 finding 2: the in-root decision is about the JAR ARGUMENT, not the whole command line.
#      This process's jar is OUTSIDE the root while a -D flag carries a path UNDER the root: the old
#      test ("the command line contains <root>/") tags it "ours" and kills the wrong daemon — the
#      jar argument is the only thing that says otherwise. It must be tagged out, never asked about,
#      named as left running, and never claimed stopped.
DJ_HOME=$(win_new_home nonjar-token)
DJ_PROCS="$TMP/win-procs-nonjar"
printf '%s\n' "7171|java.exe -Dcorral.install=$(winp "$DJ_HOME")/share -jar $(winp "$TMP/elsewhere/corral-daemon-all.jar")" > "$DJ_PROCS"
: > "$TMP/powershell-killed"; : > "$TMP/powershell.log"
env HOME="$DJ_HOME" PATH="$WIN_STUB:$STUB:$PATH" PS_TABLE="$DJ_PROCS" \
  bash "$SRC/install.sh" --home "$DJ_HOME" --uninstall >"$TMP/nonjar-uninstall.log" 2>&1; rcdj=$?
dump_on_fail "$rcdj" "$TMP/nonjar-uninstall.log"
check "uninstall jar argument only: a root under a NON-jar token (-Dfoo=<root>/x) does NOT make the daemon ours" bash -c \
  "[ '$rcdj' -eq 0 ] && [ ! -s '$TMP/powershell-killed' ] && ! grep -q 'Stop-Process -Id 7171' '$TMP/powershell.log' && grep -q '^7171|' '$DJ_PROCS'"
check "uninstall jar argument only: the query asked for the jar-argument decision, not a whole-line substring" bash -c \
  "grep -q '^query mode=jar' '$TMP/powershell.log' && ! grep -q '^query mode=whole-line' '$TMP/powershell.log'"
check "uninstall jar argument only: that daemon is named as left running, never claimed stopped" bash -c \
  "grep -q 'no daemon outside this install root was touched: PID 7171' '$TMP/nonjar-uninstall.log' && ! grep -q 'daemon stopped' '$TMP/nonjar-uninstall.log'"

# (h6) a daemon started with a RELATIVE jar (cwd inside the root) cannot be proved ours: it is tagged
#      unresolved, named, left running — and the NOTE must not claim it belongs to another install
#      root, which the code never established (review minor 3).
REL_HOME=$(win_new_home relative-jar)
REL_PROCS="$TMP/win-procs-relative"; printf '%s\n' "8181|java.exe -jar corral-daemon-all.jar" > "$REL_PROCS"
: > "$TMP/powershell-killed"; : > "$TMP/powershell.log"
env HOME="$REL_HOME" PATH="$WIN_STUB:$STUB:$PATH" PS_TABLE="$REL_PROCS" \
  bash "$SRC/install.sh" --home "$REL_HOME" --uninstall >"$TMP/relative-uninstall.log" 2>&1; rcrel=$?
dump_on_fail "$rcrel" "$TMP/relative-uninstall.log"
check "uninstall relative jar: the daemon is left running (its root cannot be established, so it is not killed)" bash -c \
  "[ '$rcrel' -eq 0 ] && [ ! -s '$TMP/powershell-killed' ] && grep -q '^8181|' '$REL_PROCS'"
check "uninstall relative jar: the NOTE says the jar could not be resolved, NOT that it belongs to another root" bash -c \
  "grep -q 'could not be resolved: PID 8181' '$TMP/relative-uninstall.log' && ! grep -q 'belongs to another install' '$TMP/relative-uninstall.log' && ! grep -q 'daemon stopped' '$TMP/relative-uninstall.log'"

# (h7) an in-root daemon (stopped) AND a daemon outside the root (left) in the same uninstall: the
#      summary line itself must name the one left running, not leave that to the NOTE (minor 4).
BOTH_HOME=$(win_new_home both-daemons)
BOTH_PROCS="$TMP/win-procs-both"
{ win_proc_line 9001 "$BOTH_HOME"; printf '%s\n' "9002|java.exe -jar $(winp "$TMP/elsewhere/corral-daemon-all.jar")"; } > "$BOTH_PROCS"
: > "$TMP/powershell-killed"; : > "$TMP/powershell.log"
env HOME="$BOTH_HOME" PATH="$WIN_STUB:$STUB:$PATH" PS_TABLE="$BOTH_PROCS" \
  bash "$SRC/install.sh" --home "$BOTH_HOME" --uninstall >"$TMP/both-uninstall.log" 2>&1; rcboth=$?
dump_on_fail "$rcboth" "$TMP/both-uninstall.log"
check "uninstall in-root + outside together: only the in-root daemon is stopped" bash -c \
  "[ '$rcboth' -eq 0 ] && [ \"\$(cat '$TMP/powershell-killed')\" = 9001 ] && grep -q '^9002|' '$BOTH_PROCS' && ! grep -q '^9001|' '$BOTH_PROCS'"
check "uninstall in-root + outside together: the summary line NAMES the daemon left running" bash -c \
  "line=\$(grep '^Removed:' '$TMP/both-uninstall.log'); printf '%s' \"\$line\" | grep -qF '(daemon stopped; another daemon process was left running: PID 9002)'"

# (i) a re-query fails transiently right after the kill, then a later poll succeeds and shows the
#     daemon gone. The flag must be CLEARED by that success, or the summary keeps saying "could not
#     verify" after it has observed the answer.
TR_HOME=$(win_new_home transient)
TR_PROCS="$TMP/win-procs-transient"; win_proc_line 1234 "$TR_HOME" > "$TR_PROCS"
: > "$TMP/powershell-killed"; : > "$TMP/powershell.log"; : > "$TMP/powershell-queries"
env HOME="$TR_HOME" PATH="$WIN_STUB:$STUB:$PATH" PS_TABLE="$TR_PROCS" PS_QUERY_FAIL_AT=2 \
  bash "$SRC/install.sh" --home "$TR_HOME" --uninstall >"$TMP/transient-uninstall.log" 2>&1; rctr=$?
dump_on_fail "$rctr" "$TMP/transient-uninstall.log"
check "uninstall transient query failure: the daemon is still stopped" bash -c \
  "[ '$rctr' -eq 0 ] && [ \"\$(cat '$TMP/powershell-killed')\" = 1234 ] && [ ! -s '$TR_PROCS' ]"
check "uninstall transient query failure: a later successful poll reports the daemon stopped, not 'could not verify'" bash -c \
  "grep '^Removed:' '$TMP/transient-uninstall.log' | grep -qF 'Scheduled Task CorralDaemon (daemon stopped)' && ! grep -q 'could not verify' '$TMP/transient-uninstall.log'"

# (j) no PowerShell at all: the daemon cannot be identified, so neither "daemon stopped" nor "no
#     daemon process was running" may appear, and the uninstall still succeeds. The restricted PATH
#     holds only the tools install.sh needs (no powershell.exe/powershell/pwsh anywhere on it).
NOP_HOME=$(win_new_home no-powershell)
NOP_STUB="$TMP/nopsstub"; mkdir -p "$NOP_STUB"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$NOP_STUB/uname"
chmod +x "$NOP_STUB/uname"
env HOME="$NOP_HOME" PATH="$NOP_STUB:$CORETOOLS" "$BASH_BIN" \
  "$SRC/install.sh" --home "$NOP_HOME" --uninstall >"$TMP/nops-uninstall.log" 2>&1; rcnp=$?
dump_on_fail "$rcnp" "$TMP/nops-uninstall.log"
check "uninstall no-powershell: exits 0" test "$rcnp" -eq 0
check "uninstall no-powershell: claims neither 'daemon stopped' nor 'no daemon process was running'" bash -c \
  "! grep -q 'daemon stopped' '$TMP/nops-uninstall.log' && ! grep -q 'no daemon process was running' '$TMP/nops-uninstall.log'"
check "uninstall no-powershell: says the daemon process could not be identified" bash -c \
  "grep -q 'PowerShell was not found, so the corral daemon process could not be identified' '$TMP/nops-uninstall.log'"
# minor 7: the install-root rendering (win_path | tr) is only needed when there IS a PowerShell to
# ask. This row's PATH has neither cygpath nor tr, so a lazy render leaves no shell error behind.
check "uninstall no-powershell: does not shell out to win_path/tr for a root it never uses (minor 7)" bash -c \
  "! grep -q 'command not found' '$TMP/nops-uninstall.log'"

# ===== row 30 / F1: the suite can never reach the real Windows tooling =====
# The defect: only TWO stub dirs carried a powershell.exe, so every other Windows run resolved
# C:\Windows\System32\WindowsPowerShell\v1.0\powershell.exe, install.sh's uninstall path ran for
# real, and the operator's live CorralDaemon was killed — while the suite printed green. The stub
# now exists in every stub dir (ps_stub) and in $STUB, and this block is the assertion that keeps it
# true: a stub dir added later without a copy fails here instead of silently reaching the host.
# A "stub dir" here is a dir that can boot the installer's Windows branch (`uname`), drive its task
# stub (`schtasks`) or make win_path render a Windows path (`cygpath`) — the three ways a row can
# reach the daemon-stop path. NOP_STUB is excluded on purpose (that row is DEFINED by having no
# PowerShell, and its PATH excludes $STUB). Dirs that carry only unrelated tools ($TMP/rm-stub, the
# decoy adb dirs) are not on that path; the $STUB backstop still sits second on every row's PATH.
ps_audit_dirs=$(find "$TMP" -maxdepth 2 -type f \( -name uname -o -name schtasks -o -name cygpath \) \
  -exec dirname {} \; | sort -u | grep -vxF "$NOP_STUB")
check "windows stubs: the audit found the suite's stub dirs (it cannot pass vacuously)" \
  test "$(printf '%s\n' "$ps_audit_dirs" | grep -c .)" -ge 15
ps_missing=$(printf '%s\n' "$ps_audit_dirs" | while IFS= read -r d; do
  [ -n "$d" ] && [ -x "$d/powershell.exe" ] || printf '%s ' "$d"
done)
check "windows stubs: EVERY stub dir carries its own powershell.exe (F1)" test -z "$ps_missing"
ps_host=$(printf '%s\n' "$ps_audit_dirs" | while IFS= read -r d; do
  [ -n "$d" ] || continue
  r=$(env PATH="$d:$STUB:$PATH" bash -c 'command -v powershell.exe' 2>/dev/null)
  case "$r" in "$TMP"/*) ;; *) printf '%s->%s ' "$d" "${r:-none}";; esac
done)
check "windows stubs: PATH resolution in EVERY stub dir lands on the suite's stub, never the host's (F1)" \
  test -z "$ps_host"
# Task 5 app registration calls reg.exe on every non-sandbox Windows install. The same F1 rule
# applies: a stub dir that resolves the host's C:\Windows\System32\reg.exe would write the operator's
# real HKCU Uninstall key. $STUB carries the backstop copy from the first install; this asserts no
# stub dir's PATH can reach the host binary.
reg_host=$(printf '%s\n' "$ps_audit_dirs" | while IFS= read -r d; do
  [ -n "$d" ] || continue
  r=$(env PATH="$d:$STUB:$PATH" bash -c 'command -v reg.exe' 2>/dev/null)
  case "$r" in "$TMP"/*) ;; *) printf '%s->%s ' "$d" "${r:-none}";; esac
done)
check "windows stubs: PATH resolution of reg.exe in EVERY stub dir lands on the suite's stub, never the host's (F1)" \
  test -z "$reg_host"

# The suite's own guard, proved rather than hoped for: the stub REFUSES a stop that carries no
# CORRAL_INSTALL_ROOT at all, or a pid whose JAR (not whose command line) is outside the install
# root it was given, and records the refusal. A guard that never fires and one that forbids
# everything are both failures, so the same pid is then stopped from inside the root. The real
# installer path for the first refusal is row (h4) above; this is the direct unit test.
GUARD_TABLE="$TMP/guard-procs"; GUARD_HOME="$TMP/home-guard"; GUARD_ELSE="$TMP/guard-elsewhere"
printf '%s\n' "31337|java.exe -jar $(winp "$GUARD_ELSE/.corral/corral-daemon-all.jar")" > "$GUARD_TABLE"
# ... and a stop with NO root at all is refused too: that is the wiring row (h4) turns into an
# installer-level assertion, so if install.sh ever drops CORRAL_INSTALL_ROOT from the stop call the
# suite fails rather than killing whatever the query matched.
: > "$TMP/guard-killed"; : > "$TMP/guard-escapes"
env PS_TABLE="$GUARD_TABLE" PS_LOG="$TMP/guard.log" PS_KILLED="$TMP/guard-killed" \
  PS_ESCAPES="$TMP/guard-escapes" CORRAL_INSTALL_ROOT= \
  "$TMP/powershell-stub.sh" -NoProfile -NonInteractive -Command "Stop-Process -Id 31337 -Force" >/dev/null 2>&1
check "daemon guard: a stop that carries NO install root is refused, not performed" bash -c \
  "[ ! -s '$TMP/guard-killed' ] && grep -q 'no CORRAL_INSTALL_ROOT' '$TMP/guard-escapes' && grep -q '^31337|' '$GUARD_TABLE'"
: > "$TMP/guard-killed"; : > "$TMP/guard-escapes"
env PS_TABLE="$GUARD_TABLE" PS_LOG="$TMP/guard.log" PS_KILLED="$TMP/guard-killed" \
  PS_ESCAPES="$TMP/guard-escapes" CORRAL_INSTALL_ROOT="$(winp "$GUARD_HOME")" \
  "$TMP/powershell-stub.sh" -NoProfile -NonInteractive -Command "Stop-Process -Id 31337 -Force" >/dev/null 2>&1
check "daemon guard: a pid whose jar is OUTSIDE the install root is refused, not killed" bash -c \
  "[ ! -s '$TMP/guard-killed' ] && grep -q 'not under the install root' '$TMP/guard-escapes' && grep -q '^31337|' '$GUARD_TABLE'"
: > "$TMP/guard-killed"; : > "$TMP/guard-escapes"
env PS_TABLE="$GUARD_TABLE" PS_LOG="$TMP/guard.log" PS_KILLED="$TMP/guard-killed" \
  PS_ESCAPES="$TMP/guard-escapes" CORRAL_INSTALL_ROOT="$(winp "$GUARD_ELSE")" \
  "$TMP/powershell-stub.sh" -NoProfile -NonInteractive -Command "Stop-Process -Id 31337 -Force" >/dev/null 2>&1
check "daemon guard: the same pid INSIDE the root is still stopped (not a blanket refusal)" bash -c \
  "[ \"\$(cat '$TMP/guard-killed')\" = 31337 ] && [ ! -s '$TMP/guard-escapes' ] && [ ! -s '$GUARD_TABLE' ]"
check "daemon guard: no row ever asked to stop a daemon outside its sandbox" test ! -s "$TMP/powershell-escapes"

# ===== ROW 109: installer profiles and the interactive `corral install` front end ================
profile_home() { # profile_home <dir>: fresh sandbox home with an SDK adb and an rc file
  local h="$1"
  rm -rf "$h"
  mkdir -p "$h/Android/Sdk/platform-tools" "$h/bin"
  : > "$h/.bashrc"
  printf '%s\n' '#!/bin/sh' 'echo "profile-sdk-adb $@"' > "$h/Android/Sdk/platform-tools/adb"
  chmod +x "$h/Android/Sdk/platform-tools/adb"
}
profile_absent_agent_extras() { # profile_absent_agent_extras <home> <log>
  local h="$1" log="$2"
  [ ! -e "$h/.corral/corral-ui-all.jar" ] && [ ! -e "$h/bin/corral-ui" ] && \
    [ ! -e "$h/.local/share/applications/corral-ui.desktop" ] && \
    [ ! -e "$h/.config/corral/daemon.env" ] && \
    [ ! -e "$h/.config/systemd/user/corral.service" ]
}
profile_absent_monitor_extras() { # profile_absent_monitor_extras <home>: monitor installs console only
  local h="$1"
  [ -e "$h/.corral/corral-ui-all.jar" ] && \
    [ ! -e "$h/.corral/corral-daemon-all.jar" ] && \
    [ ! -e "$h/bin/corral" ] && [ ! -e "$h/bin/adb" ] && \
    [ ! -e "$h/.local/share/applications/corral-ui.desktop" ] && \
    [ ! -e "$h/.local/share/icons/corral.png" ] && \
    [ ! -e "$h/.local/share/icons/corral.png.sha" ] && \
    [ ! -e "$h/.gradle/init.d/corral-gate.gradle.kts" ] && \
    [ ! -e "$h/.config/corral/gradle-tasks" ] && [ ! -e "$h/.config/corral/rules" ] && \
    [ ! -e "$h/.config/corral/url" ] && [ ! -e "$h/.config/corral/access" ] && \
    [ ! -e "$h/.config/corral/daemon.env" ] && \
    [ ! -e "$h/.config/systemd/user/corral.service" ] && \
    [ ! -e "$h/.agents" ] && [ ! -e "$h/.claude" ] && \
    [ ! -s "$h/.bashrc" ]
}

# A3: --profile both explicit flag produces today's full host artifact set.
PB_HOME="$TMP/home-profile-both"; profile_home "$PB_HOME"
env HOME="$PB_HOME" PATH="$STUB:$PATH" CORRAL_UI_JAR="$UI_JAR" bash "$SRC/install.sh" \
  --profile both --java "$FAKE_JAVA" --adb "$PB_HOME/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$PB_HOME" --ui >"$TMP/profile-both1.log" 2>&1; rc_pb1=$?
dump_on_fail "$rc_pb1" "$TMP/profile-both1.log"
check "109 both: --profile both exits 0 and installs the full host matrix" bash -c \
  "[ '$rc_pb1' -eq 0 ] && [ -f '$PB_HOME/.corral/corral-daemon-all.jar' ] && [ -f '$PB_HOME/.corral/corral-ui-all.jar' ] && [ -x '$PB_HOME/bin/corral' ] && [ -x '$PB_HOME/bin/adb' ] && [ -x '$PB_HOME/bin/corral-ui' ] && [ -f '$PB_HOME/.local/share/applications/corral-ui.desktop' ] && [ -f '$PB_HOME/.local/share/icons/corral.png' ] && [ -f '$PB_HOME/.gradle/init.d/corral-gate.gradle.kts' ] && [ -f '$PB_HOME/.config/corral/rules' ] && [ -f '$PB_HOME/.config/corral/access' ] && [ -f '$PB_HOME/.config/corral/daemon.env' ] && [ -f '$PB_HOME/.config/systemd/user/corral.service' ] && cmp -s '$SKILL_SRC' '$PB_HOME/.agents/skills/corral/SKILL.md'"
check "109 both: access file carries both tokens and the record is absent" bash -c \
  "grep -Eq '^CORRAL_RULE_TOKEN=[A-Za-z0-9_-]{43}\$' '$PB_HOME/.config/corral/access' && grep -Eq '^CORRAL_MONITOR_TOKEN=[A-Za-z0-9_-]{43}\$' '$PB_HOME/.config/corral/access' && [ ! -e '$PB_HOME/.config/corral/url' ]"
pb_rule_before=$(sed -n 's/^CORRAL_RULE_TOKEN=//p' "$PB_HOME/.config/corral/access")
pb_mon_before=$(sed -n 's/^CORRAL_MONITOR_TOKEN=//p' "$PB_HOME/.config/corral/access")
env HOME="$PB_HOME" PATH="$STUB:$PATH" CORRAL_UI_JAR="$UI_JAR" bash "$SRC/install.sh" \
  --profile both --java "$FAKE_JAVA" --adb "$PB_HOME/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$PB_HOME" --ui >"$TMP/profile-both2.log" 2>&1; rc_pb2=$?
dump_on_fail "$rc_pb2" "$TMP/profile-both2.log"
check "109 both: re-run is idempotent (rc 0, tokens unchanged, exports once)" bash -c \
  "[ '$rc_pb2' -eq 0 ] && [ '$pb_rule_before' = \"\$(sed -n 's/^CORRAL_RULE_TOKEN=//p' '$PB_HOME/.config/corral/access')\" ] && [ '$pb_mon_before' = \"\$(sed -n 's/^CORRAL_MONITOR_TOKEN=//p' '$PB_HOME/.config/corral/access')\" ] && [ \"\$(grep -c '^export PATH=' '$PB_HOME/.bashrc')\" -eq 1 ] && grep -qF 'Refreshed the corral agent skill' '$TMP/profile-both2.log'"

# A1 (+ adopted answer): --profile agent produces the device-host artifacts plus the corral skill.
PA_HOME="$TMP/home-profile-agent"; profile_home "$PA_HOME"
PA_RULE1=$(printf 'A%.0s' $(seq 1 43))
PA_RULE2=$(printf 'B%.0s' $(seq 1 43))
env HOME="$PA_HOME" PATH="$STUB:$PATH" CORRAL_INSTALL_RULE_TOKEN="$PA_RULE1" bash "$SRC/install.sh" \
  --profile agent --java "$FAKE_JAVA" --adb "$PA_HOME/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$PA_HOME" --url "http://corral-lab:8798" >"$TMP/profile-agent1.log" 2>&1; rc_pa1=$?
dump_on_fail "$rc_pa1" "$TMP/profile-agent1.log"
check "109 agent: --profile agent exits 0 and installs the device-host matrix + skill" bash -c \
  "[ '$rc_pa1' -eq 0 ] && [ -x '$PA_HOME/bin/corral' ] && [ -x '$PA_HOME/bin/adb' ] && [ -f '$PA_HOME/.corral/corral-daemon-all.jar' ] && [ -f '$PA_HOME/.gradle/init.d/corral-gate.gradle.kts' ] && [ -f '$PA_HOME/.config/corral/gradle-tasks' ] && [ -f '$PA_HOME/.config/corral/rules' ] && [ -f '$PA_HOME/.config/corral/url' ] && [ -f '$PA_HOME/.agents/skills/corral/SKILL.md' ] && [ -f '$PA_HOME/.agents/skills/corral/SKILL.md.sha' ] && cmp -s '$SKILL_SRC' '$PA_HOME/.agents/skills/corral/SKILL.md'"
check "109 agent: the record is the two-key file and rc exports are present" bash -c \
  "printf 'CORRAL_URL=http://corral-lab:8798\nADB_SERVER_SOCKET=tcp:corral-lab:5037\n' | cmp -s - '$PA_HOME/.config/corral/url' && grep -qx 'export CORRAL_URL=\"http://corral-lab:8798\"' '$PA_HOME/.bashrc' && grep -qx 'export ADB_SERVER_SOCKET=\"tcp:corral-lab:5037\"' '$PA_HOME/.bashrc'"
check "109 agent: no console, unit or daemon.env on the agent profile" profile_absent_agent_extras "$PA_HOME" "$TMP/profile-agent1.log"
check "109 agent: supplied rule token creates CFG/access (0600 where POSIX modes apply) with only that line" bash -c \
  "[ -f '$PA_HOME/.config/corral/access' ] && [ \"\$(cat '$PA_HOME/.config/corral/access')\" = 'CORRAL_RULE_TOKEN=$PA_RULE1' ] && ! grep -q 'CORRAL_MONITOR_TOKEN' '$PA_HOME/.config/corral/access' && { [ \"\${OS:-}\" = 'Windows_NT' ] || [ \"\$(stat -c '%a' '$PA_HOME/.config/corral/access' 2>/dev/null)\" = '600' ]; }"
env HOME="$PA_HOME" PATH="$STUB:$PATH" CORRAL_INSTALL_RULE_TOKEN="$PA_RULE2" bash "$SRC/install.sh" \
  --profile agent --java "$FAKE_JAVA" --adb "$PA_HOME/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$PA_HOME" --url "http://corral-lab:8798" >"$TMP/profile-agent2.log" 2>&1; rc_pa2=$?
dump_on_fail "$rc_pa2" "$TMP/profile-agent2.log"
check "109 agent: re-run with a different supplied token replaces the access line (not silently ignored)" bash -c \
  "[ '$rc_pa2' -eq 0 ] && [ \"\$(cat '$PA_HOME/.config/corral/access')\" = 'CORRAL_RULE_TOKEN=$PA_RULE2' ] && grep -qF 'CORRAL_RULE_TOKEN replaced with the supplied token' '$TMP/profile-agent2.log' && ! grep -q '$PA_RULE2' '$TMP/profile-agent2.log' && [ \"\$(grep -c '^export CORRAL_URL=' '$PA_HOME/.bashrc')\" -eq 1 ] && [ \"\$(grep -c '^export ADB_SERVER_SOCKET=' '$PA_HOME/.bashrc')\" -eq 1 ] && grep -qF 'Refreshed the corral agent skill' '$TMP/profile-agent2.log'"
env HOME="$PA_HOME" PATH="$STUB:$PATH" CORRAL_INSTALL_RULE_TOKEN="$PA_RULE2" bash "$SRC/install.sh" \
  --profile agent --java "$FAKE_JAVA" --adb "$PA_HOME/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$PA_HOME" --url "http://corral-lab:8798" >"$TMP/profile-agent3.log" 2>&1; rc_pa3=$?
dump_on_fail "$rc_pa3" "$TMP/profile-agent3.log"
check "109 agent: re-run with the same supplied token is idempotent (rc 0, line unchanged)" bash -c \
  "[ '$rc_pa3' -eq 0 ] && [ \"\$(cat '$PA_HOME/.config/corral/access')\" = 'CORRAL_RULE_TOKEN=$PA_RULE2' ] && grep -qF 'already has the supplied CORRAL_RULE_TOKEN; left unchanged' '$TMP/profile-agent3.log'"
env HOME="$PA_HOME" PATH="$STUB:$PATH" CORRAL_INSTALL_RULE_TOKEN="truncated" bash "$SRC/install.sh" \
  --profile agent --java "$FAKE_JAVA" --adb "$PA_HOME/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$PA_HOME" --url "http://corral-lab:8798" >"$TMP/profile-agent4.log" 2>&1; rc_pa4=$?
check "109 agent: malformed CORRAL_INSTALL_RULE_TOKEN exits non-zero and never replaces the stored token" bash -c \
  "[ '$rc_pa4' -ne 0 ] && [ \"\$(cat '$PA_HOME/.config/corral/access')\" = 'CORRAL_RULE_TOKEN=$PA_RULE2' ] && grep -qF '43-character base64url token' '$TMP/profile-agent4.log' && ! grep -q 'replaced with the supplied token' '$TMP/profile-agent4.log'"

# A9 (agent scope): agent install lays the corral skill, its sidecar and the Claude Code link;
# --uninstall --profile agent removes them (same ownership checks as the host uninstall) while a
# coexisting console install's artifacts are left untouched.
PA_UN_HOME="$TMP/home-profile-agent-uninstall"; profile_home "$PA_UN_HOME"
mkdir -p "$PA_UN_HOME/.corral" "$PA_UN_HOME/.local/share/applications" "$PA_UN_HOME/.config/corral"
printf 'CONSOLE-JAR\n' > "$PA_UN_HOME/.corral/corral-ui-all.jar"
printf 'CONSOLE-SHIM\n' > "$PA_UN_HOME/bin/corral-ui"
printf 'LAUNCHER\n' > "$PA_UN_HOME/.local/share/applications/corral-ui.desktop"
printf 'UI-CONF\n' > "$PA_UN_HOME/.config/corral/ui.conf"
env HOME="$PA_UN_HOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" \
  --profile agent --java "$FAKE_JAVA" --adb "$PA_UN_HOME/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$PA_UN_HOME" --url "http://corral-lab:8798" \
  >"$TMP/profile-agent-un1.log" 2>&1; rc_pau1=$?
dump_on_fail "$rc_pau1" "$TMP/profile-agent-un1.log"
check "109 A9 agent uninstall: agent install lays down the skill, sidecar and Claude Code link" bash -c \
  "[ '$rc_pau1' -eq 0 ] && [ -f '$PA_UN_HOME/.agents/skills/corral/SKILL.md' ] && [ -f '$PA_UN_HOME/.agents/skills/corral/SKILL.md.sha' ] && cmp -s '$SKILL_SRC' '$PA_UN_HOME/.agents/skills/corral/SKILL.md' && [ -L '$PA_UN_HOME/.claude/skills/corral' ]"
env HOME="$PA_UN_HOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" \
  --profile agent --home "$PA_UN_HOME" --uninstall >"$TMP/profile-agent-un2.log" 2>&1; rc_pau2=$?
dump_on_fail "$rc_pau2" "$TMP/profile-agent-un2.log"
check "109 A9 agent uninstall: removes the skill, sidecar, Claude link and agent artifacts" bash -c \
  "[ '$rc_pau2' -eq 0 ] && [ ! -e '$PA_UN_HOME/.agents/skills/corral/SKILL.md' ] && [ ! -e '$PA_UN_HOME/.agents/skills/corral/SKILL.md.sha' ] && [ ! -e '$PA_UN_HOME/.claude/skills/corral' ] && [ ! -e '$PA_UN_HOME/.agents' ] && [ ! -e '$PA_UN_HOME/bin/corral' ] && [ ! -e '$PA_UN_HOME/.config/corral/url' ] && [ ! -e '$PA_UN_HOME/.corral/corral-daemon-all.jar' ]"
check "109 A9 agent uninstall: summary names the removed skill and Claude link" bash -c \
  "grep '^Removed:' '$TMP/profile-agent-un2.log' | grep -q 'agent skill' && grep '^Removed:' '$TMP/profile-agent-un2.log' | grep -q 'Claude Code skill symlink'"
check "109 A9 agent uninstall: coexisting console artifacts are left untouched" bash -c \
  "[ \"\$(cat '$PA_UN_HOME/.corral/corral-ui-all.jar')\" = 'CONSOLE-JAR' ] && [ \"\$(cat '$PA_UN_HOME/bin/corral-ui')\" = 'CONSOLE-SHIM' ] && [ \"\$(cat '$PA_UN_HOME/.local/share/applications/corral-ui.desktop')\" = 'LAUNCHER' ] && [ \"\$(cat '$PA_UN_HOME/.config/corral/ui.conf')\" = 'UI-CONF' ]"
env HOME="$PA_UN_HOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" \
  --profile agent --home "$PA_UN_HOME" --uninstall >"$TMP/profile-agent-un3.log" 2>&1; rc_pau3=$?
dump_on_fail "$rc_pau3" "$TMP/profile-agent-un3.log"
check "109 A9 agent uninstall: a re-run is a clean no-op" bash -c \
  "[ '$rc_pau3' -eq 0 ] && grep -q '^Removed: nothing' '$TMP/profile-agent-un3.log'"

# A2: --profile monitor installs only the console artifacts, POSIX and Windows patterns.
PM_HOME="$TMP/home-profile-monitor"; profile_home "$PM_HOME"
env HOME="$PM_HOME" PATH="$STUB:$PATH" CORRAL_UI_JAR="$UI_JAR" bash "$SRC/install.sh" \
  --profile monitor --java "$FAKE_JAVA" --jar "$JAR" --home "$PM_HOME" --ui \
  >"$TMP/profile-monitor1.log" 2>&1; rc_pm1=$?
dump_on_fail "$rc_pm1" "$TMP/profile-monitor1.log"
check "109 monitor: --profile monitor exits 0 and installs the console matrix only" bash -c \
  "[ '$rc_pm1' -eq 0 ] && [ -x '$PM_HOME/bin/corral-ui' ] && [ ! -e '$PM_HOME/.local/share/applications/corral-ui.desktop' ] && [ ! -e '$PM_HOME/.local/share/icons/corral.png' ] && [ ! -e '$PM_HOME/.local/share/icons/corral.png.sha' ] && ! grep -q '@CORRAL_JAVA@' '$PM_HOME/bin/corral-ui' && ! grep -q 'desktop launcher' '$TMP/profile-monitor1.log'"
check "109 monitor: absence matrix (no daemon/CLI/gate/record/access/skill/unit)" profile_absent_monitor_extras "$PM_HOME"
# Review 63 P1/P2 + review 64 C1: a monitor upgrade removes a stale launcher only when its Exec= is
# our corral-ui, removes the app-grid icon only while its hash still equals the .sha sidecar
# (after the launcher cleanup), leaves foreign launcher/icon alone, and installs no new icon/sidecar.
PM_UP="$TMP/home-profile-monitor-upgrade"; profile_home "$PM_UP"
mkdir -p "$PM_UP/.local/share/applications" "$PM_UP/.local/share/icons"
printf '[Desktop Entry]\nType=Application\nName=Corral\nExec="%s"\nIcon=%s\nTerminal=false\n' \
  "$PM_UP/bin/corral-ui" "$PM_UP/.local/share/icons/corral.png" \
  > "$PM_UP/.local/share/applications/corral-ui.desktop"
printf 'ours-stale-icon\n' > "$PM_UP/.local/share/icons/corral.png"
sha256sum "$PM_UP/.local/share/icons/corral.png" | cut -d' ' -f1 > "$PM_UP/.local/share/icons/corral.png.sha"
env HOME="$PM_UP" PATH="$STUB:$PATH" CORRAL_UI_JAR="$UI_JAR" bash "$SRC/install.sh" \
  --profile monitor --java "$FAKE_JAVA" --jar "$JAR" --home "$PM_UP" --ui \
  >"$TMP/profile-monitor-upgrade.log" 2>&1; rc_pmup=$?
dump_on_fail "$rc_pmup" "$TMP/profile-monitor-upgrade.log"
check "63 P1: monitor install removes a stale corral-ui.desktop whose Exec= is our corral-ui" bash -c \
  "[ '$rc_pmup' -eq 0 ] && [ ! -e '$PM_UP/.local/share/applications/corral-ui.desktop' ] && grep -qF 'removed stale corral-ui.desktop' '$TMP/profile-monitor-upgrade.log'"
check "63 P2: monitor install writes no corral.png icon or .sha sidecar" bash -c \
  "[ ! -e '$PM_UP/.local/share/icons/corral.png' ] && [ ! -e '$PM_UP/.local/share/icons/corral.png.sha' ]"
check "64 C1: monitor install removes an ours icon (hash == .sha sidecar) after the launcher cleanup" bash -c '
  log=$1
  launcher=$(grep -nF "removed stale corral-ui.desktop" "$log" | head -1 | cut -d: -f1)
  icon=$(grep -nF "removed stale corral.png icon" "$log" | head -1 | cut -d: -f1)
  [ -n "$launcher" ] && [ -n "$icon" ] && [ "$launcher" -lt "$icon" ]
' _ "$TMP/profile-monitor-upgrade.log"

PM_UPF="$TMP/home-profile-monitor-foreign"; profile_home "$PM_UPF"
mkdir -p "$PM_UPF/.local/share/applications" "$PM_UPF/.local/share/icons"
printf '[Desktop Entry]\nType=Application\nName=Other App\nExec="/opt/other-app/bin/corral-ui" %%U\n' \
  > "$PM_UPF/.local/share/applications/corral-ui.desktop"
cp "$PM_UPF/.local/share/applications/corral-ui.desktop" "$TMP/foreign-launcher.before"
printf 'user-replaced-icon\n' > "$PM_UPF/.local/share/icons/corral.png"
printf '0000000000000000000000000000000000000000000000000000000000000000\n' \
  > "$PM_UPF/.local/share/icons/corral.png.sha"
cp "$PM_UPF/.local/share/icons/corral.png" "$TMP/foreign-icon.before"
env HOME="$PM_UPF" PATH="$STUB:$PATH" CORRAL_UI_JAR="$UI_JAR" bash "$SRC/install.sh" \
  --profile monitor --java "$FAKE_JAVA" --jar "$JAR" --home "$PM_UPF" --ui \
  >"$TMP/profile-monitor-foreign.log" 2>&1; rc_pmuf=$?
dump_on_fail "$rc_pmuf" "$TMP/profile-monitor-foreign.log"
check "63 P1: monitor install leaves a foreign-Exec corral-ui.desktop untouched" bash -c \
  "[ '$rc_pmuf' -eq 0 ] && cmp -s '$TMP/foreign-launcher.before' '$PM_UPF/.local/share/applications/corral-ui.desktop' && ! grep -qF 'removed stale corral-ui.desktop' '$TMP/profile-monitor-foreign.log'"
check "64 C1: monitor install keeps a foreign icon whose hash differs from its .sha sidecar" bash -c \
  "[ '$rc_pmuf' -eq 0 ] && [ -f '$PM_UPF/.local/share/icons/corral.png' ] && cmp -s '$TMP/foreign-icon.before' '$PM_UPF/.local/share/icons/corral.png' && [ -f '$PM_UPF/.local/share/icons/corral.png.sha' ] && ! grep -qF 'removed stale corral.png icon' '$TMP/profile-monitor-foreign.log'"
env HOME="$PM_HOME" PATH="$STUB:$PATH" CORRAL_UI_JAR="$UI_JAR" bash "$SRC/install.sh" \
  --profile monitor --java "$FAKE_JAVA" --jar "$JAR" --home "$PM_HOME" --ui \
  >"$TMP/profile-monitor2.log" 2>&1; rc_pm2=$?
dump_on_fail "$rc_pm2" "$TMP/profile-monitor2.log"
check "109 monitor: re-run is idempotent (rc 0, console artifacts present, nothing else)" bash -c \
  "[ '$rc_pm2' -eq 0 ] && [ -x '$PM_HOME/bin/corral-ui' ] && ! grep -q 'ERROR' '$TMP/profile-monitor2.log'"
check "109 monitor re-run: absence matrix still holds" profile_absent_monitor_extras "$PM_HOME"

PMW_STUB="$TMP/profile-win-stub"; mkdir -p "$PMW_STUB"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$PMW_STUB/uname"; chmod +x "$PMW_STUB/uname"
ps_stub "$PMW_STUB"
PMW_HOME="$TMP/home-profile-monitor-win"; profile_home "$PMW_HOME"
env HOME="$PMW_HOME" PATH="$PMW_STUB:$STUB:/usr/bin:/bin" CORRAL_UI_JAR="$UI_JAR" bash "$SRC/install.sh" \
  --profile monitor --java "$FAKE_JAVA" --jar "$JAR" --home "$PMW_HOME" --ui \
  >"$TMP/profile-monitor-win.log" 2>&1; rc_pmw=$?
dump_on_fail "$rc_pmw" "$TMP/profile-monitor-win.log"
check "109 monitor win: installs the console jar and the generated corral-ui.bat launcher (no POSIX shim/desktop/daemon/task/skill)" bash -c \
  "[ '$rc_pmw' -eq 0 ] && [ -f '$PMW_HOME/.corral/corral-ui-all.jar' ] && [ -f '$PMW_HOME/bin/corral-ui.bat' ] && grep -qF 'rem corral ui launcher' '$PMW_HOME/bin/corral-ui.bat' && grep -qF 'start \"\" \"$(winp "$FAKE_JAVA")\" -jar \"$(winp "$PMW_HOME/.corral/corral-ui-all.jar")\" %*' '$PMW_HOME/bin/corral-ui.bat' && [ ! -e '$PMW_HOME/bin/corral-ui' ] && [ ! -e '$PMW_HOME/.local/share/applications/corral-ui.desktop' ] && [ ! -e '$PMW_HOME/.corral/corral-daemon-all.jar' ] && [ ! -e '$PMW_HOME/bin/corral.bat' ] && [ ! -e '$PMW_HOME/bin/corral-daemon.bat' ] && [ ! -e '$PMW_HOME/.config/corral/url' ] && [ ! -e '$PMW_HOME/.config/corral/access' ] && [ ! -e '$PMW_HOME/.config/corral/daemon.env' ] && [ ! -e '$PMW_HOME/.agents' ]"

# A9 (monitor scope): --uninstall --profile monitor removes only console artifacts + ui.conf and
# leaves a coexisting daemon jar, unit, access file and skill byte-identical.
mkdir -p "$PM_HOME/.corral" "$PM_HOME/.config/systemd/user" "$PM_HOME/.config/corral" "$PM_HOME/.agents/skills/corral"
printf 'DAEMON-JAR\n' > "$PM_HOME/.corral/corral-daemon-all.jar"
printf 'UNIT\n' > "$PM_HOME/.config/systemd/user/corral.service"
printf 'CORRAL_RULE_TOKEN=keep\n' > "$PM_HOME/.config/corral/access"
printf 'SKILL\n' > "$PM_HOME/.agents/skills/corral/SKILL.md"
printf '{}\n' > "$PM_HOME/.config/corral/ui.conf"
env HOME="$PM_HOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" \
  --profile monitor --home "$PM_HOME" --uninstall >"$TMP/profile-monitor-uninstall.log" 2>&1; rc_pmu=$?
dump_on_fail "$rc_pmu" "$TMP/profile-monitor-uninstall.log"
check "109 monitor uninstall: removes console artifacts and ui.conf, leaves daemon/unit/access/skill intact" bash -c \
  "[ '$rc_pmu' -eq 0 ] && [ ! -e '$PM_HOME/.corral/corral-ui-all.jar' ] && [ ! -e '$PM_HOME/bin/corral-ui' ] && [ ! -e '$PM_HOME/.local/share/applications/corral-ui.desktop' ] && [ ! -e '$PM_HOME/.local/share/icons/corral.png' ] && [ ! -e '$PM_HOME/.config/corral/ui.conf' ] && [ \"\$(cat '$PM_HOME/.corral/corral-daemon-all.jar')\" = 'DAEMON-JAR' ] && [ \"\$(cat '$PM_HOME/.config/systemd/user/corral.service')\" = 'UNIT' ] && [ \"\$(cat '$PM_HOME/.config/corral/access')\" = 'CORRAL_RULE_TOKEN=keep' ] && [ \"\$(cat '$PM_HOME/.agents/skills/corral/SKILL.md')\" = 'SKILL' ]"

# A10 + row-109 scope: the interactive CLI prompts in Kotlin, writes nothing until confirmation,
# and answers n / empty / EOF / incomplete input with the sandbox byte-identical.
cli_state() { (cd "$1" && find . | sort && find . -type f -exec sha256sum {} + | sort); }
cli_install_run() { # cli_install_run <home> <stdin-file> [args...]
  local h="$1" input="$2"; shift 2
  env -u CORRAL_INSTALL_RULE_TOKEN HOME="$h" PATH="$STUB:$PATH" \
    CORRAL_INSTALL_SH="$SRC/install.sh" CORRAL_UI_JAR="$UI_JAR" \
    "$REAL_JAVA" -cp "$JAR" dev.corral.CorralCli install "$@" < "$input"
}
if [ -n "$REAL_JAVA" ]; then
  CLI_CANCEL_HOME="$TMP/home-cli-cancel"; profile_home "$CLI_CANCEL_HOME"
  CLI_CANCEL_STATE=$(cli_state "$CLI_CANCEL_HOME")
  printf '\n\n\n\n\n\nn\n' > "$TMP/cli-answer-n.in"
  cli_install_run "$CLI_CANCEL_HOME" "$TMP/cli-answer-n.in" >"$TMP/cli-cancel-n.log" 2>&1; rc_cn=$?
  check "109 cli: answering n at Proceed leaves the sandbox byte-identical (exit non-zero)" bash -c \
    "[ '$rc_cn' -ne 0 ] && [ '$CLI_CANCEL_STATE' = \"\$(cd '$CLI_CANCEL_HOME' && find . | sort && find . -type f -exec sha256sum {} + | sort)\" ] && grep -q 'Proceed? \[y/N\]' '$TMP/cli-cancel-n.log' && grep -q 'nothing was written' '$TMP/cli-cancel-n.log'"
  printf '\n\n\n\n\n\n\n' > "$TMP/cli-answer-empty.in"
  cli_install_run "$CLI_CANCEL_HOME" "$TMP/cli-answer-empty.in" >"$TMP/cli-cancel-empty.log" 2>&1; rc_ce=$?
  check "109 cli: an empty answer at Proceed (the [y/N] default) also cancels untouched" bash -c \
    "[ '$rc_ce' -ne 0 ] && [ '$CLI_CANCEL_STATE' = \"\$(cd '$CLI_CANCEL_HOME' && find . | sort && find . -type f -exec sha256sum {} + | sort)\" ] && grep -q 'cancelled' '$TMP/cli-cancel-empty.log'"
  printf '\n\n\n\n\n\n' > "$TMP/cli-answer-eof.in"
  cli_install_run "$CLI_CANCEL_HOME" "$TMP/cli-answer-eof.in" >"$TMP/cli-cancel-eof.log" 2>&1; rc_co=$?
  check "109 cli: EOF at Proceed exits 130 and leaves the sandbox byte-identical" bash -c \
    "[ '$rc_co' -eq 130 ] && [ '$CLI_CANCEL_STATE' = \"\$(cd '$CLI_CANCEL_HOME' && find . | sort && find . -type f -exec sha256sum {} + | sort)\" ] && grep -q 'input ended' '$TMP/cli-cancel-eof.log'"
  printf 'agent\n\n\n' > "$TMP/cli-answer-incomplete.in"
  cli_install_run "$CLI_CANCEL_HOME" "$TMP/cli-answer-incomplete.in" >"$TMP/cli-cancel-incomplete.log" 2>&1; rc_ci=$?
  check "109 cli: incomplete input (EOF mid-prompt) exits 130 and writes nothing" bash -c \
    "[ '$rc_ci' -eq 130 ] && [ '$CLI_CANCEL_STATE' = \"\$(cd '$CLI_CANCEL_HOME' && find . | sort && find . -type f -exec sha256sum {} + | sort)\" ]"
  printf '' > "$TMP/cli-answer-none.in"
  cli_install_run "$CLI_CANCEL_HOME" "$TMP/cli-answer-none.in" >"$TMP/cli-cancel-none.log" 2>&1; rc_cz=$?
  check "109 cli: answering nothing at all (immediate EOF) exits 130 with nothing written" bash -c \
    "[ '$rc_cz' -eq 130 ] && [ '$CLI_CANCEL_STATE' = \"\$(cd '$CLI_CANCEL_HOME' && find . | sort && find . -type f -exec sha256sum {} + | sort)\" ]"

  # Help documents the profiles and verb.
  cli_install_run "$CLI_CANCEL_HOME" "$TMP/cli-answer-none.in" --help >"$TMP/cli-help.log" 2>&1; rc_ch=$?
  check "109 cli: corral install --help exits 0 and documents all three profiles" bash -c \
    "[ '$rc_ch' -eq 0 ] && grep -q 'usage: corral install' '$TMP/cli-help.log' && grep -q 'agent' '$TMP/cli-help.log' && grep -q 'monitor' '$TMP/cli-help.log' && grep -q 'device host (winbox-style; default)' '$TMP/cli-help.log' && grep -q 'Proceed? \[y/N\]' '$TMP/cli-help.log'"

  # Interactive monitor profile: console only.
  CLI_MON_HOME="$TMP/home-cli-monitor"; profile_home "$CLI_MON_HOME"
  printf 'monitor\n\n\n\nyes\n' > "$TMP/cli-monitor.in"
  cli_install_run "$CLI_MON_HOME" "$TMP/cli-monitor.in" >"$TMP/cli-monitor.log" 2>&1; rc_cm=$?
  dump_on_fail "$rc_cm" "$TMP/cli-monitor.log"
  check "109 cli monitor: prompts default [both] and install the console-only matrix" bash -c \
    "[ '$rc_cm' -eq 0 ] && grep -q 'Profile \[both\]' '$TMP/cli-monitor.log' && grep -q 'console-only monitor box' '$TMP/cli-monitor.log' && [ -x '$CLI_MON_HOME/bin/corral-ui' ] && [ ! -e '$CLI_MON_HOME/.local/share/applications/corral-ui.desktop' ]"
  check "109 cli monitor: console-only artifacts, no daemon/CLI/gate/record/access/skill" \
    profile_absent_monitor_extras "$CLI_MON_HOME"
  check "109 cli monitor: the prompt shape skips the adb question on a monitor box" bash -c \
    "! grep -q 'adb \[' '$TMP/cli-monitor.log'"
  cli_install_run "$CLI_MON_HOME" "$TMP/cli-monitor.in" >"$TMP/cli-monitor2.log" 2>&1; rc_cm2=$?
  check "109 cli monitor: re-run is idempotent" bash -c \
    "[ '$rc_cm2' -eq 0 ] && [ -x '$CLI_MON_HOME/bin/corral-ui' ] && ! grep -q 'ERROR' '$TMP/cli-monitor2.log'"

  # Interactive agent profile: URL, socket hidden for remote, token written to CFG/access only.
  CLI_AG_HOME="$TMP/home-cli-agent"; profile_home "$CLI_AG_HOME"
  CLI_RULE1=$(printf 'C%.0s' $(seq 1 43))
  CLI_RULE2=$(printf 'D%.0s' $(seq 1 43))
  printf 'agent\n\n\n\n\nhttp://corral-lab:8798\n%s\nyes\n' "$CLI_RULE1" > "$TMP/cli-agent.in"
  cli_install_run "$CLI_AG_HOME" "$TMP/cli-agent.in" >"$TMP/cli-agent.log" 2>&1; rc_ca=$?
  dump_on_fail "$rc_ca" "$TMP/cli-agent.log"
  check "109 cli agent: prompts collect the URL/token and install the device-host matrix + skill" bash -c \
    "[ '$rc_ca' -eq 0 ] && [ -x '$CLI_AG_HOME/bin/corral' ] && [ -f '$CLI_AG_HOME/.corral/corral-daemon-all.jar' ] && [ -f '$CLI_AG_HOME/.gradle/init.d/corral-gate.gradle.kts' ] && [ -f '$CLI_AG_HOME/.config/corral/rules' ] && [ -f '$CLI_AG_HOME/.agents/skills/corral/SKILL.md' ] && cmp -s '$SKILL_SRC' '$CLI_AG_HOME/.agents/skills/corral/SKILL.md'"
  check "109 cli agent: no console, unit or daemon.env" profile_absent_agent_extras "$CLI_AG_HOME" "$TMP/cli-agent.log"
  check "109 cli agent: record and rc exports are written" bash -c \
    "[ \"\$(cat '$CLI_AG_HOME/.config/corral/url')\" = \"\$(printf 'CORRAL_URL=http://corral-lab:8798\nADB_SERVER_SOCKET=tcp:corral-lab:5037')\" ] && grep -qx 'export CORRAL_URL=\"http://corral-lab:8798\"' '$CLI_AG_HOME/.bashrc'"
  check "109 cli agent: prompted rule token lands only in CFG/access (0600), never in the log" bash -c \
    "[ \"\$(cat '$CLI_AG_HOME/.config/corral/access')\" = 'CORRAL_RULE_TOKEN=$CLI_RULE1' ] && ! grep -q '$CLI_RULE1' '$TMP/cli-agent.log' && ! grep -q '$CLI_RULE1' '$CLI_AG_HOME/.bashrc' && ! grep -q '$CLI_RULE1' '$CLI_AG_HOME/.config/corral/url'"
  printf 'agent\n\n\n\n\nhttp://corral-lab:8798\n%s\nyes\n' "$CLI_RULE2" > "$TMP/cli-agent2.in"
  cli_install_run "$CLI_AG_HOME" "$TMP/cli-agent2.in" >"$TMP/cli-agent2.log" 2>&1; rc_ca2=$?
  dump_on_fail "$rc_ca2" "$TMP/cli-agent2.log"
  check "109 cli agent: re-run with another token replaces the access line (not silently ignored)" bash -c \
    "[ '$rc_ca2' -eq 0 ] && [ \"\$(cat '$CLI_AG_HOME/.config/corral/access')\" = 'CORRAL_RULE_TOKEN=$CLI_RULE2' ] && grep -qF 'CORRAL_RULE_TOKEN replaced with the supplied token' '$TMP/cli-agent2.log' && ! grep -q '$CLI_RULE2' '$TMP/cli-agent2.log' && [ \"\$(grep -c '^export CORRAL_URL=' '$CLI_AG_HOME/.bashrc')\" -eq 1 ]"

  # Interactive both profile: default everything (profile default [both]) and idempotent re-run.
  CLI_BOTH_HOME="$TMP/home-cli-both"; profile_home "$CLI_BOTH_HOME"
  printf '\n\n\n\n\n\nyes\n' > "$TMP/cli-both.in"
  cli_install_run "$CLI_BOTH_HOME" "$TMP/cli-both.in" >"$TMP/cli-both.log" 2>&1; rc_cb=$?
  dump_on_fail "$rc_cb" "$TMP/cli-both.log"
  check "109 cli both: accepting all defaults installs the full host matrix (device-host descriptor shown)" bash -c \
    "[ '$rc_cb' -eq 0 ] && grep -q 'Profile \[both\]' '$TMP/cli-both.log' && grep -q 'device host (winbox-style)' '$TMP/cli-both.log' && [ -f '$CLI_BOTH_HOME/.corral/corral-daemon-all.jar' ] && [ -f '$CLI_BOTH_HOME/.corral/corral-ui-all.jar' ] && [ -x '$CLI_BOTH_HOME/bin/corral-ui' ] && [ -f '$CLI_BOTH_HOME/.local/share/applications/corral-ui.desktop' ] && [ -f '$CLI_BOTH_HOME/.gradle/init.d/corral-gate.gradle.kts' ] && [ -f '$CLI_BOTH_HOME/.config/corral/rules' ] && [ -f '$CLI_BOTH_HOME/.config/corral/access' ] && [ -f '$CLI_BOTH_HOME/.config/corral/daemon.env' ] && [ -f '$CLI_BOTH_HOME/.config/systemd/user/corral.service' ] && cmp -s '$SKILL_SRC' '$CLI_BOTH_HOME/.agents/skills/corral/SKILL.md'"
  cb_rule=$(sed -n 's/^CORRAL_RULE_TOKEN=//p' "$CLI_BOTH_HOME/.config/corral/access")
  cli_install_run "$CLI_BOTH_HOME" "$TMP/cli-both.in" >"$TMP/cli-both2.log" 2>&1; rc_cb2=$?
  dump_on_fail "$rc_cb2" "$TMP/cli-both2.log"
  check "109 cli both: re-run is idempotent (rc 0, tokens unchanged, exports once)" bash -c \
    "[ '$rc_cb2' -eq 0 ] && [ '$cb_rule' = \"\$(sed -n 's/^CORRAL_RULE_TOKEN=//p' '$CLI_BOTH_HOME/.config/corral/access')\" ] && [ \"\$(grep -c '^export PATH=' '$CLI_BOTH_HOME/.bashrc')\" -eq 1 ] && [ \"\$(grep -c '^export CORRAL_REAL_ADB=' '$CLI_BOTH_HOME/.bashrc')\" -eq 1 ]"
else
  echo "skip 109 cli: no real java available to run the interactive CLI suite" >&2
fi

# ===== ROW 110: non-interactive presets (flags + answers file), fail-before-write, token absence ====
R110="$TMP/row110"; mkdir -p "$R110"
ROW110_RULE=$(printf 'R%.0s' $(seq 1 43))
ROW110_RULE2=$(printf 'Q%.0s' $(seq 1 43))
ROW110_MON=$(printf 'M%.0s' $(seq 1 43))
check "110 fixtures: tokens are 43-char base64url" bash -c \
  "[ ${#ROW110_RULE} -eq 43 ] && [ ${#ROW110_RULE2} -eq 43 ] && [ ${#ROW110_MON} -eq 43 ]"

row110_state() { ( cd "$1" && find . | sort && find . -type f -exec sha256sum {} + | sort ); }
row110_run() { # row110_run <home> <log> <answers-mode> [args...]
  local h="$1" log="$2" mode="$3"; shift 3
  env HOME="$h" PATH="$STUB:$PATH" CORRAL_UI_JAR="$UI_JAR" CORRAL_TEST_ANSWERS_MODE="$mode" \
    bash "$SRC/install.sh" --java "$FAKE_JAVA" --adb "$h/Android/Sdk/platform-tools/adb" \
    --jar "$JAR" --home "$h" "$@" </dev/null >"$log" 2>&1
}
row110_write_answers() { # row110_write_answers <path> <body>
  ( umask 077; printf '%s' "$2" > "$1" )
}
row110_token_only_in_access() { # row110_token_only_in_access <home> <token>
  local h="$1" tok="$2" hits
  hits=$(grep -Rl "$tok" "$h" 2>/dev/null | grep -vxF "$h/.config/corral/access" || true)
  [ -z "$hits" ]
}
row110_expect_refused() { # row110_expect_refused <home> <log> <mode> <pattern> [args...]
  local h="$1" log="$2" mode="$3" pat="$4"; shift 4
  local before after rc
  before=$(row110_state "$h")
  row110_run "$h" "$log" "$mode" "$@"; rc=$?
  after=$(row110_state "$h")
  if [ "$rc" -eq 0 ]; then echo "  expected non-zero exit for: $pat"; return 1; fi
  if [ "$before" != "$after" ]; then echo "  sandbox changed on refused install ($pat)"; return 1; fi
  grep -q "$pat" "$log"
}

# T1: fully flagged agent install, no TTY.
R110_A="$R110/home-agent"; profile_home "$R110_A"
row110_run "$R110_A" "$R110/t1.log" 600 --profile agent --url "http://corral-lab:8798" \
  --adb-socket "tcp:127.0.0.1:15037" --rule-token "$ROW110_RULE"; rc_t1=$?
dump_on_fail "$rc_t1" "$R110/t1.log"
check "110 T1: fully flagged agent install exits 0 with no TTY and no prompt" bash -c \
  "[ '$rc_t1' -eq 0 ] && ! grep -q 'ERROR' '$R110/t1.log' && ! grep -q 'Proceed?' '$R110/t1.log'"
check "110 T1: record carries the flagged URL and adb socket" bash -c \
  "printf 'CORRAL_URL=http://corral-lab:8798\nADB_SERVER_SOCKET=tcp:127.0.0.1:15037\n' | cmp -s - '$R110_A/.config/corral/url'"
check "110 T1: 0600 access file holds the supplied rule token (only that line)" bash -c \
  "[ \"\$(cat '$R110_A/.config/corral/access')\" = 'CORRAL_RULE_TOKEN=$ROW110_RULE' ]"
check "110 T1: agent artifact set is the device-host matrix with no console/unit/daemon.env" bash -c \
  "[ -x '$R110_A/bin/corral' ] && [ -x '$R110_A/bin/adb' ] && [ -f '$R110_A/.corral/corral-daemon-all.jar' ] && [ -f '$R110_A/.gradle/init.d/corral-gate.gradle.kts' ] && [ -f '$R110_A/.config/corral/rules' ] && [ -f '$R110_A/.agents/skills/corral/SKILL.md' ]" && \
  profile_absent_agent_extras "$R110_A" "$R110/t1.log"

# T2: answers-file install, no TTY, same artifacts as T1.
row110_write_answers "$R110/agent.answers" "# unattended answers
PROFILE=agent
CORRAL_URL=http://corral-lab:8798
ADB_SERVER_SOCKET=tcp:127.0.0.1:15037
CORRAL_RULE_TOKEN=$ROW110_RULE
"
R110_A2="$R110/home-agent-answers"; profile_home "$R110_A2"
row110_run "$R110_A2" "$R110/t2.log" 600 --answers-file "$R110/agent.answers"; rc_t2=$?
dump_on_fail "$rc_t2" "$R110/t2.log"
check "110 T2: answers-file agent install exits 0 with no TTY" bash -c \
  "[ '$rc_t2' -eq 0 ] && ! grep -q 'ERROR' '$R110/t2.log' && ! grep -q 'Proceed?' '$R110/t2.log'"
check "110 T2: answers-file install produces the same record, access file and installed artifacts as T1" bash -c \
  "printf 'CORRAL_URL=http://corral-lab:8798\nADB_SERVER_SOCKET=tcp:127.0.0.1:15037\n' | cmp -s - '$R110_A2/.config/corral/url' && [ \"\$(cat '$R110_A2/.config/corral/access')\" = 'CORRAL_RULE_TOKEN=$ROW110_RULE' ] && [ -x '$R110_A2/bin/corral' ] && [ -x '$R110_A2/bin/adb' ] && [ -f '$R110_A2/.corral/corral-daemon-all.jar' ] && [ -f '$R110_A2/.agents/skills/corral/SKILL.md' ] && [ \"\$(cd '$R110_A2' && find . -type f | sort)\" = \"\$(cd '$R110_A' && find . -type f | sort)\" ]"
check "110 T2: answers-file .bashrc and gate are identical to T1 after normalizing the sandbox path" bash -c \
  "[ \"\$(sed 's#$R110_A2#ROOT#g' '$R110_A2/.bashrc')\" = \"\$(sed 's#$R110_A#ROOT#g' '$R110_A/.bashrc')\" ] && [ \"\$(sed 's#$R110_A2#ROOT#g' '$R110_A2/.gradle/init.d/corral-gate.gradle.kts')\" = \"\$(sed 's#$R110_A#ROOT#g' '$R110_A/.gradle/init.d/corral-gate.gradle.kts')\" ]"
R110_ALIAS="$R110/home-alias-answers"; profile_home "$R110_ALIAS"
row110_write_answers "$R110/alias.answers" "CORRAL_PROFILE=agent
CORRAL_URL=http://corral-lab:8798
CORRAL_ADB_SOCKET=tcp:127.0.0.1:15037
CORRAL_RULE_TOKEN=$ROW110_RULE
"
row110_run "$R110_ALIAS" "$R110/alias.log" 600 --answers-file "$R110/alias.answers"; rc_alias=$?
dump_on_fail "$rc_alias" "$R110/alias.log"
check "110 T2: row-108 schema aliases (CORRAL_PROFILE/CORRAL_ADB_SOCKET) also parse" bash -c \
  "[ '$rc_alias' -eq 0 ] && printf 'CORRAL_URL=http://corral-lab:8798\nADB_SERVER_SOCKET=tcp:127.0.0.1:15037\n' | cmp -s - '$R110_ALIAS/.config/corral/url' && [ \"\$(cat '$R110_ALIAS/.config/corral/access')\" = 'CORRAL_RULE_TOKEN=$ROW110_RULE' ]"

# T3: no-TTY discipline — T1/T2 use </dev/null and stay non-interactive. The monitor run's log does
# not exist yet (T6 creates it below), so its half runs right after that creation instead of
# passing vacuously against a missing file.
check "110 T3: T1/T2 no-TTY runs emit no interactive prompt text (profile/console/token questions)" bash -c \
  "! grep -q 'Proceed?' '$R110/t1.log' '$R110/t2.log' && ! grep -q 'Profile \\[' '$R110/t1.log' '$R110/t2.log'"

# T4: missing/invalid required answers exit non-zero and write nothing.
R110_BAD="$R110/home-invalid"; profile_home "$R110_BAD"
row110_write_answers "$R110/unknown.answers" "PROFILE=agent
CORRAL_URL=http://corral-lab:8798
ADB_SERVER_SOCKET=tcp:127.0.0.1:15037
BOGUS=1
"
row110_write_answers "$R110/duplicate.answers" "PROFILE=agent
CORRAL_URL=http://corral-lab:8798
CORRAL_URL=http://second:8798
ADB_SERVER_SOCKET=tcp:127.0.0.1:15037
"
row110_write_answers "$R110/badprofile.answers" "PROFILE=bogus
CORRAL_URL=http://corral-lab:8798
ADB_SERVER_SOCKET=tcp:127.0.0.1:15037
"
check "110 T4: missing agent URL is refused (exit 2) with zero writes" \
  row110_expect_refused "$R110_BAD" "$R110/inv1.log" 600 'agent needs CORRAL_URL' --profile agent
check "110 T4: malformed rule token is refused with zero writes" \
  row110_expect_refused "$R110_BAD" "$R110/inv2.log" 600 '43-character base64url token' \
    --profile agent --url "http://corral-lab:8798" --adb-socket "tcp:127.0.0.1:15037" --rule-token "short-token"
check "110 T4: malformed URL is refused with zero writes" \
  row110_expect_refused "$R110_BAD" "$R110/inv3.log" 600 'not a usable URL' \
    --profile agent --url "fd00::5:8798" --adb-socket "tcp:127.0.0.1:15037"
check "110 T4: malformed adb socket is refused with zero writes" \
  row110_expect_refused "$R110_BAD" "$R110/inv4.log" 600 'tcp:host:port' \
    --profile agent --url "http://127.0.0.1:8798" --adb-socket "127.0.0.1:15037"
check "110 T4: unknown answers key is refused with zero writes" \
  row110_expect_refused "$R110_BAD" "$R110/inv5.log" 600 "unknown key 'BOGUS'" --answers-file "$R110/unknown.answers"
check "110 T4: duplicate answers key is refused with zero writes" \
  row110_expect_refused "$R110_BAD" "$R110/inv6.log" 600 'duplicate key: CORRAL_URL' --answers-file "$R110/duplicate.answers"
check "110 T4: missing answers file is refused with zero writes" \
  row110_expect_refused "$R110_BAD" "$R110/inv7.log" 600 'answers file not found' --answers-file "$R110/no-such.answers"
check "110 T4: loose answers-file mode (644) is refused naming chmod 600 and writes nothing" \
  row110_expect_refused "$R110_BAD" "$R110/inv8.log" 644 'chmod 600' --answers-file "$R110/agent.answers"
# Review 61: the monitor token is not required at install (the installer never persisted or used
# it); a monitor preset with URL only installs, and a supplied token is still shape-checked.
R110_MONNT="$R110/home-monitor-notoken"; profile_home "$R110_MONNT"
row110_run "$R110_MONNT" "$R110/monitor-notoken.log" 600 --profile monitor \
  --url "http://corral-lab:8798" --ui; rc_monnt=$?
dump_on_fail "$rc_monnt" "$R110/monitor-notoken.log"
check "110 T4: monitor preset without a monitor token installs (token not required at install)" bash -c \
  "[ '$rc_monnt' -eq 0 ] && printf 'CORRAL_URL=http://corral-lab:8798\nADB_SERVER_SOCKET=tcp:corral-lab:5037\n' | cmp -s - '$R110_MONNT/.config/corral/url' && [ -x '$R110_MONNT/bin/corral-ui' ] && [ ! -e '$R110_MONNT/.config/corral/access' ]"
check "110 T4: tokenless monitor summary says session-only and documents the stdin channel" bash -c \
  "grep -qF 'The monitor token is session-only and is NOT persisted' '$R110/monitor-notoken.log' && grep -q -- '--monitor-token-stdin' '$R110/monitor-notoken.log' && ! grep -qF 'used only in memory' '$R110/monitor-notoken.log'"
check "110 T4: malformed monitor token is refused with zero writes" \
  row110_expect_refused "$R110_BAD" "$R110/inv10.log" 600 '43-character base64url token' \
    --profile monitor --url "http://corral-lab:8798" --monitor-token "short"
check "110 T4: unknown profile in answers is refused with zero writes" \
  row110_expect_refused "$R110_BAD" "$R110/inv11.log" 600 'unknown PROFILE' --answers-file "$R110/badprofile.answers"

# Precedence: flag > answers file > (prompt skipped) > default; a blank flag does not shadow answers.
row110_write_answers "$R110/precedence.answers" "PROFILE=agent
CORRAL_URL=http://answers-host:8798
ADB_SERVER_SOCKET=tcp:127.0.0.1:15000
CORRAL_RULE_TOKEN=$ROW110_RULE2
"
R110_PREC="$R110/home-precedence"; profile_home "$R110_PREC"
row110_run "$R110_PREC" "$R110/prec.log" 600 --answers-file "$R110/precedence.answers" \
  --profile agent --url "http://flag-host:9999" --adb-socket "tcp:127.0.0.1:15001" --rule-token "$ROW110_RULE"; rc_prec=$?
dump_on_fail "$rc_prec" "$R110/prec.log"
check "110 precedence: flags beat the answers file for URL, socket and rule token (named lines)" bash -c \
  "[ '$rc_prec' -eq 0 ] && printf 'CORRAL_URL=http://flag-host:9999\nADB_SERVER_SOCKET=tcp:127.0.0.1:15001\n' | cmp -s - '$R110_PREC/.config/corral/url' && [ \"\$(cat '$R110_PREC/.config/corral/access')\" = 'CORRAL_RULE_TOKEN=$ROW110_RULE' ] && grep -qF -e \"--url wins over the answers file's CORRAL_URL\" '$R110/prec.log' && grep -qF -e \"--adb-socket wins over the answers file's CORRAL_ADB_SOCKET\" '$R110/prec.log' && grep -qF -e \"--rule-token wins over the answers file's CORRAL_RULE_TOKEN\" '$R110/prec.log'"
R110_BLANK="$R110/home-blankflag"; profile_home "$R110_BLANK"
row110_run "$R110_BLANK" "$R110/blank.log" 600 --answers-file "$R110/agent.answers" \
  --url "" --adb-socket "" --rule-token ""; rc_blank=$?
dump_on_fail "$rc_blank" "$R110/blank.log"
check "110 precedence: blank flags do not shadow valid answers-file values" bash -c \
  "[ '$rc_blank' -eq 0 ] && printf 'CORRAL_URL=http://corral-lab:8798\nADB_SERVER_SOCKET=tcp:127.0.0.1:15037\n' | cmp -s - '$R110_BLANK/.config/corral/url' && [ \"\$(cat '$R110_BLANK/.config/corral/access')\" = 'CORRAL_RULE_TOKEN=$ROW110_RULE' ]"

# T5: token absence — the rule token lives only in the 0600 access file; no env/unit/daemon.env/shim.
check "110 T5: supplied rule token appears only in the 0600 access file (not log/records/shims/rc)" \
  row110_token_only_in_access "$R110_A" "$ROW110_RULE"
check "110 T5: rule token is absent from the installer log, record, rc, shims and service files" bash -c \
  "! grep -q '$ROW110_RULE' '$R110/t1.log' && ! grep -q '$ROW110_RULE' '$R110_A/.config/corral/url' && ! grep -q '$ROW110_RULE' '$R110_A/.bashrc' && ! grep -q 'CORRAL_RULE_TOKEN' '$R110_A/.config/corral/daemon.env' 2>/dev/null && ! grep -q 'CORRAL_RULE_TOKEN' '$R110_A/.config/systemd/user/corral.service' 2>/dev/null"
check "110 T5: no installer service/bat file carries a token Environment= line" bash -c \
  "! grep -nE 'Environment=.*(CORRAL_RULE_TOKEN|CORRAL_MONITOR_TOKEN)' '$SRC/corral.service' '$SRC/corral.bat' '$SRC/adb-wrapper.bat' 2>/dev/null"
# T5 process env: the monitor token must not be exported to any child command either. Stub
# sed (install_console_ui renders the corral-ui shim after token parsing; monitor no longer hashes
# an icon — review 63 P2) so the child dumps its actual environment; an exported token shows there.
R110_ENVDUMP="$R110/env-dump"; mkdir -p "$R110_ENVDUMP"
REAL_SED=$(command -v sed)
cat > "$R110_ENVDUMP/sed" <<EOF
#!/bin/sh
env >> "$R110/env-dump.log"
exec "$REAL_SED" "\$@"
EOF
chmod +x "$R110_ENVDUMP/sed"
R110_MONENV="$R110/home-monitor-env"; profile_home "$R110_MONENV"
env -u CORRAL_MONITOR_TOKEN -u CORRAL_RULE_TOKEN HOME="$R110_MONENV" PATH="$R110_ENVDUMP:$STUB:$PATH" \
  CORRAL_UI_JAR="$UI_JAR" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$R110_MONENV/Android/Sdk/platform-tools/adb" --jar "$JAR" --home "$R110_MONENV" \
  --profile monitor --url "http://corral-lab:8798" --monitor-token "$ROW110_MON" --ui \
  </dev/null >"$R110/monitor-env.log" 2>&1; rc_menv=$?
dump_on_fail "$rc_menv" "$R110/monitor-env.log"
check "110 T5: the monitor token never enters a child command's process environment" bash -c \
  "[ '$rc_menv' -eq 0 ] && [ -s '$R110/env-dump.log' ] && ! grep -q '$ROW110_MON' '$R110/env-dump.log' && ! grep -q 'CORRAL_MONITOR_TOKEN' '$R110/env-dump.log'"

# T6: monitor box — record URL resolves in the console, token never persisted, no daemon/service.
R110_MONH="$R110/home-monitor"; profile_home "$R110_MONH"
row110_run "$R110_MONH" "$R110/monitor.log" 600 --profile monitor --url "http://corral-lab:8798" \
  --monitor-token "$ROW110_MON" --ui; rc_mon=$?
dump_on_fail "$rc_mon" "$R110/monitor.log"
check "110 T3/T6: the monitor no-TTY run emits no interactive prompt text" bash -c \
  "[ -s '$R110/monitor.log' ] && ! grep -q 'Proceed?' '$R110/monitor.log' && ! grep -q 'Profile \\[' '$R110/monitor.log'"
check "110 T6: monitor install exits 0 with no TTY and bakes the URL into the record" bash -c \
  "[ '$rc_mon' -eq 0 ] && printf 'CORRAL_URL=http://corral-lab:8798\nADB_SERVER_SOCKET=tcp:corral-lab:5037\n' | cmp -s - '$R110_MONH/.config/corral/url'"
check "110 T6: monitor installs console artifacts only (no daemon/CLI/gate/access/daemon.env/unit/skill)" bash -c \
  "[ -x '$R110_MONH/bin/corral-ui' ] && [ -f '$R110_MONH/.corral/corral-ui-all.jar' ] && [ ! -e '$R110_MONH/.local/share/applications/corral-ui.desktop' ] && [ ! -e '$R110_MONH/.local/share/icons/corral.png' ] && [ ! -e '$R110_MONH/.local/share/icons/corral.png.sha' ] && [ ! -e '$R110_MONH/.corral/corral-daemon-all.jar' ] && [ ! -e '$R110_MONH/bin/corral' ] && [ ! -e '$R110_MONH/bin/adb' ] && [ ! -e '$R110_MONH/.gradle/init.d/corral-gate.gradle.kts' ] && [ ! -e '$R110_MONH/.config/corral/access' ] && [ ! -e '$R110_MONH/.config/corral/daemon.env' ] && [ ! -e '$R110_MONH/.config/systemd/user/corral.service' ] && [ ! -e '$R110_MONH/.agents' ]"
check "110 T6: monitor token is nowhere on disk or in the log (never persisted)" bash -c \
  "! grep -Rq '$ROW110_MON' '$R110_MONH' 2>/dev/null && ! grep -q '$ROW110_MON' '$R110/monitor.log'"
check "110 T6: monitor summary documents the stdin transient channel and no token value" bash -c \
  "grep -q -- '--monitor-token-stdin' '$R110/monitor.log' && grep -q 'NOT persisted' '$R110/monitor.log'"
# Answers-file monitor install produces the same record + console artifacts.
row110_write_answers "$R110/monitor.answers" "PROFILE=monitor
CORRAL_URL=http://corral-lab:8798
CORRAL_MONITOR_TOKEN=$ROW110_MON
"
R110_MONA="$R110/home-monitor-answers"; profile_home "$R110_MONA"
row110_run "$R110_MONA" "$R110/monitor-answers.log" 600 --answers-file "$R110/monitor.answers" --ui; rc_mona=$?
dump_on_fail "$rc_mona" "$R110/monitor-answers.log"
check "110 T6: answers-file monitor install matches the flagged record and console artifacts" bash -c \
  "[ '$rc_mona' -eq 0 ] && printf 'CORRAL_URL=http://corral-lab:8798\nADB_SERVER_SOCKET=tcp:corral-lab:5037\n' | cmp -s - '$R110_MONA/.config/corral/url' && cmp -s '$R110_MONH/bin/corral-ui' '$R110_MONA/bin/corral-ui' && cmp -s '$R110_MONH/.corral/corral-ui-all.jar' '$R110_MONA/.corral/corral-ui-all.jar' && ! grep -Rq '$ROW110_MON' '$R110_MONA' 2>/dev/null && ! grep -q '$ROW110_MON' '$R110/monitor-answers.log'"
row110_write_answers "$R110/monitor-notoken.answers" "PROFILE=monitor
CORRAL_URL=http://corral-lab:8798
"
R110_MONNA="$R110/home-monitor-answers-notoken"; profile_home "$R110_MONNA"
row110_run "$R110_MONNA" "$R110/monitor-answers-notoken.log" 600 --answers-file "$R110/monitor-notoken.answers" --ui; rc_monna=$?
dump_on_fail "$rc_monna" "$R110/monitor-answers-notoken.log"
check "110 T6: answers-file monitor without a monitor token also installs (record + console, no access file)" bash -c \
  "[ '$rc_monna' -eq 0 ] && printf 'CORRAL_URL=http://corral-lab:8798\nADB_SERVER_SOCKET=tcp:corral-lab:5037\n' | cmp -s - '$R110_MONNA/.config/corral/url' && [ -x '$R110_MONNA/bin/corral-ui' ] && [ ! -e '$R110_MONNA/.config/corral/access' ]"

# A monitor token supplied to a non-monitor profile is ignored with a warning and never written.
R110_IGN="$R110/home-ignore-mon"; profile_home "$R110_IGN"
row110_run "$R110_IGN" "$R110/ignore-mon.log" 600 --profile agent --url "http://corral-lab:8798" \
  --rule-token "$ROW110_RULE" --monitor-token "$ROW110_MON"; rc_ign=$?
dump_on_fail "$rc_ign" "$R110/ignore-mon.log"
check "110 T6: monitor token on agent is ignored with a warning and never written anywhere" bash -c \
  "[ '$rc_ign' -eq 0 ] && grep -q 'ignored on the agent profile' '$R110/ignore-mon.log' && [ \"\$(cat '$R110_IGN/.config/corral/access')\" = 'CORRAL_RULE_TOKEN=$ROW110_RULE' ] && ! grep -Rq '$ROW110_MON' '$R110_IGN' 2>/dev/null && ! grep -q '$ROW110_MON' '$R110/ignore-mon.log'"

# T7: no-preset install is byte-identical to the pre-row110 installer (base commit 6e2ff2b).
R110_BASE=6e2ff2bbda4da69694bb9e4518a9133fe2c54c0e
if [ "$BUILD" != 1 ]; then
  echo "skip 110 T7: no-preset byte-for-byte guard needs the source tree + git history (a deployed bundle has neither)"
elif ! git -C "$ROOT" cat-file -e "$R110_BASE:scripts/install.sh" 2>/dev/null; then
  echo "skip 110 T7: no-preset byte-for-byte guard — base commit $R110_BASE is not in this clone"
else
  for label in pre new; do
    mkdir -p "$R110/posix-$label-bundle"
    cp "$SRC/adb-wrapper" "$SRC/corral" "$SRC/corral.service" "$SRC/corral-gate.gradle.kts" \
       "$SRC/corral-rules" "$R110/posix-$label-bundle/"
    bundle_skill "$R110/posix-$label-bundle"
  done
  git -C "$ROOT" show "$R110_BASE:scripts/install.sh" > "$R110/posix-pre-bundle/install.sh"
  cp "$SRC/install.sh" "$R110/posix-new-bundle/install.sh"
  R110_CMP_HOME="$R110/home-no-preset"
  row110_no_preset_snapshot() { # <bundle> <label> [extra installer args...]
    local bundle="$1" label="$2"; shift 2
    rm -rf "$R110_CMP_HOME"
    mkdir -p "$R110_CMP_HOME/Android/Sdk/platform-tools" "$R110_CMP_HOME/bin"
    printf '%s\n' '#!/bin/sh' 'echo "cmp-adb $@"' > "$R110_CMP_HOME/Android/Sdk/platform-tools/adb"
    chmod +x "$R110_CMP_HOME/Android/Sdk/platform-tools/adb"
    : > "$R110_CMP_HOME/.bashrc"
    env HOME="$R110_CMP_HOME" PATH="$STUB:$PATH" bash "$bundle/install.sh" --java "$FAKE_JAVA" \
      --adb "$R110_CMP_HOME/Android/Sdk/platform-tools/adb" --jar "$JAR" --no-ui --home "$R110_CMP_HOME" \
      "$@" </dev/null > "$R110/no-preset-$label.log" 2>&1
    echo "$?" > "$R110/no-preset-$label.rc"
    ( cd "$R110_CMP_HOME" && find . -type f | sort \
        | grep -v '^\./\.config/corral/access$' | xargs sha256sum ) > "$R110/no-preset-$label.files"
  }
  row110_no_preset_snapshot "$R110/posix-pre-bundle" pre
  row110_no_preset_snapshot "$R110/posix-new-bundle" new --no-suggest
  row110_no_preset_snapshot "$R110/posix-new-bundle" new2 --no-suggest
  check "110 T7: no-preset install matches the pre-change installer byte-for-byte (exit code, log, file hashes)" bash -c \
    "cmp -s '$R110/no-preset-pre.rc' '$R110/no-preset-new.rc' && cmp -s '$R110/no-preset-pre.log' '$R110/no-preset-new.log' && cmp -s '$R110/no-preset-pre.files' '$R110/no-preset-new.files' && cmp -s '$R110/no-preset-new.files' '$R110/no-preset-new2.files'"
  check "110 T7: no-preset manifest has content (a broken snapshot cannot pass vacuously)" test -s "$R110/no-preset-new.files"
fi
# No implicit answers search: a stray ~/.config/corral/answers is never read without --answers-file.
R110_NOIMP="$R110/home-no-implicit-answers"; profile_home "$R110_NOIMP"
mkdir -p "$R110_NOIMP/.config/corral"
printf 'BOGUS=1\n' > "$R110_NOIMP/.config/corral/answers"
imp_before=$(sha256sum "$R110_NOIMP/.config/corral/answers" | cut -d' ' -f1)
env HOME="$R110_NOIMP" PATH="$STUB:$PATH" CORRAL_UI_JAR="$UI_JAR" bash "$SRC/install.sh" \
  --java "$FAKE_JAVA" --adb "$R110_NOIMP/Android/Sdk/platform-tools/adb" --jar "$JAR" \
  --no-ui --home "$R110_NOIMP" </dev/null >"$R110/noimplicit.log" 2>&1; rc_ni=$?
dump_on_fail "$rc_ni" "$R110/noimplicit.log"
check "110 T7: no implicit answers file is searched; a stray default answers file is ignored" bash -c \
  "[ '$rc_ni' -eq 0 ] && ! grep -q 'BOGUS' '$R110/noimplicit.log' && [ \"\$(sha256sum '$R110_NOIMP/.config/corral/answers' | cut -d' ' -f1)\" = '$imp_before' ] && [ ! -e '$R110_NOIMP/.config/corral/url' ]"

# T8: an agent never mints a rule token; a supplied one is written and a differing one replaces it;
# both still generates missing tokens per row 86 and keeps fill-missing-only on re-run.
R110_GEN="$R110/home-generate"; profile_home "$R110_GEN"
row110_write_answers "$R110/agent-notoken.answers" "PROFILE=agent
CORRAL_URL=http://corral-lab:8798
ADB_SERVER_SOCKET=tcp:127.0.0.1:15037
"
row110_run "$R110_GEN" "$R110/gen.log" 600 --answers-file "$R110/agent-notoken.answers"; rc_gen=$?
dump_on_fail "$rc_gen" "$R110/gen.log"
check "110 T8: agent preset with no rule token mints nothing (no access file) and exits 0" bash -c \
  "[ '$rc_gen' -eq 0 ] && [ ! -e '$R110_GEN/.config/corral/access' ] && grep -qF 'the installer never mints a client token' '$R110/gen.log' && ! grep -q 'CORRAL_RULE_TOKEN written' '$R110/gen.log'"
check "110 T8: the no-token agent summary prints the copy-from-the-daemon-host instruction" bash -c \
  "grep -qF \"put the daemon host's CORRAL_RULE_TOKEN in ~/.config/corral/access (0600)\" '$R110/gen.log'"
row110_write_answers "$R110/agent-othertoken.answers" "PROFILE=agent
CORRAL_URL=http://corral-lab:8798
ADB_SERVER_SOCKET=tcp:127.0.0.1:15037
CORRAL_RULE_TOKEN=$ROW110_RULE
"
row110_run "$R110_GEN" "$R110/gen2.log" 600 --answers-file "$R110/agent-othertoken.answers"; rc_gen2=$?
dump_on_fail "$rc_gen2" "$R110/gen2.log"
check "110 T8: agent re-run with a supplied token creates the 0600 access file (only rule line)" bash -c \
  "[ '$rc_gen2' -eq 0 ] && [ \"\$(cat '$R110_GEN/.config/corral/access')\" = 'CORRAL_RULE_TOKEN=$ROW110_RULE' ] && { [ \"\${OS:-}\" = 'Windows_NT' ] || [ \"\$(stat -c '%a' '$R110_GEN/.config/corral/access' 2>/dev/null)\" = '600' ]; }"
row110_write_answers "$R110/agent-token2.answers" "PROFILE=agent
CORRAL_URL=http://corral-lab:8798
ADB_SERVER_SOCKET=tcp:127.0.0.1:15037
CORRAL_RULE_TOKEN=$ROW110_RULE2
"
row110_run "$R110_GEN" "$R110/gen3.log" 600 --answers-file "$R110/agent-token2.answers"; rc_gen3=$?
dump_on_fail "$rc_gen3" "$R110/gen3.log"
check "110 T8: agent re-run with a different supplied token replaces it (rc 0, never silently ignored)" bash -c \
  "[ '$rc_gen3' -eq 0 ] && [ \"\$(cat '$R110_GEN/.config/corral/access')\" = 'CORRAL_RULE_TOKEN=$ROW110_RULE2' ] && grep -qF 'CORRAL_RULE_TOKEN replaced with the supplied token' '$R110/gen3.log' && ! grep -q '$ROW110_RULE2' '$R110/gen3.log'"
row110_run "$R110_GEN" "$R110/gen4.log" 600 --profile agent --url "http://corral-lab:8798" \
  --adb-socket "tcp:127.0.0.1:15037" --rule-token "$ROW110_RULE"; rc_gen4=$?
dump_on_fail "$rc_gen4" "$R110/gen4.log"
check "110 T8: --rule-token re-run with a different token also replaces the stored line" bash -c \
  "[ '$rc_gen4' -eq 0 ] && [ \"\$(cat '$R110_GEN/.config/corral/access')\" = 'CORRAL_RULE_TOKEN=$ROW110_RULE' ] && grep -qF 'CORRAL_RULE_TOKEN replaced with the supplied token' '$R110/gen4.log'"
row110_run "$R110_GEN" "$R110/gen5.log" 600 --profile agent --url "http://corral-lab:8798" \
  --adb-socket "tcp:127.0.0.1:15037" --rule-token "$ROW110_RULE"; rc_gen5=$?
dump_on_fail "$rc_gen5" "$R110/gen5.log"
check "110 T8: agent re-run with the same token is idempotent (rc 0, line unchanged)" bash -c \
  "[ '$rc_gen5' -eq 0 ] && [ \"\$(cat '$R110_GEN/.config/corral/access')\" = 'CORRAL_RULE_TOKEN=$ROW110_RULE' ] && grep -qF 'already has the supplied CORRAL_RULE_TOKEN; left unchanged' '$R110/gen5.log'"
# Review 62 S2: a tokenless agent re-run with a stored token keeps it and says so (not the copy instruction).
row110_run "$R110_GEN" "$R110/gen6.log" 600 --profile agent --url "http://corral-lab:8798" \
  --adb-socket "tcp:127.0.0.1:15037"; rc_gen6=$?
dump_on_fail "$rc_gen6" "$R110/gen6.log"
check "62 S2: tokenless agent re-run keeps the stored CORRAL_RULE_TOKEN and says kept (no copy-from-host text)" bash -c \
  "[ '$rc_gen6' -eq 0 ] && [ \"\$(cat '$R110_GEN/.config/corral/access')\" = 'CORRAL_RULE_TOKEN=$ROW110_RULE' ] && grep -qF 'kept the existing CORRAL_RULE_TOKEN' '$R110/gen6.log' && ! grep -qF \"put the daemon host's CORRAL_RULE_TOKEN\" '$R110/gen6.log' && ! grep -qF 'the installer never mints a client token' '$R110/gen6.log'"
# Review 62 S1: set_access_key hands the token to awk through the environment (CORRAL_TOK), never argv.
STUB_AWK="$TMP/stub-awk-review62"; mkdir -p "$STUB_AWK"
REAL_AWK=$(command -v awk)
cat > "$STUB_AWK/awk" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$TMP/awk-argv-review62.log"
exec "$REAL_AWK" "\$@"
EOF
chmod +x "$STUB_AWK/awk"
R110_AWKT="$R110/home-awk-token"; profile_home "$R110_AWKT"
env HOME="$R110_AWKT" PATH="$STUB_AWK:$STUB:$PATH" CORRAL_UI_JAR="$UI_JAR" CORRAL_TEST_ANSWERS_MODE=600 \
  bash "$SRC/install.sh" --java "$FAKE_JAVA" --adb "$R110_AWKT/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$R110_AWKT" --profile agent --url "http://corral-lab:8798" \
  --adb-socket "tcp:127.0.0.1:15037" --rule-token "$ROW110_RULE" </dev/null >"$R110/awk-token.log" 2>&1; rc_awkt=$?
dump_on_fail "$rc_awkt" "$R110/awk-token.log"
check "62 S1: helper awk receives the rule token in its environment only (never awk argv)" bash -c \
  "[ '$rc_awkt' -eq 0 ] && [ \"\$(cat '$R110_AWKT/.config/corral/access')\" = 'CORRAL_RULE_TOKEN=$ROW110_RULE' ] && [ -s '$TMP/awk-argv-review62.log' ] && grep -qF 'key=CORRAL_RULE_TOKEN' '$TMP/awk-argv-review62.log' && ! grep -qF '$ROW110_RULE' '$TMP/awk-argv-review62.log'"
# Review 61 follow-up: the legacy CORRAL_INSTALL_RULE_TOKEN channel is shape-checked like the
# preset flags/answers, so a truncated paste fails loudly and never writes/replaces the token.
R110_GENBAD="$R110/home-generate-bad"; profile_home "$R110_GENBAD"
env HOME="$R110_GENBAD" PATH="$STUB:$PATH" CORRAL_UI_JAR="$UI_JAR" CORRAL_INSTALL_RULE_TOKEN="short-token" \
  bash "$SRC/install.sh" --java "$FAKE_JAVA" --adb "$R110_GENBAD/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$R110_GENBAD" --profile agent --url "http://corral-lab:8798" \
  --adb-socket "tcp:127.0.0.1:15037" </dev/null >"$R110/genbad.log" 2>&1; rc_genbad=$?
check "110 T8: malformed CORRAL_INSTALL_RULE_TOKEN is refused loudly and creates no access file" bash -c \
  "[ '$rc_genbad' -ne 0 ] && [ ! -e '$R110_GENBAD/.config/corral/access' ] && grep -qF '43-character base64url token' '$R110/genbad.log' && ! grep -q 'short-token' '$R110/genbad.log'"
env HOME="$R110_GEN" PATH="$STUB:$PATH" CORRAL_UI_JAR="$UI_JAR" CORRAL_INSTALL_RULE_TOKEN="short-token" \
  bash "$SRC/install.sh" --java "$FAKE_JAVA" --adb "$R110_GEN/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$R110_GEN" --profile agent --url "http://corral-lab:8798" \
  --adb-socket "tcp:127.0.0.1:15037" </dev/null >"$R110/genbad2.log" 2>&1; rc_genbad2=$?
check "110 T8: malformed CORRAL_INSTALL_RULE_TOKEN never replaces a stored rule token" bash -c \
  "[ '$rc_genbad2' -ne 0 ] && [ \"\$(cat '$R110_GEN/.config/corral/access')\" = 'CORRAL_RULE_TOKEN=$ROW110_RULE' ] && grep -qF '43-character base64url token' '$R110/genbad2.log'"

R110_BOTH="$R110/home-both-preset"; profile_home "$R110_BOTH"
row110_write_answers "$R110/both.answers" "CORRAL_PROFILE=both
"
row110_run "$R110_BOTH" "$R110/both.log" 600 --answers-file "$R110/both.answers" --no-ui; rc_both=$?
dump_on_fail "$rc_both" "$R110/both.log"
both_rule=$(sed -n 's/^CORRAL_RULE_TOKEN=//p' "$R110_BOTH/.config/corral/access" | head -1)
both_mon=$(sed -n 's/^CORRAL_MONITOR_TOKEN=//p' "$R110_BOTH/.config/corral/access" | head -1)
check "110 T8: both preset answers generate both row-86 tokens and defaults write the record (loopback/local)" bash -c \
  "[ '$rc_both' -eq 0 ] && printf '%s' '$both_rule' | grep -Eq '^[A-Za-z0-9_-]{43}\$' && printf '%s' '$both_mon' | grep -Eq '^[A-Za-z0-9_-]{43}\$' && printf 'CORRAL_URL=http://127.0.0.1:8798\nADB_SERVER_SOCKET=tcp:127.0.0.1:5037\n' | cmp -s - '$R110_BOTH/.config/corral/url'"
check "110 T8: both preset access tokens stay out of daemon.env and Environment=" bash -c \
  "! grep -q 'CORRAL_RULE_TOKEN\|CORRAL_MONITOR_TOKEN' '$R110_BOTH/.config/corral/daemon.env' && ! grep -q 'CORRAL_RULE_TOKEN\|CORRAL_MONITOR_TOKEN' '$R110_BOTH/.config/systemd/user/corral.service' && ! grep -qE '^Environment=.*TOKEN' '$R110_BOTH/.config/systemd/user/corral.service'"
check "110 T8: both preset rule token appears only in the 0600 access file" row110_token_only_in_access "$R110_BOTH" "$both_rule"
check "110 T8: both preset monitor token appears only in the 0600 access file" row110_token_only_in_access "$R110_BOTH" "$both_mon"
row110_run "$R110_BOTH" "$R110/both2.log" 600 --answers-file "$R110/both.answers" --no-ui; rc_both2=$?
dump_on_fail "$rc_both2" "$R110/both2.log"
check "110 T8: both preset re-run keeps both tokens (fill-missing-only) and record" bash -c \
  "[ '$rc_both2' -eq 0 ] && [ \"\$(sed -n 's/^CORRAL_RULE_TOKEN=//p' '$R110_BOTH/.config/corral/access' | head -1)\" = '$both_rule' ] && [ \"\$(sed -n 's/^CORRAL_MONITOR_TOKEN=//p' '$R110_BOTH/.config/corral/access' | head -1)\" = '$both_mon' ]"
# Review 61 nit d: on both/host a differing supplied rule token is NOT applied. Note the host path
# is fill-missing-only by design: ensure_access_file prints the "supplied token was not applied"
# notice and still exits 0 (it does not fail the install), leaving the rotated daemon token intact.
row110_run "$R110_BOTH" "$R110/both-diff.log" 600 --profile both --rule-token "$ROW110_RULE2" --no-ui; rc_bothdiff=$?
dump_on_fail "$rc_bothdiff" "$R110/both-diff.log"
check "110 T8: both/host with a differing supplied rule token keeps the stored token (fill-missing-only)" bash -c \
  "[ '$rc_bothdiff' -eq 0 ] && [ \"\$(sed -n 's/^CORRAL_RULE_TOKEN=//p' '$R110_BOTH/.config/corral/access' | head -1)\" = '$both_rule' ] && [ \"\$(sed -n 's/^CORRAL_MONITOR_TOKEN=//p' '$R110_BOTH/.config/corral/access' | head -1)\" = '$both_mon' ] && grep -qF 'already has CORRAL_RULE_TOKEN; left it unchanged (the supplied token was not applied)' '$R110/both-diff.log' && ! grep -Rq '$ROW110_RULE2' '$R110_BOTH' 2>/dev/null"


# ===== ROW 112: platform-service interface, per-OS connector, credential ordering ==============
# One installer engine with one platform-service dispatch: profile `both` owns a daemon and its
# service definition; `agent` and `monitor` never install a service. POSIX writes/enables/removes
# the systemd user unit and never calls schtasks; Windows writes the launcher, creates/removes the
# per-user Scheduled Task and never touches a unit or calls systemctl. The 0600 access file is
# created (both tokens, fill-missing-only) before service activation on both paths, and no token
# ever enters a service definition, launcher, task, daemon.env, shim or log.
R112="$TMP/row112"; mkdir -p "$R112"
for r112fn in service_plan service_install service_activate service_remove connector_plan service_ensure_credentials; do
  check "112 interface: $r112fn is defined in install.sh" grep -qE "^$r112fn\(\) \{" "$SRC/install.sh"
done
check "112 interface: install and uninstall both dispatch through the one service interface" bash -c \
  "sed -n '/^service_install()/,/^}/p' '$SRC/install.sh' | grep -q 'service_install_posix' && sed -n '/^service_install()/,/^}/p' '$SRC/install.sh' | grep -q 'service_install_windows' && sed -n '/^service_remove()/,/^}/p' '$SRC/install.sh' | grep -q 'service_remove_posix' && sed -n '/^service_remove()/,/^}/p' '$SRC/install.sh' | grep -q 'service_remove_windows'"
check "112 interface: service_plan maps only profile both to posix-unit/windows-task" bash -c \
  "sed -n '/^service_plan()/,/^}/p' '$SRC/install.sh' | grep -q '!= \"both\"' && sed -n '/^service_plan()/,/^}/p' '$SRC/install.sh' | grep -q 'posix-unit' && sed -n '/^service_plan()/,/^}/p' '$SRC/install.sh' | grep -q 'windows-task'"
if [ -n "${CORRAL_PER_OS_LEG:-}" ]; then
  check "112 leg $CORRAL_PER_OS_LEG: extracted bundle install.sh carries the platform-service dispatch" \
    grep -q 'service_install_windows' "$SRC/install.sh"
fi

# --- ROW 112 regression guard: POSIX activation output stays AFTER the rc exports (f075453 order) --
# The shared stub at the top of this suite is silent, so T7/POSIX guards missed an ordering drift:
# write_shell_exports must run before service_activate, so "Added PATH export..." / "Added
# CORRAL_REAL_ADB export..." come before systemctl output (and the manual-start/sandbox lines).
R112_ORD="$R112/posix-order"; profile_home "$R112_ORD"
R112_ORD_STUB="$TMP/r112-stub-posix-order"; rm -rf "$R112_ORD_STUB"; mkdir -p "$R112_ORD_STUB"
printf '%s\n' '#!/bin/sh' 'echo "Linux"' > "$R112_ORD_STUB/uname"
cat > "$R112_ORD_STUB/systemctl" <<'EOF'
#!/bin/sh
printf '[SYSTEMCTL-NOISE] %s\n' "$*"
exit 0
EOF
printf '%s\n' '#!/bin/sh' 'exit 0' > "$R112_ORD_STUB/schtasks"
chmod +x "$R112_ORD_STUB/uname" "$R112_ORD_STUB/systemctl" "$R112_ORD_STUB/schtasks"
ps_stub "$R112_ORD_STUB"
env HOME="$R112_ORD" PATH="$R112_ORD_STUB:$STUB:$PATH" bash "$SRC/install.sh" \
  --java "$FAKE_JAVA" --adb "$R112_ORD/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --no-ui --home "$R112_ORD" </dev/null >"$R112/posix-order.log" 2>&1; rc_ord=$?
dump_on_fail "$rc_ord" "$R112/posix-order.log"
check "112 POSIX output order: rc exports come BEFORE noisy systemctl activation output, which comes before the summary" bash -c '
  log=$1
  ep=$(grep -nF "Added PATH export to" "$log" | head -1 | cut -d: -f1)
  ea=$(grep -nF "Added CORRAL_REAL_ADB export to" "$log" | head -1 | cut -d: -f1)
  dr=$(grep -nF "[SYSTEMCTL-NOISE] --user daemon-reload" "$log" | head -1 | cut -d: -f1)
  en=$(grep -nF "[SYSTEMCTL-NOISE] --user enable corral" "$log" | head -1 | cut -d: -f1)
  re=$(grep -nF "[SYSTEMCTL-NOISE] --user restart corral" "$log" | head -1 | cut -d: -f1)
  st=$(grep -nF "[SYSTEMCTL-NOISE] --user status corral --no-pager" "$log" | head -1 | cut -d: -f1)
  su=$(grep -nF "==> Installed to " "$log" | head -1 | cut -d: -f1)
  [ -n "$ep" ] && [ -n "$ea" ] && [ -n "$dr" ] && [ -n "$en" ] && [ -n "$re" ] && [ -n "$st" ] && [ -n "$su" ] &&
    [ "$ep" -lt "$ea" ] && [ "$ea" -lt "$dr" ] && [ "$dr" -lt "$en" ] && [ "$en" -lt "$re" ] && [ "$re" -lt "$st" ] && [ "$st" -lt "$su" ]
' _ "$R112/posix-order.log"

# The manual-start fallback and the sandbox skip are the other two POSIX activation outputs; pin both
# after the rc exports too.
R112_ORDF="$R112/posix-order-fail"; profile_home "$R112_ORDF"
R112_ORDF_STUB="$TMP/r112-stub-posix-orderfail"; rm -rf "$R112_ORDF_STUB"; mkdir -p "$R112_ORDF_STUB"
printf '%s\n' '#!/bin/sh' 'echo "Linux"' > "$R112_ORDF_STUB/uname"
cat > "$R112_ORDF_STUB/systemctl" <<'EOF'
#!/bin/sh
printf '[SYSTEMCTL-FAIL] %s\n' "$*"
exit 1
EOF
printf '%s\n' '#!/bin/sh' 'exit 0' > "$R112_ORDF_STUB/schtasks"
chmod +x "$R112_ORDF_STUB/uname" "$R112_ORDF_STUB/systemctl" "$R112_ORDF_STUB/schtasks"
ps_stub "$R112_ORDF_STUB"
env HOME="$R112_ORDF" PATH="$R112_ORDF_STUB:$STUB:$PATH" bash "$SRC/install.sh" \
  --java "$FAKE_JAVA" --adb "$R112_ORDF/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --no-ui --home "$R112_ORDF" </dev/null >"$R112/posix-order-fail.log" 2>&1; rc_ordf=$?
dump_on_fail "$rc_ordf" "$R112/posix-order-fail.log"
check "112 POSIX output order: rc exports come BEFORE the manual-start fallback line (no systemd session)" bash -c '
  log=$1
  ea=$(grep -nF "Added CORRAL_REAL_ADB export to" "$log" | head -1 | cut -d: -f1)
  nf=$(grep -nF "[SYSTEMCTL-FAIL] --user daemon-reload" "$log" | head -1 | cut -d: -f1)
  ms=$(grep -nF "No systemd user session here — start the daemon manually:" "$log" | head -1 | cut -d: -f1)
  su=$(grep -nF "==> Installed to " "$log" | head -1 | cut -d: -f1)
  [ -n "$ea" ] && [ -n "$nf" ] && [ -n "$ms" ] && [ -n "$su" ] && [ "$ea" -lt "$nf" ] && [ "$nf" -lt "$ms" ] && [ "$ms" -lt "$su" ]
' _ "$R112/posix-order-fail.log"
check "112 POSIX manual-start fallback carries --enable-native-access=ALL-UNNAMED" \
  grep -qF -- "--enable-native-access=ALL-UNNAMED -jar $R112_ORDF/.corral/corral-daemon-all.jar &" "$R112/posix-order-fail.log"

R112_ORDS="$R112/posix-order-sandbox"; profile_home "$R112_ORDS"
R112_ORDS_REAL="$R112/posix-order-realhome"; mkdir -p "$R112_ORDS_REAL"; : > "$R112_ORDS_REAL/.bashrc"
env HOME="$R112_ORDS_REAL" PATH="$R112_ORD_STUB:$STUB:$PATH" bash "$SRC/install.sh" \
  --java "$FAKE_JAVA" --adb "$R112_ORDS/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --no-ui --home "$R112_ORDS" </dev/null >"$R112/posix-order-sandbox.log" 2>&1; rc_ords=$?
dump_on_fail "$rc_ords" "$R112/posix-order-sandbox.log"
check "112 POSIX output order: rc exports come BEFORE the sandbox systemctl-skip line" bash -c '
  log=$1
  ea=$(grep -nF "Added CORRAL_REAL_ADB export to" "$log" | head -1 | cut -d: -f1)
  sb=$(grep -nF "sandbox: skipping systemctl (--home " "$log" | head -1 | cut -d: -f1)
  su=$(grep -nF "==> Installed to " "$log" | head -1 | cut -d: -f1)
  [ -n "$ea" ] && [ -n "$sb" ] && [ -n "$su" ] && [ "$ea" -lt "$sb" ] && [ "$sb" -lt "$su" ]
' _ "$R112/posix-order-sandbox.log"

r112_posix_stub() { # <dir> <systemctl-log> <activation-snapshot> <access-path>
  local d="$1" log="$2" snap="$3" acc="$4"
  rm -rf "$d"; mkdir -p "$d"
  printf '%s\n' '#!/bin/sh' 'echo "Linux"' > "$d/uname"
  cat > "$d/systemctl" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$log"
case " \$* " in
  *" enable "*|*" restart "*)
    if [ -f "$acc" ]; then cp "$acc" "$snap"; fi
    ;;
esac
exit 0
EOF
  cat > "$d/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$log.schtasks"
echo "ERROR: schtasks must not be called on POSIX" >&2
exit 1
EOF
  chmod +x "$d/uname" "$d/systemctl" "$d/schtasks"
  ps_stub "$d"
}
r112_win_stub() { # <dir> <schtasks-log> <activation-snapshot> <access-path>
  local d="$1" log="$2" snap="$3" acc="$4"
  rm -rf "$d"; mkdir -p "$d"
  printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$d/uname"
  cat > "$d/schtasks" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$log"
case " \$* " in
  *" /create "*)
    if [ -f "$acc" ]; then cp "$acc" "$snap"; fi
    ;;
esac
echo 'SUCCESS: The scheduled task "CorralDaemon" has successfully been created.'
exit 0
EOF
  cat > "$d/systemctl" <<EOF
#!/bin/sh
printf '%s\n' "\$*" >> "$log.systemctl"
exit 0
EOF
  chmod +x "$d/uname" "$d/schtasks" "$d/systemctl"
  ps_stub "$d"
}
r112_tokens() { # <access-file> -> "<rule> <monitor>" (empty when either line is absent)
  local r m
  r=$(sed -n 's/^CORRAL_RULE_TOKEN=//p' "$1" 2>/dev/null | head -1)
  m=$(sed -n 's/^CORRAL_MONITOR_TOKEN=//p' "$1" 2>/dev/null | head -1)
  [ -n "$r" ] && [ -n "$m" ] && printf '%s %s\n' "$r" "$m"
}
r112_token_shapes_ok() { # <access-file>
  local r m
  r=$(sed -n 's/^CORRAL_RULE_TOKEN=//p' "$1" 2>/dev/null | head -1)
  m=$(sed -n 's/^CORRAL_MONITOR_TOKEN=//p' "$1" 2>/dev/null | head -1)
  printf '%s' "$r" | grep -Eq '^[A-Za-z0-9_-]{43}$' && \
    printf '%s' "$m" | grep -Eq '^[A-Za-z0-9_-]{43}$'
}
r112_token_only_in_access() { # <home> <token>
  local hits
  hits=$(grep -Rl -- "$2" "$1" 2>/dev/null | grep -vxF "$1/.config/corral/access" || true)
  [ -z "$hits" ]
}
r112_mode_ok() { # <access-file>: 0600 is asserted where POSIX modes exist (Windows ACL caveat is documented)
  [ "${OS:-}" = 'Windows_NT' ] || [ "$(stat -c '%a' "$1" 2>/dev/null)" = '600' ]
}
R112_MON=$(printf 'M%.0s' $(seq 1 43))

# --- POSIX: --profile both --no-ui is the daemon-only shape; unit + systemctl, no schtasks -------
R112_P="$R112/posix-both-noui"; profile_home "$R112_P"
R112_P_STUB="$TMP/r112-stub-posix-a"; R112_P_LOG="$R112/posix-a.systemctl"; R112_P_SNAP="$R112/posix-a.access"
r112_posix_stub "$R112_P_STUB" "$R112_P_LOG" "$R112_P_SNAP" "$R112_P/.config/corral/access"
env HOME="$R112_P" PATH="$R112_P_STUB:$STUB:$PATH" CORRAL_UI_JAR="$UI_JAR" bash "$SRC/install.sh" \
  --profile both --no-ui --java "$FAKE_JAVA" --adb "$R112_P/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$R112_P" </dev/null >"$R112/posix-noui.log" 2>&1; rc_p112=$?
dump_on_fail "$rc_p112" "$R112/posix-noui.log"
R112_P_UNIT="$R112_P/.config/systemd/user/corral.service"
R112_P_ACCESS="$R112_P/.config/corral/access"
check "112 POSIX both --no-ui: exits 0" test "$rc_p112" -eq 0
check "112 POSIX both --no-ui: generated the systemd user unit from scripts/corral.service" bash -c \
  "[ -f '$R112_P_UNIT' ] && grep -q '^ExecStart=.*corral-daemon-all.jar' '$R112_P_UNIT' && grep -q '^EnvironmentFile=-%h/.config/corral/daemon.env' '$R112_P_UNIT' && grep -q '^WantedBy=default.target' '$R112_P_UNIT'"
check "112 POSIX both --no-ui: enables/restarts/checks the user unit (daemon-reload, enable, restart, status)" bash -c \
  "grep -q 'daemon-reload' '$R112_P_LOG' && grep -q 'enable corral' '$R112_P_LOG' && grep -q 'restart corral' '$R112_P_LOG' && grep -q 'status corral' '$R112_P_LOG'"
check "112 POSIX both --no-ui: makes no schtasks call and creates no Windows task launcher" bash -c \
  "[ ! -s '$R112_P_LOG.schtasks' ] && [ ! -e '$R112_P/bin/corral-daemon.bat' ]"
check "112 POSIX both --no-ui: --no-ui still installs no console" bash -c \
  "[ ! -e '$R112_P/bin/corral-ui' ] && [ ! -e '$R112_P/.corral/corral-ui-all.jar' ]"
check "112 POSIX both --no-ui: generated unit passes systemd-analyze verify when available" verify_unit "$R112_P_UNIT"
# the token-shape and mode checks are separate so a failure names the exact property
check "112 POSIX both --no-ui: access file has both 43-char base64url tokens" \
  r112_token_shapes_ok "$R112_P_ACCESS"
check "112 POSIX both --no-ui: access file mode is 0600 where POSIX modes apply (Windows ACL caveat documented)" \
  r112_mode_ok "$R112_P_ACCESS"
R112_P_TOKENS=$(r112_tokens "$R112_P_ACCESS")
R112_P_RULE=${R112_P_TOKENS%% *}; R112_P_MON=${R112_P_TOKENS#* }
check "112 POSIX credential ordering: access file with both tokens existed BEFORE systemctl enable/restart" bash -c \
  "[ -s '$R112_P_SNAP' ] && cmp -s '$R112_P_SNAP' '$R112_P_ACCESS'"
check "112 POSIX both --no-ui: rule token appears only in the access file (not unit, daemon.env, shims, record, rc, log)" bash -c \
  "r112_token_only_in_access() { local hits; hits=\$(grep -Rl -- \"\$2\" \"\$1\" 2>/dev/null | grep -vxF \"\$1/.config/corral/access\" || true); [ -z \"\$hits\" ]; } && r112_token_only_in_access '$R112_P' '$R112_P_RULE' && r112_token_only_in_access '$R112_P' '$R112_P_MON' && ! grep -q '$R112_P_RULE' '$R112/posix-noui.log' && ! grep -q '$R112_P_MON' '$R112/posix-noui.log'"
check "112 POSIX both --no-ui: no token Environment= line in the unit or template" bash -c \
  "! grep -qE '^Environment=.*(CORRAL_RULE_TOKEN|CORRAL_MONITOR_TOKEN)' '$R112_P_UNIT' '$SRC/corral.service'"
check "112 POSIX connector: default daemon-only install emits no UDS connector line (TCP loopback base)" bash -c \
  "[ -f '$R112_P_UNIT' ] && grep -q '^EnvironmentFile=-%h/.config/corral/daemon.env' '$R112_P_UNIT' && ! grep -q 'CORRAL_UDS_PATH' '$R112_P_UNIT' && ! grep -q 'CORRAL_UDS_PATH' '$R112/posix-noui.log'"

# --- POSIX: --profile both with UI still installs the console (profile both owns daemon + console) -
R112_PUI="$R112/posix-both-ui"; profile_home "$R112_PUI"
R112_PUI_LOG="$R112/posix-ui.systemctl"; R112_PUI_SNAP="$R112/posix-ui.access"
r112_posix_stub "$TMP/r112-stub-posix-ui" "$R112_PUI_LOG" "$R112_PUI_SNAP" "$R112_PUI/.config/corral/access"
env HOME="$R112_PUI" PATH="$TMP/r112-stub-posix-ui:$STUB:$PATH" CORRAL_UI_JAR="$UI_JAR" bash "$SRC/install.sh" \
  --profile both --ui --java "$FAKE_JAVA" --adb "$R112_PUI/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$R112_PUI" </dev/null >"$R112/posix-ui.log" 2>&1; rc_pui=$?
dump_on_fail "$rc_pui" "$R112/posix-ui.log"
check "112 POSIX both with UI: installs console artifacts AND the systemd unit, still no schtasks" bash -c \
  "[ '$rc_pui' -eq 0 ] && [ -f '$R112_PUI/.config/systemd/user/corral.service' ] && [ -f '$R112_PUI/.corral/corral-ui-all.jar' ] && [ -x '$R112_PUI/bin/corral-ui' ] && [ ! -s '$R112_PUI_LOG.schtasks' ]"

# --- POSIX: operator-set CORRAL_UDS_PATH in daemon.env reaches the daemon via EnvironmentFile ----
R112_PU="$R112/posix-uds"; profile_home "$R112_PU"
mkdir -p "$R112_PU/.config/corral"
printf 'CORRAL_UDS_PATH=/run/user/1000/corral.sock\n' > "$R112_PU/.config/corral/daemon.env"
r112_posix_stub "$TMP/r112-stub-posix-uds" "$R112/posix-uds.systemctl" "$R112/posix-uds.access" "$R112_PU/.config/corral/access"
env HOME="$R112_PU" PATH="$TMP/r112-stub-posix-uds:$STUB:$PATH" bash "$SRC/install.sh" \
  --profile both --no-ui --java "$FAKE_JAVA" --adb "$R112_PU/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$R112_PU" </dev/null >"$R112/posix-uds.log" 2>&1; rc_pu=$?
dump_on_fail "$rc_pu" "$R112/posix-uds.log"
check "112 POSIX connector: operator CORRAL_UDS_PATH stays in daemon.env and reaches the unit's EnvironmentFile; installer emits no UDS Environment= line and no Windows warning" bash -c \
  "[ '$rc_pu' -eq 0 ] && grep -qx 'CORRAL_UDS_PATH=/run/user/1000/corral.sock' '$R112_PU/.config/corral/daemon.env' && grep -q '^EnvironmentFile=-%h/.config/corral/daemon.env' '$R112_PU/.config/systemd/user/corral.service' && ! grep -q '^Environment=.*CORRAL_UDS_PATH' '$R112_PU/.config/systemd/user/corral.service' && ! grep -q 'WARNING: CORRAL_UDS_PATH' '$R112/posix-uds.log'"

# --- Windows simulated: --profile both --no-ui is the daemon-only shape; task + .bat, no unit ------
R112_W="$R112/win-both-noui"; profile_home "$R112_W"
R112_W_STUB="$TMP/r112-stub-win-a"; R112_W_LOG="$R112/win-a.schtasks"; R112_W_SNAP="$R112/win-a.access"
r112_win_stub "$R112_W_STUB" "$R112_W_LOG" "$R112_W_SNAP" "$R112_W/.config/corral/access"
env HOME="$R112_W" PATH="$R112_W_STUB:$STUB:$PATH" CORRAL_UI_JAR="$UI_JAR" bash "$SRC/install.sh" \
  --profile both --no-ui --java "$FAKE_JAVA" --adb "$R112_W/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$R112_W" </dev/null >"$R112/win-noui.log" 2>&1; rc_w112=$?
dump_on_fail "$rc_w112" "$R112/win-noui.log"
R112_W_BAT="$R112_W/bin/corral-daemon.bat"
R112_W_ACCESS="$R112_W/.config/corral/access"
check "112 Windows both --no-ui: exits 0" test "$rc_w112" -eq 0
check "112 Windows both --no-ui: writes ~/bin/corral-daemon.bat carrying CORRAL_ADB and the daemon jar, no token key" bash -c \
  "[ -f '$R112_W_BAT' ] && grep -qF 'set \"CORRAL_ADB=' '$R112_W_BAT' && grep -qF 'corral-daemon-all.jar' '$R112_W_BAT' && ! grep -qE 'CORRAL_RULE_TOKEN|CORRAL_MONITOR_TOKEN' '$R112_W_BAT' && ! grep -q 'CORRAL_UDS_PATH' '$R112_W_BAT'"
check "112 Windows both --no-ui: creates/refreshes CorralDaemon for onlogon and runs it" bash -c \
  "grep -qF -- '/create /tn CorralDaemon /tr ' '$R112_W_LOG' && grep -qF -- '/sc onlogon /rl LIMITED /f' '$R112_W_LOG' && grep -qF -- '/run /tn CorralDaemon' '$R112_W_LOG'"
check "112 Windows both --no-ui: creates NO systemd unit and makes NO systemctl call" bash -c \
  "[ ! -e '$R112_W/.config/systemd/user/corral.service' ] && [ ! -s '$R112_W_LOG.systemctl' ] && ! grep -q '^systemctl' '$R112_W_LOG.systemctl' 2>/dev/null"
check "112 Windows both --no-ui: --no-ui installs no console jar and no corral-ui.bat launcher" bash -c \
  "[ ! -e '$R112_W/.corral/corral-ui-all.jar' ] && [ ! -e '$R112_W/bin/corral-ui.bat' ]"
check "112 Windows both --no-ui: access file carries both 43-char tokens (Windows inherits profile ACL; no mode bit claimed)" \
  r112_token_shapes_ok "$R112_W_ACCESS"
R112_W_TOKENS=$(r112_tokens "$R112_W_ACCESS")
R112_W_RULE=${R112_W_TOKENS%% *}; R112_W_MON=${R112_W_TOKENS#* }
check "112 Windows credential ordering: access file with both tokens existed BEFORE schtasks /create" bash -c \
  "[ -s '$R112_W_SNAP' ] && cmp -s '$R112_W_SNAP' '$R112_W_ACCESS'"
check "112 Windows both --no-ui: neither token appears in the launcher, daemon.env, tree, service definition or install log" bash -c \
  "r112_token_only_in_access() { local hits; hits=\$(grep -Rl -- \"\$2\" \"\$1\" 2>/dev/null | grep -vxF \"\$1/.config/corral/access\" || true); [ -z \"\$hits\" ]; } && r112_token_only_in_access '$R112_W' '$R112_W_RULE' && r112_token_only_in_access '$R112_W' '$R112_W_MON' && ! grep -q '$R112_W_RULE' '$R112/win-noui.log' && ! grep -q '$R112_W_MON' '$R112/win-noui.log' && ! grep -qE 'TOKEN' '$R112_W/.config/corral/daemon.env'"
check "112 Windows connector: default install emits no CORRAL_UDS_PATH/unix connector and no Windows UDS warning" bash -c \
  "! grep -q 'CORRAL_UDS_PATH' '$R112_W_BAT' '$R112/win-noui.log' && ! grep -qF -- 'CORRAL_UDS_PATH' '$R112_W_LOG'"

# --- Windows: row-31 skip for corral-daemon.bat (unchanged launcher is not rewritten) and tokens kept -
R112_W_BEFORE=$(stat_bat "$R112_W_BAT"); sleep 1
env HOME="$R112_W" PATH="$R112_W_STUB:$STUB:$PATH" CORRAL_UI_JAR="$UI_JAR" bash "$SRC/install.sh" \
  --profile both --no-ui --java "$FAKE_JAVA" --adb "$R112_W/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$R112_W" </dev/null >"$R112/win-noui2.log" 2>&1; rc_w112b=$?
dump_on_fail "$rc_w112b" "$R112/win-noui2.log"
check "112 Windows launcher freeze: unchanged re-install exits 0 and does not rewrite corral-daemon.bat (same inode + mtime)" bash -c \
  "[ '$rc_w112b' -eq 0 ] && [ \"\$(stat -c '%i %Y' '$R112_W_BAT')\" = '$R112_W_BEFORE' ]"
check "112 Windows tokens: re-install preserves both access tokens byte-for-byte (fill-missing-only)" bash -c \
  "r112_tokens() { local r m; r=\$(sed -n 's/^CORRAL_RULE_TOKEN=//p' \"\$1\" 2>/dev/null | head -1); m=\$(sed -n 's/^CORRAL_MONITOR_TOKEN=//p' \"\$1\" 2>/dev/null | head -1); [ -n \"\$r\" ] && [ -n \"\$m\" ] && printf '%s %s\n' \"\$r\" \"\$m\"; } && [ \"\$(r112_tokens '$R112_W_ACCESS')\" = '$R112_W_RULE $R112_W_MON' ]"

# --- Windows: a Windows daemon.env carrying CORRAL_UDS_PATH warns and falls back to loopback TCP -
R112_WU="$R112/win-uds"; profile_home "$R112_WU"
mkdir -p "$R112_WU/.config/corral"
printf 'CORRAL_UDS_PATH=C:/tmp/corral.sock\n' > "$R112_WU/.config/corral/daemon.env"
R112_WU_STUB="$TMP/r112-stub-win-uds"
r112_win_stub "$R112_WU_STUB" "$R112/win-uds.schtasks" "$R112/win-uds.access" "$R112_WU/.config/corral/access"
env HOME="$R112_WU" PATH="$R112_WU_STUB:$STUB:$PATH" bash "$SRC/install.sh" \
  --profile both --no-ui --java "$FAKE_JAVA" --adb "$R112_WU/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$R112_WU" </dev/null >"$R112/win-uds.log" 2>&1; rc_wu=$?
dump_on_fail "$rc_wu" "$R112/win-uds.log"
check "112 Windows connector: daemon.env CORRAL_UDS_PATH prints a named POSIX-only warning with TCP-loopback fallback and still installs the task" bash -c \
  "[ '$rc_wu' -eq 0 ] && grep -q 'WARNING: CORRAL_UDS_PATH' '$R112/win-uds.log' && grep -q 'POSIX-only' '$R112/win-uds.log' && grep -q '127.0.0.1' '$R112/win-uds.log' && grep -qF -- '/create /tn CorralDaemon' '$R112/win-uds.schtasks'"
check "112 Windows connector: never emits CORRAL_UDS_PATH into the launcher, task action, unit or install files (operator daemon.env stays intact)" bash -c \
  "! grep -q 'CORRAL_UDS_PATH' '$R112_WU/bin/corral-daemon.bat' && ! grep -qF -- 'CORRAL_UDS_PATH' '$R112/win-uds.schtasks' && [ ! -e '$R112_WU/.config/systemd/user/corral.service' ] && grep -qx 'CORRAL_UDS_PATH=C:/tmp/corral.sock' '$R112_WU/.config/corral/daemon.env'"

# --- agent and monitor never install or invoke a service on either OS -----------------------------
R112_PA="$R112/posix-agent"; profile_home "$R112_PA"
R112_PA_STUB="$TMP/r112-stub-posix-agent"; R112_PA_LOG="$R112/posix-agent.service"
r112_posix_stub "$R112_PA_STUB" "$R112_PA_LOG" "$R112_PA_LOG.snap" "$R112_PA/.config/corral/access"
env HOME="$R112_PA" PATH="$R112_PA_STUB:$STUB:$PATH" bash "$SRC/install.sh" \
  --profile agent --java "$FAKE_JAVA" --adb "$R112_PA/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$R112_PA" --url "http://corral-lab:8798" >"$R112/posix-agent.log" 2>&1; rc_pa112=$?
dump_on_fail "$rc_pa112" "$R112/posix-agent.log"
check "112 POSIX agent: installs the device-host matrix and invokes no service command (no systemctl, no schtasks, no unit, no daemon.env)" bash -c \
  "[ '$rc_pa112' -eq 0 ] && [ ! -e '$R112_PA/.config/systemd/user/corral.service' ] && [ ! -e '$R112_PA/.config/corral/daemon.env' ] && [ ! -e '$R112_PA/bin/corral-daemon.bat' ] && [ ! -s '$R112_PA_LOG' ] && [ ! -s '$R112_PA_LOG.schtasks' ]"

R112_PM="$R112/posix-monitor"; profile_home "$R112_PM"
R112_PM_STUB="$TMP/r112-stub-posix-monitor"; R112_PM_LOG="$R112/posix-monitor.service"
r112_posix_stub "$R112_PM_STUB" "$R112_PM_LOG" "$R112_PM_LOG.snap" "$R112_PM/.config/corral/access"
env HOME="$R112_PM" PATH="$R112_PM_STUB:$STUB:$PATH" CORRAL_UI_JAR="$UI_JAR" bash "$SRC/install.sh" \
  --profile monitor --java "$FAKE_JAVA" --jar "$JAR" --home "$R112_PM" --ui \
  --url "http://corral-lab:8798" --monitor-token "$R112_MON" >"$R112/posix-monitor.log" 2>&1; rc_pm112=$?
dump_on_fail "$rc_pm112" "$R112/posix-monitor.log"
check "112 POSIX monitor: installs console only and invokes no service command; no unit, daemon.env or access file" bash -c \
  "[ '$rc_pm112' -eq 0 ] && [ -x '$R112_PM/bin/corral-ui' ] && [ ! -e '$R112_PM/.config/systemd/user/corral.service' ] && [ ! -e '$R112_PM/.config/corral/daemon.env' ] && [ ! -e '$R112_PM/.config/corral/access' ] && [ ! -s '$R112_PM_LOG' ] && [ ! -s '$R112_PM_LOG.schtasks' ]"

R112_WA="$R112/win-agent"; profile_home "$R112_WA"
R112_WA_STUB="$TMP/r112-stub-win-agent"; R112_WA_LOG="$R112/win-agent.schtasks"
r112_win_stub "$R112_WA_STUB" "$R112_WA_LOG" "$R112_WA_LOG.snap" "$R112_WA/.config/corral/access"
env HOME="$R112_WA" PATH="$R112_WA_STUB:$STUB:$PATH" bash "$SRC/install.sh" \
  --profile agent --java "$FAKE_JAVA" --adb "$R112_WA/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$R112_WA" --url "http://corral-lab:8798" >"$R112/win-agent.log" 2>&1; rc_wa112=$?
dump_on_fail "$rc_wa112" "$R112/win-agent.log"
check "112 Windows agent: creates/modifies no CorralDaemon task and no unit/launcher/daemon.env (host detection query allowed)" bash -c \
  "[ '$rc_wa112' -eq 0 ] && ! grep -qE '/create|/delete|/end|/run' '$R112_WA_LOG' && [ ! -s '$R112_WA_LOG.systemctl' ] && [ ! -e '$R112_WA/bin/corral-daemon.bat' ] && [ ! -e '$R112_WA/bin/corral-ui.bat' ] && [ ! -e '$R112_WA/.corral/corral-ui-all.jar' ] && [ ! -e '$R112_WA/.config/systemd/user/corral.service' ] && [ ! -e '$R112_WA/.config/corral/daemon.env' ]"

R112_WM="$R112/win-monitor"; profile_home "$R112_WM"
R112_WM_STUB="$TMP/r112-stub-win-monitor"; R112_WM_LOG="$R112/win-monitor.schtasks"
r112_win_stub "$R112_WM_STUB" "$R112_WM_LOG" "$R112_WM_LOG.snap" "$R112_WM/.config/corral/access"
env HOME="$R112_WM" PATH="$R112_WM_STUB:$STUB:$PATH" CORRAL_UI_JAR="$UI_JAR" bash "$SRC/install.sh" \
  --profile monitor --java "$FAKE_JAVA" --jar "$JAR" --home "$R112_WM" --ui \
  --url "http://corral-lab:8798" --monitor-token "$R112_MON" >"$R112/win-monitor.log" 2>&1; rc_wm112=$?
dump_on_fail "$rc_wm112" "$R112/win-monitor.log"
check "112 Windows monitor: installs the console jar and generated corral-ui.bat only and invokes no service command (no schtasks, no systemctl, no unit/daemon launcher/daemon.env/access)" bash -c \
  "[ '$rc_wm112' -eq 0 ] && [ -f '$R112_WM/.corral/corral-ui-all.jar' ] && [ -f '$R112_WM/bin/corral-ui.bat' ] && grep -qF 'rem corral ui launcher' '$R112_WM/bin/corral-ui.bat' && [ ! -s '$R112_WM_LOG' ] && [ ! -s '$R112_WM_LOG.systemctl' ] && [ ! -e '$R112_WM/.config/systemd/user/corral.service' ] && [ ! -e '$R112_WM/bin/corral-daemon.bat' ] && [ ! -e '$R112_WM/.config/corral/daemon.env' ] && [ ! -e '$R112_WM/.config/corral/access' ]"

# --- profile-scoped uninstall leaves a coexisting host install byte-identical --------------------
R112_UN="$R112/posix-coexist"; profile_home "$R112_UN"
R112_UN_STUB="$TMP/r112-stub-posix-un"; R112_UN_LOG="$R112/posix-un.service"
r112_posix_stub "$R112_UN_STUB" "$R112_UN_LOG" "$R112_UN_LOG.snap" "$R112_UN/.config/corral/access"
env HOME="$R112_UN" PATH="$R112_UN_STUB:$STUB:$PATH" bash "$SRC/install.sh" \
  --profile both --no-ui --java "$FAKE_JAVA" --adb "$R112_UN/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$R112_UN" >"$R112/posix-coexist-host.log" 2>&1; rc_unh=$?
dump_on_fail "$rc_unh" "$R112/posix-coexist-host.log"
env HOME="$R112_UN" PATH="$R112_UN_STUB:$STUB:$PATH" bash "$SRC/install.sh" \
  --profile agent --java "$FAKE_JAVA" --adb "$R112_UN/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$R112_UN" --url "http://corral-lab:8798" >"$R112/posix-coexist-agent.log" 2>&1; rc_una=$?
dump_on_fail "$rc_una" "$R112/posix-coexist-agent.log"
rm -f "$R112_UN_LOG" "$R112_UN_LOG.schtasks"
R112_UN_BEFORE=$(cd "$R112_UN" && sha256sum .config/systemd/user/corral.service .config/corral/daemon.env .config/corral/access .corral/corral-daemon-all.jar | sort)
env HOME="$R112_UN" PATH="$R112_UN_STUB:$STUB:$PATH" bash "$SRC/install.sh" \
  --profile agent --home "$R112_UN" --uninstall >"$R112/posix-coexist-unagent.log" 2>&1; rc_unua=$?
dump_on_fail "$rc_unua" "$R112/posix-coexist-unagent.log"
R112_UN_AFTER=$(cd "$R112_UN" && sha256sum .config/systemd/user/corral.service .config/corral/daemon.env .config/corral/access .corral/corral-daemon-all.jar | sort)
check "112 POSIX profile-scoped uninstall: --profile agent --uninstall leaves host unit/daemon.env/access/daemon jar byte-identical and calls no service command" bash -c \
  "[ '$rc_unua' -eq 0 ] && [ \"\$1\" = \"\$2\" ] && [ ! -s '$R112_UN_LOG' ] && [ ! -s '$R112_UN_LOG.schtasks' ]" _ "$R112_UN_BEFORE" "$R112_UN_AFTER"
env HOME="$R112_UN" PATH="$R112_UN_STUB:$STUB:$PATH" bash "$SRC/install.sh" \
  --profile monitor --java "$FAKE_JAVA" --jar "$JAR" --home "$R112_UN" --ui \
  --url "http://corral-lab:8798" --monitor-token "$R112_MON" >>"$R112/posix-coexist-monitor.log" 2>&1; rc_unm=$?
dump_on_fail "$rc_unm" "$R112/posix-coexist-monitor.log"
rm -f "$R112_UN_LOG" "$R112_UN_LOG.schtasks"
R112_UN_M_BEFORE=$(cd "$R112_UN" && sha256sum .config/systemd/user/corral.service .config/corral/daemon.env .config/corral/access .corral/corral-daemon-all.jar | sort)
env HOME="$R112_UN" PATH="$R112_UN_STUB:$STUB:$PATH" bash "$SRC/install.sh" \
  --profile monitor --home "$R112_UN" --uninstall >"$R112/posix-coexist-unmon.log" 2>&1; rc_unum=$?
dump_on_fail "$rc_unum" "$R112/posix-coexist-unmon.log"
R112_UN_M_AFTER=$(cd "$R112_UN" && sha256sum .config/systemd/user/corral.service .config/corral/daemon.env .config/corral/access .corral/corral-daemon-all.jar | sort)
check "112 POSIX profile-scoped uninstall: --profile monitor --uninstall leaves host unit/daemon.env/access/daemon jar byte-identical and calls no service command" bash -c \
  "[ '$rc_unum' -eq 0 ] && [ \"\$1\" = \"\$2\" ] && [ ! -s '$R112_UN_LOG' ] && [ ! -s '$R112_UN_LOG.schtasks' ]" _ "$R112_UN_M_BEFORE" "$R112_UN_M_AFTER"

# Windows profile-scoped uninstall: host task/launcher/access/daemon.env stay byte-identical.
R112_WUN="$R112/win-coexist"; profile_home "$R112_WUN"
R112_WUN_STUB="$TMP/r112-stub-win-un"; R112_WUN_LOG="$R112/win-un.schtasks"
r112_win_stub "$R112_WUN_STUB" "$R112_WUN_LOG" "$R112_WUN_LOG.snap" "$R112_WUN/.config/corral/access"
env HOME="$R112_WUN" PATH="$R112_WUN_STUB:$STUB:$PATH" bash "$SRC/install.sh" \
  --profile both --no-ui --java "$FAKE_JAVA" --adb "$R112_WUN/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$R112_WUN" >"$R112/win-coexist-host.log" 2>&1; rc_wunh=$?
dump_on_fail "$rc_wunh" "$R112/win-coexist-host.log"
mkdir -p "$R112_WUN/.config/systemd/user"
printf 'SENTINEL-UNIT\n' > "$R112_WUN/.config/systemd/user/corral.service"
env HOME="$R112_WUN" PATH="$R112_WUN_STUB:$STUB:$PATH" CORRAL_UI_JAR="$UI_JAR" bash "$SRC/install.sh" \
  --profile monitor --java "$FAKE_JAVA" --jar "$JAR" --home "$R112_WUN" --ui \
  --url "http://corral-lab:8798" --monitor-token "$R112_MON" >"$R112/win-coexist-monitor.log" 2>&1; rc_wunm=$?
dump_on_fail "$rc_wunm" "$R112/win-coexist-monitor.log"
check "114 Windows coexist: the monitor install adds corral-ui.bat beside the host task/launcher" bash -c \
  "[ '$rc_wunm' -eq 0 ] && [ -f '$R112_WUN/bin/corral-ui.bat' ] && [ -f '$R112_WUN/bin/corral-daemon.bat' ]"
rm -f "$R112_WUN_LOG" "$R112_WUN_LOG.systemctl"
R112_WUN_BEFORE=$(cd "$R112_WUN" && sha256sum bin/corral-daemon.bat .config/corral/daemon.env .config/corral/access .corral/corral-daemon-all.jar .config/systemd/user/corral.service | sort)
env HOME="$R112_WUN" PATH="$R112_WUN_STUB:$STUB:$PATH" bash "$SRC/install.sh" \
  --profile monitor --home "$R112_WUN" --uninstall >"$R112/win-coexist-unmon.log" 2>&1; rc_wunum=$?
dump_on_fail "$rc_wunum" "$R112/win-coexist-unmon.log"
R112_WUN_AFTER=$(cd "$R112_WUN" && sha256sum bin/corral-daemon.bat .config/corral/daemon.env .config/corral/access .corral/corral-daemon-all.jar .config/systemd/user/corral.service | sort)
check "112 Windows profile-scoped uninstall: --profile monitor --uninstall removes the monitor launcher, leaves the host task/launcher/access/daemon.env/jar/unit byte-identical and makes no service call" bash -c \
  "[ '$rc_wunum' -eq 0 ] && [ \"\$1\" = \"\$2\" ] && [ ! -e '$R112_WUN/bin/corral-ui.bat' ] && grep '^Removed:' '$R112/win-coexist-unmon.log' | grep -qF '~/bin/corral-ui.bat' && [ ! -s '$R112_WUN_LOG' ] && [ ! -s '$R112_WUN_LOG.systemctl' ]" _ "$R112_WUN_BEFORE" "$R112_WUN_AFTER"

# --- bare uninstall cross-OS non-interference: each OS removes only its own artifacts -----------
R112_FULL="$R112/posix-full"; profile_home "$R112_FULL"
R112_FULL_STUB="$TMP/r112-stub-posix-full"; R112_FULL_LOG="$R112/posix-full.service"
r112_posix_stub "$R112_FULL_STUB" "$R112_FULL_LOG" "$R112_FULL_LOG.snap" "$R112_FULL/.config/corral/access"
env HOME="$R112_FULL" PATH="$R112_FULL_STUB:$STUB:$PATH" bash "$SRC/install.sh" \
  --profile both --no-ui --java "$FAKE_JAVA" --adb "$R112_FULL/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$R112_FULL" >"$R112/posix-full-install.log" 2>&1; rc_full_i=$?
dump_on_fail "$rc_full_i" "$R112/posix-full-install.log"
rm -f "$R112_FULL_LOG" "$R112_FULL_LOG.schtasks"
env HOME="$R112_FULL" PATH="$R112_FULL_STUB:$STUB:$PATH" bash "$SRC/install.sh" \
  --home "$R112_FULL" --uninstall >"$R112/posix-full-uninstall.log" 2>&1; rc_full_u=$?
dump_on_fail "$rc_full_u" "$R112/posix-full-uninstall.log"
check "112 POSIX bare uninstall: stops/disables and reloads the unit, removes it, and makes no schtasks call" bash -c \
  "[ '$rc_full_u' -eq 0 ] && grep -q 'disable --now corral' '$R112_FULL_LOG' && grep -q 'daemon-reload' '$R112_FULL_LOG' && [ ! -s '$R112_FULL_LOG.schtasks' ] && [ ! -e '$R112_FULL/.config/systemd/user/corral.service' ] && [ ! -e '$R112_FULL/.config/corral/daemon.env' ] && [ ! -e '$R112_FULL/bin/corral-daemon.bat' ]"

R112_WFULL="$R112/win-full"; profile_home "$R112_WFULL"
R112_WFULL_STUB="$TMP/r112-stub-win-full"; R112_WFULL_LOG="$R112/win-full.schtasks"
r112_win_stub "$R112_WFULL_STUB" "$R112_WFULL_LOG" "$R112_WFULL_LOG.snap" "$R112_WFULL/.config/corral/access"
env HOME="$R112_WFULL" PATH="$R112_WFULL_STUB:$STUB:$PATH" bash "$SRC/install.sh" \
  --profile both --no-ui --java "$FAKE_JAVA" --adb "$R112_WFULL/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$R112_WFULL" >"$R112/win-full-install.log" 2>&1; rc_wfull_i=$?
dump_on_fail "$rc_wfull_i" "$R112/win-full-install.log"
mkdir -p "$R112_WFULL/.config/systemd/user"
printf 'SENTINEL-UNIT\n' > "$R112_WFULL/.config/systemd/user/corral.service"
rm -f "$R112_WFULL_LOG" "$R112_WFULL_LOG.systemctl"
env HOME="$R112_WFULL" PATH="$R112_WFULL_STUB:$STUB:$PATH" bash "$SRC/install.sh" \
  --home "$R112_WFULL" --uninstall >"$R112/win-full-uninstall.log" 2>&1; rc_wfull_u=$?
dump_on_fail "$rc_wfull_u" "$R112/win-full-uninstall.log"
check "112 Windows bare uninstall: ends/deletes our task, removes our launcher, never invokes systemctl and never removes a systemd unit" bash -c \
  "[ '$rc_wfull_u' -eq 0 ] && grep -qF -- '/end /tn CorralDaemon' '$R112_WFULL_LOG' && grep -qF -- '/delete /tn CorralDaemon /f' '$R112_WFULL_LOG' && [ ! -s '$R112_WFULL_LOG.systemctl' ] && [ ! -e '$R112_WFULL/bin/corral-daemon.bat' ] && [ \"\$(cat '$R112_WFULL/.config/systemd/user/corral.service')\" = 'SENTINEL-UNIT' ]"
check "112 Windows bare uninstall: summary names the Scheduled Task and the launcher as removed" bash -c \
  "line=\$(grep '^Removed:' '$R112/win-full-uninstall.log'); printf '%s' \"\$line\" | grep -qF 'Scheduled Task CorralDaemon' && printf '%s' \"\$line\" | grep -qF '~/bin/corral-daemon.bat'"

# --- CORRAL_REMOTE_ENABLE tripwire still refuses before service activation on both paths --------
R112_RP="$R112/posix-remote"; profile_home "$R112_RP"
mkdir -p "$R112_RP/.config/corral" "$R112_RP/.config/corral/access"
printf 'CORRAL_REMOTE_ENABLE=on\n' > "$R112_RP/.config/corral/daemon.env"
R112_RP_STUB="$TMP/r112-stub-posix-remote"; R112_RP_LOG="$R112/posix-remote.service"
r112_posix_stub "$R112_RP_STUB" "$R112_RP_LOG" "$R112_RP_LOG.snap" "$R112_RP/.config/corral/access"
env HOME="$R112_RP" PATH="$R112_RP_STUB:$STUB:$PATH" bash "$SRC/install.sh" \
  --profile both --no-ui --java "$FAKE_JAVA" --adb "$R112_RP/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$R112_RP" >"$R112/posix-remote.log" 2>&1; rc_rp=$?
check "112 POSIX CORRAL_REMOTE_ENABLE: refuses with an unusable access file before the service is written or activated" bash -c \
  "[ '$rc_rp' -ne 0 ] && grep -q 'CORRAL_REMOTE_ENABLE is set in daemon.env but the access file has no usable tokens' '$R112/posix-remote.log' && [ ! -e '$R112_RP/.config/systemd/user/corral.service' ] && [ ! -s '$R112_RP_LOG' ]"

R112_RW="$R112/win-remote"; profile_home "$R112_RW"
mkdir -p "$R112_RW/.config/corral" "$R112_RW/.config/corral/access"
printf 'CORRAL_REMOTE_ENABLE=on\n' > "$R112_RW/.config/corral/daemon.env"
R112_RW_STUB="$TMP/r112-stub-win-remote"; R112_RW_LOG="$R112/win-remote.schtasks"
r112_win_stub "$R112_RW_STUB" "$R112_RW_LOG" "$R112_RW_LOG.snap" "$R112_RW/.config/corral/access"
env HOME="$R112_RW" PATH="$R112_RW_STUB:$STUB:$PATH" bash "$SRC/install.sh" \
  --profile both --no-ui --java "$FAKE_JAVA" --adb "$R112_RW/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$R112_RW" >"$R112/win-remote.log" 2>&1; rc_rw=$?
check "112 Windows CORRAL_REMOTE_ENABLE: refuses with an unusable access file before the task is created (no /create)" bash -c \
  "[ '$rc_rw' -ne 0 ] && grep -q 'CORRAL_REMOTE_ENABLE is set in daemon.env but the access file has no usable tokens' '$R112/win-remote.log' && ! grep -qF -- '/create /tn CorralDaemon' '$R112_RW_LOG' && [ ! -e '$R112_RW/bin/corral-daemon.bat' ]"
# ===== ROW 114: Windows console launcher (~/bin/corral-ui.bat) ===============================
# A Windows monitor or both install with the UI generates ~/bin/corral-ui.bat: CRLF batch text
# that runs the detected absolute JDK through start "" with -jar on the installed
# ~/.corral/corral-ui-all.jar, forwards %* arguments, and exits 0 at once so the console closes.
# Piped stdin is not forwarded by start: the monitor-token handoff pipes directly into the pinned
# javaw binary in the installer summary. It carries the MARKER_UI_BAT marker, is never rewritten
# when the bytes are unchanged (row 31), refuses cmd_unspellable paths, and uninstall removes it
# only with the marker. It bakes no token and no URL -- the console resolves the URL from the
# record. The emitted launcher is simulated (uname stub); the direct handoff has a runtime row.
R114="$TMP/row114"; mkdir -p "$R114"
R114_TOKEN=$(printf 'T%.0s' $(seq 1 43))
R114_URL="http://corral-lab:8798"

r114_install() { # r114_install <stub-dir> <home> <log> <java> [args...]
  local stub="$1" home="$2" log="$3" java="$4"; shift 4
  env HOME="$home" PATH="$stub:$STUB:$PATH" CORRAL_UI_JAR="$UI_JAR" \
    bash "$SRC/install.sh" --java "$java" --jar "$JAR" --home "$home" "$@" </dev/null >"$log" 2>&1
}
r114_uninstall() { # r114_uninstall <stub-dir> <home> <log> [args...]
  local stub="$1" home="$2" log="$3"; shift 3
  env HOME="$home" PATH="$stub:$STUB:$PATH" \
    bash "$SRC/install.sh" --home "$home" --uninstall "$@" </dev/null >"$log" 2>&1
}
r114_bat_crlf() { # <bat>: every line ends CRLF and the first line is exactly `@echo off\r\n`
  local bat="$1"
  [ "$(wc -l < "$bat" | tr -d ' ')" -gt 0 ] && \
    [ "$(grep -c $'\r$' "$bat")" = "$(wc -l < "$bat" | tr -d ' ')" ] && \
    [ "$(head -1 "$bat" | od -An -tx1 | tr -d ' \n')" = "406563686f206f66660d0a" ]
}
R114_STUB="$TMP/r114-stub-win"
rm -rf "$R114_STUB"
r112_win_stub "$R114_STUB" "$R114/win.schtasks" "$R114/win.access-snap" "$R114/no-access"

# --- monitor (console-only): launcher content, no POSIX/desktop/daemon artifacts ----------------
R114_MON="$R114/home-mon"; profile_home "$R114_MON"
: > "$R114/win.schtasks"; : > "$R114/win.schtasks.systemctl"
r114_install "$R114_STUB" "$R114_MON" "$R114/mon.log" "$FAKE_JAVA" --profile monitor --ui; rc_r114_m=$?
dump_on_fail "$rc_r114_m" "$R114/mon.log"
R114_MON_JAVA_WIN="$(winp "$FAKE_JAVA")"
R114_MON_JAR_WIN="$(winp "$R114_MON/.corral/corral-ui-all.jar")"
check "114 monitor win: --profile monitor --ui exits 0" test "$rc_r114_m" -eq 0
check "114 monitor win: creates ~/bin/corral-ui.bat and the console jar" bash -c \
  "[ -f '$R114_MON/bin/corral-ui.bat' ] && [ -f '$R114_MON/.corral/corral-ui-all.jar' ]"
check "114 monitor win: launcher is CRLF batch text starting with @echo off" r114_bat_crlf "$R114_MON/bin/corral-ui.bat"
check "114 monitor win: launcher carries the marker and setlocal" bash -c \
  "grep -qF 'rem corral ui launcher' '$R114_MON/bin/corral-ui.bat' && grep -qF 'setlocal' '$R114_MON/bin/corral-ui.bat' && grep -qF 'rem start returns immediately and masks a bad javaw (no console error); exit /b 0 is intentional' '$R114_MON/bin/corral-ui.bat'"
check "114 monitor win: launcher starts the ABSOLUTE detected JDK with -jar on the ABSOLUTE installed jar and forwards %*" \
  grep -qF "start \"\" \"$R114_MON_JAVA_WIN\" -jar \"$R114_MON_JAR_WIN\" %*" "$R114_MON/bin/corral-ui.bat"
check "114 monitor win: the launcher invocation begins with start \"\" so the console closes immediately" \
  grep -qE '^start "" "' "$R114_MON/bin/corral-ui.bat"
check "114 monitor win: launcher has no PATH/JAVA_HOME java lookup, no daemon jar and exits 0 after start" bash -c \
  "! grep -qE '^[[:space:]]*(java|javaw)(\\.exe)?[[:space:]]|%JAVA_HOME%|%CORRAL_JAVA%|:find_java|CORRAL_ADB|corral-daemon-all\\.jar' '$R114_MON/bin/corral-ui.bat' && grep -qF 'exit /b 0' '$R114_MON/bin/corral-ui.bat' && ! grep -qF 'exit /b %errorlevel%' '$R114_MON/bin/corral-ui.bat'"
check "114 monitor win: no POSIX shim, desktop launcher, daemon artifacts, Start Menu artifact or temp file" bash -c \
  "[ ! -e '$R114_MON/bin/corral-ui' ] && [ ! -e '$R114_MON/.local/share/applications/corral-ui.desktop' ] && [ ! -e '$R114_MON/.corral/corral-daemon-all.jar' ] && [ ! -e '$R114_MON/bin/corral-daemon.bat' ] && [ ! -e '$R114_MON/bin/corral.bat' ] && [ ! -e '$R114_MON/.config/corral/access' ] && [ ! -e '$R114_MON/.config/corral/daemon.env' ] && [ ! -e '$R114_MON/AppData/Roaming/Microsoft/Windows/Start Menu' ] && ! ls '$R114_MON/bin' | grep -q 'corral-ui\\.bat\\.tmp'"
check "114 monitor win: summary names ~/bin/corral-ui.bat and no stale no-launcher text" bash -c \
  "grep -qF '~/bin/corral-ui.bat' '$R114/mon.log' && ! grep -q 'no corral-ui shim' '$R114/mon.log' && ! grep -qF 'app-grid launcher' '$R114/mon.log'"
check "114 monitor win: makes no schtasks or systemctl call" bash -c \
  "[ ! -s '$R114/win.schtasks' ] && [ ! -s '$R114/win.schtasks.systemctl' ]"

# --- console launcher javaw preference: use javaw.exe beside java.exe, fall back to java.exe ------
R114_JAVAW_JDK="$TMP/r114-jdk-javaw/bin"; mkdir -p "$R114_JAVAW_JDK"
cp "$FAKE_JAVA" "$R114_JAVAW_JDK/java.exe"; cp "$FAKE_JAVA" "$R114_JAVAW_JDK/javaw.exe"
chmod +x "$R114_JAVAW_JDK/java.exe" "$R114_JAVAW_JDK/javaw.exe"
R114_JAVAW="$R114/home-javaw-ui"; profile_home "$R114_JAVAW"
: > "$R114/win.schtasks"; : > "$R114/win.schtasks.systemctl"
r114_install "$R114_STUB" "$R114_JAVAW" "$R114/javaw-ui.log" "$R114_JAVAW_JDK/java.exe" --profile monitor --ui; rc_r114_jw=$?
dump_on_fail "$rc_r114_jw" "$R114/javaw-ui.log"
R114_JAVAW_EXE_WIN="$(winp "$R114_JAVAW_JDK/javaw.exe")"
R114_JAVAW_JAVA_WIN="$(winp "$R114_JAVAW_JDK/java.exe")"
R114_JAVAW_JAR_WIN="$(winp "$R114_JAVAW/.corral/corral-ui-all.jar")"
check "114 javaw win: monitor install exits 0 and writes corral-ui.bat" bash -c \
  "[ '$rc_r114_jw' -eq 0 ] && [ -f '$R114_JAVAW/bin/corral-ui.bat' ]"
check "114 javaw win: launcher starts javaw.exe beside the detected java.exe against the absolute jar" bash -c \
  "grep -qF 'start \"\" \"$R114_JAVAW_EXE_WIN\" -jar \"$R114_JAVAW_JAR_WIN\" %*' '$R114_JAVAW/bin/corral-ui.bat' && ! grep -qF '\"$R114_JAVAW_JAVA_WIN\"' '$R114_JAVAW/bin/corral-ui.bat'"
check "114 javaw win: UI launcher has no daemon.log redirect" bash -c \
  "! grep -q 'daemon.log' '$R114_JAVAW/bin/corral-ui.bat' && ! grep -q '>>' '$R114_JAVAW/bin/corral-ui.bat'"
check "114 javaw win: generated launcher text is ASCII-only" bash -c \
  "[ -z \"\$(LC_ALL=C tr -d '\\000-\\177' < '$R114_JAVAW/bin/corral-ui.bat')\" ]"

R114_JAVAONLY_JDK="$TMP/r114-jdk-javaonly/bin"; mkdir -p "$R114_JAVAONLY_JDK"
cp "$FAKE_JAVA" "$R114_JAVAONLY_JDK/java.exe"; chmod +x "$R114_JAVAONLY_JDK/java.exe"
R114_JAVAONLY="$R114/home-javaonly-ui"; profile_home "$R114_JAVAONLY"
: > "$R114/win.schtasks"; : > "$R114/win.schtasks.systemctl"
r114_install "$R114_STUB" "$R114_JAVAONLY" "$R114/javaonly-ui.log" "$R114_JAVAONLY_JDK/java.exe" --profile monitor --ui; rc_r114_jo=$?
dump_on_fail "$rc_r114_jo" "$R114/javaonly-ui.log"
R114_JAVAONLY_EXE_WIN="$(winp "$R114_JAVAONLY_JDK/java.exe")"
R114_JAVAONLY_JAR_WIN="$(winp "$R114_JAVAONLY/.corral/corral-ui-all.jar")"
check "114 javaw win: without javaw.exe the launcher falls back to the detected java.exe" bash -c \
  "[ '$rc_r114_jo' -eq 0 ] && grep -qF 'start \"\" \"$R114_JAVAONLY_EXE_WIN\" -jar \"$R114_JAVAONLY_JAR_WIN\" %*' '$R114_JAVAONLY/bin/corral-ui.bat' && ! grep -q 'javaw.exe' '$R114_JAVAONLY/bin/corral-ui.bat'"

# --- monitor preset (row 110): record URL, transient token, launcher handoff, token absence -----
R114_MW="$R114/home-mon-preset"; profile_home "$R114_MW"
: > "$R114/win.schtasks"; : > "$R114/win.schtasks.systemctl"
r114_install "$R114_STUB" "$R114_MW" "$R114/mon-preset.log" "$FAKE_JAVA" \
  --profile monitor --url "$R114_URL" --monitor-token "$R114_TOKEN" --ui; rc_r114_mp=$?
dump_on_fail "$rc_r114_mp" "$R114/mon-preset.log"
R114_MW_JAVA_WIN="$(winp "$FAKE_JAVA")"
R114_MW_JAR_WIN="$(winp "$R114_MW/.corral/corral-ui-all.jar")"
check "114 monitor preset win: exits 0 and writes the two-line ~/.config/corral/url record" bash -c \
  "[ '$rc_r114_mp' -eq 0 ] && printf 'CORRAL_URL=$R114_URL\nADB_SERVER_SOCKET=tcp:corral-lab:5037\n' | cmp -s - '$R114_MW/.config/corral/url'"
check "114 monitor preset win: installs the console jar and the corral-ui.bat launcher" bash -c \
  "[ -f '$R114_MW/.corral/corral-ui-all.jar' ] && [ -f '$R114_MW/bin/corral-ui.bat' ]"
check "114 monitor preset win: launcher runs the detected JDK/jar and bakes NO token or URL" bash -c \
  "grep -qF 'start \"\" \"$R114_MW_JAVA_WIN\" -jar \"$R114_MW_JAR_WIN\" %*' '$R114_MW/bin/corral-ui.bat' && ! grep -qF '$R114_URL' '$R114_MW/bin/corral-ui.bat' && ! grep -q '$R114_TOKEN' '$R114_MW/bin/corral-ui.bat' && ! grep -q 'TOKEN' '$R114_MW/bin/corral-ui.bat'"
check "114 monitor preset win: the supplied monitor token appears nowhere on disk or in the log" bash -c \
  "! grep -Rq '$R114_TOKEN' '$R114_MW' 2>/dev/null && ! grep -q '$R114_TOKEN' '$R114/mon-preset.log'"
check "114 monitor preset win: summary names the direct javaw --monitor-token-stdin handoff" bash -c \
  "grep -qF '\"$R114_MW_JAVA_WIN\" -jar \"$R114_MW_JAR_WIN\" --monitor-token-stdin' '$R114/mon-preset.log' && grep -qF 'NOT persisted' '$R114/mon-preset.log' && ! grep -qF 'corral-ui.bat --monitor-token-stdin' '$R114/mon-preset.log'"
check "114 monitor preset win: no daemon jar/task/unit/access/daemon.env" bash -c \
  "[ ! -e '$R114_MW/.corral/corral-daemon-all.jar' ] && [ ! -e '$R114_MW/.config/corral/access' ] && [ ! -e '$R114_MW/.config/corral/daemon.env' ] && [ ! -e '$R114_MW/.config/systemd/user/corral.service' ] && [ ! -s '$R114/win.schtasks' ] && [ ! -s '$R114/win.schtasks.systemctl' ]"

# --- runtime pin: the direct javaw monitor-token handoff really receives piped stdin ----------
# Text greps cannot see stdin semantics; this runs the summary's direct javaw command (and the
# same command through cmd /c) against a stub UI jar whose main class reads System.in. Needs a
# real Windows cmd.exe plus a JDK with javac/jar/javaw; skipped loudly elsewhere.
R114_RT="$R114/handoff-runtime"
RUNTIME_JDK_BIN="${REAL_JAVA%/*}"
if [ "$HOST_OS" = windows ] && [ -n "$REAL_JAVA" ] && [ -n "$REAL_CMD" ] \
   && [ -x "$RUNTIME_JDK_BIN/javac" ] && [ -x "$RUNTIME_JDK_BIN/jar" ] && [ -f "$RUNTIME_JDK_BIN/javaw.exe" ]; then
  mkdir -p "$R114_RT/src" "$R114_RT/classes"
  cat > "$R114_RT/src/StubUi.java" <<'JAVA'
import java.io.*;
import java.nio.file.*;
public class StubUi {
  public static void main(String[] args) throws Exception {
    String line = new BufferedReader(new InputStreamReader(System.in)).readLine();
    String out = System.getenv("CORRAL_HANDOFF_CAPTURE");
    if (out != null) Files.writeString(Path.of(out), line == null ? "" : line);
  }
}
JAVA
  R114_RT_BUILD_OK=0
  if "$RUNTIME_JDK_BIN/javac" -d "$R114_RT/classes" "$R114_RT/src/StubUi.java" >"$R114_RT/javac.log" 2>&1 \
     && "$RUNTIME_JDK_BIN/jar" --create --file "$R114_RT/stub-ui.jar" --main-class StubUi \
          -C "$R114_RT/classes" . >"$R114_RT/jar.log" 2>&1; then
    R114_RT_BUILD_OK=1
  fi
  check "114 runtime handoff: stub UI jar builds (javac + jar)" test "$R114_RT_BUILD_OK" -eq 1
  R114_RT_HOME="$R114_RT/home"; profile_home "$R114_RT_HOME"
  : > "$R114/win.schtasks"; : > "$R114/win.schtasks.systemctl"
  env HOME="$R114_RT_HOME" PATH="$R114_STUB:$STUB:$PATH" CORRAL_UI_JAR="$R114_RT/stub-ui.jar" \
    bash "$SRC/install.sh" --java "$REAL_JAVA" --jar "$JAR" --home "$R114_RT_HOME" \
    --profile monitor --url "$R114_URL" </dev/null > "$R114_RT/install.log" 2>&1; rc_rt_install=$?
  dump_on_fail "$rc_rt_install" "$R114_RT/install.log"
  R114_RT_JAR_WIN="$(winp "$R114_RT_HOME/.corral/corral-ui-all.jar")"
  grep -F ' --monitor-token-stdin' "$R114_RT/install.log" | grep -F 'printf' | tail -1 \
    | sed 's/^  //' > "$R114_RT/summary-handoff.txt"
  check "114 runtime handoff: monitor install with stub UI jar exits 0" test "$rc_rt_install" -eq 0
  check "114 runtime handoff: summary teaches the direct javaw invocation, not the bat" bash -c \
    "[ -s '$R114_RT/summary-handoff.txt' ] && grep -qF '\"$R114_RT_JAR_WIN\" --monitor-token-stdin' '$R114_RT/summary-handoff.txt' && ! grep -qF 'corral-ui.bat' '$R114_RT/summary-handoff.txt'"
  R114_RT_PAYLOAD="handoff-bash-$$"
  rm -f "$R114_RT/captured-bash.txt"
  TOKEN="$R114_RT_PAYLOAD" CORRAL_HANDOFF_CAPTURE="$(winp "$R114_RT/captured-bash.txt")" \
    bash -c "$(cat "$R114_RT/summary-handoff.txt")" > "$R114_RT/bash-run.log" 2>&1; rc_rt_bash=$?
  for _i in $(seq 1 100); do [ -s "$R114_RT/captured-bash.txt" ] && break; sleep 0.1; done
  check "114 runtime handoff: the printed direct javaw command delivers the piped token to the child" bash -c \
    "[ '$rc_rt_bash' -eq 0 ] && [ \"\$(cat '$R114_RT/captured-bash.txt' 2>/dev/null)\" = '$R114_RT_PAYLOAD' ]"
  R114_RT_INVOCATION="$(sed 's/^.* | //' "$R114_RT/summary-handoff.txt")"
  printf '@echo off\r\n%s\r\n' "$R114_RT_INVOCATION" > "$R114_RT/handoff-cmd.bat"
  R114_RT_CMD_PAYLOAD="handoff-cmd-$$"
  rm -f "$R114_RT/captured-cmd.txt"
  printf '%s\n' "$R114_RT_CMD_PAYLOAD" \
    | CORRAL_HANDOFF_CAPTURE="$(winp "$R114_RT/captured-cmd.txt")" \
      "$REAL_CMD" //c "$(winp "$R114_RT/handoff-cmd.bat")" > "$R114_RT/cmd-run.log" 2>&1; rc_rt_cmd=${PIPESTATUS[1]}
  for _i in $(seq 1 100); do [ -s "$R114_RT/captured-cmd.txt" ] && break; sleep 0.1; done
  check "114 runtime handoff: printf payload | cmd /c javaw also delivers the token to the child" bash -c \
    "[ '$rc_rt_cmd' -eq 0 ] && [ \"\$(cat '$R114_RT/captured-cmd.txt' 2>/dev/null)\" = '$R114_RT_CMD_PAYLOAD' ]"
else
  echo "skip 114 runtime handoff (host-conditioned): needs Windows cmd.exe and a JDK with javac/jar/javaw; the stdin-delivery row has no case on this host" >&2
fi

# --- both with the UI: launcher alongside the daemon task; row 31 freeze; changed bytes --------
R114_B="$R114/home-both"; profile_home "$R114_B"
: > "$R114/win.schtasks"; : > "$R114/win.schtasks.systemctl"
r114_install "$R114_STUB" "$R114_B" "$R114/both.log" "$FAKE_JAVA" --profile both --ui; rc_r114_b=$?
dump_on_fail "$rc_r114_b" "$R114/both.log"
R114_B_JAVA_WIN="$(winp "$FAKE_JAVA")"
R114_B_JAR_WIN="$(winp "$R114_B/.corral/corral-ui-all.jar")"
check "114 both win: --profile both --ui exits 0 and writes corral-ui.bat alongside corral-daemon.bat and the task" bash -c \
  "[ '$rc_r114_b' -eq 0 ] && [ -f '$R114_B/bin/corral-ui.bat' ] && [ -f '$R114_B/bin/corral-daemon.bat' ] && grep -qF -- '/create /tn CorralDaemon' '$R114/win.schtasks'"
check "114 both win: launcher starts the ABSOLUTE detected JDK with -jar on the ABSOLUTE installed jar and forwards %*" \
  grep -qF "start \"\" \"$R114_B_JAVA_WIN\" -jar \"$R114_B_JAR_WIN\" %*" "$R114_B/bin/corral-ui.bat"
check "114 both win: launcher runs no PATH java, no daemon jar and no CORRAL_ADB" bash -c \
  "! grep -qE '^[[:space:]]*(java|javaw)(\\.exe)?[[:space:]]|%JAVA_HOME%|find_java|CORRAL_ADB|corral-daemon-all\\.jar' '$R114_B/bin/corral-ui.bat'"
check "114 both win: summary names the Windows console launcher and drops the false no-launcher claim" bash -c \
  "grep -qF '~/bin/corral-ui.bat' '$R114/both.log' && ! grep -q 'no corral-ui shim' '$R114/both.log' && ! grep -qF 'the bundle ships no corral-ui.bat' '$R114/both.log'"
check "114 both win: the installer writes no Start Menu or desktop files into the sandbox home (shortcuts go through the PowerShell stub)" bash -c \
  "[ ! -e '$R114_B/AppData/Roaming/Microsoft/Windows/Start Menu' ] && [ ! -e '$R114_B/.local/share/applications/corral-ui.desktop' ]"
R114_B_STAT=$(stat_bat "$R114_B/bin/corral-ui.bat")
sleep 1
r114_install "$R114_STUB" "$R114_B" "$R114/both-re.log" "$FAKE_JAVA" --profile both --ui; rc_r114_br=$?
dump_on_fail "$rc_r114_br" "$R114/both-re.log"
check "114 freeze: unchanged re-install exits 0 and does NOT rewrite corral-ui.bat (same inode + mtime)" bash -c \
  "[ '$rc_r114_br' -eq 0 ] && [ \"\$(stat -c '%i %Y' '$R114_B/bin/corral-ui.bat')\" = '$R114_B_STAT' ]"
check "114 freeze: the re-install reports corral-ui.bat as Unchanged, never Installed/Refreshed" bash -c \
  "grep -qF 'Unchanged: corral-ui.bat' '$R114/both-re.log' && ! grep -qE '^(Installed|Refreshed): corral-ui\\.bat' '$R114/both-re.log'"
check "114 freeze: row-31 reporting for corral.bat/adb-wrapper.bat is unchanged and corral-ui.bat is not in the BAT_* lists" bash -c \
  "grep -q '^Unchanged: corral.bat, adb-wrapper.bat (' '$R114/both-re.log' && grep -q '^Unchanged Windows shims: corral.bat, adb-wrapper.bat (' '$R114/both-re.log' && ! grep -q 'corral.bat, adb-wrapper.bat, corral-ui.bat' '$R114/both-re.log'"
check "114 freeze: no temp file is left beside the unchanged launcher" bash -c \
  "! ls '$R114_B/bin' | grep -q 'corral-ui\\.bat\\.tmp'"
R114_JAVA2="$R114/java2/java"; mkdir -p "$R114/java2"
cp "$FAKE_JAVA" "$R114_JAVA2"; chmod +x "$R114_JAVA2"
R114_B_STAT2=$(stat_bat "$R114_B/bin/corral-ui.bat")
sleep 1
r114_install "$R114_STUB" "$R114_B" "$R114/both-changed.log" "$R114_JAVA2" --profile both --ui; rc_r114_bc=$?
dump_on_fail "$rc_r114_bc" "$R114/both-changed.log"
R114_JAVA2_WIN="$(winp "$R114_JAVA2")"
R114_B_JAR_WIN="$(winp "$R114_B/.corral/corral-ui-all.jar")"
check "114 changed: a different --java rewrites corral-ui.bat with the new absolute JDK and reports Refreshed" bash -c \
  "[ '$rc_r114_bc' -eq 0 ] && grep -qF 'start \"\" \"$R114_JAVA2_WIN\" -jar \"$R114_B_JAR_WIN\" %*' '$R114_B/bin/corral-ui.bat' && ! grep -qF '$R114_B_JAVA_WIN' '$R114_B/bin/corral-ui.bat' && grep -qF 'Refreshed: corral-ui.bat' '$R114/both-changed.log' && ! grep -qE '^(Installed|Unchanged): corral-ui\\.bat' '$R114/both-changed.log'"
check "114 changed: the rewrite landed (mtime moved) and left no temp file" bash -c \
  "[ \"\$(stat -c '%i %Y' '$R114_B/bin/corral-ui.bat')\" != '$R114_B_STAT2' ] && ! ls '$R114_B/bin' | grep -q 'corral-ui\\.bat\\.tmp'"
check "114 changed: row-31 twins that did not change are still reported Unchanged" \
  grep -q '^Unchanged: corral.bat, adb-wrapper.bat (' "$R114/both-changed.log"

# --- profile matrix: agent, --no-ui and a missing UI jar install no launcher ---------------------
R114_NOUI="$R114/home-both-noui"; profile_home "$R114_NOUI"
r114_install "$R114_STUB" "$R114_NOUI" "$R114/both-noui.log" "$FAKE_JAVA" --profile both --no-ui; rc_r114_noui=$?
dump_on_fail "$rc_r114_noui" "$R114/both-noui.log"
check "114 no-ui: both --no-ui exits 0, creates no corral-ui.bat or console jar, and says no console" bash -c \
  "[ '$rc_r114_noui' -eq 0 ] && [ ! -e '$R114_NOUI/bin/corral-ui.bat' ] && [ ! -e '$R114_NOUI/.corral/corral-ui-all.jar' ] && grep -q 'no corral-ui console' '$R114/both-noui.log'"
R114_MIS="$R114/home-mon-noui"; profile_home "$R114_MIS"
env HOME="$R114_MIS" PATH="$R114_STUB:$STUB:$PATH" CORRAL_UI_JAR="$R114/no-such-ui.jar" \
  bash "$SRC/install.sh" --java "$FAKE_JAVA" --jar "$JAR" --home "$R114_MIS" --profile monitor \
  </dev/null >"$R114/mon-noui.log" 2>&1; rc_r114_mis=$?
check "114 missing jar: monitor with no corral-ui-all.jar exits non-zero and writes no launcher" bash -c \
  "[ '$rc_r114_mis' -ne 0 ] && [ ! -e '$R114_MIS/bin/corral-ui.bat' ] && [ ! -e '$R114_MIS/.corral/corral-ui-all.jar' ] && grep -q 'installs the console only' '$R114/mon-noui.log'"
R114_AG="$R114/home-agent"; profile_home "$R114_AG"
r114_install "$R114_STUB" "$R114_AG" "$R114/agent.log" "$FAKE_JAVA" --profile agent --url "$R114_URL"; rc_r114_ag=$?
dump_on_fail "$rc_r114_ag" "$R114/agent.log"
check "114 agent: --profile agent Windows exits 0 and installs no console jar or corral-ui.bat" bash -c \
  "[ '$rc_r114_ag' -eq 0 ] && [ -f '$R114_AG/bin/corral.bat' ] && [ ! -e '$R114_AG/bin/corral-ui.bat' ] && [ ! -e '$R114_AG/.corral/corral-ui-all.jar' ] && [ ! -e '$R114_AG/.local/share/applications/corral-ui.desktop' ]"

# --- unspellable paths: cmd.exe cannot spell %NAME%; no launcher, no temp, honest failure ------
R114_BADJ="$R114/badj%NAME%"; mkdir -p "$R114_BADJ"
cp "$FAKE_JAVA" "$R114_BADJ/java"; chmod +x "$R114_BADJ/java"
R114_BAD="$R114/home-badjava"; profile_home "$R114_BAD"
r114_install "$R114_STUB" "$R114_BAD" "$R114/badjava.log" "$R114_BADJ/java" --profile monitor --ui; rc_r114_bj=$?
check "114 unspellable JDK: monitor exits non-zero, writes no launcher or temp, and names the reason" bash -c \
  "[ '$rc_r114_bj' -ne 0 ] && [ ! -e '$R114_BAD/bin/corral-ui.bat' ] && ! ls '$R114_BAD/bin' 2>/dev/null | grep -q 'corral-ui\\.bat\\.tmp' && grep -q 'corral-ui.bat was NOT written' '$R114/badjava.log' && grep -q 'cmd.exe cannot spell' '$R114/badjava.log' && ! grep -q '==> Installed the corral monitor' '$R114/badjava.log'"
R114_BADH="$R114/home-bad%NAME%"; profile_home "$R114_BADH"
r114_install "$R114_STUB" "$R114_BADH" "$R114/badhome.log" "$FAKE_JAVA" --profile monitor --ui; rc_r114_bh=$?
check "114 unspellable jar path: monitor exits non-zero, writes no launcher or temp, and names the reason" bash -c \
  "[ '$rc_r114_bh' -ne 0 ] && [ ! -e '$R114_BADH/bin/corral-ui.bat' ] && ! ls '$R114_BADH/bin' 2>/dev/null | grep -q 'corral-ui\\.bat\\.tmp' && grep -q 'corral-ui.bat was NOT written' '$R114/badhome.log' && grep -q 'cmd.exe cannot spell' '$R114/badhome.log'"
R114_BADB="$R114/home-badboth"; profile_home "$R114_BADB"
r114_install "$R114_STUB" "$R114_BADB" "$R114/badboth.log" "$R114_BADJ/java" --profile both --ui; rc_r114_bb=$?
check "114 unspellable (both): exits non-zero, launcher unwritten, summary reports the incomplete launcher" bash -c \
  "[ '$rc_r114_bb' -ne 0 ] && [ ! -e '$R114_BADB/bin/corral-ui.bat' ] && grep -q 'corral-ui.bat' '$R114/badboth.log' && grep -q 'Install INCOMPLETE' '$R114/badboth.log' && ! grep -qF 'the Windows console launcher is ~/bin/corral-ui.bat' '$R114/badboth.log'"

# --- monitor uninstall: marker-guarded removal; user-edited/foreign/agent preservation ----------
R114_UN="$R114/home-mon-uninstall"; profile_home "$R114_UN"
r114_install "$R114_STUB" "$R114_UN" "$R114/mon-un-inst.log" "$FAKE_JAVA" --profile monitor --ui; rc_r114_ui=$?
check "114 monitor uninstall: setup install wrote ~/bin/corral-ui.bat" test -f "$R114_UN/bin/corral-ui.bat"
: > "$R114/win.schtasks"; : > "$R114/win.schtasks.systemctl"
r114_uninstall "$R114_STUB" "$R114_UN" "$R114/mon-un.log" --profile monitor; rc_r114_mu=$?
dump_on_fail "$rc_r114_mu" "$R114/mon-un.log"
check "114 monitor uninstall win: exits 0, removes our corral-ui.bat and the console jar" bash -c \
  "[ '$rc_r114_mu' -eq 0 ] && [ ! -e '$R114_UN/bin/corral-ui.bat' ] && [ ! -e '$R114_UN/.corral/corral-ui-all.jar' ]"
check "114 monitor uninstall win: Removed: names ~/bin/corral-ui.bat" bash -c \
  "grep '^Removed:' '$R114/mon-un.log' | grep -qF '~/bin/corral-ui.bat'"
check "114 monitor uninstall win: makes no service call" bash -c \
  "[ ! -s '$R114/win.schtasks' ] && [ ! -s '$R114/win.schtasks.systemctl' ]"

R114_EDIT="$R114/home-mon-edit"; profile_home "$R114_EDIT"
r114_install "$R114_STUB" "$R114_EDIT" "$R114/mon-edit-inst.log" "$FAKE_JAVA" --profile monitor --ui
printf '@echo off\r\necho my own launcher\r\n' > "$R114_EDIT/bin/corral-ui.bat"
R114_EDIT_SHA=$(sha256sum "$R114_EDIT/bin/corral-ui.bat" | cut -d' ' -f1)
r114_uninstall "$R114_STUB" "$R114_EDIT" "$R114/mon-edit-un.log" --profile monitor; rc_r114_me=$?
check "114 monitor uninstall: a hand-edited corral-ui.bat without the marker survives byte-for-byte and is named Left alone" bash -c \
  "[ '$rc_r114_me' -eq 0 ] && [ -f '$R114_EDIT/bin/corral-ui.bat' ] && [ \"\$(sha256sum '$R114_EDIT/bin/corral-ui.bat' | cut -d' ' -f1)\" = '$R114_EDIT_SHA' ] && grep -q 'Left alone' '$R114/mon-edit-un.log' && grep -qF '$R114_EDIT/bin/corral-ui.bat' '$R114/mon-edit-un.log' && ! grep '^Removed:' '$R114/mon-edit-un.log' | grep -qF '~/bin/corral-ui.bat'"

R114_FOR="$R114/home-mon-foreign"; profile_home "$R114_FOR"
mkdir -p "$R114_FOR/.corral" "$R114_FOR/bin"
printf 'FOREIGN-UI-JAR\n' > "$R114_FOR/.corral/corral-ui-all.jar"
printf '@echo off\r\necho foreign launcher\r\n' > "$R114_FOR/bin/corral-ui.bat"
R114_FOR_SHA=$(sha256sum "$R114_FOR/bin/corral-ui.bat" | cut -d' ' -f1)
r114_uninstall "$R114_STUB" "$R114_FOR" "$R114/mon-for-un.log" --profile monitor; rc_r114_mf=$?
check "114 monitor uninstall: a foreign corral-ui.bat without our marker survives byte-for-byte" bash -c \
  "[ '$rc_r114_mf' -eq 0 ] && [ -f '$R114_FOR/bin/corral-ui.bat' ] && [ \"\$(sha256sum '$R114_FOR/bin/corral-ui.bat' | cut -d' ' -f1)\" = '$R114_FOR_SHA' ]"

R114_AGU="$R114/home-agent-untouched"; profile_home "$R114_AGU"
mkdir -p "$R114_AGU/bin"
printf '@echo off\r\nrem corral ui launcher\r\n' > "$R114_AGU/bin/corral-ui.bat"
R114_AGU_SHA=$(sha256sum "$R114_AGU/bin/corral-ui.bat" | cut -d' ' -f1)
r114_uninstall "$R114_STUB" "$R114_AGU" "$R114/agent-un.log" --profile agent; rc_r114_au=$?
check "114 agent uninstall: never touches a corral-ui.bat even when it carries our marker" bash -c \
  "[ '$rc_r114_au' -eq 0 ] && [ -f '$R114_AGU/bin/corral-ui.bat' ] && [ \"\$(sha256sum '$R114_AGU/bin/corral-ui.bat' | cut -d' ' -f1)\" = '$R114_AGU_SHA' ]"

# --- full uninstall: Windows removes our launcher, keeps an edited one; POSIX never touches a .bat
R114_FU="$R114/home-full-uninstall"; profile_home "$R114_FU"
r114_install "$R114_STUB" "$R114_FU" "$R114/full-inst.log" "$FAKE_JAVA" --profile both --ui
check "114 full uninstall: setup install wrote ~/bin/corral-ui.bat" test -f "$R114_FU/bin/corral-ui.bat"
: > "$R114/win.schtasks"; : > "$R114/win.schtasks.systemctl"
r114_uninstall "$R114_STUB" "$R114_FU" "$R114/full-un.log"; rc_r114_fu=$?
dump_on_fail "$rc_r114_fu" "$R114/full-un.log"
check "114 full uninstall win: removes our marker-guarded corral-ui.bat and names it in Removed:" bash -c \
  "[ '$rc_r114_fu' -eq 0 ] && [ ! -e '$R114_FU/bin/corral-ui.bat' ] && grep '^Removed:' '$R114/full-un.log' | grep -qF '~/bin/corral-ui.bat'"

R114_FUE="$R114/home-full-edit"; profile_home "$R114_FUE"
r114_install "$R114_STUB" "$R114_FUE" "$R114/full-edit-inst.log" "$FAKE_JAVA" --profile both --ui
printf '@echo off\r\necho edited launcher\r\n' > "$R114_FUE/bin/corral-ui.bat"
R114_FUE_SHA=$(sha256sum "$R114_FUE/bin/corral-ui.bat" | cut -d' ' -f1)
r114_uninstall "$R114_STUB" "$R114_FUE" "$R114/full-edit-un.log"; rc_r114_fue=$?
check "114 full uninstall win: a hand-edited corral-ui.bat without the marker survives and is named Left alone" bash -c \
  "[ '$rc_r114_fue' -eq 0 ] && [ -f '$R114_FUE/bin/corral-ui.bat' ] && [ \"\$(sha256sum '$R114_FUE/bin/corral-ui.bat' | cut -d' ' -f1)\" = '$R114_FUE_SHA' ] && grep -q 'Left alone' '$R114/full-edit-un.log' && grep -qF '$R114_FUE/bin/corral-ui.bat' '$R114/full-edit-un.log'"

R114_POS="$R114/home-posix-bat"; profile_home "$R114_POS"
env HOME="$R114_POS" PATH="$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$R114_POS/Android/Sdk/platform-tools/adb" --jar "$JAR" --no-ui --home "$R114_POS" \
  </dev/null >"$R114/posix-bat-inst.log" 2>&1; rc_r114_pi=$?
dump_on_fail "$rc_r114_pi" "$R114/posix-bat-inst.log"
printf 'rem corral ui launcher\r\n@echo off\r\n' > "$R114_POS/bin/corral-ui.bat"
R114_POS_SHA=$(sha256sum "$R114_POS/bin/corral-ui.bat" | cut -d' ' -f1)
env HOME="$R114_POS" PATH="$STUB:$PATH" bash "$SRC/install.sh" \
  --home "$R114_POS" --uninstall </dev/null >"$R114/posix-bat-un.log" 2>&1; rc_r114_pu=$?
check "114 POSIX full uninstall: never touches a planted corral-ui.bat (no Windows file on POSIX)" bash -c \
  "[ '$rc_r114_pu' -eq 0 ] && [ -f '$R114_POS/bin/corral-ui.bat' ] && [ \"\$(sha256sum '$R114_POS/bin/corral-ui.bat' | cut -d' ' -f1)\" = '$R114_POS_SHA' ]"
check "114 POSIX monitor: still prints the ~/bin/corral-ui handoff and creates no Windows launcher" bash -c \
  "grep -qF '$R110_MONH/bin/corral-ui --monitor-token-stdin' '$R110/monitor.log' && [ ! -e '$R110_MONH/bin/corral-ui.bat' ]"

# ===== companions: optional post-install suggestions (Task 1: flags + unattended hints) =====
# Q4: the unattended default now prints hints only (no prompt, no package-manager call, core exit
# code unchanged); --no-suggest keeps the old output shape for every pre-existing row (install_run
# appends it). --suggest-tools in a non-TTY is hints only too, and a sandbox never prints the block.
install_run_suggest >"$TMP/c1.log" 2>&1; rc_c1=$?
dump_on_fail "$rc_c1" "$TMP/c1.log"
check "companions: non-TTY default prints hints and the doc link" bash -c \
  "[ '$rc_c1' -eq 0 ] && grep -q 'Optional companion tools' '$TMP/c1.log' && grep -q 'CUTOVER.md#companion-tools' '$TMP/c1.log'"
check "companions: --no-suggest prints no companion block" bash -c \
  "! grep -q 'Optional companion tools' '$TMP/install1.log'"
bash "$SRC/install.sh" --java "$FAKE_JAVA" --adb "$FAKE_ADB" --jar "$JAR" --home "$TMPHOME" --suggest-tools >"$TMP/c2.log" 2>&1; rc_c2=$?
dump_on_fail "$rc_c2" "$TMP/c2.log"
check "companions: --suggest-tools non-TTY is hints only and runs no package manager" bash -c \
  "[ '$rc_c2' -eq 0 ] && grep -q 'Optional companion tools' '$TMP/c2.log' && [ ! -e '$TMP/pkg.log' ]"
mkdir -p "$TMP/other-home"; : > "$TMP/other-home/.bashrc"
env HOME="$TMP/other-home" PATH="$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$FAKE_ADB" --jar "$JAR" --home "$TMPHOME" --suggest-tools >"$TMP/c-sandbox.log" 2>&1; rc_csb=$?
dump_on_fail "$rc_csb" "$TMP/c-sandbox.log"
check "companions: sandbox suppresses the block even with --suggest-tools" bash -c \
  "[ '$rc_csb' -eq 0 ] && ! grep -q 'Optional companion tools' '$TMP/c-sandbox.log'"
uninstall_run >"$TMP/c3.log" 2>&1; rc_c3=$?
dump_on_fail "$rc_c3" "$TMP/c3.log"
check "companions: uninstall prints no companion block" bash -c \
  "[ '$rc_c3' -eq 0 ] && ! grep -q 'Optional companion tools' '$TMP/c3.log'"

# ===== companions: Task 2 interactive selection, exact-command confirmation, install execution =====
# Package-manager stubs: each logs "<argv0> <args>" to $TMP/pkg.log on invocation (created lazily,
# so the Task-1 row above can still prove no package manager was touched). sudo execs its argv so
# "sudo apt-get ..." reaches the apt-get stub. apt-cache reports a Tailscale candidate only with
# APT_HAS_TAILSCALE=1; apt-get fails on APT_FAIL=1; winget answers --version unless WINGET_FAIL=1;
# choco fails on CHOCO_FAIL=1; curl fails on CURL_FAIL=1.
PKG_STUB="$TMP/pkgstub"; mkdir -p "$PKG_STUB"
cat > "$PKG_STUB/winget" <<EOF
#!/bin/sh
echo "\$0 \$*" >> "$TMP/pkg.log"
if [ "\$1" = "--version" ] && [ "\${WINGET_FAIL:-0}" = 1 ]; then exit 1; fi
if [ "\$1" = "--version" ]; then echo "v1.0.0"; fi
exit 0
EOF
cat > "$PKG_STUB/choco" <<EOF
#!/bin/sh
echo "\$0 \$*" >> "$TMP/pkg.log"
if [ "\${CHOCO_FAIL:-0}" = 1 ]; then echo "choco: simulated failure" >&2; exit 1; fi
exit 0
EOF
cat > "$PKG_STUB/apt-get" <<EOF
#!/bin/sh
echo "\$0 \$*" >> "$TMP/pkg.log"
if [ "\${APT_FAIL:-0}" = 1 ]; then echo "apt-get: simulated failure" >&2; exit 1; fi
exit 0
EOF
cat > "$PKG_STUB/apt-cache" <<EOF
#!/bin/sh
echo "\$0 \$*" >> "$TMP/pkg.log"
if [ "\${APT_HAS_TAILSCALE:-0}" = 1 ]; then
  printf '%s\n' 'tailscale:' '  Installed: (none)' '  Candidate: 1.70.0'
else
  printf '%s\n' 'tailscale:' '  Installed: (none)' '  Candidate: (none)'
fi
exit 0
EOF
cat > "$PKG_STUB/sudo" <<EOF
#!/bin/sh
echo "\$0 \$*" >> "$TMP/pkg.log"
exec "\$@"
EOF
cat > "$PKG_STUB/curl" <<EOF
#!/bin/sh
echo "\$0 \$*" >> "$TMP/pkg.log"
echo "curl-stub-ran" >&2
if [ "\${CURL_FAIL:-0}" = 1 ]; then echo "curl: simulated failure" >&2; exit 1; fi
exit 0
EOF
chmod +x "$PKG_STUB/winget" "$PKG_STUB/choco" "$PKG_STUB/apt-get" "$PKG_STUB/apt-cache" "$PKG_STUB/sudo" "$PKG_STUB/curl"
# apt-get alone on PATH: proves a Windows-branch host never falls back to a Linux package manager.
APT_ONLY="$TMP/aptonly"; mkdir -p "$APT_ONLY"; cp "$PKG_STUB/apt-get" "$APT_ONLY/apt-get"; chmod +x "$APT_ONLY/apt-get"
# A present scrcpy stub: logging it proves a present tool is never listed and never reinstalled.
SC_STUB="$TMP/scrcpystub"; mkdir -p "$SC_STUB"
cat > "$SC_STUB/scrcpy" <<EOF
#!/bin/sh
echo "\$0 \$*" >> "$TMP/pkg.log"
exit 0
EOF
chmod +x "$SC_STUB/scrcpy"
# A bare PATH for the direct function rows: bash, sh and cat wrappers only, so the host's apt-get,
# winget, tailscale, scrcpy and jq never leak into the candidate list or the logged argv.
CP_BIN="$TMP/cmpbin"; mkdir -p "$CP_BIN"
CP_REAL_BASH=$(command -v bash); CP_REAL_SH=$(command -v sh); CP_REAL_CAT=$(command -v cat)
printf '#!/bin/sh\nexec %s "$@"\n' "$CP_REAL_BASH" > "$CP_BIN/bash"
printf '#!/bin/sh\nexec %s "$@"\n' "$CP_REAL_SH" > "$CP_BIN/sh"
printf '#!/bin/sh\nexec %s "$@"\n' "$CP_REAL_CAT" > "$CP_BIN/cat"
chmod +x "$CP_BIN/bash" "$CP_BIN/sh" "$CP_BIN/cat"
# The companion functions extracted from install.sh (no installer run, no package call) so the
# interactive logic is covered on hosts without script(1) too.
CP_FUNCS="$TMP/companion-funcs.sh"
awk '/^COMPANION_DOC=/{print} /^(trim_ws|companions?_[a-z_]+)\(\) \{/{f=1} f{print} f&&/^}/{f=0}' "$SRC/install.sh" > "$CP_FUNCS"
# Guard the brittle extraction: every function the direct rows call (and every helper those call)
# must have been extracted, or the rows would fail later with an obscure missing-function error.
CP_REQUIRED_FUNCS="trim_ws companion_candidates companion_present companion_source companion_install_cmd companion_manual_cmd companions_hints companions_interactive"
cp_missing_funcs=""
for cp_fn in $CP_REQUIRED_FUNCS; do
  grep -qE "^${cp_fn}\(\) \{" "$CP_FUNCS" || cp_missing_funcs="$cp_missing_funcs $cp_fn"
done
if [ -n "$cp_missing_funcs" ]; then
  echo "ERROR: companion function extraction from install.sh is missing:$cp_missing_funcs (update the awk pattern or CP_REQUIRED_FUNCS)" >&2
fi
check "companions: the extracted companion functions include every function the direct rows call" \
  test -z "$cp_missing_funcs"
cp_direct() { # cp_direct <windows 0|1> <path> <input> <log> [env assignments...]
  local win="$1" cpath="$2" input="$3" log="$4"; shift 4
  printf '%s' "$input" | env PATH="$cpath" HOME="$TMPHOME" IS_WINDOWS="$win" COMPANION_DOC="CUTOVER.md#companion-tools" "$@" \
    "$CP_REAL_BASH" -c '. "$1"; companions_interactive' _ "$CP_FUNCS" >"$log" 2>&1
}
cp_has_udev_rules() {
  local f
  for f in /etc/udev/rules.d/51-android.rules /usr/lib/udev/rules.d/51-android.rules \
           /lib/udev/rules.d/51-android.rules /run/udev/rules.d/51-android.rules; do
    [ -e "$f" ] && return 0
  done
  return 1
}

# --- direct function rows: source detection and exact command mapping ---
src_w=$(env PATH="$PKG_STUB:$CP_BIN" HOME="$TMPHOME" IS_WINDOWS=1 WINGET_FAIL=0 "$CP_REAL_BASH" -c '. "$1"; companion_source' _ "$CP_FUNCS")
src_wc=$(env PATH="$PKG_STUB:$CP_BIN" HOME="$TMPHOME" IS_WINDOWS=1 WINGET_FAIL=1 "$CP_REAL_BASH" -c '. "$1"; companion_source' _ "$CP_FUNCS")
src_wn=$(env PATH="$CP_BIN" HOME="$TMPHOME" IS_WINDOWS=1 "$CP_REAL_BASH" -c '. "$1"; companion_source' _ "$CP_FUNCS")
src_wa=$(env PATH="$APT_ONLY:$CP_BIN" HOME="$TMPHOME" IS_WINDOWS=1 "$CP_REAL_BASH" -c '. "$1"; companion_source' _ "$CP_FUNCS")
src_l=$(env PATH="$PKG_STUB:$CP_BIN" HOME="$TMPHOME" IS_WINDOWS=0 "$CP_REAL_BASH" -c '. "$1"; companion_source' _ "$CP_FUNCS")
src_ln=$(env PATH="$CP_BIN" HOME="$TMPHOME" IS_WINDOWS=0 "$CP_REAL_BASH" -c '. "$1"; companion_source' _ "$CP_FUNCS")
src_lw=$(env PATH="$PKG_STUB:$CP_BIN" HOME="$TMPHOME" IS_WINDOWS=0 WINGET_FAIL=1 "$CP_REAL_BASH" -c '. "$1"; companion_source' _ "$CP_FUNCS")
check "companions: companion_source is winget/choco/none on Windows and apt-get/none on Linux (direct)" bash -c \
  "[ '$src_w' = winget ] && [ '$src_wc' = choco ] && [ '$src_wn' = none ] && [ '$src_wa' = none ] && [ '$src_l' = apt-get ] && [ '$src_ln' = none ] && [ '$src_lw' = apt-get ]"

cmd_out=$(env PATH="$PKG_STUB:$CP_BIN" HOME="$TMPHOME" APT_HAS_TAILSCALE=0 "$CP_REAL_BASH" -c '
. "$1"
for pair in "scrcpy winget" "tailscale winget" "jq winget" "scrcpy choco" "tailscale choco" "jq choco" "scrcpy apt-get" "jq apt-get" "udev-rules apt-get" "tailscale apt-get"; do
  set -- $pair
  printf "%s|%s|%s\n" "$1" "$2" "$(companion_install_cmd "$1" "$2")"
done
for id in openssh-server emulator-accel; do
  out=$(companion_install_cmd "$id" winget); rc=$?
  printf "%s|winget|rc=%s|%s\n" "$id" "$rc" "$out"
done
for pair in "udev-rules winget" "udev-rules choco" "scrcpy none" "bogus apt-get"; do
  set -- $pair
  out=$(companion_install_cmd "$1" "$2"); rc=$?
  printf "%s|%s|rc=%s|%s\n" "$1" "$2" "$rc" "$out"
done
' _ "$CP_FUNCS")
cat > "$TMP/cmd-expected" <<'EOF'
scrcpy|winget|winget install -e --id Genymobile.scrcpy --accept-source-agreements --accept-package-agreements
tailscale|winget|winget install -e --id Tailscale.Tailscale --accept-source-agreements --accept-package-agreements
jq|winget|winget install -e --id jqlang.jq --accept-source-agreements --accept-package-agreements
scrcpy|choco|choco install -y scrcpy
tailscale|choco|choco install -y tailscale
jq|choco|choco install -y jq
scrcpy|apt-get|sudo apt-get install -y scrcpy
jq|apt-get|sudo apt-get install -y jq
udev-rules|apt-get|sudo apt-get install -y android-sdk-platform-tools-common
tailscale|apt-get|curl -fsSL https://tailscale.com/install.sh | sh
openssh-server|winget|rc=1|
emulator-accel|winget|rc=1|
udev-rules|winget|rc=1|
udev-rules|choco|rc=1|
scrcpy|none|rc=1|
bogus|apt-get|rc=1|
EOF
printf '%s\n' "$cmd_out" > "$TMP/cmd-out"
check "companions: companion_install_cmd prints exact winget/choco/apt commands and never hint-only ids (direct)" cmp -s "$TMP/cmd-expected" "$TMP/cmd-out"
ts_apt=$(env PATH="$PKG_STUB:$CP_BIN" HOME="$TMPHOME" APT_HAS_TAILSCALE=1 "$CP_REAL_BASH" -c '. "$1"; companion_install_cmd tailscale apt-get' _ "$CP_FUNCS")
check "companions: Linux Tailscale commands prefer the apt package when apt-cache reports a candidate (direct)" test "$ts_apt" = "sudo apt-get install -y tailscale"

# --- direct interactive rows: the same logic PTY rows exercise, runnable without script(1) ---
rm -f "$TMP/pkg.log"
cp_direct 0 "$PKG_STUB:$CP_BIN" $'\n' "$TMP/ct-empty.log" APT_HAS_TAILSCALE=0; rc_cte=$?
check "companions: empty Enter installs nothing and prints manual commands (direct)" bash -c \
  "[ '$rc_cte' -eq 0 ] && grep -qF 'Optional companion tools' '$TMP/ct-empty.log' && grep -qF 'scrcpy - console live view [recommended] (apt-get)' '$TMP/ct-empty.log' && grep -qF 'Install manually later:' '$TMP/ct-empty.log' && grep -qF 'sudo apt-get install -y scrcpy' '$TMP/ct-empty.log' && grep -qF 'CUTOVER.md#companion-tools' '$TMP/ct-empty.log' && [ ! -s '$TMP/pkg.log' ]"

rm -f "$TMP/pkg.log"
cp_direct 1 "$PKG_STUB:$CP_BIN" $'1\ny\n' "$TMP/ct-winy.log"; rc_ctwy=$?
check "companions: select 1 + y runs the exact winget argv on the Windows branch (direct)" bash -c \
  "[ '$rc_ctwy' -eq 0 ] && grep -qF 'winget install -e --id Genymobile.scrcpy --accept-source-agreements --accept-package-agreements' '$TMP/pkg.log' && grep -qF 'Install these 1 tools?' '$TMP/ct-winy.log'"

rm -f "$TMP/pkg.log"
cp_direct 0 "$PKG_STUB:$CP_BIN" $'1\nn\n' "$TMP/ct-decline.log" APT_HAS_TAILSCALE=0; rc_ctd=$?
check "companions: selected tool + n at the confirmation runs nothing (direct)" bash -c \
  "[ '$rc_ctd' -eq 0 ] && grep -qF 'sudo apt-get install -y scrcpy' '$TMP/ct-decline.log' && grep -qF 'Install these 1 tools?' '$TMP/ct-decline.log' && [ ! -s '$TMP/pkg.log' ]"

rm -f "$TMP/pkg.log"
cp_direct 0 "$SC_STUB:$PKG_STUB:$CP_BIN" $'\n' "$TMP/ct-present.log" APT_HAS_TAILSCALE=0; rc_ctp=$?
check "companions: already-present scrcpy is not listed and never reinstalled (direct)" bash -c \
  "[ '$rc_ctp' -eq 0 ] && ! grep -qF 'console live view' '$TMP/ct-present.log' && [ ! -s '$TMP/pkg.log' ]"

rm -f "$TMP/pkg.log"
cp_direct 0 "$CP_BIN" $'\n' "$TMP/ct-nopkg.log"; rc_ctn=$?
check "companions: no package manager found lists manual commands only (direct)" bash -c \
  "[ '$rc_ctn' -eq 0 ] && grep -qF 'No supported package manager found' '$TMP/ct-nopkg.log' && grep -qF 'sudo apt-get install -y scrcpy' '$TMP/ct-nopkg.log' && grep -qF 'Install manually later:' '$TMP/ct-nopkg.log' && ! grep -qF 'Install these' '$TMP/ct-nopkg.log' && [ ! -e '$TMP/pkg.log' ]"

rm -f "$TMP/pkg.log"
cp_direct 0 "$PKG_STUB:$CP_BIN" $'1\ny\n' "$TMP/ct-fail.log" APT_HAS_TAILSCALE=0 APT_FAIL=1; rc_ctf=$?
check "companions: apt-get failure prints NOT installed and keeps exit 0 (direct)" bash -c \
  "[ '$rc_ctf' -eq 0 ] && grep -qF 'NOT installed: scrcpy - sudo apt-get install -y scrcpy' '$TMP/ct-fail.log' && grep -qF 'Install manually later:' '$TMP/ct-fail.log' && grep -qF 'sudo apt-get install -y scrcpy' '$TMP/ct-fail.log'"

rm -f "$TMP/pkg.log"
cp_direct 0 "$PKG_STUB:$CP_BIN" $'2\ny\n' "$TMP/ct-tail.log" APT_HAS_TAILSCALE=0; rc_ctt=$?
ct_note=$(grep -nF 'pkgs.tailscale.com' "$TMP/ct-tail.log" | head -n 1 | cut -d: -f1)
ct_run=$(grep -nF 'curl-stub-ran' "$TMP/ct-tail.log" | head -n 1 | cut -d: -f1)
check "companions: Linux confirmation for Tailscale names the official script URL and the apt repo + key before running (direct)" bash -c \
  "[ '$rc_ctt' -eq 0 ] && grep -qF 'https://tailscale.com/install.sh' '$TMP/ct-tail.log' && grep -qF 'apt repository' '$TMP/ct-tail.log' && grep -qF 'signing key' '$TMP/ct-tail.log' && [ -n '$ct_note' ] && [ -n '$ct_run' ] && [ '$ct_note' -lt '$ct_run' ] && grep -qF 'curl -fsSL https://tailscale.com/install.sh' '$TMP/pkg.log'"

rm -f "$TMP/pkg.log"
cp_direct 0 "$PKG_STUB:$CP_BIN" $'2\ny\n' "$TMP/ct-tailapt.log" APT_HAS_TAILSCALE=1; rc_ctta=$?
check "companions: Linux Tailscale uses the apt package when apt-cache reports a candidate (direct)" bash -c \
  "[ '$rc_ctta' -eq 0 ] && grep -qF 'sudo apt-get install -y tailscale' '$TMP/pkg.log' && ! grep -qF 'pkgs.tailscale.com' '$TMP/ct-tailapt.log'"

if cp_has_udev_rules; then
  echo "skip companions: host already has Android udev rules; the udev listing row has no case here" >&2
else
  cp_direct 0 "$PKG_STUB:$CP_BIN" $'\n' "$TMP/ct-udev-linux.log" APT_HAS_TAILSCALE=0; rc_cul=$?
  cp_direct 1 "$PKG_STUB:$CP_BIN" $'\n' "$TMP/ct-udev-win.log"; rc_cuw=$?
  check "companions: udev-rules is offered on Linux and absent on the MINGW branch (direct)" bash -c \
    "[ '$rc_cul' -eq 0 ] && [ '$rc_cuw' -eq 0 ] && grep -qF 'Android udev rules' '$TMP/ct-udev-linux.log' && ! grep -qF 'udev' '$TMP/ct-udev-win.log'"
fi

rm -f "$TMP/pkg.log"
cp_direct 1 "$PKG_STUB:$CP_BIN" $'1\ny\n' "$TMP/ct-winrun.log"; rc_ctwr=$?
check "companions: Windows branch never invokes sudo or apt-get (direct)" bash -c \
  "[ '$rc_ctwr' -eq 0 ] && grep -qF 'winget install -e --id Genymobile.scrcpy' '$TMP/pkg.log' && ! grep -qE '/(sudo|apt-get)( |\$)' '$TMP/pkg.log' && ! grep -qF 'sudo apt-get' '$TMP/ct-winrun.log'"

rm -f "$TMP/pkg.log"
cp_direct 1 "$PKG_STUB:$CP_BIN" $'all\ny\n' "$TMP/ct-all.log"; rc_cta=$?
check "companions: all selects every selectable candidate, never the hint-only ids (direct)" bash -c \
  "[ '$rc_cta' -eq 0 ] && grep -qF 'Install these 3 tools?' '$TMP/ct-all.log' && grep -qF 'winget install -e --id Genymobile.scrcpy' '$TMP/pkg.log' && grep -qF 'winget install -e --id Tailscale.Tailscale' '$TMP/pkg.log' && grep -qF 'winget install -e --id jqlang.jq' '$TMP/pkg.log'"

rm -f "$TMP/pkg.log"
cp_direct 1 "$PKG_STUB:$CP_BIN" $'1, 3\ny\n' "$TMP/ct-comma.log"; rc_ctc=$?
check "companions: comma/space numbers select just those tools in list order (direct)" bash -c \
  "[ '$rc_ctc' -eq 0 ] && grep -qF 'Install these 2 tools?' '$TMP/ct-comma.log' && grep -qF 'winget install -e --id Genymobile.scrcpy' '$TMP/pkg.log' && grep -qF 'winget install -e --id jqlang.jq' '$TMP/pkg.log' && ! grep -qF 'Tailscale.Tailscale' '$TMP/pkg.log'"

rm -f "$TMP/pkg.log"
cp_direct 0 "$PKG_STUB:$CP_BIN" $'bogus\n1\ny\n' "$TMP/ct-reask.log" APT_HAS_TAILSCALE=0; rc_ctr=$?
check "companions: invalid input re-asks once and then accepts a valid number (direct)" bash -c \
  "[ '$rc_ctr' -eq 0 ] && grep -qF 'Not a valid selection' '$TMP/ct-reask.log' && grep -qF 'Install these 1 tools?' '$TMP/ct-reask.log' && grep -qF 'sudo apt-get install -y scrcpy' '$TMP/pkg.log'"

rm -f "$TMP/pkg.log"
cp_direct 0 "$PKG_STUB:$CP_BIN" $'bogus\nbogus\n' "$TMP/ct-invalid.log" APT_HAS_TAILSCALE=0; rc_cti=$?
check "companions: two invalid answers select none and install nothing (direct)" bash -c \
  "[ '$rc_cti' -eq 0 ] && grep -qF 'Not a valid selection' '$TMP/ct-invalid.log' && grep -qF 'Install manually later:' '$TMP/ct-invalid.log' && ! grep -qF 'Install these' '$TMP/ct-invalid.log' && [ ! -s '$TMP/pkg.log' ]"

GLOB_DIR="$TMP/cp-globdir"; mkdir -p "$GLOB_DIR"; : > "$GLOB_DIR/1"; : > "$GLOB_DIR/2"
rm -f "$TMP/pkg.log"
( cd "$GLOB_DIR" && cp_direct 0 "$PKG_STUB:$CP_BIN" $'*\n*\n' "$TMP/ct-glob.log" APT_HAS_TAILSCALE=0 ); rc_ctgl=$?
check "companions: glob characters are not pathname-expanded into a selection (direct)" bash -c \
  "[ '$rc_ctgl' -eq 0 ] && grep -qF 'Not a valid selection' '$TMP/ct-glob.log' && grep -qF 'Install manually later:' '$TMP/ct-glob.log' && ! grep -qF 'Install these' '$TMP/ct-glob.log' && ! grep -qF 'Commands to run:' '$TMP/ct-glob.log' && [ ! -s '$TMP/pkg.log' ]"

# F1/F2/F3 follow-ups: next-step hints, pipeline-failure honesty, choco fallback.
rm -f "$TMP/pkg.log"
cp_direct 0 "$PKG_STUB:$CP_BIN" $'2\ny\n' "$TMP/ct-tailfail.log" APT_HAS_TAILSCALE=0 CURL_FAIL=1; rc_cttf=$?
check "companions: failing Tailscale official-script download prints NOT installed and keeps exit 0 (direct)" bash -c \
  "[ '$rc_cttf' -eq 0 ] && grep -qF 'NOT installed: tailscale - ' '$TMP/ct-tailfail.log' && grep -qF 'Install manually later:' '$TMP/ct-tailfail.log' && grep -qF 'curl -fsSL https://tailscale.com/install.sh | sh' '$TMP/ct-tailfail.log' && ! grep -qF 'sudo tailscale up' '$TMP/ct-tailfail.log' && grep -qF 'curl -fsSL https://tailscale.com/install.sh' '$TMP/pkg.log'"

rm -f "$TMP/pkg.log"
cp_direct 0 "$PKG_STUB:$CP_BIN" $'2\ny\n' "$TMP/ct-tailstep.log" APT_HAS_TAILSCALE=0; rc_ctts=$?
check "companions: installed Linux Tailscale prints sudo tailscale up as a next step and never runs it (direct)" bash -c \
  "[ '$rc_ctts' -eq 0 ] && grep -qF 'sudo tailscale up' '$TMP/ct-tailstep.log' && ! grep -qF 'tailscale up' '$TMP/pkg.log'"

if cp_has_udev_rules; then
  echo "skip companions: host already has Android udev rules; the udev next-step row has no case here" >&2
else
  rm -f "$TMP/pkg.log"
  cp_direct 0 "$PKG_STUB:$CP_BIN" $'3\ny\n' "$TMP/ct-udevstep.log" APT_HAS_TAILSCALE=0; rc_ctus=$?
  check "companions: installed udev rules prints reload and replug next steps and never runs them (direct)" bash -c \
    "[ '$rc_ctus' -eq 0 ] && grep -qF 'udevadm control --reload-rules' '$TMP/ct-udevstep.log' && grep -qF 'replug' '$TMP/ct-udevstep.log' && ! grep -qF 'udevadm' '$TMP/pkg.log' && grep -qF 'apt-get install -y android-sdk-platform-tools-common' '$TMP/pkg.log'"
fi

rm -f "$TMP/pkg.log"
cp_direct 1 "$PKG_STUB:$CP_BIN" $'1\ny\n' "$TMP/ct-winstep.log"; rc_ctws=$?
check "companions: winget install on the Windows branch prints the new-shell hint (direct)" bash -c \
  "[ '$rc_ctws' -eq 0 ] && grep -qF 'new shell' '$TMP/ct-winstep.log' && grep -qF 'WinGet Links' '$TMP/ct-winstep.log' && grep -qF 'PATH' '$TMP/ct-winstep.log' && grep -qF 'winget install -e --id Genymobile.scrcpy' '$TMP/pkg.log'"

rm -f "$TMP/pkg.log"
cp_direct 0 "$PKG_STUB:$CP_BIN" $'all\nn\n' "$TMP/ct-nostep.log" APT_HAS_TAILSCALE=0; rc_ctns=$?
check "companions: declined tools print no next-step hint (direct)" bash -c \
  "[ '$rc_ctns' -eq 0 ] && ! grep -qF 'Next steps' '$TMP/ct-nostep.log' && ! grep -qF 'tailscale up' '$TMP/ct-nostep.log' && ! grep -qF 'udevadm control' '$TMP/ct-nostep.log' && ! grep -qF 'WinGet Links' '$TMP/ct-nostep.log' && ! grep -qF ' install ' '$TMP/pkg.log'"

rm -f "$TMP/pkg.log"
cp_direct 1 "$PKG_STUB:$CP_BIN" $'1\ny\n' "$TMP/ct-choco.log" WINGET_FAIL=1 CHOCO_FAIL=1; rc_ctch=$?
check "companions: choco failure prints the elevated choco fallback, never winget (direct)" bash -c \
  "[ '$rc_ctch' -eq 0 ] && grep -qF 'Commands to run:' '$TMP/ct-choco.log' && grep -qF 'NOT installed: scrcpy - choco install -y scrcpy (run it from an elevated prompt)' '$TMP/ct-choco.log' && grep -qF 'Install manually later:' '$TMP/ct-choco.log' && ! grep -qF 'winget install' '$TMP/ct-choco.log' && grep -qF 'choco install -y scrcpy' '$TMP/pkg.log'"

# --- non-PTY full-installer hint rows (also runnable on hosts without script(1)) ---
COMP_HOME="$TMP/comp-home"; profile_home "$COMP_HOME"
rm -f "$TMP/pkg.log"
env HOME="$COMP_HOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$COMP_HOME/Android/Sdk/platform-tools/adb" --jar "$JAR" --home "$COMP_HOME" </dev/null >"$TMP/cp-hint-linux.log" 2>&1; rc_cphl=$?
COMP_WIN_HOME="$TMP/comp-win-home"; profile_home "$COMP_WIN_HOME"
env HOME="$COMP_WIN_HOME" PATH="$WIN_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$COMP_WIN_HOME/Android/Sdk/platform-tools/adb" --jar "$JAR" --no-ui --home "$COMP_WIN_HOME" \
  </dev/null >"$TMP/cp-hint-win.log" 2>&1; rc_cphw=$?
if cp_has_udev_rules; then
  echo "skip companions: host already has Android udev rules; the udev hints row has no case here" >&2
else
  check "companions: udev-rules is listed on Linux hints and absent on the MINGW branch (hints)" bash -c \
    "[ '$rc_cphl' -eq 0 ] && [ '$rc_cphw' -eq 0 ] && grep -qF 'Android udev rules' '$TMP/cp-hint-linux.log' && ! grep -qF 'udev' '$TMP/cp-hint-win.log'"
fi

rm -f "$TMP/pkg.log"
env HOME="$COMP_HOME" PATH="$SC_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$COMP_HOME/Android/Sdk/platform-tools/adb" --jar "$JAR" --home "$COMP_HOME" --suggest-tools \
  </dev/null >"$TMP/cp-hint-present.log" 2>&1; rc_cphp=$?
check "companions: already-present scrcpy is not listed in hints and runs no package manager" bash -c \
  "[ '$rc_cphp' -eq 0 ] && grep -qF 'Optional companion tools' '$TMP/cp-hint-present.log' && ! grep -qF 'console live view' '$TMP/cp-hint-present.log' && [ ! -s '$TMP/pkg.log' ]"

rm -f "$TMP/pkg.log"
env HOME="$COMP_HOME" PATH="$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$COMP_HOME/Android/Sdk/platform-tools/adb" --jar "$JAR" --home "$COMP_HOME" --suggest-tools \
  </dev/null >"$TMP/cp-hint-manual.log" 2>&1; rc_cphm=$?
check "companions: non-TTY --suggest-tools with package-manager stubs is hints only and prints manual commands" bash -c \
  "[ '$rc_cphm' -eq 0 ] && grep -qF 'Install manually later:' '$TMP/cp-hint-manual.log' && grep -qF 'install KVM' '$TMP/cp-hint-manual.log' && ! grep -qF 'Install these' '$TMP/cp-hint-manual.log' && [ ! -e '$TMP/pkg.log' ]"
rm -f "$TMP/pkg.log"
env HOME="$COMP_HOME" PATH="$PKG_STUB:$STUB:$PATH" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$COMP_HOME/Android/Sdk/platform-tools/adb" --jar "$JAR" --home "$COMP_HOME" --suggest-tools \
  </dev/null >"$TMP/cp-hint-stub.log" 2>&1; rc_cphs=$?
check "companions: non-TTY --suggest-tools never calls a package manager even with stubs on PATH" bash -c \
  "[ '$rc_cphs' -eq 0 ] && grep -qF 'Optional companion tools' '$TMP/cp-hint-stub.log' && ! grep -qF 'Install these' '$TMP/cp-hint-stub.log' && [ ! -s '$TMP/pkg.log' ]"

# --- PTY rows: only where util-linux script(1) exists (Linux CI); loudly skipped on winbox ---
run_pty() {
  command -v script >/dev/null || { echo "SKIP: no script(1) for PTY rows"; return 0; }
  printf '%s' "$1" | script -qec "bash $SRC/install.sh --java $FAKE_JAVA --adb $FAKE_ADB --jar $JAR --home $TMPHOME${2:+ $2}" /dev/null
}
if command -v script >/dev/null 2>&1; then
  rm -f "$TMP/pkg.log"
  ( export PATH="$PKG_STUB:$STUB:$PATH"; export APT_HAS_TAILSCALE=0; run_pty $'\n' ) >"$TMP/pt-empty.log" 2>&1; rc_pte=$?
  check "companions: empty Enter installs nothing and prints manual commands" bash -c \
    "[ '$rc_pte' -eq 0 ] && ! grep -qF 'Install these' '$TMP/pt-empty.log' && grep -qF 'Install manually later:' '$TMP/pt-empty.log' && grep -qF 'CUTOVER.md#companion-tools' '$TMP/pt-empty.log' && [ ! -s '$TMP/pkg.log' ]"

  if command -v scrcpy >/dev/null 2>&1; then
    echo "skip companions: host already has scrcpy; the PTY selection rows have no case here" >&2
  else
    rm -f "$TMP/pkg.log"
    ( export PATH="$WIN_STUB:$PKG_STUB:$STUB:$PATH"; run_pty $'1\ny\n' ) >"$TMP/pt-winy.log" 2>&1; rc_ptwy=$?
    check "companions: select 1 + y runs the exact winget argv on the Windows branch" bash -c \
      "[ '$rc_ptwy' -eq 0 ] && grep -qF 'winget install -e --id Genymobile.scrcpy --accept-source-agreements --accept-package-agreements' '$TMP/pkg.log' && grep -qF 'Install these 1 tools?' '$TMP/pt-winy.log'"

    rm -f "$TMP/pkg.log"
    ( export PATH="$PKG_STUB:$STUB:$PATH"; export APT_HAS_TAILSCALE=0; run_pty $'1\nn\n' ) >"$TMP/pt-decline.log" 2>&1; rc_ptd=$?
    check "companions: selected tool + n at the confirmation runs nothing" bash -c \
      "[ '$rc_ptd' -eq 0 ] && grep -qF 'Install these 1 tools?' '$TMP/pt-decline.log' && [ ! -s '$TMP/pkg.log' ]"

    rm -f "$TMP/pkg.log"
    ( export PATH="$SC_STUB:$PKG_STUB:$STUB:$PATH"; export APT_HAS_TAILSCALE=0; run_pty $'\n' ) >"$TMP/pt-present.log" 2>&1; rc_ptp=$?
    check "companions: already-present scrcpy is not listed and never reinstalled" bash -c \
      "[ '$rc_ptp' -eq 0 ] && ! grep -qF 'console live view' '$TMP/pt-present.log' && [ ! -s '$TMP/pkg.log' ]"

    if cp_has_udev_rules; then
      echo "skip companions: host already has Android udev rules; the PTY udev row has no case here" >&2
    else
      ( export PATH="$PKG_STUB:$STUB:$PATH"; export APT_HAS_TAILSCALE=0; run_pty $'\n' ) >"$TMP/pt-udev-linux.log" 2>&1
      ( export PATH="$WIN_STUB:$PKG_STUB:$STUB:$PATH"; run_pty $'\n' ) >"$TMP/pt-udev-win.log" 2>&1
      check "companions: udev-rules is offered on Linux and absent on the MINGW branch" bash -c \
        "grep -qF 'Android udev rules' '$TMP/pt-udev-linux.log' && ! grep -qF 'udev' '$TMP/pt-udev-win.log'"
    fi

    if command -v tailscale >/dev/null 2>&1; then
      echo "skip companions: host already has tailscale; the PTY Tailscale rows have no case here" >&2
    else
      rm -f "$TMP/pkg.log"
      ( export PATH="$PKG_STUB:$STUB:$PATH"; export APT_HAS_TAILSCALE=0; run_pty $'2\ny\n' ) >"$TMP/pt-tail.log" 2>&1; rc_ptt=$?
      pt_note=$(grep -nF 'pkgs.tailscale.com' "$TMP/pt-tail.log" | head -n 1 | cut -d: -f1)
      pt_run=$(grep -nF 'curl-stub-ran' "$TMP/pt-tail.log" | head -n 1 | cut -d: -f1)
      check "companions: Linux confirmation for Tailscale names the official script URL and the apt repo + key before running" bash -c \
        "[ '$rc_ptt' -eq 0 ] && grep -qF 'https://tailscale.com/install.sh' '$TMP/pt-tail.log' && grep -qF 'apt repository' '$TMP/pt-tail.log' && grep -qF 'signing key' '$TMP/pt-tail.log' && [ -n '$pt_note' ] && [ -n '$pt_run' ] && [ '$pt_note' -lt '$pt_run' ] && grep -qF 'curl -fsSL https://tailscale.com/install.sh' '$TMP/pkg.log'"
    fi

    rm -f "$TMP/pkg.log"
    ( export PATH="$PKG_STUB:$STUB:$PATH"; export APT_HAS_TAILSCALE=0; export APT_FAIL=1; run_pty $'1\ny\n' ) >"$TMP/pt-fail.log" 2>&1; rc_ptf=$?
    check "companions: apt-get failure prints NOT installed and keeps exit 0" bash -c \
      "[ '$rc_ptf' -eq 0 ] && grep -qF 'NOT installed: scrcpy - sudo apt-get install -y scrcpy' '$TMP/pt-fail.log' && grep -qF 'Install manually later:' '$TMP/pt-fail.log'"

    rm -f "$TMP/pkg.log"
    ( export PATH="$WIN_STUB:$PKG_STUB:$STUB:$PATH"; run_pty $'1\ny\n' ) >"$TMP/pt-winsudo.log" 2>&1; rc_ptws=$?
    check "companions: Windows branch never invokes sudo or apt-get" bash -c \
      "[ '$rc_ptws' -eq 0 ] && grep -qF 'winget install -e --id Genymobile.scrcpy' '$TMP/pkg.log' && ! grep -qE '/(sudo|apt-get)( |\$)' '$TMP/pkg.log'"
  fi

  # No package manager on the Windows branch (winget --version fails, no choco on PATH).
  PP_NOPKG="$TMP/pt-nopkg"; mkdir -p "$PP_NOPKG"
  printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$PP_NOPKG/uname"
  printf '#!/bin/sh\necho "$0 $*" >> "%s"\nexit 1\n' "$TMP/pkg.log" > "$PP_NOPKG/winget"
  chmod +x "$PP_NOPKG/uname" "$PP_NOPKG/winget"
  ps_stub "$PP_NOPKG"
  rm -f "$TMP/pkg.log"
  if command -v choco >/dev/null 2>&1; then
    echo "skip companions: host has choco; the PTY no-package-manager row has no case here" >&2
  else
    ( export PATH="$PP_NOPKG:$WIN_STUB:$STUB:$PATH"; run_pty $'\n' ) >"$TMP/pt-nopkg.log" 2>&1; rc_ptn=$?
    check "companions: no package manager found lists manual commands only" bash -c \
      "[ '$rc_ptn' -eq 0 ] && grep -qF 'No supported package manager found' '$TMP/pt-nopkg.log' && grep -qF 'Install manually later:' '$TMP/pt-nopkg.log' && grep -qF 'winget install -e --id Genymobile.scrcpy' '$TMP/pt-nopkg.log' && ! grep -qF 'Install these' '$TMP/pt-nopkg.log' && ! grep -qF ' install ' '$TMP/pkg.log'"
  fi

  # F4: --answers-file is unattended even on a TTY: hints only, no companion prompt, no package call.
  ( umask 077; printf 'CORRAL_PROFILE=both\n' > "$TMP/cp-answers.answers" )
  rm -f "$TMP/pkg.log"
  ( export PATH="$PKG_STUB:$STUB:$PATH"; export APT_HAS_TAILSCALE=0; run_pty $'\n' "--answers-file $TMP/cp-answers.answers --no-ui" ) >"$TMP/pt-answers.log" 2>&1; rc_pta=$?
  check "companions: --answers-file on a TTY prints hints only and never prompts" bash -c \
    "[ '$rc_pta' -eq 0 ] && grep -qF 'Optional companion tools' '$TMP/pt-answers.log' && grep -qF 'Install manually later:' '$TMP/pt-answers.log' && ! grep -qF 'Install these' '$TMP/pt-answers.log' && ! grep -qF 'Select companion tools' '$TMP/pt-answers.log' && [ ! -s '$TMP/pkg.log' ]"

  rm -f "$TMP/pkg.log"
  ( export PATH="$PKG_STUB:$STUB:$PATH"; run_pty $'\n' "--no-suggest" ) >"$TMP/pt-nosuggest.log" 2>&1; rc_ptns=$?
  check "companions: --no-suggest on a TTY prints no prompt" bash -c \
    "[ '$rc_ptns' -eq 0 ] && ! grep -qF 'Optional companion tools' '$TMP/pt-nosuggest.log' && ! grep -qF 'Install these' '$TMP/pt-nosuggest.log' && [ ! -s '$TMP/pkg.log' ]"
else
  echo "skip companions: no script(1) on this host - PTY rows (selection/confirmation) skipped" >&2
fi

# ===== registration: Windows app registration (ARP + Start Menu/desktop shortcuts) =============
# Task 5: a non-sandbox Windows install registers Corral in HKCU Uninstall (Add/Remove Programs) for
# every profile (both, agent, monitor), and creates Start Menu + desktop shortcuts only when a
# console launcher exists (want_ui and profile != agent). The reg.exe and powershell.exe stubs sit
# first on PATH ($WIN_STUB plus the $STUB backstop, whose copies were installed before the first
# install), so no row can reach the host's real reg.exe or powershell.exe. reg.exe logs to
# $TMP/reg.log and stores values in $TMP/reg-store.tsv; PowerShell logs to $TMP/ps.log (PS_LOG) and
# records shortcuts in $TMP/ps-shortcuts.tsv (PS_SHORTCUTS).
REG="$TMP/registration"; mkdir -p "$REG"
reg_reset() { rm -f "$TMP/reg.log" "$TMP/ps.log" "$TMP/reg-store.tsv" "$TMP/ps-shortcuts.tsv" "$TMP/reg-add-count"; }
reg_win_run() { # reg_win_run <home> <log> [args...]
  local home="$1" log="$2"; shift 2
  env HOME="$home" PATH="$WIN_STUB:$STUB:$PATH" PS_LOG="$TMP/ps.log" CORRAL_UI_JAR="$UI_JAR" \
    bash "$SRC/install.sh" --java "$FAKE_JAVA" --adb "$home/Android/Sdk/platform-tools/adb" \
    --jar "$JAR" --home "$home" "$@" </dev/null >"$log" 2>&1
}

REG_BOTH_HOME="$TMP/reg-home-both"; profile_home "$REG_BOTH_HOME"
reg_reset
reg_win_run "$REG_BOTH_HOME" "$REG/both.log" --profile both --ui; rc_reg_both=$?
dump_on_fail "$rc_reg_both" "$REG/both.log"
REG_BOTH_HOME_W=$(winp "$REG_BOTH_HOME")
check "registration: Windows install writes the HKCU Uninstall values" bash -c \
  "[ '$rc_reg_both' -eq 0 ] && \
   grep -qF 'HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\Corral' '$TMP/reg.log' && \
   grep -F '/v DisplayName' '$TMP/reg.log' | grep -qF 'Corral' && \
   grep -F '/v DisplayName' '$TMP/reg.log' | grep -qF 'REG_SZ' && \
   grep -F '/v Publisher' '$TMP/reg.log' | grep -qF 'ciszkin' && \
   grep -F '/v DisplayIcon' '$TMP/reg.log' | grep -qF 'corral.ico' && \
   grep -F '/v DisplayIcon' '$TMP/reg.log' | grep -qF '$REG_BOTH_HOME_W' && \
   grep -F '/v InstallLocation' '$TMP/reg.log' | grep -qF '$REG_BOTH_HOME_W' && \
   grep -F '/v UninstallString' '$TMP/reg.log' | grep -qF 'bash' && \
   grep -F '/v UninstallString' '$TMP/reg.log' | grep -qF 'install.sh' && \
   grep -F '/v UninstallString' '$TMP/reg.log' | grep -qF -- '--uninstall' && \
   grep -F '/v UninstallString' '$TMP/reg.log' | grep -qF '$REG_BOTH_HOME_W' && \
   grep -F '/v NoModify' '$TMP/reg.log' | grep -qF '/t REG_DWORD /d 1' && \
   grep -F '/v NoRepair' '$TMP/reg.log' | grep -qF '/t REG_DWORD /d 1' && \
   [ -f '$REG_BOTH_HOME/.corral/corral.ico' ] && \
   [ -f '$REG_BOTH_HOME/.corral/install.sh' ] && \
   cmp -s '$SRC/corral.ico' '$REG_BOTH_HOME/.corral/corral.ico' && \
   cmp -s '$SRC/install.sh' '$REG_BOTH_HOME/.corral/install.sh'"
check "registration: Start Menu and desktop shortcuts target corral-ui.bat with the corral.ico icon" bash -c \
  "grep -F \"GetFolderPath('Programs')\" '$TMP/ps.log' | grep -F 'Corral.lnk' | grep -F 'CreateShortcut' | grep -F 'TargetPath' | grep -qF 'corral-ui.bat' && \
   grep -F \"GetFolderPath('Programs')\" '$TMP/ps.log' | grep -F 'Corral.lnk' | grep -F 'CreateShortcut' | grep -F 'IconLocation' | grep -qF 'corral.ico' && \
   grep -F \"GetFolderPath('Programs')\" '$TMP/ps.log' | grep -F 'Corral.lnk' | grep -F 'WorkingDirectory' | grep -qF '$REG_BOTH_HOME_W' && \
   grep -F \"GetFolderPath('Desktop')\" '$TMP/ps.log' | grep -F 'Corral.lnk' | grep -F 'CreateShortcut' | grep -F 'TargetPath' | grep -qF 'corral-ui.bat' && \
   grep -F \"GetFolderPath('Desktop')\" '$TMP/ps.log' | grep -F 'Corral.lnk' | grep -F 'CreateShortcut' | grep -F 'IconLocation' | grep -qF 'corral.ico' && \
   grep -F \"GetFolderPath('Desktop')\" '$TMP/ps.log' | grep -F 'Corral.lnk' | grep -F 'WorkingDirectory' | grep -qF '$REG_BOTH_HOME_W' && \
   grep -F \"Join-Path ([Environment]::GetFolderPath('Programs')) 'Corral'\" '$TMP/ps.log' | grep -qF 'New-Item -ItemType Directory -Force' && \
   grep -qF 'WScript.Shell' '$TMP/ps.log' && \
   grep '^Programs' '$TMP/ps-shortcuts.tsv' | grep -qF 'corral-ui.bat' && \
   grep '^Programs' '$TMP/ps-shortcuts.tsv' | grep -qF 'corral.ico' && \
   grep '^Desktop' '$TMP/ps-shortcuts.tsv' | grep -qF 'corral-ui.bat' && \
   grep '^Desktop' '$TMP/ps-shortcuts.tsv' | grep -qF 'corral.ico'"

REG_SB_OTHER="$TMP/reg-home-other"; profile_home "$REG_SB_OTHER"
REG_SB_HOME="$TMP/reg-home-sandbox"; profile_home "$REG_SB_HOME"
reg_reset
env HOME="$REG_SB_OTHER" PATH="$WIN_STUB:$STUB:$PATH" PS_LOG="$TMP/ps.log" CORRAL_UI_JAR="$UI_JAR" \
  bash "$SRC/install.sh" --java "$FAKE_JAVA" --adb "$REG_SB_HOME/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$REG_SB_HOME" --profile both --ui \
  </dev/null >"$REG/sandbox.log" 2>&1; rc_reg_sb=$?
dump_on_fail "$rc_reg_sb" "$REG/sandbox.log"
check "registration: sandbox performs no registry or shortcut writes" bash -c \
  "[ '$rc_reg_sb' -eq 0 ] && [ ! -s '$TMP/reg.log' ] && [ ! -s '$TMP/ps.log' ] && \
   [ ! -e '$TMP/ps-shortcuts.tsv' ] && [ ! -e '$REG_SB_HOME/.corral/corral.ico' ] && \
   [ ! -e '$REG_SB_HOME/.corral/install.sh' ]"

REG_AG_HOME="$TMP/reg-home-agent"; profile_home "$REG_AG_HOME"
reg_reset
reg_win_run "$REG_AG_HOME" "$REG/agent.log" --profile agent --url "http://corral-lab:8798"; rc_reg_ag=$?
dump_on_fail "$rc_reg_ag" "$REG/agent.log"
check "registration: agent profile registers ARP but creates no shortcuts" bash -c \
  "[ '$rc_reg_ag' -eq 0 ] && \
   grep -qF 'HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\Corral' '$TMP/reg.log' && \
   grep -F '/v DisplayName' '$TMP/reg.log' | grep -qF 'Corral' && \
   grep -F '/v UninstallString' '$TMP/reg.log' | grep -qF -- '--uninstall' && \
   [ -f '$REG_AG_HOME/.corral/install.sh' ] && [ -f '$REG_AG_HOME/.corral/corral.ico' ] && \
   [ ! -s '$TMP/ps.log' ] && [ ! -e '$TMP/ps-shortcuts.tsv' ] && \
   grep -qF 'App registration: Add/Remove Programs entry (no console launcher, so no shortcuts)' '$REG/agent.log'"

REG_FAIL_HOME="$TMP/reg-home-regfail"; profile_home "$REG_FAIL_HOME"
reg_reset
env HOME="$REG_FAIL_HOME" PATH="$WIN_STUB:$STUB:$PATH" PS_LOG="$TMP/ps.log" REG_FAIL=1 \
  CORRAL_UI_JAR="$UI_JAR" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$REG_FAIL_HOME/Android/Sdk/platform-tools/adb" --jar "$JAR" --home "$REG_FAIL_HOME" \
  --profile both --ui </dev/null >"$REG/regfail.log" 2>&1; rc_reg_fail=$?
dump_on_fail "$rc_reg_fail" "$REG/regfail.log"
check "registration: reg.exe failure warns and keeps exit 0" bash -c \
  "[ '$rc_reg_fail' -eq 0 ] && grep -qF 'WARNING: app registration' '$REG/regfail.log' && \
   grep -qF 'App registration: NOT registered' '$REG/regfail.log' && \
   [ ! -s '$TMP/reg-store.tsv' ] && ! grep -qF 'Corral.lnk' '$TMP/ps.log' 2>/dev/null"

# Q1 mid-loop failure: DisplayName + Publisher succeed, DisplayIcon (3rd add) fails; the installer
# rolls the half-written key back with reg delete and leaves no partial entry or shortcut table row.
REG_MIDFAIL_HOME="$TMP/reg-home-midfail"; profile_home "$REG_MIDFAIL_HOME"
reg_reset
env HOME="$REG_MIDFAIL_HOME" PATH="$WIN_STUB:$STUB:$PATH" PS_LOG="$TMP/ps.log" REG_FAIL_AT=3 \
  CORRAL_UI_JAR="$UI_JAR" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$REG_MIDFAIL_HOME/Android/Sdk/platform-tools/adb" --jar "$JAR" --home "$REG_MIDFAIL_HOME" \
  --profile both --ui </dev/null >"$REG/midfail.log" 2>&1; rc_reg_midfail=$?
dump_on_fail "$rc_reg_midfail" "$REG/midfail.log"
check "registration: a failed reg write mid-loop rolls back and leaves no partial entry" bash -c \
  "[ '$rc_reg_midfail' -eq 0 ] && \
   grep -qF 'WARNING: app registration: Add/Remove Programs entry was not registered (reg.exe add DisplayIcon exit 1)' '$REG/midfail.log' && \
   grep -qF 'App registration: NOT registered (Add/Remove Programs entry was not registered (reg.exe add DisplayIcon exit 1))' '$REG/midfail.log' && \
   grep -F '/v DisplayName' '$TMP/reg.log' | grep -qF 'Corral' && \
   grep -F '/v Publisher' '$TMP/reg.log' | grep -qF 'ciszkin' && \
   grep -F 'delete HKCU' '$TMP/reg.log' | grep -qF 'Uninstall' && \
   { [ ! -e '$TMP/reg-store.tsv' ] || ! grep -qF 'Uninstall\\Corral' '$TMP/reg-store.tsv'; } && \
   [ ! -e '$TMP/ps-shortcuts.tsv' ] && ! grep -qF 'CreateShortcut' '$TMP/ps.log' 2>/dev/null"

# Q1 re-install rollback: seed a working registration, then fail the 3rd add on a second install;
# the pre-existing key is restored (store byte-identical) instead of being deleted. A fresh counter
# file makes REG_FAIL_AT=3 hit the third add of the retry, not the seventh overall.
REG_RESTORE_HOME="$TMP/reg-home-restore"; profile_home "$REG_RESTORE_HOME"
reg_reset
reg_win_run "$REG_RESTORE_HOME" "$REG/restore-seed.log" --profile monitor --ui; rc_reg_seed=$?
dump_on_fail "$rc_reg_seed" "$REG/restore-seed.log"
REG_RESTORE_SNAPSHOT=$(sha256sum "$TMP/reg-store.tsv" | cut -d' ' -f1)
: > "$TMP/reg.log"; : > "$TMP/ps.log"
env HOME="$REG_RESTORE_HOME" PATH="$WIN_STUB:$STUB:$PATH" PS_LOG="$TMP/ps.log" REG_FAIL_AT=3 \
  REG_COUNT_FILE="$TMP/reg-add-count-retry" CORRAL_UI_JAR="$UI_JAR" \
  bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$REG_RESTORE_HOME/Android/Sdk/platform-tools/adb" --jar "$JAR" --home "$REG_RESTORE_HOME" \
  --profile monitor --ui </dev/null >"$REG/restore-retry.log" 2>&1; rc_reg_restore=$?
dump_on_fail "$rc_reg_restore" "$REG/restore-retry.log"
check "registration: a mid-loop failure restores a pre-existing registration instead of deleting it" bash -c \
  "[ '$rc_reg_restore' -eq 0 ] && \
   grep -qF 'WARNING: app registration: Add/Remove Programs entry was not registered (reg.exe add DisplayIcon exit 1)' '$REG/restore-retry.log' && \
   grep -qF 'App registration: NOT registered' '$REG/restore-retry.log' && \
   [ \"\$(sha256sum '$TMP/reg-store.tsv' | cut -d' ' -f1)\" = '$REG_RESTORE_SNAPSHOT' ] && \
   [ \"\$(grep -cF 'delete HKCU' '$TMP/reg.log')\" -eq 1 ] && \
   grep -qF '/v UninstallString' '$TMP/reg.log' && \
   grep -qF '/v NoRepair' '$TMP/reg.log' && \
   ! grep -qF 'rollback could not restore' '$REG/restore-retry.log'"

REG_POS_HOME="$TMP/reg-home-posix"; profile_home "$REG_POS_HOME"
reg_reset
env HOME="$REG_POS_HOME" PATH="$STUB:$PATH" PS_LOG="$TMP/ps.log" CORRAL_UI_JAR="$UI_JAR" \
  bash "$SRC/install.sh" --java "$FAKE_JAVA" --adb "$REG_POS_HOME/Android/Sdk/platform-tools/adb" \
  --jar "$JAR" --home "$REG_POS_HOME" --profile both --ui \
  </dev/null >"$REG/posix.log" 2>&1; rc_reg_pos=$?
dump_on_fail "$rc_reg_pos" "$REG/posix.log"
check "registration: POSIX install never calls reg.exe or powershell.exe for registration" bash -c \
  "[ '$rc_reg_pos' -eq 0 ] && [ ! -s '$TMP/reg.log' ] && [ ! -s '$TMP/ps.log' ] && \
   [ ! -e '$REG_POS_HOME/.corral/corral.ico' ] && [ ! -e '$REG_POS_HOME/.corral/install.sh' ] && \
   ! grep -qF 'App registration:' '$REG/posix.log'"

REG_MON_HOME="$TMP/reg-home-monitor"; profile_home "$REG_MON_HOME"
reg_reset
reg_win_run "$REG_MON_HOME" "$REG/mon.log" --profile monitor --ui; rc_reg_mon=$?
dump_on_fail "$rc_reg_mon" "$REG/mon.log"
check "registration: monitor profile registers ARP and creates shortcuts" bash -c \
  "[ '$rc_reg_mon' -eq 0 ] && \
   grep -qF 'HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\Corral' '$TMP/reg.log' && \
   grep -F '/v DisplayName' '$TMP/reg.log' | grep -qF 'Corral' && \
   grep -F \"GetFolderPath('Programs')\" '$TMP/ps.log' | grep -F 'Corral.lnk' | grep -qF 'corral-ui.bat' && \
   grep -F \"GetFolderPath('Desktop')\" '$TMP/ps.log' | grep -F 'Corral.lnk' | grep -qF 'corral-ui.bat' && \
   [ -f '$REG_MON_HOME/.corral/corral.ico' ] && [ -f '$REG_MON_HOME/.corral/install.sh' ] && \
   grep -qF 'App registration: Start Menu + desktop shortcuts, Add/Remove Programs entry' '$REG/mon.log' && \
   grep -qF 'console launcher: ~/bin/corral-ui.bat (runs the installed jar with the detected JDK)' '$REG/mon.log' && \
   ! grep -qF 'no Start Menu entry' '$REG/mon.log' && \
   [ ! -e '$REG_MON_HOME/.corral/corral-daemon-all.jar' ]"

check "registration: Windows summary names the App registration outcome" bash -c \
  "grep -qF 'App registration: Start Menu + desktop shortcuts, Add/Remove Programs entry' '$REG/both.log' && \
   grep -qF 'App registration: Add/Remove Programs entry (no console launcher, so no shortcuts)' '$REG/agent.log' && \
   ! grep -qF 'no Start Menu entry' '$REG/both.log' && \
   ! grep -qF 'no Start Menu entry' '$REG/agent.log'"

# R1: a bundle missing corral.ico (install.sh copied alone beside no icon; monitor needs no other
# bundle asset) must not claim the Add/Remove Programs entry landed: the summary says NOT registered
# with the corral.ico reason and no shortcuts are attempted (no PowerShell shortcut call, no table).
REG_NOICO_DIR="$REG/noico-bundle"; rm -rf "$REG_NOICO_DIR"; mkdir -p "$REG_NOICO_DIR"
cp "$SRC/install.sh" "$REG_NOICO_DIR/install.sh"
REG_NOICO_HOME="$TMP/reg-home-noico"; profile_home "$REG_NOICO_HOME"
reg_reset
env HOME="$REG_NOICO_HOME" PATH="$WIN_STUB:$STUB:$PATH" PS_LOG="$TMP/ps.log" CORRAL_UI_JAR="$UI_JAR" \
  bash "$REG_NOICO_DIR/install.sh" --java "$FAKE_JAVA" \
  --adb "$REG_NOICO_HOME/Android/Sdk/platform-tools/adb" --jar "$JAR" --home "$REG_NOICO_HOME" \
  --profile monitor --ui --no-suggest </dev/null >"$REG/noico.log" 2>&1; rc_reg_noico=$?
dump_on_fail "$rc_reg_noico" "$REG/noico.log"
check "registration: missing corral.ico marks the registration NOT registered and creates no shortcuts" bash -c \
  "[ '$rc_reg_noico' -eq 0 ] && \
   grep -qF 'WARNING: app registration: corral.ico was not registered (bundle is missing corral.ico)' '$REG/noico.log' && \
   grep -F 'App registration: NOT registered' '$REG/noico.log' | grep -qF 'corral.ico' && \
   [ -f '$REG_NOICO_HOME/.corral/install.sh' ] && [ ! -e '$REG_NOICO_HOME/.corral/corral.ico' ] && \
   { [ ! -e '$TMP/reg.log' ] || ! grep -qF 'add HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\Corral' '$TMP/reg.log'; } && \
   { [ ! -e '$TMP/reg-store.tsv' ] || ! grep -qF 'Uninstall\\Corral' '$TMP/reg-store.tsv'; } && \
   ! grep -qF 'WScript.Shell' '$TMP/ps.log' 2>/dev/null && \
   ! grep -qF 'Corral.lnk' '$TMP/ps.log' 2>/dev/null && \
   [ ! -e '$TMP/ps-shortcuts.tsv' ]"

# R2: Start Menu succeeds, desktop fails (PS_CREATE_FAIL_DESKTOP=1): the warning and summary name
# ONLY the desktop shortcut, the ARP entry stays registered, and the table has the Programs row only.
REG_DKFAIL_HOME="$TMP/reg-home-dkfail"; profile_home "$REG_DKFAIL_HOME"
reg_reset
env HOME="$REG_DKFAIL_HOME" PATH="$WIN_STUB:$STUB:$PATH" PS_LOG="$TMP/ps.log" PS_CREATE_FAIL_DESKTOP=1 \
  CORRAL_UI_JAR="$UI_JAR" bash "$SRC/install.sh" --java "$FAKE_JAVA" \
  --adb "$REG_DKFAIL_HOME/Android/Sdk/platform-tools/adb" --jar "$JAR" --home "$REG_DKFAIL_HOME" \
  --profile monitor --ui --no-suggest </dev/null >"$REG/dkfail.log" 2>&1; rc_reg_dkfail=$?
dump_on_fail "$rc_reg_dkfail" "$REG/dkfail.log"
check "registration: a desktop-only shortcut failure names only the desktop shortcut and keeps exit 0" bash -c \
  "[ '$rc_reg_dkfail' -eq 0 ] && \
   grep -qF 'WARNING: app registration: the desktop shortcut was not registered (powershell exit 1)' '$REG/dkfail.log' && \
   ! grep -qF 'the Start Menu shortcut was not registered' '$REG/dkfail.log' && \
   ! grep -qF 'Start Menu and desktop shortcuts were not registered' '$REG/dkfail.log' && \
   grep -qF 'App registration: Add/Remove Programs entry only (desktop shortcut was not registered (powershell exit 1))' '$REG/dkfail.log' && \
   ! grep -qF 'App registration: Start Menu + desktop shortcuts' '$REG/dkfail.log' && \
   grep -qF 'HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\Corral' '$TMP/reg.log' && \
   grep -q '^Programs' '$TMP/ps-shortcuts.tsv' && \
   ! grep -q '^Desktop' '$TMP/ps-shortcuts.tsv' && \
   grep -F \"GetFolderPath('Programs')\" '$TMP/ps.log' | grep -qF 'Corral.lnk' && \
   grep -F \"GetFolderPath('Desktop')\" '$TMP/ps.log' | grep -qF 'Corral.lnk'"

REG_DOCDIR="$ROOT"; [ -f "$SRC/CUTOVER.md" ] && REG_DOCDIR="$SRC"
check "docs: CUTOVER says copy failures make registration NOT registered and names the failed shortcut precisely" bash -c \
  "grep -qF 'A missing or failed copy of' '$REG_DOCDIR/CUTOVER.md' && \
   grep -qF 'could not be copied into' '$REG_DOCDIR/CUTOVER.md' && \
   grep -qF 'names exactly the shortcut that failed' '$REG_DOCDIR/CUTOVER.md' && \
   grep -qF 'parenthesised reason names the Start Menu shortcut, the desktop shortcut, or both' '$REG_DOCDIR/CUTOVER.md' && \
   grep -qF 'desktop shortcut was not registered (powershell exit 1)' '$REG_DOCDIR/CUTOVER.md'"

# ===== unregistration: uninstall removes owned registration, leaves foreign ====================
# Task 6: a non-sandbox Windows --uninstall checks ownership before removing the Add/Remove
# Programs entry and the Start Menu/desktop shortcuts. The ARP key is deleted only when its
# DisplayIcon or UninstallString names this install root; a shortcut is deleted only when its
# TargetPath is this root's bin\corral-ui.bat; foreign or unreadable pieces are left in place and
# named, and companions are never invoked or removed. Every scenario starts from reg_reset so the
# shared reg/ps stub state cannot leak between rows; the install log and uninstall log are separate,
# and the stub logs are cleared before the uninstall when a row asserts on the uninstall calls only.
reg_win_uninstall() { # reg_win_uninstall <home> <log> [args...]
  local home="$1" log="$2"; shift 2
  env HOME="$home" PATH="$WIN_STUB:$STUB:$PATH" PS_LOG="$TMP/ps.log" CORRAL_UI_JAR="$UI_JAR" \
    bash "$SRC/install.sh" --home "$home" --uninstall "$@" </dev/null >"$log" 2>&1
}
shortcut_set_target() { # shortcut_set_target <Programs|Desktop> <target>
  local dest="$1" tgt="$2"
  [ -f "$TMP/ps-shortcuts.tsv" ] || return 0
  awk -F '\t' -v d="$dest" -v t="$tgt" 'BEGIN { OFS = "\t" } $1 == d { $3 = t } { print }' \
    "$TMP/ps-shortcuts.tsv" > "$TMP/ps-shortcuts.tsv.tmp" && mv -f "$TMP/ps-shortcuts.tsv.tmp" "$TMP/ps-shortcuts.tsv"
}

# (a) owned ARP entry and owned shortcuts: all removed and claimed.
REG_UN_OWNED="$TMP/reg-un-owned"; profile_home "$REG_UN_OWNED"
reg_reset
reg_win_run "$REG_UN_OWNED" "$REG/un-owned-install.log" --profile both --ui; rc_reg_un_oi=$?
dump_on_fail "$rc_reg_un_oi" "$REG/un-owned-install.log"
: > "$TMP/reg.log"; : > "$TMP/ps.log"
reg_win_uninstall "$REG_UN_OWNED" "$REG/un-owned.log"; rc_reg_un_o=$?
dump_on_fail "$rc_reg_un_o" "$REG/un-owned.log"
check "uninstall: owned ARP key and owned shortcuts are removed" bash -c \
  "[ '$rc_reg_un_o' -eq 0 ] && \
   grep -qF 'delete HKCU' '$TMP/reg.log' && \
   grep -F 'delete HKCU' '$TMP/reg.log' | grep -qF 'Uninstall' && \
   ! grep -qF 'Uninstall' '$TMP/reg-store.tsv' 2>/dev/null && \
   grep '^Removed:' '$REG/un-owned.log' | grep -qF 'Add/Remove Programs entry' && \
   grep '^Removed:' '$REG/un-owned.log' | grep -qF 'Start Menu shortcut (Corral.lnk)' && \
   grep '^Removed:' '$REG/un-owned.log' | grep -qF 'desktop shortcut (Corral.lnk)' && \
   grep -qF 'Remove-Item' '$TMP/ps.log' && \
   grep -qF 'Get-ChildItem' '$TMP/ps.log' && \
   [ ! -s '$TMP/ps-shortcuts.tsv' ]"

# (b) a foreign ARP key (another install root) is never deleted and is named.
REG_UN_FOREIGN="$TMP/reg-un-foreign"; profile_home "$REG_UN_FOREIGN"
reg_reset
reg_win_run "$REG_UN_FOREIGN" "$REG/un-foreign-install.log" --profile both --ui; rc_reg_un_fi=$?
dump_on_fail "$rc_reg_un_fi" "$REG/un-foreign-install.log"
PATH="$STUB:$PATH" MSYS2_ARG_CONV_EXCL='*' MSYS_NO_PATHCONV=1 reg.exe add \
  'HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\Corral' \
  /v DisplayIcon /t REG_SZ /d 'C:/Other/.corral/corral.ico' /f
PATH="$STUB:$PATH" MSYS2_ARG_CONV_EXCL='*' MSYS_NO_PATHCONV=1 reg.exe add \
  'HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\Corral' \
  /v UninstallString /t REG_SZ /d '"C:/Other/bash.exe" "C:/Other/.corral/install.sh" --uninstall' /f
: > "$TMP/reg.log"
reg_win_uninstall "$REG_UN_FOREIGN" "$REG/un-foreign.log"; rc_reg_un_f=$?
dump_on_fail "$rc_reg_un_f" "$REG/un-foreign.log"
check "uninstall: a foreign ARP key is left in place and named" bash -c \
  "[ '$rc_reg_un_f' -eq 0 ] && \
   grep -qF 'Left in place (the Add/Remove Programs entry belongs to another install: C:/Other/.corral/corral.ico)' '$REG/un-foreign.log' && \
   ! grep -qF 'delete HKCU' '$TMP/reg.log' && \
   grep -qF 'C:/Other/.corral/corral.ico' '$TMP/reg-store.tsv' && \
   grep -qF 'C:/Other/.corral/install.sh' '$TMP/reg-store.tsv' && \
   ! grep '^Removed:' '$REG/un-foreign.log' | grep -qF 'Add/Remove Programs entry'"

# an unreadable ARP entry (reg.exe query fails with something other than "unable to find", e.g.
# Access is denied) is never deleted and is named under Left in place; the key rows stay intact.
REG_UN_ARPUR="$TMP/reg-un-arp-unreadable"; profile_home "$REG_UN_ARPUR"
reg_reset
reg_win_run "$REG_UN_ARPUR" "$REG/un-arp-unreadable-install.log" --profile both --ui; rc_reg_un_aui=$?
dump_on_fail "$rc_reg_un_aui" "$REG/un-arp-unreadable-install.log"
: > "$TMP/reg.log"; : > "$TMP/ps.log"
env HOME="$REG_UN_ARPUR" PATH="$WIN_STUB:$STUB:$PATH" PS_LOG="$TMP/ps.log" REG_QUERY_FAIL=1 \
  bash "$SRC/install.sh" --home "$REG_UN_ARPUR" --uninstall </dev/null >"$REG/un-arp-unreadable.log" 2>&1; rc_reg_un_arpur=$?
dump_on_fail "$rc_reg_un_arpur" "$REG/un-arp-unreadable.log"
check "uninstall: an unreadable ARP registry entry is left in place and named" bash -c \
  "[ '$rc_reg_un_arpur' -eq 0 ] && \
   grep -qF 'Left in place (the Add/Remove Programs entry could not be read: ERROR: Access is denied.): HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\Corral' '$REG/un-arp-unreadable.log' && \
   ! grep -qF 'delete HKCU' '$TMP/reg.log' && \
   grep -qF 'HKCU' '$TMP/reg-store.tsv' && \
   grep -qF 'DisplayIcon' '$TMP/reg-store.tsv' && \
   grep -qF 'UninstallString' '$TMP/reg-store.tsv' && \
   ! grep '^Removed:' '$REG/un-arp-unreadable.log' | grep -qF 'Add/Remove Programs entry'"

# (c) a desktop shortcut pointing at another launcher is left in place and named; the owned Start
#     Menu shortcut and ARP entry still go.
REG_UN_SH="$TMP/reg-un-shortcut"; profile_home "$REG_UN_SH"
reg_reset
reg_win_run "$REG_UN_SH" "$REG/un-shortcut-install.log" --profile both --ui; rc_reg_un_si=$?
dump_on_fail "$rc_reg_un_si" "$REG/un-shortcut-install.log"
shortcut_set_target Desktop 'C:/Other/bin/corral-ui.bat'
: > "$TMP/reg.log"; : > "$TMP/ps.log"
reg_win_uninstall "$REG_UN_SH" "$REG/un-shortcut.log"; rc_reg_un_s=$?
dump_on_fail "$rc_reg_un_s" "$REG/un-shortcut.log"
check "uninstall: a shortcut pointing at another launcher is left in place" bash -c \
  "[ '$rc_reg_un_s' -eq 0 ] && \
   grep -qF 'Left in place (the desktop shortcut points at another launcher: C:/Other/bin/corral-ui.bat)' '$REG/un-shortcut.log' && \
   grep '^Desktop' '$TMP/ps-shortcuts.tsv' | grep -qF 'C:/Other/bin/corral-ui.bat' && \
   ! grep -q '^Programs' '$TMP/ps-shortcuts.tsv' && \
   ! grep '^Removed:' '$REG/un-shortcut.log' | grep -qF 'desktop shortcut' && \
   grep '^Removed:' '$REG/un-shortcut.log' | grep -qF 'Start Menu shortcut (Corral.lnk)' && \
   grep '^Removed:' '$REG/un-shortcut.log' | grep -qF 'Add/Remove Programs entry' && \
   ! grep -qF 'Uninstall' '$TMP/reg-store.tsv' 2>/dev/null"

# (d) no PowerShell on PATH: shortcuts cannot be checked, so they are left and the line says why;
#     the ARP part still removes when owned (reg.exe is present), and no shell error leaks.
REG_UN_NP="$TMP/reg-un-no-ps"; profile_home "$REG_UN_NP"
reg_reset
reg_win_run "$REG_UN_NP" "$REG/un-nops-install.log" --profile both --ui; rc_reg_un_npi=$?
dump_on_fail "$rc_reg_un_npi" "$REG/un-nops-install.log"
REG_NOPPS_STUB="$TMP/reg-un-nops-stub"; rm -rf "$REG_NOPPS_STUB"; mkdir -p "$REG_NOPPS_STUB"
printf '%s\n' '#!/bin/sh' 'echo "MINGW64_NT-10.0-22631"' > "$REG_NOPPS_STUB/uname"
cp "$TMP/reg-stub.sh" "$REG_NOPPS_STUB/reg.exe"
# Keep win_path's rendering identical to the install run: cygpath wins where the host has it, and the
# pure-bash /c/... fallback needs no tr (this restricted PATH has none), so the ARP entry is still
# recognised as this root's and removed.
if command -v cygpath >/dev/null 2>&1; then
  printf '#!/bin/sh\nexec "%s" "$@"\n' "$(command -v cygpath)" > "$REG_NOPPS_STUB/cygpath"
fi
chmod +x "$REG_NOPPS_STUB/uname" "$REG_NOPPS_STUB/reg.exe"
[ -f "$REG_NOPPS_STUB/cygpath" ] && chmod +x "$REG_NOPPS_STUB/cygpath"
: > "$TMP/reg.log"; : > "$TMP/ps.log"
env HOME="$REG_UN_NP" PATH="$REG_NOPPS_STUB:$CORETOOLS" "$BASH_BIN" \
  "$SRC/install.sh" --home "$REG_UN_NP" --uninstall >"$REG/un-no-ps.log" 2>&1; rc_reg_un_np=$?
dump_on_fail "$rc_reg_un_np" "$REG/un-no-ps.log"
check "uninstall: no PowerShell available leaves shortcuts and says so" bash -c \
  "[ '$rc_reg_un_np' -eq 0 ] && \
   grep -qF 'Left in place (no PowerShell available, so the Start Menu and desktop shortcuts could not be checked): Corral.lnk' '$REG/un-no-ps.log' && \
   grep -qF 'shortcut' '$REG/un-no-ps.log' && \
   grep -q '^Programs' '$TMP/ps-shortcuts.tsv' && grep -q '^Desktop' '$TMP/ps-shortcuts.tsv' && \
   [ ! -s '$TMP/ps.log' ] && \
   ! grep -q 'command not found' '$REG/un-no-ps.log' && \
   grep -qF 'delete HKCU' '$TMP/reg.log' && \
   ! grep -qF 'Uninstall' '$TMP/reg-store.tsv' 2>/dev/null && \
   grep '^Removed:' '$REG/un-no-ps.log' | grep -qF 'Add/Remove Programs entry'"

# (e) companions are never invoked or removed by uninstall (package-manager stubs stay silent;
#     a planted companion-like tool in the install root survives byte-for-byte).
REG_UN_CP="$TMP/reg-un-companions"; profile_home "$REG_UN_CP"
reg_reset
reg_win_run "$REG_UN_CP" "$REG/un-companions-install.log" --profile both --ui; rc_reg_un_cpi=$?
dump_on_fail "$rc_reg_un_cpi" "$REG/un-companions-install.log"
printf '#!/bin/sh\necho companion-scrcpy\n' > "$REG_UN_CP/bin/scrcpy"; chmod +x "$REG_UN_CP/bin/scrcpy"
REG_UN_CP_SHA=$(sha256sum "$REG_UN_CP/bin/scrcpy" | cut -d' ' -f1)
rm -f "$TMP/pkg.log"; : > "$TMP/reg.log"; : > "$TMP/ps.log"
env HOME="$REG_UN_CP" PATH="$WIN_STUB:$PKG_STUB:$STUB:$PATH" PS_LOG="$TMP/ps.log" \
  bash "$SRC/install.sh" --home "$REG_UN_CP" --uninstall --suggest-tools \
  </dev/null >"$REG/un-companions.log" 2>&1; rc_reg_un_cp=$?
dump_on_fail "$rc_reg_un_cp" "$REG/un-companions.log"
check "uninstall: companions are never invoked or removed" bash -c \
  "[ '$rc_reg_un_cp' -eq 0 ] && \
   { [ ! -e '$TMP/pkg.log' ] || [ ! -s '$TMP/pkg.log' ]; } && \
   [ -f '$REG_UN_CP/bin/scrcpy' ] && \
   [ \"\$(sha256sum '$REG_UN_CP/bin/scrcpy' | cut -d' ' -f1)\" = '$REG_UN_CP_SHA' ] && \
   ! grep -qF 'Optional companion tools' '$REG/un-companions.log'"

# monitor profile: its Windows install registers ARP + shortcuts, so its uninstall unregisters both.
REG_UN_MON="$TMP/reg-un-monitor"; profile_home "$REG_UN_MON"
reg_reset
reg_win_run "$REG_UN_MON" "$REG/un-mon-install.log" --profile monitor --ui; rc_reg_un_mi=$?
dump_on_fail "$rc_reg_un_mi" "$REG/un-mon-install.log"
: > "$TMP/reg.log"; : > "$TMP/ps.log"
reg_win_uninstall "$REG_UN_MON" "$REG/un-monitor.log" --profile monitor; rc_reg_un_m=$?
dump_on_fail "$rc_reg_un_m" "$REG/un-monitor.log"
check "uninstall: monitor profile uninstall removes its owned registration" bash -c \
  "[ '$rc_reg_un_m' -eq 0 ] && \
   grep -qF 'delete HKCU' '$TMP/reg.log' && \
   ! grep -qF 'Uninstall' '$TMP/reg-store.tsv' 2>/dev/null && \
   grep '^Removed:' '$REG/un-monitor.log' | grep -qF 'Add/Remove Programs entry' && \
   grep '^Removed:' '$REG/un-monitor.log' | grep -qF 'Start Menu shortcut (Corral.lnk)' && \
   grep '^Removed:' '$REG/un-monitor.log' | grep -qF 'desktop shortcut (Corral.lnk)' && \
   [ ! -s '$TMP/ps-shortcuts.tsv' ]"

# agent profile: ARP only, no shortcuts created; uninstall deletes the owned ARP key and claims no
# shortcut lines.
REG_UN_AG="$TMP/reg-un-agent"; profile_home "$REG_UN_AG"
reg_reset
reg_win_run "$REG_UN_AG" "$REG/un-agent-install.log" --profile agent --url "http://corral-lab:8798"; rc_reg_un_ai=$?
dump_on_fail "$rc_reg_un_ai" "$REG/un-agent-install.log"
: > "$TMP/reg.log"; : > "$TMP/ps.log"
reg_win_uninstall "$REG_UN_AG" "$REG/un-agent.log" --profile agent; rc_reg_un_a=$?
dump_on_fail "$rc_reg_un_a" "$REG/un-agent.log"
check "uninstall: agent profile uninstall removes its owned ARP key and claims no shortcuts" bash -c \
  "[ '$rc_reg_un_a' -eq 0 ] && \
   grep -qF 'delete HKCU' '$TMP/reg.log' && \
   ! grep -qF 'Uninstall' '$TMP/reg-store.tsv' 2>/dev/null && \
   grep '^Removed:' '$REG/un-agent.log' | grep -qF 'Add/Remove Programs entry' && \
   ! grep -q 'shortcut' '$REG/un-agent.log' && \
   ! grep -qF 'Remove-Item' '$TMP/ps.log' && \
   { [ ! -e '$TMP/ps-shortcuts.tsv' ] || [ ! -s '$TMP/ps-shortcuts.tsv' ]; }"

# Q2 profile coexistence: a host install plus an agent install share the same root; uninstalling the
# agent must keep the host's ARP entry, shortcuts and registration copies, and say so.
REG_UN_HOST_AG="$TMP/reg-un-host-agent"; profile_home "$REG_UN_HOST_AG"
reg_reset
reg_win_run "$REG_UN_HOST_AG" "$REG/un-host-agent-host.log" --profile both --ui; rc_reg_un_hah=$?
dump_on_fail "$rc_reg_un_hah" "$REG/un-host-agent-host.log"
reg_win_run "$REG_UN_HOST_AG" "$REG/un-host-agent-agent.log" --profile agent --url "http://corral-lab:8798"; rc_reg_un_haa=$?
dump_on_fail "$rc_reg_un_haa" "$REG/un-host-agent-agent.log"
REG_UN_HOST_AG_STORE=$(sha256sum "$TMP/reg-store.tsv" | cut -d' ' -f1)
REG_UN_HOST_AG_TABLE=$(sha256sum "$TMP/ps-shortcuts.tsv" | cut -d' ' -f1)
: > "$TMP/reg.log"; : > "$TMP/ps.log"
reg_win_uninstall "$REG_UN_HOST_AG" "$REG/un-host-agent.log" --profile agent; rc_reg_un_ha=$?
dump_on_fail "$rc_reg_un_ha" "$REG/un-host-agent.log"
check "uninstall: a coexisting host keeps its registration and shortcuts when the agent profile uninstalls" bash -c \
  "[ '$rc_reg_un_ha' -eq 0 ] && \
   [ \"\$(sha256sum '$TMP/reg-store.tsv' | cut -d' ' -f1)\" = '$REG_UN_HOST_AG_STORE' ] && \
   grep -qF 'Uninstall\\Corral' '$TMP/reg-store.tsv' && \
   [ \"\$(sha256sum '$TMP/ps-shortcuts.tsv' | cut -d' ' -f1)\" = '$REG_UN_HOST_AG_TABLE' ] && \
   grep -q '^Programs' '$TMP/ps-shortcuts.tsv' && grep -q '^Desktop' '$TMP/ps-shortcuts.tsv' && \
   ! grep -q 'delete' '$TMP/reg.log' && ! grep -qF 'Remove-Item' '$TMP/ps.log' && \
   [ -f '$REG_UN_HOST_AG/.corral/install.sh' ] && [ -f '$REG_UN_HOST_AG/.corral/corral.ico' ] && \
   grep -qF \"Left in place (the Add/Remove Programs entry belongs to this host\" '$REG/un-host-agent.log' && \
   ! grep -qF 'and shortcuts belong' '$REG/un-host-agent.log' && \
   grep -qF 'HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\Corral' '$REG/un-host-agent.log'"

# Q2 monitor-only cleanup: no host exists, so unregistration removes ARP/shortcuts and the two
# registration copies it placed in ~/.corral, naming them in Removed:.
REG_UN_MONONLY="$TMP/reg-un-monitor-only"; profile_home "$REG_UN_MONONLY"
reg_reset
reg_win_run "$REG_UN_MONONLY" "$REG/un-mononly-install.log" --profile monitor --ui; rc_reg_un_moi=$?
dump_on_fail "$rc_reg_un_moi" "$REG/un-mononly-install.log"
: > "$TMP/reg.log"; : > "$TMP/ps.log"
reg_win_uninstall "$REG_UN_MONONLY" "$REG/un-mononly.log" --profile monitor; rc_reg_un_mo=$?
dump_on_fail "$rc_reg_un_mo" "$REG/un-mononly.log"
check "uninstall: a monitor-only uninstall removes the owned registration and its copied install.sh and corral.ico" bash -c \
  "[ '$rc_reg_un_mo' -eq 0 ] && \
   ! grep -qF 'Uninstall\\Corral' '$TMP/reg-store.tsv' 2>/dev/null && \
   [ ! -e '$REG_UN_MONONLY/.corral/install.sh' ] && [ ! -e '$REG_UN_MONONLY/.corral/corral.ico' ] && \
   grep '^Removed:' '$REG/un-mononly.log' | grep -qF '~/.corral/install.sh' && \
   grep '^Removed:' '$REG/un-mononly.log' | grep -qF '~/.corral/corral.ico' && \
   grep -qF 'delete HKCU' '$TMP/reg.log'"

# Q2 monitor coexistence: host + monitor share the root; the monitor uninstall removes the console
# launcher it owns, so owned shortcuts (which point at that launcher) go too, while the host's ARP
# entry and registration copies stay and the note names only the ARP entry as the host's.
REG_UN_HOST_MON="$TMP/reg-un-host-monitor"; profile_home "$REG_UN_HOST_MON"
reg_reset
reg_win_run "$REG_UN_HOST_MON" "$REG/un-host-monitor-host.log" --profile both --ui; rc_reg_un_hmh=$?
dump_on_fail "$rc_reg_un_hmh" "$REG/un-host-monitor-host.log"
reg_win_run "$REG_UN_HOST_MON" "$REG/un-host-monitor-monitor.log" --profile monitor --ui; rc_reg_un_hmm=$?
dump_on_fail "$rc_reg_un_hmm" "$REG/un-host-monitor-monitor.log"
REG_UN_HOST_MON_STORE=$(sha256sum "$TMP/reg-store.tsv" | cut -d' ' -f1)
: > "$TMP/reg.log"; : > "$TMP/ps.log"
reg_win_uninstall "$REG_UN_HOST_MON" "$REG/un-host-monitor.log" --profile monitor; rc_reg_un_hm=$?
dump_on_fail "$rc_reg_un_hm" "$REG/un-host-monitor.log"
check "uninstall: monitor-profile uninstall with a coexisting host removes owned shortcuts but keeps the host's ARP entry and copies" bash -c \
  "[ '$rc_reg_un_hm' -eq 0 ] && \
   [ \"\$(sha256sum '$TMP/reg-store.tsv' | cut -d' ' -f1)\" = '$REG_UN_HOST_MON_STORE' ] && \
   grep -qF 'Uninstall\\Corral' '$TMP/reg-store.tsv' && \
   [ -f '$REG_UN_HOST_MON/.corral/install.sh' ] && [ -f '$REG_UN_HOST_MON/.corral/corral.ico' ] && \
   [ ! -s '$TMP/ps-shortcuts.tsv' ] && ! grep -q '^Programs' '$TMP/ps-shortcuts.tsv' && \
   ! grep -q 'delete' '$TMP/reg.log' && \
   grep -F \"GetFolderPath('Programs')\" '$TMP/ps.log' | grep -qF 'TargetPath' && \
   grep -qF 'Remove-Item' '$TMP/ps.log' && \
   grep '^Removed:' '$REG/un-host-monitor.log' | grep -qF 'Start Menu shortcut (Corral.lnk)' && \
   grep '^Removed:' '$REG/un-host-monitor.log' | grep -qF 'desktop shortcut (Corral.lnk)' && \
   ! grep '^Removed:' '$REG/un-host-monitor.log' | grep -qF 'Add/Remove Programs entry' && \
   grep -qF \"Left in place (the Add/Remove Programs entry belongs to this host\" '$REG/un-host-monitor.log' && \
   ! grep -qF 'and shortcuts belong' '$REG/un-host-monitor.log' && \
   grep -qF 'HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\Corral' '$REG/un-host-monitor.log'"

# Q2 negative monitor coexist case: a foreign shortcut (TargetPath = another launcher) is still left
# in place and named by the --keep-arp shortcut pass, while the owned ARP entry and copies stay.
REG_UN_HOST_MON_FOR="$TMP/reg-un-host-monitor-foreign"; profile_home "$REG_UN_HOST_MON_FOR"
reg_reset
reg_win_run "$REG_UN_HOST_MON_FOR" "$REG/un-host-mon-for-host.log" --profile both --ui; rc_reg_un_hmfh=$?
dump_on_fail "$rc_reg_un_hmfh" "$REG/un-host-mon-for-host.log"
reg_win_run "$REG_UN_HOST_MON_FOR" "$REG/un-host-mon-for-monitor.log" --profile monitor --ui; rc_reg_un_hmfm=$?
dump_on_fail "$rc_reg_un_hmfm" "$REG/un-host-mon-for-monitor.log"
shortcut_set_target Programs 'C:/Other/bin/corral-ui.bat'
shortcut_set_target Desktop 'C:/Other/bin/corral-ui.bat'
REG_UN_HOST_MON_FOR_STORE=$(sha256sum "$TMP/reg-store.tsv" | cut -d' ' -f1)
: > "$TMP/reg.log"; : > "$TMP/ps.log"
reg_win_uninstall "$REG_UN_HOST_MON_FOR" "$REG/un-host-mon-for.log" --profile monitor; rc_reg_un_hmf=$?
dump_on_fail "$rc_reg_un_hmf" "$REG/un-host-mon-for.log"
check "uninstall: foreign shortcuts are left and named in the monitor-coexist uninstall" bash -c \
  "[ '$rc_reg_un_hmf' -eq 0 ] && \
   [ \"\$(sha256sum '$TMP/reg-store.tsv' | cut -d' ' -f1)\" = '$REG_UN_HOST_MON_FOR_STORE' ] && \
   grep -q '^Programs' '$TMP/ps-shortcuts.tsv' && grep -q '^Desktop' '$TMP/ps-shortcuts.tsv' && \
   grep '^Programs' '$TMP/ps-shortcuts.tsv' | grep -qF 'C:/Other/bin/corral-ui.bat' && \
   grep '^Desktop' '$TMP/ps-shortcuts.tsv' | grep -qF 'C:/Other/bin/corral-ui.bat' && \
   ! grep -qF 'Remove-Item' '$TMP/ps.log' && \
   grep -qF 'Left in place (the Start Menu shortcut points at another launcher: C:/Other/bin/corral-ui.bat)' '$REG/un-host-mon-for.log' && \
   grep -qF 'Left in place (the desktop shortcut points at another launcher: C:/Other/bin/corral-ui.bat)' '$REG/un-host-mon-for.log' && \
   ! grep '^Removed:' '$REG/un-host-mon-for.log' | grep -qF 'shortcut' && \
   [ -f '$REG_UN_HOST_MON_FOR/.corral/install.sh' ] && [ -f '$REG_UN_HOST_MON_FOR/.corral/corral.ico' ] && \
   ! grep -q 'delete' '$TMP/reg.log' && \
   grep -qF \"Left in place (the Add/Remove Programs entry belongs to this host\" '$REG/un-host-mon-for.log'"

# an unreadable shortcut: read fails, so it is left in place and named; ARP (owned) still goes.
REG_UN_UR="$TMP/reg-un-unreadable"; profile_home "$REG_UN_UR"
reg_reset
reg_win_run "$REG_UN_UR" "$REG/un-unreadable-install.log" --profile both --ui; rc_reg_un_ui=$?
dump_on_fail "$rc_reg_un_ui" "$REG/un-unreadable-install.log"
: > "$TMP/reg.log"; : > "$TMP/ps.log"
env HOME="$REG_UN_UR" PATH="$WIN_STUB:$STUB:$PATH" PS_LOG="$TMP/ps.log" PS_READ_FAIL=1 \
  bash "$SRC/install.sh" --home "$REG_UN_UR" --uninstall </dev/null >"$REG/un-unreadable.log" 2>&1; rc_reg_un_ur=$?
dump_on_fail "$rc_reg_un_ur" "$REG/un-unreadable.log"
check "uninstall: an unreadable shortcut is left in place and named" bash -c \
  "[ '$rc_reg_un_ur' -eq 0 ] && \
   grep -qF 'Left in place (the Start Menu shortcut could not be read): Corral.lnk' '$REG/un-unreadable.log' && \
   grep -qF 'Left in place (the desktop shortcut could not be read): Corral.lnk' '$REG/un-unreadable.log' && \
   grep -q '^Programs' '$TMP/ps-shortcuts.tsv' && grep -q '^Desktop' '$TMP/ps-shortcuts.tsv' && \
   ! grep -qF 'Remove-Item' '$TMP/ps.log' && \
   ! grep '^Removed:' '$REG/un-unreadable.log' | grep -qF 'shortcut' && \
   grep -qF 'delete HKCU' '$TMP/reg.log'"

# a foreign Start Menu shortcut keeps the Corral folder (never removed while non-empty) and is named;
# the owned desktop shortcut and ARP entry still go.
REG_UN_FSM="$TMP/reg-un-foreign-sm"; profile_home "$REG_UN_FSM"
reg_reset
reg_win_run "$REG_UN_FSM" "$REG/un-fsm-install.log" --profile both --ui; rc_reg_un_fsmi=$?
dump_on_fail "$rc_reg_un_fsmi" "$REG/un-fsm-install.log"
shortcut_set_target Programs 'C:/Other/bin/corral-ui.bat'
: > "$TMP/reg.log"; : > "$TMP/ps.log"
reg_win_uninstall "$REG_UN_FSM" "$REG/un-fsm.log"; rc_reg_un_fsm=$?
dump_on_fail "$rc_reg_un_fsm" "$REG/un-fsm.log"
check "uninstall: a foreign Start Menu shortcut keeps the Corral folder and names it" bash -c \
  "[ '$rc_reg_un_fsm' -eq 0 ] && \
   grep -qF 'Left in place (the Start Menu shortcut points at another launcher: C:/Other/bin/corral-ui.bat)' '$REG/un-fsm.log' && \
   grep '^Programs' '$TMP/ps-shortcuts.tsv' | grep -qF 'C:/Other/bin/corral-ui.bat' && \
   ! grep -q '^Desktop' '$TMP/ps-shortcuts.tsv' && \
   ! grep -qF 'Get-ChildItem' '$TMP/ps.log' && \
   ! grep '^Removed:' '$REG/un-fsm.log' | grep -qF 'Start Menu shortcut' && \
   ! grep '^Removed:' '$REG/un-fsm.log' | grep -qF 'Start Menu Corral folder' && \
   grep '^Removed:' '$REG/un-fsm.log' | grep -qF 'desktop shortcut (Corral.lnk)'"

# a shortcut removal that fails is left in place and named, never claimed removed.
REG_UN_RMF="$TMP/reg-un-rmfail"; profile_home "$REG_UN_RMF"
reg_reset
reg_win_run "$REG_UN_RMF" "$REG/un-rmfail-install.log" --profile both --ui; rc_reg_un_rmi=$?
dump_on_fail "$rc_reg_un_rmi" "$REG/un-rmfail-install.log"
: > "$TMP/reg.log"; : > "$TMP/ps.log"
env HOME="$REG_UN_RMF" PATH="$WIN_STUB:$STUB:$PATH" PS_LOG="$TMP/ps.log" PS_REMOVE_FAIL=1 \
  bash "$SRC/install.sh" --home "$REG_UN_RMF" --uninstall </dev/null >"$REG/un-rmfail.log" 2>&1; rc_reg_un_rm=$?
dump_on_fail "$rc_reg_un_rm" "$REG/un-rmfail.log"
check "uninstall: a shortcut that cannot be removed is left in place and named" bash -c \
  "[ '$rc_reg_un_rm' -eq 0 ] && \
   grep -qF 'Left in place (the Start Menu shortcut could not be removed): Corral.lnk' '$REG/un-rmfail.log' && \
   grep -qF 'Left in place (the desktop shortcut could not be removed): Corral.lnk' '$REG/un-rmfail.log' && \
   grep -q '^Programs' '$TMP/ps-shortcuts.tsv' && grep -q '^Desktop' '$TMP/ps-shortcuts.tsv' && \
   ! grep -qF 'Get-ChildItem' '$TMP/ps.log' && \
   ! grep '^Removed:' '$REG/un-rmfail.log' | grep -qF 'shortcut' && \
   grep -qF 'delete HKCU' '$TMP/reg.log'"

# ===== row 30 / F1: the LATE stub dirs (created after the first audit) are covered too =====
# The audit above runs before ROW 109/112/114, the companion PTY block (PP_NOPKG exists only where
# script(1) does) and the registration/unregistration rows. Repeat the discovery at the end so the
# invariant holds over the whole suite. NOP_STUB and REG_NOPPS_STUB are the ONLY dirs DEFINED by
# having no PowerShell (their rows test the no-PowerShell paths), so they are excluded from the
# powershell.exe checks; every dir must still resolve reg.exe under $TMP through the suite's stub.
late_audit_dirs=$(find "$TMP" -maxdepth 2 -type f \( -name uname -o -name schtasks -o -name cygpath \) \
  -exec dirname {} \; | sort -u)
check "windows stubs: the end-of-suite audit found the late stub dirs (it cannot pass vacuously)" \
  test "$(printf '%s\n' "$late_audit_dirs" | grep -c .)" -ge 15
late_ps_missing=$(printf '%s\n' "$late_audit_dirs" | while IFS= read -r d; do
  [ -n "$d" ] || continue
  [ "$d" = "$NOP_STUB" ] && continue
  [ "$d" = "$REG_NOPPS_STUB" ] && continue
  [ -x "$d/powershell.exe" ] || printf '%s ' "$d"
done)
check "windows stubs: every late audited dir except the no-PowerShell ones carries powershell.exe (F1)" \
  test -z "$late_ps_missing"
late_ps_host=$(printf '%s\n' "$late_audit_dirs" | while IFS= read -r d; do
  [ -n "$d" ] || continue
  [ "$d" = "$NOP_STUB" ] && continue
  [ "$d" = "$REG_NOPPS_STUB" ] && continue
  r=$(env PATH="$d:$STUB:$PATH" bash -c 'command -v powershell.exe' 2>/dev/null)
  case "$r" in "$TMP"/*) ;; *) printf '%s->%s ' "$d" "${r:-none}";; esac
done)
check "windows stubs: the late stub dirs also carry or resolve the suite's stubs (F1)" \
  test -z "$late_ps_host"
late_reg_host=$(printf '%s\n' "$late_audit_dirs" | while IFS= read -r d; do
  [ -n "$d" ] || continue
  r=$(env PATH="$d:$STUB:$PATH" bash -c 'command -v reg.exe' 2>/dev/null)
  case "$r" in "$TMP"/*) ;; *) printf '%s->%s ' "$d" "${r:-none}";; esac
done)
check "windows stubs: reg.exe resolution in every late audited dir lands on the suite's stub (F1)" \
  test -z "$late_reg_host"

# ===== review 43 §3: the README's cutover links must resolve where the README is =====
# README.md is shipped verbatim in the bundle, so its [CUTOVER.md](CUTOVER.md#updates) link has to
# resolve in the extracted bundle AND in a checkout — with that exact case (the bundle used to ship
# `cutover.md`, which is a 404 on Linux and on GitHub) — and the anchor has to name a real section.
# This block runs in both modes: the bundle's own README beside the bundle's CUTOVER.md, or the
# repo README beside the repo's CUTOVER.md.
DOCDIR="$ROOT"; [ -f "$SRC/README.md" ] && DOCDIR="$SRC"
check "docs: the README's cutover doc is a file named exactly as linked" test -f "$DOCDIR/CUTOVER.md"
# 48/49: the skill and CUTOVER must not drift back to the old "SIGKILL frees it in ~3 s" story, and
# both must say the CLI renews while the command runs (row 48).
check "49 docs: the shipped skill has no stale 'about 3 s' SIGKILL hand-over" bash -c \
  "! grep -qE 'about 3 s(econds)?' '$SKILL_SRC'"
check "49 docs: CUTOVER has no stale 'about 3 s' SIGKILL hand-over" bash -c \
  "! grep -qE 'about 3 s(econds)?' '$DOCDIR/CUTOVER.md'"
check "48 docs: the skill says the CLI renews the lease while the command runs" grep -qF \
  'renews the lease while the command runs' "$SKILL_SRC"
check "48 docs: CUTOVER says the CLI renews the lease while the command runs" grep -qF \
  'The CLI renews the lease while the command runs' "$DOCDIR/CUTOVER.md"
check "90 docs: the skill says install creates the Claude Code link for you" grep -qF \
  'install creates that link for you' "$SKILL_SRC"
# 55: the knob every claim/wait/lease/renew reads must be documented where the TTL is, with the default
# and the replacements it makes (and refuses) so a short test hold cannot silently lose a lease.
check "55 docs: CUTOVER names CORRAL_LEASE_TTL_SECONDS, its default and its readers" bash -c \
  "grep -qF 'CORRAL_LEASE_TTL_SECONDS' '$DOCDIR/CUTOVER.md' && grep -qF 'default is 1800 seconds' '$DOCDIR/CUTOVER.md' && grep -qF 'overrides it for' '$DOCDIR/CUTOVER.md' && grep -qF '\`claim\`, \`wait\`, \`lease\`' '$DOCDIR/CUTOVER.md' && grep -qF '\`renew\`' '$DOCDIR/CUTOVER.md'"
check "55 docs: CUTOVER gives the 10 s floor, the 86400 s cap and the stderr warning" bash -c \
  "grep -qF 'below 10 seconds is raised to 10' '$DOCDIR/CUTOVER.md' && grep -qF 'above 86400 seconds is clamped to 86400' '$DOCDIR/CUTOVER.md' && grep -qF 'warning on stderr' '$DOCDIR/CUTOVER.md'"
check "55 docs: the shipped skill names the knob, its readers and the floor/cap" bash -c \
  "grep -qF 'CORRAL_LEASE_TTL_SECONDS' '$SKILL_SRC' && grep -qF '\`claim\`, \`wait\`, \`lease\` and' '$SKILL_SRC' && grep -qF '\`renew\`' '$SKILL_SRC' && grep -qF 'below 10 s is raised to 10' '$SKILL_SRC' && grep -qF 'above 86400 s is clamped' '$SKILL_SRC'"
check "59 docs: the shipped skill says an edit opts the copy out of updates" bash -c \
  "grep -qF 'opts this copy out' '$SKILL_SRC' && grep -qF 'updates leave it alone' '$SKILL_SRC'"
check "61 docs: the shipped skill says a byte-for-byte restore of the CURRENT bundle rejoins updates" bash -c \
  "grep -qF \"restore bytes that exactly match the current bundle's copy\" '$SKILL_SRC' && grep -qF 'install adopts those and the copy rejoins updates' '$SKILL_SRC' && grep -qF 'anything else stays left alone' '$SKILL_SRC' && ! grep -qF 'restoring the shipped bytes by hand does not rejoin' '$SKILL_SRC'"
check "61 docs: the shipped skill still gives delete-and-reinstall as the reliable way back" bash -c \
  "grep -qF 'delete the file and re-run' '$SKILL_SRC' && grep -qF 'corral update --apply' '$SKILL_SRC'"
check "60 docs: CUTOVER says a blank knob is unset and an oversized value is not a positive integer" bash -c \
  "grep -qF 'including a value too large for a 64-bit integer' '$DOCDIR/CUTOVER.md' && grep -qF 'an unset or blank knob is silent' '$DOCDIR/CUTOVER.md'"
check "60 docs: the shipped skill says a blank value is unset and an oversized value is not a positive integer" bash -c \
  "grep -qF 'including one too large for a 64-bit integer' '$SKILL_SRC' && grep -qF 'an unset or blank value is silent' '$SKILL_SRC'"
# 63: an operator must be able to read whose Scheduled Task the installer will touch, and the one
# remaining edge (a deliberately nested install) must be named with what to do about it. Match
# phrases, not whole lines, so rewrapping the paragraph does not break the row.
check "63 docs: CUTOVER gives the un-translated ownership rule and the nested-install edge" bash -c \
  "grep -qF 'data that is not translated' '$DOCDIR/CUTOVER.md' && grep -qF 'schtasks /query /fo CSV /nh' '$DOCDIR/CUTOVER.md' && grep -qF 'Task To Run:' '$DOCDIR/CUTOVER.md' && grep -qF 'never guessed' '$DOCDIR/CUTOVER.md' && grep -qF 'not ours' '$DOCDIR/CUTOVER.md' && grep -qF 'unverified' '$DOCDIR/CUTOVER.md' && grep -qF 'any Windows display language' '$DOCDIR/CUTOVER.md' && grep -qF 'uninstall the inner one first' '$DOCDIR/CUTOVER.md' && grep -qF \"register the inner one's task elsewhere\" '$DOCDIR/CUTOVER.md' && grep -qF 'stops the inner daemon' '$DOCDIR/CUTOVER.md'"
# 80: an operator must know when the shim heals (one 10 s tick while the daemon runs, or the next
# start), that the updated binary is kept as adb.real, and that reinstalling is the manual fallback
# rather than a routine step after every SDK update.
check "80 docs: the README says when the SDK shim heals and that reinstall is the fallback" bash -c \
  "grep -qF 'checks the SDK adb shim every 10 seconds' '$DOCDIR/README.md' && grep -qF 'heals at the next start' '$DOCDIR/README.md' && grep -qF 'keeping the updated binary as \`adb.real\`' '$DOCDIR/README.md' && grep -qF 'manual fallback' '$DOCDIR/README.md'"
# A8 F1: the install section must not leave the PATH step implicit ("once ~/bin ... is ahead of the
# SDK") — that sentence was the friction. It prints the same one-line export the installer prints.
check "F1 docs: the README's install section prints the one-line PATH export" bash -c \
  "grep -qF 'export PATH=\"\$HOME/bin:\$PATH\"' '$DOCDIR/README.md'"
check "F1 docs: the README still says the wrapper has to precede the SDK on PATH" bash -c \
  "grep -qF 'ahead of the Android SDK on \`PATH\`' '$DOCDIR/README.md'"
# A8 F4: a refusal a README reader can avoid — an adb outside the SDK stops the install before any
# write, and the no-adb path points at the demo pool rather than leaving an empty daemon.
check "F4 docs: the README says an adb outside the SDK is refused before anything is written" bash -c \
  "grep -qF 'is not the SDK' '$DOCDIR/README.md' && grep -qF 'before anything is written' '$DOCDIR/README.md'"
check "F4 docs: CUTOVER names the preflight refusal and the --no-sdk-shim way through it" bash -c \
  "grep -qF 'is not in an Android SDK' '$DOCDIR/CUTOVER.md' && grep -qF -- '--no-sdk-shim' '$DOCDIR/CUTOVER.md'"
# 97: an operator copies this block as one paste. A failed download or a checksum mismatch must stop
# the run before extraction and install, so every step but the last ends in && and the checksum
# precedes unzip. The row reads the fenced block under "## Install", so a version bump does not
# break it; it asserts the chain, not the tag.
README_INSTALL="$TMP/readme-install-block"
awk '/^## Install/{f=1} f && /^```sh$/{b=1;next} b && /^```$/{exit} b' "$DOCDIR/README.md" \
  | sed -e '/^[[:space:]]*$/d' -e '/^[[:space:]]*#/d' > "$README_INSTALL"
check "97 docs: the README install block chains download -> checksum -> unzip -> install with &&" \
  bash -c '
    block=$1
    [ -s "$block" ] || { echo "no install block found"; exit 1; }
    if head -n -1 "$block" | grep -qv "&&$"; then
      echo "an unchained command would run after a failed step:"
      head -n -1 "$block" | grep -v "&&$"
      exit 1
    fi
    case "$(head -1 "$block")" in
      *"curl "*".zip"*"&&") ;;
      *) echo "the chain does not start with the zip download"; exit 1;;
    esac
    tail -1 "$block" | grep -q "install\.sh" || { echo "the chain does not end in install.sh"; exit 1; }
    sha=$(grep -n "sha256sum -c" "$block" | cut -d: -f1)
    unzip=$(grep -n "^unzip" "$block" | cut -d: -f1)
    inst=$(grep -n "install\.sh" "$block" | cut -d: -f1)
    [ -n "$sha" ] && [ -n "$unzip" ] && [ -n "$inst" ] && [ "$sha" -lt "$unzip" ] && [ "$unzip" -lt "$inst" ]
  ' _ "$README_INSTALL"
# The listing, not the path: on a case-insensitive filesystem (macOS) `cutover.md` IS `CUTOVER.md`,
# so `test ! -e` fails there — the one platform where a name mismatch is invisible. An exact-name
# listing prints the name as stored, so a real lowercase copy still fails and this passes anywhere.
check "docs: no lowercase cutover.md shipped beside it (exact-name listing, so a case-insensitive host cannot fool it)" \
  bash -c "[ -z \"\$(ls '$DOCDIR' | grep -x cutover.md)\" ]"
# The closing hint is the only pointer a bundle-only reader gets to the guide, and the POSIX guard
# above deletes it from both logs before comparing — so pin it here, explicitly: it must be emitted,
# name the copy a bundle-only reader actually has, and point at what the guide offers (review 44 §5:
# it used to send readers to a cutover checklist the rewritten guide no longer contains).
check "docs: the installer's closing hint points at the adoption guide, not a checklist" bash -c \
  "grep -qxF 'Adoption guide (CUTOVER.md beside this installer; at the repo root in a source checkout): install, the claim/lease/wait loop, Gradle builds, emulators, the console, updates and known limits.' '$TMP/install1.log' && ! grep -q 'Cutover checklist' '$TMP/install1.log'"
# SECURITY.md is linked from the guide's Updates section, so it must ship beside it (same class of
# break as the missing cutover doc): a file named exactly as linked, in the bundle and in a checkout.
check "docs: SECURITY.md ships beside the guide the link is in" test -f "$DOCDIR/SECURITY.md"
check "docs: the guide's SECURITY.md link resolves" bash -c \
  "grep -q '](SECURITY.md)' '$DOCDIR/CUTOVER.md'"
check "row59 docs: SECURITY says the monitor token does not gate adb traffic off the devices" bash -c \
  "grep -qF 'The monitor token does not keep a machine with network' '$DOCDIR/SECURITY.md' && grep -qF 'reach to the adb server off the devices' '$DOCDIR/SECURITY.md' && grep -qF 'adb traffic is not token-gated' '$DOCDIR/SECURITY.md'"
check "row59 docs: CUTOVER tells lab branches to set CORRAL_UPDATE_CHECK=off until rebased" bash -c \
  "grep -qF 'Lab/test machines built from a lab branch' '$DOCDIR/CUTOVER.md' && grep -qF 'CORRAL_UPDATE_CHECK=off' '$DOCDIR/CUTOVER.md' && grep -qF 'offers a downgrade' '$DOCDIR/CUTOVER.md'"
doc_anchors=$(grep -E '^#+ ' "$DOCDIR/CUTOVER.md" | tr 'A-Z' 'a-z' \
  | sed -E 's/^#+ //; s/[^a-z0-9]+/-/g; s/^-+//; s/-+$//')
doc_frags=$(grep -oE '\]\(CUTOVER\.md#[a-z0-9-]+\)' "$DOCDIR/README.md" | sed -E 's/^\]\(CUTOVER\.md#//; s/\)$//')
check "docs: the README links to at least one cutover section" test -n "$doc_frags"
for frag in $doc_frags; do
  check "docs: README's CUTOVER.md#$frag names a real section" grep -qxF "$frag" <<<"$doc_anchors"
done
# Row 114: the shipped docs describe the Windows console launcher and its scope truthfully.
check "114 docs: README names the Windows console launcher and the direct javaw monitor handoff" bash -c \
  "grep -qF '~/bin/corral-ui.bat' '$DOCDIR/README.md' && grep -qF '\"<javaw-path>\" -jar \"<ui-jar>\" --monitor-token-stdin' '$DOCDIR/README.md' && ! grep -qF 'corral-ui.bat --monitor-token-stdin' '$DOCDIR/README.md'"
check "114 docs: CUTOVER names the Windows console launcher, Start Menu deferral, marker-guarded uninstall and direct javaw handoff" bash -c \
  "grep -qF '~/bin/corral-ui.bat' '$DOCDIR/CUTOVER.md' && grep -qF '\"<javaw-path>\" -jar \"<ui-jar>\" --monitor-token-stdin' '$DOCDIR/CUTOVER.md' && ! grep -qF 'corral-ui.bat --monitor-token-stdin' '$DOCDIR/CUTOVER.md' && grep -qF 'Start Menu' '$DOCDIR/CUTOVER.md' && grep -qF 'marker-guarded' '$DOCDIR/CUTOVER.md'"
check "114 docs: SECURITY states the Windows launcher carries no token or URL and the direct javaw handoff" bash -c \
  "grep -qF '~/bin/corral-ui.bat' '$DOCDIR/SECURITY.md' && grep -qF '\"<javaw-path>\" -jar \"<ui-jar>\" --monitor-token-stdin' '$DOCDIR/SECURITY.md' && ! grep -qF 'corral-ui.bat --monitor-token-stdin' '$DOCDIR/SECURITY.md' && grep -qF 'carries no token and no URL' '$DOCDIR/SECURITY.md'"
check "114 docs: no shipped doc or installer still claims Windows has no corral-ui launcher" bash -c \
  "! grep -qF 'no corral-ui shim or app-grid launcher on Windows' '$DOCDIR/README.md' '$DOCDIR/CUTOVER.md' '$DOCDIR/SECURITY.md' '$SRC/install.sh' && ! grep -qF 'the bundle ships no corral-ui.bat' '$DOCDIR/CUTOVER.md' '$DOCDIR/README.md' '$DOCDIR/SECURITY.md' '$SRC/install.sh'"
# Review 61: tokens off the installer command line as the documented channel, no 404 per-OS
# download link, the monitor .desktop tokenless note, and the agent never-mints wording.
check "61 docs: README preset example leads with --answers-file and marks the value flags ps-visible" bash -c \
  "grep -qF '# preferred: a 0600 answers file keeps tokens off install.sh' '$DOCDIR/README.md' && grep -qF 'visible in ps / /proc/<pid>/cmdline' '$DOCDIR/README.md' && grep -qF 'weaker channel' '$DOCDIR/SECURITY.md' && grep -qF '/proc/<pid>/cmdline' '$DOCDIR/SECURITY.md' && grep -qF 'shell history' '$DOCDIR/SECURITY.md' && grep -qF 'the documented channel' '$DOCDIR/SECURITY.md' && grep -qF 'internal helper' '$DOCDIR/SECURITY.md' && grep -qF 'internal helper-tool' '$DOCDIR/README.md'"
check "61 docs: README's download block uses a version placeholder, not the 404 v0.1.9 per-OS asset" bash -c \
  "grep -qF 'releases/download/v<version>/corral-<version>-linux.zip' '$DOCDIR/README.md' && ! grep -qF 'v0.1.9/corral-0.1.9-linux.zip' '$DOCDIR/README.md' && ! grep -qF 'corral-0.1.9-linux.zip' '$DOCDIR/README.md' && grep -qF 'release version number you are installing' '$DOCDIR/README.md'"
check "61 docs: README and CUTOVER note a monitor install ships no app-grid launcher (launch from a terminal)" bash -c \
  "grep -qF 'a \`monitor\` install ships no app-grid launcher' '$DOCDIR/README.md' && grep -qF 'A \`monitor\` box gets no app-grid launcher' '$DOCDIR/CUTOVER.md' && grep -qF 'there is no token prompt' '$DOCDIR/README.md' && grep -qF 'the console never prompts for a token' '$DOCDIR/CUTOVER.md'"
check "61 docs: README and CUTOVER say an agent never mints a token and the monitor token is optional" bash -c \
  "grep -qF 'never mints a token' '$DOCDIR/README.md' && grep -qF 'never mints a token' '$DOCDIR/CUTOVER.md' && grep -qF 'a monitor token is optional at' '$DOCDIR/README.md' && grep -qF 'a monitor token is' '$DOCDIR/CUTOVER.md'"
# Network reachability and firewall responsibility (v0.2.0): README and SECURITY point at the
# CUTOVER section, which pins the CORRAL_BIND forms, scoped firewall examples and troubleshooting.
check "docs: README links the Reaching the daemon from other machines CUTOVER section" \
  grep -qF '](CUTOVER.md#reaching-the-daemon-from-other-machines)' "$DOCDIR/README.md"
check "docs: CUTOVER has the Reaching the daemon from other machines section" \
  grep -qxF '## Reaching the daemon from other machines' "$DOCDIR/CUTOVER.md"
check "docs: CUTOVER gives CORRAL_BIND forms, owner-managed daemon.env and never-via-API" bash -c \
  "grep -qF 'owner-managed' '$DOCDIR/CUTOVER.md' && grep -qF 'PUT /api/config' '$DOCDIR/CUTOVER.md' && grep -qF 'dual connector' '$DOCDIR/CUTOVER.md' && grep -qF 'all-interfaces listener' '$DOCDIR/CUTOVER.md' && grep -qF 'specific interface address' '$DOCDIR/CUTOVER.md' && grep -qF 'local processes' '$DOCDIR/CUTOVER.md'"
check "docs: CUTOVER says Corral never opens firewall holes and Windows drops without a rule" bash -c \
  "grep -qF 'Corral never opens firewall holes' '$DOCDIR/CUTOVER.md' && grep -qF 'operator' '$DOCDIR/CUTOVER.md' && grep -qF 'Windows silently drops the connection' '$DOCDIR/CUTOVER.md'"
check "docs: CUTOVER gives the scoped Windows firewall example" \
  grep -qF "New-NetFirewallRule -DisplayName 'Corral from my laptop' -Direction Inbound -Protocol TCP -LocalPort 8798 -RemoteAddress <client-ip> -Action Allow" "$DOCDIR/CUTOVER.md"
check "docs: CUTOVER gives the Linux firewall state note, Fedora/RHEL zone case and scoped ufw/firewalld examples" bash -c \
  "grep -qF 'Ubuntu ships ufw inactive by default, while Fedora and the RHEL' '$DOCDIR/CUTOVER.md' && grep -qF 'family ship firewalld active' '$DOCDIR/CUTOVER.md' && grep -qF 'FedoraWorkstation' '$DOCDIR/CUTOVER.md' && grep -qF '1025-65535/tcp' '$DOCDIR/CUTOVER.md' && grep -qF 'firewall-cmd --get-zone-of-interface=<iface>' '$DOCDIR/CUTOVER.md' && grep -qF 'firewall-cmd --zone=<zone> --list-ports' '$DOCDIR/CUTOVER.md' && grep -qF 'ufw status' '$DOCDIR/CUTOVER.md' && grep -qF 'firewall-cmd --state' '$DOCDIR/CUTOVER.md' && grep -qF 'ufw allow proto tcp from <client-ip> to any port 8798' '$DOCDIR/CUTOVER.md' && grep -qF 'firewall-cmd --reload' '$DOCDIR/CUTOVER.md' && grep -qF 'nftables' '$DOCDIR/CUTOVER.md' && grep -qF 'cloud security groups' '$DOCDIR/CUTOVER.md'"
check "docs: CUTOVER gives the zone-aware firewalld rich-rule example and broad-range scoping steps" bash -c \
  "grep -qF \"firewall-cmd --zone=<zone> --permanent --add-rich-rule='rule family=ipv4 source address=<client-ip> port port=8798 protocol=tcp accept'\" '$DOCDIR/CUTOVER.md' && grep -qF 'remove that broad port or range from the zone' '$DOCDIR/CUTOVER.md' && grep -qF 'default is \`FedoraWorkstation\`' '$DOCDIR/CUTOVER.md' && grep -qF -- '--change-interface=<iface>' '$DOCDIR/CUTOVER.md'"
check "docs: CUTOVER/SECURITY document profile-state warnings, default-allow, info-not-ok, zone-open/catch-all and Internet" bash -c \
  "grep -qF 'firewall off: the daemon is reachable from any source' '$DOCDIR/CUTOVER.md' && grep -qF 'default inbound allow: the daemon is reachable from any source' '$DOCDIR/CUTOVER.md' && grep -qF 'block all inbound: remote clients time out' '$DOCDIR/CUTOVER.md' && grep -qF '(not in effect while' '$DOCDIR/CUTOVER.md' && grep -qF 'accepts all traffic from any source' '$DOCDIR/CUTOVER.md' && grep -qF 'catch-all reject/drop' '$DOCDIR/CUTOVER.md' && grep -qF 'Internet' '$DOCDIR/CUTOVER.md' && grep -qF 'FirewallEnabled' '$DOCDIR/CUTOVER.md' && grep -qF 'default inbound allow: the daemon is reachable from any source' '$DOCDIR/SECURITY.md' && grep -qF 'accepts all traffic from any source' '$DOCDIR/SECURITY.md' && grep -qF 'catch-all reject/drop' '$DOCDIR/SECURITY.md' && grep -qF 'not in effect while' '$DOCDIR/SECURITY.md' && grep -qF 'FirewallEnabled' '$DOCDIR/SECURITY.md' && grep -qF 'Internet' '$DOCDIR/SECURITY.md'"
check "docs: CUTOVER/SECURITY document block-rule state semantics, ordered default-action fix, catch-all elements and bind-profile attribution" bash -c \
  "grep -qF 'Block rules follow the same state logic' '$DOCDIR/CUTOVER.md' && grep -qF 'Set-NetFirewallProfile -Profile <profile> -DefaultInboundAction Block' '$DOCDIR/CUTOVER.md' && grep -qF 'remove or disable the block rule only once' '$DOCDIR/CUTOVER.md' && grep -qF 'scoped allow rule' '$DOCDIR/CUTOVER.md' && grep -qF 'RemoteAddress' '$DOCDIR/CUTOVER.md' && grep -qF 'Get-NetConnectionProfile' '$DOCDIR/CUTOVER.md' && grep -qF 'failed mapping' '$DOCDIR/CUTOVER.md' && grep -qF 'type=...' '$DOCDIR/CUTOVER.md' && grep -qF 'limit value=...' '$DOCDIR/CUTOVER.md' && grep -qF 'family=' '$DOCDIR/CUTOVER.md' && grep -qF 'Block rules follow the state logic too' '$DOCDIR/SECURITY.md' && grep -qF 'Set-NetFirewallProfile -Profile <profile> -DefaultInboundAction Block' '$DOCDIR/SECURITY.md' && grep -qF 'remove or disable the' '$DOCDIR/SECURITY.md' && grep -qF 'scoped allow rule' '$DOCDIR/SECURITY.md' && grep -qF 'RemoteAddress' '$DOCDIR/SECURITY.md' && grep -qF 'Get-NetConnectionProfile' '$DOCDIR/SECURITY.md' && grep -qF 'failed mapping' '$DOCDIR/SECURITY.md' && grep -qF 'type=...' '$DOCDIR/SECURITY.md' && grep -qF 'family=' '$DOCDIR/SECURITY.md'"
check "docs: the old keep-a-block fix wording is gone from CUTOVER and SECURITY" bash -c \
  "! grep -qi 'keep a block' '$DOCDIR/CUTOVER.md' '$DOCDIR/SECURITY.md' && ! grep -qi 'keeping a block' '$DOCDIR/CUTOVER.md' '$DOCDIR/SECURITY.md'"
check "docs: SECURITY names Fedora/RHEL firewalld and --zone scoping" bash -c \
  "grep -qF 'Fedora and the RHEL family ship firewalld active' '$DOCDIR/SECURITY.md' && grep -qF 'FedoraWorkstation' '$DOCDIR/SECURITY.md' && grep -qF '1025-65535/tcp' '$DOCDIR/SECURITY.md' && grep -qF 'rule with \`--zone=<zone>\`' '$DOCDIR/SECURITY.md'"
check "docs: CUTOVER/README/SECURITY document Windows daemon.log, javaw, RDP disconnect and PT0S" bash -c \
  "for f in '$DOCDIR/CUTOVER.md' '$DOCDIR/README.md' '$DOCDIR/SECURITY.md'; do grep -qF 'daemon.log' \"\$f\" && grep -qF 'javaw.exe' \"\$f\" && grep -qF 'RDP' \"\$f\" && grep -qF 'PT0S' \"\$f\" && grep -qF 'ExecutionTimeLimit' \"\$f\" || exit 1; done"
check "docs: CUTOVER troubleshooting notes a 401 in token mode still proves the daemon is up" \
  grep -qF 'answers `401` in token mode, which still proves the daemon is up' "$DOCDIR/CUTOVER.md"
check "docs/install: stop instructions name javaw.exe (or java.exe) and note /end stops only cmd.exe" bash -c \
  "grep -qF 'stop the javaw.exe' '$SRC/install.sh' && grep -qF '(or java.exe)' '$SRC/install.sh' && ! grep -qF 'stop the java.exe' '$SRC/install.sh' && ! grep -qF 'stop its java.exe' '$SRC/install.sh' && ! grep -qF 'the java.exe whose' '$SRC/install.sh' && grep -qF '\`javaw.exe\` (or \`java.exe\`) running the jar' '$DOCDIR/CUTOVER.md' && grep -qF '\`schtasks /end\` stops only the task' '$DOCDIR/CUTOVER.md'"
check "docs: CUTOVER says the client targets the bound address and recommends local, Tailscale and LAN postures" bash -c \
  "grep -qF 'must target the bound address' '$DOCDIR/CUTOVER.md' && grep -qF 'Local only (default)' '$DOCDIR/CUTOVER.md' && grep -qF 'One remote operator over Tailscale' '$DOCDIR/CUTOVER.md' && grep -qF 'LAN:' '$DOCDIR/CUTOVER.md' && grep -qF 'allow-any rule' '$DOCDIR/CUTOVER.md'"
check "docs: CUTOVER gives the troubleshooting order and refused-vs-timeout meaning" bash -c \
  "grep -qF 'corral doctor' '$DOCDIR/CUTOVER.md' && grep -qF 'check the firewall rule last' '$DOCDIR/CUTOVER.md' && grep -qF 'Connection refused' '$DOCDIR/CUTOVER.md' && grep -qF 'timeout' '$DOCDIR/CUTOVER.md'"
check "docs: SECURITY links the reachability section and scopes firewall rules to the minimum client set" bash -c \
  "grep -qF '](CUTOVER.md#reaching-the-daemon-from-other-machines)' '$DOCDIR/SECURITY.md' && grep -qF 'minimum client set' '$DOCDIR/SECURITY.md' && grep -qF 'least-exposure' '$DOCDIR/SECURITY.md' && grep -qF 'never opens a host firewall hole' '$DOCDIR/SECURITY.md'"
check "docs: SECURITY's CUTOVER reachability link names a real section" \
  grep -qxF 'reaching-the-daemon-from-other-machines' <<< "$doc_anchors"
# Machine whitelist (tailnet trust): the trust model, storage grammar, matching rules and
# revocation scope must stay stated in SECURITY, and the operator surface in CUTOVER.
check "docs: SECURITY documents whitelist.d exact-IP matching, loopback exclusion and delist revocation" bash -c \
  "grep -qF 'whitelist.d' '$DOCDIR/SECURITY.md' && grep -qF 'exact IP' '$DOCDIR/SECURITY.md' && grep -qF 'loopback' '$DOCDIR/SECURITY.md' && grep -qF 'delist' '$DOCDIR/SECURITY.md' && grep -qF 'X-Forwarded-For' '$DOCDIR/SECURITY.md' && grep -qF 'valid bearer' '$DOCDIR/SECURITY.md' && grep -qF 'CORRAL_MACHINE_IP' '$DOCDIR/SECURITY.md'"
check "docs: CUTOVER documents corral machines add/enable/disable/remove and when bearer tokens are still required" bash -c \
  "grep -qF 'corral machines add' '$DOCDIR/CUTOVER.md' && grep -qF 'corral machines list' '$DOCDIR/CUTOVER.md' && grep -qF 'corral machines show' '$DOCDIR/CUTOVER.md' && grep -qF 'corral machines enable' '$DOCDIR/CUTOVER.md' && grep -qF 'corral machines disable' '$DOCDIR/CUTOVER.md' && grep -qF 'corral machines remove' '$DOCDIR/CUTOVER.md' && grep -qF 'X-Forwarded-For' '$DOCDIR/CUTOVER.md' && grep -qF 'bearer token' '$DOCDIR/CUTOVER.md' && grep -qF 'zero-migration' '$DOCDIR/CUTOVER.md' && grep -qF 'Machines' '$DOCDIR/CUTOVER.md'"
# Credential-free machine enrollment (whitelist phase 2): the exact public route shapes, socket-only
# source and bounds in SECURITY; the agent + console walkthrough and defaults in CUTOVER.
check "docs: SECURITY documents enrollment two public route shapes, rule-only administration and token-mode scope" bash -c \
  "grep -qF 'two public route shapes' '$DOCDIR/SECURITY.md' && grep -qF 'POST /api/enroll/requests' '$DOCDIR/SECURITY.md' && grep -qF 'GET /api/enroll/requests/{requestId}' '$DOCDIR/SECURITY.md' && grep -qF 'rule-only administration' '$DOCDIR/SECURITY.md' && grep -qF 'machine:admin' '$DOCDIR/SECURITY.md' && grep -qF 'legacy-local' '$DOCDIR/SECURITY.md'"
check "docs: SECURITY documents enrollment socket-only source, loopback refusal, self-reported metadata and limits/restart/ID rules" bash -c \
  "grep -qF 'socket peer' '$DOCDIR/SECURITY.md' && grep -qF 'X-Forwarded-For' '$DOCDIR/SECURITY.md' && grep -qF 'loopback cannot enroll' '$DOCDIR/SECURITY.md' && grep -qF 'self-reported' '$DOCDIR/SECURITY.md' && grep -qF '3 pending' '$DOCDIR/SECURITY.md' && grep -qF '20 pending' '$DOCDIR/SECURITY.md' && grep -qF '5 successfully created requests per 10 minutes' '$DOCDIR/SECURITY.md' && grep -qF 'memory-only' '$DOCDIR/SECURITY.md' && grep -qF 'restart drops' '$DOCDIR/SECURITY.md' && grep -qF 'not an authorization credential' '$DOCDIR/SECURITY.md' && grep -qF 'bearer tokens' '$DOCDIR/SECURITY.md'"
check "docs: CUTOVER documents corral enroll example, 2-second poll, pending card, default monitor, rule second confirmation, 10-minute expiry and no-delivery warning" bash -c \
  "grep -qF 'corral enroll --url http://100.x.y.z:8798 --name my-laptop --role monitor --note \"lab agent\"' '$DOCDIR/CUTOVER.md' && grep -qF '2-second poll' '$DOCDIR/CUTOVER.md' && grep -qF 'pending card' '$DOCDIR/CUTOVER.md' && grep -qF 'default monitor' '$DOCDIR/CUTOVER.md' && grep -qF 'rule second confirmation' '$DOCDIR/CUTOVER.md' && grep -qF '10-minute expiry' '$DOCDIR/CUTOVER.md' && grep -qF 'no agent writes' '$DOCDIR/CUTOVER.md' && grep -qF 'no credential delivery' '$DOCDIR/CUTOVER.md'"
check "docs: CUTOVER documents enrollment URL/name/hostname defaults, outcomes, rate limits/restart and direct tailnet requirement" bash -c \
  "grep -qF 'http://127.0.0.1:8798' '$DOCDIR/CUTOVER.md' && grep -qF 'short hostname' '$DOCDIR/CUTOVER.md' && grep -qF 'hostname ladder' '$DOCDIR/CUTOVER.md' && grep -qF 'enrolled as' '$DOCDIR/CUTOVER.md' && grep -qF 'corral: enrollment request rejected' '$DOCDIR/CUTOVER.md' && grep -qF 'corral: enrollment request expired' '$DOCDIR/CUTOVER.md' && grep -qF '3 pending' '$DOCDIR/CUTOVER.md' && grep -qF '20 pending' '$DOCDIR/CUTOVER.md' && grep -qF '5 successfully created requests per 10 minutes' '$DOCDIR/CUTOVER.md' && grep -qF 'Retry-After' '$DOCDIR/CUTOVER.md' && grep -qF 'restart drops' '$DOCDIR/CUTOVER.md' && grep -qF 'X-Forwarded-For' '$DOCDIR/CUTOVER.md' && grep -qF 'bearer token' '$DOCDIR/CUTOVER.md'"

# Build provenance visibility, sidecar format and no-gate semantics (docs).
check "docs: SECURITY states which install channels provenance can and cannot see" bash -c \
  "grep -q 'build-provenance\|Build provenance' '$DOCDIR/SECURITY.md' && grep -q 'ddmlib' '$DOCDIR/SECURITY.md'"
check "docs: CUTOVER documents the sidecar file, stale semantics and that provenance never gates" bash -c \
  "grep -q 'provenance.json' '$DOCDIR/CUTOVER.md' && grep -q 'untracked' '$DOCDIR/CUTOVER.md'"

# Companion tools: the CUTOVER section is the anchor the installer prints (COMPANION_DOC) and
# the README links. These rows pin the candidate table, the two flags and defaults, the skip
# conditions, the safety rules (no silent install, no repo without naming it, no upgrade, no
# removal on uninstall, failures keep the core exit code), Linux sudo semantics, and adb as a
# preflight concern rather than a companion.
check "docs: CUTOVER has a Companion tools section naming scrcpy, Tailscale, udev rules and jq" bash -c \
  "grep -q '^## Companion tools' '$DOCDIR/CUTOVER.md' && grep -qF 'Genymobile.scrcpy' '$DOCDIR/CUTOVER.md' && grep -qF 'android-sdk-platform-tools-common' '$DOCDIR/CUTOVER.md' && grep -qF 'Tailscale.Tailscale' '$DOCDIR/CUTOVER.md' && grep -qF 'jqlang.jq' '$DOCDIR/CUTOVER.md' && grep -qF 'tailscale.com/install.sh' '$DOCDIR/CUTOVER.md'"
check "docs: CUTOVER companion section states no silent installs, no repo without saying so, and uninstall leaves companions" bash -c \
  "grep -qF 'No silent installs' '$DOCDIR/CUTOVER.md' && grep -qF 'Install these N tools? [y/N]' '$DOCDIR/CUTOVER.md' && grep -qF 'never read from an answers file' '$DOCDIR/CUTOVER.md' && grep -qF 'named before it runs' '$DOCDIR/CUTOVER.md' && grep -qF 'pkgs.tailscale.com' '$DOCDIR/CUTOVER.md' && grep -qF 'never upgrades a tool that is already present' '$DOCDIR/CUTOVER.md' && grep -qF 'does not remove companion tools' '$DOCDIR/CUTOVER.md' && grep -qF 'companions installed through this block stay' '$DOCDIR/CUTOVER.md' && grep -qF 'never changes the core exit code' '$DOCDIR/CUTOVER.md' && grep -qF 'Install INCOMPLETE' '$DOCDIR/CUTOVER.md'"
check "docs: CUTOVER companion section gives both flags, the auto default, skip conditions and Linux sudo semantics" bash -c \
  "grep -qF -- '--suggest-tools' '$DOCDIR/CUTOVER.md' && grep -qF -- '--no-suggest' '$DOCDIR/CUTOVER.md' && grep -qF 'default: prompt on a TTY, hints otherwise' '$DOCDIR/CUTOVER.md' && grep -qF 'stdin and stdout' '$DOCDIR/CUTOVER.md' && grep -qF 'sandbox (' '$DOCDIR/CUTOVER.md' && grep -qF -- '--home DIR' '$DOCDIR/CUTOVER.md' && grep -qF -- '--uninstall' '$DOCDIR/CUTOVER.md' && grep -qF 'reads its own password' '$DOCDIR/CUTOVER.md' && grep -qF 'Windows never uses \`sudo\`' '$DOCDIR/CUTOVER.md' && grep -qF 'stays a preflight concern of the core install' '$DOCDIR/CUTOVER.md' && grep -qF 'not companions' '$DOCDIR/CUTOVER.md'"
check "docs: CUTOVER companion section says --answers-file runs print hints only and never prompt" bash -c \
  "grep -qF -- '--answers-file' '$DOCDIR/CUTOVER.md' && grep -qF 'prints companion hints only and never' '$DOCDIR/CUTOVER.md' && grep -qF 'prompts for companions' '$DOCDIR/CUTOVER.md'"
check "docs: CUTOVER companion section states next steps are printed and never run" bash -c \
  "grep -qF 'next-step commands' '$DOCDIR/CUTOVER.md' && grep -qF 'never runs them' '$DOCDIR/CUTOVER.md' && grep -qF 'replug' '$DOCDIR/CUTOVER.md' && grep -qF 'sudo udevadm control --reload-rules' '$DOCDIR/CUTOVER.md' && grep -qF 'sudo tailscale up' '$DOCDIR/CUTOVER.md' && grep -qF 'new shell' '$DOCDIR/CUTOVER.md' && grep -qF 'WinGet Links' '$DOCDIR/CUTOVER.md' && grep -qF 'fresh shell' '$DOCDIR/CUTOVER.md'"
check "docs: CUTOVER companion section states failing downloads and choco failures are reported" bash -c \
  "grep -qF 'failing download' '$DOCDIR/CUTOVER.md' && grep -qF 'pipefail' '$DOCDIR/CUTOVER.md' && grep -qF 'choco needs' '$DOCDIR/CUTOVER.md' && grep -qF 'run it from an elevated prompt' '$DOCDIR/CUTOVER.md' && grep -qF 'elevated choco' '$DOCDIR/CUTOVER.md'"
check "docs: README links the companion section" \
  grep -qF '](CUTOVER.md#companion-tools)' "$DOCDIR/README.md"
check "docs: README says the installer can suggest optional companion tools after a successful install" bash -c \
  "grep -qF 'suggest optional companion tools' '$DOCDIR/README.md' && grep -qF 'After a successful install' '$DOCDIR/README.md' && grep -qF 'scrcpy, Tailscale' '$DOCDIR/README.md'"

# ===== docs: Windows app registration and ARP uninstall (Task 7) =====
# The Windows app registration (Task 5) and ownership-checked unregistration (Task 6) are
# documented truthfully in the shipped docs: the per-user HKCU Add/Remove Programs entry (DN-1:
# DisplayName Corral, Publisher ciszkin), the Start Menu/desktop shortcuts only when a console
# launcher exists (DN-3: ARP for every non-sandbox Windows install, agent gets no shortcuts), the
# Add/Remove Programs uninstall running the full core uninstaller (DN-2) with its accepted
# install.sh leftover edge, the sandbox and no-elevation rules, failure warnings, and the removal
# of the old "no Start Menu or desktop entry" claims from CUTOVER, README and SECURITY.
check "docs: CUTOVER documents Start Menu, desktop shortcut and the per-user Uninstall registry entry" bash -c \
  "grep -qF 'HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\Corral' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'DisplayIcon' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'DisplayName' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'Publisher' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'ciszkin' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'Corral.lnk' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'Start Menu' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'desktop' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'Add/Remove Programs' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'per-user' '$DOCDIR/CUTOVER.md'"
check "docs: CUTOVER documents ARP uninstall behavior and the install.sh leftover edge" bash -c \
  "grep -qF 'UninstallString' '$DOCDIR/CUTOVER.md' && \
   grep -qF '\"<bash.exe>\" \"<home>\\.corral\\install.sh\" --uninstall' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'command -v bash' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'C:\\Program Files\\Git\\usr\\bin\\bash.exe' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'core uninstaller' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'the full uninstall' '$DOCDIR/CUTOVER.md' && \
   grep -qF -- '--uninstall' '$DOCDIR/CUTOVER.md' && \
   grep -qF '~/.corral/install.sh' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'can be left behind' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'names this install root' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'Left in place' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'foreign or unreadable' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'no PowerShell' '$DOCDIR/CUTOVER.md'"
check "docs: README mentions Corral appears in Start Menu and Add/Remove Programs on Windows" bash -c \
  "grep -qF 'Start Menu' '$DOCDIR/README.md' && grep -qF 'Add/Remove Programs' '$DOCDIR/README.md'"
check "docs: CUTOVER gives the DN-1 DisplayName Corral and Publisher ciszkin values" bash -c \
  "grep -F 'DisplayName' '$DOCDIR/CUTOVER.md' | grep -qF 'Corral' && \
   grep -F 'Publisher' '$DOCDIR/CUTOVER.md' | grep -qF 'ciszkin'"
check "docs: CUTOVER gives DN-2 the full core uninstaller as the Add/Remove Programs uninstall" bash -c \
  "grep -qF 'UninstallString' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'install.sh --uninstall' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'the full uninstall' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'removes the registration' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'owned shortcuts' '$DOCDIR/CUTOVER.md'"
check "docs: CUTOVER says a copy-to-temp uninstaller is future polish, not built" bash -c \
  "grep -qF 'copy-to-temp uninstaller' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'future polish' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'not built' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'can be left behind' '$DOCDIR/CUTOVER.md'"
check "docs: CUTOVER covers DN-3 profiles: ARP for every non-sandbox Windows install, agent gets no shortcuts" bash -c \
  "grep -qF 'every non-sandbox install' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'profiles \`both\`, \`agent\` and \`monitor\`' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'The \`agent\` profile has no' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'so it gets the Add/Remove Programs entry and no shortcuts' '$DOCDIR/CUTOVER.md' && \
   grep -qF '(DN-3)' '$DOCDIR/CUTOVER.md'"
check "docs: CUTOVER states per-user HKCU registration without elevation and the sandbox opt-out" bash -c \
  "grep -qF 'per-user' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'no elevation' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'HKCU' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'sandbox install' '$DOCDIR/CUTOVER.md' && \
   grep -qF -- '--home DIR' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'registers nothing and creates no shortcuts' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'no registry or shortcut writes' '$DOCDIR/CUTOVER.md'"
check "docs: CUTOVER lists NoModify and NoRepair and says updates go through install.sh" bash -c \
  "grep -qF 'NoModify' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'NoRepair' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'updates go through' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'REG_DWORD 1' '$DOCDIR/CUTOVER.md'"
check "docs: CUTOVER says corral.ico and install.sh are copied into .corral and shortcuts target corral-ui.bat" bash -c \
  "grep -qF 'The installer copies' '$DOCDIR/CUTOVER.md' && \
   grep -qF '<home>\\.corral\\corral.ico' '$DOCDIR/CUTOVER.md' && \
   grep -qF '<home>\\.corral\\install.sh' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'Corral\\Corral.lnk' '$DOCDIR/CUTOVER.md' && \
   grep -qF '<home>\\bin\\corral-ui.bat' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'working directory' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'desktop shortcuts' '$DOCDIR/CUTOVER.md'"
check "docs: CUTOVER documents ownership-checked unregistration, foreign pieces left and companions untouched" bash -c \
  "grep -qF 'Ownership on uninstall' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'DisplayIcon' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'UninstallString' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'names this install root' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'TargetPath' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'bin\\corral-ui.bat' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'only when it is empty' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'Companion tools are never touched' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'Left in place' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'foreign or unreadable' '$DOCDIR/CUTOVER.md'"
check "docs: CUTOVER says a no-PowerShell uninstall leaves shortcuts in place and names them" bash -c \
  "grep -qF 'with no PowerShell' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'the shortcuts are left in place and named' '$DOCDIR/CUTOVER.md'"
check "docs: CUTOVER says registration failures warn without changing the exit code and names the App registration summary" bash -c \
  "grep -qF 'WARNING: app registration:' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'never changes the install exit code' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'App registration: Start Menu + desktop shortcuts, Add/Remove Programs entry' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'App registration: Add/Remove Programs entry (no console launcher, so no shortcuts)' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'App registration: NOT registered' '$DOCDIR/CUTOVER.md'"
check "docs: CUTOVER's Uninstall section points at the Windows app registration ownership rules" bash -c \
  "grep -qF 'also removes the Add/Remove Programs entry' '$DOCDIR/CUTOVER.md' && \
   grep -qF '](#windows-app-registration)' '$DOCDIR/CUTOVER.md' && \
   grep -qF 'marker-guarded' '$DOCDIR/CUTOVER.md'"
check "docs: SECURITY describes the per-user Windows app registration truthfully" bash -c \
  "grep -qF 'per-user' '$DOCDIR/SECURITY.md' && \
   grep -qF 'no elevation' '$DOCDIR/SECURITY.md' && \
   grep -qF 'Add/Remove Programs entry' '$DOCDIR/SECURITY.md' && \
   grep -qF 'HKCU' '$DOCDIR/SECURITY.md' && \
   grep -qF 'shortcuts only when' '$DOCDIR/SECURITY.md' && \
   grep -qF 'registers nothing' '$DOCDIR/SECURITY.md'"
check "docs: README's Windows paragraph says per-user HKCU registration and that agent gets no shortcuts" bash -c \
  "grep -qF 'per-user Add/Remove Programs entry under \`HKCU\`' '$DOCDIR/README.md' && \
   grep -qF 'no elevation' '$DOCDIR/README.md' && \
   grep -qF 'no console launcher, so no shortcuts' '$DOCDIR/README.md'"
check "docs: the old no-Start-Menu/desktop-entry claims are gone from CUTOVER, README and SECURITY" bash -c \
  "! grep -qF 'Start Menu or desktop entry' '$DOCDIR/CUTOVER.md' '$DOCDIR/README.md' '$DOCDIR/SECURITY.md' && \
   ! grep -qi 'no Start Menu' '$DOCDIR/CUTOVER.md' '$DOCDIR/README.md' '$DOCDIR/SECURITY.md'"

printf '\n%d passed, %d failed\n' "$pass" "$fail"
exit "$fail"
