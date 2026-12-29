# AGENTS.md

Corral: leases Android devices exclusively to coding agents. Four Gradle modules:
`corral-common` (shared DTOs — pure Kotlin + kotlinx-serialization, KMP-ready, zero `java.*`),
`corral-update` (the release-apply gate — download, verify the published `.sha256`, then run the
bundle's `install.sh`; zero deps, shared by the daemon and the console because only one module may
own a security-critical check),
`corral-daemon` (Kotlin/JVM 17, Ktor CIO, kotlinx.serialization, SQLite, shadow plugin), and
`corral-ui` (Kotlin/JVM 17 + Compose Desktop client).

## Commands

- All tests: `./gradlew test` — spans all four modules; offline unit tests, no adb, devices, or Android SDK needed (fakes + injected clock).
- One class: `./gradlew :corral-daemon:test --tests "dev.corral.QueueTest"`
- Runnable jar: `./gradlew :corral-daemon:shadowJar` → `corral-daemon/build/libs/corral-daemon-all.jar` (note the `-all` suffix); UI: `./gradlew :corral-ui:shadowJar` → `corral-ui/build/libs/corral-ui-all.jar`.
- UI suite: `./gradlew :corral-ui:test --console=plain` — offline ViewModel/client/prefs/icon/resource tests, no Compose window and no adb. One class: `./gradlew :corral-ui:test --tests "dev.corral.ui.pool.PoolViewModelTest"`.
- CI (`.github/workflows/ci.yml`) runs on JDK 17: `:corral-common:test :corral-daemon:test :corral-ui:test`, then `scripts/test_wrapper.sh`, both shadowJars, `SLOW=1 scripts/test_e2e.sh`, `scripts/test_install.sh`, and `scripts/make-installer.sh` + `--check`.
- Wrapper integration test: `scripts/test_wrapper.sh` — builds the jar, starts a daemon on port 8799 with `CORRAL_FAKE_DEVICES`, exercises the `scripts/adb-wrapper` gate. Run it after changing the wrapper or gate logic.

## Architecture

