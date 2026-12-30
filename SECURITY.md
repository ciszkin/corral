# Security Policy

## Reporting a vulnerability

Please report suspected vulnerabilities privately through a
[GitHub security advisory](https://docs.github.com/en/code-security/security-advisories/guidance-on-reporting-and-writing-information-about-vulnerabilities/privately-reporting-a-security-vulnerability)
on this repository (Security → "Report a vulnerability"). Do not open a public
issue for a security problem. There is no email address for reports.

## Threat model

Corral has two modes, decided by one file. **Legacy-local mode** (no
`~/.config/corral/access`) is the original cooperative world: identity is
self-declared (`CORRAL_OWNER`, or a value derived from process ancestry) and the
daemon believes it. That is a rail against accidental or unaware snooping on a
shared host — keeping one agent session off another session's device — not an
authentication mechanism, and it does not defend against a client that lies
about its identity.

**Token mode** (the access file exists, which the installer creates) is
Corral's authentication boundary: every HTTP route, the `/ws/events` upgrade
and every `/mcp` call requires `Authorization: Bearer <token>`, including on
loopback. Tokens are two daemon-generated 32-byte secrets in the 0600 file
`~/.config/corral/access`:

| principal | token key | what it may do |
|---|---|---|
| **rule** | `CORRAL_RULE_TOKEN` | everything a local owner does: leases, `PUT /api/config`, emulator control, `/mcp`, screenshots under the local policy |
| **monitor** | `CORRAL_MONITOR_TOKEN` | read the eight-route monitor surface only (devices, status, doctor, queue, check, emulators-GET, update-GET, `/ws/events`); screenshots only with an explicit per-serial grant; no config, no leases, no emulator control, no `/mcp` |

Authorisation is one deny-by-default interceptor over the application
pipeline: authenticate first (`401`), then look the method+route up in an
enumerated table (`403` for an unknown route or method even for rule), then
check the principal's capability (`403`). `401` and `403` stay distinguishable.
A monitor's screenshot decision is object-level: the requested serial must be
listed in `CORRAL_MONITOR_SCREENSHOTS` (or `*`), and the cooperative `?owner=`
query string is ignored for monitors — the installer-seeded `corral-ui`
observer string grants a monitor nothing. Rotation is revocation:
`corral access token rotate` rewrites one line, the daemon reloads it on the
next request, tokens that vanished get `401`, and WS/MCP sessions bound to the
old generation are closed.

The mode itself is latched when the daemon starts, and only a restart changes
it. An access file present at startup keeps the gate on for the life of the
process: deleting the file at runtime does **not** fall back to legacy-local
(the last loaded table stays in force, so existing tokens keep answering `401`
or `403` exactly as before, and a fresh token only works once the file is back
and the daemon has reloaded it). Starting with no access file is equally
sticky — legacy-local until a restart — which is why a fresh install creates the
file before the unit starts, and why enabling token mode on a running daemon
means restarting it.

The access file is the only persistent credential channel. Tokens are never persisted to
`daemon.env`, `Environment=`, `corral-daemon.bat`, the Scheduled Task action or the daemon's or
console's process environment; the Windows interactive console launcher `~/bin/corral-ui.bat`
carries no token and no URL — it starts the detected absolute javaw with `start ""` and `-jar`
on the installed `corral-ui-all.jar` and exits 0 at once (`start` masks a bad javaw path).
Piped stdin for `--monitor-token-stdin` bypasses `start` and goes directly to that javaw binary,
so the monitor token still reaches the console only transiently in memory. systemd's own `LoadCredential=` guidance is satisfied in
substance by the 0600 home
file (a credential-file bind mount is deferred hardening). The installer creates and fills the
file (missing lines only) **before** activating the daemon service on both POSIX and Windows; on
Windows it inherits the profile ACL rather than a POSIX `0600` mode bit, so restrict the profile
as you would any profile-resident secret. A process that can read the file already has the
daemon's full authority, which is why the two-role split matters: hand only the monitor token to
a remote console. On the install command line the unattended value flags `--rule-token` and
`--monitor-token` place the token in `install.sh`'s argv, which `ps`, `/proc/<pid>/cmdline` and
shell history can observe — a weaker channel than the 0600 answers file (the documented channel)
or the console's stdin handoff. The answers-file path keeps the token off the installer's command
line and off internal helper-tool argv: internal helpers such as `awk` read it from the
environment for that one invocation only while writing the 0600 file; the interactive
`corral install` passes a prompted rule token to the child installer in its environment for that
run only, not on the installer's command line.

Only profile `both` (the device host) installs a daemon and therefore a service definition —
the systemd user unit on POSIX or `corral-daemon.bat` plus the per-user `CorralDaemon` Scheduled
Task on Windows; `agent` (`--client`) and `monitor` install no service, daemon or unit, and
`--profile both --no-ui` is the daemon-only shape. On Windows the daemon runs as `javaw.exe`
(falling back to `java.exe`) so an RDP session disconnect does not stop it, and its stdout and
stderr (including startup refusals) append to `daemon.log` under the install home's `.corral`
folder; the installer sets the task's `ExecutionTimeLimit` to `PT0S` (Windows' default 72 hours
would stop the daemon). The log carries startup and SLF4J lines only, no tokens. The Windows console launcher `~/bin/corral-ui.bat`
is installed for `monitor` and `both` with the UI only; `agent` installs no console or launcher.
On Windows the installer also registers Corral per-user, with no elevation, in the current
user's Add/Remove Programs entry under `HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\Corral`
for every non-sandbox profile, and creates Start Menu and desktop shortcuts only when that
console launcher exists (`monitor` and `both` with the UI; `agent` has no shortcuts; a sandbox
`--home` install registers nothing). A platform-service interface inside the one
installer engine owns install and uninstall for each OS, so POSIX never touches a Scheduled Task
and Windows never touches a systemd unit or invokes `systemctl`.

