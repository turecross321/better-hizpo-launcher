package dev.hizpo.launcher;

import android.content.Context;
import android.content.SharedPreferences;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Local offline store for songs heard on FM/AM radio RDS/RT metadata and user-starred Favorites.
 * Persisted as JSON in {@link SharedPreferences} ({@code "saved_songs"}), capped at {@value #MAX_SONGS}
 * entries, deduplicated by normalized query, newest first. Completely detached from Android Auto.
 *
 * <p>Use the no-argument constructor for pure in-memory JVM unit tests.
 */
public final class SavedSongsStore {
    static final String PREFS_NAME = "saved_songs";
    private static final String PREFS_KEY = "songs";
    static final int MAX_SONGS = 50;
    private static final long SAME_TRACK_DEBOUNCE_MS = 60_000L;

    private static final Gson GSON = new Gson();
    private static final Type LIST_TYPE = new TypeToken<List<Record>>() { }.getType();

    /** Mutable POJO for Gson serialization so {@link SongSpotter.Song} stays strictly immutable. */
    private static final class Record {
        String artist = "";
        String title = "";
        String rawText = "";
        String stationName = "";
        int stationFreq;
        boolean stationAm;
        long detectedAtMs;
        Boolean favorite;

        @SuppressWarnings("unused")
        Record() { }

        Record(SongSpotter.Song song) {
            this.artist = song.artist;
            this.title = song.title;
            this.rawText = song.rawText;
            this.stationName = song.stationName;
            this.stationFreq = song.stationFreq;
            this.stationAm = song.stationAm;
            this.detectedAtMs = song.detectedAtMs;
            this.favorite = song.favorite;
        }

        SongSpotter.Song toSong() {
            // Legacy JSON records saved manually before Song History existed had no "favorite" field.
            boolean fav = favorite == null || favorite;
            return new SongSpotter.Song(artist, title, rawText, stationName, stationFreq, stationAm, detectedAtMs, fav);
        }
    }

    private static SavedSongsStore shared;

    /** Shared app-wide instance backed by {@link SharedPreferences}. */
    public static synchronized SavedSongsStore shared(Context context) {
        if (shared == null) {
            shared = new SavedSongsStore(context.getApplicationContext());
        }
        return shared;
    }

    private final List<SongSpotter.Song> songs = new ArrayList<>();
    private final SharedPreferences prefs; // null when in-memory only
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private int version;

    /** Pure in-memory store for unit tests. */
    public SavedSongsStore() {
        this.prefs = null;
    }

    /** Persistent store backed by SharedPreferences {@code "saved_songs"}. */
    public SavedSongsStore(Context context) {
        this.prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String json = prefs.getString(PREFS_KEY, null);
        if (json != null) {
            load(json);
        }
    }

    public void addListener(Runnable r) {
        if (r != null && !listeners.contains(r)) {
            listeners.add(r);
        }
    }

    public void removeListener(Runnable r) {
        listeners.remove(r);
    }

    public synchronized int version() {
        return version;
    }

    private void fire() {
        for (Runnable r : listeners) {
            r.run();
        }
    }

    /**
     * Records a song heard on radio RDS/RT metadata. Skips duplicate updates for the already-top
     * song on the same station within {@value #SAME_TRACK_DEBOUNCE_MS} ms, while enriching its
     * station name once RDS PS settles.
     */
    public boolean recordHeard(SongSpotter.Song song) {
        if (song == null) return false;
        String key = SongSpotter.normalizeQuery(song.query());
        if (key.isEmpty()) return false;

        synchronized (this) {
            if (!songs.isEmpty()) {
                SongSpotter.Song top = songs.get(0);
                if (SongSpotter.normalizeQuery(top.query()).equals(key)
                        && top.stationFreq == song.stationFreq
                        && top.stationAm == song.stationAm) {
                    if (top.stationName.isEmpty() && !song.stationName.isEmpty()) {
                        songs.set(0, top.withStation(song.stationName,
                                song.stationFreq > 0 ? song.stationFreq : top.stationFreq,
                                song.stationFreq > 0 ? song.stationAm : top.stationAm));
                        version++;
                        persistLocked();
                        // fall through to fire()
                    } else if (top.stationName.equals(song.stationName)
                            && Math.abs(song.detectedAtMs - top.detectedAtMs) < SAME_TRACK_DEBOUNCE_MS) {
                        return false;
                    }
                }
            }
        }
        return add(song);
    }

    /**
     * Adds {@code song} at the front of the list (newest first), deduplicating by normalized
     * query (preserving favorite status) and capping the list at {@value #MAX_SONGS} songs.
     */
    public boolean add(SongSpotter.Song song) {
        if (song == null) return false;
        String key = SongSpotter.normalizeQuery(song.query());
        if (key.isEmpty()) return false;

        synchronized (this) {
            boolean preservedFav = song.favorite;
            String preservedStation = song.stationName;
            int preservedFreq = song.stationFreq;
            boolean preservedAm = song.stationAm;
            Iterator<SongSpotter.Song> it = songs.iterator();
            while (it.hasNext()) {
                SongSpotter.Song existing = it.next();
                if (SongSpotter.normalizeQuery(existing.query()).equals(key)) {
                    preservedFav |= existing.favorite;
                    if (preservedStation.isEmpty() && !existing.stationName.isEmpty()) {
                        preservedStation = existing.stationName;
                    }
                    if (preservedFreq <= 0 && existing.stationFreq > 0) {
                        preservedFreq = existing.stationFreq;
                        preservedAm = existing.stationAm;
                    }
                    it.remove();
                }
            }
            SongSpotter.Song merged = new SongSpotter.Song(
                    song.artist, song.title, song.rawText,
                    preservedStation, preservedFreq, preservedAm,
                    song.detectedAtMs, preservedFav);
            songs.add(0, merged);
            while (songs.size() > MAX_SONGS) {
                int evictIdx = songs.size() - 1;
                for (int i = songs.size() - 1; i >= 1; i--) {
                    if (!songs.get(i).favorite) {
                        evictIdx = i;
                        break;
                    }
                }
                songs.remove(evictIdx);
            }
            version++;
            persistLocked();
        }
        fire();
        return true;
    }

    /** Toggles favorite status for {@code song} (adding it if not yet in history). Returns new state. */
    public boolean toggleFavorite(SongSpotter.Song song) {
        if (song == null) return false;
        String key = SongSpotter.normalizeQuery(song.query());
        if (key.isEmpty()) return false;

        boolean nextFav;
        synchronized (this) {
            int foundIdx = -1;
            for (int i = 0; i < songs.size(); i++) {
                if (SongSpotter.normalizeQuery(songs.get(i).query()).equals(key)) {
                    foundIdx = i;
                    break;
                }
            }
            if (foundIdx >= 0) {
                SongSpotter.Song cur = songs.get(foundIdx);
                nextFav = !cur.favorite;
                songs.set(foundIdx, cur.withFavorite(nextFav));
            } else {
                nextFav = true;
                songs.add(0, song.withFavorite(true));
                while (songs.size() > MAX_SONGS) {
                    int evictIdx = songs.size() - 1;
                    for (int i = songs.size() - 1; i >= 1; i--) {
                        if (!songs.get(i).favorite) {
                            evictIdx = i;
                            break;
                        }
                    }
                    songs.remove(evictIdx);
                }
            }
            version++;
            persistLocked();
        }
        fire();
        return nextFav;
    }

    public synchronized boolean isFavorite(SongSpotter.Song song) {
        if (song == null) return false;
        return isFavoriteQuery(song.query());
    }

    public synchronized boolean isFavoriteQuery(String query) {
        String key = SongSpotter.normalizeQuery(query);
        if (key.isEmpty()) return false;
        for (SongSpotter.Song s : songs) {
            if (SongSpotter.normalizeQuery(s.query()).equals(key)) {
                return s.favorite;
            }
        }
        return false;
    }

    /** Removes the song matching {@code song}'s normalized query. */
    public boolean remove(SongSpotter.Song song) {
        if (song == null) return false;
        return removeByQuery(song.query());
    }

    /** Removes any song whose normalized query matches {@code query}. */
    public boolean removeByQuery(String query) {
        String key = SongSpotter.normalizeQuery(query);
        if (key.isEmpty()) return false;

        boolean removed = false;
        synchronized (this) {
            Iterator<SongSpotter.Song> it = songs.iterator();
            while (it.hasNext()) {
                if (SongSpotter.normalizeQuery(it.next().query()).equals(key)) {
                    it.remove();
                    removed = true;
                }
            }
            if (removed) {
                version++;
                persistLocked();
            }
        }
        if (removed) fire();
        return removed;
    }

    /** Removes all non-favorite history entries, keeping starred Favorites intact. */
    public boolean clearUnfavorited() {
        boolean removed = false;
        synchronized (this) {
            Iterator<SongSpotter.Song> it = songs.iterator();
            while (it.hasNext()) {
                if (!it.next().favorite) {
                    it.remove();
                    removed = true;
                }
            }
            if (removed) {
                version++;
                persistLocked();
            }
        }
        if (removed) fire();
        return removed;
    }

    /** Clears all songs. */
    public void clear() {
        boolean had;
        synchronized (this) {
            had = !songs.isEmpty();
            if (had) {
                songs.clear();
                version++;
                persistLocked();
            }
        }
        if (had) fire();
    }

    public synchronized boolean contains(SongSpotter.Song song) {
        if (song == null) return false;
        return containsQuery(song.query());
    }

    public synchronized boolean containsQuery(String query) {
        String key = SongSpotter.normalizeQuery(query);
        if (key.isEmpty()) return false;
        for (SongSpotter.Song s : songs) {
            if (SongSpotter.normalizeQuery(s.query()).equals(key)) {
                return true;
            }
        }
        return false;
    }

    /** Immutable snapshot of all songs, newest first. */
    public synchronized List<SongSpotter.Song> list() {
        return Collections.unmodifiableList(new ArrayList<>(songs));
    }

    /** Immutable snapshot of all songs or only starred Favorites, newest first. */
    public synchronized List<SongSpotter.Song> list(boolean favoritesOnly) {
        if (!favoritesOnly) return list();
        List<SongSpotter.Song> out = new ArrayList<>();
        for (SongSpotter.Song s : songs) {
            if (s.favorite) out.add(s);
        }
        return Collections.unmodifiableList(out);
    }

    public synchronized int favoriteCount() {
        int n = 0;
        for (SongSpotter.Song s : songs) {
            if (s.favorite) n++;
        }
        return n;
    }

    public synchronized int unfavoritedCount() {
        int n = 0;
        for (SongSpotter.Song s : songs) {
            if (!s.favorite) n++;
        }
        return n;
    }

    public synchronized int size() {
        return songs.size();
    }

    public synchronized boolean isEmpty() {
        return songs.isEmpty();
    }

    /** Serializes the current list (newest first) to JSON. */
    public synchronized String toJson() {
        List<Record> records = new ArrayList<>(songs.size());
        for (SongSpotter.Song s : songs) {
            records.add(new Record(s));
        }
        return GSON.toJson(records, LIST_TYPE);
    }

    /** Reconstructs an in-memory store from JSON produced by {@link #toJson()}. */
    public static SavedSongsStore fromJson(String json) {
        SavedSongsStore store = new SavedSongsStore();
        if (json != null) {
            store.load(json);
        }
        return store;
    }

    private synchronized void load(String json) {
        songs.clear();
        try {
            List<Record> records = GSON.fromJson(json, LIST_TYPE);
            if (records != null) {
                Set<String> seen = new HashSet<>();
                for (Record r : records) {
                    if (r == null) continue;
                    SongSpotter.Song s = r.toSong();
                    String key = SongSpotter.normalizeQuery(s.query());
                    if (key.isEmpty() || !seen.add(key)) continue;
                    songs.add(s);
                    if (songs.size() >= MAX_SONGS) break;
                }
            }
        } catch (RuntimeException e) {
            songs.clear();
        }
        version++;
    }

    private void persistLocked() {
        if (prefs == null) return;
        prefs.edit().putString(PREFS_KEY, toJson()).apply();
    }
}
