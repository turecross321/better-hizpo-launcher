package dev.hizpo.launcher;

import android.os.SystemClock;
import android.util.Log;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Connects to the AA receiver's local HUD metadata TCP server (127.0.0.1:1555), decodes Android Auto
 * navigation protobufs, and emits immutable {@link NavInfo} snapshots only when changed.
 * Fails silently on connection errors or unexpected framing.
 */
final class NavFeed {
    private static final String HOST = "127.0.0.1";
    private static final int PORT = 1555;
    private static final int CONNECT_TIMEOUT_MS = 2000;
    private static final int MAX_PAYLOAD_BYTES = 262_144;

    private static final int TYPE_AA_PHONE_STATUS = 1;
    private static final int TYPE_AA_TURN = 2;
    private static final int TYPE_AA_DISTANCE = 3;
    private static final int TYPE_AA_MEDIA_STATUS = 4;
    private static final int TYPE_AA_MEDIA_META = 5;
    private static final int TYPE_AA_NAVI_STATUS = 32;
    private static final int TYPE_AA_NAV_NOTIFICATION = 33; // AAP v2 0x8006 NavigationNotification
    private static final int TYPE_AA_NAV_CURRENT_POS = 34; // AAP v2 0x8007 NavigationCurrentPosition

    static final int SIDE_LEFT = 1;
    static final int SIDE_RIGHT = 2;

    static final int TURN_UNKNOWN = 0;
    static final int TURN_DEPART = 1;
    static final int TURN_NAME_CHANGE = 2;
    static final int TURN_SLIGHT_TURN = 3;
    static final int TURN_TURN = 4;
    static final int TURN_SHARP_TURN = 5;
    static final int TURN_U_TURN = 6;
    static final int TURN_ON_RAMP = 7;
    static final int TURN_OFF_RAMP = 8;
    static final int TURN_FORK = 9;
    static final int TURN_MERGE = 10;
    static final int TURN_ROUNDABOUT_ENTER = 11;
    static final int TURN_ROUNDABOUT_EXIT = 12;
    static final int TURN_ROUNDABOUT_ENTER_AND_EXIT = 13;
    static final int TURN_STRAIGHT = 14;
    static final int TURN_FERRY_BOAT = 15;
    static final int TURN_FERRY_TRAIN = 16;
    static final int TURN_DESTINATION = 17;

    // AAP v2 0x8006 NavigationManeuver.Type enum (1:1 with androidx.car.app.navigation.model.Maneuver.TYPE_*)
    static final int V2_DEPART = 1;
    static final int V2_NAME_CHANGE = 2;
    static final int V2_KEEP_LEFT = 3;
    static final int V2_KEEP_RIGHT = 4;
    static final int V2_TURN_SLIGHT_LEFT = 5;
    static final int V2_TURN_SLIGHT_RIGHT = 6;
    static final int V2_TURN_NORMAL_LEFT = 7;
    static final int V2_TURN_NORMAL_RIGHT = 8;
    static final int V2_TURN_SHARP_LEFT = 9;
    static final int V2_TURN_SHARP_RIGHT = 10;
    static final int V2_U_TURN_LEFT = 11;
    static final int V2_U_TURN_RIGHT = 12;
    static final int V2_ON_RAMP_SLIGHT_LEFT = 13;
    static final int V2_ON_RAMP_SLIGHT_RIGHT = 14;
    static final int V2_ON_RAMP_NORMAL_LEFT = 15;
    static final int V2_ON_RAMP_NORMAL_RIGHT = 16;
    static final int V2_ON_RAMP_SHARP_LEFT = 17;
    static final int V2_ON_RAMP_SHARP_RIGHT = 18;
    static final int V2_ON_RAMP_U_TURN_LEFT = 19;
    static final int V2_ON_RAMP_U_TURN_RIGHT = 20;
    static final int V2_OFF_RAMP_SLIGHT_LEFT = 21;
    static final int V2_OFF_RAMP_SLIGHT_RIGHT = 22;
    static final int V2_OFF_RAMP_NORMAL_LEFT = 23;
    static final int V2_OFF_RAMP_NORMAL_RIGHT = 24;
    static final int V2_FORK_LEFT = 25;
    static final int V2_FORK_RIGHT = 26;
    static final int V2_MERGE_LEFT = 27;
    static final int V2_MERGE_RIGHT = 28;
    static final int V2_MERGE_SIDE_UNSPECIFIED = 29;
    static final int V2_ROUNDABOUT_ENTER = 30;
    static final int V2_ROUNDABOUT_EXIT = 31;
    static final int V2_ROUNDABOUT_ENTER_AND_EXIT_CW = 32;
    static final int V2_ROUNDABOUT_ENTER_AND_EXIT_CW_WITH_ANGLE = 33;
    static final int V2_ROUNDABOUT_ENTER_AND_EXIT_CCW = 34;
    static final int V2_ROUNDABOUT_ENTER_AND_EXIT_CCW_WITH_ANGLE = 35;
    static final int V2_STRAIGHT = 36;
    static final int V2_FERRY_BOAT = 37;
    static final int V2_FERRY_TRAIN = 38;
    static final int V2_DESTINATION = 39;
    static final int V2_DESTINATION_STRAIGHT = 40;
    static final int V2_DESTINATION_LEFT = 41;
    static final int V2_DESTINATION_RIGHT = 42;
    static final int V2_ROUNDABOUT_ENTER_CW = 43;
    static final int V2_ROUNDABOUT_EXIT_CW = 44;
    static final int V2_ROUNDABOUT_ENTER_CCW = 45;
    static final int V2_ROUNDABOUT_EXIT_CCW = 46;
    static final int V2_FERRY_BOAT_LEFT = 47;
    static final int V2_FERRY_BOAT_RIGHT = 48;
    static final int V2_FERRY_TRAIN_LEFT = 49;
    static final int V2_FERRY_TRAIN_RIGHT = 50;

