# Scenario 05 — monitor-token rotation drill (recorded 2026-12-15)

Status: **server-side half recorded on winbox; live-session observation pending-Orchy (machine B).**
Server version under test: `0.1.9-57-g5d24b51` (token mode active on loopback).
Token values are never recorded; only 6-character prefixes and 43-character lengths.

## Server-side half

Rotation used the shipped verb on the live host:
`corral access token rotate --role monitor`.

```
old monitor: prefix=QPNFEl len=43
new monitor: prefix=8gtmyM len=43
changed=yes
rule token unchanged=yes

$ curl -s -H "Authorization: Bearer <old-monitor-token>" http://127.0.0.1:8798/api/whoami
HTTP 401
corral: access token required (see ~/.config/corral/access)

$ curl -s -H "Authorization: Bearer <old-monitor-token>" http://127.0.0.1:8798/api/devices
HTTP 401
corral: access token required (see ~/.config/corral/access)

$ curl -s -H "Authorization: Bearer <new-monitor-token>" http://127.0.0.1:8798/api/whoami
HTTP 200
{"role":"monitor","capabilities":{"pool:read":true,"lease:write":false,"config:write":false,"emulator:control":false,"screenshot:read":false,"mcp:use":false}}

$ curl -s -H "Authorization: Bearer <rule-token>" http://127.0.0.1:8798/api/whoami
HTTP 200
{"role":"rule","capabilities":{"pool:read":true,"lease:write":true,"config:write":true,"emulator:control":true,"screenshot:read":true,"mcp:use":true}}

$ curl -s http://127.0.0.1:8798/api/whoami   # tokenless
HTTP 401
corral: access token required (see ~/.config/corral/access)
```

Full log: [`rotation-drill.log`](rotation-drill.log).

Server-side verdict: rotation replaced exactly the monitor line; the old token 401s immediately and
the new token 200s as MONITOR; the rule token stayed byte-identical and still 200s. The file-change
reload/revocation happens per request (no daemon restart needed).

## Client-side half — pending-Orchy (Linux box `.12`)

Needs:
1. A live console session on B established with the pre-rotation monitor token (do this **before**
   rotating if the drill is repeated; this run rotated at the end of the server-side pass, so the
   new token prefix for any fresh client session is `8gtmyM`, length 43).
2. Observe the next console call with the old token returning 401 (transcript line), then re-enter
   the new token in the connection dialog and observe 200 recovery.
3. Note any observable WS/MCP-session drop on rotation (server-side revocation cancels open WS bound
   to the old generation and closes MCP sessions; client-side recording pending).

Client-side verdict: **pending** (not executed in this phase).
