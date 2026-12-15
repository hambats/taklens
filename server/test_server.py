#!/usr/bin/env python3
"""End-to-end tests for the TAK Lens server. Run:  python test_server.py

Each test starts a fresh server in-process on free ephemeral loopback ports and talks to it
over real TCP sockets; the last one starts takserver.py as a subprocess. Prints PASS/FAIL per
check and exits 1 if anything failed. Standard library only.
"""
import asyncio
import io
import json
import math
import os
import random
import re
import socket
import subprocess
import sys
import time
import traceback
import xml.etree.ElementTree as ET

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import cot            # noqa: E402
import takserver      # noqa: E402

RESULTS = []          # (ok, name)
TIME_RE = re.compile(r"^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z$")


def check(name, cond, detail=""):
    RESULTS.append((bool(cond), name))
    print("%s  %s%s" % ("PASS" if cond else "FAIL", name,
                        "" if cond or not detail else "  -- " + str(detail)[:300]), flush=True)
    return bool(cond)


# ----------------------------------------------------------------------------- helpers
def iso(t):
    ms = int(round(t * 1000))
    return time.strftime("%Y-%m-%dT%H:%M:%S", time.gmtime(ms // 1000)) + ".%03dZ" % (ms % 1000)


def ev_xml(uid, typ="a-f-G-U-C", cs="TESTER", lat=35.78, lon=-78.64, stale=20.0, detail=None,
           course=90.0, speed=1.5, how="m-g"):
    """An event built here, independently of cot.py's builders (the format in the brief)."""
    now = time.time()
    if detail is None:
        detail = ('<contact callsign="%s"/><track course="%.1f" speed="%.1f"/>'
                  '<__group name="Cyan" role="Team Member"/><remarks>test</remarks>' % (cs, course, speed))
    return ('<event version="2.0" uid="%s" type="%s" how="%s" time="%s" start="%s" stale="%s">'
            '<point lat="%.6f" lon="%.6f" hae="9999999.0" ce="9999999.0" le="9999999.0"/>'
            '<detail>%s</detail></event>' % (uid, typ, how, iso(now), iso(now), iso(now + stale),
                                             lat, lon, detail)).encode("utf-8")


def chat_xml(sender_uid, cs, text):
    d = ('<__chat parent="RootContactGroup" groupOwner="false" chatroom="All Chat Rooms" '
         'id="All Chat Rooms" senderCallsign="%s"><chatgrp uid0="%s" uid1="All Chat Rooms" '
         'id="All Chat Rooms"/></__chat><link uid="%s" type="a-f-G-U-C" relation="p-p"/>'
         '<remarks source="BAO.F.ATAK.%s" to="All Chat Rooms" time="%s">%s</remarks>'
         % (cs, sender_uid, sender_uid, sender_uid, iso(time.time()), text))
    return ev_xml("GeoChat.%s.All Chat Rooms.%08x" % (sender_uid, random.getrandbits(32)),
                  "b-t-f", detail=d, how="h-g-i-g-o", stale=86400)


def delete_xml(target):
    return ev_xml("del-%08x" % random.getrandbits(32), "t-x-d-d",
                  detail='<link uid="%s" relation="none" type="none"/><__forcedelete/>' % target)


def alert_xml(sender_uid, cs, cancel=False, uid=None):
    em = ('<emergency cancel="true">%s</emergency>' if cancel else
          '<emergency type="911 Alert">%s</emergency>') % cs
    d = ('<link uid="%s" type="a-f-G-U-C" relation="p-p"/><contact callsign="%s-Alert"/>%s'
         % (sender_uid, cs, em))
    return ev_xml(uid or sender_uid + "-9-1-1", "b-a-o-can" if cancel else "b-a-o-tbl", detail=d,
                  stale=600)


class Srv:
    """async with Srv() as s: a fresh in-process server on ephemeral ports."""
    errors = []

    def __init__(self, **kw):
        self.kw = dict(cot_port=0, web_port=0, bind="127.0.0.1", quiet=True, out=io.StringIO(),
                       sweep_interval=0.2)
        self.kw.update(kw)

    async def __aenter__(self):
        self.s = takserver.TakServer(**self.kw)
        await self.s.start()
        return self.s

    async def __aexit__(self, *exc):
        await self.s.stop()
        Srv.errors.extend(self.s.errors)


class TC:
    """A test CoT TCP client. The server writes one event per line."""

    @classmethod
    async def open(cls, srv, rcvbuf=None):
        self = cls()
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        if rcvbuf:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, rcvbuf)
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        sock.setblocking(False)
        await asyncio.get_running_loop().sock_connect(sock, ("127.0.0.1", srv.cot_port))
        self.port = sock.getsockname()[1]
        self.r, self.w = await asyncio.open_connection(sock=sock, limit=1 << 20)
        return self

    async def send(self, data):
        self.w.write(data)
        await self.w.drain()

    async def line(self, timeout):
        try:
            ln = await asyncio.wait_for(self.r.readline(), timeout)
        except asyncio.TimeoutError:
            return None
        return ln.rstrip(b"\n") if ln else None

    async def expect(self, pred, timeout=3.0):
        """First received event (root element, raw bytes) for which pred(root) is true."""
        end = time.monotonic() + timeout
        while True:
            left = end - time.monotonic()
            if left <= 0:
                return None, None
            raw = await self.line(left)
            if raw is None:
                return None, None
            root = ET.fromstring(raw)          # everything the server sends must be valid XML
            if pred(root):
                return root, raw

    async def none(self, pred, wait=0.5):
        root, _ = await self.expect(pred, wait)
        return root is None

    async def close(self, abort=False):
        try:
            if abort:
                self.w.transport.abort()
            else:
                self.w.close()
                await self.w.wait_closed()
        except Exception:
            pass


def uid_is(uid):
    return lambda root: root.get("uid") == uid


def type_is(prefix):
    return lambda root: (root.get("type") or "").startswith(prefix)


async def http(srv, method, path, body=None, headers=None, raw=None, timeout=5.0):
    r, w = await asyncio.open_connection("127.0.0.1", srv.web_port)
    data = raw if raw is not None else (json.dumps(body).encode() if body is not None else b"")
    h = {"Host": "127.0.0.1:%d" % srv.web_port}
    if method == "POST":
        h["Content-Type"] = "application/json"
        h["Content-Length"] = str(len(data))
    h.update(headers or {})
    req = "%s %s HTTP/1.1\r\n" % (method, path) + "".join(
        "%s: %s\r\n" % kv for kv in h.items() if kv[1] is not None) + "\r\n"
    w.write(req.encode() + data)
    try:
        await w.drain()
        resp = await asyncio.wait_for(r.read(-1), timeout)
    finally:
        w.close()
    head, _, payload = resp.partition(b"\r\n\r\n")
    lines = head.decode("latin-1").split("\r\n")
    status = int(lines[0].split(" ")[1])
    hdrs = {k.strip().lower(): v.strip() for k, _, v in (ln.partition(":") for ln in lines[1:])}
    return status, hdrs, payload


async def api(srv, path, body=None):
    st, _, payload = await http(srv, "POST" if body is not None else "GET", path, body)
    return st, json.loads(payload)


async def state(srv):
    return (await api(srv, "/api/state"))[1]


def state_uids(st):
    return {i["uid"] for i in st["items"]}


async def until(fn, timeout=3.0, step=0.02):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        v = fn()
        if asyncio.iscoroutine(v):
            v = await v
        if v:
            return v
        await asyncio.sleep(step)
    return None


class SSE:
    @classmethod
    async def open(cls, srv):
        self = cls()
        self.r, self.w = await asyncio.open_connection("127.0.0.1", srv.web_port, limit=1 << 22)
        self.w.write(b"GET /events HTTP/1.1\r\nHost: x\r\nAccept: text/event-stream\r\n\r\n")
        await self.w.drain()
        head = await asyncio.wait_for(self.r.readuntil(b"\r\n\r\n"), 3)
        self.head = head.decode("latin-1")
        self.comments = 0
        return self

    async def msg(self, timeout=3.0):
        """Next JSON message (comments and retry lines are skipped but counted)."""
        end = time.monotonic() + timeout
        while True:
            left = end - time.monotonic()
            if left <= 0:
                return None
            try:
                ln = await asyncio.wait_for(self.r.readline(), left)
            except asyncio.TimeoutError:
                return None
            if not ln:
                return None
            if ln.startswith(b":"):
                self.comments += 1
            elif ln.startswith(b"data: "):
                return json.loads(ln[6:])

    async def expect(self, pred, timeout=3.0):
        end = time.monotonic() + timeout
        while True:
            m = await self.msg(max(0.0, end - time.monotonic()))
            if m is None or pred(m):
                return m

    def close(self):
        self.w.close()


# ----------------------------------------------------------------------------- unit tests
def test_splitter_unit():
    e1 = ev_xml("U1", cs="ONE")
    e2 = ev_xml("U2", cs="Ωmega-ドローン")
    ok = True
    for i in range(len(e2) + 1):                         # every split position
        sp = cot.CotSplitter()
        got = sp.feed(e2[:i]) + sp.feed(e2[i:])
        ok &= got == [("event", e2)]
    check("splitter: event split at every byte position", ok)
    sp = cot.CotSplitter()
    got = []
    for b in e1 + e2:
        got += sp.feed(bytes([b]))
    check("splitter: one byte at a time", got == [("event", e1), ("event", e2)])
    sc = b'<event version="2.0" uid="SC" type="a-f-G" how="m-g"/>'
    tricky = b'<event uid="a>b" type="a-f-G"><detail><events/></detail></event >'
    stream = (b'<?xml version="1.0" encoding="UTF-8"?>\n' + e1 + b"\r\n junk <eventx> \x00\xff" + sc
              + b"<?xml version='1.0'?>" + tricky + b"</event>garbage" + e2)
    got = cot.CotSplitter().feed(stream)
    check("splitter: junk between events, XML declarations, self-closing, '>' in attribute",
          got == [("event", e1), ("event", sc), ("event", tricky), ("event", e2)], got)
    rng = random.Random(7)
    ok = True
    for _ in range(200):                                 # random fragmentation of a long stream
        evs = [ev_xml("F%d" % n, cs="fuzz-%d" % n) for n in range(rng.randint(1, 8))]
        data = b"".join(rng.choice([b"", b"\n", b"<?xml version='1.0'?>", b"<<e<ev noise>"]) + e
                        for e in evs)
        sp, got, i = cot.CotSplitter(), [], 0
        while i < len(data):
            j = i + rng.choice([1, 1, 2, 3, 7, 50, 400])
            got += sp.feed(data[i:j])
            i = j
        ok &= got == [("event", e) for e in evs]
    check("splitter: 200 random fragmentations with junk", ok)
    big = b'<event uid="BIG" type="a-f-G"><detail><remarks>' + b"x" * 300000 + b"</remarks></detail></event>"
    got = cot.CotSplitter().feed(big + e1)
    check("splitter: oversize dropped then resync", got == [("oversize", b""), ("event", e1)],
          [g[0] for g in got])
    got = cot.CotSplitter().feed(b'<event uid="Q" type="a-f-G" remarks="unclosed ' + b"y" * 300000 + e1 + e2)
    check("splitter: unterminated quote in a start tag recovers",
          [g for g in got if g[0] == "event"] == [("event", e1), ("event", e2)], [g[0] for g in got])
    dtd = b'<!DOCTYPE event [<!ENTITY a "b">]>'
    sp = cot.CotSplitter()
    got = []
    for b in dtd + e1 + e2:
        got += sp.feed(bytes([b]))
    check("splitter: DOCTYPE before an event taints only that event",
          got == [("dtd", e1), ("event", e2)], [g[0] for g in got])


def test_parse_unit():
    ev = cot.parse_event(ev_xml("P1", "a-f-A-M-H-Q", cs="DRONE", lat=1.5, lon=-2.5, course=123, speed=7))
    check("parse: SA fields", (ev["uid"], ev["type"], ev["callsign"], ev["lat"], ev["lon"],
                               ev["course"], ev["speed"], ev["group"], ev["hae"]) ==
          ("P1", "a-f-A-M-H-Q", "DRONE", 1.5, -2.5, 123.0, 7.0, "Cyan", None), ev)
    check("parse: stale - time", abs((ev["stale"] - ev["time"]) - 20.0) < 0.01)
    bad = 0
    for raw in (b"<event", b"<event/>", b'<event uid="x"/>', b'<notevent uid="x" type="y"/>',
                b'<event uid="x" type="a"><!DOCTYPE a></event>',
                b'<event uid="x" type="a">&undefined;</event>',
                b'<event uid="x" type="a"><!ENTITY a "b"></event>', b'<event uid="\xff" type="a"/>'):
        try:
            cot.parse_event(raw)
        except cot.CotError:
            bad += 1
    check("parse: malformed / DTD / missing uid+type raise CotError", bad == 8, bad)
    t = cot.iso(1797186600.0)
    check("time: ISO 8601 UTC with ms and Z", TIME_RE.match(t) and cot.parse_time(t) == 1797186600.0
          and cot.parse_time("2026-12-13T18:30:00Z") == cot.parse_time("2026-12-13T18:30:00.000+00:00"), t)
    for raw in (cot.build_sa("u", "a-f-G", 'a"<&>\'b', 1, 2), cot.build_chat("s", "c<&\"", "t<&>"),
                cot.build_delete('x"y'), cot.build_pong(), cot.build_marker("m", "spot", "n&<", 1, 2),
                cot.build_alert("s", "CS", 1, 2), cot.build_alert("s", "CS", 1, 2, cancel=True)):
        ET.fromstring(raw)
    check("builders: output is well-formed with hostile characters escaped", True)


def milsym_ev(sidc=None, links=""):
    ms = "" if sidc is None else ('<__milsym/>' if sidc is False else '<__milsym id="%s"/>' % sidc)
    return cot.parse_event(ev_xml("MS-1", "a-f-G-U-C-I", detail='<contact callsign="M"/>%s%s' % (ms, links)))


def test_milsym_unit():
    cases = [("SFGPUCI---AD---", "D", True), ("SFGPUCI----E---", "E", False), ("SHGPUCI---BB", "B", True),
             ("sfgpuci---cf---", "F", True), ("  SFGPUCI---DA---  ", "A", True), ("SFGPUCI----N---", "N", False),
             ("SFGPUCI---A", "", True), ("SFGP", "", False), ("", "", False), ("SFGPUCI---XZ---", "", False),
             ("SFGPUCI---E----", "", False), ("10031000001211000000", "", False), ("SFGPUCI---ДД---", "", False),
             (None, "", False), (False, "", False)]
    got = [(c[0], milsym_ev(c[0])["echelon"], milsym_ev(c[0])["hq"]) for c in cases]
    check("milsym: letter 12 = echelon A..N, letter 11 A..D = HQ (case and spaces ignored)",
          got[:6] == [tuple(c) for c in cases[:6]], got[:6])
    check("milsym: short, odd, 2525D, non-ASCII or missing ids give no echelon (an 11-letter id still gives HQ)",
          got[6:] == [tuple(c) for c in cases[6:]], got[6:])
    good = ('<link point="35.7796,-78.6382"/><link point="35.7801,-78.6390,120.5"/>'
            '<link point=" 35.7810 , -78.6400 "/>')
    bad = ['<link point="%s"/>' % p for p in ("abc", "1", "91,0", "0,181", "nan,1", "1,inf", "1;2",
                                              "35.7,", ",-78.6", "-90.1,0", "1e999,0")]
    ev = milsym_ev(None, '<link uid="OWNER" relation="p-p"/><link point=""/>' + "".join(bad[:5]) + good
                   + "".join(bad[5:]))
    check("points: <link point> as [lat, lon] in order, hae dropped, malformed and out-of-range skipped",
          ev["points"] == [[35.7796, -78.6382], [35.7801, -78.639], [35.781, -78.64]] and ev["links"] == ["OWNER"],
          (ev["points"], ev["links"]))
    many = "".join('<link point="%.6f,-78.6382"/>' % (35.7 + i * 1e-4) for i in range(250))
    ev = milsym_ev(None, '<link uid="OWNER"/>' + many)
    check("points: capped at 200 (the first 200; a uid link does not use up a place)",
          len(ev["points"]) == 200 and abs(ev["points"][0][0] - 35.7) < 1e-9
          and abs(ev["points"][-1][0] - (35.7 + 199e-4)) < 1e-9, len(ev["points"]))
    ev = milsym_ev()
    check("points / echelon / hq: defaults on a plain event", (ev["points"], ev["echelon"], ev["hq"]) == ([], "", False))


def test_scenario_unit():
    import contextlib
    if not os.path.exists(os.path.join(HERE, "scenario_fob.py")):
        return  # the exercise script is not part of this copy
    import scenario_fob as sf
    c0 = (35.7796, -78.6382)
    w = sf.World(c0[0], c0[1], 0.0)
    units = [sf.Unit(r) for r in sf.UNITS]
    evs, bad = [], []
    raws = [u.cot(w) for u in units] + sf.statics(w) + [sf.chat(units[i % len(units)], t, w)
                                                         for i, (_, t) in enumerate(sf.TRAFFIC)]
    raws += [sf.delete(u.uid) for u in units] + [sf.ping()]
    for raw in raws:
        try:
            evs.append(cot.parse_event(raw.strip()))
        except cot.CotError as e:
            bad.append(str(e))
    check("scenario: every event it builds parses with cot.parse_event (%d events)" % len(raws),
          not bad and len(evs) == len(raws), bad[:3])
    by = {e["uid"]: e for e in evs}
    wrong = []
    for r in sf.UNITS:
        e = by.get("FOBEX-" + r[0])
        if e is None or (e["echelon"], e["hq"], e["callsign"], e["type"]) != (r[4], bool(r[5]), r[1], "a-%s-%s" % (r[2], r[3])):
            wrong.append((r[0], e and (e["echelon"], e["hq"], e["type"])))
    check("scenario: each unit carries the echelon, HQ flag, callsign and type its table row says (%d units)"
          % len(sf.UNITS), not wrong and len(sf.UNITS) == 37, wrong[:4])
    air = [by["FOBEX-" + r[0]] for r in sf.UNITS if r[3] == sf.UAS]
    check("scenario: air tracks have no echelon and an altitude",
          air and all(e["echelon"] == "" and not e["hq"] and e["hae"] == 120.0 for e in air))
    flot = by.get("FOBEX-FLOT") or {}
    check("scenario: the FLOT is a u-d-f drawing with all its points, near the FOB",
          flot.get("type") == "u-d-f" and len(flot.get("points", [])) == len(sf.FLOT) == 13
          and all(abs(p[0] - c0[0]) < 0.02 and abs(p[1] - c0[1]) < 0.02 for p in flot["points"]), flot.get("points"))
    ch = [e for e in evs if e["type"] == "b-t-f"]
    names = {e["callsign"]: e for e in evs}
    lines = [e for e in evs if e["type"] == "u-d-f"]
    check("scenario: the defence is drawn (perimeter closed, 2 wire lines, 4 FPLs, 14 named marks)",
          len(lines) == 1 + len(sf.DEF_LINES) == 8 and names["FOB PERIMETER"]["points"][0] == names["FOB PERIMETER"]["points"][-1]
          and sum(n.startswith("TAC WIRE") for n in names) == 2 and sum(n.startswith("FPL MG") for n in names) == 4
          and all(d[1] in names for d in sf.DEF_SPOTS) and len(sf.DEF_SPOTS) == 14)
    check("scenario: every wire point is forward of the FLOT and every gun is behind it",
          all(y > sf.flot_y(x) for d in sf.DEF_LINES if d[0].startswith("WIRE") for x, y in d[2])
          and all(d[3] < sf.flot_y(d[2]) for d in sf.DEF_SPOTS if d[0].startswith("MG")))
    check("scenario: --no-defense leaves the 3 marks and the FLOT",
          len(sf.statics(w, False)) == len(sf.SPOTS) + 1 == len(sf.static_uids(False)))
    check("scenario: radio traffic is GeoChat with sender and text",
          len(ch) == len(sf.TRAFFIC) and all(e["chat"]["sender"] and e["chat"]["text"] == t
                                             for e, (_, t) in zip(ch, sf.TRAFFIC)))
    pg = by.get("FOBEX-ping") or {}
    check("scenario: its ping names it EXERCISE CONTROL", (pg.get("type"), pg.get("callsign")) == ("t-x-c-t", "EXERCISE CONTROL"))

    def offs(front, center=c0):            # metres north / east of the centre, per unit
        wf = sf.World(center[0], center[1], front)
        out = []
        for u in units:
            la, lo = wf.ll(u.x, u.y)
            out.append(((la - center[0]) * wf.mlat, (lo - center[1]) * wf.mlon))
        return out
    o0, o90, o180, o270 = offs(0), offs(90), offs(180), offs(270)
    rot = all(abs(a[0] - b[1]) < 1e-3 and abs(a[1] + b[0]) < 1e-3 for a, b in zip(o0, o90)) and \
        all(abs(a[0] + b[0]) < 1e-3 and abs(a[1] + b[1]) < 1e-3 for a, b in zip(o0, o180))
    hostile = [i for i, r in enumerate(sf.UNITS) if r[2] == "h"]
    side = all(o0[i][0] > 0 and o90[i][1] > 0 and o180[i][0] < 0 and o270[i][1] < 0 for i in hostile)
    check("scenario: --front turns the whole layout about the FOB (enemy N at 0, E at 90, S at 180, W at 270)",
          rot and side)
    far = offs(0, (35.8, -78.6))
    check("scenario: the place comes only from --center (same layout in metres at another centre)",
          all(abs(a[0] - b[0]) < 0.5 and abs(a[1] - b[1]) < 0.5 for a, b in zip(o0, far)))
    src = open(os.path.join(HERE, "scenario_fob.py"), encoding="utf-8").read()
    check("scenario: no coordinates written in the script itself", not re.search(r"-?\d{1,3}\.\d{3,}", src))
    err = io.StringIO()
    with contextlib.redirect_stderr(err):
        try:
            sf.main([])
            refused = False
        except SystemExit as e:
            refused = e.code == 2
    check("scenario: --center is required", refused and "--center" in err.getvalue())


def test_queue_unit():
    class W:
        def close(self):
            pass
    c = takserver.Client(1, "x", W())
    for i in range(300):
        c.enqueue(b"chat%d" % i, False)
    for i in range(600):
        c.enqueue(b"sa%d" % i, True)
    kept = [d for d, _ in c.queue]
    check("send queue: capped at 500, oldest SA shed, chat kept",
          len(kept) == takserver.MAX_QUEUE and c.dropped == 400 and
          sum(1 for d in kept if d.startswith(b"chat")) == 300 and kept[300] == b"sa400" and
          kept[-1] == b"sa599", (len(kept), c.dropped))


# ----------------------------------------------------------------------------- socket tests
async def test_relay():
    async with Srv() as s:
        a, b = await TC.open(s), await TC.open(s)
        e = ev_xml("RELAY-1", cs="ALICE")
        await a.send(e)
        root, raw = await b.expect(uid_is("RELAY-1"))
        check("relay: A -> B", root is not None)
        check("relay: bytes are relayed verbatim, newline-terminated", raw == e, raw)
        check("relay: not echoed to A", await a.none(lambda r: True))
        await a.close(), await b.close()


async def test_late_joiner():
    async with Srv() as s:
        a, b = await TC.open(s), await TC.open(s)
        await a.send(ev_xml("LATE-SA", cs="ALICE") + chat_xml("LATE-SA", "ALICE", "old chat line"))
        got_chat, _ = await b.expect(type_is("b-t-f"))
        check("late joiner: chat reaches clients that are connected", got_chat is not None)
        c = await TC.open(s)
        root, _ = await c.expect(uid_is("LATE-SA"))
        check("late joiner: gets cached SA immediately", root is not None)
        check("late joiner: does not get old chat", await c.none(type_is("b-t-f")))
        for x in (a, b, c):
            await x.close()


async def _send_slowly(s, client, data, cuts=None):
    """Send data so that the server really sees it in separate reads (waits for each read)."""
    reads = 0
    pos = 0
    cuts = cuts if cuts is not None else range(1, len(data) + 1)
    for cut in list(cuts) + [len(data)]:
        if cut <= pos:
            continue
        before = s.stats["reads"]
        await client.send(data[pos:cut])
        pos = cut
        if await until(lambda: s.stats["reads"] > before, 2.0, 0):
            reads += 1
    return reads


async def test_fragmentation():
    async with Srv() as s:
        a, b = await TC.open(s), await TC.open(s)
        e = ev_xml("FRAG-1", cs="FRAGGY")
        reads = await _send_slowly(s, a, e)
        root, raw = await b.expect(uid_is("FRAG-1"))
        check("fragmentation: event sent 1 byte at a time arrives intact (%d server reads for %d bytes)"
              % (reads, len(e)), root is not None and raw == e and reads > len(e) * 0.9)
        evs = [ev_xml("COAL-%d" % i, cs="C%d" % i) for i in range(3)]
        await a.send(b'<?xml version="1.0" encoding="UTF-8" standalone="yes"?>' + evs[0] + b"\n\n"
                     + evs[1] + b"junk<?xml version='1.0'?>" + evs[2])
        got = []
        for i in range(3):
            root, raw = await b.expect(lambda r: r.get("uid").startswith("COAL-"))
            got.append(raw)
        check("coalesced: three events (with XML declarations and junk) in one write", got == evs)
        sc = b'<event version="2.0" uid="SELFCLOSE" type="a-f-G" how="m-g"/>'
        await a.send(sc)
        root, raw = await b.expect(uid_is("SELFCLOSE"))
        check("self-closing <event .../> is relayed", raw == sc)
        await a.close(), await b.close()


async def test_utf8_split():
    async with Srv() as s:
        a, b = await TC.open(s), await TC.open(s)
        cs = "Ωmega-ドローン-✈"
        e = ev_xml("UTF8-1", cs=cs)
        k = e.index("ド".encode("utf-8"))
        reads = await _send_slowly(s, a, e, cuts=[k + 1, k + 2, k + 4])   # inside two UTF-8 sequences
        root, raw = await b.expect(uid_is("UTF8-1"))
        check("utf-8: callsign split inside a multi-byte sequence (%d reads)" % reads,
              raw == e and reads >= 4 and root.find("detail/contact").get("callsign") == cs)
        st = await state(s)
        check("utf-8: callsign intact in /api/state and client identity",
              [i["callsign"] for i in st["items"]] == [cs] and
              any(c["callsign"] == cs and c["uid"] == "UTF8-1" for c in st["clients"]))
        await a.close(), await b.close()


async def test_malformed():
    async with Srv() as s:
        a, b = await TC.open(s), await TC.open(s)
        await a.send(b'<event version="2.0" uid="BAD-1" type="a-f-G"><point lat="1" lon="2"</event>'
                     b'<event uid="BAD-2"><detail></event>' + b"\xff\xfe\x00 binary junk "
                     + b'<event uid="BAD-3" type="a-f-G" unterminated start tag '
                     + ev_xml("GOOD-AFTER-BAD-0"))
        await a.send(ev_xml("GOOD-AFTER-BAD"))
        root, _ = await b.expect(uid_is("GOOD-AFTER-BAD"))
        check("malformed XML: later good event on the same connection is relayed", root is not None)
        st = await state(s)
        check("malformed XML: dropped, counted, connection kept",
              not any(u.startswith("BAD-") for u in state_uids(st)) and st["stats"]["malformed"] >= 3
              and st["stats"]["clients"] == 2, st["stats"])
        check("malformed XML: good event swallowed by a junk '<event' is salvaged",
              "GOOD-AFTER-BAD-0" in state_uids(st))
        await a.close(), await b.close()


async def test_dtd():
    async with Srv() as s:
        a, b = await TC.open(s), await TC.open(s)
        xxe = (b'<?xml version="1.0"?><!DOCTYPE event [<!ENTITY xxe SYSTEM "file:///c:/windows/win.ini">]>'
               + ev_xml("DTD-1", detail="<remarks>&xxe;</remarks>"))
        lol = (b'<!DOCTYPE lolz [<!ENTITY lol "lol"><!ENTITY lol2 "&lol;&lol;&lol;&lol;&lol;&lol;">]>'
               + ev_xml("DTD-2", detail="<remarks>&lol2;</remarks>"))
        plain = b"<!DOCTYPE event>" + ev_xml("DTD-3")
        inner = ev_xml("DTD-4", detail='<!ENTITY a "b"><remarks>x</remarks>')
        await a.send(xxe + lol + plain + inner + ev_xml("DTD-GOOD"))
        root, _ = await b.expect(lambda r: True)
        check("DOCTYPE/ENTITY: nothing but the clean event is relayed",
              root is not None and root.get("uid") == "DTD-GOOD", root is not None and root.get("uid"))
        st = await state(s)
        check("DOCTYPE/ENTITY: 4 documents rejected, none cached",
              state_uids(st) == {"DTD-GOOD"} and st["stats"]["rejected"] == 4, st["stats"])
        await a.close(), await b.close()


async def test_oversize():
    async with Srv() as s:
        a, b = await TC.open(s), await TC.open(s)
        big = ev_xml("OVERSIZE", detail="<remarks>" + "A" * 300_000 + "</remarks>")
        await a.send(big + ev_xml("AFTER-BIG"))
        root, _ = await b.expect(lambda r: True, 5)
        check("oversize: >256 KB event dropped and the stream recovers",
              root is not None and root.get("uid") == "AFTER-BIG")
        await a.send(b"\x00garbage " * 40_000 + ev_xml("AFTER-JUNK"))
        root, _ = await b.expect(lambda r: True, 5)
        st = await state(s)
        check("oversize: 360 KB of junk then a good event; connection kept",
              root is not None and root.get("uid") == "AFTER-JUNK" and st["stats"]["oversize"] == 1
              and "OVERSIZE" not in state_uids(st) and st["stats"]["clients"] == 2, st["stats"])
        await a.close(), await b.close()


async def test_ping():
    async with Srv() as s:
        a, b = await TC.open(s), await TC.open(s)
        await a.send(ev_xml("ping-A", "t-x-c-t", detail="", how="h-g-i-g-o"))
        root, _ = await a.expect(lambda r: True)
        check("ping: t-x-c-t answered with t-x-c-t-r to the sender",
              root is not None and root.get("type") == "t-x-c-t-r" and TIME_RE.match(root.get("time")))
        check("ping: not relayed to other clients", await b.none(lambda r: True))
        st = await state(s)
        check("ping: not cached", st["items"] == [] and st["stats"]["pings"] == 1)
        await a.close(), await b.close()


def ping_xml(uid, cs=None):
    return ev_xml(uid, "t-x-c-t", how="h-g-i-g-o",
                  detail="" if cs is None else '<contact callsign="%s"/>' % cs)


async def test_naming():
    async with Srv() as s:
        feed, app, plain, atak = [await TC.open(s) for _ in range(4)]
        await feed.send(ping_xml("FEED-ping", "EXERCISE CONTROL") + ev_xml("FEED-UNIT-1", cs="1ST PLT")
                        + ev_xml("FEED-UNIT-2", cs="2ND PLT"))
        await app.send(ping_xml("APP-1-ping", "VIPER") + ev_xml("APP-1", cs="VIPER 1"))
        await plain.send(ev_xml("PLAIN-1", cs="FIRST") + ping_xml("PLAIN-1-ping", "LATER"))
        await atak.send(ping_xml("ATAK-ping") + ev_xml("ATAK-1", cs="ATAK GUY"))
        await until(lambda: sum(1 for c in s.clients.values() if c.uid) == 4)
        cl = {c["addr"].rsplit(":", 1)[1]: (c["uid"], c["callsign"]) for c in (await state(s))["clients"]}
        get = lambda tc: cl.get(str(tc.port))
        check("naming: a client that pings with a name, then reports other uids, keeps the ping name",
              get(feed) == ("FEED-UNIT-1", "EXERCISE CONTROL"), cl)
        check("naming: TAK Lens style (<uid>-ping, then <uid>) and ping-less clients: first position report names it",
              get(app) == ("APP-1", "VIPER 1") and get(atak) == ("ATAK-1", "ATAK GUY"), cl)
        check("naming: a ping after the first position does not rename", get(plain) == ("PLAIN-1", "FIRST"), cl)
        for x in (feed, app, plain, atak):
            await x.close()


async def test_item_milsym():
    async with Srv() as s:
        a = await TC.open(s)
        sse = await SSE.open(s)
        await sse.msg()
        await a.send(ev_xml("MS-PLT", "a-f-G-U-C-I", detail='<contact callsign="1ST PLT"/><__milsym id="SFGPUCI---AD---"/>'))
        m = await sse.expect(lambda m: m["type"] == "upsert")
        pts = "".join('<link point="%.6f,%.6f"/>' % (35.7796 + i * 1e-3, -78.6382 + i * 1e-3) for i in range(4))
        await a.send(ev_xml("MS-LINE", "u-d-f", detail='<contact callsign="FLOT"/>' + pts) + ev_xml("MS-PLAIN", cs="PLAIN"))
        await until(lambda: len(s.items) == 3)
        it = {i["uid"]: i for i in (await state(s))["items"]}
        p, ln, pl = it.get("MS-PLT", {}), it.get("MS-LINE", {}), it.get("MS-PLAIN", {})
        check("item JSON: echelon, hq and points in /api/state and in the SSE upsert",
              (p.get("echelon"), p.get("hq"), p.get("points")) == ("D", True, []) and m is not None
              and (m["item"].get("echelon"), m["item"].get("hq")) == ("D", True)
              and ln.get("kind") == "other" and len(ln.get("points", [])) == 4
              and ln["points"][0] == [35.7796, -78.6382], (p, ln.get("points"), m))
        check("item JSON: a plain event has echelon '', hq false, points [] (and every older field is still there)",
              (pl.get("echelon"), pl.get("hq"), pl.get("points")) == ("", False, [])
              and {"uid", "type", "kind", "how", "callsign", "lat", "lon", "hae", "course", "speed", "remarks",
                   "group", "role", "time", "updated", "expires", "ttl", "source", "link", "emergency"} <= set(pl), pl)
        sse.close()
        await a.close()


async def test_scenario_run():
    """scenario_fob.main() against a fresh server: names itself, puts up 41 things, Ctrl+C takes them away."""
    import threading
    if not os.path.exists(os.path.join(HERE, "scenario_fob.py")):
        return  # the exercise script is not part of this copy
    import scenario_fob as sf
    async with Srv() as s:
        stop = threading.Event()

        def fake_sleep(dt):                     # the script's pause between rounds; "Ctrl+C" when told
            if stop.is_set():
                raise KeyboardInterrupt
            time.sleep(0.05)
        old, sf.SLEEP = sf.SLEEP, fake_sleep
        try:
            argv = ["--center", "35.7796,-78.6382", "--front", "45", "--host", "127.0.0.1",
                    "--port", str(s.cot_port), "--chat-every", "0"]
            fut = asyncio.get_running_loop().run_in_executor(None, sf.main, argv)
            n = len(sf.UNITS) + len(sf.static_uids())
            full = await until(lambda: len(s.items) == n, 10)
            names = [c.callsign for c in s.clients.values()]
            d = {u: it.d for u, it in list(s.items.items())}
            check("scenario run: all %d units, marks and the FLOT reach the server" % n, full, len(s.items))
            check("scenario run: the client shows as EXERCISE CONTROL", names == ["EXERCISE CONTROL"], names)
            check("scenario run: server items carry echelon / hq / points",
                  (d.get("FOBEX-A1", {}).get("echelon"), d.get("FOBEX-A1", {}).get("hq"),
                   d.get("FOBEX-A111", {}).get("echelon"), len(d.get("FOBEX-FLOT", {}).get("points", [])))
                  == ("D", True, "A", 13), {k: d[k].get("echelon") for k in list(d)[:5]})
            stop.set()
            rc = await asyncio.wait_for(fut, 10)
            gone = await until(lambda: not s.items, 5)
            check("scenario run: Ctrl+C deletes everything it added and exits 0", rc == 0 and gone, list(s.items)[:5])
            check("scenario run: no malformed events", s.stats["malformed"] == 0 and s.stats["rejected"] == 0)
        finally:
            stop.set()
            sf.SLEEP = old


async def test_delete():
    async with Srv() as s:
        a, b = await TC.open(s), await TC.open(s)
        await a.send(ev_xml("DEL-ME", cs="DOOMED") + ev_xml("KEEP-ME", cs="KEEPER"))
        await b.expect(uid_is("KEEP-ME"))
        had = state_uids(await state(s))
        await b.send(delete_xml("DEL-ME"))
        root, _ = await a.expect(type_is("t-x-d-d"))
        check("delete: t-x-d-d relayed to the other client",
              root is not None and root.find("detail/link").get("uid") == "DEL-ME")
        check("delete: removed from the cache", had == {"DEL-ME", "KEEP-ME"} and
              state_uids(await state(s)) == {"KEEP-ME"})
        c = await TC.open(s)
        root, _ = await c.expect(lambda r: True)
        check("delete: late joiner gets only what is left (and no cached delete)",
              root is not None and root.get("uid") == "KEEP-ME" and await c.none(lambda r: True))
        for x in (a, b, c):
            await x.close()


async def test_stale():
    async with Srv() as s:
        a = await TC.open(s)
        sse = await SSE.open(s)
        await sse.msg()
        await a.send(ev_xml("STALE-2S", cs="BRIEF", stale=2.0) + ev_xml("STALE-LONG", stale=60.0))
        t0 = time.monotonic()
        await until(lambda: len(s.items) == 2)
        check("stale: event cached while fresh", "STALE-2S" in state_uids(await state(s)))
        m = await sse.expect(lambda m: m["type"] == "remove", 5)
        dt = time.monotonic() - t0
        check("stale: evicted about 2 s later (%.2f s) and the web told with reason 'stale'" % dt,
              m is not None and m["uid"] == "STALE-2S" and m["reason"] == "stale" and 1.8 <= dt <= 3.2, m)
        check("stale: gone from /api/state, longer-lived event kept",
              state_uids(await state(s)) == {"STALE-LONG"})
        c = await TC.open(s)
        root, _ = await c.expect(lambda r: True)
        check("stale: late joiner does not get the stale event",
              root is not None and root.get("uid") == "STALE-LONG" and await c.none(lambda r: True))
        # already stale on arrival (stale before time): relayed but never cached
        await a.send(ev_xml("BORN-STALE", stale=-5.0))
        root, _ = await c.expect(uid_is("BORN-STALE"))
        check("stale: an event that is already stale is relayed but not cached",
              root is not None and "BORN-STALE" not in state_uids(await state(s)))
        sse.close()
        await a.close(), await c.close()


async def test_alert():
    async with Srv() as s:
        a, b = await TC.open(s), await TC.open(s)
        await a.send(ev_xml("PILOT-1", cs="GOGGLES") + alert_xml("PILOT-1", "GOGGLES"))
        root, _ = await b.expect(type_is("b-a-o-tbl"))
        check("alert: b-a-o-tbl relayed", root is not None and
              root.find("detail/emergency").get("type") == "911 Alert")
        st = await state(s)
        al = [i for i in st["items"] if i["kind"] == "alert"]
        check("alert: cached and described in /api/state",
              len(al) == 1 and al[0]["emergency"] == {"type": "911 Alert", "callsign": "GOGGLES", "cancel": False}
              and al[0]["link"] == "PILOT-1" and al[0]["callsign"] == "GOGGLES-Alert", al)
        c = await TC.open(s)
        root, _ = await c.expect(type_is("b-a-o"))
        check("alert: late joiner gets the active alert", root is not None)
        await a.send(alert_xml("PILOT-1", "GOGGLES", cancel=True))
        root, _ = await b.expect(type_is("b-a-o-can"))
        check("alert cancel: b-a-o-can relayed", root is not None and
              root.find("detail/emergency").get("cancel") == "true")
        st = await state(s)
        check("alert cancel: alert removed from the cache, SA kept", state_uids(st) == {"PILOT-1"}, state_uids(st))
        d = await TC.open(s)
        check("alert cancel: late joiner gets no alert", await d.none(type_is("b-a-o")))
        # cancel that carries a different event uid but links to the same sender
        await a.send(alert_xml("PILOT-1", "GOGGLES", uid="ALERT-OTHER-UID"))
        await until(lambda: "ALERT-OTHER-UID" in s.items)
        await a.send(alert_xml("PILOT-1", "GOGGLES", cancel=True, uid="CANCEL-OTHER-UID"))
        await b.expect(uid_is("CANCEL-OTHER-UID"))
        check("alert cancel: matched by the link uid when the event uids differ",
              state_uids(await state(s)) == {"PILOT-1"})
        for x in (a, b, c, d):
            await x.close()


async def test_api_marker():
    async with Srv() as s:
        a = await TC.open(s)
        want = {"hostile": "a-h-G", "friendly": "a-f-G", "neutral": "a-n-G", "unknown": "a-u-G",
                "spot": "b-m-p-s-m"}
        ok, detail = True, ""
        for n, (kind, typ) in enumerate(want.items(), 1):
            name = "Tgt <%s> & \"co\"" % kind
            st, js = await api(s, "/api/marker", {"lat": 35.5 + n, "lon": -78.25, "kind": kind, "name": name})
            root, raw = await a.expect(lambda r: True)
            good = (st == 200 and js["ok"] and js["uid"] == "TAKLENS-SRV-%d" % n and root is not None
                    and root.get("uid") == js["uid"] and root.get("type") == typ
                    and root.get("version") == "2.0"
                    and float(root.find("point").get("lat")) == 35.5 + n
                    and float(root.find("point").get("lon")) == -78.25
                    and root.find("detail/contact").get("callsign") == name
                    and all(TIME_RE.match(root.get(k)) for k in ("time", "start", "stale"))
                    and abs(cot.parse_time(root.get("stale")) - cot.parse_time(root.get("time")) - 3600) < 0.01)
            if not good:
                ok, detail = False, (kind, st, js, raw)
        check("/api/marker: all five kinds reach TCP clients as valid CoT with the right type, "
              "uid TAKLENS-SRV-<n>, callsign = name, stale 1 h", ok, detail)
        st = await state(s)
        check("/api/marker: markers cached", len(st["items"]) == 5 and
              {i["source"] for i in st["items"]} == {"server"})
        st1, js1 = await api(s, "/api/marker", {"lat": 1, "lon": 2, "kind": "spot"})
        check("/api/marker: name optional (default name given)", st1 == 200 and js1["item"]["callsign"] == "SPOT-6", js1)
        bad = [{"lat": 91, "lon": 0, "kind": "spot"}, {"lat": 0, "lon": 0, "kind": "enemy"},
               {"lon": 0, "kind": "spot"}, {"lat": "1", "lon": 0, "kind": "spot"},
               {"lat": True, "lon": 0, "kind": "spot"}, {"lat": 0, "lon": 0, "kind": "spot", "name": 5}]
        codes = [(await api(s, "/api/marker", b)) for b in bad]
        check("/api/marker: bad input -> 400 with a JSON error",
              all(c == 400 and j["ok"] is False and j["error"] for c, j in codes), codes)
        c = await TC.open(s)
        got = set()
        for _ in range(6):
            root, _ = await c.expect(lambda r: True)
            got.add(root.get("uid") if root is not None else None)
        check("/api/marker: late joiner gets the server's markers",
              got == {"TAKLENS-SRV-%d" % i for i in range(1, 7)}, got)
        st2, js2 = await api(s, "/api/delete", {"uid": "TAKLENS-SRV-2"})
        root, _ = await a.expect(type_is("t-x-d-d"))
        check("/api/delete: t-x-d-d broadcast with link + __forcedelete, item uncached",
              st2 == 200 and js2["removed"] is True and root is not None and root.get("how") == "m-g"
              and root.find("detail/link").attrib == {"uid": "TAKLENS-SRV-2", "relation": "none", "type": "none"}
              and root.find("detail/__forcedelete") is not None
              and "TAKLENS-SRV-2" not in state_uids(await state(s)))
        await c.expect(type_is("t-x-d-d"))
        await a.send(ev_xml("CLIENT-OWNED"))
        await until(lambda: "CLIENT-OWNED" in s.items)
        st3, js3 = await api(s, "/api/clear", {})
        dels = set()
        for _ in range(5):
            root, _ = await c.expect(type_is("t-x-d-d"))
            dels.add(root.find("detail/link").get("uid") if root is not None else None)
        check("/api/clear: deletes every server-created marker and nothing else",
              st3 == 200 and js3["removed"] == 5 and state_uids(await state(s)) == {"CLIENT-OWNED"}
              and dels == {"TAKLENS-SRV-%d" % i for i in (1, 3, 4, 5, 6)}, (js3, dels))
        await a.close(), await c.close()


async def test_api_chat():
    async with Srv() as s:
        a = await TC.open(s)
        text = "hold at the <north> gate & wait — ünïcode ✓"
        st, js = await api(s, "/api/chat", {"text": text})
        root, raw = await a.expect(lambda r: True)
        ch = root.find("detail/__chat") if root is not None else None
        ok = (st == 200 and js["ok"] and root is not None and root.get("type") == "b-t-f"
              and root.get("how") == "h-g-i-g-o"
              and re.match(r"^GeoChat\.TAKLENS-SRV\.All Chat Rooms\.[0-9a-f-]{36}$", root.get("uid"))
              and ch.attrib == {"parent": "RootContactGroup", "groupOwner": "false",
                                "chatroom": "All Chat Rooms", "id": "All Chat Rooms",
                                "senderCallsign": "TAK-SERVER"}
              and ch.find("chatgrp").attrib == {"uid0": "TAKLENS-SRV", "uid1": "All Chat Rooms",
                                                "id": "All Chat Rooms"}
              and root.find("detail/link").attrib == {"uid": "TAKLENS-SRV", "type": "a-f-G-U-C",
                                                      "relation": "p-p"}
              and root.find("detail/remarks").get("source") == "BAO.F.ATAK.TAKLENS-SRV"
              and root.find("detail/remarks").get("to") == "All Chat Rooms"
              and TIME_RE.match(root.find("detail/remarks").get("time"))
              and root.find("detail/remarks").text == text
              and (root.find("point").get("lat"), root.find("point").get("lon")) == ("0.0000000", "0.0000000"))
        check("/api/chat: reaches TCP clients as a standard GeoChat b-t-f to All Chat Rooms", ok, raw)
        st, js = await api(s, "/api/chat", {"text": "second", "callsign": "BASE"})
        root, _ = await a.expect(lambda r: True)
        check("/api/chat: optional callsign", root is not None and
              root.find("detail/__chat").get("senderCallsign") == "BASE")
        await a.send(chat_xml("ANDROID-77", "GOGGLES", "drone is up"))
        await until(lambda: len(s.chat) == 3)
        state_ = await state(s)
        last = state_["chat"][-1]
        check("chat parsing: sender = __chat/@senderCallsign, text = remarks; chat is not cached as a contact",
              (last["sender"], last["text"], last["senderUid"]) == ("GOGGLES", "drone is up", "ANDROID-77")
              and [m["sender"] for m in state_["chat"]] == ["TAK-SERVER", "BASE", "GOGGLES"]
              and state_["items"] == [], state_["chat"])
        codes = [await api(s, "/api/chat", b) for b in ({"text": ""}, {"text": "   "}, {}, {"text": 5})]
        check("/api/chat: missing/empty text -> 400", all(c == 400 and not j["ok"] for c, j in codes))
        await a.close()


async def test_api_state():
    async with Srv(center=(12.5, 34.5)) as s:
        a = await TC.open(s)
        await a.send(ev_xml("STATE-UAV", "a-f-A-M-H-Q", cs="DRONE-1", lat=35.7801, lon=-78.6391,
                            course=271.0, speed=12.5))
        await a.send(ev_xml("STATE-SPOT", "b-m-p-s-m", lat=35.0, lon=-78.0,
                            detail='<contact callsign="LZ"/><remarks>landing zone</remarks>'))
        await until(lambda: len(s.items) == 2)
        st = await state(s)
        it = {i["uid"]: i for i in st["items"]}
        u, sp = it.get("STATE-UAV", {}), it.get("STATE-SPOT", {})
        check("/api/state: reflects contacts (type, position, track, callsign, kind, source)",
              (u.get("type"), u.get("callsign"), u.get("lat"), u.get("lon"), u.get("course"),
               u.get("speed"), u.get("kind"), u.get("group")) ==
              ("a-f-A-M-H-Q", "DRONE-1", 35.7801, -78.6391, 271.0, 12.5, "unit", "Cyan")
              and u["source"].startswith("client:") and abs(u["ttl"] - 20) < 0.01
              and abs(u["expires"] - u["updated"] - 20) < 0.01
              and (sp.get("kind"), sp.get("callsign"), sp.get("remarks")) == ("spot", "LZ", "landing zone"),
              st["items"])
        cl = st["clients"]
        check("/api/state: client identity = first a-* event (uid + callsign), counters, address",
              len(cl) == 1 and (cl[0]["uid"], cl[0]["callsign"], cl[0]["in"]) == ("STATE-UAV", "DRONE-1", 2)
              and cl[0]["addr"] == "127.0.0.1:%d" % a.port and cl[0]["connected"] <= time.time(), cl)
        check("/api/state: centre, sim flag, server info, stats",
              st["type"] == "snapshot" and st["center"] == [12.5, 34.5] and st["sim"] is False
              and st["server"]["cot_port"] == s.cot_port and st["server"]["web_port"] == s.web_port
              and st["stats"]["events_in"] == 2 and st["stats"]["contacts"] == 2, st["stats"])
        await a.close()
        await until(lambda: not s.clients)
        check("/api/state: client list empties on disconnect", (await state(s))["clients"] == [])


async def test_sse():
    async with Srv() as s:
        s.heartbeat = 0.3
        a = await TC.open(s)
        await a.send(ev_xml("SSE-PRE", cs="BEFORE"))
        await until(lambda: len(s.items) == 1)
        sse = await SSE.open(s)
        first = await sse.msg()
        check("SSE: text/event-stream, first message is a full snapshot",
              "200 OK" in sse.head and "text/event-stream" in sse.head and first is not None
              and first["type"] == "snapshot" and [i["uid"] for i in first["items"]] == ["SSE-PRE"]
              and len(first["clients"]) == 1 and first["center"] == [35.7796, -78.6382]
              and {"now", "server", "sim", "chat", "stats", "log"} <= set(first), first)
        await a.send(ev_xml("SSE-UP", cs="LIVE", lat=35.1, lon=-78.2))
        m = await sse.expect(lambda m: m["type"] == "upsert")
        check("SSE: then an upsert delta for a new event",
              m is not None and m["item"]["uid"] == "SSE-UP" and m["item"]["callsign"] == "LIVE"
              and m["item"]["lat"] == 35.1 and m["item"]["lon"] == -78.2, m)
        await a.send(chat_xml("SSE-UP", "LIVE", "hello web"))
        m = await sse.expect(lambda m: m["type"] == "chat")
        check("SSE: chat delta", m is not None and m["msg"]["sender"] == "LIVE" and m["msg"]["text"] == "hello web", m)
        await a.send(delete_xml("SSE-UP"))
        m = await sse.expect(lambda m: m["type"] == "remove")
        check("SSE: remove delta", m is not None and m["uid"] == "SSE-UP" and m["reason"] == "delete", m)
        b = await TC.open(s)
        m = await sse.expect(lambda m: m["type"] == "clients" and len(m["clients"]) == 2)
        check("SSE: clients delta on connect", m is not None)
        m = await sse.expect(lambda m: m["type"] == "stats", 4)
        check("SSE: periodic stats delta", m is not None and m["stats"]["clients"] == 2, m)
        check("SSE: comment heartbeats are sent", sse.comments >= 1, sse.comments)
        sse.close()
        check("SSE: subscriber released when the browser goes away", await until(lambda: not s.subs))
        await a.close(), await b.close()


async def test_sim():
    async with Srv(center=(35.7796, -78.6382)) as s:
        a = await TC.open(s)
        st, js = await api(s, "/api/sim", {"on": True})
        names = {"ALPHA-1": "a-f-G-U-C", "BRAVO-2": "a-f-G-U-C", "HAWK-3": "a-f-A-M-H",
                 "BANDIT-1": "a-h-G-E-V", "CIVILIAN": "a-n-G", "UNK-7": "a-u-G"}
        seen = {}
        for _ in range(6):
            root, _ = await a.expect(type_is("a-"))
            if root is not None:
                seen[root.find("detail/contact").get("callsign")] = root.get("type")
        check("sim on: six units reach TCP clients with the expected types", st == 200 and js["sim"] and seen == names, seen)
        s1 = await state(s)
        await asyncio.sleep(2.3)
        s2 = await state(s)
        p1 = {i["callsign"]: i for i in s1["items"]}
        p2 = {i["callsign"]: i for i in s2["items"]}

        def dist(i):
            return math.hypot((i["lat"] - 35.7796) * 111320, (i["lon"] + 78.6382) * 111320 * math.cos(math.radians(35.7796)))
        moved = p1.keys() == p2.keys() == names.keys() and \
            (p1["HAWK-3"]["lat"], p1["HAWK-3"]["lon"]) != (p2["HAWK-3"]["lat"], p2["HAWK-3"]["lon"]) and \
            (p1["BANDIT-1"]["lat"], p1["BANDIT-1"]["lon"]) != (p2["BANDIT-1"]["lat"], p2["BANDIT-1"]["lon"])
        check("sim: units move, carry course+speed, stale 20 s, stay within ~1.5 km of the centre",
              moved and s2["sim"] is True and all(dist(i) < 1600 for i in p2.values())
              and 25 < p2["HAWK-3"]["speed"] < 45 and 0 <= p2["HAWK-3"]["course"] < 360
              and p2["HAWK-3"]["hae"] == 420.0 and 5 < p2["BANDIT-1"]["speed"] < 20
              and all(abs(i["ttl"] - 20) < 0.01 and i["source"] == "sim" for i in p2.values()),
              {k: (round(dist(v)), v["speed"]) for k, v in p2.items()})
        st, js = await api(s, "/api/sim", {"on": False})
        dels = set()
        for _ in range(6):
            root, _ = await a.expect(type_is("t-x-d-d"))
            if root is not None:
                dels.add(root.find("detail/link").get("uid"))
        after = await state(s)
        check("sim off: deletes sent for all six units, cache emptied",
              st == 200 and js["sim"] is False and dels == {"TAKLENS-SIM-" + n for n in names}
              and after["items"] == [] and after["sim"] is False, (dels, after["items"]))
        st, js = await api(s, "/api/sim", {"on": True, "lat": 10.0, "lon": 20.0})
        await until(lambda: len(s.items) == 6)
        st2 = await state(s)
        near = all(abs(i["lat"] - 10) < 0.02 and abs(i["lon"] - 20) < 0.02 for i in st2["items"])
        check("sim: re-centred via the API", js["center"] == [10.0, 20.0] and st2["center"] == [10.0, 20.0]
              and len(st2["items"]) == 6 and near)
        await api(s, "/api/sim", {"on": False})
        st, js = await api(s, "/api/sim", {"on": "yes"})
        check("/api/sim: bad input -> 400", st == 400 and not js["ok"])
        await a.close()
    async with Srv(sim=True) as s:
        got = await until(lambda: len(s.items) == 6, 3)
        s.sim_chat_first = (0.3, 0.6)
        s.sim_stop()
        s.sim_start()
        chat = await until(lambda: len(s.chat) >= 1, 5, 0.1)
        check("sim: started by the constructor flag (--sim); ALPHA-1 sends chat",
              bool(got) and bool(chat) and s.chat[0]["sender"] == "ALPHA-1", list(s.chat))


async def test_churn():
    async with Srv() as s:
        watcher = await TC.open(s)
        total = 0
        for rnd in range(3):
            cs = [await TC.open(s) for _ in range(20)]
            ok = await until(lambda: len(s.clients) == 21)
            for i, c in enumerate(cs):
                e = ev_xml("CHURN-%d-%d" % (rnd, i), cs="C%d" % i)
                await c.send(e if i % 4 else e[: len(e) // 2])      # some die mid-event
            await asyncio.gather(*(c.close(abort=(i % 2 == 0)) for i, c in enumerate(cs)))
            total += 20
            ok = ok and await until(lambda: len(s.clients) == 1)
            if not ok:
                break
        st = await state(s)
        check("churn: 3 x 20 clients connect, send, and drop (half reset, some mid-event); server clean",
              ok and s.errors == [] and st["stats"]["connections"] == 61 and st["stats"]["clients"] == 1,
              (s.errors, st["stats"]))
        a = await TC.open(s)
        await a.send(ev_xml("AFTER-CHURN"))
        root, _ = await watcher.expect(uid_is("AFTER-CHURN"), 5)
        check("churn: broker still relays afterwards", root is not None)
        await a.close(), await watcher.close()


async def test_slow_client():
    async with Srv() as s:
        slow = await TC.open(s, rcvbuf=4096)                 # connects, then never reads
        fast, src = await TC.open(s), await TC.open(s)
        await until(lambda: len(s.clients) == 3)
        slow_c = next(c for c in s.clients.values() if c.addr.endswith(":%d" % slow.port))
        n, got = 4000, 0
        pad = "<remarks>" + "p" * 1500 + "</remarks>"

        async def reader():                                  # the fast client just counts lines
            nonlocal got
            tail = b""
            while b'uid="FLOOD-END"' not in tail:
                data = await fast.r.read(1 << 20)
                if not data:
                    return False
                got += data.count(b"\n")
                tail = (tail + data)[-2048:]
            got -= 1
            return True
        rt = asyncio.ensure_future(reader())
        t0 = time.monotonic()
        for i in range(n):
            await src.send(ev_xml("FLOOD-%d" % (i % 50), detail='<contact callsign="F"/>' + pad))
            if i % 25 == 24:
                await asyncio.sleep(0.002)                   # a brisk but readable 7.5 MB feed
        await src.send(ev_xml("FLOOD-END", "b-m-p-s-m"))
        try:
            done = await asyncio.wait_for(rt, 15)
        except asyncio.TimeoutError:
            done = False
        dt = time.monotonic() - t0
        check("slow client: a client that never reads does not block the broker "
              "(%d of %d flood events + end marker delivered to the fast client in %.1f s)" % (got, n, dt),
              done and got >= n * 0.9 and dt < 30)
        check("slow client: its queue stays bounded and old SA is shed (queued=%d, shed=%d)"
              % (len(slow_c.queue), slow_c.dropped),
              len(slow_c.queue) <= takserver.MAX_QUEUE and slow_c.dropped > 0 and s.errors == [])
        for x in (slow, fast, src):
            await x.close(abort=True)


async def test_idle_timeout():
    async with Srv(idle_timeout=0.6) as s:
        a, b = await TC.open(s), await TC.open(s)
        for _ in range(4):                                   # b keeps talking, a stays silent
            await asyncio.sleep(0.3)
            await b.send(ev_xml("NOT-IDLE"))
        check("idle: a silent client is dropped after the idle timeout, an active one is kept",
              [c.uid for c in s.clients.values()] == ["NOT-IDLE"])
        await a.close(), await b.close()


async def test_http_misc():
    async with Srv() as s:
        st, h, body = await http(s, "GET", "/")
        check("GET /: serves web/index.html", st == 200 and h["content-type"].startswith("text/html")
              and b"<title>" in body and int(h["content-length"]) == len(body))
        st, h, body = await http(s, "HEAD", "/")
        check("HEAD /: headers only", st == 200 and body == b"")
        st, _, body = await http(s, "GET", "/nope")
        check("unknown path -> 404 JSON", st == 404 and json.loads(body)["ok"] is False)
        st, _, body = await http(s, "POST", "/api/marker", raw=b"{not json")
        check("invalid JSON -> 400 with a JSON message", st == 400 and "JSON" in json.loads(body)["error"])
        st, _, body = await http(s, "POST", "/api/chat", raw=b"[1,2]")
        check("JSON that is not an object -> 400", st == 400 and json.loads(body)["ok"] is False)
        big = json.dumps({"text": "x" * 70000}).encode()
        st, _, body = await http(s, "POST", "/api/chat", raw=big)
        check("body > 64 KB -> 413, nothing sent", st == 413 and json.loads(body)["ok"] is False and not s.chat)
        st, _, body = await http(s, "POST", "/api/chat", raw=b"", headers={"Content-Length": None})
        check("POST without Content-Length -> 411", st == 411)
        st, _, body = await http(s, "POST", "/api/chat", {"text": "evil"}, headers={"Origin": "http://evil.example"})
        ok_same = (await http(s, "POST", "/api/chat", {"text": "fine"},
                              headers={"Origin": "http://127.0.0.1:%d" % s.web_port}))[0]
        check("cross-origin POST refused (403), same-origin allowed", st == 403 and ok_same == 200
              and [m["text"] for m in s.chat] == ["fine"])
        st, _, _ = await http(s, "PUT", "/api/chat", raw=b"")
        check("other methods -> 405", st == 405)
        r, w = await asyncio.open_connection("127.0.0.1", s.web_port)
        w.write(b"\x16\x03\x01 not http at all\r\n\r\n")
        await w.drain()
        resp = await asyncio.wait_for(r.read(-1), 3)
        w.close()
        check("garbage on the web port -> 400, server unharmed", b" 400 " in resp and s.errors == [])


async def test_shutdown():
    class Args:
        cot_port = web_port = 0
        bind, center, quiet, sim = "127.0.0.1", (35.7796, -78.6382), True, True
    out, real = io.StringIO(), sys.stdout
    before = set(asyncio.all_tasks())
    sys.stdout = out
    try:
        t = asyncio.ensure_future(takserver.amain(Args))
        await asyncio.sleep(0.5)
        t.cancel()                       # what asyncio.run() does to the main task on Ctrl+C
        try:
            await t
            cancelled = False
        except asyncio.CancelledError:
            cancelled = True
    finally:
        sys.stdout = real
    await asyncio.sleep(0.05)
    left = [x for x in asyncio.all_tasks() - before if not x.done()]
    m = re.search(r"CoT TCP\s+127\.0\.0\.1:(\d+)", out.getvalue())
    freed = False
    if m:
        with socket.socket() as so:      # Windows refuses this bind while the port is still held
            try:
                so.bind(("127.0.0.1", int(m.group(1))))
                freed = True
            except OSError:
                pass
    check("shutdown: cancelling the main task (the Ctrl+C path) stops the server, frees the port, leaves no tasks",
          cancelled and not left and freed, (cancelled, left, freed, out.getvalue()[:200]))


def free_port():
    with socket.socket() as so:
        so.bind(("127.0.0.1", 0))
        return so.getsockname()[1]


async def test_subprocess():
    """The real thing: python takserver.py --sim on free ports, as a separate process."""
    class P:
        cot_port, web_port = free_port(), free_port()
    proc = subprocess.Popen([sys.executable, os.path.join(HERE, "takserver.py"), "--bind", "127.0.0.1",
                             "--cot-port", str(P.cot_port), "--web-port", str(P.web_port), "--sim",
                             "--center", "35.7796,-78.6382"],
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, cwd=HERE)
    try:
        async def ready():
            try:
                return len((await state(P))["items"]) == 6
            except (OSError, ValueError, IndexError):
                return False
        up = await until(ready, 15, 0.2)
        c = await TC.open(P) if up else None
        root = (await c.expect(type_is("a-"), 3))[0] if c else None
        st, _, body = await http(P, "GET", "/") if up else (0, {}, b"")
        if c:
            await c.send(ev_xml("SUBPROC-1", cs="REAL-CLIENT"))
            seen = await until(lambda: _has(P, "SUBPROC-1"), 3, 0.1)
            await c.close()
        else:
            seen = False
        check("subprocess: 'python takserver.py --sim' serves /, /api/state (6 sim units) and CoT TCP",
              bool(up) and root is not None and st == 200 and b"<title>" in body and bool(seen))
    finally:
        proc.terminate()                 # our own child process only
        try:
            out = proc.communicate(timeout=5)[0].decode("utf-8", "replace")
        except subprocess.TimeoutExpired:
            proc.kill()
            out = ""
    check("subprocess: console shows the banner and per-event lines, no traceback",
          "TAK Lens server" in out and "CoT TCP" in out and "new " in out and "REAL-CLIENT" in out
          and "Traceback" not in out and "ERROR" not in out, out[-600:])


async def _has(srv, uid):
    return uid in state_uids(await state(srv))


# ----------------------------------------------------------------------------- runner
SYNC_TESTS = [test_splitter_unit, test_parse_unit, test_milsym_unit, test_scenario_unit, test_queue_unit]
ASYNC_TESTS = [test_relay, test_late_joiner, test_fragmentation, test_utf8_split, test_malformed,
               test_dtd, test_oversize, test_ping, test_naming, test_item_milsym, test_scenario_run, test_delete, test_stale, test_alert,
               test_api_marker, test_api_chat, test_api_state, test_sse, test_sim, test_churn,
               test_slow_client, test_idle_timeout, test_http_misc, test_shutdown, test_subprocess]


async def run_async(only):
    for t in ASYNC_TESTS:
        if only and not any(o in t.__name__ for o in only):
            continue
        try:
            await asyncio.wait_for(t(), 60)
        except Exception:
            check("%s raised" % t.__name__, False, traceback.format_exc().strip().splitlines()[-1])
            traceback.print_exc()


def main():
    only = sys.argv[1:]
    t0 = time.time()
    for t in SYNC_TESTS:
        if only and not any(o in t.__name__ for o in only):
            continue
        try:
            t()
        except Exception:
            check("%s raised" % t.__name__, False, traceback.format_exc().strip().splitlines()[-1])
            traceback.print_exc()
    asyncio.run(run_async(only))
    check("no unexpected server-side exceptions in any test", not Srv.errors, Srv.errors[:3])
    bad = [n for ok, n in RESULTS if not ok]
    print("\n%d checks: %d passed, %d failed  (%.1f s)" % (len(RESULTS), len(RESULTS) - len(bad),
                                                          len(bad), time.time() - t0))
    for n in bad:
        print("  FAILED: " + n)
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
