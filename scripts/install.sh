#!/usr/bin/env bash
# corral install.sh — install corral-daemon, the adb wrapper, the corral CLI, the gradle gate and
# (optionally) the corral-ui console — on Linux (systemd user unit) and on Windows from Git
# Bash/MSYS (per-user Scheduled Task, .bat shims). User-scoped (no root). Idempotent; safe to re-run.
# Usage: scripts/install.sh [--java PATH] [--adb PATH] [--jar PATH] [--ui|--no-ui] [--home DIR] [--profile agent|monitor|both] [--client --url URL] [--uninstall]
set -u

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
REPO_ROOT=$(cd "$SCRIPT_DIR/.." && pwd)
# The multi-frame Windows icon shipped beside install.sh (scripts/corral.ico in a checkout, the
# bundle root in a release). register_windows_app copies it into the install root for DisplayIcon
# and the shortcuts; a missing file warns without failing the install.
ICON_SRC="$SCRIPT_DIR/corral.ico"
# Windows app registration outcome, set by register_windows_app and read by the Windows summaries.
APP_REG_STATE=""
APP_REG_REASON=""
TARGET_HOME="${HOME:-}"

JAVA_ARG=""
ADB_ARG=""
JAR_ARG=""
HOME_ARG=""
UNINSTALL=0
PROFILE=both
CLIENT_MODE=0
URL_ARG=""
SOCKET_ARG=""
SHIM=1
SHIM_ACTIVE=0
SHIM_STASH=""
INSTALL_UI=auto
# Companion suggestions after a successful core install: auto (default), on (--suggest-tools),
# off (--no-suggest). Corral is fully installed before this block runs.
SUGGEST=auto

# Row 110 non-interactive preset state. With no preset flags and no answers file PRESET stays 0
# and every legacy code path below is byte-for-byte the shipped behaviour.
PROFILE_FLAG=0
PROFILE_PRESET=0
CLIENT_FLAG=0
URL_FLAG=0
SOCKET_FLAG=0
RULE_TOKEN_ARG=""
MONITOR_TOKEN_ARG=""
RULE_TOKEN_FLAG=0
MONITOR_TOKEN_FLAG=0
ANSWERS_FILE=""
JAVA_FLAG=0
ADB_FLAG=0
JAR_FLAG=0
UI_FLAG=0
SHIM_FLAG=0
PRESET=0
PRESET_RULE_TOKEN=""
PRESET_MONITOR_TOKEN=""

