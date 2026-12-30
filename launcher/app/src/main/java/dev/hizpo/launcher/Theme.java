package dev.hizpo.launcher;

/**
 * The two palettes (day, and night while the car's lights are on). Immutable. Views implement
 * {@link Themed} and are handed the current one by {@link Ui#theme}; nothing reads a global.
 */
final class Theme {
    interface Themed { void applyTheme(Theme t); }

    final boolean night;
    /** 0f on {@link #DAY}, 1f on {@link #NIGHT}, 0f..1f during synchronized Day↔Night crossfades. */
    final float nightAmount;
    final int bg, rail, surface, surface2, ink, ink2, ink3;
    final int fill, fillActive, hairline, specular, shadow;
    final int accent, accentSoft, green, greenSoft, greenCard, greenBorder, red, amber, blue, ghost;
    /** High-contrast semantic foreground inks and modal scrim that interpolate smoothly across Day↔Night. */
    final int amberInk, greenInk, redInk, blueInk, scrim;
    /** Cards' drop shadow: alpha of one layer, and how many pixels the shadow reaches. */
    final int shadowAlpha, shadowReach, shadowDy;

    static final Theme DAY = new Theme(false), NIGHT = new Theme(true);

    static Theme of(boolean night) {
        return night ? NIGHT : DAY;
    }

    /** Smooth cubic ease-in-out on [0, 1], clamped and NaN-safe. */
    static float ease(float u) {
        if (Float.isNaN(u) || u <= 0f) return 0f;
        if (u >= 1f) return 1f;
        return u < 0.5f
                ? 4f * u * u * u
                : 1f - 4f * (1f - u) * (1f - u) * (1f - u);
    }

    /** Pure-Java linear float interpolation clamped to [0, 1]. */
    static float lerp(float a, float b, float t) {
        if (Float.isNaN(t) || t <= 0f) return a;
        if (t >= 1f) return b;
        return a + (b - a) * t;
    }

    /** Pure-Java bitshift ARGB channel interpolation (zero Android dependency, safe in JVM unit tests). */
    static int lerpColor(int a, int b, float t) {
        if (Float.isNaN(t) || t <= 0f) return a;
        if (t >= 1f) return b;
        int aa = (a >>> 24) & 0xFF, ba = (b >>> 24) & 0xFF;
        int ar = (a >> 16) & 0xFF, br = (b >> 16) & 0xFF;
        int ag = (a >> 8) & 0xFF, bg = (b >> 8) & 0xFF;
        int ab = a & 0xFF, bb = b & 0xFF;
        int al = Math.round(aa + (ba - aa) * t);
        int r = Math.round(ar + (br - ar) * t);
        int g = Math.round(ag + (bg - ag) * t);
        int bl = Math.round(ab + (bb - ab) * t);
        return (al << 24) | (r << 16) | (g << 8) | bl;
    }

    /**
     * Returns an interpolated palette between {@link #DAY} ({@code <= 0f}) and {@link #NIGHT}
     * ({@code >= 1f}) with pure bitshift ARGB channel blending across every color and shadow field.
     */
    static Theme blend(float nightAmount) {
        if (Float.isNaN(nightAmount) || nightAmount <= 0f) return DAY;
        if (nightAmount >= 1f) return NIGHT;
        return new Theme(nightAmount);
    }

    private Theme(boolean n) {
        night = n;
        nightAmount = n ? 1f : 0f;
        bg = n ? 0xFF0A0B0E : 0xFFF2F2F7;
        rail = n ? 0xFF121418 : 0xFFFFFFFF;
        surface = n ? 0xFF181A1F : 0xFFFFFFFF;
        surface2 = n ? 0xFF111317 : 0xFFF2F2F7;
        ink = n ? 0xFFF5F5F7 : 0xFF1C1C1E;
        ink2 = n ? 0xFF98989F : 0xFF636366;
        ink3 = n ? 0xFF636366 : 0xFF8E8E93;
        fill = n ? 0x17FFFFFF : 0x1F787880;
        fillActive = n ? 0x29FFFFFF : 0x38787880;
        hairline = n ? 0x14FFFFFF : 0x12000000;
        specular = n ? 0x0FFFFFFF : 0x00FFFFFF;
        shadow = n ? 0x47000000 : 0x0D000000;
        accent = n ? 0xFF0A84FF : 0xFF007AFF;
        accentSoft = n ? 0x2E0A84FF : 0x1F007AFF;
        green = n ? 0xFF30D158 : 0xFF34C759;
        greenSoft = n ? 0x2930D158 : 0x1F34C759;
        greenCard = over(greenSoft, bg);
        greenBorder = 0x5934C759;
        red = n ? 0xFFFF453A : 0xFFFF3B30;
        amber = n ? 0xFFFF9F0A : 0xFFFF9500;
        blue = n ? 0xFF38BDF8 : 0xFF0284C7;
        ghost = n ? 0xFFC4D2E4 : 0xFF6B737C;
        amberInk = n ? 0xFFFF9F0A : 0xFFA85800;
        greenInk = n ? 0xFF30D158 : 0xFF187933;
        redInk = n ? 0xFFFF453A : 0xFFD92B2B;
        blueInk = n ? 0xFF64D2FF : 0xFF035E9C;
        scrim = n ? 0x80000000 : 0x52000000;
        shadowAlpha = n ? 20 : 5;
        shadowReach = n ? 5 : 2;
        shadowDy = n ? 2 : 1;
    }

