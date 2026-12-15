#!/usr/bin/env python3
"""A FOB exercise for any TAK server: a USMC infantry battalion from fire team to battalion COC around a
forward operating base, the front line close by, and the known enemy beyond it.

  python scenario_fob.py --center LAT,LON [--front DEG] [--host 127.0.0.1] [--port 8088]

--center is the FOB (the battalion COC); --front is the compass bearing from the FOB to the enemy (default 0,
north). The script is an ordinary TAK client (CoT XML over TCP): it reports every unit, moves the ones that
move, draws the FLOT, and plays radio traffic up the chain (fire team -> squad -> platoon -> company -> COC).
It also shows the defence (leave it out with --no-defense): the FOB perimeter and its posts, tactical wire in
front of the rifle companies, the machine guns with their final protective lines, LP/OPs and the planned fires.
Ctrl+C removes everything it put on the map. The file holds metres only; the place comes from --center.

Each unit carries a 2525 code in <__milsym>: letter 11 marks a headquarters, letter 12 the echelon
(A team, B squad, C section, D platoon, E company, F battalion).
"""
import argparse, math, socket, sys, time, uuid
from xml.sax.saxutils import quoteattr, escape

INF, MORTAR, MED, RECON, ARMOR, VEH = "G-U-C-I", "G-U-C-F-M", "G-U-S-M", "G-U-C-R", "G-U-C-A-A", "G-E-V"
UAS = "A-M-F-Q"
FN = {INF: "UCI---", MORTAR: "UCFM--", MED: "USM---", RECON: "UCR---", ARMOR: "UCAA--", VEH: "EV----", UAS: "MFQ---"}

# id, callsign, affiliation, function, echelon, hq, x (m right), y (m forward), movement
#   movement: None | ("path", [(x, y), ...], m/s) there and back along the points | ("loop", [...], m/s) | ("orbit", r, m/s)
UNITS = [
    # battalion: COC and the companies around the FOB
    ("BN",   "1ST BN COC",           "f", INF,    "F", 1,    0,    0, None),
    ("HS",   "H&S CO",               "f", INF,    "E", 0,  -70,  -50, None),
    ("BAS",  "BN AID STATION",       "f", MED,    "D", 0,   60,  -60, None),
    ("WCO",  "WPNS CO",              "f", INF,    "E", 1, -110,   50, None),
    ("81",   "81MM MORTAR PLT",      "f", MORTAR, "D", 0,  -30, -170, None),
    ("CAAT", "CAAT RED",             "f", ARMOR,  "C", 0,  160,  220, ("path", [(160, 220), (340, 250), (540, 230)], 6.0)),
    ("CCO",  "C CO (RESERVE)",       "f", INF,    "E", 1,   90,   40, None),
    ("QRF",  "QRF 1ST PLT C CO",     "f", INF,    "D", 0,   40,  110, None),
    ("SS",   "SCOUT SNIPER TM 1",    "f", RECON,  "A", 0, -640,  560, None),
    ("RAVEN", "RAVEN 1",             "f", UAS,    "",  0,    0,  700, ("orbit", 300, 14.0)),
    # A company, left: shown down to the fire teams of 1st squad, 1st platoon
    ("ACO",  "A CO",                 "f", INF,    "E", 1, -300,  300, None),
    ("A60",  "A CO 60MM SECT",       "f", MORTAR, "C", 0, -270,  245, None),
    ("A1",   "1ST PLT A CO",         "f", INF,    "D", 1, -440,  440, None),
    ("A11",  "1ST SQD 1/A",          "f", INF,    "B", 0, -520,  505, None),
    ("A111", "FT1 1/1/A",            "f", INF,    "A", 0, -565,  540, None),
    ("A112", "FT2 1/1/A",            "f", INF,    "A", 0, -520,  555, None),
    ("A113", "FT3 1/1/A",            "f", INF,    "A", 0, -475,  540, None),
    ("A12",  "2ND SQD 1/A",          "f", INF,    "B", 0, -420,  525, None),
    ("A13",  "3RD SQD 1/A",          "f", INF,    "B", 0, -340,  520, None),
    ("A2",   "2ND PLT A CO",         "f", INF,    "D", 0, -180,  470, None),
    ("A21",  "1ST SQD 2/A (PATROL)", "f", INF,    "B", 0, -180,  520, ("loop", [(-180, 520), (-120, 640), (-40, 660), (-60, 540)], 1.2)),
    ("A3",   "3RD PLT A CO",         "f", INF,    "D", 0, -300,  170, None),
    # B company, right
    ("BCO",  "B CO",                 "f", INF,    "E", 1,  300,  300, None),
    ("B60",  "B CO 60MM SECT",       "f", MORTAR, "C", 0,  330,  245, None),
    ("B1",   "1ST PLT B CO",         "f", INF,    "D", 0,  180,  480, None),
    ("B2",   "2ND PLT B CO",         "f", INF,    "D", 0,  390,  470, None),
    ("B3",   "3RD PLT B CO",         "f", INF,    "D", 0,  300,  170, None),
    # the known enemy, beyond the FLOT
    ("E1",   "EN SQD",               "h", INF,    "B", 0, -500,  790, None),
    ("E2",   "EN MG PSN",            "h", INF,    "A", 0, -330,  730, None),
    ("E3",   "EN PLT (-)",           "h", INF,    "D", 0,  120,  900, None),
    ("E4",   "EN OP",                "h", RECON,  "A", 0,  470,  720, None),
    ("E5",   "EN 82MM MORTAR",       "h", MORTAR, "C", 0,  360, 1180, None),
    ("E6",   "EN TECHNICAL",         "h", VEH,    "",  0,  -80, 1050, ("path", [(-80, 1050), (160, 1010), (420, 1000)], 7.0)),
    ("E7",   "EN CO CP",             "h", INF,    "E", 1,  160, 1420, None),
    ("E8",   "EN UAS",               "h", UAS,    "",  0,  150,  820, ("orbit", 180, 12.0)),
    # not yet identified, and people who are not in the fight
    ("U1",   "POSS IED",             "u", "G",    "",  0, -140,  640, None),
    ("N1",   "CIV VEH",              "n", VEH,    "",  0,  650, -100, ("path", [(650, -100), (640, 160), (660, 420)], 5.0)),
]
SPOTS = [("LZ", "LZ ROBIN", 130, -130), ("ECP", "ECP 1", 0, 140), ("CCP", "CCP", 70, -30)]


