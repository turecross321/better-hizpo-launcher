package dev.hizpo.launcher;

import android.animation.ValueAnimator;
import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextPaint;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.OverScroller;

import com.google.gson.Gson;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Full-screen (1024 x 600) Offline Map v2 Coverage & Downloader modal. Renders an offline vector
 * basemap, optional Wi-Fi overview raster tiles, direct-tap split region polygons backed by compact
 * {@code .hmap} packs, live download progress, bundled test-drive routes, GPS position, 3D Buildings
 * toggle, and a collapsible Countries drawer with 1-tap full-country downloads.
 */
final class OfflineMapView extends FrameLayout implements Theme.Themed {
    private static final int W = 1024, H = 600;
    private static final float MIN_ZOOM = 2.0f, MAX_ZOOM = 14.5f, OVERVIEW_ZOOM = 5.2f, ZOOM_STEP = 1.2f;
    private static final double MIN_V = 0.05, MAX_V = 0.95;
    private static final double DEFAULT_VIEW_LAT = 59.50, DEFAULT_VIEW_LON = 16.50; // Nordics overview
    private static final long WIFI_POLL_MS = 3000L;
    private static final String PREFS = "offline_map_prefs";
    private static final String PREF_INCLUDE_BUILDINGS = "include_buildings";

    private static final int STATE_NONE = 0;
    private static final int STATE_QUEUED = 1;
    private static final int STATE_PAUSED = 2;
    private static final int STATE_DOWNLOADING = 3;
    private static final int STATE_DOWNLOADED = 4;
    private static final int STATE_ERROR = 5;

    private static final class RegionVisual {
        final RegionCatalog.Region region;
        int state = STATE_NONE;
        float progress;
        String pillLabel = "";
        float pillWidth;
        boolean pillDrawn;
        final RectF pillRect = new RectF();

        RegionVisual(RegionCatalog.Region region) {
            this.region = region;
        }
    }

    // Static cache for bundled routes overlay (loaded once off-thread)
    private static final Object ROUTE_LOCK = new Object();
    private static List<float[]> cachedRouteUvs;
    private static boolean routesLoading;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final SharedPreferences prefs;
    private final OfflineBasemap basemap = new OfflineBasemap();
    private final BaseTileCache baseTiles;
    private final MapTileStore.RegionPackDownloader downloader;
    private TileCoverageIndex coverage = new TileCoverageIndex();

    private final RegionVisual[] regionVisuals;
    private final MapCanvas mapCanvas;
    private final BackPill backPill;
    private final StoragePill storagePill;
    private final BuildingsPill buildingsPill;
    private final Btn countriesTopBtn;
    private final WifiPill wifiPill;
    private final RoutesChip routesChip;
    private final MapToolBtn zoomInBtn, zoomOutBtn, gpsBtn, fitBtn;
    private final BottomDock dock;

    private Theme theme = Theme.DAY;
    private Runnable onClose, onCacheChanged;
    private Dialog clearDialog, countriesDialog;
    private CountriesSheetView countriesSheet;
    private final Set<String> expandedCountries = new HashSet<>();

    private boolean open;
    private boolean userMovedCamera;
    private boolean routesVisible = true;
    private boolean includeBuildings = true;
    private boolean wifiOnline;
    private String wifiLabel = "Offline · Wi-Fi";
    private String bannerMsg;
    private long bannerUntilMs;

    private double gpsLat = Double.NaN, gpsLon = Double.NaN;
    private boolean hasGps;
    private RegionCatalog.Region selectedRegion;

    private final MapTileStore.RegionPackDownloader.Listener packListener =
            new MapTileStore.RegionPackDownloader.Listener() {
                @Override public void onPackProgress(MapTileStore.RegionPackDownloader.Progress p) {
                    onDownloaderProgress(p);
                }

                @Override public void onPacksChanged() {
                    onDownloaderChanged();
                }
            };

    private final Runnable wifiPoll = new Runnable() {
        @Override public void run() {
            if (!open) return;
            refreshWifiStatus();
            ui.postDelayed(this, WIFI_POLL_MS);
        }
    };
    private final Runnable clearBanner = this::clearBannerNow;

    private void clearBannerNow() {
        bannerMsg = null;
        if (mapCanvas != null) mapCanvas.invalidate();
    }

    OfflineMapView(Context c) {
        super(c);
        setClipChildren(false);
        setClickable(true);
        setFocusable(true);
        setVisibility(GONE);

        this.prefs = c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.includeBuildings = prefs.getBoolean(PREF_INCLUDE_BUILDINGS, true);
        this.downloader = MapTileStore.RegionPackDownloader.get(c);

        List<RegionCatalog.Region> regions = RegionCatalog.regions();
        this.regionVisuals = new RegionVisual[regions.size()];
        for (int i = 0; i < regions.size(); i++) {
            this.regionVisuals[i] = new RegionVisual(regions.get(i));
        }

        mapCanvas = Ui.place(this, new MapCanvas(c), 0, 0, W, H);
        baseTiles = new BaseTileCache(c, () -> {
            if (open) mapCanvas.invalidate();
        });

        // Top bar (1024 px): Back (102) | Storage (304) | 3D Buildings (174) | Countries (136) | Wi-Fi (180) | Routes (50)
        backPill = Ui.place(this, new BackPill(c), 14, 14, 102, 48);
        backPill.setContentDescription("Close offline maps");
        backPill.setOnClickListener(v -> close());

        storagePill = Ui.place(this, new StoragePill(c), 126, 14, 304, 48);

        buildingsPill = Ui.place(this, new BuildingsPill(c), 440, 14, 174, 48);
        buildingsPill.setContentDescription("Toggle 3D buildings in downloads");
        buildingsPill.setOnClickListener(v -> toggleBuildings());

        countriesTopBtn = Ui.place(this, new Btn(c).label("Countries", Ui.text(Ui.BOLD, 14.5f))
                        .trailing(R.drawable.ic_chevron_down, 14).gap(4f).radius(22)
                        .card(new CardDrawable(22)),
                624, 14, 136, 48);
        countriesTopBtn.setContentDescription("Open countries and regions");
        countriesTopBtn.skin((b, th) -> {
            if (b.card() != null) b.card().theme(th);
            b.colors(0, th.fill, th.ink);
        });
        countriesTopBtn.setOnClickListener(v -> showCountriesDialog());

        wifiPill = Ui.place(this, new WifiPill(c), 770, 14, 180, 48);
        wifiPill.setContentDescription("Wi-Fi status");
        wifiPill.setOnClickListener(v -> {
            baseTiles.resetBackoff();
            DeviceControl.openWifiSettings(getContext());
        });

        routesChip = Ui.place(this, new RoutesChip(c), 960, 14, 50, 48);
        routesChip.setContentDescription("Toggle bundled routes");
        routesChip.setOnClickListener(v -> {
            routesVisible = !routesVisible;
            routesChip.invalidate();
            mapCanvas.invalidate();
        });

        int toolX = W - 14 - 52;
        zoomInBtn = Ui.place(this, new MapToolBtn(c, MapToolBtn.ICON_PLUS), toolX, 142, 52, 52);
        zoomInBtn.setContentDescription("Zoom in");
        zoomInBtn.setOnClickListener(v -> mapCanvas.zoomStep(ZOOM_STEP));

        zoomOutBtn = Ui.place(this, new MapToolBtn(c, MapToolBtn.ICON_MINUS), toolX, 204, 52, 52);
        zoomOutBtn.setContentDescription("Zoom out");
        zoomOutBtn.setOnClickListener(v -> mapCanvas.zoomStep(-ZOOM_STEP));

        gpsBtn = Ui.place(this, new MapToolBtn(c, MapToolBtn.ICON_GPS), toolX, 266, 52, 52);
        gpsBtn.setContentDescription("My location");
        gpsBtn.setOnClickListener(v -> centerOnGps());

        fitBtn = Ui.place(this, new MapToolBtn(c, MapToolBtn.ICON_FIT), toolX, 328, 52, 52);
        fitBtn.setContentDescription("Fit downloaded maps");
        fitBtn.setOnClickListener(v -> fitCachedBounds(true));

        dock = Ui.place(this, new BottomDock(c), 14, 488, 996, 98);
        refreshRegionVisuals();
        applyTheme(Theme.DAY);
    }

    void setOnClose(Runnable onClose) {
        this.onClose = onClose;
    }

    void setOnCacheChanged(Runnable onCacheChanged) {
        this.onCacheChanged = onCacheChanged;
    }

    boolean isOpen() {
        return open;
    }

    /** Convenience no-arg overload matching public contract. */
    void open() {
        open(Double.NaN, Double.NaN, false);
    }

    /** Opens the offline map modal centered on GPS (if available), downloaded packs, or Nordics overview. */
    void open(double lat, double lon, boolean hasGps) {
        this.hasGps = hasGps && !Double.isNaN(lat) && !Double.isNaN(lon);
        if (this.hasGps) {
            this.gpsLat = lat;
            this.gpsLon = lon;
        }
        open = true;
        userMovedCamera = false;
        setVisibility(VISIBLE);

        // Initial camera placement at overview zoom (z = 5.2)
        if (this.hasGps) {
            mapCanvas.jumpToLatLon(this.gpsLat, this.gpsLon, OVERVIEW_ZOOM);
        } else {
            TileCoverageIndex.Bounds combined = combinedStoredBounds();
            if (combined != null) {
                mapCanvas.fitBounds(combined, false, OVERVIEW_ZOOM);
            } else {
                mapCanvas.jumpToLatLon(DEFAULT_VIEW_LAT, DEFAULT_VIEW_LON, OVERVIEW_ZOOM);
            }
        }

        downloader.addListener(packListener);
        downloader.refreshInstalledPacks(() -> {
            if (!open) return;
            if (!this.hasGps && !userMovedCamera) {
                TileCoverageIndex.Bounds combined = combinedStoredBounds();
                if (combined != null) mapCanvas.fitBounds(combined, false, OVERVIEW_ZOOM);
            }
            refreshAllUi();
        });

        refreshWifiStatus();
        ui.removeCallbacks(wifiPoll);
        ui.postDelayed(wifiPoll, WIFI_POLL_MS);

        basemap.loadAsync(() -> {
            if (!open) return;
            dock.refreshState();
            mapCanvas.invalidate();
        });
        loadRoutesAsync(getContext(), () -> {
            if (open && routesVisible) mapCanvas.invalidate();
        });
        rescanCoverage(true);
        refreshAllUi();
    }

    /** Updates live GPS dot coordinates while the modal is open. */
    void updateLocation(double lat, double lon, boolean hasGps) {
        boolean valid = hasGps && !Double.isNaN(lat) && !Double.isNaN(lon);
        this.hasGps = valid;
        if (valid) {
            this.gpsLat = lat;
            this.gpsLon = lon;
        }
        if (open) mapCanvas.invalidate();
    }

    /** Closes the modal immediately, releases overview RAM bitmaps, and leaves downloads running in background. */
    void close() {
        if (!open && getVisibility() == GONE) return;
        open = false;
        ui.removeCallbacks(wifiPoll);
        ui.removeCallbacks(clearBanner);
        bannerMsg = null;
        if (clearDialog != null) {
            clearDialog.dismiss();
            clearDialog = null;
        }
        if (countriesDialog != null) {
            countriesDialog.dismiss();
            countriesDialog = null;
            countriesSheet = null;
        }
        downloader.removeListener(packListener);
        mapCanvas.stopAnimations();
        baseTiles.evictRam();
        Ui.hideNow(this);
        if (onClose != null) onClose.run();
    }

    @Override protected void onDetachedFromWindow() {
        ui.removeCallbacks(wifiPoll);
        ui.removeCallbacks(clearBanner);
        downloader.removeListener(packListener);
        mapCanvas.stopAnimations();
        if (clearDialog != null) {
            clearDialog.dismiss();
            clearDialog = null;
        }
        if (countriesDialog != null) {
            countriesDialog.dismiss();
            countriesDialog = null;
            countriesSheet = null;
        }
        super.onDetachedFromWindow();
    }

    @Override public void applyTheme(Theme t) {
        theme = t;
        mapCanvas.applyTheme(t);
        backPill.applyTheme(t);
        storagePill.applyTheme(t);
        buildingsPill.applyTheme(t);
        countriesTopBtn.applyTheme(t);
        wifiPill.applyTheme(t);
        routesChip.applyTheme(t);
        zoomInBtn.applyTheme(t);
        zoomOutBtn.applyTheme(t);
        gpsBtn.applyTheme(t);
        fitBtn.applyTheme(t);
        dock.applyTheme(t);
        if (countriesSheet != null) countriesSheet.applyTheme(t);
    }

    private void toggleBuildings() {
        includeBuildings = !includeBuildings;
        prefs.edit().putBoolean(PREF_INCLUDE_BUILDINGS, includeBuildings).apply();
        buildingsPill.invalidate();
        refreshRegionVisuals();
        dock.refreshState();
        mapCanvas.invalidate();
        if (countriesSheet != null) countriesSheet.refreshRows();
    }

    private void rescanCoverage(boolean allowAutoFit) {
        TileCoverageIndex.scanAsync(getContext(), idx -> {
            if (!open) return;
            coverage = idx;
            if (allowAutoFit && !hasGps && !userMovedCamera) {
                TileCoverageIndex.Bounds combined = combinedStoredBounds();
                if (combined != null) mapCanvas.fitBounds(combined, false, OVERVIEW_ZOOM);
            }
            refreshAllUi();
        });
    }

    private void refreshWifiStatus() {
        DeviceControl.readWifiStatusAsync(getContext(), this::applyWifiStatus);
    }