# The adb wrapper's record_usable rule, mirrored so --url is refused at install time instead of
# writing a value the wrapper (and the CLI) would skip. It needs a scheme: callers normalize first.
record_usable() {
  local auth rest
  [[ $1 == *://* ]] || return 1
  auth=${1#*://}
  auth=${auth%%/*}; auth=${auth%%\?*}; auth=${auth%%#*}   # cut path/query/fragment
  auth=${auth##*@}                                        # cut userinfo
  [[ -n $auth ]] || return 1
  if [[ $auth == \[* ]]; then
    rest=${auth#\[}
    [[ $rest == *\]* && -n ${rest%%\]*} ]] || return 1    # a bracketed literal needs a host inside
    rest=${auth#*\]}
    [[ -z $rest || $rest == :* ]] || return 1             # ...and only an optional :port after it
  else
    rest=${auth#*:}
    [[ $rest == "$auth" || $rest != *:* ]] || return 1    # more than one colon = bare IPv6 junk
    [[ -n ${auth%%:*} ]] || return 1
  fi
}

# The host part of a --url value, cut exactly as the adb wrapper cuts it: scheme and userinfo go,
# path/query/fragment go, a bracketed IPv6 literal keeps its brackets (ADB_SERVER_SOCKET needs them
# or the socket parse splits on its colons), and a plain name or IPv4 drops only its :port.
client_url_host() { # client_url_host <url> -> host
  local rest="$1" h
  case "$rest" in
    *://*) rest=${rest#*://};;
    //*) rest=${rest#//};;
  esac
  rest=${rest%%/*}; rest=${rest%%\?*}; rest=${rest%%#*}; rest=${rest##*@}
  case "$rest" in
    \[*) h=${rest%%]*}; printf '%s]' "$h";;
    *) printf '%s' "${rest%%:*}";;
  esac
}

# The wrapper's loopback set, applied to the host client_url_host returns (brackets kept there so
# the socket spelling stays valid; strip them here).
client_host_loopback() { # client_host_loopback <host>
  local h=${1#\[}; h=${h%\]}; h=${h,,}; h=${h%.}
  case "$h" in
    ''|localhost|127.*|::1|0.0.0.0|::ffff:127.*|::ffff:0.0.0.0|::ffff:7f*|::ffff:0:0) return 0;;
  esac
  return 1
}

# Row 110 answers-file reader. Mirrors the tolerant access/record KEY=VALUE grammar (CRLF, # comments,
# trim, matching quotes) but is STRICT where the file is operator input: unknown keys, duplicate
# keys and malformed lines are errors, and the file is parsed, never sourced or eval'd. Token values
# are never echoed in errors.
trim_ws() { # trim_ws <value> -> trimmed value
  local s="$1"
  s=${s#"${s%%[![:space:]]*}"}
  s=${s%"${s##*[![:space:]]}"}
  printf '%s' "$s"
}

valid_token_shape() { # valid_token_shape <token> -> 0 when 43-char base64url (row 86 format)
  [[ ${#1} -eq 43 && "$1" =~ ^[A-Za-z0-9_-]+$ ]]
}

parse_answers_file() { # parse_answers_file <path> -> fills ANS_* globals; returns 1 on error
  local file="$1" line key val lineno=0
  ANS_PROFILE=""; ANS_URL=""; ANS_SOCKET=""; ANS_RULE_TOKEN=""; ANS_MONITOR_TOKEN=""
  ANS_ADB=""; ANS_JAVA=""; ANS_JAR=""; ANS_UI=""; ANS_SDK_SHIM=""
  ANS_PROFILE_SEEN=0; ANS_URL_SEEN=0; ANS_SOCKET_SEEN=0; ANS_RULE_SEEN=0; ANS_MONITOR_SEEN=0
  ANS_ADB_SEEN=0; ANS_JAVA_SEEN=0; ANS_JAR_SEEN=0; ANS_UI_SEEN=0; ANS_SHIM_SEEN=0
  while IFS= read -r line || [[ -n "$line" ]]; do
    lineno=$((lineno + 1))
    line=${line%$'\r'}
    line=${line%%#*}
    line=$(trim_ws "$line")
    [[ -n "$line" ]] || continue
    if [[ "$line" != *=* ]]; then
      echo "ERROR: answers file $file line $lineno is not KEY=VALUE" >&2
      return 1
    fi
    key=$(trim_ws "${line%%=*}")
    val=$(trim_ws "${line#*=}")
    if [[ ${#val} -ge 2 ]]; then
      case "$val" in
        \"*\"|\'*\') val=${val:1:${#val}-2};;
      esac
    fi
    case "$key" in
      '') echo "ERROR: answers file $file line $lineno has an empty key" >&2; return 1;;
      PROFILE|CORRAL_PROFILE)
        if [[ $ANS_PROFILE_SEEN -eq 1 ]]; then echo "ERROR: answers file $file has a duplicate key for profile (PROFILE/CORRAL_PROFILE)" >&2; return 1; fi
        ANS_PROFILE_SEEN=1; ANS_PROFILE=$val;;
      CORRAL_URL)
        if [[ $ANS_URL_SEEN -eq 1 ]]; then echo "ERROR: answers file $file has a duplicate key: CORRAL_URL" >&2; return 1; fi
        ANS_URL_SEEN=1; ANS_URL=$val;;
      ADB_SERVER_SOCKET|CORRAL_ADB_SOCKET)
        if [[ $ANS_SOCKET_SEEN -eq 1 ]]; then echo "ERROR: answers file $file has a duplicate key for adb socket (ADB_SERVER_SOCKET/CORRAL_ADB_SOCKET)" >&2; return 1; fi
        ANS_SOCKET_SEEN=1; ANS_SOCKET=$val;;
      CORRAL_RULE_TOKEN)
        if [[ $ANS_RULE_SEEN -eq 1 ]]; then echo "ERROR: answers file $file has a duplicate key: CORRAL_RULE_TOKEN" >&2; return 1; fi
        ANS_RULE_SEEN=1; ANS_RULE_TOKEN=$val;;
      CORRAL_MONITOR_TOKEN)
        if [[ $ANS_MONITOR_SEEN -eq 1 ]]; then echo "ERROR: answers file $file has a duplicate key: CORRAL_MONITOR_TOKEN" >&2; return 1; fi
        ANS_MONITOR_SEEN=1; ANS_MONITOR_TOKEN=$val;;
      CORRAL_ADB)
        if [[ $ANS_ADB_SEEN -eq 1 ]]; then echo "ERROR: answers file $file has a duplicate key: CORRAL_ADB" >&2; return 1; fi
        ANS_ADB_SEEN=1; ANS_ADB=$val;;
      CORRAL_JAVA)
        if [[ $ANS_JAVA_SEEN -eq 1 ]]; then echo "ERROR: answers file $file has a duplicate key: CORRAL_JAVA" >&2; return 1; fi
        ANS_JAVA_SEEN=1; ANS_JAVA=$val;;
      CORRAL_JAR)
        if [[ $ANS_JAR_SEEN -eq 1 ]]; then echo "ERROR: answers file $file has a duplicate key: CORRAL_JAR" >&2; return 1; fi
        ANS_JAR_SEEN=1; ANS_JAR=$val;;
      CORRAL_UI)
        if [[ $ANS_UI_SEEN -eq 1 ]]; then echo "ERROR: answers file $file has a duplicate key: CORRAL_UI" >&2; return 1; fi
        ANS_UI_SEEN=1
        case "${val,,}" in yes|no) ANS_UI=${val,,};; *) echo "ERROR: answers file $file: CORRAL_UI must be yes or no" >&2; return 1;; esac;;
      CORRAL_SDK_SHIM)
        if [[ $ANS_SHIM_SEEN -eq 1 ]]; then echo "ERROR: answers file $file has a duplicate key: CORRAL_SDK_SHIM" >&2; return 1; fi
        ANS_SHIM_SEEN=1
        case "${val,,}" in yes|no) ANS_SDK_SHIM=${val,,};; *) echo "ERROR: answers file $file: CORRAL_SDK_SHIM must be yes or no" >&2; return 1;; esac;;
      *) echo "ERROR: answers file $file has unknown key '$key'" >&2; return 1;;
    esac
  done < "$file"
  return 0
}

load_answers_file() { # load_answers_file <path> <is_windows>
  local f="$1" win="$2" mode=""
  if [[ "$f" == "-" ]]; then
    echo "ERROR: --answers-file needs a file path; stdin is not an answers source (--answers-file PATH)." >&2
    return 1
  fi
  if [[ ! -f "$f" ]]; then echo "ERROR: answers file not found: $f" >&2; return 1; fi
  if [[ ! -r "$f" ]]; then echo "ERROR: answers file is not readable: $f" >&2; return 1; fi
  if [[ "$win" -eq 0 ]]; then
    mode=$(stat -c '%a' "$f" 2>/dev/null || stat -f '%Lp' "$f" 2>/dev/null || true)
    if [[ "$mode" != "600" ]]; then
      echo "ERROR: answers file $f has mode ${mode:-unknown}; it may carry tokens, so set it owner-only: chmod 600 $f" >&2
      return 1
    fi
  else
    # Windows has no POSIX mode bits: Git Bash's stat reports 644 for files the profile ACL
    # restricts, so a mode test would refuse every real Windows answers file (or pass everyone).
    # ACL inspection is not available in this shell harness and is localized, so the documented
    # boundary on Windows is the profile ACL, named in the NOTE below.
    echo "NOTE: answers file permissions are not enforced on Windows (the profile ACL applies): $f"
  fi
  parse_answers_file "$f"
}

usage() {
  cat <<'EOF'
Usage: install.sh [options]

  --java PATH     Java 17+ executable (auto-detect: JAVA_HOME, PATH, sdkman)
  --adb PATH      real adb executable (auto-detect: ANDROID_HOME, ~/Android/Sdk, PATH; on Windows
                  also ~/AppData/Local/Android/Sdk, where %LOCALAPPDATA%\Android\Sdk lives)
  --jar PATH      corral-daemon-all.jar (default: ./corral-daemon/build/libs/corral-daemon-all.jar)
  --ui            install the corral-ui desktop app (~/bin/corral-ui, jar in ~/.corral, and a
                  "Corral" launcher in ~/.local/share/applications for the app grid/dock; on
                  Windows the generated console launcher is ~/bin/corral-ui.bat). A monitor
                  profile installs no app-grid launcher (tokenless, so the console is launched
                  from a terminal with --monitor-token-stdin).
  --no-ui         skip corral-ui (default: install when corral-ui-all.jar is present)
  --home DIR      install root to use instead of $HOME (tests/sandboxes only)
  --profile P     what this machine is:
                    both (default)  device host: daemon + console + gates
                    agent           client/agent machine: CLI + adb shims + gate + record + skill;
                                    no daemon (same as --client)
                    monitor         console-only monitor box: the UI only; no daemon, gates, CLI
                                    or skill (alias: --profile console)
  --client        alias for --profile agent: device host installs only the CLI + adb shims, the
                  daemon jar, the gradle gate, the record and the agent skill; no systemd
                  unit/Scheduled Task and no console
  --url URL       the host daemon's URL for the agent profile (e.g. http://corral-lab:8798); written to
                  ~/.config/corral/url and exported from the shell rc files. A bare host:port gets
                  http://; a value still unusable after that is refused.
  --adb-socket SOCKET
                  the adb server a loopback --url reaches through (e.g. tcp:127.0.0.1:15037, an SSH
                  tunnel). Required with --client when the URL host is loopback; written verbatim
                  to the record file and the rc export instead of a derived tcp:<host>:5037.
  --answers-file FILE
                  non-interactive preset answers, explicit path only (no default location; parsed,
                  never sourced). Mode 0600 on POSIX because it may carry tokens. Keys: PROFILE (or
                  CORRAL_PROFILE), CORRAL_URL, ADB_SERVER_SOCKET (or CORRAL_ADB_SOCKET),
                  CORRAL_RULE_TOKEN, CORRAL_MONITOR_TOKEN, plus CORRAL_JAVA/CORRAL_ADB/CORRAL_JAR/
                  CORRAL_UI/CORRAL_SDK_SHIM; unknown or duplicate keys are refused before any write.
  --rule-token TOKEN
                  rule token (43-char base64url) for the agent/both 0600 access file. On both it
                  fills a missing line only; an agent never mints one (no token supplied leaves
                  the access file absent and prints the copy-from-the-host instruction), and a
                  supplied token replaces a differing stored line. WARNING: a value on this flag
                  is visible in ps / /proc/<pid>/cmdline and shell history; prefer --answers-file.
  --monitor-token TOKEN
                  optional monitor token (43-char base64url), shape-checked only: the installer
                  never persists or uses it (no file, daemon.env, Environment= or process env);
                  the console takes the token at launch. WARNING: ps-visible on argv; prefer
                  --answers-file.
  --no-sdk-shim   do NOT shim the SDK's platform-tools/adb (needed to gate gradle/AGP installs)
  --uninstall     stop + remove the daemon service, shims, and ~/.corral; with --client, remove
                  only the device host's own artifacts and leave the daemon host's files alone
  --suggest-tools  offer optional companion tools after a successful install (default: prompt on a TTY, hints otherwise)
  --no-suggest    no companion suggestions or hints

  Non-interactive presets: flag > answers file > prompt (skipped with no TTY) > default. Every
  supplied answer is validated before the first write; a missing/invalid required answer exits 2
  with the install root untouched. With no preset flag and no --answers-file, the original path
  runs unchanged.
EOF
}

while [[ $# -gt 0 ]]; do
  case $1 in
    --java) JAVA_ARG=${2:?--java needs a path}; JAVA_FLAG=1; shift 2;;
    --adb) ADB_ARG=${2:?--adb needs a path}; ADB_FLAG=1; shift 2;;
    --jar) JAR_ARG=${2:?--jar needs a path}; JAR_FLAG=1; shift 2;;
    --home) HOME_ARG=${2:-}; if [[ -z "$HOME_ARG" ]]; then echo "ERROR: --home needs a non-empty DIR" >&2; exit 2; fi; shift 2;;
    --profile)
      if [[ $# -lt 2 ]]; then echo "ERROR: --profile needs agent|monitor|both" >&2; exit 2; fi
      case "$2" in
        agent|monitor|both) PROFILE=$2;;
        console) PROFILE=monitor;;
        *) echo "ERROR: unknown profile '$2' (use agent|monitor|both)" >&2; exit 2;;
      esac
      PROFILE_FLAG=1; PROFILE_PRESET=1
      shift 2;;
    --profile=*)
      case "${1#--profile=}" in
        agent|monitor|both) PROFILE=${1#--profile=};;
        console) PROFILE=monitor;;
        *) echo "ERROR: unknown profile '${1#--profile=}' (use agent|monitor|both)" >&2; exit 2;;
      esac
      PROFILE_FLAG=1; PROFILE_PRESET=1
      shift;;
    --client) PROFILE=agent; CLIENT_FLAG=1; PROFILE_FLAG=1; shift;;
    --url)
      if [[ $# -lt 2 ]]; then echo "ERROR: --url needs a URL" >&2; exit 2; fi
      URL_ARG=${2:-}; if [[ -n "$URL_ARG" ]]; then URL_FLAG=1; else URL_ARG=""; URL_FLAG=0; fi
      shift 2;;
    --url=*)
      URL_ARG=${1#--url=}; if [[ -n "$URL_ARG" ]]; then URL_FLAG=1; else URL_ARG=""; URL_FLAG=0; fi
      shift;;
    --adb-socket)
      if [[ $# -lt 2 ]]; then echo "ERROR: --adb-socket needs a SOCKET (e.g. tcp:127.0.0.1:15037)" >&2; exit 2; fi
      SOCKET_ARG=${2:-}; if [[ -n "$SOCKET_ARG" ]]; then SOCKET_FLAG=1; else SOCKET_ARG=""; SOCKET_FLAG=0; fi
      shift 2;;
    --adb-socket=*)
      SOCKET_ARG=${1#--adb-socket=}; if [[ -n "$SOCKET_ARG" ]]; then SOCKET_FLAG=1; else SOCKET_ARG=""; SOCKET_FLAG=0; fi
      shift;;
    --answers-file|--answers)
      if [[ $# -lt 2 || -z "${2:-}" ]]; then echo "ERROR: --answers-file needs a FILE path" >&2; exit 2; fi
      ANSWERS_FILE=$2; shift 2;;
    --answers-file=*|--answers=*)
      ANSWERS_FILE=${1#*=}; if [[ -z "$ANSWERS_FILE" ]]; then echo "ERROR: --answers-file needs a FILE path" >&2; exit 2; fi
      shift;;
    --rule-token)
      if [[ $# -lt 2 ]]; then echo "ERROR: --rule-token needs a TOKEN" >&2; exit 2; fi
      RULE_TOKEN_ARG=${2:-}; if [[ -n "$RULE_TOKEN_ARG" ]]; then RULE_TOKEN_FLAG=1; else RULE_TOKEN_ARG=""; RULE_TOKEN_FLAG=0; fi
      shift 2;;
    --rule-token=*)
      RULE_TOKEN_ARG=${1#--rule-token=}; if [[ -n "$RULE_TOKEN_ARG" ]]; then RULE_TOKEN_FLAG=1; else RULE_TOKEN_ARG=""; RULE_TOKEN_FLAG=0; fi
      shift;;
    --monitor-token)
      if [[ $# -lt 2 ]]; then echo "ERROR: --monitor-token needs a TOKEN" >&2; exit 2; fi
      MONITOR_TOKEN_ARG=${2:-}; if [[ -n "$MONITOR_TOKEN_ARG" ]]; then MONITOR_TOKEN_FLAG=1; else MONITOR_TOKEN_ARG=""; MONITOR_TOKEN_FLAG=0; fi
      shift 2;;
    --monitor-token=*)
      MONITOR_TOKEN_ARG=${1#--monitor-token=}; if [[ -n "$MONITOR_TOKEN_ARG" ]]; then MONITOR_TOKEN_FLAG=1; else MONITOR_TOKEN_ARG=""; MONITOR_TOKEN_FLAG=0; fi
      shift;;
    --no-sdk-shim) SHIM=0; SHIM_FLAG=1; shift;;
    --ui) INSTALL_UI=1; UI_FLAG=1; shift;;
    --no-ui) INSTALL_UI=0; UI_FLAG=1; shift;;
    --uninstall) UNINSTALL=1; shift;;
    --suggest-tools) SUGGEST=on; shift;;
    --no-suggest) SUGGEST=off; shift;;
    -h|--help) usage; exit 0;;
    *) echo "unknown option: $1" >&2; usage; exit 2;;
  esac
done

# Windows (Git Bash/MSYS/Cygwin) needs .bat shims and has no systemd; the POSIX path is untouched.
# `uname -s` is the probe (never an env var a test cannot inject), so a stubbed `uname` on PATH
# can drive the platform from scripts/test_install.sh.
# Caveat: Cygwin is matched here, but its $HOME is a POSIX path corral.bat cannot consume; detection
# is left alone deliberately (a Cygwin operator still needs a Windows-style install root).
UNAME_S=$(uname -s 2>/dev/null || true)
IS_WINDOWS=0
case "$UNAME_S" in
  MINGW*|MSYS*|CYGWIN*) IS_WINDOWS=1;;
esac

# --- optional companion tools (post-install, Corral is fully installed without them) -----------
# Printed on every decline/hint. The anchor is pinned by the docs rows (CUTOVER.md#companion-tools).
COMPANION_DOC=CUTOVER.md#companion-tools

# companion_candidates prints one line per candidate for this OS, six pipe-separated fields:
#   <id>|<display name>|<one-line benefit>|<recommended>|<optional>|<manual install command>
# Field 4 is the word "recommended" for a recommended tool (empty otherwise); field 5 is the word
# "optional" for an optional tool (empty otherwise). The manual command is last so a pipe inside it
# (Tailscale's official Linux script) stays in that field. Hint-only ids (openssh-server,
# emulator-accel) come last and never get a package-manager command. Linux udev rules are listed
# only on POSIX. The Linux Tailscale manual command is the official script deterministically:
# the hints path must not probe apt (no package-manager calls when hints-only); the interactive
# path (later task) may prefer a distro package when apt-cache reports one.
companion_candidates() {
  if [[ $IS_WINDOWS -eq 1 ]]; then
    cat <<'EOF'
scrcpy|scrcpy|console live view|recommended||winget install -e --id Genymobile.scrcpy
tailscale|Tailscale|remote access to the lab|recommended||winget install -e --id Tailscale.Tailscale
jq|jq|JSON for scripts||optional|winget install -e --id jqlang.jq
openssh-server|OpenSSH server|remote shell into the lab box||optional|Add-WindowsCapability -Online -Name OpenSSH.Server~~~~0.0.1.0
emulator-accel|emulator acceleration|faster emulators (Windows Hypervisor Platform)||optional|Turn Windows features on: Windows Hypervisor Platform
EOF
  else
    cat <<'EOF'
scrcpy|scrcpy|console live view|recommended||sudo apt-get install -y scrcpy
tailscale|Tailscale|remote access to the lab|recommended||curl -fsSL https://tailscale.com/install.sh | sh
udev-rules|Android udev rules|Android USB access without root|recommended||sudo apt-get install -y android-sdk-platform-tools-common
jq|jq|JSON for scripts||optional|sudo apt-get install -y jq
openssh-server|OpenSSH server|remote shell into the lab box||optional|sudo apt-get install -y openssh-server
emulator-accel|emulator acceleration|faster emulators (KVM)||optional|install KVM (kvm package, /dev/kvm) and join the kvm group
EOF
  fi
}

# companion_present <id>: 0 when the tool is already installed, 1 when it is missing. Hint-only ids
# always return 1 so they are always listed as hints; an unknown id also returns 1.
companion_present() {
  case "$1" in
    scrcpy|tailscale|jq) command -v "$1" >/dev/null 2>&1;;
    udev-rules)
      local f
      for f in /etc/udev/rules.d/51-android.rules /usr/lib/udev/rules.d/51-android.rules \
               /lib/udev/rules.d/51-android.rules /run/udev/rules.d/51-android.rules; do
        [[ -e "$f" ]] && return 0
      done
      return 1;;
    openssh-server|emulator-accel) return 1;;
    *) return 1;;
  esac
}

# companion_source: the package manager the interactive path offers, platform-aware. Windows:
# winget when it answers --version, else choco when present; POSIX: apt-get when present. Never
# crosses platforms and never names a manager that is not on PATH. Prints one word.
companion_source() {
  if [[ $IS_WINDOWS -eq 1 ]]; then
    if command -v winget >/dev/null 2>&1 && winget --version >/dev/null 2>&1; then
      echo winget
    elif command -v choco >/dev/null 2>&1; then
      echo choco
    else
      echo none
    fi
  else
    if command -v apt-get >/dev/null 2>&1; then
      echo apt-get
    else
      echo none
    fi
  fi
}

# companion_install_cmd <id> <source>: the exact command line for one selectable candidate.
# Prints nothing and returns 1 for hint-only ids and unsupported pairs. On apt, Tailscale prefers
# the distro package when apt-cache reports a candidate, else the official install script.
companion_install_cmd() {
  local id="$1" src="$2"
  case "$id" in
    scrcpy|tailscale|jq|udev-rules) ;;
    *) return 1;;
  esac
  case "$src" in
    winget)
      case "$id" in
        scrcpy) echo 'winget install -e --id Genymobile.scrcpy --accept-source-agreements --accept-package-agreements';;
        tailscale) echo 'winget install -e --id Tailscale.Tailscale --accept-source-agreements --accept-package-agreements';;
        jq) echo 'winget install -e --id jqlang.jq --accept-source-agreements --accept-package-agreements';;
        *) return 1;;
      esac;;
    choco)
      case "$id" in
        scrcpy|tailscale|jq) echo "choco install -y $id";;
        *) return 1;;
      esac;;
    apt-get)
      case "$id" in
        scrcpy) echo 'sudo apt-get install -y scrcpy';;
        jq) echo 'sudo apt-get install -y jq';;
        udev-rules) echo 'sudo apt-get install -y android-sdk-platform-tools-common';;
        tailscale)
          local out line cand=""
          out=$(apt-cache policy tailscale 2>/dev/null || true)
          while IFS= read -r line; do
            case "$line" in
              *Candidate:*)
                cand=${line#*Candidate:}
                cand=${cand#"${cand%%[![:space:]]*}"}
                cand=${cand%"${cand##*[![:space:]]}"}
                break;;
            esac
          done <<< "$out"
          if [[ -n "$cand" && "$cand" != "(none)" ]]; then
            echo 'sudo apt-get install -y tailscale'
          else
            echo 'curl -fsSL https://tailscale.com/install.sh | sh'
          fi;;
        *) return 1;;
      esac;;
    *) return 1;;
  esac
}

# companion_manual_cmd <id> <source> <table manual>: the fallback command shown when a candidate
# is not installed. Windows choco is chosen when winget is absent or broken, so its selectable
# candidates fall back to the elevated choco command instead of the winget table row; hint-only
# ids keep their own manual hint.
companion_manual_cmd() {
  local id="$1" src="$2" fallback="$3"
  case "$id" in
    openssh-server|emulator-accel) printf '%s\n' "$fallback"; return 0;;
  esac
  if [[ "$src" == choco ]]; then
    case "$id" in
      scrcpy|tailscale|jq) printf 'choco install -y %s (run it from an elevated prompt)\n' "$id"; return 0;;
    esac
  fi
  printf '%s\n' "$fallback"
}

# Hints-only body: the non-interactive / unattended output (no prompt, no package-manager call).
companions_hints() {
  local id name benefit rec opt manual tier
  echo
  echo "==> Optional companion tools - Corral works without them"
  while IFS='|' read -r id name benefit rec opt manual; do
    [[ -n "$id" ]] || continue
    companion_present "$id" && continue
    if [[ -n "$rec" ]]; then tier=recommended; else tier=optional; fi
    echo "  $name - $benefit [$tier]"
  done < <(companion_candidates)
  echo
  echo "Install manually later:"
  while IFS='|' read -r id name benefit rec opt manual; do
    [[ -n "$id" ]] || continue
    companion_present "$id" && continue
    echo "  $manual"
  done < <(companion_candidates)
  echo "Docs: $COMPANION_DOC"
}

# companions_interactive: the TTY path. Numbered list of not-present selectable candidates, one
# prompt for numbers or all, then every exact command is shown and confirmed with y/yes before
# anything runs. Bare Enter, EOF, invalid input and anything but y/yes install nothing. Always
# returns 0 so the installer's exit status is unchanged.
companions_interactive() {
  local src id name benefit rec opt manual tier eff_manual i j
  local has_mgr=0
  local sel_ids=() sel_names=() sel_benefits=() sel_tiers=() sel_manuals=()
  local hint_lines=() cand_ids=() cand_manuals=()
  src=$(companion_source)
  [[ "$src" != none ]] && has_mgr=1

  echo
  echo "==> Optional companion tools - Corral works without them"
  while IFS='|' read -r id name benefit rec opt manual; do
    [[ -n "$id" ]] || continue
    companion_present "$id" && continue
    if [[ -n "$rec" ]]; then tier=recommended; else tier=optional; fi
    eff_manual=$(companion_manual_cmd "$id" "$src" "$manual")
    cand_ids+=("$id"); cand_manuals+=("$eff_manual")
    if [[ "$id" == openssh-server || "$id" == emulator-accel || $has_mgr -eq 0 ]]; then
      hint_lines+=("  $name - $benefit [$tier]")
    else
      local usable=0
      case "$src:$id" in
        winget:scrcpy|winget:tailscale|winget:jq) usable=1;;
        choco:scrcpy|choco:tailscale|choco:jq) usable=1;;
        apt-get:scrcpy|apt-get:tailscale|apt-get:udev-rules|apt-get:jq) usable=1;;
      esac
      if [[ $usable -eq 1 ]]; then
        sel_ids+=("$id"); sel_names+=("$name"); sel_benefits+=("$benefit"); sel_tiers+=("$tier"); sel_manuals+=("$eff_manual")
      else
        hint_lines+=("  $name - $benefit [$tier] - hint only: $eff_manual")
      fi
    fi
  done < <(companion_candidates)

  if [[ $has_mgr -eq 0 ]]; then
    for ((i=0; i<${#hint_lines[@]}; i++)); do echo "${hint_lines[$i]}"; done
    echo "No supported package manager found on this host (Windows: winget or choco; Linux: apt-get)."
    echo
    echo "Install manually later:"
    for ((i=0; i<${#cand_manuals[@]}; i++)); do echo "  ${cand_manuals[$i]}"; done
    echo "Docs: $COMPANION_DOC"
    return 0
  fi

  if [[ ${#sel_ids[@]} -eq 0 ]]; then
    for ((i=0; i<${#hint_lines[@]}; i++)); do echo "${hint_lines[$i]}"; done
    echo
    echo "Install manually later:"
    for ((i=0; i<${#cand_manuals[@]}; i++)); do echo "  ${cand_manuals[$i]}"; done
    echo "Docs: $COMPANION_DOC"
    return 0
  fi

  for ((i=0; i<${#sel_ids[@]}; i++)); do
    echo "  $((i+1))) ${sel_names[$i]} - ${sel_benefits[$i]} [${sel_tiers[$i]}] (${src})"
  done
  for ((i=0; i<${#hint_lines[@]}; i++)); do echo "${hint_lines[$i]}"; done

  # Selection grammar: empty/EOF = none; all = every selectable candidate; otherwise comma/space
  # separated 1-based numbers. Invalid input gets one re-ask, then none.
  local ans="" chosen=() attempt tok n seen ok line_tokens toks=() ordered=() k
  for attempt in 1 2; do
    printf 'Select companion tools to install (numbers, or all; Enter for none): '
    IFS= read -r ans || ans=""
    ans=${ans#"${ans%%[![:space:]]*}"}
    ans=${ans%"${ans##*[![:space:]]}"}
    chosen=()
    [[ -z "$ans" ]] && break
    if [[ "$ans" == all ]]; then
      for ((i=0; i<${#sel_ids[@]}; i++)); do chosen+=("$i"); done
      break
    fi
    ok=1
    line_tokens=${ans//,/ }
    # Split with read -a (no pathname expansion): a literal "*" must be rejected, not globbed into
    # numbers by files named 1, 2, ... in the current directory.
    toks=()
    read -r -a toks <<< "$line_tokens"
    for ((k=0; k<${#toks[@]}; k++)); do
      tok=${toks[$k]}
      case "$tok" in
        ''|*[!0-9]*) ok=0; break;;
      esac
      if [[ ${#tok} -gt 6 ]]; then ok=0; break; fi
      n=$((10#$tok))
      if [[ $n -lt 1 || $n -gt ${#sel_ids[@]} ]]; then ok=0; break; fi
      seen=0
      for ((j=0; j<${#chosen[@]}; j++)); do
        [[ ${chosen[$j]} -eq $((n-1)) ]] && seen=1
      done
      [[ $seen -eq 0 ]] && chosen+=("$((n-1))")
    done
    if [[ $ok -eq 1 && ${#chosen[@]} -gt 0 ]]; then break; fi
    chosen=()
    if [[ $attempt -eq 1 ]]; then
      echo "Not a valid selection: enter numbers between 1 and ${#sel_ids[@]}, or all."
    fi
  done

  if [[ ${#chosen[@]} -eq 0 ]]; then
    echo
    echo "Install manually later:"
    for ((i=0; i<${#cand_manuals[@]}; i++)); do echo "  ${cand_manuals[$i]}"; done
    echo "Docs: $COMPANION_DOC"
    return 0
  fi

  for ((i=0; i<${#sel_ids[@]}; i++)); do
    seen=0
    for ((j=0; j<${#chosen[@]}; j++)); do
      [[ ${chosen[$j]} -eq $i ]] && seen=1
    done
    [[ $seen -eq 1 ]] && ordered+=("$i")
  done

  local sel_cmds=() sel_cmd_ids=() sel_cmd_manuals=() cmd
  for ((i=0; i<${#ordered[@]}; i++)); do
    j=${ordered[$i]}
    id=${sel_ids[$j]}
    cmd=$(companion_install_cmd "$id" "$src") || continue
    [[ -n "$cmd" ]] || continue
    sel_cmd_ids+=("$id"); sel_cmds+=("$cmd"); sel_cmd_manuals+=("${sel_manuals[$j]}")
  done
  if [[ ${#sel_cmds[@]} -eq 0 ]]; then
    echo
    echo "Install manually later:"
    for ((i=0; i<${#cand_manuals[@]}; i++)); do echo "  ${cand_manuals[$i]}"; done
    echo "Docs: $COMPANION_DOC"
    return 0
  fi

  echo
  echo "Commands to run:"
  for ((i=0; i<${#sel_cmds[@]}; i++)); do
    echo "  ${sel_cmds[$i]}"
    if [[ "${sel_cmd_ids[$i]}" == tailscale && "$src" == apt-get && "${sel_cmds[$i]}" == *"tailscale.com/install.sh"* ]]; then
      echo "    note: runs https://tailscale.com/install.sh, which adds the pkgs.tailscale.com apt repository and signing key"
    fi
  done
  printf 'Install these %d tools? [y/N] ' "${#sel_cmds[@]}"
  IFS= read -r ans || ans=""
  ans=${ans#"${ans%%[![:space:]]*}"}
  ans=${ans%"${ans##*[![:space:]]}"}
  ans=${ans,,}
  if [[ "$ans" != y && "$ans" != yes ]]; then
    echo
    echo "Install manually later:"
    for ((i=0; i<${#cand_manuals[@]}; i++)); do echo "  ${cand_manuals[$i]}"; done
    echo "Docs: $COMPANION_DOC"
    return 0
  fi

  echo
  local installed_list=" "
  local installed_any=0 installed_udev=0 installed_tailscale_linux=0
  for ((i=0; i<${#sel_cmds[@]}; i++)); do
    # pipefail: a failing download in the Tailscale "curl ... | sh" pipeline must fail the command
    # (sh would otherwise mask curl's non-zero status with 0).
    if bash -o pipefail -c "${sel_cmds[$i]}"; then
      installed_list="${installed_list}${sel_cmd_ids[$i]} "
      installed_any=1
      case "${sel_cmd_ids[$i]}" in
        udev-rules) [[ "$src" == apt-get ]] && installed_udev=1;;
        tailscale) [[ "$src" == apt-get ]] && installed_tailscale_linux=1;;
      esac
    else
      echo "NOT installed: ${sel_cmd_ids[$i]} - ${sel_cmd_manuals[$i]}"
    fi
  done

  # Next steps are printed only (never executed) and only for tools that installed successfully.
  local next_header=0
  if [[ $installed_udev -eq 1 ]]; then
    echo
    echo "Next steps (run these yourself; nothing here runs them):"
    next_header=1
    echo "  Android udev rules: replug USB devices, then run: sudo udevadm control --reload-rules"
  fi
  if [[ $installed_tailscale_linux -eq 1 ]]; then
    if [[ $next_header -eq 0 ]]; then echo; echo "Next steps (run these yourself; nothing here runs them):"; next_header=1; fi
    echo "  Tailscale: run: sudo tailscale up"
  fi
  if [[ $installed_any -eq 1 && ( "$src" == winget || "$src" == choco ) ]]; then
    if [[ $next_header -eq 0 ]]; then echo; echo "Next steps (run these yourself; nothing here runs them):"; next_header=1; fi
    echo "  Windows tools: open a new shell so WinGet Links / PATH sees the new tools (the console finds scrcpy on a fresh shell)"
  fi

  echo
  echo "Install manually later:"
  for ((i=0; i<${#cand_ids[@]}; i++)); do
    [[ "$installed_list" == *" ${cand_ids[$i]} "* ]] && continue
    echo "  ${cand_manuals[$i]}"
  done
  echo "Docs: $COMPANION_DOC"
  return 0
}

# suggest_companions: the optional post-install block. Skipped on --uninstall, in a sandbox
# (--home DIR different from $HOME), with --no-suggest, and after an INCOMPLETE core install.
# An --answers-file run is unattended even on a TTY: it takes the hints path and never prompts.
suggest_companions() {
  [[ $UNINSTALL -eq 1 || $SANDBOX -eq 1 || $SUGGEST == off ]] && return 0
  [[ ${JAR_FAILED:-0} -eq 1 || ${UI_JAR_FAILED:-0} -eq 1 || ${UI_LAUNCHER_FAILED:-0} -eq 1 || ${CLIENT_JAR_FAILED:-0} -eq 1 ]] && return 0
  if [[ -t 0 && -t 1 && "$SUGGEST" != off && -z "${ANSWERS_FILE:-}" ]]; then
    companions_interactive
  else
    companions_hints
  fi
  return 0
}

PRESET=0
if [[ -n "$ANSWERS_FILE" || $RULE_TOKEN_FLAG -eq 1 || $MONITOR_TOKEN_FLAG -eq 1 ]]; then PRESET=1; fi
if [[ $PROFILE_PRESET -eq 1 && ( -n "$URL_ARG" || -n "$SOCKET_ARG" ) ]]; then PRESET=1; fi

# A token flag is part of the preset contract (--profile/--answers-file names the machine shape).
if [[ $UNINSTALL -eq 0 && ( $RULE_TOKEN_FLAG -eq 1 || $MONITOR_TOKEN_FLAG -eq 1 ) && $PROFILE_FLAG -eq 0 && -z "$ANSWERS_FILE" ]]; then
  echo "ERROR: --rule-token/--monitor-token are preset flags; pass --profile agent|monitor|both or --answers-file FILE." >&2
  exit 2
fi

if [[ $PRESET -eq 1 && $UNINSTALL -eq 0 ]]; then
  ANS_PROFILE=""; ANS_URL=""; ANS_SOCKET=""; ANS_RULE_TOKEN=""; ANS_MONITOR_TOKEN=""
  ANS_ADB=""; ANS_JAVA=""; ANS_JAR=""; ANS_UI=""; ANS_SDK_SHIM=""
  if [[ -n "$ANSWERS_FILE" ]]; then
    load_answers_file "$ANSWERS_FILE" "$IS_WINDOWS" || exit 2
  fi

  # Profile: flag (including --client) > answers file > default (both). Canonical names are
  # agent|monitor|both; `console` is accepted as an alias for monitor and `client` is refused in
  # files with the canonical fix named.
  ANS_PROFILE_NORM=""
  if [[ -n "$ANS_PROFILE" ]]; then
    case "${ANS_PROFILE,,}" in
      agent) ANS_PROFILE_NORM=agent;;
      monitor|console) ANS_PROFILE_NORM=monitor;;
      both) ANS_PROFILE_NORM=both;;
      client) echo "ERROR: answers file PROFILE=client is not canonical; use CORRAL_PROFILE=agent" >&2; exit 2;;
      *) echo "ERROR: answers file has unknown PROFILE '$ANS_PROFILE' (use agent|monitor|both)" >&2; exit 2;;
    esac
  fi
  if [[ $PROFILE_FLAG -eq 1 ]]; then
    if [[ -n "$ANS_PROFILE_NORM" && "$ANS_PROFILE_NORM" != "$PROFILE" ]]; then
      echo "NOTE: --profile wins over the answers file's CORRAL_PROFILE"
    fi
  elif [[ -n "$ANS_PROFILE_NORM" ]]; then
    PROFILE=$ANS_PROFILE_NORM
  fi

  # Optional row-108 answer keys that map onto existing installer flags.
  if [[ -n "$ANS_JAVA" ]]; then
    if [[ $JAVA_FLAG -eq 1 ]]; then
      [[ "$JAVA_ARG" == "$ANS_JAVA" ]] || echo "NOTE: --java wins over the answers file's CORRAL_JAVA"
    else
      JAVA_ARG=$ANS_JAVA
    fi
  fi
  if [[ -n "$ANS_ADB" ]]; then
    if [[ $ADB_FLAG -eq 1 ]]; then
      [[ "$ADB_ARG" == "$ANS_ADB" ]] || echo "NOTE: --adb wins over the answers file's CORRAL_ADB"
    else
      ADB_ARG=$ANS_ADB
    fi
  fi
  if [[ -n "$ANS_JAR" ]]; then
    if [[ $JAR_FLAG -eq 1 ]]; then
      [[ "$JAR_ARG" == "$ANS_JAR" ]] || echo "NOTE: --jar wins over the answers file's CORRAL_JAR"
    else
      JAR_ARG=$ANS_JAR
    fi
  fi
  if [[ -n "$ANS_UI" ]]; then
    ans_ui=1; [[ "$ANS_UI" == no ]] && ans_ui=0
    if [[ $UI_FLAG -eq 1 ]]; then
      cur_ui=1; [[ "$INSTALL_UI" == 0 ]] && cur_ui=0
      [[ "$cur_ui" == "$ans_ui" ]] || echo "NOTE: --ui/--no-ui wins over the answers file's CORRAL_UI"
    else
      INSTALL_UI=$ans_ui
    fi
  fi
  if [[ -n "$ANS_SDK_SHIM" ]]; then
    ans_shim=1; [[ "$ANS_SDK_SHIM" == no ]] && ans_shim=0
    if [[ $SHIM_FLAG -eq 1 ]]; then
      [[ "$SHIM" == "$ans_shim" ]] || echo "NOTE: --no-sdk-shim wins over the answers file's CORRAL_SDK_SHIM"
    else
      SHIM=$ans_shim
    fi
  fi

  # URL, socket and tokens: flag > answers file > (prompt is skipped: no TTY in row 110) > default.
  RES_URL=""
  if [[ $URL_FLAG -eq 1 ]]; then
    if [[ -n "$ANS_URL" && "$URL_ARG" != "$ANS_URL" ]]; then echo "NOTE: --url wins over the answers file's CORRAL_URL"; fi
    RES_URL=$URL_ARG
  elif [[ -n "$ANS_URL" ]]; then
    RES_URL=$ANS_URL
  fi

  RES_SOCKET=""
  if [[ $SOCKET_FLAG -eq 1 ]]; then
    if [[ -n "$ANS_SOCKET" && "$SOCKET_ARG" != "$ANS_SOCKET" ]]; then echo "NOTE: --adb-socket wins over the answers file's CORRAL_ADB_SOCKET"; fi
    RES_SOCKET=$SOCKET_ARG
  elif [[ -n "$ANS_SOCKET" ]]; then
    RES_SOCKET=$ANS_SOCKET
  fi

  RES_RULE_TOKEN=""
  if [[ $RULE_TOKEN_FLAG -eq 1 ]]; then
    if [[ -n "$ANS_RULE_TOKEN" && "$RULE_TOKEN_ARG" != "$ANS_RULE_TOKEN" ]]; then echo "NOTE: --rule-token wins over the answers file's CORRAL_RULE_TOKEN"; fi
    RES_RULE_TOKEN=$RULE_TOKEN_ARG
  elif [[ -n "$ANS_RULE_TOKEN" ]]; then
    RES_RULE_TOKEN=$ANS_RULE_TOKEN
  fi

  RES_MONITOR_TOKEN=""
  if [[ $MONITOR_TOKEN_FLAG -eq 1 ]]; then
    if [[ -n "$ANS_MONITOR_TOKEN" && "$MONITOR_TOKEN_ARG" != "$ANS_MONITOR_TOKEN" ]]; then echo "NOTE: --monitor-token wins over the answers file's CORRAL_MONITOR_TOKEN"; fi
    RES_MONITOR_TOKEN=$MONITOR_TOKEN_ARG
  elif [[ -n "$ANS_MONITOR_TOKEN" ]]; then
    RES_MONITOR_TOKEN=$ANS_MONITOR_TOKEN
  fi

  # Required answers per profile, validated before any write.
  case "$PROFILE" in
    agent)
      if [[ -z "$RES_URL" ]]; then
        echo "ERROR: agent needs CORRAL_URL (answers file) or --url (flag)" >&2
        exit 2
      fi;;
    # monitor requires no monitor token here: the installer neither persists nor uses it, and it
    # cannot verify the token without a live daemon (the box may not be reachable yet). A supplied
    # token is still shape-checked below; a tokenless preset installs the console, and the console
    # takes the token at launch from --monitor-token-stdin (it never prompts). Review 61.
    monitor)
      if [[ -z "$RES_URL" ]]; then
        echo "ERROR: monitor needs CORRAL_URL (answers file) or --url (flag)" >&2
        exit 2
      fi;;
    both)
      if [[ -z "$RES_URL" ]]; then RES_URL="http://127.0.0.1:8798"; fi;;
  esac

  # URL normalize/validate.
  case "$RES_URL" in
    *://*) ;;
    *) RES_URL="http://$RES_URL";;
  esac
  if ! record_usable "$RES_URL"; then
    echo "ERROR: CORRAL_URL/--url $RES_URL is not a usable URL - pass http://<host>:<port> (a bare IPv6 literal needs brackets: http://[fd00::5]:8798)." >&2
    exit 2
  fi

  HOST=$(client_url_host "$RES_URL")
  if [[ -z "$HOST" ]]; then
    echo "ERROR: CORRAL_URL/--url $RES_URL has no host; pass a URL such as http://corral-lab:8798." >&2
    exit 2
  fi

  # Socket shape/derivation per profile.
  if [[ -n "$RES_SOCKET" ]]; then
    case "$RES_SOCKET" in
      tcp:*:*) ;;
      *) echo "ERROR: --adb-socket/ADB_SERVER_SOCKET must look like tcp:host:port (e.g. tcp:127.0.0.1:15037)." >&2; exit 2;;
    esac
  fi
  case "$PROFILE" in
    agent)
      if client_host_loopback "$HOST"; then
        if [[ -z "$RES_SOCKET" ]]; then
          echo "ERROR: agent with a loopback --url needs --adb-socket tcp:host:port (the tunnel/forward to the daemon host's adb server, e.g. tcp:127.0.0.1:15037)." >&2
          exit 2
        fi
      else
        [[ -n "$RES_SOCKET" ]] || RES_SOCKET="tcp:$HOST:5037"
      fi;;
    monitor|both)
      [[ -n "$RES_SOCKET" ]] || RES_SOCKET="tcp:$HOST:5037";;
  esac

  # Token format: supplied tokens are strict, never silently regenerated.
  if [[ -n "$RES_RULE_TOKEN" ]] && ! valid_token_shape "$RES_RULE_TOKEN"; then
    echo "ERROR: the supplied CORRAL_RULE_TOKEN (--rule-token/answers file) is not a 43-character base64url token; refusing before any write." >&2
    exit 2
  fi
  if [[ -n "$RES_MONITOR_TOKEN" ]] && ! valid_token_shape "$RES_MONITOR_TOKEN"; then
    echo "ERROR: the supplied CORRAL_MONITOR_TOKEN (--monitor-token/answers file) is not a 43-character base64url token; refusing before any write." >&2
    exit 2
  fi
  if [[ "$PROFILE" != agent && "$PROFILE" != both && -n "$RES_RULE_TOKEN" ]]; then
    echo "WARNING: CORRAL_RULE_TOKEN/--rule-token is ignored on the monitor profile (a monitor box has no daemon or CLI)." >&2
  fi
  if [[ "$PROFILE" != monitor && -n "$RES_MONITOR_TOKEN" ]]; then
    echo "WARNING: CORRAL_MONITOR_TOKEN/--monitor-token is ignored on the $PROFILE profile (never written to a client file)." >&2
  fi

  URL_ARG=$RES_URL
  SOCKET_ARG=$RES_SOCKET
  if [[ "$PROFILE" == agent || "$PROFILE" == both ]]; then PRESET_RULE_TOKEN=$RES_RULE_TOKEN; fi
  if [[ "$PROFILE" == monitor ]]; then PRESET_MONITOR_TOKEN=$RES_MONITOR_TOKEN; fi
fi

if [[ $PROFILE == agent ]]; then CLIENT_MODE=1; else CLIENT_MODE=0; fi

# A scheme-less --url used to be written verbatim, and then the env export won over the record and
# made every CLI request unparseable. Default http:// before anything reads or writes the value, and
# refuse a value the adb wrapper's record_usable rule would still skip (a bare IPv6 literal such as
# fd00::5:8798). Nothing is written for a refused value.
if [[ -n "$URL_ARG" ]]; then
  case "$URL_ARG" in
    *://*) ;;
    *) URL_ARG="http://$URL_ARG";;
  esac
  if ! record_usable "$URL_ARG"; then
    echo "ERROR: --url $URL_ARG is not a usable URL - pass http://<host>:<port> (a bare IPv6 literal needs brackets: http://[fd00::5]:8798)." >&2
    exit 2
  fi
fi
if [[ $PRESET -eq 0 && -n "$SOCKET_ARG" && $CLIENT_MODE -eq 0 ]]; then
  echo "ERROR: --adb-socket is only valid with --profile agent (or --client) (it names the tunnel a device host's adb uses)." >&2
  usage >&2; exit 2
fi
case "$SOCKET_ARG" in
  '') ;;
  tcp:*:*) ;;
  *) echo "ERROR: --adb-socket must look like tcp:host:port (e.g. tcp:127.0.0.1:15037)." >&2; exit 2;;
esac

if [[ -n "$HOME_ARG" ]]; then TARGET_HOME="$HOME_ARG"; fi
if [[ -z "$TARGET_HOME" ]]; then
  echo "ERROR: \$HOME is unset and no --home DIR was given; set HOME or pass --home DIR." >&2
  exit 1
fi
# --client and --url are one feature: a device host needs the daemon's address, and a daemon host
# must not get a record file by accident. Either alone is a usage error, never a silent no-op.
# The one exception is --client --uninstall: the URL is not needed to remove the record file, so the
# check is narrowed to installs and the uninstall stays usable without the daemon's address.
if [[ $CLIENT_MODE -eq 1 && $UNINSTALL -eq 0 && -z "$URL_ARG" ]]; then
  if [[ $PROFILE_PRESET -eq 1 || -n "$ANSWERS_FILE" ]]; then
    echo "ERROR: agent needs CORRAL_URL (answers file) or --url (flag)" >&2
  else
    echo "ERROR: --client needs --url URL (the daemon's address on the host, e.g. http://corral-lab:8798)." >&2
  fi
  usage >&2; exit 2
fi
if [[ $PRESET -eq 0 && $CLIENT_MODE -eq 0 && -n "$URL_ARG" ]]; then
  echo "ERROR: --url is only valid with the agent profile (--profile agent or --client)." >&2; usage >&2; exit 2
fi
# A device host never runs the console, so the UI never enters its install path.
if [[ $CLIENT_MODE -eq 1 ]]; then INSTALL_UI=0; fi
CORRAL_HOME="$TARGET_HOME/.corral"
ACCESS_FILE="$TARGET_HOME/.config/corral/access"
BIN_DIR="$TARGET_HOME/bin"
UNIT_DIR="$TARGET_HOME/.config/systemd/user"
SANDBOX=0
if [[ "$TARGET_HOME" != "${HOME:-}" ]]; then SANDBOX=1; fi

# Snapshot upgrade state before this run writes anything. A daemon-host upgrade that creates the
# access file for the first time turns token mode on without the device hosts/consoles being told
# (row 59 F3), and the token refill preserves the file's existing shape (F4).
PREVIOUS_INSTALL=0
if [[ -e "$CORRAL_HOME/corral-daemon-all.jar" || -e "$UNIT_DIR/corral.service" ]]; then
  PREVIOUS_INSTALL=1
fi
ACCESS_EXISTED_BEFORE=0
if [[ -e "$TARGET_HOME/.config/corral/access" ]]; then
  ACCESS_EXISTED_BEFORE=1
fi

# adb's file name is the platform's: the Windows SDK ships `adb.exe`, the POSIX SDK `adb`.
# `adb.exe` is honoured on Windows only. On POSIX `adb` is the name that matters, and it is also the
# only one install_sdk_shim can wrap (it replaces `<sdk>/platform-tools/adb` and nothing else), so
# accepting an `adb.exe` there would resolve an adb the gradle/AGP gate cannot cover.
ADB_NAMES=(adb)
if [[ $IS_WINDOWS -eq 1 ]]; then ADB_NAMES=(adb.exe adb); fi

# Render an MSYS/Git-Bash path the way cmd.exe and PowerShell spell it, for the start commands the
# Windows branch prints for a human to paste. cygpath is authoritative where it exists (every real
# Git Bash has it); the fallback rewrites only a genuine `/<drive>/...` root and leaves anything else
# alone, so a POSIX test sandbox is never turned into a fake drive path.
win_path() { # win_path <path>
  local p="$1" w
  if command -v cygpath >/dev/null 2>&1 && w=$(cygpath -w "$p" 2>/dev/null) && [[ -n "$w" ]]; then
    printf '%s\n' "$w"; return 0
  fi
  case "$p" in
    /[A-Za-z]/*)
      local drive="${p:1:1}" rest="${p:3}"
      printf '%s:\\%s\n' "${drive^^}" "${rest//\//\\}";;
    *) printf '%s\n' "$p";;
  esac
}

# Render a value as a PowerShell single-quoted literal. Inside single quotes PowerShell takes
# `&`, `%`, `$` and spaces literally, so doubling the quote is the whole escape — and it is
# required: an unescaped `'` in a path ends the string (PowerShell: "Unexpected token"), which is
# exactly the operator the printed line exists for.
ps_quote() { # ps_quote <value>
  local v="$1"
  printf "'%s'" "${v//\'/\'\'}"
}

# cmd.exe cannot spell every path. Inside `set "K=V"` a `"` ends the quoted value, and a `%NAME%`
# pair is expanded before cmd.exe looks at the quotes (a LONE `%` is left alone, so a directory
# named `100%` is fine); there is no escape at the prompt — a caret is literal inside those quotes,
# so `^&`/`^%` end up IN the path. Everything else, including spaces, `&`, `^`, `!` and `()` in a
# space-`&`-`%` path, round-trips exactly through the quoted form. Callers use this to say "no
# cmd.exe line" instead of printing one that silently sets a different value.
cmd_unspellable() { # cmd_unspellable <value>
  case "$1" in *'"'*|*%*%*) return 0;; esac
  return 1
}

# schtasks can exit 0 and still print an error line, so success needs BOTH a zero exit and clean
# output. Used for create, end, query and delete; a delete of a task that does not exist is not an error.
task_ok() { # task_ok <exit-code> <output>
  [ "$1" -eq 0 ] || return 1
  ! printf '%s' "$2" | grep -qiE '^(error|failed)([[:space:]:]|$)|access is denied'
}

# The fields a refused create could have changed, and the only evidence that one did not. schtasks
# pads each value with spaces and ends lines with CRLF; `Schedule:` also exists, so match the exact
# names. Compared as one block, before versus after the create attempts.
task_fingerprint() { # task_fingerprint <schtasks /query /fo LIST /v output>
  printf '%s\n' "$1" | tr -d '\r' \
    | grep -E '^(Status|Task To Run|Schedule Type|Last Run Time):' | sed 's/[[:space:]]*$//'
}

# A Scheduled Task OBJECT is not part of the install root just because this run can reach it. On a
# box with one Corral, a sandbox install (HOME=<sandbox> --home <sandbox>, exactly how the suite
# spells it, which is SANDBOX=0) and the operator's live install share the one task name. An
# unguarded /end or /delete stops and removes the operator's task; an unguarded /create /f silently
# repoints it at the sandbox's launcher (both happened to this box in the pass-50 QA gate). The
# daemon PROCESS already has this containment check — its `-jar` operand must be under this install
# root — and the task object now gets the same one, decided on the task's own registered action
# (`Task To Run:`). `absent` keeps today's behaviour: a fresh box must still get its task, and an
# uninstall still makes the delete attempt a box without the task tolerates. `ours` is exactly the
# launcher this root writes, or a path under $TARGET_HOME. Anything else is `foreign`, and a task
# whose action cannot be read is `unreadable`; neither is ever touched, because an action that
# cannot be SHOWN to be ours is not ours — the same rule the daemon block applies to an
# unresolvable jar. The comparison is separator-blind and case-insensitive, like the daemon one.
task_action_value() { # task_action_value <schtasks /query /fo LIST /v output>
  printf '%s\n' "$1" | tr -d '\r' | sed -n 's/^Task To Run:[[:space:]]*//p' | head -1 \
    | sed 's/[[:space:]]*$//'
}
task_action_path() { # task_action_path <Task To Run value> -> the path, without surrounding quotes
  local a="$1"
  case "$a" in
    \"*\") a=${a#\"}; a=${a%%\"*};;
  esac
  printf '%s' "$a"
}

# schtasks prints its LIST labels and its "not found" message in the Windows display language, so
# neither may decide anything. The task's own XML does not translate: `<Exec><Command>` is the same
# element in every locale. schtasks may emit that XML as UTF-16LE (BOM included) or UTF-8; bash
# strings cannot hold NUL, and a NUL in command substitution also warns on stderr, so the reader
# must get the bytes out of the stream before the value reaches a variable.
#
# Deleting the NULs is NOT that: it decodes ASCII only. In UTF-16LE `ü` (`FC 00`) becomes the single
# byte `FC` and Cyrillic `л` (`3B 04`) becomes `;` plus `0x04`; in UTF-8 deleting the continuation
# bytes `BB`/`BF` cuts `û`, `ÿ`, `л`, `п` and U+F000-up short. The damaged path then either is invalid
# UTF-8 (the extraction empties and the task looks unreadable) or is valid-but-wrong (it no longer
# equals the launcher this root writes, so the task looks foreign) — row 66. Decode instead: the
# BOM says which encoding, iconv converts it, and a BOM-less stream is already UTF-8. Only a
# LEADING UTF-8 BOM is stripped. An encoding that cannot be decoded (no iconv) yields no Command,
# which keeps the safe direction: not ours, reported as unverified, never guessed.
task_read_xml() {
  local f bom enc
  f=$(mktemp "${TMPDIR:-/tmp}/corral-task.XXXXXX") || return 1
  schtasks_run /query /tn CorralDaemon /xml >"$f" 2>&1 || true
  bom=$(LC_ALL=C od -An -tx1 -N3 "$f" | tr -d '[:space:]')
  case "$bom" in
    fffe*) enc=UTF-16LE;;
    feff*) enc=UTF-16BE;;
    efbbbf*) enc=UTF-8-BOM;;
    *) enc=UTF-8;;
  esac
  case "$enc" in
    UTF-16LE|UTF-16BE)
      # iconv keeps the decoded BOM as a leading UTF-8 BOM; drop exactly those three bytes.
      command -v iconv >/dev/null 2>&1 \
        && LC_ALL=C iconv -f "$enc" -t UTF-8 "$f" 2>/dev/null | tail -c +4
      ;;
    UTF-8-BOM) tail -c +4 "$f";;
    *) cat "$f";;
  esac
  rm -f "$f"
}
task_xml_text() { # task_xml_text <decoded XML> -> the text unchanged (task_read_xml decoded it)
  printf '%s' "$1"
}
task_xml_command() { # task_xml_command <raw XML> -> the <Exec><Command> value, or empty
  local a
  # LC_ALL=C: the bytes are decoded by now, and the match must not change with the host locale.
  a=$(task_xml_text "$1" | LC_ALL=C tr -d '\r' \
    | LC_ALL=C sed -n 's/.*<Command>\([^<]*\)<\/Command>.*/\1/p' | head -1)
  [[ -n "$a" ]] || return 0
  # Decode escapes in the order that keeps a literal `&lt;` literal: the entity that introduces an
  # entity (`&amp;`) is expanded last.
  printf '%s' "$a" | sed 's/&lt;/</g; s/&gt;/>/g; s/&quot;/"/g; s/&apos;/'"'"'/g; s/&amp;/\&/g' \
    | sed 's/^[[:space:]]*//; s/[[:space:]]*$//'
}
# The XML is the primary source for the action. The English `Task To Run:` label is a FALLBACK used
# only when the XML path yields no Command at all (a schtasks too old to emit XML, or a stub in the
# suite that answers every query with the LIST shape). It is never the primary decision: on a
# localized Windows the label is not there at all, and the safe direction (unreadable, not ours)
# stays in force if both sources are empty.
task_resolved_action() { # task_resolved_action <raw XML> <LIST output>
  local a
  a=$(task_xml_command "$1")
  if [[ -z "$a" ]]; then a=$(task_action_value "$2"); fi
  printf '%s\n' "$a"
}
# A task name in the CSV listing is not translated either. `/nh` drops the header, and the name is
# the same `\CorralDaemon` the query names.
task_csv_present() { # task_csv_present <schtasks /query /fo CSV /nh output>
  printf '%s\n' "$1" | tr -d '\r' | grep -qiE '\\CorralDaemon("|,|[[:space:]]|$)'
}
# Only the exit code, not the text, says the listing was produced. `schtasks /query` on a box with
# no CorralDaemon still succeeds and lists the other tasks; that success with no matching name is
# the non-localized proof of absence. A failed listing proves nothing and is left to the fallback.
task_csv_usable() { # task_csv_usable <rc>
  [ "$1" -eq 0 ]
}
task_path_norm() { # task_path_norm <path> -> separator-blind, case-insensitive, no trailing slash
  local p
  p=$(printf '%s' "$1" | tr '\\' '/' | tr '[:upper:]' '[:lower:]')
  while [[ "$p" == */ && "$p" != "/" ]]; do p=${p%/}; done
  printf '%s' "$p"
}
task_is_ours() { # task_is_ours <Task To Run value>
  local a ours root
  a=$(task_path_norm "$(task_action_path "$1")")
  ours=$(task_path_norm "${TASK_WIN_BAT:-}")
  # The uninstall does not render its own launcher up front: on a box with no PowerShell (and a
  # restricted PATH) win_path would shell out for a value this decision never uses. Render lazily,
  # only when there really is an action to compare.
  if [[ -z "$ours" && -n "${TASK_BAT_PATH:-}" ]]; then
    ours=$(task_path_norm "$(win_path "$TASK_BAT_PATH")")
  fi
  root=$(task_path_norm "$(win_path "$TARGET_HOME")")
  [[ -n "$a" ]] || return 1
  [[ -n "$ours" && "$a" = "$ours" ]] && return 0
  [[ -n "$root" && "$a" != "/" && ( "$a" = "$root" || "$a" = "$root"/* ) ]] && return 0
  return 1
}
task_owner() { # task_owner <query-rc> <LIST-output> <XML-output> <CSV-rc> <CSV-output> -> absent|ours|foreign|unreadable
  local rc="$1" out="$2" xout="${3:-}" crc="${4:-1}" cout="${5:-}" action
  action=$(task_resolved_action "$xout" "$out")
  if [[ -n "$action" ]]; then
    if task_is_ours "$action"; then echo ours; else echo foreign; fi
    return 0
  fi
  # The action could not be read. A name in the CSV listing proves a task object exists, so it is
  # unreadable (never absent, and never ours).
  if task_csv_present "$cout"; then echo unreadable; return 0; fi
  # A successful listing without the name is the non-localized proof of absence.
  if task_csv_usable "$crc"; then echo absent; return 0; fi
  # Last resort, only when the CSV listing itself failed: the English wording that this check used
  # before it learned the exit-code/CSV route. It keeps the pre-XML behaviour on an English box
  # whose schtasks cannot list at all; a non-English failure message simply reaches unreadable,
  # which is the safe direction (nothing is created, repointed or deleted).
  if task_ok "$rc" "$out" && printf '%s\n' "$out" | tr -d '\r' | grep -qE '^(TaskName|Task To Run):'; then
    echo unreadable
  elif printf '%s' "$out" | grep -qiE 'cannot find|does not exist|not exist'; then
    echo absent
  else
    echo unreadable
  fi
}

# Git Bash rewrites native-program arguments that start with `/` (e.g. /create) into paths. These
# two switches are the documented opt-out; without them install.sh's schtasks calls reach the
# executable as C:/Program Files/Git/create. The printed elevated command is for cmd/PowerShell.
schtasks_run() { MSYS2_ARG_CONV_EXCL='*' MSYS_NO_PATHCONV=1 schtasks "$@"; }

# schtasks /create has no switch for ExecutionTimeLimit and gives a new task Windows' 72-hour
# default, which stops the daemon after three days. PowerShell's ScheduledTasks module is the
# supported way to change that setting; set it to PT0S (no limit) after every create that succeeded.
task_set_unlimited_runtime() {
  local ps="" out rc
  for ps in powershell.exe powershell pwsh.exe pwsh; do
    if command -v "$ps" >/dev/null 2>&1; then break; fi
    ps=""
  done
  if [[ -z "$ps" ]]; then
    echo "WARNING: PowerShell was not found, so Scheduled Task CorralDaemon's ExecutionTimeLimit"
    echo "         could not be set to PT0S (Windows' 72-hour default may stop the daemon)."
    return 1
  fi
  out=$("$ps" -NoProfile -NonInteractive -Command \
    "\$ErrorActionPreference = 'Stop'; try { \$s = (Get-ScheduledTask -TaskName 'CorralDaemon').Settings; \$s.ExecutionTimeLimit = 'PT0S'; Set-ScheduledTask -TaskName 'CorralDaemon' -Settings \$s | Out-Null } catch { [Console]::Error.WriteLine(\$_.Exception.Message); exit 1 }" \
    2>&1); rc=$?
  if [[ $rc -ne 0 ]]; then
    echo "WARNING: could not set Scheduled Task CorralDaemon's ExecutionTimeLimit to PT0S,"
    echo "         so the Windows 72-hour default may stop the daemon (PowerShell: $(printf '%s' "$out" | tr -d '\r' | head -1))"
    return 1
  fi
  return 0
}

# The Windows console launcher prefers javaw.exe beside the detected java (or java.exe): the same
# JVM without a console window for an RDP logon session's console. Fall back to java when javaw is
# absent, so an install against a JDK or wrapper that only has java.exe keeps working.
windows_ui_java() { # windows_ui_java <detected-java path>
  local j="$1" dir base cand
  dir=$(dirname "$j")
  base=$(basename "$j")
  case "$(printf '%s' "$base" | tr '[:upper:]' '[:lower:]')" in
    java|java.exe)
      cand="$dir/javaw.exe"
      if [[ -f "$cand" ]]; then printf '%s\n' "$cand"; return 0; fi
      ;;
  esac
  printf '%s\n' "$j"
}

# --- what counts as OUR shim: one guard, shared by --uninstall and by a Windows install ----------
# Remove a PATH shim ONLY when its content carries our marker. A hand-written ~/bin/adb or a
# hand-edited corral.bat belongs to the operator, not to us (the exact collision F2 warned about),
# and deleting it is data loss. Anything unrecognised is left on disk and named in the summary.
# The markers already shipped in the shims before this change, so a pre-change install is still
# removed; an unrecognised file is never treated as "ours anyway".
# Each marker is a string the shipped shim really carries, and scripts/test_install.sh pins every
# one against the shipped file: a shim edit that changed the string would otherwise stop the marker
# matching in silence and leave a stale shim on the operator's PATH.
#   ~/bin/adb         <- scripts/adb-wrapper (its own header line)
#   ~/bin/corral      <- scripts/corral      (its CORRAL_JAR default into ~/.corral)
#   ~/bin/corral-ui   <- scripts/corral-ui   (its CORRAL_UI_JAR default, same shape)
#   ~/bin/corral.bat  <- scripts/corral.bat  (the CLI's main class)
# The two launcher markers are deliberately NOT the bare main-class FQNs (`dev.corral.CorralCli`,
# `dev.corral.ui.CorralUiKt`): an operator's own launcher plausibly runs `dev.corral.CorralCli`,
# and now that this guard also runs on Windows — where it deletes during an INSTALL — a false
# positive is data loss, not a stray file. `${X_JAR:-$HOME/.corral/...}` is a string only our shim
# spells that way. corral.bat keys on its own header comment for the same reason: an earlier version
# claimed it had no other distinctive string and kept the FQN, which deleted an operator's own
# launcher on --uninstall.
MARKER_ADB='corral adb wrapper'
MARKER_CORRAL='CORRAL_JAR:-$HOME/.corral/corral-daemon-all.jar'
MARKER_CORRAL_UI='CORRAL_UI_JAR:-$HOME/.corral/corral-ui-all.jar'
MARKER_CORRAL_BAT='rem corral CLI shim'
MARKER_DAEMON_BAT='rem corral daemon launcher'
MARKER_UI_BAT='rem corral ui launcher'

# Name only what was actually removed: entries are appended as they happen, so a summary can never
# claim a file this install did not create (on Windows the POSIX shims and the unit do not exist; a
# hard-coded list there is exactly the lie row 15 set out to remove).
REMOVED=""
KEPT_SHIMS=""
KEPT_ADB_BACKUPS=""
KEPT_SKILL=""
KEPT_CLAUDE_LINK=""
KEPT_CLAUDE_LINK_WITH_SKILL=""
KEPT_SKILLS_DIR=""
KEPT_SKILLS_NOTE=""
LEFT_IN_PLACE=""
note_removed() { REMOVED="$REMOVED$1, "; }
# A device host's uninstall leaves the daemon host's files alone. Each kept file is named, so the
# summary never reads as if the device host removed something it did not own.
note_left_in_place() { LEFT_IN_PLACE="$LEFT_IN_PLACE$1"$'\n'; }
# Remove a file and record it ONLY once it is really gone. A removal that fails — a running daemon
# holds the jar open on Windows ("Device or resource busy"), or a permission refusal — is named under
# Left in place with the reason class, so the summary (and the coexistence note built from REMOVED)
# never claims a file that is still there. Callers guard existence; the path passed here exists.
remove_ours() { # remove_ours <path> <label>
  local path="$1" label="$2" err class
  err=$(rm -f "$path" 2>&1)
  if [ -e "$path" ] || [ -L "$path" ]; then
    case "$err" in
      *busy*|*"being used"*|*"in use"*) class="held open by a running process";;
      *"ermission denied"*|*"ccess is denied"*) class="permission denied";;
      *) class="removal failed";;
    esac
    note_left_in_place "Left in place (could not remove it — $class): $path"
    return 1
  fi
  note_removed "$label"
}
remove_shim() { # remove_shim <path> <marker> <label>
  [[ -e "$1" ]] || return 0
  if grep -qF "$2" "$1" 2>/dev/null; then
    remove_ours "$1" "$3"
  else
    KEPT_SHIMS="$KEPT_SHIMS $1"
  fi
}

# The agent skill ships in the bundle as skills/corral/SKILL.md; a source checkout keeps it at the
# repo root. A bundle copy wins when both exist (the bundle's install.sh is the one running).
resolve_skill() {
  if [[ -f "$SCRIPT_DIR/skills/corral/SKILL.md" ]]; then echo "$SCRIPT_DIR/skills/corral/SKILL.md"; return 0; fi
  if [[ -f "$REPO_ROOT/skills/corral/SKILL.md" ]]; then echo "$REPO_ROOT/skills/corral/SKILL.md"; return 0; fi
  return 1
}

# SKILL.md copies shipped before the .sha sidecar existed: pass 47 (a6f843e) and pass 48 (0b85570).
# A sidecar-less file matching one of these is ours, not an agent's edit. A later release that ships
# a skill without a sidecar must add its hash here too.
LEGACY_SKILL_SHA=(
  fcc57a4ee0147ab6ed8ae47fd42abed4185e33c41d16f21ac2bdec22dfbe2afd
  cd5c665edf9a69537f6517044d2c82718ad834a3102ed1f0a536c2ecc6070914
)
is_legacy_skill_hash() { # is_legacy_skill_hash <sha256>
  local sha="$1" known
  for known in "${LEGACY_SKILL_SHA[@]}"; do
    [[ "$sha" = "$known" ]] && return 0
  done
  return 1
}

# The value of <key> from an access/record-style file, tolerant grammar, empty when absent/blank.
access_value() { # access_value <file> <key>
  awk -v k="$2" '
    { line=$0; sub(/\r$/, "", line); sub(/#.*/, "", line)
      n=index(line, "="); if (n == 0) next
      key=substr(line,1,n-1); gsub(/^[ \t]+|[ \t]+$/, "", key)
      if (key != k) next
      v=substr(line,n+1); gsub(/^[ \t]+|[ \t]+$/, "", v)
      if (length(v) >= 2 && ((substr(v,1,1)=="\"" && substr(v,length(v),1)=="\"") ||
                             (substr(v,1,1)=="\047" && substr(v,length(v),1)=="\047"))) v=substr(v,2,length(v)-2)
      out=v }
    END { printf "%s", out }' "$1" 2>/dev/null || true
}

new_access_token() {
  if command -v openssl >/dev/null 2>&1; then
    openssl rand -base64 32 | tr -d '\r\n=' | tr '+/' '-_'
  else
    head -c 32 /dev/urandom | base64 | tr -d '\r\n=' | tr '+/' '-_'
  fi
}

# Put KEY=token in place of the last existing KEY= line (blank ones included), or append it when
# the file has none. Appending beside a blank KEY= line left the blank line and a duplicate; the
# replacement keeps one line per key and preserves every other line byte-for-byte.
set_access_key() { # set_access_key <file> <key> <token>
  local f="$1" key="$2" token="$3" tmp="$1.tmp.$$"
  ( umask 077; CORRAL_TOK="$token" awk -v key="$key" '
    function trim(s) { sub(/^[ \t\r]+/, "", s); sub(/[ \t\r]+$/, "", s); return s }
    {
      line=$0; sub(/\r$/, "", line); sub(/#.*/, "", line)
      n=index(line, "=")
      k=(n > 0) ? trim(substr(line, 1, n - 1)) : ""
      if (k == key) last = NR
      lines[NR] = $0
    }
    END {
      tok = ENVIRON["CORRAL_TOK"]
      for (i = 1; i <= NR; i++) {
        if (i == last) print key "=" tok
        else print lines[i]
      }
      if (last == 0) print key "=" tok
    }' "$f" > "$tmp" ) || { rm -f "$tmp"; return 1; }
  chmod 600 "$tmp" 2>/dev/null || true
  mv -f "$tmp" "$f" || { rm -f "$tmp"; return 1; }
  chmod 600 "$f" 2>/dev/null || true
}

# Fill missing/blank tokens for both roles; return non-zero only when a write failed. A supplied
# row-110 rule token fills a missing rule line (existing lines are never rewritten); a supplied
# monitor token is never passed here (monitor tokens are never persisted).
ensure_access_file() {
  local key token existing
  mkdir -p "$(dirname "$ACCESS_FILE")" 2>/dev/null || return 1
  if [[ ! -f "$ACCESS_FILE" ]]; then
    ( umask 077; : > "$ACCESS_FILE" ) || return 1
  fi
  chmod 600 "$ACCESS_FILE" 2>/dev/null || true
  for key in CORRAL_RULE_TOKEN CORRAL_MONITOR_TOKEN; do
    existing=$(access_value "$ACCESS_FILE" "$key")
    if [[ -z "$existing" ]]; then
      if [[ "$key" == CORRAL_RULE_TOKEN && -n "${PRESET_RULE_TOKEN:-}" ]]; then
        token=$PRESET_RULE_TOKEN
      else
        token=$(new_access_token)
      fi
      [[ -n "$token" ]] || return 1
      set_access_key "$ACCESS_FILE" "$key" "$token" || return 1
    elif [[ "$key" == CORRAL_RULE_TOKEN && -n "${PRESET_RULE_TOKEN:-}" && "$existing" != "$PRESET_RULE_TOKEN" ]]; then
      echo "Access file: ~/.config/corral/access already has CORRAL_RULE_TOKEN; left it unchanged (the supplied token was not applied)"
    fi
  done
  chmod 600 "$ACCESS_FILE" 2>/dev/null || true
  return 0
}

# The agent profile's rule token: the supplied row-110 preset value (flag/answers, validated) or
# the legacy interactive-prompt value (CORRAL_INSTALL_RULE_TOKEN, shape-checked here). An agent
# NEVER mints a token: with nothing supplied it writes nothing (no access file is created) and the
# summary tells the operator to copy the daemon host's token. An explicitly supplied token is
# written 0600: it fills an absent/blank line, is a no-op when it matches, and REPLACES a different
# stored line — the operator asked for that value and the agent runs no daemon whose token it
# could clobber (review 61). The token never lands in a rc file or the record; a monitor token is
# never written here.
write_agent_rule_token() {
  local token="${PRESET_RULE_TOKEN:-${CORRAL_INSTALL_RULE_TOKEN:-}}"
  [[ -n "$token" ]] || return 0
  # The legacy env/prompt channel gets the same strict 43-char base64url shape check as the preset
  # flags/answers file: a truncated paste must fail loudly (non-zero) and never replace a working
  # stored token. Review 61 follow-up.
  if ! valid_token_shape "$token"; then
    echo "ERROR: the supplied CORRAL_RULE_TOKEN (CORRAL_INSTALL_RULE_TOKEN / interactive prompt) is not a 43-character base64url token; refusing to write it." >&2
    return 1
  fi
  local file="$ACCESS_FILE" existing
  existing=$(access_value "$file" CORRAL_RULE_TOKEN)
  if [[ -n "$existing" ]]; then
    if [[ "$existing" == "$token" ]]; then
      echo "Access file: ~/.config/corral/access already has the supplied CORRAL_RULE_TOKEN; left unchanged"
      return 0
    fi
    if ! set_access_key "$file" CORRAL_RULE_TOKEN "$token"; then
      echo "ERROR: cannot replace CORRAL_RULE_TOKEN in $file." >&2
      return 1
    fi
    chmod 600 "$file" 2>/dev/null || true
    echo "Access file: ~/.config/corral/access (0600, CORRAL_RULE_TOKEN replaced with the supplied token)"
    return 0
  fi
  mkdir -p "$(dirname "$file")" 2>/dev/null || {
    echo "ERROR: cannot create the directory for $file; the rule token was NOT written." >&2
    return 1
  }
  if [[ ! -f "$file" ]]; then
    ( umask 077; : > "$file" ) || {
      echo "ERROR: cannot create $file; the rule token was NOT written." >&2
      return 1
    }
  fi
  chmod 600 "$file" 2>/dev/null || true
  if ! set_access_key "$file" CORRAL_RULE_TOKEN "$token"; then
    echo "ERROR: cannot write CORRAL_RULE_TOKEN to $file." >&2
    return 1
  fi
  chmod 600 "$file" 2>/dev/null || true
  echo "Access file: ~/.config/corral/access (0600, CORRAL_RULE_TOKEN written)"
}

# The agent skill: ~/.agents/skills is created when the host has none. The earlier guard treated an
# existing ~/.agents/skills as the host declaring an agent harness and installed nothing otherwise —
# which meant a clean machine, the launch's new user, got no skill from the one-command install at
# all. The owner reversed that: a fresh host must get the skill, so the tree is created here and
# ~/.claude/skills/corral is linked at it (Claude Code reads that path, not ~/.agents/skills; the
# uninstall removes the link only while it resolves into our skill, so an edited copy keeps it).
# The file is replaced atomically like the shims so a running agent reads a whole file. Record the
# shipped copy's hash beside it, the same way the icon records $ICON.sha, so an uninstall after
# `corral update --apply` can tell "ours, unchanged" from "edited" (review 48 §4).
# Shared by the both profile (host path) and the agent profile (adopted row-108 answer).
install_agent_skill() {
  if ! SKILL_SRC=$(resolve_skill); then
    echo "ERROR: skills/corral/SKILL.md missing from the bundle; the agent skill was NOT installed." >&2
    exit 1
  fi
  SKILL_DIR="$TARGET_HOME/.agents/skills/corral"
  SKILL_DST="$SKILL_DIR/SKILL.md"
  mkdir -p "$SKILL_DIR" \
    || { echo "ERROR: cannot create $SKILL_DIR; the agent skill was NOT installed." >&2; exit 1; }
  new=$(sha256sum "$SKILL_SRC" | cut -d' ' -f1)
  # The icon's three branches, for the same reason (review 49 §4): ours and unchanged is refreshed;
  # anything already equal to this bundle is adopted by writing the sidecar (a legacy install, or a
  # file already up to date); anything else was edited by an agent and is not ours to overwrite.
  # A sidecar-less pass-47/48 copy is a fourth case: its known hash says it is ours, so refresh it.
  if [[ ! -f "$SKILL_DST" ]]; then
    replace_file "$SKILL_SRC" "$SKILL_DST" "the corral agent skill" \
      || { echo "ERROR: cannot install the agent skill at $SKILL_DST." >&2; exit 1; }
    printf '%s\n' "$new" > "$SKILL_DST.sha"
    echo "Installed the corral agent skill (~/.agents/skills/corral/SKILL.md; Claude Code reads ~/.claude/skills/corral/)"
  elif [[ -f "$SKILL_DST.sha" && "$(sha256sum "$SKILL_DST" 2>/dev/null | cut -d' ' -f1)" = "$(cat "$SKILL_DST.sha")" ]]; then
    replace_file "$SKILL_SRC" "$SKILL_DST" "the corral agent skill" \
      || { echo "ERROR: cannot refresh the agent skill at $SKILL_DST." >&2; exit 1; }
    printf '%s\n' "$new" > "$SKILL_DST.sha"
    echo "Refreshed the corral agent skill (~/.agents/skills/corral/SKILL.md; Claude Code reads ~/.claude/skills/corral/)"
  elif [[ ! -f "$SKILL_DST.sha" ]] && is_legacy_skill_hash "$(sha256sum "$SKILL_DST" 2>/dev/null | cut -d' ' -f1)"; then
    # A pass-47/48 install shipped no sidecar. Its bytes are still ours, so update them like the
    # sidecar branch instead of freezing the stale skill forever (review 50 §4).
    replace_file "$SKILL_SRC" "$SKILL_DST" "the corral agent skill" \
      || { echo "ERROR: cannot refresh the agent skill at $SKILL_DST." >&2; exit 1; }
    printf '%s\n' "$new" > "$SKILL_DST.sha"
    echo "Refreshed the corral agent skill (~/.agents/skills/corral/SKILL.md; Claude Code reads ~/.claude/skills/corral/)"
  elif [[ "$(sha256sum "$SKILL_DST" 2>/dev/null | cut -d' ' -f1)" = "$new" ]]; then
    printf '%s\n' "$new" > "$SKILL_DST.sha"
    echo "Adopted the corral agent skill (~/.agents/skills/corral/SKILL.md; already equal to the bundle's copy; Claude Code reads ~/.claude/skills/corral/)"
  else
    # An edited skill stops receiving updates until someone reconciles it — the same trade-off the
    # icon makes. Drop the sidecar rather than leave a hash that no longer describes the file; with
    # no sidecar, uninstall falls back to the byte comparison and still keeps the edit.
    rm -f "$SKILL_DST.sha"
    echo "Left alone (edited since install; delete it and re-run install.sh or corral update --apply to take updates again): $SKILL_DST"
  fi
  # Claude Code's directory (row 90). Ours only while it resolves into the skill dir: a real directory,
  # a file or a link into somewhere else belongs to the operator, is never replaced, and is named —
  # the same rule the uninstall applies when it decides what to remove.
  CLAUDE_SKILL="$TARGET_HOME/.claude/skills/corral"
  if [[ -L "$CLAUDE_SKILL" ]]; then
    link_to=$(readlink -f "$CLAUDE_SKILL" 2>/dev/null || true)
    skill_to=$(readlink -f "$SKILL_DIR" 2>/dev/null || true)
    if [[ -z "$link_to" || "$link_to" != "$skill_to" ]]; then
      echo "Left alone (not a symlink into ~/.agents/skills/corral): $CLAUDE_SKILL"
    fi
  elif [[ -e "$CLAUDE_SKILL" ]]; then
    echo "Left alone (not a symlink into ~/.agents/skills/corral): $CLAUDE_SKILL"
  else
    mkdir -p "$TARGET_HOME/.claude/skills" 2>/dev/null || true
    if make_dir_link "$SKILL_DIR" "$CLAUDE_SKILL"; then
      echo "Linked the corral agent skill for Claude Code (~/.claude/skills/corral -> ~/.agents/skills/corral)"
    else
      echo "Agent skill installed, but this host could not link ~/.claude/skills/corral to it; link it yourself:"
      echo "  ln -s ~/.agents/skills/corral ~/.claude/skills/corral   (or copy the directory, and refresh it after updates)"
    fi
  fi
}

# The console artifacts (jar + POSIX shim/launcher/icon, or the Windows .bat launcher). Shared by
# the both and monitor profiles.
install_console_ui() {
  if want_ui && [[ $IS_WINDOWS -eq 1 ]]; then
    # Row 36: a running console holds this jar open exactly as a running daemon holds the daemon
    # jar, so the refusal is RECORDED and the run continues to the gradle gate, the task and the
    # summary. The launcher below is generated against the stable jar path either way.
    if replace_file "$UI_JAR" "$CORRAL_HOME/corral-ui-all.jar" "corral-ui-all.jar"; then
      echo "Installed: corral-ui jar ($CORRAL_HOME/corral-ui-all.jar)"
    else
      UI_JAR_FAILED=1
      echo "       A running console on Windows keeps its jar open, so corral-ui-all.jar was NOT replaced." >&2
      echo "       This run CONTINUES: the Windows shims, the gradle gate and the Scheduled Task are still" >&2
      echo "       refreshed. Quit the Corral console and re-run install.sh to finish." >&2
    fi
    # Row 114: the Windows console launcher, the twin of ~/bin/corral-ui on POSIX, generated per
    # host because the paths are absolute. It runs the detected JDK by absolute path (a graphical
    # session's PATH may resolve another JDK or none) against the installed jar under the install
    # root through `start ""`, so cmd.exe closes immediately instead of waiting for the UI; %*
    # forwards arguments. `start` does not forward stdin (the monitor-token handoff pipes directly
    # into the pinned javaw binary in the summary), and it masks a missing/broken javaw (no console
    # error), which is why the launcher exits 0. The URL comes from the record and no token or URL
    # is baked in. Written like corral-daemon.bat: a cmd_unspellable path refuses the write, and
    # temp + cmp -s means an unchanged launcher is never rewritten (row 31), so a call in flight
    # keeps the file it started.
    WIN_UI_JAVA=$(win_path "$(windows_ui_java "$JAVA_BIN")")
    WIN_UI_JAR=$(win_path "$CORRAL_HOME/corral-ui-all.jar")
    UI_BAT="$BIN_DIR/corral-ui.bat"
    UI_LAUNCHER_STATE=""
    if cmd_unspellable "$WIN_UI_JAVA" || cmd_unspellable "$WIN_UI_JAR"; then
      UI_LAUNCHER_FAILED=1
      UI_LAUNCHER_STATE=unspellable
      echo "ERROR: corral-ui.bat was NOT written: a path it must contain has a \" or a %NAME% pair" >&2
      echo "       cmd.exe cannot spell, so no launcher was written against a path it would mangle." >&2
    else
      UI_BAT_TMP="$UI_BAT.tmp.$$"
      if {
        printf '@echo off\r\n'
        printf 'rem corral ui launcher\r\n'
        printf 'rem starts the Corral console with the JDK this install detected; re-run install.sh after a JDK move\r\n'
        printf 'rem start returns immediately and masks a bad javaw (no console error); exit /b 0 is intentional\r\n'
        printf 'setlocal\r\n'
        printf 'start "" "%s" -jar "%s" %%*\r\n' "$WIN_UI_JAVA" "$WIN_UI_JAR"
        printf 'exit /b 0\r\n'
      } > "$UI_BAT_TMP" 2>/dev/null; then
        if [ -f "$UI_BAT" ] && cmp -s "$UI_BAT_TMP" "$UI_BAT"; then
          rm -f "$UI_BAT_TMP"
          UI_LAUNCHER_STATE=unchanged
        elif [ -e "$UI_BAT" ]; then
          if cat "$UI_BAT_TMP" > "$UI_BAT" 2>/dev/null; then
            rm -f "$UI_BAT_TMP"
            UI_LAUNCHER_STATE=refreshed
          else
            rm -f "$UI_BAT_TMP"
            UI_LAUNCHER_FAILED=1
            UI_LAUNCHER_STATE=failed
          fi
        else
          if cat "$UI_BAT_TMP" > "$UI_BAT" 2>/dev/null; then
            rm -f "$UI_BAT_TMP"
            UI_LAUNCHER_STATE=installed
          else
            rm -f "$UI_BAT_TMP"
            UI_LAUNCHER_FAILED=1
            UI_LAUNCHER_STATE=failed
          fi
        fi
      else
        rm -f "$UI_BAT_TMP"
        UI_LAUNCHER_FAILED=1
        UI_LAUNCHER_STATE=failed
      fi
      case "$UI_LAUNCHER_STATE" in
        installed) echo "Installed: corral-ui.bat (~/bin/corral-ui.bat) — starts the console with the detected JDK";;
        refreshed) echo "Refreshed: corral-ui.bat (~/bin/corral-ui.bat) — the launcher's bytes changed";;
        unchanged) echo "Unchanged: corral-ui.bat (~/bin/corral-ui.bat) — already byte-identical, so NOT rewritten";;
        failed) echo "ERROR: corral-ui.bat could NOT be written to $UI_BAT; the previous launcher (if any) was left in place." >&2;;
      esac
    fi
  elif want_ui; then
    replace_file "$UI_JAR" "$CORRAL_HOME/corral-ui-all.jar" "corral-ui-all.jar" \
      || { echo "ERROR: cannot copy $UI_JAR to $CORRAL_HOME" >&2; exit 1; }
    # The app-grid launcher runs this script (see Exec below), so it must run the JDK verified here:
    # `java` from a graphical session's PATH is a different JDK or none. Substitute that absolute path
    # into the installed copy; scripts/corral-ui keeps @CORRAL_JAVA@ as the source-checkout fallback.
    JAVA_SED=${JAVA_BIN//\\/\\\\}; JAVA_SED=${JAVA_SED//&/\\&}; JAVA_SED=${JAVA_SED//#/\\#}
    UI_SHIM_TMP="$BIN_DIR/.corral-ui.new.$$"
    sed "s#@CORRAL_JAVA@#$JAVA_SED#g" "$SCRIPT_DIR/corral-ui" > "$UI_SHIM_TMP" \
      && replace_file "$UI_SHIM_TMP" "$BIN_DIR/corral-ui" "the corral-ui shim" 755
    ui_shim_rc=$?
    rm -f "$UI_SHIM_TMP"
    [ "$ui_shim_rc" -eq 0 ] || { echo "ERROR: cannot install $BIN_DIR/corral-ui" >&2; exit 1; }
    echo "Installed: corral-ui (~/bin/corral-ui, jar in ~/.corral)"
    # The launcher and its icon belong to the non-monitor profiles. A monitor box gets neither: the
    # launcher would carry no token and could never reach a token-mode daemon (review 62 S3), and
    # nothing uses the icon without it (review 63 P2). An upgrade from before review 62 may have
    # left the old tokenless launcher behind: remove it only when its Exec= names OUR corral-ui
    # (the path this installer wrote, or the ~/.local/bin pattern), never a foreign desktop file.
    DESKTOP_DIR="$TARGET_HOME/.local/share/applications"
    if [[ "$PROFILE" == monitor ]]; then
      STALE_DESKTOP="$DESKTOP_DIR/corral-ui.desktop"
      if [[ -f "$STALE_DESKTOP" ]]; then
        stale_exec=$(awk '/^Exec=/{ print substr($0, 6); exit }' "$STALE_DESKTOP" 2>/dev/null || true)
        stale_cmd=""
        if [[ "$stale_exec" == \"* ]]; then
          stale_rest=${stale_exec#\"}; stale_cmd=${stale_rest%%\"*}
        else
          stale_cmd=${stale_exec%% *}
        fi
        if [[ "$stale_cmd" == "$BIN_DIR/corral-ui" || "$stale_cmd" == "$TARGET_HOME/.local/bin/corral-ui" ]]; then
          rm -f "$STALE_DESKTOP"
          command -v update-desktop-database >/dev/null 2>&1 && update-desktop-database "$DESKTOP_DIR" >/dev/null 2>&1 || true
          echo "removed stale corral-ui.desktop ($STALE_DESKTOP: Exec= pointed at our corral-ui; monitor installs ship no app-grid launcher)"
        fi
      fi
      # An upgrade from before review 63 P2 may also have left the app-grid icon and its sidecar
      # behind. Delete both only while the icon is still ours — its hash still equals the .sha
      # sidecar, the same is-it-ours test the non-monitor branch uses for the icon; a user-replaced
      # icon (hash differs or sidecar missing) stays untouched. Review 64.
      STALE_ICON="$TARGET_HOME/.local/share/icons/corral.png"
      if [[ -f "$STALE_ICON" && -f "$STALE_ICON.sha" && "$(sha256sum "$STALE_ICON" | cut -d' ' -f1)" = "$(cat "$STALE_ICON.sha")" ]]; then
        rm -f "$STALE_ICON" "$STALE_ICON.sha"
        echo "removed stale corral.png icon ($STALE_ICON: hash matched its .sha sidecar; monitor installs ship no icon)"
      fi
    else
      # Launcher for the app grid/dock. Exec names our own absolute script — never `java`, or task
      # managers that group apps by executable name count every JVM on the host as Corral (0.1.7 §1);
      # absolute because the graphical session's PATH need not carry ~/bin. The script runs the JDK
      # detected above. Icon is the Corral mark: a hash sidecar lets us refresh it on upgrade while
      # never clobbering a user's own replacement.
      # Write the sidecar only when we installed/refreshed the icon, or when an existing icon already
      # equals the shipped one (adopting a pre-sidecar install) — never for an icon we left alone.
      ICON_DIR="$TARGET_HOME/.local/share/icons"
      mkdir -p "$ICON_DIR"
      ICON="$ICON_DIR/corral.png"
      new=$(sha256sum "$SCRIPT_DIR/corral.png" | cut -d' ' -f1)
      if [[ ! -f "$ICON" ]]; then
        cp "$SCRIPT_DIR/corral.png" "$ICON"; printf '%s\n' "$new" > "$ICON.sha"
      elif [[ -f "$ICON.sha" && "$(sha256sum "$ICON" | cut -d' ' -f1)" = "$(cat "$ICON.sha")" ]]; then
        cp "$SCRIPT_DIR/corral.png" "$ICON"; printf '%s\n' "$new" > "$ICON.sha"   # ours, refresh
      elif [[ "$(sha256sum "$ICON" | cut -d' ' -f1)" = "$new" ]]; then
        printf '%s\n' "$new" > "$ICON.sha"                                       # adopt a legacy icon already equal to the bundle's
      else
        :                                                                        # user-replaced: leave it, no sidecar
      fi
      mkdir -p "$DESKTOP_DIR"
      cat > "$DESKTOP_DIR/corral-ui.desktop" <<EOF
[Desktop Entry]
Type=Application
Name=Corral
Comment=Lease Android devices to coding agents — operator console
Exec="$BIN_DIR/corral-ui"
Icon=$TARGET_HOME/.local/share/icons/corral.png
Terminal=false
Categories=Development;
StartupWMClass=dev-corral-ui-CorralUiKt
EOF
      command -v update-desktop-database >/dev/null 2>&1 && update-desktop-database "$DESKTOP_DIR" >/dev/null 2>&1 || true
      echo "Installed: Corral launcher ($DESKTOP_DIR/corral-ui.desktop — pin it from the app grid)"
    fi
  fi
}

# --- one platform-service interface: POSIX systemd user unit vs Windows Scheduled Task ---------
# Only profile `both` (the device host) owns a daemon and therefore a service definition; `agent`
# and `monitor` never reach these functions. Install and uninstall both dispatch through
# service_plan, so each OS touches only its own artifacts: POSIX writes/enables/removes the
# systemd user unit and never calls schtasks; Windows writes the launcher, refreshes/removes the
# per-user CorralDaemon Scheduled Task and never touches a unit or calls systemctl (row 112,
# row 108 Decision 4). Names and bodies are internal to this one engine, not a second installer.
service_plan() {
  if [[ "$PROFILE" != "both" ]]; then
    printf 'none\n'
  elif [[ $IS_WINDOWS -eq 1 ]]; then
    printf 'windows-task\n'
  else
    printf 'posix-unit\n'
  fi
}

# Connector definition per OS (row 112; row 86 decisions 5/8). TCP loopback 127.0.0.1 is always
# the base local listener. CORRAL_UDS_PATH in daemon.env is an optional POSIX-only additive
# listener; the installer never writes it itself and never emits a UDS connector on Windows. A
# Windows daemon.env carrying CORRAL_UDS_PATH gets a named warning here and the daemon ignores it,
# falling back to loopback TCP (matching resolveListenerPlan). Warning only; nothing is printed for
# the POSIX default.
connector_plan() {
  local uds=""
  if [[ -f "$TARGET_HOME/.config/corral/daemon.env" ]]; then
    uds=$(access_value "$TARGET_HOME/.config/corral/daemon.env" "CORRAL_UDS_PATH")
  fi
  if [[ $IS_WINDOWS -eq 1 && -n "$uds" ]]; then
    echo "WARNING: CORRAL_UDS_PATH is set in ~/.config/corral/daemon.env ($uds), but the Unix-socket listener is POSIX-only; Windows ignores it and falls back to the TCP loopback listener (127.0.0.1)." >&2
  fi
}

# Row 86 credential step shared by both service paths: the 0600 access file is created/filled
# (both tokens; existing token lines are never overwritten) and the CORRAL_REMOTE_ENABLE tripwire
# is checked BEFORE service_install writes or activates any service definition. No token is ever
# passed into the unit, launcher, task, daemon.env or process environment.
service_ensure_credentials() {
ACCESS_FAILED=0
ensure_access_file || ACCESS_FAILED=1
if [[ $ACCESS_FAILED -eq 1 ]]; then
  echo "ERROR: cannot create/update $ACCESS_FILE — the daemon will run legacy-local (no tokens)." >&2
  echo "       Remote access cannot be enabled without it; fix the permissions and re-run." >&2
else
  echo "Access file: ~/.config/corral/access (0600, rule + monitor tokens; mint/rotate with 'corral access token')"
  if [[ $ACCESS_EXISTED_BEFORE -eq 0 && $PREVIOUS_INSTALL -eq 1 ]]; then
    echo
    echo "==> NOTICE: this upgrade created ~/.config/corral/access — token mode is now ON"
    echo "    Device hosts need the rule token (CORRAL_RULE_TOKEN); remote consoles need the monitor token (CORRAL_MONITOR_TOKEN)."
    echo
  fi
fi
# Never emit a remote-listen setup without the credential file it refuses to start without.
REMOTE_RAW=$(access_value "$TARGET_HOME/.config/corral/daemon.env" "CORRAL_REMOTE_ENABLE")
case "${REMOTE_RAW,,}" in
  1|true|on|yes)
    if [[ $ACCESS_FAILED -eq 1 ]] ||
       [[ -z "$(access_value "$ACCESS_FILE" CORRAL_RULE_TOKEN)" ]] ||
       [[ -z "$(access_value "$ACCESS_FILE" CORRAL_MONITOR_TOKEN)" ]]; then
      echo "ERROR: CORRAL_REMOTE_ENABLE is set in daemon.env but the access file has no usable tokens." >&2
      echo "       The remote listener refuses to start in that state (never bind without tokens)." >&2
      exit 1
    fi
    ;;
esac
}

service_install() {
  case "$(service_plan)" in
    posix-unit) service_install_posix ;;
    windows-task) service_install_windows ;;
    *) : ;;
  esac
}

