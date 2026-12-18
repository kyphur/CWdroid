package org.ham.cwdecoder;

import java.util.Arrays;

/**
 * Morse decoder working straight from the I/Q stream.
 *
 * 48 kHz I/Q -> mix the chosen signal down to 0 Hz -> low-pass and decimate to
 * 1 kHz -> narrow (about 80 Hz) moving-average filter -> envelope -> adaptive
 * on/off threshold -> mark/space timing -> speed estimate from the dot/dash
 * clusters -> Morse table.
 *
 * Everything except the volatile read-outs runs on the signal thread.
 */
final class CwDecoder {
    private static final int FS = 48000;
    private static final int DEC = 48;          // 48 kHz -> 1 kHz
    private static final int MA = 8;            // moving-average length at 1 kHz (two in cascade)
    private static final int GLITCH_MS = 6;     // ignore on/off flickers shorter than this

    // read by the UI
    volatile String text = "";
    volatile int wpm;
    volatile boolean locked;
    /** Signal being decoded, Hz relative to the I/Q centre (NaN when none). */
    volatile double targetRel = Double.NaN;

    private final StringBuilder out = new StringBuilder();
    private final StringBuilder symbol = new StringBuilder();

    // mixer
    private double pc = 1, ps = 0, sc = 1, ss = 0;
    // two one-pole low-pass stages at 48 kHz (complex)
    private double l1r, l1i, l2r, l2i;
    private static final double LP = 1 - Math.exp(-2 * Math.PI * 150.0 / FS);
    private int decCount;
    // two moving averages at 1 kHz
    private final double[] m1r = new double[MA], m1i = new double[MA], m2r = new double[MA], m2i = new double[MA];
    private double s1r, s1i, s2r, s2i;
    private int mIdx;

    // levels
    private double peak = 0, noise = 0;
    private int warm;   // ms of listening since the target was set
    private boolean state;
    private int run, pend;
    private boolean charPending, spaceDone = true;

    // speed
    private double dot = 60;   // ms (20 WPM)
    /** Recent gaps (ms), to learn where this sender's characters end. */
    private final double[] gaps = new double[40];
    private int gapCount, gapIdx;
    /** Learned silence that ends a character (ms), or 0 = use the textbook 2.5 dots. */
    private double learnedCharGap;
    /** Recent gaps between characters (ms), to learn where words end (Farnsworth). */
    private final double[] longGaps = new double[30];
    private int longCount, longIdx;
    private double learnedWordGap;
    private final double[] marks = new double[24];
    private int markCount, markIdx;
    private boolean speedOk;   // true once the dot/dash clusters have been seen


    // ------------------------------------------------------------------ tracking

    /** Starts decoding a new signal at {@code hz} (relative to the I/Q centre). */
    void lockTo(double hz) {
        newSignal();
        out.setLength(0);
        text = "";
        wpm = 0;
        setTarget(hz);
    }

    /** Follows small drifts of the same signal. */
    void nudge(double hz) {
        setTarget(targetRel + (hz - targetRel) * 0.1);
    }

    /** The I/Q centre moved by {@code d} Hz (dial or mode change): same signal, new offset. */
    void shift(double d) {
        if (locked) setTarget(targetRel - d);
    }

    /** True while the key is down (signal present). */
    boolean keyDown() {
        return locked && state;
    }

    void release() {
        locked = false;
        targetRel = Double.NaN;
    }

    private void setTarget(double hz) {
        targetRel = hz;
        locked = true;
        double w = -2 * Math.PI * hz / FS;
        sc = Math.cos(w);
        ss = Math.sin(w);
    }

    private void newSignal() {
        symbol.setLength(0);
        charPending = false;
        peak = 0;
        noise = 0;
        warm = 0;
        markCount = 0;
        speedOk = false;
        dot = 60;
        gapCount = 0;
        learnedCharGap = 0;
        longCount = 0;
        learnedWordGap = 0;
        state = false;
        run = 0;
        pend = 0;
        spaceDone = true;
    }

    // ------------------------------------------------------------------ samples

    /** One 48 kHz I/Q sample (after DC removal and balance). */
    void sample(double i, double q) {
        if (!locked) return;
        // mix down: (i + jq) * (pc + j ps)
        double r = i * pc - q * ps;
        double m = i * ps + q * pc;
        double nc = pc * sc - ps * ss;
        ps = pc * ss + ps * sc;
        pc = nc;
        l1r += (r - l1r) * LP;
        l1i += (m - l1i) * LP;
        l2r += (l1r - l2r) * LP;
        l2i += (l1i - l2i) * LP;
        if (++decCount < DEC) return;
        decCount = 0;
        double mag = Math.sqrt(pc * pc + ps * ps);
        pc /= mag;
        ps /= mag;
        env1k(l2r, l2i);
    }