    private void applyWifiStatus(String st) {
        if (!open || !isAttachedToWindow()) return;
        boolean on = st.startsWith("Connected");
        if (on && !wifiOnline) baseTiles.resetBackoff();
        wifiOnline = on;
        if (on) {
            int dot = st.indexOf('·');
            String ssid = dot >= 0 ? st.substring(dot + 1).trim() : "";
            wifiLabel = ssid.isEmpty() ? "Wi-Fi connected" : ssid;
        } else if (st.startsWith("Connecting") || st.startsWith("Getting") || st.startsWith("Turning")) {
            wifiLabel = st;
        } else {
            wifiLabel = "Offline · Wi-Fi";
        }
        wifiPill.invalidate();
    }

    private void showBanner(String msg) {
        bannerMsg = msg;
        bannerUntilMs = SystemClock.uptimeMillis() + 2800L;
        ui.removeCallbacks(clearBanner);
        ui.postDelayed(clearBanner, 2850L);
        mapCanvas.invalidate();
    }

    private void centerOnGps() {
        userMovedCamera = true;
        if (hasGps) {
            mapCanvas.animateToLatLon(gpsLat, gpsLon, 10.5f, 240L);
        } else {
            mapCanvas.animateToLatLon(MapTileStore.RegionDownload.DEFAULT_LAT,
                    MapTileStore.RegionDownload.DEFAULT_LON, 10.5f, 240L);
            showBanner("No GPS fix yet — showing Helsinki");
        }
    }

    private void fitCachedBounds(boolean animate) {
        TileCoverageIndex.Bounds b = combinedStoredBounds();
        if (b == null) return;
        userMovedCamera = true;
        mapCanvas.fitBounds(b, animate, 11.5f);
    }

    private TileCoverageIndex.Bounds combinedStoredBounds() {
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE;
        boolean any = false;
        List<HmapPack.PackInfo> packs = downloader.installedPacks();
        for (int i = 0; i < packs.size(); i++) {
            HmapPack.PackInfo p = packs.get(i);
            if (p.tileCount <= 0) continue;
            if (p.minX < minX) minX = p.minX;
            if (p.minY < minY) minY = p.minY;
            if (p.maxX > maxX) maxX = p.maxX;
            if (p.maxY > maxY) maxY = p.maxY;
            any = true;
        }
        TileCoverageIndex.Bounds loose = coverage.bounds();
        if (loose != null) {
            if (loose.minX < minX) minX = loose.minX;
            if (loose.minY < minY) minY = loose.minY;
            if (loose.maxX > maxX) maxX = loose.maxX;
            if (loose.maxY > maxY) maxY = loose.maxY;
            any = true;
        }
        return any && minX <= maxX && minY <= maxY
                ? new TileCoverageIndex.Bounds(minX, minY, maxX, maxY) : null;
    }

    private long totalStoredBytes() {
        return downloader.totalPackBytes() + coverage.totalBytes();
    }

    private void refreshAllUi() {
        refreshRegionVisuals();
        storagePill.invalidate();
        buildingsPill.invalidate();
        fitBtn.setEnabled(combinedStoredBounds() != null);
        fitBtn.invalidate();
        dock.refreshState();
        mapCanvas.invalidate();
        if (countriesSheet != null) countriesSheet.refreshRows();
    }

    private void refreshRegionVisuals() {
        for (int i = 0; i < regionVisuals.length; i++) {
            RegionVisual rv = regionVisuals[i];
            RegionCatalog.Region r = rv.region;
            HmapPack.PackInfo pack = downloader.packInfo(r.id);
            MapTileStore.RegionPackDownloader.Progress prog = downloader.progressOf(r.id);
            if (prog != null && prog.status == MapTileStore.RegionPackDownloader.Status.DOWNLOADING) {
                rv.state = STATE_DOWNLOADING;
                rv.progress = prog.fraction();
                rv.pillLabel = r.name + " · " + prog.percent() + "%";
            } else if (prog != null && prog.status == MapTileStore.RegionPackDownloader.Status.QUEUED) {
                rv.state = STATE_QUEUED;
                rv.progress = prog.fraction();
                rv.pillLabel = r.name + " · Queued";
            } else if (prog != null && prog.status == MapTileStore.RegionPackDownloader.Status.PAUSED) {
                rv.state = STATE_PAUSED;
                rv.progress = prog.fraction();
                rv.pillLabel = r.name + " · Paused " + prog.percent() + "%";
            } else if (prog != null && prog.status == MapTileStore.RegionPackDownloader.Status.ERROR) {
                rv.state = STATE_ERROR;
                rv.progress = 0f;
                rv.pillLabel = r.name + " · Retry";
            } else if (pack != null) {
                rv.state = STATE_DOWNLOADED;
                rv.progress = 1f;
                rv.pillLabel = r.name + " · " + formatCompactMb(pack.fileSizeBytes) + " \u2713";
            } else {
                rv.state = STATE_NONE;
                rv.progress = 0f;
                rv.pillLabel = r.name + " · " + formatCompactMb(RegionCatalog.estimatedBytes(r, includeBuildings));
            }
            rv.pillLabel = mapCanvas.fitPillLabel(rv.pillLabel);
            rv.pillWidth = mapCanvas.measurePillWidth(rv.pillLabel);
        }
    }

    private void onDownloaderProgress(MapTileStore.RegionPackDownloader.Progress p) {
        if (!open) return;
        if (p.status == MapTileStore.RegionPackDownloader.Status.DONE) {
            RegionCatalog.Region r = RegionCatalog.region(p.regionId);
            String name = r != null ? r.name : p.regionId;
            showBanner("Saved " + name + " · " + formatBytes(p.bytesWritten));
            if (onCacheChanged != null) onCacheChanged.run();
        } else if (p.status == MapTileStore.RegionPackDownloader.Status.ERROR && p.errorMessage != null) {
            showBanner(p.errorMessage);
        } else if (p.status == MapTileStore.RegionPackDownloader.Status.PAUSED && p.errorMessage != null) {
            showBanner(p.errorMessage);
        }
        refreshAllUi();
    }

    private void onDownloaderChanged() {
        if (!open) return;
        refreshAllUi();
    }

    private void startRegionDownload(RegionCatalog.Region r, boolean forceUpdate) {
        if (r == null) return;
        if (!wifiOnline) {
            showBanner("Wi-Fi offline · connect Wi-Fi to download " + r.name);
        }
        downloader.enqueueRegion(r.id, includeBuildings, forceUpdate);
        refreshAllUi();
    }

    private void startCountryDownload(RegionCatalog.Country c) {
        if (c == null) return;
        if (!wifiOnline) {
            showBanner("Wi-Fi offline · connect Wi-Fi to download " + c.name);
        }
        downloader.enqueueCountry(c.code, includeBuildings);
        refreshAllUi();
    }

    private void onRegionTapped(RegionCatalog.Region r) {
        selectedRegion = r;
        dock.refreshState();
        mapCanvas.invalidate();
    }

    private void onEmptyMapTapped() {
        if (selectedRegion != null) {
            selectedRegion = null;
            dock.refreshState();
            mapCanvas.invalidate();
        }
    }

    private RegionCatalog.Country findCountryAtCenter() {
        if (mapCanvas.zoom < 3.6f || mapCanvas.zoom > 9.5f) return null;
        double lat = OfflineBasemap.vToLat(mapCanvas.camV);
        double lon = OfflineBasemap.uToLon(mapCanvas.camU);
        for (int i = 0; i < regionVisuals.length; i++) {
            RegionCatalog.Region r = regionVisuals[i].region;
            if (RegionCatalog.containsPoint(r, lat, lon)) {
                return RegionCatalog.country(r.countryCode);
            }
        }
        return null;
    }

    private void confirmClear() {
        long totalBytes = totalStoredBytes();
        if (totalBytes <= 0L && downloader.installedCount() == 0 && coverage.tileCount() == 0) return;
        if (clearDialog != null) clearDialog.dismiss();

        Context c = getContext();
        Theme t = theme;
        final Dialog dialog = new Dialog(c);
        clearDialog = dialog;
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        final HmapPack.PackInfo selPack = selectedRegion != null ? downloader.packInfo(selectedRegion.id) : null;
        final boolean hasSelPack = selPack != null;
        final int cardW = 440, pad = 12, margin = 24, innerW = cardW - margin * 2;
        final int btnRegionY = hasSelPack ? 100 : 0;
        final int btnAllY = hasSelPack ? 158 : 100;
        final int btnCancelY = btnAllY + 58;
        final int cardH = btnCancelY + 48 + 22;

        FrameLayout outer = new FrameLayout(c);
        outer.setPadding(pad, pad, pad, pad);
        outer.setClipChildren(false);
        outer.setClipToPadding(false);

        final CardDrawable cardBg = new CardDrawable(24).theme(t);
        FrameLayout box = new FrameLayout(c) {
            @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
                cardBg.setBounds(0, 0, w, h);
            }
            @Override protected void onDraw(Canvas canvas) {
                cardBg.draw(canvas);
            }
        };
        box.setWillNotDraw(false);
        box.setClipChildren(false);
        outer.addView(box, new FrameLayout.LayoutParams(cardW, cardH));

        final TextPaint title = Ui.text(Ui.BOLD, 21), body = Ui.text(Ui.MEDIUM, 15f);
        title.setColor(t.ink);
        body.setColor(t.ink2);
        final String subtitle = String.format(Locale.US, "%d region packs · %s total stored",
                downloader.installedCount(), formatBytes(totalBytes));
        View header = new View(c) {
            @Override protected void onDraw(Canvas canvas) {
                canvas.drawText("Clear offline maps?", 0, 24, title);
                canvas.drawText(Ui.fit(subtitle, body, innerW), 0, 54, body);
            }
        };
        Ui.place(box, header, margin, 22, innerW, 66);

        if (hasSelPack) {
            String regLabel = String.format(Locale.US, "Delete %s (%s)",
                    selectedRegion.name, formatBytes(selPack.fileSizeBytes));
            Btn delReg = new Btn(c).label(Ui.fit(regLabel, Ui.text(Ui.BOLD, 15f), innerW - 24),
                    Ui.text(Ui.BOLD, 15f)).radius(14);
            delReg.colors(Theme.alpha(t.red, t.night ? 0.18f : 0.12f),
                    Theme.alpha(t.red, 0.30f), t.red);
            final String rid = selectedRegion.id;
            delReg.setOnClickListener(v -> {
                dialog.dismiss();
                downloader.deleteRegion(rid, () -> {
                    refreshAllUi();
                    if (onCacheChanged != null) onCacheChanged.run();
                });
            });
            Ui.place(box, delReg, margin, btnRegionY, innerW, 48);
        }

        Btn delAll = new Btn(c).label("Delete all offline maps", Ui.text(Ui.BOLD, 15.5f)).radius(14);
        delAll.colors(t.red, Theme.over(0x33000000, t.red), 0xFFFFFFFF);
        delAll.setOnClickListener(v -> {
            dialog.dismiss();
            selectedRegion = null;
            downloader.deleteAll(() -> MapTileStore.clearCache(getContext(), () -> {
                coverage.clear();
                refreshAllUi();
                if (onCacheChanged != null) onCacheChanged.run();
            }));
        });
        Ui.place(box, delAll, margin, btnAllY, innerW, 48);

        Btn cancel = new Btn(c).label("Cancel", Ui.text(Ui.BOLD, 15.5f)).radius(14);
        cancel.colors(t.fill, t.fillActive, t.ink);
        cancel.setOnClickListener(v -> dialog.dismiss());
        Ui.place(box, cancel, margin, btnCancelY, innerW, 48);

        dialog.setContentView(outer);
        Window win = dialog.getWindow();
        if (win != null) {
            win.setBackgroundDrawableResource(android.R.color.transparent);
            win.setDimAmount(0.55f);
            win.setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dialog.show();
    }