service_install_posix() {
# Carry an existing observer line verbatim — including an emptied value (observers off); seed
# corral-ui only when the line is truly absent and the UI installs.
OBS_LINE=""
if grep -q '^Environment=CORRAL_SCREENSHOT_OBSERVERS=' "$UNIT_DIR/corral.service" 2>/dev/null; then
  existing_obs=$(grep -h '^Environment=CORRAL_SCREENSHOT_OBSERVERS=' "$UNIT_DIR/corral.service" | head -1 | cut -d= -f3-)
  OBS_LINE="Environment=CORRAL_SCREENSHOT_OBSERVERS=$existing_obs"
elif want_ui; then
  OBS_LINE="Environment=CORRAL_SCREENSHOT_OBSERVERS=corral-ui"
  echo "Seeded CORRAL_SCREENSHOT_OBSERVERS=corral-ui in the daemon unit (edit freely; absent-only seeding)"
fi

# Generate the per-host unit from the committed template, keeping the tuned JVM flags.
# A8 F3: the unit used to bake in the ONE absolute JDK path detected here, so changing the SDKMAN!
# default or upgrading that JDK left `systemctl --user start corral` broken until a reinstall. It now
# carries a PATH it sets itself and runs `env java` through it:
#   the verified JDK's dir first (the java this install checked is 17+, so today's behaviour holds),
#   then SDKMAN!'s `current` (a stable symlink a default change or upgrade re-points; it is what the
#   daemon falls back to when the versioned dir is gone),
#   then ~/bin (the shims) and the system dirs.
# This is the approach that works under systemd's minimal environment: a user manager's default PATH
# has neither ~/.sdkman nor ~/bin, so an explicit Environment=PATH= is the only thing `env` can search
# — and `env` itself is the one executable resolved before that PATH applies, which is why it is
# named absolutely.
ENV_BIN=$(command -v env 2>/dev/null || true)
[[ -n "$ENV_BIN" ]] || ENV_BIN=/usr/bin/env
JAVA_DIR=$(dirname "$JAVA_BIN")
UNIT_PATH="$JAVA_DIR"
SDKMAN_JAVA_DIR="$TARGET_HOME/.sdkman/candidates/java/current/bin"
[[ "$SDKMAN_JAVA_DIR" = "$JAVA_DIR" ]] || UNIT_PATH="$UNIT_PATH:$SDKMAN_JAVA_DIR"
UNIT_PATH="$UNIT_PATH:$BIN_DIR:/usr/local/bin:/usr/bin:/bin"
if [[ -n "$ADB" ]]; then
  sed -e "s#@CORRAL_PATH@#$UNIT_PATH#" \
      -e "s#@CORRAL_ENV@#$ENV_BIN#" \
      -e "s#Environment=CORRAL_ADB=%h/Android/Sdk/platform-tools/adb#Environment=CORRAL_ADB=$ADB#" \
      "$SCRIPT_DIR/corral.service" > "$UNIT_DIR/corral.service"
else
  sed -e "s#@CORRAL_PATH@#$UNIT_PATH#" \
      -e "s#@CORRAL_ENV@#$ENV_BIN#" \
      -e "/^Environment=CORRAL_ADB=/d" \
      "$SCRIPT_DIR/corral.service" > "$UNIT_DIR/corral.service"
fi
# Environment= belongs to [Service]; appending it after [Install] is silently ignored by systemd.
if [[ -n "$OBS_LINE" ]]; then
  awk -v line="$OBS_LINE" '/^\[Install\]/ { print line } { print }' \
    "$UNIT_DIR/corral.service" > "$UNIT_DIR/corral.service.tmp" \
    && mv "$UNIT_DIR/corral.service.tmp" "$UNIT_DIR/corral.service"
fi
}

