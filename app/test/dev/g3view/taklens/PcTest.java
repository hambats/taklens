package dev.g3view.taklens;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Checks of the app's CoT and engine code that need no server and no goggles.  java -cp out dev.g3view.taklens.PcTest */
public final class PcTest {
    static int bad, ran;

    static void ok(boolean c, String what) { ran++; if (!c) { bad++; System.out.println("FAIL: " + what); } }

    static Engine.Contact mk(String uid, char aff, char dim, char ech, char fn, boolean hq) {
        Engine.Contact c = new Engine.Contact();
        c.uid = uid; c.callsign = uid; c.aff = aff; c.dim = dim; c.ech = ech; c.fn = fn; c.hq = hq;
        c.type = "a-" + aff + "-" + dim;
        return c;
    }

    public static void main(String[] a) {
        long now = 1797184800000L;
        // write -> read
        Cot.Event e = Cot.parse(Cot.sa("U1", "a-h-G", "h-g-i-g-o", "TANK <1> & \"co\"", 35.5, -78.25, 90, 3.5, "note", now, 60000));
        ok(e != null && e.uid.equals("U1") && e.type.equals("a-h-G") && e.callsign.equals("TANK <1> & \"co\""), "sa round trip, escaping");
        ok(e != null && Math.abs(e.lat - 35.5) < 1e-6 && Math.abs(e.lon + 78.25) < 1e-6 && e.course == 90 && e.speed == 3.5, "sa point and track");
        ok(e != null && e.stale - e.time == 60000 && e.time == now, "times: " + Cot.iso(now));
        ok(Cot.iso(now).endsWith(".000Z") && Cot.iso(now + 7).endsWith(".007Z"), "iso has milliseconds");
        Cot.Event c = Cot.parse(Cot.chat("U1", "G3", "hello <all>", 35, -78, now));
        ok(c != null && c.chat && c.chatFrom.equals("G3") && c.remarks.equals("hello <all>") && c.type.equals("b-t-f"), "chat round trip");
        Cot.Event d = Cot.parse(Cot.delete("TARGET-9", now));
        ok(d != null && d.type.equals("t-x-d-d") && d.linkUid.equals("TARGET-9"), "delete names its target");
        Cot.Event al = Cot.parse(Cot.alert("U1", "G3", true, 35, -78, now));
        ok(al != null && al.type.equals("b-a-o-tbl") && Cot.affiliation(al.type) == 'a' && al.hasPoint(), "alert");
        ok(Cot.parse("<!DOCTYPE x [<!ENTITY a \"b\">]><event uid=\"x\" type=\"a-f-G\"/>") == null, "DOCTYPE refused");
        ok(Cot.parse("<event uid=\"x\" type=\"a-f-G\"><point lat=\"1\"") == null, "cut XML refused");
        ok(Cot.parse("<event type=\"a-f-G\"/>") == null, "no uid refused");
        ok(Cot.affiliation("a-f-G-U-C") == 'f' && Cot.affiliation("a-h-A-M-F") == 'h' && Cot.affiliation("a-n-G") == 'n' && Cot.affiliation("a-u-G") == 'u'
                && Cot.affiliation("a-s-G") == 'h' && Cot.affiliation("b-m-p-s-m") == 'p' && Cot.affiliation("u-d-f") == 0, "affiliations");
        ok(Cot.dimension("a-f-A-M-H-Q") == 'A' && Cot.dimension("a-h-G") == 'G' && Cot.dimension("a-f-S") == 'S', "dimensions");
        // the stream cutter: two events and noise, fed a byte at a time and in one piece
        String x1 = Cot.sa("A", "a-f-G", "m-g", "ALPHA \u00e9", 35, -78, -1, 0, "", now, 30000), x2 = Cot.ping("P", "G3", now);
        byte[] stream = ("<?xml version=\"1.0\"?>\n" + x1 + "\n junk " + x2 + "<event uid=\"half").getBytes(StandardCharsets.UTF_8);
        List<String> got = new ArrayList<>();
        Cot.Splitter sp = new Cot.Splitter();
        for (byte b : stream) sp.feed(new byte[]{b}, 1, got::add);
        ok(got.size() == 2 && got.get(0).equals(x1) && got.get(1).equals(x2), "splitter, byte by byte (multi-byte character kept whole)");
        got.clear();
        new Cot.Splitter().feed(stream, stream.length, got::add);
        ok(got.size() == 2, "splitter, one piece");
        // the engine
        final List<String> feed = new ArrayList<>(), sent = new ArrayList<>();
        Engine eng = new Engine("ME", new Engine.Out() {
            @Override public void feed(String l) { feed.add(l); }
            @Override public boolean send(String xml) { sent.add(xml); return true; }
            @Override public void log(String s) { }
        });
        eng.onLink(2);
        eng.onCot(Cot.parse(Cot.sa("U-ALPHA", "a-f-G-U-C", "m-g", "ALPHA-1", 35.7800, -78.6380, 45, 1.5, "", now, 30000)), now);
        eng.onCot(Cot.parse(Cot.sa("U-LONG", "a-h-G", "m-g", "A VERY LONG CALLSIGN THAT GOES ON AND ON \u00e9\u00e9\u00e9 FOR EVER AND EVER AND EVER", 35.7810, -78.6390, -1, 0, "", now, 30000)), now);
        eng.onCot(Cot.parse(Cot.sa("ME", "a-f-A-M-H-Q", "m-g", "ME", 35.78, -78.63, 0, 0, "", now, 30000)), now);
        ok(eng.contacts.size() == 2, "own echo ignored");
        eng.onStatus("T 10.0\nX tak at 35.7796000 -78.6382000 30.0 1.0 0.0 0.0 90\nX tak st 0 2 0 10.0\n", now);
        eng.tick(now, true);
        ok(feed.contains("tak me G3-DRONE") && feed.contains("tak link 2"), "callsign and link go to the goggles first: " + feed);
        ok(feed.stream().filter(l -> l.startsWith("tak c ")).count() == 2, "both contacts fed");
        boolean fits = true;
        for (String l : feed) if (l.getBytes(StandardCharsets.UTF_8).length > 127) fits = false;
        ok(fits, "every line fits 127 bytes");
        ok(feed.stream().anyMatch(l -> l.matches("tak c c1 fG 35\\.780000 -78\\.638000 30 45 1\\.5 ALPHA-1")), "line format: " + feed);
        ok(sent.size() == 1 && sent.get(0).contains("a-f-A-M-H-Q") && sent.get(0).contains("lat=\"35.7796000\""), "drone reported to the server");
        feed.clear();
        eng.tick(now + 500, true);
        ok(feed.isEmpty(), "nothing re-sent while nothing changed: " + feed);
        eng.onCot(Cot.parse(Cot.sa("U-ALPHA", "a-f-G-U-C", "m-g", "ALPHA-1", 35.7801, -78.6380, 45, 1.5, "", now + 1000, 30000)), now + 1000);
        eng.tick(now + 1000, true);
        ok(feed.size() == 1 && feed.get(0).startsWith("tak c c1 "), "a moved contact is sent again");
        // the pilot marks a spot, chats, turns the beacon on; then the same status again must not repeat it
        sent.clear();
        String st = "T 20.0\nX tak at 35.7796000 -78.6382000 30.0 1.0 0.0 0.0 90\nX tak st 3 2 1 20.0\n"
                + "X tak out 1 15.0 mark m1 h 35.7781679 -78.6372665 HOSTILE 1\nX tak out 2 16.0 chat EYES ON TARGET\nX tak out 3 17.0 sos 1\n";
        eng.onStatus(st, now + 2000);
        ok(sent.size() == 3 && sent.get(0).contains("uid=\"ME.m1\"") && sent.get(0).contains("a-h-G") && sent.get(1).contains("EYES ON TARGET")
                && sent.get(2).contains("b-a-o-tbl"), "mark, chat and beacon reach the server: " + sent.size());
        eng.onStatus(st, now + 2500);
        ok(sent.size() == 3, "not sent twice");
        ok(eng.contacts.containsKey("ME.m1") && eng.sos, "the mark is a contact here too");
        eng.onStatus(st + "X tak out 4 21.0 del m1\n", now + 3000);
        ok(sent.size() == 4 && sent.get(3).contains("t-x-d-d") && sent.get(3).contains("ME.m1") && !eng.contacts.containsKey("ME.m1"), "undo deletes it on the server");
        // a server delete of a fed contact reaches the goggles; expiry too
        feed.clear();
        eng.onCot(Cot.parse(Cot.delete("U-LONG", now)), now + 3000);
        ok(feed.equals(java.util.Arrays.asList("tak rm c2")), "server delete -> tak rm: " + feed);
        feed.clear();
        eng.tick(now + 40000, true);
        ok(feed.contains("tak rm c1") && eng.contacts.isEmpty(), "stale contact removed: " + feed);
        // chat from the server goes to the goggles; a HUD restart sends everything again and forgets old marks
        feed.clear();
        eng.onCot(Cot.parse(Cot.chat("OTHER", "HAWK-3", "moving to rally", 35, -78, now)), now);
        ok(feed.size() == 1 && feed.get(0).equals("tak chat HAWK-3: moving to rally"), "chat to the goggles: " + feed);
        eng.onCot(Cot.parse(Cot.sa("U-B", "a-n-G", "m-g", "CIV", 35.7790, -78.6370, -1, 0, "", now + 41000, 30000)), now + 41000);
        eng.tick(now + 41000, true);
        feed.clear();
        eng.tick(now + 41500, false);
        eng.tick(now + 42000, true);
        ok(feed.contains("tak link 2") && feed.stream().anyMatch(l -> l.startsWith("tak c c3 nG")), "after a HUD restart everything is sent again: " + feed);
        // more contacts than the goggles hold: only the nearest go
        for (int i = 0; i < 80; i++)
            eng.onCot(Cot.parse(Cot.sa("M" + i, "a-u-G", "m-g", "U" + i, 35.7796 + 0.0005 * (i + 1), -78.6382, -1, 0, "", now + 42000, 60000)), now + 42000);
        feed.clear();
        for (int k = 0; k < 6; k++) eng.tick(now + 42500 + k * 500, true);
        long fedN = eng.contacts.values().stream().filter(q -> q.fed).count();
        ok(fedN == Engine.ON_GOGGLES, "goggles hold the nearest " + Engine.ON_GOGGLES + ": " + fedN);
        ok(eng.contacts.get("M79") != null && !eng.contacts.get("M79").fed && eng.contacts.get("M0").fed, "the far ones stay on the handheld");
        // echelon and headquarters from the 2525 code reach the contact; what it is, in words
        eng.onCot(Cot.parse(Cot.sa("U-CO", "a-f-G-U-C-I", "m-g", "B CO", 35.7810, -78.6382, -1, 0, "", now + 45000, 60000)
                .replace("</detail>", "<__milsym id=\"SFGPUCI---AEUSG\"/></detail>")), now + 45000);
        Engine.Contact co = eng.contacts.get("U-CO");
        ok(co != null && co.ech == 'E' && co.hq && co.fn == 'i' && Engine.echRank(co.ech) == 5, "milsym: company HQ, infantry");
        ok(co != null && Engine.kindWords(co).equals("Friendly infantry company, headquarters") && Engine.shortKind(co).equals("CO HQ"),
                "kind in words: " + (co == null ? "" : Engine.kindWords(co)));
        Engine.Contact en = mk("EN", 'h', 'G', (char) 0, (char) 0, false), uas = mk("UAS", 'h', 'A', (char) 0, (char) 0, false);
        uas.type = "a-h-A-M-F-Q";
        ok(Engine.kindWords(en).equals("Hostile ground unit, size not known") && Engine.kindWords(uas).equals("Hostile drone (UAS)")
                && Engine.shortKind(uas).equals("AIR"), "hostile of unknown size, enemy drone: " + Engine.kindWords(en) + " / " + Engine.kindWords(uas));
        ok(Math.abs(Engine.bearing(35.7796, -78.6382, 35.7896, -78.6382)) < 0.01 && Math.abs(Engine.bearing(35.7796, -78.6382, 35.7796, -78.6282) - 90) < 0.1
                && Math.abs(Engine.bearing(35.7796, -78.6382, 35.7696, -78.6382) - 180) < 0.01, "bearings N, E, S");
        ok(Engine.ago(500).equals("just now") && Engine.ago(12000).equals("12 s ago") && Engine.ago(180000).equals("3 min ago")
                && Engine.ago(3900000).equals("1 h 5 min ago"), "how long ago");
        eng.onStatus("T 50.0\nX tak at 35.7796000 -78.6382000 30.0 0.0 0.0 0.0 90\nX tak st 0 2 0 50.0\n", now + 46000);
        String desc = co == null ? "" : eng.describe(co, now + 57000);
        ok(desc.contains("156 m, bearing 000") && desc.contains("not moving") && desc.contains("heard 12 s ago"), "details: " + desc.replace('\n', '|'));
        eng.droneOk = false;
        ok(co != null && eng.describe(co, now + 57000).contains("drone position not known"), "details without the drone");
        // the list: alerts, hostiles, friendlies by echelon high to low (HQ first), then the rest
        Engine.Contact alert = mk("AL", 'a', 'G', (char) 0, (char) 0, false), bn = mk("BN", 'f', 'G', 'F', 'i', true),
                coA = mk("COA", 'f', 'G', 'E', 'i', false), coHq = mk("COH", 'f', 'G', 'E', 'i', true), ft = mk("FT", 'f', 'G', 'A', 'i', false),
                air = mk("AIR", 'f', 'A', (char) 0, (char) 0, false), unk = mk("UNK", 'u', 'G', (char) 0, (char) 0, false),
                mark = mk("MK", 'p', 'G', (char) 0, (char) 0, false), neu = mk("NEU", 'n', 'G', (char) 0, 'v', false);
        List<Engine.Contact> all = new ArrayList<>(java.util.Arrays.asList(mark, ft, unk, air, coA, neu, en, bn, coHq, alert));
        all.sort(Engine.LIST_ORDER);
        StringBuilder order = new StringBuilder();
        for (Engine.Contact q : all) order.append(q.uid).append(' ');
        ok(order.toString().equals("AL EN BN COH COA FT AIR UNK NEU MK "), "list order: " + order);
        // map detail: what each setting hides
        ok(Engine.minRank(Engine.ALL, 500) == 0 && Engine.minRank(Engine.PLT_UP, 10) == 4 && Engine.minRank(Engine.CO_UP, 10) == 5
                && Engine.minRank(Engine.AUTO, 30) == 0 && Engine.minRank(Engine.AUTO, 70) == 4 && Engine.minRank(Engine.AUTO, 400) == 5, "detail levels");
        Engine.Contact sqd = mk("SQD", 'f', 'G', 'B', 'i', false), pl = mk("PL", 'f', 'G', 'D', 'i', false), ensq = mk("ENSQ", 'h', 'G', 'B', 'i', false);
        ok(!Engine.shows(ft, 4) && !Engine.shows(sqd, 4) && Engine.shows(pl, 4) && !Engine.shows(pl, 5) && Engine.shows(coA, 5) && Engine.shows(bn, 5),
                "PLT+ hides teams and squads, CO+ hides platoons");
        ok(Engine.shows(en, 5) && Engine.shows(air, 5) && Engine.shows(alert, 5) && Engine.shows(mark, 5) && Engine.shows(unk, 5) && !Engine.shows(ensq, 5)
                && Engine.shows(ensq, 0), "no echelon, air, alerts and marks always show");
        ok(Engine.shows(ensq, 5, Engine.AUTO) && !Engine.shows(ensq, 5, Engine.CO_UP) && !Engine.shows(sqd, 5, Engine.AUTO), "auto never hides the enemy");
        // declutter: free ones stay, a crowd of 5 becomes one symbol "+4", a pair spreads side by side
        int n = 8;
        float[] tx = new float[n], ty = new float[n], hw = new float[n], up = new float[n], dn = new float[n];
        for (int i = 0; i < n; i++) { tx[i] = i < 5 ? 500 + 2 * i : i == 5 ? 800 : i == 6 ? 200 : 210; ty[i] = i < 6 ? 400 : 600; hw[i] = 15; up[i] = 15; dn[i] = 13; }
        Engine.Declutter dc = new Engine.Declutter(tx, ty, hw, up, dn, 1000, 800);
        ok(dc.into[0] == -1 && !dc.moved[0] && dc.x[0] == 500 && dc.into[5] == -1 && !dc.moved[5] && dc.into[6] == -1 && !dc.moved[6],
                "the first of a crowd and a lone one keep their place");
        ok(dc.extra[0] == 4 && dc.into[1] == 0 && dc.into[4] == 0 && !dc.moved[1], "a crowd of 5 groups: +" + dc.extra[0]);
        ok(dc.into[7] == -1 && dc.moved[7] && dc.x[7] > 230 && Math.abs(dc.y[7] - 600) < 1 && dc.extra[6] == 0,
                "a pair spreads, on the side of its true place: " + dc.x[7] + "," + dc.y[7]);
        boolean clear = true;
        for (int i = 0; i < n; i++) for (int j = i + 1; j < n; j++)
            if (dc.into[i] < 0 && dc.into[j] < 0 && Math.abs(dc.x[i] - dc.x[j]) < 30 && Math.abs(dc.y[i] - dc.y[j]) < 28) clear = false;
        ok(clear, "nothing drawn overlaps after declutter");
        ok(Engine.lineKind("FLOT") == 'f' && Engine.lineKind("FOB PERIMETER") == 'p' && Engine.lineKind("BP ALPHA") == 'p'
                && Engine.lineKind("TAC WIRE A") == 'w' && Engine.lineKind("FPL MG A1") == 'r' && Engine.lineKind("PL RED") == 'o'
                && Engine.lineKind("BPX") == 'o' && Engine.lineKind(null) == 'o', "a drawn line's kind comes from its name");
        System.out.println(bad == 0 ? "PcTest: all " + ran + " checks passed" : "PcTest: " + bad + " of " + ran + " FAILED");
        System.exit(bad == 0 ? 0 : 1);
    }
}
