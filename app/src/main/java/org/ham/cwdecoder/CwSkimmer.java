package org.ham.cwdecoder;

/**
 * Several Morse decoders at once, each kept on its own signal near the dial.
 *
 * Once per FFT frame the skimmer finds the CW peaks within {@link #WINDOW_HZ}
 * of the dial, keeps each busy decoder on its signal, and hands new signals
 * to free decoders. A decoder lets go of a signal that has been silent for a
 * while, so its line goes away.
 *
 * All methods except the volatile read-outs run on the signal thread.
 */
final class CwSkimmer {
    static final int CHANNELS = 8;
    static final int WINDOW_HZ = 2000;
    private static final int FPS = AudioEngine.FS / AudioEngine.HOP;
    private static final double NEW_DB = 14, KEEP_DB = 8;
    private static final int RELEASE_FRAMES = 30 * FPS;   // silent this long: let go
    private static final int STEAL_FRAMES = 4 * FPS;      // may be reused if all are busy

    static final class Channel {
        final CwDecoder dec = new CwDecoder();
        /** Absolute frequency of the signal (Hz), for the UI. */
        volatile long absHz;
        volatile boolean active;
        long lastSeen;
        /** Recent key-down level (dB, slowly sinking), to judge whether a nearby peak is only its skirt. */
        double lastDb = -999;
        int skirtFrames;
        long lockedAt;
        /** Per other channel: how often both are keyed together (of the times either is). */
        final double[] both = new double[CHANNELS], either = new double[CHANNELS];

        /** Worth a line on screen: recent text is more than stray E/T/I noise. */
        boolean showable() {
            if (!active) return false;
            String t = dec.text;
            int real = 0, junk = 0;
            for (int i = Math.max(0, t.length() - 60); i < t.length(); i++) {
                char c = t.charAt(i);
                if (c == ' ') continue;
                if (c == 'E' || c == 'T' || c == 'I' || c == '*') junk++;
                else real++;
            }
            return real >= 3 && junk < real * 1.5;
        }
    }

    final Channel[] ch = new Channel[CHANNELS];
    private long frame;
    private double lastCentre = Double.NaN;

    // candidates seen in recent frames, before they get a decoder
    private final double[] candHz = new double[16];
    private final int[] candCount = new int[16];
    private final long[] candFrame = new long[16];

    CwSkimmer() {
        for (int i = 0; i < CHANNELS; i++) ch[i] = new Channel();
    }

    void sample(double i, double q) {
        for (Channel c : ch) if (c.active) c.dec.sample(i, q);
    }

    void clearText() {
        for (Channel c : ch) c.dec.clear();
    }