# Activation is a separate step of the same service interface. service_install writes/registers the
# platform definition; POSIX activation (daemon-reload/enable/restart/status) runs after
# write_shell_exports so the no-preset output order stays f075453's (rc exports first, then the
# systemctl/manual-start/sandbox lines). Windows activates by creating/running the task in
# service_install_windows, so service_activate is a no-op there.
service_activate() {
  case "$(service_plan)" in
    posix-unit) service_activate_posix ;;
    *) : ;;
  esac
}

service_activate_posix() {
  if [[ $SANDBOX -eq 1 ]]; then
    echo "sandbox: skipping systemctl (--home $TARGET_HOME != \$HOME)"
  elif systemctl --user daemon-reload 2>/dev/null; then
    systemctl --user enable corral
    systemctl --user restart corral
    systemctl --user status corral --no-pager
  else
    echo "No systemd user session here — start the daemon manually:"
    echo "  $JAVA_BIN -Xms24m -Xmx64m -XX:+UseSerialGC -XX:MaxMetaspaceSize=64m -XX:ReservedCodeCacheSize=64m -XX:TieredStopAtLevel=1 --enable-native-access=ALL-UNNAMED -jar $CORRAL_HOME/corral-daemon-all.jar &"
  fi
}

service_install_windows() {
  DAEMON_FLAGS="-Xms24m -Xmx64m -XX:+UseSerialGC -XX:MaxMetaspaceSize=64m -XX:ReservedCodeCacheSize=64m -XX:TieredStopAtLevel=1 --enable-native-access=ALL-UNNAMED"
  WIN_JAVA=$(win_path "$JAVA_BIN")
  WIN_JAR=$(win_path "$CORRAL_HOME/corral-daemon-all.jar")
  WIN_DAEMON_LOG=$(win_path "$CORRAL_HOME/daemon.log")
  WIN_ADB=""
  if [[ -n "$ADB" ]]; then WIN_ADB=$(win_path "$ADB"); fi
  DAEMON_BAT="$BIN_DIR/corral-daemon.bat"
  LAUNCHER_OK=0
  LAUNCHER_UNSPELLABLE=0
  # A `"` or a %NAME% pair cannot be spelled in a .bat at all, so do not write a launcher that
  # silently runs a different path: the summary then says the task was not created.
  if ! cmd_unspellable "$WIN_JAR" && ! cmd_unspellable "$WIN_DAEMON_LOG" && { [[ -z "$WIN_ADB" ]] || ! cmd_unspellable "$WIN_ADB"; }; then
    DAEMON_BAT_TMP="$DAEMON_BAT.tmp.$$"
    if {
      printf '@echo off\r\n'
      printf 'rem corral daemon launcher: started by the CorralDaemon Scheduled Task\r\n'
      printf 'rem java lookup mirrors corral.bat: CORRAL_JAVA, then %%JAVA_HOME%%\\bin\\java.exe, then PATH.\r\n'
      printf 'setlocal\r\n'
      printf 'set "JAVA=%%CORRAL_JAVA%%"\r\n'
      printf 'if not defined JAVA if defined JAVA_HOME if exist "%%JAVA_HOME%%\\bin\\java.exe" set "JAVA=%%JAVA_HOME%%\\bin\\java.exe"\r\n'
      printf 'if not defined JAVA for %%%%d in ("%%PATH:;=" "%%") do if not defined JAVA call :find_java "%%%%~d"\r\n'
      printf 'if not defined JAVA (\r\n'
      printf '  echo corral: java not found ^(set CORRAL_JAVA or JAVA_HOME, or put java on PATH^) - failing closed\r\n'
      printf '  exit /b 1\r\n'
      printf ')\r\n'
      if [[ -n "$WIN_ADB" ]]; then printf 'set "CORRAL_ADB=%s"\r\n' "$WIN_ADB"; fi
      printf 'rem javaw.exe runs without a console window so an RDP disconnect does not kill the daemon; java.exe is the fallback.\r\n'
      printf 'set "JAVAW=%%JAVA:java.exe=javaw.exe%%"\r\n'
      printf 'if not exist "%%JAVAW%%" set "JAVAW=%%JAVA%%"\r\n'
      printf '"%%JAVAW%%" %s -jar "%s" >> "%s" 2>&1\r\n' "$DAEMON_FLAGS" "$WIN_JAR" "$WIN_DAEMON_LOG"
      printf 'exit /b %%errorlevel%%\r\n'
      printf '\r\n'
      printf ':find_java\r\n'
      printf 'rem %%~1 is one PATH entry (quotes stripped): skip empty, ".", and non-absolute entries.\r\n'
      printf 'set "e=%%~1"\r\n'
      printf 'if "%%e%%"=="" exit /b 0\r\n'
      printf 'if "%%e%%"=="." exit /b 0\r\n'
      printf 'set "abs="\r\n'
      printf 'if "%%e:~1,1%%"==":" if "%%e:~2,1%%"=="\\" set "abs=1"\r\n'
      printf 'if "%%e:~1,1%%"==":" if "%%e:~2,1%%"=="/" set "abs=1"\r\n'
      printf 'if "%%e:~0,2%%"=="\\\\" set "abs=1"\r\n'
      printf 'if not defined abs exit /b 0\r\n'
      printf "rem cmd's default PATHEXT order (.com;.exe;.bat;.cmd); first hit wins like PATH lookup.\r\n"
      printf 'for %%%%f in (com exe bat cmd) do if not defined JAVA if exist "%%~1\\java.%%%%f" set "JAVA=%%~1\\java.%%%%f"\r\n'
      printf 'exit /b 0\r\n'
    } > "$DAEMON_BAT_TMP" 2>/dev/null; then
      if [ -f "$DAEMON_BAT" ] && cmp -s "$DAEMON_BAT_TMP" "$DAEMON_BAT"; then
        rm -f "$DAEMON_BAT_TMP"
        LAUNCHER_OK=1
      elif cat "$DAEMON_BAT_TMP" > "$DAEMON_BAT" 2>/dev/null; then
        rm -f "$DAEMON_BAT_TMP"
        LAUNCHER_OK=1
      else
        rm -f "$DAEMON_BAT_TMP"
      fi
    else
      rm -f "$DAEMON_BAT_TMP"
    fi
  else
    LAUNCHER_UNSPELLABLE=1
  fi

  # /sc onlogon needs an elevated token; /sc once + /run works unelevated. Try the good case,
  # fall back to the one that works, and report which one actually happened.
  TASK_STATE=failed
  TASK_DENIED=0
  TASK_BOTH_DENIED=0
  TASK_REFRESHED=0
  TASK_ELEV=""
  TASK_READ=0
  TASK_STATUS=""
  TASK_UNTOUCHED=2   # 1 = verified unchanged, 0 = verified changed, 2 = no before-read to compare
  if [[ $LAUNCHER_OK -eq 1 ]]; then
    TASK_WIN_BAT=$(win_path "$DAEMON_BAT")
    TASK_ELEV="schtasks /create /tn CorralDaemon /tr \"$TASK_WIN_BAT\" /sc onlogon /rl LIMITED /f"
  fi
  # --home is a sandbox, and the POSIX branch skips systemctl for one; on Windows it must not
  # create, replace or delete the Scheduled Task either. This is not cosmetic: a task registered by
  # a non-elevated token is user-owned (the user SID keeps an inherited Full allow), so the create
  # SUCCEEDS there and silently repoints the live CorralDaemon at this sandbox's launcher.
  if [[ $SANDBOX -eq 1 ]]; then
    TASK_STATE=sandbox
  elif [[ $LAUNCHER_OK -eq 1 ]] && command -v schtasks >/dev/null 2>&1; then
    # "the existing task was left untouched" is a claim that needs a before and an after, not an
    # inference from the refusal; a medium-integrity token CAN read the task (verified on a real
    # box), so snapshot the fields a refused create could have changed.
    task_before_raw=$(schtasks_run /query /tn CorralDaemon /fo LIST /v 2>&1); before_rc=$?
    if task_ok "$before_rc" "$task_before_raw"; then task_before=$(task_fingerprint "$task_before_raw"); else task_before=""; fi
    task_xml=$(task_read_xml)
    task_csv=$(schtasks_run /query /fo CSV /nh 2>&1); task_csv_rc=$?
    # Ask whose task object this is before any /create /f. A task we cannot show to be ours is
    # left exactly as it was: no create (which would silently repoint the operator's live task at
    # this sandbox's launcher), no run, and no claim that this install's daemon was started. The
    # decision reads the XML action and the CSV name (neither is localized); the task_owner
    # comment above says why.
    case "$(task_owner "$before_rc" "$task_before_raw" "$task_xml" "$task_csv_rc" "$task_csv")" in
      foreign)
        TASK_STATE=foreign
        TASK_ACTION=$(task_resolved_action "$task_xml" "$task_before_raw")
        ;;
      unreadable)
        TASK_STATE=unreadable
        ;;
      *)
    task_out=$(schtasks_run /create /tn CorralDaemon /tr "$TASK_WIN_BAT" /sc onlogon /rl LIMITED /f 2>&1); task_rc=$?
    if task_ok "$task_rc" "$task_out"; then
      task_set_unlimited_runtime || true
      TASK_REFRESHED=1
      if [[ $JAR_FAILED -eq 1 ]]; then
        # The task is refreshed, but do NOT /run it: the daemon that would answer is already
        # running the old jar and holds the port, so the second JVM would only fail to bind.
        TASK_STATE=onlogon-norun-jar
      else
        TASK_STATE=onlogon-created
        run_out=$(schtasks_run /run /tn CorralDaemon 2>&1); run_rc=$?
        if task_ok "$run_rc" "$run_out"; then TASK_STATE=onlogon; fi
      fi
    elif printf '%s' "$task_out" | grep -qi 'access is denied'; then
      TASK_DENIED=1
      once_out=$(schtasks_run /create /tn CorralDaemon /tr "$TASK_WIN_BAT" /sc once /st 00:00 /rl LIMITED /f 2>&1); once_rc=$?
      if task_ok "$once_rc" "$once_out"; then
        task_set_unlimited_runtime || true
        TASK_REFRESHED=1
        if [[ $JAR_FAILED -eq 1 ]]; then
          TASK_STATE=once-norun-jar
        else
          TASK_STATE=once-norun
          run_out=$(schtasks_run /run /tn CorralDaemon 2>&1); run_rc=$?
          if task_ok "$run_rc" "$run_out"; then TASK_STATE=once; fi
        fi
      elif printf '%s' "$once_out" | grep -qi 'access is denied'; then
        # Say "both were refused" only when the fallback's own output says so too.
        TASK_BOTH_DENIED=1
      fi
      if [[ $TASK_STATE == failed ]]; then
        # Both creates failed. Read the task back before saying anything about it: a refusal
        # proves this session could not write, never that a task exists.
        task_after=$(schtasks_run /query /tn CorralDaemon /fo LIST /v 2>&1); after_rc=$?
        if task_ok "$after_rc" "$task_after"; then
          TASK_READ=1
          TASK_STATUS=$(printf '%s\n' "$task_after" | tr -d '\r' \
            | sed -n 's/^Status:[[:space:]]*//p' | head -1 | sed 's/[[:space:]]*$//')
          task_after=$(task_fingerprint "$task_after")
          if [[ -n "$task_before" ]]; then
            if [[ "$task_after" == "$task_before" ]]; then TASK_UNTOUCHED=1; else TASK_UNTOUCHED=0; fi
          fi
        fi
      fi
    fi
        ;;
    esac
  fi
}

service_remove() {
  case "$(service_plan)" in
    posix-unit) service_remove_posix ;;
    windows-task) service_remove_windows ;;
    *) : ;;
  esac
}

service_remove_posix() {
  if [[ $SANDBOX -eq 1 ]]; then
    echo "sandbox: skipping systemctl (--home $TARGET_HOME != \$HOME)"
  else
    systemctl --user disable --now corral 2>/dev/null || true
  fi
  if [[ -e "$UNIT_DIR/corral.service" ]]; then rm -f "$UNIT_DIR/corral.service"; note_removed "corral.service"; fi
  if [[ $SANDBOX -eq 0 ]]; then systemctl --user daemon-reload 2>/dev/null || true; fi
}

service_remove_windows() {
  if [[ $SANDBOX -eq 1 ]]; then
    echo "sandbox: skipping systemctl (--home $TARGET_HOME != \$HOME)"
  else
    echo "Windows: skipping systemctl (no systemd user session here)"
    # /end stops the task's cmd.exe wrapper, NOT the java.exe it launched: the daemon survives it
    # and keeps the API port and ~/.corral. PowerShell (wmic is gone from Windows 11) finds OUR java
    # by the daemon jar in its command line — never by port (configurable, and another process may
    # own it) and never all java.exe — and a stop is CLAIMED only after a re-query shows no
    # matching process remains. No match is success: there was nothing to stop.
    #
    # The match is confined to THIS install root, and that guard is the whole point of this block.
    # Matching the jar FILE NAME alone (what this did before) over-matches: on a box with one
    # Corral, a sandbox's "our daemon" and the operator's live CorralDaemon are the same process,
    # so `--home <sandbox> --uninstall` — and the shipped test suite, whose stub dirs mostly did
    # not carry a powershell.exe — killed the production daemon and then claimed "daemon stopped".
    # The Scheduled Task has been sandbox-guarded for the same reason (see the TASK_STATE=sandbox
    # branch below); note that SANDBOX=1 never even enters this branch (line above), but a sandbox
    # is usually spelled HOME=<sandbox> --home <sandbox>, which is SANDBOX=0 — so the containment
    # check is what actually protects it.
    #
    # Containment is decided on the JAR ARGUMENT, never on the whole command line. The query takes
    # the process's `-jar` operand (or, failing that, the token that names the daemon jar) and tests
    # THAT path, so a process which merely carries the root in a non-jar token — `-Dfoo=<root>`, a
    # classpath entry, a java.exe living under the root — while running its jar from elsewhere is
    # NOT ours. Two tiers are ours: the jar under $CORRAL_HOME (primary: the installed location),
    # and, as the fallback for a daemon started from a COPIED jar, a jar of that name anywhere under
    # $TARGET_HOME. A jar path that is not absolute (a relative `-jar`, a command line that only
    # mentions the name) is also left running: it cannot be SHOWN to be ours, and an uninstall never
    # kills on a guess. Any other match is named, never stopped.
    POWERSHELL=""
    for ps in powershell.exe powershell pwsh.exe pwsh; do
      if command -v "$ps" >/dev/null 2>&1; then POWERSHELL="$ps"; break; fi
    done
    DAEMON_JAR_NAME='corral-daemon-all.jar'
    # Both sides are compared separator-blind and case-insensitively (inside PowerShell): win_path
    # renders the MSYS root the way cmd.exe/PowerShell spell it (C:\...), the process command line
    # may carry either separator, and Windows paths are case-insensitive. The roots are rendered
    # only when there IS a PowerShell to ask, so the no-PowerShell path does not depend on
    # cygpath/tr for a value it never uses.
    DAEMON_ROOT=""
    DAEMON_CORRAL_ROOT=""
    # PIDs whose JAR ARGUMENT is under this install go to DAEMON_PIDS; a jar outside both roots goes
    # to DAEMON_OUTSIDE, and one that cannot be resolved to an absolute path goes to
    # DAEMON_UNRESOLVED — neither is ever stopped, both are named. DAEMON_QUERY_FAILED records that
    # the query itself failed, which is NOT the same as "nothing matched" and is never claimed as a
    # stop or a no-op.
    DAEMON_QUERY_FAILED=0
    DAEMON_PIDS=""
    DAEMON_OUTSIDE=""
    DAEMON_UNRESOLVED=""
    daemon_scan() {
      local raw tag pid
      if raw=$(CORRAL_DAEMON_JAR="$DAEMON_JAR_NAME" CORRAL_INSTALL_ROOT="$DAEMON_ROOT" \
        CORRAL_DAEMON_HOME="$DAEMON_CORRAL_ROOT" \
        "$POWERSHELL" -NoProfile -NonInteractive -Command \
        "\$jar = \$env:CORRAL_DAEMON_JAR.Replace('\','/'); \$root = \$env:CORRAL_INSTALL_ROOT.Replace('\','/').TrimEnd('/'); \$chome = \$env:CORRAL_DAEMON_HOME.Replace('\','/').TrimEnd('/'); if (\$root -eq '') { \$root = ':no-install-root:' }; if (\$chome -eq '') { \$chome = \$root + '/.corral' }; Get-CimInstance Win32_Process | Where-Object { \$_.Name -match '^javaw?\.exe\$' -and \$_.CommandLine -and \$_.CommandLine.Replace('\','/').IndexOf(\$jar, [StringComparison]::OrdinalIgnoreCase) -ge 0 } | ForEach-Object { \$cl = \$_.CommandLine.Replace('\','/'); \$jp = ''; \$m = [regex]::Match(\$cl, '(?i)(?:^|\s)-jar\s+(?:\"([^\"]+)\"|(\S+))'); if (\$m.Success) { if (\$m.Groups[1].Length -gt 0) { \$jp = \$m.Groups[1].Value } else { \$jp = \$m.Groups[2].Value } } else { foreach (\$t in (\$cl -split '\s+')) { \$u = \$t.Trim('\"'); if (\$u.EndsWith('/' + \$jar, [StringComparison]::OrdinalIgnoreCase)) { \$jp = \$u; break } } }; if (\$jp -ne '') { \$jp = \$jp.Replace('\','/').TrimEnd('\"') }; if (\$jp -eq '' -or -not (\$jp.StartsWith('/') -or \$jp -match '^[A-Za-z]:/')) { 'rel ' + \$_.ProcessId } elseif (\$jp.StartsWith(\$chome + '/', [StringComparison]::OrdinalIgnoreCase) -or \$jp.StartsWith(\$root + '/', [StringComparison]::OrdinalIgnoreCase)) { 'in ' + \$_.ProcessId } else { 'out ' + \$_.ProcessId } }" \
        2>/dev/null); then
        DAEMON_QUERY_FAILED=0
      else
        DAEMON_QUERY_FAILED=1; raw=""
      fi
      DAEMON_PIDS=""
      DAEMON_OUTSIDE=""
      DAEMON_UNRESOLVED=""
      while read -r tag pid; do
        case "$tag" in
          in)  [[ -n "$pid" ]] && DAEMON_PIDS="${DAEMON_PIDS:+$DAEMON_PIDS }$pid";;
          out) [[ -n "$pid" ]] && DAEMON_OUTSIDE="${DAEMON_OUTSIDE:+$DAEMON_OUTSIDE }$pid";;
          rel) [[ -n "$pid" ]] && DAEMON_UNRESOLVED="${DAEMON_UNRESOLVED:+$DAEMON_UNRESOLVED }$pid";;
        esac
      done <<EOF
$(printf '%s\n' "$raw" | tr -d '\r')
EOF
    }
    daemon_before=""
    daemon_left=""
    daemon_outside=""
    daemon_unresolved=""
    if [[ -n "$POWERSHELL" ]]; then
      DAEMON_ROOT=$(win_path "$TARGET_HOME" | tr '\\' '/'); DAEMON_ROOT="${DAEMON_ROOT%/}"
      DAEMON_CORRAL_ROOT=$(win_path "$CORRAL_HOME" | tr '\\' '/'); DAEMON_CORRAL_ROOT="${DAEMON_CORRAL_ROOT%/}"
      daemon_scan
      daemon_before=$DAEMON_PIDS; daemon_outside=$DAEMON_OUTSIDE; daemon_unresolved=$DAEMON_UNRESOLVED
      daemon_left=$daemon_before
    fi

    # Stop the running task BEFORE deleting it: deleting a task does not stop its process.
    # A task that is not running fails the /end and a box that never had the task fails the delete;
    # neither is worth failing on. The process stop runs regardless, because a previous uninstall
    # may have deleted the task and left the java child running — exactly what blocks ~/.corral.
    #
    # But first ASK WHOSE task it is. This branch is reached by a sandbox spelled the shipped way
    # (HOME=<sandbox> --home <sandbox>, SANDBOX=0), and on a box with one Corral the one CorralDaemon
    # task belongs to the operator's live install. A foreign task is not ended, not deleted and not
    # reported as removed; the unreadable case is treated the same way. Only a task we can show is
    # ours (or no task at all) goes through the /end + /delete below.
    TASK_BAT_PATH="$BIN_DIR/corral-daemon.bat"
    del_rc=1; del_out=""
    if command -v schtasks >/dev/null 2>&1; then
      task_q=$(schtasks_run /query /tn CorralDaemon /fo LIST /v 2>&1); task_q_rc=$?
      task_xml=$(task_read_xml)
      task_csv=$(schtasks_run /query /fo CSV /nh 2>&1); task_csv_rc=$?
      case "$(task_owner "$task_q_rc" "$task_q" "$task_xml" "$task_csv_rc" "$task_csv")" in
        foreign)
          TASK_ACTION=$(task_resolved_action "$task_xml" "$task_q")
          TASK_LEFT="the CorralDaemon Scheduled Task belongs to another install (Task To Run: $TASK_ACTION); it was not ended or deleted"
          ;;
        unreadable)
          TASK_LEFT="the CorralDaemon Scheduled Task could not be verified (its Task To Run could not be read); it was not ended or deleted"
          ;;
        *)
          schtasks_run /end /tn CorralDaemon >/dev/null 2>&1 || true
          del_out=$(schtasks_run /delete /tn CorralDaemon /f 2>&1); del_rc=$?
          ;;
      esac
    fi

    if [[ -n "$POWERSHELL" ]]; then
      daemon_ids=""
      for p in $daemon_before; do daemon_ids="${daemon_ids:+$daemon_ids,}$p"; done
      if [[ -n "$daemon_ids" ]]; then
        # The install root is passed to the STOP, not only to the query: the test stub refuses a
        # stop that arrives without it, so the guard the suite advertises is the one that actually
        # runs (a regression to an unscoped stop fails the suite instead of killing a daemon), and a
        # future PowerShell-side check has the value it needs.
        CORRAL_INSTALL_ROOT="$DAEMON_ROOT" \
          "$POWERSHELL" -NoProfile -NonInteractive -Command \
          "Stop-Process -Id $daemon_ids -Force -ErrorAction SilentlyContinue" 2>/dev/null
        # Stop-Process is not guaranteed synchronous; poll briefly before deciding what to claim.
        for _ in 1 2 3 4 5; do
          daemon_scan; daemon_left=$DAEMON_PIDS
          daemon_outside=$DAEMON_OUTSIDE; daemon_unresolved=$DAEMON_UNRESOLVED
          [[ $DAEMON_QUERY_FAILED -eq 0 && -z "$daemon_left" ]] && break
          sleep 0.2 2>/dev/null || true
        done
      fi
      if [[ $DAEMON_QUERY_FAILED -eq 1 ]]; then
        echo "WARNING: could not verify whether the corral daemon process is still running"
        echo "         (the PowerShell process query failed), so no stop is claimed."
      elif [[ -n "$daemon_left" ]]; then
        echo "WARNING: the corral daemon process could NOT be stopped (still running: PID $(echo $daemon_left));"
        echo "         it may still serve the API and keep ~/.corral from being removed."
      fi
      if [[ -n "$daemon_outside" ]]; then
        echo "NOTE: no daemon outside this install root was touched: PID $(echo $daemon_outside)"
        echo "      runs $DAEMON_JAR_NAME from a jar path outside both $CORRAL_HOME and $TARGET_HOME,"
        echo "      so it belongs to another install and was left running."
      fi
      if [[ -n "$daemon_unresolved" ]]; then
        echo "NOTE: left a daemon running whose jar could not be resolved: PID $(echo $daemon_unresolved)"
        echo "      its command line names $DAEMON_JAR_NAME but not as an absolute -jar path (a"
        echo "      relative jar, say), so it cannot be shown to belong to this install root."
      fi
    else
      echo "WARNING: PowerShell was not found, so the corral daemon process could not be identified;"
      echo "         if java.exe is still running the daemon jar it keeps ~/.corral from being removed."
    fi

    if task_ok "$del_rc" "$del_out"; then
      if [[ -z "$POWERSHELL" || $DAEMON_QUERY_FAILED -eq 1 || -n "$daemon_left" ]]; then
        note_removed "Scheduled Task CorralDaemon"
      elif [[ -n "$daemon_before" && -n "$daemon_outside$daemon_unresolved" ]]; then
        note_removed "Scheduled Task CorralDaemon (daemon stopped; another daemon process was left running: PID $(echo $daemon_outside $daemon_unresolved))"
      elif [[ -n "$daemon_before" ]]; then
        note_removed "Scheduled Task CorralDaemon (daemon stopped)"
      elif [[ -n "$daemon_outside" ]]; then
        note_removed "Scheduled Task CorralDaemon (no daemon in this install root; a daemon outside it was left untouched)"
      elif [[ -n "$daemon_unresolved" ]]; then
        note_removed "Scheduled Task CorralDaemon (no daemon in this install root; a daemon whose jar could not be resolved was left untouched)"
      else
        note_removed "Scheduled Task CorralDaemon (no daemon process was running)"
      fi
    fi
  fi
  remove_shim "$BIN_DIR/corral-daemon.bat" "$MARKER_DAEMON_BAT" '~/bin/corral-daemon.bat'
}

# Git Bash rewrites native-program arguments that start with `/` (e.g. `/v` and `/d` here) into
# paths. These two switches are the documented opt-out, the same guard schtasks_run uses.
reg_run() { MSYS2_ARG_CONV_EXCL='*' MSYS_NO_PATHCONV=1 reg.exe "$@"; }