    private Theme(float f) {
        night = f >= 0.5f;
        nightAmount = f;
        bg = lerpColor(DAY.bg, NIGHT.bg, f);
        rail = lerpColor(DAY.rail, NIGHT.rail, f);
        surface = lerpColor(DAY.surface, NIGHT.surface, f);
        surface2 = lerpColor(DAY.surface2, NIGHT.surface2, f);
        ink = lerpColor(DAY.ink, NIGHT.ink, f);
        ink2 = lerpColor(DAY.ink2, NIGHT.ink2, f);
        ink3 = lerpColor(DAY.ink3, NIGHT.ink3, f);
        fill = lerpColor(DAY.fill, NIGHT.fill, f);
        fillActive = lerpColor(DAY.fillActive, NIGHT.fillActive, f);
        hairline = lerpColor(DAY.hairline, NIGHT.hairline, f);
        specular = lerpColor(DAY.specular, NIGHT.specular, f);
        shadow = lerpColor(DAY.shadow, NIGHT.shadow, f);
        accent = lerpColor(DAY.accent, NIGHT.accent, f);
        accentSoft = lerpColor(DAY.accentSoft, NIGHT.accentSoft, f);
        green = lerpColor(DAY.green, NIGHT.green, f);
        greenSoft = lerpColor(DAY.greenSoft, NIGHT.greenSoft, f);
        greenCard = lerpColor(DAY.greenCard, NIGHT.greenCard, f);
        greenBorder = lerpColor(DAY.greenBorder, NIGHT.greenBorder, f);
        red = lerpColor(DAY.red, NIGHT.red, f);
        amber = lerpColor(DAY.amber, NIGHT.amber, f);
        blue = lerpColor(DAY.blue, NIGHT.blue, f);
        ghost = lerpColor(DAY.ghost, NIGHT.ghost, f);
        amberInk = lerpColor(DAY.amberInk, NIGHT.amberInk, f);
        greenInk = lerpColor(DAY.greenInk, NIGHT.greenInk, f);
        redInk = lerpColor(DAY.redInk, NIGHT.redInk, f);
        blueInk = lerpColor(DAY.blueInk, NIGHT.blueInk, f);
        scrim = lerpColor(DAY.scrim, NIGHT.scrim, f);
        shadowAlpha = Math.round(DAY.shadowAlpha + (NIGHT.shadowAlpha - DAY.shadowAlpha) * f);
        shadowReach = Math.round(DAY.shadowReach + (NIGHT.shadowReach - DAY.shadowReach) * f);
        shadowDy = Math.round(DAY.shadowDy + (NIGHT.shadowDy - DAY.shadowDy) * f);
    }

    /** Colour a over the opaque colour b, as one opaque colour. */
    static int over(int a, int b) {
        float al = (a >>> 24) / 255f;
        int r = Math.round(((a >> 16) & 0xFF) * al + ((b >> 16) & 0xFF) * (1f - al));
        int g = Math.round(((a >> 8) & 0xFF) * al + ((b >> 8) & 0xFF) * (1f - al));
        int bl = Math.round((a & 0xFF) * al + (b & 0xFF) * (1f - al));
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }

    static int alpha(int color, float a) {
        float clamped = Float.isNaN(a) ? 0f : Math.max(0f, Math.min(1f, a));
        return (color & 0x00FFFFFF) | (Math.round((color >>> 24) * clamped) << 24);
    }
}
