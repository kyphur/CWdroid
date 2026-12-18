package org.ham.cwdecoder;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.view.View;

/** Audio waterfall (LO_HZ..HI_HZ) with a pitch scale and markers for the signals being decoded. */
final class WaterfallView extends View {
    static final int[] COLORS = {
            0xFFFFD84A, 0xFF5FE0FF, 0xFF7CFF6B, 0xFFFF9F43,
            0xFFFF6BD6, 0xFF8FA8FF, 0xFFC8FF4A, 0xFFFF8080,
    };
    private static final int ROWS = 160;

    private AudioEngine eng;
    CatPort cat;
    private Bitmap bmp;
    private int[] px;
    private int w;
    private long lastFrame = -1;
    private final int[] lut = new int[256];
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Rect src = new Rect(), dst = new Rect();
    private final float dp;

    WaterfallView(Context c) {
        super(c);
        dp = getResources().getDisplayMetrics().density;
        for (int i = 0; i < 256; i++) {
            float t = i / 255f;
            // black -> deep blue -> cyan -> yellow -> white
            float r, g, b;
            if (t < 0.25f) { r = 0; g = 0; b = t / 0.25f * 0.6f; }
            else if (t < 0.5f) { float u = (t - 0.25f) / 0.25f; r = 0; g = u * 0.8f; b = 0.6f + 0.4f * u; }
            else if (t < 0.75f) { float u = (t - 0.5f) / 0.25f; r = u; g = 0.8f + 0.2f * u; b = 1 - u; }
            else { float u = (t - 0.75f) / 0.25f; r = 1; g = 1; b = u; }
            lut[i] = Color.rgb((int) (r * 255), (int) (g * 255), (int) (b * 255));
        }
    }

    void setEngine(AudioEngine e) {
        eng = e;
        bmp = null;
    }

    /** Called about 30 times a second from the UI. */
    void tick() {
        AudioEngine e = eng;
        if (e == null) return;
        long f = e.frames;
        if (f == lastFrame) return;
        lastFrame = f;
        if (bmp == null || w != e.row.length) {
            w = e.row.length;
            bmp = Bitmap.createBitmap(w, ROWS, Bitmap.Config.ARGB_8888);
            px = new int[w * ROWS];
            java.util.Arrays.fill(px, Color.BLACK);
        }
        System.arraycopy(px, 0, px, w, w * (ROWS - 1));
        synchronized (e.row) {
            for (int k = 0; k < w; k++) {
                int v = (int) ((e.row[k] + 3) * 255 / 33);
                px[k] = lut[Math.max(0, Math.min(255, v))];
            }
        }
        bmp.setPixels(px, 0, w, 0, 0, w, ROWS);
        invalidate();
    }

    private float xOf(double hz) {
        return (float) ((hz - AudioEngine.LO_HZ) / (AudioEngine.HI_HZ - AudioEngine.LO_HZ) * getWidth());
    }

    @Override
    protected void onDraw(Canvas c) {
        int W = getWidth(), H = getHeight();
        c.drawColor(Color.BLACK);
        float scaleH = 22 * dp;
        if (bmp != null) {
            src.set(0, 0, w, ROWS);
            dst.set(0, (int) scaleH, W, H);
            p.setFilterBitmap(true);
            c.drawBitmap(bmp, src, dst, p);
        }
        // pitch scale
        p.setTextSize(13 * dp);
        p.setStrokeWidth(dp);
        for (int hz = 500; hz < AudioEngine.HI_HZ; hz += 500) {
            float x = xOf(hz);
            p.setColor(0xFF8A96A8);
            c.drawLine(x, scaleH - 6 * dp, x, scaleH, p);
            p.setColor(0xFFDDE6F0);
            String s = hz + " Hz";
            c.drawText(s, x - p.measureText(s) / 2, scaleH - 8 * dp, p);
        }
        // where the dial frequency sits (CW pitch): red line
        CatPort k = cat;
        int dh = k != null ? k.dialAudioHz() : -1;
        if (dh > 0) {
            float x = xOf(dh);
            p.setColor(0xCCFF4040);
            p.setStrokeWidth(2 * dp);
            c.drawLine(x, scaleH, x, H, p);
        }
        // markers for the signals being decoded
        AudioEngine e = eng;
        if (e == null) return;
        CwSkimmer.Channel[] ch = e.skim.ch;
        p.setStrokeWidth(3 * dp);
        for (int i = 0; i < ch.length; i++) {
            if (!ch[i].active || !ch[i].showable()) continue;
            float x = xOf(ch[i].absHz);
            p.setColor(COLORS[i]);
            c.drawLine(x, scaleH, x, scaleH + 14 * dp, p);
            c.drawCircle(x, scaleH + 4 * dp, 4 * dp, p);
        }
    }
}
