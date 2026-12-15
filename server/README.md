# TAK Lens server

A small Cursor-on-Target (CoT) broker for a Windows PC with a live web map. TAK clients
(the TAK Lens Android app, ATAK, WinTAK, iTAK) connect over **plain TCP** and stream
CoT XML; everything shows up on a map in the browser, and the browser can push markers and
chat back out to every client.

Python 3.11+, standard library only. No TLS, no login: use it on a network you trust.

## Run

```powershell
python takserver.py --sim          # or:  .\run_server.ps1 -Sim
```

Then open <http://127.0.0.1:8098/>. `run_server.ps1` also prints the PC's LAN addresses.

| Option | Default | |
|---|---|---|
| `--cot-port` | 8088 | CoT TCP streaming port |
| `--web-port` | 8098 | web map, SSE and HTTP API |
| `--bind` | 0.0.0.0 | address for both ports (`127.0.0.1` = this PC only) |
| `--sim` | off | start with six simulated units |
| `--center LAT,LON` | 35.7796,-78.6382 | simulation / first map centre (`--center=-33.86,151.21` for a negative latitude) |
| `--quiet` | off | no per-event console lines (connects and the 30 s stats line stay) |

Ctrl+C stops it. The first run may bring up a Windows Firewall prompt; allow Python on
private networks or other devices cannot connect.

`scenario_fob.py --center LAT,LON [--front DEG]` is a second, larger exercise: a TAK client
that puts a battalion (fire teams to battalion COC), the FLOT and the known enemy around the
place you give, with radio traffic up the chain. Run it next to the server (without `--sim`);
Ctrl+C removes what it added. It draws the defence too (perimeter and posts, wire, machine guns and
their final protective lines, LP/OPs, planned fires; `--no-defense` leaves it out). The web map
colours a drawn line by its name: FLOT red, PERIMETER blue, WIRE green, FPL orange, others yellow.

## Connect a TAK client

Use the PC's LAN address and port **8088**, protocol **TCP** (streaming, no SSL), the same
kind of input as "TCP 8087" on FreeTAKServer / TAK Server.

- ATAK: Settings > Network Preferences > Manage Server Connections (TAK Servers) > Add:
  address = PC address, port 8088, protocol TCP (under Advanced Options), no authentication.
  Menu names differ a little between ATAK versions.
- WinTAK: Settings > Network Preferences > Manage Server Connections > Add, protocol TCP.
- TAK Lens app: server address `PC-address:8088`.

The server speaks CoT XML only. It never offers the TAK protobuf protocol, so clients stay
on XML.

## What the broker does

- Every valid event from a client is relayed, byte for byte plus a newline, to every *other* client.
- The latest event per uid is cached until it goes stale; a new client gets the cache at once.
  Chat (`b-t-f*`), pings (`t-x-c-*`) and deletes are never cached.
- A client is named (clients list) by its first position report. A client that first names itself in a
  ping and then reports a uid other than the ping's own (`X-ping` -> `X`), such as an exercise feeding
  many units, keeps the ping name.
- `t-x-c-t` ping gets a `t-x-c-t-r` reply to the sender only. `t-x-d-d` removes the linked uid.
  `b-a-o-can` removes the matching `b-a-o-*` alert (same uid or same link uid).
- Lifetime is `stale - time` from the event itself, counted from when it arrived, so a device
  with a wrong clock is not evicted early. A 1 s sweeper drops stale entries.
- Bad input never drops the connection: malformed XML, anything with `<!DOCTYPE`/`<!ENTITY`,
  and events over 256 KB are discarded and the stream resyncs on the next `<event`.
- Each client has a bounded send queue (500); when it is full the oldest position reports
  are shed. A client silent for 5 minutes is dropped.

## HTTP API (port 8098)

`POST` bodies are JSON (max 64 KB). Replies are JSON: `{"ok":true,...}` or, with status 400
(413 over 64 KB), `{"ok":false,"error":"..."}`. Browser requests from another origin get 403.

| Request | Body | Effect |
|---|---|---|
| `GET /` | | the web map |
| `GET /api/state` | | full snapshot (same shape as the SSE `snapshot`) |
| `GET /events` | | Server-Sent Events stream, see below |
| `POST /api/marker` | `{lat, lon, kind, name?}` | kind = `hostile` `friendly` `neutral` `unknown` `spot`; creates `TAKLENS-SRV-<n>` (`a-h-G`, `a-f-G`, `a-n-G`, `a-u-G`, `b-m-p-s-m`), stale 1 h, sent to all clients. Returns `uid`, `item`. |
| `POST /api/chat` | `{text, callsign?}` | GeoChat `b-t-f` to All Chat Rooms from `TAK-SERVER` (or `callsign`) |
| `POST /api/delete` | `{uid}` | broadcasts `t-x-d-d` and uncaches. Returns `removed`. |
| `POST /api/sim` | `{on, lat?, lon?}` | start/stop the simulation, optionally re-centred. Returns `sim`, `center`. |
| `POST /api/clear` | `{}` | deletes every server-created marker. Returns `removed`. |

