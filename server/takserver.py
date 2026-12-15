#!/usr/bin/env python3
"""TAK Lens server: a small Cursor-on-Target (CoT) TCP broker with a live web map.

  python takserver.py [--sim] [--cot-port 8088] [--web-port 8098] [--bind 0.0.0.0]
                      [--center LAT,LON] [--quiet]

Python 3.11+, standard library only. See README.md.
"""
from __future__ import annotations

import argparse
import asyncio
import collections
import json
import math
import os
import random
import socket
import sys
import time
from urllib.parse import urlsplit

import cot
from cot import CotError, CotSplitter

VERSION = "1.0"
DEFAULT_CENTER = (35.7796, -78.6382)        # downtown Raleigh NC
WEB_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "web")
MAX_BODY = 64 * 1024
MAX_QUEUE = 500                             # per-client send queue before SA is shed
HARD_QUEUE = 4000                           # ... and before the client is dropped
MAX_CLIENTS = 256
MAX_ITEMS = 5000                            # cached uids; beyond this new uids are relayed only
DEFAULT_TTL = 120.0                         # for events with no usable stale


def _ts(t=None):
    return time.strftime("%H:%M:%S", time.localtime(t))


class Item:
    __slots__ = ("d", "raw", "links", "expires", "sa")

    def __init__(self, d, raw, links, expires, sa):
        self.d, self.raw, self.links, self.expires, self.sa = d, raw, links, expires, sa


class Client:
    """One TCP CoT client and its bounded send queue."""

    def __init__(self, cid, addr, writer):
        self.id, self.addr, self.writer = cid, addr, writer
        self.connected = time.time()
        self.ev_in = self.ev_out = self.dropped = 0
        self.uid = self.callsign = ""
        self.ping_uid = ""                  # uid of the ping that named this client, if any
        self.queue = collections.deque()    # (bytes, is_sa)
        self.wake = asyncio.Event()
        self.closed = False

    def enqueue(self, data: bytes, sa: bool) -> None:
        if self.closed:
            return
        q = self.queue
        q.append((data, sa))
        if len(q) > MAX_QUEUE:
            for i, (_, is_sa) in enumerate(q):          # shed the oldest position report
                if is_sa:
                    del q[i]
                    self.dropped += 1
                    break
            else:
                if len(q) > HARD_QUEUE:                 # nothing sheddable and far behind
                    self.kill()
                    return
        self.wake.set()

    def kill(self) -> None:
        if not self.closed:
            self.closed = True
            self.queue.clear()
            self.wake.set()
            try:
                self.writer.close()
            except Exception:
                pass

    def info(self) -> dict:
        return {"id": self.id, "addr": self.addr, "connected": self.connected,
                "in": self.ev_in, "out": self.ev_out, "dropped": self.dropped,
                "uid": self.uid, "callsign": self.callsign}