# Remove the Windows app registration written by register_windows_app, but ONLY the pieces this
# install root can be shown to own: the Add/Remove Programs entry goes when its DisplayIcon equals
# this root's corral.ico or its UninstallString names this root's install.sh, and each Start Menu/
# desktop shortcut goes when its TargetPath is this root's bin\corral-ui.bat. Foreign or unreadable
# pieces are left in place and named; the Start Menu Corral folder is removed only while empty;
# companion tools are never touched. Called from all three --uninstall branches, so it lives before
# them and self-gates on Windows + non-sandbox + --uninstall: POSIX/sandbox uninstall output stays
# byte-identical. Failures are notes; this always returns 0 so an uninstall stays exit-0.
# Options: --keep-arp skips the Add/Remove Programs section and --keep-copies skips the ~/.corral
# copy cleanup; the monitor-coexist uninstall passes both to remove only owned shortcuts while
# leaving the host's ARP entry and registration copies in place. No arguments keeps the full
# unregistration behaviour used by the no-host and full uninstall paths.
unregister_windows_app() {
  [[ $IS_WINDOWS -eq 1 && $SANDBOX -eq 0 && ${UNINSTALL:-0} -eq 1 ]] || return 0
  local keep_arp=0 keep_copies=0 arg
  for arg in "$@"; do
    case "$arg" in
      --keep-arp) keep_arp=1;;
      --keep-copies) keep_copies=1;;
    esac
  done
  local key='HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\Corral'
  local home_w target_w ico_w install_w ui_target_w
  local out rc line v low icon_val uninst_val owned norm_ico norm_inst norm_uninst norm_want
  local ps ps_bin sm_read sm_rm sm_dir dk_read dk_rm dir_out t_norm

  if [[ $keep_arp -eq 0 ]]; then
    # --- Add/Remove Programs entry -------------------------------------------------------------
    if ! command -v reg.exe >/dev/null 2>&1; then
      note_left_in_place "Left in place (reg.exe not found, so the Add/Remove Programs entry could not be checked): $key"
    else
      # Capture stdout and stderr together: reg.exe reports a missing key with "unable to find"
      # (absent, silent) and a real failure (e.g. "Access is denied") differently, and an unreadable
      # entry must be left in place and NAMED rather than silently ignored.
      out=$(reg_run query "$key" 2>&1); rc=$?
      if [[ $rc -ne 0 ]]; then
        low="${out,,}"
        if [[ "$low" != *"unable to find"* ]]; then
          v="${out//$'\r'/}"
          v="${v//$'\n'/ }"
          v="${v#"${v%%[![:space:]]*}"}"
          v="${v%"${v##*[![:space:]]}"}"
          [[ -n "$v" ]] || v="reg.exe query failed (exit $rc)"
          note_left_in_place "Left in place (the Add/Remove Programs entry could not be read: $v): $key"
        fi
      elif [[ -n "$out" ]]; then
        home_w=$(win_path "$CORRAL_HOME")
        ico_w="$home_w\\corral.ico"
        install_w="$home_w\\install.sh"
        icon_val=""; uninst_val=""
        while IFS= read -r line; do
          line=${line%$'\r'}
          case "$line" in
            *DisplayIcon*)
              v="${line#*DisplayIcon}"
              case "$v" in *REG_EXPAND_SZ*) v="${v#*REG_EXPAND_SZ}";; *REG_SZ*) v="${v#*REG_SZ}";; esac
              v="${v#"${v%%[![:space:]]*}"}"
              v="${v%"${v##*[![:space:]]}"}"
              icon_val="$v";;
            *UninstallString*)
              v="${line#*UninstallString}"
              case "$v" in *REG_EXPAND_SZ*) v="${v#*REG_EXPAND_SZ}";; *REG_SZ*) v="${v#*REG_SZ}";; esac
              v="${v#"${v%%[![:space:]]*}"}"
              v="${v%"${v##*[![:space:]]}"}"
              uninst_val="$v";;
          esac
        done <<< "$out"
        # Separator-blind and case-insensitive (Windows paths), with pure bash parameter expansion so
        # a restricted PATH needs neither tr nor sed/awk for this check.
        norm_ico="${icon_val,,}"; norm_ico="${norm_ico//\\//}"
        norm_uninst="${uninst_val,,}"; norm_uninst="${norm_uninst//\\//}"
        norm_inst="$ico_w"; norm_inst="${norm_inst,,}"; norm_inst="${norm_inst//\\//}"
        norm_want="$install_w"; norm_want="${norm_want,,}"; norm_want="${norm_want//\\//}"
        owned=0
        if [[ -n "$norm_ico" && "$norm_ico" = "$norm_inst" ]]; then owned=1; fi
        if [[ -n "$norm_uninst" && "$norm_uninst" == *"$norm_want"* ]]; then owned=1; fi
        if [[ $owned -eq 1 ]]; then
          reg_run delete "$key" /f >/dev/null 2>&1
          rc=$?
          if [[ $rc -eq 0 ]]; then
            note_removed "the Add/Remove Programs entry (HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\Corral)"
          else
            note_left_in_place "Left in place (the Add/Remove Programs entry could not be removed): $key"
          fi
        else
          v="${icon_val:-$uninst_val}"
          [[ -n "$v" ]] || v="unknown owner"
          note_left_in_place "Left in place (the Add/Remove Programs entry belongs to another install: $v)"
        fi
      fi
      # A missing key ("unable to find") or an empty successful query: nothing is claimed and nothing
      # is deleted. Any other non-zero query is named under Left in place above.
    fi
  fi

  # --- Start Menu and desktop shortcuts ------------------------------------------------------
  ps_bin=""
  for ps in powershell.exe powershell pwsh.exe pwsh; do
    if command -v "$ps" >/dev/null 2>&1; then ps_bin="$ps"; break; fi
  done
  if [[ -z "$ps_bin" ]]; then
    note_left_in_place "Left in place (no PowerShell available, so the Start Menu and desktop shortcuts could not be checked): Corral.lnk"
  else
    target_w=$(win_path "$TARGET_HOME")
    ui_target_w="$target_w\\bin\\corral-ui.bat"
    t_norm="$ui_target_w"; t_norm="${t_norm,,}"; t_norm="${t_norm//\\//}"
    local ui_norm="$t_norm"
    sm_read="\$p = Join-Path ([Environment]::GetFolderPath('Programs')) 'Corral\\Corral.lnk'; if (Test-Path -LiteralPath \$p) { (New-Object -ComObject WScript.Shell).CreateShortcut(\$p).TargetPath } else { '' }"
    sm_rm="\$p = Join-Path ([Environment]::GetFolderPath('Programs')) 'Corral\\Corral.lnk'; if (Test-Path -LiteralPath \$p) { Remove-Item -LiteralPath \$p -Force -ErrorAction Stop }"
    sm_dir="\$d = Join-Path ([Environment]::GetFolderPath('Programs')) 'Corral'; if ((Test-Path -LiteralPath \$d) -and -not (Get-ChildItem -LiteralPath \$d -Force)) { Remove-Item -LiteralPath \$d -Force -ErrorAction Stop; 'RMDIR-OK' }"
    dk_read="\$p = Join-Path ([Environment]::GetFolderPath('Desktop')) 'Corral.lnk'; if (Test-Path -LiteralPath \$p) { (New-Object -ComObject WScript.Shell).CreateShortcut(\$p).TargetPath } else { '' }"
    dk_rm="\$p = Join-Path ([Environment]::GetFolderPath('Desktop')) 'Corral.lnk'; if (Test-Path -LiteralPath \$p) { Remove-Item -LiteralPath \$p -Force -ErrorAction Stop }"

    out=$("$ps_bin" -NoProfile -Command "$sm_read" 2>/dev/null); rc=$?
    if [[ $rc -ne 0 ]]; then
      note_left_in_place "Left in place (the Start Menu shortcut could not be read): Corral.lnk"
    elif [[ -n "$out" ]]; then
      out="${out%$'\r'}"
      t_norm="${out,,}"; t_norm="${t_norm//\\//}"
      if [[ "$t_norm" = "$ui_norm" ]]; then
        "$ps_bin" -NoProfile -Command "$sm_rm" >/dev/null 2>&1
        rc=$?
        if [[ $rc -eq 0 ]]; then
          note_removed "the Start Menu shortcut (Corral.lnk)"
          # The folder goes only when it is empty; PowerShell prints RMDIR-OK only when it really
          # removed the folder (exit 0), so an emptied-by-hand, non-empty or failed removal is never
          # claimed as removed.
          dir_out=$("$ps_bin" -NoProfile -Command "$sm_dir" 2>/dev/null); rc=$?
          if [[ $rc -eq 0 && "$dir_out" == *RMDIR-OK* ]]; then
            note_removed "the Start Menu Corral folder"
          fi
        else
          note_left_in_place "Left in place (the Start Menu shortcut could not be removed): Corral.lnk"
        fi
      else
        note_left_in_place "Left in place (the Start Menu shortcut points at another launcher: $out)"
      fi
    fi

    out=$("$ps_bin" -NoProfile -Command "$dk_read" 2>/dev/null); rc=$?
    if [[ $rc -ne 0 ]]; then
      note_left_in_place "Left in place (the desktop shortcut could not be read): Corral.lnk"
    elif [[ -n "$out" ]]; then
      out="${out%$'\r'}"
      t_norm="${out,,}"; t_norm="${t_norm//\\//}"
      if [[ "$t_norm" = "$ui_norm" ]]; then
        "$ps_bin" -NoProfile -Command "$dk_rm" >/dev/null 2>&1
        rc=$?
        if [[ $rc -eq 0 ]]; then
          note_removed "the desktop shortcut (Corral.lnk)"
        else
          note_left_in_place "Left in place (the desktop shortcut could not be removed): Corral.lnk"
        fi
      else
        note_left_in_place "Left in place (the desktop shortcut points at another launcher: $out)"
      fi
    fi
  fi

  # --- registration copies in ~/.corral ------------------------------------------------------
  # The main both-profile uninstall removes ~/.corral with rm -rf; only the profile-scoped uninstalls
  # (monitor and agent) need explicit cleanup of the two copies register_windows_app placed there.
  # Compare before removing so a user-replaced icon or edited script is left in place and named;
  # claim a removal only once the file is really gone (on Windows bash may hold install.sh open).
  if [[ $keep_copies -eq 0 && ( "$PROFILE" == monitor || $CLIENT_MODE -eq 1 ) ]]; then
    if [[ -e "$CORRAL_HOME/corral.ico" ]]; then
      if cmp -s "$ICON_SRC" "$CORRAL_HOME/corral.ico"; then
        rm -f "$CORRAL_HOME/corral.ico" 2>/dev/null
        if [[ ! -e "$CORRAL_HOME/corral.ico" ]]; then
          note_removed "~/.corral/corral.ico"
        else
          note_left_in_place "Left in place (could not remove the registration icon copy): $CORRAL_HOME/corral.ico"
        fi
      else
        note_left_in_place "Left in place (the icon in ~/.corral differs from the bundle's corral.ico): $CORRAL_HOME/corral.ico"
      fi
    fi
    if [[ -e "$CORRAL_HOME/install.sh" ]]; then
      if cmp -s "$SCRIPT_DIR/install.sh" "$CORRAL_HOME/install.sh"; then
        rm -f "$CORRAL_HOME/install.sh" 2>/dev/null
        if [[ ! -e "$CORRAL_HOME/install.sh" ]]; then
          note_removed "~/.corral/install.sh"
        else
          note_left_in_place "Left in place (could not remove the installed uninstaller; it may be the running script): $CORRAL_HOME/install.sh"
        fi
      else
        note_left_in_place "Left in place (the install.sh in ~/.corral differs from this bundle's install.sh): $CORRAL_HOME/install.sh"
      fi
    fi
  fi
  return 0
}
if [[ $UNINSTALL -eq 1 ]]; then
  # The monitor profile is console-only. Its uninstall removes only the console artifacts and the
  # console's own ui.conf; the daemon jar, unit/task, access file, gates and skill are never touched.
  if [[ $PROFILE == monitor ]]; then
    echo "==> Uninstalling the corral monitor from $TARGET_HOME"
    # Whether a host install coexists here is decided BEFORE any removals: a profile-scoped monitor
    # uninstall must not remove the host's Windows app registration. Same safe signals as the client
    # uninstall: the POSIX unit file and the host's daemon.env (the Windows-safe signal).
    MONITOR_HOST_COEXISTS=0
    [[ -e "$UNIT_DIR/corral.service" ]] && MONITOR_HOST_COEXISTS=1
    [[ -e "$TARGET_HOME/.config/corral/daemon.env" ]] && MONITOR_HOST_COEXISTS=1
    if [[ $IS_WINDOWS -eq 1 ]]; then
      remove_shim "$BIN_DIR/corral-ui" "$MARKER_CORRAL_UI" '~/bin/corral-ui'
      remove_shim "$BIN_DIR/corral-ui.bat" "$MARKER_UI_BAT" '~/bin/corral-ui.bat'
    else
      remove_shim "$BIN_DIR/corral-ui" "$MARKER_CORRAL_UI" '~/bin/corral-ui'
      if [[ -e "$TARGET_HOME/.local/share/applications/corral-ui.desktop" ]]; then
        remove_ours "$TARGET_HOME/.local/share/applications/corral-ui.desktop" "Corral launcher"
      fi
      ICON="$TARGET_HOME/.local/share/icons/corral.png"
      if [[ -f "$ICON.sha" && "$(sha256sum "$ICON" 2>/dev/null | cut -d' ' -f1)" = "$(cat "$ICON.sha")" ]]; then
        remove_ours "$ICON" "Corral icon"
      fi
      rm -f "$ICON.sha"
      command -v update-desktop-database >/dev/null 2>&1 \
        && update-desktop-database "$TARGET_HOME/.local/share/applications" >/dev/null 2>&1 || true
    fi
    if [[ -e "$CORRAL_HOME/corral-ui-all.jar" ]]; then
      remove_ours "$CORRAL_HOME/corral-ui-all.jar" "~/.corral/corral-ui-all.jar"
    fi
    if [[ -e "$TARGET_HOME/.config/corral/ui.conf" ]]; then
      remove_ours "$TARGET_HOME/.config/corral/ui.conf" "~/.config/corral/ui.conf"
    fi
    if [[ $MONITOR_HOST_COEXISTS -eq 1 ]]; then
      if [[ $IS_WINDOWS -eq 1 ]]; then
        # The monitor launcher is removed below, so owned shortcuts must go; the coexisting host's
        # ARP entry and registration copies stay.
        unregister_windows_app --keep-arp --keep-copies
        note_left_in_place "Left in place (the Add/Remove Programs entry belongs to this host's daemon install): HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\Corral"
      fi
    else
      unregister_windows_app
    fi
    if [[ -n "$REMOVED" ]]; then
      echo "Removed: ${REMOVED%, }"
    else
      echo "Removed: nothing (no corral monitor install found here)"
    fi
    if [[ -n "$LEFT_IN_PLACE" ]]; then printf '%s' "$LEFT_IN_PLACE"; fi
    if [[ -n "$KEPT_SHIMS" ]]; then
      echo "Left alone (not installed by corral; unrecognised shim content):$KEPT_SHIMS"
    fi
    rmdir "$TARGET_HOME/.config/corral" 2>/dev/null || true
    exit 0
  fi
  # A device host's uninstall is the host uninstall narrowed to what the client install wrote. It
  # must never touch the daemon host's unit/Scheduled Task, rules, daemon.env or ~/.corral contents:
  # the two installs coexist, and the daemon's DB may live in the same ~/.corral.
  if [[ $CLIENT_MODE -eq 1 ]]; then
    echo "==> Uninstalling the corral device host from $TARGET_HOME"

    # Our PATH shims, and only ours: remove_shim leaves an unrecognised file in place and names it.
    if [[ $IS_WINDOWS -eq 1 ]]; then
      remove_shim "$BIN_DIR/corral.bat" "$MARKER_CORRAL_BAT" '~/bin/corral.bat'
      remove_shim "$BIN_DIR/adb-wrapper.bat" "$MARKER_ADB" '~/bin/adb-wrapper.bat'
    else
      remove_shim "$BIN_DIR/adb" "$MARKER_ADB" '~/bin/adb'
      remove_shim "$BIN_DIR/corral" "$MARKER_CORRAL" '~/bin/corral'
    fi

    # The SDK adb shim is POSIX-only. Restore it under the same rules the host uninstall uses: an
    # adb.real that is ours goes back, while any backup an earlier install had to park is the
    # operator's bytes and is only named. A restore that fails is named, not claimed.
    SDK_DIRS=("$TARGET_HOME/Android/Sdk/platform-tools")
    if [[ -z "$HOME_ARG" ]]; then SDK_DIRS+=("${ANDROID_HOME:-}/platform-tools" "${ANDROID_SDK_ROOT:-}/platform-tools"); fi
    SDK_RESTORED_DIRS=""
    for d in "${SDK_DIRS[@]}"; do
      if [[ -e "$d/adb.real" ]]; then
        rm -f "$d/adb"
        if mv "$d/adb.real" "$d/adb"; then
          echo "Restored SDK adb at $d/adb"
          SDK_RESTORED_DIRS="${SDK_RESTORED_DIRS:+$SDK_RESTORED_DIRS, }$d/adb"
        else
          note_left_in_place "Left in place (the SDK adb shim could not be restored; adb.real is still at $d/adb.real)"
        fi
      fi
      for b in "$d"/adb.real.corral-backup*; do
        if [[ -f "$b" ]]; then KEPT_ADB_BACKUPS="${KEPT_ADB_BACKUPS:+$KEPT_ADB_BACKUPS }$b"; fi
      done
    done

    # The gate files the client install writes.
    for f in "$TARGET_HOME/.gradle/init.d/corral-gate.gradle.kts" "$TARGET_HOME/.config/corral/gradle-tasks"; do
      if [[ -e "$f" ]]; then remove_ours "$f" "~/${f#"$TARGET_HOME"/}"; fi
    done

    # The record file names the one daemon this device host belongs to. Removing it is what makes a
    # later host install start from a clean record rather than inherit a stale URL.
    if [[ -e "$TARGET_HOME/.config/corral/url" ]]; then
      remove_ours "$TARGET_HOME/.config/corral/url" "~/.config/corral/url"
    fi

    # The CORRAL_URL / ADB_SERVER_SOCKET lines the client install appended. Anchor on the exact
    # prefix this installer writes (`export NAME="`) so an operator's own differently-spelled line
    # is left untouched; the PATH and CORRAL_REAL_ADB lines are shared with a host install and stay.
    for rc in "$TARGET_HOME/.bashrc" "$TARGET_HOME/.zshrc"; do
      [[ -f "$rc" ]] || continue
      grep -qE '^export (CORRAL_URL|ADB_SERVER_SOCKET)="' "$rc" 2>/dev/null || continue
      rc_tmp="$rc.corral-uninstall.$$"
      if grep -vE '^export (CORRAL_URL|ADB_SERVER_SOCKET)="' "$rc" > "$rc_tmp" && mv -f "$rc_tmp" "$rc"; then
        note_removed "the CORRAL_URL/ADB_SERVER_SOCKET exports in $rc"
      else
        rm -f "$rc_tmp"
        note_left_in_place "Left in place (could not rewrite the CORRAL_URL/ADB_SERVER_SOCKET exports): $rc"
      fi
    done

    # The agent skill, sidecar and Claude Code link the agent install laid down (adopted row-108
    # answer). They are ours only under the same ownership checks the host uninstall uses: an
    # agent's edit is kept and named, the link goes only while it resolves into our skill, and the
    # shared ~/.agents/skills and ~/.agents directories are only ever rmdir'd when empty. This is
    # the agent profile's own artifact, so it goes beside the shared shims/gate even when a host
    # install coexists; daemon/console artifacts (below) are still never touched.
    CLAUDE_SKILL="$TARGET_HOME/.claude/skills/corral"
    CLAUDE_LINK_OURS=0
    if [[ -L "$CLAUDE_SKILL" ]]; then
      link_to=$(readlink -f "$CLAUDE_SKILL" 2>/dev/null || true)
      skill_to=$(readlink -f "$TARGET_HOME/.agents/skills/corral" 2>/dev/null || true)
      if [[ -n "$link_to" && -n "$skill_to" && "$link_to" = "$skill_to" ]]; then
        CLAUDE_LINK_OURS=1
      else
        KEPT_CLAUDE_LINK="$CLAUDE_SKILL"
      fi
    elif [[ -e "$CLAUDE_SKILL" ]]; then
      KEPT_CLAUDE_LINK="$CLAUDE_SKILL"
    fi
    SKILL_DST="$TARGET_HOME/.agents/skills/corral/SKILL.md"
    SKILL_KEPT=0
    if [[ -e "$SKILL_DST" ]]; then
      if [[ -f "$SKILL_DST.sha" && "$(sha256sum "$SKILL_DST" 2>/dev/null | cut -d' ' -f1)" = "$(cat "$SKILL_DST.sha")" ]]; then
        rm -f "$SKILL_DST" "$SKILL_DST.sha"
        rmdir "$TARGET_HOME/.agents/skills/corral" 2>/dev/null || true
        note_removed "the corral agent skill (~/.agents/skills/corral/SKILL.md)"
      elif [[ ! -f "$SKILL_DST.sha" ]] && is_legacy_skill_hash "$(sha256sum "$SKILL_DST" 2>/dev/null | cut -d' ' -f1)"; then
        rm -f "$SKILL_DST"
        rmdir "$TARGET_HOME/.agents/skills/corral" 2>/dev/null || true
        note_removed "the corral agent skill (~/.agents/skills/corral/SKILL.md)"
      elif [[ ! -f "$SKILL_DST.sha" ]] && SKILL_SRC=$(resolve_skill) && cmp -s "$SKILL_SRC" "$SKILL_DST"; then
        rm -f "$SKILL_DST"
        rmdir "$TARGET_HOME/.agents/skills/corral" 2>/dev/null || true
        note_removed "the corral agent skill (~/.agents/skills/corral/SKILL.md)"
      else
        SKILL_KEPT=1
        KEPT_SKILL="$SKILL_DST"
      fi
    fi
    if [[ $CLAUDE_LINK_OURS -eq 1 ]]; then
      if [[ $SKILL_KEPT -eq 1 ]]; then
        KEPT_CLAUDE_LINK_WITH_SKILL="$CLAUDE_SKILL"
      elif rm -f "$CLAUDE_SKILL" 2>/dev/null && [[ ! -e "$CLAUDE_SKILL" && ! -L "$CLAUDE_SKILL" ]]; then
        note_removed "the Claude Code skill symlink (~/.claude/skills/corral)"
      else
        KEPT_CLAUDE_LINK="$CLAUDE_SKILL"
      fi
    fi
    AGENTS_SKILLS="$TARGET_HOME/.agents/skills"
    if [[ -d "$AGENTS_SKILLS" ]]; then
      skills_in=""
      for entry in "$AGENTS_SKILLS"/* "$AGENTS_SKILLS"/.[!.]*; do
        [[ -e "$entry" || -L "$entry" ]] || continue
        skills_in="${skills_in:+$skills_in }${entry##*/}"
      done
      if [[ -z "$skills_in" ]]; then
        rmdir "$AGENTS_SKILLS" 2>/dev/null
        if [[ ! -d "$AGENTS_SKILLS" ]]; then
          note_removed "~/.agents/skills"
          rmdir "$TARGET_HOME/.agents" 2>/dev/null || true
        else
          KEPT_SKILLS_DIR="$AGENTS_SKILLS"
          KEPT_SKILLS_NOTE="Left alone (~/.agents/skills could not be removed; it is empty now, delete it yourself if you want)"
        fi
      else
        KEPT_SKILLS_DIR="$AGENTS_SKILLS"
        KEPT_SKILLS_NOTE="Left alone (~/.agents/skills is not empty, still holding: $skills_in; only the corral skill was ours to remove)"
      fi
    fi

    # Whether a host install coexists here is decided BEFORE any removals: it also decides whether
    # the shared CLI/daemon jar may go. The unit file is the POSIX signal; daemon.env is the host
    # daemon's own config and the only safe Windows signal (a Scheduled Task is never queried by a
    # client uninstall).
    HOST_COEXISTS=0
    [[ -e "$UNIT_DIR/corral.service" ]] && HOST_COEXISTS=1
    [[ -e "$TARGET_HOME/.config/corral/daemon.env" ]] && HOST_COEXISTS=1

    # The CLI jar only. ~/.corral may also hold a host daemon's database, so it is never rm -rf'd;
    # an empty directory is removed by the rmdir at the end. A jar a running daemon holds open stays
    # and is named under Left in place — never claimed as removed (that was the battle-test defect).
    # Beside a host install the jar IS the daemon's jar (`java -jar %h/.corral/corral-daemon-all.jar`),
    # so it is kept even when no process holds it open — deleting it breaks the next daemon start.
    # The visible INCOMPLETE line below makes the partial completion legible to CI/callers, while
    # the exit code stays 0 like every other Left-in-place keep.
    JAR_LEFT=0
    if [[ -e "$CORRAL_HOME/corral-daemon-all.jar" ]]; then
      if [[ $HOST_COEXISTS -eq 1 ]]; then
        note_left_in_place "Left in place (the daemon on this host runs it): ~/.corral/corral-daemon-all.jar"
      elif ! remove_ours "$CORRAL_HOME/corral-daemon-all.jar" "~/.corral/corral-daemon-all.jar"; then
        JAR_LEFT=1
      fi
    fi

    # A device host never manages the daemon's service. The unit / Scheduled Task belong to the
    # daemon host, so they are left in place and named. No schtasks call: a client uninstall must
    # not touch (or even query) a task another install owns.
    if [[ -e "$UNIT_DIR/corral.service" ]]; then
      note_left_in_place "Left in place (the corral.service systemd unit belongs to this host's daemon, not the device host): $UNIT_DIR/corral.service"
    elif [[ $IS_WINDOWS -eq 1 ]]; then
      note_left_in_place "Left in place (a CorralDaemon Scheduled Task belongs to a daemon host; a device host neither creates nor removes one)"
    fi

    # The gate rules are user-editable. Keep them even when they still match the bundle; the byte
    # comparison only decides what the honest line says.
    RULES_FILE="$TARGET_HOME/.config/corral/rules"
    if [[ -e "$RULES_FILE" ]]; then
      if [[ -f "$SCRIPT_DIR/corral-rules" ]] && cmp -s "$SCRIPT_DIR/corral-rules" "$RULES_FILE"; then
        note_left_in_place "Left in place (the gate rules still match the shipped copy; edit or delete them as you like): $RULES_FILE"
      else
        note_left_in_place "Left in place (the gate rules were edited since install, so they are kept): $RULES_FILE"
      fi
    fi

    # daemon.env is the host daemon's config; a device host neither writes nor reads it.
    if [[ -e "$TARGET_HOME/.config/corral/daemon.env" ]]; then
      note_left_in_place "Left in place (daemon.env is the host daemon's config; a device host does not use it): $TARGET_HOME/.config/corral/daemon.env"
    fi

    if [[ $HOST_COEXISTS -eq 1 ]]; then
      if [[ $IS_WINDOWS -eq 1 ]]; then
        note_left_in_place "Left in place (the Add/Remove Programs entry belongs to this host's daemon install): HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\Corral"
      fi
    else
      unregister_windows_app
    fi

    # Build the coexistence note from what was ACTUALLY removed, so it cannot claim a piece that
    # stayed. The labels are the same ones note_removed recorded; a shim whose content is not ours is
    # in KEPT_SHIMS, never in REMOVED, so it is named as left rather than removed. Both platforms'
    # shim names are checked, so the sentence is true on a Windows device host too.
    NOTE_TAKEN=""; NOTE_ENTRY=""
    case "$REMOVED" in *'~/bin/adb,'*) NOTE_TAKEN="${NOTE_TAKEN:+$NOTE_TAKEN, }~/bin/adb (the adb wrapper)"; NOTE_ENTRY="${NOTE_ENTRY:+$NOTE_ENTRY and }adb";; esac
    case "$REMOVED" in *'~/bin/adb-wrapper.bat,'*) NOTE_TAKEN="${NOTE_TAKEN:+$NOTE_TAKEN, }~/bin/adb-wrapper.bat (the adb wrapper)"; NOTE_ENTRY="${NOTE_ENTRY:+$NOTE_ENTRY and }adb";; esac
    case "$REMOVED" in *'~/bin/corral,'*) NOTE_TAKEN="${NOTE_TAKEN:+$NOTE_TAKEN, }~/bin/corral"; NOTE_ENTRY="${NOTE_ENTRY:+$NOTE_ENTRY and }corral";; esac
    case "$REMOVED" in *'~/bin/corral.bat,'*) NOTE_TAKEN="${NOTE_TAKEN:+$NOTE_TAKEN, }~/bin/corral.bat"; NOTE_ENTRY="${NOTE_ENTRY:+$NOTE_ENTRY and }corral";; esac
    case "$REMOVED" in *'corral-gate.gradle.kts,'*|*'gradle-tasks,'*) NOTE_TAKEN="${NOTE_TAKEN:+$NOTE_TAKEN, }the gradle gate";; esac
    case "$REMOVED" in *'corral-daemon-all.jar,'*) NOTE_TAKEN="${NOTE_TAKEN:+$NOTE_TAKEN, }the CLI jar";; esac
    case "$REMOVED" in *'agent skill'*) NOTE_TAKEN="${NOTE_TAKEN:+$NOTE_TAKEN, }the corral agent skill";; esac

    if [[ -n "$REMOVED" ]]; then
      echo "Removed: ${REMOVED%, }"
    else
      echo "Removed: nothing (no corral device-host install found here)"
    fi
    # Honest coexistence: a host install shares the client pieces, so this line says which of them
    # this uninstall really took (and the SDK restore) while its daemon service was left untouched.
    if [[ $HOST_COEXISTS -eq 1 ]] && { [[ -n "$NOTE_TAKEN" ]] || [[ -n "$SDK_RESTORED_DIRS" ]]; }; then
      NOTE="Note: this host also runs a daemon, left untouched"
      [[ -n "$NOTE_TAKEN" ]] && NOTE="$NOTE; removed $NOTE_TAKEN"
      [[ -n "$SDK_RESTORED_DIRS" ]] && NOTE="$NOTE; restored the SDK adb shim from adb.real at $SDK_RESTORED_DIRS"
      if [[ -n "$NOTE_ENTRY" ]]; then
        if [[ "$NOTE_ENTRY" == *" and "* ]]; then
          NOTE="$NOTE, so its PATH-side $NOTE_ENTRY entry points are gone"
        else
          NOTE="$NOTE, so its PATH-side $NOTE_ENTRY entry point is gone"
        fi
      fi
      NOTE="$NOTE."
      [[ -n "$KEPT_SHIMS" ]] && NOTE="$NOTE A shim not installed by corral was left in place (named below)."
      echo "$NOTE"
    fi
    if [[ -n "$LEFT_IN_PLACE" ]]; then printf '%s' "$LEFT_IN_PLACE"; fi
    # A jar the running daemon held open: partial completion must be visible in the output even
    # though the exit code stays 0 (the same convention as rules/daemon.env left in place).
    if [[ $JAR_LEFT -eq 1 ]]; then
      echo "uninstall INCOMPLETE: the CLI jar could not be removed (see the Left-in-place line above)"
    fi
    if [[ -n "$KEPT_SHIMS" ]]; then
      echo "Left alone (not installed by corral; unrecognised shim content):$KEPT_SHIMS"
    fi
    if [[ -n "$KEPT_ADB_BACKUPS" ]]; then
      echo "Left alone (an adb.real an install had replaced, kept as a backup — your bytes, not Corral's to delete): $KEPT_ADB_BACKUPS"
    fi
    if [[ -n "$KEPT_SKILL" ]]; then
      echo "Left alone (edited since install, or its shipped copy is unavailable — not byte-identical): $KEPT_SKILL"
    fi
    if [[ -n "$KEPT_CLAUDE_LINK" ]]; then
      echo "Left alone (not a symlink into ~/.agents/skills/corral): $KEPT_CLAUDE_LINK"
    fi
    if [[ -n "$KEPT_CLAUDE_LINK_WITH_SKILL" ]]; then
      echo "Left alone (its skill was kept, so the link into it stays): $KEPT_CLAUDE_LINK_WITH_SKILL"
    fi
    if [[ -n "$KEPT_SKILLS_NOTE" ]]; then
      echo "$KEPT_SKILLS_NOTE: $KEPT_SKILLS_DIR"
    fi
    if [[ "$REMOVED" == *"~/bin/adb,"* ]]; then
      echo "Note: if ~/bin was the only place adb resolved from, restore the real adb onto PATH."
    fi
    rmdir "$TARGET_HOME/.gradle/init.d" "$TARGET_HOME/.config/corral" 2>/dev/null || true
    exit 0
  fi
  echo "==> Uninstalling corral"
  TASK_LEFT=""
  service_remove

  # remove_shim / note_removed / REMOVED / KEPT_SHIMS are defined above, next to the markers, so the
  # Windows install path uses the very same guard (see MARKER_*).
  # The .bat twins are what a Windows install writes, so they are checked only there. The POSIX
  # names are checked on BOTH platforms: a box upgraded from a pre-f4f2270 install still carries
  # the bash `corral`/`adb`/`corral-ui` the old installer put on its PATH (including the stray bash
  # `adb` F2 was about), and nothing else would ever remove them. The marker guard is the safety
  # property; the platform gate was only belt-and-braces, and it is what left them behind forever.
  if [[ $IS_WINDOWS -eq 1 ]]; then
    remove_shim "$BIN_DIR/corral.bat" "$MARKER_CORRAL_BAT" '~/bin/corral.bat'
    remove_shim "$BIN_DIR/adb-wrapper.bat" "$MARKER_ADB" '~/bin/adb-wrapper.bat'
    remove_shim "$BIN_DIR/corral-ui.bat" "$MARKER_UI_BAT" '~/bin/corral-ui.bat'
  fi
  remove_shim "$BIN_DIR/adb" "$MARKER_ADB" '~/bin/adb'
  remove_shim "$BIN_DIR/corral" "$MARKER_CORRAL" '~/bin/corral'
  remove_shim "$BIN_DIR/corral-ui" "$MARKER_CORRAL_UI" '~/bin/corral-ui'

  if [[ -e "$TARGET_HOME/.local/share/applications/corral-ui.desktop" ]]; then
    rm -f "$TARGET_HOME/.local/share/applications/corral-ui.desktop"; note_removed "Corral launcher"
  fi
  ICON="$TARGET_HOME/.local/share/icons/corral.png"
  if [[ -f "$ICON.sha" && "$(sha256sum "$ICON" 2>/dev/null | cut -d' ' -f1)" = "$(cat "$ICON.sha")" ]]; then
    rm -f "$ICON"; note_removed "Corral icon"
  fi
  rm -f "$ICON.sha"
  # Install creates ~/.claude/skills/corral as a link into ~/.agents/skills/corral. When the skill is
  # removed, remove that link with it, or it is left dangling; when the skill is kept (an
  # agent edited it), the link stays too and is named below, so the edit remains reachable from the
  # harness that reads it. Anything else at that path (a real directory, a file, a link into somewhere
  # else) is not ours to delete and is named. Tested BEFORE the target is removed, so "resolves into"
  # is a real resolution, not a guess at a path that no longer exists. `readlink -f` is the same tool
  # detect_java already relies on (review 49 §5b).
  CLAUDE_SKILL="$TARGET_HOME/.claude/skills/corral"
  CLAUDE_LINK_OURS=0
  if [[ -L "$CLAUDE_SKILL" ]]; then
    link_to=$(readlink -f "$CLAUDE_SKILL" 2>/dev/null || true)
    skill_to=$(readlink -f "$TARGET_HOME/.agents/skills/corral" 2>/dev/null || true)
    if [[ -n "$link_to" && -n "$skill_to" && "$link_to" = "$skill_to" ]]; then
      CLAUDE_LINK_OURS=1
    else
      KEPT_CLAUDE_LINK="$CLAUDE_SKILL"
    fi
  elif [[ -e "$CLAUDE_SKILL" ]]; then
    KEPT_CLAUDE_LINK="$CLAUDE_SKILL"
  fi
  # The agent skill is ours only while it still matches the hash recorded at install: an agent may
  # have edited it, and that edit is not ours to throw away. The recorded hash is what survives an
  # update — `corral update --apply` installs from the NEW bundle, so comparing against the bundle
  # running the uninstall would keep a skill nobody edited (review 48 §4). A skill from an older
  # installer has no `.sha`; fall back to the byte comparison, and keep the `.sha` of a kept skill.
  # ~/.agents/skills itself may hold other skills (row 90), so it is only ever rmdir'd, below.
  SKILL_DST="$TARGET_HOME/.agents/skills/corral/SKILL.md"
  SKILL_KEPT=0
  if [[ -e "$SKILL_DST" ]]; then
    if [[ -f "$SKILL_DST.sha" && "$(sha256sum "$SKILL_DST" 2>/dev/null | cut -d' ' -f1)" = "$(cat "$SKILL_DST.sha")" ]]; then
      rm -f "$SKILL_DST" "$SKILL_DST.sha"
      rmdir "$TARGET_HOME/.agents/skills/corral" 2>/dev/null || true
      note_removed "the corral agent skill (~/.agents/skills/corral/SKILL.md)"
    elif [[ ! -f "$SKILL_DST.sha" ]] && is_legacy_skill_hash "$(sha256sum "$SKILL_DST" 2>/dev/null | cut -d' ' -f1)"; then
      rm -f "$SKILL_DST"
      rmdir "$TARGET_HOME/.agents/skills/corral" 2>/dev/null || true
      note_removed "the corral agent skill (~/.agents/skills/corral/SKILL.md)"
    elif [[ ! -f "$SKILL_DST.sha" ]] && SKILL_SRC=$(resolve_skill) && cmp -s "$SKILL_SRC" "$SKILL_DST"; then
      rm -f "$SKILL_DST"
      rmdir "$TARGET_HOME/.agents/skills/corral" 2>/dev/null || true
      note_removed "the corral agent skill (~/.agents/skills/corral/SKILL.md)"
    else
      SKILL_KEPT=1
      KEPT_SKILL="$SKILL_DST"
    fi
  fi
  if [[ $CLAUDE_LINK_OURS -eq 1 ]]; then
    # The link's fate follows the skill's: an edited skill is not ours to throw away, and severing
    # it from the only harness that reads ~/.claude/skills would honour the letter of row 54 and
    # break its promise. Only a removed skill (or a dangling link with no skill at all) takes the
    # link with it; a kept skill keeps the link, named below (review 49 pass-49 follow-up).
    if [[ $SKILL_KEPT -eq 1 ]]; then
      KEPT_CLAUDE_LINK_WITH_SKILL="$CLAUDE_SKILL"
    elif rm -f "$CLAUDE_SKILL" 2>/dev/null && [[ ! -e "$CLAUDE_SKILL" && ! -L "$CLAUDE_SKILL" ]]; then
      note_removed "the Claude Code skill symlink (~/.claude/skills/corral)"
    else
      KEPT_CLAUDE_LINK="$CLAUDE_SKILL"
    fi
  fi
  # Row 90: install creates ~/.agents/skills when a host has none, so uninstall owes it the same
  # care as ~/bin. Emptiness is decided by bash alone (an uninstall must not depend on ls/tr being on
  # a restricted PATH — that is the minor-7 row's lesson), and the removal is CLAIMED only after the
  # directory is really gone: rmdir, never rm -rf, so a directory still holding anyone else's skill
  # (or a skill we kept) refuses, is left exactly as it is, and is named below with what it holds.
  AGENTS_SKILLS="$TARGET_HOME/.agents/skills"
  if [[ -d "$AGENTS_SKILLS" ]]; then
    skills_in=""
    for entry in "$AGENTS_SKILLS"/* "$AGENTS_SKILLS"/.[!.]*; do
      [[ -e "$entry" || -L "$entry" ]] || continue
      skills_in="${skills_in:+$skills_in }${entry##*/}"
    done
    if [[ -z "$skills_in" ]]; then
      rmdir "$AGENTS_SKILLS" 2>/dev/null
      if [[ ! -d "$AGENTS_SKILLS" ]]; then
        note_removed "~/.agents/skills"
        rmdir "$TARGET_HOME/.agents" 2>/dev/null || true
      else
        KEPT_SKILLS_DIR="$AGENTS_SKILLS"
        KEPT_SKILLS_NOTE="Left alone (~/.agents/skills could not be removed; it is empty now, delete it yourself if you want)"
      fi
    else
      KEPT_SKILLS_DIR="$AGENTS_SKILLS"
      KEPT_SKILLS_NOTE="Left alone (~/.agents/skills is not empty, still holding: $skills_in; only the corral skill was ours to remove)"
    fi
  fi
  if command -v update-desktop-database >/dev/null 2>&1; then
    update-desktop-database "$TARGET_HOME/.local/share/applications" >/dev/null 2>&1 || true
  fi
  for f in "$TARGET_HOME/.gradle/init.d/corral-gate.gradle" "$TARGET_HOME/.gradle/init.d/corral-gate.gradle.kts" \
           "$TARGET_HOME/.config/corral/gradle-tasks" "$TARGET_HOME/.config/corral/rules" \
           "$TARGET_HOME/.config/corral/daemon.env" "$TARGET_HOME/.config/corral/ui.conf"; do
    if [[ -e "$f" ]]; then rm -f "$f"; note_removed "~/${f#"$TARGET_HOME"/}"; fi
  done
  if [[ -e "$CORRAL_HOME" ]]; then
    # rm -rf fails on Windows while the daemon still holds the jar/DB. Only claim the removal when
    # the directory is really gone; otherwise name what survived and why (rm's own message).
    rm_err=$(rm -rf "$CORRAL_HOME" 2>&1)
    if [[ -e "$CORRAL_HOME" ]]; then
      left=$(ls -A "$CORRAL_HOME" 2>/dev/null | tr '\n' ' ')
      echo "WARNING: ~/.corral could NOT be removed${left:+ (still holds: ${left% })}"
      if [[ -n "$rm_err" ]]; then echo "         $rm_err"; fi
    else
      note_removed "~/.corral"
    fi
  fi

  # restore the SDK adb if it was shimmed (adb.real -> adb). Under --home only the sandbox's own
  # SDK is ours to restore; an ambient SDK belongs to the real install and must not be touched.
  SDK_DIRS=("$TARGET_HOME/Android/Sdk/platform-tools")
  if [[ -z "$HOME_ARG" ]]; then SDK_DIRS+=("${ANDROID_HOME:-}/platform-tools" "${ANDROID_SDK_ROOT:-}/platform-tools"); fi
  for d in "${SDK_DIRS[@]}"; do
    if [[ -e "$d/adb.real" ]]; then
      rm -f "$d/adb"
      mv "$d/adb.real" "$d/adb"
      echo "Restored SDK adb at $d/adb"
    fi
    # An adb.real the installer found already in place is parked as adb.real.corral-backup(.N)
    # rather than destroyed. It is the operator's binary, not ours, so it is never deleted or
    # restored over adb: it is left here and named below, so its bytes are not quietly lost.
    for b in "$d"/adb.real.corral-backup*; do
      if [[ -f "$b" ]]; then KEPT_ADB_BACKUPS="${KEPT_ADB_BACKUPS:+$KEPT_ADB_BACKUPS }$b"; fi
    done
  done

  unregister_windows_app

  if [[ -n "$REMOVED" ]]; then
    echo "Removed: ${REMOVED%, }"
  else
    echo "Removed: nothing (no corral install found here)"
  fi
  # Empty on every POSIX uninstall (nothing there uses note_left_in_place), so POSIX output stays
  # byte-identical; on Windows this prints the foreign/unreadable app-registration keeps named by
  # unregister_windows_app.
  if [[ -n "$LEFT_IN_PLACE" ]]; then printf '%s' "$LEFT_IN_PLACE"; fi
  if [[ -n "$TASK_LEFT" ]]; then
    echo "Left alone ($TASK_LEFT)"
  fi
  if [[ -n "$KEPT_SHIMS" ]]; then
    echo "Left alone (not installed by corral; unrecognised shim content):$KEPT_SHIMS"
  fi
  if [[ -n "$KEPT_ADB_BACKUPS" ]]; then
    echo "Left alone (an adb.real an install had replaced, kept as a backup — your bytes, not Corral's to delete): $KEPT_ADB_BACKUPS"
  fi
  if [[ -n "$KEPT_SKILL" ]]; then
    echo "Left alone (edited since install, or its shipped copy is unavailable — not byte-identical): $KEPT_SKILL"
  fi
  if [[ -n "$KEPT_CLAUDE_LINK" ]]; then
    echo "Left alone (not a symlink into ~/.agents/skills/corral): $KEPT_CLAUDE_LINK"
  fi
  if [[ -n "$KEPT_CLAUDE_LINK_WITH_SKILL" ]]; then
    echo "Left alone (its skill was kept, so the link into it stays): $KEPT_CLAUDE_LINK_WITH_SKILL"
  fi
  if [[ -n "$KEPT_SKILLS_NOTE" ]]; then
    echo "$KEPT_SKILLS_NOTE: $KEPT_SKILLS_DIR"
  fi
  if [[ "$REMOVED" == *"~/bin/adb,"* ]]; then
    echo "Note: if ~/bin was the only place adb resolved from, restore the real adb onto PATH."
  fi
  rmdir "$TARGET_HOME/.gradle/init.d" "$TARGET_HOME/.config/corral" 2>/dev/null || true
  exit 0
