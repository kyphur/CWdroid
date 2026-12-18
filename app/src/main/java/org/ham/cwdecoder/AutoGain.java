package org.ham.cwdecoder;

import android.util.Log;

import java.util.Arrays;

/**
 * One-shot RF gain search. Steps the radio's RF gain from high to low and,
 * at each step, measures the chosen signal's keying contrast (key-down level
 * minus the level in the gaps) and whether the audio clips. Then keeps the
 * highest gain whose contrast is within 3 dB of the best, without clipping.
 *
 * Driven from the UI thread by {@link #tick()}.
 */
final class AutoGain {
    private static final int[] STEPS = {255, 200, 160, 125, 95, 70, 45};
    private static final long SETTLE_MS = 500, STEP_MS = 2000;

    private final AudioEngine eng;
    private final CatPort cat;
    private final int startGain;
    final double targetHz;
    private int idx = -1;
    private long stepAt;
    private boolean measuring;
    private final float[] contrast = new float[STEPS.length];
    private final boolean[] clipped = new boolean[STEPS.length];
    private final float[] peak = new float[1];

    volatile String status = "";
    boolean done;

    AutoGain(AudioEngine eng, CatPort cat, double targetHz) {
        this.eng = eng;
        this.cat = cat;
        this.targetHz = targetHz;
        this.startGain = cat.rfGain;
        eng.setProbe(targetHz);
        next();
    }

    /** Picks the signal to optimise: the one on the CW pitch, else the strongest being decoded. */
    static double pickTarget(AudioEngine eng, CatPort cat) {
        int pitch = cat.dialAudioHz();
        CwSkimmer.Channel best = null;
        for (CwSkimmer.Channel c : eng.skim.ch) {
            if (!c.active) continue;
            if (pitch > 0 && Math.abs(c.absHz - pitch) < 150) return c.absHz;
            if (c.showable() && (best == null || c.lastDb > best.lastDb)) best = c;
        }
        if (best != null) return best.absHz;
        return pitch > 0 ? pitch : -1;
    }

    private void next() {
        idx++;
        if (idx >= STEPS.length) {
            finish();
            return;
        }
        cat.setRfGain(STEPS[idx]);
        stepAt = System.currentTimeMillis();
        measuring = false;
        status = "Auto gain: testing " + (idx + 1) + " of " + STEPS.length + "…";
    }

    void tick() {
        if (done) return;
        long t = System.currentTimeMillis() - stepAt;
        if (!measuring && t >= SETTLE_MS) {
            eng.resetProbe();
            measuring = true;
        }
        if (t < SETTLE_MS + STEP_MS) return;
        float[] env = eng.probeData(peak);
        if (env.length > 200) {
            float[] s = env.clone();
            Arrays.sort(s);
            float hi = s[(int) (s.length * 0.90)], lo = s[(int) (s.length * 0.20)];
            contrast[idx] = hi - lo;
        }
        clipped[idx] = peak[0] > 0.8f;   // within 2 dB of full scale
        Log.i(AudioEngine.TAG, "AutoGain rf=" + STEPS[idx] + " contrast=" + contrast[idx]
                + " peak=" + Math.round(20 * Math.log10(peak[0] + 1e-9)) + "dB n=" + env.length);
        next();
    }

    private void finish() {
        done = true;
        eng.setProbe(-1);
        float best = 0;
        for (int i = 0; i < STEPS.length; i++) if (!clipped[i]) best = Math.max(best, contrast[i]);
        if (best < 8) {
            cat.setRfGain(startGain);
            status = "Auto gain: no clear keying heard – gain put back. Try while the station is sending.";
            Log.i(AudioEngine.TAG, "AutoGain: no signal, restored " + startGain);
            return;
        }
        int pick = -1;
        for (int i = 0; i < STEPS.length; i++) {
            if (!clipped[i] && contrast[i] >= best - 3) {
                pick = i;   // first = highest gain
                break;
            }
        }
        cat.setRfGain(STEPS[pick]);
        status = "Auto gain: set RF gain to " + Math.round(STEPS[pick] * 100 / 255.0) + "% (contrast "
                + Math.round(contrast[pick]) + " dB)";
        Log.i(AudioEngine.TAG, "AutoGain picked " + STEPS[pick]);
    }

    /** Stops early; with {@code restore}, puts the gain back where it was. */
    void cancel(boolean restore) {
        if (done) return;
        done = true;
        eng.setProbe(-1);
        if (restore) cat.setRfGain(startGain);
        status = "";
    }
}
