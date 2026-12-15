package dev.g3view.taklens;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * What TAK Lens knows and what it passes on. Events from the TAK server become contacts; contacts go to the goggles
 * as "tak c" lines (tak.c), moved ones again and all of them when the HUD starts; what the pilot does in the goggles
 * (marks, quick chat, the beacon) comes back in status.txt and goes to the server as CoT; the drone's position is
 * reported every 2 s. No Android classes and no clocks of its own (the caller passes the time), so the PC tests run it.
 * Every method is called with the engine locked (they are synchronized).
 */
final class Engine {
    interface Out {
        void feed(String line);   // a command for the goggles (tak.c), at most 127 bytes
        boolean send(String xml); // an event for the server; false when not connected
        void log(String s);
    }

    static final int ON_GOGGLES = 48;      // tak.c holds 64; ours and a margin stay free
    static final int MAX_CONTACTS = 400;
    static final long DRONE_EVERY_MS = 2000;

    static final class Contact {
        String uid, id, callsign = "", type = "";
        char aff, dim;
        char ech, fn;             // echelon (A team .. F battalion) and function (Cot.function), 0 when not known
        boolean hq;
        double lat, lon, course = -1, speed;
        long heardMs, ttlMs;      // ttlMs 0: no expiry
        boolean mine;             // made in our goggles or on this app's map
        boolean inGoggles;        // tak.c already has it (made there)
        boolean fed;              // sent to the goggles in this HUD run
        String fedKey = "";
        double fedLat, fedLon;
        long fedMs;
        double dist = -1;         // m from the drone, -1 unknown
    }

    static final class Chat { long ms; String from, text; boolean ours; }

    /** A drawn line (the front line, a phase line). The goggles take it in pieces of four points. */
    static final class Shape {
        String uid, id, name = "";
        List<double[]> pts = new ArrayList<>();
        long heardMs, ttlMs, fedMs;
        boolean fed;
        int fedPieces;
        String key = "";
        char kind = 'o';
    }

    /** A line's kind from its name: f front line, r a gun's fire line, w wire or obstacle, p perimeter or position, o other. */
    static char lineKind(String name) {
        String n = name == null ? "" : name.toUpperCase(Locale.US);
        if (n.contains("FLOT") || n.contains("FRONT") || n.contains("FEBA")) return 'f';
        if (n.contains("FPL") || n.contains("PDF")) return 'r';
        if (n.contains("WIRE") || n.contains("OBST")) return 'w';
        if (n.contains("PERIM") || n.contains("BERM") || n.contains("TRENCH") || n.matches("(.*\\W)?BP(\\W.*)?")) return 'p';
        return 'o';
    }

    final Map<String, Shape> shapes = new LinkedHashMap<>();
    private int nextShape = 1;

    final Map<String, Contact> contacts = new LinkedHashMap<>();
    final List<Chat> chat = new ArrayList<>();
    final List<double[]> trail = new ArrayList<>(); // the drone's path: lat, lon
    private final Out out;
    final String uid;
    String callsign = "G3-DRONE";
    boolean shareDrone = true;

    // the drone, from the goggles
    boolean droneOk;
    double dLat, dLon, dUp, dVn, dVe, dVd, dHdg;
    long droneMs;
    boolean sos;

    private int link, fedLink = -1;
    private String fedMe = "";
    private boolean wasRunning;
    private int lastSeq = -1, nextId = 1, nextMark = 1;
    private double lastRecT = -1;
    private long lastDroneSa, lastSosSa;

    Engine(String uid, Out out) { this.uid = uid; this.out = out; }

    // ---------------------------------------------------------------- from the server

    synchronized void onLink(int state) { link = state; }