class TakServer:
    def __init__(self, cot_port=8088, web_port=8098, bind="0.0.0.0", center=DEFAULT_CENTER,
                 quiet=False, sim=False, idle_timeout=300.0, sweep_interval=1.0, out=None):
        self.cot_port, self.web_port, self.bind = cot_port, web_port, bind
        self.center = (float(center[0]), float(center[1]))
        self.quiet, self.idle_timeout, self.sweep_interval = quiet, idle_timeout, sweep_interval
        self.out = out if out is not None else sys.stdout
        self.heartbeat = 10.0                # SSE comment heartbeat period, seconds
        self.sim_chat_first, self.sim_chat_every = (6.0, 12.0), (22.0, 40.0)
        self.started = time.time()
        self.items: dict[str, Item] = {}
        self.clients: dict[int, Client] = {}
        self.subs: set[asyncio.Queue] = set()
        self.chat = collections.deque(maxlen=100)
        self.loglines = collections.deque(maxlen=100)
        self.stats = collections.Counter()
        self.errors: list[str] = []          # unexpected exceptions (the tests assert on this)
        self._next_client = self._next_marker = self._next_chat = 0
        self._tasks: set[asyncio.Task] = set()
        self._servers: list[asyncio.base_events.Server] = []
        self._sim_task: asyncio.Task | None = None
        self._want_sim = sim
        self._clients_sig = None

    # ------------------------------------------------------------------ lifecycle
    async def start(self):
        s1 = await asyncio.start_server(self._on_client, self.bind, self.cot_port)
        try:
            s2 = await asyncio.start_server(self._on_http, self.bind, self.web_port)
        except OSError:
            s1.close()
            raise
        self._servers = [s1, s2]
        self.cot_port = s1.sockets[0].getsockname()[1]
        self.web_port = s2.sockets[0].getsockname()[1]
        self._spawn(self._sweeper())
        self._spawn(self._ticker())
        if self._want_sim:
            self.sim_start()
        return self

    async def stop(self):
        self.sim_stop(send_deletes=False)
        for s in self._servers:
            s.close()
        for c in list(self.clients.values()):
            c.kill()
        for q in list(self.subs):
            self._sub_close(q)
        tasks = list(self._tasks)
        for t in tasks:
            t.cancel()
        if tasks:
            await asyncio.gather(*tasks, return_exceptions=True)
        for s in self._servers:
            try:
                await asyncio.wait_for(s.wait_closed(), 2)
            except Exception:
                pass
        self._servers = []

    def _spawn(self, coro) -> asyncio.Task:
        t = asyncio.get_running_loop().create_task(coro)
        self._tasks.add(t)
        t.add_done_callback(self._task_done)
        return t

    def _task_done(self, t):
        self._tasks.discard(t)
        if not t.cancelled() and t.exception() is not None:
            self._error("task", t.exception())

    def _error(self, where, exc):
        msg = "%s: %s: %s" % (where, type(exc).__name__, exc)
        self.errors.append(msg)
        self._print("%s ERROR %s" % (_ts(), msg))

    # ------------------------------------------------------------------ logging / SSE
    def _print(self, line):
        try:
            print(line, file=self.out, flush=True)
        except Exception:
            pass

    def log(self, line, event=True):
        """One console line (per-event lines are silenced by --quiet) + the web event log."""
        now = time.time()
        rec = {"t": now, "line": line}
        self.loglines.append(rec)
        self._pub({"type": "log", "t": now, "line": line})
        if not (event and self.quiet):
            self._print("%s %s" % (_ts(now), line))

    def _pub(self, obj):
        if not self.subs:
            return
        data = b"data: " + json.dumps(obj, separators=(",", ":")).encode("ascii") + b"\n\n"
        for q in list(self.subs):
            try:
                q.put_nowait(data)
            except asyncio.QueueFull:           # browser not keeping up: make it reconnect
                self._sub_close(q)

    def _sub_close(self, q):
        self.subs.discard(q)
        while not q.empty():
            q.get_nowait()
        q.put_nowait(None)

    def get_stats(self) -> dict:
        s = self.stats
        return {"uptime": time.time() - self.started, "clients": len(self.clients),
                "web": len(self.subs), "contacts": len(self.items),
                "connections": s["connections"], "events_in": s["in"], "events_out": s["out"],
                "malformed": s["malformed"], "rejected": s["rejected"], "oversize": s["oversize"],
                "dropped": s["dropped"], "pings": s["pings"]}

    def snapshot(self) -> dict:
        return {"type": "snapshot", "now": time.time(),
                "server": {"name": "TAK Lens Server", "version": VERSION, "started": self.started,
                           "cot_port": self.cot_port, "web_port": self.web_port},
                "center": list(self.center), "sim": self.sim_on,
                "items": [it.d for it in self.items.values()],
                "chat": list(self.chat), "clients": self._clients_list(),
                "stats": self.get_stats(), "log": list(self.loglines)}

    def _clients_list(self):
        return [c.info() for c in self.clients.values()]

    def _pub_clients(self):
        lst = self._clients_list()
        self._clients_sig = json.dumps(lst)
        self._pub({"type": "clients", "clients": lst})

    async def _ticker(self):
        """Every 2 s: push changed client counters + stats to the web; every 30 s a stats line."""
        n = 0
        while True:
            await asyncio.sleep(2.0)
            n += 1
            if self.subs:
                if json.dumps(self._clients_list()) != self._clients_sig:
                    self._pub_clients()
                self._pub({"type": "stats", "now": time.time(), "stats": self.get_stats()})
            if n % 15 == 0:
                st = self.get_stats()
                self._print("%s stats: clients=%d web=%d contacts=%d in=%d out=%d dropped=%d "
                            "bad=%d sim=%s" % (_ts(), st["clients"], st["web"], st["contacts"],
                                               st["events_in"], st["events_out"], st["dropped"],
                                               st["malformed"] + st["rejected"] + st["oversize"],
                                               "on" if self.sim_on else "off"))

    async def _sweeper(self):
        while True:
            await asyncio.sleep(self.sweep_interval)
            now = time.time()
            for uid in [u for u, it in self.items.items() if it.expires <= now]:
                name = self.items[uid].d["callsign"] or uid
                self._remove(uid, "stale")
                self.log("stale   %s" % name)

    # ------------------------------------------------------------------ broker
    def _relay(self, raw: bytes, src: Client | None, sa: bool):
        data = raw + b"\n"
        n = 0
        for c in self.clients.values():
            if c is not src and not c.closed:
                before = c.dropped
                c.enqueue(data, sa)
                self.stats["dropped"] += c.dropped - before
                n += 1
        return n

    def _remove(self, uid, reason) -> bool:
        if self.items.pop(uid, None) is None:
            return False
        self._pub({"type": "remove", "uid": uid, "reason": reason})
        return True

    def ingest(self, raw: bytes, src: Client | None = None, origin: str = "server"):
        """Parse + route one event. Returns the parsed event or None. Never raises CotError."""
        try:
            ev = cot.parse_event(raw)
        except CotError as e:
            self.stats["malformed"] += 1
            self.log("bad     %s: %s" % (origin, str(e)[:120]))
            return None
        self.route(ev, raw, src, origin)
        return ev

    def route(self, ev: dict, raw: bytes, src: Client | None, origin: str):
        now = time.time()
        t, uid = ev["type"], ev["uid"]
        if src is not None:
            src.ev_in += 1
            self.stats["in"] += 1
            if not src.uid and t.startswith("a-"):
                # A client that named itself in a ping and then reports some other uid than its own
                # (TAK Lens pings as "<uid>-ping") speaks for many units, e.g. an exercise: keep the
                # ping name. Everyone else is named by its first position report, as before.
                feeder = src.callsign and src.ping_uid and src.ping_uid != uid + "-ping"
                src.uid = uid
                if not feeder:
                    src.callsign = ev["callsign"]
                self.log("ident   #%d %s is %s (%s)" % (src.id, src.addr, src.callsign or "?", uid))
                self._pub_clients()
        if t.startswith("t-x-c") or t.startswith("t-x-takp"):   # ping/pong, protocol negotiation:
            # connection-scoped, never relayed. (No t-x-takp-v is ever sent, so clients stay on XML.)
            if t == "t-x-c-t" and src is not None:
                self.stats["pings"] += 1
                if not src.uid and not src.callsign and ev.get("callsign"):
                    # a client with no position yet (TAK Lens before the goggles start) names itself in its ping
                    src.callsign, src.ping_uid = ev["callsign"], uid
                    self.log("ident   #%d %s is %s (ping)" % (src.id, src.addr, src.callsign), event=False)
                    self._pub_clients()
                src.enqueue(cot.build_pong(now) + b"\n", False)
            return
        if t == "t-x-d-d":
            hit = [u for u in ev["links"] if self._remove(u, "delete")]
            self._relay(raw, src, False)
            self.log("delete  %s by %s%s" % (", ".join(ev["links"]) or "?", origin,
                                             "" if hit else " (not cached)"))
            return
        if t == "b-a-o-can" or (ev["emergency"] and ev["emergency"]["cancel"]):
            keys = {uid, *ev["links"]}
            for it in list(self.items.values()):
                if it.d["type"].startswith("b-a-o") and (it.d["uid"] in keys or keys & set(it.links)):
                    self._remove(it.d["uid"], "cancel")
            self._relay(raw, src, False)
            self.log("ALERT cancelled: %s" % ((ev["emergency"] or {}).get("callsign") or uid))
            return
        if t.startswith("b-t-f"):                       # chat (and its receipts): never cached
            self._relay(raw, src, False)
            ch = ev["chat"]
            if t == "b-t-f" and ch and ch["text"]:
                self._next_chat += 1
                msg = {"id": self._next_chat, "time": now, "sender": ch["sender"] or "?",
                       "senderUid": ch["senderUid"], "room": ch["room"], "text": ch["text"],
                       "source": origin}
                self.chat.append(msg)
                self._pub({"type": "chat", "msg": msg})
                self.log("chat    <%s> %s" % (msg["sender"], ch["text"][:200]))
            return
        # everything else is cacheable: SA, markers, alerts, shapes ...
        # Lifetime is taken as (stale - time) from the event itself and counted from receipt,
        # so a sender whose clock is off does not get its events evicted early or never.
        if ev["stale"] is None:
            ttl = DEFAULT_TTL
        elif ev["time"] is not None:
            ttl = ev["stale"] - ev["time"]
        else:
            ttl = ev["stale"] - now
        sa = t.startswith("a-")
        kind = "unit" if sa else "alert" if t.startswith("b-a-") else \
            "spot" if t.startswith("b-m-p") else "other"
        is_new = uid not in self.items
        if is_new and len(self.items) >= MAX_ITEMS:
            ttl = 0
        if ttl > 0:
            d = {"uid": uid, "type": t, "kind": kind, "how": ev["how"], "callsign": ev["callsign"],
                 "lat": ev["lat"], "lon": ev["lon"], "hae": ev["hae"], "course": ev["course"],
                 "speed": ev["speed"], "remarks": ev["remarks"], "group": ev["group"],
                 "role": ev["role"], "time": ev["time"] if ev["time"] is not None else now,
                 "updated": now, "expires": now + ttl, "ttl": ttl, "source": origin,
                 "link": ev["links"][0] if ev["links"] else None,
                 "emergency": ev["emergency"], "echelon": ev["echelon"], "hq": ev["hq"],
                 "points": ev["points"]}
            self.items[uid] = Item(d, raw, ev["links"], now + ttl, sa)
            self._pub({"type": "upsert", "item": d})
        self._relay(raw, src, sa)
        if is_new and ttl > 0:
            if kind == "alert":
                em = ev["emergency"] or {}
                self.log("ALERT   %s from %s (%s)" % (em.get("type") or t, em.get("callsign")
                                                      or ev["callsign"] or uid, origin))
            else:
                self.log("new     %s %s [%s] from %s" % (ev["callsign"] or "-", uid, t, origin))

    # ------------------------------------------------------------------ CoT TCP clients
    async def _on_client(self, reader, writer):
        task = asyncio.current_task()
        self._tasks.add(task)
        peer = writer.get_extra_info("peername") or ("?", 0)
        if len(self.clients) >= MAX_CLIENTS:
            writer.close()
            self._tasks.discard(task)
            return
        self._next_client += 1
        c = Client(self._next_client, "%s:%s" % (peer[0], peer[1]), writer)
        sock = writer.get_extra_info("socket")
        if sock is not None:
            for lvl, opt in ((socket.SOL_SOCKET, socket.SO_KEEPALIVE), (socket.IPPROTO_TCP, socket.TCP_NODELAY)):
                try:
                    sock.setsockopt(lvl, opt, 1)
                except OSError:
                    pass
        self.clients[c.id] = c
        self.stats["connections"] += 1
        now = time.time()
        cached = [it for it in self.items.values() if it.expires > now]
        for it in cached:                               # late joiner: current picture first
            c.enqueue(it.raw + b"\n", it.sa)
        self.log("connect #%d %s (%d cached sent, %d clients)" % (c.id, c.addr, len(cached),
                                                                 len(self.clients)), event=False)
        self._pub_clients()
        wtask = self._spawn(self._client_writer(c))
        splitter = CotSplitter()
        reason = "closed"
        try:
            while not c.closed:
                data = await asyncio.wait_for(reader.read(65536), self.idle_timeout)
                if not data:
                    break
                self.stats["reads"] += 1
                for kind, raw in splitter.feed(data):
                    self._client_event(c, kind, raw)
        except asyncio.TimeoutError:
            reason = "idle > %ds" % self.idle_timeout
        except (ConnectionError, OSError) as e:
            reason = type(e).__name__
        except asyncio.CancelledError:
            reason = "shutdown"
        except Exception as e:                          # a bug: record it, keep serving others
            reason = "error"
            self._error("client #%d" % c.id, e)
        finally:
            c.kill()
            wtask.cancel()
            self.clients.pop(c.id, None)
            self._tasks.discard(task)
            self.log("disconn #%d %s %s (%s, in=%d out=%d)" % (
                c.id, c.addr, c.callsign or "-", reason, c.ev_in, c.ev_out), event=False)
            self._pub_clients()

    def _client_event(self, c: Client, kind: str, raw: bytes, depth=0):
        origin = "client:%d" % c.id
        if kind == "oversize":
            self.stats["oversize"] += 1
            self.log("bad     %s: event over %d KB dropped" % (origin, cot.MAX_EVENT_BYTES // 1024))
            return
        if kind == "dtd":
            self.stats["rejected"] += 1
            self.log("bad     %s: DOCTYPE/ENTITY rejected" % origin)
            return
        try:
            ev = cot.parse_event(raw)
        except CotError as e:
            self.stats["malformed"] += 1
            self.log("bad     %s: %s" % (origin, str(e)[:120]))
            # A junk "<event" may have swallowed a good event that followed it: try again
            # from the next "<event" inside the rejected chunk.
            m = cot._START_RE.search(raw, 1)
            if m and depth < 4:
                for k, r in CotSplitter().feed(raw[m.start():]):
                    self._client_event(c, k, r, depth + 1)
            return
        self.route(ev, raw, c, origin)

    async def _client_writer(self, c: Client):
        try:
            while not c.closed:
                if not c.queue:
                    c.wake.clear()
                    await c.wake.wait()
                    continue
                chunk, size = [], 0
                while c.queue and size < 65536:
                    chunk.append(c.queue.popleft()[0])
                    size += len(chunk[-1])
                c.writer.write(b"".join(chunk))
                c.ev_out += len(chunk)
                self.stats["out"] += len(chunk)
                await c.writer.drain()
        except (ConnectionError, OSError):
            pass
        finally:
            c.kill()

    # ------------------------------------------------------------------ server-made events
    def add_marker(self, lat, lon, kind, name="") -> dict:
        self._next_marker += 1
        uid = "%s-%d" % (cot.SERVER_UID, self._next_marker)
        name = name or "%s-%d" % (kind.upper(), self._next_marker)
        self.ingest(cot.build_marker(uid, kind, name, lat, lon))
        return self.items[uid].d

    def send_chat(self, text, callsign=cot.SERVER_CALLSIGN):
        self.ingest(cot.build_chat(cot.SERVER_UID, callsign, text))

    def delete(self, uid, origin="server") -> bool:
        had = uid in self.items
        self.ingest(cot.build_delete(uid), origin=origin)
        return had

    def clear_markers(self) -> int:
        uids = [u for u, it in self.items.items()
                if it.d["source"] == "server" and u.startswith(cot.SERVER_UID + "-")]
        for u in uids:
            self.delete(u)
        return len(uids)

    # ------------------------------------------------------------------ simulation
    @property
    def sim_on(self) -> bool:
        return self._sim_task is not None and not self._sim_task.done()

    def sim_start(self, center=None):
        if center is not None:
            if self.sim_on:
                self.sim_stop()
            self.center = (float(center[0]), float(center[1]))
        if not self.sim_on:
            self._sim_task = self._spawn(self._sim_run())
            self.log("sim     started at %.5f,%.5f" % self.center, event=False)
        self._pub({"type": "sim", "on": True, "center": list(self.center)})

    def sim_stop(self, send_deletes=True):
        was = self.sim_on
        if self._sim_task is not None:
            self._sim_task.cancel()
            self._sim_task = None
        if was and send_deletes:
            for u in SIM_UNITS:
                self.delete("TAKLENS-SIM-" + u[0], origin="sim")
            self.log("sim     stopped", event=False)
        if send_deletes:
            self._pub({"type": "sim", "on": False, "center": list(self.center)})

    async def _sim_run(self):
        lat0, lon0 = self.center
        mlat, mlon = 111320.0, 111320.0 * max(0.05, math.cos(math.radians(lat0)))
        rng = random.Random()
        units = [SimUnit(*u, rng=rng) for u in SIM_UNITS]
        loop = asyncio.get_running_loop()
        last = loop.time()
        next_chat = last + rng.uniform(*self.sim_chat_first)
        while True:
            now = loop.time()
            dt, last = min(5.0, now - last), now
            for u in units:
                e, n = u.step(dt)
                lat, lon = lat0 + n / mlat, lon0 + e / mlon
                u.ll = (lat, lon)
                self.ingest(cot.build_sa("TAKLENS-SIM-" + u.name, u.type, u.name, lat, lon,
                                         u.course, u.speed, stale_s=20.0, hae=u.hae,
                                         group=u.group, role=u.role, remarks="Simulated unit"),
                            origin="sim")
            if now >= next_chat:
                next_chat = now + rng.uniform(*self.sim_chat_every)
                a = units[0]
                self.ingest(cot.build_chat("TAKLENS-SIM-" + a.name, a.name, rng.choice(SIM_CHAT),
                                           a.ll[0], a.ll[1]), origin="sim")
            await asyncio.sleep(max(0.05, 1.0 - (loop.time() - now)))

    # ------------------------------------------------------------------ HTTP
    async def _on_http(self, reader, writer):
        task = asyncio.current_task()
        self._tasks.add(task)
        try:
            await self._http(reader, writer)
        except (ConnectionError, OSError, asyncio.IncompleteReadError, asyncio.TimeoutError):
            pass
        except asyncio.CancelledError:
            pass
        except Exception as e:
            self._error("http", e)
        finally:
            self._tasks.discard(task)
            try:
                writer.close()
            except Exception:
                pass

    async def _send(self, writer, status, body=b"", ctype="application/json", head_only=False):
        reason = {200: "OK", 204: "No Content", 400: "Bad Request", 403: "Forbidden",
                  404: "Not Found", 405: "Method Not Allowed", 411: "Length Required",
                  413: "Payload Too Large", 431: "Request Header Fields Too Large",
                  500: "Internal Server Error", 501: "Not Implemented"}.get(status, "OK")
        hdr = ("HTTP/1.1 %d %s\r\nContent-Type: %s\r\nContent-Length: %d\r\n"
               "Cache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n"
               "Connection: close\r\n\r\n" % (status, reason, ctype, len(body)))
        writer.write(hdr.encode("ascii") + (b"" if head_only else body))
        await writer.drain()

    async def _json(self, writer, status, obj):
        await self._send(writer, status, json.dumps(obj, separators=(",", ":")).encode("ascii"))

    async def _err(self, writer, status, msg):
        await self._json(writer, status, {"ok": False, "error": msg})

    async def _http(self, reader, writer):
        try:
            head = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), 15)
        except asyncio.LimitOverrunError:
            return await self._err(writer, 431, "request headers too large")
        lines = head.decode("latin-1").split("\r\n")
        parts = lines[0].split(" ")
        if len(parts) != 3 or not parts[2].startswith("HTTP/1."):
            return await self._err(writer, 400, "bad request line")
        method, path = parts[0].upper(), parts[1].split("?", 1)[0]
        hdrs = {}
        for ln in lines[1:]:
            k, sep, v = ln.partition(":")
            if sep:
                hdrs[k.strip().lower()] = v.strip()
        if method in ("GET", "HEAD"):
            head_only = method == "HEAD"
            if path in ("/", "/index.html"):
                try:
                    with open(os.path.join(WEB_DIR, "index.html"), "rb") as f:
                        body = f.read()
                except OSError:
                    return await self._err(writer, 500, "web/index.html is missing")
                return await self._send(writer, 200, body, "text/html; charset=utf-8", head_only)
            if path == "/api/state":
                body = json.dumps(self.snapshot(), separators=(",", ":")).encode("ascii")
                return await self._send(writer, 200, body, head_only=head_only)
            if path == "/events" and not head_only:
                return await self._sse(reader, writer)
            if path == "/favicon.ico":
                return await self._send(writer, 204, b"", "image/x-icon")
            return await self._err(writer, 404, "not found")
        if method != "POST":
            return await self._err(writer, 405, "method not allowed")
        # A browser page from another origin must not be able to drive the API.
        origin = hdrs.get("origin")
        if origin and urlsplit(origin).netloc.lower() != hdrs.get("host", "").lower():
            return await self._err(writer, 403, "cross-origin request refused")
        if "transfer-encoding" in hdrs:
            return await self._err(writer, 501, "chunked bodies are not supported")
        try:
            n = int(hdrs["content-length"])
            if n < 0:
                raise ValueError
        except KeyError:
            return await self._err(writer, 411, "Content-Length required")
        except ValueError:
            return await self._err(writer, 400, "bad Content-Length")
        if n > MAX_BODY:
            await self._err(writer, 413, "body larger than %d bytes" % MAX_BODY)
            try:                                        # let the sender finish, then close
                left = min(n, 4 << 20)
                while left > 0:
                    chunk = await asyncio.wait_for(reader.read(min(65536, left)), 2)
                    if not chunk:
                        break
                    left -= len(chunk)
            except (asyncio.TimeoutError, ConnectionError, OSError):
                pass
            return
        raw = await asyncio.wait_for(reader.readexactly(n), 15) if n else b""
        try:
            body = json.loads(raw.decode("utf-8")) if raw.strip() else {}
        except (ValueError, UnicodeDecodeError) as e:
            return await self._err(writer, 400, "invalid JSON: %s" % e)
        if not isinstance(body, dict):
            return await self._err(writer, 400, "JSON body must be an object")
        handler = {"/api/marker": self._api_marker, "/api/chat": self._api_chat,
                   "/api/delete": self._api_delete, "/api/sim": self._api_sim,
                   "/api/clear": self._api_clear}.get(path)
        if handler is None:
            return await self._err(writer, 404, "not found")
        try:
            result = handler(body)
        except ApiError as e:
            return await self._err(writer, 400, str(e))
        result["ok"] = True
        await self._json(writer, 200, result)

    async def _sse(self, reader, writer):
        q: asyncio.Queue = asyncio.Queue(maxsize=4000)
        writer.write(b"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\n"
                     b"Cache-Control: no-store\r\nX-Accel-Buffering: no\r\nConnection: close\r\n\r\n"
                     b"retry: 2000\n\n")
        # Subscribe and snapshot in one step (no await in between) so no delta is lost.
        self.subs.add(q)
        writer.write(b"data: " + json.dumps(self.snapshot(), separators=(",", ":")).encode("ascii")
                     + b"\n\n")
        eof = asyncio.ensure_future(reader.read(1))     # resolves when the browser goes away
        get = None
        loop = asyncio.get_running_loop()
        next_hb = loop.time() + self.heartbeat
        try:
            await writer.drain()
            while q in self.subs:
                if get is None:
                    get = asyncio.ensure_future(q.get())
                done, _ = await asyncio.wait({get, eof}, timeout=max(0.0, next_hb - loop.time()),
                                             return_when=asyncio.FIRST_COMPLETED)
                if eof in done:
                    break
                buf = []
                if get in done:
                    data, get = get.result(), None
                    while data is not None:             # None = closed by the server
                        buf.append(data)
                        data = None if q.empty() else q.get_nowait()
                if loop.time() >= next_hb:              # comment heartbeat every 10 s
                    next_hb = loop.time() + self.heartbeat
                    buf.append(b": hb\n\n")
                if buf:
                    writer.write(b"".join(buf))
                    await writer.drain()
        finally:
            self.subs.discard(q)
            for f in (eof, get):
                if f is not None:
                    f.cancel()

    # ------------------------------------------------------------------ API handlers
    def _api_marker(self, b):
        lat, lon = _coord(b, "lat", 90), _coord(b, "lon", 180)
        kind = b.get("kind")
        if kind not in cot.MARKER_TYPES:
            raise ApiError("kind must be one of: " + ", ".join(cot.MARKER_TYPES))
        name = b.get("name", "")
        if name is None:
            name = ""
        if not isinstance(name, str):
            raise ApiError("name must be a string")
        name = "".join(ch for ch in name if ch.isprintable()).strip()[:64]
        item = self.add_marker(lat, lon, kind, name)
        return {"uid": item["uid"], "item": item}

    def _api_chat(self, b):
        text = b.get("text")
        if not isinstance(text, str) or not text.strip():
            raise ApiError("text is required")
        cs = b.get("callsign") or cot.SERVER_CALLSIGN
        if not isinstance(cs, str):
            raise ApiError("callsign must be a string")
        cs = "".join(ch for ch in cs if ch.isprintable()).strip()[:64] or cot.SERVER_CALLSIGN
        text = "".join(ch for ch in text if ch.isprintable() or ch == "\n").strip()[:2000]
        if not text:
            raise ApiError("text is required")
        self.send_chat(text, cs)
        return {"callsign": cs}

    def _api_delete(self, b):
        uid = b.get("uid")
        if not isinstance(uid, str) or not uid or len(uid) > 512:
            raise ApiError("uid is required")
        return {"uid": uid, "removed": self.delete(uid, origin="web")}

    def _api_sim(self, b):
        on = b.get("on")
        if not isinstance(on, bool):
            raise ApiError("on must be true or false")
        center = None
        if "lat" in b or "lon" in b:
            center = (_coord(b, "lat", 90), _coord(b, "lon", 180))
        if on:
            self.sim_start(center)
        else:
            if center is not None:
                self.center = center
            self.sim_stop()
        return {"sim": self.sim_on, "center": list(self.center)}

    def _api_clear(self, b):
        return {"removed": self.clear_markers()}