    private void env1k(double r, double m) {
        s1r += r - m1r[mIdx];
        s1i += m - m1i[mIdx];
        m1r[mIdx] = r;
        m1i[mIdx] = m;
        double ar = s1r / MA, ai = s1i / MA;
        s2r += ar - m2r[mIdx];
        s2i += ai - m2i[mIdx];
        m2r[mIdx] = ar;
        m2i[mIdx] = ai;
        mIdx = (mIdx + 1) % MA;
        double e = Math.hypot(s2r / MA, s2i / MA);

        // adaptive levels: noise = average envelope while the key is up,
        // peak = recent key-down level, slowly sinking towards the noise
        if (warm < 300) {   // first 0.3 s: filters settle, then learn the noise
            if (++warm > 30) noise += (e - noise) * 0.05;
            peak = noise;
            return;
        }
        if (!state) noise += (e - noise) * (e < noise ? 0.02 : 0.005);
        if (e > peak) peak = e;
        else peak -= (peak - noise) * 0.0008;
        boolean strong = peak > noise * 6.0;
        double hi = noise + 0.55 * (peak - noise), lo = noise + 0.40 * (peak - noise);
        boolean on = strong && (state ? e > lo : e > hi);

        run++;
        if (on == state) {
            pend = 0;
        } else if (++pend >= GLITCH_MS) {
            endRun(state, run - pend);
            state = on;
            run = pend;
            pend = 0;
        }
        if (!state) {
            if (charPending && run > charGap()) flushChar();
            if (!spaceDone && run > wordGap()) {
                emit(' ');
                spaceDone = true;
            }
        }
    }

    /**
     * Silence that ends a character. Textbook spacing is 1 dot inside a
     * character and 3 between characters, but many senders use 2 or less
     * between characters. When the recent gaps fall into two clearly separate
     * groups, split between them; otherwise use 2.5 dots.
     */
    private double charGap() {
        double g = learnedCharGap > 0 ? learnedCharGap : 2.5 * dot;
        return Math.max(1.5 * dot, Math.min(2.5 * dot, g));
    }

    /**
     * Silence that ends a word: 7 dots in textbook spacing, so 6 normally. With
     * Farnsworth spacing (letters sent fast, long gaps between them; W1AW's slow
     * practice uses 18-dot letter gaps and 43-dot word gaps) the letter gaps alone
     * pass 6 dots. So the gaps between characters are learned: letters outnumber
     * words, so the lower quarter of them is a letter gap. When that is clearly
     * longer than textbook (over 5 dots), a word must be 1.7 times longer still.
     * Normal senders keep the 6-dot rule.
     */
    private double wordGap() {
        return Math.max(6 * dot, learnedWordGap);
    }

    private void learnWordGap() {
        if (longCount < 5) return;
        double[] g = Arrays.copyOf(longGaps, longCount);
        Arrays.sort(g);
        double letter = g[g.length / 4];
        learnedWordGap = letter > 5 * dot ? 1.7 * letter : 0;
    }

    private void learnGaps() {
        if (gapCount < 12) return;
        double[] g = Arrays.copyOf(gaps, gapCount);
        Arrays.sort(g);
        double bestRatio = 0, split = 0;
        for (int i = 3; i <= g.length - 3; i++) {   // at least 3 gaps on each side
            double r = g[i] / Math.max(1, g[i - 1]);
            if (r > bestRatio) {
                bestRatio = r;
                split = Math.sqrt(g[i] * g[i - 1]);
            }
        }
        learnedCharGap = bestRatio >= 1.5 ? split : 0;
    }

