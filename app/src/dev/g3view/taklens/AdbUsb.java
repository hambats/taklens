package dev.g3view.taklens;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * Minimal ADB host client over Android's USB host API (no adb binary, no root).
 * Speaks the ADB transport protocol directly to the goggles' adbd. The Goggles 3 runs adbd as
 * root with ro.adb.secure unset, so CNXN is answered without AUTH.
 *
 * Message: 24-byte LE header {command, arg0, arg1, data_length, data_crc32 (byte sum), magic}
 * followed by data_length bytes of payload in a separate bulk transfer.
 */
final class AdbUsb {
    static final int A_CNXN = 0x4e584e43, A_OPEN = 0x4e45504f, A_OKAY = 0x59414b4f,
            A_CLSE = 0x45534c43, A_WRTE = 0x45545257, A_AUTH = 0x48545541;
    static final int VERSION = 0x01000000, MAXDATA = 256 * 1024;
    private static final int TIMEOUT_MS = 3000;

    private final UsbDeviceConnection conn;
    private final UsbInterface intf;
    private final UsbEndpoint in, out;
    private int nextLocalId = 1;
    String banner = "";

    static final class Msg {
        int cmd, arg0, arg1;
        byte[] data;
        @Override public String toString() {
            return name(cmd) + "(" + arg0 + "," + arg1 + ") " + (data == null ? 0 : data.length) + " B";
        }
    }

    static String name(int c) {
        return new String(new byte[]{(byte) c, (byte) (c >> 8), (byte) (c >> 16), (byte) (c >> 24)},
                StandardCharsets.US_ASCII);
    }

