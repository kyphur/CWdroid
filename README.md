# CWdroid

A lean CW (Morse code) decoder for Android tablets and phones. Plug your radio into the tablet or phone with one USB cable and it decodes every CW signal in the receiver's audio, one line per station. It also reads your frequency from the radio and shows each station's real frequency.

Built for portable operating (POTA, field days) with a small rig and a tablet or phone, no PC needed.

> **Status:** early development (v0.1). Tested on air on:
> - a **Samsung Galaxy Tab S9** tablet with a Yaesu FTDX10, a QRP Labs QMX and a Xiegu X6100
> - a **Samsung Galaxy S23 Ultra** phone with a Xiegu X6100 (stock firmware and x6X00 firmware)

---

## Features

- **Decodes up to 8 CW signals at once**, anywhere from 200 to 2800 Hz in the audio, each on its own line with its frequency, speed (WPM) and a *possible* callsign picked out of the text (yellow).
- **Learns each sender's spacing** between letters and words, so hand-sent and bug-sent CW with tight letter gaps still copies cleanly, and Farnsworth-spaced code (fast letters with long gaps, as in W1AW's slow code practice) comes out as words instead of single letters.
- **Waterfall** of the receiver audio, with a coloured marker on each signal being decoded and a red line at your CW pitch (where a zero-beat station sits).
- **CAT control (read only, plus RF gain):** shows the radio's frequency and mode, follows your CW pitch setting, and turns each decoded signal's audio pitch into its real on-air frequency.
- **RF gain from the app:** a slider with − and +, so you don't have to reach for the radio's knob.
- **Auto gain:** tap **Auto** while a station is sending. The app tries several RF gain settings over about 15 seconds and keeps the one that gives the cleanest keying without overloading.
- **Speaker:** plays the radio's audio on the tablet or phone's own speaker, with automatic level control. Useful when the radio's headphone audio is going to the app. For safety the sound only ever goes to the built-in speaker, never back to the radio over USB (which would transmit it).
- **Dark theme** with large, high-contrast text. **A−** / **A+** change the text size, **Clear** empties the lines.
- **Tablet and phone layouts:** on a phone, the top bar uses two lines and each station's frequency sits above its text.

## Supported radios

The app recognises the radio from its USB ID and picks the right CAT driver by itself.

| Radio | Audio | CAT | RF gain from the app | Notes |
|---|---|---|---|---|
| **Yaesu FTDX10** | USB audio | Yes (Enhanced COM port, 38400 baud found automatically) | Yes | |
| **QRP Labs QMX** | USB audio | Yes | Not yet | If the QMX's IQ mode is on, the app turns it off so you get normal audio. |
| **Xiegu X6100** | USB audio | Yes (CI-V, port, speed and address found automatically) | Yes | Works with the stock firmware and the x6X00 firmware. A plain USB-C to USB-C cable does not work; it needs a small adapter, see [Hookup](#hookup). |

Any other radio that appears to Android as a USB sound card will still decode, just without CAT (the lines then show audio pitch in Hz instead of the on-air frequency).

### What the app sends to the radio

The app only **reads** from the radio, with these exceptions:

- **RF gain**, but only when you move the RF gain slider, tap − / +, or tap **Auto**.
- **QMX only:** `Q90;` (IQ mode off) when it connects, and only if IQ mode was on.

It never sends any command that transmits. On the X6100 the serial port's DTR and RTS lines are held off, so they can't key the radio.

## Hookup

You need an Android tablet or phone with USB host (OTG) support, Android 13 or newer.

- **FTDX10 / QMX:** one USB cable from the radio to the tablet's USB-C port. For the FTDX10 that's its USB-B port; the QMX's USB-C to USB-C works directly.
- **Xiegu X6100:** a plain USB-C to USB-C cable from the tablet or phone to the radio does **not** work. The tablet or phone never sees the radio. (When two USB-C devices are connected, each one has to identify itself before the link starts, and the X6100's USB-C port doesn't.) Connect it this way instead:

  **Tablet or phone (USB-C port) → OTG adapter → USB-A to USB-C cable → X6100's DEV port**

  The OTG adapter is a small, common part with a **USB-C plug** on one end (into the tablet or phone) and a **full-size USB-A socket** on the other. A USB-C hub that has a USB-A socket works too. The USB-A to USB-C cable is an ordinary charging/data cable: the USB-A end plugs into the adapter, the USB-C end into the radio.

When the radio is plugged in, Android asks to let the app use the USB device and record audio. Allow both (tick **Always allow** for the USB device).

### Tips

- **Set the RF gain** with **Auto**, or by hand: too much gain smears the signal on the waterfall and garbles the copy.
- **Use a narrow CW filter** on the radio. On the X6100 it made a big difference.
- **CW pitch:** for the FTDX10 and X6100 the app reads your pitch from the radio. The QMX doesn't report it, so the app assumes 700 Hz.

## Installing

Download the APK from the [Releases](../../releases) page (when available) or build it yourself, allow installs from unknown sources, and open it.

## Building from source

Requires Android Studio (or just its bundled JDK) and the Android SDK.

```sh
git clone https://github.com/kyphur/CWdroid.git
cd CWdroid
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

On Windows, if `java` is not on your path, point `JAVA_HOME` at Android Studio's bundled runtime first, for example `C:\Program Files\Android\Android Studio\jbr`.

### Code layout

All code is in `app/src/main/java/org/ham/cwdecoder/`.

| File | What it does |
|------|--------------|
| `MainActivity.java` | Screen layout and buttons, USB permission, tablet and phone layouts |
| `AudioEngine.java` | USB audio capture, spectrum and waterfall data, speaker playback |
| `CwSkimmer.java`, `CwDecoder.java`, `CallGuess.java` | Finds up to 8 signals, decodes each, picks out callsigns |
| `CatPort.java` | USB serial CAT drivers: Yaesu (FTDX10), Kenwood-style (QMX), Icom CI-V (X6100) |
| `AutoGain.java` | The Auto RF gain search |
| `WaterfallView.java`, `DecodeView.java` | The waterfall and the decode lines |

## Related

- [PanQMX](https://github.com/kyphur/PanQMX): a panadapter, CW skimmer and FT8/FT4 station for the QMX on an Android tablet. CWdroid's CW decoder comes from PanQMX.

## Licence

CWdroid is free and open source under the [MIT licence](LICENSE). It comes with no warranty.

73 de N4IEE
