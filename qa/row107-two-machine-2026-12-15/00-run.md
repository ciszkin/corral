# Row 107 — two-machine verification run (2026-12-15)

Status: **Tasks 1–3 (phase 1) complete; Tasks 4–5 (bundle regeneration + suite matrix, live-host
install upgrade) complete; Task 6 server-side scenarios 01–07 recorded on winbox. Task 6
client-side (console GUI on the Linux box over the SSH tunnel) is pending-Orchy — see the list at
the end. No push, merge, roadmap or corral-docs edits were made.**

The five defaults were adopted as finalized by the owner on 2026-12-15; the provisional
default-comments were removed from the docs touched by this row (`CUTOVER.md`, `README.md`,
`SECURITY.md`, `docs/llms.txt`, this file).

## Machines

| Machine | Role | Notes |
|---|---|---|
| A — winbox (`ciszk@192.168.100.9`) | daemon host, live devices | Windows; live install `%USERPROFILE%\.corral`, config `%USERPROFILE%\.config\corral`, scheduled task `\CorralDaemon`; executed this phase |
| B — Linux box (`.12`) | remote console + agent-machine sandbox | scenarios 01–07 client-side only; **pending-Orchy**, not exercised in this phase |

## Pristine state (captured before any edit)

- Lab checkout HEAD at start: `dd5324c` (`docs(cutover): the access file ships; tokens, rotation and the monitor-only scope`), branch `ciszkin/row107-docs`, `git describe`: `v0.1.9-51-gdd5324c`.
- Pre-upgrade live daemon: `corral status` ⇒ `version 0.1.9-7-gbc25187`, `pid 32316`, started 2026-12-07 09:20:08 local, device `0123456789ABCDEF` (no lease). Live jar sha256 `b87e175b882602e3afb65674a4df4e90b481c26f921b7842afb9f930998926bd`; ui jar `83ef70fda6be9e969432f652fcb8d62fa3ca4859c0a823b3818f1bd0e9740852`.
- Build JDK: Temurin `17.0.21.1+2` provisioned under `%LOCALAPPDATA%\Temp\temurin17\jdk-17.0.21.1+2` (system default is Java 25).
- Live install access file pre-upgrade: **absent** (`%USERPROFILE%\.config\corral\access` did not exist; legacy-local live install). There were **no pre-existing tokens** to back up or to compare after upgrade.

## Pristine Windows daemon-test baseline (compare target)

Command: `./gradlew :corral-daemon:test --console=plain` (JDK 17, before any edit).
Recorded total: 707 tests completed, 63 failed (totals drift; **compare class + test-name sets, never totals**).

| Class | Failures |
|---|---:|
| ApiTest | 31 |
| EmulatorsTest | 16 |
| ScreenshotterTest | 6 |
| McpTest | 5 |
| DeviceMonitorTest | 3 |
| EventsTest | 2 |
| **Total** | **63** |

Full class + test-name list: [`baseline-daemon-failures.txt`](baseline-daemon-failures.txt).

## Live-install backup

- Path: `C:\Users\ciszk\AppData\Local\corral-backups\row107-2026-12-15` (user-private: inheritance removed, ACL `ciszk` + `SYSTEM` full control).
- Contents: `.corral/` (`corral.db`, `-wal`, `-shm`, `corral-daemon-all.jar`, `corral-ui-all.jar`; live `corral.db.lock` skipped as busy), `config-corral/` (`daemon.env`, `rules`, `gradle-tasks`; no `access`/`url`/`ui.conf` existed before the upgrade), `bin/` (`adb.bat`, `adb-wrapper.bat`, `corral.bat`, `corral-daemon.bat`), `scheduled-task/CorralDaemon.xml`.
- Token values: none present before the upgrade; no full token value is recorded in this directory or anywhere in the evidence.

## Installer verbs

- Pre-upgrade live jar (`0.1.9-7-gbc25187`): `corral access token --help` printed the pre-token general usage (no `access token` verb).
- Source at `dd5324c`/this branch (`CorralCli.kt` `usage`): `corral access token mint|rotate [--role monitor|rule]`, `--role` defaults to `monitor`; `mint` fills only missing lines (never replaces), `rotate` replaces exactly one line.
- Post-upgrade live jar (`0.1.9-57-g5d24b51`): `corral access token mint --role monitor` returned the existing monitor token (prefix `QPNFEl`, length 43; later rotated) and `corral access token rotate --role monitor` replaced only the monitor line.

