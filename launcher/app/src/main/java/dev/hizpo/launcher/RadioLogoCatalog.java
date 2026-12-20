package dev.hizpo.launcher;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java Nordic radio station logo catalog, canonical identity key builder, unknown-station
 * monogram/color generator, and Tier 2 candidate matcher. Zero Android runtime dependencies.
 */
final class RadioLogoCatalog {
    enum Provider { SR_API, RADIO_BROWSER }

    static final class BrandSpec {
        final String id;
        final String primaryLabel;
        final String subLabel;
        final int bgTop;
        final int bgBottom;
        final int accentStripe;
        final int fgColor;
        final String country;
        final Provider provider;
        final String apiQuery;
        final int srChannelId;

        BrandSpec(String id, String primaryLabel, String subLabel, int bgTop, int bgBottom,
                  int accentStripe, int fgColor, String country, Provider provider,
                  String apiQuery, int srChannelId) {
            this.id = id;
            this.primaryLabel = primaryLabel;
            this.subLabel = subLabel;
            this.bgTop = bgTop;
            this.bgBottom = bgBottom;
            this.accentStripe = accentStripe;
            this.fgColor = fgColor;
            this.country = country;
            this.provider = provider;
            this.apiQuery = apiQuery;
            this.srChannelId = srChannelId;
        }
    }

    static final int SLATE_TOP = 0xFF2F3E4E;
    static final int SLATE_BOTTOM = 0xFF1F2A36;
    static final int BRONZE_TOP = 0xFF5A4236;
    static final int BRONZE_BOTTOM = 0xFF3C2B22;

    static final int[] UNKNOWN_PALETTE = {
            0xFF1E5AA8, 0xFF2A7B76, 0xFF6A3D9A, 0xFFB5453A, 0xFF2E7D4F,
            0xFFB06A1A, 0xFF3F51B5, 0xFF8E2464, 0xFF3D6E85, 0xFF5E6B24
    };

    // --- Swedish (SE) ---
    static final BrandSpec SE_SR_P1 = new BrandSpec("se_sr_p1", "P1", "SR", 0xFF31A1BD, 0xFF247E96, 0, 0xFFFFFFFF, "SE", Provider.SR_API, "P1", 132);
    static final BrandSpec SE_SR_P2 = new BrandSpec("se_sr_p2", "P2", "SR", 0xFFFF5A00, 0xFFD64600, 0, 0xFFFFFFFF, "SE", Provider.SR_API, "P2", 163);
    static final BrandSpec SE_SR_P3 = new BrandSpec("se_sr_p3", "P3", "SR", 0xFF19A972, 0xFF118357, 0, 0xFFFFFFFF, "SE", Provider.SR_API, "P3", 164);
    static final BrandSpec SE_SR_P4 = new BrandSpec("se_sr_p4", "P4", "SR", 0xFFC31CA5, 0xFF96137E, 0, 0xFFFFFFFF, "SE", Provider.SR_API, "P4", 0);
    static final BrandSpec SE_MIX_MEGAPOL = new BrandSpec("se_mix_megapol", "MIX", "MEGAPOL", 0xFF1E1754, 0xFF120D38, 0xFFE6007E, 0xFFFFFFFF, "SE", Provider.RADIO_BROWSER, "Mix Megapol", 0);
    static final BrandSpec SE_RIX_FM = new BrandSpec("se_rix_fm", "RIX", "FM", 0xFFE30613, 0xFFB3040E, 0, 0xFFFFFFFF, "SE", Provider.RADIO_BROWSER, "RIX FM", 0);
    static final BrandSpec NORDIC_NRJ = new BrandSpec("nordic_nrj", "NRJ", "", 0xFF1C1C20, 0xFF0E0E10, 0xFFE2001A, 0xFFFFFFFF, "SE", Provider.RADIO_BROWSER, "NRJ", 0);
    static final BrandSpec SE_ROCKKLASSIKER = new BrandSpec("se_rockklassiker", "ROCK", "KLASS", 0xFF232327, 0xFF121215, 0xFFFF4500, 0xFFFFFFFF, "SE", Provider.RADIO_BROWSER, "Rockklassiker", 0);
    static final BrandSpec SE_BANDIT_ROCK = new BrandSpec("se_bandit_rock", "BANDIT", "ROCK", 0xFF1A1A1D, 0xFF0C0C0E, 0xFFC8102E, 0xFFFFFFFF, "SE", Provider.RADIO_BROWSER, "Bandit Rock", 0);
    static final BrandSpec SE_STAR_FM = new BrandSpec("se_star_fm", "STAR", "FM", 0xFF0052B4, 0xFF003880, 0xFFF5B800, 0xFFFFFFFF, "SE", Provider.RADIO_BROWSER, "Star FM", 0);
    static final BrandSpec SE_LUGNA_FAVORITER = new BrandSpec("se_lugna_favoriter", "LUGNA", "FAV", 0xFF1F759E, 0xFF14506E, 0, 0xFFFFFFFF, "SE", Provider.RADIO_BROWSER, "Lugna Favoriter", 0);
    static final BrandSpec SE_VINYL_FM = new BrandSpec("se_vinyl_fm", "VINYL", "FM", 0xFFD16E1D, 0xFFA15010, 0, 0xFFFFFFFF, "SE", Provider.RADIO_BROWSER, "Vinyl FM", 0);

