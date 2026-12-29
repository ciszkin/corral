# Scenario 07 — `CORRAL_REMOTE_ENABLE` refusal demo (recorded 2026-12-15, run LAST)

Status: **complete on winbox (server-side); no client-side GUI half required.**
Server version under test: `0.1.9-57-g5d24b51`; scheduled task stopped before the mutate, restored
and health-checked after.

## Sequence

1. **Before**: daemon `0.1.9-57-g5d24b51` running with tokens active on loopback; `daemon.env`
   hash captured (`sha256sum -c` OK later).
2. **Stop**: `schtasks /end /tn CorralDaemon` + `taskkill /PID 9880 /F`; tokenless
   `GET /api/status` ⇒ connection refused (daemon down).
3. **Mutate**: `~/.config/corral/daemon.env` set to
   `# corral daemon env — written by PUT /api/config; file wins over the unit env` +
   `CORRAL_REMOTE_ENABLE=on`.
4. **Attempt start** (same launcher the Scheduled Task runs,
   `C:\Users\ciszk\bin\corral-daemon.bat`) — refused, exit code 1:

```
SLF4J(W): No SLF4J providers were found.
SLF4J(W): Defaulting to no-operation (NOP) logger implementation
SLF4J(W): See https://www.slf4j.org/codes.html#noProviders for further details.
WARNING: A restricted method in java.lang.System has been called
WARNING: java.lang.System::load has been called by org.sqlite.SQLiteJDBCLoader in an unnamed module (file:/C:/Users/ciszk/.corral/corral-daemon-all.jar)
WARNING: Use --enable-native-access=ALL-UNNAMED to avoid a warning for callers in this module
WARNING: Restricted methods will be blocked in a future release unless native access is enabled

corral: CORRAL_REMOTE_ENABLE cannot start a built-in TLS listener: the pinned Ktor CIO engine has no HTTPS. Keep the daemon on 127.0.0.1 and terminate TLS with Caddy/nginx in front of it (README: 'Remote monitor over TLS'); the bearer tokens still gate every request. Set CORRAL_REMOTE_ENABLE=off to start.
```

Full log: [`remote-enable-refusal.log`](remote-enable-refusal.log).

5. **Restore**: original `daemon.env` copied back; `sha256sum -c` confirms `daemon.env`, `rules`,
   `gradle-tasks` all `OK` (byte-identical to before).
6. **Restart**: `schtasks /run /tn CorralDaemon`; tokenless `GET /api/status` ⇒ `401` (token mode
   back), rule-token `GET /api/status` ⇒ `200` `version 0.1.9-57-g5d24b51 pid 35696`, `corral status`
   ⇒ same. Device `0123456789ABCDEF` present, no lease.

## Verdict

The shipped fail-fast refusal is recorded with the named message (CIO has no HTTPS; keep loopback
and terminate TLS in Caddy/nginx), the config was restored byte-exact, and the daemon is healthy in
token mode on loopback afterwards. No client-side half applies to this scenario.