fi

detect_java() {
  local j=""
  if [[ -n "$JAVA_ARG" ]]; then j="$JAVA_ARG"
  elif [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/java" ]]; then j="$JAVA_HOME/bin/java"
  elif command -v java >/dev/null 2>&1; then j=$(command -v java)
  elif [[ -x "$TARGET_HOME/.sdkman/candidates/java/current/bin/java" ]]; then j="$TARGET_HOME/.sdkman/candidates/java/current/bin/java"
  else echo "ERROR: no Java 17+ found. Install JDK 17 or pass --java PATH." >&2; exit 1; fi
  j=$(readlink -f "$j" 2>/dev/null || echo "$j")
  local maj; maj=$("$j" -version 2>&1 | head -1 | sed -n 's/.*version "\([0-9]*\).*/\1/p')
  if [[ -z "$maj" || "$maj" -lt 17 ]]; then
    echo "ERROR: $j is not Java 17+ (got ${maj:-unknown}); pass --java PATH." >&2; exit 1
  fi
  echo "$j"
}

# The first real adb under <sdk-root>/platform-tools, trying the platform's own name first (see
# ADB_NAMES), or nothing. `adb.exe` is probed only on Windows.
find_sdk_adb() { # find_sdk_adb <sdk-root>
  local root="$1/platform-tools" n
  for n in "${ADB_NAMES[@]}"; do
    if [[ -x "$root/$n" ]]; then echo "$root/$n"; return 0; fi
  done
  return 1
}

detect_adb() {
  local cand
  if [[ -n "$ADB_ARG" ]]; then echo "$ADB_ARG"; return 0; fi
  # --home is a sandbox: install_sdk_shim overwrites the adb it resolves, so an adb outside
  # TARGET_HOME must never be used. Only an SDK inside the root is acceptable (explicit --adb
  # above is the operator opting in to a specific path).
  #
  # The standard Windows SDK lives at %LOCALAPPDATA%\Android\Sdk. It is spelled TARGET_HOME-relative
  # (`$TARGET_HOME/AppData/Local/Android/Sdk`) and deliberately never read from the LOCALAPPDATA
  # variable: for a normal Windows install $HOME is %USERPROFILE%, so the two name the same
  # directory and nothing is missed, while under --home (or any HOME override) LOCALAPPDATA names
  # the OPERATOR's SDK — outside the install root, which is exactly the reach-out both branches
  # below exist to refuse.
  #
  # That candidate is added ONLY when IS_WINDOWS=1. POSIX never looked there, and resolving an
  # `adb` from an AppData path on POSIX both changes what the Linux installer does and lets
  # install_sdk_shim wrap an adb the Linux gate was never about — on a host whose sandbox holds
  # only that path, ungated HEAD returns 0 and shims it where the pre-change installer refused.
  # scripts/test_install.sh now runs the POSIX byte-for-byte guard with an AppData-path SDK present,
  # so a missing gate here fails a row instead of silently changing Linux behaviour.
  local -a sdk_roots=("$TARGET_HOME/Android/Sdk")
  if [[ $IS_WINDOWS -eq 1 ]]; then sdk_roots+=("$TARGET_HOME/AppData/Local/Android/Sdk"); fi
  if [[ -n "$HOME_ARG" ]]; then
    for cand in "${sdk_roots[@]}"; do
      if cand=$(find_sdk_adb "$cand"); then echo "$cand"; return 0; fi
    done
    return 1
  fi
  for cand in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "${sdk_roots[@]}"; do
    [[ -n "$cand" ]] || continue
    if cand=$(find_sdk_adb "$cand"); then echo "$cand"; return 0; fi
  done
  for cand in "${ADB_NAMES[@]}"; do
    if command -v "$cand" >/dev/null 2>&1; then command -v "$cand"; return 0; fi
  done
  return 1
}

resolve_jar() {
  if [[ -n "$JAR_ARG" ]]; then echo "$JAR_ARG"; return 0; fi
  if [[ -f "$SCRIPT_DIR/corral-daemon-all.jar" ]]; then echo "$SCRIPT_DIR/corral-daemon-all.jar"; return 0; fi
  if [[ -f "$REPO_ROOT/corral-daemon/build/libs/corral-daemon-all.jar" ]]; then echo "$REPO_ROOT/corral-daemon/build/libs/corral-daemon-all.jar"; return 0; fi
  echo "ERROR: corral-daemon-all.jar not found. Build it (./gradlew :corral-daemon:shadowJar) or pass --jar PATH." >&2
  exit 1
}

# The UI jar is optional (want_ui decides), so unlike resolve_jar this never exits:
# an explicit CORRAL_UI_JAR wins, then the bundle beside install.sh, then the source-tree build.
resolve_ui_jar() {
  if [[ -n "${CORRAL_UI_JAR:-}" ]]; then echo "$CORRAL_UI_JAR"; return 0; fi
  if [[ -f "$SCRIPT_DIR/corral-ui-all.jar" ]]; then echo "$SCRIPT_DIR/corral-ui-all.jar"; return 0; fi
  echo "$REPO_ROOT/corral-ui/build/libs/corral-ui-all.jar"
}

# Replace a file WITHOUT rewriting it in place. `cp` onto an existing file truncates and rewrites the
# same inode, so a running JVM reading that jar lazily reads new bytes at old offsets and stays alive
# but unable to load a class — a live zombie the service manager never restarts (review pass 42 §1).
# A temp file in the target's own directory plus a rename is atomic: the running JVM keeps the old
# inode, the next start gets the new one. On Windows the rename itself fails while a JVM holds the
# jar open, and the caller must say the replacement did NOT happen rather than claim success.
replace_file() { # replace_file <src> <dst> <label> [mode]
  # The optional mode is set on the TEMP file, before the rename: the shims are executables, and a
  # rename carries the mode over, so `mv -f` alone would install a non-executable wrapper.
  local src="$1" dst="$2" label="$3" mode="${4:-}" tmp="$2.new.$$"
  # True idempotency: identical bytes need no rename at all, so a re-install over a running daemon
  # (whose jar is held open — the rename fails "Device or resource busy" on Windows) with the same
  # jar succeeds instead of failing. The mode is part of "installed" for an executable shim, so a
  # destination that lost it still falls through to the real replace. `cmp` is the platform's own
  # (already used by bat_install and the rules compare), so this adds no dependency.
  if [ -f "$dst" ] && cmp -s "$src" "$dst" && { [ -z "$mode" ] || [ -x "$dst" ]; }; then
    return 0
  fi
  if ! cp "$src" "$tmp"; then
    rm -f "$tmp"
    echo "ERROR: cannot copy $src to $tmp; $label was NOT replaced." >&2
    return 1
  fi
  if [ -n "$mode" ] && ! chmod "$mode" "$tmp"; then
    rm -f "$tmp"
    echo "ERROR: cannot set mode $mode on $tmp; $label was NOT replaced." >&2
    return 1
  fi
  if ! mv -f "$tmp" "$dst"; then
    rm -f "$tmp"
    echo "ERROR: cannot rename $tmp over $dst; $label was NOT replaced (the file still there is the old one)." >&2
    return 1
  fi
}

# reg_run lives beside unregister_windows_app, before the --uninstall branches that call it; this
# install-time registration reuses it.

# Register Corral as an installed per-user Windows app: an Add/Remove Programs entry under
# HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\Corral for EVERY non-sandbox install
# (both, agent and monitor profiles), and Start Menu + desktop shortcuts only when a console
# launcher exists (want_ui and not the agent profile - an agent install has no console). Runs after
# the artifacts are installed and before the closing summary. Failures are WARNING lines and never
# make the install exit non-zero; the summary reports APP_REG_STATE/APP_REG_REASON honestly.
register_windows_app() {
  [[ $IS_WINDOWS -eq 1 && $SANDBOX -eq 0 && ${UNINSTALL:-0} -eq 0 ]] || return 0
  APP_REG_STATE=failed
  APP_REG_REASON=""

  local key='HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\Corral'
  local home_w target_w ico_w uninst_w ui_target_w bash_bin bash_w
  local arp_ok=1 arp_reason="" shortcuts_ok=0 shortcut_reason=""
  local pre_out="" pre_rc=1 line
  local -a pre_names=() pre_types=() pre_datas=()
  home_w=$(win_path "$CORRAL_HOME")
  target_w=$(win_path "$TARGET_HOME")
  ico_w="$home_w\\corral.ico"
  uninst_w="$home_w\\install.sh"
  ui_target_w="$target_w\\bin\\corral-ui.bat"

  # The files the ARP entry points at: UninstallString runs the installed installer --uninstall, and
  # DisplayIcon names the installed icon. Atomic replace keeps a re-run idempotent. A missing source
  # or failed copy marks the registration NOT registered (the summary must not claim an Add/Remove
  # Programs entry whose icon or uninstall command points at a file that is not there); no registry
  # values are written when any precheck failed, and shortcuts are skipped whenever arp_ok=0.
  if [[ -f "$ICON_SRC" ]]; then
    if ! replace_file "$ICON_SRC" "$CORRAL_HOME/corral.ico" "corral.ico"; then
      echo "WARNING: app registration: corral.ico was not registered (could not copy the bundle's corral.ico)"
      arp_ok=0
      arp_reason="corral.ico was not copied into $CORRAL_HOME (copy failed)"
    fi
  else
    echo "WARNING: app registration: corral.ico was not registered (bundle is missing corral.ico)"
    arp_ok=0
    arp_reason="corral.ico was not copied into $CORRAL_HOME (bundle is missing corral.ico)"
  fi
  if [[ ! -f "$SCRIPT_DIR/install.sh" ]]; then
    echo "WARNING: app registration: the uninstaller was not registered (bundle is missing install.sh)"
    arp_ok=0
    arp_reason="${arp_reason:+$arp_reason; }install.sh was not copied into $CORRAL_HOME (bundle is missing install.sh)"
  elif ! replace_file "$SCRIPT_DIR/install.sh" "$CORRAL_HOME/install.sh" "install.sh"; then
    echo "WARNING: app registration: the uninstaller was not registered (could not copy install.sh)"
    arp_ok=0
    arp_reason="${arp_reason:+$arp_reason; }install.sh was not copied into $CORRAL_HOME (copy failed)"
  fi

  # The values are written one reg.exe call each so a failure names the value. HKCU needs no
  # elevation; NoModify/NoRepair hide the Modify/Repair buttons because updates go through install.sh.
  bash_bin=$(command -v bash 2>/dev/null || true)
  bash_w=""
  [[ -n "$bash_bin" ]] && bash_w=$(win_path "$bash_bin")
  local -a reg_v=(DisplayName Publisher DisplayIcon InstallLocation)
  local -a reg_t=(REG_SZ REG_SZ REG_SZ REG_SZ)
  local -a reg_d=("Corral" "ciszkin" "$ico_w" "$target_w")
  if [[ -n "$bash_w" ]]; then
    reg_v+=(UninstallString)
    reg_t+=(REG_SZ)
    reg_d+=("\"$bash_w\" \"$uninst_w\" --uninstall")
  else
    echo "WARNING: app registration: UninstallString was not registered (bash not found)"
    arp_ok=0
    arp_reason="${arp_reason:+$arp_reason; }bash not found"
  fi
  reg_v+=(NoModify NoRepair)
  reg_t+=(REG_DWORD REG_DWORD)
  reg_d+=(1 1)
  local i reg_rc
  # A precheck failure means the entry cannot be made usable (its icon or uninstaller is not
  # there): write nothing at all so no partial/broken Add/Remove Programs entry is left behind.
  if [[ $arp_ok -eq 1 ]]; then
    # Snapshot an existing key first so a mid-loop failure restores the operator's working
    # registration instead of deleting it. A missing key ("unable to find") is expected and silent.
    pre_out=$(reg_run query "$key" 2>&1); pre_rc=$?
    if [[ $pre_rc -eq 0 ]]; then
      while IFS= read -r line; do
        line=${line%$'\r'}
        if [[ $line =~ ^[[:space:]]+([^[:space:]]+)[[:space:]]+(REG_[A-Z0-9_]+)[[:space:]]+(.*)$ ]]; then
          pre_names+=("${BASH_REMATCH[1]}")
          pre_types+=("${BASH_REMATCH[2]}")
          pre_datas+=("${BASH_REMATCH[3]}")
        fi
      done <<< "$pre_out"
    fi
    for ((i=0; i<${#reg_v[@]}; i++)); do
      reg_run add "$key" /v "${reg_v[$i]}" /t "${reg_t[$i]}" /d "${reg_d[$i]}" /f >/dev/null 2>&1
      reg_rc=$?
      if [[ $reg_rc -ne 0 ]]; then
        echo "WARNING: app registration: Add/Remove Programs entry was not registered (reg.exe add ${reg_v[$i]} exit $reg_rc)"
        if [[ $pre_rc -ne 0 ]]; then
          # No prior entry: remove the half-written key (only values under this key) so the
          # NOT-registered summary matches what is left in the registry.
          reg_run delete "$key" /f >/dev/null 2>&1
        else
          # A prior entry existed: restore its values instead of deleting the operator's working
          # registration. Delete first so stale/extra values from this attempt do not survive.
          local restore_ok=1 restore_detail="" delete_rc add_rc j
          reg_run delete "$key" /f >/dev/null 2>&1
          delete_rc=$?
          if [[ $delete_rc -ne 0 ]]; then
            restore_ok=0
            restore_detail="reg.exe delete exit $delete_rc"
          else
            for ((j=0; j<${#pre_names[@]}; j++)); do
              reg_run add "$key" /v "${pre_names[$j]}" /t "${pre_types[$j]}" /d "${pre_datas[$j]}" /f >/dev/null 2>&1
              add_rc=$?
              if [[ $add_rc -ne 0 ]]; then
                restore_ok=0
                restore_detail="reg.exe add ${pre_names[$j]} exit $add_rc"
                break
              fi
            done
          fi
          if [[ $restore_ok -eq 0 ]]; then
            echo "WARNING: app registration: rollback could not restore the previous Add/Remove Programs entry ($restore_detail)"
            arp_reason="${arp_reason:+$arp_reason; }rollback could not restore the previous Add/Remove Programs entry ($restore_detail)"
          fi
        fi
        arp_ok=0
        arp_reason="${arp_reason:+$arp_reason; }Add/Remove Programs entry was not registered (reg.exe add ${reg_v[$i]} exit $reg_rc)"
        break
      fi
    done
  fi

  # Shortcuts need a console launcher. The agent profile has none, --no-ui leaves none, and a failed
  # launcher write leaves none; in each case the ARP entry still stands and no shortcut is invented.
  if [[ $arp_ok -eq 1 ]] && want_ui && [[ "$PROFILE" != agent ]]; then
    if [[ ! -f "$BIN_DIR/corral-ui.bat" ]]; then
      echo "WARNING: app registration: shortcuts were not registered (no corral-ui.bat launcher)"
      shortcut_reason="no corral-ui.bat launcher"
    elif cmd_unspellable "$ui_target_w" || cmd_unspellable "$ico_w" || cmd_unspellable "$target_w"; then
      echo "WARNING: app registration: shortcuts were not registered (a path contains a \" or a %NAME% pair)"
      shortcut_reason="a path contains a \" or a %NAME% pair"
    else
      local ps="" sm_script dk_script sm_rc=0 dk_rc=0 sm_ok=0 dk_ok=0
      for ps in powershell.exe powershell pwsh.exe pwsh; do
        if command -v "$ps" >/dev/null 2>&1; then break; fi
        ps=""
      done
      if [[ -z "$ps" ]]; then
        echo "WARNING: app registration: shortcuts were not registered (PowerShell not found)"
        shortcut_reason="PowerShell not found"
      else
        # Every path literal goes through ps_quote (single-quoted PowerShell string), so spaces, $,
        # &, % and ' in the install path cannot change the script. Start Menu gets a Corral folder.
        sm_script="\$d = Join-Path ([Environment]::GetFolderPath('Programs')) 'Corral'; New-Item -ItemType Directory -Force -Path \$d | Out-Null; \$s = (New-Object -ComObject WScript.Shell).CreateShortcut((Join-Path \$d 'Corral.lnk')); \$s.TargetPath = $(ps_quote "$ui_target_w"); \$s.IconLocation = $(ps_quote "$ico_w"); \$s.WorkingDirectory = $(ps_quote "$target_w"); \$s.Save()"
        dk_script="\$s = (New-Object -ComObject WScript.Shell).CreateShortcut((Join-Path ([Environment]::GetFolderPath('Desktop')) 'Corral.lnk')); \$s.TargetPath = $(ps_quote "$ui_target_w"); \$s.IconLocation = $(ps_quote "$ico_w"); \$s.WorkingDirectory = $(ps_quote "$target_w"); \$s.Save()"
        # Try both independently so a Start Menu failure does not hide whether the desktop shortcut
        # landed (and a desktop-only failure is reported as only the desktop shortcut).
        "$ps" -NoProfile -Command "$sm_script" >/dev/null 2>&1
        sm_rc=$?
        "$ps" -NoProfile -Command "$dk_script" >/dev/null 2>&1
        dk_rc=$?
        [[ $sm_rc -eq 0 ]] && sm_ok=1
        [[ $dk_rc -eq 0 ]] && dk_ok=1
        if [[ $sm_ok -eq 0 ]]; then
          echo "WARNING: app registration: the Start Menu shortcut was not registered (powershell exit $sm_rc)"
        fi
        if [[ $dk_ok -eq 0 ]]; then
          echo "WARNING: app registration: the desktop shortcut was not registered (powershell exit $dk_rc)"
        fi
        if [[ $sm_ok -eq 1 && $dk_ok -eq 1 ]]; then
          shortcuts_ok=1
        elif [[ $sm_ok -eq 0 && $dk_ok -eq 0 ]]; then
          if [[ $sm_rc -eq $dk_rc ]]; then
            shortcut_reason="Start Menu and desktop shortcuts were not registered (powershell exit $sm_rc)"
          else
            shortcut_reason="Start Menu and desktop shortcuts were not registered (powershell exit $sm_rc and $dk_rc)"
          fi
        elif [[ $sm_ok -eq 0 ]]; then
          shortcut_reason="Start Menu shortcut was not registered (powershell exit $sm_rc)"
        else
          shortcut_reason="desktop shortcut was not registered (powershell exit $dk_rc)"
        fi
      fi
    fi
  fi

  if [[ $arp_ok -eq 0 ]]; then
    APP_REG_STATE=failed
    APP_REG_REASON="$arp_reason"
  elif [[ $shortcuts_ok -eq 1 ]]; then
    APP_REG_STATE=both
  elif [[ -n "$shortcut_reason" ]]; then
    APP_REG_STATE=arp-shortcuts-failed
    APP_REG_REASON="$shortcut_reason"
  else
    APP_REG_STATE=arp
  fi
  return 0
}

# One line in each Windows closing summary describing what register_windows_app achieved. POSIX
# summaries never call this (their output stays byte-identical); on a Windows sandbox nothing is
# registered and the line says so.
print_app_reg_summary() {
  case "${APP_REG_STATE:-}" in
    both) echo "  App registration: Start Menu + desktop shortcuts, Add/Remove Programs entry";;
    arp) echo "  App registration: Add/Remove Programs entry (no console launcher, so no shortcuts)";;
    arp-shortcuts-failed) echo "  App registration: Add/Remove Programs entry only (${APP_REG_REASON:-shortcuts were not registered})";;
    failed) echo "  App registration: NOT registered (${APP_REG_REASON:-unknown})";;
    *) echo "  App registration: not registered (sandbox install: --home $TARGET_HOME != \$HOME)";;
  esac
}

# Append one export line to a shell rc file unless its marker is already there: a re-run never
# duplicates it, and a host that already exports the value is left with its own line.
append_rc_line() { # append_rc_line <rc> <marker> <line> <label> -> 0 when it appended
  grep -qF "$2" "$1" 2>/dev/null && return 1
  printf '%s\n' "$3" >> "$1"
  echo "Added $4 to $1 (reload your shell or log out/in)"
}

# The client install OWNS its `export NAME="..."` lines (the uninstall removes exactly this
# spelling). A re-run with a new URL must not leave the old value in the environment, where it would
# outrank the record file: rewrite a differing owned line and say so with the file, old and new.
sync_rc_line() { # sync_rc_line <rc> <name> <line> <label> -> 0 when it appended or rewrote
  local rc="$1" name="$2" line="$3" label="$4" re current old new tmp
  re="^export ${name}=\""
  if ! grep -qE "$re" "$rc" 2>/dev/null; then
    printf '%s\n' "$line" >> "$rc"
    echo "Added $label to $rc (reload your shell or log out/in)"
    return 0
  fi
  current=$(grep -E "$re" "$rc" | grep -vxF "$line" | head -1)
  [[ -n "$current" ]] || return 1
  old=$(printf '%s' "$current" | sed -E "s/^export ${name}=\"(.*)\"$/\1/")
  new=$(printf '%s' "$line" | sed -E "s/^export ${name}=\"(.*)\"$/\1/")
  echo "WARNING: $rc exported an old $name ($old); rewriting it to the new value ($new)"
  tmp="$rc.corral-sync.$$"
  if awk -v re="$re" -v line="$line" '$0 ~ re { print line; next } { print }' "$rc" > "$tmp" \
     && mv -f "$tmp" "$rc"; then
    return 0
  fi
  rm -f "$tmp"
  echo "ERROR: could not rewrite the $name export in $rc; it still says $old." >&2
  return 1
}

# The rc-file half of an install. PATH + CORRAL_REAL_ADB on every host; a device host also gets
# CORRAL_URL and ADB_SERVER_SOCKET, each line once, so a re-run adds nothing.
write_shell_exports() {
  PATH_RCS=""
  PATH_WRITTEN=""
  local rc
  for rc in "$TARGET_HOME/.bashrc" "$TARGET_HOME/.zshrc"; do
    [[ -f "$rc" ]] || continue
    PATH_RCS="${PATH_RCS:+$PATH_RCS, }$rc"
    if append_rc_line "$rc" "$RC_HOME/bin" "$PATH_LINE" "PATH export"; then
      PATH_WRITTEN="${PATH_WRITTEN:+$PATH_WRITTEN, }$rc"
    fi
    if [[ -n "$ADB" ]]; then
      append_rc_line "$rc" 'CORRAL_REAL_ADB' "$ADB_LINE" "CORRAL_REAL_ADB export" || true
    fi
    if [[ $CLIENT_MODE -eq 1 ]]; then
      sync_rc_line "$rc" CORRAL_URL "$CLIENT_URL_LINE" "CORRAL_URL export" || true
      sync_rc_line "$rc" ADB_SERVER_SOCKET "$SOCKET_LINE" "ADB_SERVER_SOCKET export" || true
    fi
  done
}

# A directory link (row 90): ~/.claude/skills/corral points at ~/.agents/skills/corral so the one
# shipped skill serves both layouts. `ln -s` is the POSIX answer. On Windows, MSYS `ln -s` silently
# copies instead unless winsymlinks is set — a copy goes stale and uninstall never removes it, so it
# is not the link we promised — and a real symlink needs developer mode or elevation. A directory
# junction (mklink /J) needs neither, MSYS `test -L` reports it, `readlink -f` resolves it and `rm -f`
# removes the link alone, which is what the uninstall branch and the suite's link rows rely on.
# Returns non-zero only when this host can make neither, so the caller can say so instead of leaving
# a half-promise; an existing path is never replaced here (the caller decides that).
make_dir_link() { # make_dir_link <target dir> <link path>
  local target="$1" link="$2"
  ln -s "$target" "$link" 2>/dev/null
  if [[ -L "$link" ]]; then return 0; fi
  rm -rf "$link" 2>/dev/null || true
  if command -v cmd.exe >/dev/null 2>&1 && command -v cygpath >/dev/null 2>&1; then
    cmd.exe //c mklink //J "$(win_path "$link")" "$(win_path "$target")" >/dev/null 2>&1
    if [[ -L "$link" ]]; then return 0; fi
    rm -rf "$link" 2>/dev/null || true
  fi
  return 1
}

# --- the Windows .bat twins: never write a file whose bytes are already right -------------------
# cmd.exe does NOT keep a batch file's handle open across commands: it RE-OPENS the file by NAME and
# resumes at the saved byte offset. Rewriting corral.bat under an in-flight `corral devices` call
# therefore makes that call read the NEW file at the OLD offset — measured on this box as
# `'C:\Program' is not recognized`, rc=9009, with the CLI's work already done — and the same race
# against adb-wrapper.bat turned a successful adb call's rc from 0 into 1 (QA pass 43 §5 F2).
# The temp-file rename that makes the POSIX shims safe does NOT transfer: cmd.exe re-opens the NAME,
# so it lands on the new inode anyway, and the QA proved the rename atomic and the `.bat` still
# garbled. What works is not writing at all. The twins are release-FROZEN content (the release-
# varying logic lives in the jar, which IS replaced atomically), so a twin that is already
# byte-identical to the bundle is left completely untouched: same inode, same mtime, no window of
# any kind. When the bytes genuinely DIFFER (a release that edits a twin) the new content still has
# to land, so it is written atomically — no caller can ever see a half-written file — and the
# summary names the one window that remains, a call already in flight ACROSS that write. Refusing
# instead would leave the box permanently unable to receive a changed twin; see row31-report.md.
# `cmp` is the platform's own (Git Bash and Cygwin both ship coreutils), so this adds no dependency.
BAT_KEPT=""
BAT_WRITTEN=""
BAT_REPLACED=""
bat_install() { # bat_install <file name>
  local name="$1" src="$SCRIPT_DIR/$1" dst="$BIN_DIR/$1"
  if [ -f "$dst" ] && cmp -s "$src" "$dst"; then
    BAT_KEPT="$BAT_KEPT $name"
    return 0
  fi
  if [ -e "$dst" ]; then BAT_REPLACED="$BAT_REPLACED $name"; fi
  replace_file "$src" "$dst" "$name" || return 1
  BAT_WRITTEN="$BAT_WRITTEN $name"
}
bat_list() { # bat_list <space-separated names> -> "a.bat, b.bat"
  local out="" n
  for n in $1; do out="${out:+$out, }$n"; done
  printf '%s' "$out"
}

# Gate EVERY adb call, including absolute-path ones from gradle/AGP/IDE, by replacing the
# SDK's platform-tools/adb with the wrapper (real binary kept as adb.real next to it).
# Updates $ADB to the real binary so the daemon and the ~/bin wrapper use it directly.

# Where a file that must not be overwritten is parked: <path>.corral-backup, then .1, .2, ... when
# that name is taken. SdkShim.kt parks a replaced adb.real under the same names for the same reason,
# and neither half may overwrite an earlier stash: the .real being replaced can be the operator's
# own binary (--adb naming a directory that is not Corral's).
stash_path_for() { # stash_path_for <path> -> an unused <path>.corral-backup[.N]
  local base="$1.corral-backup" n=1
  while [ -e "$base" ] || [ -L "$base" ]; do base="$1.corral-backup.$n"; n=$((n+1)); done
  printf '%s' "$base"
}

install_sdk_shim() {
  [[ -n "$ADB" ]] || return 0
  local adb_dir adb_path
  adb_dir=$(dirname "$ADB")
  adb_path="$adb_dir/adb"
  [[ -f "$adb_path" ]] || return 0
  # Only question that matters: is what sits at adb_path our wrapper? If it's a real binary
  # (first install OR a freshly SDK-updated adb), stash it as adb.real. An adb.real already there
  # is not necessarily ours, so it is parked first under the deterministic backup name below and
  # never destroyed; the shim still installs, and the summary names the stash.
  if ! grep -q 'corral adb wrapper' "$adb_path" 2>/dev/null; then
    if [ -e "$adb_path.real" ] || [ -L "$adb_path.real" ]; then
      SHIM_STASH=$(stash_path_for "$adb_path.real")
      if ! mv "$adb_path.real" "$SHIM_STASH"; then
        SHIM_STASH=""
        echo "ERROR: cannot move the existing $adb_path.real aside to $adb_path.real.corral-backup*;" >&2
        echo "       the SDK adb shim was NOT installed, and nothing was moved. gradle/AGP absolute-path" >&2
        echo "       adb calls are NOT lease-gated; fix the SDK path and re-run." >&2
        exit 1
      fi
    fi
    if ! mv "$adb_path" "$adb_path.real"; then
      # Put the preserved one back where it was: this run changed nothing.
      if [ -n "$SHIM_STASH" ]; then mv -f "$SHIM_STASH" "$adb_path.real" 2>/dev/null || true; SHIM_STASH=""; fi
      echo "ERROR: cannot move the real adb aside ($adb_path -> $adb_path.real); the SDK adb shim was NOT installed." >&2
      echo "       gradle/AGP absolute-path adb calls are NOT lease-gated; fix the SDK path and re-run." >&2
      exit 1
    fi
    echo "Stashed real adb as $adb_path.real"
    if [ -n "$SHIM_STASH" ]; then
      echo "  an adb.real already there was NOT overwritten; kept as $SHIM_STASH"
    fi
  fi
  # Both copies go through replace_file, never a `cp` in place: bash reads a script as it runs and
  # resumes at the same byte offset after each top-level command, so rewriting the wrapper under a
  # call that is inside its gate `curl` makes the rest of that call come from the NEW file at the OLD
  # offset — a garbled line, or a different line, and often a silent success without adb ever running
  # (review pass 43 §2). A temp file plus a rename leaves the running call on the old inode. The 755
  # is set on the temp file because the rename carries the mode: the shim must stay executable.
  # On any failure: the temp file is gone, the old file is still in place, and the caller restores
  # the real adb rather than leave the SDK with no adb at all.
  if ! replace_file "$SCRIPT_DIR/adb-wrapper" "$adb_path" "the SDK adb shim" 755 \
     || ! grep -q 'corral adb wrapper' "$adb_path" 2>/dev/null; then
    if [ -e "$adb_path.real" ]; then
      mv -f "$adb_path.real" "$adb_path"
      echo "ERROR: failed to install the SDK adb shim at $adb_path; restored the real adb from $adb_path.real." >&2
      if [ -n "$SHIM_STASH" ]; then
        echo "       (the adb.real this run found there is still kept at $SHIM_STASH)" >&2
      fi
    else
      # No adb.real: the stash mv never ran, so whatever is here now is either a valid wrapper left by a
      # previous install (keep it) or — impossible after replace_file, which leaves the old file whole —
      # something that is not our wrapper (remove only that). Never a real adb: a real adb would have
      # been stashed to adb.real above.
      grep -q 'corral adb wrapper' "$adb_path" 2>/dev/null || rm -f "$adb_path"
      echo "ERROR: failed to install the SDK adb shim at $adb_path; no adb.real was present to restore." >&2
    fi
    echo "       gradle/AGP absolute-path adb calls are NOT lease-gated. Check scripts/adb-wrapper in the" >&2
    echo "       bundle, the SDK path permissions and free space, then re-run install.sh." >&2
    exit 1
  fi
  ADB="$adb_path.real"
  SHIM_ACTIVE=1
  echo "Ensured SDK adb shim at $adb_path (real: $ADB; re-run install.sh after SDK updates)"
}

JAVA_BIN=$(detect_java)
if [[ -z "$JAVA_BIN" ]]; then echo "ERROR: could not detect a usable Java; pass --java PATH." >&2; exit 1; fi
# The monitor profile is the console only: it has no daemon, CLI or adb wrapper, so it neither
# detects nor requires an adb (a sandbox monitor box needs only Java and the console jar).
if [[ $PROFILE == monitor ]]; then
  ADB=""
elif ADB=$(detect_adb); then
  echo "Using adb: $ADB"
elif [[ -n "$HOME_ARG" ]]; then
  # The refusal names exactly the candidates that were probed on THIS platform: the AppData SDK is
  # a Windows-only candidate (see detect_adb), so a POSIX host is not told to look in a directory
  # this installer never opens. The POSIX branch is the pre-change installer's text verbatim, so a
  # POSIX refusal is byte-for-byte unchanged; the parity rows in scripts/test_install.sh pin that.
  if [[ $IS_WINDOWS -eq 1 ]]; then
    echo "ERROR: no adb under $TARGET_HOME (looked in $TARGET_HOME/Android/Sdk/platform-tools and" >&2
    echo "       $TARGET_HOME/AppData/Local/Android/Sdk/platform-tools); refusing to shim one from outside." >&2
    echo "       A --home install deliberately ignores \$ANDROID_HOME, \$ANDROID_SDK_ROOT and \$LOCALAPPDATA" >&2
    echo "       even when they point at an SDK, and ignores PATH — because install_sdk_shim OVERWRITES" >&2
    echo "       the adb it resolves. Put an SDK inside the root, or pass --adb PATH for one you accept" >&2
    echo "       being rewritten." >&2
  else
    echo "ERROR: no adb at $TARGET_HOME/Android/Sdk/platform-tools/adb; refusing to shim one from outside." >&2
    echo "       A --home install deliberately ignores \$ANDROID_HOME and \$ANDROID_SDK_ROOT even when they" >&2
    echo "       point inside the root at a non-standard path, and ignores PATH — because" >&2
    echo "       install_sdk_shim OVERWRITES the adb it resolves. Put an SDK at the path above, or pass" >&2
    echo "       --adb PATH for one you accept being rewritten." >&2
  fi
  exit 1
else
  ADB=""
  echo "WARNING: no real adb found — the daemon will have an empty device inventory."
  echo "         Install Android platform-tools or pass --adb PATH, then re-run."
  echo "         No phone or SDK is needed to see Corral work: 'corral demo' runs a simulated pool."
fi

# A8 F4 — the one preflight that must run BEFORE the first write. install_sdk_shim REPLACES
# <dir-of-adb>/adb with the corral wrapper, so the shim can only be installed where that adb is the
# SDK's and the directory is writable. The v0.1.4 dry run had both wrong: with a JDK but no SDK and
# the distro's /usr/bin/adb first on PATH, the installer wrote the skill, the console, the launcher
# and the icons and then died on `mv /usr/bin/adb` — no CLI, no daemon, and no explanation of the
# half-install. Refusing here leaves the filesystem exactly as it was, and names the path.
# --no-sdk-shim is the documented way to use an adb as it is, so it never enters this check; on
# Windows the SDK's adb is never shimmed, so neither does that branch.
if [[ $SHIM -eq 1 && $IS_WINDOWS -eq 0 && -n "$ADB" ]]; then
  ADB_DIR=$(dirname "$ADB")
  ADB_IN_SDK=0
  if [[ -n "$ADB_ARG" ]]; then
    ADB_IN_SDK=1                     # an explicit --adb is the operator accepting this path
  else
    for root in "$TARGET_HOME/Android/Sdk" "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}"; do
      [[ -n "$root" ]] || continue
      root=${root%/}
      case "$ADB" in "$root"/*) ADB_IN_SDK=1; break;; esac
    done
    # An SDK installed outside those three roots (a distro's /usr/lib/android-sdk, a hand-unpacked
    # /opt/...) is still the SDK: the shim only ever replaces <sdk>/platform-tools/adb, so an adb in a
    # platform-tools directory is the shape this install may rewrite, and anything else is not.
    if [[ $ADB_IN_SDK -eq 0 && ${ADB_DIR##*/} = platform-tools ]]; then ADB_IN_SDK=1; fi
  fi
  if [[ $ADB_IN_SDK -eq 0 ]]; then
    echo "ERROR: adb at $ADB is not in an Android SDK (nothing under \$ANDROID_HOME, \$ANDROID_SDK_ROOT" >&2
    echo "       or $TARGET_HOME/Android/Sdk); refusing to rewrite it. NOTHING was installed." >&2
    echo "       The install shims the SDK's platform-tools/adb to gate gradle/AGP absolute-path calls," >&2
    echo "       and an adb that is not the SDK's is the one thing it must not replace. Fix one of these," >&2
    echo "       then re-run:" >&2
    echo "         - install Android SDK platform-tools (Android Studio, or: sdkmanager platform-tools)" >&2
    echo "         - set ANDROID_HOME or ANDROID_SDK_ROOT to your SDK" >&2
    echo "         - pass --adb PATH pointing at your SDK's platform-tools/adb" >&2
    echo "         - pass --no-sdk-shim to use $ADB as it is (absolute-path adb calls stay ungated)" >&2
    exit 1
  fi
  if [[ ! -w "$ADB_DIR" ]]; then
    echo "ERROR: cannot write $ADB_DIR, so the SDK adb shim cannot be installed (it must move adb to" >&2
    echo "       adb.real there and write the wrapper). NOTHING was installed. Give that directory to" >&2
    echo "       the user running this install (e.g. sudo chown -R \"\$(id -un)\" \"$ADB_DIR\"), or pass" >&2
    echo "       --adb PATH into an SDK you own, or --no-sdk-shim, then re-run." >&2
    exit 1
  fi
