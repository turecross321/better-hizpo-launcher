package dev.hizpo.launcher;

import android.content.Context;
import android.content.SharedPreferences;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

/**
 * Every station the tuner has ever shown us, without the stock radio's limit of six presets per bank: the
 * frequency, the RDS name it announced (remembered, so it is on screen the moment the station is tuned and not
 * two seconds later), whether the user pinned it, and when it was last heard. Stations are keyed by (AM?, frequency),
 * so the same frequency on FM1, FM2 and FM3 is one entry. Persisted as JSON in SharedPreferences, or purely in
 * memory (the no-argument constructor) for tests. Safe to call from any thread; listeners run on the calling thread.
 */
final class RadioStationStore {
    static final int BAND_FM = 0, BAND_AM = 3;
    private static final String PREFS = "radio_stations", KEY = "stations";
    private static final int MAX_NAME = 32;
    private static final long TOUCH_PERSIST_MS = 60_000L;
    private static final Gson GSON = new Gson();
    private static final Type LIST_TYPE = new TypeToken<List<Station>>() { }.getType();
    /** "98.5", "87,50", "FM 98.5", "98.5 MHz", "1008 kHz": the tuner echoing the frequency as the station name. */
    private static final Pattern FREQ_ECHO = Pattern.compile(
            "(?i)^(?:(?:FM|AM|MHZ|KHZ)\\s*)*[0-9]+(?:[.,][0-9]+)?(?:\\s*(?:FM|AM|MHZ|KHZ))*$");
    private static final Pattern UNIT_ONLY = Pattern.compile("(?i)^(?:FM|AM|MHZ|KHZ)$");
    private static final Pattern RDS_NOISE_SYMBOLS = Pattern.compile("[?@#$%^~=<>\\{\\}\\[\\]\\\\|;\uFFFD]");
    private static final Pattern REPEATED_PUNCT = Pattern.compile("[-_.*,/+'!:]{2,}");
    private static final Pattern URL_OR_DOMAIN = Pattern.compile(
            "(?i)(?:https?://|www\\.|\\b\\S+\\.(?:com|net|org|eu|se|fi|no|dk|nu|info|io|de|fr|uk|es|it|nl|be|ch|at|pl|au|ca|us|cz|pt|ie|gr|ro|hu|jp)\\b)");
    private static final Pattern TIME_OR_TEMP = Pattern.compile(
            "(?i)^(?:\\d{1,2}[:.]\\d{2}[a-z]?|-?\\d{1,2}\\s*°?\\s*[CF])$");
    private static final Pattern RT_PREFIX_OR_CONTACT = Pattern.compile(
            "(?i)^(?:(?:NOW|NYT|SMS|TEL|URL|WEB)\\s*[:-]|(?:SMS|TEL)\\s+\\d)");

    /** One remembered station. Plain fields so that Gson can read and write it. */
    static final class Station {
        int freq;
        int band; // canonical: BAND_FM or BAND_AM
        String name = "";
        boolean favorite;
        long lastHeardMs;
        int signalQuality; // 0 = unknown, 1 = weak, 2 = fair, 3 = good, 4 = strong

        Station() { }

        Station(int freq, int band, String name, boolean favorite, long lastHeardMs) {
            this(freq, band, name, favorite, lastHeardMs, 0);
        }

        Station(int freq, int band, String name, boolean favorite, long lastHeardMs, int signalQuality) {
            this.freq = freq;
            this.band = band;
            this.name = name == null ? "" : name;
            this.favorite = favorite;
            this.lastHeardMs = lastHeardMs;
            this.signalQuality = clampQuality(signalQuality);
        }

        boolean am() {
            return band == BAND_AM;
        }

        boolean named() {
            return name != null && !name.isEmpty();
        }

        Station copy() {
            return new Station(freq, band, name, favorite, lastHeardMs, signalQuality);
        }
    }

    private static RadioStationStore shared;

    /** The one store of the app, which the controller feeds and the radio page reads. */
    static synchronized RadioStationStore shared(Context context) {
        if (shared == null) shared = new RadioStationStore(context.getApplicationContext());
        return shared;
    }

    private final Map<Long, Station> stations = new HashMap<>();
    private final SharedPreferences prefs; // null: in memory only
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private int version;
    private long lastPersistMs;

