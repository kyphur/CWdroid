package org.ham.cwdecoder;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/** One line per signal: pitch, speed, likely callsign, then the decoded text. */
final class DecodeView extends View {
    private AudioEngine eng;
    CatPort cat;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float dp;
    float textSp = 30;

    DecodeView(Context c) {
        super(c);
        dp = getResources().getDisplayMetrics().density;
    }

    void setEngine(AudioEngine e) {
        eng = e;
    }

    @Override
    protected void onDraw(Canvas c) {
        int W = getWidth(), H = getHeight();
        c.drawColor(0xFF0B0E12);
        AudioEngine e = eng;
        float pad = 12 * dp;
        if (e == null) return;

        List<Integer> show = new ArrayList<>();
        CwSkimmer.Channel[] ch = e.skim.ch;
        for (int i = 0; i < ch.length; i++) if (ch[i].active && ch[i].showable()) show.add(i);
        show.sort((a, b) -> Long.compare(ch[a].absHz, ch[b].absHz));

        if (show.isEmpty()) {
            p.setTypeface(Typeface.DEFAULT);
            p.setTextSize(22 * dp);
            p.setColor(0xFFDDE6F0);
            String msg = e.error != null ? e.error : "Listening for CW…";
            c.drawText(msg, pad, pad + 28 * dp, p);
            p.setTextSize(17 * dp);
            p.setColor(0xFFA8B4C4);
            if (W < 500 * dp) {
                c.drawText("Each signal between " + AudioEngine.LO_HZ + " and " + AudioEngine.HI_HZ + " Hz", pad, pad + 60 * dp, p);
                c.drawText("in the audio gets a line.", pad, pad + 84 * dp, p);
            } else {
                c.drawText("Signals between " + AudioEngine.LO_HZ + " and " + AudioEngine.HI_HZ
                        + " Hz in the audio get a line each.", pad, pad + 60 * dp, p);
            }
            return;
        }

        float ts = textSp * dp;
        // Narrow screen (phone in portrait): frequency and speed on a small line above
        // the text, so the decoded text gets the full width.
        boolean stacked = W < 500 * dp;
        float headH = stacked ? 24 * dp : 0;
        float lineH = stacked ? headH + ts * 1.5f : ts * 1.9f;
        float y = pad;
        float labelW = stacked ? 14 * dp : 175 * dp;
        for (int idx : show) {
            if (y + lineH > H) break;
            CwSkimmer.Channel k = ch[idx];
            int col = WaterfallView.COLORS[idx];
            // colour tab matching the waterfall marker
            p.setColor(col);
            c.drawRect(pad, y + 4 * dp, pad + 6 * dp, y + lineH - 8 * dp, p);
            // pitch and speed
            p.setTypeface(Typeface.DEFAULT_BOLD);
            p.setTextSize(18 * dp);
            p.setColor(col);
            CatPort cp = cat;
            long rf = cp != null ? cp.rfOf(k.absHz) : 0;
            String head = rf > 0 ? CatPort.fmtKhz(rf) : k.absHz + " Hz";
            c.drawText(head, pad + 14 * dp, y + (stacked ? 18 : 22) * dp, p);
            float headEnd = pad + 14 * dp + p.measureText(head + "   ");
            p.setTypeface(Typeface.DEFAULT);
            p.setColor(0xFFDDE6F0);
            int wpm = k.dec.wpm;
            String sub = wpm > 0 ? wpm + " wpm" : "– wpm";
            if (rf > 0) sub += "  " + k.absHz + " Hz";
            p.setTextSize(15 * dp);
            if (stacked) c.drawText(sub, headEnd, y + 18 * dp, p);
            else c.drawText(sub, pad + 14 * dp, y + 46 * dp, p);
            // call guess
            String text = k.dec.text;
            String call = CallGuess.guess(text);
            float x = pad + labelW;
            p.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
            p.setTextSize(ts);
            float base = y + headH + ts * 1.15f;
            if (call != null) {
                p.setColor(0xFFFFD84A);
                c.drawText(call, x, base, p);
                x += p.measureText(call + "  ");
            }
            // text: the newest part that fits
            p.setTypeface(Typeface.MONOSPACE);
            p.setColor(Color.WHITE);
            float avail = W - x - pad;
            int n = p.breakText(text, false, avail, null);
            String tail = text.substring(text.length() - n);
            c.drawText(tail, x, base, p);
            // separator
            p.setColor(0xFF2A3340);
            c.drawRect(pad, y + lineH - 2 * dp, W - pad, y + lineH - dp, p);
            y += lineH;
        }
    }
}
