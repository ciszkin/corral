# Scenario 03 — monitor refusal: hidden controls and server-side 403 (recorded 2026-12-15)

Status: **server-side half recorded on winbox; client-side half pending-Orchy (machine B console GUI).**
Server version under test: `0.1.9-57-g5d24b51` (token mode active on loopback).

## Server-side half

Whoami capability sets drive the console's hidden controls; the same boundary is enforced
independently of the UI by the interceptor.

```
$ curl -s -H "Authorization: Bearer <rule-token>" http://127.0.0.1:8798/api/whoami
HTTP 200
{"role":"rule","capabilities":{"pool:read":true,"lease:write":true,"config:write":true,"emulator:control":true,"screenshot:read":true,"mcp:use":true}}

$ curl -s -H "Authorization: Bearer <monitor-token>" http://127.0.0.1:8798/api/whoami
HTTP 200
{"role":"monitor","capabilities":{"pool:read":true,"lease:write":false,"config:write":false,"emulator:control":false,"screenshot:read":false,"mcp:use":false}}

$ curl -s -X PUT -H "Authorization: Bearer <monitor-token>" -H "Content-Type: application/json" \
    -d '{"settings":{"CORRAL_UPDATE_CHECK":"off"}}' http://127.0.0.1:8798/api/config
HTTP 403
corral: monitor cannot config:write

$ curl -s -X POST -H "Authorization: Bearer <monitor-token>" -H "Content-Type: application/json" \
    -d '{"selector":{"serial":"0123456789ABCDEF"},"owner":"row107-probe","pid":0,"ttlSeconds":60,"waitSeconds":0}' \
    http://127.0.0.1:8798/api/leases
HTTP 403
corral: monitor cannot lease:write

$ curl -s -X DELETE -H "Authorization: Bearer <monitor-token>" -H "Content-Type: application/json" \
    -d '{"owner":"row107-probe","force":false}' http://127.0.0.1:8798/api/leases/0123456789ABCDEF
HTTP 403
corral: monitor cannot lease:write

$ curl -s -X POST -H "Authorization: Bearer <monitor-token>" -H "Content-Type: application/json" \
    -d '{"owner":"row107-probe","ttlSeconds":60}' http://127.0.0.1:8798/api/leases/0123456789ABCDEF/renew
HTTP 403
corral: monitor cannot lease:write

$ curl -s -X POST -H "Authorization: Bearer <monitor-token>" -d '{}' \
    http://127.0.0.1:8798/api/emulators/row107-probe/start
HTTP 403
corral: monitor cannot emulator:control

$ curl -s -X POST -H "Authorization: Bearer <monitor-token>" -H "Content-Type: application/json" \
    -d '{"force":true}' http://127.0.0.1:8798/api/emulators/row107-probe/stop
HTTP 403
corral: monitor cannot emulator:control

$ curl -s -X POST -H "Authorization: Bearer <monitor-token>" -H "Content-Type: application/json" \
    -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}' http://127.0.0.1:8798/mcp
HTTP 403
corral: monitor cannot mcp:use

$ curl -s -X POST -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}' http://127.0.0.1:8798/mcp   # tokenless
HTTP 401
corral: access token required (see ~/.config/corral/access)
```

Rule-token controls (gate passes auth; mutations were no-ops or exercised then reversed):

```
$ curl -s -X PUT -H "Authorization: Bearer <rule-token>" -H "Content-Type: application/json" \
    -d '{"settings":{}}' http://127.0.0.1:8798/api/config
HTTP 200
{"restartRequired":false,"rulesLive":false,"warnings":[]}

$ curl -s -X DELETE -H "Authorization: Bearer <rule-token>" -H "Content-Type: application/json" \
    -d '{"owner":"row107-probe","force":false}' http://127.0.0.1:8798/api/leases/0123456789ABCDEF
HTTP 200
{"freed":true}

$ curl -s -X POST -H "Authorization: Bearer <rule-token>" -H "Content-Type: application/json" \
    -d '{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"row107","version":"0"}}' \
    http://127.0.0.1:8798/mcp
HTTP 200
{"id":1,"result":{"protocolVersion":"2025-06-18","capabilities":{"tools":{"listChanged":false}},"serverInfo":{"name":"corral","version":"0.1.9-57-g5d24b51"}},"jsonrpc":"2.0"}
```

Tokenless `GET /api/status` and `GET /api/whoami` also return `401` with the same body; a non-local
`Host` header returns `403 corral: local only` even with the rule token. Monitor `GET /api/config`
returns `403 corral: monitor cannot config:read`. Full probe log:
[`server-side-probes.log`](server-side-probes.log).

Server-side verdict: the enforcement half is proven — MONITOR is refused 403 on config PUT, lease
claim/free/renew, emulator start/stop and `/mcp`, and tokenless calls are 401.

## Client-side half — pending-Orchy (Linux box `.12`)

Needs:
1. Console launched in the sandbox with the monitor token (as in 01).
2. Hidden controls: Rules/Settings footers, emulator start/stop, force-free are absent for MONITOR;
   the role banner reads **"enforced by the daemon"** (daemon-confirmed MONITOR).
3. F6 rendered-UI check: eyeball the Doctor rows including at least one FAIL row and note the glyph
   (`AlertTriangle` + `doctor_status_fail` per F2).
4. Record raw curl outputs as the contrast halves if the transcript wants the client-side copy;
   the authoritative 403 bodies are above.

Client-side verdict: **pending** (not executed in this phase).