    synchronized void onCot(Cot.Event e, long now) {
        if (e.uid.equals(uid) || e.uid.startsWith(uid + ".") || e.uid.startsWith(uid + "-")) {
            return; // our own, echoed
        }
        if (e.type.equals("t-x-d-d")) { remove(e.linkUid, false); removeShape(e.linkUid); return; }
        if (e.type.startsWith("u-d-")) { // a drawing
            long life = e.stale - e.time;
            if (e.points.size() < 2 || (e.stale > 0 && e.time > 0 && life <= 0)) return;
            Shape s = shapes.get(e.uid);
            if (s == null) {
                if (shapes.size() >= 16) return;
                s = new Shape();
                s.uid = e.uid;
                s.id = "l" + Integer.toString(nextShape++, 36);
                shapes.put(e.uid, s);
                out.log("new line: " + label(e));
            }
            s.name = label(e);
            if (s.kind != lineKind(s.name)) { s.kind = lineKind(s.name); s.fed = false; }
            s.pts = new ArrayList<>(e.points);
            s.heardMs = now;
            s.ttlMs = life <= 0 || life > 86400000L ? 0 : Math.max(15000, life);
            StringBuilder k = new StringBuilder();
            for (double[] p : s.pts) k.append(Math.round(p[0] * 1e6)).append(',').append(Math.round(p[1] * 1e6)).append(';');
            s.key = k.toString();
            return;
        }
        if (e.type.equals("b-a-o-can")) { remove(e.uid, false); return; }
        if (e.chat || e.type.startsWith("b-t-f")) {
            String from = e.chatFrom.isEmpty() ? "?" : e.chatFrom;
            addChat(now, from, e.remarks, false);
            out.feed(clip("tak chat " + from + ": " + e.remarks.replace('\n', ' ').replace('\r', ' '), 120));
            return;
        }
        char aff = Cot.affiliation(e.type);
        if (aff == 0 || !e.hasPoint()) return; // tasking, drawings, routes, things with no place
        long life = e.stale - e.time;          // on the sender's own clock, so a wrong clock here does not matter
        if (e.stale > 0 && e.time > 0 && life <= 0) return;
        Contact c = contacts.get(e.uid);
        if (c == null) {
            if (contacts.size() >= MAX_CONTACTS) return;
            c = new Contact();
            c.uid = e.uid;
            c.id = "c" + Integer.toString(nextId++, 36);
            contacts.put(e.uid, c);
            out.log("new contact: " + label(e) + " (" + e.type + ")");
        }
        c.callsign = label(e);
        c.type = e.type;
        c.aff = aff;
        c.dim = Cot.dimension(e.type);
        c.ech = c.dim == 'A' ? 0 : e.echelon;
        c.fn = Cot.function(e.type);
        c.hq = e.hq && c.dim != 'A';
        c.lat = e.lat;
        c.lon = e.lon;
        c.course = Double.isNaN(e.course) ? -1 : e.course;
        c.speed = Double.isNaN(e.speed) ? 0 : e.speed;
        c.heardMs = now;
        c.ttlMs = life <= 0 || life > 86400000L ? 0 : Math.max(15000, life);
    }

    private static String label(Cot.Event e) {
        if (!e.callsign.isEmpty()) return e.callsign;
        if (!e.remarks.isEmpty()) return e.remarks;
        return e.uid.length() > 8 ? e.uid.substring(e.uid.length() - 8) : e.uid;
    }

    /** Remove a contact; ours also from the server. A delete that names one of our goggles marks reaches tak.c too. */
    synchronized void remove(String target, boolean tellServer) {
        Contact c = contacts.remove(target);
        if (c == null) return;
        if (c.fed || c.inGoggles) out.feed("tak rm " + c.id);
        if (tellServer) out.send(Cot.delete(c.uid, System.currentTimeMillis()));
        out.log("removed: " + c.callsign);
    }

    private void removeShape(String uid) {
        Shape s = shapes.remove(uid);
        if (s == null) return;
        for (int i = 0; i < s.fedPieces; i++) out.feed("tak rm " + s.id + (char) ('a' + i));
        out.log("removed line: " + s.name);
    }