    // --- Finnish (FI) ---
    static final BrandSpec FI_YLEX = new BrandSpec("fi_ylex", "YleX", "", 0xFF14181E, 0xFF0A0C10, 0xFF00C4DC, 0xFFFFFFFF, "FI", Provider.RADIO_BROWSER, "YleX", 0);
    static final BrandSpec FI_YLE_SUOMI = new BrandSpec("fi_yle_suomi", "YLE", "SUOMI", 0xFF0072C6, 0xFF005191, 0, 0xFFFFFFFF, "FI", Provider.RADIO_BROWSER, "Yle Radio Suomi", 0);
    static final BrandSpec FI_YLE_R1 = new BrandSpec("fi_yle_r1", "YLE", "R1", 0xFF23418F, 0xFF162B63, 0, 0xFFFFFFFF, "FI", Provider.RADIO_BROWSER, "Yle Radio 1", 0);
    static final BrandSpec FI_YLE_PUHE = new BrandSpec("fi_yle_puhe", "YLE", "PUHE", 0xFF00838F, 0xFF005D66, 0, 0xFFFFFFFF, "FI", Provider.RADIO_BROWSER, "Yle Puhe", 0);
    static final BrandSpec FI_YLE_VEGA = new BrandSpec("fi_yle_vega", "YLE", "VEGA", 0xFF006B8F, 0xFF004C66, 0, 0xFFFFFFFF, "FI", Provider.RADIO_BROWSER, "Yle Vega", 0);
    static final BrandSpec FI_YLE_X3M = new BrandSpec("fi_yle_x3m", "YLE", "X3M", 0xFFC2185B, 0xFF911043, 0, 0xFFFFFFFF, "FI", Provider.RADIO_BROWSER, "Yle X3M", 0);
    static final BrandSpec FI_RADIO_NOVA = new BrandSpec("fi_radio_nova", "NOVA", "", 0xFF521899, 0xFF340D66, 0xFFE91E63, 0xFFFFFFFF, "FI", Provider.RADIO_BROWSER, "Radio Nova", 0);
    static final BrandSpec FI_SUOMIPOP = new BrandSpec("fi_suomipop", "SUOMI", "POP", 0xFF007AD9, 0xFF0058A3, 0, 0xFFFFFFFF, "FI", Provider.RADIO_BROWSER, "Radio Suomipop", 0);
    static final BrandSpec FI_RADIO_ROCK = new BrandSpec("fi_radio_rock", "RADIO", "ROCK", 0xFF1E1E22, 0xFF0F0F12, 0xFFD50000, 0xFFFFFFFF, "FI", Provider.RADIO_BROWSER, "Radio Rock", 0);
    static final BrandSpec FI_KISS = new BrandSpec("fi_kiss", "KISS", "", 0xFFE91E63, 0xFFB5124B, 0, 0xFFFFFFFF, "FI", Provider.RADIO_BROWSER, "Kiss", 0);
    static final BrandSpec FI_HITMIX = new BrandSpec("fi_hitmix", "HIT", "MIX", 0xFF6A1B9A, 0xFF47106B, 0xFF00BCD4, 0xFFFFFFFF, "FI", Provider.RADIO_BROWSER, "HitMix", 0);

