package dev.hizpo.launcher;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.Test;

public class StalkKeysTest {
    /** Ids that earlier builds stored: they have to keep meaning what they meant. */
    private static final List<String> LEGACY = Arrays.asList("default", "next", "previous", "toggle", "mute", "volup",
            "voldown", "home", "radio", "music", "apps", "cycle", "none");

    @Test public void actionIdsAreUnique() {
        Set<String> seen = new HashSet<>();
        for (StalkKeys.ActionSpec a : StalkKeys.SPECS) assertTrue("duplicate id " + a.id, seen.add(a.id));
    }

    @Test public void everyActionHasALabelAndAKnownCategory() {
        List<String> categories = Arrays.asList(StalkKeys.CATEGORIES);
        for (StalkKeys.ActionSpec a : StalkKeys.SPECS) {
            assertFalse(a.id, a.label == null || a.label.isEmpty());
            assertTrue(a.id, categories.contains(a.category));
            assertEquals(a.label, StalkKeys.labelFor(a.id));
            assertEquals(a.id, StalkKeys.spec(a.id).id);
        }
    }

    @Test public void everyCategoryIsUsed() {
        for (String category : StalkKeys.CATEGORIES) {
            boolean used = false;
            for (StalkKeys.ActionSpec a : StalkKeys.SPECS) used |= a.category.equals(category);
            assertTrue(category, used);
        }
    }

    @Test public void actionsOfEachGroupAreTogether() {
        // The picker draws a heading whenever the group changes, so a group split in two would show twice
        Set<String> closed = new HashSet<>();
        String current = null;
        for (StalkKeys.ActionSpec a : StalkKeys.SPECS) {
            if (!a.category.equals(current)) {
                assertTrue("group split: " + a.category, closed.add(a.category));
                current = a.category;
            }
        }
    }

    @Test public void theDefaultComesFirst() {
        assertEquals("default", StalkKeys.SPECS.get(0).id);
        assertNotEquals("Car default", StalkKeys.SPECS.get(0).label);
    }

    @Test public void theDefaultSaysWhatItActuallyDoes() {
        String[] expected = {"Next screen", "Next track", "Previous track", "Volume up", "Volume down", "Nothing",
                "Settings", "Next track", "Previous track"};
        assertEquals(StalkKeys.LABELS.length, expected.length);
        StalkKeys.ActionSpec def = StalkKeys.spec("default");
        for (int slot = 0; slot < expected.length; slot++) {
            assertEquals(expected[slot], StalkKeys.defaultLabel(slot));
            assertEquals(expected[slot], StalkKeys.labelForSlot(slot, "default"));
            assertEquals(expected[slot], StalkKeys.specLabel(slot, def));
            assertNotEquals("Car default", StalkKeys.defaultLabel(slot));
        }
    }

    @Test public void panelKeySlotMapsRightKnobPressAndTurns() {
        assertEquals(StalkKeys.KNOB_PRESS, StalkKeys.panelKeySlot(30, false));
        assertEquals(StalkKeys.KNOB_PRESS, StalkKeys.panelKeySlot(30, true));
        assertEquals(StalkKeys.KNOB_PRESS, StalkKeys.panelKeySlot(1, false));
        assertEquals(StalkKeys.KNOB_PRESS, StalkKeys.panelKeySlot(1, true));

        assertEquals(StalkKeys.KNOB_CW, StalkKeys.panelKeySlot(16, false));
        assertEquals(StalkKeys.KNOB_CW, StalkKeys.panelKeySlot(60, false));
        assertEquals(StalkKeys.KNOB_CW, StalkKeys.panelKeySlot(93, false));
        assertEquals(StalkKeys.KNOB_CCW, StalkKeys.panelKeySlot(17, false));
        assertEquals(StalkKeys.KNOB_CCW, StalkKeys.panelKeySlot(59, false));
        assertEquals(StalkKeys.KNOB_CCW, StalkKeys.panelKeySlot(92, false));

        // Panel NEXT/PREVIOUS (5/6) only map to right knob when stalk takeover is active
        assertEquals(-1, StalkKeys.panelKeySlot(5, false));
        assertEquals(-1, StalkKeys.panelKeySlot(6, false));
        assertEquals(StalkKeys.KNOB_CW, StalkKeys.panelKeySlot(5, true));
        assertEquals(StalkKeys.KNOB_CCW, StalkKeys.panelKeySlot(6, true));

        assertEquals(-1, StalkKeys.panelKeySlot(23, false));
        assertEquals(-1, StalkKeys.panelKeySlot(14, true));
        assertEquals(-1, StalkKeys.panelKeySlot(15, true));
    }

    @Test public void otherActionsKeepTheirOwnLabelOnAnyButton() {
        for (int slot = 0; slot < StalkKeys.LABELS.length; slot++) {
            assertEquals("Play / pause", StalkKeys.labelForSlot(slot, "toggle"));
            assertEquals("Mute / unmute", StalkKeys.specLabel(slot, StalkKeys.spec("mute")));
        }
    }