    /** Maps AAP v2 0x8006 NavigationManeuver.Type (0..50) to legacy TURN_* event constant. */
    static int v2ManeuverEvent(int v2Type) {
        switch (v2Type) {
            case V2_DEPART: return TURN_DEPART;
            case V2_NAME_CHANGE: return TURN_NAME_CHANGE;
            case V2_KEEP_LEFT:
            case V2_KEEP_RIGHT:
            case V2_FORK_LEFT:
            case V2_FORK_RIGHT: return TURN_FORK;
            case V2_TURN_SLIGHT_LEFT:
            case V2_TURN_SLIGHT_RIGHT: return TURN_SLIGHT_TURN;
            case V2_TURN_NORMAL_LEFT:
            case V2_TURN_NORMAL_RIGHT: return TURN_TURN;
            case V2_TURN_SHARP_LEFT:
            case V2_TURN_SHARP_RIGHT: return TURN_SHARP_TURN;
            case V2_U_TURN_LEFT:
            case V2_U_TURN_RIGHT: return TURN_U_TURN;
            case V2_ON_RAMP_SLIGHT_LEFT:
            case V2_ON_RAMP_SLIGHT_RIGHT:
            case V2_ON_RAMP_NORMAL_LEFT:
            case V2_ON_RAMP_NORMAL_RIGHT:
            case V2_ON_RAMP_SHARP_LEFT:
            case V2_ON_RAMP_SHARP_RIGHT:
            case V2_ON_RAMP_U_TURN_LEFT:
            case V2_ON_RAMP_U_TURN_RIGHT: return TURN_ON_RAMP;
            case V2_OFF_RAMP_SLIGHT_LEFT:
            case V2_OFF_RAMP_SLIGHT_RIGHT:
            case V2_OFF_RAMP_NORMAL_LEFT:
            case V2_OFF_RAMP_NORMAL_RIGHT: return TURN_OFF_RAMP;
            case V2_MERGE_LEFT:
            case V2_MERGE_RIGHT:
            case V2_MERGE_SIDE_UNSPECIFIED: return TURN_MERGE;
            case V2_ROUNDABOUT_ENTER:
            case V2_ROUNDABOUT_ENTER_CW:
            case V2_ROUNDABOUT_ENTER_CCW: return TURN_ROUNDABOUT_ENTER;
            case V2_ROUNDABOUT_EXIT:
            case V2_ROUNDABOUT_EXIT_CW:
            case V2_ROUNDABOUT_EXIT_CCW: return TURN_ROUNDABOUT_EXIT;
            case V2_ROUNDABOUT_ENTER_AND_EXIT_CW:
            case V2_ROUNDABOUT_ENTER_AND_EXIT_CW_WITH_ANGLE:
            case V2_ROUNDABOUT_ENTER_AND_EXIT_CCW:
            case V2_ROUNDABOUT_ENTER_AND_EXIT_CCW_WITH_ANGLE: return TURN_ROUNDABOUT_ENTER_AND_EXIT;
            case V2_STRAIGHT: return TURN_STRAIGHT;
            case V2_FERRY_BOAT:
            case V2_FERRY_BOAT_LEFT:
            case V2_FERRY_BOAT_RIGHT: return TURN_FERRY_BOAT;
            case V2_FERRY_TRAIN:
            case V2_FERRY_TRAIN_LEFT:
            case V2_FERRY_TRAIN_RIGHT: return TURN_FERRY_TRAIN;
            case V2_DESTINATION:
            case V2_DESTINATION_STRAIGHT:
            case V2_DESTINATION_LEFT:
            case V2_DESTINATION_RIGHT: return TURN_DESTINATION;
            default: return TURN_UNKNOWN;
        }
    }

    /** Maps AAP v2 0x8006 NavigationManeuver.Type (0..50) to SIDE_LEFT / SIDE_RIGHT / 0 (CCW roundabout = SIDE_RIGHT). */
    static int v2ManeuverSide(int v2Type) {
        switch (v2Type) {
            case V2_KEEP_LEFT:
            case V2_TURN_SLIGHT_LEFT:
            case V2_TURN_NORMAL_LEFT:
            case V2_TURN_SHARP_LEFT:
            case V2_U_TURN_LEFT:
            case V2_ON_RAMP_SLIGHT_LEFT:
            case V2_ON_RAMP_NORMAL_LEFT:
            case V2_ON_RAMP_SHARP_LEFT:
            case V2_ON_RAMP_U_TURN_LEFT:
            case V2_OFF_RAMP_SLIGHT_LEFT:
            case V2_OFF_RAMP_NORMAL_LEFT:
            case V2_FORK_LEFT:
            case V2_MERGE_LEFT:
            case V2_DESTINATION_LEFT:
            case V2_FERRY_BOAT_LEFT:
            case V2_FERRY_TRAIN_LEFT:
            case V2_ROUNDABOUT_ENTER_CW:
            case V2_ROUNDABOUT_EXIT_CW:
            case V2_ROUNDABOUT_ENTER_AND_EXIT_CW:
            case V2_ROUNDABOUT_ENTER_AND_EXIT_CW_WITH_ANGLE:
                return SIDE_LEFT;
            case V2_KEEP_RIGHT:
            case V2_TURN_SLIGHT_RIGHT:
            case V2_TURN_NORMAL_RIGHT:
            case V2_TURN_SHARP_RIGHT:
            case V2_U_TURN_RIGHT:
            case V2_ON_RAMP_SLIGHT_RIGHT:
            case V2_ON_RAMP_NORMAL_RIGHT:
            case V2_ON_RAMP_SHARP_RIGHT:
            case V2_ON_RAMP_U_TURN_RIGHT:
            case V2_OFF_RAMP_SLIGHT_RIGHT:
            case V2_OFF_RAMP_NORMAL_RIGHT:
            case V2_FORK_RIGHT:
            case V2_MERGE_RIGHT:
            case V2_DESTINATION_RIGHT:
            case V2_FERRY_BOAT_RIGHT:
            case V2_FERRY_TRAIN_RIGHT:
            case V2_ROUNDABOUT_ENTER_CCW:
            case V2_ROUNDABOUT_EXIT_CCW:
            case V2_ROUNDABOUT_ENTER_AND_EXIT_CCW:
            case V2_ROUNDABOUT_ENTER_AND_EXIT_CCW_WITH_ANGLE:
                return SIDE_RIGHT;
            default:
                return 0;
        }
    }

    /** Normalizes a raw protobuf turn angle (0..360 or signed) to (-180, 180]. */
    static int signedTurnAngle(int rawAngle) {
        int a = rawAngle % 360;
        if (a > 180) a -= 360;
        if (a <= -180) a += 360;
        return a;
    }