    /** ADB interface: class 0xff, subclass 0x42, protocol 0x01. */
    static UsbInterface findAdbInterface(UsbDevice d) {
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface f = d.getInterface(i);
            if (f.getInterfaceClass() == 0xff && f.getInterfaceSubclass() == 0x42
                    && f.getInterfaceProtocol() == 0x01) return f;
        }
        return null;
    }

    AdbUsb(UsbDeviceConnection conn, UsbInterface intf) throws IOException {
        this.conn = conn;
        this.intf = intf;
        UsbEndpoint i = null, o = null;
        for (int k = 0; k < intf.getEndpointCount(); k++) {
            UsbEndpoint e = intf.getEndpoint(k);
            if (e.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
            if (e.getDirection() == UsbConstants.USB_DIR_IN) i = e; else o = e;
        }
        if (i == null || o == null) throw new IOException("ADB interface has no bulk in/out pair");
        in = i;
        out = o;
        if (!conn.claimInterface(intf, true)) throw new IOException("claimInterface failed");
    }

    void close() {
        conn.releaseInterface(intf);
    }

    private void writeAll(byte[] b) throws IOException {
        int off = 0;
        while (off < b.length) {
            int n = Math.min(b.length - off, 16384);
            int w = conn.bulkTransfer(out, b, off, n, TIMEOUT_MS);
            if (w < 0) throw new IOException("bulk OUT failed");
            off += w;
        }
    }

    void send(int cmd, int arg0, int arg1, byte[] data) throws IOException {
        int len = data == null ? 0 : data.length;
        int sum = 0;
        for (int k = 0; k < len; k++) sum += data[k] & 0xff;
        ByteBuffer h = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
        h.putInt(cmd).putInt(arg0).putInt(arg1).putInt(len).putInt(sum).putInt(cmd ^ 0xffffffff);
        writeAll(h.array());
        if (len > 0) writeAll(data);
    }

    /*
     * IN reads ask for what is still needed, rounded up to whole packets. A bigger request doesn't end at a
     * payload that is an exact number of packets (adbd sends no zero-length packet): it waits for the next
     * message, and on timeout Android throws the data away ("bulk IN failed/timeout after 0/14336 B"). One
     * transfer can still carry more than asked for (header and payload in one write): the surplus stays in
     * rx for the next read instead of being dropped ("bad ADB magic"). Each such error used to reconnect.
     */
    private final byte[] rx = new byte[MAXDATA + 1024];
    private int rxPos, rxEnd;

    private byte[] readExactly(int n, int timeout) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            if (rxPos == rxEnd) {
                rxPos = rxEnd = 0;
                int mps = Math.max(64, in.getMaxPacketSize());
                int want = Math.min(rx.length / mps * mps, (n - off + mps - 1) / mps * mps);
                int r = conn.bulkTransfer(in, rx, 0, want, timeout);
                if (r < 0 && off == 0 && n == 24) throw new Idle(); // no message started: still in sync
                if (r < 0) throw new IOException("bulk IN failed/timeout after " + off + "/" + n + " B");
                rxEnd = r;
            }
            int take = Math.min(rxEnd - rxPos, n - off);
            System.arraycopy(rx, rxPos, buf, off, take);
            rxPos += take;
            off += take;
        }
        return buf;
    }

    /**
     * Next message for a caller. Messages for a listening stream (see listen) are handled here on the way:
     * OKAYed, handed to its sink, and not returned (only its OKAY and CLSE are), so a live video stream keeps flowing while
     * shell commands run on the same connection.
     */
    Msg recv(int timeout) throws IOException {
        while (true) {
            Msg m = recvRaw(timeout);
            if (m.cmd == A_CNXN || !route(m)) return m;
        }
    }

    /** Wait up to timeout for one message and route it to a listener; anything else is dropped. */
    void pump(int timeout) throws IOException {
        try { route(recvRaw(timeout)); } catch (Idle e) { /* quiet link: nothing to route yet */ }
    }

    /** No message started within the timeout (the link is fine, just quiet). */
    static final class Idle extends IOException {
        Idle() { super("no ADB message within the timeout"); }
    }

    private final java.util.Map<Integer, DataSink> listeners = new java.util.HashMap<>();

    private boolean route(Msg m) throws IOException {
        DataSink sink = listeners.get(m.arg1);
        if (sink == null) return false;
        if (m.cmd == A_WRTE) {
            send(A_OKAY, m.arg1, m.arg0, null);
            sink.onData(m.data);
        } else if (m.cmd == A_CLSE) {
            listeners.remove(m.arg1);
            sink.onData(null); // end of stream
            return false; // also to the caller: write() on this stream must see it, not wait for an OKAY forever
        } else if (m.cmd == A_OKAY) {
            return false; // the OKAY for our own WRTE on a listened stream (the command feed): write() waits for it
        }
        return true;
    }

    /** OPEN a service (e.g. "exec:..." for raw binary output) whose data all goes to sink; null = end. */
    Stream listen(String service, DataSink sink) throws IOException {
        Stream s = open(service, 5000);
        listeners.put(s.local, sink);
        return s;
    }

    void unlisten(Stream s) {
        if (s == null) return;
        listeners.remove(s.local);
        closeStream(s);
    }

    private Msg recvRaw(int timeout) throws IOException {
        ByteBuffer h = ByteBuffer.wrap(readExactly(24, timeout)).order(ByteOrder.LITTLE_ENDIAN);
        Msg m = new Msg();
        m.cmd = h.getInt();
        m.arg0 = h.getInt();
        m.arg1 = h.getInt();
        int len = h.getInt();
        h.getInt(); // checksum (not verified)
        int magic = h.getInt();
        if (magic != (m.cmd ^ 0xffffffff)) throw new IOException("bad ADB magic for " + name(m.cmd));
        m.data = len > 0 ? readExactly(len, timeout) : new byte[0];
        return m;
    }

    /** CNXN handshake; returns the device banner. */
    String connect() throws IOException {
        // After an interrupted session adbd drops the first CNXN while it tears the old transport
        // down, so resend it a few times.
        // If the previous host died mid-transfer (app killed), adbd can stay wedged for 20-30 s,
        // so keep trying for up to 40 s, re-claiming the interface to flush stale transfers.
        long end = System.currentTimeMillis() + 40000;
        for (int attempt = 1; System.currentTimeMillis() < end; attempt++) {
            try {
                return connectOnce();
            } catch (IOException e) {
                trace("CNXN attempt " + attempt + " failed: " + e.getMessage());
                conn.releaseInterface(intf);
                try { Thread.sleep(500); } catch (InterruptedException ie) { throw new IOException("interrupted"); }
                conn.claimInterface(intf, true);
                byte[] junk = new byte[16384];
                while (conn.bulkTransfer(in, junk, junk.length, 50) > 0) { }  // drain stale IN data
                rxPos = rxEnd = 0;
            }
        }
        throw new IOException("no CNXN reply within 40 s (goggles adbd stuck: replug or restart them)");
    }

    private String connectOnce() throws IOException {
        send(A_CNXN, VERSION, MAXDATA, "host::g3ar\0".getBytes(StandardCharsets.US_ASCII));
        for (int tries = 0; tries < 8; tries++) {
            Msg m = recv(TIMEOUT_MS);
            if (m.cmd == A_CNXN) {
                devMaxData = m.arg1;
                banner = new String(m.data, StandardCharsets.UTF_8).trim();
                return banner;
            }
            if (m.cmd == A_AUTH) throw new IOException("device asked for AUTH (ro.adb.secure is set?)");
        }
        throw new IOException("no CNXN reply");
    }

    interface Tracer { void trace(String s); }
    Tracer tracer;
    private int traceCount;

    private void trace(String s) {
        traceCount++;
        if (tracer != null) tracer.trace("adb: " + s);
    }

    /** Device's max payload from its CNXN reply (arg1); we stay well under it. */
    private int devMaxData = 4096;

    /**
     * Push a file with the adb "sync:" service: SEND "<path>,<mode>" then DATA chunks (<= 64 KiB),
     * then DONE <mtime>; the device answers OKAY or FAIL <reason>.
     */
    void push(byte[] content, String remotePath, int mode) throws IOException {
        int local = nextLocalId++;
        send(A_OPEN, local, 0, "sync:\0".getBytes(StandardCharsets.US_ASCII));
        Msg m;
        do {  // skip anything that isn't the reply for this stream (e.g. a late CLSE from a shell)
            m = recv(TIMEOUT_MS);
            trace("sync open <- " + m);
        } while (!(m.arg1 == local && (m.cmd == A_OKAY || m.cmd == A_CLSE)));
        if (m.cmd != A_OKAY) throw new IOException("sync: open refused: " + m);
        int remote = m.arg0;
        // Old-protocol (v0x01000000) peers are limited to 4 KiB payloads; the 8-byte DATA header counts.
        // 4000 B data + 8 B header = 4008 B: never a multiple of the 512 B USB packet size, so the
        // device's read completes without needing a zero-length packet (4096 B DATA stalled adbd).
        int chunk = Math.min(4000, devMaxData - 8);
        trace("push " + remotePath + ": " + content.length + " B, device maxdata " + devMaxData + ", chunk " + chunk);

        ByteArrayOutputStream pkt = new ByteArrayOutputStream();
        byte[] spec = (remotePath + "," + mode).getBytes(StandardCharsets.UTF_8);
        syncHeader(pkt, "SEND", spec.length);
        pkt.write(spec);
        writeStream(local, remote, pkt.toByteArray());
        for (int off = 0; off < content.length; off += chunk) {
            int n = Math.min(chunk, content.length - off);
            pkt.reset();
            syncHeader(pkt, "DATA", n);
            pkt.write(content, off, n);
            writeStream(local, remote, pkt.toByteArray());
        }
        pkt.reset();
        syncHeader(pkt, "DONE", (int) (System.currentTimeMillis() / 1000));
        writeStream(local, remote, pkt.toByteArray());

        // wait for the sync status ("OKAY" or "FAIL"+len+msg) in a WRTE
        long end = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < end) {
            Msg r = recv(TIMEOUT_MS);
            if (r.cmd == A_WRTE) {
                send(A_OKAY, local, remote, null);
                String st = new String(r.data, 0, Math.min(4, r.data.length), StandardCharsets.US_ASCII);
                if (st.equals("OKAY")) break;
                if (st.equals("FAIL")) throw new IOException("push failed: "
                        + new String(r.data, 8, Math.max(0, r.data.length - 8), StandardCharsets.UTF_8));
            }
        }
        pkt.reset();
        syncHeader(pkt, "QUIT", 0);
        writeStream(local, remote, pkt.toByteArray());
        send(A_CLSE, local, remote, null);
        drainUntilClose(local, 2000);
    }

    /** Pull a file with sync RECV: device answers DATA <len> chunks then DONE (or FAIL). */
    byte[] pull(String remotePath) throws IOException {
        int local = nextLocalId++;
        send(A_OPEN, local, 0, "sync:\0".getBytes(StandardCharsets.US_ASCII));
        Msg m;
        do { m = recv(TIMEOUT_MS); } while (!(m.arg1 == local && (m.cmd == A_OKAY || m.cmd == A_CLSE)));
        if (m.cmd != A_OKAY) throw new IOException("sync: open refused");
        int remote = m.arg0;
        ByteArrayOutputStream req = new ByteArrayOutputStream();
        byte[] p = remotePath.getBytes(StandardCharsets.UTF_8);
        syncHeader(req, "RECV", p.length);
        req.write(p);
        send(A_WRTE, local, remote, req.toByteArray());
        ByteArrayOutputStream raw = new ByteArrayOutputStream();   // sync byte stream from the device
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        int pos = 0;
        boolean done = false;
        long end = System.currentTimeMillis() + 60000;
        while (!done && System.currentTimeMillis() < end) {
            Msg r = recv(TIMEOUT_MS);
            if (r.arg1 != local) continue;
            if (r.cmd == A_OKAY) continue;
            if (r.cmd == A_CLSE) throw new IOException("sync closed during pull");
            if (r.cmd != A_WRTE) continue;
            raw.write(r.data);
            send(A_OKAY, local, remote, null);
            byte[] b = raw.toByteArray();
            while (b.length - pos >= 8) {
                String id = new String(b, pos, 4, StandardCharsets.US_ASCII);
                int len = (b[pos + 4] & 0xff) | (b[pos + 5] & 0xff) << 8 | (b[pos + 6] & 0xff) << 16 | (b[pos + 7] & 0xff) << 24;
                if (id.equals("DONE")) { done = true; break; }
                if (id.equals("FAIL")) {
                    if (b.length - pos - 8 < len) break;
                    throw new IOException("pull failed: " + new String(b, pos + 8, len, StandardCharsets.UTF_8));
                }
                if (!id.equals("DATA")) throw new IOException("unexpected sync id " + id);
                if (b.length - pos - 8 < len) break;   // wait for the rest of this chunk
                file.write(b, pos + 8, len);
                pos += 8 + len;
            }
        }
        if (!done) throw new IOException("pull timed out");
        ByteArrayOutputStream q = new ByteArrayOutputStream();
        syncHeader(q, "QUIT", 0);
        send(A_WRTE, local, remote, q.toByteArray());
        send(A_CLSE, local, remote, null);
        drainUntilClose(local, 2000);
        return file.toByteArray();
    }

    private static void syncHeader(ByteArrayOutputStream o, String id, int v) {
        o.write(id.charAt(0)); o.write(id.charAt(1)); o.write(id.charAt(2)); o.write(id.charAt(3));
        o.write(v); o.write(v >> 8); o.write(v >> 16); o.write(v >> 24);
    }

    /** WRTE one payload on a stream and wait for its OKAY (flow control). */
    private void writeStream(int local, int remote, byte[] data) throws IOException {
        send(A_WRTE, local, remote, data);
        long end = System.currentTimeMillis() + 10000;
        while (System.currentTimeMillis() < end) {
            Msg m = recv(TIMEOUT_MS);
            if (traceCount < 12) trace("wrte(" + local + "->" + remote + ", " + data.length + " B) <- " + m);
            if (m.cmd == A_OKAY && m.arg1 == local) return;
            if (m.cmd == A_CLSE && m.arg1 == local) throw new IOException("stream closed by device");
            if (m.cmd == A_WRTE && m.arg1 == local) {  // early status (e.g. FAIL)
                send(A_OKAY, local, remote, null);
                String st = new String(m.data, 0, Math.min(4, m.data.length), StandardCharsets.US_ASCII);
                if (st.equals("FAIL")) throw new IOException("push failed: "
                        + new String(m.data, 8, Math.max(0, m.data.length - 8), StandardCharsets.UTF_8));
            }
        }
        throw new IOException("no OKAY for WRTE");
    }

    private void drainUntilClose(int local, int ms) {
        long end = System.currentTimeMillis() + ms;
        try {
            while (System.currentTimeMillis() < end) {
                Msg m = recv(500);
                if (m.cmd == A_CLSE && m.arg1 == local) return;
            }
        } catch (IOException ignored) { }
    }

    // ---------------------------------------------------------------- byte streams (e.g. "tcp:5800")

    static final class Stream { int local, remote; boolean closed; }
    interface DataSink { void onData(byte[] data); }

    /** OPEN a service stream and wait for the device's OKAY. */
    Stream open(String service, int timeoutMs) throws IOException {
        Stream s = new Stream();
        s.local = nextLocalId++;
        send(A_OPEN, s.local, 0, (service + "\0").getBytes(StandardCharsets.UTF_8));
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            Msg m = recv(TIMEOUT_MS);
            if (m.arg1 != s.local) continue;
            if (m.cmd == A_OKAY) { s.remote = m.arg0; return s; }
            if (m.cmd == A_CLSE) throw new IOException(service + " refused (nothing listening?)");
        }
        throw new IOException(service + ": no OKAY");
    }

    /**
     * Write bytes on a stream. Splits into WRTE payloads that fit the device's max and are never an
     * exact multiple of 512 B (this adbd stalls on those). Waits for each OKAY (ADB flow control);
     * device data arriving meanwhile (e.g. g3view acks) goes to the sink and is OKAYed.
     */
    void write(Stream s, byte[] b, int off, int len, DataSink sink) throws IOException {
        int max = Math.min(devMaxData, 256 * 1024) - 1;
        while (len > 0) {
            int n = Math.min(len, max);
            if (n % 512 == 0) n -= 1;
            byte[] piece = new byte[n];
            System.arraycopy(b, off, piece, 0, n);
            send(A_WRTE, s.local, s.remote, piece);
            while (true) {
                Msg m = recv(5000);
                if (m.arg1 != s.local) continue;
                if (m.cmd == A_OKAY) break;
                if (m.cmd == A_WRTE) {
                    send(A_OKAY, s.local, s.remote, null);
                    if (sink != null) sink.onData(m.data);
                } else if (m.cmd == A_CLSE) {
                    s.closed = true;
                    throw new IOException("stream closed by device (g3view exited?)");
                }
            }
            off += n;
            len -= n;
        }
    }

    void closeStream(Stream s) {
        if (s == null || s.closed) return;
        try { send(A_CLSE, s.local, s.remote, null); } catch (IOException ignored) { }
        s.closed = true;
    }

    /** Run "shell:<cmd>" and return its output (stdout+stderr). */
    String shell(String cmd, int totalTimeoutMs) throws IOException {
        int local = nextLocalId++;
        send(A_OPEN, local, 0, ("shell:" + cmd + "\0").getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        int remote = 0;
        long end = System.currentTimeMillis() + totalTimeoutMs;
        while (System.currentTimeMillis() < end) {
            Msg m = recv((int) Math.max(200, end - System.currentTimeMillis()));
            if (m.arg1 != local && m.cmd != A_CNXN) continue;  // not our stream
            if (m.cmd == A_OKAY) {
                remote = m.arg0;
            } else if (m.cmd == A_WRTE) {
                remote = m.arg0;
                outBuf.write(m.data);
                send(A_OKAY, local, remote, null);
            } else if (m.cmd == A_CLSE) {
                if (remote != 0) send(A_CLSE, local, remote, null);
                return outBuf.toString("UTF-8");
            }
        }
        throw new IOException("shell timed out; partial output: " + outBuf.toString("UTF-8"));
    }
}
