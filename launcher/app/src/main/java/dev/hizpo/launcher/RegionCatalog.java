package dev.hizpo.launcher;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-Java catalog of split downloadable countries and regions for Offline Map v2.
 *
 * <p>Polygons are non-overlapping within each country (sharing seam vertices along internal borders),
 * while {@link #enumerateTiles(Region)} pads extraction by {@link #BORDER_HALO_TILES} (+2 z14 tiles)
 * so driving across any region boundary preserves a complete {@code 3 x 3} tile neighborhood.
 */
final class RegionCatalog {
    static final int ZOOM = MvtDecoder.ZOOM; // 14
    static final int TILE_MAX = (1 << ZOOM) - 1;
    static final int BORDER_HALO_TILES = 2;
    private static final double MAX_LAT = 85.05112878;

    static final class Region {
        final String id;
        final String countryCode;
        final String name;
        final String subtitle;
        /** Interleaved [lat0, lon0, lat1, lon1, ...] polygon vertices. */
        final float[] latLonPoly;
        /** Pre-projected Mercator [u0, v0, u1, v1, ...] in [0, 1]^2. */
        final float[] uvPoly;
        final double labelLat, labelLon;
        final double labelU, labelV;
        final double minLat, minLon, maxLat, maxLon;
        final float minU, minV, maxU, maxV;
        final long estBytesWithBuildings;
        final long estBytesRoadsOnly;
        final long estWireBytes;

        Region(String id, String countryCode, String name, String subtitle,
               float[] latLonPoly, double labelLat, double labelLon,
               long estBytesWithBuildings, long estBytesRoadsOnly, long estWireBytes) {
            if (latLonPoly == null || latLonPoly.length < 6 || (latLonPoly.length & 1) != 0) {
                throw new IllegalArgumentException("Invalid polygon for region " + id);
            }
            this.id = id;
            this.countryCode = countryCode;
            this.name = name;
            this.subtitle = subtitle;
            this.latLonPoly = latLonPoly;
            this.labelLat = labelLat;
            this.labelLon = labelLon;
            this.labelU = lonToU(labelLon);
            this.labelV = latToV(labelLat);
            this.estBytesWithBuildings = estBytesWithBuildings;
            this.estBytesRoadsOnly = estBytesRoadsOnly;
            this.estWireBytes = estWireBytes;

            int n = latLonPoly.length / 2;
            this.uvPoly = new float[latLonPoly.length];
            double la0 = Double.POSITIVE_INFINITY, lo0 = Double.POSITIVE_INFINITY;
            double la1 = Double.NEGATIVE_INFINITY, lo1 = Double.NEGATIVE_INFINITY;
            float u0 = Float.POSITIVE_INFINITY, v0 = Float.POSITIVE_INFINITY;
            float u1 = Float.NEGATIVE_INFINITY, v1 = Float.NEGATIVE_INFINITY;

            for (int i = 0; i < n; i++) {
                double lat = latLonPoly[i * 2];
                double lon = latLonPoly[i * 2 + 1];
                if (lat < la0) la0 = lat;
                if (lat > la1) la1 = lat;
                if (lon < lo0) lo0 = lon;
                if (lon > lo1) lo1 = lon;

                float u = (float) lonToU(lon);
                float v = (float) latToV(lat);
                this.uvPoly[i * 2] = u;
                this.uvPoly[i * 2 + 1] = v;
                if (u < u0) u0 = u;
                if (u > u1) u1 = u;
                if (v < v0) v0 = v;
                if (v > v1) v1 = v;
            }
            this.minLat = la0;
            this.minLon = lo0;
            this.maxLat = la1;
            this.maxLon = lo1;
            this.minU = u0;
            this.minV = v0;
            this.maxU = u1;
            this.maxV = v1;
        }

        double estimatedMb(boolean includeBuildings) {
            long bytes = includeBuildings ? estBytesWithBuildings : estBytesRoadsOnly;
            return bytes / (1024.0 * 1024.0);
        }
    }

    static final class Country {
        final String code;
        final String name;
        final List<Region> regions;
        final double centerLat, centerLon;
        final double minLat, minLon, maxLat, maxLon;

        Country(String code, String name, List<Region> regions) {
            this.code = code;
            this.name = name;
            this.regions = Collections.unmodifiableList(regions);
            double la0 = Double.POSITIVE_INFINITY, lo0 = Double.POSITIVE_INFINITY;
            double la1 = Double.NEGATIVE_INFINITY, lo1 = Double.NEGATIVE_INFINITY;
            for (Region r : regions) {
                if (r.minLat < la0) la0 = r.minLat;
                if (r.minLon < lo0) lo0 = r.minLon;
                if (r.maxLat > la1) la1 = r.maxLat;
                if (r.maxLon > lo1) lo1 = r.maxLon;
            }
            this.minLat = la0;
            this.minLon = lo0;
            this.maxLat = la1;
            this.maxLon = lo1;
            this.centerLat = (la0 + la1) * 0.5;
            this.centerLon = (lo0 + lo1) * 0.5;
        }

        long estimatedBytes(boolean includeBuildings) {
            long sum = 0L;
            for (Region r : regions) {
                sum += includeBuildings ? r.estBytesWithBuildings : r.estBytesRoadsOnly;
            }
            return sum;
        }

        double estimatedMb(boolean includeBuildings) {
            return estimatedBytes(includeBuildings) / (1024.0 * 1024.0);
        }
    }

    private static final List<Country> COUNTRIES;
    private static final List<Region> ALL_REGIONS;
    private static final Map<String, Country> COUNTRY_BY_CODE = new HashMap<>();
    private static final Map<String, Region> REGION_BY_ID = new HashMap<>();

    static {
        List<Country> countries = new ArrayList<>();
        List<Region> allRegions = new ArrayList<>();

        // Sweden (7 non-overlapping regions; ~125 MB +3D buildings / ~63 MB roads-only)
        addCountry(countries, allRegions, "SE", "Sweden",
                reg("se_skane", "SE", "Skåne & Blekinge", "Malmö, Lund, Helsingborg",
                        new float[]{
                                56.45f, 12.20f, 56.45f, 13.80f, 56.45f, 16.50f,
                                55.90f, 16.10f, 55.32f, 14.30f, 55.30f, 12.75f,
                                55.85f, 12.60f, 56.30f, 12.20f
                        },
                        55.90, 13.85, mb(13), mb(5), mbF(45.4)),
                reg("se_west", "SE", "West Coast", "Gothenburg, Borås, Halland",
                        new float[]{
                                56.45f, 12.20f, 57.20f, 11.75f, 57.70f, 11.40f,
                                58.95f, 10.90f, 58.95f, 13.80f, 58.50f, 13.80f,
                                56.45f, 13.80f
                        },
                        57.72, 12.48, mb(21), mb(8), mbF(75.4)),
                reg("se_east", "SE", "Småland & Gotland", "Jönköping, Linköping, Kalmar, Visby",
                        new float[]{
                                56.45f, 13.80f, 58.50f, 13.80f, 58.50f, 17.50f,
                                58.20f, 19.60f, 56.85f, 19.20f, 56.15f, 16.80f,
                                56.45f, 16.50f
                        },
                        57.55, 15.60, mb(20), mb(7), mbF(67.9)),
                reg("se_stockholm", "SE", "Stockholm & Mälardalen", "Stockholm, Uppsala, Västerås, Örebro",
                        new float[]{
                                58.50f, 13.80f, 58.95f, 13.80f, 58.95f, 14.30f,
                                60.25f, 14.30f, 60.25f, 19.20f, 59.30f, 19.60f,
                                58.50f, 17.50f
                        },
                        59.42, 16.95, mb(28), mb(10), mbF(110.6)),
                reg("se_central", "SE", "Central Sweden", "Karlstad, Falun, Gävle",
                        new float[]{
                                58.95f, 10.90f, 60.15f, 12.40f, 61.20f, 12.60f,
                                61.95f, 12.00f, 61.95f, 18.00f, 60.25f, 19.20f,
                                60.25f, 14.30f, 58.95f, 14.30f, 58.95f, 13.80f
                        },
                        60.55, 14.80, mb(23), mb(16), mbF(146.3)),
                reg("se_norr_s", "SE", "Norrland South", "Sundsvall, Östersund, Umeå",
                        new float[]{
                                61.95f, 12.00f, 63.10f, 11.95f, 64.40f, 13.50f,
                                64.40f, 21.80f, 63.60f, 21.20f, 62.30f, 18.40f,
                                61.95f, 18.00f
                        },
                        63.15, 16.40, mb(13), mb(11), mbF(124.9)),
                reg("se_norr_n", "SE", "Norrland North", "Luleå, Skellefteå, Kiruna",
                        new float[]{
                                64.40f, 13.50f, 65.20f, 14.30f, 66.50f, 15.20f,
                                68.45f, 17.90f, 69.08f, 20.55f, 68.55f, 22.60f,
                                67.40f, 23.70f, 65.80f, 24.25f, 64.40f, 21.80f
                        },
                        66.75, 19.65, mb(7), mb(6), mbF(139.4))
        );

        // Finland (3 regions)
        addCountry(countries, allRegions, "FI", "Finland",
                reg("fi_south", "FI", "Southern Finland", "Helsinki, Turku, Tampere",
                        new float[]{
                                59.75f, 20.80f, 62.10f, 20.90f, 62.10f, 30.20f,
                                60.50f, 29.00f, 59.75f, 26.50f
                        },
                        60.90, 24.80, mb(42), mb(22), mb(190)),
                reg("fi_central", "FI", "Central Finland & Oulu", "Jyväskylä, Kuopio, Oulu",
                        new float[]{
                                62.10f, 20.90f, 65.80f, 23.60f, 65.80f, 30.20f,
                                62.10f, 30.20f
                        },
                        63.80, 26.20, mb(32), mb(17), mb(175)),
                reg("fi_lapland", "FI", "Lapland", "Rovaniemi, Kittilä, Inari",
                        new float[]{
                                65.80f, 23.60f, 69.05f, 20.55f, 70.10f, 28.00f,
                                68.50f, 30.20f, 65.80f, 30.20f
                        },
                        67.60, 26.40, mb(16), mb(9), mb(120))
        );

        // Norway (3 regions)
        addCountry(countries, allRegions, "NO", "Norway",
                reg("no_south", "NO", "Southern Norway & Oslo", "Oslo, Stavanger, Bergen",
                        new float[]{
                                57.95f, 4.50f, 62.00f, 4.80f, 62.00f, 12.40f,
                                59.00f, 11.70f, 57.95f, 8.50f
                        },
                        60.05, 8.70, mb(38), mb(21), mb(185)),
                reg("no_central", "NO", "Central Norway", "Trondheim, Ålesund, Molde",
                        new float[]{
                                62.00f, 4.80f, 65.50f, 11.00f, 65.50f, 14.50f,
                                62.00f, 12.40f
                        },
                        63.50, 10.30, mb(24), mb(14), mb(130)),
                reg("no_north", "NO", "Northern Norway", "Bodø, Tromsø, Alta, Kirkenes",
                        new float[]{
                                65.50f, 11.00f, 69.50f, 16.00f, 71.20f, 25.80f,
                                70.30f, 31.20f, 68.90f, 29.00f, 68.50f, 17.50f,
                                65.50f, 14.50f
                        },
                        68.80, 19.50, mb(18), mb(10), mb(140))
        );

        // Denmark (2 regions)
        addCountry(countries, allRegions, "DK", "Denmark",
                reg("dk_west", "DK", "Jutland & Funen", "Aarhus, Odense, Aalborg",
                        new float[]{
                                54.75f, 8.05f, 57.75f, 8.40f, 57.75f, 10.90f,
                                54.75f, 10.90f
                        },
                        56.15, 9.50, mb(14), mb(7), mb(65)),
                reg("dk_east", "DK", "Zealand & Copenhagen", "Copenhagen, Roskilde, Bornholm",
                        new float[]{
                                54.55f, 10.90f, 56.25f, 10.90f, 56.25f, 15.20f,
                                54.55f, 15.20f
                        },
                        55.55, 12.20, mb(11), mb(6), mb(52))
        );

        // Baltics
        addCountry(countries, allRegions, "EE", "Estonia",
                reg("ee_all", "EE", "Estonia", "Tallinn, Tartu, Pärnu",
                        box(57.51f, 21.77f, 59.68f, 28.21f),
                        58.65, 25.00, mb(14), mb(8), mb(65)));
        addCountry(countries, allRegions, "LV", "Latvia",
                reg("lv_all", "LV", "Latvia", "Riga, Daugavpils, Liepāja",
                        box(55.67f, 20.97f, 58.09f, 28.24f),
                        56.95, 24.60, mb(16), mb(9), mb(75)));
        addCountry(countries, allRegions, "LT", "Lithuania",
                reg("lt_all", "LT", "Lithuania", "Vilnius, Kaunas, Klaipėda",
                        box(53.90f, 20.95f, 56.45f, 26.84f),
                        55.20, 23.90, mb(18), mb(10), mb(85)));

        // Germany (2 regions: North & South)
        addCountry(countries, allRegions, "DE", "Germany",
                reg("de_north", "DE", "Northern Germany", "Hamburg, Berlin, Hannover, Bremen",
                        box(51.20f, 5.87f, 55.06f, 15.04f),
                        52.85, 10.50, mb(145), mb(72), mb(580)),
                reg("de_south", "DE", "Southern Germany", "Munich, Frankfurt, Stuttgart, Cologne",
                        box(47.27f, 5.87f, 51.20f, 13.85f),
                        49.30, 10.20, mb(145), mb(73), mb(590))
        );

        // Poland (3 regions)
        addCountry(countries, allRegions, "PL", "Poland",
                reg("pl_north", "PL", "Northern Poland", "Gdańsk, Szczecin, Olsztyn",
                        box(53.00f, 14.12f, 54.84f, 23.50f),
                        53.90, 18.60, mb(55), mb(29), mb(230)),
                reg("pl_central", "PL", "Central Poland", "Warsaw, Poznań, Łódź",
                        box(51.10f, 14.50f, 53.00f, 24.15f),
                        52.10, 19.40, mb(60), mb(32), mb(255)),
                reg("pl_south", "PL", "Southern Poland", "Kraków, Wrocław, Katowice",
                        box(49.00f, 14.80f, 51.10f, 24.15f),
                        50.15, 19.50, mb(55), mb(29), mb(235))
        );

        // Benelux
        addCountry(countries, allRegions, "NL", "Netherlands",
                reg("nl_all", "NL", "Netherlands", "Amsterdam, Rotterdam, Utrecht",
                        box(50.75f, 3.36f, 53.55f, 7.23f),
                        52.15, 5.30, mb(35), mb(18), mb(140)));
        addCountry(countries, allRegions, "BE", "Belgium",
                reg("be_all", "BE", "Belgium", "Brussels, Antwerp, Ghent",
                        box(49.50f, 2.55f, 51.51f, 6.41f),
                        50.55, 4.45, mb(24), mb(12), mb(95)));

        // United Kingdom (3 regions)
        addCountry(countries, allRegions, "GB", "United Kingdom",
                reg("gb_south", "GB", "Southern England & Wales", "London, Bristol, Cardiff",
                        box(49.96f, -6.50f, 52.60f, 1.76f),
                        51.45, -1.40, mb(85), mb(42), mb(340)),
                reg("gb_north", "GB", "Midlands & Northern England", "Manchester, Birmingham, Leeds",
                        box(52.60f, -5.50f, 55.20f, 0.20f),
                        53.75, -1.80, mb(80), mb(40), mb(320)),
                reg("gb_scotland", "GB", "Scotland", "Edinburgh, Glasgow, Aberdeen",
                        box(55.20f, -8.18f, 58.68f, -1.70f),
                        56.60, -4.20, mb(45), mb(23), mb(190))
        );

        // France (4 regions)
        addCountry(countries, allRegions, "FR", "France",
                reg("fr_north", "FR", "Northern France & Paris", "Paris, Lille, Reims",
                        box(47.80f, 0.50f, 51.09f, 5.20f),
                        49.10, 2.50, mb(85), mb(44), mb(340)),
                reg("fr_west", "FR", "Western France", "Nantes, Rennes, Bordeaux",
                        box(43.30f, -4.79f, 49.70f, 0.50f),
                        46.60, -1.20, mb(75), mb(39), mb(310)),
                reg("fr_east", "FR", "Eastern France", "Lyon, Strasbourg, Dijon",
                        box(45.50f, 3.20f, 49.50f, 8.23f),
                        47.20, 5.40, mb(75), mb(38), mb(300)),
                reg("fr_south", "FR", "Southern France", "Marseille, Toulouse, Nice",
                        box(42.33f, -1.80f, 45.50f, 7.70f),
                        43.80, 3.30, mb(75), mb(39), mb(305))
        );

        // Spain (3 regions)
        addCountry(countries, allRegions, "ES", "Spain",
                reg("es_north", "ES", "Northern Spain", "Bilbao, Zaragoza, Barcelona",
                        box(41.00f, -9.30f, 43.79f, 3.33f),
                        42.30, -2.50, mb(60), mb(31), mb(250)),
                reg("es_central", "ES", "Central Spain", "Madrid, Valencia, Toledo",
                        box(38.60f, -7.50f, 41.00f, 0.50f),
                        39.95, -3.50, mb(65), mb(34), mb(265)),
                reg("es_south", "ES", "Southern Spain", "Seville, Málaga, Murcia",
                        box(36.00f, -7.50f, 38.60f, -0.50f),
                        37.40, -4.50, mb(55), mb(30), mb(230))
        );

        // Italy (3 regions)
        addCountry(countries, allRegions, "IT", "Italy",
                reg("it_north", "IT", "Northern Italy", "Milan, Turin, Venice, Bologna",
                        box(43.90f, 6.63f, 47.09f, 13.90f),
                        45.45, 10.60, mb(85), mb(42), mb(340)),
                reg("it_central", "IT", "Central Italy", "Rome, Florence, Perugia",
                        box(41.20f, 9.80f, 43.90f, 15.00f),
                        42.60, 12.40, mb(55), mb(28), mb(225)),
                reg("it_south", "IT", "Southern Italy & Islands", "Naples, Bari, Palermo",
                        box(36.65f, 8.10f, 41.20f, 18.52f),
                        39.30, 14.50, mb(50), mb(25), mb(205))
        );

        // Alpine
        addCountry(countries, allRegions, "AT", "Austria",
                reg("at_all", "AT", "Austria", "Vienna, Salzburg, Innsbruck, Graz",
                        box(46.37f, 9.53f, 49.02f, 17.16f),
                        47.55, 13.50, mb(45), mb(24), mb(185)));
        addCountry(countries, allRegions, "CH", "Switzerland",
                reg("ch_all", "CH", "Switzerland", "Zurich, Geneva, Bern, Basel",
                        box(45.82f, 5.96f, 47.81f, 10.49f),
                        46.80, 8.20, mb(32), mb(17), mb(130)));

        COUNTRIES = Collections.unmodifiableList(countries);
        ALL_REGIONS = Collections.unmodifiableList(allRegions);
        for (Country c : COUNTRIES) COUNTRY_BY_CODE.put(c.code, c);
        for (Region r : ALL_REGIONS) REGION_BY_ID.put(r.id, r);
    }

    private RegionCatalog() { }

    static List<Country> countries() {
        return COUNTRIES;
    }

    static List<Region> regions() {
        return ALL_REGIONS;
    }

    static Country country(String code) {
        return COUNTRY_BY_CODE.get(code);
    }

    static Region region(String id) {
        return REGION_BY_ID.get(id);
    }

    static long estimatedBytes(Region r, boolean includeBuildings) {
        return includeBuildings ? r.estBytesWithBuildings : r.estBytesRoadsOnly;
    }

    static double estimatedMb(Region r, boolean includeBuildings) {
        return r.estimatedMb(includeBuildings);
    }

    static boolean containsPoint(Region r, double lat, double lon) {
        if (r == null) return false;
        if (lat < r.minLat || lat > r.maxLat || lon < r.minLon || lon > r.maxLon) return false;
        return containsPointInUv(r, lonToU(lon), latToV(lat));
    }

    static boolean containsPointInUv(Region r, double u, double v) {
        if (r == null) return false;
        if (u < r.minU || u > r.maxU || v < r.minV || v > r.maxV) return false;
        float[] poly = r.uvPoly;
        int n = poly.length / 2;
        boolean inside = false;
        for (int i = 0, j = n - 1; i < n; j = i++) {
            double xi = poly[i * 2], yi = poly[i * 2 + 1];
            double xj = poly[j * 2], yj = poly[j * 2 + 1];
            if ((yi > v) != (yj > v) && u < (xj - xi) * (v - yi) / (yj - yi) + xi) {
                inside = !inside;
            }
        }
        return inside;
    }

    /** Enumerates sorted z14 tile keys inside {@code r} plus the {@link #BORDER_HALO_TILES} (+2) overlap halo. */
    static long[] enumerateTiles(Region r) {
        return enumerateTiles(r, BORDER_HALO_TILES);
    }

    /** Enumerates sorted z14 tile keys {@code (x << 20) | y} inside {@code r} padded by {@code haloTiles}. */
    static long[] enumerateTiles(Region r, int haloTiles) {
        if (r == null) return new long[0];
        int halo = Math.max(0, haloTiles);
        int worldTiles = 1 << ZOOM;

        int rawMinX = MvtDecoder.lonToTileX(r.minLon, ZOOM);
        int rawMaxX = MvtDecoder.lonToTileX(r.maxLon, ZOOM);
        int rawMinY = MvtDecoder.latToTileY(r.maxLat, ZOOM);
        int rawMaxY = MvtDecoder.latToTileY(r.minLat, ZOOM);

        int x0 = Math.max(0, rawMinX - halo);
        int x1 = Math.min(TILE_MAX, rawMaxX + halo);
        int y0 = Math.max(0, rawMinY - halo);
        int y1 = Math.min(TILE_MAX, rawMaxY + halo);

        int w = x1 - x0 + 1;
        int h = y1 - y0 + 1;
        boolean[] core = new boolean[w * h];

        float[] poly = r.uvPoly;
        int n = poly.length / 2;
        double[] px = new double[n];
        double[] py = new double[n];
        for (int i = 0; i < n; i++) {
            px[i] = poly[i * 2] * worldTiles;
            py[i] = poly[i * 2 + 1] * worldTiles;
        }

        // 1. Scanline fill tile centers inside polygon
        double[] xs = new double[n];
        for (int ty = y0; ty <= y1; ty++) {
            double cy = ty + 0.5;
            int hits = 0;
            for (int i = 0, j = n - 1; i < n; j = i++) {
                double yA = py[i], yB = py[j];
                if ((yA > cy) != (yB > cy)) {
                    xs[hits++] = px[i] + (cy - yA) * (px[j] - px[i]) / (yB - yA);
                }
            }
            if (hits >= 2) {
                // Insertion sort small intersection list
                for (int i = 1; i < hits; i++) {
                    double key = xs[i];
                    int k = i - 1;
                    while (k >= 0 && xs[k] > key) {
                        xs[k + 1] = xs[k];
                        k--;
                    }
                    xs[k + 1] = key;
                }
                int rowOff = (ty - y0) * w;
                for (int i = 0; i + 1 < hits; i += 2) {
                    int sx = Math.max(x0, (int) Math.ceil(xs[i] - 0.5));
                    int ex = Math.min(x1, (int) Math.floor(xs[i + 1] - 0.5));
                    for (int tx = sx; tx <= ex; tx++) {
                        core[rowOff + (tx - x0)] = true;
                    }
                }
            }
        }

        // 2. Supercover mark any tile touched by polygon boundary edges
        for (int i = 0, j = n - 1; i < n; j = i++) {
            markSegmentTiles(px[j], py[j], px[i], py[i], x0, y0, w, h, core);
        }

        // 3. Separable Chebyshev dilation by halo tiles
        boolean[] finalMask = core;
        if (halo > 0) {
            boolean[] horiz = new boolean[w * h];
            for (int rIdx = 0; rIdx < h; rIdx++) {
                int rowOff = rIdx * w;
                for (int cIdx = 0; cIdx < w; cIdx++) {
                    if (!core[rowOff + cIdx]) continue;
                    int lo = Math.max(0, cIdx - halo);
                    int hi = Math.min(w - 1, cIdx + halo);
                    for (int k = lo; k <= hi; k++) horiz[rowOff + k] = true;
                }
            }
            finalMask = new boolean[w * h];
            for (int rIdx = 0; rIdx < h; rIdx++) {
                int rOff = rIdx * w;
                int loR = Math.max(0, rIdx - halo);
                int hiR = Math.min(h - 1, rIdx + halo);
                for (int cIdx = 0; cIdx < w; cIdx++) {
                    if (!horiz[rOff + cIdx]) continue;
                    for (int rr = loR; rr <= hiR; rr++) {
                        finalMask[rr * w + cIdx] = true;
                    }
                }
            }
        }

        int count = 0;
        for (boolean b : finalMask) if (b) count++;
        long[] keys = new long[count];
        int out = 0;
        // Emit sorted by tileKey ((tx << 20) | ty) ascending
        for (int tx = x0; tx <= x1; tx++) {
            int cx = tx - x0;
            for (int ty = y0; ty <= y1; ty++) {
                if (finalMask[(ty - y0) * w + cx]) {
                    keys[out++] = HmapPack.tileKey(tx, ty);
                }
            }
        }
        return keys;
    }

    private static void markSegmentTiles(double x0, double y0, double x1, double y1,
                                         int minTx, int minTy, int w, int h, boolean[] grid) {
        double dx = x1 - x0;
        double dy = y1 - y0;
        int steps = Math.max(1, (int) Math.ceil(Math.max(Math.abs(dx), Math.abs(dy)) * 2.0));
        for (int s = 0; s <= steps; s++) {
            double t = (double) s / steps;
            int tx = Math.max(0, Math.min(TILE_MAX, (int) Math.floor(x0 + t * dx)));
            int ty = Math.max(0, Math.min(TILE_MAX, (int) Math.floor(y0 + t * dy)));
            int lx = tx - minTx;
            int ly = ty - minTy;
            if (lx >= 0 && lx < w && ly >= 0 && ly < h) {
                grid[ly * w + lx] = true;
            }
        }
    }

    static double lonToU(double lon) {
        return (lon + 180.0) / 360.0;
    }

    static double latToV(double lat) {
        double rad = Math.toRadians(Math.max(-MAX_LAT, Math.min(MAX_LAT, lat)));
        return (1.0 - Math.log(Math.tan(rad) + 1.0 / Math.cos(rad)) / Math.PI) / 2.0;
    }

    private static void addCountry(List<Country> countries, List<Region> allRegions,
                                   String code, String name, Region... regions) {
        List<Region> list = new ArrayList<>(regions.length);
        for (Region r : regions) {
            list.add(r);
            allRegions.add(r);
        }
        countries.add(new Country(code, name, list));
    }

    private static Region reg(String id, String countryCode, String name, String subtitle,
                              float[] poly, double labelLat, double labelLon,
                              long bldBytes, long roadBytes, long wireBytes) {
        return new Region(id, countryCode, name, subtitle, poly, labelLat, labelLon, bldBytes, roadBytes, wireBytes);
    }

    private static float[] box(float minLat, float minLon, float maxLat, float maxLon) {
        return new float[]{minLat, minLon, maxLat, minLon, maxLat, maxLon, minLat, maxLon};
    }

    private static long mb(long m) {
        return m * 1024L * 1024L;
    }

    private static long mbF(double m) {
        return Math.round(m * 1024.0 * 1024.0);
    }
}