fi

if [[ $PROFILE != monitor ]]; then
  JAR=$(resolve_jar)
  if [[ -z "$JAR" || ! -f "$JAR" ]]; then echo "ERROR: jar not found at $JAR; pass --jar PATH." >&2; exit 1; fi
fi

UI_JAR=$(resolve_ui_jar)
want_ui() { [ "$INSTALL_UI" = 1 ] || { [ "$INSTALL_UI" != 0 ] && [ -f "$UI_JAR" ]; }; }
if [[ "$INSTALL_UI" = 1 && ! -f "$UI_JAR" ]]; then
  echo "ERROR: --ui given but corral-ui-all.jar not found at $UI_JAR; pass CORRAL_UI_JAR or build it." >&2
  exit 1
fi
if [[ $IS_WINDOWS -eq 0 ]]; then
  if want_ui && [[ ! -f "$SCRIPT_DIR/corral-ui" ]]; then
    echo "ERROR: scripts/corral-ui missing (incomplete bundle); cannot install the ui shim" >&2
    exit 1
  fi
  if want_ui && [[ ! -f "$SCRIPT_DIR/corral.png" ]]; then
    echo "ERROR: $SCRIPT_DIR/corral.png missing (incomplete bundle); cannot install the launcher icon" >&2
    exit 1
  fi
fi
# Both the ~/bin wrapper and the SDK shim copy this file; validate it before anything is moved so an
# incomplete bundle fails with the filesystem completely untouched (no adb stashed aside). The
# monitor profile installs none of these shims, so it never needs them in the bundle.
if [[ $PROFILE != monitor ]]; then
  if [[ $IS_WINDOWS -eq 1 ]]; then
    for f in corral.bat adb-wrapper.bat; do
      if [[ ! -f "$SCRIPT_DIR/$f" ]]; then
        echo "ERROR: $SCRIPT_DIR/$f missing from the bundle; the Windows shims were NOT installed." >&2
        exit 1
      fi
    done
  elif [[ ! -f "$SCRIPT_DIR/adb-wrapper" ]]; then
    echo "ERROR: $SCRIPT_DIR/adb-wrapper missing from the bundle; the adb wrapper and SDK adb shim were NOT installed." >&2
    exit 1
  fi
fi

