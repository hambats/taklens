package dev.g3view.taklens;

import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.helpers.DefaultHandler;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

import javax.xml.parsers.SAXParserFactory;

/**
 * Cursor-on-Target, the XML events TAK clients and servers exchange: reading them, writing the few kinds TAK Lens
 * sends, and cutting a TCP stream into events. No Android classes, so the PC tests run this file as it is.
 */
final class Cot {
    static final String CHAT_ROOM = "All Chat Rooms";
    static final int MAX_EVENT = 256 * 1024;

    static final class Event {
        String uid = "", type = "", how = "";
        long time, stale;
        double lat = Double.NaN, lon = Double.NaN, hae = Double.NaN;
        double course = Double.NaN, speed = Double.NaN;
        String callsign = "", remarks = "", chatFrom = "", linkUid = "";
        boolean chat, cancel;
        char echelon;      // 2525: A team, B squad, C section, D platoon, E company, F battalion ...; 0 none
        boolean hq;
        final java.util.List<double[]> points = new java.util.ArrayList<>(); // a drawn line or area: lat, lon

        boolean hasPoint() { return Math.abs(lat) <= 90 && Math.abs(lon) <= 180 && !(lat == 0 && lon == 0); }
    }

    // ---------------------------------------------------------------- reading

    /** One event, or null when it is not a CoT event we can use (bad XML, a DOCTYPE, no uid or type). */
    static Event parse(String xml) {
        if (xml.length() > MAX_EVENT || xml.contains("<!DOCTYPE") || xml.contains("<!ENTITY")) return null; // no entities
        final Event e = new Event();
        try {
            SAXParserFactory f = SAXParserFactory.newInstance();
            for (String feat : new String[]{"http://apache.org/xml/features/disallow-doctype-decl"})
                try { f.setFeature(feat, true); } catch (Exception ignored) { } // Android's parser has no such switch
            f.newSAXParser().parse(new InputSource(new StringReader(xml)), new DefaultHandler() {
                final StringBuilder text = new StringBuilder();
                int depth;

                @Override public void startElement(String u, String l, String q, Attributes a) {
                    if (++depth > 24) throw new IllegalStateException("too deep");
                    text.setLength(0);
                    switch (q) {
                        case "event":
                            e.uid = s(a, "uid"); e.type = s(a, "type"); e.how = s(a, "how");
                            e.time = time(s(a, "time")); e.stale = time(s(a, "stale"));
                            break;
                        case "point": e.lat = d(a, "lat"); e.lon = d(a, "lon"); e.hae = d(a, "hae"); break;
                        case "contact": if (e.callsign.isEmpty()) e.callsign = s(a, "callsign"); break;
                        case "track": e.course = d(a, "course"); e.speed = d(a, "speed"); break;
                        case "__chat": e.chat = true; e.chatFrom = s(a, "senderCallsign"); break;
                        case "link":
                            if (e.linkUid.isEmpty()) e.linkUid = s(a, "uid");
                            String[] pt = s(a, "point").split(",");
                            if (pt.length >= 2 && e.points.size() < 200)
                                try {
                                    double la = Double.parseDouble(pt[0].trim()), lo = Double.parseDouble(pt[1].trim());
                                    if (Math.abs(la) <= 90 && Math.abs(lo) <= 180) e.points.add(new double[]{la, lo});
                                } catch (NumberFormatException ignored) { }
                            break;
                        case "__milsym": { // letter 11 marks a headquarters, letter 12 is the echelon
                            String id = s(a, "id");
                            if (id.length() >= 12) {
                                e.hq = "ABCD".indexOf(id.charAt(10)) >= 0;
                                char c = id.charAt(11);
                                e.echelon = c >= 'A' && c <= 'N' ? c : 0;
                            }
                            break;
                        }
                        case "emergency": if ("true".equalsIgnoreCase(s(a, "cancel"))) e.cancel = true; break;
                        default: break;
                    }
                }

                @Override public void characters(char[] c, int o, int n) { if (text.length() < 4096) text.append(c, o, n); }

                @Override public void endElement(String u, String l, String q) {
                    depth--;
                    if (q.equals("remarks")) e.remarks = text.toString().trim();
                }
            });
        } catch (Exception | StackOverflowError x) {
            return null;
        }
        return e.uid.isEmpty() || e.type.isEmpty() ? null : e;
    }

