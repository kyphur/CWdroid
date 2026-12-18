package org.ham.cwdecoder;

import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.util.Log;

/**
 * Records the radio's audio (48 kHz mono) and feeds the CW skimmer.
 *
 * Every {@link #HOP} samples (30 times a second) it also makes an audio
 * spectrum, which the skimmer uses to find signals and the screen shows as
 * a waterfall.
 */
final class AudioEngine implements Runnable {
    static final String TAG = "CWDEC";
    static final int FS = 48000;
    static final int N = 4096;          // FFT size: 11.7 Hz bins
    static final int HOP = 1600;        // 30 frames a second
    /** Audio band shown and searched, Hz. */
    static final int LO_HZ = 200, HI_HZ = 2800;
    /** Middle of the searched band; the skimmer looks within ±WINDOW_HZ of it. */
    private static final int CENTRE_HZ = (LO_HZ + HI_HZ) / 2;

    final CwSkimmer skim = new CwSkimmer();

    volatile String inputName = "";
    volatile boolean usbInput;
    volatile float levelDb = -120;      // peak level, dB below full scale
    volatile String error;
    volatile long frames;

    /** Latest spectrum row for the waterfall, LO_HZ..HI_HZ (dB above floor). */
    final float[] row;
    final int loBin = (int) Math.floor((double) LO_HZ * N / FS);
    final int hiBin = (int) Math.ceil((double) HI_HZ * N / FS);

    private final AudioManager am;

    // ---- monitor: plays the radio audio on the tablet's own speaker
    /** Operator wants to hear the audio on the tablet. */
    volatile boolean monitor;
    /** Set when playback would not stay on the tablet speaker (it is then muted). */
    volatile String monitorError;
    private android.media.AudioTrack track;
    private int routeCheck;
    // speaker levelling, so a quiet radio (QMX) is as loud as a hot one (FTDX10)
    private float monGain = 1f;
    private final float[] monBuf = new float[HOP];
    private static final float MON_TARGET = 0.25f, MON_MAX_GAIN = 300f;

    private static AudioDeviceInfo findSpeaker(AudioManager am) {
        for (AudioDeviceInfo a : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (a.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) return a;
        }
        return null;
    }

