package dev.hizpo.launcher;

import android.app.SearchManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.provider.MediaStore;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java RDS RadioText song parser ({@link #parse(String, String, long)}) and optional
 * Spotify playback / offline-bookmark helper ({@link #playOnSpotify(Context, Song)}).
 *
 * <p>Designed to fail safe: ambiguous RadioText, URLs, phone numbers, SMS shortcodes, ads,
 * news/weather/traffic bulletins, and station slogans return {@code null} rather than showing
 * misleading song pills while driving.
 */
public final class SongSpotter {
    private SongSpotter() {}

    static final String SPOTIFY_PACKAGE = "com.spotify.music";
    static final int AA_VOICE_KEY = AndroidAuto.KEY_VOICE;
    private static final double MIN_CONFIDENCE = 0.70;
    private static final int MIN_HALF_LEN = 2;
    private static final int MAX_HALF_LEN = 60;
    private static final int MAX_UNSEPARATED_LEN = 60;

    /** Result of {@link #play(Context, Song)}. */
    public enum PlayOutcome {
        NATIVE_SPOTIFY,
        AA_VOICE,
        SAVED_OFFLINE
    }

    /** Immutable parsed song metadata from RDS RadioText. */
    public static final class Song {
        public final String artist;
        public final String title;
        public final String rawText;
        public final String stationName;
        public final long detectedAtMs;

        public Song(String artist, String title, String rawText, String stationName, long detectedAtMs) {
            this.artist = artist == null ? "" : artist.trim();
            this.title = title == null ? "" : title.trim();
            this.rawText = rawText == null ? "" : rawText;
            this.stationName = stationName == null ? "" : stationName.trim();
            this.detectedAtMs = detectedAtMs;
        }

        /** Free-text search query suitable for Spotify {@code MEDIA_PLAY_FROM_SEARCH}. */
        public String query() {
            if (artist.isEmpty()) return title;
            if (title.isEmpty()) return artist;
            return artist + " " + title;
        }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Song)) return false;
            Song other = (Song) o;
            return detectedAtMs == other.detectedAtMs
                    && artist.equals(other.artist)
                    && title.equals(other.title)
                    && rawText.equals(other.rawText)
                    && stationName.equals(other.stationName);
        }

        @Override public int hashCode() {
            return Objects.hash(artist, title, rawText, stationName, detectedAtMs);
        }

        @Override public String toString() {
            return artist.isEmpty() ? title : (title.isEmpty() ? artist : artist + " - " + title);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Parsing & rejection rules (pure Java)

    private static final Pattern URL_PATTERN = Pattern.compile(
            "(?iu)(?:\\bhttps?(?::|//|\\b)|\\bwww\\.|\\S+@\\S+\\.\\S+|"
                    + "(?:^|[\\s(/])[\\p{L}\\p{N}-]{2,}\\.(?:se|fi|com|net|org|eu|nu|dk|no|fm|tv|info|io|co)(?:$|[\\s/),:!?.]))"
    );

    private static final Pattern SOCIAL_HANDLE = Pattern.compile(
            "(?iu)(?:^|\\s)@[\\p{L}\\p{N}_.]{2,}"
    );

    private static final Pattern LONG_DIGITS = Pattern.compile("\\d{5,}");

    private static final Pattern PHONE_PATTERN = Pattern.compile(
            "(?:\\+\\d[\\d\\s-]{4,}\\d|\\b0\\d{1,3}[\\s-]\\d{3,}[\\d\\s-]*\\d|(?:\\d[\\s-]?){6,})"
    );

    private static final Pattern FREQ_PATTERN = Pattern.compile(
            "(?iu)(?:^|\\s)(?:8[7-9]|9\\d|10[0-8])[.,]\\d{1,2}(?:\\s*(?:mhz|fm))?(?:$|\\s)"
                    + "|(?iu)(?:^|\\s)(?:8[7-9]|9\\d|10[0-8])\\s*(?:mhz|fm)(?:$|\\s)"
                    + "|(?iu)(?<![\\p{L}\\p{N}])(?:fm|am)\\s*(?:8[7-9]|9\\d|10[0-8])(?:[.,]\\d{1,2})?(?![\\p{L}\\p{N}])"
                    + "|(?iu)(?<![\\p{L}\\p{N}])(?:mhz|khz|dab\\+?)(?![\\p{L}\\p{N}])"
    );

    private static final Pattern HARD_REJECT_WORDS = Pattern.compile(
            "(?iu)(?<![\\p{L}\\p{N}])(?:"
                    // Phone / SMS / contact
                    + "sms|mms|whatsapp|puh|tel|telefon|phone|soita|ring|skicka|texta|lähetä|tekstiviesti|viesti|numeroon|nummer|studio|studion"
                    // Ads / promos / competitions
                    + "|mainos|kaupallinen|yhteistyö|yhteistyössä|kilpailu|arvonta|voita|osallistu|tarjous|alennus|kampanja|sponsori|rekisteröidy"
                    + "|advert|advertisement|commercial|sponsored|competition|contest|giveaway|subscribe"
                    + "|reklam|annons|tävling|tävla|vinn|erbjudande|kampanj|prenumerera"
                    // Bulletins (unambiguous words)
                    + "|uutiset|uutisia|uutislähetys|säätiedotus|sääennuste|liikennetiedote|kelikamera|merisää"
                    + "|nyheter|nyhetssändning|väderprognos|trafikinformation|trafikmeddelande|ekot"
                    + "|podcast|suora lähetys|juontaja|kanava|taajuus|nettiradio|sovellus"
                    // Station slogans / calls to action
                    + "|kuuntele|kuuntelet|lyssna|lyssnar|parhaat hitit|parasta musiikkia|enemmän musiikkia"
                    + "|bästa musiken|mer musik|fler hits|hit music only|all the hits|non-stop|nonstop"
                    + "|stay tuned|pysy kanavalla|coming up|up next|tulossa|seuraavaksi"
                    + ")(?![\\p{L}\\p{N}])"
    );

    private static final Pattern HARD_REJECT_PHRASES = Pattern.compile(
            "(?iu)(?:breaking news|latest news|hourly news|news bulletin|news update|news and weather|news & weather|news/weather"
                    + "|weather forecast|weather report|weather update|traffic update|traffic report|traffic news|traffic alert"
                    + "|win tickets|listen live|download our app|lataa sovellus|ladda ner|du lyssnar på"
                    + "|app store|google play|powered by|brought to you by|sponsored by|presented by)"
    );

    private static final Pattern BULLETIN_PREFIX = Pattern.compile(
            "(?iu)^(?:news|weather|traffic|sää|uutiset|liikenne|nyheter|väder|trafik|promo|ad|advert|info|contact|email|web|next|up next|coming up|tune in|listen)\\s*[:-]"
    );

    private static final Pattern STANDALONE_BULLETIN_HALF = Pattern.compile(
            "(?iu)^(?:the\\s+)?(?:news|weather|traffic|sää|uutiset|liikenne|nyheter|väder|trafik|sport|sports|headline|headlines|update|promo|advert|ad|info)$"
    );

    private static final Pattern NOW_LABEL_PREFIX = Pattern.compile(
            "(?iu)^(?:(?:now\\s+playing|playing\\s+now|now|playing|on\\s+air|nyt\\s+soi|soi\\s+nyt|spelas\\s+nu|just\\s+nu|nu|jetzt|nå|track|song|biisi|kappale|låt)\\s*[:\\-–—]\\s*"
                    + "|(?:now\\s+playing|playing\\s+now|on\\s+air|nyt\\s+soi|soi\\s+nyt|spelas\\s+nu|just\\s+nu)\\s+(?=(?:\\S+\\s+){1,4}(?:[-–—|/]|by|av|von)\\s+))"
    );

    private static final Pattern LABELLED_PAIR = Pattern.compile(
            "(?iu)^(?:artist|artisti|esittäjä)\\s*:\\s*(.+?)(?:\\s*[,;|/\\-–—]\\s*|\\s+)(?:title|biisi|kappale|låt|titel)\\s*:\\s*(.+)$"
    );

    private static final Pattern SPACED_SEPARATOR = Pattern.compile("\\s+(?:[-–—|/])\\s+");

    private static final Pattern COLON_SEPARATOR = Pattern.compile("\\s*:\\s+");

    private static final Pattern BY_SEPARATOR = Pattern.compile("(?iu)^(.+?)\\s+(by|av|von)\\s+(.+)$");

    private static final Pattern VERSION_NOISE_PAREN = Pattern.compile(
            "(?iu)\\s*(?:\\((?:radio\\s*(?:edit|mix|version)|single\\s*version|album\\s*version|original\\s*mix|"
                    + "(?:\\d{4}\\s+)?remaster(?:ed)?(?:\\s+\\d{4})?|explicit|clean|bonus\\s*track|acoustic|live[^)]*)\\)"
                    + "|\\[(?:radio\\s*(?:edit|mix|version)|single\\s*version|album\\s*version|original\\s*mix|"
                    + "(?:\\d{4}\\s+)?remaster(?:ed)?(?:\\s+\\d{4})?|explicit|clean|bonus\\s*track|acoustic|live[^\\]]*)\\])"
    );

    private static final Pattern VERSION_NOISE_TAIL = Pattern.compile(
            "(?iu)\\s+[-–—]\\s+(?:radio\\s*(?:edit|mix|version)|single\\s*version|album\\s*version|original\\s*mix|"
                    + "(?:\\d{4}\\s+)?remaster(?:ed)?(?:\\s+\\d{4})?|explicit|clean|bonus\\s*track)$"
    );

    private static final Pattern EDITION_TAIL_PART = Pattern.compile(
            "(?iu)^(?:radio\\s*(?:edit|mix|version)|single\\s*version|album\\s*version|original\\s*mix|"
                    + "(?:\\d{4}\\s+)?remaster(?:ed)?(?:\\s+\\d{4})?|explicit|clean|bonus\\s*track|acoustic|remix|live(?:\\s+at\\s+.+)?)$"
    );

    private static final Pattern TIME_LIKE = Pattern.compile("^\\d{1,2}:\\d{2}(?::\\d{2})?$");

    private static final Set<String> BAD_BY_ARTISTS = new HashSet<>(Arrays.asList(
            "me", "you", "us", "him", "her", "them", "it", "one", "all", "now", "far",
            "chance", "heart", "design", "mistake", "accident", "night", "day", "side",
            "hand", "step", "piece", "word", "the", "a", "an"
    ));

    private static final Set<String> BAD_BY_TITLES = new HashSet<>(Arrays.asList(
            "stand", "pass", "go", "stop", "come", "drive", "fly", "walk", "run",
            "live", "held", "made", "powered", "brought", "sponsored", "presented",
            "hosted", "curated", "produced", "written", "performed"
    ));

    /** Convenience overload using {@link System#currentTimeMillis()}. */
    public static Song parse(String radioText, String stationName) {
        return parse(radioText, stationName, System.currentTimeMillis());
    }

    /**
     * Parses RDS RadioText into a {@link Song}, or returns {@code null} when the text is not
     * confidently a song (URLs, phone numbers, ads, bulletins, station slogans, or ambiguous text).
     */
    public static Song parse(String radioText, String stationName, long nowMs) {
        if (radioText == null) return null;

        String normalized = normalizeRadioText(radioText);
        if (normalized.isEmpty()) return null;

        String stationNorm = normalizeStationName(stationName);

        if (isHardRejected(normalized, stationNorm)) return null;

        // 1. Explicit labelled pair: "Artist: X Title: Y" / "Artisti: X Biisi: Y"
        Matcher pairMatcher = LABELLED_PAIR.matcher(normalized);
        if (pairMatcher.matches()) {
            return buildIfValid(
                    pairMatcher.group(1),
                    pairMatcher.group(2),
                    radioText,
                    stationName,
                    stationNorm,
                    nowMs,
                    0.95
            );
        }

        // 2. Strip optional "NOW:" / "Nyt soi:" / "Playing:" prefix
        boolean hasLabelPrefix = false;
        String body = normalized;
        Matcher prefixMatcher = NOW_LABEL_PREFIX.matcher(body);
        if (prefixMatcher.find()) {
            String stripped = stripEdgeDecoration(body.substring(prefixMatcher.end()));
            if (stripped.isEmpty()) return null;
            body = stripped;
            hasLabelPrefix = true;
            if (isHardRejected(body, stationNorm)) return null;
        }

        // 3. Spaced separators: "Artist - Title", "Artist – Title", "Artist / Title", "Artist | Title"
        String[] spacedParts = SPACED_SEPARATOR.split(body);
        if (spacedParts.length >= 4) {
            // 4+ segments -> promo list / schedule
            return null;
        }
        if (spacedParts.length == 2 || spacedParts.length == 3) {
            String left = spacedParts[0];
            String right;
            if (spacedParts.length == 2) {
                right = spacedParts[1];
            } else {
                String tail = stripEdgeDecoration(spacedParts[2]);
                if (EDITION_TAIL_PART.matcher(tail).matches()) {
                    right = spacedParts[1];
                } else {
                    right = spacedParts[1] + " - " + spacedParts[2];
                }
            }
            double confidence = hasLabelPrefix ? 0.85 : 0.75;
            return buildIfValid(left, right, radioText, stationName, stationNorm, nowMs, confidence);
        }

        // 4. Colon separator: "Artist: Title" (only after prefix stripping & bulletin checks)
        String[] colonParts = COLON_SEPARATOR.split(body, -1);
        if (colonParts.length == 2) {
            String left = stripEdgeDecoration(colonParts[0]);
            String right = stripEdgeDecoration(colonParts[1]);
            if (!TIME_LIKE.matcher(body).matches() && !looksLikeTimePair(left, right)) {
                double confidence = hasLabelPrefix ? 0.82 : 0.72;
                return buildIfValid(left, right, radioText, stationName, stationNorm, nowMs, confidence);
            }
            return null;
        }

        // 5. "Title by Artist" (and "Title av/von Artist" when labelled)
        Matcher byMatcher = BY_SEPARATOR.matcher(body);
        if (byMatcher.matches()) {
            String titlePart = stripEdgeDecoration(byMatcher.group(1));
            String prep = byMatcher.group(2).toLowerCase(Locale.ROOT);
            String artistPart = stripEdgeDecoration(byMatcher.group(3));
            if (isValidByOrder(titlePart, prep, artistPart, hasLabelPrefix)) {
                double confidence = hasLabelPrefix ? 0.78 : 0.70;
                return buildIfValid(artistPart, titlePart, radioText, stationName, stationNorm, nowMs, confidence);
            }
        }

        // Unseparated or ambiguous string -> fail safe
        return null;
    }

    private static Song buildIfValid(
            String rawArtist,
            String rawTitle,
            String rawText,
            String stationName,
            String stationNorm,
            long nowMs,
            double confidence
    ) {
        if (confidence < MIN_CONFIDENCE) return null;

        String artist = cleanHalf(rawArtist);
        String title = cleanHalf(rawTitle);

        if (!isValidHalf(artist) || !isValidHalf(title)) return null;

        String artistNorm = fold(artist);
        String titleNorm = fold(title);
        if (artistNorm.equals(titleNorm)) return null;

        if (STANDALONE_BULLETIN_HALF.matcher(artist).matches()
                || STANDALONE_BULLETIN_HALF.matcher(title).matches()) {
            return null;
        }

        if (matchesStation(artistNorm, stationNorm) || matchesStation(titleNorm, stationNorm)) {
            return null;
        }

        return new Song(artist, title, rawText, stationName, nowMs);
    }

    private static boolean isHardRejected(String normalized, String stationNorm) {
        if (normalized.length() < 5) return true;
        if (normalized.length() > MAX_UNSEPARATED_LEN
                && !SPACED_SEPARATOR.matcher(normalized).find()
                && !COLON_SEPARATOR.matcher(normalized).find()
                && !BY_SEPARATOR.matcher(normalized).matches()) {
            return true;
        }
        if (URL_PATTERN.matcher(normalized).find()) return true;
        if (SOCIAL_HANDLE.matcher(normalized).find()) return true;
        if (LONG_DIGITS.matcher(normalized).find()) return true;
        if (PHONE_PATTERN.matcher(normalized).find()) return true;
        if (FREQ_PATTERN.matcher(normalized).find()) return true;
        if (BULLETIN_PREFIX.matcher(normalized).find()) return true;
        if (HARD_REJECT_PHRASES.matcher(normalized).find()) return true;
        if (HARD_REJECT_WORDS.matcher(normalized).find()) return true;

        String fullNorm = fold(normalized);
        if (!stationNorm.isEmpty() && fullNorm.equals(stationNorm)) return true;

        return false;
    }

    private static boolean matchesStation(String halfNorm, String stationNorm) {
        if (stationNorm.isEmpty() || stationNorm.length() < 2) return false;
        if (halfNorm.equals(stationNorm)) return true;
        if (stationNorm.length() >= 3) {
            Pattern p = Pattern.compile(
                    "(?<![\\p{L}\\p{N}])" + Pattern.quote(stationNorm) + "(?![\\p{L}\\p{N}])",
                    Pattern.UNICODE_CASE | Pattern.CASE_INSENSITIVE
            );
            return p.matcher(halfNorm).find();
        }
        return false;
    }

    private static boolean isValidByOrder(String titlePart, String prep, String artistPart, boolean hasLabelPrefix) {
        if (!"by".equals(prep) && !hasLabelPrefix) return false;
        String titleFold = fold(titlePart);
        String artistFold = fold(artistPart);
        if (titleFold.equals(artistFold)) return false;
        if (BAD_BY_ARTISTS.contains(artistFold)) return false;

        String firstTitleWord = titleFold;
        int sp = titleFold.indexOf(' ');
        if (sp > 0) firstTitleWord = titleFold.substring(0, sp);
        if (BAD_BY_TITLES.contains(titleFold) || (sp < 0 && BAD_BY_TITLES.contains(firstTitleWord))) {
            return false;
        }
        // Reject phrases like "Stand by Me" / "One by One" where first word is a stopword and artist is 1 short word
        if (!artistFold.contains(" ") && artistFold.length() <= 3 && !hasLabelPrefix) {
            return false;
        }
        return true;
    }

    private static boolean looksLikeTimePair(String left, String right) {
        if (left.isEmpty() || right.isEmpty()) return true;
        boolean leftAllDigits = left.chars().allMatch(Character::isDigit);
        boolean rightStartsDigits = Character.isDigit(right.charAt(0)) && right.length() >= 2 && Character.isDigit(right.charAt(1));
        return leftAllDigits && rightStartsDigits;
    }

    private static boolean isValidHalf(String half) {
        if (half.length() < MIN_HALF_LEN || half.length() > MAX_HALF_LEN) return false;
        int letters = 0;
        int nonSpace = 0;
        for (int i = 0; i < half.length(); ) {
            int cp = half.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp)) continue;
            nonSpace++;
            if (Character.isLetter(cp)) letters++;
        }
        if (letters == 0 || nonSpace == 0) return false;
        return letters * 2 >= nonSpace;
    }

    private static String cleanHalf(String s) {
        if (s == null) return "";
        String cleaned = stripEdgeDecoration(s);
        cleaned = VERSION_NOISE_PAREN.matcher(cleaned).replaceAll("");
        cleaned = VERSION_NOISE_TAIL.matcher(cleaned).replaceAll("");
        return stripEdgeDecoration(collapseSpaces(cleaned));
    }

    static String normalizeRadioText(String raw) {
        if (raw == null) return "";
        String nfc = Normalizer.normalize(raw, Normalizer.Form.NFC);
        StringBuilder sb = new StringBuilder(nfc.length());
        for (int i = 0; i < nfc.length(); ) {
            int cp = nfc.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isISOControl(cp) || cp == '♪' || cp == '♫' || cp == '♬' || cp == '♩') {
                sb.append(' ');
            } else {
                sb.appendCodePoint(cp);
            }
        }
        String collapsed = collapseSpaces(sb.toString());
        return stripEdgeDecoration(collapsed);
    }

    private static String normalizeStationName(String stationName) {
        if (stationName == null) return "";
        return fold(stripEdgeDecoration(collapseSpaces(Normalizer.normalize(stationName, Normalizer.Form.NFC))));
    }

    static String normalizeQuery(String query) {
        if (query == null) return "";
        String nfc = Normalizer.normalize(query, Normalizer.Form.NFC);
        return collapseSpaces(nfc).toLowerCase(Locale.ROOT);
    }

    private static String fold(String s) {
        return collapseSpaces(Normalizer.normalize(s, Normalizer.Form.NFC)).toLowerCase(Locale.ROOT);
    }

    private static String collapseSpaces(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        boolean lastSpace = true;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp)) {
                if (!lastSpace) {
                    sb.append(' ');
                    lastSpace = true;
                }
            } else {
                sb.appendCodePoint(cp);
                lastSpace = false;
            }
        }
        int len = sb.length();
        if (len > 0 && sb.charAt(len - 1) == ' ') sb.setLength(len - 1);
        return sb.toString();
    }

    private static String stripEdgeDecoration(String s) {
        String cur = s.trim();
        while (!cur.isEmpty()) {
            String prev = cur;
            cur = stripLeadingChars(cur);
            cur = stripTrailingChars(cur);
            if (cur.length() >= 2) {
                char first = cur.charAt(0);
                char last = cur.charAt(cur.length() - 1);
                if ((first == '"' && last == '"')
                        || (first == '\'' && last == '\'')
                        || (first == '[' && last == ']')
                        || (first == '«' && last == '»')) {
                    cur = cur.substring(1, cur.length() - 1).trim();
                }
            }
            if (cur.equals(prev)) break;
        }
        return cur;
    }

    private static String stripLeadingChars(String s) {
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c) || c == '*' || c == '•' || c == '·' || c == '~'
                    || c == '=' || c == '|' || c == '-' || c == '–' || c == '—' || c == ':'
                    || c == '★' || c == '☆' || c == '«') {
                i++;
            } else {
                break;
            }
        }
        return s.substring(i);
    }

    private static String stripTrailingChars(String s) {
        int end = s.length();
        while (end > 0) {
            char c = s.charAt(end - 1);
            if (Character.isWhitespace(c) || c == '*' || c == '•' || c == '·' || c == '~'
                    || c == '=' || c == '|' || c == '-' || c == '–' || c == '—' || c == ':'
                    || c == '★' || c == '☆' || c == '»') {
                end--;
            } else {
                break;
            }
        }
        return s.substring(0, end);
    }

    // ---------------------------------------------------------------------------------------------
    // Playback / offline-save helper (Android)

    /**
     * Attempts to play {@code song} on Spotify:
     * <ol>
     *   <li>If native Spotify ({@code com.spotify.music}) is installed on the unit, fires
     *       {@link MediaStore#INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH} with {@link SearchManager#QUERY}.
     *   <li>Else if Android Auto is connected, triggers the phone voice assistant
     *       ({@link AndroidAuto#sendMediaKey(Context, int)} with {@code 1500}) and saves the song to
     *       {@link SavedSongsStore}.
     *   <li>Else saves the song to {@link SavedSongsStore} and returns {@code false} so the UI
     *       can show {@code "Saved for Spotify"}.
     * </ol>
     */
    public static boolean playOnSpotify(Context c, Song song) {
        PlayOutcome outcome = play(c, song);
        return outcome == PlayOutcome.NATIVE_SPOTIFY || outcome == PlayOutcome.AA_VOICE;
    }

    /** Detailed variant of {@link #playOnSpotify(Context, Song)} returning which path was taken. */
    public static PlayOutcome play(Context c, Song song) {
        if (c == null || song == null || song.query().isEmpty()) {
            return PlayOutcome.SAVED_OFFLINE;
        }

        if (isPackageInstalled(c, SPOTIFY_PACKAGE)) {
            Intent intent = new Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
                    .setPackage(SPOTIFY_PACKAGE)
                    .putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                    .putExtra(SearchManager.QUERY, song.query())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (!song.artist.isEmpty()) {
                intent.putExtra(MediaStore.EXTRA_MEDIA_ARTIST, song.artist);
            }
            if (!song.title.isEmpty()) {
                intent.putExtra(MediaStore.EXTRA_MEDIA_TITLE, song.title);
            }
            try {
                c.startActivity(intent);
                return PlayOutcome.NATIVE_SPOTIFY;
            } catch (ActivityNotFoundException | SecurityException ignored) {
                // Fall through to Android Auto or offline save
            }
        }

        SavedSongsStore.shared(c).add(song);

        if (isAaConnected()) {
            AndroidAuto.sendMediaKey(c, AA_VOICE_KEY);
            return PlayOutcome.AA_VOICE;
        }

        return PlayOutcome.SAVED_OFFLINE;
    }

    private static boolean isPackageInstalled(Context c, String pkg) {
        try {
            c.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return false;
        }
    }

    private static boolean isAaConnected() {
        return AndroidAuto.isConnected();
    }
}