    /**
     * One FFT frame. {@code db}: averaged spectrum, {@code floor}: noise floor (dB),
     * {@code iqCentre}: absolute Hz of bin N/2, {@code dialRel}: dial - I/Q centre.
     */
    void frame(float[] db, double floor, long iqCentre, int dialRel) {
        frame++;
        int n = db.length;
        double binHz = (double) AudioEngine.FS / n;

        // the I/Q centre moved: every signal sits at a new offset
        if (!Double.isNaN(lastCentre) && lastCentre != iqCentre) {
            double d = iqCentre - lastCentre;
            for (Channel c : ch) if (c.active) c.dec.shift(d);
        }
        lastCentre = iqCentre;

        // peaks near the dial, strongest first
        int c0 = n / 2 + (int) Math.round(dialRel / binHz);
        int span = (int) Math.ceil(WINDOW_HZ / binHz);
        double[] pk = new double[24], pkDb = new double[24];
        int np = 0;
        for (int k = Math.max(4, c0 - span); k <= Math.min(n - 5, c0 + span); k++) {
            float v = db[k];
            if (v < floor + KEEP_DB) continue;
            boolean max = true;
            for (int j = 1; j <= 3 && max; j++) if (db[k - j] > v || db[k + j] >= v) max = false;
            if (!max) continue;
            double y0 = db[k - 1], y2 = db[k + 1], den = y0 - 2 * v + y2;
            double frac = den < 0 ? Math.max(-0.5, Math.min(0.5, 0.5 * (y0 - y2) / den)) : 0;
            double hz = (k + frac - n / 2) * binHz;
            // insert sorted by strength
            int at = np;
            while (at > 0 && pkDb[at - 1] < v) at--;
            if (at >= pk.length) continue;
            int last = Math.min(np, pk.length - 1);
            for (int m = last; m > at; m--) {
                pk[m] = pk[m - 1];
                pkDb[m] = pkDb[m - 1];
            }
            pk[at] = hz;
            pkDb[at] = v;
            if (np < pk.length) np++;
        }
        boolean[] used = new boolean[np];
        // busy decoders follow their own signal
        for (Channel c : ch) {
            if (!c.active) continue;
            double t = c.dec.targetRel;
            int best = -1;
            for (int p = 0; p < np; p++) {
                if (used[p] || Math.abs(pk[p] - t) > 30) continue;
                if (best < 0 || Math.abs(pk[p] - t) < Math.abs(pk[best] - t)) best = p;
            }
            c.lastDb -= 0.1;   // about 3 dB a second
            if (best >= 0) {
                used[best] = true;
                c.dec.nudge(pk[best]);
                c.lastSeen = frame;
                c.lastDb = Math.max(c.lastDb, pkDb[best]);
            }
        }
        // skirts and key clicks right next to a busy signal are not new signals
        for (int p = 0; p < np; p++) {
            if (used[p]) continue;
            for (Channel c : ch) {
                if (c.active && Math.abs(pk[p] - c.dec.targetRel) < 70) {
                    used[p] = true;
                    break;
                }
            }
        }
        // new signals: strong, and seen in several frames in a row
        for (int p = 0; p < np; p++) {
            if (used[p] || pkDb[p] < floor + NEW_DB) continue;
            boolean skirt = false;
            for (int q = 0; q < p && !skirt; q++) skirt = isSkirt(pk[p], pkDb[p], pk[q], pkDb[q]);
            for (Channel c : ch) {
                if (skirt) break;
                if (c.active && frame - c.lastSeen < FPS) {
                    skirt = isSkirt(pk[p], pkDb[p], c.dec.targetRel, c.lastDb);
                }
            }
            if (skirt) continue;
            if (seenEnough(pk[p])) assign(pk[p]);
        }
        // keying overlap between channels (a signal's clicks key in step with it)
        for (int a = 0; a < CHANNELS; a++) {
            Channel c = ch[a];
            for (int b = 0; b < CHANNELS; b++) {
                Channel o = ch[b];
                if (a == b || !c.active || !o.active) continue;
                boolean kc = c.dec.keyDown(), ko = o.dec.keyDown();
                if (kc || ko) {
                    c.either[b] += (1 - c.either[b]) * 0.02;
                    c.both[b] += ((kc && ko ? 1 : 0) - c.both[b]) * 0.02;
                } else {
                    c.either[b] *= 0.995;
                    c.both[b] *= 0.995;
                }
            }
        }
        // release silent or far-off signals, and ones that turned out to be the
        // edge of a stronger signal being decoded
        for (int a = 0; a < CHANNELS; a++) {
            Channel c = ch[a];
            if (!c.active) continue;
            boolean skirt = false;
            for (int b = 0; b < CHANNELS; b++) {
                Channel o = ch[b];
                if (o == c || !o.active || o.lastDb <= c.lastDb) continue;
                if (frame - o.lastSeen <= FPS && isSkirt(c.dec.targetRel, c.lastDb, o.dec.targetRel, o.lastDb)) {
                    skirt = true;
                }
                // keyed in step with a stronger signal most of the time: its clicks, not a station
                if (c.either[b] > 0.3 && c.both[b] > 0.75 * c.either[b]) skirt = true;
            }
            c.skirtFrames = skirt ? c.skirtFrames + 1 : 0;
            if (c.skirtFrames > 2 * FPS) {
                c.active = false;
                c.dec.release();
                continue;
            }
            double off = c.dec.targetRel - dialRel;
            if (frame - c.lastSeen > RELEASE_FRAMES || Math.abs(off) > WINDOW_HZ + 500) {
                c.active = false;
                c.dec.release();
            } else {
                c.absHz = Math.round(iqCentre + c.dec.targetRel);
            }
        }
    }

    /**
     * True if a peak is probably just the spread-out edge of a much stronger
     * signal nearby: the closer it is, the less weaker it may be.
     */
    private static boolean isSkirt(double hz, double db, double strongHz, double strongDb) {
        double dist = Math.abs(hz - strongHz);
        if (dist < 70) return true;
        if (dist > 900) return false;
        return strongDb - db > 10 + 0.1 * dist;
    }

    private boolean seenEnough(double hz) {
        int slot = -1, oldest = 0;
        for (int i = 0; i < candHz.length; i++) {
            if (frame - candFrame[i] <= 2 && Math.abs(candHz[i] - hz) < 25) {
                slot = i;
                break;
            }
            if (candFrame[i] < candFrame[oldest]) oldest = i;
        }
        if (slot < 0) {
            slot = oldest;
            candCount[slot] = 0;
        }
        candHz[slot] = hz;
        candFrame[slot] = frame;
        return ++candCount[slot] >= 4;
    }

    private void assign(double hz) {
        Channel pick = null;
        for (Channel c : ch) if (!c.active) { pick = c; break; }
        if (pick == null) {   // all busy: take over the weakest one decoding nothing useful
            for (Channel c : ch) {
                if (frame - c.lockedAt > 10 * FPS && !c.showable() && (pick == null || c.lastDb < pick.lastDb)) pick = c;
            }
        }
        if (pick == null) {   // otherwise the one silent longest, if it has been a while
            for (Channel c : ch) if (pick == null || c.lastSeen < pick.lastSeen) pick = c;
            if (frame - pick.lastSeen < STEAL_FRAMES) return;
        }
        pick.dec.lockTo(hz);
        pick.lastSeen = frame;
        pick.lockedAt = frame;
        pick.lastDb = -999;
        pick.skirtFrames = 0;
        int me = java.util.Arrays.asList(ch).indexOf(pick);
        java.util.Arrays.fill(pick.both, 0);
        java.util.Arrays.fill(pick.either, 0);
        for (Channel o : ch) {
            o.both[me] = 0;
            o.either[me] = 0;
        }
        pick.active = true;
    }
}