def flot_y(x):
    return 600 + 35 * math.sin(x / 220.0)


FLOT = [(x, flot_y(x)) for x in range(-780, 781, 130)]

# the defence. Lines are named so a map can tell them apart: PERIMETER, WIRE, FPL (a machine gun's final
# protective line: grazing fire along the front of the wire, the two guns of a company crossing).
WIRE_OUT, GUN_BACK = 55, 10     # the wire is 55 m forward of the FLOT; a gun sits 10 m behind it
PERIMETER = [(-180, 140), (180, 140), (200, -40), (180, -220), (-180, -220), (-200, -40), (-180, 140)]
GUNS = [("MGA1", "MG A1 M240", -700, -300), ("MGA2", "MG A2 M240", -60, -460),    # id, name, gun x, FPL end x
        ("MGB1", "MG B1 M240", 60, 460), ("MGB2", "MG B2 M240", 700, 300)]
DEF_LINES = [("PERIM", "FOB PERIMETER", PERIMETER, "Berm and wire around the FOB"),
             ("WIREA", "TAC WIRE A", [(x, flot_y(x) + WIRE_OUT) for x in (-760, -520, -280, -50)], "Tactical wire, A CO"),
             ("WIREB", "TAC WIRE B", [(x, flot_y(x) + WIRE_OUT) for x in (50, 280, 520, 760)], "Tactical wire, B CO")]
DEF_LINES += [("FPL" + g[0][2:], "FPL " + g[1][:5], [(g[2], flot_y(g[2]) - GUN_BACK), (g[3], flot_y(g[3]) + WIRE_OUT + 15)],
               "Final protective line") for g in GUNS]
DEF_SPOTS = [(g[0], g[1], g[2], flot_y(g[2]) - GUN_BACK, "Machine gun position") for g in GUNS]
DEF_SPOTS += [("P%d" % (i + 1), "POST %d" % (i + 1), x, y, "Guard post on the FOB perimeter")
              for i, (x, y) in enumerate([(-180, 140), (180, 140), (180, -220), (-180, -220)])]
DEF_SPOTS += [("LP1", "LP/OP 1", -620, 700, "Listening post / observation post"),
              ("LP2", "LP/OP 2", 260, 700, "Listening post / observation post"),
              ("T1", "TGT AB1001", -330, 705, "Planned target, 81mm"),
              ("FPF81", "FPF 81MM", 0, 700, "Final protective fire, 81mm: the gap between the companies"),
              ("FPFA", "FPF A 60MM", -460, 705, "Final protective fire, A CO 60mm"),
              ("FPFB", "FPF B 60MM", 400, 705, "Final protective fire, B CO 60mm")]