## Defaults (adopted as finalized; no provisional comments remain)

1. `CORRAL_UI_ROLE` documented exactly as the lab code implements it (`RoleContract.kt`: override only when daemon capability is absent, daemon answer always wins, invalid values ignored) — `CUTOVER.md`.
2. `CORRAL_REMOTE_ENABLE` documented and demonstrated as shipped — fail-fast tripwire without built-in TLS terminator — `CUTOVER.md`, `README.md`, `SECURITY.md`, `docs/llms.txt`, scenario 07.
3. Env-var list CUTOVER-only (README has no env-var table; no README env entry added).
4. Evidence home `qa/row107-two-machine-2026-12-15/`.
5. Winbox suites are this row's recorded gate; Linux CI green stays a pre-release owner-checklist item.

## Carried-fix disposition (Tasks 2–3, phase 1)

- F1 dead `client_link_checked` key removed from both bundles; parity suite (`ComposeResourcesTest`) green.
- F2 client-link FAIL glyph unified onto `Icons.AlertTriangle` + `doctor_status_fail` through one shared `doctorStatusMapping` status→(icon, tone, word) table used by both client-link rows and daemon `LayerRow`; `ok`/`skipped`/`warn` unchanged.
- F3 a screenshot-policy 403 (non-guard) is classified by `probeDaemon` and selects the new `client_link_daemon_screenshot_policy` line naming `CORRAL_MONITOR_SCREENSHOTS` (monitor grant) and `CORRAL_SCREENSHOT_OBSERVERS` (local policy), never "the daemon did not answer"; config-PUT 403 still selects the existing `role_daemon_refused` line; denial strings never claim enforcement.
- F4 `AccessControl.kt` KDoc refreshed to shipped behaviour (0600 access file, latched mode, deny-by-default, 401≠403); comment-only diff.
- F5 update-check switch wiring pinned by a Koin integration test (`AppScreenTest.koinWiredUpdateCheckSwitchHonoursTheRoleGateEndToEnd`): real modules, HOST saves `off` via `PUT /api/config`, MONITOR intent refused before any PUT; old source-text grep assertions deleted.
- F7 `scripts/test_install.sh:3767` backtick escaped; `bash -n scripts/test_install.sh` clean.
- F8 installer environmental check: kept as-is, documented environmental (one F3 environmental failure below).
- F6 rendered-UI Doctor-row check remains a client-side runbook step (pending-Orchy).

## Docs audit disposition (A1–A16)

All rows dispositioned in phase 1; docs finalized this phase by removing the provisional
default-comments. Stale-claim sweep on audited surfaces: "not enforced"/"read-only by convention"
only as scoped convention wording; "not a security boundary" only for exec gates/demo with
local-scope text; no "loopback only"/"local-only" claims; no "never sees a 401".