    // --- Norwegian (NO) ---
    static final BrandSpec NO_NRK_P1 = new BrandSpec("no_nrk_p1", "NRK", "P1", 0xFF007A3D, 0xFF00572B, 0, 0xFFFFFFFF, "NO", Provider.RADIO_BROWSER, "NRK P1", 0);
    static final BrandSpec NO_NRK_P2 = new BrandSpec("no_nrk_p2", "NRK", "P2", 0xFFD9531E, 0xFFA83D12, 0, 0xFFFFFFFF, "NO", Provider.RADIO_BROWSER, "NRK P2", 0);
    static final BrandSpec NO_NRK_P3 = new BrandSpec("no_nrk_p3", "NRK", "P3", 0xFF008B8B, 0xFF006161, 0, 0xFFFFFFFF, "NO", Provider.RADIO_BROWSER, "NRK P3", 0);
    static final BrandSpec NO_P4 = new BrandSpec("no_p4", "P4", "NO", 0xFFD6001C, 0xFFA30015, 0, 0xFFFFFFFF, "NO", Provider.RADIO_BROWSER, "P4 Radio Hele Norge", 0);
    static final BrandSpec NO_RADIO_NORGE = new BrandSpec("no_radio_norge", "RADIO", "NORGE", 0xFFC62828, 0xFF8E1B1B, 0xFF1A237E, 0xFFFFFFFF, "NO", Provider.RADIO_BROWSER, "Radio Norge", 0);

    // --- Danish (DK) ---
    static final BrandSpec DK_DR_P1 = new BrandSpec("dk_dr_p1", "DR", "P1", 0xFF24313B, 0xFF151D24, 0, 0xFFFFFFFF, "DK", Provider.RADIO_BROWSER, "DR P1", 0);
    static final BrandSpec DK_DR_P2 = new BrandSpec("dk_dr_p2", "DR", "P2", 0xFFB87333, 0xFF8C5420, 0, 0xFFFFFFFF, "DK", Provider.RADIO_BROWSER, "DR P2", 0);
    static final BrandSpec DK_DR_P3 = new BrandSpec("dk_dr_p3", "DR", "P3", 0xFF00A859, 0xFF007D42, 0, 0xFFFFFFFF, "DK", Provider.RADIO_BROWSER, "DR P3", 0);
    static final BrandSpec DK_DR_P4 = new BrandSpec("dk_dr_p4", "DR", "P4", 0xFFE65100, 0xFFB23C00, 0, 0xFFFFFFFF, "DK", Provider.RADIO_BROWSER, "DR P4", 0);

    private static final Map<String, BrandSpec> EXACT_MAP = new HashMap<>();
    private static final Map<String, BrandSpec> COMPACT_MAP = new HashMap<>();

    private static final Pattern P_SR_P = Pattern.compile("^(?:SR\\s+P([1-4])|P([1-4])\\s+SR)$");
    private static final Pattern P_SR_P4 = Pattern.compile("^P4(?:\\s+\\p{Lu}{2,}(?:\\s+[\\p{Lu}0-9]{2,})*)?$");
    private static final Pattern P_NO_P4 = Pattern.compile("^P4\\s+(?:NORGE|RADIO)(?:\\s+[\\p{Lu}0-9]{2,})*$");
    private static final Pattern P_DR_P1 = Pattern.compile("^DR\\s+P1(?:\\s+[\\p{Lu}0-9]{2,})*$");
    private static final Pattern P_DR_P2 = Pattern.compile("^DR\\s+P2(?:\\s+[\\p{Lu}0-9]{2,})*$");
    private static final Pattern P_DR_P3 = Pattern.compile("^DR\\s+P3(?:\\s+[\\p{Lu}0-9]{2,})*$");
    private static final Pattern P_DR_P4 = Pattern.compile("^DR\\s+P4(?:\\s+[\\p{Lu}0-9]{2,})*$");
    private static final Pattern P_NRK_P1 = Pattern.compile("^NRK\\s+P1\\+?(?:\\s+[\\p{Lu}0-9]{2,})*$");
    private static final Pattern P_NRK_P2 = Pattern.compile("^NRK\\s+P2(?:\\s+[\\p{Lu}0-9]{2,})*$");
    private static final Pattern P_NRK_P3 = Pattern.compile("^NRK\\s+(?:P3|MP3)(?:\\s+[\\p{Lu}0-9]{2,})*$");
    private static final Pattern P_YLE_SUOMI = Pattern.compile("^YLE\\s+(?:RADIO\\s+)?SUOM\\p{Lu}*(?:\\s+[\\p{Lu}0-9]{2,})*$");
    private static final Pattern P_YLE_VEGA = Pattern.compile("^YLE\\s+VEGA(?:\\s+[\\p{Lu}0-9]{2,})*$");
    private static final Pattern P_YLE_X3M = Pattern.compile("^YLE\\s+X3M(?:\\s+[\\p{Lu}0-9]{2,})*$");
    private static final Pattern P_YLE_PUHE = Pattern.compile("^YLE\\s+PUHE(?:\\s+[\\p{Lu}0-9]{2,})*$");
    private static final Pattern P_YLE_R1 = Pattern.compile("^YLE\\s+(?:R1|1|RADIO\\s+1)(?:\\s+[\\p{Lu}0-9]{2,})*$");
    private static final Pattern P_YLE_X = Pattern.compile("^YLE\\s*X(?:\\s+[\\p{Lu}0-9]{2,})*$");
    private static final Pattern P_NRJ = Pattern.compile("^NRJ(?:\\s+\\p{Lu}{2,}(?:\\s+\\p{Lu}{2,})*)?$");