    /**
     * Plays a block on the tablet speaker. Never lets it reach the radio:
     * the radio's USB sound card output is its transmit audio input.
     */
    private void monitorBlock(float[] blk) {
        if (!monitor) {
            if (track != null) closeTrack();
            return;
        }
        if (track == null) {
            AudioDeviceInfo spk = findSpeaker(am);
            if (spk == null) {
                monitorError = "No tablet speaker found";
                monitor = false;
                return;
            }
            try {
                track = new android.media.AudioTrack.Builder()
                        .setAudioAttributes(new android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setSampleRate(FS)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                                .build())
                        .setBufferSizeInBytes(HOP * 4 * 4)
                        .setPerformanceMode(android.media.AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                        .build();
            } catch (Exception e) {
                monitorError = "Could not open the tablet speaker";
                monitor = false;
                return;
            }
            track.setPreferredDevice(spk);
            track.play();
            routeCheck = 0;
            monitorError = null;
            Log.i(TAG, "Monitor on (tablet speaker)");
        }
        // safety: check where the sound really goes, a few times a second
        if (routeCheck++ % 8 == 4) {
            AudioDeviceInfo r = track.getRoutedDevice();
            if (r != null && r.getType() != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                Log.w(TAG, "Monitor routed to " + r.getProductName() + " type " + r.getType() + ": muting");
                monitorError = "Speaker muted: Android sent the sound to " + r.getProductName();
                monitor = false;
                closeTrack();
                return;
            }
        }
        // level the volume: gain falls fast on loud audio, rises slowly (about 6 dB/s)
        float pk = 1e-6f;
        for (float x : blk) pk = Math.max(pk, Math.abs(x));
        float want = Math.min(MON_MAX_GAIN, MON_TARGET / pk);
        float g0 = monGain;
        monGain = want < monGain ? want : Math.min(want, monGain * 1.07f);
        for (int i = 0; i < blk.length; i++) {
            float g = g0 + (monGain - g0) * i / blk.length;
            float y = blk[i] * g;
            monBuf[i] = y > 0.9f ? 0.9f : (y < -0.9f ? -0.9f : y);
        }
        track.write(monBuf, 0, blk.length, android.media.AudioTrack.WRITE_NON_BLOCKING);
    }

    private void closeTrack() {
        try {
            track.pause();
            track.flush();
            track.release();
        } catch (Exception ignored) {
        }
        track = null;
    }

    // ---- probe: envelope of one pitch at 1 kHz, for auto gain
    private volatile double probeHz = -1;
    private double prc = 1, prs = 0, pwc = 1, pws = 0, pl1r, pl1i, pl2r, pl2i;
    private int pDec;
    private final float[] probeBuf = new float[8000];
    private int probeN;
    private float probePeak;
    private static final double PLP = 1 - Math.exp(-2 * Math.PI * 80.0 / FS);

    /** Starts measuring the envelope of the signal at {@code hz} (audio), or stops with -1. */
    void setProbe(double hz) {
        double w = -2 * Math.PI * hz / FS;
        synchronized (probeBuf) {
            pwc = Math.cos(w);
            pws = Math.sin(w);
            probeN = 0;
            probePeak = 0;
        }
        probeHz = hz;
    }

    void resetProbe() {
        synchronized (probeBuf) {
            probeN = 0;
            probePeak = 0;
        }
    }

    /** Envelope samples (dB, 1 kHz) since the last reset, and the audio peak (linear) in [0] of peakOut. */
    float[] probeData(float[] peakOut) {
        synchronized (probeBuf) {
            peakOut[0] = probePeak;
            return java.util.Arrays.copyOf(probeBuf, probeN);
        }
    }

    private void probeSample(float x) {
        double r = x * prc, m = x * prs;
        double nc = prc * pwc - prs * pws;
        prs = prc * pws + prs * pwc;
        prc = nc;
        pl1r += (r - pl1r) * PLP;
        pl1i += (m - pl1i) * PLP;
        pl2r += (pl1r - pl2r) * PLP;
        pl2i += (pl1i - pl2i) * PLP;
        if (++pDec < 48) return;
        pDec = 0;
        double mag = Math.hypot(prc, prs);
        prc /= mag;
        prs /= mag;
        float e = (float) (20 * Math.log10(Math.hypot(pl2r, pl2i) + 1e-9));
        synchronized (probeBuf) {
            if (probeN < probeBuf.length) probeBuf[probeN++] = e;
        }
    }
    // raw audio recording for testing (adb: am start ... --ei dump <seconds>)
    private volatile float[] dumpBuf;
    private int dumpPos;
    volatile java.io.File dumpFile;
    private volatile boolean running;
    private Thread thread;
    private AudioRecord rec;

    private final float[] window = new float[N];
    private final float[] re = new float[N], im = new float[N];
    private final float[] cosT = new float[N / 2], sinT = new float[N / 2];
    private final int[] rev = new int[N];
    private final float[] avg = new float[N];
    private final float[] db = new float[N];     // ordered -fs/2..fs/2 for the skimmer
    private final float[] ring = new float[N];
    /** Per-pitch noise level (dB): follows the quiet gaps, so filter shapes and hiss cancel out. */
    private final float[] noise = new float[N / 2];
    private boolean noiseInit;
    /** Like noise[], but rises far more slowly, so stations stay visible on the waterfall. */
    private final float[] dispNoise = new float[N / 2];

    AudioEngine(AudioManager am) {
        this.am = am;
        row = new float[hiBin - loBin + 1];
        for (int i = 0; i < N; i++) window[i] = (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * i / (N - 1)));
        for (int i = 0; i < N / 2; i++) {
            double a = -2 * Math.PI * i / N;
            cosT[i] = (float) Math.cos(a);
            sinT[i] = (float) Math.sin(a);
        }
        int bits = Integer.numberOfTrailingZeros(N);
        for (int i = 0; i < N; i++) rev[i] = Integer.reverse(i) >>> (32 - bits);
    }

