package dev.hizpo.launcher;

/**
 * What the next-maneuver card shows, worked out from Android Auto's next-turn event (event, side, exit number): the
 * kind of picture, which way it points, where a roundabout's exit lies, and a short sentence. Pure, so it is
 * tested without a screen; {@link NavCardView} draws it.
 */
final class Maneuver {
    enum Kind { STRAIGHT, TURN, SLIGHT, SHARP, UTURN, FORK, OFF_RAMP, ON_RAMP, MERGE, ROUNDABOUT, DESTINATION, FERRY }

    final Kind kind;
    /** -1 left, +1 right, 0 none. */
    final int dir;
    /** Roundabout: the exit number (0 unknown), and where that exit leaves the ring, degrees clockwise from straight on. */
    final int exitNumber;
    final float exitAngleDeg;
    /** Roundabout: true when traffic goes anticlockwise round it (drive on the right). */
    final boolean anticlockwise;
    final String caption;

    private Maneuver(Kind kind, int dir, int exitNumber, float exitAngleDeg, boolean anticlockwise, String caption) {
        this.kind = kind;
        this.dir = dir;
        this.exitNumber = exitNumber;
        this.exitAngleDeg = exitAngleDeg;
        this.anticlockwise = anticlockwise;
        this.caption = caption;
    }

    static Maneuver of(NavFeed.NavInfo n) {
        int ev = NavFeed.refineTurnEventByAngle(n.turnEvent, n.turnAngle);
        Maneuver m = of(ev, n.turnSide, n.turnNumber, RoadGraph.rightHandTraffic);
        if (m.kind == Kind.ROUNDABOUT && n.turnNumber <= 0 && n.turnAngle != 0) {
            return new Maneuver(m.kind, m.dir, m.exitNumber, NavFeed.signedTurnAngle(n.turnAngle), m.anticlockwise, m.caption);
        }
        return m;
    }

    /**
     * @param rightHandTraffic what the map says about the country; the maneuver's own side wins for roundabouts, since
     *                         Android Auto names the side traffic goes round there
     */
    static Maneuver of(int event, int side, int number, boolean rightHandTraffic) {
        int dir = side == NavFeed.SIDE_LEFT ? -1 : side == NavFeed.SIDE_RIGHT ? 1 : 0;
        String sideWord = dir < 0 ? "left" : dir > 0 ? "right" : "";
        switch (event) {
            case NavFeed.TURN_TURN:
                return new Maneuver(Kind.TURN, dir, 0, 0f, false, dir == 0 ? "Turn" : "Turn " + sideWord);
            case NavFeed.TURN_SLIGHT_TURN:
                return new Maneuver(Kind.SLIGHT, dir, 0, 0f, false, dir == 0 ? "Bear off" : "Slight " + sideWord);
            case NavFeed.TURN_SHARP_TURN:
                return new Maneuver(Kind.SHARP, dir, 0, 0f, false, dir == 0 ? "Sharp turn" : "Sharp " + sideWord);
            case NavFeed.TURN_U_TURN:
                // a u-turn without a side is made on the side traffic keeps to the other way: left when driving on the right
                int ud = dir != 0 ? dir : rightHandTraffic ? -1 : 1;
                return new Maneuver(Kind.UTURN, ud, 0, 0f, false, "Make a U-turn");
            case NavFeed.TURN_FORK:
                return new Maneuver(Kind.FORK, dir, 0, 0f, false, dir == 0 ? "Take the fork" : "Keep " + sideWord + " at the fork");
            case NavFeed.TURN_OFF_RAMP:
                return new Maneuver(Kind.OFF_RAMP, dir, 0, 0f, false, dir == 0 ? "Take the exit" : "Take the exit on the " + sideWord);
            case NavFeed.TURN_ON_RAMP:
                return new Maneuver(Kind.ON_RAMP, dir, 0, 0f, false, dir == 0 ? "Take the ramp" : "Take the ramp on the " + sideWord);
            case NavFeed.TURN_MERGE:
                return new Maneuver(Kind.MERGE, dir, 0, 0f, false, dir == 0 ? "Merge" : "Merge " + sideWord);
            case NavFeed.TURN_ROUNDABOUT_ENTER:
            case NavFeed.TURN_ROUNDABOUT_EXIT:
            case NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT: {
                boolean ccw = side == NavFeed.SIDE_RIGHT ? true : side == NavFeed.SIDE_LEFT ? false : rightHandTraffic;
                float angle = number > 0 ? exitAngle(number, ccw) : 0f;
                String cap = number > 0 ? "Roundabout, " + ordinal(number) + " exit" : "Roundabout";
                if (event == NavFeed.TURN_ROUNDABOUT_EXIT) cap = "Leave the roundabout";
                return new Maneuver(Kind.ROUNDABOUT, ccw ? 1 : -1, number, angle, ccw, cap);
            }
            case NavFeed.TURN_DESTINATION:
                return new Maneuver(Kind.DESTINATION, dir, 0, 0f, false, "Arrive at destination");
            case NavFeed.TURN_FERRY_BOAT:
            case NavFeed.TURN_FERRY_TRAIN:
                return new Maneuver(Kind.FERRY, 0, 0, 0f, false, "Take the ferry");
            case NavFeed.TURN_STRAIGHT:
                return new Maneuver(Kind.STRAIGHT, 0, 0, 0f, false, "Continue straight");
            case NavFeed.TURN_DEPART:
                return new Maneuver(Kind.STRAIGHT, 0, 0, 0f, false, "Start driving");
            case NavFeed.TURN_NAME_CHANGE:
                return new Maneuver(Kind.STRAIGHT, 0, 0, 0f, false, "Continue");
            default:
                return new Maneuver(Kind.STRAIGHT, dir, 0, 0f, false, "");
        }
    }

    /**
     * Where the n:th exit leaves the ring as seen from the entry: with four arms the first is a right turn (+90), the
     * second straight on (0), the third a left turn (-90), the fourth back where it came from (180). Going round the
     * other way (drive on the left) it mirrors. Past four exits the arms are taken to be closer together.
     */
    static float exitAngle(int n, boolean anticlockwise) {
        float step = n <= 4 ? 90f : 360f / (n + 1);
        float a = 180f - (anticlockwise ? 1f : -1f) * step * n; // heading of the exit, clockwise from straight on (entry is at 180)
        a = ((a + 540f) % 360f) - 180f;                         // -180..180
        return a;
    }

    static String ordinal(int n) {
        if (n % 100 >= 11 && n % 100 <= 13) return n + "th";
        switch (n % 10) {
            case 1: return n + "st";
            case 2: return n + "nd";
            case 3: return n + "rd";
            default: return n + "th";
        }
    }

    /** Splits "1.2 km" or "140 m" into the number ("1.2") and the unit ("km"); the unit is empty if there is none. */
    static String[] splitDistance(String s) {
        if (s == null) return new String[]{"", ""};
        s = s.trim();
        int i = 0;
        while (i < s.length() && (Character.isDigit(s.charAt(i)) || s.charAt(i) == '.' || s.charAt(i) == ',')) i++;
        return new String[]{s.substring(0, i), s.substring(i).trim()};
    }
}
