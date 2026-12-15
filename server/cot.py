"""Cursor-on-Target helpers for the TAK Lens server: stream splitter, parser, builders.

Standard library only. Nothing here touches the network.
"""
from __future__ import annotations

import re
import time
import uuid
import xml.etree.ElementTree as ET
from datetime import datetime, timezone
from xml.sax.saxutils import escape, quoteattr

MAX_EVENT_BYTES = 256 * 1024
UNKNOWN = "9999999.0"
SERVER_UID = "TAKLENS-SRV"
SERVER_CALLSIGN = "TAK-SERVER"
CHATROOM = "All Chat Rooms"

_START_RE = re.compile(rb"<event(?=[\s/>])")
_DTD_RE = re.compile(rb"<!\s*(?:DOCTYPE|ENTITY)", re.I)
_WS = b" \t\r\n"


# --------------------------------------------------------------------------- splitter
class CotSplitter:
    """Incremental splitter for a TCP stream of back-to-back <event> documents.

    feed(data) returns a list of (kind, raw):
      "event"    a complete <event ...>...</event> (or self-closing <event .../>)
      "dtd"      a complete event that was preceded by, or contains, <!DOCTYPE / <!ENTITY
      "oversize" an event that passed MAX_EVENT_BYTES (raw is b""); the stream is resynced
    Anything between events (XML declarations, whitespace, junk) is discarded. Works on
    bytes, so reads may split anywhere, including inside a UTF-8 sequence.
    """

    def __init__(self, max_bytes: int = MAX_EVENT_BYTES):
        self.max = max_bytes
        self.buf = bytearray()
        self.garbage = 0          # bytes discarded between events
        self._reset()
        self._taint = False       # DTD seen in the junk before the current event

    def _reset(self):
        self._in = False          # buf[0:] starts with "<event"
        self._tag_end = -1        # index of the '>' closing the start tag
        self._scan = 0            # resume position for the current search
        self._quote = 0           # open quote char while scanning the start tag

    def feed(self, data: bytes) -> list:
        out = []
        buf = self.buf
        buf += data
        while True:
            if not self._in:
                m = _START_RE.search(buf)
                if m is None:
                    if _DTD_RE.search(buf):
                        self._taint = True
                    keep = 10          # enough to complete a split "<event" or "<!DOCTYPE"
                    if len(buf) > keep:
                        self.garbage += len(buf) - keep
                        del buf[:-keep]
                    return out
                if m.start():
                    if _DTD_RE.search(buf, 0, m.start()):
                        self._taint = True
                    self.garbage += m.start()
                    del buf[:m.start()]
                self._in, self._tag_end, self._scan, self._quote = True, -1, 6, 0
            n = len(buf)
            if self._tag_end < 0:      # find the end of the start tag, honouring quotes
                i, q = self._scan, self._quote
                while i < n:
                    c = buf[i]
                    if q:
                        if c == q:
                            q = 0
                    elif c == 34 or c == 39:
                        q = c
                    elif c == 62:
                        self._tag_end = i
                        break
                    i += 1
                self._scan, self._quote = i, q
                if self._tag_end < 0:
                    if n > self.max:
                        self._oversize(out)
                        continue
                    return out
                self._scan = self._tag_end + 1
            end = -1
            if buf[self._tag_end - 1] == 47:           # <event ... />
                end = self._tag_end + 1
            else:
                while True:
                    j = buf.find(b"</event", self._scan)
                    if j < 0:
                        self._scan = max(self._tag_end + 1, n - 6)
                        break
                    k = j + 7
                    while k < n and buf[k] in _WS:
                        k += 1
                    if k >= n:                         # "</event" at the very end: wait
                        self._scan = j
                        break
                    if buf[k] == 62:
                        end = k + 1
                        break
                    self._scan = j + 7                 # e.g. </events>
            if end < 0:
                if n > self.max:
                    self._oversize(out)
                    continue
                return out
            if end > self.max:
                self._oversize(out)
                continue
            raw = bytes(buf[:end])
            del buf[:end]
            kind = "dtd" if (self._taint or _DTD_RE.search(raw)) else "event"
            self._taint = False
            self._reset()
            out.append((kind, raw))

    def _oversize(self, out):
        # Drop the opening "<" and resync on the next "<event" (the rest of the oversize
        # document is then thrown away as inter-event junk).
        del self.buf[:1]
        self.garbage += 1
        self._taint = False
        self._reset()
        out.append(("oversize", b""))