# radio traffic, up the chain and back down: (sender id, text)
TRAFFIC = [
    ("A112", "1ST SQD, FT2: MOVEMENT TO OUR FRONT, 3 PAX, TREELINE 250M."),
    ("A11",  "ALPHA 1, 1ST SQD: SPOT REPORT. 3 EN PAX SETTING AN MG, 250M FWD OF FT2. OBSERVING."),
    ("A1",   "ALPHA 6, ALPHA 1: SALUTE. SQD SIZE, MG PSN, STATIONARY, 250M FWD OF MY 1ST SQD. REQ 60MM ON CALL."),
    ("A60",  "ALPHA 6, 60S: LAID ON EN MG PSN, READY."),
    ("ACO",  "COC, ALPHA 6: CONTACT REPORT. EN MG PSN FWD OF 1ST PLT. REQ 81S PRIORITY OF FIRES."),
    ("BN",   "ALPHA 6, COC: COPY ALL. 81S ARE YOURS. RAVEN 1 RETASKED TO YOUR FRONT."),
    ("81",   "COC, 81S: LAID ON TGT AB1001, 4 GUNS UP."),
    ("SS",   "COC, SNIPER 1: EYES ON EN TECHNICAL MOVING EAST-WEST BEHIND THE EN PLT."),
    ("A21",  "ALPHA 2, PATROL: CHECKPOINT 3, NOTHING SIGNIFICANT TO REPORT. CONTINUING."),
    ("BCO",  "COC, BRAVO 6: EN OP FWD OF 2ND PLT STILL ACTIVE. NO CHANGE."),
    ("BN",   "ALL STATIONS, COC: EN 82MM ACTIVE. FOB AT STAND-TO. QRF TO REDCON 1."),
    ("QRF",  "COC, QRF: REDCON 1, STAGED AT ECP 1."),
    ("BAS",  "COC, BAS: CCP MANNED, 2 LITTER TEAMS STANDING BY."),
    ("CAAT", "COC, CAAT RED: MSR CLEAR FROM ECP 1 TO B CO. CONTINUING SCREEN."),
    ("A1",   "ALPHA 6, ALPHA 1: TAC WIRE INTACT. MG A1 AND A2 LAID ON THEIR FPL. LP/OP 1 IS OUT."),
    ("BN",   "ALL STATIONS, COC: FPF 81MM COVERS THE GAP BETWEEN A AND B CO. LP/OPS REPORT EVERY 30 MIKES."),
]


def iso(t):
    return time.strftime("%Y-%m-%dT%H:%M:%S", time.gmtime(t)) + ".%03dZ" % (int(t * 1000) % 1000)


class World:
    def __init__(self, lat0, lon0, front):
        self.lat0, self.lon0, self.b = lat0, lon0, math.radians(front)
        self.mlat, self.mlon = 111320.0, 111320.0 * math.cos(math.radians(lat0))

    def ne(self, x, y):
        return -x * math.sin(self.b) + y * math.cos(self.b), x * math.cos(self.b) + y * math.sin(self.b)

    def ll(self, x, y):
        n, e = self.ne(x, y)
        return self.lat0 + n / self.mlat, self.lon0 + e / self.mlon


def event(uid, typ, how, lat, lon, detail, stale_s, hae=None):
    now = time.time()
    return ('<event version="2.0" uid=%s type=%s how="%s" time="%s" start="%s" stale="%s">'
            '<point lat="%.7f" lon="%.7f" hae="%s" ce="15.0" le="9999999.0"/><detail>%s</detail></event>\n'
            % (quoteattr(uid), quoteattr(typ), how, iso(now), iso(now), iso(now + stale_s), lat, lon,
               "9999999.0" if hae is None else "%.1f" % hae, detail)).encode()


ECH = {"A": "fire team", "B": "squad", "C": "section", "D": "platoon", "E": "company", "F": "battalion", "": "unit"}