    /** The line's pieces as "tak ln" commands: four points each, a piece starting on the last point of the one before. */
    private void feedShape(Shape s, long now) {
        int piece = 0;
        long left = s.ttlMs == 0 ? 0 : Math.max(1, (s.heardMs + s.ttlMs - now + 999) / 1000);
        for (int i = 0; i + 1 < s.pts.size() && piece < 20; i += 3, piece++) {
            StringBuilder b = new StringBuilder("tak ln ").append(s.id).append((char) ('a' + piece)).append(' ').append(s.kind).append(' ').append(left);
            for (int k = i; k < Math.min(i + 4, s.pts.size()); k++)
                b.append(String.format(Locale.US, " %.6f %.6f", s.pts.get(k)[0], s.pts.get(k)[1]));
            out.feed(b.toString());
        }
        for (int i = piece; i < s.fedPieces; i++) out.feed("tak rm " + s.id + (char) ('a' + i));
        s.fedPieces = piece;
        s.fed = true;
        s.fedMs = now;
    }

    private void addChat(long now, String from, String text, boolean ours) {
        Chat m = new Chat();
        m.ms = now; m.from = from; m.text = text; m.ours = ours;
        chat.add(m);
        while (chat.size() > 100) chat.remove(0);
    }

    // ---------------------------------------------------------------- from this app's screen

    synchronized void sendChat(String text, long now) {
        text = text.trim();
        if (text.isEmpty()) return;
        boolean ok = out.send(Cot.chat(uid, callsign, text, droneOk ? dLat : Double.NaN, droneOk ? dLon : Double.NaN, now));
        addChat(now, callsign, ok ? text : text + "  (not sent: no server)", true);
        out.feed(clip("tak chat " + callsign + ": " + text, 120)); // the pilot sees what the handheld said
    }

    /** A marker dropped on the app's map: to the server, and into the goggles like any other contact. */
    synchronized void mapMark(char aff, double lat, double lon, long now) {
        int n = nextMark++;
        Contact c = new Contact();
        c.uid = uid + ".t" + n;
        c.id = "t" + n;
        c.aff = aff;
        c.dim = 'G';
        c.type = typeOf(aff);
        c.callsign = (aff == 'h' ? "HOSTILE T" : aff == 'f' ? "FRIEND T" : "MARK T") + n;
        c.lat = lat; c.lon = lon; c.heardMs = now; c.mine = true;
        contacts.put(c.uid, c);
        out.send(Cot.sa(c.uid, c.type, "h-g-i-g-o", c.callsign, lat, lon, -1, 0, "Marked on the TAK Lens map", now, 3600000));
    }

    private static String typeOf(char aff) {
        return aff == 'h' ? "a-h-G" : aff == 'f' ? "a-f-G" : aff == 'n' ? "a-n-G" : aff == 'u' ? "a-u-G" : "b-m-p-s-m";
    }

    // ---------------------------------------------------------------- from the goggles (status.txt)

    synchronized void onStatus(String status, long now) {
        double recT = -1;
        List<String[]> outs = new ArrayList<>();
        for (String line : status.split("\n")) {
            if (!line.startsWith("X tak ")) continue;
            String[] p = line.trim().split(" ", 6);
            try {
                if (p[2].equals("at")) {
                    String[] v = line.trim().split(" ");
                    dLat = Double.parseDouble(v[3]); dLon = Double.parseDouble(v[4]); dUp = Double.parseDouble(v[5]);
                    dVn = Double.parseDouble(v[6]); dVe = Double.parseDouble(v[7]); dVd = Double.parseDouble(v[8]);
                    dHdg = Double.parseDouble(v[9]);
                    droneOk = true;
                    droneMs = now;
                    if (trail.isEmpty() || metres(trail.get(trail.size() - 1)[0], trail.get(trail.size() - 1)[1], dLat, dLon) > 3) {
                        trail.add(new double[]{dLat, dLon});
                        if (trail.size() > 600) trail.remove(0);
                    }
                } else if (p[2].equals("st")) {
                    String[] v = line.trim().split(" ");
                    sos = v[5].equals("1");
                    recT = Double.parseDouble(v[6]);
                } else if (p[2].equals("out") && p.length >= 6) {
                    outs.add(p); // X tak out <seq> <t> <kind ...>
                }
            } catch (RuntimeException ignored) { } // a cut line: the next status has it whole
        }
        if (recT < 0) return;
        if (lastRecT >= 0 && recT < lastRecT - 2) newRun(now); // the HUD was restarted: its marks are gone, seq starts over
        boolean first = lastSeq < 0;
        lastRecT = recT;
        int top = Math.max(lastSeq, 0);
        for (String[] p : outs) {
            int seq;
            double t;
            try { seq = Integer.parseInt(p[3]); t = Double.parseDouble(p[4]); } catch (NumberFormatException e) { continue; }
            if (seq <= lastSeq) continue;
            top = Math.max(top, seq);
            if (first && recT - t > 20) continue; // the app started late: old news stays old
            fromGoggles(p[5], now);
        }
        lastSeq = top;
    }