- Package `dev.corral`; two entrypoints share the daemon jar: `MainKt` (headless daemon, binds 127.0.0.1) and `CorralCli` (the CLI). `scripts/corral` is a two-line shim that runs the CLI from the installed jar (`CORRAL_JAR`, default `~/.corral/corral-daemon-all.jar`); the CLI talks HTTP to the daemon, it never touches adb itself.
- `corral-ui` is a separate jar + shim (`scripts/corral-ui` → `dev.corral.ui.CorralUiKt`, `CORRAL_UI_JAR` default `~/.corral/corral-ui-all.jar`). It is a URL-driven client (`--url` > `CORRAL_URL` > stored prefs > `http://127.0.0.1:8798`) and an observer with `CORRAL_OWNER` defaulting to `corral-ui`; it talks HTTP/WS, never adb. Install-time component selection lives in `install.sh` (`--ui`/`--no-ui`); `--ui` also drops a `Corral` launcher in `~/.local/share/applications` (app grid/dock) with `Icon=` on the Corral mark at `~/.local/share/icons/corral.png` (copied absent-only). Close parks the window in the system tray where Compose `isTraySupported` **and** the session is not Wayland **and** the desktop is not GNOME (`CorralUi.trayParkEnabled`, pinned by `TrayParkTest`) — Windows, macOS and other X11 desktops; clicking either tray button restores it. Where it does not park — GNOME and Wayland included — close quits and the launcher is the way back. Window and tray icons come from `composeResources/drawable/corral_icon_*.png`.
- `corral-ui` is MVI over three domain ViewModels on a tiny `architecture/BaseMviViewModel`: `app/` (`AppViewModel` — socket, connection, theme; `AppScreen` chrome + entrypoint), `pool/` (`PoolViewModel` — Devices/Queue/Doctor live state; refetch-on-nudge), `config/` (`ConfigViewModel` — Rules/Settings edit forms over `GET`/`PUT /api/config`). `components/` holds the shared widgets; `data/` holds `CorralApi`/`CorralClient`, the local config DTOs and `UiPrefs`; `di/CorralModules.kt` is the Koin wiring. Strings live in `composeResources` (`values/` English; `values-be/` holds Belarusian **drafts pending owner review** that are **not reachable** — the interface is English only, its language switch was removed on the owner's request and `pinEnglishLocale()` pins the locale at startup); `icons/Icons.kt` lists the 37 mockup glyphs vendored as SVG resources under `composeResources/drawable/`, rendered by `AppIcon.kt`; `theme/` holds `ThemeMode` and `CorralTheme`. Client prefs persist as JSON to `~/.config/corral/ui.conf`; `CORRAL_URL` and `CORRAL_OWNER` apply on save, and a saved `CORRAL_SCRCPY` path is used by the **next** live view — `ScrcpyLauncher` takes a `savedPath` lambda evaluated per launch and resolves the saved pref, then `CORRAL_SCRCPY` in the console's environment, then bare `scrcpy` (a whitespace-only pref falls through). `System` theme resolves from `javax.swing.UIManager.getLookAndFeel()`'s class name containing `Dark` (light on most Linux/CI).
- `LeaseManager.kt` is the core: claims, FIFO selector queue, TTL sweep, offer/accept window. It takes a `now: () -> Long` clock — keep time injectable; queue tests drive `runTest` virtual time (`QueueTest`).
- `AccessControl.kt` is the single deny-by-default authorization gate: it loads the 0600 access-file token table and live-reloads `~/.config/corral/whitelist.d` beside it for exact-IP, enabled, non-loopback machine principals (a valid bearer token still wins; loopback never matches; disable/delist revokes that machine's open WS/MCP sessions, while access-file rotation stays generation-wide).
- Enforcement gates: PATH `adb` wrapper (`scripts/adb-wrapper`), SDK `platform-tools/adb` shim (`SdkShim.kt`, daemon self-heals it), Gradle `init.d` gate (`scripts/corral-gate.gradle.kts`). **A POSIX install has all three; a Windows install has two** — `adb-wrapper.bat` plus the Gradle gate — because the SDK shim is never installed there (`install.sh` says so in its own summary), so an absolute-path call into `platform-tools\adb.exe` is outside the gate on Windows. AGP installs via ddmlib sockets and absolute-path adb, so the Gradle gate is the only layer that can block AGP `install*`/`connected*AndroidTest`.
- Daemon env: `CORRAL_PORT` (default 8798), `CORRAL_DB` (default `~/.corral/corral.db`), `CORRAL_ADB`, `CORRAL_ENV_FILE` (env-file override; settings resolve file > inherited env > default), `CORRAL_FAKE_DEVICES` (file-backed fake inventory for tests/demos).
- CLI env: `CORRAL_LEASE_TTL_SECONDS` is the TTL the CLI asks for in every `claim`, `wait`, `lease` (including `--all`) and `renew` — default 1800 s, floor 10 s (so the lease heartbeat can keep up), cap 86 400 s. A blank value is silent like unset; a value it floors, clamps or ignores warns once per process on stderr.
- Owner identity is per agent session. CLI chain (CorralCli.resolveOwner): `CORRAL_OWNER` > `proc:<comm>:<pid>:<starttime>` ancestry > `user:$USER`. Harness tiers like `claude:`/`opencode:` flow in via `CORRAL_OWNER` set by the caller.

## Repo conventions

- `corral-installer/` is a self-contained bundle that duplicates `scripts/` (install.sh, wrappers, gate, unit file, `corral-ui` shim) plus the daemon and UI jars and README. Files are identical copies — after editing `scripts/`, run `scripts/make-installer.sh` to rebuild + mirror the bundle (`--check` verifies with no writes); never hand-edit the bundle.
- Design/plan/review docs (`plans/*.md`, `reviews/*.md`, `agent-session-identity.md`, `corral-test-checklist.md`, the `qa/` kit, the roadmap) live in a **separate private GitHub repo, `ciszkin/corral-docs`** — not inside this checkout. Clone it as a sibling (`~/Documents/corral-docs`) and commit docs changes there, never in Corral main. `scripts/cutover.md` stays uncommitted until it retires to that repo. (`adb-lease.md` at the root is tracked here — the historical MVP writeup.)
- `.worktrees/` is gitignored and is the intended place for git worktrees.
- Versions live in `gradle/libs.versions.toml`; dependencies stay minimal (coroutines, serialization, Ktor, sqlite-jdbc only) — don't add without need.
- The **shipped docs are audited against the code**, not skimmed: `README.md`, `CUTOVER.md`, `SECURITY.md` and `skills/corral/SKILL.md` travel in every bundle and are what operators and agents act on, so a claim about a default, a flag, a layer count, a tray rule, a version or a self-heal scope must match what the code does — and a behaviour change fixes the claim in the same commit. The 2026-11-03 audit found 22 stale claims (the GNOME tray, the console's saved `CORRAL_SCRCPY`, `doctor`'s claim to see the Gradle gate, "three layers" on Windows, the rules-file self-heal scope); several are now grepped by `test_install.sh` so they cannot silently come back.

<!-- groma:start -->
## Groma

This project uses Groma. Before you scan, inspect, or curate architecture, or change files for a Backlog task, run `groma agent-instructions` and read the guide it names for that job. When it reports a first scan, ask the user whether they want you to curate the architecture. Do not edit Groma-owned architecture files directly.
<!-- groma:end -->