The console's role banner, hidden mutating controls and local `CORRAL_UI_ROLE`
override are UX only, never a boundary: in token mode the daemon refuses the
same mutating routes with `401`/`403` regardless of what the console shows. In
legacy-local mode (no access file) those controls are a convention, as the
console's "not enforced" banner says.

The daemon binds `127.0.0.1` by default, and a local CLI talks to it over loopback.
`CORRAL_BIND` can bind a trusted tailnet/LAN address instead (see CUTOVER.md,
*Remote access over Tailscale (no SSH)*); the access-token gate stays mandatory there. The
daemon's `Host` guard refuses with `403` any host that is not loopback, an IP literal assigned
to one of the machine's interfaces, or the machine's own hostname (with or without domain
suffix), so it cannot be driven by DNS rebinding from a browser. In token mode that guard is a
second line: a tokenless request is `401` even from loopback, so a forwarding proxy cannot turn
a monitor into a rule client.

The lease gate is enforced in three independent layers on POSIX (two on Windows, where there is
no SDK `adb.exe` shim), and each has a known bypass:

- the `adb` wrapper earlier on `PATH` — bypassed by invoking a different adb
  (for example a static build with its own copy) without going through `PATH`;
- the SDK `platform-tools/adb` shim — this gate only covers the adb inside
  the SDK's `platform-tools` directory, so a client that invokes some OTHER
  adb by absolute path (a static build's own copy, for instance) is outside
  this gate as well as the wrapper's. This is a documented, acknowledged
  exception, not an oversight;
- the Gradle `init.d` gate, which pre-flights `install*` /
  `connected*AndroidTest` tasks because AGP bypasses the adb binary — bypassed
  by a build that does not use the installed Gradle gate.

Three more bypasses are common enough to name, because they are the ones a
developer hits without meaning to:

- **ddmlib clients that talk to the adb server on `:5037` directly.** Android
  Studio's Run/deploy, Logcat and Device Explorer do exactly this: no adb
  binary, no Gradle install task, so all the layers miss them.
- **`platform-tools/adb.real`**, the real binary that sits beside the SDK shim.
  Anything that names it by absolute path is outside the shim layer (and, when
  it does not go through `PATH`, the wrapper too).
- **the console's scrcpy live view.** scrcpy resolves adb itself (a static build
  ships its own), so that one path generally sits outside all of them. The
  view is read-only by construction — `--no-control` (which also drops
  drag-and-drop install/push), `--no-clipboard-autosync`, `--no-audio` — so an
  observer can watch a leased device but not type into it.