| # | Surface | Disposition |
|---|---|---|
| A1 | `docs/llms.txt` intro | Fixed: local-first; loopback by default with opt-in token-gated remote monitor path; 59 lines. |
| A2 | `docs/llms.txt` limits / MCP | Fixed: "Loopback by default", token-mode 401 including loopback, monitor server-side read-only/screenshot grant, `CORRAL_REMOTE_ENABLE` fail-fast tripwire, pointer to CUTOVER/README remote section. |
| A3 | `docs/llms.txt` gates limit | Fixed: scoped to exec-time/local gate path; token/interceptor boundary named as exception (HTTP/WS/MCP, not raw adb). |
| A4 | `.opencode/README.md` | Fixed: legacy-local vs token mode (rule token header via `{env:CORRAL_RULE_TOKEN}`, 401 without it, monitor refused); stdio unaffected. |
| A5 | `README.md` Identity row | Fixed: local cooperative vs token-mode bearer-authenticated. |
| A6 | `README.md` Loopback row | Fixed: loopback by default, token-mode auth, opt-in remote via operator TLS terminator. |
| A7 | `CUTOVER.md` known limits / transport / Origin | Fixed: scoped to local listener + terminator remote path + tripwire; Origin checks scoped to loopback listener / loopback-shaped Host. |
| A8 | `CUTOVER.md` console URL resolution | Fixed: five-tier `--url > CORRAL_URL > record > ui.conf > default`; provenance label; record installer-owned. |
| A9 | `CUTOVER.md` console role matrix | Fixed: whoami-derived HOST/MONITOR, hidden controls/refused intents, rule-only Install, monitor Check now, banner only when daemon-confirmed, fail-closed MONITOR, legacy-local convention wording. |
| A10 | `CUTOVER.md` observer/screenshot wording | Fixed: local `CORRAL_SCREENSHOT_OBSERVERS` vs monitor `CORRAL_MONITOR_SCREENSHOTS`, `?owner=` ignored for monitors, seeded observer grants a monitor nothing, denial wording. |
| A11 | `CUTOVER.md` update flow | Fixed: Install rule-only, monitor Check now (`GET /api/update` monitor-callable), update-check switch HOST-only via config PUT. |
| A12 | `CUTOVER.md` record / connection editor | Fixed: toggle-only two-key write, reconnect, blank/invalid gateway refused, env/rc shadow warning, installer rewrites record. |
| A13 | `CUTOVER.md` config precedence | Fixed: daemon-config `file > env > default` vs gate/link `env > record > default` / five-tier URL chain. |
| A14 | `CORRAL_UI_ROLE` | Fixed: CUTOVER console env-pref entry, documented as shipped (env-only, case-insensitive, only when daemon capability absent, daemon answer wins, invalid ignored, UX only); README untouched (CUTOVER-only default). |
| A15 | `SECURITY.md` | Skimmed: row-86 model intact; console role/`CORRAL_UI_ROLE` UX-only note and exact `CORRAL_REMOTE_ENABLE` fail-fast preconditions. |
| A16 | `skills/corral/SKILL.md` | Skimmed: no loopback/token claims; qualified local-gate sentence to point at the separate HTTP/WS/MCP token boundary. |

## Bundle regeneration + suite matrix (Tasks 4–5)

Bundle built from branch `ciszkin/row107-docs` (HEAD `5d24b51` + finalization edits) on JDK 17:

| Artifact | Path | Size | sha256 |
|---|---|---:|---|
| daemon jar | `corral-daemon/build/libs/corral-daemon-all.jar` | 28,651,855 | `1b08ff6794e0444238911bf94679aefe1b017ffb80019559ad5af602913e6704` |
| ui jar | `corral-ui/build/libs/corral-ui-all.jar` | 53,746,089 | `d03ac6ef56fb88c7d0e1e05bbd067a5076db1485ea2e3fa62fff310452afd053` |

Commands and results (full logs beside this file):

| Check | Result | Log |
|---|---|---|
| `./gradlew test --console=plain` | `:corral-ui:test` green (331 tests from phase-1 verification; up-to-date this pass); `:corral-daemon:test` 707 tests, 63 failed; failure set (class + test name) **identical** to Task 1 baseline (63/63, verified by diff) | [`gradle-test.log`](gradle-test.log), [`final-daemon-failures.txt`](final-daemon-failures.txt) |
| `./gradlew :corral-ui:test --console=plain` | green (up-to-date; no code/string changes since phase-1 331-green run) | — |
| `scripts/test_wrapper.sh` (source-tree mode) | **88 passed, 0 failed**, exit 0 | [`wrapper-suite.log`](wrapper-suite.log) |
| `scripts/test_wrapper.sh` (bundle mode, from a copy of `corral-installer/`) | **88 passed, 0 failed**, exit 0 | [`wrapper-suite-bundle.log`](wrapper-suite-bundle.log) |
| `scripts/test_install.sh` (source-tree mode) | **557 passed, 1 failed**, exit 1 — the single failure is F3 `after the upgrade deleted the pinned JDK, the unit's java still resolves` (F8 documented environmental check, kept as-is) | [`install-suite-source.log`](install-suite-source.log) |
| `scripts/test_install.sh` (bundle mode: fresh jars + `install.sh` + `corral-installer/` companions + suite + `tests/fixtures/`) | **542 passed, 1 failed**, exit 1 — same F3 environmental check | [`install-suite-bundle.log`](install-suite-bundle.log) |

