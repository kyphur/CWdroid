package org.ham.cwdecoder;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Picks the likely callsign out of decoded Morse text. */
final class CallGuess {
    // optional prefix like VE3/, a prefix (W, KD, 9A, E7), one digit, 1-4 letters, optional /P etc.
    private static final Pattern CALL = Pattern.compile(
            "(?<![A-Z0-9/])((?:[A-Z0-9]{1,4}/)?(?:[A-Z]{1,2}|\\d[A-Z]|[A-Z]\\d)\\d{1,2}[A-Z]{1,4}(?:/[A-Z0-9]{1,4})?)(?![A-Z0-9/])");

    /** The likely call, or null. Needs to be seen twice, or once after "DE". */
    static String guess(String text) {
        if (text == null || text.length() < 3) return null;
        Map<String, Integer> score = new HashMap<>();
        Matcher m = CALL.matcher(text);
        while (m.find()) {
            String c = m.group(1);
            int s = 1;
            int st = m.start(1);
            if (st >= 3 && text.startsWith("DE ", st - 3)) s += 3;   // "DE W1AW": this station
            score.merge(c, s, Integer::sum);
        }
        String best = null;
        int bs = 0;
        for (Map.Entry<String, Integer> e : score.entrySet()) {
            if (e.getValue() > bs) {
                bs = e.getValue();
                best = e.getKey();
            }
        }
        return bs >= 2 ? best : null;
    }
}