    private void newRun(long now) {
        lastSeq = 0;
        for (Contact c : new ArrayList<>(contacts.values()))
            if (c.inGoggles) { contacts.remove(c.uid); out.send(Cot.delete(c.uid, now)); }
    }

    private void fromGoggles(String what, long now) {
        String[] w = what.split(" ", 6);
        try {
            if (w[0].equals("mark") && w.length >= 5) { // mark <id> <aff> <lat> <lon> <label>
                Contact c = new Contact();
                c.id = w[1];
                c.uid = uid + "." + w[1];
                c.aff = w[2].charAt(0);
                c.dim = 'G';
                c.type = typeOf(c.aff);
                c.lat = Double.parseDouble(w[3]); c.lon = Double.parseDouble(w[4]);
                c.callsign = w.length > 5 ? w[5] : "MARK";
                c.heardMs = now; c.mine = true; c.inGoggles = true;
                contacts.put(c.uid, c);
                boolean ok = out.send(Cot.sa(c.uid, c.type, "h-g-i-g-o", c.callsign, c.lat, c.lon, -1, 0,
                        "Marked from the goggles by " + callsign, now, 3600000));
                out.log("goggles mark: " + c.callsign + (ok ? "" : " (no server: kept here only)"));
            } else if (w[0].equals("del") && w.length >= 2) {
                Contact c = contacts.remove(uid + "." + w[1]);
                if (c != null) { out.send(Cot.delete(c.uid, now)); out.log("goggles removed: " + c.callsign); }
            } else if (w[0].equals("chat")) {
                String text = what.substring(5).trim();
                boolean ok = out.send(Cot.chat(uid, callsign, text, droneOk ? dLat : Double.NaN, droneOk ? dLon : Double.NaN, now));
                addChat(now, callsign, ok ? text : text + "  (not sent: no server)", true);
            } else if (w[0].equals("sos") && w.length >= 2) {
                boolean on = w[1].equals("1");
                out.send(Cot.alert(uid, callsign, on, droneOk ? dLat : Double.NaN, droneOk ? dLon : Double.NaN, now));
                lastSosSa = now;
                out.log(on ? "EMERGENCY BEACON ON (from the goggles)" : "emergency beacon off");
            }
        } catch (RuntimeException e) {
            out.log("goggles line not understood: " + what);
        }
    }

    // ---------------------------------------------------------------- twice a second