class ApiError(ValueError):
    pass


def _coord(b, key, lim):
    v = b.get(key)
    if isinstance(v, bool) or not isinstance(v, (int, float)) or v != v or abs(v) > lim:
        raise ApiError("%s must be a number between %d and %d" % (key, -lim, lim))
    return float(v)


# ---------------------------------------------------------------------- simulated units
# name, CoT type, mover, speed m/s, shape (metres east/north of the centre), hae, group, role
SIM_UNITS = [
    ("ALPHA-1", "a-f-G-U-C", "path", 1.4,
     [(-420, 180), (-150, 230), (-90, 520), (-380, 560), (-520, 380)], None, "Cyan", "Team Lead"),
    ("BRAVO-2", "a-f-G-U-C", "path", 1.3,
     [(260, -140), (480, -160), (520, -420), (330, -520), (210, -330)], None, "Cyan", "Team Member"),
    ("HAWK-3", "a-f-A-M-H", "orbit", 34.0, (60, 40, 900), 420.0, None, None),
    ("BANDIT-1", "a-h-G-E-V", "path", 11.5,
     [(-1100, -600), (-1100, 480), (-200, 480), (-200, -120), (700, -120), (700, -900),
      (-300, -900), (-300, -600)], None, None, None),
    ("CIVILIAN", "a-n-G", "path", 1.1,
     [(90, 60), (240, 80), (250, 210), (120, 260), (40, 170)], None, None, None),
    ("UNK-7", "a-u-G", "eight", 3.2, (-620, -420, 330, 190), None, None, None),
]
SIM_CHAT = [
    "ALPHA-1 at checkpoint two, all quiet.",
    "Eyes on BANDIT-1, vehicle moving along the south road.",
    "HAWK-3, confirm you have visual on the vehicle.",
    "Moving to the next waypoint.",
    "Radio check, how copy?",
    "CIVILIAN on foot near the centre, no threat.",
    "UNK-7 still unidentified, keeping distance.",
    "BRAVO-2, hold your position until we link up.",
    "Patrol loop complete, starting another lap.",
    "Requesting a drone pass over the north block.",
]


