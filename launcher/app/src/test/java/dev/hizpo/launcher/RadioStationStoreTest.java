package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class RadioStationStoreTest {
    private static RadioController.Preset preset(int freq, int band, String ps) {
        return new RadioController.Preset(freq, band, ps);
    }

    private static int[] freqs(List<RadioStationStore.Station> list) {
        int[] out = new int[list.size()];
        for (int i = 0; i < out.length; i++) out[i] = list.get(i).freq;
        return out;
    }

    @Test public void learnsAndRemembersRdsNames() {
        RadioStationStore s = new RadioStationStore();
        assertEquals("", s.nameFor(false, 9850));
        assertTrue(s.learn(false, 9850, 0, "NRJ", 1000L));
        assertEquals("NRJ", s.nameFor(false, 9850));
        // the same name again changes nothing that is shown
        assertFalse(s.learn(false, 9850, 0, "NRJ", 2000L));
        // a station that renames itself is followed
        assertTrue(s.learn(false, 9850, 0, "NRJ SE", 3000L));
        assertEquals("NRJ SE", s.nameFor(false, 9850));
        assertEquals(3000L, s.find(false, 9850).lastHeardMs);
        assertEquals(RadioStationStore.BAND_FM, s.find(false, 9850).band);
    }

    @Test public void cleanNameKeepsRealNames() {
        assertEquals("NRJ", RadioStationStore.cleanRdsName("NRJ", 9850));
        assertEquals("YLE X", RadioStationStore.cleanRdsName("  YLE X ", 9380));
        assertEquals("RADIO 1", RadioStationStore.cleanRdsName("RADIO 1", 10110));
        assertEquals("BBC R1", RadioStationStore.cleanRdsName("BBC R1", 9770));
        assertEquals("P4 Norrbotten", RadioStationStore.cleanRdsName("P4  Norrbotten", 10170));
        assertEquals("P3", RadioStationStore.cleanRdsName("P3", 9930));
    }

    @Test public void cleanNameRejectsJunkAndFrequencyEchoes() {
        assertEquals("", RadioStationStore.cleanRdsName(null, 9850));
        assertEquals("", RadioStationStore.cleanRdsName("", 9850));
        assertEquals("", RadioStationStore.cleanRdsName("        ", 9850));
        assertEquals("", RadioStationStore.cleanRdsName("98.5", 9850));
        assertEquals("", RadioStationStore.cleanRdsName("87.50", 8750));
        assertEquals("", RadioStationStore.cleanRdsName("98,5", 9850));
        assertEquals("", RadioStationStore.cleanRdsName("98.5 MHz", 9850));
        assertEquals("", RadioStationStore.cleanRdsName("FM 98.5", 9850));
        assertEquals("", RadioStationStore.cleanRdsName("1008", 1008));
        assertEquals("", RadioStationStore.cleanRdsName("1008 kHz", 1008));
        assertEquals("", RadioStationStore.cleanRdsName("--------", 9850));
        assertEquals("", RadioStationStore.cleanRdsName("........", 9850));
        assertEquals("", RadioStationStore.cleanRdsName("?_?*#!?%", 9850));
        assertEquals("", RadioStationStore.cleanRdsName("A", 9850));
        assertEquals("", RadioStationStore.cleanRdsName("FM", 9850));
    }

    @Test public void junkNeverReplacesARealName() {
        RadioStationStore s = new RadioStationStore();
        s.learn(false, 9850, 0, "NRJ", 1L);
        assertFalse(s.learn(false, 9850, 0, "98.5", 2L));
        assertFalse(s.learn(false, 9850, 0, "        ", 3L));
        assertFalse(s.learn(false, 9850, 0, "-----", 4L));
        assertEquals("NRJ", s.nameFor(false, 9850));
        // and a junk name alone does not even make the station
        assertFalse(s.learn(false, 10110, 0, "101.1", 5L));
        assertNull(s.find(false, 10110));
    }

    @Test public void mergesPresetsAcrossBanksWithoutDuplicates() {
        RadioStationStore s = new RadioStationStore();
        // FM1, then FM2 with one of the same stations, then FM3, with empty slots (freq 0) among them
        s.mergePresets(Arrays.asList(preset(9850, 0, "NRJ"), preset(0, 0, ""), preset(10110, 0, "")), 10L);
        s.mergePresets(Arrays.asList(preset(9850, 1, "NRJ"), preset(8800, 1, "YLE X")), 20L);
        s.mergePresets(Arrays.asList(preset(10110, 2, "RADIO 1"), preset(8800, 2, "98.5")), 30L);
        List<RadioStationStore.Station> fm = s.list(false, false);
        assertArrayEquals(new int[]{8800, 9850, 10110}, freqs(fm));
        assertEquals("YLE X", s.nameFor(false, 8800)); // not overwritten by the junk
        assertEquals("NRJ", s.nameFor(false, 9850));
        assertEquals("RADIO 1", s.nameFor(false, 10110)); // named by a later bank
        assertEquals(3, s.count(false));
        assertEquals(0, s.count(true));
        // nothing was heard yet: presets alone do not stamp the time
        assertEquals(0L, s.find(false, 9850).lastHeardMs);
    }

    @Test public void fmAndAmAreSeparate() {
        RadioStationStore s = new RadioStationStore();
        s.mergePresets(Arrays.asList(preset(1000, 3, ""), preset(9000, 0, "")), 1L);
        s.learn(false, 1000 + 0, 0, "ABC FM", 2L); // 1000 on FM is not 1000 kHz on AM
        assertEquals("", s.nameFor(true, 1000));
        assertEquals("ABC FM", s.nameFor(false, 1000));
        assertEquals(2, s.count(false));
        assertEquals(1, s.count(true));
        assertEquals(RadioStationStore.BAND_AM, s.list(true, false).get(0).band);
        assertTrue(s.toggleFavorite(true, 1000, 3));
        assertTrue(s.isFavorite(true, 1000));
        assertFalse(s.isFavorite(false, 1000));
        assertTrue(s.list(false, true).isEmpty());
        assertEquals(1, s.list(true, true).size());
        // presets of AM banks 2 and 3 are the same AM
        s.mergePresets(Arrays.asList(preset(1000, 4, ""), preset(1008, 5, "")), 3L);
        assertEquals(2, s.count(true));
    }

    @Test public void favoritesSortFirstThenByFrequency() {
        RadioStationStore s = new RadioStationStore();
        for (int f : new int[]{10110, 8800, 9850, 9380, 10500}) s.learn(false, f, 0, "ST" + f, 1L);
        assertArrayEquals(new int[]{8800, 9380, 9850, 10110, 10500}, freqs(s.list(false, false)));
        assertTrue(s.toggleFavorite(false, 10500, 0));
        assertTrue(s.toggleFavorite(false, 9850, 0));
        assertArrayEquals(new int[]{9850, 10500, 8800, 9380, 10110}, freqs(s.list(false, false)));
        assertArrayEquals(new int[]{9850, 10500}, freqs(s.list(false, true)));
        // toggling again unpins it
        assertFalse(s.toggleFavorite(false, 10500, 0));
        assertArrayEquals(new int[]{9850, 8800, 9380, 10110, 10500}, freqs(s.list(false, false)));
        // a station that was never heard can be pinned too (an AM one, which has no RDS)
        assertTrue(s.toggleFavorite(true, 603, 3));
        assertEquals("", s.nameFor(true, 603));
        assertEquals(1, s.list(true, true).size());
        // zero is not a frequency
        assertFalse(s.toggleFavorite(false, 0, 0));
    }

    @Test public void removeForgetsTheStation() {
        RadioStationStore s = new RadioStationStore();
        s.learn(false, 9850, 0, "NRJ", 1L);
        assertTrue(s.remove(false, 9850));
        assertFalse(s.remove(false, 9850));
        assertEquals("", s.nameFor(false, 9850));
        assertTrue(s.list(false, false).isEmpty());
    }

    @Test public void listenersHearChangesOnly() {
        RadioStationStore s = new RadioStationStore();
        final int[] calls = {0};
        Runnable l = () -> calls[0]++;
        s.addListener(l);
        int v0 = s.version();
        s.learn(false, 9850, 0, "NRJ", 1L);
        assertEquals(1, calls[0]);
        s.learn(false, 9850, 0, "NRJ", 2L); // nothing new
        assertEquals(1, calls[0]);
        s.toggleFavorite(false, 9850, 0);
        assertEquals(2, calls[0]);
        assertTrue(s.version() > v0);
        s.removeListener(l);
        s.remove(false, 9850);
        assertEquals(2, calls[0]);
    }

    @Test public void jsonRoundTrip() {
        RadioStationStore s = new RadioStationStore();
        s.learn(false, 9850, 0, "NRJ", 111L);
        s.learn(false, 8800, 0, "YLE X", 222L);
        s.toggleFavorite(false, 9850, 0);
        s.toggleFavorite(true, 1008, 3);
        s.mergePresets(Arrays.asList(preset(10110, 1, "")), 333L);

        String json = s.toJson();
        RadioStationStore back = RadioStationStore.fromJson(json);

        assertEquals(s.count(false), back.count(false));
        assertEquals(s.count(true), back.count(true));
        assertArrayEquals(freqs(s.list(false, false)), freqs(back.list(false, false)));
        assertEquals("NRJ", back.nameFor(false, 9850));
        assertEquals("YLE X", back.nameFor(false, 8800));
        assertEquals("", back.nameFor(false, 10110));
        assertTrue(back.isFavorite(false, 9850));
        assertTrue(back.isFavorite(true, 1008));
        assertFalse(back.isFavorite(false, 8800));
        RadioStationStore.Station n = back.find(false, 9850);
        assertNotNull(n);
        assertEquals(111L, n.lastHeardMs);
        assertEquals(RadioStationStore.BAND_FM, n.band);
        assertEquals(RadioStationStore.BAND_AM, back.find(true, 1008).band);
        // and the copy writes the same text
        assertEquals(json, back.toJson());
    }

    @Test public void damagedJsonGivesAnEmptyStore() {
        assertEquals(0, RadioStationStore.fromJson("{ not json").count(false));
        assertEquals(0, RadioStationStore.fromJson("").count(false));
        assertEquals(0, RadioStationStore.fromJson("null").count(false));
        // entries without a frequency, or with a junk name, are cleaned on the way in
        RadioStationStore s = RadioStationStore.fromJson(
                "[{\"freq\":0,\"band\":0,\"name\":\"X\"},{\"freq\":9850,\"band\":0,\"name\":\"98.5\",\"favorite\":true}]");
        assertEquals(1, s.count(false));
        assertEquals("", s.nameFor(false, 9850));
        assertTrue(s.isFavorite(false, 9850));
    }

    @Test public void listReturnsCopies() {
        RadioStationStore s = new RadioStationStore();
        s.learn(false, 9850, 0, "NRJ", 1L);
        s.list(false, false).get(0).name = "changed";
        s.list(false, false).get(0).favorite = true;
        assertEquals("NRJ", s.nameFor(false, 9850));
        assertFalse(s.isFavorite(false, 9850));
    }

    @Test public void signalMeterRawAndSmoothRise() {
        assertEquals(0, RadioController.SignalMeter.computeRaw(0, false, false, true, true, true));
        assertEquals(0, RadioController.SignalMeter.computeRaw(9850, false, true, true, true, true));
        assertEquals(1, RadioController.SignalMeter.computeRaw(9850, false, false, false, false, false));
        assertEquals(2, RadioController.SignalMeter.computeRaw(9850, false, false, false, true, false));
        assertEquals(3, RadioController.SignalMeter.computeRaw(9850, false, false, true, false, false));
        assertEquals(4, RadioController.SignalMeter.computeRaw(9850, false, false, true, true, false));
        assertEquals(2, RadioController.SignalMeter.computeRaw(999, true, false, false, false, false));

        RadioController.SignalMeter meter = new RadioController.SignalMeter();
        meter.update(9850, false, false, true, true, false, 1000L);
        assertEquals(1, meter.level());
        assertEquals(4, meter.raw());

        assertFalse(meter.tick(1200L));
        assertEquals(1, meter.level());
        assertTrue(meter.tick(1250L));
        assertEquals(2, meter.level());
        assertTrue(meter.tick(1500L));
        assertEquals(3, meter.level());
        assertTrue(meter.tick(1750L));
        assertEquals(4, meter.level());
        assertEquals(0L, meter.nextStepDelayMs(1750L));
    }

    @Test public void signalMeterHoldsThroughBriefDipThenStepsDownOnSustainedDrop() {
        RadioController.SignalMeter meter = new RadioController.SignalMeter();
        meter.update(9850, false, false, true, true, false, 0L);
        meter.tick(1000L);
        assertEquals(4, meter.level());

        // Brief 1.8 s multipath dip (stereo + RDS lost under a bridge) does not flicker bars
        meter.update(9850, false, false, false, false, false, 2000L);
        assertEquals(4, meter.level());
        assertFalse(meter.tick(3800L));
        assertEquals(4, meter.level());

        // Signal recovers before hold-down expires
        meter.update(9850, false, false, true, true, false, 3900L);
        assertEquals(4, meter.level());
        assertEquals(0L, meter.nextStepDelayMs(3900L));

        // Sustained drop past 2.2 s steps down smoothly
        meter.update(9850, false, false, false, false, false, 5000L);
        assertFalse(meter.tick(7100L));
        assertEquals(4, meter.level());
        assertTrue(meter.tick(7200L));
        assertEquals(3, meter.level());
        assertTrue(meter.tick(7800L));
        assertEquals(2, meter.level());
        assertTrue(meter.tick(8400L));
        assertEquals(1, meter.level());
        assertEquals(0L, meter.nextStepDelayMs(8400L));
    }

    @Test public void signalMeterResetsImmediatelyOnFrequencyChange() {
        RadioController.SignalMeter meter = new RadioController.SignalMeter();
        meter.update(9850, false, false, true, true, false, 0L);
        meter.tick(1000L);
        assertEquals(4, meter.level());

        // Tuning to a weak station immediately clears the old station's 4 bars
        meter.update(10110, false, false, false, false, false, 1500L);
        assertEquals(1, meter.level());
        assertEquals(0L, meter.nextStepDelayMs(1500L));

        // Tuning to another strong station resets to 1 and climbs smoothly again
        meter.update(10350, false, false, true, true, false, 2000L);
        assertEquals(1, meter.level());
        assertTrue(meter.tick(2250L));
        assertEquals(2, meter.level());
        assertTrue(meter.tick(2750L));
        assertEquals(4, meter.level());

        // Switching to AM on same numeric frequency (e.g. 1000) also resets cleanly
        meter.update(1000, false, false, true, true, false, 3000L);
        meter.tick(4000L);
        assertEquals(4, meter.level());
        meter.update(1000, true, false, false, false, false, 4100L);
        assertEquals(1, meter.level());
        assertTrue(meter.tick(4350L));
        assertEquals(2, meter.level());
    }

    @Test public void cleanTextAndCleanRdsNamePreserveNordicUnicode() {
        assertEquals("P3 SR", RadioController.cleanText("  P3 SR\u0000\u0007 "));
        assertEquals("Sveriges P4 Östergötland", RadioController.cleanText("Sveriges P4 Östergötland"));
        assertEquals("ÅÄÖ åäö éü", RadioController.cleanText("\u0001\u001fÅÄÖ \u007f\u0080\u009fåäö éü\uFFFD"));

        assertEquals("Sveriges P4 Östergötland", RadioStationStore.cleanRdsName("Sveriges P4 Östergötland", 9980));
        assertEquals("Yle X", RadioStationStore.cleanRdsName("Yle X", 9380));
        assertEquals("P3 SR", RadioStationStore.cleanRdsName("P3 SR", 9980));
        assertEquals("Ålands Radio", RadioStationStore.cleanRdsName("Ålands Radio", 9130));
        assertEquals("Å 98.5", RadioStationStore.cleanRdsName("Å 98.5", 9850));

        RadioStationStore store = new RadioStationStore();
        assertTrue(store.learn(false, 9980, 0, RadioController.cleanText("Sveriges P4 Östergötland"), 1000L));
        assertEquals("Sveriges P4 Östergötland", store.nameFor(false, 9980));
    }

    @Test public void psLearnerSingleCallbackAfterSettleAndStaleRejection() {
        RadioController.PsLearner learner = new RadioController.PsLearner();

        // Tuning to 99.8 MHz clears ps/pendingPs and rejects pre-tune stale PS bundled on the tune event
        RadioController.PsLearner.Result r0 = learner.onFreqAndPs(0, 9980, "OLD STATION", 1000L);
        assertTrue(r0.tuned);
        assertEquals("", learner.ps());
        assertEquals("", learner.pendingPs());
        assertEquals("", r0.learnedName);

        // Single callback before settle is buffered, not yet accepted
        RadioController.PsLearner.Result r1 = learner.onFreqAndPs(0, 9980, "P3 SR", 1200L);
        assertFalse(r1.psChanged);
        assertEquals("", r1.learnedName);
        assertEquals("", learner.ps());
        assertEquals("P3 SR", learner.pendingPs());
        assertEquals(350L, learner.pendingDelayMs(1200L));

        // Still before settle
        RadioController.PsLearner.Result rBefore = learner.tick(1549L);
        assertFalse(rBefore.psChanged);
        assertEquals("", rBefore.learnedName);

        // Once 550 ms post-tune elapses, tick promotes the buffered single-callback PS
        RadioController.PsLearner.Result rSettle = learner.tick(1550L);
        assertTrue(rSettle.psChanged);
        assertEquals("P3 SR", rSettle.learnedName);
        assertEquals("P3 SR", learner.ps());
        assertEquals("", learner.pendingPs());
        assertEquals(0L, learner.pendingDelayMs(1550L));

        // Tuning to 101.1 MHz rejects stale "P3 SR" on the tune transition
        RadioController.PsLearner.Result rTune2 = learner.onFreqAndPs(0, 10110, "P3 SR", 2000L);
        assertTrue(rTune2.tuned);
        assertEquals("", learner.ps());
        assertEquals("", rTune2.learnedName);

        // Single callback after settle learns immediately with Nordic characters intact
        RadioController.PsLearner.Result r2 = learner.onFreqAndPs(0, 10110, "Sveriges P4 Östergötland", 2600L);
        assertTrue(r2.psChanged);
        assertEquals("Sveriges P4 Östergötland", r2.learnedName);
        assertEquals("Sveriges P4 Östergötland", learner.ps());

        // Duplicate callback for already-learned PS does not re-trigger
        RadioController.PsLearner.Result rDup = learner.onFreqAndPs(0, 10110, "Sveriges P4 Östergötland", 3000L);
        assertFalse(rDup.psChanged);
        assertEquals("", rDup.learnedName);
    }

    @Test public void psLearnerEarlyDuplicateConfirmationAndStaleReset() {
        RadioController.PsLearner learner = new RadioController.PsLearner();
        learner.onFreqAndPs(0, 9380, "", 1000L);

        // Stale pre-settle PS followed by empty reset is discarded and never learned
        learner.onFreqAndPs(0, 9380, "STALE", 1150L);
        assertEquals("STALE", learner.pendingPs());
        learner.onFreqAndPs(0, 9380, "", 1250L);
        assertEquals("", learner.pendingPs());
        RadioController.PsLearner.Result rTick = learner.tick(1600L);
        assertFalse(rTick.psChanged);
        assertEquals("", rTick.learnedName);
        assertEquals("", learner.ps());

        // Two identical valid reads before settle confirm immediately
        learner.onFreqAndPs(0, 9850, "", 2000L);
        RadioController.PsLearner.Result rFirst = learner.onFreqAndPs(0, 9850, "Yle X", 2150L);
        assertFalse(rFirst.psChanged);
        assertEquals("", rFirst.learnedName);
        RadioController.PsLearner.Result rSecond = learner.onFreqAndPs(0, 9850, "Yle X", 2300L);
        assertTrue(rSecond.psChanged);
        assertEquals("Yle X", rSecond.learnedName);
        assertEquals("Yle X", learner.ps());

        // Frequency echo after settle never overwrites real PS
        RadioController.PsLearner.Result rEcho = learner.onFreqAndPs(0, 9850, "98.5", 3000L);
        assertFalse(rEcho.psChanged);
        assertEquals("", rEcho.learnedName);
        assertEquals("Yle X", learner.ps());
    }

    @Test public void stateConstructorsRemainBackwardsCompatible() {
        RadioController.State s10 = new RadioController.State(
                9980, 0, "FM1", "P3 SR", "Låt med åäö", false, false, true, true, Collections.emptyList());
        assertTrue(s10.livePs);
        assertEquals("Låt med åäö", s10.rawRt);

        RadioController.State s11 = new RadioController.State(
                9980, 0, "FM1", "P3 SR", "", false, false, true, true, Collections.emptyList(), false);
        assertFalse(s11.livePs);
        assertEquals("", s11.rawRt);

        RadioController.State s12 = new RadioController.State(
                9980, 0, "FM1", "P3 SR", "", false, false, true, true, Collections.emptyList(), true, "Råtext åäö");
        assertTrue(s12.livePs);
        assertEquals("Råtext åäö", s12.rawRt);
    }

    @Test public void channelKeyNormalizesSpacesAndCase() {
        assertEquals("", RadioStationStore.channelKey(null));
        assertEquals("", RadioStationStore.channelKey(""));
        assertEquals("", RadioStationStore.channelKey("   \t\n  "));
        assertEquals("P3 SR", RadioStationStore.channelKey("  p3   sr "));
        assertEquals("SVERIGES P4 ÖSTERGÖTLAND", RadioStationStore.channelKey("Sveriges  P4\tÖstergötland"));
    }

    @Test public void recordQualityDirtyChecksAndPersistsWithLegacyDefault() {
        RadioStationStore s = new RadioStationStore();
        s.learn(false, 9980, 0, "P3 SR", 100L);
        assertEquals(0, s.find(false, 9980).signalQuality);

        final int[] calls = {0};
        s.addListener(() -> calls[0]++);
        int v0 = s.version();

        // Recording for unknown frequency or quality 0 is ignored
        s.recordQuality(false, 10110, 4);
        s.recordQuality(false, 9980, 0);
        assertEquals(0, calls[0]);
        assertEquals(v0, s.version());

        // Recording quality 4 updates and fires once
        s.recordQuality(false, 9980, 4);
        assertEquals(4, s.find(false, 9980).signalQuality);
        assertEquals(1, calls[0]);
        assertTrue(s.version() > v0);

        // Recording same quality again (including clamped > 4) does nothing
        int v1 = s.version();
        s.recordQuality(false, 9980, 4);
        s.recordQuality(false, 9980, 9);
        assertEquals(4, s.find(false, 9980).signalQuality);
        assertEquals(1, calls[0]);
        assertEquals(v1, s.version());

        // JSON round-trip preserves signalQuality, and legacy JSON defaults to 0
        RadioStationStore back = RadioStationStore.fromJson(s.toJson());
        assertEquals(4, back.find(false, 9980).signalQuality);

        RadioStationStore legacy = RadioStationStore.fromJson(
                "[{\"freq\":9730,\"band\":0,\"name\":\"P3 SR\",\"favorite\":false,\"lastHeardMs\":50}]");
        assertEquals(0, legacy.find(false, 9730).signalQuality);
    }

    @Test public void deduplicateByQualityPicksBestAndPreservesFavoriteAndOrder() {
        List<RadioStationStore.Station> input = Arrays.asList(
                new RadioStationStore.Station(8800, RadioStationStore.BAND_FM, "YLE X", false, 100L, 3),
                new RadioStationStore.Station(9730, RadioStationStore.BAND_FM, "P3 SR", true, 200L, 1),
                new RadioStationStore.Station(9850, RadioStationStore.BAND_FM, "NRJ", false, 100L, 2),
                new RadioStationStore.Station(9980, RadioStationStore.BAND_FM, "p3  sr", false, 150L, 4),
                new RadioStationStore.Station(10110, RadioStationStore.BAND_FM, "P3 SR", false, 300L, 2)
        );

        List<RadioStationStore.Station> out = RadioStationStore.deduplicateByQuality(input);
        assertArrayEquals(new int[]{8800, 9850, 9980}, freqs(out));
        assertTrue(out.get(2).favorite);
        assertEquals(4, out.get(2).signalQuality);
        assertEquals("p3  sr", out.get(2).name);
        // Input stations were not mutated
        assertFalse(input.get(3).favorite);
    }

    @Test public void deduplicateByQualityKeepsUnnamedAndAmStationsSeparate() {
        List<RadioStationStore.Station> input = Arrays.asList(
                new RadioStationStore.Station(8850, RadioStationStore.BAND_FM, "", false, 100L, 1),
                new RadioStationStore.Station(9130, RadioStationStore.BAND_FM, "   ", false, 200L, 4),
                new RadioStationStore.Station(9450, RadioStationStore.BAND_FM, "", true, 300L, 2),
                new RadioStationStore.Station(999, RadioStationStore.BAND_AM, "AM ONE", false, 100L, 2),
                new RadioStationStore.Station(1008, RadioStationStore.BAND_AM, "AM ONE", false, 100L, 4)
        );

        List<RadioStationStore.Station> out = RadioStationStore.deduplicateByQuality(input);
        assertArrayEquals(new int[]{8850, 9130, 9450, 999, 1008}, freqs(out));
    }

    @Test public void deduplicateByQualityTieBreaksByFavoriteThenLastHeardThenFreq() {
        List<RadioStationStore.Station> tieByFav = Arrays.asList(
                new RadioStationStore.Station(9100, RadioStationStore.BAND_FM, "RIX FM", false, 500L, 3),
                new RadioStationStore.Station(9500, RadioStationStore.BAND_FM, "RIX FM", true, 100L, 3)
        );
        assertArrayEquals(new int[]{9500}, freqs(RadioStationStore.deduplicateByQuality(tieByFav)));

        List<RadioStationStore.Station> tieByHeard = Arrays.asList(
                new RadioStationStore.Station(9100, RadioStationStore.BAND_FM, "RIX FM", false, 100L, 3),
                new RadioStationStore.Station(9500, RadioStationStore.BAND_FM, "RIX FM", false, 500L, 3)
        );
        assertArrayEquals(new int[]{9500}, freqs(RadioStationStore.deduplicateByQuality(tieByHeard)));

        List<RadioStationStore.Station> tieByFreq = Arrays.asList(
                new RadioStationStore.Station(9100, RadioStationStore.BAND_FM, "RIX FM", false, 500L, 3),
                new RadioStationStore.Station(9500, RadioStationStore.BAND_FM, "RIX FM", false, 500L, 3)
        );
        assertArrayEquals(new int[]{9100}, freqs(RadioStationStore.deduplicateByQuality(tieByFreq)));
    }

    @Test public void isSameChannelRemoveChannelAndToggleChannelFavorite() {
        RadioStationStore s = new RadioStationStore();
        s.learn(false, 9730, 0, "P3 SR", 10L);
        s.learn(false, 9980, 0, "p3  sr", 20L);
        s.learn(false, 9850, 0, "NRJ", 30L);
        s.mergePresets(Arrays.asList(preset(10200, 0, ""), preset(10300, 0, "")), 40L);

        assertTrue(s.isSameChannel(false, 9980, 9980));
        assertTrue(s.isSameChannel(false, 9980, 9730));
        assertFalse(s.isSameChannel(false, 9980, 9850));
        assertFalse(s.isSameChannel(false, 10200, 10300));
        assertFalse(s.isSameChannel(false, 0, 9980));

        // Favoriting weaker copy lights channel favorite for stronger copy and toggles both off cleanly
        assertTrue(s.toggleFavorite(false, 9730, 0));
        assertTrue(s.isChannelFavorite(false, 9980));
        assertFalse(s.toggleChannelFavorite(false, 9980, 0));
        assertFalse(s.isFavorite(false, 9730));
        assertFalse(s.isFavorite(false, 9980));

        // Removing deduplicated channel removes all frequencies sharing that channelKey
        assertTrue(s.removeChannel(false, 9980));
        assertNull(s.find(false, 9980));
        assertNull(s.find(false, 9730));
        assertNotNull(s.find(false, 9850));

        // Removing an unnamed station removes only that frequency
        assertTrue(s.removeChannel(false, 10200));
        assertNull(s.find(false, 10200));
        assertNotNull(s.find(false, 10300));
    }

    private static void assertArrayEquals(int[] expected, int[] actual) {
        org.junit.Assert.assertArrayEquals(expected, actual);
    }

    @Test public void cleanRdsNameRejectsPartialScrollingAndMalformedFragments() {
        assertEquals("", RadioStationStore.cleanRdsName("-NRJ", 9850));
        assertEquals("", RadioStationStore.cleanRdsName("NRJ-", 9850));
        assertEquals("", RadioStationStore.cleanRdsName("..P3", 9930));
        assertEquals("", RadioStationStore.cleanRdsName("MIX*", 10430));
        assertEquals("", RadioStationStore.cleanRdsName("AB!@", 9850));
        assertEquals("", RadioStationStore.cleanRdsName("ng", 9850));
        assertEquals("", RadioStationStore.cleanRdsName("ing", 9850));
        assertEquals("", RadioStationStore.cleanRdsName("14:30h", 9850));
        assertEquals("", RadioStationStore.cleanRdsName("22°C", 9850));
        assertEquals("", RadioStationStore.cleanRdsName("www.nrj.se", 9850));
        assertEquals("", RadioStationStore.cleanRdsName("AAAA", 9850));
        assertEquals("", RadioStationStore.cleanRdsName("NOW: HIT", 9850));

        // Valid edge characters such as trailing '+' remain accepted
        assertEquals("NRK P1+", RadioStationStore.cleanRdsName("NRK P1+", 9150));
    }

    @Test public void partialOrTruncatedNamesNeverOverwriteCleanStationNames() {
        RadioStationStore s = new RadioStationStore();
        assertTrue(s.learn(false, 10170, 0, "P4 ÖSTERGÖTLAND", 1000L));
        assertFalse(s.learn(false, 10170, 0, "P4", 2000L));
        assertEquals("P4 ÖSTERGÖTLAND", s.nameFor(false, 10170));

        assertTrue(s.learn(false, 10430, 0, "MIX MEGAPOL", 1000L));
        assertFalse(s.learn(false, 10430, 0, "MIX", 2000L));
        assertFalse(s.learn(false, 10430, 0, "MEGAPOL", 3000L));
        assertFalse(s.learn(false, 10430, 0, "DU LYSSN", 4000L));
        assertEquals("MIX MEGAPOL", s.nameFor(false, 10430));

        assertTrue(s.learn(false, 9550, 0, "CITY POP", 1000L));
        assertFalse(s.learn(false, 9550, 0, "POP", 2000L));
        assertEquals("CITY POP", s.nameFor(false, 9550));
    }

    @Test public void psLearnerDebouncesChangeAndLocksOutScrollingDynamicPs() {
        RadioController.PsLearner learner = new RadioController.PsLearner();
        learner.onFreqAndPs(0, 10430, "", 1000L);

        // First fragment arrives before settle
        RadioController.PsLearner.Result r1 = learner.onFreqAndPs(0, 10430, "DU LYSSN", 1200L);
        assertFalse(r1.psChanged);
        assertEquals("DU LYSSN", learner.pendingPs());

        // Different fragment arrives -> churnCount=1, debounce resets pendingSinceMs to 1400L
        RadioController.PsLearner.Result r2 = learner.onFreqAndPs(0, 10430, "LYSSNAR", 1400L);
        assertFalse(r2.psChanged);
        assertEquals("LYSSNAR", learner.pendingPs());
        assertFalse(learner.tick(1550L).psChanged); // must not promote prematurely at tuneAtMs + 550

        // Third distinct fragment -> scrolling dynamic PS detected and locked out
        RadioController.PsLearner.Result r3 = learner.onFreqAndPs(0, 10430, "MIX MEGA", 1600L);
        assertFalse(r3.psChanged);
        assertTrue(learner.isDynamicPsLocked());
        assertEquals("", learner.ps());
        assertEquals("", r3.learnedName);
        assertFalse(learner.onFreqAndPs(0, 10430, "MIX MEGA", 1800L).psChanged);
    }
}