None of these layers — including the ones above — is a security boundary against
a hostile local process; they are guardrails for cooperating agents and humans,
and a client that goes around adb entirely is outside all of them. The token
gate described above is a different mechanism: it authenticates HTTP/WS/MCP
callers, not adb traffic, and it does not change what a local process can do to
the devices directly. The monitor token does not keep a machine with network
reach to the adb server off the devices — the exec-time gates remain
cooperative, and adb traffic is not token-gated.

### Build provenance visibility

Build provenance is observational data, not a gate. The wrapper records the build it
installed and a screenshot request can compare that expectation against the device, but a
mismatch is a warning only: provenance never changes an exit code, never sets the MCP
`isError` flag, and never blocks an install, claim or screenshot.

**What it can see.** Only installs issued through the adb wrapper / POSIX SDK shim
(`scripts/adb-wrapper`, installed as the SDK `platform-tools/adb` shim or on `PATH`) are
observed. Invisible: AGP/ddmlib (Gradle installs, Android Studio),
`platform-tools/adb.real`, other adb binaries, direct adb-server clients, scrcpy, and the
Windows `adb-wrapper.bat` in v1 (not instrumented). Out-of-band installs are never claimed
as seen: `expected` is `null` only when nothing was recorded, and a fresh serial or a
daemon restart reports `untracked` (information, not a warning).

**Storage and lifetime.** Expected-install records live in daemon memory only (no
database, no file). A daemon restart drops them and devices report `untracked` until a new
install passes through the wrapper. Records are not reset on claim or free, so
expectations survive handoff; they are never shared across serials, and are capped at the
4 most recent distinct packages per serial.

**Access.** `GET /api/devices/{serial}/build-provenance` uses the same per-serial
screenshot grant (`SCREENSHOT` capability) as `GET /api/devices/{serial}/screenshot`: a
monitor without the serial's screenshot grant gets `403`, and unauthenticated calls in
token mode get `401`. `POST /api/devices/{serial}/installs` is `LEASE_WRITE` (rule token
only, monitors `403`). Demo and unconfigured daemons answer empty provenance with no adb
call.

**Best effort.** A failed `dumpsys` read yields `unreadable`, never `stale`; a failed
install (non-zero adb exit) records nothing; a missing `aapt` records nothing and does not
fail or slow the install; the install POST uses the rule token via the curl stdin config
(never argv) and a 2 s bound.

## A device host crosses the machine boundary

A device host runs the gates and the CLI but no daemon; its agents reach a daemon on another
machine over a transport the operator builds. The client install is cooperative in the same way
the gates are: the `adb` wrapper and Gradle gate still run on the device host (and the SDK shim
too on POSIX), and the CLI derives `ADB_SERVER_SOCKET` so adb talks to the host's adb server.

In token mode the HTTP surface is a real boundary. The installer does **not** mint a client token:
the daemon host generates the access file, and the operator copies its `CORRAL_RULE_TOKEN` to
`~/.config/corral/access` (0600) on each trusted agent machine. The CLI, the `adb` wrapper, the
console and MCP-over-HTTP all read that file and present the token. **Whoever holds the rule token
is the rule boundary** — giving it to an untrusted machine re-creates the risks of remote device
control without that model's protections. Grant only the monitor token where read-only is enough.

Three paths cross the machine boundary without passing the client-side gates:

- **direct `:5037` traffic** to the forwarded adb server — ddmlib clients, `adb -H`, a static adb
  build, and scrcpy resolving its own adb. The `5037` forward is raw adb and carries no lease
  check;
- **an agent that ignores the wrapper, the shim and the Gradle gate**, for example an adb named
  by an absolute path or another copy;
- **a member of the VPN or tailnet who lies about their address or is compromised** — the ACL
  trusts the network identity it is given.