    synchronized void tick(long now, boolean hudRunning) {
        if (droneOk && now - droneMs > 4000) droneOk = false;
        for (Contact c : new ArrayList<>(contacts.values())) { // expiry
            if (c.ttlMs > 0 && now - c.heardMs > c.ttlMs) {
                contacts.remove(c.uid);
                if (c.fed) out.feed("tak rm " + c.id);
            } else c.dist = droneOk ? metres(dLat, dLon, c.lat, c.lon) : -1;
        }
        if (droneOk && shareDrone && link == 2 && now - lastDroneSa >= DRONE_EVERY_MS) {
            double sp = Math.hypot(dVn, dVe), crs = sp > 0.7 ? (Math.toDegrees(Math.atan2(dVe, dVn)) + 360) % 360 : dHdg;
            out.send(Cot.sa(uid, "a-f-A-M-H-Q", "m-g", callsign, dLat, dLon, crs, sp,
                    String.format(Locale.US, "TAK Lens: DJI drone, %.0f m above take-off", dUp), now, 15000));
            lastDroneSa = now;
        }
        if (sos && link == 2 && now - lastSosSa > 60000) { // the alert again each minute while the beacon is on
            out.send(Cot.alert(uid, callsign, true, droneOk ? dLat : Double.NaN, droneOk ? dLon : Double.NaN, now));
            lastSosSa = now;
        }
        for (Shape s : new ArrayList<>(shapes.values()))
            if (s.ttlMs > 0 && now - s.heardMs > s.ttlMs) removeShape(s.uid);
        if (!hudRunning) {
            for (Shape s : shapes.values()) { s.fed = false; s.fedPieces = 0; }
            if (wasRunning) for (Contact c : contacts.values()) c.fed = false;
            wasRunning = false;
            fedLink = -1;
            fedMe = "";
            return;
        }
        if (!wasRunning) { // the HUD just came up: everything again
            for (Shape s : shapes.values()) s.fed = false;
            for (Contact c : contacts.values()) c.fed = false;
            fedLink = -1;
            fedMe = "";
            wasRunning = true;
        }
        if (!fedMe.equals(callsign)) { out.feed(clip("tak me " + callsign, 40)); fedMe = callsign; }
        if (fedLink != link) { out.feed("tak link " + link); fedLink = link; }
        for (Shape s : shapes.values()) {
            long every = s.ttlMs == 0 ? 20000 : Math.max(5000, Math.min(20000, s.ttlMs / 3));
            if (!s.fed || now - s.fedMs >= every) feedShape(s, now);
        }
        // the goggles get the ON_GOGGLES that matter most: alerts, then the nearest to the drone
        List<Contact> pick = new ArrayList<>();
        for (Contact c : contacts.values()) if (!c.inGoggles) pick.add(c);
        pick.sort((a, b) -> {
            if ((a.aff == 'a') != (b.aff == 'a')) return a.aff == 'a' ? -1 : 1;
            return Double.compare(a.dist < 0 ? 1e12 : a.dist, b.dist < 0 ? 1e12 : b.dist);
        });
        int budget = 40;
        for (int i = 0; i < pick.size(); i++) {
            Contact c = pick.get(i);
            if (i >= ON_GOGGLES) {
                if (c.fed) { out.feed("tak rm " + c.id); c.fed = false; }
                continue;
            }
            long left = c.ttlMs == 0 ? 0 : Math.max(1, (c.heardMs + c.ttlMs - now + 999) / 1000);
            String kind = c.aff + "" + c.dim;
            if (c.ech != 0 || c.fn != 0 || c.hq) kind += (c.ech != 0 ? c.ech : '-') + "" + (c.fn != 0 ? c.fn : '-') + (c.hq ? "H" : "");
            String key = kind + "|" + c.callsign;
            long every = c.ttlMs == 0 ? 20000 : Math.max(5000, Math.min(20000, c.ttlMs / 3));
            boolean due = !c.fed || !key.equals(c.fedKey) || metres(c.fedLat, c.fedLon, c.lat, c.lon) > 2 || now - c.fedMs >= every;
            if (!due || budget-- <= 0) continue;
            out.feed(clip(String.format(Locale.US, "tak c %s %s %.6f %.6f %d %.0f %.1f %s", c.id, kind, c.lat, c.lon, left,
                    c.course, c.speed, ascii(c.callsign)), 127));
            c.fed = true; c.fedKey = key; c.fedLat = c.lat; c.fedLon = c.lon; c.fedMs = now;
        }
    }

    /** Lines to the goggles were lost (the USB link dropped): send everything again. */
    synchronized void refeed() {
        for (Shape s : shapes.values()) s.fed = false;
        for (Contact c : contacts.values()) c.fed = false;
        fedLink = -1;
        fedMe = "";
    }

    // ---------------------------------------------------------------- what a contact is, in words (the app's screen)

    private static final String ECH = "ABCDEFGHIJKLMN";
    private static final String[] ECH_WORD = {"team", "squad", "section", "platoon", "company", "battalion", "regiment", "brigade",
            "division", "corps", "army", "army group", "region", "command"};
    private static final String[] ECH_ABBR = {"TM", "SQD", "SECT", "PLT", "CO", "BN", "REGT", "BDE", "DIV", "CORPS", "ARMY", "AG", "REG", "CMD"};