    private void showCountriesDialog() {
        if (countriesDialog != null) countriesDialog.dismiss();

        if (expandedCountries.isEmpty()) {
            RegionCatalog.Country centerCountry = findCountryAtCenter();
            if (centerCountry != null && centerCountry.regions.size() > 1) {
                expandedCountries.add(centerCountry.code);
            } else {
                expandedCountries.add("SE");
            }
        }

        Context c = getContext();
        final Dialog dialog = new Dialog(c);
        countriesDialog = dialog;
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        final int pad = 12;
        FrameLayout outer = new FrameLayout(c);
        outer.setPadding(pad, pad, pad, pad);
        outer.setClipChildren(false);
        outer.setClipToPadding(false);

        CountriesSheetView sheet = new CountriesSheetView(c, dialog);
        countriesSheet = sheet;
        outer.addView(sheet, new FrameLayout.LayoutParams(CountriesSheetView.CARD_W, CountriesSheetView.CARD_H));

        dialog.setOnDismissListener(d -> {
            if (countriesDialog == dialog) {
                countriesDialog = null;
                countriesSheet = null;
            }
        });

        dialog.setContentView(outer);
        Window win = dialog.getWindow();
        if (win != null) {
            win.setBackgroundDrawableResource(android.R.color.transparent);
            win.setDimAmount(0.55f);
            win.setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dialog.show();
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Collapsible Countries & Split Regions Drawer

    private final class CountriesSheetView extends FrameLayout implements Theme.Themed {
        static final int CARD_W = 680, CARD_H = 504, HEADER_H = 68, BOTTOM_PAD = 12;
        private final Dialog dialog;
        private final CardDrawable cardBg = new CardDrawable(24);
        private final TextPaint hTitle = Ui.text(Ui.BOLD, 20f);
        private final TextPaint hSub = Ui.text(Ui.REGULAR, 13.5f);
        private final View headerView, divider;
        private final Btn bldToggleBtn;
        private final CloseIconBtn closeBtn;
        private final BounceScrollView scroll;
        private final LinearLayout column;
        private final List<RefreshableRow> rowViews = new ArrayList<>();
        private Theme t = theme;

        CountriesSheetView(Context c, Dialog dialog) {
            super(c);
            this.dialog = dialog;
            setWillNotDraw(false);
            setClipChildren(true);
            setClipToPadding(true);

            headerView = new View(c) {
                @Override protected void onDraw(Canvas canvas) {
                    canvas.drawText("Countries & Regions", 22f, 30f, hTitle);
                    String sub = includeBuildings
                            ? "1-tap Download All or expand a country · Roads + 3D Buildings"
                            : "1-tap Download All or expand a country · Roads only";
                    canvas.drawText(Ui.fit(sub, hSub, 400f), 22f, 52f, hSub);
                }
            };
            Ui.place(this, headerView, 0, 0, 434, HEADER_H);

            bldToggleBtn = Ui.place(this, new Btn(c).label(bldLabel(), Ui.text(Ui.BOLD, 13f)).radius(16),
                    440, 16, 168, 36);
            bldToggleBtn.skin((b, th) -> {
                if (includeBuildings) {
                    b.colors(th.accentSoft, Theme.alpha(th.accent, 0.28f), th.accent);
                    b.stroke(Theme.alpha(th.accent, th.night ? 0.50f : 0.35f), 1f);
                } else {
                    b.colors(th.fill, th.fillActive, th.ink2);
                    b.stroke(0, 0f);
                }
            });
            bldToggleBtn.setOnClickListener(v -> toggleBuildings());

            closeBtn = Ui.place(this, new CloseIconBtn(c), CARD_W - 20 - 40, (HEADER_H - 40) / 2, 40, 40);
            closeBtn.setContentDescription("Close countries drawer");
            closeBtn.setOnClickListener(v -> dialog.dismiss());

            divider = Ui.place(this, new View(c), 0, HEADER_H, CARD_W, 1);

            int listH = CARD_H - HEADER_H - 1 - BOTTOM_PAD;
            scroll = new BounceScrollView(c);
            scroll.setClipChildren(true);
            scroll.setClipToPadding(true);
            scroll.setVerticalScrollBarEnabled(false);
            scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);

            column = new LinearLayout(c);
            column.setOrientation(LinearLayout.VERTICAL);
            column.setPadding(0, 4, 0, 8);
            scroll.addView(column, new FrameLayout.LayoutParams(CARD_W, ViewGroup.LayoutParams.WRAP_CONTENT));
            Ui.place(this, scroll, 0, HEADER_H + 1, CARD_W, listH);

            applyTheme(theme);
            rebuildRows();
        }

        private String bldLabel() {
            return includeBuildings ? "3D Bld: On" : "3D Bld: Off";
        }

        @Override public void applyTheme(Theme th) {
            this.t = th;
            cardBg.theme(th);
            hTitle.setColor(th.ink);
            hSub.setColor(th.ink2);
            divider.setBackgroundColor(th.hairline);
            bldToggleBtn.applyTheme(th);
            closeBtn.applyTheme(th);
            for (int i = 0; i < rowViews.size(); i++) {
                rowViews.get(i).applyTheme(th);
            }
            headerView.invalidate();
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            cardBg.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas canvas) {
            cardBg.draw(canvas);
        }

        void refreshRows() {
            bldToggleBtn.label(bldLabel());
            bldToggleBtn.applyTheme(t);
            headerView.invalidate();
            for (int i = 0; i < rowViews.size(); i++) {
                rowViews.get(i).refresh();
            }
        }

        void rebuildRows() {
            int savedScrollY = scroll.getScrollY();
            column.removeAllViews();
            rowViews.clear();
            List<RegionCatalog.Country> countries = RegionCatalog.countries();
            Context c = getContext();
            for (int ci = 0; ci < countries.size(); ci++) {
                RegionCatalog.Country country = countries.get(ci);
                boolean expandable = country.regions.size() > 1;
                boolean expanded = expandable && expandedCountries.contains(country.code);
                boolean isLastCountry = (ci == countries.size() - 1) && !expanded;

                CountryRow crow = new CountryRow(c, country, expanded, isLastCountry);
                rowViews.add(crow);
                column.addView(crow, new LinearLayout.LayoutParams(CARD_W, CountryRow.ROW_H));

                if (expanded) {
                    for (int ri = 0; ri < country.regions.size(); ri++) {
                        RegionCatalog.Region r = country.regions.get(ri);
                        boolean isLastChild = (ri == country.regions.size() - 1) && (ci == countries.size() - 1);
                        SplitRegionRow rrow = new SplitRegionRow(c, r, isLastChild);
                        rowViews.add(rrow);
                        column.addView(rrow, new LinearLayout.LayoutParams(CARD_W, SplitRegionRow.ROW_H));
                    }
                }
            }
            if (savedScrollY > 0) {
                scroll.post(() -> scroll.scrollTo(0, savedScrollY));
            }
        }

        private void toggleCountryExpanded(RegionCatalog.Country country) {
            if (country.regions.size() <= 1) {
                dialog.dismiss();
                RegionCatalog.Region single = country.regions.get(0);
                selectedRegion = single;
                userMovedCamera = true;
                dock.refreshState();
                mapCanvas.fitRegion(single, true);
                return;
            }
            if (!expandedCountries.add(country.code)) {
                expandedCountries.remove(country.code);
            }
            rebuildRows();
        }
    }

    private interface RefreshableRow extends Theme.Themed {
        void refresh();
    }

    private final class CountryRow extends FrameLayout implements RefreshableRow {
        static final int ROW_H = 64;
        private final RegionCatalog.Country country;
        private final boolean expanded, drawDivider;
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint divPaint = new Paint();
        private final Paint chevPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint namePaint = Ui.text(Ui.BOLD, 16f);
        private final TextPaint metaPaint = Ui.text(Ui.REGULAR, 13f);
        private final RectF bgRect = new RectF();
        private final Btn primaryBtn, secondaryBtn;

        private Theme t = theme;
        private String metaText = "";
        private int mode; // 0=idle/missing, 1=allSaved, 2=activeOrQueued, 3=paused

        CountryRow(Context c, RegionCatalog.Country country, boolean expanded, boolean isLast) {
            super(c);
            this.country = country;
            this.expanded = expanded;
            this.drawDivider = !isLast;
            setWillNotDraw(false);
            setClickable(true);
            Ui.press(this);

            chevPaint.setStyle(Paint.Style.STROKE);
            chevPaint.setStrokeWidth(2.1f);
            chevPaint.setStrokeCap(Paint.Cap.ROUND);
            chevPaint.setStrokeJoin(Paint.Join.ROUND);

            secondaryBtn = Ui.place(this, new Btn(c).label("", Ui.text(Ui.BOLD, 13.5f)).radius(12),
                    420, 13, 102, 38);
            primaryBtn = Ui.place(this, new Btn(c).label("", Ui.text(Ui.BOLD, 13.5f)).radius(12),
                    530, 13, 132, 38);

            setOnClickListener(v -> {
                if (countriesSheet != null) countriesSheet.toggleCountryExpanded(country);
            });

            secondaryBtn.setOnClickListener(v -> handleSecondaryClick());
            primaryBtn.setOnClickListener(v -> handlePrimaryClick());

            applyTheme(theme);
            refresh();
        }

        private void handlePrimaryClick() {
            if (country.regions.size() == 1) {
                RegionCatalog.Region single = country.regions.get(0);
                MapTileStore.RegionPackDownloader.Progress p = downloader.progressOf(single.id);
                HmapPack.PackInfo pack = downloader.packInfo(single.id);
                if (p != null && p.status == MapTileStore.RegionPackDownloader.Status.DOWNLOADING) {
                    downloader.pauseCurrent();
                } else if (p != null && p.status == MapTileStore.RegionPackDownloader.Status.PAUSED) {
                    downloader.resumeRegion(single.id);
                } else if (p != null && p.status == MapTileStore.RegionPackDownloader.Status.QUEUED) {
                    downloader.cancelRegion(single.id);
                } else if (pack != null) {
                    downloader.deleteRegion(single.id, () -> refreshAllUi());
                } else {
                    startRegionDownload(single, false);
                }
                return;
            }
            if (mode == 2) {
                downloader.pauseCurrent();
            } else if (mode == 0 || mode == 3) {
                startCountryDownload(country);
            }
        }

        private void handleSecondaryClick() {
            if (country.regions.size() == 1) {
                RegionCatalog.Region single = country.regions.get(0);
                downloader.cancelRegion(single.id);
            }
        }

        @Override public void setPressed(boolean pressed) {
            boolean was = isPressed();
            super.setPressed(pressed);
            if (was != pressed) invalidate();
        }

        @Override public void applyTheme(Theme th) {
            this.t = th;
            namePaint.setColor(th.ink);
            metaPaint.setColor(th.ink2);
            divPaint.setColor(th.hairline);
            chevPaint.setColor(th.ink2);
            refresh();
        }

        @Override public void refresh() {
            int total = country.regions.size();
            int saved = 0;
            long savedBytes = 0L;
            long missingEstBytes = 0L;
            boolean anyDownloading = false, anyQueued = false, anyPaused = false;
            int activePct = 0;

            for (int i = 0; i < total; i++) {
                RegionCatalog.Region r = country.regions.get(i);
                HmapPack.PackInfo pack = downloader.packInfo(r.id);
                MapTileStore.RegionPackDownloader.Progress p = downloader.progressOf(r.id);
                if (pack != null) {
                    saved++;
                    savedBytes += pack.fileSizeBytes;
                } else {
                    missingEstBytes += RegionCatalog.estimatedBytes(r, includeBuildings);
                }
                if (p != null) {
                    if (p.status == MapTileStore.RegionPackDownloader.Status.DOWNLOADING) {
                        anyDownloading = true;
                        activePct = p.percent();
                    } else if (p.status == MapTileStore.RegionPackDownloader.Status.QUEUED) {
                        anyQueued = true;
                    } else if (p.status == MapTileStore.RegionPackDownloader.Status.PAUSED) {
                        anyPaused = true;
                    }
                }
            }

            if (total == 1) {
                RegionCatalog.Region single = country.regions.get(0);
                MapTileStore.RegionPackDownloader.Progress p = downloader.progressOf(single.id);
                HmapPack.PackInfo pack = downloader.packInfo(single.id);
                secondaryBtn.setVisibility(GONE);
                if (p != null && p.status == MapTileStore.RegionPackDownloader.Status.DOWNLOADING) {
                    mode = 2;
                    metaText = "Downloading · " + p.percent() + "%";
                    primaryBtn.setEnabled(true);
                    primaryBtn.label("Pause");
                    primaryBtn.colors(t.fill, t.fillActive, t.ink);
                    secondaryBtn.setVisibility(VISIBLE);
                    secondaryBtn.label("Cancel");
                    secondaryBtn.colors(Theme.alpha(t.red, 0.14f), Theme.alpha(t.red, 0.26f), t.red);
                } else if (p != null && p.status == MapTileStore.RegionPackDownloader.Status.PAUSED) {
                    mode = 3;
                    metaText = "Paused · " + p.percent() + "%";
                    primaryBtn.setEnabled(true);
                    primaryBtn.label("Resume");
                    primaryBtn.colors(t.accent, Theme.over(0x33000000, t.accent), 0xFFFFFFFF);
                    secondaryBtn.setVisibility(VISIBLE);
                    secondaryBtn.label("Discard");
                    secondaryBtn.colors(Theme.alpha(t.red, 0.14f), Theme.alpha(t.red, 0.26f), t.red);
                } else if (p != null && p.status == MapTileStore.RegionPackDownloader.Status.QUEUED) {
                    mode = 2;
                    metaText = "Queued · ~" + formatCompactMb(RegionCatalog.estimatedBytes(single, includeBuildings));
                    primaryBtn.setEnabled(true);
                    primaryBtn.label("Cancel");
                    primaryBtn.colors(Theme.alpha(t.red, 0.14f), Theme.alpha(t.red, 0.26f), t.red);
                } else if (pack != null) {
                    mode = 1;
                    metaText = "\u2713 Saved · " + formatBytes(pack.fileSizeBytes)
                            + (pack.includeBuildings ? " · 3D Bld" : " · Roads");
                    primaryBtn.setEnabled(true);
                    primaryBtn.label("Delete");
                    primaryBtn.colors(Theme.alpha(t.red, t.night ? 0.18f : 0.12f),
                            Theme.alpha(t.red, 0.28f), t.red);
                } else {
                    mode = 0;
                    long est = RegionCatalog.estimatedBytes(single, includeBuildings);
                    metaText = formatCompactMb(est) + (includeBuildings ? " · Roads + 3D Buildings" : " · Roads only");
                    primaryBtn.setEnabled(true);
                    primaryBtn.label("Download");
                    primaryBtn.colors(t.accent, Theme.over(0x33000000, t.accent), 0xFFFFFFFF);
                }
            } else {
                secondaryBtn.setVisibility(GONE);
                long estTotal = country.estimatedBytes(includeBuildings);
                if (saved == total) {
                    mode = 1;
                    metaText = String.format(Locale.US, "%d/%d regions · %s saved \u2713",
                            saved, total, formatBytes(savedBytes));
                    primaryBtn.setEnabled(false);
                    primaryBtn.label("Saved \u2713");
                    primaryBtn.colors(Theme.alpha(t.green, 0.16f), Theme.alpha(t.green, 0.16f), t.green);
                } else if (anyDownloading) {
                    mode = 2;
                    metaText = String.format(Locale.US, "%d/%d saved · Downloading %d%%",
                            saved, total, activePct);
                    primaryBtn.setEnabled(true);
                    primaryBtn.label("Pause");
                    primaryBtn.colors(t.fill, t.fillActive, t.ink);
                } else if (anyQueued) {
                    mode = 2;
                    metaText = String.format(Locale.US, "%d/%d saved · Queued", saved, total);
                    primaryBtn.setEnabled(false);
                    primaryBtn.label("Queued");
                    primaryBtn.colors(t.fill, t.fill, t.ink2);
                } else if (anyPaused) {
                    mode = 3;
                    metaText = String.format(Locale.US, "%d/%d saved · Paused", saved, total);
                    primaryBtn.setEnabled(true);
                    primaryBtn.label("Resume All");
                    primaryBtn.colors(t.accent, Theme.over(0x33000000, t.accent), 0xFFFFFFFF);
                } else {
                    mode = 0;
                    if (saved > 0) {
                        metaText = String.format(Locale.US, "%d/%d regions · %s left",
                                saved, total, formatCompactMb(missingEstBytes));
                    } else {
                        metaText = String.format(Locale.US, "%d regions · %s%s",
                                total, formatCompactMb(estTotal), includeBuildings ? "" : " roads only");
                    }
                    primaryBtn.setEnabled(true);
                    primaryBtn.label("Download All");
                    primaryBtn.colors(t.accent, Theme.over(0x33000000, t.accent), 0xFFFFFFFF);
                }
            }
            primaryBtn.invalidate();
            secondaryBtn.invalidate();
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            if (isPressed()) {
                bgPaint.setColor(t.fill);
                bgRect.set(10f, 3f, w - 10f, h - 3f);
                canvas.drawRoundRect(bgRect, 12f, 12f, bgPaint);
            }

            // Expand/collapse chevron or single-region dot
            float cx = 26f, cy = h * 0.5f;
            if (country.regions.size() > 1) {
                if (expanded) {
                    canvas.drawLine(cx - 5f, cy - 2f, cx, cy + 3f, chevPaint);
                    canvas.drawLine(cx, cy + 3f, cx + 5f, cy - 2f, chevPaint);
                } else {
                    canvas.drawLine(cx - 2f, cy - 5f, cx + 3f, cy, chevPaint);
                    canvas.drawLine(cx + 3f, cy, cx - 2f, cy + 5f, chevPaint);
                }
            } else {
                bgPaint.setColor(mode == 1 ? t.green : t.ink3);
                canvas.drawCircle(cx, cy, 3.2f, bgPaint);
            }

            float maxTextW = secondaryBtn.getVisibility() == VISIBLE ? 360f : 470f;
            canvas.drawText(Ui.fit(country.name, namePaint, maxTextW), 44f, 27f, namePaint);
            canvas.drawText(Ui.fit(metaText, metaPaint, maxTextW), 44f, 47f, metaPaint);

            if (drawDivider) {
                canvas.drawRect(22f, h - 1f, w - 22f, h, divPaint);
            }
        }
    }

    private final class SplitRegionRow extends FrameLayout implements RefreshableRow {
        static final int ROW_H = 56;
        private final RegionCatalog.Region region;
        private final boolean drawDivider;
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint divPaint = new Paint();
        private final TextPaint namePaint = Ui.text(Ui.MEDIUM, 15f);
        private final TextPaint metaPaint = Ui.text(Ui.REGULAR, 12.5f);
        private final RectF bgRect = new RectF();
        private final Btn mainBtn, cancelBtn;

        private Theme t = theme;
        private String metaText = "";
        private int state = STATE_NONE;

        SplitRegionRow(Context c, RegionCatalog.Region region, boolean isLast) {
            super(c);
            this.region = region;
            this.drawDivider = !isLast;
            setWillNotDraw(false);
            setClickable(true);
            Ui.press(this);

            cancelBtn = Ui.place(this, new Btn(c).label("\u2715", Ui.text(Ui.BOLD, 13f)).radius(10),
                    484, 10, 38, 36);
            mainBtn = Ui.place(this, new Btn(c).label("", Ui.text(Ui.BOLD, 13f)).radius(10),
                    530, 10, 132, 36);

            setOnClickListener(v -> {
                if (countriesDialog != null) countriesDialog.dismiss();
                selectedRegion = region;
                userMovedCamera = true;
                dock.refreshState();
                mapCanvas.fitRegion(region, true);
            });

            mainBtn.setOnClickListener(v -> handleMainClick());
            cancelBtn.setOnClickListener(v -> downloader.cancelRegion(region.id));

            applyTheme(theme);
            refresh();
        }

        private void handleMainClick() {
            if (state == STATE_DOWNLOADING) {
                downloader.pauseCurrent();
            } else if (state == STATE_PAUSED) {
                downloader.resumeRegion(region.id);
            } else if (state == STATE_QUEUED) {
                downloader.cancelRegion(region.id);
            } else if (state == STATE_DOWNLOADED) {
                downloader.deleteRegion(region.id, () -> refreshAllUi());
            } else {
                startRegionDownload(region, false);
            }
        }

        @Override public void setPressed(boolean pressed) {
            boolean was = isPressed();
            super.setPressed(pressed);
            if (was != pressed) invalidate();
        }

        @Override public void applyTheme(Theme th) {
            this.t = th;
            divPaint.setColor(th.hairline);
            refresh();
        }

        @Override public void refresh() {
            HmapPack.PackInfo pack = downloader.packInfo(region.id);
            MapTileStore.RegionPackDownloader.Progress p = downloader.progressOf(region.id);

            if (p != null && p.status == MapTileStore.RegionPackDownloader.Status.DOWNLOADING) {
                state = STATE_DOWNLOADING;
                namePaint.setColor(t.accent);
                metaPaint.setColor(t.ink2);
                metaText = "Downloading · " + p.percent() + "% · " + formatBytes(p.bytesWritten);
                mainBtn.label("Pause");
                mainBtn.colors(t.fill, t.fillActive, t.ink);
                cancelBtn.setVisibility(VISIBLE);
                cancelBtn.colors(Theme.alpha(t.red, 0.14f), Theme.alpha(t.red, 0.26f), t.red);
            } else if (p != null && p.status == MapTileStore.RegionPackDownloader.Status.PAUSED) {
                state = STATE_PAUSED;
                namePaint.setColor(t.amber);
                metaPaint.setColor(t.ink2);
                metaText = "Paused at " + p.percent() + "%";
                mainBtn.label("Resume");
                mainBtn.colors(t.accent, Theme.over(0x33000000, t.accent), 0xFFFFFFFF);
                cancelBtn.setVisibility(VISIBLE);
                cancelBtn.colors(Theme.alpha(t.red, 0.14f), Theme.alpha(t.red, 0.26f), t.red);
            } else if (p != null && p.status == MapTileStore.RegionPackDownloader.Status.QUEUED) {
                state = STATE_QUEUED;
                namePaint.setColor(t.ink);
                metaPaint.setColor(t.ink2);
                metaText = "Queued · ~" + formatCompactMb(RegionCatalog.estimatedBytes(region, includeBuildings));
                mainBtn.label("Cancel");
                mainBtn.colors(Theme.alpha(t.red, 0.14f), Theme.alpha(t.red, 0.26f), t.red);
                cancelBtn.setVisibility(GONE);
            } else if (p != null && p.status == MapTileStore.RegionPackDownloader.Status.ERROR) {
                state = STATE_ERROR;
                namePaint.setColor(t.red);
                metaPaint.setColor(t.red);
                metaText = p.errorMessage != null ? p.errorMessage : "Download failed";
                mainBtn.label("Retry");
                mainBtn.colors(t.accent, Theme.over(0x33000000, t.accent), 0xFFFFFFFF);
                cancelBtn.setVisibility(VISIBLE);
                cancelBtn.colors(t.fill, t.fillActive, t.ink2);
            } else if (pack != null) {
                state = STATE_DOWNLOADED;
                namePaint.setColor(t.green);
                metaPaint.setColor(t.ink2);
                metaText = "\u2713 Saved · " + formatBytes(pack.fileSizeBytes)
                        + (pack.includeBuildings ? " · 3D Bld" : " · Roads");
                mainBtn.label("Delete");
                mainBtn.colors(Theme.alpha(t.red, t.night ? 0.18f : 0.12f),
                        Theme.alpha(t.red, 0.28f), t.red);
                cancelBtn.setVisibility(GONE);
            } else {
                state = STATE_NONE;
                namePaint.setColor(t.ink);
                metaPaint.setColor(t.ink2);
                long est = RegionCatalog.estimatedBytes(region, includeBuildings);
                metaText = region.subtitle + " · ~" + formatCompactMb(est);
                mainBtn.label("Download");
                mainBtn.colors(t.accentSoft, Theme.alpha(t.accent, 0.28f), t.accent);
                cancelBtn.setVisibility(GONE);
            }
            mainBtn.invalidate();
            cancelBtn.invalidate();
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            boolean isSel = region == selectedRegion;
            if (isSel || isPressed()) {
                bgPaint.setColor(isSel ? Theme.alpha(t.accent, t.night ? 0.14f : 0.09f) : t.fill);
                bgRect.set(34f, 3f, w - 10f, h - 3f);
                canvas.drawRoundRect(bgRect, 10f, 10f, bgPaint);
            }

            float maxTextW = cancelBtn.getVisibility() == VISIBLE ? 416f : 464f;
            canvas.drawText(Ui.fit(region.name, namePaint, maxTextW), 54f, 24f, namePaint);
            canvas.drawText(Ui.fit(metaText, metaPaint, maxTextW), 54f, 43f, metaPaint);

            if (drawDivider) {
                canvas.drawRect(54f, h - 1f, w - 22f, h, divPaint);
            }
        }
    }

    private static final class CloseIconBtn extends View implements Theme.Themed {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int bg, bgPressed;

        CloseIconBtn(Context c) {
            super(c);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(2.2f);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            Ui.press(this);
            setClickable(true);
        }

        @Override public void applyTheme(Theme t) {
            bg = t.fill;
            bgPressed = t.fillActive;
            stroke.setColor(t.ink2);
            invalidate();
        }

        @Override public void setPressed(boolean pressed) {
            boolean was = isPressed();
            super.setPressed(pressed);
            if (was != pressed) invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            float cx = getWidth() * 0.5f, cy = getHeight() * 0.5f;
            fill.setColor(isPressed() ? bgPressed : bg);
            canvas.drawCircle(cx, cy, Math.min(cx, cy), fill);
            float d = 5.5f;
            canvas.drawLine(cx - d, cy - d, cx + d, cy + d, stroke);
            canvas.drawLine(cx + d, cy - d, cx - d, cy + d, stroke);
        }
    }

    private static String formatBytes(long bytes) {
        if (bytes >= 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f GB", bytes / 1073741824.0);
        return String.format(Locale.US, "%.1f MB", bytes / 1048576.0);
    }

    private static String formatCompactMb(long bytes) {
        if (bytes >= 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f GB", bytes / 1073741824.0);
        long mb = Math.max(1L, Math.round(bytes / 1048576.0));
        return mb + " MB";
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Bundled route polylines loader (cached once off-thread)

    private static final class RouteJson {
        double[][] polyline;
    }

    private static void loadRoutesAsync(Context context, Runnable onReady) {
        synchronized (ROUTE_LOCK) {
            if (cachedRouteUvs != null) {
                if (onReady != null) onReady.run();
                return;
            }
            if (routesLoading) return;
            routesLoading = true;
        }
        final Context app = context.getApplicationContext();
        final Handler main = new Handler(Looper.getMainLooper());
        Thread t = new Thread(() -> {
            List<float[]> loaded = new ArrayList<>();
            Gson gson = new Gson();
            try {
                String[] assets = app.getAssets().list("routes");
                if (assets != null) {
                    Arrays.sort(assets);
                    for (String name : assets) {
                        if (!name.endsWith(".json")) continue;
                        try (Reader r = new InputStreamReader(app.getAssets().open("routes/" + name), StandardCharsets.UTF_8)) {
                            RouteJson rj = gson.fromJson(r, RouteJson.class);
                            if (rj == null || rj.polyline == null || rj.polyline.length < 2) continue;
                            float[] decimated = decimatePolyline(rj.polyline);
                            if (decimated != null) loaded.add(decimated);
                        } catch (IOException | RuntimeException ignored) {
                        }
                    }
                }
            } catch (IOException ignored) {
            }
            synchronized (ROUTE_LOCK) {
                cachedRouteUvs = Collections.unmodifiableList(loaded);
                routesLoading = false;
            }
            if (onReady != null) main.post(onReady);
        }, "MapRoutesOverlay");
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    private static float[] decimatePolyline(double[][] poly) {
        final double minStepSq = 5e-7 * 5e-7;
        float[] tmp = new float[poly.length * 2];
        int count = 0;
        double lastU = 0, lastV = 0;
        for (int i = 0; i < poly.length; i++) {
            double[] pt = poly[i];
            if (pt == null || pt.length != 2) continue;
            double u = OfflineBasemap.lonToU(pt[1]);
            double v = OfflineBasemap.latToV(pt[0]);
            if (count > 0 && i < poly.length - 1) {
                double du = u - lastU, dv = v - lastV;
                if (du * du + dv * dv < minStepSq) continue;
            }
            tmp[count * 2] = (float) u;
            tmp[count * 2 + 1] = (float) v;
            count++;
            lastU = u;
            lastV = v;
        }
        return count >= 2 ? Arrays.copyOf(tmp, count * 2) : null;
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Map Canvas (60 fps pan/fling/pinch/double-tap & zero-allocation region polygons)

    private final class MapCanvas extends View {
        private final Paint landPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cityDotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint cityText = Ui.text(Ui.MEDIUM, 12.5f);
        private final TextPaint cityHalo = Ui.text(Ui.MEDIUM, 12.5f);
        private final Paint tilePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Paint covFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint covStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint routePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        private final Paint regionFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint regionStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final DashPathEffect dashEffect = new DashPathEffect(new float[]{8f, 6f}, 0f);
        private final Paint pillBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pillStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint pillText = Ui.text(Ui.BOLD, 12f);

        private final Paint gpsPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bannerBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint bannerText = Ui.text(Ui.BOLD, 14f);

        private final Rect srcRect = new Rect();
        private final RectF dstRect = new RectF();
        private final Path routePath = new Path();
        private final Path regionPath = new Path();
        private final float[] placedPills = new float[64 * 4];
        private final OverScroller scroller;
        private final GestureDetector gestures;
        private final ScaleGestureDetector scaler;
        private ValueAnimator camAnim;

        double camU = OfflineBasemap.lonToU(DEFAULT_VIEW_LON);
        double camV = OfflineBasemap.latToV(DEFAULT_VIEW_LAT);
        float zoom = OVERVIEW_ZOOM;

        private int seaColor;
        private float animFromZoom, animToZoom;
        private double animFromU, animFromV, animToU, animToV;
        private int lastFlingX, lastFlingY;
        private boolean scaling;
        private long lastScaleEndMs;

        MapCanvas(Context c) {
            super(c);
            scroller = new OverScroller(c);
            cityHalo.setStyle(Paint.Style.STROKE);
            cityHalo.setStrokeWidth(3f);
            covStroke.setStyle(Paint.Style.STROKE);
            covStroke.setStrokeWidth(1f);
            routePaint.setStyle(Paint.Style.STROKE);
            routePaint.setStrokeWidth(2.6f);
            routePaint.setStrokeCap(Paint.Cap.ROUND);
            routePaint.setStrokeJoin(Paint.Join.ROUND);

            regionFill.setStyle(Paint.Style.FILL);
            regionStroke.setStyle(Paint.Style.STROKE);
            pillStroke.setStyle(Paint.Style.STROKE);
            pillStroke.setStrokeWidth(1.2f);
            pillText.setTextAlign(Paint.Align.CENTER);
            bannerText.setTextAlign(Paint.Align.CENTER);

            scaler = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScaleBegin(ScaleGestureDetector d) {
                    scaling = true;
                    stopAnimations();
                    userMovedCamera = true;
                    return true;
                }

                @Override public boolean onScale(ScaleGestureDetector d) {
                    float factor = d.getScaleFactor();
                    if (factor <= 0f || Float.isNaN(factor)) return false;
                    float nextZoom = Ui.clamp(zoom + (float) (Math.log(factor) / Math.log(2.0)), MIN_ZOOM, MAX_ZOOM);
                    zoomAtPoint(nextZoom, d.getFocusX(), d.getFocusY());
                    return true;
                }

                @Override public void onScaleEnd(ScaleGestureDetector d) {
                    scaling = false;
                    lastScaleEndMs = SystemClock.uptimeMillis();
                }
            });

            gestures = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
                @Override public boolean onDown(MotionEvent e) {
                    stopAnimations();
                    return true;
                }

                @Override public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                    if (scaling) return false;
                    userMovedCamera = true;
                    double worldPx = worldPx();
                    camU = clampU(camU + dx / worldPx);
                    camV = clampV(camV + dy / worldPx);
                    if (selectedRegion == null) dock.refreshState();
                    invalidate();
                    return true;
                }

                @Override public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                    if (scaling) return false;
                    userMovedCamera = true;
                    lastFlingX = 0;
                    lastFlingY = 0;
                    scroller.fling(0, 0, Math.round(vx), Math.round(vy),
                            -4000, 4000, -4000, 4000);
                    postInvalidateOnAnimation();
                    return true;
                }

                @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                    if (scaling || SystemClock.uptimeMillis() - lastScaleEndMs < 250L) return false;
                    float x = e.getX(), y = e.getY();
                    for (int i = regionVisuals.length - 1; i >= 0; i--) {
                        RegionVisual rv = regionVisuals[i];
                        if (rv.pillDrawn
                                && x >= rv.pillRect.left - 6f && x <= rv.pillRect.right + 6f
                                && y >= rv.pillRect.top - 6f && y <= rv.pillRect.bottom + 6f) {
                            onRegionTapped(rv.region);
                            return true;
                        }
                    }
                    double wp = worldPx();
                    double tapU = camU + (x - getWidth() * 0.5) / wp;
                    double tapV = camV + (y - getHeight() * 0.5) / wp;
                    double tapLat = OfflineBasemap.vToLat(tapV);
                    double tapLon = OfflineBasemap.uToLon(tapU);
                    for (int i = 0; i < regionVisuals.length; i++) {
                        RegionCatalog.Region r = regionVisuals[i].region;
                        if (RegionCatalog.containsPoint(r, tapLat, tapLon)) {
                            onRegionTapped(r);
                            return true;
                        }
                    }
                    onEmptyMapTapped();
                    return true;
                }

                @Override public boolean onDoubleTap(MotionEvent e) {
                    userMovedCamera = true;
                    float targetZ = Ui.clamp(zoom + 1.5f, MIN_ZOOM, MAX_ZOOM);
                    double wpNow = worldPx();
                    double wpNext = 256.0 * Math.pow(2.0, targetZ);
                    float fx = e.getX() - getWidth() * 0.5f;
                    float fy = e.getY() - getHeight() * 0.5f;
                    double anchorU = camU + fx / wpNow;
                    double anchorV = camV + fy / wpNow;
                    double nextU = clampU(anchorU - fx / wpNext);
                    double nextV = clampV(anchorV - fy / wpNext);
                    animateCamera(nextU, nextV, targetZ, 220L);
                    return true;
                }
            });
        }

