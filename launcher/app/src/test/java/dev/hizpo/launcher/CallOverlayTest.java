package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

public class CallOverlayTest {

    @Test
    public void numbersMatch_handlesCountryCodesSpacesDashesAndTrunkZeros() {
        assertTrue(CallOverlay.numbersMatch("+46 70 123 45 67", "070-123 45 67"));
        assertTrue(CallOverlay.numbersMatch("0046701234567", "+46701234567"));
        assertTrue(CallOverlay.numbersMatch("+1 (555) 555-0100", "555-0100"));
        assertTrue(CallOverlay.numbersMatch("tel:+46701234567;ext=12", "0701234567"));
        assertTrue(CallOverlay.numbersMatch("1234", "1234"));

        // Different numbers or too-short suffix must never falsely match
        assertFalse(CallOverlay.numbersMatch("+46701234567", "0701234568"));
        assertFalse(CallOverlay.numbersMatch("112", "5550112"));
        assertFalse(CallOverlay.numbersMatch("", "0701234567"));
        assertFalse(CallOverlay.numbersMatch(null, "0701234567"));
    }

    @Test
    public void phoneLookupCandidates_includesNormalizedForms() {
        List<String> c = CallOverlay.phoneLookupCandidates("tel:+46 70-123 45 67;ext=1");
        assertTrue(c.contains("+46 70-123 45 67"));
        assertTrue(c.contains("+46701234567"));
        assertTrue(c.contains("46701234567"));

        List<String> intl = CallOverlay.phoneLookupCandidates("0046 70 123 45 67");
        assertTrue(intl.contains("+46701234567"));
        assertTrue(intl.contains("0046701234567"));
    }

    @Test
    public void callerNameValidation_rejectsNumbersAndPlaceholders_keepsRealNames() {
        assertFalse(CallOverlay.isUsableCallerName(null, "0701234567"));
        assertFalse(CallOverlay.isUsableCallerName("   ", "0701234567"));
        assertFalse(CallOverlay.isUsableCallerName("Unknown", "0701234567"));
        assertFalse(CallOverlay.isUsableCallerName("Unknown number", "0701234567"));
        assertFalse(CallOverlay.isUsableCallerName("Private number", ""));
        assertFalse(CallOverlay.isUsableCallerName("(null)", ""));
        assertFalse(CallOverlay.isUsableCallerName("+46 70 123 45 67", "0701234567"));
        assertFalse(CallOverlay.isUsableCallerName("070-123 45 67", ""));
        assertFalse(CallOverlay.isUsableCallerName("Google Assistant", ""));
        assertFalse(CallOverlay.isUsableCallerName("Voice Recognition", ""));

        assertTrue(CallOverlay.isUsableCallerName("Alex", "0701234567"));
        assertTrue(CallOverlay.isUsableCallerName("Alex Smith", "+46701234567"));
        assertTrue(CallOverlay.isUsableCallerName("Office 101", "0701234567"));
        assertTrue(CallOverlay.isUsableCallerName("Åsa Lindqvist", "0701234567"));
    }

    @Test
    public void initials_emptyForNumbersAndPlaceholders_lettersForNames() {
        assertEquals("", CallOverlay.initials("0701234567"));
        assertEquals("", CallOverlay.initials("+46 70 123 45 67"));
        assertEquals("", CallOverlay.initials("Unknown"));
        assertEquals("", CallOverlay.initials(""));
        assertEquals("A", CallOverlay.initials("Alex"));
        assertEquals("AS", CallOverlay.initials("Alex Smith"));
        assertEquals("ÅL", CallOverlay.initials("Åsa Maria Lindqvist"));
    }

    @Test
    public void callSession_numberOnlyBroadcastDoesNotShadowResolvedContactName() {
        CallOverlay.CallSession s = new CallOverlay.CallSession();
        s.onIdle(2);
        s.onBtState(CallOverlay.INCOMING, 1000L);
        assertTrue(s.onNumber("+46701234567"));

        // Vendor BT stack often sends the raw phone number in extra_phone_name: must not block contact lookup
        assertFalse(s.onAnnouncedName("070-123 45 67"));
        assertEquals("", s.displayName());

        // Async contact lookup finishes
        assertTrue(s.onContactResolved("Alex Smith", "+46701234567"));
        assertEquals("Alex Smith", s.displayName());

        // Late blank / placeholder / number-only broadcast must not overwrite resolved name
        assertFalse(s.onAnnouncedName(""));
        assertFalse(s.onAnnouncedName("Unknown"));
        assertFalse(s.onAnnouncedName("+46 70 123 45 67"));
        assertEquals("Alex Smith", s.displayName());
    }