    /** 1 team .. 6 battalion .. 14; 0 when the size is not known. */
    static int echRank(char ech) { int i = ech == 0 ? -1 : ECH.indexOf(ech); return i + 1; }

    static String affWord(char aff) {
        switch (aff) {
            case 'f': return "Friendly";
            case 'h': return "Hostile";
            case 'n': return "Neutral";
            case 'u': return "Unknown";
            case 'a': return "Alert";
            default: return "Marker";
        }
    }

    /** "Friendly infantry company, headquarters", "Hostile air track (drone)", "Spot marker", ... */
    static String kindWords(Contact c) {
        if (c.aff == 'a') return "Emergency alert";
        if (c.aff == 'p') return c.mine ? "Spot marker (ours)" : "Spot marker";
        StringBuilder b = new StringBuilder(affWord(c.aff));
        if (c.dim == 'A') {
            String t = c.type;
            b.append(t.contains("-M-F-Q") || t.contains("-F-Q") ? " drone (UAS)" : t.contains("-M-H") || t.contains("-C-H") ? " helicopter"
                    : t.contains("-M-F") ? " aircraft" : " air track");
            return b.toString();
        }
        String fn = c.fn == 'i' ? "infantry" : c.fn == 'm' ? "mortar" : c.fn == 'r' ? "recon" : c.fn == 'd' ? "medical"
                : c.fn == 'a' ? "armour" : c.fn == 'v' ? "vehicle" : "";
        int r = echRank(c.ech);
        if (!fn.isEmpty()) b.append(' ').append(fn);
        if (r > 0) b.append(' ').append(ECH_WORD[r - 1]);
        else if (fn.isEmpty()) b.append(c.dim == 'S' ? " sea track" : " ground unit");
        if (c.hq) b.append(", headquarters");
        else if (r == 0 && c.fn != 'v' && c.dim != 'S') b.append(", size not known");
        if (c.mine) b.append(" (ours)");
        return b.toString();
    }

    /** A few letters for the list: "CO HQ", "PLT", "AIR", "VEH"; "" when there is nothing to say. */
    static String shortKind(Contact c) {
        if (c.aff == 'a') return "ALERT";
        if (c.aff == 'p') return "MARK";
        if (c.dim == 'A') return "AIR";
        int r = echRank(c.ech);
        String s = r > 0 ? ECH_ABBR[r - 1] : c.fn == 'v' ? "VEH" : "";
        return c.hq ? (s.isEmpty() ? "HQ" : s + " HQ") : s;
    }

    /** True bearing from the first point to the second, 0..360. */
    static double bearing(double lat0, double lon0, double lat1, double lon1) {
        double dn = (lat1 - lat0) * 111320.0, de = (lon1 - lon0) * 111320.0 * Math.cos(Math.toRadians((lat0 + lat1) / 2));
        return (Math.toDegrees(Math.atan2(de, dn)) + 360) % 360;
    }

    static String ago(long ms) {
        long s = Math.max(0, ms) / 1000;
        if (s < 2) return "just now";
        if (s < 90) return s + " s ago";
        long m = (s + 30) / 60;
        return m < 60 ? m + " min ago" : m / 60 + " h " + m % 60 + " min ago";
    }

    static String distWords(double m) {
        return m < 995 ? String.format(Locale.US, "%.0f m", m) : String.format(Locale.US, m < 9950 ? "%.1f km" : "%.0f km", m / 1000);
    }

    /** The details of one contact, a line each: name, what it is, where from the drone, movement, when heard. */
    synchronized String describe(Contact c, long now) {
        StringBuilder b = new StringBuilder(c.callsign).append('\n').append(kindWords(c)).append('\n');
        if (droneOk) {
            double m = metres(dLat, dLon, c.lat, c.lon);
            b.append(distWords(m)).append(String.format(Locale.US, ", bearing %03.0f° from the drone", bearing(dLat, dLon, c.lat, c.lon) % 360));
        } else b.append("distance: drone position not known");
        b.append('\n');
        if (c.course >= 0 && c.speed > 0.5)
            b.append(String.format(Locale.US, "moving %03.0f° at %.1f m/s (%.0f km/h)", c.course, c.speed, c.speed * 3.6));
        else b.append("not moving");
        b.append("\nheard ").append(ago(now - c.heardMs));
        return b.toString();
    }