        String fitPillLabel(String label) {
            return Ui.fit(label, pillText, 212f);
        }

        float measurePillWidth(String label) {
            return Math.min(230f, pillText.measureText(label) + 18f);
        }

        void applyTheme(Theme t) {
            seaColor = t.night ? 0xFF0C1118 : 0xFFD9E7F4;
            landPaint.setColor(t.night ? 0xFF171D26 : 0xFFECEAE2);
            cityDotPaint.setColor(t.night ? 0xFFD0D6DE : 0xFF4C5560);
            cityText.setColor(t.night ? 0xFFE5E9EF : 0xFF2B3138);
            cityHalo.setColor(t.night ? 0xD90C1118 : 0xE6ECEAE2);
            routePaint.setColor(Theme.alpha(t.accent, 0.72f));
            bannerBg.setColor(t.night ? 0xE6181A1F : 0xE6FFFFFF);
            bannerText.setColor(t.ink);
            invalidate();
        }

        private double worldPx() {
            return 256.0 * Math.pow(2.0, zoom);
        }

        private double clampU(double u) {
            return Math.max(0.0, Math.min(1.0, u));
        }

        private double clampV(double v) {
            return Math.max(MIN_V, Math.min(MAX_V, v));
        }

        private void zoomAtPoint(float nextZoom, float screenX, float screenY) {
            double wpOld = worldPx();
            double wpNew = 256.0 * Math.pow(2.0, nextZoom);
            float fx = screenX - getWidth() * 0.5f;
            float fy = screenY - getHeight() * 0.5f;
            double anchorU = camU + fx / wpOld;
            double anchorV = camV + fy / wpOld;
            zoom = nextZoom;
            camU = clampU(anchorU - fx / wpNew);
            camV = clampV(anchorV - fy / wpNew);
            if (selectedRegion == null) dock.refreshState();
            invalidate();
        }