    @Test public void earlierActionIdsStillExist() {
        for (String id : LEGACY) assertNotNull(id, StalkKeys.spec(id));
    }

    @Test public void theNewActionsExist() {
        for (String id : Arrays.asList("radio_seek_up", "radio_seek_down", "video", "settings", "aa",
                "aa_toggle", "aa_disconnect", "aa_nav", "aa_phone", "aa_media",
                "toggle_map", "toggle_overview", "toggle_visualizer", "toggle_buildings", "voice",
                "reset_wifi", "app")) {
            assertNotNull(id, StalkKeys.spec(id));
        }
    }

    @Test public void labelsOfTheMainActions() {
        assertEquals("Play / pause", StalkKeys.labelFor("toggle"));
        assertEquals("Next track", StalkKeys.labelFor("next"));
        assertEquals("Previous track", StalkKeys.labelFor("previous"));
        assertEquals("Mute / unmute", StalkKeys.labelFor("mute"));
        assertEquals("Radio: next station", StalkKeys.labelFor("radio_seek_up"));
        assertEquals("Open Android Auto", StalkKeys.labelFor("aa"));
        assertEquals("Android Auto: Maps", StalkKeys.labelFor("aa_nav"));
        assertEquals("Android Auto: Phone", StalkKeys.labelFor("aa_phone"));
        assertEquals("Android Auto: Media", StalkKeys.labelFor("aa_media"));
        assertEquals(StalkKeys.CAT_SCREENS, StalkKeys.spec("aa_nav").category);
        assertEquals(StalkKeys.CAT_SCREENS, StalkKeys.spec("aa_phone").category);
        assertEquals(StalkKeys.CAT_SCREENS, StalkKeys.spec("aa_media").category);
        assertEquals("Toggle driving map", StalkKeys.labelFor("toggle_map"));
        assertEquals("Nothing", StalkKeys.labelFor("none"));
    }

    @Test public void anUnknownIdHasNoSpec() {
        assertNull(StalkKeys.spec("no_such_action"));
        assertNull(StalkKeys.spec(null));
        assertNull(StalkKeys.spec("app:com.example/.Main")); // the stored form is not the picker's entry
    }

    @Test public void formatsAnAppAction() {
        assertEquals("app:com.spotify.music/com.spotify.music.MainActivity",
                StalkKeys.formatAppAction("com.spotify.music", "com.spotify.music.MainActivity"));
        assertEquals("app:com.example/", StalkKeys.formatAppAction("com.example", ""));
        assertEquals("app:com.example/", StalkKeys.formatAppAction("com.example", null));
    }

    @Test public void parsesAnAppAction() {
        assertArrayEquals(new String[]{"com.spotify.music", "com.spotify.music.MainActivity"},
                StalkKeys.parseAppComponent("app:com.spotify.music/com.spotify.music.MainActivity"));
        assertArrayEquals(new String[]{"com.example", ".Main"}, StalkKeys.parseAppComponent("app:com.example/.Main"));
        assertArrayEquals(new String[]{"com.example", ""}, StalkKeys.parseAppComponent("app:com.example/"));
        assertArrayEquals(new String[]{"com.example", ""}, StalkKeys.parseAppComponent("app:com.example"));
        // An inner class keeps its $
        assertArrayEquals(new String[]{"a.b", "a.b.C$D"}, StalkKeys.parseAppComponent("app:a.b/a.b.C$D"));
    }

    @Test public void parseRejectsWhatIsNotAnAppAction() {
        assertNull(StalkKeys.parseAppComponent(null));
        assertNull(StalkKeys.parseAppComponent(""));
        assertNull(StalkKeys.parseAppComponent("app"));
        assertNull(StalkKeys.parseAppComponent("app:"));
        assertNull(StalkKeys.parseAppComponent("app:/com.example.Main"));
        assertNull(StalkKeys.parseAppComponent("radio"));
        assertNull(StalkKeys.parseAppComponent("App:com.example/.Main"));
    }

    @Test public void formatAndParseRoundTrip() {
        String id = StalkKeys.formatAppAction("org.example.app", "org.example.app.ui.Home");
        assertArrayEquals(new String[]{"org.example.app", "org.example.app.ui.Home"}, StalkKeys.parseAppComponent(id));
    }

    @Test public void isAppActionOnlyForStoredApps() {
        assertTrue(StalkKeys.isAppAction("app:com.example/.Main"));
        assertTrue(StalkKeys.isAppAction(StalkKeys.formatAppAction("com.example", "")));
        assertFalse(StalkKeys.isAppAction("app")); // the picker's entry, with no app chosen
        assertFalse(StalkKeys.isAppAction("default"));
        assertFalse(StalkKeys.isAppAction("none"));
        assertFalse(StalkKeys.isAppAction(null));
        assertFalse(StalkKeys.isAppAction("app:"));
    }
}
