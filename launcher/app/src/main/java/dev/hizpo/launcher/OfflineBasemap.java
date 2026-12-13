package dev.hizpo.launcher;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.text.TextPaint;

/**
 * A world map that needs nothing from the network or the disk: land outlines and city names compiled into the app.
 * The head unit has no SIM, so the Offline Maps screen has to be legible with every tile server out of reach.
 *
 * <p>The land is Natural Earth 50 m (public domain), simplified harder the further from the Nordics it is, delta
 * encoded and packed six bits to a character in {@link #LAND}. It is decoded once on a background thread into
 * Mercator {@code float[]} rings (about 15 000 points, 120 KB). Drawing is allocation free: each ring is culled by its
 * bounding box, thinned to one vertex per pixel, clipped to the screen (so the path stays small however far the
 * user zooms) and added to one reused {@link Path} that is filled with the even-odd rule, which also makes the
 * Caspian Sea a hole.
 *
 * <p>The outlines are 1 km accurate at best, so past {@link #LAND_MAX_ZOOM} they are not drawn: the screen is flat
 * land or flat sea according to {@link #isLand}, and the downloaded-tile overlay does the talking.
 *
 * <p>Generated data: see the tolerance rules in the comment above {@link #LAND}. Everything below that is plain code.
 */
final class OfflineBasemap {
    /** Past this zoom the coastline is too coarse to be honest; draw flat land or sea instead. */
    static final float LAND_MAX_ZOOM = 10f;
    private static final String ALPHA = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+-";
    private static final float UNIT_DEG = 0.01f;
    private static final float CLIP_MARGIN = 48f;
    private static final float MIN_STEP_PX = 1.2f;
    private static final double MAX_LAT = 85.05112878;
    private static final double MAX_CITY_KM = 300.0;
    private static final int MAX_LABELS = 56;

    private static final class City {
        final String name;
        final double lat, lon, u, v;
        final float minZoom;
        float textW;

        City(String name, double lat, double lon, float minZoom) {
            this.name = name;
            this.lat = lat;
            this.lon = lon;
            this.u = lonToU(lon);
            this.v = latToV(lat);
            this.minZoom = minZoom;
        }
    }

    // Decoded, immutable once ready (published by the volatile write to ready)
    private float[] uv = new float[0];          // ring vertices, u0 v0 u1 v1 ...
    private int[] ringStart = new int[1];       // vertex index where each ring starts, plus the end
    private float[] box = new float[0];         // minU minV maxU maxV per ring
    private int ringCount;
    private City[] cities = new City[0];
    private volatile boolean ready;
    private volatile boolean loading;

    // Draw scratch (main thread only)
    private float[] bufA = new float[64], clipA = new float[64], clipB = new float[64];
    private final Path path = new Path();
    private final float[] placed = new float[MAX_LABELS * 4];

    boolean isReady() {
        return ready;
    }

