package dev.g3view.taklens;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * DJI DUML v1 framing, ported from dji-goggles3-display-unit/goggles_tool/protocol/duss.py.
 * 0x55 | len(10 bit) + version bits | crc8(header) | body | crc16(LE)
 * Header CRC: reflected CRC-8 poly 0x8C, init 0x77. Packet CRC: reflected CRC-16 poly 0x8408, init 0x3692.
 */
final class Duml {
    private static final int[] T8 = new int[256];
    private static final int[] T16 = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int c = i;
            for (int k = 0; k < 8; k++) c = (c & 1) != 0 ? (c >>> 1) ^ 0x8C : c >>> 1;
            T8[i] = c & 0xFF;
            int d = i;
            for (int k = 0; k < 8; k++) d = (d & 1) != 0 ? (d >>> 1) ^ 0x8408 : d >>> 1;
            T16[i] = d & 0xFFFF;
        }
    }

    static int crc8(byte[] b, int off, int len) {
        int c = 0x77;
        for (int i = off; i < off + len; i++) c = T8[(c ^ b[i]) & 0xFF];
        return c & 0xFF;
    }

    static int crc16(byte[] b, int off, int len) {
        int c = 0x3692;
        for (int i = off; i < off + len; i++) c = ((c >>> 8) & 0xFF) ^ T16[(c ^ b[i]) & 0xFF];
        return c & 0xFFFF;
    }

    /** body = src, dst, seq lo, seq hi, ack/type, cmd_set, cmd_id, payload... */
    static byte[] pack(byte[] body) {
        int total = 4 + body.length + 2;
        byte[] p = new byte[total];
        p[0] = 0x55;
        p[1] = (byte) (total & 0xFF);
        p[2] = (byte) ((1 << 2) | ((total >> 8) & 0x03));
        p[3] = (byte) crc8(p, 0, 3);
        System.arraycopy(body, 0, p, 4, body.length);
        int c = crc16(p, 0, total - 2);
        p[total - 2] = (byte) (c & 0xFF);
        p[total - 1] = (byte) (c >> 8);
        return p;
    }

    static byte[] cmd(int src, int dst, int seq, int ack, int cmdSet, int cmdId, int... payload) {
        byte[] b = new byte[7 + payload.length];
        b[0] = (byte) src; b[1] = (byte) dst;
        b[2] = (byte) (seq & 0xFF); b[3] = (byte) ((seq >> 8) & 0xFF);
        b[4] = (byte) ack; b[5] = (byte) cmdSet; b[6] = (byte) cmdId;
        for (int i = 0; i < payload.length; i++) b[7 + i] = (byte) payload[i];
        return pack(b);
    }

    /** DJI Assistant's read-only init handshake (same frames as retail_root/enable_adb.py). */
    static List<byte[]> assistantHandshake() {
        List<byte[]> out = new ArrayList<>();
        out.add(cmd(0x2A, 0x1F, 0x2710, 0x40, 0x00, 0x01));
        out.add(cmd(0x2A, 0x5C, 0x2711, 0x40, 0x00, 0x51, 0x04));
        out.add(cmd(0x2A, 0x9C, 0x2712, 0x42, 0x00, 0x32, 0x00));
        out.add(cmd(0x2A, 0x9C, 0x2713, 0x42, 0x00, 0x32, 0x31, 0x31, 0x00, 0x00, 0x00));
        for (int i = 0; i < 24; i++)
            out.add(cmd(0x2A, 0xBC, 0x2714 + i, 0x40, 0x00, 0x4F, 0x01, 0x00, i, 0x00, 0x00, 0xE8, 0x03, 0x00, 0x00));
        return out;
    }

    /**
     * DJI's accessory-link ("LogicLink") wrapper, observed 2026-11-29 on Goggles 3 fw 1600:
     * 55 CC 49 57 | u32 LE length of the DUML frame | DUML frame.
     */
    static byte[] wrap(byte[] duml) {
        byte[] w = new byte[8 + duml.length];
        w[0] = 0x55; w[1] = (byte) 0xCC; w[2] = 0x49; w[3] = 0x57;
        int n = duml.length;
        w[4] = (byte) n; w[5] = (byte) (n >> 8); w[6] = (byte) (n >> 16); w[7] = (byte) (n >> 24);
        System.arraycopy(duml, 0, w, 8, n);
        return w;
    }

    static String hex(byte[] b, int off, int len) {
        StringBuilder s = new StringBuilder(len * 2);
        for (int i = off; i < off + len; i++) s.append(String.format("%02x", b[i] & 0xFF));
        return s.toString();
    }

    /** Known-good vectors from enable_adb.py's selftest(). Returns null if all pass. */
    static String selftest() {
        String[][] v = {
            {hex(cmd(0x2A, 0x1B, 0x2711, 0x40, 0x07, 0x64, 0x01)), "550e04662a1b112740076401349d"},
            {hex(cmd(0x2A, 0x1B, 0x2711, 0x40, 0x00, 0x01)), "550d04332a1b11274000012a51"},
            {hex(assistantHandshake().get(0)), "550d04332a1f1027400001c24a"},
            {hex(assistantHandshake().get(4)), "551604fc2abc142740004f0100000000e80300005a6f"},
        };
        for (String[] t : v) if (!t[0].equals(t[1])) return "got " + t[0] + " want " + t[1];
        return null;
    }

    static String hex(byte[] b) { return hex(b, 0, b.length); }

    /** Split a byte stream into DUML frames; leftover bytes stay in buf. */
    static final class Splitter {
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();

        List<byte[]> feed(byte[] data, int n, List<String> junk) {
            buf.write(data, 0, n);
            byte[] b = buf.toByteArray();
            List<byte[]> frames = new ArrayList<>();
            int i = 0;
            while (i + 4 <= b.length) {
                if ((b[i] & 0xFF) != 0x55) {
                    int j = i;
                    while (j < b.length && (b[j] & 0xFF) != 0x55) j++;
                    junk.add(hex(b, i, Math.min(j - i, 64)) + (j - i > 64 ? "..." : ""));
                    i = j;
                    continue;
                }
                int len = (b[i + 1] & 0xFF) | ((b[i + 2] & 0x03) << 8);
                if (len < 13 || crc8(b, i, 3) != (b[i + 3] & 0xFF)) { junk.add("bad hdr @" + i); i++; continue; }
                if (i + len > b.length) break;
                byte[] f = new byte[len];
                System.arraycopy(b, i, f, 0, len);
                frames.add(f);
                i += len;
            }
            buf.reset();
            buf.write(b, i, b.length - i);
            return frames;
        }
    }

    static String describe(byte[] f) {
        int len = f.length;
        boolean ok = crc16(f, 0, len - 2) == ((f[len - 2] & 0xFF) | ((f[len - 1] & 0xFF) << 8));
        int src = f[4] & 0xFF, dst = f[5] & 0xFF, seq = (f[6] & 0xFF) | ((f[7] & 0xFF) << 8);
        int ack = f[8] & 0xFF, set = f[9] & 0xFF, id = f[10] & 0xFF;
        StringBuilder txt = new StringBuilder();
        for (int i = 11; i < len - 2; i++) {
            int c = f[i] & 0xFF;
            txt.append(c >= 0x20 && c < 0x7F ? (char) c : '.');
        }
        return String.format("DUML %s %02x->%02x seq %04x ack %02x set %02x id %02x len %d |%s|",
                ok ? "ok " : "BADCRC", src, dst, seq, ack, set, id, len, txt);
    }
}