    private static final Map<String, String> SR_ABBREV = new HashMap<>();

    static {
        // Exact normalized keys (underscores collapsed to spaces)
        regExact(SE_SR_P1, "P1 SR", "SR P1", "P1");
        regExact(SE_SR_P2, "P2 SR", "SR P2", "P2");
        regExact(SE_SR_P3, "P3 SR", "SR P3", "P3");
        regExact(SE_SR_P4, "P4 SR", "SR P4", "P4 STHLM", "P4 GBG", "P4 MALMO");
        regExact(SE_MIX_MEGAPOL, "MIX MEGA", "MIX MEGAPOL", "MEGAPOL");
        regExact(SE_RIX_FM, "RIX FM", "RIXFM");
        regExact(NORDIC_NRJ, "NRJ", "NRJ SE", "NRJ FI", "NRJ NO", "NRJ SVER", "NRJ HITS");
        regExact(SE_ROCKKLASSIKER, "ROCKKLAS", "ROCKKL", "ROCKKL.", "ROCKKLASSIKER");
        regExact(SE_BANDIT_ROCK, "BANDIT", "BANDIT R", "BANDITRK", "BANDIT ROCK");
        regExact(SE_STAR_FM, "STAR FM", "STARFM");
        regExact(SE_LUGNA_FAVORITER, "LUGNA", "LUGNA FA", "LUGNAFAV", "LUGNA FAVORITER");
        regExact(SE_VINYL_FM, "VINYL FM", "VINYL", "VINYLFM", "VINYL107", "VINYL 107");

        regExact(FI_YLEX, "YLE X", "YLEX");
        regExact(FI_YLE_SUOMI, "YLE SUOM", "YLESUOMI", "YLE SUO", "RADIO SU", "YLE RADIO SUOMI");
        regExact(FI_YLE_R1, "YLE R1", "YLE 1", "YLER1", "YLE RADIO 1");
        regExact(FI_YLE_PUHE, "YLE PUHE", "PUHE", "YLEPUHE");
        regExact(FI_YLE_VEGA, "YLE VEGA", "YLEVEGA");
        regExact(FI_YLE_X3M, "YLE X3M", "YLEX3M");
        regExact(FI_RADIO_NOVA, "NOVA", "RADIONOV", "R NOVA", "RADIO NOVA");
        regExact(FI_SUOMIPOP, "SUOMIPOP", "SUOMIPO", "RADIO SUOMIPOP");
        regExact(FI_RADIO_ROCK, "ROCK", "RADIOROC", "RADIO RO", "R ROCK", "RADIO ROCK");
        regExact(FI_KISS, "KISS", "KISS FM");
        regExact(FI_HITMIX, "HITMIX", "HIT MIX", "HITMIXFI");

        regExact(NO_NRK_P1, "NRK P1", "NRK P1+");
        regExact(NO_NRK_P2, "NRK P2");
        regExact(NO_NRK_P3, "NRK P3", "NRK MP3");
        regExact(NO_P4, "P4 NORGE", "P4 RADIO");
        regExact(NO_RADIO_NORGE, "R NORGE", "RADIONOR", "NORGE", "RADIO NORGE");

        regExact(DK_DR_P1, "DR P1");
        regExact(DK_DR_P2, "DR P2");
        regExact(DK_DR_P3, "DR P3");
        regExact(DK_DR_P4, "DR P4");

        // Compact (whitespace & underscore stripped) keys
        regCompact(SE_SR_P1, "P1SR", "SRP1");
        regCompact(SE_SR_P2, "P2SR", "SRP2");
        regCompact(SE_SR_P3, "P3SR", "SRP3");
        regCompact(SE_SR_P4, "P4SR", "SRP4");
        regCompact(SE_MIX_MEGAPOL, "MIXMEGA", "MIXMEGAP", "MIXMEGAPOL", "MEGAPOL");
        regCompact(SE_RIX_FM, "RIXFM");
        regCompact(NORDIC_NRJ, "NRJ", "NRJSE", "NRJFI", "NRJNO", "NRJSVER", "NRJHITS");
        regCompact(SE_ROCKKLASSIKER, "ROCKKLAS", "ROCKKL", "ROCKKL.", "ROCKKLASSIKER");
        regCompact(SE_BANDIT_ROCK, "BANDIT", "BANDITR", "BANDITRK", "BANDITROCK");
        regCompact(SE_STAR_FM, "STARFM");
        regCompact(SE_LUGNA_FAVORITER, "LUGNA", "LUGNAFA", "LUGNAFAV", "LUGNAFAVORITER");
        regCompact(SE_VINYL_FM, "VINYLFM", "VINYL", "VINYL107");
        regCompact(FI_YLEX, "YLEX");
        regCompact(FI_YLE_SUOMI, "YLESUOM", "YLESUOMI", "YLESUO", "RADIOSU", "YLERADIOSUOMI");
        regCompact(FI_YLE_R1, "YLER1", "YLE1", "YLERADIO1");
        regCompact(FI_YLE_PUHE, "YLEPUHE", "PUHE");
        regCompact(FI_YLE_VEGA, "YLEVEGA");
        regCompact(FI_YLE_X3M, "YLEX3M");
        regCompact(FI_RADIO_NOVA, "NOVA", "RADIONOV", "RNOVA", "RADIONOVA");
        regCompact(FI_SUOMIPOP, "SUOMIPOP", "SUOMIPO", "RADIOSUOMIPOP");
        regCompact(FI_RADIO_ROCK, "ROCK", "RADIOROC", "RADIORO", "RROCK", "RADIOROCK");
        regCompact(FI_KISS, "KISS", "KISSFM");
        regCompact(FI_HITMIX, "HITMIX", "HITMIXFI");
        regCompact(NO_NRK_P1, "NRKP1", "NRKP1+");
        regCompact(NO_NRK_P2, "NRKP2");
        regCompact(NO_NRK_P3, "NRKP3", "NRKMP3");
        regCompact(NO_P4, "P4NORGE", "P4RADIO");
        regCompact(NO_RADIO_NORGE, "RNORGE", "RADIONOR", "NORGE", "RADIONORGE");
        regCompact(DK_DR_P1, "DRP1");
        regCompact(DK_DR_P2, "DRP2");
        regCompact(DK_DR_P3, "DRP3");
        regCompact(DK_DR_P4, "DRP4");

        // Common SR P4 RDS regional abbreviations -> ASCII normalized channel stems
        SR_ABBREV.put("STHLM", "stockholm");
        SR_ABBREV.put("GBG", "goteborg");
        SR_ABBREV.put("MALMO", "malmohus");
        SR_ABBREV.put("MALMOHUS", "malmohus");
        SR_ABBREV.put("OSTERGOT", "ostergotland");
        SR_ABBREV.put("OSTERGOTLAND", "ostergotland");
        SR_ABBREV.put("VASTERGOT", "skaraborg");
        SR_ABBREV.put("NORRBOTT", "norrbotten");
        SR_ABBREV.put("VASTERBO", "vasterbotten");
        SR_ABBREV.put("VASTERNOR", "vasternorrland");
        SR_ABBREV.put("VASTMANL", "vastmanland");
        SR_ABBREV.put("SODERMAN", "sormland");
        SR_ABBREV.put("SORMLAND", "sormland");
        SR_ABBREV.put("VARMLAND", "varmland");
        SR_ABBREV.put("JAMTLAND", "jamtland");
        SR_ABBREV.put("KRONOBER", "kronoberg");
        SR_ABBREV.put("KRISTIAN", "kristianstad");
        SR_ABBREV.put("BLEKINGE", "blekinge");
        SR_ABBREV.put("SKARABOR", "skaraborg");
        SR_ABBREV.put("JONKOPIN", "jonkoping");
        SR_ABBREV.put("GAVLEBOR", "gavleborg");
    }

