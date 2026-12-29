# Scenario 01 — URL change via the connection editor (recorded 2026-12-15)

Status: **server-side half recorded on winbox; client-side half pending-Orchy (machine B console GUI).**
Server version under test: `0.1.9-57-g5d24b51` (token mode active on loopback).

## Server-side half

No server mutation belongs to this scenario: the record write and reconnect are client-side. The
server-side facts the client depends on are the token-gated loopback endpoint and the whoami answer
that lets the console show its role.

```
$ curl -s -H "Authorization: Bearer <monitor-token>" http://127.0.0.1:8798/api/whoami
HTTP 200
{"role":"monitor","capabilities":{"pool:read":true,"lease:write":false,"config:write":false,"emulator:control":false,"screenshot:read":false,"mcp:use":false}}

$ curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:8798/api/status   # tokenless
HTTP 401

$ curl -s -H "Host: 127.0.0.1:8798" -H "Authorization: Bearer <rule-token>" http://127.0.0.1:8798/api/whoami
HTTP 200
{"role":"rule","capabilities":{"pool:read":true,"lease:write":true,"config:write":true,"emulator:control":true,"screenshot:read":true,"mcp:use":true}}

$ curl -s -H "Host: foreign.example" -H "Authorization: Bearer <rule-token>" http://127.0.0.1:8798/api/whoami
HTTP 403
corral: local only
```

Server-side verdict: the daemon is reachable on `127.0.0.1:8798` with a monitor token, accepts a
loopback-shaped `Host`, and refuses a non-local `Host` — the tunnel target the editor will switch to
(`18799`) needs no server change. Full probe log: [`server-side-probes.log`](server-side-probes.log).

## Client-side half — pending-Orchy (Linux box `.12`)

Needs, in order:
1. SSH tunnel up with both daemon forwards and the adb forward:
   `ssh -f -N -o ExitOnForwardFailure=yes -L 18798:127.0.0.1:8798 -L 18799:127.0.0.1:8798 -L 15037:127.0.0.1:5037 ciszk@192.168.100.9`.
2. Sandbox client install on B:
   `install.sh --client --url http://127.0.0.1:18798 --adb-socket tcp:127.0.0.1:15037 --home <sandbox>`.
3. Console launched with `HOME=<sandbox>` and the current monitor token
   (prefix `8gtmyM`, length 43) entered in the connection dialog in memory (never persisted).
4. Clicks/verifications: status bar → connection editor; change URL to `http://127.0.0.1:18799`,
   leave socket `tcp:127.0.0.1:15037` unchanged; turn the **gates toggle ON**; Apply.
   Assert both record keys written byte-exact under `<sandbox>/.config/corral/url`, editor reports
   success, console reconnects through `18799`, and the status bar's provenance label names the
   record source.

Client-side verdict: **pending** (not executed in this phase).
