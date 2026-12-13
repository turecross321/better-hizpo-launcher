package dev.hizpo.launcher;

import com.google.gson.Gson;
import java.io.Reader;
import java.util.ArrayList;
import java.util.List;

/** An independent routing engine's geometry and turn instructions, projected to local metres. */
final class RouteReplay {
    static final class Step {
        int index, exit;
        String type, street;
        float distance_m;
    }
    static final class CorpusRoute {
        int version;
        String name, source;
        double[][] polyline;
        Step[] steps;
        float length_m;
    }
    final CorpusRoute data;
    final double originXm, originYm, cosLat;
    final RouteSim sim;

    static RouteReplay read(Reader reader, long seed) {
        CorpusRoute route = new Gson().fromJson(reader, CorpusRoute.class);
        if (route == null || route.version != 1 || route.polyline == null || route.polyline.length < 2 || route.steps == null)
            throw new IllegalArgumentException("Invalid route corpus file");
        return new RouteReplay(route, seed);
    }
    private RouteReplay(CorpusRoute route, long seed) {
        data = route;
        originXm = MvtDecoder.lonToXm(route.polyline[0][1]);
        originYm = MvtDecoder.latToYm(route.polyline[0][0]);
        cosLat = Math.cos(Math.toRadians(route.polyline[0][0]));
        float[] xy = new float[route.polyline.length * 2];
        float[] at = new float[route.polyline.length];
        for (int i = 0; i < route.polyline.length; i++) {
            if (route.polyline[i] == null || route.polyline[i].length != 2 || Math.abs(route.polyline[i][0]) > 85 || Math.abs(route.polyline[i][1]) > 180)
                throw new IllegalArgumentException("Invalid route coordinate");
            xy[2*i] = (float)((MvtDecoder.lonToXm(route.polyline[i][1]) - originXm) * cosLat);
            xy[2*i+1] = (float)((MvtDecoder.latToYm(route.polyline[i][0]) - originYm) * cosLat);
            if (i > 0) at[i] = at[i-1] + (float)Math.hypot(xy[2*i]-xy[2*i-2],xy[2*i+1]-xy[2*i-1]);
        }
        List<RouteSim.Maneuver> maneuvers = new ArrayList<>();
        int previous = -1;
        for (Step step : route.steps) {
            if (step == null || step.index < previous || step.index < 0 || step.index >= at.length || step.type == null)
                throw new IllegalArgumentException("Invalid route step");
            previous = step.index;
            int event = event(step.type);
            if (event == NavFeed.TURN_DEPART || event == NavFeed.TURN_NAME_CHANGE || event == NavFeed.TURN_STRAIGHT) continue;
            int side = step.type.contains("left") ? NavFeed.SIDE_LEFT : step.type.contains("right") ? NavFeed.SIDE_RIGHT : 0;
            maneuvers.add(new RouteSim.Maneuver(at[step.index], event, side, step.exit, step.street == null ? "" : step.street));
        }
        sim = new RouteSim(xy, maneuvers, seed, route.name).planSpeeds(13.9f, 8f);
    }
    private static int event(String type) {
        if (type.startsWith("roundabout")) return NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT;
        if (type.startsWith("u-turn") || type.startsWith("uturn")) return NavFeed.TURN_U_TURN;
        if (type.startsWith("fork")) return NavFeed.TURN_FORK;
        if (type.startsWith("on-ramp") || type.startsWith("ramp")) return NavFeed.TURN_ON_RAMP;
        if (type.startsWith("off-ramp")) return NavFeed.TURN_OFF_RAMP;
        if (type.startsWith("merge")) return NavFeed.TURN_MERGE;
        if (type.contains("slight")) return NavFeed.TURN_SLIGHT_TURN;
        if (type.contains("sharp")) return NavFeed.TURN_SHARP_TURN;
        if (type.endsWith("straight")) return NavFeed.TURN_STRAIGHT;
        if (type.startsWith("turn")) return NavFeed.TURN_TURN;
        if (type.equals("destination")) return NavFeed.TURN_DESTINATION;
        if (type.equals("depart")) return NavFeed.TURN_DEPART;
        if (type.equals("name-change")) return NavFeed.TURN_NAME_CHANGE;
        return NavFeed.TURN_STRAIGHT;
    }
}
