package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.media.session.PlaybackState;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

public class NowPlayingTest {

    @Test
    public void thirdPartySourceDetection_excludesBuiltinsAndSelf() {
        assertFalse(NowPlaying.isThirdPartySource(null));
        assertFalse(NowPlaying.isThirdPartySource(""));
        assertFalse(NowPlaying.isThirdPartySource("com.nwd.radio"));
        assertFalse(NowPlaying.isThirdPartySource("com.nwd.android.music.ui"));
        assertFalse(NowPlaying.isThirdPartySource("com.nwd.android.video.ui"));
        assertFalse(NowPlaying.isThirdPartySource(AndroidAuto.PACKAGE));
        assertFalse(NowPlaying.isThirdPartySource(NowPlaying.SELF_PACKAGE));

        assertTrue(NowPlaying.isThirdPartySource("com.spotify.music"));
        assertTrue(NowPlaying.isThirdPartySource("com.maxmpz.audioplayer"));
        assertTrue(NowPlaying.isThirdPartySource("com.google.android.apps.youtube.music"));
        assertTrue(NowPlaying.isThirdPartySource("in.krosbits.musicolet"));
        assertTrue(NowPlaying.isThirdPartySource("org.videolan.vlc"));
        assertTrue(NowPlaying.isThirdPartySource("com.apple.android.music"));
        assertTrue(NowPlaying.isThirdPartySource("com.aspiro.tidal"));
        assertTrue(NowPlaying.isThirdPartySource("tv.plex.labs.plexamp"));
        assertTrue(NowPlaying.isThirdPartySource("app.symfonium.music"));
        assertTrue(NowPlaying.isThirdPartySource("com.soundcloud.android"));
    }

    @Test
    public void formatPackageName_producesReadableFallback() {
        assertEquals("", NowPlaying.formatPackageName(null));
        assertEquals("", NowPlaying.formatPackageName(""));
        assertEquals("Spotify", NowPlaying.formatPackageName("com.spotify.music"));
        assertEquals("Vlc", NowPlaying.formatPackageName("org.videolan.vlc"));
        assertEquals("Musicolet", NowPlaying.formatPackageName("in.krosbits.musicolet"));
        assertEquals("Tidal", NowPlaying.formatPackageName("com.aspiro.tidal"));
        assertEquals("Plexamp", NowPlaying.formatPackageName("tv.plex.labs.plexamp"));
        assertEquals("Symfonium", NowPlaying.formatPackageName("app.symfonium.music"));
        assertEquals("Soundcloud", NowPlaying.formatPackageName("com.soundcloud.android"));
        assertEquals("Spotify", NowPlaying.appName(null, "com.spotify.music"));
    }

    @Test
    public void playbackStates_bufferingAndPlayingActive_stoppedDead() {
        assertTrue(NowPlaying.isActivePlaybackState(PlaybackState.STATE_PLAYING));
        assertTrue(NowPlaying.isActivePlaybackState(PlaybackState.STATE_BUFFERING));
        assertTrue(NowPlaying.isActivePlaybackState(PlaybackState.STATE_CONNECTING));
        assertTrue(NowPlaying.isActivePlaybackState(PlaybackState.STATE_FAST_FORWARDING));
        assertTrue(NowPlaying.isActivePlaybackState(PlaybackState.STATE_REWINDING));
        assertTrue(NowPlaying.isActivePlaybackState(PlaybackState.STATE_SKIPPING_TO_NEXT));
        assertTrue(NowPlaying.isActivePlaybackState(PlaybackState.STATE_SKIPPING_TO_PREVIOUS));

        assertFalse(NowPlaying.isActivePlaybackState(PlaybackState.STATE_PAUSED));
        assertFalse(NowPlaying.isActivePlaybackState(PlaybackState.STATE_STOPPED));
        assertFalse(NowPlaying.isActivePlaybackState(PlaybackState.STATE_NONE));
        assertFalse(NowPlaying.isActivePlaybackState(PlaybackState.STATE_ERROR));

        assertTrue(NowPlaying.isPausedPlaybackState(PlaybackState.STATE_PAUSED));
        assertFalse(NowPlaying.isPausedPlaybackState(PlaybackState.STATE_STOPPED));
        assertFalse(NowPlaying.isPausedPlaybackState(PlaybackState.STATE_PLAYING));
    }