# --- the device host: --client installs the gates and the record file, never a daemon -------------
# A device host reaches a daemon on another machine. It needs the same adb wrapper, SDK shim,
# gradle gate, rules and CLI jar the daemon host has, plus the daemon's URL; it must NOT get a
# systemd unit / Scheduled Task, a console, daemon.env or observer seeding, because those belong to
# the one host that runs the daemon. If this install root already has a host install, the client
# install says so and leaves it alone — it never refuses (the two coexist).
if [[ $CLIENT_MODE -eq 1 ]]; then
  CLIENT_URL=$URL_ARG
  CLIENT_HOST=$(client_url_host "$CLIENT_URL")
  if [[ -z "$CLIENT_HOST" ]]; then
    echo "ERROR: --url $CLIENT_URL has no host; pass a URL such as http://corral-lab:8798." >&2
    exit 2
  fi
  # A loopback URL means a tunnel/forward reaches the daemon, and this device host may have its own
  # adb server on 5037. Requiring the socket keeps the installer from writing this machine's own
  # server; a remote URL still derives tcp:<host>:5037.
  if client_host_loopback "$CLIENT_HOST"; then
    if [[ -z "$SOCKET_ARG" ]]; then
      echo "ERROR: --client with a loopback --url needs --adb-socket tcp:host:port (the tunnel/forward to the daemon host's adb server, e.g. tcp:127.0.0.1:15037)." >&2
      usage >&2; exit 2
    fi
    CLIENT_SOCKET=$SOCKET_ARG
  else
    if [[ -n "$SOCKET_ARG" ]]; then
      if [[ $PRESET -eq 1 ]]; then
        CLIENT_SOCKET=$SOCKET_ARG
      else
        echo "ERROR: --adb-socket is only meaningful with a loopback --url; a remote host derives tcp:$CLIENT_HOST:5037." >&2
        exit 2
      fi
    else
      CLIENT_SOCKET="tcp:$CLIENT_HOST:5037"
    fi
  fi

  HOST_INSTALL=""
  if [[ -f "$UNIT_DIR/corral.service" ]]; then
    HOST_INSTALL="systemd unit $UNIT_DIR/corral.service"
  elif [[ $IS_WINDOWS -eq 1 ]] && command -v schtasks >/dev/null 2>&1; then
    task_q=$(schtasks_run /query /tn CorralDaemon /fo LIST /v 2>&1); task_q_rc=$?
    task_xml=$(task_read_xml)
    task_csv=$(schtasks_run /query /fo CSV /nh 2>&1); task_csv_rc=$?
    case "$(task_owner "$task_q_rc" "$task_q" "$task_xml" "$task_csv_rc" "$task_csv")" in
      ours) HOST_INSTALL="Scheduled Task CorralDaemon";;
    esac
  fi

  echo "==> Installing the corral device host to $TARGET_HOME"
  mkdir -p "$CORRAL_HOME" "$BIN_DIR" "$TARGET_HOME/.config/corral"

  # Same atomic replace as the daemon host: a JVM holding the jar must keep the old inode. The
  # value is aliased so the static source guards that count the host install's jar sites keep
  # counting exactly those sites. A jar refusal follows the HOST path's rule: fatal on POSIX, and on
  # Windows the documented tolerance — the running daemon holds its jar open, so the rename cannot
  # land; the record file, shims and gate are independent and are still installed, the summary says
  # the jar was NOT refreshed, and the run exits non-zero. Nothing is half-written.
  CLIENT_JAR="$JAR"
  CLIENT_JAR_FAILED=0
  if ! replace_file "$CLIENT_JAR" "$CORRAL_HOME/corral-daemon-all.jar" "corral-daemon-all.jar"; then
    if [[ $IS_WINDOWS -eq 0 ]]; then
      echo "ERROR: cannot install $CORRAL_HOME/corral-daemon-all.jar." >&2; exit 1
    fi
    CLIENT_JAR_FAILED=1
    echo "       A running JVM on Windows keeps its jar open. The daemon is still running the OLD jar" >&2
    echo "       and still serving the previous version; the jar was NOT replaced. This run CONTINUES:" >&2
    echo "       the record file, the Windows shims and the gradle gate will still be installed. Stop" >&2
    echo "       the daemon and re-run to finish, or restart the daemon afterwards to pick up a new jar." >&2
  fi

  CLIENT_ADB_SHIM="$SCRIPT_DIR/adb-wrapper"
  CLIENT_CLI_SHIM="$SCRIPT_DIR/corral"
  if [[ $IS_WINDOWS -eq 1 ]]; then
    for twin in corral.bat adb-wrapper.bat; do
      bat_install "$twin" \
        || { echo "ERROR: cannot install $BIN_DIR/$twin." >&2; exit 1; }
    done
  else
    replace_file "$CLIENT_ADB_SHIM" "$BIN_DIR/adb" "the adb wrapper" 755 \
      || { echo "ERROR: cannot install the executable adb wrapper at $BIN_DIR/adb." >&2; exit 1; }
    replace_file "$CLIENT_CLI_SHIM" "$BIN_DIR/corral" "the corral shim" 755 \
      || { echo "ERROR: cannot install the corral shim at $BIN_DIR/corral." >&2; exit 1; }
  fi

  # The SDK shim is the same gate the daemon host installs; --no-sdk-shim and detection decide.
  [[ $SHIM -eq 1 && $IS_WINDOWS -eq 0 ]] && install_sdk_shim

  # gradle gate: init.d script + editable task-pattern config
  if [[ ! -f "$SCRIPT_DIR/corral-gate.gradle.kts" ]]; then
    echo "ERROR: scripts/corral-gate.gradle.kts missing (incomplete bundle); cannot install the gradle gate" >&2
    exit 1
  fi
  mkdir -p "$TARGET_HOME/.gradle/init.d"
  if [[ $IS_WINDOWS -eq 1 ]]; then CORRAL_SHIM="$BIN_DIR/corral.bat"; else CORRAL_SHIM="$BIN_DIR/corral"; fi
  CORRAL_SHIM_ESCAPED=${CORRAL_SHIM//\\/\\\\}
  CORRAL_SHIM_ESCAPED=${CORRAL_SHIM_ESCAPED//&/\\&}
  CORRAL_SHIM_ESCAPED=${CORRAL_SHIM_ESCAPED//#/\\#}
  rm -f "$TARGET_HOME/.gradle/init.d/corral-gate.gradle"   # remove the pre-Kotlin Groovy gate
  sed "s#@CORRAL_SHIM@#$CORRAL_SHIM_ESCAPED#g" "$SCRIPT_DIR/corral-gate.gradle.kts" > "$TARGET_HOME/.gradle/init.d/corral-gate.gradle.kts"
  if [[ ! -f "$TARGET_HOME/.config/corral/gradle-tasks" ]]; then
    printf 'install.*\nconnected.*AndroidTest\n' > "$TARGET_HOME/.config/corral/gradle-tasks"
  fi
  echo "Installed gradle gate (~/.gradle/init.d/corral-gate.gradle.kts); edit ~/.config/corral/gradle-tasks to change gated tasks"

  # gate rules: user-editable, never clobbered; the daemon self-heals a missing file
  if [[ ! -f "$SCRIPT_DIR/corral-rules" ]]; then
    echo "ERROR: scripts/corral-rules missing (incomplete bundle); cannot install the gate rules" >&2
    exit 1
  fi
  if [[ ! -f "$TARGET_HOME/.config/corral/rules" ]]; then
    cp "$SCRIPT_DIR/corral-rules" "$TARGET_HOME/.config/corral/rules"
  fi
  echo "Installed gate rules (~/.config/corral/rules); edit to customize read-only commands and flags"

  # The record file is Corral-owned and ALWAYS rewritten: it names the one daemon this device host
  # belongs to, so a stale URL from an earlier host must not survive. Two lines only, exactly what
  # the CLI and the adb wrapper read; adb's socket spelling carries no `//`.
  printf 'CORRAL_URL=%s\nADB_SERVER_SOCKET=%s\n' "$CLIENT_URL" "$CLIENT_SOCKET" \
    > "$TARGET_HOME/.config/corral/url" \
    || { echo "ERROR: cannot write $TARGET_HOME/.config/corral/url." >&2; exit 1; }

  # The rc exports are the POSIX half of the record mechanism: bash/zsh read CORRAL_URL and
  # ADB_SERVER_SOCKET from them. On Windows cmd.exe/PowerShell never read a rc file, and the CLI
  # already falls back to ~/.config/corral/url, so a Windows device host writes the record file and
  # NO rc lines — the same rule that keeps its shipped twin free of shell-specific wiring.
  RC_HOME='$HOME'
  if [[ "$TARGET_HOME" != "${HOME:-}" ]]; then RC_HOME="$TARGET_HOME"; fi
  PATH_LINE="export PATH=\"$RC_HOME/bin:\$PATH\""
  ADB_LINE="export CORRAL_REAL_ADB=\"$ADB\""
  CLIENT_URL_LINE="export CORRAL_URL=\"$CLIENT_URL\""
  SOCKET_LINE="export ADB_SERVER_SOCKET=\"$CLIENT_SOCKET\""
  if [[ $IS_WINDOWS -eq 0 ]]; then write_shell_exports; fi

  # The adopted row-108 answer: the agent profile is exactly where agents run, so the corral skill
  # ships with it too (same guarded install as the both profile).
  install_agent_skill

  # The agent rule token: row-110 preset value (flag/answers) or the interactive prompt's
  # CORRAL_INSTALL_RULE_TOKEN, written to CFG/access (0600). An agent never mints a token: with
  # nothing supplied no access file is created and the summary below prints the legacy copy
  # instruction.
  if [[ -n "${PRESET_RULE_TOKEN:-}" || -n "${CORRAL_INSTALL_RULE_TOKEN:-}" ]]; then
    write_agent_rule_token || {
      echo "ERROR: cannot write the supplied rule token to $TARGET_HOME/.config/corral/access." >&2
      exit 1
    }
  fi

  suggest_companions
  register_windows_app

  echo
  echo "==> Installed the corral device host to $TARGET_HOME:"
  if [[ $IS_WINDOWS -eq 1 ]]; then
    echo "  CLI + adb wrapper: $BIN_DIR/corral.bat, $BIN_DIR/adb-wrapper.bat"
    print_app_reg_summary
  else
    echo "  CLI + adb wrapper: $BIN_DIR/corral, $BIN_DIR/adb"
  fi
  if [[ $CLIENT_JAR_FAILED -eq 1 ]]; then
    echo "  daemon jar: $CORRAL_HOME/corral-daemon-all.jar (NOT refreshed — the daemon holds it open; see below)"
  else
    echo "  daemon jar: $CORRAL_HOME/corral-daemon-all.jar"
  fi
  echo "  gradle gate: ~/.gradle/init.d/corral-gate.gradle.kts"
  echo "  gate rules: ~/.config/corral/rules"
  echo "  daemon record: ~/.config/corral/url (CORRAL_URL=$CLIENT_URL, ADB_SERVER_SOCKET=$CLIENT_SOCKET)"
  echo "  agent skill: ~/.agents/skills/corral/SKILL.md (Claude Code link: ~/.claude/skills/corral)"
  if [[ -n "${PRESET_RULE_TOKEN:-}" || -n "${CORRAL_INSTALL_RULE_TOKEN:-}" ]]; then
    echo "  access file: ~/.config/corral/access (0600; supplied CORRAL_RULE_TOKEN written)"
  elif [[ -n "$(access_value "$ACCESS_FILE" CORRAL_RULE_TOKEN)" ]]; then
    echo "  access token: kept the existing CORRAL_RULE_TOKEN in ~/.config/corral/access (0600)"
  else
    echo "  access token: put the daemon host's CORRAL_RULE_TOKEN in ~/.config/corral/access (0600);"
    echo "                the installer never mints a client token — it must match the daemon's file"
  fi
  if [[ -n "$HOST_INSTALL" ]]; then
    echo "Host install detected ($HOST_INSTALL) — daemon left untouched."
  fi
  echo "No systemd unit, console, daemon.env or screenshot-observer seeding on a device host."
  # Same convention as the host path's incomplete case: everything else landed, but this is not a
  # completed install, so callers ($? / CI) must see it.
  if [[ $CLIENT_JAR_FAILED -eq 1 ]]; then
    echo
    echo "==> Install INCOMPLETE — corral-daemon-all.jar was NOT refreshed"
    echo "The running daemon holds the old jar open, so $CORRAL_HOME/corral-daemon-all.jar is still"
    echo "the previous build; the record file, the shims and the gradle gate above are current."
    echo "To finish: stop the daemon (schtasks /end /tn CorralDaemon ends only the task's cmd.exe;"
    echo "then stop its javaw.exe (or java.exe)), re-run this installer, or restart the daemon afterwards"
    echo "to pick up a new jar."
    echo "This run exits non-zero so a caller cannot read it as a completed install."
    exit 1
  fi
  exit 0
fi

# --- the monitor profile: the console only, never a daemon, CLI, gate, credential or skill --------
# With no preset supplied a monitor box writes no record (row 108 D1b, byte-identical). A row-110
# preset bakes the configured URL into the CLI/console record so the console resolves it, and the
# supplied monitor token stays in memory: no file, daemon.env, Environment= or process env carries it.
if [[ $PROFILE == monitor ]]; then
  if ! want_ui; then
    echo "ERROR: the monitor profile installs the console only, but --no-ui/corral-ui-all.jar left nothing to install." >&2
    exit 1
  fi
  echo "==> Installing the corral monitor to $TARGET_HOME"
  mkdir -p "$CORRAL_HOME" "$BIN_DIR"
  UI_JAR_FAILED=0
  UI_LAUNCHER_FAILED=0
  install_console_ui
  if [[ $UI_JAR_FAILED -eq 1 ]]; then
    echo "ERROR: corral-ui-all.jar was NOT replaced; the monitor install is incomplete." >&2
    exit 1
  fi
  if [[ $UI_LAUNCHER_FAILED -eq 1 ]]; then
    echo "ERROR: corral-ui.bat was NOT installed; the monitor install is incomplete." >&2
    exit 1
  fi
  if [[ $PRESET -eq 1 ]]; then
    mkdir -p "$TARGET_HOME/.config/corral" \
      || { echo "ERROR: cannot create $TARGET_HOME/.config/corral for the record file." >&2; exit 1; }
    printf 'CORRAL_URL=%s\nADB_SERVER_SOCKET=%s\n' "$URL_ARG" "$SOCKET_ARG" \
      > "$TARGET_HOME/.config/corral/url" \
      || { echo "ERROR: cannot write $TARGET_HOME/.config/corral/url." >&2; exit 1; }
  fi
  suggest_companions
  register_windows_app

  echo
  echo "==> Installed the corral monitor to $TARGET_HOME:"
  if [[ $IS_WINDOWS -eq 1 ]]; then
    echo "  console jar: $CORRAL_HOME/corral-ui-all.jar"
    echo "  console launcher: ~/bin/corral-ui.bat (runs the installed jar with the detected JDK)"
    print_app_reg_summary
  else
    echo "  console: $BIN_DIR/corral-ui (jar in $CORRAL_HOME)"
  fi
  if [[ $PRESET -eq 1 ]]; then
    echo "  daemon record: ~/.config/corral/url (CORRAL_URL=$URL_ARG, ADB_SERVER_SOCKET=$SOCKET_ARG)"
    echo "No daemon jar, CLI/adb shims, gradle gate, gate rules, access file, daemon.env,"
    echo "systemd unit/Scheduled Task or agent skill on a monitor box."
    if [[ -n "${PRESET_MONITOR_TOKEN:-}" ]]; then
      echo "The supplied monitor token was checked in memory only and is NOT persisted (no file,"
      echo "daemon.env, Environment= or process env). Supply it at each launch through the transient"
      echo "stdin channel:"
    else
      echo "The monitor token is session-only and is NOT persisted (no file, daemon.env,"
      echo "Environment= or process env). Supply it at each launch through the transient stdin"
      echo "channel:"
    fi
    if [[ $IS_WINDOWS -eq 1 ]]; then
      echo "  printf '%s\\n' \"\$TOKEN\" | \"$WIN_UI_JAVA\" -jar \"$WIN_UI_JAR\" --monitor-token-stdin"
    else
      echo "  printf '%s\\n' \"\$TOKEN\" | $BIN_DIR/corral-ui --monitor-token-stdin"
    fi
  else
    echo "No daemon jar, CLI/adb shims, gradle gate, gate rules, record file, access file, daemon.env,"
    echo "systemd unit/Scheduled Task or agent skill on a monitor box."
    echo "The monitor token is session-only: paste the device host's CORRAL_MONITOR_TOKEN into the"
    echo "console's connection dialog; the installer writes no credential file for it."
  fi
  exit 0
fi

echo "==> Installing to $TARGET_HOME"
mkdir -p "$CORRAL_HOME" "$BIN_DIR"
if [[ $IS_WINDOWS -eq 0 ]]; then mkdir -p "$UNIT_DIR"; fi
# Windows row 33 F4 / row 36: a jar refusal must not abort the whole upgrade. A running JVM holds its
# jar open, and BOTH the daemon jar and the console jar are held that way. The ~/bin shims, the gradle
# gate and the Scheduled Task are independent of both, and an operator upgrading over a running
# daemon/console still needs those current. On POSIX a refusal stays fatal (and byte-identical to the
# pre-change installer); on Windows each refusal is recorded, the rest of the install proceeds, the
# task is refreshed but NOT started when the daemon jar is the one left behind (a second daemon would
# only compete for the port), and the run exits non-zero with a summary naming EXACTLY which jars were
# not refreshed. Callers that treat install.sh's exit code as "upgraded" still see the failure.
JAR_FAILED=0
UI_JAR_FAILED=0
UI_LAUNCHER_FAILED=0
if ! replace_file "$JAR" "$CORRAL_HOME/corral-daemon-all.jar" "corral-daemon-all.jar"; then
  if [[ $IS_WINDOWS -eq 0 ]]; then
    exit 1
  fi
  JAR_FAILED=1
  # The Windows limit: a running JVM keeps its jar open, so no rename lands. Ending the task first
  # instead can leave the box with NO daemon (the Scheduled Task create is refused for an
  # unelevated token), so this reports loudly and names what is still running. Review pass 42 §1.
  echo "       A running JVM on Windows keeps its jar open. The daemon is still running the OLD jar" >&2
  echo "       and still serving the previous version; the jar was NOT replaced. This run CONTINUES:" >&2
  echo "       the Windows shims, the gradle gate and the Scheduled Task are still refreshed. Stop the" >&2
  echo "       daemon and re-run to finish:" >&2
  echo "       schtasks /end /tn CorralDaemon (ends only the task's cmd.exe), then stop the javaw.exe" >&2
  echo "       (or java.exe) whose command line runs corral-daemon-all.jar (Task Manager, or" >&2
  echo "       Stop-Process on its PID)." >&2
fi
if [[ $IS_WINDOWS -eq 1 ]]; then
  # The bundle ships .bat twins; on Windows they replace the POSIX shims. An extensionless POSIX
  # `adb` on the Windows PATH would shadow/confuse the real adb.exe, so it is never installed here.
  # bat_install skips the write entirely when the installed twin already matches the bundle, which
  # is what keeps an in-flight cmd.exe call off a rewritten file (see the helper).
  bat_install corral.bat \
    || { echo "ERROR: cannot install $BIN_DIR/corral.bat." >&2; exit 1; }
  bat_install adb-wrapper.bat \
    || { echo "ERROR: cannot install $BIN_DIR/adb-wrapper.bat." >&2; exit 1; }
  # Name only what this run actually did: a twin that was already current is reported as unchanged,
  # never under "Installed:".
  if [[ -n "$BAT_WRITTEN" ]]; then
    echo "Installed: $(bat_list "$BAT_WRITTEN") ($BIN_DIR) — no POSIX corral/adb shim on Windows"
  fi
  if [[ -n "$BAT_KEPT" ]]; then
    echo "Unchanged: $(bat_list "$BAT_KEPT") ($BIN_DIR) — already byte-identical to the bundle, so NOT rewritten (a call in flight keeps the file it started)"
  fi
  if [[ -n "$BAT_REPLACED" ]]; then
    echo "WARNING: rewrote $(bat_list "$BAT_REPLACED") — the bundle's bytes differ from the installed file."
    echo "         cmd.exe re-opens a running .bat by name, so a call in flight ACROSS this write can"
    echo "         execute a line at a stale offset (QA pass 43 §5 F2): 'is not recognized', rc 9009,"
    echo "         or no line at all. If a corral/adb call was running during this install, its output"
    echo "         and exit code cannot be trusted — re-run that call now and read the result. Nothing"
    echo "         can protect a call already in flight; an unchanged twin is never written at all."
  fi
  # F-NEW-1 on the INSTALL path: a box installed before the .bat path still carries the bash
  # `adb`/`corral`/`corral-ui` the old installer put on its PATH, and until now only --uninstall
  # ever looked at them — so an upgrade left them there, including the stray bash `adb` finding F2
  # was about, still sitting in front of the real adb.exe. They are OURS (the marker decides,
  # exactly as on uninstall, so a foreign file is never touched), so installing removes them.
  # Silence about either outcome is the row-15 defect this file already fixed once: both are named.
  remove_shim "$BIN_DIR/adb" "$MARKER_ADB" '~/bin/adb'
  remove_shim "$BIN_DIR/corral" "$MARKER_CORRAL" '~/bin/corral'
  remove_shim "$BIN_DIR/corral-ui" "$MARKER_CORRAL_UI" '~/bin/corral-ui'
  if [[ -n "$REMOVED" ]]; then
    echo "Removed legacy POSIX shims from an earlier corral install: ${REMOVED%, }"
  fi
  if [[ -n "$KEPT_SHIMS" ]]; then
    echo "Left alone (not a corral shim; unrecognised content):$KEPT_SHIMS"
    echo "WARNING: a bash shim left on the Windows PATH shadows/confuses the real adb.exe — an"
    echo "         extensionless 'adb' especially. Remove or rename it yourself; corral will not."
  fi
else
  # Same atomic replace as the jars and the SDK shim: a PATH-resolved adb call in flight while the
  # wrapper is being replaced keeps reading the old inode (review pass 43 §2), and both copies are
  # checked — the corral shim used to be installed unchecked, so a failed copy still reached the
  # success summary below.
  replace_file "$SCRIPT_DIR/adb-wrapper" "$BIN_DIR/adb" "the adb wrapper" 755 \
    || { echo "ERROR: cannot install the executable adb wrapper at $BIN_DIR/adb." >&2; exit 1; }
  replace_file "$SCRIPT_DIR/corral" "$BIN_DIR/corral" "the corral shim" 755 \
    || { echo "ERROR: cannot install the corral shim at $BIN_DIR/corral." >&2; exit 1; }
fi

install_agent_skill

install_console_ui
# Shimming changes $ADB to the real binary (adb.real), used by the unit + the rc export.
# The SDK shim copies the POSIX adb-wrapper over the SDK's adb; on Windows that is the same stray
# POSIX-script-on-the-adb-path defect as the ~/bin shim (and the real binary is adb.exe anyway), so
# it is not installed there — reported honestly at the end.
[[ $SHIM -eq 1 && $IS_WINDOWS -eq 0 ]] && install_sdk_shim

# gradle gate: init.d script + editable task-pattern config
if [[ ! -f "$SCRIPT_DIR/corral-gate.gradle.kts" ]]; then
  echo "ERROR: scripts/corral-gate.gradle.kts missing (incomplete bundle); cannot install the gradle gate" >&2
  exit 1
fi
mkdir -p "$TARGET_HOME/.gradle/init.d" "$TARGET_HOME/.config/corral"
if [[ $IS_WINDOWS -eq 1 ]]; then CORRAL_SHIM="$BIN_DIR/corral.bat"; else CORRAL_SHIM="$BIN_DIR/corral"; fi
CORRAL_SHIM_ESCAPED=${CORRAL_SHIM//\\/\\\\}
CORRAL_SHIM_ESCAPED=${CORRAL_SHIM_ESCAPED//&/\\&}
CORRAL_SHIM_ESCAPED=${CORRAL_SHIM_ESCAPED//#/\\#}
rm -f "$TARGET_HOME/.gradle/init.d/corral-gate.gradle"   # remove the pre-Kotlin Groovy gate
sed "s#@CORRAL_SHIM@#$CORRAL_SHIM_ESCAPED#g" "$SCRIPT_DIR/corral-gate.gradle.kts" > "$TARGET_HOME/.gradle/init.d/corral-gate.gradle.kts"
if [[ ! -f "$TARGET_HOME/.config/corral/gradle-tasks" ]]; then
  printf 'install.*\nconnected.*AndroidTest\n' > "$TARGET_HOME/.config/corral/gradle-tasks"
fi
echo "Installed gradle gate (~/.gradle/init.d/corral-gate.gradle.kts); edit ~/.config/corral/gradle-tasks to change gated tasks"

# gate rules: user-editable, never clobbered; the daemon self-heals a missing file
if [[ ! -f "$SCRIPT_DIR/corral-rules" ]]; then
  echo "ERROR: scripts/corral-rules missing (incomplete bundle); cannot install the gate rules" >&2
  exit 1
fi
if [[ ! -f "$TARGET_HOME/.config/corral/rules" ]]; then
  cp "$SCRIPT_DIR/corral-rules" "$TARGET_HOME/.config/corral/rules"
fi
echo "Installed gate rules (~/.config/corral/rules); edit to customize read-only commands and flags"

# Row 110 preset: bake the resolved daemon URL and adb socket into the record the CLI and console
# read. The no-preset legacy path never reaches this write, so its files stay byte-identical.
if [[ $PRESET -eq 1 ]]; then
  printf 'CORRAL_URL=%s\nADB_SERVER_SOCKET=%s\n' "$URL_ARG" "$SOCKET_ARG" \
    > "$TARGET_HOME/.config/corral/url" \
    || { echo "ERROR: cannot write $TARGET_HOME/.config/corral/url." >&2; exit 1; }
fi

# --- the access file: one 0600 credential channel for the daemon and every local client ----------
# Fresh install and upgrade both create it; an existing token line is NEVER rewritten (rotation is
# `corral access token rotate`, and a re-install must not clobber it). Missing or blank lines only
# are filled. The token format matches AccessFile.generate(): 32 random bytes, base64url, no padding.
# (The helpers live above write_agent_rule_token so the agent profile shares them.)

# daemon.env: the /api/config write target; absent-only (a present file is deliberate config)
if [ ! -f "$TARGET_HOME/.config/corral/daemon.env" ]; then
  printf '# corral daemon env — written by PUT /api/config; file wins over the unit env\n' \
    > "$TARGET_HOME/.config/corral/daemon.env"
  echo "Created ~/.config/corral/daemon.env (absent-only)"
fi

# Row 112: shared credential step and per-OS connector plan before service_install.
service_ensure_credentials
connector_plan


# The closing smoke check must probe the port the daemon will really bind, or a non-default
# CORRAL_PORT sends the operator to a port nothing listens on (A8 F2). The daemon resolves it as
# daemon.env > inherited env > 8798 (corral-daemon DaemonConfig.get) and only a 1024..65535 value is
# usable, so this mirrors that order and that range — a file line wins even when this shell exports
# a different port, because it wins for the daemon too.
SMOKE_PORT=""
if [[ -f "$TARGET_HOME/.config/corral/daemon.env" ]]; then
  SMOKE_PORT=$(sed -n 's/^CORRAL_PORT=\([^#]*\).*/\1/p' "$TARGET_HOME/.config/corral/daemon.env" \
    | tail -1 | tr -d '[:space:]')
  SMOKE_PORT=${SMOKE_PORT%\"}; SMOKE_PORT=${SMOKE_PORT#\"}
  SMOKE_PORT=${SMOKE_PORT%\'}; SMOKE_PORT=${SMOKE_PORT#\'}
fi
[[ -n "$SMOKE_PORT" ]] || SMOKE_PORT="${CORRAL_PORT:-}"
# A value the daemon would reject (non-numeric, blank, outside 1024..65535) is not the port it binds,
# so the default is the only honest answer. The length guard keeps `test` off integers it cannot hold.
case "$SMOKE_PORT" in
  *[!0-9]*|'') SMOKE_PORT=8798;;
  *) [ "${#SMOKE_PORT}" -le 5 ] && [ "$SMOKE_PORT" -ge 1024 ] && [ "$SMOKE_PORT" -le 65535 ] \
       || SMOKE_PORT=8798;;
esac

service_install

# Ensure ~/bin is on PATH (the wrapper must precede the SDK dir) and the wrapper
# knows the real adb path.
RC_HOME='$HOME'
if [[ "$TARGET_HOME" != "${HOME:-}" ]]; then RC_HOME="$TARGET_HOME"; fi
PATH_LINE="export PATH=\"$RC_HOME/bin:\$PATH\""
ADB_LINE="export CORRAL_REAL_ADB=\"$ADB\""
# What the closing summary says about PATH comes from here, not from a list assumed above: a rc file
# that already carried the line is named as one that does, and one this run appended it to is named
# as what a NEW shell gets. A host with neither ~/.bashrc nor ~/.zshrc is told to add it itself —
# the installer does not guess a shell's startup file (A8 F1).
write_shell_exports
service_activate

suggest_companions
register_windows_app

if [[ $IS_WINDOWS -eq 1 ]]; then
  echo
  echo "==> Installed to $TARGET_HOME (platform: Windows, uname: $UNAME_S)"
  # The closing summary repeats the .bat outcome in the same honest terms as the install line: a
  # twin this run did not write is called unchanged, never installed.
  if [[ -n "$BAT_WRITTEN" ]]; then
    echo "Installed Windows shims: $(bat_list "$BAT_WRITTEN") ($BIN_DIR) — run corral from cmd.exe/PowerShell (PATH note at the end)"
  fi
  if [[ -n "$BAT_KEPT" ]]; then
    echo "Unchanged Windows shims: $(bat_list "$BAT_KEPT") ($BIN_DIR) — byte-identical to the bundle, NOT rewritten, so a call already running keeps its file"
  fi
  echo "Installed gradle gate (~/.gradle/init.d/corral-gate.gradle.kts -> $CORRAL_SHIM)"
  echo "Daemon:"
  case "$TASK_STATE" in
    onlogon)
      echo "  Scheduled Task CorralDaemon created; auto-starts at logon and is running now."
      ;;
    onlogon-created)
      echo "  Scheduled Task CorralDaemon created; auto-starts at logon (schtasks /run failed, so it is NOT running now)."
      ;;
    onlogon-norun-jar)
      echo "  Scheduled Task CorralDaemon refreshed (auto-starts at logon) but NOT started by this run:"
      echo "  the daemon that is already running holds the OLD jar and the port, so a second start would"
      echo "  only fail to bind. Stop the running daemon and re-run install.sh (see the summary below)."
      ;;
    once)
      echo "  Scheduled Task CorralDaemon created and running, but NOT auto-starting (the onlogon trigger needs elevation)."
      echo "  Run this from an elevated prompt to auto-start at logon:"
      echo "  $TASK_ELEV"
      ;;
    once-norun)
      echo "  Scheduled Task CorralDaemon created but NOT running (schtasks /run failed), and NOT auto-starting (the onlogon trigger needs elevation)."
      echo "  Run this from an elevated prompt to auto-start at logon:"
      echo "  $TASK_ELEV"
      ;;
    once-norun-jar)
      echo "  Scheduled Task CorralDaemon refreshed but NOT running and NOT auto-starting (the onlogon"
      echo "  trigger needs elevation). It was not started because the running daemon holds the OLD jar"
      echo "  and the port; stop that daemon and re-run (see the summary below)."
      echo "  Run this from an elevated prompt to auto-start at logon:"
      echo "  $TASK_ELEV"
      ;;
    sandbox)
      echo "  sandbox: no Scheduled Task CorralDaemon was created, replaced or deleted (--home $TARGET_HOME != \$HOME)."
      echo "  This installer started no daemon either."
      ;;
    foreign)
      echo "  This box already has a CorralDaemon task for another install (Task To Run: $TASK_ACTION)."
      echo "  This run did NOT repoint it and did not start it. It created no task for this install, so"
      echo "  this install's daemon was NOT started; start it another way (the foreground command below,"
      echo "  or a Scheduled Task you register yourself)."
      ;;
    unreadable)
      echo "  A Scheduled Task CorralDaemon may exist, but its Task To Run could not be read, so this run"
      echo "  did NOT create, replace or start anything (an action that cannot be shown to be this"
      echo "  install's is not this install's). This install's daemon was NOT started."
      echo "  Verify it yourself: schtasks /query /tn CorralDaemon /fo LIST /v"
      ;;
    *)
      if [[ $TASK_DENIED -eq 1 ]]; then
        if [[ $TASK_READ -eq 1 ]]; then
          echo "  A Scheduled Task CorralDaemon EXISTS (confirmed by schtasks /query; Status: ${TASK_STATUS:-unknown})."
          if [[ $TASK_BOTH_DENIED -eq 1 ]]; then
            echo "  This installer could not modify it: both /create attempts were refused (schtasks: Access is denied),"
            echo "  so it created no task and started no daemon."
          else
            echo "  This installer could not modify it: the /sc onlogon create was refused (schtasks: Access is denied) and"
            echo "  the /sc once fallback failed too, without an access-denied refusal. It started no daemon either way."
          fi
          case "$TASK_UNTOUCHED" in
            1) echo "  The task was left untouched: Task To Run, Schedule Type, Status and Last Run Time are the same before and after.";;
            0) echo "  WARNING: its Task To Run / Schedule Type / Status / Last Run Time changed between the two reads, so this run cannot claim it left the task untouched.";;
            *) echo "  The task could not be read before the attempt, so this run does not claim it was left untouched.";;
          esac
          if [[ "$TASK_STATUS" == "Running" ]]; then
            echo "  Status Running means a daemon may already be serving from it; this run did not start it."
          else
            echo "  The task is not Running now, and this run did not start it."
          fi
          echo "  From an elevated prompt, remove or replace it, then re-run install.sh:"
          echo "  schtasks /delete /tn CorralDaemon /f"
          echo "  $TASK_ELEV"
        else
          echo "  This session's schtasks /create was refused (Access is denied) and the task could not be read back"
          echo "  (schtasks /query failed too), so this installer cannot say whether CorralDaemon exists."
          echo "  It created no task and started no daemon."
          echo "  From an elevated prompt, check for it, then create or replace it and re-run install.sh:"
          echo "  schtasks /query /tn CorralDaemon /fo LIST /v"
          echo "  $TASK_ELEV"
        fi
      elif [[ $LAUNCHER_OK -eq 1 ]]; then
        echo "  Scheduled Task CorralDaemon was NOT created (schtasks failed) — the daemon was NOT started."
      elif [[ $LAUNCHER_UNSPELLABLE -eq 1 ]]; then
        echo "  corral-daemon.bat was NOT written (a path contains a \" or a %NAME% pair cmd.exe cannot spell),"
        echo "  so the Scheduled Task was NOT created and the daemon was NOT started."
      else
        echo "  corral-daemon.bat could NOT be written to $DAEMON_BAT (the write failed),"
        echo "  so the Scheduled Task was NOT created and the daemon was NOT started."
      fi
      if [[ $TASK_DENIED -eq 0 && -n "$TASK_ELEV" ]]; then
        echo "  Create it from an elevated prompt, then re-run install.sh:"
        echo "  $TASK_ELEV"
      fi
      ;;
  esac
  print_app_reg_summary
  echo "NOT done on Windows:"
  echo "  - no POSIX corral/adb shim (an extensionless 'adb' on the Windows PATH would shadow the real adb.exe)"
  echo "  - no systemd unit and no systemctl call (a per-user Scheduled Task runs the daemon instead)"
  if want_ui; then
    if [[ $UI_LAUNCHER_FAILED -eq 1 ]]; then
      echo "  - no corral-ui.bat launcher (it was NOT written; see the error above)"
      echo "    start the console instead: \"$JAVA_BIN\" -jar \"$CORRAL_HOME/corral-ui-all.jar\""
    else
      echo "  - no POSIX corral-ui shim and no app-grid launcher"
      echo "    (the Windows console launcher is ~/bin/corral-ui.bat)"
    fi
  else
    echo "  - no corral-ui console (not installed: --no-ui or corral-ui-all.jar was absent)"
  fi
  echo
  # On Linux the daemon gets CORRAL_ADB from the systemd unit's Environment=; Windows has no unit,
  # and Java cannot exec a bare `adb`, so the start command itself has to carry it or the daemon
  # comes up with devices:[]. One line per shell: cmd.exe needs `set "K=V"` and `&&`, PowerShell
  # needs `$env:K='V'` and the `&` call operator — neither form is valid in the other shell, so both
  # are printed rather than one ambiguous line.
  # Quoting: cmd.exe's `set "K=V"` keeps a path with spaces, `&`, `^`, `!`, `()` and a LONE `%`
  # intact — the outer quotes neutralize them (verified by running the printed line in a real
  # cmd.exe). Only a `"` or a `%NAME%` pair cannot be spelled there at all, and cmd_unspellable
  # says so instead of printing a command that silently sets a different value. PowerShell's paths
  # are single-quoted through ps_quote, so a `'` no longer ends the string (it produced "Unexpected
  # token") and `$`/`&`/`%` in a path stay literal.
  CMD_NOTE=0
  if cmd_unspellable "$WIN_JAVA" || cmd_unspellable "$WIN_JAR"; then CMD_NOTE=1; fi
  if [[ -n "$ADB" ]]; then
    cmd_unspellable "$WIN_ADB" && CMD_NOTE=1
    echo "Start the daemon in the foreground (CORRAL_ADB is what lets it see devices — pick your shell):"
    if [[ $CMD_NOTE -eq 0 ]]; then
      echo "  cmd.exe     set \"CORRAL_ADB=$WIN_ADB\" && \"$WIN_JAVA\" $DAEMON_FLAGS -jar \"$WIN_JAR\""
    fi
    echo "  PowerShell  \$env:CORRAL_ADB=$(ps_quote "$WIN_ADB"); & $(ps_quote "$WIN_JAVA") $DAEMON_FLAGS -jar $(ps_quote "$WIN_JAR")"
  else
    echo "Start the daemon in the foreground — no adb was found, so the command carries no CORRAL_ADB"
    echo "  and the daemon will report no devices (install platform-tools, or re-run with --adb PATH):"
    if [[ $CMD_NOTE -eq 0 ]]; then
      echo "  cmd.exe     \"$WIN_JAVA\" $DAEMON_FLAGS -jar \"$WIN_JAR\""
    fi
    echo "  PowerShell  & $(ps_quote "$WIN_JAVA") $DAEMON_FLAGS -jar $(ps_quote "$WIN_JAR")"
  fi
  if [[ $CMD_NOTE -eq 1 ]]; then
    echo "  cmd.exe     (no line above: a path contains a %NAME% pair or a \" that cmd.exe expands or"
    echo "               strips and cannot be escaped at the prompt — use the PowerShell line)"
  fi
  echo
  echo "Smoke-test from cmd.exe/PowerShell — add %USERPROFILE%\\bin to your PATH first (the PATH and"
  echo "  CORRAL_REAL_ADB exports this install wrote went to .bashrc/.zshrc only; cmd.exe/PowerShell never read them)."
  echo "  The daemon's configured port is $SMOKE_PORT:"
  echo "  curl -s http://127.0.0.1:$SMOKE_PORT/api/devices"
  echo "  corral devices"
  echo
  if [[ $SHIM_ACTIVE -eq 1 ]]; then
    echo "SDK adb shim is active — the SDK's platform-tools path is lease-gated."
  elif [[ $SHIM -eq 0 ]]; then
    echo "SDK adb shim is off (--no-sdk-shim, as requested) — absolute-path adb calls are NOT lease-gated."
  else
    echo "SDK adb shim is NOT installed on Windows — adb is NOT lease-gated by this install."
  fi
  if [[ $JAR_FAILED -eq 1 || $UI_JAR_FAILED -eq 1 || $UI_LAUNCHER_FAILED -eq 1 ]]; then
    INCOMPLETE=""
    if [[ $JAR_FAILED -eq 1 ]]; then INCOMPLETE="corral-daemon-all.jar"; fi
    if [[ $UI_JAR_FAILED -eq 1 ]]; then
      INCOMPLETE="${INCOMPLETE:+$INCOMPLETE and }corral-ui-all.jar"
    fi
    if [[ $UI_LAUNCHER_FAILED -eq 1 ]]; then
      INCOMPLETE="${INCOMPLETE:+$INCOMPLETE and }corral-ui.bat"
    fi
    echo
    if [[ $JAR_FAILED -eq 1 && $UI_JAR_FAILED -eq 1 ]]; then
      echo "==> Install INCOMPLETE — corral-daemon-all.jar and corral-ui-all.jar were NOT refreshed"
    elif [[ $JAR_FAILED -eq 1 || $UI_JAR_FAILED -eq 1 ]]; then
      if [[ $UI_LAUNCHER_FAILED -eq 1 ]]; then
        echo "==> Install INCOMPLETE — $INCOMPLETE"
      else
        echo "==> Install INCOMPLETE — $INCOMPLETE was NOT refreshed"
      fi
    else
      echo "==> Install INCOMPLETE — corral-ui.bat was NOT written"
    fi
    echo "Refreshed by this run: the Windows shims above ($BIN_DIR), the gradle init.d gate"
    if [[ $TASK_REFRESHED -eq 1 ]]; then
      if [[ $JAR_FAILED -eq 1 ]]; then
        echo "  and the CorralDaemon Scheduled Task (definition refreshed; NOT started — the running daemon holds the port)."
      else
        echo "  and the CorralDaemon Scheduled Task (definition refreshed)."
      fi
    else
      echo "  (The Scheduled Task was NOT refreshed — see the Daemon section above.)"
    fi
    echo "NOT refreshed:"
    if [[ $JAR_FAILED -eq 1 ]]; then
      echo "  $CORRAL_HOME/corral-daemon-all.jar — the running daemon holds it open, so this file is"
      echo "  still the OLD jar and the daemon is still serving the previous version."
    fi
    if [[ $UI_JAR_FAILED -eq 1 ]]; then
      echo "  $CORRAL_HOME/corral-ui-all.jar — the running console holds it open, so the console is"
      echo "  still the previous version."
    fi
    if [[ $UI_LAUNCHER_FAILED -eq 1 ]]; then
      echo "  $BIN_DIR/corral-ui.bat — the Windows console launcher was NOT written (see the reason above)."
    fi
    echo "Everything else is current. To finish:"
    if [[ $JAR_FAILED -eq 1 ]]; then
      echo "  - from an elevated prompt: schtasks /end /tn CorralDaemon (ends only the task's cmd.exe),"
      echo "    then stop the javaw.exe (or java.exe) whose command line runs corral-daemon-all.jar"
    fi
    if [[ $UI_JAR_FAILED -eq 1 ]]; then
      echo "  - quit the Corral console (it holds corral-ui-all.jar open)"
    fi
    if [[ $UI_LAUNCHER_FAILED -eq 1 ]]; then
      echo "  - fix the path or permission reason above so corral-ui.bat can be written"
    fi
    echo "  then re-run install.sh."
    echo "This run exits non-zero so a caller cannot read it as a completed upgrade."
  fi
else
# want_ui has already succeeded by here on POSIX (a failed console copy exits above), so naming the
# console in the summary cannot overclaim.

echo
# A8 F1: say exactly what landed, then the one line this shell needs. The dry run's largest
# untimed cost was a fresh shell finding no `corral` (and, with the SDK first on PATH, an ungated
# adb) because the installer never said to put ~/bin on PATH.
echo "==> Installed to $TARGET_HOME:"
echo "  CLI + adb wrapper: $BIN_DIR/corral, $BIN_DIR/adb"
if want_ui; then echo "  console: $BIN_DIR/corral-ui (jar in $CORRAL_HOME)"; fi
echo "  daemon jar: $CORRAL_HOME/corral-daemon-all.jar"
if [[ ":$PATH:" == *":$BIN_DIR:"* ]]; then
  echo "PATH: $BIN_DIR is already on this shell's PATH."
else
  echo "PATH: put $BIN_DIR ahead of the Android SDK, or 'adb' is the ungated one — one line:"
  echo "  export PATH=\"$BIN_DIR:\$PATH\""
  if [[ -n "$PATH_WRITTEN" ]]; then
    echo "  (appended to $PATH_WRITTEN, so a NEW shell has it; this shell still needs the line)"
  elif [[ -n "$PATH_RCS" ]]; then
    echo "  ($PATH_RCS already contain it, so a NEW shell has it; this shell still needs the line)"
  else
    echo "  (there is no ~/.bashrc or ~/.zshrc here to append it to — add the line to your shell's startup file)"
  fi
fi
echo "==> Installed. Smoke-test (daemon port $SMOKE_PORT):"
echo "  curl -s http://127.0.0.1:$SMOKE_PORT/api/devices"
echo "  corral devices | python3 -m json.tool"
if [[ $SHIM_ACTIVE -eq 1 ]]; then
  echo "SDK adb shim is active — adb reached through the SDK's platform-tools path is lease-gated"
  echo "  (gradle/AGP absolute-path calls to it included). An adb elsewhere on this host is not gated."
  if [[ -n "$SHIM_STASH" ]]; then
    echo "  An adb.real already at $ADB was not overwritten; it is kept as $SHIM_STASH"
  fi
elif [[ $SHIM -eq 0 ]]; then
  echo "SDK adb shim is off (--no-sdk-shim, as requested) — gradle/AGP absolute-path adb calls are NOT lease-gated."
else
  echo "SDK adb shim is NOT active — gradle/AGP absolute-path adb calls are NOT lease-gated."
  echo "  Install Android platform-tools, or pass --adb PATH to the real adb, then re-run to gate them."
fi
echo
echo "Adoption guide (CUTOVER.md beside this installer; at the repo root in a source checkout): install, the claim/lease/wait loop, Gradle builds, emulators, the console, updates and known limits."
echo "Then verify: corral doctor, corral devices, and one gated gradle installDebug allow/deny. Keep your old scripts backed up a week."
fi
# row 33 F4 / row 36: a Windows run that could not replace one or both jars still refreshed everything
# else, but it is NOT a completed upgrade. Keep that visible to callers ($? / CI) after the honest
# summary above.
if [[ ${JAR_FAILED:-0} -eq 1 || ${UI_JAR_FAILED:-0} -eq 1 || ${UI_LAUNCHER_FAILED:-0} -eq 1 ]]; then exit 1; fi