        void jumpToLatLon(double lat, double lon, float z) {
            stopAnimations();
            camU = clampU(OfflineBasemap.lonToU(lon));
            camV = clampV(OfflineBasemap.latToV(lat));
            zoom = Ui.clamp(z, MIN_ZOOM, MAX_ZOOM);
            invalidate();
        }

        void animateToLatLon(double lat, double lon, float z, long ms) {
            animateCamera(clampU(OfflineBasemap.lonToU(lon)), clampV(OfflineBasemap.latToV(lat)),
                    Ui.clamp(z, MIN_ZOOM, MAX_ZOOM), ms);
        }

        void zoomStep(float delta) {
            userMovedCamera = true;
            float target = Ui.clamp(zoom + delta, MIN_ZOOM, MAX_ZOOM);
            animateCamera(camU, camV, target, 180L);
        }

        void fitBounds(TileCoverageIndex.Bounds b, boolean animate, float maxZoom) {
            double u0 = b.minX / (double) TileCoverageIndex.MAX_COORD;
            double v0 = b.minY / (double) TileCoverageIndex.MAX_COORD;
            double u1 = (b.maxX + 1) / (double) TileCoverageIndex.MAX_COORD;
            double v1 = (b.maxY + 1) / (double) TileCoverageIndex.MAX_COORD;
            fitUvRect(u0, v0, u1, v1, animate, maxZoom, false);
        }

        void fitRegion(RegionCatalog.Region r, boolean animate) {
            if (r == null) return;
            fitUvRect(r.minU, r.minV, r.maxU, r.maxV, animate, 9.5f, true);
        }

        private void fitUvRect(double u0, double v0, double u1, double v1, boolean animate,
                               float maxZoom, boolean frameInsideHud) {
            double du = Math.max(1e-4, u1 - u0);
            double dv = Math.max(1e-4, v1 - v0);
            float availW = frameInsideHud ? 800f : Math.max(200f, W - 160f);
            float availH = frameInsideHud ? 340f : Math.max(200f, H - 220f);
            double zx = Math.log(availW / (256.0 * du)) / Math.log(2.0);
            double zy = Math.log(availH / (256.0 * dv)) / Math.log(2.0);
            float targetZ = Ui.clamp((float) Math.min(zx, zy), MIN_ZOOM, maxZoom);
            double wp = 256.0 * Math.pow(2.0, targetZ);
            double offsetU = frameInsideHud ? (512.0 - 490.0) / wp : 0.0;
            double offsetV = frameInsideHud ? (300.0 - 275.0) / wp : 0.0;
            double targetU = clampU((u0 + u1) * 0.5 + offsetU);
            double targetV = clampV((v0 + v1) * 0.5 + offsetV);
            if (animate) {
                animateCamera(targetU, targetV, targetZ, 280L);
            } else {
                stopAnimations();
                camU = targetU;
                camV = targetV;
                zoom = targetZ;
                if (selectedRegion == null) dock.refreshState();
                invalidate();
            }
        }

        void animateCamera(double targetU, double targetV, float targetZoom, long ms) {
            stopAnimations();
            animFromU = camU;
            animFromV = camV;
            animFromZoom = zoom;
            animToU = clampU(targetU);
            animToV = clampV(targetV);
            animToZoom = Ui.clamp(targetZoom, MIN_ZOOM, MAX_ZOOM);
            camAnim = ValueAnimator.ofFloat(0f, 1f).setDuration(ms);
            camAnim.setInterpolator(Ui.OUT);
            camAnim.addUpdateListener(a -> {
                float p = (float) a.getAnimatedValue();
                camU = animFromU + (animToU - animFromU) * p;
                camV = animFromV + (animToV - animFromV) * p;
                zoom = animFromZoom + (animToZoom - animFromZoom) * p;
                if (selectedRegion == null) dock.refreshState();
                invalidate();
            });
            camAnim.start();
        }

        void stopAnimations() {
            if (!scroller.isFinished()) scroller.abortAnimation();
            if (camAnim != null) {
                camAnim.cancel();
                camAnim = null;
            }
        }

        @Override public void computeScroll() {
            if (scroller.computeScrollOffset()) {
                int curX = scroller.getCurrX(), curY = scroller.getCurrY();
                int dx = curX - lastFlingX, dy = curY - lastFlingY;
                lastFlingX = curX;
                lastFlingY = curY;
                double worldPx = worldPx();
                camU = clampU(camU - dx / worldPx);
                camV = clampV(camV - dy / worldPx);
                if (selectedRegion == null) dock.refreshState();
                invalidate();
            }
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            boolean s = scaler.onTouchEvent(event);
            boolean g = gestures.onTouchEvent(event);
            if (event.getActionMasked() == MotionEvent.ACTION_UP || event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                scaling = false;
            }
            return s || g || super.onTouchEvent(event);
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;

            long now = SystemClock.uptimeMillis();
            boolean animNeeded = !scroller.isFinished();
            double worldPx = worldPx();
            float cx = w * 0.5f, cy = h * 0.5f;

            // 0. Ocean background
            c.drawColor(seaColor);

            // 1. Offline vector basemap (land + cities when offline or loading)
            basemap.drawLand(c, camU, camV, worldPx, zoom, cx, cy, w, h, landPaint, seaColor);
            if (zoom < OfflineBasemap.LAND_MAX_ZOOM) {
                basemap.drawCities(c, camU, camV, worldPx, zoom, cx, cy, w, h, cityText, cityHalo, cityDotPaint);
            }

            // 2. Online overview raster tiles
            animNeeded |= drawRasterLayer(c, worldPx, cx, cy, w, h, now);

            // 3. Direct-tap split region polygons & progress fills
            animNeeded |= drawRegionsLayer(c, worldPx, cx, cy, w, h, now);

            // 4. Loose drive-cached z14 tiles (visible at street inspection zoom >= 10.5)
            if (zoom >= 10.5f) {
                animNeeded |= drawLooseCoverageLayer(c, worldPx, cx, cy, w, h, now);
            }

            // 5. Optional bundled test-drive routes
            if (routesVisible) drawRoutesLayer(c, worldPx, cx, cy, w, h);

            // 6. User GPS pin
            animNeeded |= drawGpsPin(c, worldPx, cx, cy, now);

            // 7. Transient feedback banner if active
            if (bannerMsg != null && now < bannerUntilMs) {
                float bw = bannerText.measureText(bannerMsg) + 34f;
                dstRect.set(cx - bw * 0.5f, 76f, cx + bw * 0.5f, 110f);
                c.drawRoundRect(dstRect, 17f, 17f, bannerBg);
                Paint.FontMetrics fm = bannerText.getFontMetrics();
                c.drawText(bannerMsg, cx, dstRect.centerY() - (fm.ascent + fm.descent) * 0.5f, bannerText);
            }

            if (animNeeded) postInvalidateOnAnimation();
        }