    private static void regExact(BrandSpec spec, String... keys) {
        for (String k : keys) EXACT_MAP.put(k, spec);
    }

    private static void regCompact(BrandSpec spec, String... keys) {
        for (String k : keys) COMPACT_MAP.put(k, spec);
    }

    private RadioLogoCatalog() {}

    /**
     * Canonical identity key matching {@link RadioStationStore}:
     * {@code "n:<ck>"} for named FM, {@code "f:<freq>"} for unnamed FM, {@code "a:<freq>"} for AM,
     * or {@code null} if untuned ({@code freq <= 0}).
     */
    static String stationKey(boolean am, int freq, String ps) {
        if (freq <= 0) return null;
        if (am) return "a:" + freq;
        String ck = RadioStationStore.channelKey(ps);
        if (!ck.isEmpty()) return "n:" + ck;
        return "f:" + freq;
    }

    /** True if {@code ps} cleans to a valid RDS name that matches a known catalog brand. */
    static boolean isKnownCleanBrand(String ps) {
        String clean = RadioStationStore.cleanRdsName(ps, 0);
        return !clean.isEmpty() && match(clean) != null;
    }

    /** Matches a station PS without GPS disambiguation. */
    static BrandSpec match(String ps) {
        return match(ps, Double.NaN, Double.NaN);
    }

