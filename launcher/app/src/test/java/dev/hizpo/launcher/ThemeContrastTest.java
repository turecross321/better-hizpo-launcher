package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Unit tests for {@link Theme#alpha} clamping and {@link BentoView} pill/status WCAG contrast. */
public class ThemeContrastTest {

    private static double srgbToLinear(int channel) {
        double c = channel / 255.0;
        return c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    }

    private static double luminance(int rgb) {
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        return 0.2126 * srgbToLinear(r) + 0.7152 * srgbToLinear(g) + 0.0722 * srgbToLinear(b);
    }

    private static double contrastRatio(int c1, int c2) {
        double l1 = luminance(c1);
        double l2 = luminance(c2);
        return (Math.max(l1, l2) + 0.05) / (Math.min(l1, l2) + 0.05);
    }

    @Test public void themeAlphaClampsOutOfRangeValuesWithoutWrappingByte() {
        int amber = 0xFFFF9500;
        // Regression guard: passing 0x26 (38.0f) used to wrap (255 * 38) << 24 into 0xDAFF9500!
        assertEquals(0xFFFF9500, Theme.alpha(amber, 0x26));
        assertEquals(0xFFFF9500, Theme.alpha(amber, 1.5f));
        assertEquals(0x00FF9500, Theme.alpha(amber, -0.5f));
        assertEquals(0x00FF9500, Theme.alpha(amber, Float.NaN));
        assertEquals(0x80FF9500, Theme.alpha(amber, 128f / 255f));

        // Semi-transparent base colors scale proportionally within [0, 1] and clamp at 1
        int half = 0x80112233;
        assertEquals(0x40112233, Theme.alpha(half, 0.5f));
        assertEquals(0x80112233, Theme.alpha(half, 10f));
        assertEquals(0x00112233, Theme.alpha(half, -2f));
    }

    @Test public void rangeCardCostPillMeetsWcagAaContrastDayAndNight() {
        for (Theme t : new Theme[]{Theme.DAY, Theme.NIGHT}) {
            String mode = t.night ? "NIGHT" : "DAY";
            int amberFill = BentoView.costPillFill(t, true);
            int amberInk = BentoView.costPillInk(t, true);
            assertNotEquals(mode + " amber pill fill and ink must be distinct", amberFill, amberInk);
            double amberContrast = contrastRatio(amberInk, amberFill);
            assertTrue(mode + " amber cost pill contrast " + amberContrast + " must be >= 4.5:1",
                    amberContrast >= 4.5);

            int tripFill = BentoView.costPillFill(t, false);
            int tripInk = BentoView.costPillInk(t, false);
            double tripContrast = contrastRatio(tripInk, tripFill);
            assertTrue(mode + " neutral trip cost pill contrast " + tripContrast + " must be >= 4.5:1",
                    tripContrast >= 4.5);

            int border = BentoView.costPillBorder(t);
            int borderAlpha = border >>> 24;
            assertTrue(mode + " amber cost pill border alpha must be soft", borderAlpha >= 50 && borderAlpha <= 120);
        }
    }

    @Test public void bentoStatusAndBadgeInksMeetWcagAaContrastDayAndNight() {
        for (Theme t : new Theme[]{Theme.DAY, Theme.NIGHT}) {
            String mode = t.night ? "NIGHT" : "DAY";
            double failedContrast = contrastRatio(BentoView.amberStatusInk(t), t.surface);
            assertTrue(mode + " AutoCard FAILED contrast " + failedContrast + " must be >= 4.5:1",
                    failedContrast >= 4.5);

            double connectedContrast = contrastRatio(BentoView.greenCardInk(t), t.greenCard);
            assertTrue(mode + " greenCard status contrast " + connectedContrast + " must be >= 4.5:1",
                    connectedContrast >= 4.5);

            int avatarBg = Theme.over(t.accentSoft, t.surface);
            double initialsContrast = contrastRatio(BentoView.avatarInitialsInk(t), avatarBg);
            assertTrue(mode + " CallCard initials contrast " + initialsContrast + " must be >= 4.5:1",
                    initialsContrast >= 4.5);
        }
    }
}