        private boolean drawRasterLayer(Canvas c, double worldPx, float cx, float cy, int w, int h, long now) {
            boolean anim = false;
            int rz = Math.max(BaseTileCache.MIN_ZOOM, Math.min(BaseTileCache.MAX_ZOOM, (int) Math.floor(zoom)));
            int n = 1 << rz;
            double halfU = (w * 0.5) / worldPx;
            double halfV = (h * 0.5) / worldPx;
            int tx0 = Math.max(0, (int) Math.floor((camU - halfU) * n));
            int tx1 = Math.min(n - 1, (int) Math.floor((camU + halfU) * n));
            int ty0 = Math.max(0, (int) Math.floor((camV - halfV) * n));
            int ty1 = Math.min(n - 1, (int) Math.floor((camV + halfV) * n));
            boolean night = theme.night;

            for (int ty = ty0; ty <= ty1; ty++) {
                float top = (float) (((ty / (double) n) - camV) * worldPx + cy);
                float bot = (float) ((((ty + 1) / (double) n) - camV) * worldPx + cy);
                for (int tx = tx0; tx <= tx1; tx++) {
                    float left = (float) (((tx / (double) n) - camU) * worldPx + cx);
                    float right = (float) ((((tx + 1) / (double) n) - camU) * worldPx + cx);
                    dstRect.set(left - 0.5f, top - 0.5f, right + 0.5f, bot + 0.5f);

                    Bitmap exact = baseTiles.getExactIfPresent(rz, tx, ty, night);
                    int alpha = exact != null ? baseTiles.fadeAlpha(night, rz, tx, ty, now) : 0;
                    if (exact == null || alpha < 255) {
                        Bitmap parent = baseTiles.getParentFallback(rz, tx, ty, night, srcRect);
                        if (parent != null) {
                            tilePaint.setAlpha(255);
                            c.drawBitmap(parent, srcRect, dstRect, tilePaint);
                        }
                    }
                    if (exact != null) {
                        if (alpha < 255) anim = true;
                        srcRect.set(0, 0, exact.getWidth(), exact.getHeight());
                        tilePaint.setAlpha(alpha);
                        c.drawBitmap(exact, srcRect, dstRect, tilePaint);
                    } else {
                        baseTiles.request(rz, tx, ty, night, wifiOnline);
                    }
                }
            }
            tilePaint.setAlpha(255);
            return anim;
        }

        private boolean drawRegionsLayer(Canvas c, double worldPx, float cx, float cy, int w, int h, long now) {
            boolean anim = false;
            float zoomFade = zoom >= 10.5f ? 0.45f : 1f;
            int placedCount = 0;

            // Pass 1: polygon fills & outlines (zero allocations)
            for (int i = 0; i < regionVisuals.length; i++) {
                RegionVisual rv = regionVisuals[i];
                RegionCatalog.Region r = rv.region;
                rv.pillDrawn = false;

                float x0 = (float) ((r.minU - camU) * worldPx + cx);
                float y0 = (float) ((r.minV - camV) * worldPx + cy);
                float x1 = (float) ((r.maxU - camU) * worldPx + cx);
                float y1 = (float) ((r.maxV - camV) * worldPx + cy);
                if (x1 < -16f || x0 > w + 16f || y1 < -16f || y0 > h + 16f) continue;
                if (x1 - x0 < 4f && y1 - y0 < 4f) continue;

                regionPath.rewind();
                float[] uv = r.uvPoly;
                regionPath.moveTo((float) ((uv[0] - camU) * worldPx + cx),
                        (float) ((uv[1] - camV) * worldPx + cy));
                for (int k = 2; k < uv.length; k += 2) {
                    regionPath.lineTo((float) ((uv[k] - camU) * worldPx + cx),
                            (float) ((uv[k + 1] - camV) * worldPx + cy));
                }
                regionPath.close();

                boolean isSel = r == selectedRegion;
                int st = rv.state;
                if (st == STATE_DOWNLOADING) {
                    anim = true;
                    regionFill.setColor(Theme.alpha(theme.accent, (isSel ? 0.14f : 0.08f) * zoomFade));
                    c.drawPath(regionPath, regionFill);
                    float pulse = 0.22f + 0.08f * (float) Math.sin((now % 1400L) * (2.0 * Math.PI / 1400.0));
                    c.save();
                    c.clipPath(regionPath);
                    float fillTop = y1 - (y1 - y0) * rv.progress;
                    regionFill.setColor(Theme.alpha(theme.accent, pulse * zoomFade));
                    c.drawRect(x0, fillTop, x1, y1, regionFill);
                    c.restore();

                    regionStroke.setPathEffect(null);
                    regionStroke.setColor(theme.accent);
                    regionStroke.setStrokeWidth(isSel ? 3.2f : 2.4f);
                    c.drawPath(regionPath, regionStroke);
                } else if (st == STATE_QUEUED) {
                    regionFill.setColor(Theme.alpha(theme.amber, (isSel ? 0.20f : 0.13f) * zoomFade));
                    c.drawPath(regionPath, regionFill);
                    regionStroke.setPathEffect(dashEffect);
                    regionStroke.setColor(theme.amber);
                    regionStroke.setStrokeWidth(isSel ? 2.8f : 1.8f);
                    c.drawPath(regionPath, regionStroke);
                } else if (st == STATE_PAUSED) {
                    regionFill.setColor(Theme.alpha(theme.amber, (isSel ? 0.24f : 0.17f) * zoomFade));
                    c.drawPath(regionPath, regionFill);
                    regionStroke.setPathEffect(dashEffect);
                    regionStroke.setColor(theme.amber);
                    regionStroke.setStrokeWidth(isSel ? 3.0f : 2.0f);
                    c.drawPath(regionPath, regionStroke);
                } else if (st == STATE_ERROR) {
                    regionFill.setColor(Theme.alpha(theme.red, 0.16f * zoomFade));
                    c.drawPath(regionPath, regionFill);
                    regionStroke.setPathEffect(dashEffect);
                    regionStroke.setColor(theme.red);
                    regionStroke.setStrokeWidth(isSel ? 3.0f : 2.0f);
                    c.drawPath(regionPath, regionStroke);
                } else if (st == STATE_DOWNLOADED) {
                    regionFill.setColor(Theme.alpha(theme.green, (isSel ? 0.26f : 0.16f) * zoomFade));
                    c.drawPath(regionPath, regionFill);
                    regionStroke.setPathEffect(null);
                    regionStroke.setColor(Theme.alpha(theme.green, isSel ? 1f : 0.80f));
                    regionStroke.setStrokeWidth(isSel ? 3.0f : 1.8f);
                    c.drawPath(regionPath, regionStroke);
                } else {
                    float fillA = isSel ? 0.11f : (theme.night ? 0.05f : 0.03f);
                    regionFill.setColor(Theme.alpha(isSel ? theme.accent : theme.ink, fillA * zoomFade));
                    c.drawPath(regionPath, regionFill);
                    regionStroke.setPathEffect(isSel ? null : dashEffect);
                    regionStroke.setColor(isSel ? theme.accent : Theme.alpha(theme.ink3, 0.55f));
                    regionStroke.setStrokeWidth(isSel ? 2.8f : 1.3f);
                    c.drawPath(regionPath, regionStroke);
                }
            }

            // Pass 2: centered pill badges (drawn at zoom >= 3.8 or when active/selected)
            Paint.FontMetrics fm = pillText.getFontMetrics();
            float textBaselineOff = -(fm.ascent + fm.descent) * 0.5f;
            for (int i = 0; i < regionVisuals.length; i++) {
                RegionVisual rv = regionVisuals[i];
                RegionCatalog.Region r = rv.region;
                boolean isSel = r == selectedRegion;
                int st = rv.state;
                if (zoom < 3.8f && st == STATE_NONE && !isSel) continue;

                float x0 = (float) ((r.minU - camU) * worldPx + cx);
                float y0 = (float) ((r.minV - camV) * worldPx + cy);
                float x1 = (float) ((r.maxU - camU) * worldPx + cx);
                float y1 = (float) ((r.maxV - camV) * worldPx + cy);
                if (x1 - x0 < 34f || y1 - y0 < 18f) continue;

                float lx = (float) ((r.labelU - camU) * worldPx + cx);
                float ly = (float) ((r.labelV - camV) * worldPx + cy);
                float pw = rv.pillWidth;
                float ph = 22f;
                float pl = lx - pw * 0.5f, pt = ly - ph * 0.5f, pr = lx + pw * 0.5f, pb = ly + ph * 0.5f;
                if (pt < 68f || pb > 480f || pr < 12f || pl > w - 72f) continue;

                if (!isSel && st != STATE_DOWNLOADING) {
                    boolean clash = false;
                    for (int p = 0; p < placedCount; p++) {
                        int o = p * 4;
                        if (pl < placedPills[o + 2] + 4f && pr > placedPills[o] - 4f
                                && pt < placedPills[o + 3] + 3f && pb > placedPills[o + 1] - 3f) {
                            clash = true;
                            break;
                        }
                    }
                    if (clash) continue;
                }
                if (placedCount < 64) {
                    int o = placedCount * 4;
                    placedPills[o] = pl;
                    placedPills[o + 1] = pt;
                    placedPills[o + 2] = pr;
                    placedPills[o + 3] = pb;
                    placedCount++;
                }

                rv.pillRect.set(pl, pt, pr, pb);
                rv.pillDrawn = true;

                if (st == STATE_DOWNLOADING) {
                    pillBg.setColor(theme.accent);
                    pillStroke.setColor(0);
                    pillText.setColor(0xFFFFFFFF);
                } else if (st == STATE_QUEUED || st == STATE_PAUSED) {
                    pillBg.setColor(theme.night ? 0xEB221C12 : 0xF2FFF8EC);
                    pillStroke.setColor(Theme.alpha(theme.amber, 0.70f));
                    pillText.setColor(theme.amber);
                } else if (st == STATE_ERROR) {
                    pillBg.setColor(theme.night ? 0xEB241315 : 0xF2FFF0F0);
                    pillStroke.setColor(Theme.alpha(theme.red, 0.75f));
                    pillText.setColor(theme.red);
                } else if (st == STATE_DOWNLOADED) {
                    pillBg.setColor(theme.night ? 0xEB102216 : 0xF2EFFBF2);
                    pillStroke.setColor(Theme.alpha(theme.green, isSel ? 1f : 0.65f));
                    pillText.setColor(theme.green);
                } else {
                    pillBg.setColor(theme.night ? 0xE0181A1F : 0xEBFFFFFF);
                    pillStroke.setColor(isSel ? theme.accent : theme.hairline);
                    pillText.setColor(isSel ? theme.accent : theme.ink);
                }

                c.drawRoundRect(rv.pillRect, 11f, 11f, pillBg);
                if ((pillStroke.getColor() >>> 24) != 0) {
                    c.drawRoundRect(rv.pillRect, 11f, 11f, pillStroke);
                }
                c.drawText(rv.pillLabel, lx, ly + textBaselineOff, pillText);
            }
            return anim;
        }

        private boolean drawLooseCoverageLayer(Canvas c, double worldPx, float cx, float cy, int w, int h, long now) {
            if (coverage.tileCount() == 0) return false;
            int g = theme.green;
            int n = TileCoverageIndex.MAX_COORD;
            double halfU = (w * 0.5) / worldPx;
            double halfV = (h * 0.5) / worldPx;
            int x0 = Math.max(0, (int) Math.floor((camU - halfU) * n));
            int x1 = Math.min(n - 1, (int) Math.floor((camU + halfU) * n));
            int y0 = Math.max(0, (int) Math.floor((camV - halfV) * n));
            int y1 = Math.min(n - 1, (int) Math.floor((camV + halfV) * n));
            covFill.setColor(Theme.alpha(g, 0.22f));
            covStroke.setColor(Theme.alpha(g, 0.45f));
            for (int ty = y0; ty <= y1; ty++) {
                float top = (float) ((ty / (double) n - camV) * worldPx + cy);
                float bot = (float) (((ty + 1) / (double) n - camV) * worldPx + cy);
                for (int tx = x0; tx <= x1; tx++) {
                    if (!coverage.contains(tx, ty)) continue;
                    float left = (float) ((tx / (double) n - camU) * worldPx + cx);
                    float right = (float) (((tx + 1) / (double) n - camU) * worldPx + cx);
                    c.drawRect(left, top, right, bot, covFill);
                    if (right - left >= 5f) c.drawRect(left, top, right, bot, covStroke);
                }
            }
            return false;
        }

        private void drawRoutesLayer(Canvas c, double worldPx, float cx, float cy, int w, int h) {
            List<float[]> list;
            synchronized (ROUTE_LOCK) { list = cachedRouteUvs; }
            if (list == null || list.isEmpty() || zoom < 7.0f) return;
            routePath.rewind();
            for (float[] uv : list) {
                boolean vis = false;
                for (int i = 0; i < uv.length; i += 2) {
                    float x = (float) ((uv[i] - camU) * worldPx + cx);
                    float y = (float) ((uv[i + 1] - camV) * worldPx + cy);
                    if (x >= -20f && x <= w + 20f && y >= -20f && y <= h + 20f) vis = true;
                    if (i == 0) routePath.moveTo(x, y);
                    else routePath.lineTo(x, y);
                }
                if (vis) c.drawPath(routePath, routePaint);
                routePath.rewind();
            }
        }