    @Test
    public void chooseSession_prefersPlayingThirdPartyOverPausedSelf() {
        int picked = NowPlaying.chooseSession(Arrays.asList(
                new NowPlaying.SessionCandidate(0, NowPlaying.SELF_PACKAGE, true, false, true, true, 2000L),
                new NowPlaying.SessionCandidate(1, "com.spotify.music", false, true, false, true, 1000L)
        ));
        assertEquals(1, picked);
    }

    @Test
    public void chooseSession_skipsStoppedAndMissingMetadata_keepsPausedThirdParty() {
        int picked = NowPlaying.chooseSession(Arrays.asList(
                new NowPlaying.SessionCandidate(0, "com.example.stopped", false, false, false, true, 9000L),
                new NowPlaying.SessionCandidate(1, "com.example.nometa", false, true, false, false, 9500L),
                new NowPlaying.SessionCandidate(2, "com.maxmpz.audioplayer", false, false, true, true, 5000L)
        ));
        assertEquals(2, picked);
    }

    @Test
    public void chooseSession_picksMoreRecentlyUpdatedPausedSession() {
        int picked = NowPlaying.chooseSession(Arrays.asList(
                new NowPlaying.SessionCandidate(0, NowPlaying.SELF_PACKAGE, true, false, true, true, 3000L),
                new NowPlaying.SessionCandidate(1, "app.symfonium.music", false, false, true, true, 6000L)
        ));
        assertEquals(1, picked);

        int empty = NowPlaying.chooseSession(Collections.singletonList(
                new NowPlaying.SessionCandidate(0, "com.spotify.music", false, false, false, true, 1000L)
        ));
        assertEquals(-1, empty);
    }

    @Test
    public void parseLegacyIntent_handlesMetachangedStateAndComplete() {
        NowPlaying.LegacyTrack t1 = NowPlaying.parseLegacyIntent(
                "com.android.music.metachanged",
                "com.maxmpz.audioplayer",
                "Bohemian Rhapsody",
                "Queen",
                "A Night at the Opera",
                false,
                false,
                354_000L,
                12_000L,
                10_000L,
                NowPlaying.LegacyTrack.EMPTY);
        assertEquals("com.maxmpz.audioplayer", t1.pkg);
        assertEquals("Bohemian Rhapsody", t1.title);
        assertEquals("Queen", t1.artist);
        assertTrue(t1.playing);
        assertEquals(354_000L, t1.durationMs);

        // State-only broadcast without repeating track/artist keeps metadata and updates playing state
        NowPlaying.LegacyTrack t2 = NowPlaying.parseLegacyIntent(
                "com.android.music.playstatechanged",
                "",
                "",
                "",
                "",
                true,
                false,
                -1L,
                45_000L,
                15_000L,
                t1);
        assertEquals("com.maxmpz.audioplayer", t2.pkg);
        assertEquals("Bohemian Rhapsody", t2.title);
        assertEquals("Queen", t2.artist);
        assertFalse(t2.playing);
        assertEquals(354_000L, t2.durationMs);
        assertEquals(45_000L, t2.positionMs);

        NowPlaying.LegacyTrack t3 = NowPlaying.parseLegacyIntent(
                "com.android.music.playbackcomplete",
                "", "", "", "", false, false, -1L, -1L, 20_000L, t2);
        assertFalse(t3.playing);
        assertEquals("Bohemian Rhapsody", t3.title);
    }

    @Test
    public void mediaListenerActionMatching_detectsTransportAndPlayState() {
        MediaListener.ActionMatch playing = MediaListener.matchActions(
                new String[]{"Previous", "Pause", "Next"});
        assertTrue(playing.foundPlayState);
        assertTrue(playing.playing);
        assertEquals(0, playing.prevIndex);
        assertEquals(1, playing.playPauseIndex);
        assertEquals(2, playing.nextIndex);

        MediaListener.ActionMatch paused = MediaListener.matchActions(
                new String[]{"Skip back", "Play", "Skip forward"});
        assertTrue(paused.foundPlayState);
        assertFalse(paused.playing);
        assertEquals(0, paused.prevIndex);
        assertEquals(1, paused.playPauseIndex);
        assertEquals(2, paused.nextIndex);
    }
}