The daemon itself **has no built-in TLS listener**: the pinned Ktor CIO engine has no HTTPS
(`CIOApplicationEngine` throws `UnsupportedOperationException: CIO Engine does not currently
support HTTPS` for an SSL connector), so shipping a built-in TLS listener would mean either lying
about transport or adding an engine dependency the plan did not budget. Remote access is either
an operator TLS terminator — Caddy or nginx — in front of the loopback listener, or a direct
`CORRAL_BIND` on a trusted private network (Tailscale/LAN) where the mesh supplies transport and
ACLs; in both cases the bearer tokens gate every request, loopback included.
`CORRAL_REMOTE_ENABLE=on` (the `daemon.env` / config key, default `off`)
therefore fails fast at startup with an explanation rather than pretending a listener exists: with
no usable rule+monitor tokens it refuses first and names the access file, and with both tokens
present it still refuses because CIO has no HTTPS, naming the loopback-plus-terminator path. The
supported deployments are:

- Caddy automatic HTTPS (or nginx with an operator certificate) proxying to `127.0.0.1:8798`, with
  `Authorization` forwarded untouched and the loopback `Host` preserved;
- a direct tailnet bind: `CORRAL_BIND` set to the tailnet IP or host name (or `0.0.0.0` only on a
  host whose every interface is a trusted private network). The `Host` guard still accepts only
  loopback, local-interface IP literals, and the machine's own hostname; the token gate is
  unchanged and mandatory. Never bind off-loopback without an access file (legacy-local mode);
- the remote console connects to the proxy's `https://` name or the tailnet address and presents
  the **monitor token**;
- because tokenless loopback is `401` in token mode, a proxy that strips the header exposes
  nothing. The residual risk is a proxy or an off-loopback `CORRAL_BIND` placed on a daemon with
  **no access file** (legacy-local mode): that is exposed by construction, so run the installer
  (it creates the file) before exposing it.