class Unit:
    def __init__(self, row):
        (self.id, self.name, self.aff, self.fn, self.ech, self.hq, self.x, self.y, self.move) = row
        self.uid = "FOBEX-" + self.id
        self.type = "a-%s-%s" % (self.aff, self.fn)
        self.course, self.speed, self.s, self.next = 0.0, 0.0, 0.0, 0.0
        self.cx, self.cy = self.x, self.y
        if self.move and self.move[0] in ("path", "loop"):
            pts = list(self.move[1])
            self.pts = pts + [pts[0]] if self.move[0] == "loop" else pts + pts[-2::-1]   # closed, or there and back
            self.seg = [math.hypot(b[0] - a[0], b[1] - a[1]) for a, b in zip(self.pts, self.pts[1:])]
            self.total = sum(self.seg)

    def step(self, dt, w):
        if not self.move:
            return
        px, py = self.x, self.y
        self.s += self.move[2] * dt
        if self.move[0] == "orbit":
            a = self.s / self.move[1]
            self.x, self.y = self.cx + self.move[1] * math.sin(a), self.cy + self.move[1] * math.cos(a)
        else:
            d = self.s % self.total
            for (a, b), L in zip(zip(self.pts, self.pts[1:]), self.seg):
                if d <= L and L > 0:
                    f = d / L
                    self.x, self.y = a[0] + (b[0] - a[0]) * f, a[1] + (b[1] - a[1]) * f
                    break
                d -= L
        n0, e0 = w.ne(px, py)
        n1, e1 = w.ne(self.x, self.y)
        if dt > 0 and (n1 != n0 or e1 != e0):
            self.course = math.degrees(math.atan2(e1 - e0, n1 - n0)) % 360
            self.speed = math.hypot(n1 - n0, e1 - e0) / dt

    def cot(self, w):
        lat, lon = w.ll(self.x, self.y)
        air = self.fn == UAS
        sidc = "S%s%sP%s%s%s---" % (self.aff.upper(), "A" if air else "G", FN.get(self.fn, "------"),
                                    "A" if self.hq else "-", self.ech or "-")
        det = "<contact callsign=%s/><__milsym id=\"%s\"/>" % (quoteattr(self.name), sidc)
        if self.move:
            det += '<track course="%.1f" speed="%.1f"/>' % (self.course, self.speed)
        if self.aff == "f":
            det += '<__group name="%s" role="%s"/>' % ("Cyan", "HQ" if self.hq else "Team Member")
        det += "<remarks>%s</remarks>" % escape("FOB exercise: %s %s%s" % (
            {"f": "friendly", "h": "known enemy", "u": "unidentified", "n": "neutral"}[self.aff], ECH[self.ech],
            " headquarters" if self.hq else ""))
        return event(self.uid, self.type, "m-g" if self.aff == "f" else "h-g-i-g-o", lat, lon, det,
                     12.0 if self.move else 40.0, hae=120.0 if air else None)


def chat(u, text, w):
    lat, lon = w.ll(u.x, u.y)
    room = "All Chat Rooms"
    det = ('<__chat parent="RootContactGroup" groupOwner="false" chatroom="%s" id="%s" senderCallsign=%s>'
           '<chatgrp uid0=%s uid1="%s" id="%s"/></__chat><link uid=%s type="a-f-G-U-C" relation="p-p"/>'
           '<remarks source=%s to="%s" time="%s">%s</remarks>'
           % (room, room, quoteattr(u.name), quoteattr(u.uid), room, room, quoteattr(u.uid),
              quoteattr("BAO.F.ATAK." + u.uid), room, iso(time.time()), escape(text)))
    return event("GeoChat.%s.%s.%s" % (u.uid, room, uuid.uuid4()), "b-t-f", "h-g-i-g-o", lat, lon, det, 86400)


