package dev.hizpo.launcher;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeNotNull;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.Test;

public class RouteCorpusTest {
    private static File[] routes() {
        File[] files = new File("src/test/resources/routes").listFiles((dir, name) -> name.endsWith(".json"));
        assertNotNull(files); Arrays.sort(files); return files;
    }
    private static RouteReplay read(File f) throws Exception { return read(f, 1); }
    private static RouteReplay read(File f, long seed) throws Exception {
        try (Reader r = Files.newBufferedReader(f.toPath(), StandardCharsets.UTF_8)) { return RouteReplay.read(r, seed); }
    }
    @Test public void corpusLoadsAndReplays() throws Exception {
        assertTrue(routes().length >= 20);
        for (File f : routes()) {
            RouteReplay r = read(f);
            assertTrue(f.toString(), r.sim.lengthM > 10);
            assertTrue(f.toString(), r.sim.duration() > 0);
            RouteSim.Fix fix = r.sim.fixAt(r.sim.distanceAt(1), r.sim.speedAt(1));
            assertTrue(f.toString(), Double.isFinite(fix.x) && Double.isFinite(fix.y));
        }
    }
    @Test public void straightInstructionsAreNotTurnManeuvers() {
        String json = "{\"version\":1,\"polyline\":[[60,24],[60.001,24]],\"steps\":[{\"index\":0,\"type\":\"turn-straight\"}]}";
        RouteReplay replay = RouteReplay.read(new StringReader(json), 1);
        assertTrue(replay.sim.maneuvers.isEmpty());
    }
    @Test public void rejectsInvalidStepIndex() {
        String json = "{\"version\":1,\"polyline\":[[60,24],[60.001,24]],\"steps\":[{\"index\":2,\"type\":\"turn-left\"}]}";
        assertThrows(IllegalArgumentException.class, () -> RouteReplay.read(new StringReader(json), 1));
    }
    @Test public void benchmarkRealRoutes() throws Exception {
        String dir = System.getenv("MVT_DIR"); assumeNotNull(dir);
        Arrays.fill(GATE_STATS, 0L);
        int[] totals = new int[5], showns = new int[5], wrongs = new int[5], missings = new int[5], toggless = new int[5];
        long[][] screenTotals = new long[5][4];
        long[][] guardTotals = new long[5][4];
        long[][] sweepTotals = new long[5][5];
        long[] routeSamples = new long[5], routeWrongs = new long[5];
        Map<String,Integer> reasons = new TreeMap<>();
        for (File f : routes()) {
            String only = System.getenv("BENCH_ROUTE");
            if (only != null && !f.getName().equals(only)) continue;
            RouteReplay r = read(f); List<RoadGraph.Line> lines = new ArrayList<>();
            File[] tiles = new File(dir).listFiles((d,n) -> n.matches("14_\\d+_\\d+\\.pbf"));
            assertNotNull(tiles);
            for (File tile : tiles) {
                String[] parts = tile.getName().replace(".pbf", "").split("_");
                MvtDecoder.DecodedTile t = MvtDecoder.decode(Files.readAllBytes(tile.toPath()), 14, Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
                double ox = (t.centerXm-r.originXm)*r.cosLat, oy = (t.centerYm-r.originYm)*r.cosLat;
                for (MvtDecoder.RoadWay road : t.roads) {
                    float[] p = new float[road.xy.length];
                    for (int i=0;i<p.length;i+=2) { p[i]=(float)(road.xy[i]*r.cosLat+ox); p[i+1]=(float)(road.xy[i+1]*r.cosLat+oy); }
                    lines.add(new RoadGraph.Line(p, road.roadClass, road.oneway, road.ramp, road.bridge, road.tunnel, road.name, road.ref, road.layer));
                }
            }
            RoadGraph graph = RoadGraph.build(lines);
            for (int seed = 1; seed <= 5; seed++) {
            String onlySeed = System.getenv("BENCH_SEED");
            if (onlySeed != null && Integer.parseInt(onlySeed) != seed) continue;
            r = read(f, seed);
            NavMatcher matcher = new NavMatcher();
            int missing = 0;
            NavMatcher.DEBUG = System.getenv("BENCH_DEBUG") != null;
            List<float[]> junctions = routeJunctions(graph, r.sim.route);
            long[] guard = new long[4]; // expected junctions, guarded junctions, guards, violations
            int n=0, yes=0, bad=0, flips=0; boolean was=false;
            Map<RouteSim.Maneuver, int[]> perTurn = new LinkedHashMap<>();
            for (int second=0; second<r.sim.duration(); second++) {
                float d=r.sim.distanceAt(second), speed=r.sim.speedAt(d); RouteSim.Fix fix=r.sim.fixAt(d,speed);
                RouteSim.Maneuver m=r.sim.next(d);
                if (m == null || m.atM-d > 150 || m.atM-d < 0 || !isChoice(m.event)) { was=false; continue; }
                boolean covered = true;
                float[] sample = new float[2];
                float end = Math.min(r.sim.lengthM, m.atM + 10f);
                int tileSamples = Math.max(1, (int)Math.ceil((end - d) / 50f));
                for (int j = 0; j <= tileSamples; j++) {
                    float a = d + (end - d) * j / tileSamples;
                    RoadGraph.pointAt(r.sim.route, a, sample);
                    double lat = MvtDecoder.ymToLat(r.originYm + sample[1] / r.cosLat);
                    double lon = MvtDecoder.xmToLon(r.originXm + sample[0] / r.cosLat);
                    File needed = new File(dir, "14_" + MvtDecoder.lonToTileX(lon, 14) + "_" + MvtDecoder.latToTileY(lat, 14) + ".pbf");
                    if (!needed.exists()) { covered = false; break; }
                }
                if (!covered) { missing++; was=false; continue; }
                int meters=Math.max(0,Math.round((m.atM-d)/10f)*10);
                NavMatcher.Input in=new NavMatcher.Input(); in.graph=graph; in.originXm=r.originXm; in.originYm=r.originYm; in.cosLat=r.cosLat;
                in.carXm=r.originXm+fix.x/r.cosLat; in.carYm=r.originYm+fix.y/r.cosLat; in.headingDeg=fix.bearing;
                in.accuracyM=fix.accuracy; in.speedMps=fix.speed; in.nowMs=100000L+second*1000L; in.fixMs=in.headingMs=in.navMs=in.nowMs-100;
                in.nav=new NavFeed.NavInfo(true,m.road,meters+" m",meters,m.side,m.event,m.number,0,null);
                NavMatcher.GuidanceWall w=matcher.match(in); n++;
                NavMatcher.NavRoute nr = matcher.route(in, w);
                if (nr != null) {
                    float[] rpt = new float[2];
                    for (float sAlong = nr.carAlongM; sAlong <= nr.totalLengthM; sAlong += 2.0f) {
                        RoadGraph.pointAt(nr.xy, sAlong, rpt);
                        routeSamples[seed - 1]++;
                        if (distance(rpt[0], rpt[1], r.sim.route) > 6.5) {
                            routeWrongs[seed - 1]++;
                            System.out.printf(Locale.US, "ROUTE HIGHLIGHT WRONG seed=%d %s d=%.1f s=%.1f off=%.1fm%n",
                                    seed, f.getName(), d, sAlong, distance(rpt[0], rpt[1], r.sim.route));
                            break;
                        }
                    }
                }
                List<float[]> guards = w == null ? Collections.emptyList() : matcher.guards(in, w);
                float[] window = clip(r.sim.route, d - 30f, m.atM + 60f);
                for (float[] g : guards) {
                    guard[2]++;
                    for (int j=0;j<=10;j++) {
                        float t=j/10f;
                        if (distance(g[0]+t*(g[2]-g[0]),g[1]+t*(g[3]-g[1]),window)<4) {
                            guard[3]++;
                            System.out.printf(Locale.US,"GUARD WRONG seed=%d %s d=%.1f%n",seed,f.getName(),d);
                            break;
                        }
                    }
                }
                for (float[] j : junctions) {
                    if (j[2] < d || j[2] > d+150f) continue;
                    guard[0]++;
                    for (float[] g : guards) if (g.length>=6 && Math.hypot(g[4]-j[0],g[5]-j[1])<3f) { guard[1]++; break; }
                }
                int[] turnCounts = perTurn.computeIfAbsent(m, key -> new int[3]);
                turnCounts[0]++;
                if ((w != null) != was) flips++; was=w!=null;
                if (w == null) { reasons.merge(matcher.reason == null ? "unknown" : matcher.reason,1,Integer::sum); continue; }
                yes++; turnCounts[1]++;
                if (System.getenv("BENCH_DEBUG") != null && second % 10 == 0) {
                    System.out.printf(Locale.US, "DEBUG t=%d d=%.1f target=%.1f wall=%s xy=%s%n", second,d,m.atM,w.what,Arrays.toString(w.xy));
                }
                for (int i=0;i+1<w.xy.length;i+=2) if (distance(w.xy[i],w.xy[i+1],r.sim.route)>8) { bad++; turnCounts[2]++; System.out.printf(Locale.US, "WRONG seed=%d %s maneuver %.0fm before %s at %.0fm, wall %s, point %.1fm off route%n", seed, f.getName(), m.atM-d, m.road, m.atM, w.what, distance(w.xy[i],w.xy[i+1],r.sim.route)); if (NavMatcher.DEBUG) System.out.println("MATCHER " + matcher.debugInfo); break; }
            }
            for (Map.Entry<RouteSim.Maneuver, int[]> entry : perTurn.entrySet()) {
                RouteSim.Maneuver turn = entry.getKey(); int[] counts = entry.getValue();
                System.out.printf(Locale.US, "MANEUVER %s %.0fm %s coverage %d/%d (%.1f%%), wrong %d%n",
                        f.getName(), turn.atM, turn.road, counts[1], counts[0], 100.0 * counts[1] / counts[0], counts[2]);
            }
            int idx=seed-1; totals[idx]+=n; showns[idx]+=yes; wrongs[idx]+=bad; toggless[idx]+=flips; missings[idx]+=missing;
            for (int j=0;j<guard.length;j++) guardTotals[idx][j] += guard[j];
            System.out.printf(Locale.US,"GUARD seed=%d %s junctions %d/%d (%.1f%%), guards %d, violations %d%n",seed,f.getName(),guard[1],guard[0],guard[0]==0?0:100.0*guard[1]/guard[0],guard[2],guard[3]);
            long[] sweep = guardSweep(read(f, seed), graph, dir);
            for (int j=0;j<sweepTotals[idx].length;j++) sweepTotals[idx][j] += sweep[j];
            System.out.printf(Locale.US,"SWEEP seed=%d %s straight junctions %d/%d (%.1f%%), guards %d, violations %d, mouth-too-small %d%n",seed,f.getName(),sweep[1],sweep[0],sweep[0]==0?100:100.0*sweep[1]/sweep[0],sweep[2],sweep[3],sweep[4]);
            long[] screen = onScreen(read(f, seed), graph);
            for (int j=0;j<screenTotals[idx].length;j++) screenTotals[idx][j] += screen[j];
            System.out.printf(Locale.US,"TRACK seed=%d %s max truth error %.1fm, step ratio %.2f%n",seed,f.getName(),screen[4]/1000.0,screen[5]/1000.0);
            System.out.printf(Locale.US, "SCREEN seed=%d %s visible %d/%d (%.1f%%), matcher %d, wrong %d%n", seed, f.getName(), screen[1], screen[0], screen[0]==0?0:100.0*screen[1]/screen[0], screen[2], screen[3]);
            System.out.printf(Locale.US,"ROUTE seed=%d %s coverage %d/%d (%.1f%%), wrong %d, toggles %d%n",seed,f.getName(),yes,n,n==0?0:100.0*yes/n,bad,flips);
            }
        }
        int worstWrong=0; double worstCoverage=100, worstScreen=100, worstGuards=100, worstSweep=100;
        for (int i=0;i<5;i++) {
            if (totals[i]==0) continue;
            double coverage=100.0*showns[i]/totals[i]; worstCoverage=Math.min(worstCoverage,coverage); worstWrong=Math.max(worstWrong,wrongs[i]);
            System.out.printf(Locale.US,"TOTAL seed=%d coverage %d/%d (%.1f%%), wrong %d, toggles %d, missing %d%n",i+1,showns[i],totals[i],coverage,wrongs[i],toggless[i],missings[i]);
            long[] st=sweepTotals[i];
            if (st[0] > 0) worstSweep=Math.min(worstSweep,100.0*st[1]/st[0]);
            System.out.printf(Locale.US,"SWEEP TOTAL seed=%d straight junctions %d/%d (%.1f%%), guards %d, violations %d%n",i+1,st[1],st[0],st[0]==0?100:100.0*st[1]/st[0],st[2],st[3]);
            if (st[3]>0) worstWrong=Math.max(worstWrong,(int)st[3]);
            long[] gt=guardTotals[i];
            if (gt[0] > 0) worstGuards=Math.min(worstGuards,100.0*gt[1]/gt[0]);
            System.out.printf(Locale.US,"GUARD TOTAL seed=%d junctions %d/%d (%.1f%%), guards %d, violations %d%n",i+1,gt[1],gt[0],gt[0]==0?0:100.0*gt[1]/gt[0],gt[2],gt[3]);
            if (gt[3]>0) worstWrong=Math.max(worstWrong,(int)gt[3]);
            long[] sc=screenTotals[i];
            if (sc[0] > 0) worstScreen=Math.min(worstScreen,100.0*sc[1]/sc[0]);
            System.out.printf(Locale.US,"SCREEN TOTAL seed=%d visible %d/%d (%.1f%%), matcher %d, wrong %d%n",i+1,sc[1],sc[0],sc[0]==0?0:100.0*sc[1]/sc[0],sc[2],sc[3]);
            if (sc[3]>0) worstWrong=Math.max(worstWrong,(int)sc[3]);
            System.out.printf(Locale.US,"ROUTE HIGHLIGHT TOTAL seed=%d samples %d, wrong %d%n",i+1,routeSamples[i],routeWrongs[i]);
            if (routeWrongs[i]>0) worstWrong=Math.max(worstWrong,(int)routeWrongs[i]);
        }
        System.out.printf(Locale.US,"GATE hidden-with-wall: track uncertain %d, off path %d, warm-up/grace %d%n",GATE_STATS[0],GATE_STATS[1],GATE_STATS[2]);
        System.out.printf(Locale.US,"WORST matcher %.1f%%, screen %.1f%%, junction guards %.1f%%, straight-junction sweep %.1f%%, wrong %d%n",worstCoverage,worstScreen,worstGuards,worstSweep,worstWrong);
        reasons.entrySet().stream().sorted((a,b)->Integer.compare(b.getValue(),a.getValue())).limit(15).forEach(e -> System.out.println("REFUSAL "+e.getValue()+" "+e.getKey()));
        assertEquals("Misleading walls in real route corpus (worst seed)",0,worstWrong);
    }
    /** Candidate graph intersections projected onto the truth route; service roads and roundabouts are included. */
    private static List<float[]> routeJunctions(RoadGraph graph, float[] route) {
        List<float[]> out=new ArrayList<>();
        float minX=Float.MAX_VALUE,minY=Float.MAX_VALUE,maxX=-Float.MAX_VALUE,maxY=-Float.MAX_VALUE;
        for(int i=0;i+1<route.length;i+=2) { minX=Math.min(minX,route[i]); maxX=Math.max(maxX,route[i]); minY=Math.min(minY,route[i+1]); maxY=Math.max(maxY,route[i+1]); }
        for(RoadGraph.Node node:graph.nodes) {
            if(node.out.size()<3 || node.x<minX-4 || node.x>maxX+4 || node.y<minY-4 || node.y>maxY+4) continue;
            double best=4, along=0, bestAlong=0;
            for(int i=0;i+3<route.length;i+=2) {
                double dx=route[i+2]-route[i],dy=route[i+3]-route[i+1],len=Math.hypot(dx,dy);
                if(len<.01) continue;
                double t=Math.max(0,Math.min(1,((node.x-route[i])*dx+(node.y-route[i+1])*dy)/(len*len)));
                double dist=Math.hypot(node.x-route[i]-t*dx,node.y-route[i+1]-t*dy);
                if(dist<best) { best=dist; bestAlong=along+t*len; }
                along+=len;
            }
            if(best<4) out.add(new float[]{node.x,node.y,(float)bestAlong});
        }
        return out;
    }
    /**
     * Every second along the route, with the phone's next maneuver (any distance): the guards the matcher offers against the
     * junctions the route passes straight through, from 12 m to min(150 m, maneuver - 30 m) ahead. Counted: such junctions
     * with a real side road (not service, not roundabout), those with an anchored guard, guards, guards touching the route.
     */
    private static long[] guardSweep(RouteReplay r, RoadGraph graph, String dir) {
        long[] res = new long[5];
        NavMatcher matcher = new NavMatcher();
        List<float[]> junctions = routeJunctions(graph, r.sim.route);
        List<float[]> real = new ArrayList<>();
        for (float[] j : junctions) {
            RoadGraph.Node node = null;
            for (RoadGraph.Node nd : graph.nodes) if (Math.hypot(nd.x-j[0], nd.y-j[1]) < .01) { node = nd; break; }
            if (node == null) continue;
            boolean side = false, ring = false;
            for (RoadGraph.Edge e : node.out) if (e.roundabout) ring = true;
            if (ring) continue;
            for (RoadGraph.Edge e : node.out) {
                if (e.roundabout || e.roadClass == MvtDecoder.CLS_SERVICE || e.lengthM < 8f) continue;
                float[] p = new float[2]; RoadGraph.pointAt(e.xy, 8f, p);
                if (distance(p[0], p[1], r.sim.route) > 6f) side = true;
            }
            if (side) { real.add(j); if (System.getenv("BENCH_DEBUG") != null) { StringBuilder sb = new StringBuilder(); for (RoadGraph.Edge e : node.out) sb.append(String.format(Locale.US," [cls%d b%.0f len%.0f ra%b]", e.roadClass, e.startBearingDeg, e.lengthM, e.roundabout)); System.out.printf(Locale.US,"JDEF %.0f%s%n", j[2], sb); } }
        }
        for (int second = 0; second < r.sim.duration(); second++) {
            float d = r.sim.distanceAt(second), speed = r.sim.speedAt(d); RouteSim.Fix fix = r.sim.fixAt(d, speed);
            RouteSim.Maneuver m = r.sim.next(d);
            if (m == null || m.atM - d < 0) continue;
            boolean covered = true; float[] sample = new float[2];
            for (float a = d; a <= Math.min(r.sim.lengthM, d + 150f) && covered; a += 50f) {
                RoadGraph.pointAt(r.sim.route, a, sample);
                double lat = MvtDecoder.ymToLat(r.originYm + sample[1] / r.cosLat), lon = MvtDecoder.xmToLon(r.originXm + sample[0] / r.cosLat);
                if (!new File(dir, "14_" + MvtDecoder.lonToTileX(lon, 14) + "_" + MvtDecoder.latToTileY(lat, 14) + ".pbf").exists()) covered = false;
            }
            if (!covered) continue;
            int meters = Math.max(0, Math.round((m.atM - d) / 10f) * 10);
            NavMatcher.Input in = new NavMatcher.Input(); in.graph = graph; in.originXm = r.originXm; in.originYm = r.originYm; in.cosLat = r.cosLat;
            in.carXm = r.originXm + fix.x / r.cosLat; in.carYm = r.originYm + fix.y / r.cosLat; in.headingDeg = fix.bearing;
            in.accuracyM = fix.accuracy; in.speedMps = fix.speed; in.nowMs = 100000L + second * 1000L; in.fixMs = in.headingMs = in.navMs = in.nowMs - 100;
            in.nav = new NavFeed.NavInfo(true, m.road, meters + " m", meters, m.side, m.event, m.number, 0, null);
            NavMatcher.GuidanceWall w = isChoice(m.event) ? matcher.match(in) : null;
            List<float[]> guards = matcher.guards(in, w);
            float[] window = clip(r.sim.route, d - 30f, m.atM + 60f);
            for (float[] g : guards) {
                res[2]++;
                for (int j = 0; j <= 10; j++) {
                    float t = j / 10f;
                    if (distance(g[0] + t * (g[2] - g[0]), g[1] + t * (g[3] - g[1]), window) < 4) { res[3]++; System.out.printf(Locale.US,"SWEEP WRONG d=%.1f guard=%s next=%.0f ev=%d car=%.1f,%.1f %s%n", d, Arrays.toString(g), m.atM, m.event, fix.x, fix.y, nearest(r.sim.route, g[0] + t * (g[2] - g[0]), g[1] + t * (g[3] - g[1]))); break; }
                }
            }
            float hi = Math.min(d + 150f, m.atM - 30f);
            for (float[] j : real) {
                if (j[2] < d + 16.5f || j[2] > hi) continue;
                res[0]++;
                boolean hit = false;
                for (float[] g : guards) if (g.length >= 6 && Math.hypot(g[4]-j[0], g[5]-j[1]) < 3f) { hit = true; break; }
                if (hit) res[1]++;
                else if (System.getenv("BENCH_DEBUG") != null) System.out.printf(Locale.US,"SWEEPMISS d=%.0f junction at %.0f (maneuver %.0f) guards=%d reason=%s%n", d, j[2], m.atM, guards.size(), matcher.blockReason.replaceAll("@.*", ""));
            }
        }
        return res;
    }
    /** Ten-Hz model of CarTrack and WallGate, with one-Hz location and matching updates. */
    private static long[] onScreen(RouteReplay replay, RoadGraph graph) {
        CarTrack track = new CarTrack(); track.setGraph(graph, replay.originXm, replay.originYm, replay.cosLat);
        WallGate gate = new WallGate(); NavMatcher matcher = new NavMatcher();
        NavMatcher.GuidanceWall wall = null; RouteSim.Fix fix = null; long fixMs = 0;
        long[] result = new long[6];
        double previousX=Double.NaN, previousY=Double.NaN;
        float[] truth=new float[2];
        for (int k=0; k<(int)(replay.sim.duration()*10); k++) {
            float time=k/10f, d=replay.sim.distanceAt(time), speed=replay.sim.speedAt(d);
            long now=100000L+k*100L; RouteSim.Maneuver maneuver=replay.sim.next(d);
            boolean eligible=maneuver!=null && maneuver.atM-d>=0 && maneuver.atM-d<=150 && isChoice(maneuver.event);
            if(k%10==0) {
                fix=replay.sim.fixAt(d,speed); fixMs=now-100;
                track.onFix(replay.originXm+fix.x/replay.cosLat,replay.originYm+fix.y/replay.cosLat,fix.bearing,
                        !Float.isNaN(fix.bearing),fix.accuracy,fix.speed,fixMs);
                int side=eligible ? (maneuver.side==NavFeed.SIDE_LEFT?-1:maneuver.side==NavFeed.SIDE_RIGHT?1:0) : 0;
                track.setIntent(side,eligible ? Math.max(0f,maneuver.atM-d) : 0f);
            }
            if (k % 5 == 0 || k % 5 == 2) {
                if (eligible && fix != null) {
                    float fixDistance = replay.sim.distanceAt((k - k % 10) / 10f);
                    int meters=Math.max(0,Math.round((maneuver.atM-fixDistance)/10f)*10);
                    NavMatcher.Input in=new NavMatcher.Input(); in.graph=graph; in.originXm=replay.originXm; in.originYm=replay.originYm; in.cosLat=replay.cosLat;
                    in.carXm=replay.originXm+fix.x/replay.cosLat; in.carYm=replay.originYm+fix.y/replay.cosLat;
                    in.headingDeg=fix.bearing; in.accuracyM=fix.accuracy; in.speedMps=fix.speed;
                    in.nowMs=now; in.fixMs=in.headingMs=in.navMs=fixMs;
                    in.nav=new NavFeed.NavInfo(true,maneuver.road,meters+" m",meters,maneuver.side,maneuver.event,maneuver.number,0,null);
                    wall=matcher.match(in);
                } else wall=null;
            }
            track.step(now,.1f,speed);
            if (track.hasPosition()) {
                RoadGraph.pointAt(replay.sim.route,d,truth);
                double ex=(track.xm()-replay.originXm)*replay.cosLat-truth[0], ey=(track.ym()-replay.originYm)*replay.cosLat-truth[1];
                result[4]=Math.max(result[4],Math.round(1000*Math.hypot(ex,ey)));
                if (!Double.isNaN(previousX) && speed>=2f) {
                    double ratio=Math.hypot((track.xm()-previousX)*replay.cosLat,(track.ym()-previousY)*replay.cosLat)/(speed*.1);
                    result[5]=Math.max(result[5],Math.round(1000*ratio));
                    if (ratio>2 && System.getenv("BENCH_DEBUG")!=null)
                        System.out.printf(Locale.US,"TRACKSPIKE t=%.1f d=%.0f ratio=%.2f error=%.1f uncertain=%d%n",time,d,ratio,Math.hypot(ex,ey),track.uncertainBits());
                }
                previousX=track.xm(); previousY=track.ym();
            }
            if (wall != null) track.setNavHint(wall.exitEdge, wall.routeEdges);
            else track.setNavHint(null, null);
            boolean wallHardCertain = WallGate.trackHardCertainForWall(track, wall);
            boolean wallLagOk = WallGate.trackLagOk(track);
            float off=999f;
            if(wall!=null && wall.xy.length>=2) {
                double wx=wall.originXm+wall.xy[0]/wall.cosLat, wy=wall.originYm+wall.xy[1]/wall.cosLat;
                off=track.distanceToPathAhead(wx,wy,450f);
                if(off>WallGate.MAX_OFF_PATH_M && ((track.edge()!=null && wall.routeEdges.contains(track.edge()))
                        || (wallHardCertain && WallHold.holds(wall,track.xm(),track.ym(),track.headingDeg(),5f,0L)))) off=0;
            }
            boolean open=gate.step(.1f,wallHardCertain,wallLagOk,wall==null?999f:off);
            if(eligible) {
                result[0]++;
                if(wall!=null) result[2]++;
                if(wall!=null && !open) { if(!wallHardCertain) GATE_STATS[0]++; else if(off>WallGate.MAX_OFF_PATH_M) GATE_STATS[1]++; else GATE_STATS[2]++; }
                if(wall!=null && open) {
                    result[1]++;
                    for(int i=0;i+1<wall.xy.length;i+=2) if(distance(wall.xy[i],wall.xy[i+1],replay.sim.route)>8) { result[3]++; break; }
                }
            }
        }
        return result;
    }
    /** The part of the route between two distances: a guard is judged against the road the car still drives on this approach. */
    private static float[] clip(float[] route, float from, float to) {
        List<Float> out = new ArrayList<>(); float acc = 0f;
        for (int i = 0; i + 3 < route.length; i += 2) {
            float seg = (float) Math.hypot(route[i+2]-route[i], route[i+3]-route[i+1]);
            if (acc + seg >= from && acc <= to) { if (out.isEmpty()) { out.add(route[i]); out.add(route[i+1]); } out.add(route[i+2]); out.add(route[i+3]); }
            acc += seg;
        }
        float[] a = new float[out.size()]; for (int i = 0; i < a.length; i++) a[i] = out.get(i);
        return a;
    }
    static final long[] GATE_STATS = new long[3];
    private static String nearest(float[] route, float x, float y) {
        double best=1e9, bestAlong=0, along=0;
        for(int i=0;i+3<route.length;i+=2) {
            double dx=route[i+2]-route[i],dy=route[i+3]-route[i+1],len=Math.hypot(dx,dy);
            if(len<.01) continue;
            double t=Math.max(0,Math.min(1,((x-route[i])*dx+(y-route[i+1])*dy)/(len*len)));
            double dd=Math.hypot(x-route[i]-t*dx,y-route[i+1]-t*dy);
            if(dd<best) { best=dd; bestAlong=along+t*len; }
            along+=len;
        }
        return String.format(Locale.US,"nearestRouteAlong=%.0f dist=%.1f",bestAlong,best);
    }
    private static boolean isChoice(int e) { return e==NavFeed.TURN_TURN || e==NavFeed.TURN_SLIGHT_TURN || e==NavFeed.TURN_SHARP_TURN || e==NavFeed.TURN_ON_RAMP || e==NavFeed.TURN_OFF_RAMP || e==NavFeed.TURN_FORK || e==NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT; }
    private static double distance(float x,float y,float[] route) {
        double best=Double.POSITIVE_INFINITY;
        for(int i=0;i+3<route.length;i+=2) {
            double dx=route[i+2]-route[i],dy=route[i+3]-route[i+1],len=dx*dx+dy*dy;
            if(len==0) continue;
            double t=Math.max(0,Math.min(1,((x-route[i])*dx+(y-route[i+1])*dy)/len));
            best=Math.min(best,Math.hypot(x-route[i]-t*dx,y-route[i+1]-t*dy));
        }
        return best;
    }
}