Firewall rules are operator configuration and part of the exposure boundary:
Corral never opens a host firewall hole. Scope any inbound allow rule to the minimum client set
that needs the daemon (one operator's Tailscale IP, or a narrow LAN host range) on the daemon port
(default
`8798`), and bind `CORRAL_BIND` to the specific interface that network uses rather than
`0.0.0.0`. The least-exposure example posture is one remote operator over Tailscale: bind the
daemon's Tailscale IP and allow only that operator's Tailscale IP. Avoid combining a blanket
`0.0.0.0` bind with an allow-any rule; see CUTOVER.md,
[Reaching the daemon from other machines](CUTOVER.md#reaching-the-daemon-from-other-machines),
for the commands and troubleshooting order. Check the host firewall's current default before
relying on a scoped rule: Fedora and the RHEL family ship firewalld active, and Fedora
Workstation's `FedoraWorkstation` zone already allows `1025-65535/tcp` from any source. On such a
host remove the broad range or move the bound interface to a stricter zone, then add the rich
rule with `--zone=<zone>`; the default zone may not be the interface's zone, and an unqualified
rich rule lands in the default zone. A zone with `target: ACCEPT` and no catch-all reject/drop
rich rule (`rule` with only optional `priority=...`, `log`/`audit`, and `reject`/`drop` with
optional `type=...`/`limit value=...`, a `family=` matching the bind's address family, and no
source, destination, port, service, protocol, ICMP, forward-port or masquerade element)
accepts all traffic from any source; `corral doctor` warns
`zone <zone> accepts all traffic from any source` and points to moving the interface to a
stricter zone rather than a rich rule. A catch-all reject/drop rich rule (such as Fedora's
`nm-shared` `rule priority="32767" reject`)
closes the zone, so no target warning is printed. On Windows, `corral doctor` reports each
active profile's `FirewallEnabled`, `BlockAllInboundTraffic` and `DefaultInboundAction` first
and warns when the profile firewall is off, when `DefaultInboundAction` is allow (`1`), or when
block all inbound is on; the default-allow warning reads
`default inbound allow: the daemon is reachable from any source`. With a specific `CORRAL_BIND`
only the bind interface's connection profile (`Get-NetConnectionProfile`) drives those warnings
and their `(profile ...)` attribution; `0.0.0.0`/`::` and a failed mapping fall back to all
active profiles. Allow-rule summaries in overridden states print as `info` with
`(not in effect while ...)` instead of `ok`. Block rules follow the state logic too: firewall off
makes them `info` with no fix, and under default-inbound allow a block rule decides for the
port, so doctor suppresses the exposure warning. The fix then uses the default-action route in
order: set the profile's default inbound action to Block (elevation needed:
`Set-NetFirewallProfile -Profile <profile> -DefaultInboundAction Block`), remove or disable the
block rule only after that, then add the scoped allow rule; alternatively narrow the block
rule's RemoteAddress so it excludes the client. A rule remote scope of `Internet` counts as any
source.

Unattended installs (`install.sh --profile …, --answers-file`) keep the same credential boundary:
the answers file is operator input at an explicit path, parsed (never sourced) and required to be
mode `0600` on POSIX because it may carry tokens — delete it after the install. The rule token is
supplied (or, on `both`, generated) and stored only in the 0600 access file; an `agent` install
never mints a token and writes no access file unless one is supplied. The monitor token is never
persisted (including on a monitor box) and is optional at install: a supplied one is shape-checked
in memory only, no token reaches `daemon.env`, `Environment=`, a shim, the record or the process
environment, and an unattended console launch supplies it on stdin via
`--monitor-token-stdin`. Passing either token through the value flags instead of the answers file
exposes it on `install.sh`'s argv (visible in `ps`, `/proc/<pid>/cmdline` and shell history), so
the 0600 answers file is the documented channel (the answers-file path keeps the token off the
installer's command line and off internal helper-tool argv, passing it to helpers such as `awk`
only through the environment for that one invocation while writing the file). On Windows the same transient
channel is `printf '%s\n' "$TOKEN" | "<javaw-path>" -jar "<ui-jar>" --monitor-token-stdin` (the
javaw path pinned by the launcher; `<javaw-path>` and `<ui-jar>` are printed by the installer
summary); the generated `corral-ui.bat` contains no token and no URL (the console reads the URL
from the record), and uninstall removes it only while it carries the installer's marker.

An optional `CORRAL_UDS_PATH` adds a POSIX-only Unix-socket listener locally; Windows keeps TCP
loopback only and a Windows `daemon.env` carrying `CORRAL_UDS_PATH` is ignored with a named
warning, falling back to the loopback TCP listener (no Unix-socket connector is ever created on
Windows). The installer does not write `CORRAL_UDS_PATH` by default. `CORRAL_BIND` (default
`127.0.0.1`) can bind a trusted tailnet/LAN address directly; run Corral on a
Tailscale/WireGuard tailnet and treat the mesh as the host authenticator: the mesh authenticates
machines and its ACLs restrict reach, the bearer token decides the role, and if neither a trusted
tailnet/LAN nor TLS is acceptable, do not expose the daemon.

### Machine whitelist (tailnet trust)

Token mode has an optional second way to authenticate a remote machine: a
named-machine whitelist in `~/.config/corral/whitelist.d/`. It is additive and
off by default: with no `whitelist.d` directory, every request resolves exactly
as before, the access file and its bearer tokens are untouched, and
legacy-local mode is unchanged (zero migration). The whitelist is consulted
only in token mode; it never turns token mode on or off.

**Entries.** `whitelist.d` holds one 0600 `KEY=VALUE` file per machine, named
after the machine: `<name>` is 1-63 characters of `a-z`, `0-9`, `.`, `_`, `-`,
starting with a letter or digit. The grammar is the same tolerant grammar as
the access file (trim, strip `#` comments, ignore malformed lines, tolerate
surrounding quotes), and the file is the source of truth: owner hand-edits are
allowed. `corral machines ...` and the rule-only `/api/machines` API write it
atomically (temp file plus rename; `0600` on POSIX, the profile ACL on
Windows), preserving comments, unknown keys and malformed lines. Keys:
`CORRAL_MACHINE_NAME` (must equal the file name), `CORRAL_MACHINE_IP` (an IPv4
or IPv6 literal, normalized; never a hostname), `CORRAL_MACHINE_ROLE` (`monitor`
or `rule`), `CORRAL_MACHINE_ENABLED` (`false` disables; anything else,
including absent, is enabled), and the informational `CORRAL_MACHINE_CREATED`,
`CORRAL_MACHINE_HOSTNAME` and `CORRAL_MACHINE_NOTE`. `HOSTNAME` is never
matched. A file with a mismatched name, an unparseable IP or an unknown role is
ignored, not trusted.

**Matching and bearer precedence.** A presented bearer that resolves to a
principal wins outright over a whitelist match. Only when there is no valid
bearer does the daemon consider the connection's source address: an enabled
entry whose exact normalized IP equals that source, and whose source is not
loopback, yields a machine principal with the entry's role and machine name.
Matching is exact IP only: no CIDR, wildcards, hostnames or DNS resolution.
Loopback (`127.0.0.0/8`, `::1`) never matches, so local processes cannot
inherit a machine role. `X-Forwarded-For` and other forwarding headers are
never trusted; the source is the socket peer address only. An unknown, disabled
or loopback source with no valid bearer falls through to today's token path
(`401` in token mode, or `403` after authentication on a disallowed route). A
`monitor` machine keeps the same read-only restrictions as the monitor token;
its screenshots still consult the access file's global
`CORRAL_MONITOR_SCREENSHOTS` grant set (per-machine grants are not part of
this phase). A `rule` machine holds the host's full rule authority: leases,
`PUT /api/config`, emulator control, `/mcp` and screenshots under the local
policy. Rule entries are allowed; the console requires a second confirmation
naming rule powers (leases, config writes, emulator control, `/mcp`) before
assigning `rule`.

**What the trust rests on.** This is tailnet trust, not a second credential.
The source-address property comes from WireGuard's cryptokey routing on a
direct tailnet link: a peer may send only the source addresses assigned to it,
so it cannot spoof another node's tailnet IP. That property holds only with
all of these dependencies: the request reaches the daemon directly over the
tailnet (the daemon bound to its tailnet address); there is no TLS proxy,
terminator, NAT or port forward in front of the daemon (each rewrites the
source to loopback or the proxy's address, which either never matches or
matches the wrong host); no tailnet subnet router presents a remote node
behind another node's address; and tailnet ACLs are operator-controlled and
restrict which nodes may reach the daemon port. Break any of them and the
whitelist decides on the wrong source. Granularity is machine-level, not
process-level: every process on a whitelisted host shares that machine's
principal, and shared or multi-user hosts, or tailnet nodes another person can
use or invite onto the tailnet, widen access to that machine's role. Whitelist
a tailnet address only for a machine you control.

**Revocation.** Disabling a machine or delisting it (deleting its file) takes
effect on the live reload on the next request: its open WebSocket and MCP
sessions are closed, and new requests from that IP fall back to the token path
(`401` without a valid bearer). Other machines' sessions stay open. Rotating
the access file remains generation-wide: it revokes every session bound to the
old token generation, as before. `whitelist.d` holds no secrets, only
metadata, but it grants authority, so protect it like the access file.

### Machine enrollment (credential-free requests)

In token mode a machine that holds no token can ask a rule operator to add it
to `whitelist.d` without being handed a token. Enrollment never mints, returns
or delivers a credential: the only durable output is the daemon-side
`whitelist.d/<name>` metadata file written by an approval. It is available
only in token mode; every enrollment route answers `409` in legacy-local mode
(no access file) and in demo mode.

**Two public route shapes; rule-only administration.** The access gate opens
exactly two public route shapes (matched by exact method and path segments,
never a public route prefix): `POST /api/enroll/requests` (create a request)
and `GET /api/enroll/requests/{requestId}` (poll one request's status, where
`<requestId>` is a non-empty segment). A trailing slash, an empty id or a
sibling path such as `/api/enroll` does not qualify. Create answers `201` with
`{"requestId","status":"pending","pendingExpiresAt"}` (no secret field of any
kind), or `400` for invalid name, role, hostname, note or JSON, `415` for a
non-JSON Content-Type on a non-empty body, `409` for a conflicting or
non-token-mode request, and `429` when a cap or rate limit is hit. Status poll
answers `200` with `{"status":"pending"|"approved"|"rejected","name","role"}`
(`role` is the approved role once approved, the requested role otherwise) and
the single common `404` body `{"status":"expired","name":null,"role":null}` for
expired, purged and unknown ids alike, so id probing reveals nothing extra.
Rule-only administration stays behind `machine:admin` (rule tokens and `rule`
whitelist machines): collection `GET /api/enroll/requests` (pending cards
oldest first with socket `sourceIp`, `name`, `hostname`, requested `role`,
`note`, `ageSeconds` and `pendingExpiresAt`), `POST .../{id}/approve` and
`POST .../{id}/reject` all require a rule principal and are never public.
Approve and reject accept an empty body without Content-Type, apply the same
`415`/`400` body rules otherwise, and ignore unknown JSON keys. Approve with
an empty body, `{}` or `{"role":null}` selects `monitor`;
`{"role":"rule"}` explicitly selects `rule`; any other role answers `400` and
leaves the request pending. Reject writes no file and answers `200` with
`"status":"rejected"`. Approving or rejecting an unknown or non-pending id
answers `404`.

**Socket-only source and loopback refusal.** Identity comes only from the
connection's socket peer address (`AccessControl.sourceAddressOf`, the TCP
remote address). `X-Forwarded-For` and other forwarding headers are never
read; a body `ip` field, `hostname` and DNS lookups are never used to choose
or match the source address. The rule is simply that loopback cannot enroll:
`127.0.0.0/8` and `::1` sources are refused at request time with `400`, just
as loopback never matches a whitelist entry.