    // ---------------------------------------------------------------- the contacts list: groups, most important first

    static final String[] GROUPS = {"ALERTS", "HOSTILE", "FRIENDLY", "UNKNOWN", "NEUTRAL", "MARKERS"};

    static int group(Contact c) {
        switch (c.aff) {
            case 'a': return 0;
            case 'h': return 1;
            case 'f': return 2;
            case 'u': return 3;
            case 'n': return 4;
            default: return 5;
        }
    }

    private static double far(Contact c) { return c.dist < 0 ? 1e12 : c.dist; }

    /** Alerts (newest first), hostiles (nearest first), friendlies (echelon high to low, headquarters first), then the rest. */
    static final java.util.Comparator<Contact> LIST_ORDER = (a, b) -> {
        int ga = group(a), gb = group(b);
        if (ga != gb) return Integer.compare(ga, gb);
        if (ga == 0) return Long.compare(b.heardMs, a.heardMs);
        if (ga == 2) {
            int ea = a.dim == 'A' ? -1 : echRank(a.ech), eb = b.dim == 'A' ? -1 : echRank(b.ech);
            if (ea != eb) return Integer.compare(eb, ea);
            if (a.hq != b.hq) return a.hq ? -1 : 1;
        }
        int d = Double.compare(far(a), far(b));
        if (d != 0) return d;
        if (ga == 1) { int e = Integer.compare(echRank(b.ech), echRank(a.ech)); if (e != 0) return e; }
        return a.callsign.compareToIgnoreCase(b.callsign);
    };

    /** Who keeps its true place on a crowded map: alerts, hostiles, headquarters, the bigger units, the nearer. */
    static final java.util.Comparator<Contact> MAP_ORDER = (a, b) -> {
        int pa = a.aff == 'a' ? 0 : a.aff == 'h' ? 1 : 2, pb = b.aff == 'a' ? 0 : b.aff == 'h' ? 1 : 2;
        if (pa != pb) return Integer.compare(pa, pb);
        if (a.hq != b.hq) return a.hq ? -1 : 1;
        int e = Integer.compare(echRank(b.ech), echRank(a.ech));
        if (e != 0) return e;
        int d = Double.compare(far(a), far(b));
        return d != 0 ? d : a.uid.compareTo(b.uid);
    };

    // ---------------------------------------------------------------- map detail by echelon

    static final String[] DETAIL = {"ALL", "PLT+", "CO+", "AUTO"};
    static final int ALL = 0, PLT_UP = 1, CO_UP = 2, AUTO = 3;

    /**
     * The smallest echelon rank drawn (0 = everything). AUTO goes by how much ground one symbol covers:
     * fire teams sit ~45 m apart, platoons and the staffs around a COC ~90-200 m, companies ~400 m.
     */
    static int minRank(int detail, double symbolMetres) {
        if (detail == PLT_UP) return 4;
        if (detail == CO_UP) return 5;
        if (detail == AUTO) return symbolMetres <= 45 ? 0 : symbolMetres <= 90 ? 4 : 5;
        return 0;
    }

    /** As {@link #shows(Contact, int)}, and in AUTO the enemy is never hidden, whatever its size. */
    static boolean shows(Contact c, int minRank, int detail) {
        return (detail == AUTO && c.aff == 'h') || shows(c, minRank);
    }

    /** Units with no echelon, markers, alerts, air tracks and our own marks always show. */
    static boolean shows(Contact c, int minRank) {
        if (minRank <= 0 || c.aff == 'a' || c.aff == 'p' || c.dim == 'A' || c.mine) return true;
        int r = echRank(c.ech);
        return r == 0 || r >= minRank;
    }