def line(w, sid, name, xy, remarks, argb):
    """A drawn line (u-d-f). Its own point is the middle of its middle piece, where a map puts the name."""
    pts = [w.ll(x, y) for x, y in xy]
    k = (len(xy) - 1) // 2
    mid = w.ll((xy[k][0] + xy[k + 1][0]) / 2.0, (xy[k][1] + xy[k + 1][1]) / 2.0) if len(xy) % 2 == 0 else pts[len(pts) // 2]
    det = "".join('<link point="%.7f,%.7f"/>' % p for p in pts)
    det += ('<contact callsign=%s/><strokeColor value="%d"/><strokeWeight value="4.0"/>'
            '<labels_on value="true"/><remarks>%s</remarks>' % (quoteattr(name), argb, escape(remarks)))
    return event("FOBEX-" + sid, "u-d-f", "h-e", mid[0], mid[1], det, 120)


LINE_ARGB = {"FLOT": -65536, "PERIM": -9517313, "WIRE": -8651670, "FPL": -26052}   # red, blue, green, orange


def statics(w, defense=True):
    out = []
    spots = [s + ("FOB exercise control measure",) for s in SPOTS] + (DEF_SPOTS if defense else [])
    for sid, name, x, y, remarks in spots:
        lat, lon = w.ll(x, y)
        out.append(event("FOBEX-" + sid, "b-m-p-s-m", "h-g-i-g-o", lat, lon,
                         "<contact callsign=%s/><remarks>%s</remarks>" % (quoteattr(name), escape(remarks)), 120))
    out.append(line(w, "FLOT", "FLOT", FLOT, "Forward line of own troops", LINE_ARGB["FLOT"]))
    for sid, name, xy, remarks in (DEF_LINES if defense else []):
        out.append(line(w, sid, name, xy, remarks, next(v for k, v in LINE_ARGB.items() if sid.startswith(k))))
    return out


def static_uids(defense=True):
    return (["FOBEX-" + s[0] for s in SPOTS] + ["FOBEX-FLOT"]
            + (["FOBEX-" + s[0] for s in DEF_SPOTS + DEF_LINES] if defense else []))


def delete(uid):
    det = '<link uid=%s relation="none" type="none"/><__forcedelete/>' % quoteattr(uid)
    return event(str(uuid.uuid4()), "t-x-d-d", "m-g", 0, 0, det, 20)


def ping():
    return event("FOBEX-ping", "t-x-c-t", "m-g", 0, 0, '<contact callsign="EXERCISE CONTROL"/>', 20)


SLEEP = time.sleep          # the pause between rounds (the tests replace it to stop the loop)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--center", required=True, metavar="LAT,LON", help="the FOB (battalion COC)")
    ap.add_argument("--front", type=float, default=0.0, help="compass bearing from the FOB to the enemy (0 = north)")
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=8088)
    ap.add_argument("--no-defense", action="store_true", help="leave out the perimeter, wire, guns, LP/OPs and fires")
    ap.add_argument("--chat-every", type=float, default=18.0, help="seconds between radio messages (0 = none)")
    a = ap.parse_args(argv)
    lat0, lon0 = (float(v) for v in a.center.split(","))
    w = World(lat0, lon0, a.front)
    units = [Unit(r) for r in UNITS]
    by_id = {u.id: u for u in units}
    defense = not a.no_defense
    all_uids = [u.uid for u in units] + static_uids(defense)
    print("FOB exercise: %d units, %d marks and lines, FLOT 600 m out on bearing %03.0f. Ctrl+C clears the map."
          % (len(units), len(static_uids(defense)), a.front % 360), flush=True)
    sock = None
    try:
        while True:
            try:
                sock = socket.create_connection((a.host, a.port), timeout=5)
                sock.settimeout(0.0)
                print("connected to %s:%d" % (a.host, a.port), flush=True)
                for i, u in enumerate(units):
                    u.next = 0.0
                last = time.time()
                next_static = next_ping = 0.0
                next_chat, ci = last + 6.0, 0
                while True:
                    now = time.time()
                    dt, last = min(5.0, now - last), now
                    buf = b""
                    if now >= next_ping:                    # first, so the server names this client by it
                        next_ping = now + 15.0
                        buf += ping()
                    for i, u in enumerate(units):
                        u.step(dt, w)
                        if now >= u.next:
                            u.next = now + (1.0 if u.move else 10.0 + (i % 7) * 0.3)
                            buf += u.cot(w)
                    if now >= next_static:
                        next_static = now + 30.0
                        buf += b"".join(statics(w, defense))
                    if a.chat_every > 0 and now >= next_chat:
                        next_chat = now + a.chat_every
                        sid, text = TRAFFIC[ci % len(TRAFFIC)]
                        ci += 1
                        buf += chat(by_id[sid], text, w)
                    sock.setblocking(True)
                    sock.sendall(buf)
                    sock.settimeout(0.0)
                    try:                                    # drain what the server relays to us; b"" = it closed
                        while True:
                            if not sock.recv(65536):
                                raise ConnectionError("closed by the server")
                    except (BlockingIOError, socket.timeout):
                        pass
                    SLEEP(max(0.05, 1.0 - (time.time() - now)))
            except (OSError, ConnectionError) as e:
                print("link lost (%s); retrying in 3 s" % e, flush=True)
                try:
                    sock and sock.close()
                except OSError:
                    pass
                sock = None
                time.sleep(3)
    except KeyboardInterrupt:
        pass
    finally:
        if sock is not None:
            try:
                sock.setblocking(True)
                sock.sendall(b"".join(delete(u) for u in all_uids))
                time.sleep(0.3)
                sock.close()
                print("map cleared", flush=True)
            except OSError:
                pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
