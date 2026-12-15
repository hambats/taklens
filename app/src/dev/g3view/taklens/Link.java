package dev.g3view.taklens;

import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;

import java.io.IOException;

/**
 * The one adb connection to the goggles, shared by the poller, the live view and the buttons.
 * Anything that talks to adb holds {@link #lock}; {@link #sh} opens the connection when needed and drops it on
 * any error, so the next call reconnects. Same logic MainActivity had inline.
 */
final class Link {
    enum Conn { NONE, NO_PERMISSION, STOCK, ADB }

    final UsbManager usb;
    final Object lock = new Object();
    AdbUsb adb;
    private UsbDeviceConnection conn;

    Link(UsbManager usb) { this.usb = usb; }

    Conn state() {
        UsbDevice d = Goggles.find(usb);
        if (d == null) return Conn.NONE;
        if (!usb.hasPermission(d)) return Conn.NO_PERMISSION;
        return AdbUsb.findAdbInterface(d) == null ? Conn.STOCK : Conn.ADB;
    }

    /** Run a shell command on the shared connection, opening it if needed. */
    String sh(String cmd, int timeoutMs) throws Exception {
        synchronized (lock) {
            if (adb == null) {
                UsbDevice d = Goggles.find(usb);
                if (d == null || !usb.hasPermission(d) || AdbUsb.findAdbInterface(d) == null)
                    throw new IOException("goggles not ready");
                conn = usb.openDevice(d);
                if (conn == null) throw new IOException("openDevice failed");
                try { adb = new AdbUsb(conn, AdbUsb.findAdbInterface(d)); }
                catch (IOException e) { conn.close(); conn = null; throw e; } // claim failed: don't leak the connection
                try { adb.connect(); } catch (Exception e) { close(); throw e; }
            }
            try { return adb.shell(cmd, timeoutMs); }
            catch (Exception e) { close(); throw e; }
        }
    }

    void close() {
        synchronized (lock) {
            if (adb != null) adb.close();
            if (conn != null) conn.close();
            adb = null;
            conn = null;
        }
    }
}
