package dev.g3view.taklens;

import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The Android app's own client code (Cot, TakClient, Engine: the same files the APK is built from) run on the PC with
 * stand-in goggles: the drone's position comes from a real recorded flight (metres from take-off, placed at a
 * public origin), played back in real time. What the engine would send down USB is written to a file, timed, so
 * the same lines can be rendered by the goggles' renderer afterwards (tools/merge_feed.py + taklens_replay).
 *
 *   java -cp out dev.g3view.taklens.PcBridge host port flight.g3r t0 seconds feed.txt [lat0 lon0]
 */
public final class PcBridge {
    public static void main(String[] a) throws Exception {
        String host = a[0];
        int port = Integer.parseInt(a[1]);
        double t0 = Double.parseDouble(a[3]), secs = Double.parseDouble(a[4]);
        double lat0 = a.length > 7 ? Double.parseDouble(a[6]) : 35.7796, lon0 = a.length > 7 ? Double.parseDouble(a[7]) : -78.6382;
        List<double[]> fl = new ArrayList<>(); // t n e up vn ve vd yaw
        for (String l : Files.readAllLines(Paths.get(a[2]))) {
            if (!l.startsWith("F ") || l.contains("nofix")) continue;
            String[] p = l.split(" ");
            double[] v = new double[8];
            for (int i = 0; i < 8; i++) v[i] = Double.parseDouble(p[i + 1]);
            fl.add(v);
        }
        final PrintWriter feed = new PrintWriter(Files.newBufferedWriter(Paths.get(a[5])));
        final double[] clock = {t0};
        final int[] n = {0, 0, 0}; // feed lines, longest line, events sent
        final TakClient[] cl = {null};
        Engine eng = new Engine("TAKLENS-PCTEST", new Engine.Out() {
            @Override public void feed(String line) {
                int len = line.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                n[0]++;
                n[1] = Math.max(n[1], len);
                if (len > 127) System.out.println("TOO LONG (" + len + "): " + line);
                feed.printf(Locale.US, "%.3f %s%n", clock[0], line);
            }
            @Override public boolean send(String xml) {
                boolean ok = cl[0].send(xml);
                if (ok) n[2]++;
                return ok;
            }
            @Override public void log(String s) { System.out.println("  engine: " + s); }
        });
        eng.callsign = "G3-PILOT";
        cl[0] = new TakClient(eng.uid, new TakClient.Listener() {
            @Override public void onEvent(Cot.Event e) { eng.onCot(e, System.currentTimeMillis()); }
            @Override public void onState(int s, String d) { eng.onLink(s); System.out.println("  server: " + d); }
        });
        cl[0].callsign = eng.callsign;
        cl[0].start(host, port);
        long start = System.currentTimeMillis();
        int fi = 0, seq = 0;
        StringBuilder outs = new StringBuilder();
        double[][] script = {{8, 0}, {14, 1}, {20, 2}, {40, 3}}; // s after start: mark hostile, quick chat, beacon on, beacon off
        int si = 0;
        boolean sos = false;
        while (true) {
            long now = System.currentTimeMillis();
            double el = (now - start) / 1000.0;
            if (el > secs) break;
            clock[0] = t0 + el;
            while (fi + 1 < fl.size() && fl.get(fi + 1)[0] <= clock[0]) fi++;
            double[] f = fl.get(fi);
            double lat = lat0 + f[1] / 111320.0, lon = lon0 + f[2] / (111320.0 * Math.cos(Math.toRadians(lat0)));
            double hdg = ((f[7] % 360) + 360) % 360;
            if (si < script.length && el >= script[si][0]) { // what tak.c writes when the pilot uses the menu (format from a real run)
                int k = (int) script[si++][1];
                seq++;
                if (k == 0) outs.append(String.format(Locale.US, "X tak out %d %.1f mark m1 h %.7f %.7f HOSTILE 1\n", seq, clock[0], lat + 0.0012, lon + 0.0009));
                if (k == 1) outs.append(String.format(Locale.US, "X tak out %d %.1f chat EYES ON TARGET\n", seq, clock[0]));
                if (k == 2) { sos = true; outs.append(String.format(Locale.US, "X tak out %d %.1f sos 1\n", seq, clock[0])); }
                if (k == 3) { sos = false; outs.append(String.format(Locale.US, "X tak out %d %.1f sos 0\n", seq, clock[0])); }
            }
            String status = String.format(Locale.US, "T %.1f\nX tak at %.7f %.7f %.1f %.1f %.1f %.1f %.0f\nX tak st %d %d %d %.1f\n%s",
                    clock[0], lat, lon, f[3], f[4], f[5], f[6], hdg, eng.contacts.size(), cl[0].state, sos ? 1 : 0, clock[0], outs);
            eng.onStatus(status, now);
            eng.tick(now, true);
            Thread.sleep(500);
        }
        feed.close();
        int fr = 0, ho = 0, other = 0;
        synchronized (eng) {
            for (Engine.Contact c : eng.contacts.values()) { if (c.aff == 'f') fr++; else if (c.aff == 'h') ho++; else other++; }
            System.out.printf(Locale.US, "contacts %d (friendly %d, hostile %d, other %d), chat lines %d%n", eng.contacts.size(), fr, ho, other, eng.chat.size());
            for (Engine.Chat m : eng.chat) System.out.println("  chat  " + m.from + ": " + m.text);
        }
        System.out.printf(Locale.US, "server events in %d, out %d (engine sent %d); feed lines %d, longest %d bytes%n", cl[0].rxEvents, cl[0].txEvents, n[2], n[0], n[1]);
        cl[0].stop();
        System.exit(0);
    }
}
