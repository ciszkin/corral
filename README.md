<p align="center">
  <img src="corral.png" width="112" alt="Corral">
</p>

# Corral
### Two coding agents. One phone. No collisions.

Corral pools every Android device on your machine — USB, WiFi, emulators — and leases
each one to exactly one agent session. The second agent doesn't trample the first one's
test run: it queues, or it is turned away with a message that names the holder and the
two forms that work.

![Two agents, one device: lease, denial, queue](https://raw.githubusercontent.com/ciszkin/corral/main/docs/demo.gif)

[![ciszkin/corral MCP server](https://glama.ai/mcp/servers/ciszkin/corral/badges/score.svg)](https://glama.ai/mcp/servers/ciszkin/corral)

[Adopting Corral](CUTOVER.md) · [Security policy and threat model](SECURITY.md) ·
[Agent skill](skills/corral/SKILL.md) · Apache-2.0 ([LICENSE](LICENSE), [NOTICE](NOTICE))

## Try it without a phone

Once installed, `corral demo` starts a second, isolated daemon whose pool is simulated in process —
no adb, no SDK, no real device or home, no gates, nothing installed. It prints the URL, and the same
CLI and console point at it:

```sh
corral demo                              # 8799 unless taken; it prints the actual URL
CORRAL_URL=http://127.0.0.1:8799 corral devices
corral-ui --url http://127.0.0.1:8799
```

The console itself shows a persistent DEMO banner at the top of its window:

![The Corral console watching the demo pool](https://raw.githubusercontent.com/ciszkin/corral/main/docs/console.png)

Ctrl-C stops it and removes the demo home it made; [CUTOVER.md § Demo](CUTOVER.md#demo) has the
flags and the cleanup rules.

## Install (Linux, JDK 17+; Windows uses the same installer)

No clone and no Gradle: the release bundle carries both jars and the installer. One tag ships
both OS bundles — `corral-<version>-linux.zip` and `corral-<version>-windows.zip`, each with its
own `.sha256`; the commands below use the Linux one, so swap in `windows` on Windows and replace
`<version>` with the release version number you are installing (for example `0.2.0`, not the
`v`-prefixed tag). Check it against the published checksum, and
[read the installer first](https://github.com/ciszkin/corral/blob/v0.2.0/scripts/install.sh)
— it is the same `scripts/install.sh` the source tree uses. You need JDK 17+ and an
Android SDK with `platform-tools/adb`. The installer stops without usable Java, and it refuses
an `adb` that is not the SDK's — one that only resolves from `PATH`, such as the distro's
`/usr/bin/adb` — before anything is written, because it has to replace the SDK's `adb` with
the lease-gating wrapper. With no adb at all it installs with a warning and the daemon lists no
devices; `corral demo` needs no adb, SDK or phone.

```sh
curl -fsSLO https://github.com/ciszkin/corral/releases/download/v<version>/corral-<version>-linux.zip &&
curl -fsSLO https://github.com/ciszkin/corral/releases/download/v<version>/corral-<version>-linux.zip.sha256 &&
sha256sum -c corral-<version>-linux.zip.sha256 &&
unzip corral-<version>-linux.zip -d corral-<version> &&
(cd corral-<version> && ./install.sh --ui)
```

From a source checkout instead:

```sh
git clone https://github.com/ciszkin/corral && cd corral
./gradlew :corral-daemon:shadowJar :corral-ui:shadowJar
scripts/install.sh --ui          # --no-ui skips the console
```

The installer is user-scoped (no root) and idempotent: it puts the `corral` CLI, an `adb`
wrapper and the `corral-ui` shim on `~/bin`, shims the SDK's adb, drops the Gradle gate
and the agent skill, and starts the daemon at login. On Windows the same installer writes
`corral.bat` and `adb-wrapper.bat` to `%USERPROFILE%\bin` instead, with no SDK adb shim; when
the console is installed (`--ui`) on the `monitor` or `both` profile it also generates
`corral-ui.bat` there, the Windows console launcher. On Windows every non-sandbox install
registers Corral in the per-user Add/Remove Programs entry under `HKCU` (no elevation), and
when that console launcher exists it also creates Start Menu and desktop shortcuts pointing
at it; the `agent` profile gets the Add/Remove Programs entry only (no console launcher, so no shortcuts). See
[CUTOVER.md Windows app registration](CUTOVER.md#windows-app-registration).
The Windows daemon runs from `%USERPROFILE%\bin\corral-daemon.bat` through the
per-user `CorralDaemon` Scheduled Task as `javaw.exe` (falling back to `java.exe`), so an RDP
session disconnect does not stop it, while a logoff still ends the logon-only task; its stdout
and stderr (including startup refusals) append to `daemon.log` in the install home's `.corral`
folder (`~/.corral/daemon.log` for a default install), and the installer sets the task's
`ExecutionTimeLimit` to `PT0S` so Windows' 72-hour default cannot stop it. After a successful install
the installer can suggest optional companion tools (scrcpy, Tailscale, Android udev rules, jq and a
few hints); see [CUTOVER.md Companion tools](CUTOVER.md#companion-tools). `install.sh --help`
lists the flags; [CUTOVER.md § Windows](CUTOVER.md#windows) has the Windows detail.

It ends by listing what it installed and the one line this shell needs: `~/bin` has to be
ahead of the Android SDK on `PATH` (`%USERPROFILE%\bin` on Windows), or `adb` resolves to the
ungated one:

```sh
export PATH="$HOME/bin:$PATH"
```

The installer appends that line to `~/.bashrc`/`~/.zshrc` when either exists, so a new shell
already has it; a shell that is already open needs the line once. Then:

```sh
corral devices                   # live pool
corral doctor                    # per-layer health (not the Gradle gate — see CUTOVER.md)
corral lease --timeout 60 --type emulator -- ./gradlew connectedDebugAndroidTest
corral status                    # who holds what, and until when
```

### Services and connectors by profile and OS

One installer engine, one codebase: only the `both` profile (the default device host) installs a
daemon and therefore a service definition. `agent` (alias `--client`) and `monitor` install no
service, no daemon and no unit or Scheduled Task. `--profile both --no-ui` is the daemon-only
shape: the device host's daemon and service without the console.

| profile | service definition | connector | access file |
|---|---|---|---|
| `both` (device host) | POSIX: systemd **user** unit `~/.config/systemd/user/corral.service` generated from `scripts/corral.service`, enabled/restarted with `systemctl --user` (starts with the user session; use `loginctl enable-linger` for pre-login starts). Windows: `%USERPROFILE%\bin\corral-daemon.bat` plus the per-user `CorralDaemon` Scheduled Task (`/sc onlogon /rl LIMITED` primary, `/sc once` fallback when unelevated; a real Windows service is deferred to a later row) | TCP `127.0.0.1` by default; `CORRAL_BIND` can bind a trusted tailnet/LAN address (a specific address keeps `127.0.0.1` as well as a second connector, retried every 30 s if not yet available; `0.0.0.0`/`::` is a single all-interfaces connector; an off-loopback bind requires an access file). `CORRAL_UDS_PATH` in `daemon.env` adds an optional **POSIX-only** Unix-socket listener. Windows stays TCP-only: a Windows `daemon.env` that carries `CORRAL_UDS_PATH` warns, ignores it and falls back to TCP | `~/.config/corral/access` (0600 on POSIX; Windows inherits the profile ACL), both tokens, created before service activation |
| `agent` (`--client`) | none | none (device host points at a daemon with `--url`) | the daemon host's rule token, copied in; the installer never mints one (a supplied token is written to the 0600 file, replacing a differing stored line) |
| `monitor` | none | none | none (the monitor token is never persisted; the console takes it at launch) |

The access file is the sole credential channel, created and filled (missing lines only) **before**
the daemon service is activated on both POSIX and Windows, and read by the daemon, the CLI, the
`adb` wrapper and the console from the same path. No token ever reaches `daemon.env`, a unit's
`Environment=`/`EnvironmentFile=`, `corral-daemon.bat`, the Scheduled Task action, a shim, the
record, the rc files or a log. On Windows the file inherits the profile ACL rather than a POSIX
`0600` mode bit. On POSIX a `monitor` install ships no app-grid launcher
(`~/.local/share/applications/corral-ui.desktop` is not installed: it would be tokenless and could
never reach a token-mode daemon), so launch the console from a terminal with
`--monitor-token-stdin` (there is no token prompt, and the connection-dialog field cannot
bootstrap a fresh monitor).

On Windows the interactive console is launched by the generated `%USERPROFILE%\bin\corral-ui.bat`
(`~/bin/corral-ui.bat` from Git Bash): CRLF batch text that runs the absolute JDK path the
installer detected through `start ""` with `-jar` on the installed `~/.corral/corral-ui-all.jar`
and forwards `%*`; `start` lets the cmd console close immediately, and `exit /b 0` is intentional
(`start` masks a missing or broken javaw, which fails with no console error). It bakes no token
and no URL — the console resolves the configured URL from the `~/.config/corral/url` record.
`start` does not forward stdin, so the `--monitor-token-stdin` handoff pipes directly into the
pinned javaw binary instead (see the preset example below). `monitor` and `both` install it with
the UI; `agent` never installs a console or a launcher, and a
`--no-ui` run or one without `corral-ui-all.jar` installs neither. Re-run `install.sh` after a JDK
move or upgrade (the detected path is baked in). An unchanged `corral-ui.bat` is never rewritten
(same in-flight `.bat` rule as the twins), and uninstall removes it only while it still carries
the installer's marker; a hand-edited launcher is left alone and named.

## Wire an agent in

```sh
# in token mode /mcp wants the rule token: read it from the daemon host's access file
TOKEN=$(sed -n 's/^CORRAL_RULE_TOKEN=//p' ~/.config/corral/access)
claude mcp add --transport http corral http://127.0.0.1:8798/mcp \
  --header "Authorization: Bearer $TOKEN"
```

A bare `claude mcp add … /mcp` without `--header` is the legacy-local one-liner: only a daemon with
**no** access file accepts it.

Eight tools (`list_devices`, `queue`, `claim`, `free`, `renew`, `screenshot`,
`start_emulator`, `stop_emulator`), one identity per MCP session. With an access file present,
`/mcp` requires the rule token (`Authorization: Bearer <CORRAL_RULE_TOKEN>` from
`~/.config/corral/access`); monitors are refused on every call, `initialize` included, so a
tokenless call comes back `401`. The stdio MCP mode (`--stdio`) has no port and needs no token.
The installer also drops
the agent skill at `~/.agents/skills/corral/SKILL.md` — creating `~/.agents/skills` when the host
has none, so a fresh machine gets it from the one command — and links `~/.claude/skills/corral` at
it for Claude Code, which reads `~/.claude/skills/` instead. Any harness can drive the CLI verbs
directly.

## Device host

A second machine can run the agents against the phone on the first. The daemon host runs the
normal install and owns the devices, the leases and the adb server; a **device host** runs no
daemon and installs only the gates and a CLI pointed at that daemon:

```sh
./install.sh --client --url http://corral-lab:8798
# a loopback URL is the tunnel topology and needs the forwarded adb port:
./install.sh --client --url http://127.0.0.1:18798 --adb-socket tcp:127.0.0.1:15037
```

`--client` and `--url` are one feature and, for an install, both are required; either alone is a
usage error (`rc 2`). A loopback `--url` additionally requires `--adb-socket tcp:<host>:<port>`
(`rc 2` without it), because the installer cannot guess which port the tunnel forwards the daemon
host's adb server to. The client install writes the `adb` and `corral` shims to `~/bin` (the
`.bat` twins on Windows), the jar to `~/.corral/corral-daemon-all.jar`, the SDK adb shim on POSIX
(detection and `--no-sdk-shim` decide), the Gradle gate and `gradle-tasks`, the gate rules when
absent, and the record file `~/.config/corral/url` — always rewritten, with `CORRAL_URL=` and
`ADB_SERVER_SOCKET=` (`tcp:<host>:5037` for a remote host; the `--adb-socket` value for a loopback
tunnel) — plus `CORRAL_URL` / `ADB_SERVER_SOCKET` exports in `~/.bashrc`/`~/.zshrc` when they exist
(Windows writes the record only, with no rc line). It installs no systemd unit or Scheduled Task,
no console, no `daemon.env` and no screenshot observers; an existing host install is detected,
named, and left untouched. The CLI, the `adb` wrapper, `corral doctor` and a leased command read
both record lines when the environment does not override them, so a headless process that never
sourced an rc file still reaches the daemon host and its adb server. A device host's loopback URL
is a tunnel: it uses the explicit socket, and with no socket anywhere the wrapper and the CLI fail
closed rather than silently driving this machine's own adb server.

Corral ships the client, not the transport between the two machines. On a tailnet, set
`CORRAL_BIND` on the daemon host to listen on its tailnet address directly — no SSH or
`tailscale serve` proxy — and see [Remote access over Tailscale (no SSH)](CUTOVER.md#remote-access-over-tailscale-no-ssh)
for the config, client URLs and security notes; forward `5037` to the tailnet behind an ACL that
names who may connect (or keep the SSH-forward form below), then pass the host's MagicDNS name in
`--url`. On a corporate
VPN, forward both ports to the VPN interface and firewall each to named sources; `:5037` is raw
adb, so that path is weaker than a tailnet ACL. A loopback-preserving SSH forward also works —
the cross-machine path was verified that way, a Linux client against a Windows host, ending in an
app launch on the host's phone (`install.sh --client --url http://127.0.0.1:18798 --adb-socket
tcp:127.0.0.1:15037` with the two `ssh -L` forwards). Match the adb client and server versions: a
mismatched client kills the server. The transport is operator setup, not Corral code; the exact
commands depend on your Tailscale or VPN version.

Network reachability is a separate lever from the client install: `CORRAL_BIND` chooses which
interface the daemon listens on, and Corral never opens a firewall hole for you. See
[Reaching the daemon from other machines](CUTOVER.md#reaching-the-daemon-from-other-machines)
for the bind forms, scoped Windows and Linux firewall examples, recommended postures and the
troubleshooting order.

The daemon host's installer creates `~/.config/corral/access` (0600) with a **rule** and a
**monitor** token. A device host has no token of its own: copy the rule token into the same file
on each trusted agent machine (the installer prints where). The CLI, the `adb` wrapper, the
console and MCP-over-HTTP read it and send `Authorization: Bearer …`, so the existing flows keep
working without a new flag. Mint or rotate the monitor token — the one a read-only remote console
needs — with `corral access token mint|rotate [--role monitor]` on the daemon host; rotation is
revocation. Whoever holds the rule token can do everything the local owner can; do not hand it to
a machine you would not trust with the devices directly.

The gates are cooperative guardrails for a trusted team on a network you control, not a
boundary: they do not stop direct `:5037` traffic, `adb -H`, ddmlib, scrcpy, or a VPN member who
lies. The daemon's HTTP API is a boundary only in token mode, and only for that API.

### Non-interactive presets (unattended installs)

`install.sh` can be driven with no TTY and no prompts. A fully flagged install and an
answers-file install both exit 0 on success; every supplied answer is validated before the first
write, so a missing or invalid required answer exits non-zero with the install root untouched.

```sh
# preferred: a 0600 answers file keeps tokens off install.sh's command line and shell history
./install.sh --answers-file ./corral-answers.conf </dev/null
# the value flags still work, but the token is visible in ps / /proc/<pid>/cmdline and history
./install.sh --profile agent --url http://corral-lab:8798 \
  --adb-socket tcp:127.0.0.1:15037 --rule-token "$CORRAL_RULE_TOKEN" </dev/null
```

Flags: `--profile agent|monitor|both` (canonical names; `console` is accepted as an alias for
`monitor`), `--url URL`, `--adb-socket tcp:host:port`, `--rule-token TOKEN`,
`--monitor-token TOKEN`, and `--answers-file FILE` (alias `--answers`). The value flags
`--rule-token` and `--monitor-token` put the token on the installer's argv, where `ps`,
`/proc/<pid>/cmdline` and shell history can see it — use `--answers-file` unless you accept
that weaker channel (the answers-file path keeps the token off installer argv and passes it to
internal helper-tool commands such as `awk` only through the environment, never as argv). `--client` remains an
alias for `--profile agent`. Precedence is **flag > answers file > prompt (skipped with no TTY)
> default**; a blank flag does not shadow an answers-file value, and a disagreement names the
winner.

The answers file is an explicit path only — there is no implicit search or default location, and
it is parsed as `KEY=VALUE`, never sourced. Because it may carry tokens it must be mode `0600` on
POSIX (Windows inherits the profile ACL); a loose file is refused with `chmod 600 <file>` named.
Unknown keys, duplicate keys and malformed values are errors. Keys: `PROFILE` (or
`CORRAL_PROFILE`; `agent | monitor | both`), `CORRAL_URL`, `ADB_SERVER_SOCKET` (or
`CORRAL_ADB_SOCKET`), optional `CORRAL_RULE_TOKEN` and `CORRAL_MONITOR_TOKEN`, plus the row-108
`CORRAL_JAVA`, `CORRAL_ADB`, `CORRAL_JAR`, `CORRAL_UI` and `CORRAL_SDK_SHIM` keys.
`agent` requires URL + adb socket; `monitor` requires URL (a monitor token is optional at
install: the installer never persists or uses it); `both` defaults to the loopback URL and local
adb socket.

Tokens follow the row-86 boundary: on `both` the rule token is supplied or generated with the
row-86 generator and stored only in the existing 0600 `~/.config/corral/access` (fill-missing-only;
an existing token is never overwritten), while an `agent` never mints a token — with none supplied
no access file is written and the summary says to copy the daemon host's `CORRAL_RULE_TOKEN`, and a
supplied token is written to the 0600 file (replacing a differing stored line rather than being
silently ignored). No token ever appears in `daemon.env`, a unit's `Environment=`, a shim, the
record, the rc files or a log. The monitor token is **never persisted**, including on a monitor
box: a supplied token is only shape-checked in memory, the installer writes no file, `daemon.env`,
`Environment=` or process environment for it, and a monitor preset without one is valid. With a
preset, the selected profile's URL and adb socket are baked into the CLI/console record
`~/.config/corral/url` (so a monitor box's console resolves the configured URL); a non-interactive
monitor launch supplies the monitor token on stdin through the console's transient channel:

```sh
printf '%s\n' "$TOKEN" | ~/bin/corral-ui --monitor-token-stdin
# Windows monitor / both: pipe directly into the javaw the launcher pins, not the .bat
# (<javaw-path> and <ui-jar> are printed by the installer summary)
printf '%s\n' "$TOKEN" | "<javaw-path>" -jar "<ui-jar>" --monitor-token-stdin
```

A run with no preset flag and no `--answers-file` takes the original install path unchanged, so
existing local installs stay byte-identical.

### Remote monitor over TLS

The console can observe from another machine on the operator's tailnet. The daemon itself stays on
`127.0.0.1`: the pinned Ktor CIO engine has no HTTPS, so a TLS terminator (Caddy or nginx) fronts
the loopback listener and TLS is mandatory on that hop.
`CORRAL_REMOTE_ENABLE=on` is a reserved
fail-fast tripwire, not a listener: the daemon refuses to start and says so rather than pretending
to own a TLS listener. With no usable rule+monitor tokens in the access file it refuses first and
names the file (never expose without tokens); with both tokens present it still refuses because no
in-daemon TLS listener exists, and names the loopback-plus-terminator path above. The key accepts
`on`/`off` (default `off`) in `daemon.env` or `PUT /api/config`.

```caddyfile
# Caddyfile on the daemon host: automatic HTTPS for the tailnet name
corral-lab.tailnet-name.ts.net {
    reverse_proxy 127.0.0.1:8798
}
```

```sh
# nginx equivalent: terminate TLS, preserve the loopback Host, forward Authorization untouched
location / {
    proxy_pass http://127.0.0.1:8798;
    proxy_set_header Host 127.0.0.1:8798;
    proxy_set_header Authorization $http_authorization;
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection "upgrade";
}
```

Then on the monitoring machine point the console at `https://corral-lab.tailnet-name.ts.net`.
On startup the console takes its session bearer from the `CORRAL_RULE_TOKEN` line of
`~/.config/corral/access` (or `-Dcorral.access.file`) — or, for an unattended monitor launch,
one monitor-token line read from stdin with `--monitor-token-stdin` into memory only; it reads no
token from its environment and does not read `CORRAL_MONITOR_TOKEN`. The connection editor (opened from the status-bar endpoint)
has the **Access token (remote monitors)** field. It is session-only (held in the dialog's
memory, never written to `ui.conf`); **Test connection** sends it as `Authorization: Bearer …`
for that probe alone (an empty field probes tokenless), while **Save/Apply** is the only action
that puts it into the live session. A fresh machine-B monitor is fail-closed MONITOR (including
when `/api/whoami` answers `role: "monitor"`), so the dialog shows no Save/Apply and this build
has **no session-only apply path** for the monitor token — bootstrapping a fresh remote monitor
from the dialog field alone does not work yet; that is the remaining gap. Once a session holds the
monitor bearer, the console shows MONITOR with "enforced by the daemon", hides the mutating
controls, and the daemon refuses the same calls server-side. Screenshots are denied unless the
access file grants the serial:
`CORRAL_MONITOR_SCREENSHOTS=serial-a,serial-b` (`*` = all). `?owner=` is ignored for monitors.

Do not put a proxy in front of a daemon with **no** access file: that is legacy-local mode and is
exposed by construction. Run the installer first (it creates `~/.config/corral/access`); tokenless
requests are then `401` even on loopback, so a proxy that drops `Authorization` exposes nothing.

`CORRAL_UDS_PATH=/run/user/1000/corral.sock` adds an optional local Unix-socket listener on POSIX;
Windows keeps TCP loopback only — a Windows `daemon.env` carrying `CORRAL_UDS_PATH` is warned
about and ignored, and the daemon falls back to the loopback TCP listener (no UDS connector is
ever created on Windows). The fallback ladder is: tailnet + TLS terminator + tokens
(recommended), SSH tunnel + tokens, another operator proxy with header passthrough, and otherwise
do not expose the daemon. See [SECURITY.md](SECURITY.md) for the full trust model.

On the console, the status-bar endpoint opens the connection editor. It previews the exact two
record lines and writes them only when **Apply to this machine's
gates** is checked — record first, then `ui.conf`, then reconnect; with the toggle off, Save is
`ui.conf`-only. A `CORRAL_URL` or `ADB_SERVER_SOCKET` in the console's own environment still wins,
so the editor warns about it instead of rewriting it, and re-running the installer always rewrites
the record.

On an agent machine, Doctor's **Re-check** also runs the installed `corral doctor` and shows the
client link as separate fact rows (record, socket in force, adb server, daemon link, versions) with
the CLI's socket text verbatim; the console never makes its own adb-socket decision and never
writes the record. A Host-guard refusal is its own row, not "daemon unreachable", and a plain host
install keeps today's daemon-side Doctor unchanged.

## Why not just `ANDROID_SERIAL`?

Because that only binds callers that cooperate, and agents don't. Corral decides at exec
time, with three layers on POSIX: an `adb` wrapper on `PATH`, an SDK
`platform-tools/adb` shim for absolute-path callers, and a Gradle `init.d` gate — AGP never
runs the adb binary, so only a build-level gate can stop an `install*` /
`connected*AndroidTest`. A Windows install has two of those layers (the `.bat` wrapper and
the Gradle gate), because the SDK's `adb.exe` is not shimmed. Leases are FIFO-queued,
TTL-bounded, pid-liveness-aware, persisted in SQLite and audited, and a denial is
self-teaching rather than a mystery. The wrapper's rules live in one editable file,
`~/.config/corral/rules`, and a missing one fails closed. Repair is automatic: while the
daemon runs it checks the SDK adb shim every 10 seconds
and restores it after an SDK update, keeping the updated binary as `adb.real`; if the
daemon was stopped at the time, it heals at the next start. Re-running the installer is
the manual fallback, not a routine step. `corral doctor` reports each layer it can
inspect; the Gradle gate is the one it cannot see.

## Status — plainly

| | |
|---|---|
| Linux | verified: four Gradle modules, five suites (module tests, wrapper, e2e, install, demo), Linux CI plus a host |
| Windows | host-verified on one box; **two gate layers, not three** ([CUTOVER.md § Windows](CUTOVER.md#windows)) |
| macOS | **no installer** — the daemon and CLI are portable Java, packaged and verified nowhere |
| Gate | exec time: a client that bypasses the wrapper, the SDK shim and Gradle is outside it |
| Identity | local gate path is cooperative (self-declared owner, not authentication); in token mode HTTP/WS/MCP are bearer-authenticated — two daemon-generated tokens (rule, monitor) in a 0600 access file; without that file the old cooperative local model applies |
| Reviews | 52 independent review passes, all findings closed; the count at the first release, with later gates recorded in corral-docs |
| Console | Compose Desktop, verified on JDK 17 (Linux) and JDK 25 (Windows, [§ Windows](CUTOVER.md#windows)); other very new JDKs untested |
| Loopback | the daemon binds `127.0.0.1` by default; `CORRAL_BIND` can bind a trusted tailnet/LAN address directly ([§ Remote access over Tailscale (no SSH)](CUTOVER.md#remote-access-over-tailscale-no-ssh)); in token mode every request needs a token, and the proxy path is an operator TLS terminator ([§ Remote monitor over TLS](#remote-monitor-over-tls)) |
| Remote monitor | operator TLS terminator (Caddy/nginx) in front of loopback or a trusted-network `CORRAL_BIND`, monitor token, screenshots only by explicit per-serial grant |
| License | Apache-2.0 |

**Versions.** The tag is the only source: a release jar reports the tag it was built from
(`0.2.0`), a source build reports `git describe --tags --match v*` — that tag, or
`<tag>-<n>-g<sha>` past it — and only a tree with neither a reachable `v*` tag nor
`CORRAL_VERSION` (a jar built outside git, or a tagless clone) reports `0.0.0-dev`, which
the console shows as-is. An installer zip is named `corral-<version>-<os>.zip` (`linux` or
`windows`) from the version the built jars themselves report, so the archive name and the jars
cannot disagree; both OS assets ship from the one `v<version>` tag.

## Where the detail lives

- [CUTOVER.md](CUTOVER.md) — install, the claim/lease/wait loop, selectors, Gradle
  builds, emulators, the console, configuration, `doctor`, updates and uninstall.
- [Known limits](CUTOVER.md#known-limits) — the absolute-path adb exception, cooperative
  identity, loopback and a device host's operator-built transport, Linux-only service paths.
- [Behaviour reference](CUTOVER.md#behaviour-reference) — the gates and their rules, the
  pool, the HTTP/WS/MCP surface, the config API and self-healing.
- [Repository shape and build](CUTOVER.md#repository-shape-and-build) — the four modules,
  the build, the five test suites.
- [Updates](CUTOVER.md#updates) — the daily check, the kill switch, and what an apply does
  to a running daemon or console.
- [SECURITY.md](SECURITY.md) — the trust boundary, including what the release checksum
  does and does not prove.