    /**
     * Matches an RDS PS name against the built-in Nordic brand catalog, with optional GPS lat/lon
     * disambiguation for bare {@code "P4"} and {@code "RADIO NO"}.
     */
    static BrandSpec match(String ps, double lat, double lon) {
        String ck = RadioStationStore.channelKey(ps);
        if (ck.isEmpty()) return null;
        String norm = normalizeForMatch(ck);
        boolean hasGps = !Double.isNaN(lat) && !Double.isNaN(lon);

        // Disambiguation for ambiguous short RDS names
        if ("P4".equals(norm)) {
            if (hasGps && lon < 11.2 && lat > 58.0) return NO_P4;
            return SE_SR_P4;
        }
        if ("RADIO NO".equals(norm)) {
            if (hasGps && lon < 11.5) return NO_RADIO_NORGE;
            return FI_RADIO_NOVA;
        }

        // 1. Exact normalized match
        BrandSpec exact = EXACT_MAP.get(norm);
        if (exact != null) return exact;

        // 2. Prefix / regex rules (regional variants & PS suffixes)
        if (P_NO_P4.matcher(norm).matches()) return NO_P4;
        if (P_DR_P1.matcher(norm).matches()) return DK_DR_P1;
        if (P_DR_P2.matcher(norm).matches()) return DK_DR_P2;
        if (P_DR_P3.matcher(norm).matches()) return DK_DR_P3;
        if (P_DR_P4.matcher(norm).matches()) return DK_DR_P4;
        if (P_NRK_P1.matcher(norm).matches()) return NO_NRK_P1;
        if (P_NRK_P2.matcher(norm).matches()) return NO_NRK_P2;
        if (P_NRK_P3.matcher(norm).matches()) return NO_NRK_P3;

        Matcher srM = P_SR_P.matcher(norm);
        if (srM.matches()) {
            String num = srM.group(1) != null ? srM.group(1) : srM.group(2);
            if ("1".equals(num)) return SE_SR_P1;
            if ("2".equals(num)) return SE_SR_P2;
            if ("3".equals(num)) return SE_SR_P3;
            if ("4".equals(num)) return SE_SR_P4;
        }
        if (P_SR_P4.matcher(norm).matches()) return SE_SR_P4;

        if (P_YLE_SUOMI.matcher(norm).matches()) return FI_YLE_SUOMI;
        if (P_YLE_VEGA.matcher(norm).matches()) return FI_YLE_VEGA;
        if (P_YLE_X3M.matcher(norm).matches()) return FI_YLE_X3M;
        if (P_YLE_PUHE.matcher(norm).matches()) return FI_YLE_PUHE;
        if (P_YLE_R1.matcher(norm).matches()) return FI_YLE_R1;
        if (P_YLE_X.matcher(norm).matches()) return FI_YLEX;
        if (P_NRJ.matcher(norm).matches()) return NORDIC_NRJ;

        // 3. Whitespace/underscore-stripped fallback for 8-char RDS truncation/packing
        String compact = norm.replace(" ", "");
        return COMPACT_MAP.get(compact);
    }

