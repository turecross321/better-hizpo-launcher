package dev.hizpo.launcher;

import android.graphics.Color;

/**
 * The two palettes (day, and night while the car's lights are on). Immutable. Views implement
 * {@link Themed} and are handed the current one by {@link Ui#theme}; nothing reads a global.
 */
final class Theme {
    interface Themed { void applyTheme(Theme t); }

    final boolean night;
    final int bg, rail, surface, surface2, ink, ink2, ink3;
    final int fill, fillActive, hairline, specular, shadow;
    final int accent, accentSoft, green, greenSoft, greenCard, greenBorder, red, amber, ghost;
    /** Cards' drop shadow: alpha of one layer, and how many pixels the shadow reaches. */
    final int shadowAlpha, shadowReach, shadowDy;

    static final Theme DAY = new Theme(false), NIGHT = new Theme(true);

    static Theme of(boolean night) {
        return night ? NIGHT : DAY;
    }

    private Theme(boolean n) {
        night = n;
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
        specular = n ? 0x0FFFFFFF : 0;
        shadow = n ? 0x47000000 : 0x0D000000;
        accent = n ? 0xFF0A84FF : 0xFF007AFF;
        accentSoft = n ? 0x2E0A84FF : 0x1F007AFF;
        green = n ? 0xFF30D158 : 0xFF34C759;
        greenSoft = n ? 0x2930D158 : 0x1F34C759;
        greenCard = over(greenSoft, bg);
        greenBorder = 0x5934C759;
        red = n ? 0xFFFF453A : 0xFFFF3B30;
        amber = n ? 0xFFFF9F0A : 0xFFFF9500;
        ghost = n ? 0xFFC4D2E4 : 0xFF6B737C;
        shadowAlpha = n ? 20 : 5;
        shadowReach = n ? 5 : 2;
        shadowDy = n ? 2 : 1;
    }

    /** Colour a over the opaque colour b, as one opaque colour. */
    static int over(int a, int b) {
        float al = Color.alpha(a) / 255f;
        return Color.rgb(
                Math.round(Color.red(a) * al + Color.red(b) * (1 - al)),
                Math.round(Color.green(a) * al + Color.green(b) * (1 - al)),
                Math.round(Color.blue(a) * al + Color.blue(b) * (1 - al)));
    }

    static int alpha(int color, float a) {
        return (color & 0x00FFFFFF) | (Math.round(Color.alpha(color) * a) << 24);
    }
}
