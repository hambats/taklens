package dev.g3view.taklens;

import android.content.res.AssetManager;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * Goggles setup from the Android device. The root, SELinux, deploy and start steps are G3AR's own (g3arapp's
 * Goggles.java, flown since 2026-12-04), unchanged apart from the folder on the goggles (/data/local/tmp/taklens,
 * so G3AR's install is left alone) and the files pushed. Root and SELinux last until the goggles restart; DJI's
 * firmware is not changed. Root is sent only to verified firmware.
 */
final class Goggles {
    interface Log { void log(String s); }

    static final int VID = 0x2CA3, PID = 0x0020;
    static final String DIR = "/data/local/tmp/taklens";
    /** pushed from the APK's assets on every start (course.txt, .best and flights/ on the goggles are kept) */
    static final String[] FILES = {"g3ar", "g3ar.sh", "g3arhook.so", "g3feed"};

    /** kernel release -> {selinux_state phys, expected avc VA, expected ss VA}; from /dev/mem kallsyms dumps. */
    static final Map<String, String[]> KNOWN = new HashMap<>();
    static {
        KNOWN.put("5.4.123-rt59-g9f5c230d0af7-ab29020", new String[]{"17b6648", "ffffffc0117ad628", "ffffffc0117bb2d0"}); // fw 1300
        KNOWN.put("5.4.123-rt59-g4d0cc6697013-ab38460", new String[]{"17b6648", "ffffffc0117ad628", "ffffffc0117bb2d0"}); // fw 1600
    }

    /** goggles firmware (the handshake's formal version) that root and the SELinux step were verified on; nothing
     *  is sent to goggles with any other firmware, so the check comes before root, not after it */
    static final java.util.Set<String> VERIFIED_FW = new java.util.HashSet<>(java.util.Arrays.asList("01.00.1300", "01.00.1600"));
    static final String FW_REFUSED = "is not on the verified list: not unlocking";

    static UsbDevice find(UsbManager usb) {
        for (UsbDevice d : usb.getDeviceList().values())
            if (d.getVendorId() == VID && d.getProductId() == PID) return d;
        return null;
    }

    // ---------------------------------------------------------------- root (stock USB mode)

    /** Stock mode exposes the DUML pipe on a vendor interface with bulk OUT 0x04 / IN 0x85. */
    static UsbInterface findDumlInterface(UsbDevice d) {
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface f = d.getInterface(i);
            boolean o = false, in = false;
            for (int k = 0; k < f.getEndpointCount(); k++) {
                UsbEndpoint e = f.getEndpoint(k);
                if (e.getAddress() == 0x04) o = true;
                if (e.getAddress() == 0x85) in = true;
            }
            if (o && in) return f;
        }
        return null;
    }

    /**
     * DJI Assistant's read-only handshake, then 07/64 [01] ("engpc mode": USB becomes acm,adb with root
     * adbd). Returns true if the command was sent; the goggles then re-enumerate.
     */
    static boolean sendRoot(UsbManager usb, UsbDevice d, Log log) {
        UsbInterface f = findDumlInterface(d);
        if (f == null) { log.log("no DUML interface (0x04/0x85) on this USB config"); return false; }
        UsbDeviceConnection c = usb.openDevice(d);
        if (c == null) { log.log("openDevice failed"); return false; }
        try {
            if (!c.claimInterface(f, true)) { log.log("claim DUML interface failed"); return false; }
            UsbEndpoint out = null, in = null;
            for (int k = 0; k < f.getEndpointCount(); k++) {
                UsbEndpoint e = f.getEndpoint(k);
                if (e.getDirection() == UsbConstants.USB_DIR_IN) in = e; else out = e;
            }
            byte[] rx = new byte[65536];
            for (int k = 0; k < 15 && c.bulkTransfer(in, rx, rx.length, 100) > 0; k++) { } // drain
            ByteArrayOutputStream got = new ByteArrayOutputStream();
            for (byte[] p : Duml.assistantHandshake()) {
                c.bulkTransfer(out, p, p.length, 2000);
                int n = c.bulkTransfer(in, rx, rx.length, 80);
                if (n > 0) got.write(rx, 0, n);
                if (got.toString().contains("</dji>")) break;
            }
            String text = got.toString().replaceAll("[^\\x20-\\x7e]", " ");
            boolean alive = text.contains("</dji>");
            log.log("handshake: " + got.size() + " B" + (alive ? "" : ", no answer (goggles still booting?)"));
            int fi = text.indexOf("formal=\"");
            String fw = fi >= 0 ? text.substring(fi + 8, Math.min(text.length(), fi + 20)).split("\"")[0].trim() : "";
            if (fi >= 0) log.log("firmware " + fw);
            if (!alive) return false;
            if (!VERIFIED_FW.contains(fw)) { // before anything is sent that changes the goggles
                log.log("firmware " + (fw.isEmpty() ? "(not reported)" : fw) + " " + FW_REFUSED);
                return false;
            }
            byte[] en = Duml.cmd(0x2A, 0x1B, 0x2711, 0x40, 0x07, 0x64, 0x01);
            int w = c.bulkTransfer(out, en, en.length, 2000);
            log.log("root command sent; goggles USB re-connects");
            return w == en.length;
        } finally {
            c.close();
        }
    }

    // ---------------------------------------------------------------- SELinux

    private static String read32(AdbUsb adb, long addr) throws IOException {
        String v = adb.shell(String.format("/sbin/busybox devmem 0x%x 32", addr), 5000).trim();
        if (!v.matches("0x[0-9A-Fa-f]{8}")) throw new IOException("devmem read failed: " + v);
        return v.substring(2).toLowerCase();
    }

    /** Checks a known kernel, the live enforcing word and both pointers; on any mismatch, no write. */
    static boolean selinuxPermissive(AdbUsb adb, Log log) throws IOException {
        if ("0".equals(adb.shell("cat /sys/fs/selinux/enforce", 5000).trim())) { log.log("SELinux already permissive"); return true; }
        String kernel = adb.shell("uname -r", 5000).trim();
        String[] k = KNOWN.get(kernel);
        if (k == null) { log.log("kernel " + kernel + " is not in the verified table: NOT writing"); return false; }
        long st = Long.parseLong(k[0], 16);
        String word = read32(adb, st);
        String avc = read32(adb, st + 20) + read32(adb, st + 16);
        String ss = read32(adb, st + 28) + read32(adb, st + 24);
        if (!avc.equals(k[1]) || !ss.equals(k[2])) { log.log("selinux_state pointers mismatch: NOT writing"); return false; }
        if (!word.equals("01000100")) { log.log("unexpected enforcing word 0x" + word + ": NOT writing"); return false; }
        adb.shell(String.format("/sbin/busybox devmem 0x%x 8 0x00", st + 1), 5000);
        boolean ok = "0".equals(adb.shell("cat /sys/fs/selinux/enforce", 5000).trim());
        log.log(ok ? "SELinux permissive" : "SELinux write did not take");
        return ok;
    }

    // ---------------------------------------------------------------- deploy + start

    static byte[] asset(AssetManager am, String name) throws IOException {
        try (InputStream in = am.open(name)) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[65536];
            int n;
            while ((n = in.read(b)) > 0) o.write(b, 0, n);
            return o.toByteArray();
        }
    }

    /**
     * Push g3ar, g3ar.sh and the hook; skip a file whose size and md5 already match. Then any data files the
     * app keeps for the goggles in extra (a private build's data files, say), the same way; null or empty: none.
     */
    static void deploy(AdbUsb adb, AssetManager am, java.io.File extra, Log log) throws IOException {
        adb.shell("mkdir -p " + DIR + "/flights", 5000);
        int pushed = 0;
        for (String name : FILES) {
            byte[] b = asset(am, name);
            String have = adb.shell("md5sum " + DIR + "/" + name + " 2>/dev/null", 5000).trim();
            if (have.startsWith(md5(b))) continue;
            adb.push(b, DIR + "/" + name, 0100755);
            pushed++;
        }
        java.io.File[] more = extra == null ? null : extra.listFiles();
        if (more != null)
            for (java.io.File f : more) {
                if (!f.isFile() || !f.getName().matches("[A-Za-z0-9._-]+")) continue;
                byte[] b = java.nio.file.Files.readAllBytes(f.toPath());
                String have = adb.shell("md5sum " + DIR + "/" + f.getName() + " 2>/dev/null", 5000).trim();
                if (have.startsWith(md5(b))) continue;
                adb.push(b, DIR + "/" + f.getName(), 0100644);
                log.log("pushed " + f.getName() + " (" + b.length / 1024 + " KB)");
                pushed++;
            }
        adb.shell("chmod 755 " + DIR + "/g3ar " + DIR + "/g3ar.sh " + DIR + "/g3feed", 5000); // this adbd ignores the SEND mode
        log.log(pushed == 0 ? "TAK Lens already up to date on the goggles" : "pushed " + pushed + " file(s) to the goggles");
    }

    /** Push one file from the APK if it differs (live view needs only g3cap). */
    static void ensure(AdbUsb adb, AssetManager am, String name) throws IOException {
        byte[] b = asset(am, name);
        String have = adb.shell("md5sum " + DIR + "/" + name + " 2>/dev/null", 5000).trim();
        if (have.startsWith(md5(b))) return;
        adb.shell("mkdir -p " + DIR, 5000);
        adb.push(b, DIR + "/" + name, 0100755);
        adb.shell("chmod 755 " + DIR + "/" + name, 5000);
    }

    static String md5(byte[] b) {
        try {
            byte[] h = java.security.MessageDigest.getInstance("MD5").digest(b);
            StringBuilder s = new StringBuilder();
            for (byte x : h) s.append(String.format("%02x", x));
            return s.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            return "-";
        }
    }

    /** Another display program (another app's renderer, or g3ar itself) running, or "" if none. */
    static String displayOwner(AdbUsb adb) throws IOException {
        return adb.shell("for p in g3view g3st3d g3ar; do [ -n \"$(pidof $p)\" ] && echo $p; done", 5000).trim();
    }

    /** Start g3ar.sh detached (it beeps 10 times, then draws for secs). */
    static void start(AdbUsb adb, int secs, Log log) throws IOException {
        // the sleep keeps this adb shell open until setsid has detached; without it adbd tears the
        // session down first and the new process dies with it
        adb.shell("cd " + DIR + "; setsid sh -c 'echo $$ > /acct/cgroup.procs; sh g3ar.sh " + secs
                + "' </dev/null >/dev/null 2>&1 & sleep 2", 8000);
        log.log("HUD starting: 10 beeps in the goggles, then it draws (" + secs / 60 + " min)");
    }
}