class SimUnit:
    def __init__(self, name, typ, mover, speed, shape, hae, group, role, rng):
        self.name, self.type, self.mover, self.v, self.shape = name, typ, mover, speed, shape
        self.hae, self.group, self.role, self.rng = hae, group, role or "Team Member", rng
        self.course, self.speed, self.ll = 0.0, 0.0, (0.0, 0.0)
        self.seg, self.s, self.dwell = (rng.randrange(len(shape)) if mover == "path" else 0), 0.0, 0.0
        self.t = rng.uniform(0, 600)
        self.pos = self._at()

    def _at(self):
        if self.mover == "orbit":
            cx, cy, r = self.shape
            a = self.t * self.v / r                         # clockwise seen from above
            return cx + r * math.sin(a), cy + r * math.cos(a)
        if self.mover == "eight":
            cx, cy, ax, ay = self.shape
            a = self.t * self.v / (2.2 * ax)
            return cx + ax * math.sin(a), cy + ay * math.sin(2 * a)
        p, q = self.shape[self.seg], self.shape[(self.seg + 1) % len(self.shape)]
        L = math.hypot(q[0] - p[0], q[1] - p[1]) or 1.0
        f = self.s / L
        return p[0] + (q[0] - p[0]) * f, p[1] + (q[1] - p[1]) * f

    def step(self, dt):
        if self.mover == "path":
            if self.dwell > 0:                              # paused at a corner
                self.dwell -= dt
                dt = 0.0
            else:
                v = self.v * (0.85 + 0.3 * self.rng.random())
                self.s += v * dt
                p, q = self.shape[self.seg], self.shape[(self.seg + 1) % len(self.shape)]
                L = math.hypot(q[0] - p[0], q[1] - p[1])
                if self.s >= L:                             # corner: carry on, or pause there
                    self.seg = (self.seg + 1) % len(self.shape)
                    self.s = min(self.s - L, 0.5 * L)
                    if self.v < 3 and self.rng.random() < 0.5:
                        self.s, self.dwell = 0.0, self.rng.uniform(3, 9)
        else:
            self.t += dt
        new = self._at()
        dx, dy = new[0] - self.pos[0], new[1] - self.pos[1]
        dist = math.hypot(dx, dy)
        if dt > 0 and dist > 0.05:
            self.course = math.degrees(math.atan2(dx, dy)) % 360.0
            self.speed = dist / dt
        else:
            self.speed = 0.0
        self.pos = new
        return new