```powershell
Invoke-RestMethod http://127.0.0.1:8098/api/marker -Method Post -ContentType application/json `
  -Body '{"lat":35.7796,"lon":-78.6382,"kind":"hostile","name":"TANGO-1"}'
```

### SSE messages (`GET /events`)

One JSON object per `data:` line; a `: hb` comment every 10 s. All times are epoch seconds
on the server clock.

```text
{"type":"snapshot","now":t,"server":{"name","version","started","cot_port","web_port"},
 "center":[lat,lon],"sim":bool,"items":[item],"chat":[msg],"clients":[client],"stats":{},"log":[{"t","line"}]}
{"type":"upsert","item":item}
{"type":"remove","uid":"...","reason":"stale"|"delete"|"cancel"}
{"type":"chat","msg":msg}
{"type":"clients","clients":[client]}
{"type":"stats","now":t,"stats":{"uptime","clients","web","contacts","connections","events_in",
                                  "events_out","malformed","rejected","oversize","dropped","pings"}}
{"type":"sim","on":bool,"center":[lat,lon]}
{"type":"log","t":t,"line":"..."}

item   = {"uid","type","kind":"unit"|"spot"|"alert"|"other","how","callsign","lat","lon","hae",
          "course","speed","remarks","group","role","time","updated","expires","ttl",
          "source":"client:<id>"|"sim"|"server","link","emergency":null|{"type","callsign","cancel"},
          "echelon":"A".."N"|"","hq":bool,"points":[[lat,lon],...]}
msg    = {"id","time","sender","senderUid","room","text","source"}
client = {"id","addr","connected","in","out","dropped","uid","callsign"}
```

`lat`/`lon` are null when the event had no usable point; `hae`, `course`, `speed` are null when unknown.
`echelon` is letter 12 of `<__milsym id>` (A team ... F battalion ... N), `hq` is letter 11 in A to D,
`points` come from `<link point="lat,lon">` (bad ones skipped, at most 200).

## The web map

Right-click (long-press on touch) the map to drop a hostile / friendly / neutral / unknown /
spot marker. The panel lists clients, contacts (click = fly to, x twice = delete), chat and
the server's event log. Toolbar: Imagery / Street, Sim, Centre sim here, Follow, Fit all,
Trails. Follow starts on "Auto": the first UAV (`...-Q` type) is followed until you drag the
map. Leaflet and the map tiles come from the internet; offline, the panels still work and the
map area says so (`/?nomap` shows that look).

The satellite layer is USGS The National Map imagery (public domain, United States only, sharp
to about zoom 16). To use another source, add `?tiles=<url template with {z}/{y}/{x}>` to the
page URL (and `&tilesmax=<zoom>` for how deep it has imagery), for example your own Esri or
Mapbox tile service with a key. The street layer is OpenStreetMap.

Ground units show what they are inside the frame (infantry, mortar, recon, medical, armour,
vehicle, from the CoT type) and, when the event has a `<__milsym id>`, the echelon above the
frame and a headquarters staff. A `u-d-f` drawing with `<link point>` entries is a dotted line.

Declutter: **Detail** `Auto / All / Plt+ / Co+` sets which echelons are on the map. Auto never hides a
hostile unit and never goes past Co+. Auto hides the
lowest echelons as you zoom out until at most 15% of the remaining symbols touch (it shows the level it
picked, e.g. `Auto · Plt+`). Units without an echelon, marks, alerts, air tracks and the selected or
followed contact always show. Labels are placed below, right, left or above their symbol, whichever
hits no other label or symbol, else left off (hover the symbol to read it). The contacts panel is
grouped (alerts, hostile, friendly by echelon high to low, others) with counts, collapsible, with a
filter box (all words must match name, uid, type or the description); a row says what the contact is
in words (also the "What" line of the map popup) and "hidden on the map" when Detail hides it.

## Tests

```powershell
python test_server.py            # all checks, exit code 1 on any failure
python test_server.py sim chat   # only tests whose name contains a word
```

## Files

`takserver.py` server · `cot.py` CoT splitter, parser, builders · `web/index.html` the map ·
`test_server.py` tests · `scenario_fob.py` FOB exercise client · `run_server.ps1` launcher