    private static String normalizeForMatch(String ck) {
        StringBuilder sb = new StringBuilder(ck.length());
        boolean space = false;
        for (int i = 0; i < ck.length(); i++) {
            char c = ck.charAt(i);
            if (c == '_' || Character.isWhitespace(c)) {
                if (sb.length() > 0) space = true;
            } else {
                if (space) {
                    sb.append(' ');
                    space = false;
                }
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** Returns the Radio Browser countrycode to query for a matched brand and PS (e.g. NRJ FI -> FI). */
    static String apiCountryFor(BrandSpec spec, String ps, double lat, double lon) {
        if (spec == null) return "";
        if (spec == NORDIC_NRJ) {
            String norm = normalizeForMatch(RadioStationStore.channelKey(ps));
            if (norm.contains("FI")) return "FI";
            if (norm.contains("NO")) return "NO";
            if (!Double.isNaN(lat) && !Double.isNaN(lon)) {
                if (lon > 19.5) return "FI";
                if (lon < 11.5 && lat > 58.0) return "NO";
            }
        }
        return spec.country;
    }

    /** Deterministic FNV-1a 32-bit hash over UTF-8 bytes. */
    static int fnv1a(String s) {
        if (s == null) return 0;
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        int h = 0x811c9dc5;
        for (byte b : bytes) {
            h ^= (b & 0xFF);
            h *= 0x01000193;
        }
        return h;
    }

    /** Deterministic WCAG AA+ color for an unknown named FM station from its normalized channelKey. */
    static int unknownColor(String channelKey) {
        int h = fnv1a(channelKey == null ? "" : channelKey);
        int idx = (h & 0x7FFFFFFF) % UNKNOWN_PALETTE.length;
        return UNKNOWN_PALETTE[idx];
    }

    /**
     * Generates a crisp 1-4 character monogram (single word) or 2-3 word initials for an unknown
     * named FM station, stripping leading {@code "RADIO "} or {@code "FM "} if another token follows.
     */
    static String unknownMonogram(String ps) {
        String ck = RadioStationStore.channelKey(ps);
        if (ck.isEmpty()) return "";
        String norm = normalizeForMatch(ck);
        String[] rawTokens = norm.split("[\\s\\-]+");
        List<String> tokens = new ArrayList<>(rawTokens.length);
        for (String t : rawTokens) {
            if (!t.isEmpty()) tokens.add(t);
        }
        if (tokens.isEmpty()) return "";

        while (tokens.size() > 1 && ("RADIO".equals(tokens.get(0)) || "FM".equals(tokens.get(0)))) {
            tokens.remove(0);
        }

        if (tokens.size() == 1) {
            String w = tokens.get(0);
            return w.length() <= 4 ? w : w.substring(0, 4);
        }
        StringBuilder sb = new StringBuilder(3);
        int limit = Math.min(3, tokens.size());
        for (int i = 0; i < limit; i++) {
            String t = tokens.get(i);
            if (!t.isEmpty()) sb.append(t.charAt(0));
        }
        return sb.toString();
    }

    /** Formatted frequency string for unnamed FM/AM frequency plates (e.g. "98.5" or "999"). */
    static String formatPlateFreq(boolean am, int freq) {
        if (freq <= 0) return "--";
        return am ? String.valueOf(freq) : String.format(Locale.US, "%.1f", freq / 100f);
    }

    /** WCAG 2.1 contrast ratio between two opaque ARGB colors. */
    static double contrastRatio(int c1, int c2) {
        double l1 = relativeLuminance(c1);
        double l2 = relativeLuminance(c2);
        double hi = Math.max(l1, l2);
        double lo = Math.min(l1, l2);
        return (hi + 0.05) / (lo + 0.05);
    }

    private static double relativeLuminance(int argb) {
        double r = linearize(((argb >> 16) & 0xFF) / 255.0);
        double g = linearize(((argb >> 8) & 0xFF) / 255.0);
        double b = linearize((argb & 0xFF) / 255.0);
        return 0.2126 * r + 0.7152 * g + 0.0722 * b;
    }

    private static double linearize(double c) {
        return c <= 0.03928 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    }

    /** Returns true if a favicon URL is empty or clearly an unsupported vector/icon format (.svg, .ico). */
    static boolean isUnsupportedImageUrl(String url) {
        if (url == null) return true;
        String trimmed = url.trim();
        if (trimmed.isEmpty()) return true;
        String lower = trimmed.toLowerCase(Locale.ROOT);
        int q = lower.indexOf('?');
        if (q >= 0) lower = lower.substring(0, q);
        int frag = lower.indexOf('#');
        if (frag >= 0) lower = lower.substring(0, frag);
        return lower.endsWith(".svg") || lower.endsWith(".svgz") || lower.endsWith(".ico");
    }

    /** Upgrades {@code http://} URLs to {@code https://}; rejects non-HTTP(S) schemes. */
    static String toHttpsUrl(String url) {
        if (url == null) return null;
        String trimmed = url.trim();
        if (trimmed.isEmpty()) return null;
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("https://")) return trimmed;
        if (lower.startsWith("http://")) return "https://" + trimmed.substring("http://".length());
        return null;
    }

    /**
     * Validates a Radio Browser candidate station against the tuned PS.
     * For unknown (uncataloged) stations, requires {@code votes >= 5} and a strict normalized
     * name match (equals, starts with {@code ps + " "}, or contains all tokens of {@code ps}).
     */
    static boolean acceptRadioBrowserCandidate(String ps, String candidateName, int votes, boolean isCataloged) {
        if (candidateName == null || candidateName.trim().isEmpty()) return false;
        if (isCataloged) return true;
        if (votes < 5) return false;

        String psNorm = asciiFold(normalizeForMatch(RadioStationStore.channelKey(ps)));
        String candNorm = asciiFold(normalizeForMatch(RadioStationStore.channelKey(candidateName)));
        if (psNorm.isEmpty() || candNorm.isEmpty()) return false;
        if (candNorm.equals(psNorm) || candNorm.startsWith(psNorm + " ")) return true;

        String[] psTokens = psNorm.split(" ");
        String[] candTokens = candNorm.split(" ");
        List<String> candList = new ArrayList<>(candTokens.length);
        Collections.addAll(candList, candTokens);
        for (String t : psTokens) {
            if (!t.isEmpty() && !candList.contains(t)) return false;
        }
        return true;
    }

    /**
     * Checks whether a Sveriges Radio API channel name (e.g. {@code "P4 Stockholm"}) matches a
     * regional P4 RDS PS (e.g. {@code "P4 STHLM"}, {@code "P4 ÖSTERGÖTLAND"}).
     */
    static boolean matchSrChannelName(String ps, String srChannelName) {
        if (ps == null || srChannelName == null) return false;
        String psNorm = asciiFold(normalizeForMatch(RadioStationStore.channelKey(ps)));
        String chNorm = asciiFold(normalizeForMatch(RadioStationStore.channelKey(srChannelName)));
        if (psNorm.isEmpty() || chNorm.isEmpty()) return false;
        if (psNorm.equals(chNorm)) return true;

        if (psNorm.startsWith("P4 ") && chNorm.startsWith("P4 ")) {
            String psRegion = psNorm.substring(3).trim();
            String chRegion = chNorm.substring(3).trim();
            if (psRegion.isEmpty() || "SR".equals(psRegion) || chRegion.isEmpty()) return false;
            String expanded = SR_ABBREV.get(psRegion);
            if (expanded != null && chRegion.equalsIgnoreCase(expanded)) return true;
            return chRegion.startsWith(psRegion);
        }
        return false;
    }

    static String asciiFold(String s) {
        if (s == null || s.isEmpty()) return "";
        String decomposed = Normalizer.normalize(s, Normalizer.Form.NFD);
        StringBuilder sb = new StringBuilder(decomposed.length());
        for (int i = 0; i < decomposed.length(); i++) {
            char c = decomposed.charAt(i);
            if (Character.getType(c) != Character.NON_SPACING_MARK) {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