F8 environmental note: the F3 installer check is the only failure in both install-suite modes and is
the documented environmental check (test-harness JDK pin simulation), not a product regression.

## Live-host installer upgrade (Task 5 step 1)

| | Before | After |
|---|---|---|
| Version | `0.1.9-7-gbc25187` (pid 32316) | `0.1.9-57-g5d24b51` (pid 9880, later 35696 after refusal demo) |
| daemon jar sha256 | `b87e175b…60998926bd` | `1b08ff67…02913e6704` (matches build) |
| ui jar sha256 | `83ef70fd…e9740852` | `d03ac6ef…452afd053` (matches build) |
| Access file | absent (legacy-local; no tokens existed) | present: rule + monitor tokens, 0600; rule prefix `tsEeHk` len 43, monitor prefix `QPNFEl` len 43 (then rotated — see 05) |

- First `scripts/install.sh --java <temurin17>/bin/java.exe` run exited 1: the running daemon held
  `corral-daemon-all.jar` open on Windows, so the jar was not replaced; the shims, skill, gradle
  gate, rules, Scheduled Task definition and the access file were refreshed. Log:
  [`install-upgrade.log`](install-upgrade.log).
- Stopped the daemon (`schtasks /end /tn CorralDaemon`, then `taskkill /PID 32316 /F`; tokenless
  `GET /api/status` ⇒ connection refused), then re-ran the installer — exit 0, both jars replaced,
  daemon created and started, task reported "created and running, but NOT auto-starting (the onlogon
  trigger needs elevation)". Log: [`install-upgrade-2.log`](install-upgrade-2.log).
- Token preservation: there were no pre-existing tokens before the upgrade; the interrupted first
  run created both access-file tokens, and the completing second run preserved both byte-identically
  (same 6-char prefix and 43-char length before/after; installer fills missing lines only).
- Config preservation: `daemon.env`, `rules`, `gradle-tasks` `sha256sum -c` all `OK` after the
  upgrade (byte-identical to pre-upgrade).
- Health after upgrade: tokenless `GET /api/status` ⇒ `401`; rule-token `GET /api/whoami` ⇒ `200`
  role rule; monitor-token `GET /api/whoami` ⇒ `200` role monitor; `corral status` ⇒ version
  `0.1.9-57-g5d24b51`, device `0123456789ABCDEF`, no lease.

## Server-side scenario results (Task 6, winbox loopback probes)

All requests used `http://127.0.0.1:8798` with the tokens from the access file; token values never
appear in evidence. Raw output: [`server-side-probes.log`](server-side-probes.log),
[`rotation-drill.log`](rotation-drill.log), [`remote-enable-refusal.log`](remote-enable-refusal.log).