# --------------------------------------------------------------------------- time
def iso(t: float | None = None) -> str:
    """Epoch seconds -> 2026-12-13T18:30:00.000Z"""
    if t is None:
        t = time.time()
    ms = int(round(t * 1000))
    return time.strftime("%Y-%m-%dT%H:%M:%S", time.gmtime(ms // 1000)) + ".%03dZ" % (ms % 1000)


def parse_time(s: str | None) -> float | None:
    if not s:
        return None
    try:
        d = datetime.fromisoformat(s.strip())
    except ValueError:
        return None
    if d.tzinfo is None:
        d = d.replace(tzinfo=timezone.utc)
    try:
        return d.timestamp()
    except (OverflowError, OSError, ValueError):
        return None


# --------------------------------------------------------------------------- parsing
class CotError(ValueError):
    pass


def _num(s, lo=None, hi=None):
    try:
        v = float(s)
    except (TypeError, ValueError):
        return None
    if v != v or v in (float("inf"), float("-inf")):
        return None
    if (lo is not None and v < lo) or (hi is not None and v > hi):
        return None
    return v


def _text(el) -> str:
    return (el.text or "").strip() if el is not None else ""


def parse_event(raw: bytes) -> dict:
    """Parse one CoT event into a flat dict. Raises CotError on anything unusable."""
    if _DTD_RE.search(raw):
        raise CotError("DOCTYPE/ENTITY not allowed")
    try:
        root = ET.fromstring(raw)
    except ET.ParseError as e:
        raise CotError("bad XML: %s" % e) from None
    except Exception as e:                      # e.g. encoding lookups
        raise CotError("bad XML: %s" % e) from None
    if root.tag != "event":
        raise CotError("root is not <event>")
    uid = (root.get("uid") or "").strip()
    typ = (root.get("type") or "").strip()
    if not uid or not typ:
        raise CotError("event needs uid and type")
    if len(uid) > 512 or len(typ) > 128:
        raise CotError("uid/type too long")
    ev = {
        "uid": uid, "type": typ, "how": root.get("how") or "",
        "time": parse_time(root.get("time")), "start": parse_time(root.get("start")),
        "stale": parse_time(root.get("stale")),
        "lat": None, "lon": None, "hae": None, "ce": None, "le": None,
        "callsign": "", "course": None, "speed": None, "remarks": "",
        "group": "", "role": "", "links": [], "emergency": None, "chat": None,
        "echelon": "", "hq": False, "points": [],
    }
    pt = root.find("point")
    if pt is not None:
        lat, lon = _num(pt.get("lat"), -90, 90), _num(pt.get("lon"), -180, 180)
        if lat is not None and lon is not None:
            ev["lat"], ev["lon"] = lat, lon
        for k in ("hae", "ce", "le"):
            v = _num(pt.get(k))
            ev[k] = None if v is None or v >= 9999990 else v
    det = root.find("detail")
    if det is not None:
        c = det.find("contact")
        if c is not None:
            ev["callsign"] = (c.get("callsign") or "").strip()[:128]
        tr = det.find("track")
        if tr is not None:
            ev["course"] = _num(tr.get("course"))
            ev["speed"] = _num(tr.get("speed"))
        g = det.find("__group")
        if g is not None:
            ev["group"], ev["role"] = g.get("name") or "", g.get("role") or ""
        rm = det.find("remarks")
        ev["remarks"] = _text(rm)[:4000]
        ev["links"] = [l.get("uid") for l in det.findall("link") if l.get("uid")]
        ms = det.find("__milsym")              # 2525 code: letter 11 = headquarters, letter 12 = echelon
        sidc = ((ms.get("id") or "") if ms is not None else "").strip().upper()
        if len(sidc) >= 11:                    # (a 20-digit 2525D code has digits here: no match)
            ev["hq"] = sidc[10] in "ABCD"
        if len(sidc) >= 12 and sidc[11] in "ABCDEFGHIJKLMN":
            ev["echelon"] = sidc[11]
        plinks = [l for l in det.findall("link") if l.get("point")]
        for l in plinks[:200]:                 # a drawn line or area: <link point="lat,lon[,hae]"/>
            xy = l.get("point").split(",")
            if len(xy) >= 2:
                la, lo = _num(xy[0], -90, 90), _num(xy[1], -180, 180)
                if la is not None and lo is not None:
                    ev["points"].append([la, lo])
        em = det.find("emergency")
        if em is not None:
            ev["emergency"] = {"type": em.get("type") or "", "callsign": _text(em),
                               "cancel": (em.get("cancel") or "").lower() == "true"}
        ch = det.find("__chat")
        if ch is not None or typ.startswith("b-t-f"):
            grp = ch.find("chatgrp") if ch is not None else None
            sender_uid = (grp.get("uid0") if grp is not None else None) or \
                (ev["links"][0] if ev["links"] else "")
            ev["chat"] = {
                "sender": ((ch.get("senderCallsign") if ch is not None else "") or "").strip()[:128],
                "senderUid": sender_uid,
                "room": ((ch.get("chatroom") if ch is not None else "") or "").strip(),
                "text": ev["remarks"],
            }
    return ev


# --------------------------------------------------------------------------- builders
def _a(v) -> str:
    return quoteattr(str(v))


def _event(uid, typ, how, lat, lon, detail, stale_s, now=None, hae=None) -> bytes:
    now = time.time() if now is None else now
    t = iso(now)
    h = UNKNOWN if hae is None else "%.1f" % hae
    return ('<event version="2.0" uid=%s type=%s how=%s time="%s" start="%s" stale="%s">'
            '<point lat="%.7f" lon="%.7f" hae="%s" ce="%s" le="%s"/><detail>%s</detail></event>'
            % (_a(uid), _a(typ), _a(how), t, t, iso(now + stale_s), lat, lon, h, UNKNOWN, UNKNOWN,
               detail)).encode("utf-8")


def build_sa(uid, typ, callsign, lat, lon, course=0.0, speed=0.0, stale_s=20.0, how="m-g",
             hae=None, group=None, role="Team Member", remarks="", now=None) -> bytes:
    d = "<contact callsign=%s/><track course=\"%.1f\" speed=\"%.2f\"/>" % (_a(callsign), course, speed)
    if group:
        d += "<__group name=%s role=%s/>" % (_a(group), _a(role))
    d += "<remarks>%s</remarks>" % escape(remarks)
    return _event(uid, typ, how, lat, lon, d, stale_s, now, hae)


MARKER_TYPES = {"hostile": "a-h-G", "friendly": "a-f-G", "neutral": "a-n-G",
                "unknown": "a-u-G", "spot": "b-m-p-s-m"}
SPOT_ARGB = -28608   # 0xFFFF9040 as a signed 32-bit int (ATAK colour form)


def build_marker(uid, kind, name, lat, lon, stale_s=3600.0, now=None) -> bytes:
    d = "<contact callsign=%s/>" % _a(name)
    if kind == "spot":
        d += ('<color argb="%d"/><usericon iconsetpath="COT_MAPPING_SPOTMAP/b-m-p-s-m/%d"/>'
              % (SPOT_ARGB, SPOT_ARGB))
    d += "<remarks>%s</remarks>" % escape("Placed from the TAK Lens web map")
    return _event(uid, MARKER_TYPES[kind], "h-g-i-g-o", lat, lon, d, stale_s, now)


def build_chat(sender_uid, callsign, text, lat=0.0, lon=0.0, now=None) -> bytes:
    now = time.time() if now is None else now
    uid = "GeoChat.%s.%s.%s" % (sender_uid, CHATROOM, uuid.uuid4())
    d = ('<__chat parent="RootContactGroup" groupOwner="false" chatroom="{room}" id="{room}" '
         'senderCallsign={cs}><chatgrp uid0={su} uid1="{room}" id="{room}"/></__chat>'
         '<link uid={su} type="a-f-G-U-C" relation="p-p"/>'
         '<remarks source={src} to="{room}" time="{t}">{txt}</remarks>').format(
        room=CHATROOM, cs=_a(callsign), su=_a(sender_uid), src=_a("BAO.F.ATAK." + sender_uid),
        t=iso(now), txt=escape(text))
    return _event(uid, "b-t-f", "h-g-i-g-o", lat, lon, d, 86400.0, now)


def build_delete(target_uid, now=None) -> bytes:
    d = '<link uid=%s relation="none" type="none"/><__forcedelete/>' % _a(target_uid)
    return _event("%s-DEL-%s" % (SERVER_UID, uuid.uuid4()), "t-x-d-d", "m-g", 0.0, 0.0, d, 20.0, now)


def build_pong(now=None) -> bytes:
    return _event("takPong", "t-x-c-t-r", "h-g-i-g-o", 0.0, 0.0, "", 20.0, now)


def build_alert(sender_uid, callsign, lat, lon, cancel=False, now=None) -> bytes:
    """Emergency (b-a-o-tbl) or its cancel (b-a-o-can). Used by the tests and the docs."""
    d = '<link uid=%s type="a-f-G-U-C" relation="p-p"/><contact callsign=%s/>' % (
        _a(sender_uid), _a(callsign + "-Alert"))
    if cancel:
        d += '<emergency cancel="true">%s</emergency>' % escape(callsign)
    else:
        d += '<emergency type="911 Alert">%s</emergency>' % escape(callsign)
    return _event(sender_uid + "-9-1-1", "b-a-o-can" if cancel else "b-a-o-tbl", "m-g",
                  lat, lon, d, 10.0 if cancel else 600.0, now)
