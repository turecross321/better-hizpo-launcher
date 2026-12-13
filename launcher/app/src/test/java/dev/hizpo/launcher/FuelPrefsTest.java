package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.Locale;

public class FuelPrefsTest {
    private static final float EPS = 1e-4f;

    @Test public void tripCostComputesExpectedTotal() {
        // 30 km at 8.0 L/100 km = 2.4 L; 2.4 * 17.50 kr = 42.0 kr
        assertEquals(42.0f, FuelPrefs.tripCost(30f, 8.0f, 17.50f), EPS);
        // 120 km at 6.5 L/100 km = 7.8 L; 7.8 * 1.85 EUR = 14.43 EUR
        assertEquals(14.43f, FuelPrefs.tripCost(120f, 6.5f, 1.85f), EPS);
    }

    @Test public void tripCostRejectsInvalidOrNonPositiveInputs() {
        assertEquals(-1f, FuelPrefs.tripCost(0f, 7.5f, 17.50f), 0f);
        assertEquals(-1f, FuelPrefs.tripCost(-10f, 7.5f, 17.50f), 0f);
        assertEquals(-1f, FuelPrefs.tripCost((float) HomeState.NONE, 7.5f, 17.50f), 0f);
        assertEquals(-1f, FuelPrefs.tripCost(Float.NaN, 7.5f, 17.50f), 0f);
        assertEquals(-1f, FuelPrefs.tripCost(Float.POSITIVE_INFINITY, 7.5f, 17.50f), 0f);

        assertEquals(-1f, FuelPrefs.tripCost(50f, 0f, 17.50f), 0f);
        assertEquals(-1f, FuelPrefs.tripCost(50f, -5f, 17.50f), 0f);
        assertEquals(-1f, FuelPrefs.tripCost(50f, Float.NaN, 17.50f), 0f);

        assertEquals(-1f, FuelPrefs.tripCost(50f, 7.5f, 0f), 0f);
        assertEquals(-1f, FuelPrefs.tripCost(50f, 7.5f, -1f), 0f);
        assertEquals(-1f, FuelPrefs.tripCost(50f, 7.5f, Float.NaN), 0f);
    }

    @Test public void refuelCostUsesFiftyLiterTankMathAndClampsToFiveLitersMin() {
        // 72 km left at 7.5 L/100 -> 5.4 L left -> 44.6 L to fill * 17.50 = 780.5 kr
        assertEquals(780.5f, FuelPrefs.refuelCost(72, 7.5f, 17.50f), EPS);

        // Inclusive 120 km threshold: 120 * 7.5 / 100 = 9.0 L left -> 41.0 L * 18.0 = 738.0 kr
        assertEquals(738.0f, FuelPrefs.refuelCost(120, 7.5f, 18.0f), EPS);

        // Clamped to minimum 5 L when estimated remaining fuel exceeds 45 L (e.g. very high avgFuel)
        // 120 * 40 / 100 = 48 L -> 50 - 48 = 2 L -> clamped to 5 L * 17.50 = 87.50
        assertEquals(87.50f, FuelPrefs.refuelCost(120, 40f, 17.50f), EPS);
        // 120 * 50 / 100 = 60 L -> 50 - 60 = -10 L -> clamped to 5 L * 1.80 = 9.00
        assertEquals(9.00f, FuelPrefs.refuelCost(120, 50f, 1.80f), EPS);
    }

    @Test public void refuelCostHidesAboveThresholdAndOnNoneOrInvalid() {
        assertEquals(-1f, FuelPrefs.refuelCost(121, 7.5f, 17.50f), 0f);
        assertEquals(-1f, FuelPrefs.refuelCost(300, 7.5f, 17.50f), 0f);
        assertEquals(-1f, FuelPrefs.refuelCost(HomeState.NONE, 7.5f, 17.50f), 0f);
        assertEquals(-1f, FuelPrefs.refuelCost(0, 7.5f, 17.50f), 0f);
        assertEquals(-1f, FuelPrefs.refuelCost(-15, 7.5f, 17.50f), 0f);
        assertEquals(-1f, FuelPrefs.refuelCost(80, Float.NaN, 17.50f), 0f);
        assertEquals(-1f, FuelPrefs.refuelCost(80, 0f, 17.50f), 0f);
        assertEquals(-1f, FuelPrefs.refuelCost(80, 7.5f, 0f), 0f);
        assertEquals(-1f, FuelPrefs.refuelCost(80, 7.5f, -2f), 0f);
    }

    @Test public void formatCostFormatsKronorAndEuros() {
        assertEquals("~42 kr", FuelPrefs.formatCost(42.0f, "kr"));
        assertEquals("~43 kr", FuelPrefs.formatCost(42.6f, "kr"));
        assertEquals("~781 kr", FuelPrefs.formatCost(780.5f, "kr"));

        assertEquals("~\u20ac4.50", FuelPrefs.formatCost(4.5f, "\u20ac"));
        assertEquals("~\u20ac12.35", FuelPrefs.formatCost(12.346f, "\u20ac"));

        assertEquals("", FuelPrefs.formatCost(-1f, "kr"));
        assertEquals("", FuelPrefs.formatCost(0f, "\u20ac"));
        assertEquals("", FuelPrefs.formatCost(Float.NaN, "kr"));
        assertEquals("", FuelPrefs.formatCost(Float.POSITIVE_INFINITY, "\u20ac"));
    }

    @Test public void defaultsAndNormalizationMatchNordicAndEuroLocales() {
        assertEquals("kr", FuelPrefs.defaultCurrency(new Locale("sv", "SE")));
        assertEquals("kr", FuelPrefs.defaultCurrency(new Locale("nb", "NO")));
        assertEquals("kr", FuelPrefs.defaultCurrency(new Locale("da", "DK")));
        assertEquals("\u20ac", FuelPrefs.defaultCurrency(new Locale("fi", "FI")));
        assertEquals("\u20ac", FuelPrefs.defaultCurrency(new Locale("de", "DE")));
        assertEquals("\u20ac", FuelPrefs.defaultCurrency(Locale.US));
        assertEquals("\u20ac", FuelPrefs.defaultCurrency(null));

        assertEquals("95", FuelPrefs.normalizeFuelType(null));
        assertEquals("95", FuelPrefs.normalizeFuelType("unknown"));
        assertEquals("98", FuelPrefs.normalizeFuelType("98"));
        assertEquals("Diesel", FuelPrefs.normalizeFuelType("diesel"));
        assertEquals("E85", FuelPrefs.normalizeFuelType("e85"));

        assertEquals("kr", FuelPrefs.normalizeCurrency("SEK"));
        assertEquals("\u20ac", FuelPrefs.normalizeCurrency("EUR"));
    }
}