**Self-reported metadata and non-authorizing request ID.** The requested
`name`, `hostname` and `note` are self-reported text supplied by the
unauthenticated caller. `hostname` is stored only as informational
`CORRAL_MACHINE_HOSTNAME` metadata and is never matched. The `role` in a
request is only a request; the operator's approve call chooses the role.
`requestId` is 128 bits of `SecureRandom` rendered as 32 lowercase hex
characters. It is a poll and administration handle only, and is explicitly
not an authorization credential. Holding it allows polling that one
non-secret status and nothing else; it cannot approve a request or
authenticate a later API call.

**Bounds, in-memory restart loss and conflict safety.** A pending request has
a 10-minute TTL (`pendingExpiresAt`); approved and rejected records stay
pollable for 10 minutes after their transition and are then purged. Expiry
and purge are a lazy sweep on access, not a background reaper. Limits per
source IP and globally: at most 3 pending requests per source IP, 20 pending
globally, and 5 successfully created requests per 10 minutes per source IP.
Hitting any limit answers `429` with an integer `Retry-After` header (seconds
to wait) and `retryAfterSeconds` in the body. Notes and hostnames are length
and character bounded (note at most 512 characters; hostname at most 253;
neither allows control characters, `#` or matching surrounding quotes).
Enrollment request bodies on create, approve and reject are size-capped at
8 KiB, and oversized bodies are refused with `413` before any parsing or
state change. Queue and rate history are memory-only: a daemon restart drops
every pending request and the rate history, while approved `whitelist.d` files
on disk are untouched. Agents still polling a dropped request get `404` and must run
`corral enroll` again. Approval writes only through `Whitelist.write` after
re-checking duplicates, never as an upsert: if the requested name (also a
pending duplicate name at create time) or the captured IP already exists in
`whitelist.d` (even disabled), create answers `409`, and if one was added
meanwhile before approval, approve answers `409`, leaves existing entries
unchanged and keeps the request pending.

