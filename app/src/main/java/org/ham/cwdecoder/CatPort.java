package org.ham.cwdecoder;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.util.Log;

import java.nio.charset.StandardCharsets;

/**
 * Yaesu CAT over the radio's Silicon Labs CP2105 USB serial chip.
 *
 * Sends the queries ID; FA; MD0; KP; RG0; and ONE set command: RG0nnn;
 * (RF gain, 0-255), only when the operator moves the app's RF gain slider.
 * Nothing that can tune, change mode or transmit. Finds the CAT port and baud rate by
 * trying each until the radio answers ID;.
 */
final class CatPort implements Runnable {
    static final int VID = 0x10C4, PID = 0xEA70;          // Yaesu: Silicon Labs CP2105
    static final int QMX_VID = 0x0483, QMX_PID = 0xA34C;  // QRP Labs QMX / QMX+

    /** Which CAT dialect this radio speaks. */
    static final int X6100_VID = 0x1A86, X6100_PID = 0x55D2;   // Xiegu X6100: WCH CH342 dual serial

    enum Kind { YAESU, KENWOOD, ICOM }

    final Kind kind;
    /** Radio name for the top bar. */
    volatile String radioName = "";
    /** True if the radio has an RF gain we can set (Yaesu). */
    volatile boolean hasRfGain;
    private UsbInterface cdcCtrl;
    private static final String TAG = AudioEngine.TAG;
    private static final int[] BAUDS = {38400, 9600, 19200, 4800, 115200};

    // read by the UI
    volatile long dialHz;          // 0 = unknown
    volatile char mode;            // Yaesu MD code ('3' = CW-U, '7' = CW-L ...), 0 = unknown
    volatile int pitchHz = 700;    // CW pitch from KP
    volatile String status = "Radio: looking for CAT…";
    volatile boolean ok;
    /** Radio's RF gain 0-255 as last read, -1 = unknown. */
    volatile int rfGain = -1;
    /** RF gain the operator asked for, -1 = none pending. */
    private volatile int wantRf = -1;
    /** Time of the last RF gain change from the app (to not fight the slider with stale reads). */
    volatile long rfSetAt;

    /** Asks the radio for this RF gain (0-255). The only command that changes anything. */
    void setRfGain(int v) {
        wantRf = Math.max(0, Math.min(255, v));
        rfSetAt = System.currentTimeMillis();
    }

    private final UsbManager um;
    private final UsbDevice dev;
    private volatile boolean running;
    private Thread thread;
    private UsbDeviceConnection conn;
    private UsbInterface intf;
    private UsbEndpoint in, out;
    private final byte[] rbuf = new byte[512];
    private final StringBuilder acc = new StringBuilder();

    CatPort(UsbManager um, UsbDevice dev) {
        this.um = um;
        this.dev = dev;
        if (dev.getVendorId() == VID && dev.getProductId() == PID) kind = Kind.YAESU;
        else if (dev.getVendorId() == X6100_VID && dev.getProductId() == X6100_PID) kind = Kind.ICOM;
        else kind = Kind.KENWOOD;
        if (kind == Kind.KENWOOD) pitchHz = 700;   // owner's QMX sidetone; the QMX has no pitch query
    }

    /** A radio we know how to talk to: Yaesu CP2105, or a QMX (USB CDC serial). */
    static UsbDevice find(UsbManager um) {
        for (UsbDevice d : um.getDeviceList().values()) {
            if (d.getVendorId() == VID && d.getProductId() == PID) return d;
            if (d.getVendorId() == QMX_VID && d.getProductId() == QMX_PID) return d;
            if (d.getVendorId() == X6100_VID && d.getProductId() == X6100_PID) return d;
        }
        return null;
    }

    void start() {
        running = true;
        thread = new Thread(this, "cat");
        thread.start();
    }

    void stop() {
        running = false;
        if (thread != null) {
            try {
                thread.join(1500);
            } catch (InterruptedException ignored) {
            }
            thread = null;
        }
        close();
    }

