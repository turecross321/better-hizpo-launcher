package dev.hizpo.recorder;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** CAN box frames: 2E, type, length, data..., checksum. See docs/can-api.md. */
final class Frames {
    private static final Pattern LOG_LINE =
            Pattern.compile("DataHandler\\.java--distribution--\\d+------([0-9A-F]+)\\s*$");

    /** The frame's hex if this log line carries one, else null. */
    static String fromLogLine(String line) {
        Matcher m = LOG_LINE.matcher(line);
        return m.find() ? m.group(1) : null;
    }

    static byte[] parse(String hex) {
        if (hex.length() % 2 != 0) return null;
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    static boolean valid(byte[] f) {
        if (f == null || f.length < 4 || f[0] != 0x2E || f.length != (f[2] & 0xFF) + 4) return false;
        int sum = 0;
        for (int i = 1; i < f.length - 1; i++) sum += f[i] & 0xFF;
        return (byte) (sum ^ 0xFF) == f[f.length - 1];
    }

    /** Human readable text for a status frame (type 01), or null for anything else. */
    static String describeStatus(byte[] f) {
        if (!valid(f) || f[1] != 0x01 || (f[2] & 0xFF) < 11) return null;
        int d = 3;
        StringBuilder open = new StringBuilder();
        String[] names = {"front right", "front left", "rear right", "rear left", "boot", "bonnet"};
        for (int i = 0; i < names.length; i++) {
            if ((f[d + 10] & (0x80 >> i)) != 0) open.append(open.length() > 0 ? ", " : "").append(names[i]);
        }
        return "Average speed   " + (f[d] & 0xFF) + " km/h\n"
                + "Range           " + number(f, d + 1, 1) + " km\n"
                + "Distance        " + number(f, d + 3, 1) + " km\n"
                + "Instant fuel    " + number(f, d + 5, 10) + " L/100km\n"
                + "Average fuel    " + number(f, d + 7, 10) + " L/100km\n"
                + "Outside temp    " + (f[d + 9] & 0xFF) + " C\n"
                + "Open            " + (open.length() > 0 ? open : "nothing");
    }

    private static String number(byte[] f, int at, int scale) {
        int v = (f[at] & 0xFF) << 8 | (f[at + 1] & 0xFF);
        if (v == 0xFFFF) return "--";
        return scale == 1 ? String.valueOf(v) : (v / scale) + "." + (v % scale);
    }

    static String hex(byte[] bytes) {
        if (bytes == null) return "null";
        StringBuilder s = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) s.append(String.format("%02X", b & 0xFF));
        return s.toString();
    }
}
