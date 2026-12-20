package dev.hizpo.aa;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class AaVoiceProtocolTest {

    @Test
    public void normalizeKeyCodeMapsVoiceAssistAndLegacyZlinkToSearch() {
        assertEquals(84, AaService.normalizeKeyCode(231));
        assertEquals(84, AaService.normalizeKeyCode(1500));
        assertEquals(84, AaService.normalizeKeyCode(84));
    }

    @Test
    public void normalizeKeyCodePreservesMediaKeys() {
        assertEquals(85, AaService.normalizeKeyCode(85));
        assertEquals(87, AaService.normalizeKeyCode(87));
        assertEquals(88, AaService.normalizeKeyCode(88));
    }
}
