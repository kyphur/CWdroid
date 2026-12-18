package org.ham.cwdecoder;

import android.Manifest;
import android.app.Activity;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public final class MainActivity extends Activity {
    private static final String TAG = AudioEngine.TAG;

    private AudioManager am;
    private AudioEngine eng;
    private TextView status;
    private WaterfallView wf;
    private DecodeView dv;
    private SharedPreferences prefs;
    private final Handler h = new Handler(Looper.getMainLooper());
    private long lastLog;
    private boolean resumed;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);
        am = getSystemService(AudioManager.class);
        prefs = getSharedPreferences("cw", MODE_PRIVATE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF0B0E12);
        root.setFitsSystemWindows(true);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(0xFF151A21);
        int pad = dp(8);
        bar.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("CW Decoder");
        title.setTextColor(0xFFFFD84A);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setPadding(dp(6), 0, dp(18), 0);
        bar.addView(title);

        status = new TextView(this);
        status.setTextColor(0xFFDDE6F0);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        status.setMaxLines(2);
        bar.addView(status, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        bar.addView(button("Clear", v -> {
            if (eng != null) eng.skim.clearText();
        }));
        bar.addView(button("A−", v -> textSize(-3)));
        bar.addView(button("A+", v -> textSize(3)));
        root.addView(bar);

        wf = new WaterfallView(this);
        root.addView(wf, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(170)));

        dv = new DecodeView(this);
        dv.textSp = prefs.getFloat("textSp", 30);
        root.addView(dv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));

        setContentView(root);

        am.registerAudioDeviceCallback(new AudioDeviceCallback() {
            @Override
            public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
                if (resumed && eng != null && !eng.inputName.isEmpty() && !eng.usbInput && AudioEngine.findUsbInput(am) != null) restartAudio();
            }

            @Override
            public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
                if (resumed && eng != null && eng.usbInput && AudioEngine.findUsbInput(am) == null) restartAudio();
            }
        }, h);
    }

    private Button button(String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        b.setBackgroundColor(0xFF2A3546);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48));
        lp.leftMargin = dp(8);
        b.setLayoutParams(lp);
        b.setMinWidth(dp(64));
        return b;
    }

    private void textSize(int d) {
        dv.textSp = Math.max(16, Math.min(60, dv.textSp + d));
        prefs.edit().putFloat("textSp", dv.textSp).apply();
        dv.invalidate();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
            status.setText("Allow microphone access so the app can hear the radio.");
        } else {
            startAudio();
        }
        h.post(tick);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED && resumed) startAudio();
    }

    @Override
    protected void onPause() {
        resumed = false;
        h.removeCallbacks(tick);
        stopAudio();
        super.onPause();
    }

    private void startAudio() {
        if (eng != null) return;
        eng = new AudioEngine(am);
        wf.setEngine(eng);
        dv.setEngine(eng);
        eng.start();
        checkDump();
    }

    @Override
    protected void onNewIntent(android.content.Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        checkDump();
    }

    /** Test hook: --ei dump <seconds> records raw audio (16-bit mono 48 kHz) for analysis. */
    private void checkDump() {
        int sec = getIntent().getIntExtra("dump", 0);
        if (sec > 0 && eng != null) {
            getIntent().removeExtra("dump");
            eng.startDump(Math.min(sec, 60), new java.io.File(getExternalFilesDir(null), "audio.raw"));
        }
    }

    private void stopAudio() {
        if (eng != null) {
            eng.stop();
            eng = null;
        }
    }

    private void restartAudio() {
        Log.i(TAG, "Audio devices changed: reopening");
        stopAudio();
        startAudio();
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            AudioEngine e = eng;
            if (e != null) {
                wf.tick();
                dv.invalidate();
                String st;
                if (e.error != null) st = e.error;
                else if (e.inputName.isEmpty()) st = "Opening audio…";
                else {
                    st = "Input: " + e.inputName + "   Level " + Math.round(e.levelDb) + " dB";
                    if (!e.usbInput) st += "\nNo USB audio found – plug in the radio's USB cable.";
                    else if (e.levelDb < -60) st += "  (very low – raise the radio's USB audio out level)";
                    else if (e.levelDb > -1) st += "  (clipping – lower the radio's USB audio out level)";
                }
                status.setText(st);
                long now = System.currentTimeMillis();
                if (now - lastLog > 3000) {
                    lastLog = now;
                    logState(e);
                }
            }
            h.postDelayed(this, 33);
        }
    };

    private void logState(AudioEngine e) {
        StringBuilder sb = new StringBuilder();
        sb.append("in=").append(e.inputName).append(" lvl=").append(Math.round(e.levelDb)).append("dB");
        for (CwSkimmer.Channel c : e.skim.ch) {
            if (!c.active) continue;
            String t = c.dec.text;
            if (t.length() > 60) t = t.substring(t.length() - 60);
            sb.append("\n  ").append(c.absHz).append("Hz ").append(c.dec.wpm).append("wpm ")
                    .append(c.showable() ? "SHOW " : "hide ").append('[').append(t).append(']');
        }
        Log.i(TAG, sb.toString());
    }
}