        private boolean drawGpsPin(Canvas c, double worldPx, float cx, float cy, long now) {
            double lat = hasGps ? gpsLat : MapTileStore.RegionDownload.DEFAULT_LAT;
            double lon = hasGps ? gpsLon : MapTileStore.RegionDownload.DEFAULT_LON;
            float sx = (float) ((OfflineBasemap.lonToU(lon) - camU) * worldPx + cx);
            float sy = (float) ((OfflineBasemap.latToV(lat) - camV) * worldPx + cy);
            if (sx < -40f || sx > getWidth() + 40f || sy < -40f || sy > getHeight() + 40f) return false;
            if (hasGps) {
                float pulse = ((now % 1800L) / 1800f);
                gpsPaint.setColor(Theme.alpha(theme.accent, 0.32f * (1f - pulse)));
                c.drawCircle(sx, sy, 8f + 16f * pulse, gpsPaint);
                gpsPaint.setColor(0xFFFFFFFF);
                c.drawCircle(sx, sy, 7.5f, gpsPaint);
                gpsPaint.setColor(theme.accent);
                c.drawCircle(sx, sy, 5.2f, gpsPaint);
                return true;
            }
            gpsPaint.setColor(0xFFFFFFFF);
            c.drawCircle(sx, sy, 6.5f, gpsPaint);
            gpsPaint.setColor(theme.ghost);
            c.drawCircle(sx, sy, 4.5f, gpsPaint);
            return false;
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Floating Top Pills & Right-Side Tool Buttons

    private static final class BackPill extends View implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(22);
        private final TextPaint text = Ui.text(Ui.BOLD, 15.5f);
        private final Drawable icon;

        BackPill(Context c) {
            super(c);
            icon = c.getDrawable(R.drawable.ic_chevron_left).mutate();
            Ui.press(this);
            setClickable(true);
            setWillNotDraw(false);
        }

        @Override public void applyTheme(Theme t) {
            card.theme(t);
            text.setColor(t.ink);
            icon.setTint(t.ink);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            int h = getHeight();
            icon.setBounds(12, (h - 22) / 2, 34, (h + 22) / 2);
            icon.draw(c);
            Paint.FontMetrics fm = text.getFontMetrics();
            c.drawText("Back", 38f, h * 0.5f - (fm.ascent + fm.descent) * 0.5f, text);
        }
    }

    private final class StoragePill extends View implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(22);
        private final TextPaint title = Ui.text(Ui.BOLD, 14.5f);
        private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private Theme t = Theme.DAY;

        StoragePill(Context c) {
            super(c);
            setClickable(true);
            setWillNotDraw(false);
        }