    private static String s(Attributes a, String k) { String v = a.getValue(k); return v == null ? "" : v; }

    private static double d(Attributes a, String k) {
        try { return Double.parseDouble(a.getValue(k)); } catch (Exception x) { return Double.NaN; }
    }

    static long time(String iso) {
        try { return Instant.parse(iso).toEpochMilli(); } catch (Exception x) { return 0; }
    }

    static String iso(long ms) {
        String s = Instant.ofEpochMilli(ms).toString(); // 2026-12-13T18:30:00Z, or with .123
        return s.length() == 20 ? s.substring(0, 19) + ".000Z" : s;
    }

    /** f friendly, h hostile, n neutral, u unknown, p a marker, a an alert; 0 for a type that is not shown. */
    static char affiliation(String type) {
        if (type.startsWith("b-a-")) return 'a';
        if (type.startsWith("b-m-p")) return 'p';
        if (!type.startsWith("a-") || type.length() < 3) return 0;
        switch (type.charAt(2)) {
            case 'f': case 'a': return 'f';                       // friend, assumed friend
            case 'h': case 's': case 'j': case 'k': return 'h';   // hostile, suspect, joker, faker
            case 'n': return 'n';
            default: return 'u';                                  // unknown, pending, others
        }
    }

    /** What a ground unit is, from its type: i infantry, m mortar, r recon, d medical, a armour, v vehicle; 0 unknown. */
    static char function(String type) {
        if (!type.startsWith("a-") || type.length() < 7 || type.charAt(4) != 'G') return 0;
        String f = type.substring(6);
        return f.startsWith("U-C-F-M") ? 'm' : f.startsWith("U-C-R") ? 'r' : f.startsWith("U-S-M") ? 'd' : f.startsWith("U-C-A") ? 'a'
                : f.startsWith("U-C-I") ? 'i' : f.startsWith("E-V") ? 'v' : 0;
    }

    /** A air, G ground, S sea or below it, - none. */
    static char dimension(String type) {
        if (!type.startsWith("a-") || type.length() < 5) return type.startsWith("b-m-p") ? 'G' : '-';
        char c = type.charAt(4);
        return c == 'A' || c == 'P' ? 'A' : c == 'G' ? 'G' : c == 'S' || c == 'U' ? 'S' : '-';
    }

    // ---------------------------------------------------------------- writing