    /** Decodes the land and the cities on a background thread, then runs {@code onReady} on that thread's behalf via the main looper. */
    void loadAsync(Runnable onReady) {
        if (ready || loading) return;
        loading = true;
        Thread t = new Thread(() -> {
            try {
                try {
                    decode();
                } finally {
                    loading = false;
                }
                if (ready && onReady != null) {
                    new android.os.Handler(android.os.Looper.getMainLooper()).post(onReady);
                }
            } catch (Throwable ignored) {
                // Basemap decoding is best-effort; never crash the launcher background thread.
            }
        }, "MapBasemapLoad");
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    /** Test hook and loader body: blocking decode on the calling thread. */
    void decode() {
        if (ready) return;
        int[] counts = new int[2]; // rings, vertices
        for (String chunk : LAND) countRings(chunk, counts);
        float[] pts = new float[counts[1] * 2];
        int[] starts = new int[counts[0] + 1];
        float[] boxes = new float[counts[0] * 4];
        int ring = 0, vtx = 0, maxRing = 0;
        for (String chunk : LAND) {
            if (chunk == null) continue;
            int[] pos = {0};
            while (pos[0] >= 0 && pos[0] < chunk.length()) {
                int n = readSigned(chunk, pos);
                if (pos[0] < 0 || n <= 0) break;
                if (ring >= counts[0] || vtx + n > counts[1]) break;
                int x = readSigned(chunk, pos), y = readSigned(chunk, pos);
                if (pos[0] < 0) break;
                int ringStartVtx = vtx;
                starts[ring] = vtx;
                float minU = 2f, minV = 2f, maxU = -1f, maxV = -1f;
                boolean ok = true;
                for (int i = 0; i < n; i++) {
                    if (i > 0) {
                        x += readSigned(chunk, pos);
                        y += readSigned(chunk, pos);
                        if (pos[0] < 0) {
                            ok = false;
                            break;
                        }
                    }
                    float u = (float) lonToU(x * UNIT_DEG), v = (float) latToV(y * UNIT_DEG);
                    pts[vtx * 2] = u;
                    pts[vtx * 2 + 1] = v;
                    vtx++;
                    if (u < minU) minU = u;
                    if (u > maxU) maxU = u;
                    if (v < minV) minV = v;
                    if (v > maxV) maxV = v;
                }
                if (!ok) {
                    vtx = ringStartVtx;
                    break;
                }
                boxes[ring * 4] = minU;
                boxes[ring * 4 + 1] = minV;
                boxes[ring * 4 + 2] = maxU;
                boxes[ring * 4 + 3] = maxV;
                if (n > maxRing) maxRing = n;
                ring++;
            }
        }
        starts[ring] = vtx;
        City[] list = new City[CITIES.length];
        int cityCount = 0;
        for (int i = 0; i < CITIES.length; i++) {
            String[] f = CITIES[i].split("\\|");
            if (f.length < 4) continue;
            list[cityCount++] = new City(f[1], Double.parseDouble(f[2]), Double.parseDouble(f[3]), Float.parseFloat(f[0]));
        }
        if (cityCount < list.length) {
            list = java.util.Arrays.copyOf(list, cityCount);
        }
        uv = pts;
        ringStart = starts;
        box = boxes;
        ringCount = ring;
        cities = list;
        bufA = new float[maxRing * 2 + 64];
        clipA = new float[maxRing * 4 + 64];
        clipB = new float[maxRing * 4 + 64];
        ready = true;
    }

    private static void countRings(String s, int[] counts) {
        if (s == null || counts == null || counts.length < 2) return;
        int[] pos = {0};
        while (pos[0] >= 0 && pos[0] < s.length()) {
            int n = readSigned(s, pos);
            if (pos[0] < 0 || n <= 0) break;
            readSigned(s, pos);
            readSigned(s, pos);
            if (pos[0] < 0) break;
            for (int i = 1; i < n; i++) {
                readSigned(s, pos);
                readSigned(s, pos);
                if (pos[0] < 0) break;
            }
            if (pos[0] < 0) break;
            counts[0]++;
            counts[1] += n;
        }
    }

    private static int readVarint(String s, int[] pos) {
        if (s == null || pos == null || pos.length == 0) {
            if (pos != null && pos.length > 0) pos[0] = -1;
            return 0;
        }
        int p = pos[0], len = s.length();
        if (p < 0 || p >= len) {
            pos[0] = -1;
            return 0;
        }
        int z = 0, shift = 0;
        while (p < len) {
            int d = ALPHA.indexOf(s.charAt(p++));
            if (d < 0 || shift > 30) {
                pos[0] = -1;
                return 0;
            }
            z |= (d & 31) << shift;
            shift += 5;
            if ((d & 32) == 0) {
                pos[0] = p;
                return z;
            }
        }
        pos[0] = -1;
        return 0;
    }

    private static int readSigned(String s, int[] pos) {
        int z = readVarint(s, pos);
        if (pos == null || pos.length == 0 || pos[0] < 0) return 0;
        return (z & 1) == 0 ? z >>> 1 : -((z + 1) >>> 1);
    }

    static double lonToU(double lon) {
        return (lon + 180.0) / 360.0;
    }

    static double latToV(double lat) {
        double rad = Math.toRadians(Math.max(-MAX_LAT, Math.min(MAX_LAT, lat)));
        return (1.0 - Math.log(Math.tan(rad) + 1.0 / Math.cos(rad)) / Math.PI) / 2.0;
    }

    static double uToLon(double u) {
        return u * 360.0 - 180.0;
    }

    static double vToLat(double v) {
        return Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1.0 - 2.0 * v))));
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Drawing (main thread, no allocation)

    /**
     * Fills the land. {@code worldPx} is the width of the whole world in pixels at the current zoom, {@code cx, cy} the
     * screen position of (camU, camV). Below {@link #LAND_MAX_ZOOM} the outlines are drawn; above it the whole
     * screen is flat land or flat sea, whichever is under the centre.
     */
    void drawLand(Canvas c, double camU, double camV, double worldPx, float zoom, float cx, float cy, int w, int h,
                  Paint land, int seaColor) {
        if (!ready) return;
        if (zoom >= LAND_MAX_ZOOM) {
            if (isLand(camU, camV)) c.drawColor(land.getColor());
            else c.drawColor(seaColor);
            return;
        }
        final float minX = -CLIP_MARGIN, minY = -CLIP_MARGIN, maxX = w + CLIP_MARGIN, maxY = h + CLIP_MARGIN;
        path.rewind();
        path.setFillType(Path.FillType.EVEN_ODD);
        boolean any = false;
        for (int r = 0; r < ringCount; r++) {
            int bi = r * 4;
            float x0 = (float) ((box[bi] - camU) * worldPx + cx), y0 = (float) ((box[bi + 1] - camV) * worldPx + cy);
            float x1 = (float) ((box[bi + 2] - camU) * worldPx + cx), y1 = (float) ((box[bi + 3] - camV) * worldPx + cy);
            if (x1 < minX || x0 > maxX || y1 < minY || y0 > maxY) continue;
            if (x1 - x0 < MIN_STEP_PX && y1 - y0 < MIN_STEP_PX) continue;
            int s = ringStart[r], e = ringStart[r + 1];
            float[] a = bufA;
            int n = 0;
            float lx = 0f, ly = 0f;
            for (int i = s; i < e; i++) {
                float x = (float) ((uv[i * 2] - camU) * worldPx + cx), y = (float) ((uv[i * 2 + 1] - camV) * worldPx + cy);
                if (n > 0 && i < e - 1 && Math.abs(x - lx) + Math.abs(y - ly) < MIN_STEP_PX) continue;
                a[n * 2] = x;
                a[n * 2 + 1] = y;
                n++;
                lx = x;
                ly = y;
            }
            if (n < 3) continue;
            boolean inside = x0 >= minX && x1 <= maxX && y0 >= minY && y1 <= maxY;
            if (!inside) {
                float[] src = a;
                for (int pass = 0; pass < 4 && n >= 3; pass++) {
                    boolean first = (pass & 1) == 0;
                    float[] dst = first ? clipA : clipB;
                    if (dst.length < n * 4 + 16) {
                        dst = new float[n * 4 + 64];
                        if (first) clipA = dst;
                        else clipB = dst;
                    }
                    switch (pass) {
                        case 0: n = clip(src, n, dst, 0, minX, 1f); break;
                        case 1: n = clip(src, n, dst, 0, maxX, -1f); break;
                        case 2: n = clip(src, n, dst, 1, minY, 1f); break;
                        default: n = clip(src, n, dst, 1, maxY, -1f); break;
                    }
                    src = dst;
                }
                a = src;
                if (n < 3) continue;
            }
            path.moveTo(a[0], a[1]);
            for (int i = 1; i < n; i++) path.lineTo(a[i * 2], a[i * 2 + 1]);
            path.close();
            any = true;
        }
        if (any) c.drawPath(path, land);
    }

    /** Sutherland-Hodgman against one half plane; keeps points whose sign * (coord - bound) is not negative. */
    private static int clip(float[] src, int n, float[] dst, int axis, float bound, float sign) {
        int out = 0;
        float px = src[(n - 1) * 2], py = src[(n - 1) * 2 + 1];
        float pd = sign * ((axis == 0 ? px : py) - bound);
        for (int i = 0; i < n; i++) {
            float x = src[i * 2], y = src[i * 2 + 1];
            float d = sign * ((axis == 0 ? x : y) - bound);
            if ((d >= 0f) != (pd >= 0f)) {
                float t = pd / (pd - d);
                dst[out * 2] = px + (x - px) * t;
                dst[out * 2 + 1] = py + (y - py) * t;
                out++;
            }
            if (d >= 0f) {
                dst[out * 2] = x;
                dst[out * 2 + 1] = y;
                out++;
            }
            px = x;
            py = y;
            pd = d;
        }
        return out;
    }

    /** City names at the zoom's level of detail, a dot and a haloed name each, skipping any that would overlap. */
    void drawCities(Canvas c, double camU, double camV, double worldPx, float zoom, float cx, float cy, int w, int h,
                    TextPaint text, TextPaint halo, Paint dot) {
        if (!ready) return;
        int placedN = 0;
        float fm = text.getFontMetrics().descent - text.getFontMetrics().ascent;
        for (City city : cities) {
            if (city.minZoom > zoom) continue;
            float x = (float) ((city.u - camU) * worldPx + cx), y = (float) ((city.v - camV) * worldPx + cy);
            if (x < -80 || x > w + 80 || y < -20 || y > h + 20) continue;
            if (city.textW == 0f) city.textW = text.measureText(city.name);
            float lx = x + 8f, ly = y - fm / 2f, rx = lx + city.textW, ry = y + fm / 2f;
            boolean clash = false;
            for (int i = 0; i < placedN; i++) {
                int o = i * 4;
                if (lx < placed[o + 2] + 4 && rx > placed[o] - 4 && ly < placed[o + 3] && ry > placed[o + 1]) {
                    clash = true;
                    break;
                }
            }
            if (clash) continue;
            if (placedN < MAX_LABELS) {
                int o = placedN * 4;
                placed[o] = x - 3f;
                placed[o + 1] = ly;
                placed[o + 2] = rx;
                placed[o + 3] = ry;
                placedN++;
            }
            c.drawCircle(x, y, 3.2f, dot);
            c.drawText(city.name, lx, y + fm * 0.3f, halo);
            c.drawText(city.name, lx, y + fm * 0.3f, text);
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Queries

    /** True if the Mercator point (u, v) is on land of the compiled outlines (even-odd over every ring). */
    boolean isLand(double u, double v) {
        if (!ready) return false;
        boolean in = false;
        for (int r = 0; r < ringCount; r++) {
            int bi = r * 4;
            if (u < box[bi] || u > box[bi + 2] || v < box[bi + 1] || v > box[bi + 3]) continue;
            int s = ringStart[r], e = ringStart[r + 1];
            boolean inRing = false;
            for (int i = s, j = e - 1; i < e; j = i++) {
                float xi = uv[i * 2], yi = uv[i * 2 + 1], xj = uv[j * 2], yj = uv[j * 2 + 1];
                if ((yi > v) != (yj > v) && u < (xj - xi) * (v - yi) / (yj - yi) + xi) inRing = !inRing;
            }
            if (inRing) in = !in;
        }
        return in;
    }

    /** The name of the closest compiled city within 300 km, or null (also while nothing is loaded). */
    String nearestCity(double lat, double lon) {
        if (!ready) return null;
        String best = null;
        double bestKm = MAX_CITY_KM;
        double cos = Math.cos(Math.toRadians(lat));
        for (City city : cities) {
            double dy = (city.lat - lat) * 111.19, dx = (city.lon - lon) * 111.19 * cos;
            double km = Math.sqrt(dx * dx + dy * dy);
            if (km < bestKm) {
                bestKm = km;
                best = city.name;
            }
        }
        return best;
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Data

    private static final String[] CITIES = {
        "2.0|New York|40.71|-74.01",
        "2.0|Los Angeles|34.05|-118.24",
        "2.0|Mexico City|19.43|-99.13",
        "2.0|S\u00e3o Paulo|-23.55|-46.63",
        "2.0|Buenos Aires|-34.60|-58.38",
        "2.0|London|51.51|-0.13",
        "2.0|Paris|48.86|2.35",
        "2.0|Moscow|55.76|37.62",
        "2.0|Cairo|30.04|31.24",
        "2.0|Lagos|6.52|3.38",
        "2.0|Johannesburg|-26.20|28.05",
        "2.0|Istanbul|41.01|28.98",
        "2.0|Dubai|25.20|55.27",
        "2.0|Mumbai|19.08|72.88",
        "2.0|Delhi|28.61|77.21",
        "2.0|Beijing|39.90|116.41",
        "2.0|Shanghai|31.23|121.47",
        "2.0|Tokyo|35.68|139.69",
        "2.0|Sydney|-33.87|151.21",
        "2.0|Singapore|1.35|103.82",
        "3.0|Toronto|43.65|-79.38",
        "3.0|Chicago|41.88|-87.63",
        "3.0|Lima|-12.05|-77.04",
        "3.0|Bogot\u00e1|4.71|-74.07",
        "3.0|Nairobi|-1.29|36.82",
        "3.0|Jakarta|-6.21|106.85",
        "3.0|Seoul|37.57|126.98",
        "3.0|Bangkok|13.76|100.50",
        "3.0|Tehran|35.69|51.39",
        "3.0|Madrid|40.42|-3.70",
        "3.0|Rome|41.90|12.50",
        "3.0|Berlin|52.52|13.40",
        "3.0|Kyiv|50.45|30.52",
        "3.0|Cape Town|-33.92|18.42",
        "3.0|Reykjavik|64.15|-21.94",
        "3.0|Helsinki|60.17|24.94",
        "3.0|Stockholm|59.33|18.07",
        "3.0|Oslo|59.91|10.75",
        "3.5|Vancouver|49.28|-123.12",
        "3.5|Anchorage|61.22|-149.90",
        "3.5|Santiago|-33.45|-70.67",
        "3.5|Auckland|-36.85|174.76",
        "3.5|Perth|-31.95|115.86",
        "3.5|Hong Kong|22.32|114.17",
        "3.5|Riyadh|24.71|46.68",
        "3.5|Addis Ababa|9.03|38.74",
        "3.5|Kinshasa|-4.44|15.27",
        "3.5|Novosibirsk|55.03|82.92",
        "3.5|Vladivostok|43.12|131.87",
        "3.5|Yakutsk|62.03|129.73",
        "3.5|Honolulu|21.31|-157.86",
        "3.5|Miami|25.76|-80.19",
        "3.5|Havana|23.11|-82.37",
        "3.5|Caracas|10.48|-66.90",
        "3.5|Manila|14.60|120.98",
        "3.5|Dhaka|23.81|90.41",
        "3.5|Kolkata|22.57|88.36",
        "3.5|Karachi|24.86|67.01",
        "3.5|Baghdad|33.31|44.37",
        "3.5|Tashkent|41.30|69.24",
        "3.5|Almaty|43.24|76.89",
        "3.5|Casablanca|33.57|-7.59",
        "3.5|Algiers|36.75|3.06",
        "3.5|Accra|5.60|-0.19",
        "3.5|Luanda|-8.84|13.23",
        "3.5|Dar es Salaam|-6.79|39.21",
        "3.5|Washington|38.91|-77.04",
        "3.5|San Francisco|37.77|-122.42",
        "3.5|Montr\u00e9al|45.50|-73.57",
        "3.5|Denver|39.74|-104.99",
        "3.5|Brisbane|-27.47|153.03",
        "3.5|Melbourne|-37.81|144.96",
        "3.5|Ulaanbaatar|47.89|106.91",
        "4.5|Copenhagen|55.68|12.57",
        "4.5|Warsaw|52.23|21.01",
        "4.5|Vienna|48.21|16.37",
        "4.5|Dublin|53.35|-6.26",
        "4.5|Lisbon|38.72|-9.14",
        "4.5|Amsterdam|52.37|4.90",
        "4.5|Athens|37.98|23.73",
        "4.5|Bucharest|44.43|26.10",
        "4.5|Budapest|47.50|19.04",
        "4.5|Prague|50.08|14.44",
        "4.5|St Petersburg|59.93|30.34",
        "4.5|Tallinn|59.44|24.75",
        "4.5|Riga|56.95|24.11",
        "4.5|Vilnius|54.69|25.28",
        "4.5|Minsk|53.90|27.57",
        "4.5|Brussels|50.85|4.35",
        "4.5|Barcelona|41.39|2.17",
        "4.5|Milan|45.46|9.19",
        "4.5|Munich|48.14|11.58",
        "4.5|Hamburg|53.55|9.99",
        "4.5|Edinburgh|55.95|-3.19",
        "4.5|Belgrade|44.79|20.45",
        "4.5|Sofia|42.70|23.32",
        "4.5|Zurich|47.38|8.54",
        "4.5|Murmansk|68.97|33.09",
        "5.5|Gothenburg|57.71|11.97",
        "5.5|Malm\u00f6|55.60|13.00",
        "5.5|Bergen|60.39|5.32",
        "5.5|Trondheim|63.43|10.40",
        "5.5|Troms\u00f8|69.65|18.96",
        "5.5|Ume\u00e5|63.83|20.26",
        "5.5|Lule\u00e5|65.58|22.15",
        "5.5|Aarhus|56.16|10.20",
        "5.5|Frankfurt|50.11|8.68",
        "5.5|Manchester|53.48|-2.24",
        "5.5|Glasgow|55.86|-4.25",
        "5.5|Gda\u0144sk|54.35|18.65",
        "5.5|Krak\u00f3w|50.06|19.94",
        "5.5|Lyon|45.76|4.84",
        "5.5|Marseille|43.30|5.37",
        "5.5|Naples|40.85|14.27",
        "5.5|Valencia|39.47|-0.38",
        "5.5|Seville|37.39|-5.98",
        "5.5|Porto|41.15|-8.61",
        "5.5|Cologne|50.94|6.96",
        "5.5|Stuttgart|48.78|9.18",
        "5.5|Dresden|51.05|13.74",
        "5.5|Birmingham|52.49|-1.89",
        "5.5|Rotterdam|51.92|4.48",
        "5.5|Zagreb|45.81|15.98",
        "5.5|Odesa|46.48|30.73",
        "5.5|Kharkiv|49.99|36.23",
        "5.5|Arkhangelsk|64.54|40.54",
        "5.5|Petrozavodsk|61.79|34.35",
        "5.5|Kaunas|54.90|23.90",
        "5.5|Bratislava|48.15|17.11",
        "5.5|Ljubljana|46.06|14.51",
        "6.0|Tampere|61.50|23.76",
        "6.0|Turku|60.45|22.27",
        "6.0|Oulu|65.01|25.47",
        "6.0|Espoo|60.21|24.66",
        "6.0|Vantaa|60.29|25.04",
        "6.0|Jyv\u00e4skyl\u00e4|62.24|25.75",
        "6.0|Lahti|60.98|25.66",
        "6.0|Kuopio|62.89|27.68",
        "6.0|Rovaniemi|66.50|25.73",
        "6.0|Vaasa|63.10|21.62",
        "6.0|Pori|61.48|21.80",
        "6.0|Joensuu|62.60|29.76",
        "6.0|Lappeenranta|61.06|28.19",
        "6.0|Uppsala|59.86|17.64",
        "6.0|Link\u00f6ping|58.41|15.62",
        "6.0|\u00d6rebro|59.27|15.21",
        "6.0|V\u00e4ster\u00e5s|59.61|16.55",
        "6.0|Sundsvall|62.39|17.31",
        "6.0|\u00d6stersund|63.18|14.64",
        "6.0|Kiruna|67.86|20.23",
        "6.0|Stavanger|58.97|5.73",
        "6.0|Odense|55.40|10.39",
        "6.0|Kristiansand|58.15|7.99",
        "6.0|Bod\u00f8|67.28|14.40",
        "6.0|Vyborg|60.71|28.75",
        "7.5|Sein\u00e4joki|62.79|22.84",
        "7.5|Kotka|60.47|26.95",
        "7.5|Kouvola|60.87|26.70",
        "7.5|H\u00e4meenlinna|60.99|24.46",
        "7.5|Mikkeli|61.69|27.27",
        "7.5|Porvoo|60.39|25.67",
        "7.5|Kajaani|64.23|27.73",
        "7.5|Kokkola|63.84|23.13",
        "7.5|Salo|60.38|23.13",
        "7.5|Rauma|61.13|21.51",
        "7.5|Savonlinna|61.87|28.88",
        "7.5|Kemi|65.74|24.56",
        "7.5|Tornio|65.85|24.15",
        "7.5|Ivalo|68.66|27.54",
        "7.5|Kittil\u00e4|67.65|24.91",
        "7.5|Hanko|59.82|22.97",
        "7.5|Mariehamn|60.10|19.94",
        "7.5|Karlstad|59.38|13.50",
        "7.5|J\u00f6nk\u00f6ping|57.78|14.16",
        "7.5|Norrk\u00f6ping|58.59|16.19",
        "7.5|Helsingborg|56.05|12.69",
        "7.5|\u00c5lesund|62.47|6.15",
        "7.5|Kuusamo|65.97|29.19",
        "7.5|Sodankyl\u00e4|67.42|26.59",
        "7.5|Inari|68.91|27.02",
        "7.5|Iisalmi|63.56|27.19",
        "7.5|Varkaus|62.31|27.87",
        "7.5|Heinola|61.20|26.04",
        "7.5|Loviisa|60.46|26.23",
        "7.5|Lohja|60.25|24.07",
        "7.5|Riihim\u00e4ki|60.74|24.77",
        "7.5|Nokia|61.48|23.50",
        "7.5|Forssa|60.82|23.62",
        "7.5|Raasepori|59.97|23.43",
        "7.5|Kristiinankaupunki|62.27|21.38",
        "7.5|Jakobstad|63.67|22.70",
        "7.5|Ylivieska|64.07|24.53",
        "7.5|Raahe|64.69|24.48",
        "7.5|Nurmes|63.54|29.14",
        "7.5|Kemij\u00e4rvi|66.71|27.43",
        "9.0|J\u00e4rvenp\u00e4\u00e4|60.47|25.09",
        "9.0|Kerava|60.40|25.10",
        "9.0|Hyvink\u00e4\u00e4|60.63|24.86",
        "9.0|Kirkkonummi|60.12|24.44",
        "9.0|Sipoo|60.38|25.27",
        "9.0|Tuusula|60.40|25.03",
        "9.0|Nurmij\u00e4rvi|60.46|24.81",
        "9.0|Vihti|60.42|24.32",
        "9.0|Naantali|60.47|22.02",
        "9.0|Kaarina|60.41|22.37",
        "9.0|Imatra|61.17|28.77",
        "9.0|Valkeakoski|61.27|24.03",
        "9.0|Lemp\u00e4\u00e4l\u00e4|61.31|23.75",
        "9.0|Kangasala|61.46|24.07",
        "9.0|Yl\u00f6j\u00e4rvi|61.55|23.60",
        "9.0|Orivesi|61.68|24.36",
    };

    /*
     * Natural Earth 50 m land, rings from every polygon (holes included), Antarctica dropped, rings smaller than
     * 0.02 degrees in the Nordics / 0.06 in the rest of Europe / 0.35 elsewhere dropped. Douglas-Peucker with a
     * tolerance of 0.008 degrees in Fennoscandia and the Baltics (4..35E, 53..72N), 0.02 in the rest of Europe
     * (12W..45E, 34..72N) and 0.06 elsewhere, then snapped to 0.01 degrees. Each ring is: vertex count, first
     * lon and lat, then the lon and lat step to each next vertex (the ring closes by itself). Numbers are zigzag
     * varints, five bits per character, low bits first, bit 5 set when another character follows.
     */
    private static final String[] LAND = {
        "egljBhlD3C9CCVoCuBArBlDNrBUlBlB7BPVkBTCQiBuBBee2DuBmX8+b1qCNlC6BjCmB-EH7BqB5DoBVmDuBkBzBgE5CDrDmBzDFlCgC9CgBFsBxET9D8B3BF5BQb4ExC4BCgCtCsGnDYlBdCJVoDtDyB5CyBrFYKefKsCoDtCQmBcpBQvF+B-BoEjC8B-CiCnBmBvC0BtBCzBwB1BPjCIxF8CxGI1C1B7DP3DvBlERtFrC7DRtChCvBEPlCbrC7DbLBlCfPWDnC9CNlDtBnBpC7DvBrGFnE5CvBzHLrCTrGxE-DNYfaKN9BvB4BrBFduBtCaceLelBAhCzBvBgBmBAqByBtBmBhDvB2BNhH5D3G2CzEYZXhBGxC4B7DkB5DiEQ2DZ6B3E+EqBMWRBuB3EzBjCGiC2DD0BvC2DvChGhFTagCsCCU2E4C0DPsCcWpBmDCvBlCpCnB3ChFvCrD9DQ-BjBYbPhC8BnBKUUuBRtB8DhCiCT8BjBc9BEZmBNuBaEAkBvDkC7CG5CsBtDJhD+BzDoBnCTtLTlKvD3IHnHzDnDbpCzDnC-B7BN1CU9DTRYhEI3JbvCvCtDV3ElD3BLrIMpDmBzCqCvDiBD0EqCXgC6CEsJ7DiHrB8IpE0GbyEpFqHcLIgBsB-CeHWUCiBzBuBlBuCKW0BtBC7BaYc9BUNaUB4C9E6IOyD2B6CImDX2BkC4EUKEhEwBciCoD2EiCuD8CsEsCsEN+EkCuDYmC0BiDHoFoByDwBkC4BiDoFoDqCnBwDWyC8CmCyBmC2D3GGiDwBRIoBrC2CcODoBYGalBkBY0BZ+CBpCUEiBgBEOwBAMdfXqBM2BYBauBqChBCafANeoBgBgCXEUbQLuBwCuBKsBOFHvBgBMOdaaSsCLaaDQfcciBbqBoBAiBYKwD5BwEnEV7DSUSNN0BwC2BgDVgB3BK6BmBLiBpBC6BqBExBkBUS-BiBiCyCayC0C2BZeImBeQQmBsBIAsByBZAmBeGAaoBGOWepB8DAmBSgBVUiBoBCPQIuClBgBxCExBiBcYoBZiBSmC5B4BUuB7BuEXoDrB+BO8BpBmBFsEuCrBrC+BEOtBkBBOYLkB2BiBOhB6BVKVxC1CKrBZtBhBSnCfE9DNrB9C5DIf4E-CQhByCXQnBsBCsElCuDhD4EjBwB1C+EpC+CQgCqB0DsIsBqGV2DOgCXmCkBsDHgCgCoBxByBCckBqCSNqB8G6BwBeHLXuBxBSrESo6iBxsD+B3BQ1CtEjB-DkBLsBwBgCgCeqCQWoigBx+DwBF2EhD+CjDgIjFGtBnBL7BYzJiG3EiFVkC4Bq+YqFeDSqBmBYMwB+CiBC7CvCtBHdmCjBQlBqBb3FyBRhBStD6C-DrCkBnC+CEqDhBgCOwBjB6BoBsEyCoCdpCYZApCnC-BqBswN9yJyCcKdtBLaP8EoBwBbhBtBrBSxCRuBd0BKZhBhGiBfhBjBAOsDVSuByCcnBRrBMisMs4P7EeuJesEoBgE1BxFhBMoqL40P9DIxBiC4IF8EXrFDQ9+Eo7NG1BjFnBrCU3IPsC4CoGFgFgBSumf95BsBfsCC4BhBmB1BhBNpFiBlB6BEgBgBm9W40BRNakCqDqDuBW+GiHSiDmBsCKHDnCgB5C-BhBjB1BxCbBdjClDY09X0oCkCDSNHR2BUHxB-B7BFhBjFrCewHjBqBWKeyhY04BbAX0B9BgBfkCOcuCaHyCgBuC4BUyBNMbxC3FBxBiBjCcyqY8mCoCGUfDzCedWhCZXdkBIjCxBcC6DZkBpBHX8Dc4uYquCQpBsBZPvBGnCQlCiBlBVQvCEnBmBVsBQoBtDuCf0CUsyXo0CkDJgC7BEhDdjCdP-B6B1BkE9BwBMWW4ue5pBJVlBLrCcZmBBsB3CsCFiDoCjBsCpDmCtBai8d3dPNdmBNmDtCuDxH2E-BSQGAcwC7BgFrCmGrFWvBQ8hb1zBvBbhEE2CkFsBa+CKsB9BnBnCkB+qZ9RuBVwCBmBb6B3CJ5BhGqDhCAHX5DsBjCrBtC6BtBjCD4BgCmC+EIkBT+BcO84YpTqC7BAvBrDlB-CqBdmBG+BmBs-X51BhH5BvBSPV5BDhDc1CEpBPTwBMoB0EkBmFjCqDYmChBqDiCOQfGgBQSrBYiuXx6B6E1DKPZhBzBP7BSrD2ClDMZmBkCekDBcQqBgjX-zBqCIUZsBWoBpCrCNQRlCFTmBlBhBhHzB1BSKgDgCgByCLwB3BgBD0BczCyBJmBoCGSg5W51BZpBQNlCDrCYsBKD8BkCwBgCbSyxW-yByBxBpCpBlBtBP4B5CmBbqB+CDqBYc62UtKgC9E6CVpBhCMhBlEyBpBgEjEcwBuBSwBaIWnBEoBmBGmCstEsuLODaEcBiCZGFlBBRNLBrBTFFtBCZDTLHVPPNFPBBOoBeRENIdKFIOEMOXWMCQAQFSIIAMBMOsBKainEorP2CD0BlCqEE8CThCfkLtBjN-CpCI0BuB-KRwE8C7IwDOykMm5PRpBtGnB5EO9DLLuCyMOOwoJq5PqGHuBjBhGc5J-BhBY1GIWo6J65P8IvBvR-BQpB3HPegBzFLlCY8HuBuHBe8BSm6JuwNJbZQ7C1BvEX9CMX+CoDsBuCEO65Li1NBnB-EBbetDE1C2CqDcK25N8oO9DLHgC8FeqEjCIojSiyPjIedmBiQZK2kWgxO5D7B-HyBsCCoBmBIqxbwuO3DPrBgCqFAqCi1Ek+GgBBQMQCGLRHOHQCCPQFqCM4BBULsCHyBIEpBIDwBUcAeUP3BNDjCCtGTJEHcxBOzDSvBBJEHgBEWIIMLKIEWKTwBsyEwzHUdoCXyBHOVBPSvBQLuBHBTHHjBIdUDQdmB3BCVIFWpCyBrBORFNGuCgBKAwBs3Gu+GnD7BFRcpBlCD5BrBlCPJTNCNQjBBvBQZsBDaSF0BaYDWEMqBqCJ8BC6CYmCgBeG2Bo3DwpLRFHNbFDtBYPZHPXfHLHRNJVRJTBMSQOPKTcIODWCW2BoBaOkBGSFGOME2CyuC28KAVDDtBNPJDNMLWDETRJtBJHpClBJXeAKRsBhBElBBXaEcLMBOVIFQOEiBBUEcaCMgBEOJBjBaFOWGECODIHGmCeUA0BLGFRVgByiCy7KiB5BFJENDNhBPjBA5CWZoBAgBaE8BOMBOHSAWKkB2T24HSFgBEKDCLrB9BhBR1BSTeNEZPZSAIyCwBsCYIBHHIFM-9iBs-N2EV6D7B7LxBzDOAuDmB5vLtgK0CJPfwBRCe4BIiBbdLiBLxF7BGftDQad1BFLVxBkBQoBmDwBHoBW7nH9xKwCHKdgCCqDlD5BV-EqDzEiBCavCGgEGYhtO9uIjCB3BakBmCiB4GmDTW5BVXMf-BXmClC9BrBY54LzhK0FUYNhErDhCDTdjCJ1BawE6BjCMiCO-B4BiBvxOlzJVrFhBAX4BgB+BvBVV-B-CMGiBkBBGcfasCSXY0BmBKuBmCHMloO73IvBPhBSJawB+B2CjBOniM6yJ3HahJmEoCK+HtBwG1CYbmB99Lk-IwBIhBTDjBgCK4BsB1BB2CmCOVoCHGrBlFlC5DDhBeI6CsD+D8CoBQzBf9CazvhB4tM2CJyES2E9BmFLHT3DH-BpBbgBtGgC7ERlBaOsBSrugBs5LyCNcvClDLJRlGyB7BoB4DCoCgBU39f03KwC9B3BOrBV1DF5BhBnCBNmByC8BmEcc7iPszD2F9BcvB9BHhCURXjBGPhBfYxCK1B6B7BYYgBmCOQp9MozDkDLCblC1B1HEGuBRcUcyBz7dspL+CCJZ0BXlBZpDK0BdxG7BSRtCjBwBqB9BGMUnBEbHoBRfRhCqDuDoB2CjCduDmCZ2BOMiB+BNYz4d4sLUKmCTTZnBOHX5BGhChB5CUwCqBqBDNcSzyZ66KpB3BtBOFa9BvBRyBuByCmCa2BtBwB5iakgLqCDUtBkDlB2CzCjCWXXqBC0BfJTuBBH-CpDsBNmBfRjC4BgBONmBhEoB2BCiBYZYpCPqBmBSxhaokLqCNIxBNL7BqBiBhC-BJjDwDWMWxraumLmC9DLjD7B8BUgB5CcaqBxBsBnCvBB2BqCyBS3pawrL4CD0ClD9CyCsCpE5D9BTgBa4B1CuFepwagsLYxB0BawCTDnBpCJoCJKvB9DmBZxBrBGjEoDyByBkBXKUQtjZ8qKIzChBtBN+CdR3B6BegCwChBcj9ZqyKoCFabnC9BkCGMmC8CW5BlFtCXvCYiCG1CiBtBiCGgCct3ZwsKY3BjCHmDjBZXgBfiBALXkBBPb9F+DReYOxCcmB5uMuiJaSuDbiGOcNlDrBArBhDSaKhBUQUtBf1COXiBlCGFiBxBIwC0CT3BSllOmgINNoEchIxCjFNaqB+Ba8FOoCgB2Bw1d7aoBS6BZL-CpCxBgB5BLTpBTlCC5BpC3EjCjFF1BqB3BH3E6CSoB6FV+CMaOa4CQLTvBWpBwEO2CiDkCQPoEe07Yz0BhFhD3GpCjGtFxDlBzBOYmBZWYoC2BwB2FwC6BgC8DgBkFGmCcyCwqc9+HwBEwGtCwCQaRckB8CBiBgByBFUSyBNYxIZyB5B3DG5DfHRUJUeStBQXjBdwBJ1CxBMQXpBhC-BUlDHJiBsBMjCGrCoC5BsE2BzBKclBoBTJCkB9C+DXyCO+BWq7S46PsI-BnFrB2B1B5WzBpNmC8K2ClEBYSqPwCgECkBuiTg1PmCbpCzB+F6BqEF6EvBrC7C-DFyFhChDZtGH-R+BlDJ-EmClHUgM4D6BNsBQmBgjUqvP9CxCsDsBqFSmF9BoDDgB-BxDfjMd-JA-GrBzDC8EsEoEWwByCwDiBiDVGiB4ET2Bqrb+5O6EnBiBiCkDkBsH3BsGAuKhCrIhDpFQlCeY4CpFJiB9BuFrCjEd-CiB3Kb1DWzD7BpGcjHqDkCEDwC4CCdoBiEeuESS04b8tOoHhCWjCxLQ7FctFRTOqEKsEuCWw1ci3OmKIgBhBuJD2CX6BMhBrBxGhBjIGtNwCuCsCqE+6hBp6GkBSEV+DlBIfkBK0BrDjBBwClDPpD0DdSrBeCdgEOQsB1BSCkC1FoHjC0E4CqDb1BrF5BhBNnDXa1BI3CdbjCiBV1BhDrFxGlEvCbmB5BABoBVVXIoDmESiCRkBdgB3G4ChBmBQkBwDkBoBiBoByFaUjCsEcXoBcdc7BA5B6CwBNHgClCYZqB0BzCXF-DkFsBsBxBjBNMlBuBOmB-CwDiCGPV0Fg6hB-hImFoCdlCoB4B8BFzBrBiCc7BhCSZPVoBNzG3H3D5BWPnBVgBEYjB0BLAlBxDGQOTIjBbzBiBcnB7FnCRhEdAWZxC-DQlBnCNxE5DlCN-FClByBlCB7BsBhBR-DImBwB1BPOetBNAamDYnBMmBYzBBCOkBMJU6BTHSWGnBOAUuBINYsBaMZCmB+BiBYLJgB4D+C6DiBWJBakEwByCsCgBDTOgBOeJRQeKONuB+BObBgB4BwBkBmE8CyBmB2DkD2C8BApBDFZ6BjBuDyzYo6BkBHWhCflCuBXS3BDpCadC1CbvBxBfArDpCsGZN9BxDqBrBQhD-BrCVgBB+BlBnBVCvEmCZiBR2DsByCvB0B7BgBjBBTvCpBYPiBVddDJmBhBI-ChFjBEHuBgC2EmEqBc2BsC2ByBPiBlBJrCwCkBoBqCiCHcyC2BTOgB6BDF2EyCxBiE80Xs0D2E-BmBGWgBYFKbbzBFvC0B-CWLrC7FrDxBCzBrBlC+BzDNfcxCcd8BRQORe2CiB8BZiB3CoBSEsBkDrBBXzBN2BrCFfmCNP9CjBYOuB-BB-BadwCvD+CZDoBhDNpBrBiC3D0C3BTflBvBGzBoBnBPDuC8B8BEgBnCuBCvCdFlBkChBM9B6IMOiC3BqBMNsDayEN0BwBuFwJmiaxEkDBcVHdmBnCdnCQ1D2BnDEyBeIOtCcEK7BeX6CD2E6Ee+BoEgBUQJmB+EoC4LtFmFTaf4CDwIxDgGtBwDrCyCD6DnDwBH4C1CDzDgInDuCJsClCCrCpEDhBVCT8BpDuF-DY5CoBbanC8DEM9C2ElBxBXWnBiDjBiDJpBTlBGoBpBhCZ7BO1BuBrM4B1EoERcGmBhCW3DuFzG4BViBlCMPV5BPhD8B6B-CTABR9BGSnB5GXhBebFYAchBiCE+BX2B5BBnBvEpCzCgB7GJhHsGY4BlBjBrDRbqB-B3BNWuBwDjCkC2CMhCKxBoB0BQzCoDbuCOWhBGcaxBFFwB7EoDjEa-D6B7EQnDqCGakBC7DBXejBD5BkCEuBcoBbHJ1BZJXhDdf3BFrBuCYeX0BvC+B7BOPY0BWiDV+CmCmDjBKiBeMASVCamB-FhBhEG5ByBR2C-DiB5BFmByBO+BsDgB2DkC+CL4FysYoG7CpDnEf-CE1BgBtMJ1CStBPfjBjB9CKnCkB9B4BhBehCgDG2CmDuCT+BiB6DALUkCSqBPKZJrB-CUhEjEtCZpBpB5BEsB1BmBR+BlDqBfW5BdzC4C7CgBEEhCdKAN5DZN5B5COTkBaiDxEyDgBmCA0ChBUtBDtC3BkB3EPrCMpDbpDe3C-CCtBVfQnB8BuB+EGiDdoD-CFXcRoE+BwBuBuDBoDoBkDoBuBajBX6EeaLoBUqBoCoDeXkBA2BwCqBQgCRmBhBqFJwChBuBSsFR4DsCOgBmC4BgBEYlB2Ci-UxlB8BpBkENmCjD+KfwCqDcDqBxBoCIuDvB6CHW5BcPAxBsBViDLyDSkCfD7DmBnCpIgDxDXpHUzFgBxD0B3EmBrDG5BZpDQ-DyBjFUHaUmB-BY7FSWkBWXkB+BaCQkCqBqB2ElBsBoBgEi7S2gB0GDsE-EM-B8I1F+ElGqCvBL6BsBE2CxD8BNwBjBqC3DgEzBDf7CnBmCM4CuBiCrBYvBnCvBDhBUVNV4B9BgEdgB7EiC1BnBjCAhBgCuB2CBkBV8C7DnBjDSrBThCMpFbhFvC2B1BnB3CuBIpCPB5EkFhI6FxCuDtD2CpE4FFgCtD8G-DwFlD8BvDuJzFkDViDnBazC4DpDwBrFoFpC8DE4BwCKkD-BiIi6W6pBDPkCoCUFMzBgChBQfJlCbXkDiBYlBlBNIPsCUwBrBmErBBhBXT7CbxCGNfqChCBXrDZ9BSnBpB4B3CdJXSLTtCB6BlBAvB0BZHZaHLLeP4B1C3B5BuHxG5ChBhCM5BuBKpBpBftBhDLvDU5ChE5ChBkBC5B9C5CcAA1BVRsBNEnBDTpBHClCjBPWd7B9C9HxDf+EPTVIAoBTXfQpCjBT0B1BJ9BgCLzBpBZfP-BQzCtBHiDZiBLRzBK3CbTOOSnBVZa9BPfiGbcQiCL0B7BiCtCSQqBvBmBagD-BiCF2CKkCiBYXBO0B8B0CyBWuB1BiDHuF-BlBgBwB0DLwBuBAOoCoJ0C6F4GSkCyCQ0DoCGXwCOesBfsBkBmBcNcQ0BoDgEsFuCynNw8OhoB5F3G7BsBV1EdPb1CQnBnBlDCS1BpFrBBvB5COuBjBzD5BpDN7IetETrD0CwFmBsE8CgFQvDa4FiCpEgBuBOqDR2ByB6EB6CgCkFmB4IyBkEF0BqBiLHqJc+T+DoFP6CrB8B45KmqO+GV9BtCvCH-BrBT5DmHlFsHrC-Cb3EcWfhFYvGKJLzHmB6BsBiDI1EqBAmBlJL1CkBO0CmEMqCiB8BqCtCOsCgB8CEX0B2JqBsCo8b+zKsBxBLlCwClFZrG+DrKoD7GmC9BEtBjE6D-BM9DVpDhHBhCkE9F2BHStCdhCdqDrEcjD7ExBqDqBqEP6CsB0C9B0E2BkFN0Gc2DhDoDLqDoBoDHuDgCgBkBRqBIkB6CrCsCqC8ic4zI0FlBiEwCtBlEoBnCiDS-BrB1DhBvEFtBRrD7ClBzC1I0D3CFzCpB3BsBtBAd1BkF-CdNjCQ3B7B5BRReWiC1BqCE8ByDqCHmC2EXuBUGoCoCoFjBoESwB2BW8FnFoG2ybyiIuBGFnEqC1CmBjDBnCP-BvBbVpBPnCnCLdlBIvG1BrCfjD8BlDxCpBVhClD1BBuC2B6B1BOjBxBSfLTpBerBDf3CxBrBHmCUMjBSbFtChDhEM-CPsBmB-BMRTG+BTC1BpCmCxBFVnDbxC7DrBNxBM-B8CF4BgCiCrCC7BchDL3BjBlFtB-CJlCOf-CxCqBjFNF4BWamCE6J8G0GAuHwBgBrBmCFsBWoBgBFmC+D8DE8CYkBgDcEP3C-BY3BuBR0BoBiF2ByD8D+C0B4C8E0B0ENwBxBM2BkCHyC+BkBWsCwBFYpCmBWkBLYiC3CNAWc0BuB4nak2G4BFUxCnCpBnBnCrBoBhCMjCd9BnDjBRfCOcpBENcQuBTcrCR6DmC8ByCyBhBuCSEsBmCW6C6zZgyGqDAfhCoCDJZevBjCxC-B1G1BIGjBxCvBUyBR+BQaXCTfGrCtCWJYcIGeZiBAgCoBayBwCbIKiB9BmCVPKxBeACd5BO3BnBMgBdiC+BpBxCuCGUuBDBYsDmBWoBwBUuBLSq0XstEhBrE5DgFf2CMkD2F0IuDyBkC9BpDnLei1V+8DYhClBTjB1BlBrDrC7BtDtBjFgCF4E6D8CTCQW2FiB0CNMgBqB8zPq9B2BB8C1CoDrFcPK3B6CrFBtCrB9C3F5C5CGhBcvBoEduIIWG1BewFiB+BBqCkCTrCiBqE01J1tCwC-D8BrKoBzCH-CrBhCfgBZkCtBLkBhGNhChBVd9BGjEX3ChJ5ZlC3IrC3F5CnCxDPvD7BtCHvCwB7CU9BuBpCsEK6EnC0ETyCG6CqByD8BkB4D8HKiDpBmCBkClB6CL0F4CqEMgD2CK+BsBYR0BKUkB8COwBjBNqBeoB8C6BStBOEB4B0BsCWME7B6BqCmBFlB8BuByCXeMeUMsBXsD6CY2CZqCcG4BoCoDpwNlpKsCSaJ0C5ClBELnBiCJexBmDnCwGnDuEpBkDCTvBnHd1KqBrFRxCKtBe9BVxBOrBL3IqBUiBmBNyBU4BH4BWUfuCHtD0CBuBuBMWmBenCxBDuCjCkDIsCZKZ0Bc7FgCfsBMiB0EwBHWjFHxBoBOkB0BSxBmB4CN4CiC8Dv-P4wE0DAYViDK6BfsDJFLyDzC2DHyGxDcBPUQDoCtBtBFYZeW0BlBFNmHrBYXLRMLbFEToFLqC1BkCREXhG1BFWbXtFU3JZ8DuDZuBxFYpC6BRoCdkB9DAtF4BzByBtDJdoBRfxDUtBkBqCWZiBzFE-D9CnDJZtB9CfAetCNwDqBF+BgC6B8E8BoHsB0B0iEy1PiEB0ElBgBmCwDOU3BuHiBgQnBkCxB3JlDxKpBxGIFkBxMBxES7CU+GgB7MC7CiB4DW7FUsFKwDNfqByDTDyBwD+oDuzP2CG6DbfxCyEsB4BlCyHnB2BS6CHVZyFvB1KZpDtBpPnLxOiEpC4BsCOgCJsBgBmNWXUzRZxC0B0BMqCPmJgC0HItDaiCgBvIlBH8BnCbhCSJ9BpDb-FFjLuE+FHvBoCjDCpCd9CuCM4BmCPuDU2DVBW6IISbzHd6EAsEtBwD8C+KjFnDsE2CqCoCm8Bw-HkBrChBtBOxBdpFNFtBQVDRIHnBJPRJtBEtB4BD2BKQAgBEGODCWJMREAYMSAgBXqBfeG0BcLqBAyBUyC+BKLkBJgBZNR2Bo7ByrIFdQVEzCdnBFxBjB7B5BcROQWhBMEiBXAQiBVMDMWMVQcmBUMuBKUOeHEEK+BMAIHwCshD8uHlC3CZ-BEZWRLFadBJhBhBBdrBGVB3BSZiBVQXKtBAVI3CqBlBaxBS3BEVQReWuBkBaiBdeKCKUMaAuClBWD0BMwBDsBG4BYiCDsCcaDexpKk1NoEZepBpBVlJtB3DcoDOfO1FOlBUawB+CBlDmB8CmB2GVmC-6Yw8J4K-BiE9EkGxCmCrDWSQzBzBRlCOvHqC+B6CXnBvDPjCgBmBU9BMCezDADmByCQvCKpCsBpBLb0BTRXWtCFJgC0CJEkB3BGENhCH5BwB2CYuC1hOo7DqBEkBgB6DC4E1BuBGsBpCmDFrCLBR8FrB8BtBEZhChCvBoBjCGjDAtErBfYtCNxC9DlBaPwBlCsBjFP9DUvBLZdzDmCOuBgBIgJtByCcGU7CwCWqCzE4BYa4CQqBl2JtBmDOyEbjB1D1BjCCfpBXZULlB3BSPnBrBPzBS3CRxBuDGWeGZERiBegEwCesOtT4tLAVTR7EnCJVkBFrBbJT0BE+CWoCHiGGoBRSbvBpBvBvChC7BlBP1BFzBR0CIwBPDNTJpBBnBVjBJ1COkBPwDNqBQwBA6CZiDhC2CtFwDnB2DrCZTiCxClBGnBUtCDqCF0CrBcZSjB9BxBuBTUEkBckDBgCN4BbMNGpBflCjBZRFRCIXPJtBCpBPeHBX9CTWCgBRoBFoDABjBnCZPXlBAvDhBxCK1DH9DaSPlBNlDDOTPF9BIPHlCWrBCvCRjB9BTPVBvCgBrDT3BZVXVDnBQlBJHQSOuBKkCyBWG+ByBMoBsBKWgBmCIsEDuEqD9BfvBH9Bd1BEhCkBjCDcSlBEVMpBA7BV1BWFYLEQOgFyBgBQwB0BNEFKISPYEUzBD-BRIQuBYcagBQmCSWBgCKuBRNaWIcXiBAfIdgBAQacTIAcaKKkBDI7BJvCkCDSaqBmBcuBIlDAxChBhBAXO1BR7BSRfXOVUFaKEMDsCmDHUhBUEiBMOuBAzBWIWZZfHbTCkBsBgBPFhCnBEtBhBrCLLVAHMSuBkBkBXCCyBsB6CoByB7CtBpBGVafEwCcZKYMecGaTUZKBSsBQTELUaqB0BAMEaDxBmBOiBiCEPYOmBqBASLuBMMLqHcqBDqI7sBk4KQBOGQU+CMmCD0B7BeTCLhBPAHcGgBBWfBLlBWChBUBJTrBFVdPHnBIMNlBFqBxCBpBY3CblBJnBZbVJcTvBLrBEVJPSFPpDNRVxBJlBVRDbQXAMHAVvBRbBPLhDPfG3BLTCaYmBQ3DPqCsBeK-CTfITBHO+CyB-CCGQuBOmBHiBCbe4BeqFapBQlBZpBBhBGnBNfB8CyBOQNKgBe8BMOKpBIpCBXSnBBJEQK5BEIONOwCKlBMCOgCQAOhCDKwBNDJWVFAMSM4CGwBBiBReQ6CJNWeSwBOUahCF7BOsCqBBaYa0BK0BBBMSCWbTdkBQHoBsBKNMMCmCZpBTJJ+E3jjB8uN6FlBiCfpBOMV2DZIf0BQxDuBqEpBSbgOrDD-BqCQeRNxE0CPWnB+BaCvB8BoB7CoBsBePgB7CeuFKoDNTtBOemEHhDWyHZiI1DRR8BIMX8CFJbhCCrCbZxB1EmB+B7B-EBtFkBuDrBPjBlCFqCHQfvFtB6BFTfyCRSZjCAfYLnB-BHJyBvCjBnFoClFQ5CqBvB8ChGc1CV3FApDqDmBDsBuCjCpB1BmBlBrBlCEV3B4CrChE5CAuYwFjhD+9M8FenDxB0CVZzB4CGPpB8BMuDXjBhBoB9BxBJlBxBlCCvBhCvHvBhF9BrHfZhBrEZ1Je5BaQYvBN7CoBzJVJyBmBRgCKyEkC1DNUoBoCYnDTnC0BvFG9CPpBY4HmB0FAWczBL9COmEyBzGanGhBzDYuBQuCNtBwB+CTiCOrDU+BGzBcmCAhBSeO2CnBoCKIfkBIBgBjDc+CM-DOkBSmDAsGvCI5B5BDqD5CiCqCmCNwBqDwEhCW+BqDUuE5Cf2CuCDoCjBwCwB+BNmCOJyB6BO0BBIu5CmhHLDNKQEIk3Cu+HNAAKSDKqrC4lHJBLGCMODIynBuuKbFFAaGIilBkuKnBDPGuBCI+fmtKlBPBEYMKqhB2tKTBHCuBIgBCI-mOs1DDNzBQnBgBMioD4sI4CHUHpBCZFdGMurDytIlDB7BScEcDIHM+oDuuI7BENGGOsCHMHG1Pq1JHLREIzM2zJCJtBAESG11L0yIhCCuCKG0mH0+EpCsBASKkzD+wLNBGKEESCMo0D2zLFFDIEKKEQDGj8QsmDpBPqCaGynem0JnBDqBoCG2yLm8PnEK6CIGk0K+2P5DCOaGk+L+5PzGK0IUIwuKm1PrHEmDmBoGZI4kLm2PR3BrHEqByBGi1L4zP5EE8DcM93O3wJVAFiBQiDkBQuB3DIz2O38JVPD4B+BFO9wO3qK0EdmD3B1CI7BqBvCE3CiCiBzzNn3KgFT4CMMPpBXiCTuBrC5BapDMDqB7BOhBZkBhBtBGxBqB-BQU2BMt1OnxJ3B-BxBHeYRsB8CSOgwKgvC2CEgCVrClBxCHvCqBqBmBKgvLs+DPBAawBkCOfOm-KooFvBrB-DVBO8CeAcoDAOumIwoDQBBSWRBbnCqBMsBQ86HkiD0BXzCGFSYDZMEecJKq8J4hFHNTgBA0BYCK4tJk5FTBTmBUkBiBnBI68gB7oD1BDHgBMKG87gBjmDpCWuBeK68gBztDafLTnCSWgBQmygB18CMhC2BsBYjDVbhCJZsBL6EGq7gB5jDJmDW1CGm7gB5-CDLLwCOq2gBzkD2ClCtCTTwCnBOKmBcFQonfp1B7FiD-CkD2BLsC7BgCZyC7BJPMq4e5tBJTjCWhEoE0DxBgB1BKo1XgmByBbXNxCQgBeKhyO1vJlCH5BiDCiB8BaItzM-1KyEBjFhBXOgB3nOnuKITwCB2BrBnBlB7CZRMoBqB3BGHhBZCT0BrDkBwCcmCTKYOnjN14KzBbdW3BP7BItBwByGAM17N92KmBTsCMYnBjBN-F6BM-xOvgKLX1CAvBtBcmCsDOKh1Or6JvCHYiC6CTIRMzzO1iKIlBwBdd9BfCzBgDGptO9xIdRjBKOl+N1xKqCPXzBhCc-CNzByBqBiBGrvOxkKnBGbiBW7sOt1IzBnB2B5DXbhBA3DqEcODWwCQWyB6BZMtwOx9IfNpBEBQmBqCmBYG5rOm8ItCFgD0BK9iMwnJcDvBFSoBoDqBOwnWtsBtEVvCeciBoBE0FCUROr3e0LgBXvCgBcJOUNQYLOnldxuDcJAXfavBALiB0BIKh1hBl0CepBHX-BCvB2BIxvhB53C7CKbc6CDIopakuBNDBiBakBI0oc8yCRiBuBkBMHGy7iBx2DpDdqCmBIqihBr2DjCOGuBYCMo2gBnkEhCgBHQgBYZQwBBKqugBnjCtBRVOuBYcFG0rf3pCbB5CgCS2sf9zByB7BLlBsBfqBhE3DiEVkCKQXiBQ4yf9gCuCL0BpCzDUxBeJqBnBGCaI2xfl8BAbbSJiCUg6evzBc1BPTtBgBFkBzBLPO2B6BWHKpBIqzevxBjBqBKcyBdUjtiBrxInBZFWVDmBxBlBRVQOmB5BG4BUK8ugBn9JERlCIqB2BiBDQ86gB7kJTNoBJARvElB4BmCDqBkBCK+nbxnDlChBa2B8BOWVSu2an2CkBCb3BoBVLVtDQSQB2BwBkBG41ajnCNLyB2COsvZ-oCebxDGGWaEJkBccQswZjnCwCKyBc2BxBPdlDjC3C+BZ2CGsjW5iFrB2BByBIyjc36HRsBgBgCcpCIi-c97HcXNLrCSKg9cv4H8BtBCjBnBRjCuCWg8ar-GiCCmBX5CJrBhBvBS5CJrBcUcqEgByBFO48d9gFToBMoCmBkBRoBYQShCK0uXisCaKQpB7BAX6BMijYi7BEoDgCkDiCgFHtF7B1BO2qYm9B9ClBjBEXoBmCgCiBEwBZGyvX8gB1ClBmC0BKi7XmoBZBZwBuBQ0BbIyxY+9BnBqBGmBeaI+5X00CoBPVzBhBaKi7XmtCPvBRsBQ2BeKGwiYqwCSdxCyCMolY6sCgC-BCrBzD+C9B5BQiEKmpYm1ChBTbakB0CoBpBG26X69CTlCRsCKm3cnMqCTtBXjEFWwBIyme9hBVgCSUUpBKosdzQ1BApBmB2BSoBRKowdz+BsBMNtB1BUjBsCM6sdt6B0BNUxB5CKOQNkBIuwdx2BCNX4BYUK+5d-3BgCVEbxBInBgBK0-d3nCsBVpBHzBWRoBOkuahEmDPiDnCrBXvBGhBoCTLI2ua9J8IpBjERzEsBK2uZxKO3BhBPnCMdYI4yZnIrBMV8BoCIImyZ7EPP1CLQSYyxZA+CdMbhCNtC2B4BxBdTLcbNJUzBMYcO6iZ6MdDP2BWiB2BaSZNxBWq9Y-BWdPb4BnBXNbWfHCiBhBcGgBaNI+gZrK1DNfcyB0BSmqa1jBH1D1BF5B2BeKIkBZYaAuB4BO8oanoBrBxCXLVQEoCQCP2BI6+Z7kBPR6BmEDzBI4hZ9W7BTLOyCkBY8hYtcE1BbORtCsBlBrBPfzBfCLiBkB4BQ2DsBuBQy+X9gBRX3BOYyBF8BiCeM9BdpBI46X-hBtBkBUmBaRG8zYpPnBqCMWI0zYlL+BFpFXRUMitY1KsBAYhBxFZReSoBYiiYpHGrBmBeYTHVbLTOTjBDgCzB5BPgBUyBM04YmZXIWmBRQIqBgBzBGqxXrnBHfBoEI8xZ-zBPFwB0BgBHO60Z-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-EinHRHTciBaMJMg+E2nHPPRIIQSIIBKo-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-DgBoGYG-iK86N3CCCUIlhJ87LVXxCU0DkBMh+XgtJmBvBnC+BWeSRfLG9nYy1JjDuBuBFGruYk5JX+BuBlBGntXg1GiCJzBLIj4Oo8GdDeMIiDGtgT0qFFLgC0DGp-SwjFtBkECsCG1yQo5FpBBsCUQrlPy3ETRQHMUMPBvCnBCtB+CItrP+sE4BBOPzCOU1iP8hFhBYecCwC1B6B1CKyCA8CpCGnBZROtoOukEZpBnDAAYgBS4BHkBgBM5vO6qENFqCmCHmBUCClBSh-Oq-EoDlCHhDdiBWAK8BpBmBxCYOaG74OyyErCeGOK3zOivEZkBxBUSUlBwCI12Oo3ElBLSa-B0CS7lPu6EBxB5BhBVoBrBKNSoBEGsDuBVGl1PwqFEP1BiEO-jQ6mEvCZrBeqBAVoBSe4BJOxqPinFyDHjFlBxBmBmBViBQGcGr2Pk9EnBlBgCwCIz8Ls2CJTXegBsBOl8Ly6CFLnBIKaZKNoB4BROp9Lq-BzFLyCoBEiChBYyEYVhBMhvMylCGZTV-CSmBWkBRI-+Lq-CTDPwCkBTIp-LulDlBAK4B8BxBK9gMikDPJRUC8BoBRGvoOmsE6BTxCKG1tNsrCxBQfwBG3tfkuLpBSyCaKp8dglL5BXNKQcsCHI9yc65L6BHnDbPcKr7c61LZEUWiE0CaVGj9cu3LxBDmBUKr+Zi3KwBARpBvE8DiCROtlaojLyBlBpBnDvBJWsC5BsCuBSGlhak7KjC1BRuBI70Zo4KClBzBcEuBI19ZqhLnBIWsB2BpBO15Z2+KDhBfBpCeHYgC8B+BzBI79Zy-KzBScW2BHK-tZoxKbXpBUVJyBoBKxrZqsKlEqCOSmDlBmBnBGpiZwnKN8BmBQG-kb8yNxBEsBKK50PxSbFKyBcQiBLQ9jK9IVD0BoCAuBaqB8BWSZXlCK72J2BIJrBvBzCMOmBMx8JZ3BnBVUIYgBMiBBI-0JVtCEiCiBaPKl7JcBdjBMyBsDIhCKx0R5EpBSCU0BUQjBWt6RG+C7EVlBrBP5BEPcsC8BxB2BL2BhBEwBaMnjWy1FjC0BR0BiBPKdiBHKn9Vq1FPvBtBQSmCaIIr8Vu5EvBwBckDH5CI01N0-MpCOdkB0DJGmxf0uNtCmD2CuBO21B+1KHDTAJEEGSEMBIiqB8uKRAGGaE0Tl9Q67N+FcuDA2BXY4D-DOxD6B2DwBwGlBvD2BsBOvEI9B8BuCuBoGdtH+BuGmCgEHXWiDUkJUsDTiHrF9F7C8Dc-BrD2E8B8BFtBe4BYyBb0BQgCXBtB0Cf1BsBgByBsHhB-F6ByEyB6MdkE7BvFtDsGsCqEXVbvFZkDF7B7CmD2CoEYtCpCiDmBqD9BT0BsCc8HfsCfvBxB3CDpEzBgCAyDsBqCNsDagBLRzBhHnCgBF8BeeJdpC6C6CuG2BiJvBcZzK3CgIgBtBrB2BHoEsCsE5Bc7B-EI1HzB0EO+HXoDdCbzKM9DZ8DO2DTJ5B-IQ+Gf2BjBwHL5BZWzBmBMOTGkB0COtB5CkDwBQdmCKW7BDqBkDeTvBsCK+E1BtBNOdpEAsFRyBYuDbjEzC0Ea0DH0BckFvCtBRpCYrBHsDtB3BTpEUEjBsDlB9DDwBlB3BlBlDE5BmBIbtBJ+BHDtCxB7B5BkBxBHnBUQuB5B3BnFgE+FwDtDvBlFPiBoBvCN5FkDRTtBIQzBhEgBsE3ChBT-CI9D4B5BJqDXGpBgCTNpBqCQ6CnBrBRmD3BaxBMkB0CdCZ2BiBmDfgBTzBZ8CLbbpCByCzBiDAXVsBDiBlBdFKzCdBpDmDYjDwCjChDCK7B9GgDBXjBIvBuBJlBtHkEiB9B5E+BzCF6EpD8CPLP8GxCkEtCP7BzBH-G4B7GW1DgB9CmC-DBvDe9BSgBYvCJ-DmCsCEuBc7Cc5CCYgBhCN9F0DkBkB-DAdfNmBhCGrBmBvBLuB1BtGEJZ9Fd7HsBrBoBU4B0E0BGyBsJrBsCtCSiB3C6B+DDsHwB4CFtFoE2IwDwB8BwDyBxG4GnCNjBOAiC7BCad3BB7D2BeUpBKuBS1LlCG+BsEKWwBtEiBLY6BO3BEtBVlCOuBcxEOjBuClDB9EqCjCnBuDfFzB9DRpNoByEvBAX-DqBxETrFiBtEJ5JelCNrDWPgC-IrB7FwBnEyDkKXsEOxEoBxHQxEiBJ+FmHmGmGgCiLaoGZxGxCjE1D4CjFwHtD2KpyN8mQmTR5M3B6TegCUgDXsFGuCnC2JI2CpBvO1C-StB7MhCuYoB5d9GnHgB6C9BnLVqJFjFhCxGNlMkBdJ2GLWzBrNR3IUkI1BgHBJjBpZGsEbkKOiLzBtCpBzJF2HjBnE-BrNLN1C9DjBzLF5GsBoClB5EL+BPgGM0DVwEKoD9BqES+BtB7BjB3PvChB8B1EEhFuB8BxBrKDhCuBL-BrFLlI4BtBnBlEObcBnBzFEToCJlCrGOOkC8FwB+KWtF0BjCkC8HQqHvCqFTsGKqG4CWcrH7CtJGzBqC6F2BwCDpEMa6BhFzC9DF8B0BlGpB-DK0E2DqLc6KbwJqBpEPpMUGYgFNxK6DlHmBPyCmBMmQR2MrDyHPoCMxFErM+DqmBsDzLSuLgDtO9BvD3BzJpB7JJkEmBrHLrGjBtLIlCSgG0B2OuBxPVhMrCjJ4B6QU0JyBzOpBzOJhCc0EQ7CQyGiBsGGvFGjMd4DsBlJLnCWuW0CwGbuCS+JN7JwB4KuBmOpCSiBmTvCzSuD6EY3CW8HLdqBkOT3IuB6PBiKnCqCUnJqC+QA+K5B7EkB+DkBmFEwGnBbkB+GI",
        "u2EttSwgOkDC8E1CKhD8DrB+BhC6BGoBd7BJ7CWlBbqDL1FpC0DAwCbuEWvBVsGN9ClBlCE4ExCRxCgCnBiGmGsBCsG7CqBlDnDBIjC+F5EgF8B6D2D0B4DoBU8DAvBOyBuBpDgBF8DwRfuBRnCV4CPQfqFLzD9B0DFUlB9DnB-DBiC7BqBIJzB6E1CT9BtF5ClHpChH4D9BMlBNNNqCIoDxBmC9CzCQjCPhGoC9GJEfyEvBpI5EnEAjL2DbNvJSqCZMS0Gb+F1CkMdhG-FhEtBtDUObhDMlBetBHkBjB9BEgBjBbVjEVpHwBnCFvIoCc3B6BFVW0HzB9BZ+DcuFzB0BbCvB1EzB1FE0CtB5DHrBnBwBjBnEmB8Bbff3BFETxBC2BhB3D5B3DvFxBTF1HhBnBmElCHzCqB4C8FB2E5IpCvCyKgCoDDgLxC2EjC4D5CoLzC8CxBd1B+BqBmHE4FP4DfiBzBnBxD4BzCd9EqE3DtBpBoCDwFpDe3BxC1BqCmBsCF2EnDtC2CUsB8BsB8BhBczBiB8BxB2BqDiD5BwCnCoGUkCvBUSOvDkDiM8DsH2FOqE3B6ElCoCvIkESsBmEgDG8BsCTbUoBkC7BOcMtB4BkBW5BUoBiB1DCmE0ElD2BV6C4E6B2JxBGb6CauElBDS8F0BsGlCP3B0BQ4BRmBdjBRmCUuBNpBjBoBFRNgCjBkHR6BpBiDkBUlBnCxCSnCjGJ4FVevBTjCkCHlB1CXJZcpCnBoCNoDmByDEgCfezBZ-BnEzB+DeuC4CalBhBf8B0BQxCWsBqF4BoC8B2BZStBHuCgCoBkCI-Be6BUNgB4CPpCeDwBwCBbcmC0CgCLQTlCfiDKK-BiBQ+B9BnBZiBTwBKYbtDbwEEFnBuBCkBpBlEjCiCc8DArB1B5ClB6EckBjBmCLB7BpDX0DNLhBiEvBHhChHY4E1BnBVmDL3BZmCBMhBdJoCZmCOkBpBsBKNZsBhB1CzCsFyBOVyBDvCpC0DuC0BJsB9BsCN4CWaf2CZ7BnBzEflBjBtHrB-BtBzBK8BftBrBwKuEuEWrCECSyFH6BpCtCjBmBbiD2BsCG4D1CMrEnDTyDNFVtBGgCdBT-HnE-CCxGhB5JxGxEA1FdnBa-EOnDL1MQ1HV3CrB1C-D1FdMJtE-BzE9DtI0BmH5BSNpBnC-H7F5FvB7ElCjD9CtBFhCpB3BGmCjBzElCmH2CwC0DyGsD+JgDyG8FiEwC8N4E4GcoEP0D1BKV7BG0BdT1B1FvClEiB5EhBkCImDdwBvB6DkBJLmCNpBlCxC1BiDHPhBqChE8DNSLtBRoCfoGXJR2BFoDyBkBpB6BGcXOZjBN2CPnOhE5BIBnBtCgBTdNUXHCrBvHhFzBIdwBdLROLiCgC2C3BZMMuH8D6CcAQYFDhBqBXKoBwEcrJBwDiDhBFdcIblBhB7GzCtBUQUdPIV7BZ1CFxBUC3BYLnBdhETrBnBRYrBJPMPxB3BQKuB9CzD5BRHQLTFWfrBfSpBRhE7FsBpB3C5B+BT+B9C2COvB0BaBaXG3BtEdHkB9CrBE0BXNXYZzC3IR1GrDY+BTmBIjChCrC6BZV5DEoBpC3DhD5CEqB7DkCU8BmCmBtCnBV7B0BlDsBlBTlBYBGdxF-HJyBgCuDlBEBuClBPpBgBAgBwBGlBaZJiBcfMmBiBPDDaiBkBmBCXGaUlBKHZdCFXJQRjBdKcbHTRIiBrE5BwBCNiC5CpD8BDTVgBtBHoBgD3BhD0BHcfiE9BPpBdA7DiDwDjDwBTKpBbGJX9BwBgD7CXLtBuB7DW0DfkB1BiDC+C5GzCoFHlBiBnChCiBAZXIINdCjBVhBqBA1BkECB3BuB2BSXBlBvC7B-BKRafT7BUqDzB1B3B5BgBUXuBR4BKUJPTrFvBVaGnBpCxBjBjCDuBLzBvCC1CnBlC-CHgBJzBnDlCZEBbzChB1BCgBRVZrBgBWtBtB3BlBLIR9B3CSRdLPhC2B3GyEjILrBYpCd4BAkCPjBAwBdkB+ElMPjGlC3D9DRFiBoBJhBWxB8CnCevBmDaoBpBbGyChBDATVGzC+D+BkCvBcDzBjBamBwGvGwGlCiB1BHNd7FtBRSAOUPHYhCwBQiBfXpEuBiCCbQ7FdqBSBchBFVnBnBJGUhBZtCFsBMrBwCZ-B5EKxCN1BjBrDoBnBRPbuBV4CcOJdVmBVuBeKtBpCnBqBnBiDrBbjBPMbTLqBvEmCWVR5BnCgBxBhBrDgBcGTwBzBArC4BxBbMVjBF3FsBhEJJQWcNGVhBMXtF9BuBiBxBAIoB3BJahCrCxCzD-BrCdsBc3CHlBYsBxBzBXRQNtB-BJEPWGHTnCdchBdjChCaQhBoBJL1BW-C8B7CpDnKPhJV-BUlD6CtDT5BG8BpC8CwDlIyEpFiBpDmDpDbC6BZRQsDNsClBkCjC2F0BmEI4CqB+CISPFVsCNyBgBL4BZNGMsE8CKsCoBsBC6Da6CqD0B8FcyCgB8CG4EdMUjBEkCEqBhBAxC3D7EDpCxBrBIRuBGBPtBdARgBGlCrGpByBGgChBXdnCsBBIXjB7DORVxFxD5DBZ6BZMSJU8CxB2CqBqBX0DFuDE0CiBJOmDXmDSyClBaGRI0BJiDxCnBWbFCRiBBiBhB0BAde4BZqBxBXjBLSNNWPWxC7B3DPzCM1FXKIyBfpBUpBF1BRILnBaHKjBrBjCoDjGyDhEyCvBGrBeDJfgBT8BGVkBkC9BiDD6FwCuDuC+CLkBV2CDmEjCkGjGJdWBEsCd0BgE0CyBsCuCQH4BcgDhBN8CgEyCiCmDVlBbYR0BuDmFD2DyC4CkBc8BsDwBkCRY5B1B5BtDlBYrCoBjBRDchCnDnFiD5EsCWemBIoC3CkFJyBOkB4HyCae8BJDoBpCJT2BSqBoBQcZuBxDwCIwCR2C1Ba3BFlBgBnB6LcwCpCwElB4BGkEoC8CInDIJUkPUjDlBpDDsBvBJtBmBcuBzCUUOLBgBQAkClCFkBkBQ4BzB8BNsBnBtBpBtBtDpCAgClBkDkB+DGiGtDuChCiCxClB7F0B8C2CL4C7C+BdKhEqB8CyET8BRITBmBQOoGG+CP+BTV5C+B0CwCrBuDZ6DhDFhBUSgBbUpBHfiB6BkBzDUyBiCrBmDnMUFe1BkDhBMjDtC-B9C7DnD9BzClEDzBnBfLlBxBC1ClB8CRyBK0GiEKTPPuB-D6BzBwCmB4BTyCoBhC5FkBgByB0DsBS4BkCyBXWaXSEwBiCyCwDOcTDYiBA8CZmBlBwCL0D-BkBBanCyByBoCzBLNaKW7BrBrBUTsBoBMnBbHNfZ9D4B0BqB+CYDP-B0BuB+CQQY4CRqE-BqCIwChBqGYmDLoJrF2CjD0CpCiCXanB0DlB6DKkDXwBvCyBjFkBzFDnEhC-F3C5DffZCAflD9DrDjCzCzDAehCpFtDzEzBXDoBhBcfhBSXhCnEUFLzCILOOX7DkBxH-BnIKnDjDtDZnIrBhBvClFtCjCfhCT1BKhDtE9B1B1BIpBTf3FDlBwBRNElBnEVNI6BKlBU5EdFdUL3EhCZnBlDAzF3C-G-EMZ1BxBCWpBIPhBxBOIX6BV1BvBSTHvBZRoB5FNvFjBjD9C5B-ChDtD1G7DlF-GpFD4BiBHqBUyC6BWoCkBGImByBoBF2BcBEmB7CX3BkCchCXtCPQd1C7C3BrBlDM3BnDhG5E-DpC3DrC5BxEzB5EenDZlEuB9BuBjEFxDyDHmBQsD2BqBVkDGhDxBdZtDgBpDbVyBrCyEjCsCjCpBrD8BvCoCRBxDlE7EdlC9DlCpKvC-HdzEG-CgBG3CyBZZBUPJpCfNV7Be9CdrBvDrBjEJ1HmCDOnBNP7BgBlG6CdFhBeBgCGIahBK2CWiBhBCzCNVjCN7CqC-CfLRuEpBnDrBxCrCDtErCrCClCtDK1E7BjE9EStCyExD6FdOxC5CzB8BAYVrKpG3CtGlCXxCmCClB-BLsCBkBd7DjCVnCpBhBgBIgBjD1CRkDT0D9DpFUrCxBrH9BnBpG7BTtFyBvB4BUUqCEK5BUIKyB6CoBMsBfKxFpC1BhCjDsBgCgD4BJiCgB6DIvESpBV1BSxCpDrBE9BqByCaYsBXZlCNzCKxBsD2CZee0CP8CqBuBxBVjBgBYDuD9D0ByDlC3FvBtBwB5CYaUcHBmCtFqB3BsCwCERmBcW+EzDuB6BLgB7BjCpBkCwBDnEgC8BsBqCDnCqBGkB6CBxBkBgByC5B-CdUGgFiCY7CEV8CyEHgCfcKrBgBViCrB1B5BHzC2BYa6BVWSlCgBgCyBduCbELXjDeGuBvDlBWtBpBONe+EuDd6B2FUI2BgBUcJnB5DpCf0COS8BcIGzBvB7CUH0BmEAYhBQGsB8CakCT7BmBpBEIcIY8DyBMcEe5D2BK2BeIOuBP+BoB2BYCRqCQgBcAbyBcMsBlBRyCvBBPQ8C0BIerBlBxCkB5B1BrCCXGYgBlBMfwC8BoH0BiBkByD5BuEM+CnBkCAoCMesCEUgDWKuBkEmBsBFiBwCiDsB6FkCoDPuD6B4CzB2MI8B2BmBQiDnBwEiCuDsD6MLuD0BqDX6DkB2GnB+BGoBuBqBwBwIV4EK4FpB6IjGwElBuC7F0D7HmDxI+E1CmDvC2B5C6EYMI2C5DsG-B6BNwCxCqCV6C5C2ExDmJ7D8EvBsDpCqDlHuEDkBuBIKoB7CiGW4C2CkD6EkD8BiEVmDR-CTBEqB1BnCnEoDmBWCebqFmCuBS0BkBFnByB2CqDH8DmCoBoFuBIyBhBgBwBuBqBPB2DiBYmCG0BqBcgBDgBaIoB2B4BwDjBDDiBPXJ+BVHiBmBMgCP4DfsB4BwBrBwCUwC-EgGxBoDaGCgBccsCzBjCqCXTjBWBdT2B5C8B-CQxBfZpBOHtEtCAZ6CzD3BNdfxCJpBoEpB1BtBStB0C1CKPY3CClBNBjBxC2DjBKkB7B9BOZaYmBZmC-C+BnCWZiCpDkCAZmC5BlBrBtBqB9BStBuCmBmCBWvBegBSAUvEiErCmDjFiEQcyBRdwC-BKBVnBXlEWkBT5E8BnDQnEkCzFSvF0DrKoJ5CuBLJ2CpBjEkBIehBLVaXbsBNhCFhCpBxG-BlE0BxDMtCwBrCSvBuB5FmBnHgD1E6C-B+B7EUzE2B9CkDtGgDrDmElByCyCmBNiBjBM2B+BGqCrBarBqCAkCb8B5DyDrDoEjF2DuBVEa3CYhC+CuBBhE+BRgBvBLHOkBkB9BbjBcJ8BuB4BQLf4BnBkB1BBlBsCjCQnBgBbiCSqB1DWvGyGzFmKCqDxDiBbqBlBOnBX7EuCcxBRhDiCjH+EhE0B3CYEiBdY5BsBRc1DwC9BchCmBVcvCgBTT8BuBhB4B3F0BzBkCjEGpD6BvBWwBoFrFP-BlD1BlCuEnIgGXD1B8BAyE9BgE-DqCbqCVfhCNvByB5DyBRqB5C+BJU+CL2BSARuBTRwBVCsBkDxF4FxEyCboBBkCjBWLuCvBiBFuBhCoCLiBUYtBepBkCxCgG5D0ChCET4B9DS9C+BtFKfWDsDnBSHsBrCyB3DiEOoDlCctBsBViCK0BsC-B-BgDQK8EKrFQZ9BxCuBNNEwBUVFQ9EuEZuFpD2D6B6G9CuIuCwFsB6LLgE6ENvBY5DCGiCSjBMuBrBoB2BU1BQFRvBuE3B+BJyCyEpBkFDmBPmBOYzB-CnDsBKdBEQ8C6COfffU-BZGLTLYnBnBiCFmC0BJyCgBuBjBiBGTTKQgBxBgBgBMJyB3B2BZIXRAeXEFW4BGOWvCLSkCdrBlBLjDoBIciBdwBS5BMSmCTQzBrC1BBpCwB3BwCoBsBAuBnBnCzCBLeTjB5CGnCSuDW5DDcgBdGAmBVb1CJhE4B6B8CyEShEChCtBjBmBKoDoCiBoBIqDjC-CwCsBgCJMBfhD-B1BN9BjDzBqCgCgBUuBhClBsBuD-BPd+BvDuBRgBgCiBLbqCbyCAoBd3BqB9COPoBuBWhBMzBP7BzC7BhBlC8B1CiB8ByCyCU5CJlCwBQwB+EgFbDTYxBjDEmFhB7FjCnB9BMnBqC8BcrCgEUa1EpBhBhChBERkBqCyC6BKjCG5BkB9BmC9BaDgBhEWjB+CUM2CZzC0BmCKpCIfP9BuBe6ChC5BxDsBzDiGbrByC9F-CgBhCBb0CqBQlBFZkBP3B3E0BNf6CLoBVNP0BDgBdDRpDX5FkChG2D7HoC0BiBAyBkBNI1BOqBuBE3CiBlG7BlGmBAsBzBd-HavHPHatEmBqBiCvD5BhEUuBiBzFQkBQxBkB0BejGtBpBQvBTnBQ0ByB1DfaFZjBrBJ4BlBnCXoDSgBT9ChDnFCZWnBjCVeNhBtBGlBpBxCB-B9BxBKCLxDJpBQOYgDamCyBvCXvCa6CiDI6C4F8BwIbhG6B8DiCtDrB1DGrCV7E5BDfnDrBTlB3BTpCMoChBAZtDfmBJNP1BJJQvBRpDhD4EnBDpBpF5CIb3Eb5E5CjEpBIftBlBhFrBbf5CHUN-CPbZ2BVnBXVUnBlBxEjBbjBVqBxE7BnEd3BBKgBqBA-BQtD-C-BRvBoBHxBnBJxBWBbpBPM4BqCQyHuEgDWGN6BIVTqBbSY0CLxBoBwB8B0IyDwBREyBkC0B+CuBuCDvBiBSqC0Cc7BMFiBuDgCgBuChCxBxG1B9BwBOemCDjCWzBfZIEpDfHvEmDxBR3CuBxFxBVZ7EF0CeNuBeSjCIe4C1DqE+CwClBCrDzCeNHpBrIjB1EiDvCWGS-BIsDmCiDXJjBqCkB2BjB+BiBhDSgCKfOvBV-GOwBkBxCMCUVflBB5BwBCoB7BCDUoCK1BU+COZc6B6BiCqBoCBPQyBanBRB8B0CWFmB+CGgCXXVwBSqBLmEsBkC0B+BPsEK4CuBfoDjDkBiEyB5ByBvGxBrD7BhD2BMtBxDiB9IXnGWjCeMoBlDuBwCBiCgBvHWpEwByKgD6EBdmBoI2BkFDxBCbnCiCbiLH+CwB2CRRc-EQ7DwCNQyBM6EhDwIHZmBjDMrDX7CecgCpLQ3DmD7H4C3I+ByCOiB8CqHBqHgBuMiIYN9BT2GcwF6BEzBuBJMsB0CEpEWwCgBqCSMZsIWgJuDAXyFhBxDlBkBRgF0BkDVXT2DRiGa6FPhBnBsERhBV2QK4J3B6LLwHjB4IcqL9C+NZmI1CqQxChBgB7CS+BUhCQ6EoCoECKoBqDhB5BzBqGkBwBoBoDGRQiCHwEsB8BB+CsByEH0BUcPhI7C9GX1E1BxEzC4BRnBS4ECbuBgFqBac6CCEP0BSSvBqFmD0HyBzBhBWToBKyDoC4DehDgBkBe4E1BkG1EyEnBmCQlBoB2DoCrBI2CYerC6BPnCzBcNiFGkD0CgGC+GfkF3B+HXoKlCqHNjBa2CEkFbuG5CbZlEAnCb7BtB8BPuQbuJW4FoB4CzB2DHmB1BwBkB8DjCAflDB4HpE5CkCDwByDT-E8FgBsB0IgBmEuCjBKpDXdfpGFVfpDD7CeyC+BuN+B+CR+BzCyEjBgBhBsGMmHrC6EJ6Ge0JVmDQrB0BsEnCgDR6BWJapDY5CL7C4C2CH2CObaoDD2CvBuDK5B1B2EqBvCzEuBvB0CKLboCDAdnGI8D1CvBgCgECc+BtCgDmB4BwEKiIuDlBCpBqCpBrBrDEoDgChBmB+DWZlBgCerBc7DLnCmBlBN1HyBlDyC0B2B0CIBc9CBf6C8C4BkDNee7CQmEiCgEQKx4P2pKlI8BmBcuEEqC5BKjsO0nN9FKbwB0HNQpBI3mP2sMmCvBxCX3D+BOvgQupMFrBrDhC5ClBnEJpB6BqD6COlxPimM0BfFrBjD3C5CuBC6BiC4BKvtUkiPjEIjFwD0DH4FnCK30SmmP0NJvB1BpPCxBmBKtpT8zPfzB9GkBCmB0FGKtxR+iPvCL3EYF+BsHdOzoS+0OFnC-FF9MuCiEyC2GmBiGpBQruVyrPkChCxKOlCX5DU5GNoCiBsM2BIxjXs4OhDLxDUgLkDMhyU4nOlKwD+BsBiIOyElBF1B0C-wTmuOoFrBqJgBkDNiBd9DhBoCVpDT7DlC8ESwD1BJZsDQcflCtBmBhDhGnB3DGbmBYxC7CbvDSxI4E7DiBlDBlG6CmDgC6FnC+EKQqB2BNxC6BoBOmDLrDenDP9DqBsDW8Cd3CkCiGCvBS0B3yQ83M0CoB0CvB2DR4JxD0BtCrBd0GOqDhC1E7BpIyBRsBvDSHctBDpIlF3ElBrC0DzIVsB+BoEwBX2C8BgGoDuCqChBLvBQ-4OgrN4DdXtEzDjBnHFnC4CiB0BqDiCYjxPqsO6HE4GhB4FzCWvBrKMrKb-BOnCuC3DWNuC4CKkCziT+9OU7D5BRgDROxB9BStBRqB5BrCONhBlNDxBkBiCMvDgBwJ6BnVlBpBSkE4BqHP3CK7CuBkCcxDW+BYqCF2JjDvBoByDGtFS2COpFqBsGW4FfkBsB6BtmU4vP8ErBOrBwFoBkEbRbqEE2CR2ChBhBzBsEtBXpB7GF-EoCzJMXYzHVhFSdoBsIB5CSiEWjFIIqB1EjBesB9EAGqBYQ4Dp+Ri7P6HrD4IPsCjCkEL-B+BoFJvB1BwELsBd-B9BgGKiCdiCc8D5B7LnCjE5BpBqCpBJM7ChBL1DUPtCzH0CmD5C5EiBlCDgCZ3BF7KgBjDekGQ3IOnCc+CGnGqBiK6B6HSvJQ9GfjBWlGVvDwB8HqBrIPpF0BjBsBoNRuCclHJjGkBoFK3DkBsBiBwMf7J4BqDqByKK5FuBuHE8DptS2gP0Gb7B-BqDiByKM6EjBvFHsNfZVvMGqNzCpCtByEX4BqB4Cd+COmBT4BcmIrBDayIYmEiBqEN6GQuLnBiFpCtFtBwEB0BTrDRxCOS-BvKV-EM7EqCB9BzFP9DUNR9BQpCTpQBVkC-BbRUxBJpClBlGMzCWSUxBhBzCCnF4DoB2DzFkDzNR5EuBuCS1HgBgDMnCiB2FUWn5S6qPgIbxCfwCd1BVlLflE4BwEM9GkB3B4C+FCSryVkoPoFFdV7GZwENJvBxNf9EiBLqC4BlyWwjP7ErBoDnB3CH2BpBrGftBxB3EaWwC1F7BejB3CpBjDqBKhCrCbjDF3CmCnCnBrEK7DPLqB9BFsCsBgGUuPsFiOGnBaqDQ0D5kVs7OyDL7BnBgFS+BpBuBkCyGNexBhDxD5GnB3EOhEJnCWhX-DlHG-D2BmJ0BqHI0DwB-GZtCQ9GbbmBsCgBtDCdlBjCIMlBxDVtCa-Bb1EoB5GM+BuBsHG8FmBhIRxEKoCaqLatID-BQ6CuB+IDvGUwBiB0DMiFJqCvBgHBqKhEoMHemB5FuB4CkBvF0BoJ6CoCPcpmSwvO+FlBiHIuElB7K1GhNCoEzBlD9ClHA3CuKwBMqET1CsBgBgBmB-gTozNoBG8FhCuD3CgDNhHnC1GOpF8BrCHnBalCNvBUGiBuDI6CgBRwBmDVfkCyCMmF3rW2lO8FM6B8BsDIoJ3B9DlCsBLmJoC5CmCiEF8H1CwDlFsCRkD0B5F0HqBwB4Ff4BQsGzB8I9IXnD6F1CkDXGe0GpC+BBYboDFM1CnCGbchBdpDezCZDhBnFSyChBN1BmE4BwCDmB3CvGnBhJWrBLrDKSgB5HWRmB7BM7E3C3FN9GxB7WlBhDmCNoChMQxFcpE+DqQ0BmMPqGQpNsC9NT-JIlE0BBc8OmCRSoEE5BM1Of5BQiDmBnFBxCWKuByE2B1BiBmCoBuF4BsQ8C2CNgBtByBrsXmvOqDSSjB0DsBuGBwM5DMjB1W-E1CjClER3CrEpFX3BKtIlC1F2DhI6BtDCsF6DEyByCUvBmBoGgEzF0DgUoBkM-BG5uSu5OpCkBoCOGjwP2kKzBMqCQWrtP2-KvBrCAgC-BjCzBLsBgC5CvBqDiEPnC2B0C+BjBG7zPq-KPQgDkBI78S8nO9BMuBmB0BXGvgT6xOtCDiCYIlmT2tOrEL5CS4KqBI-zOmrNnDkBWgB+BHG5qPy7LbB2CUIn-OmsMnEoBuBSgDjBIj1MgnMmCDBXzCAG3nMkjNlBA6CaItqNw4LbO4B4B2BbIz3N+mM1CK5C2B8EbIl1My-L3D4BgECYNGtoN0yN9BQ+BMMtwPm0NXfjDAOXhFkBqCWI1nP2zNBThFZ2BgBMhvPquNnBOiBa2FkCURtDlCInhPkwNrCamBiBoDNGt2M4iMadjCiBIl-Qm2N8BAKV3EQQprQo7MkDPTR7CIDY9BD5BoC8DfKn9QsnN5BUN0B0BqB4BZIlxQ85M1CkBJ0BuCfU9+Ti7OsBNxDfxED2BgB9FCmBW3CCVakKaI14T0+OrCEwEc8DBMjqU0+OiGZzBTxGDtB4BoDMKx7T0lPpEGNe8HJmBRK5wRm+O1CCvCqB0CW4CTIv4S+3OnFZLa6DcG1zS2xOrDOkCMKtnW+lP7CFpEoBiEgBuExBG3lW0-O-HK+FUK3qUg1O5EWsD4BkDLqBjBiGz6KkiKXd5CLGZoBFAb5FrGRvCgEkDEhBuBQ2CH-DnC2BKrBrBuEIIXWcX1CqF6CKnBaSoCEkCXKjB1DlC+BEXT0BJvC1B4GwBVtB9ClBIX7BNuBBrBrBmBbuCmCyCW3BrCDrBKJiBSiBsBarB7CxFpBM1BPBmDxC9BfIgCwDbgCnBU7B7CEetCf7C-C9CHfMGS2CcuEkD1DApBlBtDG0BSCuB1FzB5JiB7EfnBiBK0B8FoDnFIiCmBNTmBJgCgDyCRVSYepBGDamBeuBJbqBkDiFyBUXSyBgBCeoCgCiEwBkCTEWKryTiuNjBRnBKG0BoCTI9yT04N9BKDYoCPM90S6yNOlB5BFPqBPpBC0BGp4T4xNbkB+BXIx8T2sN7CS8Be4BPGrtUyrNlDe6CAG7hM2nLUZpCaa0qEq5LYDKCOLVFAHIFCFTAJGDIVKKOOimEq6LBJbALKDSKEGHMuoE83LTFFAAMMGUAKxyMq5LFN7BQTYmBCQ6gEo3LBDPBFEPABCSGQAMmnE23LRBJGQIMAEFSq7Em2MdFXEAMOGcEkBFGDVBMo7Fo0NlBFFEUYOBeLOgf49LRBNCEUICMCKJO0yB8rMpBCNIDE2BMOHALU+0B+tMVBNGgBI0BIEGGAKFAHDFQmuC87MPAAIKIOEoBCGDLFS0tC48MRACIQIIOOESFALHJYy7D82NcDQJSDCFPDVBXCNSTKBKQAmBwyE06NJN-BfbDTFhBETHnBBlBKjBUwBCYBOIeA6BGUDwBWQBYGW8hEi2NJDRBVENAJIAGQKgBGcBGBY+-E08N0BHUAaNOCDHpCJjBCTMhBCCEUKe0zE+4NERRJrBPEBlBHLEBQPFRGEMQKcGSB8BWQk2Ei5NlBHVGJIBQGISG8BTiB22C2qNMDmBADFNFbDVNnBBPHPGFLfDFSUOaAWSeEMixCmoNdJcoBWKKDDR+BstDgzNYLMEUAeJOBQTLJPDDLGNjBFnBBPIhBNfTPDAIXEdAGIaGGsBQI4BDGIDEbIEEWGSAgCs4D+1NQLQCQGWFDJdLVRZDNCXJnBXFLlDHbENIEGeCAISIGKMCUBWIKFEWmBYSGQACaOOQCkDwiDwsNCBcUeGCGMIESkBIePOPFRjBLdFpBbNBNEPAPJvBJTEAKLBRLdFVG7BV3BDRCAOiCcmDI+BkBQmBOMFIRCAMIM0BaeWQEQAQFDJXVjBRELQJEjBbVmBi-C8uNmBfJVZJhCBRGBGJCZHRBXGFKkBWcBWDOYiBDAWSASmmCu1MJFXEtBDRGOKqBMWAYNQ6f+4LAXRCHIFiBGIGAMLQ6qCm6MNFXABGGKQGSBGDGjuPy6OzDR+D+BG9-NqjPjFU0GHKr4IghQ5L2BnD+BuFGoJpBGz0Dy-PtEOXoBMhuD+yP1CX7DC-CaoHqBmDFG32DqnP9BqC8BUGj0Do7OlDuCqB2BIvwDq3O6DpC-HHlBgC0al7FoqQ+Z7B1mBhBHV+MawSH4LSiE3BmMR8FfzJ9BroBf9BVmCV0KW6QJsF7B+EOwCwBgLMW9C5LjF6VsFyNvBsIsC4LGqLZoGrBzMzCnGJJtBjOlBkFbtDjB7JPvIS5DjBT3B+ENoCtDrNnD3D9FeLwE0ByIlBEdpEYnDNsBhBoHtBsFIIvCpBT3LgB-GtBzDUzCRyEZuC7B2IJ2D7CDzD9FapH5BzDUqDfuEWa1C4CkC4CA2EjDbnBxFAtCb-CFjFaCiCrC1BmB9BgLbbnCvLrBvFa5FoCnDfnFyByEjC9HzBxHmByElBrGVqBNmMqBkCY6FCiNhDxB-EjLsCvDsD1M-B2BJ8JuBgB-B9CtBuDO+MlDabyCFnDnCMZYkBuDKuB9FrFNLwCxBzC-DC-DoB1DyDpImCvHMDT+HJU7BjGtBvKIyCRPnBnGzBqPEITjGvBNRyBHmCqBsJe0LpB2IBBTzEZDVjFJadvDAAdxFjBUR5D3B7EpBpRrC7DChCVnDKWZpCLtIsCiB5C9FhCvJ1HvDjBnEmBwB7B1E9BdkBbrBtCQpE3BxBYwE2DvFSyCZtCnCrCWgC7BpMd2DrBnCnB9BRlFKWtB+BKgD3C3DzB-EQuDjByCCOvCtBnB1BDjC5C5CChCcsDvB3BtBtGD+EdhBzCqB5B-CbwBTpCpF-BxBzFKgEZkBrCnBZ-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-B2DXgB3CuBLBRf5BlErCzCdhFhB-DL1EG3FiB5DGrFUpEqBpBJZBPMKI7BKzBC5BOXDhCQdOdWQOpDMjDCQFsBD8BVHPwChBAFODyBDIPHFIHmBJyBHNLVFXDMBeAsDR6BT6BjBURBRfzBPJZL0BtBajBGlBYHRJCdiBXuCRsBGkDlBqBlB4GlBoBQiCMUQBMVuBpBQ9BFxBI3DsCJeYAcKSkB0BEuCPgDtBwCDaNmDPoDbmBCSWqBQmCDGGfsB-CmCJUOemDeoCqB+EgByEwCuCT+DAgCTUNVZoBIUD0BZAuBuC2CL2BbgBrBOpBEPM6C2EFyBFQ5E4BNMcC0DZuGGiFTgF9DnHR1D3BHNIL8DfiC7B4DRqHkBqB4DgGUPsByCF0J6CiIsByClBgCarCakJuCqEBpEPa9ClEhB0HEsCRMiBkDoB8DQ6GTwGkCOLkFkB+B1B1B7B+DRiBoC2DE4C0B3E4D0E0BwU-BuE3BkNrCyIvD6EgE3DEpDmDtCUvDWfbsCuHbU3CDewBpBE4BoBuIwCgHgI8BEKTgLGmIrBvBnErEtDmFjDtBpEWjIqGhD5C7BNxCzH3E-CJiB3BjFfjCQ+BexCLvCgBtFLkBpB+EjBiNdyBQUuByI4C4ByCsEoCrCiEmBiCsDWsIY8ElDNpE4DpBmHEpIgBO4CkCOlCgEpKkCzDA5DdlFEnBSWsB9BsC4E8E5HsF0DyCoI6BnBmE0DBuBrBc3B9CjCuB9BrBrB6CfwHbkEIyEvBsEEpDQ3BwBxEIxGwBvCoCoFYoElBgEOhBkB5DE2G4B8FBsI5B0FpCiJAZ1BjElBfjEMnBqCiD4BMgBpClCnCwCZBmB2COwBoB1DuDsC0DhCmBtDMvDkC7HsBC8CzC4BgBkC8ceyKiBcN3HrCGVsFrBzEmCsHgB6CmBnG2CxDQwCakDXiCG-I6ByCiB6CbuCU2CuBpDMOUkEH2P8CsYgCtHAqCmBwOIkDL1ClBsFYBXqFceJoH0B+GpBtBtB6BkCrGkC2MK4ERlEYM2CkKoD4IsB0KnBmCbzL5BiJAiBTgHGiDTrGzCmIC8CsBqOEoIferBoEAIhC6DoB6BnC8BG5BlC-G0BmDzB4BIiDfhF1CnTrEFdhK-C5FN1D5BhDDxGpDyDM6E8B+HG8SoDJSpGHuD4BgFPOW0CD-BLiBb2EXiEIIqBmBJuCzBzBlBiCVhCzDkDb3CkBmEsDrCeuDQgIYuTViDV-CDFpBoI1BwMB+ERqBGrBW+DN8CwBnB6CgHW0G7BiEU8BrBgDsBuENwIpCjDpB0CFuBflFhBsFTAlClCBvHiCsHhE8BgByBjB7DP4FrD8EtBsBO0BpBsDe6GuGwGjDqGHsFsBqDCyLhDTU+CUtCK+BsBuDG2ClB6EKzBuCnCOmFwBpGFHiB8CiBoJS1B8B6HhBkJDiRzBDRhJG5DX8BR4OavEnCYoB9CSA5BrEBatBwFWuHoDkHD8GdoDzBhGTPV6GjBsDCjD5BuFe6DRmD1BhCH2Edia0BwIJmIxB6ClBqB5B3B3CsHzBalD2BX5C3CwBE+CmCF+C+DuBuGU2EGwDZuOVwGuB4C7CqGlB8B5B6FI8C8BzC6CzCKkCuBByB+MbwEdgBauIRiHIoGxBiMzBmHxCAtYnJ9C5EYtFoCrDFsEJkBbdNpGiB3BX1HfiHUsCY6BlBpBX6HkBIhC0BbmCPmBc8CnDIhBzBT2BjBKealByCfNjB+BvB5C5CtL4BKkB-BAcrB7CJ1NpExFThD9B1BMKflDbBVjL9DzB7CpCUnCqCtCgB5GF1Ff-FtDZYqBkD9HrCZzBzCsBzCfGQvCKrCxBR-ChHpFjBpC2CnC0BuB0Df5C1CC-CafkCFQ7C5BlBpBGpBgByC6BpCFjBRIb5ChBnC1DuC1EhDtBhDQnCLrElCtBxCmBhE3CWnFhC3BYcfXhDtCxDtInFtByCfiHxBoCtDyO0CsJuF2DakBd+B8DEsBsB6DB6FmDgE6D8LsGgCgCoK6CfW8C+BpBYyCmFuCkB6DTmBYjGqB5Gd9BjEwBlBhBZtBc9CJjK1F3DVqBuC1DNoD6F3EhBnCqB-GjB3DKtCXvCnBJpB1F1D1E7BnEtDb7BkFPoBRBhB7CJvBQ5Cb9BcjCBrD3BjDUtBX3EFpBoBkHc1FkCtFNmBOtGqBxDbabvCILfsBAtBVvBAtBe1EbhGmBhD5BjDwBvKAnEHrFrBxEjDhFlCjChD5CXrIvEhGlFtNtGhC1BKV2Dd+FIXpEYdoCIUqBXeqDUhCjBiDdzDvCsEK0DoCIb-B7BoBEyBiCH2CkEVuCS+CtBmD5CoE9BlB1BjCO0CxBZvCoCzBXzB3C7BxCjFUvEfhBP9F1BrDzEpDpClDxC-BxBnDhEvExFhEjEnE1BXzEnF-GzDpFxB5CkBxCAC2CnCpBMkBrBD9D9D5CGYbTlBhDd-C9CJpFpCZlF3D7FlCjBxDwCZsDvC6GjKDpGiBABTlC5ErEPNtBlCMJShCNNLQhB-BUQlBfhBdSQqBlC-BdOrBnB1BoC0BGJMYMhBAZiCgC0CXQ0BsBpB8BJoD9BADQiCwB6BLSZWYtByBIUtB2COMzBUxBbNa3BYxC1BJY-BSsBenDKsC2CgDarCYwBgDJwBzDuBbb5BuCvBhB7CINRzElBlDtBlC-B7BJFZhDbJmByDmBJWmBiBrDBBgByBUAoB4BW8CuD1C+CTXvDKpElE5G-CxCxDnEVzBgBzBTtB3CW1BmCvB+EJcRejCbpCkClB+CEYmB2C2BJMiDeyFpCgCBUQ4BXiCBrBhCOXjBXjBatBAvFlCvBESlBlBFN3BxBPLkBdFRPmBbpFnEzB5CGT2G-C4D5HDnCiDtBMrBmCrBWhBCXlBChCerCC5CwB-ChBoEIOfuFjDsBvC7CZ3D3CpCIzBd8BMchB+DiB0C-BwCVxDtCsCeQbJlCnBY1BZuBjBbDYPjBpBalCjCNXWlB5BpBFQXvB9BEhBhC9BlB1CpBLLwBVXXK6B5CzC3B-BOmBhB6BKPxCQnB3CMWrB9BDN3B1BRQRLZxDCPdhBBkBRIZ1CxCfATxBPYpBZhBOJnBtBTONfTNtBrBGvCjBpBKbZ7BUlCnBnBcTtB3BCObNTpCUYWvCmCA2BTFlBlBsB-BApCvCbLab7BbGrBftBoBGjBRLnCWjC5BzDJ5C7BfazBvCGPmBDLhBoBdhBtBvCCJWQI9B+CEqByBmCvBIhBiBEd7CTEehCIjB2BVAE1BjBMNZ3CLvCrBLrBlBV-CKOzBnBpBFvBrDlCnChG2B9C6DtDDtBVGkJ9IoBC+E9FgDvJFzDe-BEnCTeXTQzBRGK9CLKA3BfZJxBzF3CRjBzE-BxB0BLzBrBcXPaDEb7BAiCjBlBzB7CoC2CzDlBPtD4CiCxCClBlE9BtC7CjCFaePKGiFKqBmBQLiBtBabFvCqCtCYpBdNIJYkBsBlB0BjBtBnBBDuDrD0EJR3B4BFLlDoCjFHM8EnCczDrBO7BZnCGnDnCtEbxD-BxDQxG2DEerEcfGQYvB2BvGVKL0BTCDsBTHAZ0BxCiBB2C-BgDC8BvCsD7BmB9BmE3DyB1DRzFSxBB1DqClC+CnHTLnB0BChB7BApBXXsB9D+B9IuGAoCzDwEQKlBmC1BiKrB8CzC4CEuBhBWKcvBCTyBjBUFiBzBiBRoBXQffVKNsD8C8IbfTiEsB+BM4DcavBEMiDTEQUTiFhCyDJyBJhCHMB6ClBiDWApBqBTsGZceuDlCJjB0DlC8BMpCb-BjCpBvB2BahCvD1BpC5CRIKkChB1BvBBJoCRpBbNI6DzBzCrBNKkDgCyGf+DzBqDQCjBeFwCVtCrBarBkCSGwBfkBoBtCkCUa7CgBRFFjBZqBUWPCKmBvBnBMgBdsBDzBxCiDxBsCnBsHLJ-B0DzBvB1BH5B2CLwDHhB5BIgClBCbZPQdVdkBtCtCpDfMc2BzBbFUOmCVPNxCvBpBRmDEpCdlBzBeHsBDdPAU5BbAJSVfB2CTWL7CZJfeHbZELKc6CzBuBsBxBpB5B1BjBzDdvBzBYrDtBtCpC7BZIMLRR-DpBPCAmBxBZNhBmBSOJlEjDlEnF5CrB5C7CnFlDTrDjDtB9CC9BzDhCcnClBvB-Da1DN1BoBvEdsBTT4BxBVlEpCrENrDTbWGKbBvFpDLpCpEQvBuCb1CQvDftBrBZlDrD7B5CwBnD0DtBuDPgDUTI5BQAVsCdiB-C+HnDsExBkDxDiM1C0DdiCaAfiBMSdKjC2EjBoH3BsGasCHabhBFUCsBkBDnBQX+CsBoFP6ClByBWUXBkD6BxDJgB2BjBCGkB0BO9DIaPHTtB1BiBRInBtBpCnGzC7BA1DmCnHwHQeuBd0F4BiC2CDSddrBC7ClBnF6BvCoDoC4BtDxBL0BJVzBelBRDWRHxB6Bb2D9CUAqC1BmCpBCRTkCHxKbXZ3DsBjDJNblFKjCZXS5BRrCOXT1EkBdgBVZ7FiBxCLxBanGU9Cc5BqG9BiCpCOvBLvI9DlDmBrDGrG2DpB8B5CoBlDSvBsBrB4DlBcCmBnBSF2B-CkDT4BnDhBnD8BsBQXUpBVRnCrCT9COgB3ChBKxBtBiCF4EjJBjB4CtBLJuBzB0EnDbEoBpCJpBZCKdwEpHJ6DyB0D0BiB4BxBJrCY9CjBrCfLePVlB8BAgBROvB4BHqDkBmHPmCUyBWmCqDuHkGsB0CyBcVrEO9D2BtD0DtD8G7B0BEmBXkErFuCdD5B1CvE9CtC1CrEzBCIkBPB9BlCdvDUjEjG1BhBfVzChBjBzFdrBxBE1BrB3B5BPrEK7CxBtG5BjC7BDlDzF1CpM1DnE1DnEAzDtC7DlBhHZ7DnDzCA5DpBrCabHzByDK0ClBgCd6FPmBnBUIUSLNsCYsCbuE-BsCR+B9D0D1CmE9C4GnEmDlCY5C0DlBkCMqBfoCOuE3DgHrDgDrCUnCqDScXiCpMkR7CUTNmCsJtB5BjC5HjBzB7C6BlDoDXyCxCsDd6CpBjCwB9BMtCyFtGA5B8B1CWpD2HxN2DrDvBDHboBlFqBpBgCVgE5DM1CiC-CANVMBXKrF4BjI6CzB4B9BQI6BrBkC-DuCtJqBtC4BxCOmCkC7CkGtCgD-D2DtCerCYC4BnCiBJGSQP2B5CMjBNfrD5BfjBXCEN8DO4BrByCxD2C9BkEFwFwC2ERmF0C+BLsFqBiDJyG0BoE6C8CdhBhDMnEVrBgBWmBfhBI3BRV1FvE1HxBvBjBhD3CpEjB5D1GtKhMzMhHlEvH9F7KtL1DzFtCPJVLIGhBVnBhBdnCRf7DzBhCpCzFzBlB1C3IOzBoEpEzBjDA1BcDCnBb1CejDmBxBcvEJRkElCsB9BXVWLnBjDalEHhDSdbjCaAGjHYRNhCQYSJE-BrBhCLlCzD3ElBLKd3EpD7F1B9DhCxDzCrD7EbKDbtCZzFjF7BWWXJhE2BjC6BnFK1EMJQiCQjBJnCS7BpBnFiBDTlC5C-CnK5DvDrCnBnC0B1BUmBL1ElDtKvGvFxIjMvJjI5GzE5FvC7DEvB7BxDOhBnBtBAzFkB1CRvEO7BL7C7B-EA7CRlDhCvEiBGatBc1BBP4BrBBNzBJKPuBckBHiBzDyFYYeHqByBX4ErFkI5D+IzBqC3EmErC0DpB4DC4BhBmBZiIjCmFT2HYgBLoCpGyJ3B0EtE6HzC8CzB+CFyN2BgCqD+MmCyCQyB4C0B2BwCgB2GZ0CtC+DhC+FoCoCEgCnDkHH4BrDmF+E0B7DbpBmBPkBE+BvC2E9I4J9DsDkCP3CkB-B+CkBLAOpBMtBoD4B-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-DvE4DvCerDmBgClBnF2BnCiExE4C-BgElFgCrBwCPmBrB5CI3CtBf-CIzBvBlCVaf5BW9FqB5BgGlBwCvC2D1B2GX8J+BeAvBP6BFd+GKsGhB0BnCajBPQmCoCLZYEwBjDQKrBvB4BNmCqBgEqBrB+CAyBhBmDILcqCICoB5D6CjC6D1DHlBVf1BIlDrCqEauFrEW3B6B-BCA+B9CuEzDsBgBqBiHRpDuCyC4CqGI6EN1CwBqC8DP6BWmBxB4B3CIjCf-F4B"
    };
}