    private void endRun(boolean wasMark, int len) {
        if (!wasMark) {
            if (len > 0.3 * dot && len < 6 * dot) {
                gaps[gapIdx] = len;
                gapIdx = (gapIdx + 1) % gaps.length;
                if (gapCount < gaps.length) gapCount++;
                learnGaps();
            }
            if (len > charGap() && len < 100 * dot) {
                longGaps[longIdx] = len;
                longIdx = (longIdx + 1) % longGaps.length;
                if (longCount < longGaps.length) longCount++;
                learnWordGap();
            }
            return;
        }
        if (len > 12 * dot && len > 400) {   // a long carrier, not Morse
            symbol.setLength(0);
            charPending = false;
            return;
        }
        if (len < 0.25 * dot && len < 20) return;   // a noise blip, not an element
        symbol.append(len < 2 * dot ? '.' : '-');
        charPending = true;
        spaceDone = false;
        marks[markIdx] = len;
        markIdx = (markIdx + 1) % marks.length;
        if (markCount < marks.length) markCount++;
        updateSpeed();
        if (symbol.length() > 7) {   // runaway: give up on this character
            if (speedOk) emit('*');
            symbol.setLength(0);
            charPending = false;
        }
    }

    /** Splits recent marks into dots and dashes at the biggest ratio gap. */
    private void updateSpeed() {
        if (markCount < 4) return;
        double[] m = Arrays.copyOf(marks, markCount);
        Arrays.sort(m);
        // try every split point; keep the one whose two groups look most like
        // dots and dashes (dash/dot ratio near 3, little spread inside groups)
        double bestScore = Double.MAX_VALUE, est = 0;
        for (int split = 1; split < m.length; split++) {
            double dots = 0, dashes = 0;
            for (int k = 0; k < split; k++) dots += m[k];
            for (int k = split; k < m.length; k++) dashes += m[k];
            dots /= split;
            dashes /= (m.length - split);
            double ratio = dashes / Math.max(1, dots);
            if (ratio < 2 || ratio > 4.5) continue;
            double unit = (dots + dashes / 3) / 2, err = 0;
            for (int k = 0; k < split; k++) err += Math.abs(m[k] - dots);
            for (int k = split; k < m.length; k++) err += Math.abs(m[k] - dashes);
            double score = err / (m.length * unit) + Math.abs(ratio - 3) * 0.2;
            if (score < bestScore) {
                bestScore = score;
                est = unit;
            }
        }
        if (est <= 0) return;
        if (!speedOk) {   // first good look at the speed: jump straight to it
            speedOk = true;
            dot = Math.max(25, Math.min(250, est));
            wpm = (int) Math.round(1200 / dot);
            return;
        }
        dot = Math.max(25, Math.min(250, dot * 0.7 + est * 0.3));
        wpm = (int) Math.round(1200 / dot);
    }

    private void flushChar() {
        if (symbol.length() > 0) {
            String c = lookup(symbol.toString());
            if (speedOk || !c.equals("*")) emit(c);
        }
        symbol.setLength(0);
        charPending = false;
    }

    private void emit(char c) {
        emit(String.valueOf(c));
    }

    private void emit(String s) {
        if (s.equals(" ") && (out.length() == 0 || out.charAt(out.length() - 1) == ' ')) return;
        out.append(s);
        if (out.length() > 400) out.delete(0, out.length() - 300);
        text = out.toString();
    }

    void clear() {
        out.setLength(0);
        text = "";
    }

    // ------------------------------------------------------------------ table

    private static final String[][] TABLE = {
            {".-", "A"}, {"-...", "B"}, {"-.-.", "C"}, {"-..", "D"}, {".", "E"}, {"..-.", "F"},
            {"--.", "G"}, {"....", "H"}, {"..", "I"}, {".---", "J"}, {"-.-", "K"}, {".-..", "L"},
            {"--", "M"}, {"-.", "N"}, {"---", "O"}, {".--.", "P"}, {"--.-", "Q"}, {".-.", "R"},
            {"...", "S"}, {"-", "T"}, {"..-", "U"}, {"...-", "V"}, {".--", "W"}, {"-..-", "X"},
            {"-.--", "Y"}, {"--..", "Z"},
            {"-----", "0"}, {".----", "1"}, {"..---", "2"}, {"...--", "3"}, {"....-", "4"},
            {".....", "5"}, {"-....", "6"}, {"--...", "7"}, {"---..", "8"}, {"----.", "9"},
            {".-.-.-", "."}, {"--..--", ","}, {"..--..", "?"}, {"-..-.", "/"}, {"-...-", "="},
            {".-.-.", "<AR>"}, {"...-.-", "<SK>"}, {"-.--.", "<KN>"}, {"-....-", "-"},
            {".----.", "'"}, {"---...", ":"}, {".--.-.", "@"}, {"........", "<HH>"},
    };

    static String lookup(String code) {
        for (String[] e : TABLE) if (e[0].equals(code)) return e[1];
        return "*";
    }
}