# ---------------------------------------------------------------------- CLI
def lan_ipv4() -> list:
    ips = set()
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ips.add(info[4][0])
    except OSError:
        pass
    return sorted(ip for ip in ips if not ip.startswith("127."))


def parse_center(s: str):
    try:
        a, b = s.split(",")
        lat, lon = float(a), float(b)
        if not (-90 <= lat <= 90 and -180 <= lon <= 180):
            raise ValueError
    except ValueError:
        raise argparse.ArgumentTypeError("expected LAT,LON, e.g. 35.7796,-78.6382")
    return lat, lon


async def amain(args) -> int:
    srv = TakServer(args.cot_port, args.web_port, args.bind, args.center, args.quiet)
    try:
        await srv.start()
    except OSError as e:
        print("cannot listen on %s (CoT %d / web %d): %s" % (args.bind, args.cot_port,
                                                              args.web_port, e), flush=True)
        return 2
    shown = "127.0.0.1" if args.bind in ("0.0.0.0", "::") else args.bind
    print("TAK Lens server %s   (Ctrl+C to stop)" % VERSION)
    print("  CoT TCP  %s:%d   plain TCP streaming, e.g. ATAK 'TCP' server entry" % (args.bind, srv.cot_port))
    print("  Web map  http://%s:%d/" % (shown, srv.web_port))
    if args.bind in ("0.0.0.0", "::"):
        for ip in lan_ipv4():
            print("  LAN      http://%s:%d/   CoT %s:%d:tcp" % (ip, srv.web_port, ip, srv.cot_port))
    print("  Sim      %s, centre %.5f,%.5f" % ("on" if args.sim else "off", *srv.center), flush=True)
    if args.sim:
        srv.sim_start()
    try:
        await asyncio.Event().wait()
    finally:
        await srv.stop()
    return 0


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description="TAK Lens CoT server with a live web map")
    ap.add_argument("--cot-port", type=int, default=8088, help="CoT TCP streaming port (8088)")
    ap.add_argument("--web-port", type=int, default=8098, help="web map / API port (8098)")
    ap.add_argument("--bind", default="0.0.0.0", help="address to bind both ports to (0.0.0.0)")
    ap.add_argument("--sim", action="store_true", help="start with six simulated units")
    ap.add_argument("--center", type=parse_center, default=DEFAULT_CENTER, metavar="LAT,LON",
                    help="simulation / initial map centre (35.7796,-78.6382)")
    ap.add_argument("--quiet", action="store_true", help="no per-event console lines")
    args = ap.parse_args(argv)
    try:
        sys.stdout.reconfigure(errors="replace")
    except Exception:
        pass
    try:
        rc = asyncio.run(amain(args))
    except KeyboardInterrupt:
        rc = 0
    print("TAK Lens server stopped.", flush=True)
    return rc


if __name__ == "__main__":
    sys.exit(main())