**What enrollment changes in the threat model.** Because create and status
poll are tokenless, anyone who can open a TCP connection to a non-loopback
listener can place a pending card in front of the operator and keep retrying
within the 3/20/5-per-10-minute caps. They cannot choose another source IP on
a direct tailnet link, cannot enroll loopback, cannot overwrite or disable an
existing entry, cannot self-approve or learn any token, and cannot escalate
past the approved role. The real risk is operator deception, not protocol
forgery: `name`, `hostname`, `note` and a requested `rule` role are
self-reported and can impersonate a trusted machine's naming pattern or
plead for `rule`. The console therefore labels the hostname self-reported,
unverified, shows the socket IP as the identity, defaults Approve to
`monitor` and keeps the `rule` second confirmation. Before approving, check
the socket IP against the tailnet's own node identity (`tailscale status` or
the admin console), not the claimed hostname. Restrict reachability with
tailnet ACLs and host firewall rules and bind the daemon to its tailnet
address (`CORRAL_BIND`), as for the whitelist itself.

**Direct tailnet source identity is required.** The same dependencies as
phase-1 matching apply, plus one enrollment-specific hazard: capture happens
before approval. On a direct tailnet link (WireGuard cryptokey routing, daemon
bound to its tailnet address, operator-controlled ACLs, no proxy, TLS
terminator, NAT, port forward or subnet router in between) the socket peer IP
is the peer's own tailnet IP. Behind a loopback proxy or terminator, sources
are loopback and loopback cannot enroll. Behind a non-loopback NAT, port
forward or proxy, every client shares the middlebox's source IP, so approving
one request would whitelist that middlebox address for everyone behind it.
A valid bearer still takes precedence over any whitelist match, so
deployments behind a proxy, TLS terminator, NAT/port forward or subnet
router must keep bearer tokens and must not use enrollment. The `tailscale serve`
proxy remains blocked by the `Host` guard; bind the daemon directly instead.