    static String esc(String s) {
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&': b.append("&amp;"); break;
                case '<': b.append("&lt;"); break;
                case '>': b.append("&gt;"); break;
                case '"': b.append("&quot;"); break;
                case '\'': b.append("&apos;"); break;
                default: if (c >= 32 || c == '\t') b.append(c);
            }
        }
        return b.toString();
    }

    private static String head(String uid, String type, String how, long now, long staleMs) {
        String t = iso(now);
        return "<event version=\"2.0\" uid=\"" + esc(uid) + "\" type=\"" + esc(type) + "\" how=\"" + how + "\" time=\"" + t
                + "\" start=\"" + t + "\" stale=\"" + iso(now + staleMs) + "\">";
    }

    private static String point(double lat, double lon) {
        return String.format(java.util.Locale.US, "<point lat=\"%.7f\" lon=\"%.7f\" hae=\"9999999.0\" ce=\"9999999.0\" le=\"9999999.0\"/>", lat, lon);
    }

    /** A position report: a unit, the drone, or a marker (type b-m-p-s-m). course &lt; 0: none. */
    static String sa(String uid, String type, String how, String callsign, double lat, double lon, double course, double speed,
                     String remarks, long now, long staleMs) {
        StringBuilder b = new StringBuilder(head(uid, type, how, now, staleMs)).append(point(lat, lon)).append("<detail>");
        b.append("<contact callsign=\"").append(esc(callsign)).append("\"/>");
        if (course >= 0) b.append(String.format(java.util.Locale.US, "<track course=\"%.1f\" speed=\"%.1f\"/>", course, Math.max(0, speed)));
        if (type.startsWith("a-f")) b.append("<__group name=\"Cyan\" role=\"Team Member\"/>");
        if (!remarks.isEmpty()) b.append("<remarks>").append(esc(remarks)).append("</remarks>");
        return b.append("</detail></event>").toString();
    }

    /** A GeoChat line to All Chat Rooms. */
    static String chat(String uid, String callsign, String text, double lat, double lon, long now) {
        String t = iso(now);
        return head("GeoChat." + uid + "." + CHAT_ROOM + "." + UUID.randomUUID(), "b-t-f", "h-g-i-g-o", now, 86400000L)
                + point(Double.isNaN(lat) ? 0 : lat, Double.isNaN(lon) ? 0 : lon) + "<detail>"
                + "<__chat parent=\"RootContactGroup\" groupOwner=\"false\" chatroom=\"" + CHAT_ROOM + "\" id=\"" + CHAT_ROOM
                + "\" senderCallsign=\"" + esc(callsign) + "\"><chatgrp uid0=\"" + esc(uid) + "\" uid1=\"" + CHAT_ROOM + "\" id=\""
                + CHAT_ROOM + "\"/></__chat><link uid=\"" + esc(uid) + "\" type=\"a-f-G-U-C\" relation=\"p-p\"/>"
                + "<remarks source=\"BAO.F.ATAK." + esc(uid) + "\" to=\"" + CHAT_ROOM + "\" time=\"" + t + "\">" + esc(text)
                + "</remarks></detail></event>";
    }

    static String delete(String target, long now) {
        return head(UUID.randomUUID().toString(), "t-x-d-d", "m-g", now, 20000) + point(0, 0)
                + "<detail><link uid=\"" + esc(target) + "\" relation=\"none\" type=\"none\"/><__forcedelete/></detail></event>";
    }

    /** The 911 alert (on), or its cancel. */
    static String alert(String uid, String callsign, boolean on, double lat, double lon, long now) {
        return head(uid + "-9-1-1", on ? "b-a-o-tbl" : "b-a-o-can", "m-g", now, on ? 600000 : 10000)
                + point(Double.isNaN(lat) ? 0 : lat, Double.isNaN(lon) ? 0 : lon) + "<detail><link uid=\"" + esc(uid)
                + "\" type=\"a-f-G-U-C\" relation=\"p-p\"/><contact callsign=\"" + esc(callsign) + "-Alert\"/>"
                + (on ? "<emergency type=\"911 Alert\">" : "<emergency cancel=\"true\">") + esc(callsign) + "</emergency></detail></event>";
    }

    /** The keep-alive; it carries the callsign so a server can name a client that has no position yet. */
    static String ping(String uid, String callsign, long now) {
        return head(uid + "-ping", "t-x-c-t", "m-g", now, 20000) + point(0, 0) + "<detail><contact callsign=\"" + esc(callsign)
                + "\"/></detail></event>";
    }

    // ---------------------------------------------------------------- the TCP stream

    /** Cuts a byte stream into events: bytes go in as they arrive, whole &lt;event&gt;...&lt;/event&gt; documents come out. */
    static final class Splitter {
        interface Sink { void event(String xml); }

        private static final byte[] OPEN = "<event".getBytes(StandardCharsets.US_ASCII), CLOSE = "</event>".getBytes(StandardCharsets.US_ASCII);
        private byte[] buf = new byte[8192];
        private int len;

        void feed(byte[] b, int n, Sink sink) {
            if (len + n > buf.length) buf = java.util.Arrays.copyOf(buf, Math.max(buf.length * 2, len + n));
            System.arraycopy(b, 0, buf, len, n);
            len += n;
            int from = 0;
            for (;;) {
                int a = find(OPEN, from);
                if (a < 0) { from = Math.max(from, len - OPEN.length + 1); break; } // nothing but noise: keep a tail
                int z = find(CLOSE, a);
                if (z < 0) {
                    if (len - a > MAX_EVENT) { from = len - CLOSE.length + 1; break; } // an endless event: drop it
                    from = a;
                    break;
                }
                z += CLOSE.length;
                sink.event(new String(buf, a, z - a, StandardCharsets.UTF_8));
                from = z;
            }
            if (from > 0) { System.arraycopy(buf, from, buf, 0, len - from); len -= from; }
        }

        private int find(byte[] pat, int from) {
            outer:
            for (int i = Math.max(0, from); i + pat.length <= len; i++) {
                for (int k = 0; k < pat.length; k++) if (buf[i + k] != pat[k]) continue outer;
                return i;
            }
            return -1;
        }
    }
}
