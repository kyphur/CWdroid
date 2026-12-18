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
    private TextView status, radio, rfLabel;
    private android.widget.SeekBar rfBar;
    private LinearLayout rfRow;
    private boolean rfDragging;
    private Button spkBtn;
    private AutoGain auto;
    private Button autoBtn;
    private CatPort cat;
    private android.hardware.usb.UsbManager um;
    private static final String ACTION_USB_PERM = "org.ham.cwdecoder.USB_PERMISSION";
    private boolean permAsked;
    private final android.content.BroadcastReceiver usbRx = new android.content.BroadcastReceiver() {
        @Override
        public void onReceive(android.content.Context c, android.content.Intent i) {
            String a = i.getAction();
            if (ACTION_USB_PERM.equals(a) || android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(a)) {
                if (resumed) startCat();
            } else if (android.hardware.usb.UsbManager.ACTION_USB_DEVICE_DETACHED.equals(a)) {
                stopCat();
                permAsked = false;
            }
        }
    };
    private WaterfallView wf;
    private DecodeView dv;
    private SharedPreferences prefs;
    private final Handler h = new Handler(Looper.getMainLooper());
    private long lastLog;
    private boolean resumed;
    /** Phone-sized screen (narrowest side under 600 dp): two-line top bar, smaller text. */
    private boolean phone;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);
        am = getSystemService(AudioManager.class);
        um = getSystemService(android.hardware.usb.UsbManager.class);
        android.content.IntentFilter f = new android.content.IntentFilter(ACTION_USB_PERM);
        f.addAction(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED);
        f.addAction(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_DETACHED);
        registerReceiver(usbRx, f, RECEIVER_EXPORTED);
        prefs = getSharedPreferences("cw", MODE_PRIVATE);
        phone = getResources().getConfiguration().smallestScreenWidthDp < 600;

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
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, phone ? 18 : 22);
        title.setPadding(dp(6), 0, dp(phone ? 12 : 18), 0);
        bar.addView(title);

        radio = new TextView(this);
        radio.setTextColor(0xFF5FE0FF);
        radio.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        radio.setTextSize(TypedValue.COMPLEX_UNIT_SP, phone ? 20 : 24);
        radio.setPadding(0, 0, dp(18), 0);
        bar.addView(radio);

        status = new TextView(this);
        status.setTextColor(0xFFDDE6F0);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, phone ? 13 : 16);
        status.setMaxLines(2);
        // On a phone the status and buttons go on a second line under the title and dial.
        LinearLayout row2 = bar;
        if (phone) {
            row2 = new LinearLayout(this);
            row2.setOrientation(LinearLayout.HORIZONTAL);
            row2.setGravity(Gravity.CENTER_VERTICAL);
            row2.setBackgroundColor(0xFF151A21);
            row2.setPadding(pad, 0, pad, pad);
            status.setPadding(dp(6), 0, 0, 0);
        }
        row2.addView(status, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        spkBtn = button("Speaker", v -> {
            boolean on = !prefs.getBoolean("monitor", false);
            prefs.edit().putBoolean("monitor", on).apply();
            if (eng != null) {
                eng.monitorError = null;
                eng.monitor = on;
            }
            showSpeaker();
        });
        row2.addView(spkBtn);
        row2.addView(button("Clear", v -> {
            if (eng != null) eng.skim.clearText();
        }));
        row2.addView(button("A−", v -> textSize(-3)));
        row2.addView(button("A+", v -> textSize(3)));
        root.addView(bar);
        if (phone) root.addView(row2);

        // RF gain row (sets the radio's RF gain over CAT)
        rfRow = new LinearLayout(this);
        rfRow.setOrientation(LinearLayout.HORIZONTAL);
        rfRow.setGravity(Gravity.CENTER_VERTICAL);
        rfRow.setBackgroundColor(0xFF151A21);
        rfRow.setPadding(dp(phone ? 8 : 14), 0, dp(phone ? 8 : 14), dp(6));
        rfLabel = new TextView(this);
        rfLabel.setTextColor(0xFFDDE6F0);
        rfLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, phone ? 14 : 18);
        rfLabel.setMinWidth(dp(phone ? 96 : 150));
        rfRow.addView(rfLabel);
        rfRow.addView(button("−", v -> nudgeRf(-13)));
        rfBar = new android.widget.SeekBar(this);
        rfBar.setMax(255);
        rfBar.setProgressTintList(android.content.res.ColorStateList.valueOf(0xFF5FE0FF));
        rfBar.setThumbTintList(android.content.res.ColorStateList.valueOf(0xFFFFD84A));
        rfBar.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(android.widget.SeekBar sb, int v, boolean fromUser) {
                if (fromUser && cat != null) cat.setRfGain(v);
                rfLabel.setText("RF gain " + Math.round(v * 100 / 255.0) + "%");
            }

            @Override
            public void onStartTrackingTouch(android.widget.SeekBar sb) {
                rfDragging = true;
                stopAuto();
            }

            @Override
            public void onStopTrackingTouch(android.widget.SeekBar sb) {
                rfDragging = false;
            }
        });
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(0, dp(48), 1);
        sl.leftMargin = dp(8);
        rfRow.addView(rfBar, sl);
        rfRow.addView(button("+", v -> nudgeRf(13)));
        autoBtn = button("Auto", v -> toggleAuto());
        rfRow.addView(autoBtn);
        rfRow.setVisibility(View.GONE);
        root.addView(rfRow);

        wf = new WaterfallView(this);
        root.addView(wf, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(phone ? 130 : 170)));

        dv = new DecodeView(this);
        dv.textSp = prefs.getFloat("textSp", phone ? 22 : 30);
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
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, phone ? 15 : 18);
        b.setBackgroundColor(0xFF2A3546);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(phone ? 44 : 48));
        lp.leftMargin = dp(phone ? 5 : 8);
        b.setLayoutParams(lp);
        b.setMinWidth(dp(phone ? 44 : 64));
        b.setMinimumWidth(dp(phone ? 44 : 64));
        if (phone) b.setPadding(dp(8), 0, dp(8), 0);
        return b;
    }

    private void toggleAuto() {
        if (auto != null) {
            stopAuto(true);
            return;
        }
        if (cat == null || eng == null || cat.rfGain < 0) return;
        double hz = AutoGain.pickTarget(eng, cat);
        if (hz <= 0) {
            showAutoMsg("Auto gain: no signal to work on yet.");
            return;
        }
        auto = new AutoGain(eng, cat, hz);
        autoBtn.setText("Stop");
    }

    private void stopAuto() {
        stopAuto(false);
    }

    private void stopAuto(boolean restore) {
        if (auto != null) {
            auto.cancel(restore);
            auto = null;
            autoBtn.setText("Auto");
        }
    }

    private void showAutoMsg(String m) {
        android.widget.Toast.makeText(this, m, android.widget.Toast.LENGTH_LONG).show();
        if (cat != null && cat.rfGain >= 0) rfLabel.setText("RF gain " + Math.round(cat.rfGain * 100 / 255.0) + "%");
    }

    private void nudgeRf(int d) {
        stopAuto();
        if (cat == null || cat.rfGain < 0) return;
        int v = Math.max(0, Math.min(255, cat.rfGain + d));
        cat.setRfGain(v);
        rfBar.setProgress(v);
    }

    private void showSpeaker() {
        boolean on = prefs.getBoolean("monitor", false);
        spkBtn.setText(on ? "Speaker ON" : "Speaker");
        spkBtn.setBackgroundColor(on ? 0xFF1F7A3A : 0xFF2A3546);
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
        startCat();
        h.post(tick);
    }

    private void startCat() {
        if (cat != null) return;
        android.hardware.usb.UsbDevice d = CatPort.find(um);
        if (d == null) {
            radio.setText("");
            return;
        }
        if (!um.hasPermission(d)) {
            if (!permAsked) {
                permAsked = true;
                android.content.Intent i = new android.content.Intent(ACTION_USB_PERM).setPackage(getPackageName());
                um.requestPermission(d, android.app.PendingIntent.getBroadcast(this, 0, i,
                        android.app.PendingIntent.FLAG_MUTABLE | android.app.PendingIntent.FLAG_UPDATE_CURRENT));
            }
            return;
        }
        cat = new CatPort(um, d);
        wf.cat = cat;
        dv.cat = cat;
        cat.start();
    }

    private void stopCat() {
        if (cat != null) {
            cat.stop();
            cat = null;
            wf.cat = null;
            dv.cat = null;
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED && resumed) startAudio();
    }

    @Override
    protected void onPause() {
        resumed = false;
        h.removeCallbacks(tick);
        stopAuto(true);
        stopAudio();
        stopCat();
        super.onPause();
    }

    private void startAudio() {
        if (eng != null) return;
        eng = new AudioEngine(am);
        eng.monitor = prefs.getBoolean("monitor", false);
        showSpeaker();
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
                    st = (e.usbInput ? "USB audio" : "Tablet mic") + "  " + Math.round(e.levelDb) + " dB";
                    if (!e.usbInput) st += "\nNo USB audio found – plug in the radio's USB cable.";
                    else if (e.levelDb < -60) st += "\nVery low";
                    else if (e.levelDb > -3) st += "\nToo loud – lower RF gain";
                }
                if (e.monitorError != null) {
                    st = e.monitorError;
                    if (prefs.getBoolean("monitor", false)) {
                        prefs.edit().putBoolean("monitor", false).apply();
                        showSpeaker();
                    }
                }
                status.setText(st);
                CatPort k = cat;
                if (auto != null) {
                    auto.tick();
                    if (auto.done) {
                        showAutoMsg(auto.status);
                        auto = null;
                        autoBtn.setText("Auto");
                    }
                }
                boolean rfOk = k != null && k.status == null && k.hasRfGain && k.rfGain >= 0;
                rfRow.setVisibility(rfOk ? View.VISIBLE : View.GONE);
                if (rfOk && (auto != null || (!rfDragging && System.currentTimeMillis() - k.rfSetAt > 1000))
                        && rfBar.getProgress() != k.rfGain) rfBar.setProgress(k.rfGain);
                if (rfOk && auto != null) rfLabel.setText(auto.status.replace("Auto gain: testing ", "Testing "));
                if (k == null) radio.setText("");
                else if (k.status != null) {
                    radio.setText("");
                    status.setText(k.status + "\n" + st);
                } else {
                    String mn = k.modeName();
                    radio.setText(CatPort.fmtDial(k.dialHz) + "  " + mn);
                }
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
        CatPort k = cat;
        if (k != null) sb.append("cat=").append(k.status != null ? k.status : k.dialHz + " " + k.modeName() + " pitch " + k.pitchHz + " rf " + k.rfGain).append(' ');
        sb.append("in=").append(e.inputName).append(" lvl=").append(Math.round(e.levelDb)).append("dB");
        for (CwSkimmer.Channel c : e.skim.ch) {
            if (!c.active) continue;
            String t = c.dec.text;
            if (t.length() > 60) t = t.substring(t.length() - 60);
            sb.append("\n  ").append(c.absHz).append("Hz ");
            if (k != null && k.rfOf(c.absHz) > 0) sb.append(k.rfOf(c.absHz)).append(' ');
            sb.append(c.dec.wpm).append("wpm ")
                    .append(c.showable() ? "SHOW " : "hide ").append('[').append(t).append(']');
        }
        Log.i(TAG, sb.toString());
    }
}