    // ------------------------------------------------------------------ CP210x

    private int ctl(int req, int value, byte[] data) {
        return conn.controlTransfer(0x41, req, value, intf.getId(), data, data == null ? 0 : data.length, 500);
    }

    private boolean openPort(int ifaceIdx, int baud) {
        close();
        conn = um.openDevice(dev);
        if (conn == null) return false;
        intf = dev.getInterface(ifaceIdx);
        if (!conn.claimInterface(intf, true)) return false;
        in = out = null;
        for (int i = 0; i < intf.getEndpointCount(); i++) {
            UsbEndpoint e = intf.getEndpoint(i);
            if (e.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
            if (e.getDirection() == UsbConstants.USB_DIR_IN) in = e;
            else out = e;
        }
        if (in == null || out == null) return false;
        ctl(0x00, 0x0001, null);                         // IFC_ENABLE
        byte[] b = {(byte) baud, (byte) (baud >> 8), (byte) (baud >> 16), (byte) (baud >> 24)};
        ctl(0x1E, 0, b);                                 // SET_BAUDRATE
        ctl(0x03, 0x0800, null);                         // 8 data bits, no parity, 1 stop
        ctl(0x07, 0x0300 | 0x0002, null);                // RTS on (CAT RTS handshake), DTR off
        ctl(0x12, 0x000F, null);                         // purge buffers
        return true;
    }

    /** QMX: USB CDC-ACM serial port (115200 8N1, DTR+RTS on, as PanQMX does). */
    private boolean openCdc() {
        return openCdc(0, 115200, 0x03);
    }

    /** Number of CDC serial ports on the device. */
    private int cdcPorts() {
        int n = 0;
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface f = dev.getInterface(i);
            if (f.getInterfaceClass() == UsbConstants.USB_CLASS_CDC_DATA && f.getAlternateSetting() == 0) n++;
        }
        return n;
    }

