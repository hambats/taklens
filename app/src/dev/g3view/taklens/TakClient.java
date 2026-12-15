package dev.g3view.taklens;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;

/**
 * The connection to a TAK server: CoT XML over plain TCP (a server's "TCP 8087"-style streaming input). Connects,
 * reconnects (1 s rising to 10 s), sends a ping every 15 s and starts over when the server has been silent for 50 s.
 * No Android classes.
 */
final class TakClient {
    interface Listener {
        void onEvent(Cot.Event e);
        /** 0 off, 1 connecting, 2 up; detail says why it changed. */
        void onState(int state, String detail);
    }

    private final Listener listener;
    private final String uid;
    private final LinkedBlockingDeque<String> out = new LinkedBlockingDeque<>(400);
    private volatile Thread thread;
    private volatile Socket sock;
    private volatile boolean run;
    volatile int state;
    volatile String callsign = "";
    volatile long rxEvents, txEvents;

    TakClient(String uid, Listener l) { this.uid = uid; this.listener = l; }

    synchronized void start(String host, int port) {
        stop();
        run = true;
        Thread t = new Thread(() -> loop(host, port), "tak-client");
        thread = t;
        t.start();
    }

    synchronized void stop() {
        run = false;
        Thread t = thread;
        thread = null;
        Socket s = sock;
        if (s != null) try { s.close(); } catch (Exception ignored) { }
        if (t != null) t.interrupt();
        out.clear();
        set(0, "off");
    }

    /** Queue an event for the server; false when not connected (nothing is kept for later). */
    boolean send(String xml) {
        if (state != 2) return false;
        while (!out.offerLast(xml)) out.pollFirst();
        return true;
    }

    private void set(int s, String detail) {
        if (state == s && s != 1) return;
        state = s;
        listener.onState(s, detail);
    }

    private void loop(String host, int port) {
        Thread me = Thread.currentThread();
        int wait = 1000;
        while (run && thread == me) {
            set(1, "connecting to " + host + ":" + port);
            String why = "closed by the server";
            try (Socket s = new Socket()) {
                sock = s;
                s.connect(new InetSocketAddress(host, port), 5000);
                s.setKeepAlive(true);
                s.setTcpNoDelay(true);
                s.setSoTimeout(1000);
                out.clear();
                set(2, "connected to " + host + ":" + port);
                wait = 1000;
                final OutputStream os = s.getOutputStream();
                Thread w = new Thread(() -> {
                    try {
                        long lastPing = 0;
                        while (run && !s.isClosed()) {
                            String x = out.pollFirst(500, TimeUnit.MILLISECONDS);
                            long now = System.currentTimeMillis();
                            if (x == null && now - lastPing > 15000) { x = Cot.ping(uid, callsign, now); lastPing = now; }
                            if (x == null) continue;
                            os.write((x + "\n").getBytes(StandardCharsets.UTF_8));
                            os.flush();
                            txEvents++;
                        }
                    } catch (Exception e) {
                        try { s.close(); } catch (Exception ignored) { }
                    }
                }, "tak-client-tx");
                w.start();
                InputStream in = s.getInputStream();
                Cot.Splitter sp = new Cot.Splitter();
                byte[] b = new byte[16384];
                long lastRx = System.currentTimeMillis();
                while (run && thread == me) {
                    int n;
                    try { n = in.read(b); } catch (java.net.SocketTimeoutException t) { n = 0; }
                    if (n < 0) break;
                    long now = System.currentTimeMillis();
                    if (n == 0) {
                        if (now - lastRx > 50000) { why = "server silent for 50 s"; break; }
                        continue;
                    }
                    lastRx = now;
                    sp.feed(b, n, xml -> {
                        Cot.Event e = Cot.parse(xml);
                        if (e == null) return;
                        rxEvents++;
                        if (!e.type.startsWith("t-x-c-t")) listener.onEvent(e); // pings and pongs stop here
                    });
                }
                s.close();
                w.interrupt();
            } catch (java.net.UnknownHostException e) {
                why = "unknown host " + host;
            } catch (java.net.SocketTimeoutException e) {
                why = "no answer from " + host + " (address, Wi-Fi or firewall?)";
            } catch (java.net.ConnectException | java.net.NoRouteToHostException e) {
                String m = String.valueOf(e.getMessage());
                why = m.contains("REFUSED") || m.contains("refused") ? "refused: is the server running on port " + port + "?"
                        : "cannot reach " + host + " (Wi-Fi?)";
            } catch (Exception e) {
                why = state == 2 ? "connection lost" : e.getMessage() == null ? e.toString() : e.getMessage();
            }
            sock = null;
            if (!run || thread != me) break;
            set(1, why + "; retry in " + wait / 1000 + " s");
            try { Thread.sleep(wait); } catch (InterruptedException e) { break; }
            wait = Math.min(10000, wait * 2);
        }
    }
}