    /** In memory only. */
    RadioStationStore() {
        prefs = null;
    }

    RadioStationStore(Context context) {
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String json = prefs.getString(KEY, null);
        if (json != null) load(json);
    }

    // ---------------------------------------------------------------------------------------------

    /** Same rule as the radio page's: bands 3 to 5 are AM, as long as the number looks like kHz. */
    static boolean isAm(int band, int freq) {
        return band >= 3 && band <= 5 && freq > 0 && freq < 5000;
    }

    private static long key(boolean am, int freq) {
        return ((am ? 1L : 0L) << 32) | (freq & 0xFFFFFFFFL);
    }

    private static int canonicalBand(boolean am) {
        return am ? BAND_AM : BAND_FM;
    }

    private static int clampQuality(int quality) {
        return Math.max(0, Math.min(4, quality));
    }

    /** Normalized channel identity key from an RDS name (trim, collapse spaces, uppercase), or "" if empty. */
    static String channelKey(String name) {
        if (name == null || name.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(name.length());
        boolean space = false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c)) {
                if (sb.length() > 0) space = true;
            } else {
                if (space) {
                    sb.append(' ');
                    space = false;
                }
                sb.append(c);
            }
        }
        return sb.toString().toUpperCase(Locale.ROOT);
    }

    private static final class DedupeGroup {
        Station best;
        int bestIndex = -1;
        boolean anyFav;
    }

    /**
     * True when two FM stations represent the same channel: exact normalized {@link #channelKey(String)}
     * match, or adjacent-step (<= 0.1 MHz) FM bleed where one name is a space-separated prefix of the other
     * (e.g. {@code "NRJ"} on 88.1 and {@code "NRJ h"} on 88.0).
     */
    static boolean sameChannel(Station a, Station b) {
        if (a == null || b == null) return false;
        if (a.am() || b.am() || isAm(a.band, a.freq) || isAm(b.band, b.freq)) return false;
        String ka = channelKey(a.name);
        String kb = channelKey(b.name);
        if (ka.isEmpty() || kb.isEmpty()) return false;
        if (ka.equals(kb)) return true;
        if (Math.abs(a.freq - b.freq) <= 10) {
            return ka.startsWith(kb + " ") || kb.startsWith(ka + " ");
        }
        return false;
    }

    private static boolean isBetterCandidate(Station candidate, Station current) {
        if (candidate.signalQuality != current.signalQuality) {
            return candidate.signalQuality > current.signalQuality;
        }
        // For adjacent-frequency RDS bleed (e.g. "NRJ" vs "NRJ h"), prefer the cleaner shorter name.
        if (Math.abs(candidate.freq - current.freq) <= 10) {
            String ka = channelKey(candidate.name);
            String kb = channelKey(current.name);
            if (!ka.equals(kb) && (ka.startsWith(kb + " ") || kb.startsWith(ka + " "))) {
                return ka.length() < kb.length();
            }
        }
        if (candidate.favorite != current.favorite) {
            return candidate.favorite;
        }
        if (candidate.lastHeardMs != current.lastHeardMs) {
            return candidate.lastHeardMs > current.lastHeardMs;
        }
        return candidate.freq < current.freq;
    }

    /**
     * Collapses duplicate FM stations sharing the same channel (exact {@link #channelKey(String)} or
     * adjacent <= 0.1 MHz prefix bleed) down to the best frequency (highest {@code signalQuality},
     * cleaner name on adjacent bleed, then {@code favorite}, then {@code lastHeardMs}, then lowest
     * frequency), preserving {@code favorite = true} if any copy was favorited and keeping unnamed and
     * AM stations untouched in the winners' original order.
     */
    static List<Station> deduplicateByQuality(List<Station> stations) {
        if (stations == null || stations.isEmpty()) return Collections.emptyList();
        List<DedupeGroup> groups = new ArrayList<>();
        int[] groupOf = new int[stations.size()];
        for (int i = 0; i < stations.size(); i++) {
            groupOf[i] = -1;
            Station s = stations.get(i);
            if (s == null || s.am() || isAm(s.band, s.freq)) continue;
            if (channelKey(s.name).isEmpty()) continue;
            int found = -1;
            for (int gIdx = 0; gIdx < groups.size(); gIdx++) {
                if (sameChannel(s, groups.get(gIdx).best)) {
                    found = gIdx;
                    break;
                }
            }
            if (found < 0) {
                DedupeGroup g = new DedupeGroup();
                g.best = s;
                g.bestIndex = i;
                g.anyFav = s.favorite;
                groups.add(g);
                groupOf[i] = groups.size() - 1;
            } else {
                DedupeGroup g = groups.get(found);
                g.anyFav |= s.favorite;
                if (isBetterCandidate(s, g.best)) {
                    g.best = s;
                    g.bestIndex = i;
                }
                groupOf[i] = found;
            }
        }

        List<Station> out = new ArrayList<>(stations.size());
        for (int i = 0; i < stations.size(); i++) {
            Station s = stations.get(i);
            if (s == null) continue;
            int gIdx = groupOf[i];
            if (gIdx < 0) {
                out.add(s.copy());
                continue;
            }
            DedupeGroup g = groups.get(gIdx);
            if (g.bestIndex == i) {
                Station copy = g.best.copy();
                copy.favorite = g.anyFav;
                out.add(copy);
            }
        }
        return out;
    }

    /**
     * The RDS name worth remembering, or "" if the text is not one: trimmed, with runs of blanks folded, and not
     * blank, not only punctuation, not a lone character, not mostly garbage and not the frequency itself. freq is
     * where it was heard, to tell an echo such as "98.5" from a name such as "RADIO 1". Keeps "NRJ", "YLE X", "BBC R1".
     */
    static String cleanRdsName(String ps, int freq) {
        if (ps == null) return "";
        StringBuilder sb = new StringBuilder(ps.length());
        boolean space = false;
        int letters = 0, digits = 0, others = 0;
        for (int i = 0; i < ps.length(); i++) {
            char c = ps.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c)) {
                space = sb.length() > 0;
                continue;
            }
            if (space) sb.append(' ');
            space = false;
            sb.append(c);
            if (Character.isLetter(c)) letters++;
            else if (Character.isDigit(c)) digits++;
            else others++;
        }
        if (sb.length() > MAX_NAME) {
            sb.setLength(MAX_NAME);
        }
        String s = sb.toString().trim();
        if (s.isEmpty() || letters == 0 || letters + digits < 2) return "";
        if (others > 2 || others >= letters + digits) return "";
        if (hasBrokenEdgeDelimiter(s) || hasFourIdenticalChars(s) || hasLoneLowercaseEdgeToken(s)
                || hasStrayCommaOrPeriod(s)) {
            return "";
        }
        if (RDS_NOISE_SYMBOLS.matcher(s).find() || REPEATED_PUNCT.matcher(s).find()) return "";
        if (URL_OR_DOMAIN.matcher(s).find() || TIME_OR_TEMP.matcher(s).matches()
                || RT_PREFIX_OR_CONTACT.matcher(s).find()) {
            return "";
        }
        if (isShortAllLowerFragment(s, digits)) return "";
        if (FREQ_ECHO.matcher(s).matches() || UNIT_ONLY.matcher(s).matches()) return "";
        if (freq > 0 && onlyDigits(s).equals(onlyDigits(formatEcho(freq))) && letters <= 3
                && s.toUpperCase(Locale.ROOT).replaceAll("[^\\p{L}]", "").matches("(?:FM|AM|MHZ|KHZ)*")) {
            return "";
        }
        return s;
    }

    private static boolean hasBrokenEdgeDelimiter(String s) {
        char first = s.charAt(0);
        char last = s.charAt(s.length() - 1);
        if (isBrokenDelimiter(first) || first == '+' || first == '!') return true;
        return isBrokenDelimiter(last);
    }

    private static boolean isBrokenDelimiter(char c) {
        return c == '-' || c == '_' || c == '*' || c == '/' || c == '.'
                || c == ',' || c == ':' || c == '\'' || c == '"';
    }

    private static boolean hasLoneLowercaseEdgeToken(String s) {
        if (s.length() < 3) return false;
        if (s.charAt(s.length() - 2) == ' ' && Character.isLowerCase(s.charAt(s.length() - 1))) return true;
        return s.charAt(1) == ' ' && Character.isLowerCase(s.charAt(0));
    }

    private static boolean hasStrayCommaOrPeriod(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ',') {
                if (i == 0 || i == s.length() - 1) return true;
                if (!Character.isDigit(s.charAt(i - 1)) || !Character.isDigit(s.charAt(i + 1))) {
                    return true;
                }
            } else if (c == '.') {
                if (i == 0 || i == s.length() - 1) return true;
                char prev = s.charAt(i - 1);
                char next = s.charAt(i + 1);
                if (!Character.isLetterOrDigit(prev) || !Character.isLetterOrDigit(next)
                        || Character.isLowerCase(next)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasFourIdenticalChars(String s) {
        int run = 1;
        char prev = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = Character.toUpperCase(s.charAt(i));
            if (i > 0 && c == prev && !Character.isWhitespace(c)) {
                if (++run >= 4) return true;
            } else {
                prev = c;
                run = 1;
            }
        }
        return false;
    }

    private static boolean isShortAllLowerFragment(String s, int digits) {
        if (s.length() > 3 || digits > 0) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isUpperCase(c) || !Character.isLetter(c)) return false;
        }
        return true;
    }

    private static String formatEcho(int freq) {
        return freq >= 5000 ? String.format(Locale.US, "%.1f", freq / 100f) : String.valueOf(freq);
    }

    private static String onlyDigits(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') sb.append(c);
        }
        String d = sb.toString();
        // 98.5 and 98.50 are the same frequency
        while (d.length() > 3 && d.endsWith("0")) d = d.substring(0, d.length() - 1);
        return d;
    }

    // ---------------------------------------------------------------------------------------------

    void addListener(Runnable r) {
        if (r != null && !listeners.contains(r)) listeners.add(r);
    }

    void removeListener(Runnable r) {
        listeners.remove(r);
    }

    /** Bumped by every change that someone looking at the list needs to see. */
    synchronized int version() {
        return version;
    }

    private void fire() {
        for (Runnable r : listeners) r.run();
    }

    // ---------------------------------------------------------------------------------------------

    /** The tuner is on this frequency and has announced this name. True if that changed anything shown. */
    boolean learn(boolean am, int freq, int band, String ps) {
        return learn(am, freq, band, ps, System.currentTimeMillis());
    }

    boolean learn(boolean am, int freq, int band, String ps, long now) {
        String name = cleanRdsName(ps, freq);
        if (freq <= 0 || name.isEmpty()) return false;
        boolean changed;
        synchronized (this) {
            changed = putLocked(am, freq, name, now, true);
        }
        if (changed) fire();
        return changed;
    }

    /** What the tuner's presets hold (any bank, any number of times): everything non-zero is kept. */
    boolean mergePresets(List<RadioController.Preset> presets) {
        return mergePresets(presets, System.currentTimeMillis());
    }

    boolean mergePresets(List<RadioController.Preset> presets, long now) {
        if (presets == null || presets.isEmpty()) return false;
        boolean changed = false;
        synchronized (this) {
            for (RadioController.Preset p : presets) {
                if (p == null || p.freq <= 0) continue;
                boolean am = isAm(p.band, p.freq);
                changed |= putLocked(am, p.freq, cleanRdsName(p.ps, p.freq), now, false);
            }
        }
        if (changed) fire();
        return changed;
    }

    /** Make sure the station exists, and take the name if it is a real one (heard: it is the station on air). Caller holds the lock. */
    private boolean putLocked(boolean am, int freq, String cleanName, long now, boolean heard) {
        Station s = stations.get(key(am, freq));
        boolean changed = false;
        if (s == null) {
            s = new Station(freq, canonicalBand(am), "", false, 0L);
            stations.put(key(am, freq), s);
            changed = true;
        }
        String candidate = (!heard && !RadioLogoCatalog.isKnownCleanBrand(cleanName)) ? "" : cleanName;
        if (!candidate.isEmpty() && !candidate.equals(s.name)) {
            boolean candidateBrand = RadioLogoCatalog.isKnownCleanBrand(candidate);
            boolean existingBrand = RadioLogoCatalog.isKnownCleanBrand(s.name);
            boolean keepExisting = false;
            if (!s.name.isEmpty()) {
                if (candidateBrand && !existingBrand) {
                    keepExisting = false;
                } else if (existingBrand && !candidateBrand) {
                    keepExisting = true;
                } else {
                    String existingKey = channelKey(s.name);
                    String newKey = channelKey(candidate);
                    boolean truncatedFragment = !newKey.isEmpty()
                            && existingKey.contains(newKey)
                            && candidate.length() < s.name.length();
                    boolean unverifiedPresetOverwrite = !heard
                            && !(newKey.contains(existingKey) && candidate.length() > s.name.length());
                    keepExisting = truncatedFragment || unverifiedPresetOverwrite;
                }
            }
            if (!keepExisting) {
                s.name = candidate;
                changed = true;
            }
        }
        if (heard && now > s.lastHeardMs) s.lastHeardMs = now;
        if (changed) {
            version++;
            persistLocked(now);
        }
        return changed;
    }

    /** The station was tuned. Only what is known is stamped, and the disk is not written for it every time. */
    void touch(boolean am, int freq) {
        touch(am, freq, System.currentTimeMillis());
    }

    synchronized void touch(boolean am, int freq, long now) {
        Station s = stations.get(key(am, freq));
        if (s == null) return;
        s.lastHeardMs = now;
        if (now - lastPersistMs > TOUCH_PERSIST_MS) persistLocked(now);
    }

    /** Records signal quality (1..4) for a stored station, persisting only when it actually changes. */
    void recordQuality(boolean am, int freq, int quality) {
        int q = clampQuality(quality);
        if (freq <= 0 || q <= 0) return;
        boolean changed;
        synchronized (this) {
            Station s = stations.get(key(am, freq));
            if (s == null || s.signalQuality == q) return;
            s.signalQuality = q;
            version++;
            persistLocked(System.currentTimeMillis());
            changed = true;
        }
        if (changed) fire();
    }

    /** Pin or unpin (creating the station if it was not known). Returns whether it is now a favourite. */
    boolean toggleFavorite(boolean am, int freq, int band) {
        if (freq <= 0) return false;
        boolean now;
        synchronized (this) {
            Station s = stations.get(key(am, freq));
            if (s == null) {
                s = new Station(freq, canonicalBand(am), "", false, 0L);
                stations.put(key(am, freq), s);
            }
            s.favorite = !s.favorite;
            now = s.favorite;
            version++;
            persistLocked(System.currentTimeMillis());
        }
        fire();
        return now;
    }

    synchronized boolean isFavorite(boolean am, int freq) {
        Station s = stations.get(key(am, freq));
        return s != null && s.favorite;
    }

    /** True if this frequency or any FM transmitter of the same RDS channel is a favourite. */
    synchronized boolean isChannelFavorite(boolean am, int freq) {
        Station s = stations.get(key(am, freq));
        if (s == null) return false;
        if (s.favorite) return true;
        if (am) return false;
        String ck = channelKey(s.name);
        if (ck.isEmpty()) return false;
        for (Station other : stations.values()) {
            if (!other.am() && other.favorite && ck.equals(channelKey(other.name))) return true;
        }
        return false;
    }

    /** Toggles favourite across all FM transmitters sharing the same channel key (or just this frequency). */
    boolean toggleChannelFavorite(boolean am, int freq, int band) {
        if (freq <= 0) return false;
        boolean now;
        synchronized (this) {
            Station s = stations.get(key(am, freq));
            if (s == null) {
                s = new Station(freq, canonicalBand(am), "", false, 0L);
                stations.put(key(am, freq), s);
            }
            String ck = am ? "" : channelKey(s.name);
            if (ck.isEmpty()) {
                s.favorite = !s.favorite;
                now = s.favorite;
            } else {
                boolean anyFav = false;
                for (Station other : stations.values()) {
                    if (sameChannel(s, other) && other.favorite) {
                        anyFav = true;
                        break;
                    }
                }
                now = !anyFav;
                for (Station other : stations.values()) {
                    if (sameChannel(s, other)) {
                        other.favorite = now;
                    }
                }
            }
            version++;
            persistLocked(System.currentTimeMillis());
        }
        fire();
        return now;
    }

    boolean remove(boolean am, int freq) {
        boolean had;
        synchronized (this) {
            had = stations.remove(key(am, freq)) != null;
            if (had) {
                version++;
                persistLocked(System.currentTimeMillis());
            }
        }
        if (had) fire();
        return had;
    }

    /** Removes a station and, for named FM channels, any alternate frequencies sharing its channel key. */
    boolean removeChannel(boolean am, int freq) {
        boolean had = false;
        synchronized (this) {
            Station target = stations.get(key(am, freq));
            if (target == null) return false;
            String ck = am ? "" : channelKey(target.name);
            if (ck.isEmpty()) {
                had = stations.remove(key(am, freq)) != null;
            } else {
                Iterator<Map.Entry<Long, Station>> it = stations.entrySet().iterator();
                while (it.hasNext()) {
                    Station s = it.next().getValue();
                    if (sameChannel(target, s)) {
                        it.remove();
                        had = true;
                    }
                }
            }
            if (had) {
                version++;
                persistLocked(System.currentTimeMillis());
            }
        }
        if (had) fire();
        return had;
    }

    /** True if {@code freqA} and {@code freqB} are the same frequency or share a non-empty FM channel key. */
    synchronized boolean isSameChannel(boolean am, int freqA, int freqB) {
        if (freqA <= 0 || freqB <= 0) return false;
        if (freqA == freqB) return true;
        if (am) return false;
        Station a = stations.get(key(false, freqA));
        Station b = stations.get(key(false, freqB));
        return sameChannel(a, b);
    }

    /** The remembered name, or "". */
    synchronized String nameFor(boolean am, int freq) {
        Station s = stations.get(key(am, freq));
        return s == null || s.name == null ? "" : s.name;
    }

    /** A copy of the station, or null. */
    synchronized Station find(boolean am, int freq) {
        Station s = stations.get(key(am, freq));
        return s == null ? null : s.copy();
    }

    synchronized int count(boolean am) {
        int n = 0;
        for (Station s : stations.values()) if (s.am() == am) n++;
        return n;
    }

    /** Copies, favourites first and by frequency, then the rest by frequency. */
    synchronized List<Station> list(boolean am, boolean favoritesOnly) {
        List<Station> out = new ArrayList<>();
        for (Station s : stations.values()) {
            if (s.am() != am || (favoritesOnly && !s.favorite)) continue;
            out.add(s.copy());
        }
        Collections.sort(out, ORDER);
        return out;
    }

    /**
     * Picks the next distinct channel in {@code up} direction at its highest-quality frequency,
     * returning {@code null} when the store is empty or has at most one distinct channel so the caller
     * can fall back to hardware auto-seek.
     */
    synchronized Station nextDistinctStation(boolean am, int currentFreq, String currentPs,
                                             boolean up, boolean favoritesOnly) {
        return pickNextDistinctStation(list(am, false), am, currentFreq, currentPs, up, favoritesOnly);
    }

    static Station pickNextDistinctStation(List<Station> raw, boolean am, int currentFreq,
                                            String currentPs, boolean up, boolean favoritesOnly) {
        if (raw == null || raw.isEmpty()) return null;

        List<Station> deduped;
        if (am) {
            deduped = new ArrayList<>(raw.size());
            for (Station s : raw) {
                if (s != null) deduped.add(s.copy());
            }
        } else {
            deduped = deduplicateByQuality(raw);
        }
        Collections.sort(deduped, ORDER);

        List<Station> filtered;
        if (am) {
            filtered = deduped;
        } else {
            filtered = new ArrayList<>(deduped.size());
            for (Station s : deduped) {
                if (s.named()) {
                    filtered.add(s);
                } else {
                    boolean nearNamed = false;
                    for (Station n : deduped) {
                        if (n.named() && Math.abs(s.freq - n.freq) <= 15) {
                            nearNamed = true;
                            break;
                        }
                    }
                    if (!nearNamed) filtered.add(s);
                }
            }
        }

        String curKey = am ? "" : channelKey(cleanRdsName(currentPs, currentFreq));
        Station currentRaw = null;
        if (currentFreq > 0) {
            for (Station s : raw) {
                if (s != null && s.freq == currentFreq && isAm(s.band, s.freq) == am) {
                    currentRaw = s;
                    break;
                }
            }
        }

        List<Station> candidates = filtered;
        if (favoritesOnly) {
            List<Station> favs = new ArrayList<>();
            for (Station s : filtered) {
                if (s.favorite) favs.add(s);
            }
            if (favs.size() >= 2
                    || (favs.size() == 1 && !matchesChannel(favs.get(0), am, currentFreq, curKey, currentRaw))) {
                candidates = favs;
            }
        }

        if (candidates.isEmpty()) return null;

        int at = -1;
        for (int i = 0; i < candidates.size(); i++) {
            if (matchesChannel(candidates.get(i), am, currentFreq, curKey, currentRaw)) {
                at = i;
                break;
            }
        }

        if (at < 0 && !am && currentFreq > 0 && curKey.isEmpty()) {
            int bestDist = 16;
            for (int i = 0; i < candidates.size(); i++) {
                Station s = candidates.get(i);
                if (!s.named()) continue;
                int d = Math.abs(s.freq - currentFreq);
                if (d <= 15 && d < bestDist) {
                    bestDist = d;
                    at = i;
                }
            }
        }

        if (at >= 0) {
            if (candidates.size() <= 1) return null;
            int nextIdx = up ? (at + 1) % candidates.size() : (at - 1 + candidates.size()) % candidates.size();
            return candidates.get(nextIdx).copy();
        }

        Station bestInDir = null;
        for (Station s : candidates) {
            if (!am && !curKey.isEmpty() && curKey.equals(channelKey(s.name))) continue;
            if (up) {
                if (s.freq > currentFreq && (bestInDir == null || s.freq < bestInDir.freq)) {
                    bestInDir = s;
                }
            } else {
                if (s.freq < currentFreq && (bestInDir == null || s.freq > bestInDir.freq)) {
                    bestInDir = s;
                }
            }
        }
        if (bestInDir != null) return bestInDir.copy();

        if (up) {
            for (int i = 0; i < candidates.size(); i++) {
                Station s = candidates.get(i);
                if (!am && !curKey.isEmpty() && curKey.equals(channelKey(s.name))) continue;
                return s.copy();
            }
        } else {
            for (int i = candidates.size() - 1; i >= 0; i--) {
                Station s = candidates.get(i);
                if (!am && !curKey.isEmpty() && curKey.equals(channelKey(s.name))) continue;
                return s.copy();
            }
        }
        return null;
    }

    private static boolean matchesChannel(Station s, boolean am, int currentFreq,
                                          String curKey, Station currentRaw) {
        if (currentRaw != null && (s.freq == currentRaw.freq || (!am && sameChannel(s, currentRaw)))) {
            return true;
        }
        if (!am && !curKey.isEmpty() && curKey.equals(channelKey(s.name))) {
            return true;
        }
        return currentFreq > 0 && s.freq == currentFreq;
    }

    static final Comparator<Station> ORDER = (a, b) -> {
        if (a.favorite != b.favorite) return a.favorite ? -1 : 1;
        return Integer.compare(a.freq, b.freq);
    };

    // ---------------------------------------------------------------------------------------------

    synchronized String toJson() {
        List<Station> all = new ArrayList<>(stations.size());
        for (Station s : stations.values()) all.add(s.copy());
        Collections.sort(all, (a, b) -> a.am() != b.am() ? (a.am() ? 1 : -1) : Integer.compare(a.freq, b.freq));
        return GSON.toJson(all, LIST_TYPE);
    }

    static RadioStationStore fromJson(String json) {
        RadioStationStore store = new RadioStationStore();
        store.load(json);
        return store;
    }

    /** Replaces everything with what the JSON holds; a damaged file leaves the store empty rather than crashing. */
    private synchronized void load(String json) {
        stations.clear();
        try {
            List<Station> list = GSON.fromJson(json, LIST_TYPE);
            if (list == null) return;
            for (Station s : list) {
                if (s == null || s.freq <= 0) continue;
                boolean am = s.band == BAND_AM;
                String name = cleanRdsName(s.name, s.freq);
                stations.put(key(am, s.freq),
                        new Station(s.freq, canonicalBand(am), name, s.favorite, s.lastHeardMs, s.signalQuality));
            }
        } catch (RuntimeException e) {
            stations.clear();
        }
        version++;
    }

    private void persistLocked(long now) {
        lastPersistMs = now;
        if (prefs == null) return;
        prefs.edit().putString(KEY, toJson()).apply();
    }
}
