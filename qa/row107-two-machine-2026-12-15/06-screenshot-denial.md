# Scenario 06 — screenshot denial for MONITOR and rule-side contrast (recorded 2026-12-15)

Status: **server-side half recorded on winbox; client-side half pending-Orchy (machine B console GUI).**
Server version under test: `0.1.9-57-g5d24b51` (token mode active on loopback).

## Server-side half

The access file has no `CORRAL_MONITOR_SCREENSHOTS` grant, so a monitor's screenshot read is
refused by the interceptor with the policy line naming the grant key:

```
$ curl -s -H "Authorization: Bearer <monitor-token>" \
    http://127.0.0.1:8798/api/devices/0123456789ABCDEF/screenshot
HTTP 403
corral: monitor cannot screenshot:read 0123456789ABCDEF — add it to CORRAL_MONITOR_SCREENSHOTS
```

The `?owner=` parameter is ignored for a monitor — the interceptor's grant check runs before the
cooperative observer policy, so the seeded observer string grants a monitor nothing.

Rule-side contrast (real device, claim → screenshot → free; no lease left behind):

```
$ curl -s -X POST -H "Authorization: Bearer <rule-token>" -H "Content-Type: application/json" \
    -d '{"selector":{"serial":"0123456789ABCDEF"},"owner":"row107-probe","pid":0,"ttlSeconds":120,"waitSeconds":0}' \
    http://127.0.0.1:8798/api/leases
HTTP 200
{"serial":"0123456789ABCDEF","owner":"row107-probe","expiresAt":1797328789}

$ curl -s -o /tmp/row107-rule-shot.png -H "Authorization: Bearer <rule-token>" \
    "http://127.0.0.1:8798/api/devices/0123456789ABCDEF/screenshot?owner=row107-probe"
HTTP 200 bytes 53029 content_type image/png
magic: 89 50 4e 47 0d 0a 1a 0a

$ curl -s -X DELETE -H "Authorization: Bearer <rule-token>" -H "Content-Type: application/json" \
    -d '{"owner":"row107-probe","force":false}' http://127.0.0.1:8798/api/leases/0123456789ABCDEF
HTTP 200
{"freed":true}
```

After the free, `GET /api/status` reports `0123456789ABCDEF` with `lease: null`. Full probe log:
[`server-side-probes.log`](server-side-probes.log).

Server-side verdict: MONITOR is denied 403 with the policy line naming
`CORRAL_MONITOR_SCREENSHOTS`; the rule token can screenshot a leased device (PNG, 53029 bytes) and
the probe lease was released.

## Client-side half — pending-Orchy (Linux box `.12`)

Needs:
1. Console in the sandbox as MONITOR; request a live view / screenshot.
2. Record the rendered denial line — it must be F3's fixed policy wording (naming
   `CORRAL_MONITOR_SCREENSHOTS` / observer grant), never "the daemon did not answer". This is the
   rendered proof of F3.
3. Rule-side screenshot succeeds on winbox as contrast (server-side result above; console-side
   rendered contrast pending).

Client-side verdict: **pending** (not executed in this phase).
