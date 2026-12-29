# Scenario 04 — remote Install hiding / monitor update path (recorded 2026-12-15)

Status: **server-side half recorded on winbox; client-side half pending-Orchy (machine B console GUI).**
Server version under test: `0.1.9-57-g5d24b51` (token mode active on loopback).

## Server-side half

Install is a rule-only client surface; the update *check* is monitor-callable. The server exposes
no install endpoint and refuses a monitor config write (the update-check switch is rule-only).

```
$ curl -s -H "Authorization: Bearer <monitor-token>" http://127.0.0.1:8798/api/update
HTTP 200
{"currentVersion":"0.1.9-57-g5d24b51","state":"UPDATE_AVAILABLE","latestVersion":"v0.1.10","updateAvailable":true,"releaseUrl":"https://github.com/ciszkin/corral/releases/tag/v0.1.10","checksEnabled":true,"reason":null,"httpStatus":null}

$ curl -s -H "Authorization: Bearer <rule-token>" http://127.0.0.1:8798/api/update
HTTP 200
{"currentVersion":"0.1.9-57-g5d24b51","state":"UPDATE_AVAILABLE","latestVersion":"v0.1.10","updateAvailable":true,"releaseUrl":"https://github.com/ciszkin/corral/releases/tag/v0.1.10","checksEnabled":true,"reason":null,"httpStatus":null}

$ curl -s -X PUT -H "Authorization: Bearer <monitor-token>" -H "Content-Type: application/json" \
    -d '{"settings":{"CORRAL_UPDATE_CHECK":"off"}}' http://127.0.0.1:8798/api/config
HTTP 403
corral: monitor cannot config:write
```

Full probe log: [`server-side-probes.log`](server-side-probes.log).

Server-side verdict: `GET /api/update` is monitor-callable (both roles 200, `UPDATE_AVAILABLE`
`v0.1.10`), while the monitor is refused the update-check config write (403); there is no server
Install route. The monitor can Check now but cannot apply an Install.

## Client-side half — pending-Orchy (Linux box `.12`)

Needs:
1. Console in the sandbox connected to the host as MONITOR (monitor token entered in memory).
2. Update row on B shows **no Install control** for MONITOR (Check now may be present); the winbox
   rule-side console shows Install — record the contrast.
3. Confirm `corral update --apply` from the sandbox is meaningless-by-design and record the client-mode
   wording (to reconfirm at run).

Client-side verdict: **pending** (not executed in this phase).