    /** Upgrades misclassified slight/sharp turn events when an explicit non-zero turn angle proves a normal/sharp turn. */
    static int refineTurnEventByAngle(int ev, int rawAngle) {
        if (rawAngle == 0) return ev;
        int absA = Math.abs(signedTurnAngle(rawAngle));
        if (ev == TURN_SLIGHT_TURN) {
            if (absA >= 65 && absA <= 135) return TURN_TURN;
            if (absA > 135 && absA < 179) return TURN_SHARP_TURN;
        } else if (ev == TURN_SHARP_TURN) {
            if (absA >= 45 && absA <= 105) return TURN_TURN;
        }
        return ev;
    }

    private static int canonicalStepAngle(int ev, int side) {
        int sign = side == SIDE_LEFT ? -1 : side == SIDE_RIGHT ? 1 : 0;
        if (sign == 0) return 0;
        switch (ev) {
            case TURN_SLIGHT_TURN: return sign * 45;
            case TURN_TURN: return sign * 90;
            case TURN_SHARP_TURN: return sign * 135;
            case TURN_U_TURN: return sign * 180;
            case TURN_FORK:
            case TURN_OFF_RAMP:
            case TURN_ON_RAMP:
            case TURN_MERGE: return sign * 35;
            default: return 0;
        }
    }

    interface Listener {
        void onNavChanged(NavInfo info);
        default void onNavHeartbeat(long packetMs) {}
        default void onMediaChanged(AaMedia media) {}
        default void onPhoneStatusChanged(boolean active, int phase, String number, String name, byte[] thumbnail) {}
    }

    static final class AaMedia {
        static final AaMedia EMPTY = new AaMedia(false, "", "", "", 0L, 0L, 0L, null);

        final boolean playing;
        final String song, artist, source;
        final long durationMs, positionMs, updatedMs;
        final byte[] artBytes;