    /**
     * Symbols that would overlap on the map. Each box (centre x, y; half width; up and down from the centre) is
     * taken in the order given (the most important first). A box that is free stays where it is; one that hits
     * another is moved to a free spot around its true place (at most 3 around each crowd, drawn with a leader
     * line); when there is none it joins the group of the symbol it hits and that symbol shows "+n".
     */
    static final class Declutter {
        float[] x, y;   // where each is drawn
        int[] into;     // -1 drawn, else the index of the symbol whose group it joined
        boolean[] moved;
        int[] extra;    // how many joined this one's group

        static final int SPREAD_MAX = 3; // a crowd of up to this many spreads out; a bigger one is one symbol with "+n"

        Declutter(float[] tx, float[] ty, float[] hw, float[] up, float[] down, float viewW, float viewH) {
            int n = tx.length;
            x = new float[n]; y = new float[n]; into = new int[n]; moved = new boolean[n]; extra = new int[n];
            List<Integer> placed = new ArrayList<>();
            // 1: in order of importance, each one that is free keeps its place; one that hits joins the crowd of the one it hits
            for (int i = 0; i < n; i++) {
                x[i] = tx[i]; y[i] = ty[i]; into[i] = -1;
                int hit = hits(tx[i], ty[i], i, hw, up, down, placed);
                if (hit < 0) placed.add(i); else { into[i] = hit; extra[hit]++; }
            }
            // 2: a small crowd spreads, each one just beside its anchor on the side nearest its true place
            for (int i = 0; i < n; i++) {
                int j = into[i];
                if (j < 0 || extra[j] + 1 > SPREAD_MAX) continue;
                float g = 0.12f * hw[i];
                float[][] spot = {{x[j] + hw[j] + hw[i] + g, y[j]}, {x[j] - hw[j] - hw[i] - g, y[j]}, {x[j], y[j] - up[j] - down[i] - g},
                        {x[j], y[j] + down[j] + up[i] + g}, {x[j] + hw[j] + hw[i] + g, y[j] - up[j] - down[i] - g},
                        {x[j] - hw[j] - hw[i] - g, y[j] - up[j] - down[i] - g}, {x[j] + hw[j] + hw[i] + g, y[j] + down[j] + up[i] + g},
                        {x[j] - hw[j] - hw[i] - g, y[j] + down[j] + up[i] + g}};
                final int fi = i;
                java.util.Arrays.sort(spot, (p, q) -> Double.compare(Math.hypot(p[0] - tx[fi], p[1] - ty[fi]), Math.hypot(q[0] - tx[fi], q[1] - ty[fi])));
                for (float[] c : spot) {
                    if (c[0] - hw[i] < 0 || c[0] + hw[i] > viewW || c[1] - up[i] < 0 || c[1] + down[i] > viewH) continue;
                    if (hits(c[0], c[1], i, hw, up, down, placed) >= 0) continue;
                    x[i] = c[0]; y[i] = c[1]; moved[i] = true; into[i] = -1; extra[j]--; placed.add(i);
                    break;
                }
            }
        }

        private int hits(float cx, float cy, int i, float[] hw, float[] up, float[] down, List<Integer> placed) {
            for (int j : placed)
                if (Math.abs(cx - x[j]) < hw[i] + hw[j] && cy - up[i] < y[j] + down[j] && y[j] - up[j] < cy + down[i]) return j;
            return -1;
        }
    }

    // ---------------------------------------------------------------- helpers

    static double metres(double lat0, double lon0, double lat1, double lon1) {
        double dn = (lat1 - lat0) * 111320.0, de = (lon1 - lon0) * 111320.0 * Math.cos(Math.toRadians((lat0 + lat1) / 2));
        return Math.hypot(dn, de);
    }

    /** The goggles' stroke font has ASCII only. */
    static String ascii(String s) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length() && b.length() < 23; i++) {
            char c = s.charAt(i);
            b.append(c >= 32 && c < 127 ? c : '?');
        }
        return b.toString().trim();
    }

    /** At most max bytes of UTF-8, cut at a character. */
    static String clip(String s, int max) {
        s = s.replace('\n', ' ').replace('\r', ' ');
        while (s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > max) s = s.substring(0, s.length() - 1);
        return s;
    }
}