    void start() {
        if (running) return;
        running = true;
        thread = new Thread(this, "cw-audio");
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
    }

    void stop() {
        running = false;
        if (thread != null) {
            try {
                thread.join(1000);
            } catch (InterruptedException ignored) {
            }
            thread = null;
        }
    }

    static AudioDeviceInfo findUsbInput(AudioManager am) {
        for (AudioDeviceInfo a : am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            int t = a.getType();
            if (t == AudioDeviceInfo.TYPE_USB_DEVICE || t == AudioDeviceInfo.TYPE_USB_HEADSET) return a;
        }
        return null;
    }

    @SuppressWarnings("MissingPermission")
    private boolean open() {
        AudioDeviceInfo dev = findUsbInput(am);
        boolean unprocessed = "true".equals(am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED));
        int src = unprocessed ? MediaRecorder.AudioSource.UNPROCESSED : MediaRecorder.AudioSource.VOICE_RECOGNITION;
        int min = AudioRecord.getMinBufferSize(FS, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_FLOAT);
        if (min <= 0) {
            error = "Audio input not available";
            return false;
        }
        try {
            rec = new AudioRecord.Builder()
                    .setAudioSource(src)
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(FS)
                            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .build())
                    .setBufferSizeInBytes(Math.max(min * 4, HOP * 2 * 4 * 8))
                    .build();
        } catch (Exception e) {
            Log.w(TAG, "AudioRecord build failed", e);
            error = "Could not open audio: " + e.getMessage();
            return false;
        }
        if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
            rec.release();
            rec = null;
            error = "Could not open audio";
            return false;
        }
        if (dev != null) rec.setPreferredDevice(dev);
        try {
            rec.startRecording();
        } catch (Exception e) {
            rec.release();
            rec = null;
            error = "Could not start recording";
            return false;
        }
        usbInput = dev != null;
        inputName = dev != null ? String.valueOf(dev.getProductName()) : "tablet microphone";
        error = null;
        Log.i(TAG, "Audio opened: " + inputName + (unprocessed ? " (unprocessed)" : " (voice recognition)"));
        return true;
    }

    @Override
    public void run() {
        if (!open()) {
            running = false;
            return;
        }
        // Recorded in stereo and mixed to mono here: opening a USB sound card in
        // mono makes Android share a mono stream with every other app (it broke
        // PanQMX's I/Q while both were open).
        float[] blk = new float[HOP];
        float[] st = new float[2 * HOP];
        try {
            while (running) {
                int got = 0;
                while (got < 2 * HOP && running) {
                    int r = rec.read(st, got, 2 * HOP - got, AudioRecord.READ_BLOCKING);
                    if (r <= 0) {
                        error = "Audio stopped";
                        running = false;
                        break;
                    }
                    got += r;
                }
                if (!running) break;
                for (int i = 0; i < HOP; i++) blk[i] = 0.5f * (st[2 * i] + st[2 * i + 1]);
                float pk = 0;
                boolean probing = probeHz > 0;
                for (int i = 0; i < HOP; i++) {
                    float x = blk[i];
                    skim.sample(x, 0);
                    if (probing) probeSample(x);
                    float a = Math.abs(x);
                    if (a > pk) pk = a;
                }
                levelDb = (float) (20 * Math.log10(pk + 1e-9));
                if (probing) synchronized (probeBuf) {
                    if (pk > probePeak) probePeak = pk;
                }
                float[] db2 = dumpBuf;
                if (db2 != null) {
                    int n = Math.min(HOP, db2.length - dumpPos);
                    System.arraycopy(blk, 0, db2, dumpPos, n);
                    dumpPos += n;
                    if (dumpPos >= db2.length) {
                        dumpBuf = null;
                        writeDump(db2);
                    }
                }
                monitorBlock(blk);
                System.arraycopy(ring, HOP, ring, 0, N - HOP);
                System.arraycopy(blk, 0, ring, N - HOP, HOP);
                spectrum();
            }
        } finally {
            if (track != null) closeTrack();
            try {
                rec.stop();
            } catch (Exception ignored) {
            }
            rec.release();
            rec = null;
        }
    }

    void startDump(int seconds, java.io.File f) {
        dumpFile = f;
        dumpPos = 0;
        dumpBuf = new float[seconds * FS];
        Log.i(TAG, "Recording " + seconds + " s of audio to " + f);
    }

    private void writeDump(float[] a) {
        try (java.io.DataOutputStream o = new java.io.DataOutputStream(
                new java.io.BufferedOutputStream(new java.io.FileOutputStream(dumpFile)))) {
            java.nio.ByteBuffer bb = java.nio.ByteBuffer.allocate(a.length * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            for (float x : a) bb.putShort((short) Math.max(-32768, Math.min(32767, Math.round(x * 32767))));
            o.write(bb.array());
            Log.i(TAG, "Audio recording saved: " + dumpFile);
        } catch (Exception e) {
            Log.w(TAG, "Audio recording failed", e);
        }
    }

    private void spectrum() {
        for (int i = 0; i < N; i++) {
            re[rev[i]] = ring[i] * window[i];
            im[rev[i]] = 0;
        }
        for (int size = 2; size <= N; size <<= 1) {
            int half = size >> 1, step = N / size;
            for (int start = 0; start < N; start += size) {
                for (int k = 0; k < half; k++) {
                    float c = cosT[k * step], s = sinT[k * step];
                    int a = start + k, b = a + half;
                    float tr = re[b] * c - im[b] * s;
                    float ti = re[b] * s + im[b] * c;
                    re[b] = re[a] - tr;
                    im[b] = im[a] - ti;
                    re[a] += tr;
                    im[a] += ti;
                }
            }
        }
        // positive frequencies only (real audio); the negative half is left empty
        for (int k = 0; k < N / 2; k++) {
            float p = re[k] * re[k] + im[k] * im[k];
            avg[k] += (p - avg[k]) * 0.5f;
        }
        // each bin minus its own noise level: what sticks up is a signal
        java.util.Arrays.fill(db, -200f);
        for (int k = 0; k < N / 2; k++) {
            float d = (float) (10 * Math.log10(avg[k] + 1e-20));
            if (!noiseInit) dispNoise[k] = d;
            else if (d < dispNoise[k]) dispNoise[k] += (d - dispNoise[k]) * 0.05f;
            else dispNoise[k] += Math.min(d - dispNoise[k], 6f) * 0.0003f;
            if (!noiseInit) noise[k] = d;
            else if (d < noise[k]) noise[k] += (d - noise[k]) * 0.1f;     // falls fast in key-up gaps
            else noise[k] += Math.min(d - noise[k], 6f) * 0.004f;          // rises slowly
            // only look for signals inside the band shown (no hum near 0 Hz, nothing past the waterfall)
            db[N / 2 + k] = (k >= loBin && k <= hiBin) ? d - noise[k] : -200f;
        }
        noiseInit = true;
        int nb = hiBin - loBin + 1;
        // 0 Hz is bin N/2; the searched centre is CENTRE_HZ above it. Floor is 0 dB after whitening.
        skim.frame(db, 0, 0, CENTRE_HZ);
        synchronized (row) {
            for (int k = 0; k < nb; k++) {
                int b = loBin + k;
                row[k] = (db[N / 2 + b] + noise[b]) - dispNoise[b];
            }
        }
        frames++;
    }
}