| Scenario | Server-side result | Client-side |
|---|---|---|
| 01 URL change | daemon serves monitor/rule on loopback; local `Host` 200, foreign `Host` 403 `corral: local only`; tokenless 401 | **pending-Orchy** — [01-url-change.md](01-url-change.md) |
| 02 record propagation | `GET /api/devices` (rule and monitor) ⇒ `0123456789ABCDEF`; `/api/status` lease null; `/api/doctor` ok serving 1 device | **pending-Orchy** — [02-record-propagation.md](02-record-propagation.md) |
| 03 monitor refusal | whoami caps: monitor false on lease/config/emulator/screenshot/mcp; monitor 403 `config:write`, `lease:write` (claim/free/renew), `emulator:control` (start/stop), `mcp:use`; tokenless 401; rule no-op config PUT 200, free 200, MCP initialize 200 | **pending-Orchy** (+ F6 rendered Doctor) — [03-monitor-refusal.md](03-monitor-refusal.md) |
| 04 remote Install hiding | `GET /api/update` 200 for both roles (`UPDATE_AVAILABLE v0.1.10`, `checksEnabled:true`); monitor `PUT /api/config` 403; no server Install route | **pending-Orchy** — [04-remote-install-hiding.md](04-remote-install-hiding.md) |
| 05 rotation drill | `corral access token rotate --role monitor`: old prefix `QPNFEl` → new `8gtmyM` (len 43); old token 401 on whoami/devices; new token 200 monitor; rule token unchanged 200; tokenless 401 | **pending-Orchy** (live-session 401 + re-enter) — [05-rotation-drill.md](05-rotation-drill.md) |
| 06 screenshot denial | monitor screenshot 403 `corral: monitor cannot screenshot:read 0123456789ABCDEF — add it to CORRAL_MONITOR_SCREENSHOTS`; rule claim → screenshot 200 PNG 53,029 bytes → free 200 (lease null after) | **pending-Orchy** (rendered F3 wording + rule contrast) — [06-screenshot-denial.md](06-screenshot-denial.md) |
| 07 `CORRAL_REMOTE_ENABLE` refusal | `daemon.env` set `CORRAL_REMOTE_ENABLE=on`, daemon start refused exit 1 naming CIO/no-HTTPS and `Set CORRAL_REMOTE_ENABLE=off to start`; config restored byte-exact; daemon restarted, tokenless 401 / rule 200, version `0.1.9-57-g5d24b51` healthy | none required — [07-remote-enable-refusal.md](07-remote-enable-refusal.md) |

## Pending client-side list (pending-Orchy, machine B Linux box `.12`)

None of these were attempted here (no GUI/tunnel work in this phase). Each needs:

1. **Tunnel up**: `ssh -f -N -o ExitOnForwardFailure=yes -L 18798:127.0.0.1:8798 -L 18799:127.0.0.1:8798 -L 15037:127.0.0.1:5037 ciszk@192.168.100.9`.
2. **Sandbox**: `install.sh --client --url http://127.0.0.1:18798 --adb-socket tcp:127.0.0.1:15037 --home <sandbox>`; console launched with `HOME=<sandbox>` and the monitor token (current prefix `8gtmyM`, length 43) entered in the connection dialog in memory.
3. **01** — editor change URL to `http://127.0.0.1:18799`, socket unchanged, gates toggle ON, Apply; verify two-key record write, reconnect via 18799, provenance label.
4. **02** — `cat <sandbox>/.config/corral/url`; `corral devices` and wrapper `adb devices` list winbox serials through 18799/15037; optional foreign `ADB_SERVER_SOCKET` refusal then restore.
5. **03** — Rules/Settings footers, emulator start/stop, force-free hidden; banner "enforced by the daemon"; F6: eyeball Doctor rows incl. one FAIL row and note the glyph.
6. **04** — no Install control for MONITOR on B; rule-side Install contrast; `corral update --apply` sandbox wording recorded (client-mode wording to reconfirm).
7. **05** — live console 401 on old monitor token after rotation, re-enter new token ⇒ 200; note any observable WS/MCP drop. (This run's rotation already happened; a fresh session uses `8gtmyM`; to re-observe old-token 401, rotate again during the client pass.)
8. **06** — MONITOR live view/screenshot shows F3's fixed policy wording; rule-side screenshot contrast.
9. **07** — no client-side half (server-side recorded above).

## Evidence files

`qa/row107-two-machine-2026-12-15/`:
`00-run.md`, `01-url-change.md`, `02-record-propagation.md`, `03-monitor-refusal.md`,
`04-remote-install-hiding.md`, `05-rotation-drill.md`, `06-screenshot-denial.md`,
`07-remote-enable-refusal.md`, `baseline-daemon-failures.txt`, `final-daemon-failures.txt`,
`gradle-test.log`, `wrapper-suite.log`, `wrapper-suite-bundle.log`, `install-suite-source.log`,
`install-suite-bundle.log`, `install-upgrade.log`, `install-upgrade-2.log`,
`server-side-probes.log`, `rotation-drill.log`, `remote-enable-refusal.log`.

## Token sweep

Before commit, the evidence directory was searched for the full rule and monitor token values and
for their 12-character prefixes (`grep -rnF` / `grep -rnE`): **zero hits**. Evidence contains only
6-character prefixes and 43-character lengths; no token value was committed, logged or backed up in
this directory.