    /** Opens the {@code nth} CDC serial port. {@code lines}: bit 0 DTR, bit 1 RTS. */
    private boolean openCdc(int nth, int baud, int lines) {
        close();
        UsbInterface data = null, ctrl = null;
        int seen = 0;
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface f = dev.getInterface(i);
            if (f.getInterfaceClass() == UsbConstants.USB_CLASS_CDC_DATA && f.getAlternateSetting() == 0) {
                if (seen++ < nth) continue;
                data = f;
                break;
            }
        }
        if (data == null) return false;
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface f = dev.getInterface(i);
            if (f.getId() == data.getId() - 1 && f.getInterfaceClass() == UsbConstants.USB_CLASS_COMM) ctrl = f;
        }
        in = out = null;
        for (int i = 0; i < data.getEndpointCount(); i++) {
            UsbEndpoint e = data.getEndpoint(i);
            if (e.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
            if (e.getDirection() == UsbConstants.USB_DIR_IN) in = e;
            else out = e;
        }
        if (in == null || out == null) return false;
        conn = um.openDevice(dev);
        if (conn == null) return false;
        if ((ctrl != null && !conn.claimInterface(ctrl, true)) || !conn.claimInterface(data, true)) return false;
        intf = data;
        cdcCtrl = ctrl;
        if (ctrl != null) {
            byte[] lc = {(byte) baud, (byte) (baud >> 8), (byte) (baud >> 16), (byte) (baud >> 24), 0, 0, 8};   // 8N1
            conn.controlTransfer(0x21, 0x20, 0, ctrl.getId(), lc, 7, 500);
            conn.controlTransfer(0x21, 0x22, lines, ctrl.getId(), null, 0, 500);
        }
        return true;
    }

    private void close() {
        if (conn != null) {
            try {
                if (cdcCtrl != null) conn.releaseInterface(cdcCtrl);
            } catch (Exception ignored) {
            }
            cdcCtrl = null;
            try {
                if (intf != null) conn.releaseInterface(intf);
            } catch (Exception ignored) {
            }
            conn.close();
            conn = null;
        }
    }

    private void send(String s) {
        byte[] b = s.getBytes(StandardCharsets.US_ASCII);
        conn.bulkTransfer(out, b, b.length, 300);
    }

    /** Reads until a reply starting with {@code prefix} and ending in ';' arrives, or the timeout. */
    private String reply(String prefix, int ms) {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            int semi;
            while ((semi = acc.indexOf(";")) >= 0) {
                String r = acc.substring(0, semi);
                acc.delete(0, semi + 1);
                if (r.startsWith(prefix)) return r;
            }
            int n = conn.bulkTransfer(in, rbuf, rbuf.length, 100);
            if (n > 0) acc.append(new String(rbuf, 0, n, StandardCharsets.US_ASCII));
        }
        return null;
    }

    private String query(String cmd, String prefix) {
        send(cmd);
        return reply(prefix, 400);
    }

    // ------------------------------------------------------------------ main loop

    @Override
    public void run() {
        // keep trying: the radio may be off or still starting up
        while (running) {
            if (kind == Kind.ICOM) runIcom();
            else if (kind == Kind.KENWOOD) runQmx();
            else runYaesu();
            ok = false;
            for (int i = 0; i < 40 && running; i++) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ignored) {
                }
            }
        }
    }

    // ------------------------------------------------------------------ Icom CI-V (Xiegu X6100)

    private int civAddr = 0x70;
    private final java.io.ByteArrayOutputStream civBuf = new java.io.ByteArrayOutputStream();

    private void civSend(int... body) {
        byte[] b = new byte[body.length + 5];
        b[0] = (byte) 0xFE;
        b[1] = (byte) 0xFE;
        b[2] = (byte) civAddr;
        b[3] = (byte) 0xE0;
        for (int i = 0; i < body.length; i++) b[4 + i] = (byte) body[i];
        b[b.length - 1] = (byte) 0xFD;
        conn.bulkTransfer(out, b, b.length, 300);
    }

    /**
     * Waits for a CI-V frame from the radio to us whose command is {@code cmd}
     * (and sub-command {@code sub}, or -1). Returns the data after them, or null.
     * Our own echoed commands and frames for other stations are skipped.
     */
    private byte[] civReply(int cmd, int sub, int ms) {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            byte[] a = civBuf.toByteArray();
            int start = -1;
            for (int i = 0; i + 1 < a.length; i++) {
                if (a[i] == (byte) 0xFE && a[i + 1] == (byte) 0xFE) {
                    start = i;
                    break;
                }
            }
            int stop = -1;
            if (start >= 0) for (int i = start + 2; i < a.length; i++) if (a[i] == (byte) 0xFD) { stop = i; break; }
            if (start >= 0 && stop > 0) {
                civBuf.reset();
                civBuf.write(a, stop + 1, a.length - stop - 1);
                int p = start;
                while (p < stop && a[p] == (byte) 0xFE) p++;   // some radios send extra FEs
                if (stop - p >= 3 && (a[p] & 0xFF) == 0xE0) {
                    int from = a[p + 1] & 0xFF, c = a[p + 2] & 0xFF;
                    if (c == 0xFA) return null;   // NG: radio refused the command
                    int d = p + 3;
                    if (c == cmd && (sub < 0 || (d < stop && (a[d] & 0xFF) == sub))) {
                        civAddr = from;
                        if (sub >= 0) d++;
                        return java.util.Arrays.copyOfRange(a, d, stop);
                    }
                }
                continue;
            }
            int n = conn.bulkTransfer(in, rbuf, rbuf.length, 50);
            if (n > 0) civBuf.write(rbuf, 0, n);
        }
        return null;
    }

    private byte[] civQuery(int cmd, int sub) {
        civBuf.reset();
        if (sub >= 0) civSend(cmd, sub);
        else civSend(cmd);
        return civReply(cmd, sub, 300);
    }

    private String lastPitchHex = "", lastRfHex = "";

    private static String hex(byte[] d) {
        if (d == null) return "none";
        StringBuilder b = new StringBuilder();
        for (byte x : d) b.append(String.format("%02X ", x & 0xFF));
        return b.toString().trim();
    }

    private static int bcd(int b) {
        return ((b >> 4) & 0xF) * 10 + (b & 0xF);
    }

    /** 2-byte BCD level 0000-0255. */
    private static int civLevel(byte[] d) {
        if (d == null || d.length < 2) return -1;
        return bcd(d[0] & 0xFF) * 100 + bcd(d[1] & 0xFF);
    }

    /**
     * Xiegu X6100: Icom-style CI-V over its CH342 serial chip. Queries only:
     * 03 (frequency), 04 (mode), 14 09 (CW pitch), 14 02 (RF gain); and the
     * one set command 14 02 (RF gain) when the operator moves the slider.
     * DTR and RTS are held OFF so the lines can never key the radio.
     */
    private void runIcom() {
        int[] bauds = {19200, 115200, 9600, 38400, 4800};
        int[] addrs = {0x70, 0xA4, 0x94, 0x00};
        int ports = Math.max(1, cdcPorts());
        boolean found = false;
        for (int bi = 0; bi < bauds.length && running && !found; bi++) {
            for (int pi = 0; pi < ports && running && !found; pi++) {
                status = "Radio: trying CI-V port " + pi + " at " + bauds[bi] + " baud…";
                if (!openCdc(pi, bauds[bi], 0x00)) continue;
                for (int ai = 0; ai < addrs.length && !found; ai++) {
                    civAddr = addrs[ai];
                    byte[] f = civQuery(0x03, -1);
                    if (f != null && f.length >= 5) {
                        Log.i(TAG, "CAT found: CI-V port " + pi + ", " + bauds[bi] + " baud, radio address 0x"
                                + Integer.toHexString(civAddr));
                        found = true;
                    }
                }
            }
        }
        if (!found) {
            status = "Radio: no CI-V answer – is the radio on? (retrying)";
            close();
            return;
        }
        radioName = "X6100";
        ok = true;
        // X6100 sends its RF gain as percent x 2.55 (100% = 0255). Its knob can go far
        // past 100 (805 was seen = 2052): treat anything above 255 as full gain.
        int rg = civLevel(civQuery(0x14, 0x02));
        hasRfGain = rg >= 0;
        if (hasRfGain) rfGain = Math.min(255, rg);
        int fails = 0;
        while (running) {
            int w = wantRf;
            if (w >= 0) {
                wantRf = -1;
                civSend(0x14, 0x02, w / 100, (((w / 10) % 10) << 4) | (w % 10));   // BCD 0hh tt: 255 -> 02 55
                civReply(0xFB, -1, 200);   // OK
                rfGain = w;
            }
            byte[] f = civQuery(0x03, -1);
            if (f == null || f.length < 5) {
                if (++fails > 5) status = "Radio: CAT not answering";
                if (fails > 20) break;
            } else {
                fails = 0;
                long hz = 0, mul = 1;
                for (int i = 0; i < 5; i++) {
                    hz += bcd(f[i] & 0xFF) * mul;
                    mul *= 100;
                }
                dialHz = hz;
                byte[] m = civQuery(0x04, -1);
                if (m != null && m.length >= 1) mode = (char) m[0];
                byte[] rp = civQuery(0x14, 0x09);
                String hx = hex(rp);
                if (!hx.equals(lastPitchHex)) {
                    lastPitchHex = hx;
                    Log.i(TAG, "CI-V raw pitch 14 09: " + hx);
                }
                int pt = civLevel(rp);
                if (pt >= 0) pitchHz = 300 + Math.round(pt * 600 / 255f / 5) * 5;
                if (hasRfGain && wantRf < 0 && System.currentTimeMillis() - rfSetAt > 1000) {
                    byte[] rr = civQuery(0x14, 0x02);
                    String hr = hex(rr);
                    if (!hr.equals(lastRfHex)) {
                        lastRfHex = hr;
                        Log.i(TAG, "CI-V raw RF gain 14 02: " + hr);
                    }
                    int v = civLevel(rr);
                    if (v >= 0) rfGain = Math.min(255, v);
                }
                status = null;
            }
            try {
                for (int i = 0; i < 10 && running && wantRf < 0; i++) Thread.sleep(25);
            } catch (InterruptedException ignored) {
            }
        }
        close();
    }

    /**
     * QMX: Kenwood-style CAT. Sends the queries FA; FB; FR; MD; Q9; and, only
     * if IQ mode is on (CW decoding needs plain audio), Q90; once. Q9 is not
     * saved by the QMX.
     */
    private void runQmx() {
        status = "Radio: connecting to QMX…";
        if (!openCdc()) {
            status = "Radio: could not open the QMX serial port";
            close();
            return;
        }
        acc.setLength(0);
        String fa = query("FA;", "FA");
        if (fa == null) fa = query("FA;", "FA");
        if (fa == null) {
            status = "Radio: QMX not answering CAT";
            close();
            return;
        }
        radioName = "QMX";
        Log.i(TAG, "CAT found: QMX (CDC), " + fa);
        String q9 = query("Q9;", "Q9");
        if (q9 != null && q9.startsWith("Q91")) {
            send("Q90;");
            Log.i(TAG, "QMX IQ mode was on: sent Q90; (plain audio for CW decoding)");
        }
        ok = true;
        hasRfGain = false;
        int fails = 0;
        while (running) {
            String fr = query("FR;", "FR");
            boolean vfoB = fr != null && fr.startsWith("FR1");
            String f = query(vfoB ? "FB;" : "FA;", vfoB ? "FB" : "FA");
            String md = query("MD;", "MD");
            if (f == null) {
                if (++fails > 5) status = "Radio: CAT not answering";
                if (fails > 20) break;
            } else {
                fails = 0;
                try {
                    dialHz = Long.parseLong(f.substring(2).trim());
                } catch (NumberFormatException ignored) {
                }
                if (md != null && md.length() >= 3) mode = md.charAt(2);
                status = null;
            }
            try {
                for (int i = 0; i < 10 && running; i++) Thread.sleep(25);
            } catch (InterruptedException ignored) {
            }
        }
        close();
    }

    private void runYaesu() {
        int ifaces = dev.getInterfaceCount();
        boolean found = false;
        for (int bi = 0; bi < BAUDS.length && running && !found; bi++) {
            for (int ii = 0; ii < ifaces && running && !found; ii++) {
                status = "Radio: trying CAT port " + ii + " at " + BAUDS[bi] + " baud…";
                if (!openPort(ii, BAUDS[bi])) continue;
                acc.setLength(0);
                String id = query("ID;", "ID");
                if (id == null) id = query("ID;", "ID");
                if (id != null) {
                    Log.i(TAG, "CAT found: interface " + ii + ", " + BAUDS[bi] + " baud, " + id);
                    found = true;
                }
            }
        }
        if (!found) {
            status = "Radio: no CAT answer – is the radio on? (retrying)";
            ok = false;
            close();
            return;
        }
        ok = true;
        hasRfGain = true;
        radioName = "Yaesu";
        int fails = 0;
        while (running) {
            int w = wantRf;
            if (w >= 0) {
                wantRf = -1;
                send(String.format(java.util.Locale.US, "RG0%03d;", w));
                rfGain = w;
            }
            String fa = query("FA;", "FA");
            String md = query("MD0;", "MD");
            String kp = query("KP;", "KP");
            String rg = query("RG0;", "RG0");
            if (rg != null && rg.length() >= 6 && wantRf < 0 && System.currentTimeMillis() - rfSetAt > 1000) {
                try {
                    rfGain = Integer.parseInt(rg.substring(3).trim());
                } catch (NumberFormatException ignored) {
                }
            }
            if (fa == null) {
                if (++fails > 5) status = "Radio: CAT not answering";
                if (fails > 20) break;
            } else {
                fails = 0;
                try {
                    dialHz = Long.parseLong(fa.substring(2).trim());
                } catch (NumberFormatException ignored) {
                }
                if (md != null && md.length() >= 4) mode = md.charAt(3);
                if (kp != null && kp.length() >= 4) {
                    try {
                        pitchHz = 300 + 10 * Integer.parseInt(kp.substring(2).trim());
                    } catch (NumberFormatException ignored) {
                    }
                }
                status = null;
            }
            try {
                for (int i = 0; i < 10 && running && wantRf < 0; i++) Thread.sleep(25);
            } catch (InterruptedException ignored) {
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    String modeName() {
        char m = mode;
        if (kind == Kind.ICOM) {
            switch ((int) m) {
                case 0x00: return "LSB";
                case 0x01: return "USB";
                case 0x02: return "AM";
                case 0x03: return "CW";
                case 0x04: return "RTTY";
                case 0x05: return "FM";
                case 0x07: return "CW-R";
                case 0x08: return "RTTY-R";
                default: return "";
            }
        }
        if (kind == Kind.KENWOOD) {
            switch (m) {
                case '1': return "LSB";
                case '2': return "USB";
                case '3': return "CW";
                case '4': return "FM";
                case '5': return "AM";
                case '6': return "DIGI";
                case '7': return "CW-R";
                case '9': return "FSK-R";
                default: return "";
            }
        }
        return modeName(m);
    }

    /** Mode as a Yaesu code, so one set of rules covers both kinds. */
    private char yaesuMode() {
        if (kind == Kind.YAESU) return mode;
        if (kind == Kind.ICOM) {
            switch ((int) mode) {
                case 0x03: return '3';   // CW (upper)
                case 0x07: return '7';   // CW-R (lower)
                case 0x01: case 0x04: return '2';
                case 0x00: case 0x08: return '1';
                default: return 0;
            }
        }
        switch (mode) {
            case '3': return '3';   // CW (upper)
            case '7': return '7';   // CW-R (lower)
            case '2': case '6': return '2';   // USB, DIGI
            case '1': return '1';
            default: return 0;
        }
    }

    static String modeName(char m) {
        switch (m) {
            case '1': return "LSB";
            case '2': return "USB";
            case '3': return "CW-U";
            case '4': return "FM";
            case '5': return "AM";
            case '6': return "RTTY-L";
            case '7': return "CW-L";
            case '8': return "DATA-L";
            case '9': return "RTTY-U";
            case 'A': return "DATA-FM";
            case 'B': return "FM-N";
            case 'C': return "DATA-U";
            case 'D': return "AM-N";
            case 'E': return "PSK";
            case 'F': return "DATA-FM-N";
            default: return "";
        }
    }

    /**
     * Radio frequency of a signal heard at {@code audioHz}, or 0 if unknown.
     * In CW the dial shows the frequency of a signal heard at the pitch.
     */
    long rfOf(double audioHz) {
        long d = dialHz;
        if (d == 0 || !ok) return 0;
        switch (yaesuMode()) {
            case '3': return Math.round(d + audioHz - pitchHz);   // CW-U
            case '7': return Math.round(d - audioHz + pitchHz);   // CW-L
            case '2': case '9': case 'C': case 'E': return Math.round(d + audioHz);   // upper sideband
            case '1': case '6': case '8': return Math.round(d - audioHz);             // lower sideband
            default: return 0;
        }
    }

    /** Audio pitch where the dial frequency sits (for the waterfall marker), or -1. */
    int dialAudioHz() {
        if (!ok || dialHz == 0) return -1;
        char m = yaesuMode();
        return (m == '3' || m == '7') ? pitchHz : -1;
    }

    static String fmtKhz(long hz) {
        return String.format(java.util.Locale.US, "%.2f", hz / 1000.0);
    }

    static String fmtDial(long hz) {
        long mhz = hz / 1_000_000, khz = (hz / 1000) % 1000, h = hz % 1000;
        return String.format(java.util.Locale.US, "%d.%03d.%02d", mhz, khz, h / 10);
    }
}