    @Test
    public void callSession_announcedNumberOnlyPopulatesNumberAndTriggersLookup() {
        CallOverlay.CallSession s = new CallOverlay.CallSession();
        s.onIdle(2);
        s.onBtState(CallOverlay.INCOMING, 1000L);

        assertTrue(s.onAnnouncedName("+46 70 123 45 67"));
        assertEquals("+46 70 123 45 67", s.effectiveNumber());
        assertEquals("", s.displayName());

        assertTrue(s.onContactResolved("Mom", "+46 70 123 45 67"));
        assertEquals("Mom", s.displayName());
    }

    @Test
    public void callSession_aaPhoneStatusProvidesContactNameAndMatchesNormalizedNumber() {
        CallOverlay.CallSession s = new CallOverlay.CallSession();
        s.onIdle(2);
        s.onBtState(CallOverlay.INCOMING, 1000L);
        s.onNumber("0701234567");

        // AA CH_PHONE_STATUS arrives with E.164 number and phone contact name
        s.onAaPhoneStatus(true, "+46701234567", "Alex");
        assertEquals("Alex", s.displayName());

        // Unrelated AA number must not overwrite an HFP call with a different number
        s.onAaPhoneStatus(true, "+46709999999", "Wrong Caller");
        assertEquals("", s.displayName());
    }

    @Test
    public void callSession_suppressesGoogleAssistantVoiceScoWithoutSuppressingHiddenIncomingCalls() {
        // 1. AA voice active + HFP SCO jumps to ACTIVE (5) or OUTGOING (4) with no caller info -> suppressed
        CallOverlay.CallSession s = new CallOverlay.CallSession();
        s.onIdle(2);
        s.onAaVoiceActive(true, 10_000L);
        s.onBtState(5, 10_200L);
        assertTrue(s.shouldSuppress(10_200L));

        // Within voice grace window right after mic closes -> still suppressed
        s.onAaVoiceActive(false, 12_000L);
        assertTrue(s.shouldSuppress(13_500L));
        s.onIdle(2);

        // 2. Non-AA HFP Voice Recognition jumps directly from idle (2) -> ACTIVE (5) or 6 with no info -> suppressed
        s.onBtState(5, 20_000L);
        assertTrue(s.shouldSuppress(20_000L));
        s.onBtState(6, 20_100L);
        assertTrue(s.shouldSuppress(20_100L));
        s.onIdle(2);

        // 3. Explicit assistant label in OUTGOING/ACTIVE -> suppressed
        s.onBtState(CallOverlay.OUTGOING, 25_000L);
        s.onAnnouncedName("Google Assistant");
        assertTrue(s.shouldSuppress(25_000L));
        s.onIdle(2);

        // 4. REAL hidden/private-number incoming call (no number, no name) -> NEVER suppressed, even if voice was active!
        s.onAaVoiceActive(true, 30_000L);
        s.onBtState(CallOverlay.INCOMING, 30_100L);
        assertFalse(s.shouldSuppress(30_100L));

        // Answering that hidden/private-number call (3 -> 5) -> NEVER suppressed!
        s.onBtState(5, 32_000L);
        assertFalse(s.shouldSuppress(32_000L));
        s.onIdle(2);
        s.onAaVoiceActive(false, 33_000L);

        // 5. Real outgoing call placed by Google Assistant ("Hey Google, call Mom") -> NOT suppressed once number/name arrives!
        s.onAaVoiceActive(true, 40_000L);
        s.onBtState(CallOverlay.OUTGOING, 40_100L);
        assertTrue(s.shouldSuppress(40_100L)); // suppressed before number arrives
        s.onNumber("0701234567");
        assertFalse(s.shouldSuppress(40_150L)); // immediately shown once dialed number arrives
    }

    @Test
    public void callInfo_normalizesNullsAndTitles() {
        CallInfo hidden = new CallInfo(CallInfo.INCOMING, null, null, null, 0L, false, false, false, false);
        assertEquals("", hidden.name);
        assertEquals("", hidden.initials);
        assertEquals("", hidden.number);
        assertEquals("Unknown number", hidden.title());
        assertEquals("Unknown number", hidden.cardTitle());

        CallInfo named = new CallInfo(CallInfo.ACTIVE, "Alex", "A", "0701234567", 100L, false, false, false, false);
        assertEquals("Alex", named.title());
        assertEquals("Alex", named.cardTitle());
    }
}