        @Override public void applyTheme(Theme theme) {
            this.t = theme;
            card.theme(theme);
            title.setColor(theme.ink);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            int w = getWidth();
            long bytes = totalStoredBytes();
            int packs = downloader.installedCount();
            String msg;
            if (packs > 0) {
                msg = String.format(Locale.US, "Offline Maps · %s stored · %d %s",
                        formatBytes(bytes), packs, packs == 1 ? "pack" : "packs");
            } else {
                msg = String.format(Locale.US, "Offline Maps · %s stored", formatBytes(bytes));
            }
            c.drawText(Ui.fit(msg, title, w - 32f), 16f, 26f, title);

            float ratio = Math.min(1f, bytes / (float) MapTileStore.CACHE_LIMIT_BYTES);
            barPaint.setColor(t.surface2);
            r.set(16f, 35f, w - 16f, 40f);
            c.drawRoundRect(r, 2.5f, 2.5f, barPaint);
            if (ratio > 0f) {
                barPaint.setColor(ratio > 0.9f ? t.amber : t.green);
                float fillW = Math.max(5f, (w - 32f) * ratio);
                r.set(16f, 35f, 16f + fillW, 40f);
                c.drawRoundRect(r, 2.5f, 2.5f, barPaint);
            }
        }
    }

    private final class BuildingsPill extends View implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(22);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint text = Ui.text(Ui.BOLD, 13.5f);
        private final RectF r = new RectF();
        private Theme t = Theme.DAY;

        BuildingsPill(Context c) {
            super(c);
            Ui.press(this);
            setClickable(true);
            setWillNotDraw(false);
        }

        @Override public void applyTheme(Theme theme) {
            this.t = theme;
            card.theme(theme);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            int w = getWidth(), h = getHeight();
            if (includeBuildings) {
                fill.setColor(t.accentSoft);
                r.set(4f, 4f, w - 4f, h - 4f);
                c.drawRoundRect(r, 18f, 18f, fill);
            }
            dot.setColor(includeBuildings ? t.accent : t.ink3);
            c.drawCircle(18f, h * 0.5f, 4.2f, dot);
            text.setColor(includeBuildings ? t.accent : t.ink2);
            Paint.FontMetrics fm = text.getFontMetrics();
            String label = includeBuildings ? "3D Buildings: On" : "3D Buildings: Off";
            c.drawText(label, 29f, h * 0.5f - (fm.ascent + fm.descent) * 0.5f, text);
        }
    }

    private final class WifiPill extends View implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(22);
        private final TextPaint text = Ui.text(Ui.BOLD, 14f);
        private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
        private Theme t = Theme.DAY;

        WifiPill(Context c) {
            super(c);
            Ui.press(this);
            setClickable(true);
            setWillNotDraw(false);
        }

        @Override public void applyTheme(Theme theme) {
            this.t = theme;
            card.theme(theme);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            int w = getWidth(), h = getHeight();
            dot.setColor(wifiOnline ? t.green : t.amber);
            c.drawCircle(18f, h * 0.5f, 4.5f, dot);
            text.setColor(wifiOnline ? t.ink : t.amber);
            Paint.FontMetrics fm = text.getFontMetrics();
            c.drawText(Ui.fit(wifiLabel, text, w - 40f), 30f, h * 0.5f - (fm.ascent + fm.descent) * 0.5f, text);
        }
    }

    private final class RoutesChip extends View implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(22);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint text = Ui.text(Ui.BOLD, 15.5f);
        private final RectF r = new RectF();
        private Theme t = Theme.DAY;

        RoutesChip(Context c) {
            super(c);
            text.setTextAlign(Paint.Align.CENTER);
            Ui.press(this);
            setClickable(true);
            setWillNotDraw(false);
        }

        @Override public void applyTheme(Theme theme) {
            this.t = theme;
            card.theme(theme);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            int w = getWidth(), h = getHeight();
            if (routesVisible) {
                fill.setColor(t.accentSoft);
                r.set(4f, 4f, w - 4f, h - 4f);
                c.drawRoundRect(r, 18f, 18f, fill);
            }
            text.setColor(routesVisible ? t.accent : t.ink2);
            Paint.FontMetrics fm = text.getFontMetrics();
            c.drawText("R", w * 0.5f, h * 0.5f - (fm.ascent + fm.descent) * 0.5f, text);
        }
    }

    private static final class MapToolBtn extends View implements Theme.Themed {
        static final int ICON_PLUS = 0, ICON_MINUS = 1, ICON_GPS = 2, ICON_FIT = 3;

        private final CardDrawable card = new CardDrawable(16);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int iconType;
        private Theme t = Theme.DAY;

        MapToolBtn(Context c, int iconType) {
            super(c);
            this.iconType = iconType;
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(2.2f);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            Ui.press(this);
            setClickable(true);
            setWillNotDraw(false);
        }

        @Override public void applyTheme(Theme theme) {
            this.t = theme;
            card.theme(theme);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            float cx = getWidth() * 0.5f, cy = getHeight() * 0.5f;
            stroke.setColor(isEnabled() ? t.ink : t.ink3);
            if (iconType == ICON_PLUS) {
                c.drawLine(cx - 8f, cy, cx + 8f, cy, stroke);
                c.drawLine(cx, cy - 8f, cx, cy + 8f, stroke);
            } else if (iconType == ICON_MINUS) {
                c.drawLine(cx - 8f, cy, cx + 8f, cy, stroke);
            } else if (iconType == ICON_GPS) {
                c.drawCircle(cx, cy, 7f, stroke);
                c.drawLine(cx, cy - 11f, cx, cy - 7f, stroke);
                c.drawLine(cx, cy + 7f, cx, cy + 11f, stroke);
                c.drawLine(cx - 11f, cy, cx - 7f, cy, stroke);
                c.drawLine(cx + 7f, cy, cx + 11f, cy, stroke);
                stroke.setStyle(Paint.Style.FILL);
                c.drawCircle(cx, cy, 2.5f, stroke);
                stroke.setStyle(Paint.Style.STROKE);
            } else {
                float d = 8f, s = 4f;
                c.drawLine(cx - d, cy - d, cx - d + s, cy - d, stroke);
                c.drawLine(cx - d, cy - d, cx - d, cy - d + s, stroke);
                c.drawLine(cx + d, cy - d, cx + d - s, cy - d, stroke);
                c.drawLine(cx + d, cy - d, cx + d, cy - d + s, stroke);
                c.drawLine(cx - d, cy + d, cx - d + s, cy + d, stroke);
                c.drawLine(cx - d, cy + d, cx - d, cy + d - s, stroke);
                c.drawLine(cx + d, cy + d, cx + d - s, cy + d, stroke);
                c.drawLine(cx + d, cy + d, cx + d, cy + d - s, stroke);
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Context-Sensitive Bottom Dock (Direct Region Actions / Live Progress / Country Shortcut)

    private final class BottomDock extends FrameLayout implements Theme.Themed {
        private static final int MODE_IDLE = 0;
        private static final int MODE_COUNTRY_SHORTCUT = 1;
        private static final int MODE_UNDOWNLOADED = 2;
        private static final int MODE_DOWNLOADED = 3;
        private static final int MODE_DOWNLOADING = 4;
        private static final int MODE_PAUSED = 5;
        private static final int MODE_QUEUED = 6;
        private static final int MODE_ERROR = 7;

        private final CardDrawable card = new CardDrawable(22);
        private final TextPaint titlePaint = Ui.text(Ui.BOLD, 16.5f);
        private final TextPaint subPaint = Ui.text(Ui.REGULAR, 13.5f);
        private final TextPaint bytesPaint = Ui.text(Ui.MEDIUM, 14.5f);
        private final TextPaint btnPaint = Ui.text(Ui.BOLD, 14.5f);
        private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF barRect = new RectF();
        private final Btn primaryBtn, secondaryBtn, dismissBtn;

        private Theme t = Theme.DAY;
        private int mode = MODE_IDLE;
        private RegionCatalog.Region targetRegion;
        private RegionCatalog.Country targetCountry;
        private MapTileStore.RegionPackDownloader.Progress activeProg;
        private HmapPack.PackInfo activePack;
        private String line1 = "", line2 = "", rightText = "";
        private float textMaxW = 600f;
        private float barRight = 720f;
        private float barFrac;

        BottomDock(Context c) {
            super(c);
            setClickable(true);
            setWillNotDraw(false);
            setClipChildren(false);
            bytesPaint.setTextAlign(Paint.Align.RIGHT);

            secondaryBtn = Ui.place(this, new Btn(c).label("", btnPaint).radius(14),
                    560, 25, 160, 48);
            primaryBtn = Ui.place(this, new Btn(c).label("", Ui.text(Ui.BOLD, 14.5f)).radius(14),
                    730, 25, 190, 48);
            dismissBtn = Ui.place(this, new Btn(c).label("\u2715", Ui.text(Ui.BOLD, 15f)).radius(14),
                    934, 25, 48, 48);

            primaryBtn.setOnClickListener(v -> onPrimaryAction());
            secondaryBtn.setOnClickListener(v -> onSecondaryAction());
            dismissBtn.setOnClickListener(v -> onEmptyMapTapped());
        }

        private void onPrimaryAction() {
            if (mode == MODE_UNDOWNLOADED && targetRegion != null) {
                startRegionDownload(targetRegion, false);
            } else if (mode == MODE_DOWNLOADED && targetRegion != null) {
                downloader.deleteRegion(targetRegion.id, () -> refreshAllUi());
            } else if (mode == MODE_DOWNLOADING && targetRegion != null) {
                downloader.cancelRegion(targetRegion.id);
            } else if (mode == MODE_PAUSED && targetRegion != null) {
                downloader.resumeRegion(targetRegion.id);
            } else if (mode == MODE_QUEUED && targetRegion != null) {
                downloader.cancelRegion(targetRegion.id);
            } else if (mode == MODE_ERROR && targetRegion != null) {
                startRegionDownload(targetRegion, true);
            } else if (mode == MODE_COUNTRY_SHORTCUT && targetCountry != null) {
                startCountryDownload(targetCountry);
            } else if (mode == MODE_IDLE) {
                confirmClear();
            }
        }

        private void onSecondaryAction() {
            if (mode == MODE_UNDOWNLOADED && targetCountry != null) {
                startCountryDownload(targetCountry);
            } else if (mode == MODE_DOWNLOADED && targetRegion != null) {
                startRegionDownload(targetRegion, true);
            } else if (mode == MODE_DOWNLOADING) {
                downloader.pauseCurrent();
            } else if (mode == MODE_PAUSED && targetRegion != null) {
                downloader.cancelRegion(targetRegion.id);
            } else if (mode == MODE_ERROR && targetRegion != null) {
                downloader.cancelRegion(targetRegion.id);
            } else if (mode == MODE_COUNTRY_SHORTCUT) {
                confirmClear();
            }
        }

        void refreshState() {
            RegionCatalog.Region sel = selectedRegion;
            MapTileStore.RegionPackDownloader.Progress selProg =
                    sel != null ? downloader.progressOf(sel.id) : null;
            HmapPack.PackInfo selPack = sel != null ? downloader.packInfo(sel.id) : null;

            RegionCatalog.Region shownReg = sel;
            MapTileStore.RegionPackDownloader.Progress prog = selProg;
            if (sel == null) {
                MapTileStore.RegionPackDownloader.Progress globalProg = downloader.activeOrPausedProgress();
                if (globalProg != null) {
                    shownReg = RegionCatalog.region(globalProg.regionId);
                    prog = globalProg;
                }
            }

            targetRegion = shownReg;
            targetCountry = shownReg != null ? RegionCatalog.country(shownReg.countryCode) : null;
            activeProg = prog;
            activePack = sel != null ? selPack : null;
            rightText = "";

            if (shownReg != null && prog != null
                    && prog.status == MapTileStore.RegionPackDownloader.Status.DOWNLOADING) {
                mode = MODE_DOWNLOADING;
                barFrac = prog.fraction();
                String prefix = countryBatchPrefix(prog.countryCode);
                line1 = String.format(Locale.US, "Downloading %s%s · %d%%",
                        prefix, shownReg.name, prog.percent());
                rightText = prog.chunksTotal > 0
                        ? String.format(Locale.US, "%s · %d/%d",
                        formatBytes(prog.bytesWritten), prog.chunksDone, prog.chunksTotal)
                        : "Preparing PMTiles…";
                barRight = 716f;
                textMaxW = 540f;
                Ui.move(secondaryBtn, 736, 25, 114, 48);
                Ui.move(primaryBtn, 860, 25, 122, 48);
                secondaryBtn.setVisibility(VISIBLE);
                secondaryBtn.setEnabled(true);
                secondaryBtn.label("Pause");
                secondaryBtn.colors(t.fill, t.fillActive, t.ink);
                primaryBtn.setVisibility(VISIBLE);
                primaryBtn.setEnabled(true);
                primaryBtn.label("Cancel");
                primaryBtn.colors(Theme.alpha(t.red, t.night ? 0.20f : 0.12f),
                        Theme.alpha(t.red, 0.30f), t.red);
                dismissBtn.setVisibility(GONE);
                titlePaint.setColor(t.ink);
                bytesPaint.setColor(t.ink2);
            } else if (shownReg != null && prog != null
                    && prog.status == MapTileStore.RegionPackDownloader.Status.PAUSED) {
                mode = MODE_PAUSED;
                barFrac = prog.fraction();
                line1 = String.format(Locale.US, "Paused · %s (%d%%)", shownReg.name, prog.percent());
                rightText = prog.errorMessage != null ? prog.errorMessage : formatBytes(prog.bytesWritten);
                barRight = 716f;
                textMaxW = 520f;
                Ui.move(secondaryBtn, 736, 25, 114, 48);
                Ui.move(primaryBtn, 860, 25, 122, 48);
                secondaryBtn.setVisibility(VISIBLE);
                secondaryBtn.setEnabled(true);
                secondaryBtn.label("Discard");
                secondaryBtn.colors(Theme.alpha(t.red, t.night ? 0.20f : 0.12f),
                        Theme.alpha(t.red, 0.30f), t.red);
                primaryBtn.setVisibility(VISIBLE);
                primaryBtn.setEnabled(true);
                primaryBtn.label("Resume");
                primaryBtn.colors(t.accent, Theme.over(0x33000000, t.accent), 0xFFFFFFFF);
                dismissBtn.setVisibility(GONE);
                titlePaint.setColor(t.amber);
                bytesPaint.setColor(t.ink2);
            } else if (shownReg != null && prog != null
                    && prog.status == MapTileStore.RegionPackDownloader.Status.QUEUED) {
                mode = MODE_QUEUED;
                line1 = "Queued · " + shownReg.name;
                long est = RegionCatalog.estimatedBytes(shownReg, prog.includeBuildings);
                line2 = "Waiting in download queue · ~" + formatCompactMb(est);
                textMaxW = 740f;
                secondaryBtn.setVisibility(GONE);
                Ui.move(primaryBtn, 800, 25, 122, 48);
                primaryBtn.setVisibility(VISIBLE);
                primaryBtn.setEnabled(true);
                primaryBtn.label("Cancel");
                primaryBtn.colors(Theme.alpha(t.red, t.night ? 0.20f : 0.12f),
                        Theme.alpha(t.red, 0.30f), t.red);
                if (sel != null) {
                    Ui.move(dismissBtn, 934, 25, 48, 48);
                    dismissBtn.setVisibility(VISIBLE);
                } else {
                    dismissBtn.setVisibility(GONE);
                }
                titlePaint.setColor(t.amber);
                subPaint.setColor(t.ink2);
            } else if (shownReg != null && prog != null
                    && prog.status == MapTileStore.RegionPackDownloader.Status.ERROR) {
                mode = MODE_ERROR;
                line1 = "Download failed · " + shownReg.name;
                line2 = prog.errorMessage != null ? prog.errorMessage : "Check Wi-Fi connection and retry";
                textMaxW = 680f;
                Ui.move(secondaryBtn, 736, 25, 114, 48);
                Ui.move(primaryBtn, 860, 25, 122, 48);
                secondaryBtn.setVisibility(VISIBLE);
                secondaryBtn.setEnabled(true);
                secondaryBtn.label("Dismiss");
                secondaryBtn.colors(t.fill, t.fillActive, t.ink);
                primaryBtn.setVisibility(VISIBLE);
                primaryBtn.setEnabled(true);
                primaryBtn.label("Retry");
                primaryBtn.colors(t.accent, Theme.over(0x33000000, t.accent), 0xFFFFFFFF);
                dismissBtn.setVisibility(GONE);
                titlePaint.setColor(t.red);
                subPaint.setColor(t.ink2);
            } else if (sel != null && selPack != null) {
                mode = MODE_DOWNLOADED;
                line1 = "\u2713 " + sel.name + " · " + formatBytes(selPack.fileSizeBytes);
                line2 = (selPack.includeBuildings ? "Roads + 3D Buildings" : "Roads only")
                        + String.format(Locale.US, " · %,d tiles", selPack.tileCount)
                        + (selPack.includeBuildings != includeBuildings ? " · Tap Update to switch mode" : "");
                textMaxW = 640f;
                Ui.move(secondaryBtn, 680, 25, 116, 48);
                Ui.move(primaryBtn, 806, 25, 116, 48);
                Ui.move(dismissBtn, 934, 25, 48, 48);
                secondaryBtn.setVisibility(VISIBLE);
                secondaryBtn.setEnabled(true);
                secondaryBtn.label("Update");
                secondaryBtn.colors(t.accentSoft, Theme.alpha(t.accent, 0.28f), t.accent);
                primaryBtn.setVisibility(VISIBLE);
                primaryBtn.setEnabled(true);
                primaryBtn.label("Delete");
                primaryBtn.colors(Theme.alpha(t.red, t.night ? 0.20f : 0.12f),
                        Theme.alpha(t.red, 0.30f), t.red);
                dismissBtn.setVisibility(VISIBLE);
                titlePaint.setColor(t.green);
                subPaint.setColor(t.ink2);
            } else if (sel != null) {
                mode = MODE_UNDOWNLOADED;
                long regBytes = RegionCatalog.estimatedBytes(sel, includeBuildings);
                long countryMissingBytes = 0L;
                int countryMissingCount = 0;
                if (targetCountry != null && targetCountry.regions.size() > 1) {
                    for (RegionCatalog.Region cr : targetCountry.regions) {
                        if (downloader.packInfo(cr.id) == null) {
                            countryMissingCount++;
                            countryMissingBytes += RegionCatalog.estimatedBytes(cr, includeBuildings);
                        }
                    }
                }
                line1 = sel.name;
                line2 = formatCompactMb(regBytes) + " · "
                        + (includeBuildings ? "Roads + 3D Buildings" : "Roads only")
                        + " · " + sel.subtitle;
                boolean showAllCountry = countryMissingCount > 1;
                if (showAllCountry) {
                    textMaxW = 480f;
                    Ui.move(secondaryBtn, 514, 25, 206, 48);
                    Ui.move(primaryBtn, 730, 25, 192, 48);
                    secondaryBtn.setVisibility(VISIBLE);
                    secondaryBtn.setEnabled(true);
                    secondaryBtn.label(Ui.fit("All " + targetCountry.name + " (" + formatCompactMb(countryMissingBytes) + ")", btnPaint, 184f));
                    secondaryBtn.colors(t.accentSoft, Theme.alpha(t.accent, 0.28f), t.accent);
                } else {
                    textMaxW = 680f;
                    secondaryBtn.setVisibility(GONE);
                    Ui.move(primaryBtn, 730, 25, 192, 48);
                }
                Ui.move(dismissBtn, 934, 25, 48, 48);
                primaryBtn.setVisibility(VISIBLE);
                primaryBtn.setEnabled(true);
                primaryBtn.label("Download (" + formatCompactMb(regBytes) + ")");
                primaryBtn.colors(t.accent, Theme.over(0x33000000, t.accent), 0xFFFFFFFF);
                dismissBtn.setVisibility(VISIBLE);
                titlePaint.setColor(t.ink);
                subPaint.setColor(t.ink2);
            } else {
                RegionCatalog.Country centerC = findCountryAtCenter();
                long missingBytes = 0L;
                int saved = 0;
                int total = centerC != null ? centerC.regions.size() : 0;
                if (centerC != null) {
                    for (RegionCatalog.Region cr : centerC.regions) {
                        if (downloader.packInfo(cr.id) != null) saved++;
                        else missingBytes += RegionCatalog.estimatedBytes(cr, includeBuildings);
                    }
                }
                boolean hasAnyData = totalStoredBytes() > 0L || downloader.installedCount() > 0 || coverage.tileCount() > 0;
                if (centerC != null && missingBytes > 0L) {
                    mode = MODE_COUNTRY_SHORTCUT;
                    targetCountry = centerC;
                    line1 = String.format(Locale.US, "%s · %d/%d regions saved", centerC.name, saved, total);
                    line2 = formatCompactMb(missingBytes) + " remaining · "
                            + (includeBuildings ? "Roads + 3D Buildings" : "Roads only");
                    textMaxW = 556f;
                    Ui.move(primaryBtn, 594, 25, 266, 48);
                    Ui.move(secondaryBtn, 870, 25, 112, 48);
                    primaryBtn.setVisibility(VISIBLE);
                    primaryBtn.setEnabled(true);
                    primaryBtn.label(Ui.fit("Download " + centerC.name + " (" + formatCompactMb(missingBytes) + ")", btnPaint, 244f));
                    primaryBtn.colors(t.accent, Theme.over(0x33000000, t.accent), 0xFFFFFFFF);
                    secondaryBtn.setVisibility(VISIBLE);
                    secondaryBtn.setEnabled(hasAnyData);
                    secondaryBtn.label("Clear…");
                    if (hasAnyData) {
                        secondaryBtn.colors(Theme.alpha(t.red, t.night ? 0.18f : 0.12f),
                                Theme.alpha(t.red, 0.30f), t.red);
                    } else {
                        secondaryBtn.colors(t.fill, t.fill, t.ink3);
                    }
                    dismissBtn.setVisibility(GONE);
                } else {
                    mode = MODE_IDLE;
                    line1 = "Tap any region on the map to download";
                    line2 = (includeBuildings ? "Roads + 3D Buildings" : "Roads only")
                            + " · Or open Countries for 1-tap full-country packs";
                    textMaxW = 810f;
                    secondaryBtn.setVisibility(GONE);
                    dismissBtn.setVisibility(GONE);
                    Ui.move(primaryBtn, 862, 25, 120, 48);
                    primaryBtn.setVisibility(VISIBLE);
                    primaryBtn.setEnabled(hasAnyData);
                    primaryBtn.label("Clear…");
                    if (hasAnyData) {
                        primaryBtn.colors(Theme.alpha(t.red, t.night ? 0.18f : 0.12f),
                                Theme.alpha(t.red, 0.30f), t.red);
                    } else {
                        primaryBtn.colors(t.fill, t.fill, t.ink3);
                    }
                }
                titlePaint.setColor(t.ink);
                subPaint.setColor(t.ink2);
            }

            dismissBtn.colors(t.fill, t.fillActive, t.ink2);
            primaryBtn.invalidate();
            secondaryBtn.invalidate();
            dismissBtn.invalidate();
            invalidate();
        }

        private String countryBatchPrefix(String code) {
            RegionCatalog.Country c = RegionCatalog.country(code);
            if (c == null || c.regions.size() <= 1) return "";
            int total = c.regions.size();
            int doneOrActive = 0;
            int queued = 0;
            for (RegionCatalog.Region r : c.regions) {
                if (downloader.packInfo(r.id) != null) doneOrActive++;
                else {
                    MapTileStore.RegionPackDownloader.Progress p = downloader.progressOf(r.id);
                    if (p != null) {
                        if (p.status == MapTileStore.RegionPackDownloader.Status.DOWNLOADING) doneOrActive++;
                        else if (p.status == MapTileStore.RegionPackDownloader.Status.QUEUED) queued++;
                    }
                }
            }
            if (queued > 0 || (doneOrActive > 1 && doneOrActive <= total)) {
                return c.name + " (" + doneOrActive + "/" + total + ") · ";
            }
            return "";
        }

        @Override public void applyTheme(Theme theme) {
            this.t = theme;
            card.theme(theme);
            refreshState();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            if (mode == MODE_DOWNLOADING || mode == MODE_PAUSED) {
                c.drawText(Ui.fit(line1, titlePaint, textMaxW), 20f, 39f, titlePaint);
                c.drawText(rightText, barRight, 39f, bytesPaint);

                barPaint.setColor(t.surface2);
                barRect.set(20f, 54f, barRight, 66f);
                c.drawRoundRect(barRect, 6f, 6f, barPaint);
                if (barFrac > 0f) {
                    barPaint.setColor(mode == MODE_PAUSED ? t.amber : t.accent);
                    float fw = Math.max(10f, (barRight - 20f) * Math.min(1f, barFrac));
                    barRect.set(20f, 54f, 20f + fw, 66f);
                    c.drawRoundRect(barRect, 6f, 6f, barPaint);
                }
                return;
            }
            c.drawText(Ui.fit(line1, titlePaint, textMaxW), 20f, 43f, titlePaint);
            c.drawText(Ui.fit(line2, subPaint, textMaxW), 20f, 67f, subPaint);
        }
    }
}