        AaMedia(boolean playing, String song, String artist, String source,
                   long durationMs, long positionMs, long updatedMs, byte[] artBytes) {
            this.playing = playing;
            this.song = song != null ? song : "";
            this.artist = artist != null ? artist : "";
            this.source = source != null ? source : "";
            this.durationMs = Math.max(0L, durationMs);
            this.positionMs = Math.max(0L, positionMs);
            this.updatedMs = updatedMs;
            this.artBytes = artBytes;
        }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof AaMedia)) return false;
            AaMedia m = (AaMedia) o;
            return playing == m.playing && durationMs == m.durationMs && positionMs == m.positionMs
                    && song.equals(m.song) && artist.equals(m.artist) && source.equals(m.source)
                    && Arrays.equals(artBytes, m.artBytes);
        }

        @Override public int hashCode() {
            int h = playing ? 1 : 0;
            h = 31 * h + song.hashCode();
            h = 31 * h + artist.hashCode();
            h = 31 * h + Long.hashCode(durationMs);
            h = 31 * h + Long.hashCode(positionMs);
            return h;
        }
    }

    static final class TripProgress {
        final int remainingMeters;
        final int etaSeconds;
        final String destination;
        final String thenText;

        TripProgress(int remainingMeters, int etaSeconds, String destination, String thenText) {
            this.remainingMeters = remainingMeters;
            this.etaSeconds = etaSeconds;
            this.destination = destination != null ? destination : "";
            this.thenText = thenText != null ? thenText : "";
        }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof TripProgress)) return false;
            TripProgress other = (TripProgress) o;
            return remainingMeters == other.remainingMeters
                    && etaSeconds == other.etaSeconds
                    && destination.equals(other.destination)
                    && thenText.equals(other.thenText);
        }

        @Override public int hashCode() {
            int h = remainingMeters;
            h = 31 * h + etaSeconds;
            h = 31 * h + destination.hashCode();
            h = 31 * h + thenText.hashCode();
            return h;
        }
    }

    static final class Lane {
        final int shape; // 0=unknown, 1=straight, 2=slight_left, 3=slight_right, 4=left, 5=right, 6=sharp_left, 7=sharp_right, 8=u_left, 9=u_right
        final boolean highlighted;

        Lane(int shape, boolean highlighted) {
            this.shape = shape;
            this.highlighted = highlighted;
        }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Lane)) return false;
            Lane l = (Lane) o;
            return shape == l.shape && highlighted == l.highlighted;
        }

        @Override public int hashCode() {
            return 31 * shape + (highlighted ? 1 : 0);
        }
    }

    static final class Step {
        final String road;
        final int turnEvent, turnNumber, turnAngle;

        Step(String road, int turnEvent, int turnNumber, int turnAngle) {
            this.road = road != null ? road : "";
            this.turnEvent = turnEvent;
            this.turnNumber = turnNumber;
            this.turnAngle = turnAngle;
        }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Step)) return false;
            Step s = (Step) o;
            return turnEvent == s.turnEvent && turnNumber == s.turnNumber
                    && turnAngle == s.turnAngle && road.equals(s.road);
        }

        @Override public int hashCode() {
            return Objects.hash(road, turnEvent, turnNumber, turnAngle);
        }
    }

    static final class NavInfo {
        static final NavInfo INACTIVE = new NavInfo(false, "", "", -1, 0, 0, 0, 0, null, -1, null);

        final boolean active;
        final String road;
        final String distance;
        final int distanceMeters;
        final int turnSide;
        final int turnEvent;
        final int turnNumber;
        final int turnAngle;
        final byte[] iconPng;
        final int secondsToTurn;
        final TripProgress tripProgress;
        final String currentRoad;
        final List<Lane> lanes;
        final List<Step> upcomingSteps;

        NavInfo(boolean active, String road, String distance, int distanceMeters, int turnSide, int turnEvent,
                int turnNumber, int turnAngle, byte[] iconPng) {
            this(active, road, distance, distanceMeters, turnSide, turnEvent, turnNumber, turnAngle, iconPng, -1, null, "");
        }

        NavInfo(boolean active, String road, String distance, int distanceMeters, int turnSide, int turnEvent,
                int turnNumber, int turnAngle, byte[] iconPng, int secondsToTurn, TripProgress tripProgress) {
            this(active, road, distance, distanceMeters, turnSide, turnEvent, turnNumber, turnAngle, iconPng,
                    secondsToTurn, tripProgress, "");
        }

        NavInfo(boolean active, String road, String distance, int distanceMeters, int turnSide, int turnEvent,
                int turnNumber, int turnAngle, byte[] iconPng, int secondsToTurn, TripProgress tripProgress, String currentRoad) {
            this(active, road, distance, distanceMeters, turnSide, turnEvent, turnNumber, turnAngle, iconPng,
                    secondsToTurn, tripProgress, currentRoad, Collections.emptyList(), Collections.emptyList());
        }

        NavInfo(boolean active, String road, String distance, int distanceMeters, int turnSide, int turnEvent,
                int turnNumber, int turnAngle, byte[] iconPng, int secondsToTurn, TripProgress tripProgress,
                String currentRoad, List<Lane> lanes, List<Step> upcomingSteps) {
            this.active = active;
            this.road = road != null ? road : "";
            this.distance = distance != null ? distance : "";
            this.distanceMeters = distanceMeters;
            this.turnSide = turnSide;
            this.turnEvent = turnEvent;
            this.turnNumber = turnNumber;
            this.turnAngle = turnAngle;
            this.iconPng = iconPng;
            this.secondsToTurn = secondsToTurn;
            this.tripProgress = tripProgress;
            this.currentRoad = currentRoad != null ? currentRoad : "";
            this.lanes = lanes != null ? Collections.unmodifiableList(new ArrayList<>(lanes)) : Collections.emptyList();
            this.upcomingSteps = upcomingSteps != null
                    ? Collections.unmodifiableList(new ArrayList<>(upcomingSteps))
                    : Collections.emptyList();
        }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof NavInfo)) return false;
            NavInfo other = (NavInfo) o;
            return active == other.active
                    && distanceMeters == other.distanceMeters
                    && turnSide == other.turnSide
                    && turnEvent == other.turnEvent
                    && turnNumber == other.turnNumber
                    && turnAngle == other.turnAngle
                    && secondsToTurn == other.secondsToTurn
                    && road.equals(other.road)
                    && currentRoad.equals(other.currentRoad)
                    && distance.equals(other.distance)
                    && Arrays.equals(iconPng, other.iconPng)
                    && Objects.equals(tripProgress, other.tripProgress)
                    && lanes.equals(other.lanes)
                    && upcomingSteps.equals(other.upcomingSteps);
        }

        @Override public int hashCode() {
            int h = active ? 1 : 0;
            h = 31 * h + road.hashCode();
            h = 31 * h + currentRoad.hashCode();
            h = 31 * h + distance.hashCode();
            h = 31 * h + distanceMeters;
            h = 31 * h + turnSide;
            h = 31 * h + turnEvent;
            h = 31 * h + turnNumber;
            h = 31 * h + turnAngle;
            h = 31 * h + Arrays.hashCode(iconPng);
            h = 31 * h + secondsToTurn;
            h = 31 * h + Objects.hashCode(tripProgress);
            h = 31 * h + lanes.hashCode();
            h = 31 * h + upcomingSteps.hashCode();
            return h;
        }
    }

    private final Listener listener;
    private volatile boolean stopped;
    private volatile Socket activeSocket;
    private Thread thread;

    private boolean active;
    private String road = "";
    private String distance = "";
    private int distanceMeters = -1;
    private int turnSide;
    private int turnEvent;
    private int turnNumber;
    private int turnAngle;
    private byte[] iconPng;
    private int secondsToTurn = -1;
    private int tripRemainingMeters = -1, tripEtaSeconds = -1;
    private String tripDestination = "", tripThenText = "", currentRoad = "";
    private List<Lane> lanes = Collections.emptyList();
    private List<Step> upcomingSteps = Collections.emptyList();
    private NavInfo lastEmitted = NavInfo.INACTIVE;
    private volatile long lastPacketElapsedMs;

    private boolean mediaPlaying;
    private String mediaSong = "", mediaArtist = "", mediaSource = "";
    private long mediaDurationMs, mediaPositionMs, mediaUpdatedMs;
    private byte[] mediaArt;
    private AaMedia lastMedia = AaMedia.EMPTY;

    NavFeed(Listener listener) {
        this.listener = listener;
    }

    void start() {
        if (thread != null) return;
        stopped = false;
        thread = new Thread(this::runLoop, "NavFeed");
        thread.start();
    }

    void stop() {
        stopped = true;
        Socket s = activeSocket;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) {}
        }
        if (thread != null) {
            thread.interrupt();
            thread = null;
        }
    }

    void nudge() {
        Thread t = thread;
        if (t != null && activeSocket == null) t.interrupt();
    }

    private void runLoop() {
        long backoffMs = 1000;
        final byte[] hdrBytes = new byte[8];
        final ByteBuffer hdrBuf = ByteBuffer.wrap(hdrBytes).order(ByteOrder.LITTLE_ENDIAN);

        while (!stopped) {
            Socket sock = null;
            try {
                sock = new Socket();
                activeSocket = sock;
                sock.setKeepAlive(true);
                sock.connect(new InetSocketAddress(HOST, PORT), CONNECT_TIMEOUT_MS);
                Log.i("NavFeed", "connected to " + HOST + ":" + PORT);
                backoffMs = 1000;
                InputStream in = sock.getInputStream();

                while (!stopped) {
                    readFully(in, hdrBytes, 8);
                    hdrBuf.clear();
                    int type = hdrBuf.getInt();
                    int len = hdrBuf.getInt();
                    if (len < 0 || len > MAX_PAYLOAD_BYTES) {
                        break; // unexpected framing
                    }
                    byte[] payload = new byte[len];
                    if (len > 0) readFully(in, payload, len);
                    handlePacket(type, payload);
                }
            } catch (IOException | RuntimeException ignored) {
                // AA receiver not running or restarted: fail silently and back off
            } finally {
                activeSocket = null;
                if (sock != null) {
                    try { sock.close(); } catch (IOException ignored) {}
                }
                resetStateAndEmit();
            }

            if (stopped) break;
            try {
                Thread.sleep(backoffMs);
            } catch (InterruptedException ignored) {
                if (stopped) break;
                Thread.interrupted();
                backoffMs = 1000;
                continue;
            }
            backoffMs = Math.min(backoffMs * 2, 3_000);
        }
    }

    private static void readFully(InputStream in, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) throw new EOFException();
            off += n;
        }
    }

    /** Forgets what the AA receiver last said (the phone has gone): nav and media go idle. */
    void clear() {
        resetStateAndEmit();
    }

    /** Elapsed-realtime timestamp of the most recent navigation packet (even if NavInfo did not change). */
    long lastNavPacketMs() {
        return lastPacketElapsedMs;
    }

    /** Whether Android Auto has an active navigation session right now. */
    synchronized boolean isNavigationActive() {
        return active;
    }

    /** True only when the phone is linked to AA and has an active navigation session. */
    static boolean hasActiveNavigationSession(NavInfo info, boolean phoneLinked) {
        return phoneLinked && info != null && info.active;
    }

    synchronized void handlePacket(int type, byte[] payload) {
        NavInfo previous = lastEmitted;
        boolean navPacket = false;
        try {
            if (type == TYPE_AA_NAVI_STATUS) {
                decodeNaviStatus(payload);
                navPacket = true;
            } else if (type == TYPE_AA_TURN) {
                decodeTurnEvent(payload);
                navPacket = true;
            } else if (type == TYPE_AA_DISTANCE) {
                decodeDistanceEvent(payload);
                navPacket = true;
            } else if (type == TYPE_AA_NAV_NOTIFICATION) {
                decodeNavNotification(payload);
                navPacket = true;
            } else if (type == TYPE_AA_NAV_CURRENT_POS) {
                decodeNavCurrentPosition(payload);
                navPacket = true;
            } else if (type == TYPE_AA_MEDIA_STATUS) {
                decodeMediaStatus(payload);
            } else if (type == TYPE_AA_MEDIA_META) {
                String before = mediaSong;
                decodeMediaMeta(payload);
                if (!mediaSong.equals(before)) Log.i("NavFeed", "media: " + mediaSong + " / " + mediaArtist + " (" + mediaDurationMs + " ms)");
            } else if (type == TYPE_AA_PHONE_STATUS) {
                decodePhoneStatus(payload);
            }
        } catch (RuntimeException ignored) {
            // Malformed payload: ignore safely
        }
        if (navPacket && active) lastPacketElapsedMs = SystemClock.elapsedRealtime();
        emitIfChanged();
        // AA quantizes distance. Identical navigation packets still confirm a live
        // link, but unrelated media updates and UI redraws do not.
        if (navPacket && active && lastEmitted == previous) listener.onNavHeartbeat(lastPacketElapsedMs);
        emitMediaIfChanged();
    }

    private synchronized void resetStateAndEmit() {
        active = false;
        road = "";
        distance = "";
        distanceMeters = -1;
        turnSide = 0;
        turnEvent = 0;
        turnNumber = 0;
        turnAngle = 0;
        iconPng = null;
        secondsToTurn = -1;
        tripRemainingMeters = -1;
        tripEtaSeconds = -1;
        tripDestination = "";
        tripThenText = "";
        currentRoad = "";
        lanes = Collections.emptyList();
        upcomingSteps = Collections.emptyList();
        lastPacketElapsedMs = 0L;
        mediaPlaying = false;
        mediaSong = "";
        mediaArtist = "";
        mediaSource = "";
        mediaDurationMs = 0L;
        mediaPositionMs = 0L;
        mediaUpdatedMs = 0L;
        mediaArt = null;
        emitIfChanged();
        emitMediaIfChanged();
        listener.onPhoneStatusChanged(false, -1, "", "", null);
    }

    private void decodePhoneStatus(byte[] data) {
        boolean callActive = false;
        int phase = -1;
        String number = "", name = "";
        byte[] thumb = null;
        ProtoReader r = new ProtoReader(data);
        while (r.hasRemaining()) {
            int tag = r.readVarint32();
            int field = tag >>> 3, wire = tag & 7;
            if (field == 1 && wire == 2 && !callActive) { // PhoneStatus.calls[0]
                ProtoReader cr = new ProtoReader(r.readBytes());
                int phoneState = 0;
                String num = "", callerId = "";
                byte[] img = null;
                while (cr.hasRemaining()) {
                    int ct = cr.readVarint32();
                    int cf = ct >>> 3, cw = ct & 7;
                    if (cf == 1 && cw == 0) phoneState = cr.readVarint32();
                    else if (cf == 3 && cw == 2) num = cr.readString();
                    else if (cf == 4 && cw == 2) callerId = cr.readString();
                    else if (cf == 6 && cw == 2) img = cr.readBytes();
                    else if (!cr.skip(cw)) break;
                }
                // 1=IN_CALL, 2=ON_HOLD, 4=INCOMING, 5=CONFERENCING, 6=MUTED; 3=INACTIVE
                if (phoneState == 4 || phoneState == 1 || phoneState == 2 || phoneState == 5 || phoneState == 6) {
                    callActive = true;
                    phase = phoneState == 4 ? CallInfo.INCOMING : CallInfo.ACTIVE;
                    number = num;
                    name = callerId;
                    thumb = (img != null && img.length > 0) ? img : null;
                }
            } else if (!r.skip(wire)) {
                break;
            }
        }
        listener.onPhoneStatusChanged(callActive, phase, number, name, thumb);
    }

    private void emitMediaIfChanged() {
        AaMedia next = !mediaSong.isEmpty()
                ? new AaMedia(mediaPlaying, mediaSong, mediaArtist, mediaSource,
                mediaDurationMs, mediaPositionMs, mediaUpdatedMs, mediaArt)
                : AaMedia.EMPTY;
        if (!next.equals(lastMedia)) {
            lastMedia = next;
            listener.onMediaChanged(next);
        }
    }

    private void decodeMediaStatus(byte[] data) {
        ProtoReader r = new ProtoReader(data);
        while (r.hasRemaining()) {
            int tag = r.readVarint32();
            int field = tag >>> 3, wire = tag & 7;
            if (field == 1 && wire == 0) {
                boolean playing = r.readVarint32() == 2; // 1=STOPPED, 2=PLAYING, 3=PAUSED
                long now = SystemClock.elapsedRealtime();
                // The position was true as of mediaUpdatedMs; bring it up to now before the stamp moves, or a
                // status that only says "playing" would put the playhead back to where it was last told
                if (mediaPlaying && mediaUpdatedMs > 0) {
                    long delta = Math.max(0L, Math.min(60_000L, now - mediaUpdatedMs));
                    mediaPositionMs += delta;
                }
                mediaPlaying = playing;
                mediaUpdatedMs = now;
            } else if (field == 2 && wire == 2) {
                mediaSource = r.readString();
            } else if (field == 3 && wire == 0) {
                mediaPositionMs = Math.max(0L, r.readVarint32()) * 1000L;
                mediaUpdatedMs = SystemClock.elapsedRealtime();
            } else if (!r.skip(wire)) {
                break;
            }
        }
    }

    private void decodeMediaMeta(byte[] data) {
        ProtoReader r = new ProtoReader(data);
        String song = "", artist = "";
        byte[] art = null;
        long durMs = 0L;
        while (r.hasRemaining()) {
            int tag = r.readVarint32();
            int field = tag >>> 3, wire = tag & 7;
            if (field == 1 && wire == 2) song = r.readString();
            else if (field == 2 && wire == 2) artist = r.readString();
            else if (field == 4 && wire == 2) art = r.readBytes();
            else if (field == 6 && wire == 0) durMs = Math.max(0L, r.readVarint32()) * 1000L;
            else if (!r.skip(wire)) break;
        }
        if (!song.isEmpty()) {
            if (!song.equals(mediaSong)) {
                mediaPositionMs = 0L;
                mediaUpdatedMs = SystemClock.elapsedRealtime();
            }
            mediaSong = song;
            mediaArtist = artist;
            mediaDurationMs = durMs;
            mediaArt = art;
        }
    }

    private void emitIfChanged() {
        TripProgress tp = (tripRemainingMeters >= 0 || tripEtaSeconds >= 0 || !tripDestination.isEmpty() || !tripThenText.isEmpty())
                ? new TripProgress(tripRemainingMeters, tripEtaSeconds, tripDestination, tripThenText)
                : null;
        NavInfo next = active
                ? new NavInfo(true, road, distance, distanceMeters, turnSide, turnEvent, turnNumber, turnAngle, iconPng,
                secondsToTurn, tp, currentRoad, lanes, upcomingSteps)
                : NavInfo.INACTIVE;
        if (!next.equals(lastEmitted)) {
            lastEmitted = next;
            Log.i("NavFeed", "nav: active=" + next.active + " road=" + next.road + " dist=" + next.distance
                    + " side=" + next.turnSide + " event=" + next.turnEvent
                    + " num=" + next.turnNumber + " angle=" + next.turnAngle);
            listener.onNavChanged(next);
        }
    }

    private void decodeNaviStatus(byte[] data) {
        ProtoReader r = new ProtoReader(data);
        while (r.hasRemaining()) {
            int tag = r.readVarint32();
            int field = tag >>> 3;
            int wire = tag & 7;
            if (field == 1 && wire == 0) {
                int status = r.readVarint32(); // 0=UNAVAILABLE, 1=ACTIVE, 2=INACTIVE
                if (status == 1) {
                    active = true;
                } else {
                    active = false;
                    lastPacketElapsedMs = 0L;
                    road = "";
                    distance = "";
                    distanceMeters = -1;
                    turnSide = 0;
                    turnEvent = 0;
                    turnNumber = 0;
                    turnAngle = 0;
                    iconPng = null;
                    secondsToTurn = -1;
                    tripRemainingMeters = -1;
                    tripEtaSeconds = -1;
                    tripDestination = "";
                    tripThenText = "";
                    currentRoad = "";
                    lanes = Collections.emptyList();
                    upcomingSteps = Collections.emptyList();
                }
            } else if (!r.skip(wire)) {
                return;
            }
        }
    }

    private void decodeTurnEvent(byte[] data) {
        String newRoad = "";
        int newSide = 0, newEvent = 0, newNum = 0, newAngle = 0;
        byte[] newImg = null;
        ProtoReader r = new ProtoReader(data);
        while (r.hasRemaining()) {
            int tag = r.readVarint32();
            int field = tag >>> 3;
            int wire = tag & 7;
            if (field == 1 && wire == 2) {
                newRoad = r.readString();
            } else if (field == 2 && wire == 0) {
                newSide = r.readVarint32();
            } else if (field == 3 && wire == 0) {
                newEvent = r.readVarint32();
            } else if (field == 4 && wire == 2) {
                byte[] b = r.readBytes();
                if (b.length > 0) newImg = b;
            } else if (field == 5 && wire == 0) {
                newNum = r.readVarint32();
            } else if (field == 6 && wire == 0) {
                newAngle = r.readVarint32();
            } else if (!r.skip(wire)) {
                return;
            }
        }
        if (newEvent == 18 || newEvent == 19) newEvent = TURN_DESTINATION;
        newEvent = refineTurnEventByAngle(newEvent, newAngle);
        if (newSide != SIDE_LEFT && newSide != SIDE_RIGHT && newAngle != 0
                && (newEvent == TURN_TURN || newEvent == TURN_SLIGHT_TURN || newEvent == TURN_SHARP_TURN
                || newEvent == TURN_FORK || newEvent == TURN_OFF_RAMP || newEvent == TURN_ON_RAMP)) {
            int sa = signedTurnAngle(newAngle);
            if (sa < 0 && sa > -180) newSide = SIDE_LEFT;
            else if (sa > 0 && sa < 180) newSide = SIDE_RIGHT;
        }
        road = newRoad;
        turnSide = newSide;
        turnEvent = newEvent;
        turnNumber = newNum;
        turnAngle = newAngle;
        iconPng = newImg;
        if (!road.isEmpty() || turnEvent != 0) active = true;
    }

    private void decodeNavNotification(byte[] data) {
        String step0Road = "", step1Road = "", dest = "";
        List<Lane> nextLanes = new ArrayList<>();
        List<Step> nextSteps = new ArrayList<>();
        int stepIdx = 0;
        boolean step0ManeuverChanged = false;
        ProtoReader r = new ProtoReader(data);
        while (r.hasRemaining()) {
            int tag = r.readVarint32();
            int field = tag >>> 3, wire = tag & 7;
            if (field == 1 && wire == 2) {
                byte[] step = r.readBytes();
                String rName = extractStepRoadOrCue(step);
                if (stepIdx == 0) {
                    step0Road = rName;
                    step0ManeuverChanged = extractStepManeuver(step);
                    extractStepLanes(step, nextLanes);
                } else {
                    if (stepIdx == 1) step1Road = rName;
                    if (nextSteps.size() < 3) nextSteps.add(extractUpcomingStep(step, rName));
                }
                stepIdx++;
            } else if (field == 2 && wire == 2 && dest.isEmpty()) {
                ProtoReader dr = new ProtoReader(r.readBytes());
                while (dr.hasRemaining()) {
                    int dt = dr.readVarint32();
                    if ((dt >>> 3) == 1 && (dt & 7) == 2) dest = dr.readString();
                    else if (!dr.skip(dt & 7)) break;
                }
            } else if (!r.skip(wire)) {
                return;
            }
        }
        if (!step0Road.isEmpty()) road = step0Road;
        else if (step0ManeuverChanged) road = "";
        tripThenText = step1Road;
        if (!dest.isEmpty()) tripDestination = dest;
        if (stepIdx > 0) {
            active = true;
            lanes = nextLanes.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(nextLanes);
            upcomingSteps = nextSteps.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(nextSteps);
        }
    }

    private static Step extractUpcomingStep(byte[] stepBytes, String roadName) {
        int rawEv = 0, num = 0, ang = 0;
        ProtoReader sr = new ProtoReader(stepBytes);
        while (sr.hasRemaining()) {
            int tag = sr.readVarint32();
            int f = tag >>> 3, w = tag & 7;
            if (f == 1 && w == 2) {
                ProtoReader mr = new ProtoReader(sr.readBytes());
                while (mr.hasRemaining()) {
                    int mt = mr.readVarint32();
                    int mf = mt >>> 3, mw = mt & 7;
                    if (mf == 1 && mw == 0) rawEv = mr.readVarint32();
                    else if (mf == 2 && mw == 0) num = mr.readVarint32();
                    else if (mf == 3 && mw == 0) ang = mr.readVarint32();
                    else if (!mr.skip(mw)) break;
                }
            } else if (!sr.skip(w)) {
                break;
            }
        }
        int ev = v2ManeuverEvent(rawEv);
        int side = v2ManeuverSide(rawEv);
        ev = refineTurnEventByAngle(ev, ang);
        if (ang == 0 && side != 0) {
            ang = canonicalStepAngle(ev, side);
        }
        return new Step(roadName, ev, num, ang);
    }

    private static void extractStepLanes(byte[] stepBytes, List<Lane> out) {
        ProtoReader sr = new ProtoReader(stepBytes);
        while (sr.hasRemaining()) {
            int tag = sr.readVarint32();
            int f = tag >>> 3, w = tag & 7;
            if (f == 3 && w == 2) {
                ProtoReader lr = new ProtoReader(sr.readBytes());
                int chosenShape = 0;
                int fallbackShape = 0;
                boolean highlighted = false;
                while (lr.hasRemaining()) {
                    int lt = lr.readVarint32();
                    int lf = lt >>> 3, lw = lt & 7;
                    if (lf == 1 && lw == 2) {
                        ProtoReader dr = new ProtoReader(lr.readBytes());
                        int shape = 0;
                        boolean hl = false;
                        while (dr.hasRemaining()) {
                            int dt = dr.readVarint32();
                            int df = dt >>> 3, dw = dt & 7;
                            if (df == 1 && dw == 0) shape = dr.readVarint32();
                            else if (df == 2 && dw == 0) hl = dr.readVarint32() != 0;
                            else if (!dr.skip(dw)) break;
                        }
                        if (fallbackShape == 0) fallbackShape = shape;
                        if (hl) {
                            highlighted = true;
                            chosenShape = shape;
                        }
                    } else if (!lr.skip(lw)) {
                        break;
                    }
                }
                out.add(new Lane(highlighted ? chosenShape : fallbackShape, highlighted));
            } else if (!sr.skip(w)) {
                break;
            }
        }
    }

    private boolean extractStepManeuver(byte[] stepBytes) {
        int rawEv = 0, num = 0, ang = 0;
        boolean hasManeuver = false;
        byte[] img = null;
        ProtoReader sr = new ProtoReader(stepBytes);
        while (sr.hasRemaining()) {
            int tag = sr.readVarint32();
            int f = tag >>> 3, w = tag & 7;
            if (f == 1 && w == 2) {
                hasManeuver = true;
                ProtoReader mr = new ProtoReader(sr.readBytes());
                while (mr.hasRemaining()) {
                    int mt = mr.readVarint32();
                    int mf = mt >>> 3, mw = mt & 7;
                    if (mf == 1 && mw == 0) {
                        rawEv = mr.readVarint32();
                    } else if (mf == 2 && mw == 0) {
                        num = mr.readVarint32();
                    } else if (mf == 3 && mw == 0) {
                        ang = mr.readVarint32();
                    } else if (!mr.skip(mw)) break;
                }
            } else if (f == 5 && w == 2) {
                byte[] b = sr.readBytes();
                if (b.length > 0) img = b;
            } else if (!sr.skip(w)) {
                break;
            }
        }
        boolean changed = false;
        if (hasManeuver) {
            int mappedEv = v2ManeuverEvent(rawEv);
            int mappedSide = v2ManeuverSide(rawEv);
            if (mappedEv != TURN_UNKNOWN) {
                mappedEv = refineTurnEventByAngle(mappedEv, ang);
                changed = mappedEv != turnEvent || mappedSide != turnSide || num != turnNumber;
                turnEvent = mappedEv;
                turnSide = mappedSide;
                turnNumber = num;
                turnAngle = ang;
            }
        }
        if (img != null) {
            iconPng = img;
        } else if (changed) {
            iconPng = null;
        }
        return changed;
    }

    private static String extractStepRoadOrCue(byte[] stepBytes) {
        String roadName = "", cueText = "";
        ProtoReader sr = new ProtoReader(stepBytes);
        while (sr.hasRemaining()) {
            int tag = sr.readVarint32();
            int f = tag >>> 3, w = tag & 7;
            if (f == 2 && w == 2 && roadName.isEmpty()) {
                ProtoReader rr = new ProtoReader(sr.readBytes());
                while (rr.hasRemaining()) {
                    int rt = rr.readVarint32();
                    if ((rt >>> 3) == 1 && (rt & 7) == 2 && roadName.isEmpty()) roadName = rr.readString();
                    else if (!rr.skip(rt & 7)) break;
                }
            } else if (f == 4 && w == 2 && cueText.isEmpty()) {
                ProtoReader cr = new ProtoReader(sr.readBytes());
                while (cr.hasRemaining()) {
                    int ct = cr.readVarint32();
                    if ((ct >>> 3) == 1 && (ct & 7) == 2 && cueText.isEmpty()) cueText = cr.readString();
                    else if (!cr.skip(ct & 7)) break;
                }
            } else if (!sr.skip(w)) {
                break;
            }
        }
        return !roadName.isEmpty() ? roadName : cueText;
    }

    private void decodeNavCurrentPosition(byte[] data) {
        ProtoReader r = new ProtoReader(data);
        while (r.hasRemaining()) {
            int tag = r.readVarint32();
            int f = tag >>> 3, w = tag & 7;
            if (f == 1 && w == 2) {
                ProtoReader sr = new ProtoReader(r.readBytes());
                while (sr.hasRemaining()) {
                    int st = sr.readVarint32();
                    int sf = st >>> 3, sw = st & 7;
                    if (sf == 1 && sw == 2) {
                        decodeStepDistanceMsg(sr.readBytes(), true);
                    } else if (sf == 2 && sw == 0) {
                        secondsToTurn = sr.readVarint32();
                    } else if (!sr.skip(sw)) break;
                }
            } else if (f == 2 && w == 2) {
                ProtoReader dr = new ProtoReader(r.readBytes());
                while (dr.hasRemaining()) {
                    int dt = dr.readVarint32();
                    int df = dt >>> 3, dw = dt & 7;
                    if (df == 1 && dw == 2) {
                        int rem = decodeStepDistanceMsg(dr.readBytes(), false);
                        if (rem >= 0) tripRemainingMeters = rem;
                    } else if (df == 3 && dw == 0) {
                        tripEtaSeconds = dr.readVarint32();
                    } else if (!dr.skip(dw)) break;
                }
            } else if (f == 3 && w == 2) {
                currentRoad = r.readString();
            } else if (!r.skip(w)) {
                return;
            }
        }
    }

    private int decodeStepDistanceMsg(byte[] distBytes, boolean applyToTurn) {
        int meters = -1, unit = 0;
        String disp = "";
        ProtoReader r = new ProtoReader(distBytes);
        while (r.hasRemaining()) {
            int tag = r.readVarint32();
            int f = tag >>> 3, w = tag & 7;
            if (f == 1 && w == 0) meters = r.readVarint32();
            else if (f == 2 && w == 2) disp = r.readString();
            else if (f == 3 && w == 0) unit = r.readVarint32();
            else if (!r.skip(w)) break;
        }
        if (applyToTurn) {
            if (meters >= 0) distanceMeters = meters;
            if (!disp.isEmpty()) distance = disp + unitSuffix(unit);
            else if (meters >= 0) distance = formatDistance(meters, -1, 0);
        }
        return meters;
    }

    private static String unitSuffix(int unit) {
        switch (unit) {
            case 1: return " m";
            case 2: case 3: return " km";
            case 4: case 5: return " mi";
            case 6: return " ft";
            case 7: return " yd";
            default: return "";
        }
    }

    private void decodeDistanceEvent(byte[] data) {
        int meters = -1, secs = -1, e3 = -1, unit = 0;
        ProtoReader r = new ProtoReader(data);
        while (r.hasRemaining()) {
            int tag = r.readVarint32();
            int field = tag >>> 3;
            int wire = tag & 7;
            if (field == 1 && wire == 0) {
                meters = r.readVarint32();
            } else if (field == 2 && wire == 0) {
                secs = r.readVarint32();
            } else if (field == 3 && wire == 0) {
                e3 = r.readVarint32();
            } else if (field == 4 && wire == 0) {
                unit = r.readVarint32();
            } else if (!r.skip(wire)) {
                return;
            }
        }
        String formatted = formatDistance(meters, e3, unit);
        if (!formatted.isEmpty()) distance = formatted;
        int m = toMeters(meters, e3, unit);
        if (m >= 0) distanceMeters = m;
        secondsToTurn = secs >= 0 ? secs : -1;
    }

    static int toMeters(int meters, int e3, int unit) {
        if (meters >= 0) return meters;
        if (e3 >= 0 && unit > 0) {
            switch (unit) {
                case 1: return Math.round(e3 / 1000f);
                case 2: case 3: return e3;
                case 4: case 5: return Math.round(e3 * 1.60934f);
                case 6: return Math.round(e3 / 1000f * 0.3048f);
                case 7: return Math.round(e3 / 1000f * 0.9144f);
                default: break;
            }
        }
        return -1;
    }

    static String formatDistance(int meters, int e3, int unit) {
        if (e3 > 0 && unit > 0) {
            switch (unit) {
                case 1: return Math.round(e3 / 1000.0) + " m";
                case 2: case 3: return roundedDistance(e3, "km");
                case 4: case 5: return roundedDistance(e3, "mi");
                case 6: return Math.round(e3 / 1000.0) + " ft";
                case 7: return Math.round(e3 / 1000.0) + " yd";
                default: break;
            }
        }
        if (meters >= 0) {
            if (meters >= 10_000) return Math.round(meters / 1000.0) + " km";
            if (meters >= 1000) return String.format(Locale.US, "%.1f km", meters / 1000.0);
            return meters + " m";
        }
        return "";
    }

    /** Google's style: one decimal under 10, whole numbers above (km/mi come as E1 or whole units). */
    private static String roundedDistance(int e3, String unit) {
        double v = e3 / 1000.0;
        return v < 10 ? String.format(Locale.US, "%.1f %s", v, unit) : Math.round(v) + " " + unit;
    }

    /** Minimal bounds-checked protobuf wire reader. */
    private static final class ProtoReader {
        private final byte[] buf;
        private int pos;

        ProtoReader(byte[] buf) {
            this.buf = buf;
        }

        boolean hasRemaining() {
            return pos < buf.length;
        }

        int readVarint32() {
            return (int) readVarint64();
        }

        long readVarint64() {
            long result = 0;
            for (int shift = 0; shift < 64; shift += 7) {
                if (pos >= buf.length) throw new IllegalArgumentException("truncated varint");
                byte b = buf[pos++];
                result |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) return result;
            }
            throw new IllegalArgumentException("malformed varint");
        }

        byte[] readBytes() {
            int len = readVarint32();
            if (len < 0 || pos + len > buf.length) throw new IllegalArgumentException("bad length");
            byte[] out = Arrays.copyOfRange(buf, pos, pos + len);
            pos += len;
            return out;
        }

        String readString() {
            int len = readVarint32();
            if (len < 0 || pos + len > buf.length) throw new IllegalArgumentException("bad string length");
            String s = new String(buf, pos, len, StandardCharsets.UTF_8);
            pos += len;
            return s;
        }

        boolean skip(int wire) {
            switch (wire) {
                case 0: readVarint64(); return true;
                case 1: if (pos + 8 > buf.length) return false; pos += 8; return true;
                case 2:
                    int len = readVarint32();
                    if (len < 0 || pos + len > buf.length) return false;
                    pos += len;
                    return true;
                case 5: if (pos + 4 > buf.length) return false; pos += 4; return true;
                default: return false;
            }
        }
    }
}