## The demo is a simulation

`corral demo` runs a second, local daemon whose pool, screenshots and emulator host are simulated
in process (`DemoWorld`). It is not a security boundary and not a sandbox for untrusted code: it is
a way to look at the product without a device. It installs nothing — no `adb` wrapper, SDK shim,
Gradle gate, service unit or Scheduled Task — and it starts no adb, emulator or scrcpy process,
makes no network call, and reads or writes neither `~/.corral` nor `~/.config/corral`. Its device
records are fabricated (the shipped ones are labelled `(demo)`), so a claim or a read taken against
a demo daemon says nothing about a real device.

Every surface says DEMO: the CLI's inspection verbs print a demo line on stderr, the devices, status
and config responses carry `demo:true`, and so does the WS hello frame. The console shows a DEMO
banner above its content and a DEMO pill in the status bar. In a demo the console disables its update
row — no Check/Install buttons — and does not render the scrcpy live view, naming the reason.

Its configuration route refuses the writes that would point it back at the host: `CORRAL_ADB`,
`CORRAL_EMULATOR`, `CORRAL_RULES`, `CORRAL_ENV_FILE`, `CORRAL_DB` and `CORRAL_UPDATE_CHECK=on` are
rejected by `PUT /api/config` with a `400` that names demo mode, and a refused body writes nothing;
`CORRAL_UPDATE_CHECK=off` is already the demo's state, so it remains a no-op. The supervisor also
strips inherited `CORRAL_ADB`, `CORRAL_EMULATOR`, `CORRAL_REPO` and the Android SDK selectors before
spawning the child. Those refusals keep a demo from wandering onto real paths; they are guardrails,
not a containment guarantee against a hostile local process.

## The update channel's outbound surface

The daemon makes one outbound call a day on its own, plus one run per explicit
`?force` or off→on switch flip: an unauthenticated
`GET` to `https://api.github.com/repos/<owner>/<repo>/releases/latest`
(`<owner>/<repo>` defaults to `ciszkin/corral`, overridable with
`CORRAL_REPO`). It sends no token and no credentials of any kind. The check is
behind the live kill-switch `CORRAL_UPDATE_CHECK=on|off`; flipping it to `off`
stops the check without a restart.

## Trust boundary of the update apply path

This is the weakest link, and it is stated plainly. When an update is applied,
the release `.zip` and its `.sha256` are fetched from the SAME unauthenticated
origin, `github.com/<owner>/<repo>/releases/...`. Anyone able to publish a
release, or able to intercept the TLS connection, can rewrite the archive and
its checksum together. The checksum therefore buys corruption and truncation
detection and the guarantee that no unverified bytes are ever executed — it
does NOT authenticate the publisher. The actual trust anchor is TLS to GitHub
plus write access to the repository. Applying an update is always an explicit
user action (`corral update --apply`, or the console's apply button); there is
no automatic apply.
