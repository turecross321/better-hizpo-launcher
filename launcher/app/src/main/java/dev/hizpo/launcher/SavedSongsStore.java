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
 * Offline bookmark store for songs spotted on FM/AM radio so they can be played on Spotify
 * later or reviewed in the launcher. Persisted as JSON in {@link SharedPreferences} ({@code "saved_songs"}),
 * capped at {@value #MAX_SONGS} entries, deduplicated by normalized search query, newest first.
 *
 * <p>Use the no-argument constructor for pure in-memory JVM unit tests.
 */
public final class SavedSongsStore {
    static final String PREFS_NAME = "saved_songs";
    private static final String PREFS_KEY = "songs";
    static final int MAX_SONGS = 50;

    private static final Gson GSON = new Gson();
    private static final Type LIST_TYPE = new TypeToken<List<Record>>() { }.getType();

    /** Mutable POJO for Gson serialization so {@link SongSpotter.Song} stays strictly immutable. */
    private static final class Record {
        String artist = "";
        String title = "";
        String rawText = "";
        String stationName = "";
        long detectedAtMs;

        @SuppressWarnings("unused")
        Record() { }

        Record(SongSpotter.Song song) {
            this.artist = song.artist;
            this.title = song.title;
            this.rawText = song.rawText;
            this.stationName = song.stationName;
            this.detectedAtMs = song.detectedAtMs;
        }

        SongSpotter.Song toSong() {
            return new SongSpotter.Song(artist, title, rawText, stationName, detectedAtMs);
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
     * Adds {@code song} at the front of the list (newest first), deduplicating by normalized
     * query and capping the list at {@value #MAX_SONGS} songs.
     */
    public boolean add(SongSpotter.Song song) {
        if (song == null) return false;
        String key = SongSpotter.normalizeQuery(song.query());
        if (key.isEmpty()) return false;

        synchronized (this) {
            Iterator<SongSpotter.Song> it = songs.iterator();
            while (it.hasNext()) {
                if (SongSpotter.normalizeQuery(it.next().query()).equals(key)) {
                    it.remove();
                }
            }
            songs.add(0, song);
            while (songs.size() > MAX_SONGS) {
                songs.remove(songs.size() - 1);
            }
            version++;
            persistLocked();
        }
        fire();
        return true;
    }

    /** Removes the song matching {@code song}'s normalized query. */
    public boolean remove(SongSpotter.Song song) {
        if (song == null) return false;
        return removeByQuery(song.query());
    }

    /** Removes any saved song whose normalized query matches {@code query}. */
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

    /** Clears all saved songs. */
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

    /** Immutable snapshot of saved songs, newest first. */
    public synchronized List<SongSpotter.Song> list() {
        return Collections.unmodifiableList(new ArrayList<>(songs));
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
