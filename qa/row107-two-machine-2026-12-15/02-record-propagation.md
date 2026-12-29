# Scenario 02 — record propagation into the sandbox gates (recorded 2026-12-15)

Status: **server-side half recorded on winbox; client-side half pending-Orchy (machine B sandbox).**
Server version under test: `0.1.9-57-g5d24b51` (token mode active on loopback).

## Server-side half

The host daemon serves the live device pool to both roles, and the Doctor view exposes only the
read-only status a monitor may see.

```
$ curl -s -H "Authorization: Bearer <rule-token>" http://127.0.0.1:8798/api/devices
HTTP 200
[{"serial":"0123456789ABCDEF","state":"device","model":"CT07","osVersion":"6.0"}]

$ curl -s -H "Authorization: Bearer <monitor-token>" http://127.0.0.1:8798/api/devices
HTTP 200
[{"serial":"0123456789ABCDEF","state":"device","model":"CT07","osVersion":"6.0"}]

$ curl -s -H "Authorization: Bearer <monitor-token>" http://127.0.0.1:8798/api/doctor
HTTP 200
{"adb":"C:\\Users\\ciszk\\AppData\\Local\\Android\\Sdk\\platform-tools\\adb.exe","layers":[{"layer":"daemon","status":"ok","detail":"serving 1 device(s)"},{"layer":"sdk-shim","status":"skipped","detail":"unmanaged adb path (C:\\Users\\ciszk\\AppData\\Local\\Android\\Sdk\\platform-tools\\adb.exe)"},{"layer":"rules","status":"ok","detail":"C:\\Users\\ciszk\\.config\\corral\\rules (6 readonly)"}]}

$ curl -s -H "Authorization: Bearer <rule-token>" http://127.0.0.1:8798/api/status
HTTP 200
{"devices":[{"serial":"0123456789ABCDEF","lease":null}],"adb":"C:\\Users\\ciszk\\AppData\\Local\\Android\\Sdk\\platform-tools\\adb.exe","version":"0.1.9-57-g5d24b51","pid":35696}
```

Full probe log: [`server-side-probes.log`](server-side-probes.log).

Server-side verdict: the host pool (`0123456789ABCDEF`) is served to rule and monitor over the
loopback endpoint with no leases held; the sandbox client has an authoritative device list to
propagate.

## Client-side half — pending-Orchy (Linux box `.12`)

Needs:
1. Tunnel forwards `18798`/`18799` → winbox `8798` and `15037` → winbox `5037` up.
2. Sandbox HOME with the record written by scenario 01 (or a prior `install.sh --client --url ...`).
3. Verifications: `cat <sandbox>/.config/corral/url` shows the editor's two lines; `corral devices`
   and wrapper `adb devices` in the sandbox list winbox serials (`0123456789ABCDEF`) through
   `18799`/`15037`.
4. Optional mismatch line: hand-set a foreign `ADB_SERVER_SOCKET` in the sandbox ⇒ fail-closed
   refusal naming the mismatch, then restore.

Client-side verdict: **pending** (not executed in this phase).
