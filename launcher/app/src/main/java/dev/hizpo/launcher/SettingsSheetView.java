package dev.hizpo.launcher;

import android.animation.ObjectAnimator;
import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.DashPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** The right column when Settings is open: plate and ride height of the 3D car, and the unit's own settings apps. */
final class SettingsSheetView extends BounceScrollView implements Theme.Themed {
    interface Actions {
        void plate(String text);
        void ride(boolean front, int mm);
        void stuntHazards(boolean on);
        default void accessories(CarAccessories.State accessories) {}
        void reset();
        void launch(AppCatalog.App app);
        void openAndroidAuto();
        void disconnectAndroidAuto();
        void autoConnect(boolean on);
        void autoOpen(boolean on);
        default void aaDensity(int density) {}
        default void aaDockRight(boolean right) {}
        default void aaRes(int res) {}
        default void aaFps(int fps) {}
        default void openAaPreview() {}
        void routeTest(String asset, float speed);
        void resetWifi();
        void openWifiSettings();
        void restartUnit();
        default void openOfflineMaps() {}
        default void openCarBridge() {}
        default void carBridgeSettingsChanged() {}
        default void tabsChanged() {}
        default void aaNavChanged(boolean on) {}
        default void roadRiskChanged(boolean enabled) {}
        default void toast(String msg) {}
    }

    static final String PREFS_HOME = "home",
            TAB_RADIO = "tab_radio",
            TAB_MUSIC = "tab_music",
            TAB_VIDEO = "tab_video",
            TAB_AUX = "tab_aux";

    private static final Pattern SYSTEM = Pattern.compile("setting|equalizer|dsp", Pattern.CASE_INSENSITIVE);
    // Sizes for a finger: 52 px sliders and plate field, a 48 px reset button, 54 px rows
    private static final int CARD_W = 332, CARD_GAP = 10, ROW_H = 54,
            CAR_H = 354 + ROW_H,
            FUEL_H = 268,
            LINK_H = 38 + 8 * ROW_H + 6 + 48 + 16,
            AGENT_H = 432,
            STALK_H = 38 + StalkKeys.LABELS.length * ROW_H + 6 + 44 + 40,
            TABS_H = 38 + 4 * ROW_H + 8,
            MAP_BTN_Y = 38 + ROW_H + 12 + 24 + 46, MAP_H = MAP_BTN_Y + 48 + 16,
            ROUTE_H = 226,
            VOLUME_H = 38 + 44 + 40,
            THERMALS_H = 864,
            DEVICE_H = 38 + 2 * ROW_H + 6 + 48 + 10 + 48 + 10 + 48 + 10 + 48 + 16;

    private final Actions actions;
    private final FrameLayout content;
    private final CarCard carCard;
    private final AccessoriesSettingsCard accessoriesCard;
    private final FuelCard fuelCard;
    private final AndroidAutoCard aaCard;
    private final AgentCard agentCard;
    private final RouteCard routeCard;
    private final MapTilesCard mapTilesCard;
    private volatile double lastLat = Double.NaN, lastLon = Double.NaN;
    private final SoundSettingsCard soundCard;
    private final HardwareSettingsCard hardwareCard;
    private final ThermalsCard thermalsCard;
    private final DeviceCard deviceCard;
    private final SystemCard systemCard;
    private final AboutCard aboutCard;
    private final int accessoriesY;
    private final int baseAccessoriesH;
    private int lastAccessoriesH;
    private final int baseSoundY;
    private ObjectAnimator scrollAnim;
    private Theme theme = Theme.DAY;
    private List<AppCatalog.App> apps = java.util.Collections.emptyList();
    private DriveCard driveCard;
    private final TabsCard tabsCard;
    private static final java.util.concurrent.ExecutorService PROBE_EXEC =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "settings-probe");
                t.setDaemon(true);
                return t;
            });

    SettingsSheetView(Context c, Actions actions) {
        super(c);
        this.actions = actions;
        setVerticalScrollBarEnabled(false);
        setOverScrollMode(OVER_SCROLL_NEVER);
        // Keep BounceScrollView's clipChildren(true) so off-screen cards outside the 360x600 viewport
        // are never rasterized into hardware animation layers; content keeps clipChildren(false) so
        // visible cards' drop shadows bleed cleanly into its 12 px margins.
        content = new FrameLayout(c) {
            @Override public boolean hasOverlappingRendering() { return false; }
        };
        content.setClipChildren(false);
        addView(content, new ViewGroup.LayoutParams(360, 0));

        int y = 12;
        carCard = Ui.place(content, new CarCard(c), 12, y, CARD_W, CAR_H);
        y += CAR_H + CARD_GAP;
        accessoriesY = y;
        accessoriesCard = new AccessoriesSettingsCard(c, actions::accessories);
        lastAccessoriesH = baseAccessoriesH = accessoriesCard.cardHeight();
        accessoriesCard.onHeightChanged(this::relayoutFromAccessories);
        Ui.place(content, accessoriesCard, 12, accessoriesY, CARD_W, lastAccessoriesH);
        y += lastAccessoriesH + CARD_GAP;
        fuelCard = Ui.place(content, new FuelCard(c), 12, y, CARD_W, FUEL_H);
        y += FUEL_H + CARD_GAP;
        aaCard = Ui.place(content, new AndroidAutoCard(c), 12, y, CARD_W, LINK_H);
        y += LINK_H + CARD_GAP;
        agentCard = Ui.place(content, new AgentCard(c), 12, y, CARD_W, AGENT_H);
        y += AGENT_H + CARD_GAP;
        Ui.place(content, new StalkCard(c), 12, y, CARD_W, STALK_H);
        y += STALK_H + CARD_GAP;
        int driveH = driveCardHeight();
        driveCard = Ui.place(content, new DriveCard(c), 12, y, CARD_W, driveH);
        y += driveH + CARD_GAP;
        tabsCard = Ui.place(content, new TabsCard(c), 12, y, CARD_W, TABS_H);
        y += TABS_H + CARD_GAP;
        mapTilesCard = Ui.place(content, new MapTilesCard(c), 12, y, CARD_W, MAP_H);
        y += MAP_H + CARD_GAP;
        routeCard = Ui.place(content, new RouteCard(c), 12, y, CARD_W, ROUTE_H);
        y += ROUTE_H + CARD_GAP;
        Ui.place(content, new VolumeCard(c), 12, y, CARD_W, VOLUME_H);
        y += VOLUME_H + CARD_GAP;
        baseSoundY = y;
        soundCard = new SoundSettingsCard(c);
        soundCard.onHeightChanged(this::relayoutFromSound);
        Ui.place(content, soundCard, 12, soundY(), CARD_W, soundCard.cardHeight());
        hardwareCard = new HardwareSettingsCard(c);
        hardwareCard.onHeightChanged(this::relayoutFromHardware);
        Ui.place(content, hardwareCard, 12, hardwareY(), CARD_W, hardwareCard.cardHeight());
        thermalsCard = Ui.place(content, new ThermalsCard(c), 12, thermalsY(), CARD_W, THERMALS_H);
        deviceCard = Ui.place(content, new DeviceCard(c), 12, deviceY(), CARD_W, DEVICE_H);
        systemCard = new SystemCard(c);
        Ui.place(content, systemCard, 12, systemY(), CARD_W, systemCard.height());
        AboutCard about = new AboutCard(c);
        aboutCard = Ui.place(content, about, 12, aboutY(), CARD_W, about.height());
        content.getLayoutParams().height = contentHeight();
        setFocusable(true);
        setFocusableInTouchMode(true);
    }

    @Override public boolean hasOverlappingRendering() {
        return false;
    }

    static final int CULL_MARGIN_PX = 180;

    /**
     * Marks off-screen cards {@link View#INVISIBLE} (never {@link View#GONE}) based on scroll position
     * so entering Settings only records DisplayLists for visible cards while preserving exact scroll
     * bounds and never breaking scrolling (no {@code drawChild} override).
     */
    void updateVisibleCards() {
        int vh = getHeight();
        if (vh <= 0) vh = 600;
        int sy = getScrollY();
        int ty = Math.round(content.getTranslationY());
        int top = sy - ty - CULL_MARGIN_PX;
        int bottom = sy - ty + vh + CULL_MARGIN_PX;
        for (int i = 0, n = content.getChildCount(); i < n; i++) {
            View child = content.getChildAt(i);
            int ct = child.getTop();
            int cb = child.getBottom();
            if (cb <= ct) continue;
            int vis = (cb > top && ct < bottom) ? VISIBLE : INVISIBLE;
            if (child.getVisibility() != vis) {
                child.setVisibility(vis);
                if (vis == VISIBLE && child == thermalsCard) {
                    thermalsCard.syncIfDirty();
                }
            }
        }
    }

    /** Updates the Thermals & Performance card when a new background thermal sample arrives. */
    void onThermalSample(ThermalMonitor monitor, ThermalMonitor.Sample latest, ThermalMonitor.Level level) {
        if (thermalsCard != null) {
            thermalsCard.onSample(monitor, latest, level);
        }
    }

    /** Smoothly scrolls the Settings sheet to bring the Thermals & Performance card into view. */
    void scrollToThermals() {
        if (thermalsCard != null) thermalsCard.syncIfDirty();
        Runnable perform = () -> {
            if (scrollAnim != null) {
                scrollAnim.cancel();
                scrollAnim = null;
            }
            int vh = getHeight() > 0 ? getHeight() : 600;
            int maxScroll = Math.max(0, contentHeight() - vh);
            int targetY = Math.max(0, Math.min(maxScroll, thermalsY() - 12));
            int curY = getScrollY();
            if (Math.abs(targetY - curY) <= 1) {
                scrollTo(0, targetY);
                updateVisibleCards();
                return;
            }
            if (!isShown()) {
                scrollTo(0, targetY);
                updateVisibleCards();
                return;
            }
            ObjectAnimator a = ObjectAnimator.ofInt(this, "scrollY", curY, targetY);
            a.setDuration(320L);
            a.setInterpolator(Ui.OUT);
            scrollAnim = a;
            a.start();
        };
        if (getHeight() > 0 && isLaidOut()) {
            perform.run();
        } else {
            post(perform);
        }
    }

    @Override public boolean onInterceptTouchEvent(android.view.MotionEvent ev) {
        if (ev.getActionMasked() == android.view.MotionEvent.ACTION_DOWN && scrollAnim != null) {
            scrollAnim.cancel();
            scrollAnim = null;
        }
        return super.onInterceptTouchEvent(ev);
    }

    @Override protected void onDetachedFromWindow() {
        if (scrollAnim != null) {
            scrollAnim.cancel();
            scrollAnim = null;
        }
        super.onDetachedFromWindow();
    }

    @Override protected void onScrollChanged(int l, int t, int oldl, int oldt) {
        super.onScrollChanged(l, t, oldl, oldt);
        updateVisibleCards();
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        updateVisibleCards();
    }

    @Override protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (changedView == this && visibility == VISIBLE) {
            updateVisibleCards();
        }
    }

    void bind(HomeState s) {
        carCard.bind(s);
        accessoriesCard.bind(s.accessories);
        fuelCard.refresh();
        aaCard.setAutoConnect(s.autoConnect);
        aaCard.setAutoOpen(s.autoOpen);
        aaCard.setAaOptions(s.aaDensity, s.aaDockRight, s.aaRes, s.aaFps);
    }

    /** The phone link (HomeState.link), as it changes. */
    void setLink(String link) {
        aaCard.setLink(link);
    }

    /** Marks an in-flight user-initiated disconnect so status updates immediately. */
    void setDisconnecting(boolean disconnecting) {
        aaCard.setDisconnecting(disconnecting);
    }

    /** Refreshes Android Auto status: called as the sheet opens. */
    void refreshLink() {
        aaCard.refresh();
    }

    /** Reads the live Wi-Fi, hardware, thermal, fuel, and map cache status again: called as the sheet opens. */
    void refreshDevice() {
        deviceCard.refresh();
        thermalsCard.syncIfDirty();
        mapTilesCard.refresh();
        soundCard.refresh();
        hardwareCard.refresh();
        routeCard.ensureLoaded();
        fuelCard.refresh();
        agentCard.refresh();
        tabsCard.refresh();
        carCard.refreshUnits();
    }

    /** The latest GPS fix (any thread), where "Download area" centres; until then it falls back to Helsinki. */
    void setLastLocation(double lat, double lon) {
        if (Double.isNaN(lat) || Double.isNaN(lon)) return;
        lastLat = lat;
        lastLon = lon;
    }

    /** Shows "Resetting Wi-Fi..." and disables the reset button while a Wi-Fi reset runs. */
    void setWifiResetting(boolean resetting) {
        deviceCard.setResetting(resetting);
    }

    void setSelectedRoute(String asset) {
        routeCard.selectAsset(asset);
    }

    void setRouteSpeed(float speed) {
        routeCard.setSpeed(speed);
    }

    void setApps(List<AppCatalog.App> apps) {
        this.apps = apps == null ? java.util.Collections.emptyList() : apps;
        systemCard.setApps(apps);
        // The About card rides 10 px below the System card, which grows with the apps it lists
        Ui.move(aboutCard, 12, aboutY(), CARD_W, aboutCard.height());
        content.getLayoutParams().height = contentHeight();
        content.requestLayout();
        Ui.theme(systemCard, theme);
    }

    private int soundY() {
        return baseSoundY + (accessoriesCard.cardHeight() - baseAccessoriesH);
    }

    private int hardwareY() {
        return soundY() + soundCard.cardHeight() + CARD_GAP;
    }

    private int thermalsY() {
        return hardwareY() + hardwareCard.cardHeight() + CARD_GAP;
    }

    private int deviceY() {
        return thermalsY() + THERMALS_H + CARD_GAP;
    }

    private int systemY() {
        return deviceY() + DEVICE_H + CARD_GAP;
    }

    private int aboutY() {
        return systemY() + systemCard.height() + CARD_GAP;
    }

    private void relayoutFromAccessories() {
        int nextH = accessoriesCard.cardHeight();
        int delta = nextH - lastAccessoriesH;
        if (delta == 0) return;
        lastAccessoriesH = nextH;
        Ui.move(accessoriesCard, 12, accessoriesY, CARD_W, nextH);
        int accIdx = content.indexOfChild(accessoriesCard);
        int soundIdx = content.indexOfChild(soundCard);
        for (int i = accIdx + 1; i < soundIdx; i++) {
            View v = content.getChildAt(i);
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) v.getLayoutParams();
            Ui.move(v, lp.leftMargin, lp.topMargin + delta, lp.width, lp.height);
        }
        relayoutFromSound();
    }

    private void relayoutFromSound() {
        Ui.move(soundCard, 12, soundY(), CARD_W, soundCard.cardHeight());
        relayoutFromHardware();
    }

    private void relayoutFromHardware() {
        Ui.move(hardwareCard, 12, hardwareY(), CARD_W, hardwareCard.cardHeight());
        Ui.move(thermalsCard, 12, thermalsY(), CARD_W, THERMALS_H);
        Ui.move(deviceCard, 12, deviceY(), CARD_W, DEVICE_H);
        Ui.move(systemCard, 12, systemY(), CARD_W, systemCard.height());
        Ui.move(aboutCard, 12, aboutY(), CARD_W, aboutCard.height());
        content.getLayoutParams().height = contentHeight();
        content.requestLayout();
        updateVisibleCards();
    }

    /** Everything down to the About card, and 12 px under it. */
    private int contentHeight() {
        return aboutY() + aboutCard.height() + 12;
    }

    /** The driving view's switches again, after something else (a stalk button) has changed them. */
    void refreshDrive() {
        if (driveCard != null) driveCard.refresh();
    }

    private void applyThemeDeep() {
        Ui.theme(content, theme);
    }

    @Override public void applyTheme(Theme t) {
        theme = t;
        if (accessoriesCard != null) accessoriesCard.applyTheme(t);
        if (soundCard != null) soundCard.applyTheme(t);
        if (hardwareCard != null) hardwareCard.applyTheme(t);
        if (thermalsCard != null) thermalsCard.applyTheme(t);
    }

    void blur() {
        if (!carCard.plate.hasFocus()) return;
        carCard.plate.clearFocus();
        requestFocus();
        InputMethodManager imm = getContext().getSystemService(InputMethodManager.class);
        if (imm != null) imm.hideSoftInputFromWindow(getWindowToken(), 0);
    }

    // ---------------------------------------------------------------------------------------------

    private final class CarCard extends FrameLayout implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(22);
        private final Paint divider = new Paint();
        private final TextPaint eyebrow = Ui.text(Ui.BOLD, 12.5f, .06f), label = Ui.text(Ui.MEDIUM, 18),
                slider = Ui.text(Ui.MEDIUM, 17), out = Ui.text(Ui.MEDIUM, 17);
        final EditText plate;
        final SliderView front, rear;
        final ToggleRow hazards;
        final SegmentBar unitsBar;
        final Btn reset;
        private final PlateField field = new PlateField();
        private int frontMm = HomeState.DEFAULT_RIDE, rearMm = HomeState.DEFAULT_RIDE;
        private String frontText = mm(HomeState.DEFAULT_RIDE), rearText = mm(HomeState.DEFAULT_RIDE);
        private boolean binding;

        CarCard(Context c) {
            super(c);
            setWillNotDraw(false);
            setClipChildren(false);
            out.setTextAlign(Paint.Align.RIGHT);
            plate = new EditText(c);
            plate.setSingleLine();
            plate.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
            plate.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
            plate.setFilters(new InputFilter[]{new InputFilter.AllCaps(), new InputFilter.LengthFilter(8)});
            plate.setGravity(Gravity.CENTER);
            plate.setTypeface(Ui.BOLD);
            plate.setTextSize(19);
            plate.setLetterSpacing(.08f);
            plate.setPadding(PlateField.BAND + 8, 0, 10, 0); // centred in the plate beside the blue band
            plate.setHint(HomeState.DEFAULT_PLATE);
            plate.setBackground(field);
            plate.setSoundEffectsEnabled(false);
            plate.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int b, int d) { }
                @Override public void onTextChanged(CharSequence s, int a, int b, int d) { }
                @Override public void afterTextChanged(Editable e) {
                    if (!binding) actions.plate(e.toString());
                }
            });
            plate.setOnEditorActionListener((v, id, ev) -> {
                if (id == EditorInfo.IME_ACTION_DONE
                        || (ev != null && ev.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                    if (ev == null || ev.getAction() == KeyEvent.ACTION_DOWN) blur();
                    return true;
                }
                return false;
            });
            plate.setOnFocusChangeListener((v, focus) -> {
                field.focused(focus);
                if (!focus) { // show the plate as the car has it
                    String clean = PlateRenderer.format(plate.getText().toString());
                    if (!clean.equals(plate.getText().toString())) {
                        binding = true;
                        plate.setText(clean);
                        binding = false;
                    }
                }
            });
            Ui.place(this, plate, 157, 56, 156, 52);

            front = Ui.place(this, new SliderView(c, 8, 14).range(HomeState.RIDE_MIN, HomeState.RIDE_MAX, 1), 19, 146, 294, 52);
            rear = Ui.place(this, new SliderView(c, 8, 14).range(HomeState.RIDE_MIN, HomeState.RIDE_MAX, 1), 19, 230, 294, 52);
            front.listener(new RideListener(true));
            rear.listener(new RideListener(false));
            hazards = Ui.place(this, new ToggleRow(c, "Stunt hazards", on -> actions.stuntHazards(on)), 0, 294, 332, ROW_H);
            unitsBar = Ui.place(this, new SegmentBar(c, new String[]{"km/h \u00b7 \u00b0C", "mph \u00b7 \u00b0F"}, i -> {
                Units.setImperial(getContext(), i == 1);
                invalidate();
            }), 113, 348 + (ROW_H - 38) / 2, 200, 38);
            unitsBar.setContentDescription("Units");
            unitsBar.select(Units.isImperial(c) ? 1 : 0);
            reset = Ui.place(this, new Btn(c).label("Reset", Ui.text(Ui.BOLD, 16)), 185, 8, 128, 44);
            reset.setContentDescription("Reset defaults");
            reset.setOnClickListener(v -> {
                blur();
                actions.reset();
            });
            applyTheme(Theme.DAY);
        }

        private final class RideListener implements SliderView.Listener {
            private final boolean isFront;

            RideListener(boolean isFront) {
                this.isFront = isFront;
            }

            @Override public void onStart() { }

            @Override public void onChange(float v) {
                int mm = Math.round(v);
                if (isFront) {
                    frontMm = mm;
                    frontText = mm(mm);
                } else {
                    rearMm = mm;
                    rearText = mm(mm);
                }
                invalidate(19, isFront ? 116 : 200, 313, isFront ? 144 : 228);
                actions.ride(isFront, mm);
            }

            @Override public void onStop(float v) { }
        }

        void bind(HomeState s) {
            binding = true;
            if (!plate.hasFocus() && !plate.getText().toString().equals(s.plate)) plate.setText(s.plate);
            binding = false;
            if (!front.isSettling()) {
                frontMm = s.rideFront;
                frontText = mm(s.rideFront);
                front.setValue(s.rideFront);
            }
            if (!rear.isSettling()) {
                rearMm = s.rideRear;
                rearText = mm(s.rideRear);
                rear.setValue(s.rideRear);
            }
            hazards.set(s.stuntHazards);
            refreshUnits();
            invalidate();
        }

        void refreshUnits() {
            unitsBar.select(Units.isImperial(getContext()) ? 1 : 0);
        }

        @Override public void applyTheme(Theme t) {
            card.theme(t);
            divider.setColor(t.hairline);
            eyebrow.setColor(t.ink3);
            label.setColor(t.ink);
            slider.setColor(t.ink);
            out.setColor(t.ink2);
            field.theme(t);
            plate.setTextColor(t.ink);
            plate.setHintTextColor(t.ink3);
            plate.setHighlightColor(t.accentSoft);
            unitsBar.applyTheme(t);
            reset.colors(t.fill, t.fillActive, t.ink2);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            c.drawText("206 CC", 19, 36, eyebrow);
            c.drawText("Plate", 19, 88, label);
            c.drawText("Front Ride", 19, 136, slider);
            c.drawText(frontText, 313, 136, out);
            c.drawText("Rear Ride", 19, 220, slider);
            c.drawText(rearText, 313, 220, out);
            c.drawRect(19, 348, 313, 349, divider);
            c.drawText("Units", 19, 348 + ROW_H / 2f + 6.5f, label);
        }

        private String mm(int v) {
            return String.format(Locale.US, "%s%d mm", v > 0 ? "+" : "", v);
        }
    }

    /**
     * The number plate field: a 14 px pill like every Settings button, over surface2, with a 1 px
     * hairline (a 2 px accent ring while it has focus) and a blue EU band down its left edge. The
     * stroke is always drawn inside the bounds, so focusing it never moves anything.
     */
    private static final class PlateField extends Drawable {
        static final int BAND = 22;
        private static final float RADIUS = 14f;
        private static final float[] BAND_RADII = {RADIUS, RADIUS, 0f, 0f, 0f, 0f, RADIUS, RADIUS};
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final RectF bandRect = new RectF();
        private final Path bandPath = new Path();
        private int fill, hairline, accent, band, star;
        private boolean focused;

        void theme(Theme t) {
            fill = t.surface2;
            hairline = t.hairline;
            accent = t.accent;
            band = t.night ? 0xFF1F4FB8 : 0xFF003399;
            star = 0xFFFFCC00;
            invalidateSelf();
        }

        void focused(boolean on) {
            if (focused == on) return;
            focused = on;
            invalidateSelf();
        }

        @Override protected void onBoundsChange(android.graphics.Rect b) {
            r.set(b);
            bandRect.set(b.left, b.top, Math.min(b.right, b.left + BAND), b.bottom);
            bandPath.reset();
            bandPath.addRoundRect(bandRect, BAND_RADII, Path.Direction.CW);
        }

        @Override public void draw(Canvas c) {
            Rect b = getBounds();
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(fill);
            c.drawRoundRect(r, RADIUS, RADIUS, paint);
            // the EU band, drawn directly with left rounded corners (avoids clipPath stencil buffer on GPU)
            paint.setColor(band);
            c.drawPath(bandPath, paint);
            // a ring of twelve stars, as dots
            paint.setColor(star);
            float cx = b.left + BAND / 2f, cy = b.exactCenterY();
            for (int i = 0; i < 12; i++) {
                double a = i * Math.PI / 6;
                c.drawCircle(cx + (float) Math.cos(a) * 6f, cy + (float) Math.sin(a) * 6f, 1.1f, paint);
            }
            float w = focused ? 2f : 1f;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(w);
            paint.setColor(focused ? accent : hairline);
            c.drawRoundRect(b.left + w / 2, b.top + w / 2, b.right - w / 2, b.bottom - w / 2, RADIUS - w / 2, RADIUS - w / 2, paint);
        }

        @Override public void setAlpha(int a) { }
        @Override public void setColorFilter(ColorFilter f) { }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    private static final class ToggleRow extends View implements Theme.Themed {
        interface Listener { void onToggle(boolean on); }

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint label = Ui.text(Ui.MEDIUM, 18), value = Ui.text(Ui.MEDIUM, 17);
        private final String title;
        private boolean on = true;
        private float animT = 1f;
        private android.animation.ValueAnimator anim;
        private int hairline, onColor, offColor;

        ToggleRow(Context c, String title, Listener listener) {
            super(c);
            this.title = title;
            value.setTextAlign(Paint.Align.RIGHT);
            Ui.press(this);
            setClickable(true);
            setContentDescription(title);
            setOnClickListener(v -> {
                set(!on);
                listener.onToggle(on);
            });
        }

        void set(boolean next) {
            if (this.on == next) return;
            this.on = next;
            if (anim != null) {
                anim.cancel();
                anim = null;
            }
            if (isAttachedToWindow() && isShown()) {
                animT = 0f;
                android.animation.ValueAnimator a = android.animation.ValueAnimator.ofFloat(0f, 1f).setDuration(180L);
                a.setInterpolator(Ui.OUT);
                a.addUpdateListener(x -> {
                    animT = (float) x.getAnimatedValue();
                    invalidate();
                });
                anim = a;
                a.start();
            } else {
                animT = 1f;
                invalidate();
            }
        }

        @Override protected void onDetachedFromWindow() {
            if (anim != null) {
                anim.cancel();
                anim = null;
            }
            animT = 1f;
            super.onDetachedFromWindow();
        }

        @Override public void applyTheme(Theme t) {
            label.setColor(t.ink);
            onColor = t.accent;
            offColor = t.ink2;
            hairline = t.hairline;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            paint.setColor(hairline);
            c.drawRect(19, 0, 313, 1, paint);
            float base = ROW_H / 2f + 6.5f;
            c.drawText(title, 19, base, label);
            if (animT >= 1f) {
                value.setColor(on ? onColor : offColor);
                c.drawText(on ? "On" : "Off", 313, base, value);
            } else {
                float dir = on ? 1f : -1f;
                float outA = Ui.clamp(1f - animT * 2.2f, 0f, 1f);
                float inA = Ui.clamp((animT - 0.15f) / 0.85f, 0f, 1f);
                if (outA > 0.01f) {
                    value.setColor(Theme.alpha(on ? offColor : onColor, outA));
                    c.drawText(on ? "Off" : "On", 313, base - dir * 8f * animT, value);
                }
                if (inA > 0.01f) {
                    value.setColor(Theme.alpha(on ? onColor : offColor, inA));
                    c.drawText(on ? "On" : "Off", 313, base + dir * 8f * (1f - animT), value);
                }
            }
        }
    }

    /**
     * Android Auto wireless receiver status, connection toggles, and display configuration.
     */
    private final class AndroidAutoCard extends FrameLayout implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(22);
        private final TextPaint eyebrow = Ui.text(Ui.BOLD, 12.5f, .06f), label = Ui.text(Ui.MEDIUM, 18),
                value = Ui.text(Ui.MEDIUM, 17);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Btn open, disconnect;
        private final ToggleRow autoConnect, autoOpen;
        private final Btn scaleBtn, dockBtn, resBtn, fpsBtn;
        private int density = 220;
        private boolean dockRight = false;
        private int res = 2;
        private int fps = 1;
        private Theme t = Theme.DAY;
        private String link = "", status = "", pair = "\u2013";
        private int statusColor;
        private boolean disconnecting, connectionLost, aaInstalled = true, zlinkEnabled;
        private int metaProbeGen;
        private final Runnable clearLost = () -> {
            connectionLost = false;
            applyStateUi();
        };
        private final Runnable clearDisconnecting = () -> {
            if (!disconnecting) return;
            disconnecting = false;
            applyStateUi();
        };

        AndroidAutoCard(Context c) {
            super(c);
            setWillNotDraw(false);
            setClipChildren(false);
            value.setTextAlign(Paint.Align.RIGHT);
            autoConnect = Ui.place(this, new ToggleRow(c, "Auto-connect", on -> actions.autoConnect(on)), 0, 38 + 2 * ROW_H, 332, ROW_H);
            autoOpen = Ui.place(this, new ToggleRow(c, "Auto-open", on -> actions.autoOpen(on)), 0, 38 + 3 * ROW_H, 332, ROW_H);
            scaleBtn = Ui.place(this, new Btn(c).label("Preview \u00b7 220", Ui.text(Ui.BOLD, 14)), 179, 38 + 4 * ROW_H + 8, 134, 34);
            scaleBtn.radius(12);
            scaleBtn.setOnClickListener(v -> actions.openAaPreview());
            dockBtn = Ui.place(this, new Btn(c).label("Left", Ui.text(Ui.BOLD, 14)), 179, 38 + 5 * ROW_H + 8, 134, 34);
            dockBtn.radius(12);
            dockBtn.setOnClickListener(v -> {
                boolean next = !dockRight;
                setAaOptions(density, next, res, fps);
                actions.aaDockRight(next);
            });
            resBtn = Ui.place(this, new Btn(c).label("720p", Ui.text(Ui.BOLD, 14)), 179, 38 + 6 * ROW_H + 8, 134, 34);
            resBtn.radius(12);
            resBtn.setOnClickListener(v -> {
                int next = res == 1 ? 2 : (res == 2 ? 3 : 1);
                setAaOptions(density, dockRight, next, fps);
                actions.aaRes(next);
            });
            fpsBtn = Ui.place(this, new Btn(c).label("60 fps", Ui.text(Ui.BOLD, 14)), 179, 38 + 7 * ROW_H + 8, 134, 34);
            fpsBtn.radius(12);
            fpsBtn.setOnClickListener(v -> {
                int next = fps == 1 ? 2 : 1;
                setAaOptions(density, dockRight, res, next);
                actions.aaFps(next);
            });
            open = Ui.place(this, new Btn(c).label("Open Android Auto", Ui.text(Ui.BOLD, 16)), 19, 38 + 8 * ROW_H + 6, 294, 48);
            open.radius(14);
            open.setContentDescription("Open Android Auto");
            open.setOnClickListener(v -> actions.openAndroidAuto());
            disconnect = Ui.place(this, new Btn(c).label("Disconnect", Ui.text(Ui.BOLD, 16)), 172, 38 + 8 * ROW_H + 6, 141, 48);
            disconnect.radius(14);
            disconnect.setContentDescription("Disconnect Android Auto");
            disconnect.setOnClickListener(v -> actions.disconnectAndroidAuto());
            disconnect.setVisibility(GONE);
            applyTheme(Theme.DAY);
            applyStateUi();
        }

        void setAutoConnect(boolean on) {
            autoConnect.set(on);
        }

        void setAutoOpen(boolean on) {
            autoOpen.set(on);
        }

        void setAaOptions(int d, boolean right, int r, int f) {
            density = d;
            dockRight = right;
            res = r;
            fps = f;
            scaleBtn.label("Preview \u00b7 " + d, Ui.text(Ui.BOLD, 14));
            dockBtn.label(right ? "Right" : "Left", Ui.text(Ui.BOLD, 14));
            resBtn.label(r == 1 ? "480p" : (r == 3 ? "1080p" : "720p"), Ui.text(Ui.BOLD, 14));
            fpsBtn.label(f == 2 ? "30 fps" : "60 fps", Ui.text(Ui.BOLD, 14));
        }

        void setLink(String link) {
            if (this.link.equals(link)) return;
            boolean wasConnected = !this.link.isEmpty() && !this.link.equals(AndroidAuto.CONNECTING);
            this.link = link;
            if (link.isEmpty()) {
                if (disconnecting) {
                    disconnecting = false;
                    removeCallbacks(clearDisconnecting);
                } else if (wasConnected) {
                    connectionLost = true;
                    removeCallbacks(clearLost);
                    postDelayed(clearLost, 4000);
                }
            } else {
                disconnecting = false;
                removeCallbacks(clearDisconnecting);
                connectionLost = false;
                removeCallbacks(clearLost);
            }
            applyStateUi();
        }

        void setDisconnecting(boolean disconnecting) {
            if (this.disconnecting == disconnecting) return;
            this.disconnecting = disconnecting;
            removeCallbacks(clearDisconnecting);
            if (disconnecting) {
                connectionLost = false;
                removeCallbacks(clearLost);
                postDelayed(clearDisconnecting, 5000L);
            }
            applyStateUi();
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(clearLost);
            removeCallbacks(clearDisconnecting);
            Ui.cancelAnim(disconnect);
            super.onDetachedFromWindow();
        }

        /** Probes PackageManager / Settings.System off the main thread and updates UI on completion. */
        void refresh() {
            applyStateUi();
            final Context app = getContext().getApplicationContext();
            final int gen = ++metaProbeGen;
            PROBE_EXEC.execute(() -> {
                boolean installed = AndroidAuto.installed(app);
                boolean zlink = isPackageEnabled(app, "com.zjinnova.zlink");
                String bt = AndroidAuto.localBtName;
                if (bt == null || bt.isEmpty()) bt = AndroidAuto.property("persist.sys.bt_name");
                if (bt == null || bt.isEmpty()) {
                    try {
                        bt = android.provider.Settings.System.getString(app.getContentResolver(), "bt_local_name");
                    } catch (RuntimeException ignored) {}
                }
                final String resolvedPair = bt == null || bt.isEmpty() ? "\u2013" : bt;
                post(() -> {
                    if (gen != metaProbeGen) return;
                    if (aaInstalled == installed && zlinkEnabled == zlink && resolvedPair.equals(pair)) return;
                    aaInstalled = installed;
                    zlinkEnabled = zlink;
                    pair = resolvedPair;
                    applyStateUi();
                });
            });
        }

        private void applyStateUi() {
            String bt = AndroidAuto.localBtName;
            if (bt != null && !bt.isEmpty()) pair = bt;
            if (!aaInstalled) status = "Not installed";
            else if (disconnecting) status = "Disconnecting\u2026";
            else if (link.equals(AndroidAuto.CONNECTING)) status = "Connecting\u2026";
            else if (!link.isEmpty()) status = AndroidAuto.describe(link);
            else if (connectionLost) status = "Connection lost";
            else if (zlinkEnabled) status = "Z-Link still enabled";
            else status = "Not connected";
            boolean canDisconnect = aaInstalled && !disconnecting && !link.isEmpty();
            open.setEnabled(aaInstalled && !disconnecting);
            disconnect.setEnabled(aaInstalled);
            boolean wasVisible = disconnect.getVisibility() == VISIBLE;
            if (canDisconnect != wasVisible) {
                if (isAttachedToWindow() && isShown()) {
                    if (canDisconnect) Ui.popIn(disconnect, 200L);
                    else Ui.popOut(disconnect, Ui.DUR_FAST);
                } else {
                    Ui.cancelAnim(disconnect);
                    disconnect.setAlpha(1f);
                    disconnect.setScaleX(1f);
                    disconnect.setScaleY(1f);
                    disconnect.setTranslationY(0f);
                    disconnect.setVisibility(canDisconnect ? VISIBLE : GONE);
                }
            }
            Ui.move(open, 19, 38 + 8 * ROW_H + 6, canDisconnect ? 141 : 294, 48);
            statusColor = color();
            invalidate();
        }

        private boolean isPackageEnabled(Context c, String pkg) {
            try {
                return c.getPackageManager().getApplicationInfo(pkg, 0).enabled;
            } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException e) {
                return false;
            }
        }

        private int color() {
            if (!aaInstalled) return t.ink2;
            if (disconnecting) return t.amber;
            if (connectionLost) return t.red;
            return link.isEmpty() ? t.ink2 : link.equals(AndroidAuto.CONNECTING) ? t.accent : t.green;
        }

        @Override public void applyTheme(Theme theme) {
            t = theme;
            card.theme(t);
            eyebrow.setColor(t.ink3);
            label.setColor(t.ink);
            paint.setColor(t.hairline);
            statusColor = color();
            open.colors(t.accent, Theme.over(0x33000000, t.accent), 0xFFFFFFFF);
            disconnect.colors(t.fill, t.fillActive, t.red);
            scaleBtn.colors(t.fill, t.fillActive, t.ink);
            dockBtn.colors(t.fill, t.fillActive, t.ink);
            resBtn.colors(t.fill, t.fillActive, t.ink);
            fpsBtn.colors(t.fill, t.fillActive, t.ink);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            c.drawText("ANDROID AUTO", 19, 27, eyebrow);
            row(c, 0, "Status", status, statusColor, false);
            row(c, 1, "Pair as", pair, t.ink2, true);
            row(c, 4, "Display preview", "", t.ink2, true);
            row(c, 5, "App dock", "", t.ink2, true);
            row(c, 6, "Resolution", "", t.ink2, true);
            row(c, 7, "Frame rate", "", t.ink2, true);
        }

        private void row(Canvas c, int i, String name, String text, int color, boolean divider) {
            float y = 38 + i * ROW_H;
            if (divider) {
                paint.setColor(t.hairline);
                c.drawRect(19, y, 313, y + 1, paint);
            }
            float base = y + ROW_H / 2f + 6.5f;
            c.drawText(name, 19, base, label);
            value.setColor(color);
            c.drawText(text, 313, base, value);
        }
    }

    /** Speed-compensated volume: how much louder the music gets with speed (Off, Low, Med, High). */
    private final class VolumeCard extends FrameLayout implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(22);
        private final TextPaint eyebrow = Ui.text(Ui.BOLD, 12.5f, .06f), note = Ui.text(Ui.REGULAR, 13.5f);
        private final SegmentBar bar;

        VolumeCard(Context c) {
            super(c);
            setWillNotDraw(false);
            setClipChildren(false);
            bar = Ui.place(this, new SegmentBar(c, SpeedVolume.LABELS, i -> {
                SpeedVolume.setMode(getContext(), i);
                HomeActivity.speedVolumeChanged();
                invalidate();
            }), 19, 38, 294, 44);
            bar.setContentDescription("Auto volume with speed");
            bar.select(SpeedVolume.mode(c));
            applyTheme(Theme.DAY);
        }

        @Override public void applyTheme(Theme t) {
            card.theme(t);
            eyebrow.setColor(t.ink3);
            note.setColor(t.ink3);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            c.drawText("AUTO VOLUME (SPEED)", 19, 27, eyebrow);
            int boost = SpeedVolume.maxBoost(bar.selected());
            c.drawText(Ui.fit(boost == 0 ? "The volume stays where you set it."
                    : "Up to +" + boost + " steps at 120 km/h. Your own changes win.", note, 294), 19, VOLUME_H - 17, note);
        }
    }

    /** A row of equal choices with a pill that slides to the one picked (the style of the test drive's speed bar). */
    static final class SegmentBar extends View implements Theme.Themed {
        interface Listener { void onSelect(int index); }

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint text = Ui.text(Ui.BOLD, 14.5f);
        private final RectF r = new RectF();
        private final String[] labels;
        private final Listener listener;
        private final BounceScrollView.TapGuard tapGuard;
        private int selected;
        private float indicatorPos;
        private android.animation.ValueAnimator anim;
        private int trackFill, hairline, activeFill, activeStroke, activeInk, idleInk;

        SegmentBar(Context c, String[] labels, Listener listener) {
            super(c);
            this.labels = labels;
            this.listener = listener;
            this.tapGuard = new BounceScrollView.TapGuard(android.view.ViewConfiguration.get(c).getScaledTouchSlop());
            text.setTextAlign(Paint.Align.CENTER);
            setClickable(true);
            setSoundEffectsEnabled(false);
            applyTheme(Theme.DAY);
        }

        int selected() {
            return selected;
        }

        /** Moves the pill without telling the listener. */
        void select(int index) {
            setIndex(index, false);
        }

        private void setIndex(int idx, boolean notify) {
            if (idx < 0 || idx >= labels.length) return;
            boolean changed = selected != idx;
            selected = idx;
            if (anim != null) anim.cancel();
            if (isShown()) {
                anim = android.animation.ValueAnimator.ofFloat(indicatorPos, idx).setDuration(180);
                anim.setInterpolator(Ui.OUT);
                anim.addUpdateListener(a -> {
                    indicatorPos = (float) a.getAnimatedValue();
                    invalidate();
                });
                anim.start();
            } else {
                indicatorPos = idx;
                invalidate();
            }
            if (changed && notify && listener != null) listener.onSelect(idx);
        }

        @Override public void applyTheme(Theme t) {
            trackFill = t.surface2;
            hairline = t.hairline;
            activeFill = t.accentSoft;
            activeStroke = Theme.alpha(t.accent, t.night ? 0.55f : 0.40f);
            activeInk = t.accent;
            idleInk = t.ink2;
            invalidate();
        }

        @Override public boolean onTouchEvent(android.view.MotionEvent e) {
            if (!isEnabled()) return false;
            float x = e.getX(), y = e.getY();
            boolean inBounds = x >= 0f && x <= getWidth() && y >= 0f && y <= getHeight() && getWidth() > 0;
            switch (e.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    tapGuard.onDown(x, y);
                    return true;
                case android.view.MotionEvent.ACTION_MOVE:
                    return tapGuard.onMove(x, y, inBounds);
                case android.view.MotionEvent.ACTION_UP:
                    if (tapGuard.onUp(x, y, inBounds)) {
                        setIndex(Math.max(0, Math.min(labels.length - 1, (int) (x * labels.length / getWidth()))), true);
                        performClick();
                    }
                    return true;
                case android.view.MotionEvent.ACTION_CANCEL:
                    tapGuard.cancel();
                    return true;
            }
            return super.onTouchEvent(e);
        }

        @Override public boolean performClick() {
            return super.performClick();
        }

        @Override protected void onDetachedFromWindow() {
            if (anim != null) anim.cancel();
            super.onDetachedFromWindow();
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(trackFill);
            r.set(0, 0, w, h);
            c.drawRoundRect(r, 12f, 12f, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(hairline);
            r.set(0.5f, 0.5f, w - 0.5f, h - 0.5f);
            c.drawRoundRect(r, 11.5f, 11.5f, paint);

            float segW = w / (float) labels.length;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(hairline);
            for (int i = 1; i < labels.length; i++) {
                if (Math.abs(indicatorPos - (i - 1)) < 0.45f || Math.abs(indicatorPos - i) < 0.45f) continue;
                float x = i * segW;
                c.drawRect(x - 0.5f, 10f, x + 0.5f, h - 10f, paint);
            }

            float pillL = indicatorPos * segW + 3f, pillR = (indicatorPos + 1f) * segW - 3f;
            paint.setColor(activeFill);
            r.set(pillL, 3f, pillR, h - 3f);
            c.drawRoundRect(r, 9.5f, 9.5f, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(activeStroke);
            r.set(pillL + 0.5f, 3.5f, pillR - 0.5f, h - 3.5f);
            c.drawRoundRect(r, 9f, 9f, paint);

            Paint.FontMetrics fm = text.getFontMetrics();
            float base = h / 2f - (fm.ascent + fm.descent) / 2f;
            for (int i = 0; i < labels.length; i++) {
                text.setColor(i == selected ? activeInk : idleInk);
                c.drawText(labels[i], (i + 0.5f) * segW, base, text);
            }
        }
    }

    /** Live CPU/GPU/DDR temperatures, CPU/GPU/RAM usage, dual history graphs, and CPU clock cap. */
    private final class ThermalsCard extends FrameLayout implements Theme.Themed {
        private static final int TILE_W = 92, TILE_GAP = 9, TILE_H = 60;
        private static final int TEMP_TILE_Y = 42;
        private static final int TEMP_GRAPH_Y = 110, GRAPH_H = 104;
        private static final int TEMP_LEGEND_Y = 227;
        private static final int LOAD_DIVIDER_Y = 240;
        private static final int LOAD_HEADER_Y = 262;
        private static final int USAGE_TILE_Y = 272;
        private static final int USAGE_GRAPH_Y = 340;
        private static final int USAGE_LEGEND_Y = 457;
        private static final int CLOCK_DIVIDER_Y = 470;
        private static final int FAN_DIVIDER_Y = 526;
        private static final int FAN_HEADER_Y = 548;
        private static final int FAN_BAR_Y = 560;
        private static final int FAN_TEMP_LABEL_Y = 624;
        private static final int FAN_SLIDER_Y = 632;
        private static final int FAN_OUTPUT_LABEL_Y = 688;
        private static final int FAN_OUTPUT_BAR_Y = 698;
        private static final int FAN_INVERT_Y = 744;
        private static final int FAN_ICON_Y = 800;

        private final CardDrawable card = new CardDrawable(22);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final TextPaint eyebrow = Ui.text(Ui.BOLD, 12.5f, .06f);
        private final TextPaint sectionHeader = Ui.text(Ui.BOLD, 11.5f, .06f);
        private final TextPaint ramSummaryPaint = Ui.text(Ui.MEDIUM, 12f);
        private final TextPaint pillText = Ui.text(Ui.BOLD, 11.5f);
        private final TextPaint tileLabel = Ui.text(Ui.BOLD, 11.5f, .04f);
        private final TextPaint tileValue = Ui.text(Ui.BOLD, 20.5f);
        private final TextPaint legendText = Ui.text(Ui.MEDIUM, 11.5f);
        private final TextPaint legendRight = Ui.text(Ui.REGULAR, 11.5f);
        private final TextPaint clockLabel = Ui.text(Ui.MEDIUM, 17f);
        private final TextPaint clockValue = Ui.text(Ui.MEDIUM, 15.5f);
        private final ThermalGraphView tempGraph;
        private final UsageGraphView usageGraph;
        private final SegmentBar fanBar;
        private final SliderView fanTempSlider;
        private final SegmentBar fanOutputBar;
        private final ToggleRow fanInvertRow;
        private final ToggleRow fanIconRow;

        private Theme t = Theme.DAY;
        private ThermalMonitor monitor;
        private ThermalMonitor.Sample latest = ThermalMonitor.Sample.EMPTY;
        private ThermalMonitor.Level level = ThermalMonitor.Level.COOL;
        private boolean dirty = true;
        private int fanMode = ThermalMonitor.FAN_MODE_AUTO;
        private int fanOnTempC = ThermalMonitor.FAN_TEMP_DEFAULT;
        private int fanOutput = ThermalMonitor.FAN_OUTPUT_FAN;
        private boolean fanInvert;
        private boolean fanIconEnabled;
        private boolean fanOn;

        private String cpuText = "--\u00b0C", gpuText = "--\u00b0C", ddrText = "--\u00b0C";
        private String cpuPctText = "--", gpuPctText = "--", ramPctText = "--";
        private String ramSummaryText = "RAM \u2013", fittedRamSummaryText = "RAM \u2013";
        private String clockText = "\u2013", fittedClockText = "\u2013";
        private String pillLabel = ThermalMonitor.Level.COOL.badgeLabel;
        private float pillW;
        private int cpuColor, gpuColor, ddrColor, ramColor, amberFg, redFg;
        private int cpuValColor, gpuValColor, ddrValColor;
        private int cpuPctValColor, gpuPctValColor, ramPctValColor, ramSummaryColor, clockValColor;
        private int pillFillColor, pillBorderColor, pillInkColor;

        ThermalsCard(Context c) {
            super(c);
            setWillNotDraw(false);
            setClipChildren(false);
            tileValue.setFontFeatureSettings("tnum");
            ramSummaryPaint.setFontFeatureSettings("tnum");
            ramSummaryPaint.setTextAlign(Paint.Align.RIGHT);
            clockValue.setFontFeatureSettings("tnum");
            clockValue.setTextAlign(Paint.Align.RIGHT);
            legendRight.setTextAlign(Paint.Align.RIGHT);
            tempGraph = Ui.place(this, new ThermalGraphView(c), 19, TEMP_GRAPH_Y, 294, GRAPH_H);
            usageGraph = Ui.place(this, new UsageGraphView(c), 19, USAGE_GRAPH_Y, 294, GRAPH_H);
            fanMode = ThermalMonitor.loadFanMode(c);
            fanOnTempC = ThermalMonitor.loadFanOnTempC(c);
            fanOutput = ThermalMonitor.loadFanOutput(c);
            fanInvert = ThermalMonitor.loadFanInvert(c);
            fanIconEnabled = ThermalMonitor.loadFanIconEnabled(c);
            fanBar = Ui.place(this, new SegmentBar(c, ThermalMonitor.FAN_MODE_LABELS, idx -> {
                fanMode = idx;
                if (monitor != null) {
                    monitor.setFanMode(getContext(), idx);
                    fanOn = monitor.isFanOn();
                } else {
                    ThermalMonitor.saveFanPrefs(getContext(), fanMode, fanOnTempC, fanOutput, fanInvert, fanIconEnabled);
                }
                syncFanSliderState(true);
                invalidate();
            }), 19, FAN_BAR_Y, 294, 40);
            fanBar.setContentDescription("Cooling fan mode");
            fanBar.select(fanMode);

            fanTempSlider = Ui.place(this,
                    new SliderView(c, 8, 14).range(ThermalMonitor.FAN_TEMP_MIN, ThermalMonitor.FAN_TEMP_MAX, 1),
                    19, FAN_SLIDER_Y, 294, 36);
            fanTempSlider.setValue(fanOnTempC);
            fanTempSlider.listener(new SliderView.Listener() {
                @Override public void onStart() {}

                @Override public void onChange(float v) {
                    fanOnTempC = ThermalMonitor.clampFanTemp(Math.round(v));
                    invalidate(19, FAN_TEMP_LABEL_Y - 18, 313, FAN_TEMP_LABEL_Y + 6);
                }

                @Override public void onStop(float v) {
                    fanOnTempC = ThermalMonitor.clampFanTemp(Math.round(v));
                    if (monitor != null) {
                        monitor.setFanOnTempC(getContext(), fanOnTempC);
                        fanOn = monitor.isFanOn();
                    } else {
                        ThermalMonitor.saveFanPrefs(getContext(), fanMode, fanOnTempC, fanOutput, fanInvert, fanIconEnabled);
                    }
                    invalidate();
                }
            });
            fanOutputBar = Ui.place(this, new SegmentBar(c, ThermalMonitor.FAN_OUTPUT_LABELS, idx -> {
                fanOutput = idx;
                if (monitor != null) {
                    monitor.setFanOutput(getContext(), idx);
                } else {
                    ThermalMonitor.saveFanPrefs(getContext(), fanMode, fanOnTempC, fanOutput, fanInvert, fanIconEnabled);
                }
                invalidate();
            }), 19, FAN_OUTPUT_BAR_Y, 294, 38);
            fanOutputBar.setContentDescription("Cooling fan output");
            fanOutputBar.select(fanOutput);

            fanInvertRow = Ui.place(this, new ToggleRow(c, "Invert signal (0 = on)", on -> {
                fanInvert = on;
                if (monitor != null) {
                    monitor.setFanInvert(getContext(), on);
                } else {
                    ThermalMonitor.saveFanPrefs(getContext(), fanMode, fanOnTempC, fanOutput, fanInvert, fanIconEnabled);
                }
            }), 0, FAN_INVERT_Y, CARD_W, ROW_H);
            fanInvertRow.set(fanInvert);

            fanIconRow = Ui.place(this, new ToggleRow(c, "Rail fan icon", on -> {
                fanIconEnabled = on;
                if (monitor != null) {
                    monitor.setFanIconEnabled(getContext(), on);
                } else {
                    ThermalMonitor.saveFanPrefs(getContext(), fanMode, fanOnTempC, fanOutput, fanInvert, fanIconEnabled);
                }
            }), 0, FAN_ICON_Y, CARD_W, ROW_H);
            fanIconRow.set(fanIconEnabled);
            syncFanSliderState(false);
            applyTheme(Theme.DAY);
            updatePillMetrics();
        }

        private void syncFanSliderState(boolean animate) {
            boolean auto = fanMode == ThermalMonitor.FAN_MODE_AUTO;
            fanTempSlider.setEnabled(auto);
            float targetAlpha = auto ? 1f : 0.45f;
            fanTempSlider.animate().cancel();
            if (animate && isShown()) {
                fanTempSlider.animate().alpha(targetAlpha).setDuration(180L)
                        .setInterpolator(Ui.IN).withLayer().start();
            } else {
                fanTempSlider.setAlpha(targetAlpha);
            }
        }

        void onSample(ThermalMonitor mon, ThermalMonitor.Sample sample, ThermalMonitor.Level lvl) {
            monitor = mon;
            latest = sample != null ? sample : ThermalMonitor.Sample.EMPTY;
            level = lvl != null ? lvl : ThermalMonitor.Level.COOL;
            dirty = true;
            if (getVisibility() == VISIBLE && isAttachedToWindow() && isShown()) {
                syncFromMonitor();
            }
        }

        void syncIfDirty() {
            if (!dirty) return;
            if (getVisibility() == VISIBLE && isAttachedToWindow()) {
                syncFromMonitor();
            }
        }

        @Override protected void onVisibilityChanged(View changedView, int visibility) {
            super.onVisibilityChanged(changedView, visibility);
            if (visibility == VISIBLE && getVisibility() == VISIBLE) {
                syncIfDirty();
            }
        }

        private void syncFromMonitor() {
            dirty = false;
            ThermalMonitor.Sample s = latest;
            cpuText = formatTemp(s.cpuC);
            gpuText = formatTemp(s.gpuC);
            ddrText = formatTemp(s.ddrC);
            cpuPctText = formatPercent(s.cpuPct);
            gpuPctText = formatPercent(s.gpuPct);
            ramPctText = formatPercent(s.ramPct);
            String nextRam = ThermalMonitor.formatRamSummary(s.ramUsedMb, s.ramTotalMb);
            if (!nextRam.equals(ramSummaryText)) {
                ramSummaryText = nextRam;
                fittedRamSummaryText = Ui.fit(ramSummaryText, ramSummaryPaint, 168f);
            }
            String nextClock = ThermalMonitor.formatClockSummary(s.curFreqKhz, s.scalingMaxKhz, s.cpuinfoMaxKhz);
            if (!nextClock.equals(clockText)) {
                clockText = nextClock;
                fittedClockText = Ui.fit(clockText, clockValue, 198f);
            }
            if (!level.badgeLabel.equals(pillLabel)) {
                pillLabel = level.badgeLabel;
                updatePillMetrics();
            }
            updateDynamicColors();
            if (monitor != null) {
                tempGraph.syncFromMonitor(monitor);
                usageGraph.syncFromMonitor(monitor);
                int nextMode = monitor.fanMode();
                int nextTemp = monitor.fanOnTempC();
                int nextOutput = monitor.fanOutput();
                boolean nextInvert = monitor.fanInvert();
                boolean nextIcon = monitor.fanIconEnabled();
                boolean nextFanOn = monitor.isFanOn();
                if (nextMode != fanMode) {
                    fanMode = nextMode;
                    fanBar.select(fanMode);
                    syncFanSliderState(true);
                }
                if (nextTemp != fanOnTempC && !fanTempSlider.isSettling()) {
                    fanOnTempC = nextTemp;
                    fanTempSlider.setValue(fanOnTempC);
                }
                if (nextOutput != fanOutput) {
                    fanOutput = nextOutput;
                    fanOutputBar.select(fanOutput);
                }
                if (nextInvert != fanInvert) {
                    fanInvert = nextInvert;
                    fanInvertRow.set(fanInvert);
                }
                if (nextIcon != fanIconEnabled) {
                    fanIconEnabled = nextIcon;
                    fanIconRow.set(fanIconEnabled);
                }
                fanOn = nextFanOn;
            }
            invalidate();
        }

        private String formatTemp(float c) {
            if (Float.isNaN(c)) return "--\u00b0C";
            return Math.round(c) + "\u00b0C";
        }

        private String formatPercent(int pct) {
            if (pct < 0) return "--";
            return pct + "%";
        }

        private void updatePillMetrics() {
            pillW = Math.max(54f, 22f + pillText.measureText(pillLabel) + 10f);
        }

        private int tempColor(float c) {
            if (Float.isNaN(c)) return t.ink3;
            if (c >= ThermalMonitor.THRESH_HOT_UP) return redFg;
            if (c >= ThermalMonitor.THRESH_THROTTLE_UP) return amberFg;
            return t.ink;
        }

        private int usageColor(int pct, int warnThresh, int critThresh) {
            if (pct < 0) return t.ink3;
            if (pct >= critThresh) return redFg;
            if (pct >= warnThresh) return amberFg;
            return t.ink;
        }

        private void updateDynamicColors() {
            cpuValColor = tempColor(latest.cpuC);
            gpuValColor = tempColor(latest.gpuC);
            ddrValColor = tempColor(latest.ddrC);
            cpuPctValColor = usageColor(latest.cpuPct, 80, 95);
            gpuPctValColor = usageColor(latest.gpuPct, 80, 95);
            ramPctValColor = usageColor(latest.ramPct, 80, 92);
            if (!latest.hasRam()) ramSummaryColor = t.ink3;
            else if (latest.ramPct >= 92) ramSummaryColor = redFg;
            else if (latest.ramPct >= 80) ramSummaryColor = amberFg;
            else ramSummaryColor = t.ink2;

            if (latest.throttlePct >= 25) clockValColor = redFg;
            else if (latest.throttlePct > 0) clockValColor = amberFg;
            else clockValColor = t.ink2;

            int accent;
            switch (level) {
                case HOT: accent = redFg; break;
                case THROTTLING:
                case WARM: accent = amberFg; break;
                default: accent = t.green; break;
            }
            pillInkColor = accent;
            pillFillColor = Theme.alpha(accent, t.night ? 0.22f : 0.14f);
            pillBorderColor = Theme.alpha(accent, t.night ? 0.50f : 0.34f);
        }

        @Override public void applyTheme(Theme theme) {
            t = theme;
            card.theme(t);
            eyebrow.setColor(t.ink3);
            sectionHeader.setColor(t.ink3);
            tileLabel.setColor(t.ink3);
            legendText.setColor(t.ink3);
            legendRight.setColor(t.ink3);
            clockLabel.setColor(t.ink);
            cpuColor = t.accent;
            gpuColor = t.night ? 0xFFBF5AF2 : 0xFFAF52DE;
            ddrColor = t.night ? 0xFF64D2FF : 0xFF0099B8;
            ramColor = t.green;
            amberFg = t.night ? t.amber : 0xFFC86D00;
            redFg = t.night ? t.red : 0xFFD92B2B;
            updateDynamicColors();
            tempGraph.applyTheme(t);
            usageGraph.applyTheme(t);
            fanBar.applyTheme(t);
            fanTempSlider.applyTheme(t);
            fanOutputBar.applyTheme(t);
            fanInvertRow.applyTheme(t);
            fanIconRow.applyTheme(t);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            c.drawText("THERMALS & PERFORMANCE", 19, 27, eyebrow);

            // Top-right status pill
            float pillL = 313f - pillW;
            float pillT = 11f, pillB = 33f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(pillFillColor);
            rect.set(pillL, pillT, 313f, pillB);
            c.drawRoundRect(rect, 11f, 11f, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(pillBorderColor);
            rect.set(pillL + 0.5f, pillT + 0.5f, 312.5f, pillB - 0.5f);
            c.drawRoundRect(rect, 10.5f, 10.5f, paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(pillInkColor);
            c.drawCircle(pillL + 10f, 22f, 3f, paint);
            pillText.setColor(pillInkColor);
            c.drawText(pillLabel, pillL + 17.5f, 26f, pillText);

            // Three live temperature tiles (CPU, GPU, DDR)
            drawTile(c, 19f, TEMP_TILE_Y, "CPU", cpuText, cpuColor, cpuValColor);
            drawTile(c, 19f + TILE_W + TILE_GAP, TEMP_TILE_Y, "GPU", gpuText, gpuColor, gpuValColor);
            drawTile(c, 19f + 2 * (TILE_W + TILE_GAP), TEMP_TILE_Y, "DDR", ddrText, ddrColor, ddrValColor);

            // Temperature graph legend strip
            drawLegendItem(c, 22f, TEMP_LEGEND_Y, cpuColor, "CPU");
            drawLegendItem(c, 74f, TEMP_LEGEND_Y, gpuColor, "GPU");
            drawLegendItem(c, 126f, TEMP_LEGEND_Y, ddrColor, "DDR");
            c.drawText("Last 3 min", 311f, TEMP_LEGEND_Y + 3.5f, legendRight);

            // Load & Memory divider + sub-header
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(t.hairline);
            c.drawRect(19, LOAD_DIVIDER_Y, 313, LOAD_DIVIDER_Y + 1, paint);
            c.drawText("LOAD & MEMORY", 19, LOAD_HEADER_Y, sectionHeader);
            ramSummaryPaint.setColor(ramSummaryColor);
            c.drawText(fittedRamSummaryText, 313, LOAD_HEADER_Y, ramSummaryPaint);

            // Three live usage tiles (CPU %, GPU %, RAM %)
            drawTile(c, 19f, USAGE_TILE_Y, "CPU", cpuPctText, cpuColor, cpuPctValColor);
            drawTile(c, 19f + TILE_W + TILE_GAP, USAGE_TILE_Y, "GPU", gpuPctText, gpuColor, gpuPctValColor);
            drawTile(c, 19f + 2 * (TILE_W + TILE_GAP), USAGE_TILE_Y, "RAM", ramPctText, ramColor, ramPctValColor);

            // Usage graph legend strip
            drawLegendItem(c, 22f, USAGE_LEGEND_Y, cpuColor, "CPU");
            drawLegendItem(c, 74f, USAGE_LEGEND_Y, gpuColor, "GPU");
            drawLegendItem(c, 126f, USAGE_LEGEND_Y, ramColor, "RAM");
            c.drawText("Last 3 min", 311f, USAGE_LEGEND_Y + 3.5f, legendRight);

            // CPU clock cap row
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(t.hairline);
            c.drawRect(19, CLOCK_DIVIDER_Y, 313, CLOCK_DIVIDER_Y + 1, paint);
            float base = CLOCK_DIVIDER_Y + ROW_H / 2f + 6.5f;
            c.drawText("CPU clock", 19, base, clockLabel);
            clockValue.setColor(clockValColor);
            c.drawText(fittedClockText, 313, base, clockValue);

            // Cooling fan section
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(t.hairline);
            c.drawRect(19, FAN_DIVIDER_Y, 313, FAN_DIVIDER_Y + 1, paint);
            c.drawText("COOLING FAN", 19, FAN_HEADER_Y, sectionHeader);
            ramSummaryPaint.setColor(fanOn ? t.green : t.ink3);
            String fanStatus = fanOn
                    ? (fanMode == ThermalMonitor.FAN_MODE_ON ? "On (manual)" : "On")
                    : (fanMode == ThermalMonitor.FAN_MODE_OFF ? "Off (manual)" : "Off");
            c.drawText(fanStatus, 313, FAN_HEADER_Y, ramSummaryPaint);

            clockLabel.setColor(fanMode == ThermalMonitor.FAN_MODE_AUTO ? t.ink : t.ink3);
            c.drawText("Turn on at", 19, FAN_TEMP_LABEL_Y, clockLabel);
            clockValue.setColor(fanMode == ThermalMonitor.FAN_MODE_AUTO ? t.ink2 : t.ink3);
            c.drawText(fanOnTempC + "\u00b0C", 313, FAN_TEMP_LABEL_Y, clockValue);
            clockLabel.setColor(t.ink);

            c.drawText("Output", 19, FAN_OUTPUT_LABEL_Y, clockLabel);
            boolean isBodge = fanOutput == ThermalMonitor.FAN_OUTPUT_AMP;
            ramSummaryPaint.setColor(isBodge ? amberFg : t.ink3);
            c.drawText(isBodge ? "Bodge: drives AMP-CONT" : "Factory fan pin", 313, FAN_OUTPUT_LABEL_Y, ramSummaryPaint);
        }

        private void drawTile(Canvas c, float x, float y, String name, String val, int dotColor, int valColor) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(t.surface2);
            rect.set(x, y, x + TILE_W, y + TILE_H);
            c.drawRoundRect(rect, 14f, 14f, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(t.hairline);
            rect.set(x + 0.5f, y + 0.5f, x + TILE_W - 0.5f, y + TILE_H - 0.5f);
            c.drawRoundRect(rect, 13.5f, 13.5f, paint);

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(dotColor);
            c.drawCircle(x + 13f, y + 17f, 3.2f, paint);
            c.drawText(name, x + 21f, y + 21f, tileLabel);
            tileValue.setColor(valColor);
            c.drawText(val, x + 11f, y + 48f, tileValue);
        }

        private void drawLegendItem(Canvas c, float x, float cy, int color, String label) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(color);
            c.drawCircle(x + 3f, cy, 3f, paint);
            c.drawText(label, x + 10f, cy + 3.5f, legendText);
        }
    }

    /** Zero-allocation custom-drawn CPU/GPU/DDR temperature history line & area graph. */
    private static final class ThermalGraphView extends View implements Theme.Themed {
        private static final float BASE_MIN_C = 30f;
        private static final float BASE_MAX_C = 105f;
        private static final float PLOT_L = 10f, PLOT_T = 11f, PLOT_R_PAD = 32f, PLOT_B_PAD = 10f;

        private final float[] cpuHist = new float[ThermalMonitor.HISTORY_CAPACITY];
        private final float[] gpuHist = new float[ThermalMonitor.HISTORY_CAPACITY];
        private final float[] ddrHist = new float[ThermalMonitor.HISTORY_CAPACITY];
        private final Path cpuPath = new Path();
        private final Path cpuAreaPath = new Path();
        private final Path gpuPath = new Path();
        private final Path ddrPath = new Path();
        private final Path ref70Path = new Path();
        private final Path ref90Path = new Path();
        private final RectF bgRect = new RectF();
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dashPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint areaPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint axisText = Ui.text(Ui.MEDIUM, 10f);
        private final TextPaint emptyText = Ui.text(Ui.REGULAR, 12.5f);

        private Theme t = Theme.DAY;
        private int sampleCount;
        private float maxC = BASE_MAX_C;
        private int cpuColor, gpuColor, ddrColor, ref70Color, ref90Color, label70Color, label90Color;
        private boolean hasCpuCurve, hasGpuCurve, hasDdrCurve, hasLastCpu;
        private float lastCpuX, lastCpuY;
        private float y50, y70, y90;

        ThermalGraphView(Context c) {
            super(c);
            gridPaint.setStyle(Paint.Style.STROKE);
            gridPaint.setStrokeWidth(1f);
            dashPaint.setStyle(Paint.Style.STROKE);
            dashPaint.setStrokeWidth(1.1f);
            dashPaint.setPathEffect(new DashPathEffect(new float[]{4f, 4f}, 0f));
            areaPaint.setStyle(Paint.Style.FILL);
            linePaint.setStyle(Paint.Style.STROKE);
            linePaint.setStrokeCap(Paint.Cap.ROUND);
            linePaint.setStrokeJoin(Paint.Join.ROUND);
            dotPaint.setStyle(Paint.Style.FILL);
            axisText.setTextAlign(Paint.Align.RIGHT);
            axisText.setFontFeatureSettings("tnum");
            emptyText.setTextAlign(Paint.Align.CENTER);
            applyTheme(Theme.DAY);
        }

        void syncFromMonitor(ThermalMonitor monitor) {
            if (monitor == null) return;
            sampleCount = monitor.copyHistory(cpuHist, gpuHist, ddrHist);
            float peak = BASE_MAX_C;
            for (int i = 0; i < sampleCount; i++) {
                if (!Float.isNaN(cpuHist[i]) && cpuHist[i] > peak - 3f) peak = Math.max(peak, cpuHist[i] + 5f);
                if (!Float.isNaN(gpuHist[i]) && gpuHist[i] > peak - 3f) peak = Math.max(peak, gpuHist[i] + 5f);
                if (!Float.isNaN(ddrHist[i]) && ddrHist[i] > peak - 3f) peak = Math.max(peak, ddrHist[i] + 5f);
            }
            maxC = Math.min(120f, peak);
            rebuildPaths();
            invalidate();
        }

        @Override public void applyTheme(Theme theme) {
            t = theme;
            cpuColor = t.accent;
            gpuColor = t.night ? 0xFFBF5AF2 : 0xFFAF52DE;
            ddrColor = t.night ? 0xFF64D2FF : 0xFF0099B8;
            ref70Color = Theme.alpha(t.amber, t.night ? 0.42f : 0.48f);
            ref90Color = Theme.alpha(t.red, t.night ? 0.50f : 0.48f);
            label70Color = Theme.alpha(t.night ? t.amber : 0xFFB86200, 0.85f);
            label90Color = Theme.alpha(t.night ? t.red : 0xFFC82828, 0.88f);
            emptyText.setColor(t.ink3);
            rebuildAreaShader();
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            rebuildAreaShader();
            rebuildPaths();
        }

        private void rebuildAreaShader() {
            int h = getHeight();
            if (h <= 0) return;
            float plotB = h - PLOT_B_PAD;
            areaPaint.setShader(new LinearGradient(
                    0f, PLOT_T, 0f, plotB,
                    Theme.alpha(cpuColor, t.night ? 0.24f : 0.16f),
                    0x00000000,
                    Shader.TileMode.CLAMP));
        }

        private float tempToY(float tempC, float plotT, float plotH) {
            float norm = Ui.clamp((tempC - BASE_MIN_C) / (maxC - BASE_MIN_C), 0f, 1f);
            return plotT + plotH * (1f - norm);
        }

        private void rebuildPaths() {
            cpuPath.reset();
            cpuAreaPath.reset();
            gpuPath.reset();
            ddrPath.reset();
            ref70Path.reset();
            ref90Path.reset();
            hasCpuCurve = hasGpuCurve = hasDdrCurve = hasLastCpu = false;
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float plotR = w - PLOT_R_PAD;
            float plotW = Math.max(1f, plotR - PLOT_L);
            float plotH = Math.max(1f, h - PLOT_T - PLOT_B_PAD);
            y50 = tempToY(50f, PLOT_T, plotH);
            y70 = tempToY(70f, PLOT_T, plotH);
            y90 = tempToY(90f, PLOT_T, plotH);
            ref70Path.moveTo(PLOT_L, y70);
            ref70Path.lineTo(plotR, y70);
            ref90Path.moveTo(PLOT_L, y90);
            ref90Path.lineTo(plotR, y90);
            if (sampleCount < 2) return;
            hasDdrCurve = buildSmoothCurve(ddrPath, null, ddrHist, sampleCount, PLOT_L, PLOT_T, plotW, plotH, false);
            hasGpuCurve = buildSmoothCurve(gpuPath, null, gpuHist, sampleCount, PLOT_L, PLOT_T, plotW, plotH, false);
            hasCpuCurve = buildSmoothCurve(cpuPath, cpuAreaPath, cpuHist, sampleCount, PLOT_L, PLOT_T, plotW, plotH, true);
        }

        private boolean buildSmoothCurve(Path line, Path area, float[] vals, int n,
                                         float plotL, float plotT, float plotW, float plotH, boolean trackLast) {
            float plotB = plotT + plotH;
            float stepX = plotW / Math.max(1, n - 1);
            boolean started = false;
            float firstX = 0f, prevX = 0f, prevY = 0f;
            int validPoints = 0;
            for (int i = 0; i < n; i++) {
                float v = vals[i];
                if (Float.isNaN(v)) continue;
                float x = plotL + i * stepX;
                float y = tempToY(v, plotT, plotH);
                if (!started) {
                    line.moveTo(x, y);
                    if (area != null) {
                        area.moveTo(x, plotB);
                        area.lineTo(x, y);
                    }
                    firstX = x;
                    started = true;
                } else {
                    float midX = (prevX + x) * 0.5f;
                    float midY = (prevY + y) * 0.5f;
                    line.quadTo(prevX, prevY, midX, midY);
                    if (area != null) area.quadTo(prevX, prevY, midX, midY);
                }
                prevX = x;
                prevY = y;
                validPoints++;
            }
            if (!started || validPoints < 2) {
                line.reset();
                if (area != null) area.reset();
                return false;
            }
            line.lineTo(prevX, prevY);
            if (area != null) {
                area.lineTo(prevX, prevY);
                area.lineTo(prevX, plotB);
                area.lineTo(firstX, plotB);
                area.close();
            }
            if (trackLast) {
                hasLastCpu = true;
                lastCpuX = prevX;
                lastCpuY = prevY;
            }
            return true;
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;

            bgPaint.setStyle(Paint.Style.FILL);
            bgPaint.setColor(t.surface2);
            bgRect.set(0f, 0f, w, h);
            c.drawRoundRect(bgRect, 14f, 14f, bgPaint);

            bgPaint.setStyle(Paint.Style.STROKE);
            bgPaint.setStrokeWidth(1f);
            bgPaint.setColor(t.hairline);
            bgRect.set(0.5f, 0.5f, w - 0.5f, h - 0.5f);
            c.drawRoundRect(bgRect, 13.5f, 13.5f, bgPaint);

            float plotR = w - PLOT_R_PAD;
            float labelX = w - 6f;

            // Subtle 50°C baseline grid
            gridPaint.setColor(t.hairline);
            c.drawLine(PLOT_L, y50, plotR, y50, gridPaint);
            axisText.setColor(t.ink3);
            c.drawText("50\u00b0", labelX, y50 + 3.5f, axisText);

            // Dashed 70°C reference line (Path so DashPathEffect renders reliably on SkiaGL)
            dashPaint.setColor(ref70Color);
            c.drawPath(ref70Path, dashPaint);
            axisText.setColor(label70Color);
            c.drawText("70\u00b0", labelX, y70 + 3.5f, axisText);

            // Dashed 90°C reference line
            dashPaint.setColor(ref90Color);
            c.drawPath(ref90Path, dashPaint);
            axisText.setColor(label90Color);
            c.drawText("90\u00b0", labelX, y90 + 3.5f, axisText);

            if (!hasCpuCurve && !hasGpuCurve && !hasDdrCurve) {
                c.drawText("Collecting thermal samples\u2026", (PLOT_L + plotR) * 0.5f, h * 0.5f + 4f, emptyText);
                return;
            }

            if (hasCpuCurve) {
                c.drawPath(cpuAreaPath, areaPaint);
            }
            if (hasDdrCurve) {
                linePaint.setStrokeWidth(1.6f);
                linePaint.setColor(ddrColor);
                c.drawPath(ddrPath, linePaint);
            }
            if (hasGpuCurve) {
                linePaint.setStrokeWidth(1.75f);
                linePaint.setColor(gpuColor);
                c.drawPath(gpuPath, linePaint);
            }
            if (hasCpuCurve) {
                linePaint.setStrokeWidth(2.2f);
                linePaint.setColor(cpuColor);
                c.drawPath(cpuPath, linePaint);
            }
            if (hasLastCpu) {
                dotPaint.setColor(Theme.alpha(cpuColor, 0.28f));
                c.drawCircle(lastCpuX, lastCpuY, 5.5f, dotPaint);
                dotPaint.setColor(cpuColor);
                c.drawCircle(lastCpuX, lastCpuY, 3f, dotPaint);
            }
        }
    }

    /** Zero-allocation custom-drawn 0–100% CPU/GPU/RAM usage history line & area graph. */
    private static final class UsageGraphView extends View implements Theme.Themed {
        private static final float PLOT_L = 10f, PLOT_T = 11f, PLOT_R_PAD = 36f, PLOT_B_PAD = 10f;

        private final int[] cpuHist = new int[ThermalMonitor.HISTORY_CAPACITY];
        private final int[] gpuHist = new int[ThermalMonitor.HISTORY_CAPACITY];
        private final int[] ramHist = new int[ThermalMonitor.HISTORY_CAPACITY];
        private final Path cpuPath = new Path();
        private final Path cpuAreaPath = new Path();
        private final Path gpuPath = new Path();
        private final Path ramPath = new Path();
        private final Path ref80Path = new Path();
        private final RectF bgRect = new RectF();
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dashPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint areaPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint axisText = Ui.text(Ui.MEDIUM, 10f);
        private final TextPaint emptyText = Ui.text(Ui.REGULAR, 12.5f);

        private Theme t = Theme.DAY;
        private int sampleCount;
        private int cpuColor, gpuColor, ramColor, ref80Color, label80Color;
        private boolean hasCpuCurve, hasGpuCurve, hasRamCurve, hasLastDot;
        private float lastDotX, lastDotY;
        private int lastDotColor;
        private float y50, y80, y100;

        UsageGraphView(Context c) {
            super(c);
            gridPaint.setStyle(Paint.Style.STROKE);
            gridPaint.setStrokeWidth(1f);
            dashPaint.setStyle(Paint.Style.STROKE);
            dashPaint.setStrokeWidth(1.1f);
            dashPaint.setPathEffect(new DashPathEffect(new float[]{4f, 4f}, 0f));
            areaPaint.setStyle(Paint.Style.FILL);
            linePaint.setStyle(Paint.Style.STROKE);
            linePaint.setStrokeCap(Paint.Cap.ROUND);
            linePaint.setStrokeJoin(Paint.Join.ROUND);
            dotPaint.setStyle(Paint.Style.FILL);
            axisText.setTextAlign(Paint.Align.RIGHT);
            axisText.setFontFeatureSettings("tnum");
            emptyText.setTextAlign(Paint.Align.CENTER);
            applyTheme(Theme.DAY);
        }

        void syncFromMonitor(ThermalMonitor monitor) {
            if (monitor == null) return;
            sampleCount = monitor.copyUsageHistory(cpuHist, gpuHist, ramHist);
            rebuildPaths();
            invalidate();
        }

        @Override public void applyTheme(Theme theme) {
            t = theme;
            cpuColor = t.accent;
            gpuColor = t.night ? 0xFFBF5AF2 : 0xFFAF52DE;
            ramColor = t.green;
            ref80Color = Theme.alpha(t.amber, t.night ? 0.42f : 0.48f);
            label80Color = Theme.alpha(t.night ? t.amber : 0xFFB86200, 0.85f);
            emptyText.setColor(t.ink3);
            rebuildAreaShader();
            rebuildPaths();
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            rebuildAreaShader();
            rebuildPaths();
        }

        private void rebuildAreaShader() {
            int h = getHeight();
            if (h <= 0) return;
            float plotB = h - PLOT_B_PAD;
            areaPaint.setShader(new LinearGradient(
                    0f, PLOT_T, 0f, plotB,
                    Theme.alpha(cpuColor, t.night ? 0.24f : 0.16f),
                    0x00000000,
                    Shader.TileMode.CLAMP));
        }

        private static float pctToY(int pct, float plotT, float plotH) {
            float norm = Ui.clamp(pct / 100f, 0f, 1f);
            return plotT + plotH * (1f - norm);
        }

        private void rebuildPaths() {
            cpuPath.reset();
            cpuAreaPath.reset();
            gpuPath.reset();
            ramPath.reset();
            ref80Path.reset();
            hasCpuCurve = hasGpuCurve = hasRamCurve = hasLastDot = false;
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float plotR = w - PLOT_R_PAD;
            float plotW = Math.max(1f, plotR - PLOT_L);
            float plotH = Math.max(1f, h - PLOT_T - PLOT_B_PAD);
            y50 = pctToY(50, PLOT_T, plotH);
            y80 = pctToY(80, PLOT_T, plotH);
            y100 = pctToY(100, PLOT_T, plotH);
            ref80Path.moveTo(PLOT_L, y80);
            ref80Path.lineTo(plotR, y80);
            if (sampleCount < 2) return;
            hasRamCurve = buildSmoothCurve(ramPath, null, ramHist, sampleCount, PLOT_L, PLOT_T, plotW, plotH, ramColor, true);
            hasGpuCurve = buildSmoothCurve(gpuPath, null, gpuHist, sampleCount, PLOT_L, PLOT_T, plotW, plotH, gpuColor, false);
            hasCpuCurve = buildSmoothCurve(cpuPath, cpuAreaPath, cpuHist, sampleCount, PLOT_L, PLOT_T, plotW, plotH, cpuColor, true);
        }

        private boolean buildSmoothCurve(Path line, Path area, int[] vals, int n,
                                         float plotL, float plotT, float plotW, float plotH,
                                         int dotColor, boolean trackLast) {
            float plotB = plotT + plotH;
            float stepX = plotW / Math.max(1, n - 1);
            boolean started = false;
            float firstX = 0f, prevX = 0f, prevY = 0f;
            int validPoints = 0;
            for (int i = 0; i < n; i++) {
                int v = vals[i];
                if (v < 0) continue;
                float x = plotL + i * stepX;
                float y = pctToY(v, plotT, plotH);
                if (!started) {
                    line.moveTo(x, y);
                    if (area != null) {
                        area.moveTo(x, plotB);
                        area.lineTo(x, y);
                    }
                    firstX = x;
                    started = true;
                } else {
                    float midX = (prevX + x) * 0.5f;
                    float midY = (prevY + y) * 0.5f;
                    line.quadTo(prevX, prevY, midX, midY);
                    if (area != null) area.quadTo(prevX, prevY, midX, midY);
                }
                prevX = x;
                prevY = y;
                validPoints++;
            }
            if (!started || validPoints < 2) {
                line.reset();
                if (area != null) area.reset();
                return false;
            }
            line.lineTo(prevX, prevY);
            if (area != null) {
                area.lineTo(prevX, prevY);
                area.lineTo(prevX, plotB);
                area.lineTo(firstX, plotB);
                area.close();
            }
            if (trackLast) {
                hasLastDot = true;
                lastDotX = prevX;
                lastDotY = prevY;
                lastDotColor = dotColor;
            }
            return true;
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;

            bgPaint.setStyle(Paint.Style.FILL);
            bgPaint.setColor(t.surface2);
            bgRect.set(0f, 0f, w, h);
            c.drawRoundRect(bgRect, 14f, 14f, bgPaint);

            bgPaint.setStyle(Paint.Style.STROKE);
            bgPaint.setStrokeWidth(1f);
            bgPaint.setColor(t.hairline);
            bgRect.set(0.5f, 0.5f, w - 0.5f, h - 0.5f);
            c.drawRoundRect(bgRect, 13.5f, 13.5f, bgPaint);

            float plotR = w - PLOT_R_PAD;
            float labelX = w - 6f;

            // Subtle 50% and 100% grid lines
            gridPaint.setColor(t.hairline);
            c.drawLine(PLOT_L, y50, plotR, y50, gridPaint);
            c.drawLine(PLOT_L, y100, plotR, y100, gridPaint);
            axisText.setColor(t.ink3);
            c.drawText("50%", labelX, y50 + 3.5f, axisText);
            c.drawText("100%", labelX, y100 + 3.5f, axisText);

            // Dashed 80% high-load reference line
            dashPaint.setColor(ref80Color);
            c.drawPath(ref80Path, dashPaint);
            axisText.setColor(label80Color);
            c.drawText("80%", labelX, y80 + 3.5f, axisText);

            if (!hasCpuCurve && !hasGpuCurve && !hasRamCurve) {
                c.drawText("Collecting usage samples\u2026", (PLOT_L + plotR) * 0.5f, h * 0.5f + 4f, emptyText);
                return;
            }

            if (hasCpuCurve) {
                c.drawPath(cpuAreaPath, areaPaint);
            }
            if (hasRamCurve) {
                linePaint.setStrokeWidth(1.7f);
                linePaint.setColor(ramColor);
                c.drawPath(ramPath, linePaint);
            }
            if (hasGpuCurve) {
                linePaint.setStrokeWidth(1.75f);
                linePaint.setColor(gpuColor);
                c.drawPath(gpuPath, linePaint);
            }
            if (hasCpuCurve) {
                linePaint.setStrokeWidth(2.2f);
                linePaint.setColor(cpuColor);
                c.drawPath(cpuPath, linePaint);
            }
            if (hasLastDot) {
                dotPaint.setColor(Theme.alpha(lastDotColor, 0.28f));
                c.drawCircle(lastDotX, lastDotY, 5.5f, dotPaint);
                dotPaint.setColor(lastDotColor);
                c.drawCircle(lastDotX, lastDotY, 3f, dotPaint);
            }
        }
    }

    /** Wi-Fi recovery, ADB debugging toggle, and head unit restart. */
    private final class DeviceCard extends FrameLayout implements Theme.Themed {
        private static final long WIFI_DROP_DEBOUNCE_MS = 1800L;
        private final CardDrawable card = new CardDrawable(22);
        private final TextPaint eyebrow = Ui.text(Ui.BOLD, 12.5f, .06f), label = Ui.text(Ui.MEDIUM, 18),
                value = Ui.text(Ui.MEDIUM, 17);
        private final Paint divider = new Paint();
        private final Btn bestWifi, reset, list, enableAdb, restart, saveLog;
        private Theme t = Theme.DAY;
        private String status = "", adbStatus = "Off", fittedStatus = "", fittedAdbStatus = "Off";
        private int statusColor, adbColor;
        private boolean resetting, togglingAdb, adbTargetOn, adbEnabled, connectingBest, wifiDropPending, savingLog;
        private android.content.BroadcastReceiver wifiRx;
        private android.database.ContentObserver adbObs;
        private final Runnable refreshTask = this::refresh;
        private final Runnable postConnectRecheck = this::refresh;
        private final Runnable commitWifiDrop = () -> {
            wifiDropPending = false;
            if (resetting) return;
            DeviceControl.readSnapshotAsync(getContext(), snap -> {
                if (!isAttachedToWindow() || resetting || snap == null) return;
                applySnapshot(snap, true);
            });
        };

        DeviceCard(Context c) {
            super(c);
            setWillNotDraw(false);
            setClipChildren(false);
            value.setTextAlign(Paint.Align.RIGHT);
            int by0 = 38 + 2 * ROW_H + 6;
            bestWifi = Ui.place(this, new Btn(c).label("Connect best Wi-Fi", Ui.text(Ui.BOLD, 16)).radius(14), 19, by0, 294, 48);
            bestWifi.setContentDescription("Connect to strongest saved Wi-Fi");
            bestWifi.skin((b, th) -> {
                if (b.isEnabled()) b.colors(th.accentSoft, tint(th.accent, 0x40), th.accent);
                else b.colors(th.fill, th.fill, th.ink3);
            });
            bestWifi.setOnClickListener(v -> {
                if (connectingBest || resetting || DeviceControl.isResetting() || DeviceControl.isReconnecting()) return;
                connectingBest = true;
                bestWifi.setEnabled(false);
                bestWifi.label("Scanning Wi-Fi\u2026");
                bestWifi.applyTheme(t);
                refresh();
                DeviceControl.reconnectLastWifi(getContext(), msg -> {
                    connectingBest = false;
                    bestWifi.setEnabled(true);
                    bestWifi.label("Connect best Wi-Fi");
                    bestWifi.applyTheme(t);
                    if (!isAttachedToWindow()) return;
                    refresh();
                    removeCallbacks(postConnectRecheck);
                    postDelayed(postConnectRecheck, 2500);
                    postDelayed(postConnectRecheck, 6000);
                });
            });
            int by = by0 + 48 + 10;
            reset = Ui.place(this, new Btn(c).label("Reset Wi-Fi", Ui.text(Ui.BOLD, 16)).radius(14), 19, by, 141, 48);
            reset.setContentDescription("Reset Wi-Fi");
            reset.skin((b, th) -> {
                if (b.isEnabled()) b.colors(th.fill, th.fillActive, th.ink);
                else b.colors(th.fill, th.fill, th.ink3);
            });
            reset.setOnClickListener(v -> {
                if (!resetting && !connectingBest && !DeviceControl.isReconnecting() && !DeviceControl.isResetting()) {
                    actions.resetWifi();
                }
            });
            list = Ui.place(this, new Btn(c).label("Wi-Fi list", Ui.text(Ui.BOLD, 16)).radius(14), 172, by, 141, 48);
            list.setContentDescription("Open Wi-Fi list");
            list.skin((b, th) -> b.colors(th.fill, th.fillActive, th.ink));
            list.setOnClickListener(v -> actions.openWifiSettings());
            enableAdb = Ui.place(this, new Btn(c).label("Enable ADB", Ui.text(Ui.BOLD, 16)).radius(14), 19, by + 48 + 10, 141, 48);
            enableAdb.setContentDescription("Enable ADB debugging");
            enableAdb.setEnabled(false); // wait for the first live snapshot
            enableAdb.skin((b, th) -> {
                if (b.isEnabled()) b.colors(th.fill, th.fillActive, th.ink);
                else b.colors(th.fill, th.fill, th.ink3);
            });
            enableAdb.setOnClickListener(v -> {
                if (togglingAdb) return;
                boolean targetOn = !adbEnabled;
                togglingAdb = true;
                adbTargetOn = targetOn;
                enableAdb.setEnabled(false);
                enableAdb.label(targetOn ? "Enabling\u2026" : "Disabling\u2026");
                enableAdb.applyTheme(t);
                adbStatus = targetOn ? "Enabling\u2026" : "Disabling\u2026";
                fittedAdbStatus = Ui.fit(adbStatus, value, 220);
                adbColor = adbColor();
                invalidate();
                DeviceControl.setAdbEnabled(getContext(), targetOn, ok -> {
                    togglingAdb = false;
                    if (!isAttachedToWindow()) return;
                    // Re-enable only after the new state and action label agree.
                    refresh();
                    if (!ok && isShown() && hasWindowFocus()) DeviceControl.openDeveloperOptions(getContext());
                });
            });
            restart = Ui.place(this, new Btn(c).label("Restart unit", Ui.text(Ui.BOLD, 16)).radius(14), 172, by + 48 + 10, 141, 48);
            restart.setContentDescription("Restart head unit");
            restart.skin((b, th) -> b.colors(tint(th.red, th.night ? 0x2E : 0x1F), tint(th.red, 0x4D), th.red));
            restart.setOnClickListener(v -> confirmRestart());
            saveLog = Ui.place(this, new Btn(c).label("Save log", Ui.text(Ui.BOLD, 16)).radius(14),
                    19, by + 48 + 10 + 48 + 10, 294, 48);
            saveLog.setContentDescription("Save log file for past minutes");
            saveLog.skin((b, th) -> {
                if (b.isEnabled()) b.colors(th.fill, th.fillActive, th.ink);
                else b.colors(th.fill, th.fill, th.ink3);
            });
            saveLog.setOnClickListener(v -> {
                if (!savingLog) showSaveLogDialog(this::startSaveLog);
            });
            applyTheme(Theme.DAY);
        }

        private int tint(int color, int alpha) {
            return (alpha << 24) | (color & 0xFFFFFF);
        }

        private boolean isWifiTransitionState(String s) {
            return s.startsWith("Connecting") || s.startsWith("Getting") || s.startsWith("Turning");
        }

        void refresh() {
            if (resetting) {
                cancelWifiDrop();
                setStatusText("Resetting Wi-Fi\u2026");
                statusColor = color();
                invalidate();
            }
            if (togglingAdb) {
                setAdbText(adbTargetOn ? "Enabling\u2026" : "Disabling\u2026");
                adbColor = adbColor();
                invalidate();
            }
            DeviceControl.readSnapshotAsync(getContext(), snap -> {
                if (isAttachedToWindow() && snap != null) applySnapshot(snap, false);
            });
        }

        private void cancelWifiDrop() {
            wifiDropPending = false;
            removeCallbacks(commitWifiDrop);
        }

        private void setStatusText(String next) {
            if (next.equals(status)) return;
            status = next;
            fittedStatus = Ui.fit(next, value, 220);
        }

        private void setAdbText(String next) {
            if (next.equals(adbStatus)) return;
            adbStatus = next;
            fittedAdbStatus = Ui.fit(next, value, 220);
        }

        private void applySnapshot(DeviceControl.Snapshot snap, boolean allowDropNow) {
            if (resetting) {
                cancelWifiDrop();
                setStatusText("Resetting Wi-Fi\u2026");
            } else {
                String live = snap.wifiStatus;
                if (!allowDropNow && "Not connected".equals(live) && isWifiTransitionState(status)) {
                    // Brief supplicant gaps between scan/associate/DHCP shouldn't flicker "Not connected".
                    if (!wifiDropPending) {
                        wifiDropPending = true;
                        postDelayed(commitWifiDrop, WIFI_DROP_DEBOUNCE_MS);
                    }
                } else {
                    cancelWifiDrop();
                    setStatusText(live);
                }
            }
            adbEnabled = snap.adbEnabled;
            setAdbText(togglingAdb
                    ? (adbTargetOn ? "Enabling\u2026" : "Disabling\u2026")
                    : snap.adbStatus);
            if (!togglingAdb) {
                String nextLabel = adbEnabled ? "Disable ADB" : "Enable ADB";
                enableAdb.label(nextLabel);
                enableAdb.setContentDescription(adbEnabled ? "Disable ADB debugging" : "Enable ADB debugging");
                if (!enableAdb.isEnabled()) {
                    enableAdb.setEnabled(true);
                    enableAdb.applyTheme(t);
                }
            }
            statusColor = color();
            adbColor = adbColor();
            invalidate();
        }

        void setResetting(boolean on) {
            if (resetting == on) return;
            resetting = on;
            reset.setEnabled(!on);
            reset.label(on ? "Resetting\u2026" : "Reset Wi-Fi");
            reset.applyTheme(t);
            refresh();
            if (!on) {
                // The connection takes a few seconds to come back after the toggle
                removeCallbacks(postConnectRecheck);
                postDelayed(postConnectRecheck, 3000);
                postDelayed(postConnectRecheck, 8000);
            }
        }

        private int color() {
            if (resetting || isWifiTransitionState(status)) return t.accent;
            return status.startsWith("Connected") ? t.green : t.ink2;
        }

        private int adbColor() {
            if (togglingAdb) return t.accent;
            return adbEnabled ? t.green : t.ink2;
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (wifiRx == null) wifiRx = DeviceControl.registerWifiListener(getContext(), refreshTask);
            if (adbObs == null) {
                try {
                    adbObs = new android.database.ContentObserver(new android.os.Handler(android.os.Looper.getMainLooper())) {
                        @Override public void onChange(boolean selfChange) {
                            refresh();
                        }
                    };
                    getContext().getApplicationContext().getContentResolver().registerContentObserver(
                            android.provider.Settings.Global.getUriFor(android.provider.Settings.Global.ADB_ENABLED),
                            false, adbObs);
                } catch (RuntimeException ignored) {
                    adbObs = null;
                }
            }
            if (isShown()) refresh();
        }

        @Override protected void onDetachedFromWindow() {
            DeviceControl.cancelWifiRefresh(refreshTask);
            removeCallbacks(postConnectRecheck);
            cancelWifiDrop();
            if (wifiRx != null) {
                try { getContext().getApplicationContext().unregisterReceiver(wifiRx); } catch (RuntimeException ignored) {}
                wifiRx = null;
            }
            if (adbObs != null) {
                try { getContext().getApplicationContext().getContentResolver().unregisterContentObserver(adbObs); } catch (RuntimeException ignored) {}
                adbObs = null;
            }
            super.onDetachedFromWindow();
        }

        @Override public void applyTheme(Theme theme) {
            t = theme;
            card.theme(t);
            eyebrow.setColor(t.ink3);
            label.setColor(t.ink);
            divider.setColor(t.hairline);
            statusColor = color();
            adbColor = adbColor();
            bestWifi.applyTheme(t);
            reset.applyTheme(t);
            list.applyTheme(t);
            enableAdb.applyTheme(t);
            restart.applyTheme(t);
            saveLog.applyTheme(t);
            invalidate();
        }

        private void startSaveLog(int minutes) {
            if (savingLog) return;
            savingLog = true;
            saveLog.setEnabled(false);
            saveLog.label("Saving log\u2026");
            saveLog.applyTheme(t);
            DeviceControl.saveLogForMinutes(getContext(), minutes, res -> {
                savingLog = false;
                if (isAttachedToWindow()) {
                    saveLog.setEnabled(true);
                    saveLog.label("Save log");
                    saveLog.applyTheme(t);
                }
                if (res.ok) {
                    String name = new java.io.File(res.path).getName();
                    actions.toast("Saved " + res.lines + " lines (" + minutes + "m) \u2192 " + name);
                } else {
                    actions.toast("Could not save log: " + res.error);
                }
            });
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            c.drawText("WIFI & DEVICE", 19, 27, eyebrow);
            float base0 = 38 + ROW_H / 2f + 6.5f;
            c.drawText("Wi-Fi", 19, base0, label);
            value.setColor(statusColor);
            c.drawText(fittedStatus, 313, base0, value);
            float y1 = 38 + ROW_H;
            c.drawRect(19, y1, 313, y1 + 1, divider);
            float base1 = y1 + ROW_H / 2f + 6.5f;
            c.drawText("ADB", 19, base1, label);
            value.setColor(adbColor);
            c.drawText(fittedAdbStatus, 313, base1, value);
        }
    }

    /** "Restart head unit?" with Cancel and Restart, so the restart can never be a stray tap. */
    private void confirmRestart() {
        Context c = getContext();
        Theme t = theme;
        final Dialog dialog = new Dialog(c);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        final int cardW = 420, pad = 12, margin = 24, innerW = cardW - margin * 2, btnY = 124, cardH = btnY + 48 + 24;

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

        final TextPaint title = Ui.text(Ui.BOLD, 21), body = Ui.text(Ui.MEDIUM, 15.5f);
        title.setColor(t.ink);
        body.setColor(t.ink2);
        View text = new View(c) {
            @Override protected void onDraw(Canvas canvas) {
                canvas.drawText("Restart head unit?", 0, 26, title);
                canvas.drawText("The whole unit restarts, and the phone link drops.", 0, 58, body);
                canvas.drawText("It is back in about a minute.", 0, 82, body);
            }
        };
        Ui.place(box, text, margin, 24, innerW, 90);

        int gap = 10, w = (innerW - gap) / 2;
        Btn cancel = new Btn(c).label("Cancel", Ui.text(Ui.BOLD, 15.5f)).radius(14);
        cancel.colors(t.fill, t.fillActive, t.ink);
        cancel.setOnClickListener(v -> Ui.dismissDialog(dialog, outer, null));
        Ui.place(box, cancel, margin, btnY, w, 48);
        Btn go = new Btn(c).label("Restart", Ui.text(Ui.BOLD, 15.5f)).radius(14);
        go.colors(t.red, Theme.over(0x33000000, t.red), 0xFFFFFFFF);
        go.setOnClickListener(v -> Ui.dismissDialog(dialog, outer, actions::restartUnit));
        Ui.place(box, go, margin + w + gap, btnY, innerW - w - gap, 48);

        dialog.setContentView(outer);
        Window win = dialog.getWindow();
        if (win != null) {
            win.setBackgroundDrawableResource(android.R.color.transparent);
            win.setDimAmount(0.55f);
            win.setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        Ui.showDialog(dialog, outer);
    }

    /** Lets the user choose how many past minutes of logcat to save to disk. */
    private void showSaveLogDialog(java.util.function.IntConsumer onConfirm) {
        Context c = getContext();
        Theme t = theme;
        final Dialog dialog = new Dialog(c);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        final int cardW = 420, pad = 12, margin = 24, innerW = cardW - margin * 2;
        final int segY = 96, stepY = 152, btnY = 216, cardH = btnY + 48 + 24;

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

        final int[] presets = {1, 5, 15, 30, 60};
        final int[] chosen = {5};

        final TextPaint title = Ui.text(Ui.BOLD, 21), body = Ui.text(Ui.MEDIUM, 15.5f),
                durPaint = Ui.text(Ui.BOLD, 18);
        durPaint.setTextAlign(Paint.Align.CENTER);
        title.setColor(t.ink);
        body.setColor(t.ink2);
        durPaint.setColor(t.ink);

        View header = new View(c) {
            @Override protected void onDraw(Canvas canvas) {
                canvas.drawText("Save log file", 0, 26, title);
                canvas.drawText("Choose how many past minutes to save to Download.", 0, 56, body);
            }
        };
        Ui.place(box, header, margin, 24, innerW, 70);

        View durView = new View(c) {
            @Override protected void onDraw(Canvas canvas) {
                canvas.drawText("Past " + chosen[0] + (chosen[0] == 1 ? " minute" : " minutes"),
                        getWidth() / 2f, getHeight() / 2f + 6.5f, durPaint);
            }
        };

        SegmentBar seg = new SegmentBar(c, new String[]{"1m", "5m", "15m", "30m", "60m"}, idx -> {
            chosen[0] = presets[idx];
            durView.invalidate();
        });
        seg.select(1);
        seg.applyTheme(t);
        Ui.place(box, seg, margin, segY, innerW, 44);

        Btn minus = new Btn(c).label("\u2212", Ui.text(Ui.BOLD, 20)).radius(12);
        minus.colors(t.fill, t.fillActive, t.ink);
        minus.setOnClickListener(v -> {
            int step = chosen[0] <= 10 ? 1 : 5;
            chosen[0] = Math.max(1, chosen[0] - step);
            for (int i = 0; i < presets.length; i++) {
                if (presets[i] == chosen[0]) { seg.select(i); break; }
            }
            durView.invalidate();
        });
        Ui.place(box, minus, margin, stepY, 56, 44);
        Ui.place(box, durView, margin + 62, stepY, innerW - 124, 44);

        Btn plus = new Btn(c).label("+", Ui.text(Ui.BOLD, 20)).radius(12);
        plus.colors(t.fill, t.fillActive, t.ink);
        plus.setOnClickListener(v -> {
            int step = chosen[0] < 10 ? 1 : 5;
            chosen[0] = Math.min(240, chosen[0] + step);
            for (int i = 0; i < presets.length; i++) {
                if (presets[i] == chosen[0]) { seg.select(i); break; }
            }
            durView.invalidate();
        });
        Ui.place(box, plus, margin + innerW - 56, stepY, 56, 44);

        int gap = 10, w = (innerW - gap) / 2;
        Btn cancel = new Btn(c).label("Cancel", Ui.text(Ui.BOLD, 15.5f)).radius(14);
        cancel.colors(t.fill, t.fillActive, t.ink);
        cancel.setOnClickListener(v -> Ui.dismissDialog(dialog, outer, null));
        Ui.place(box, cancel, margin, btnY, w, 48);

        Btn save = new Btn(c).label("Save log", Ui.text(Ui.BOLD, 15.5f)).radius(14);
        save.colors(t.accent, Theme.over(0x33000000, t.accent), 0xFFFFFFFF);
        save.setOnClickListener(v -> Ui.dismissDialog(dialog, outer, () -> onConfirm.accept(chosen[0])));
        Ui.place(box, save, margin + w + gap, btnY, innerW - w - gap, 48);

        dialog.setContentView(outer);
        Window win = dialog.getWindow();
        if (win != null) {
            win.setBackgroundDrawableResource(android.R.color.transparent);
            win.setDimAmount(0.55f);
            win.setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        Ui.showDialog(dialog, outer);
    }

    private final class SystemCard extends FrameLayout implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(22);
        private final TextPaint eyebrow = Ui.text(Ui.BOLD, 12.5f, .06f), loadingText = Ui.text(Ui.MEDIUM, 16);
        private final Paint spinner = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF spinnerBox = new RectF();
        private int rows;
        private boolean loaded;

        SystemCard(Context c) {
            super(c);
            setWillNotDraw(false);
            setClipChildren(false);
            spinner.setStyle(Paint.Style.STROKE);
            spinner.setStrokeWidth(2.6f);
            spinner.setStrokeCap(Paint.Cap.ROUND);
            applyTheme(Theme.DAY);
        }

        int height() {
            int visibleRows = !loaded ? 1 : Math.max(1, rows);
            return 40 + visibleRows * ROW_H + 8;
        }

        void setApps(List<AppCatalog.App> apps) {
            loaded = true;
            removeAllViews();
            rows = 0;
            for (AppCatalog.App app : apps) {
                if ("com.nwd.can.cd".equals(app.pkg) || "com.nwd.dvd".equals(app.pkg)
                        || "com.nwd.auxin".equals(app.pkg)
                        || "car cd".equalsIgnoreCase(app.label == null ? "" : app.label.trim())) continue;
                if (!SYSTEM.matcher(app.label + " " + app.pkg).find()) continue;
                SysRow row = new SysRow(getContext(), app, rows > 0);
                row.setOnClickListener(v -> actions.launch(app));
                Ui.place(this, row, 0, 38 + rows * ROW_H, 332, ROW_H);
                rows++;
            }
            ViewGroup.LayoutParams lp = getLayoutParams();
            lp.height = height();
            setLayoutParams(lp);
            invalidate();
        }

        @Override public void applyTheme(Theme t) {
            card.theme(t);
            eyebrow.setColor(t.ink3);
            loadingText.setColor(t.ink2);
            spinner.setColor(t.accent);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            c.drawText("SYSTEM", 19, 27, eyebrow);
            if (!loaded) {
                float cy = 38 + ROW_H / 2f;
                float cx = 30f;
                float r = 9f;
                spinnerBox.set(cx - r, cy - r, cx + r, cy + r);
                float angle = (android.os.SystemClock.uptimeMillis() % 900L) * 360f / 900f;
                c.drawArc(spinnerBox, angle, 260f, false, spinner);
                c.drawText("Loading system apps\u2026", 52, cy + 5.5f, loadingText);
                if (isShown()) postInvalidateOnAnimation();
            } else if (rows == 0) {
                float cy = 38 + ROW_H / 2f;
                c.drawText("No system apps found", 19, cy + 5.5f, loadingText);
            }
        }
    }

    /** What this launcher is, and which build is running. Static text: laid out once, drawn per frame without allocating. */
    private final class AboutCard extends FrameLayout implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(22);
        private final TextPaint eyebrow = Ui.text(Ui.BOLD, 12.5f, .06f), body = Ui.text(Ui.REGULAR, 15f),
                label = Ui.text(Ui.MEDIUM, 18), value = Ui.text(Ui.MEDIUM, 17);
        private final Paint divider = new Paint();
        private final StaticLayout text;
        private String version = "\u2013";
        private final int rowY, height;

        AboutCard(Context c) {
            super(c);
            setWillNotDraw(false);
            setClipChildren(false);
            value.setTextAlign(Paint.Align.RIGHT);
            final Context app = c.getApplicationContext();
            PROBE_EXEC.execute(() -> {
                String v = versionName(app);
                post(() -> {
                    if (!v.equals(version)) {
                        version = v;
                        invalidate();
                    }
                });
            });
            String s = "A custom 60 fps 3D launcher built for the Peugeot 206. The live car stage, an offline "
                    + "driving map with turn guidance, FM/AM radio with RDS, local media, steering stalk "
                    + "controls, phone link and head unit recovery tools, together in one dashboard.";
            text = StaticLayout.Builder.obtain(s, 0, s.length(), body, 294)
                    .setLineSpacing(3f, 1f).setMaxLines(8).setEllipsize(android.text.TextUtils.TruncateAt.END)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL).build();
            rowY = 42 + text.getHeight() + 12;
            height = rowY + ROW_H + 8;
            applyTheme(Theme.DAY);
        }

        int height() {
            return height;
        }

        private String versionName(Context c) {
            try {
                String v = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
                return v == null || v.isEmpty() ? "\u2013" : v;
            } catch (PackageManager.NameNotFoundException | RuntimeException e) {
                return "\u2013";
            }
        }

        @Override public void applyTheme(Theme t) {
            card.theme(t);
            eyebrow.setColor(t.ink3);
            body.setColor(t.ink2);
            label.setColor(t.ink);
            value.setColor(t.ink2);
            divider.setColor(t.hairline);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            c.drawText("ABOUT \u00b7 206 HOME", 19, 27, eyebrow);
            c.save();
            c.translate(19, 42);
            text.draw(c);
            c.restore();
            c.drawRect(19, rowY, 313, rowY + 1, divider);
            float base = rowY + ROW_H / 2f + 6.5f;
            c.drawText("Version", 19, base, label);
            c.drawText(version, 313, base, value);
        }
    }

    /** Offline map tiles: cached summary, storage/download progress bar, and button to open the full-screen map manager. */
    private final class MapTilesCard extends FrameLayout implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(22);
        private final TextPaint eyebrow = Ui.text(Ui.BOLD, 12.5f, .06f), label = Ui.text(Ui.MEDIUM, 18),
                value = Ui.text(Ui.MEDIUM, 17), pct = Ui.text(Ui.BOLD, 13.5f), note = Ui.text(Ui.REGULAR, 13.5f);
        private final Paint divider = new Paint(), barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF barRect = new RectF();
        private final StaticLayout noteText;
        private final Btn manage;
        private Theme t = Theme.DAY;
        private String cached = "\u2013", fittedCached = "\u2013", cachedPctText = "0.0%";
        private long cachedBytes;
        private MapTileStore.RegionDownload active;
        private final MapTileStore.TileProgressListener dlListener = (done, total, downloaded, failed, tx, ty, bytes, ok, fin) -> {
            if (fin) {
                detachActive();
                refresh();
            } else {
                invalidate();
            }
        };

        MapTilesCard(Context c) {
            super(c);
            setWillNotDraw(false);
            setClipChildren(false);
            value.setTextAlign(Paint.Align.RIGHT);
            pct.setTextAlign(Paint.Align.RIGHT);
            String s = "Tiles auto-download on Wi-Fi and work offline on the road.";
            noteText = StaticLayout.Builder.obtain(s, 0, s.length(), note, 294)
                    .setLineSpacing(2f, 1f).setMaxLines(2).setEllipsize(android.text.TextUtils.TruncateAt.END)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL).build();
            manage = Ui.place(this, new Btn(c).label("Manage offline maps\u2026", Ui.text(Ui.BOLD, 16))
                    .trailing(R.drawable.ic_chevron, 18).gap(8).radius(14), 19, MAP_BTN_Y, 294, 48);
            manage.setContentDescription("Manage offline maps");
            manage.skin((b, th) -> b.colors(th.accentSoft, tint(th.accent, 0x40), th.accent));
            manage.setOnClickListener(v -> actions.openOfflineMaps());
            applyTheme(Theme.DAY);
        }

        private int tint(int color, int alpha) {
            return (alpha << 24) | (color & 0xFFFFFF);
        }

        /** Counts the tiles on disk again off the main thread and attaches to any running background download. */
        void refresh() {
            syncActiveDownload();
            MapTileStore.cacheInfoAsync(getContext(), info -> {
                String nextCached = info.tileCount == 0 ? "Empty"
                        : String.format(Locale.US, "%,d tiles \u00b7 %s", info.tileCount, size(info.totalBytes));
                if (cachedBytes == info.totalBytes && nextCached.equals(cached)) return;
                cachedBytes = info.totalBytes;
                cached = nextCached;
                fittedCached = Ui.fit(cached, value, 200);
                float ratio = Math.min(1f, cachedBytes / (float) MapTileStore.CACHE_LIMIT_BYTES);
                cachedPctText = String.format(Locale.US, "%.1f%%", ratio * 100f);
                invalidate();
            });
        }

        private void syncActiveDownload() {
            MapTileStore.RegionDownload cur = MapTileStore.RegionDownload.active();
            if (cur == active) return;
            detachActive();
            if (cur != null) {
                active = cur;
                cur.addListener(dlListener);
            }
        }

        private void detachActive() {
            if (active != null) {
                active.removeListener(dlListener);
                active = null;
            }
        }

        private String size(long bytes) {
            if (bytes >= 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f GB", bytes / 1073741824.0);
            return String.format(Locale.US, "%.1f MB", bytes / 1048576.0);
        }

        @Override protected void onDetachedFromWindow() {
            detachActive();
            super.onDetachedFromWindow();
        }

        @Override public void applyTheme(Theme theme) {
            t = theme;
            card.theme(t);
            eyebrow.setColor(t.ink3);
            label.setColor(t.ink);
            value.setColor(t.ink2);
            note.setColor(t.ink2);
            divider.setColor(t.hairline);
            manage.applyTheme(t);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            c.drawText("OFFLINE MAP TILES", 19, 27, eyebrow);
            float base = 38 + ROW_H / 2f + 6.5f;
            c.drawText("Cached", 19, base, label);
            c.drawText(fittedCached, 313, base, value);
            float y1 = 38 + ROW_H;
            c.drawRect(19, y1, 313, y1 + 1, divider);

            float barTop = y1 + 15f, barBot = barTop + 7f, barR = 250f;
            float ratio;
            String rightLabel;
            int fillColor;
            MapTileStore.RegionDownload dl = active;
            if (dl != null && !dl.isFinished()) {
                int done = dl.done(), total = dl.total();
                ratio = total > 0 ? Math.min(1f, done / (float) total) : 0f;
                rightLabel = total > 0 ? done + "/" + total : "\u2026";
                fillColor = t.accent;
                pct.setColor(t.accent);
            } else {
                ratio = Math.min(1f, cachedBytes / (float) MapTileStore.CACHE_LIMIT_BYTES);
                rightLabel = cachedPctText;
                fillColor = ratio > 0.9f ? t.amber : t.green;
                pct.setColor(t.ink2);
            }
            barPaint.setColor(t.surface2);
            barRect.set(19f, barTop, barR, barBot);
            c.drawRoundRect(barRect, 3.5f, 3.5f, barPaint);
            if (ratio > 0f) {
                barPaint.setColor(fillColor);
                float fw = Math.max(7f, (barR - 19f) * ratio);
                barRect.set(19f, barTop, 19f + fw, barBot);
                c.drawRoundRect(barRect, 3.5f, 3.5f, barPaint);
            }
            c.drawText(rightLabel, 313f, barBot + 1f, pct);

            c.save();
            c.translate(19, y1 + 34);
            noteText.draw(c);
            c.restore();
        }
    }

    /** Offline test drives: async route catalog, route picker trigger, inline speed pills, and start CTA. */
    private final class RouteCard extends FrameLayout implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(22);
        private final TextPaint eyebrow = Ui.text(Ui.BOLD, 12.5f, .06f);
        private final RouteSelectorRow selector;
        private final RouteTestUi.SpeedBar speedBar;
        private final Btn start;
        private List<RouteTestUi.RouteEntry> routes = java.util.Collections.emptyList();
        private int selectedIndex = -1;
        private String pendingAsset;
        private boolean loaded;
        private android.app.Dialog pickerDialog;

        RouteCard(Context c) {
            super(c);
            setWillNotDraw(false);
            setClipChildren(false);

            selector = Ui.place(this, new RouteSelectorRow(c), 19, 38, 294, 58);
            selector.setContentDescription("Choose test drive route");
            speedBar = Ui.place(this, new RouteTestUi.SpeedBar(c, null), 19, 106, 294, 44);
            speedBar.setContentDescription("Test drive speed");
            start = Ui.place(this, new Btn(c).label("Start test drive", Ui.text(Ui.BOLD, 16)).radius(14), 19, 162, 294, 48);
            start.setContentDescription("Start test drive");
            start.skin((button, t) -> {
                if (button.isEnabled()) button.colors(t.accent, Theme.over(0x33000000, t.accent), 0xFFFFFFFF);
                else button.colors(t.fill, t.fill, t.ink3);
            });

            selector.setEnabled(false);
            start.setEnabled(false);
            applyTheme(theme);

            selector.setOnClickListener(v -> {
                if (!loaded || routes.isEmpty()) return;
                if (pickerDialog != null) pickerDialog.dismiss();
                pickerDialog = RouteTestUi.showPicker(c, theme, routes, currentAsset(), false,
                        new RouteTestUi.PickerListener() {
                            @Override public void onSelect(RouteTestUi.RouteEntry entry) {
                                selectAsset(entry.asset);
                            }
                            @Override public void onStart(RouteTestUi.RouteEntry entry) {
                                selectAsset(entry.asset);
                                actions.routeTest(entry.asset, speedBar.speed());
                            }
                        });
            });

            start.setOnClickListener(v -> {
                if (selectedIndex >= 0 && selectedIndex < routes.size()) {
                    actions.routeTest(routes.get(selectedIndex).asset, speedBar.speed());
                }
            });
        }

        private boolean loadStarted;

        void ensureLoaded() {
            if (loaded || loadStarted) return;
            loadStarted = true;
            RouteTestUi.loadRoutesAsync(getContext(), list -> {
                routes = list;
                loaded = true;
                if (pendingAsset != null) {
                    applyAsset(pendingAsset);
                    pendingAsset = null;
                }
                if (selectedIndex < 0 && !routes.isEmpty()) selectedIndex = 0;
                syncSelection();
            });
        }

        private String currentAsset() {
            return selectedIndex >= 0 && selectedIndex < routes.size() ? routes.get(selectedIndex).asset : null;
        }

        void selectAsset(String asset) {
            if (asset == null) return;
            if (!loaded) {
                pendingAsset = asset;
                return;
            }
            applyAsset(asset);
            syncSelection();
        }

        private void applyAsset(String asset) {
            for (int i = 0; i < routes.size(); i++) {
                if (routes.get(i).asset.equals(asset)) {
                    selectedIndex = i;
                    return;
                }
            }
        }

        void setSpeed(float speed) {
            speedBar.setSpeed(speed);
        }

        private void syncSelection() {
            RouteTestUi.RouteEntry entry = selectedIndex >= 0 && selectedIndex < routes.size()
                    ? routes.get(selectedIndex) : null;
            boolean ready = loaded && entry != null;
            selector.setRoute(entry, loaded);
            selector.setEnabled(ready);
            start.setEnabled(ready);
            start.applyTheme(theme);
        }

        @Override protected void onDetachedFromWindow() {
            if (pickerDialog != null) {
                pickerDialog.dismiss();
                pickerDialog = null;
            }
            super.onDetachedFromWindow();
        }

        @Override public void applyTheme(Theme t) {
            card.theme(t);
            eyebrow.setColor(t.ink3);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            c.drawText("TEST DRIVES \u00b7 OFFLINE", 19, 27, eyebrow);
        }
    }

    private static final class RouteSelectorRow extends View implements Theme.Themed {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final TextPaint title = Ui.text(Ui.MEDIUM, 16.5f), sub = Ui.text(Ui.REGULAR, 13.5f);
        private final Drawable chevron;
        private String rawTitle = "Loading routes\u2026", rawSub = "Scanning offline catalog";
        private String fittedTitle = rawTitle, fittedSub = rawSub;
        private boolean showChevron;
        private int fill, pressedFill, hairline;

        RouteSelectorRow(Context c) {
            super(c);
            chevron = c.getDrawable(R.drawable.ic_chevron).mutate();
            Ui.press(this);
            setClickable(true);
            applyTheme(Theme.DAY);
        }

        void setRoute(RouteTestUi.RouteEntry entry, boolean loaded) {
            if (!loaded) {
                rawTitle = "Loading routes\u2026";
                rawSub = "Scanning offline catalog";
                showChevron = false;
            } else if (entry == null) {
                rawTitle = "No bundled routes";
                rawSub = "Add JSON files to assets/routes";
                showChevron = false;
            } else {
                rawTitle = entry.name;
                rawSub = entry.summary();
                showChevron = true;
            }
            refit(getWidth());
            invalidate();
        }

        @Override public void setPressed(boolean pressed) {
            boolean was = isPressed();
            super.setPressed(pressed);
            if (was != pressed) invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            refit(w);
        }

        private void refit(int w) {
            if (w <= 0) return;
            float avail = Math.max(80f, w - 16f - (showChevron ? 40f : 16f));
            fittedTitle = Ui.fit(rawTitle, title, avail);
            fittedSub = Ui.fit(rawSub, sub, avail);
        }

        @Override public void applyTheme(Theme t) {
            fill = t.surface2;
            pressedFill = t.fillActive;
            hairline = t.hairline;
            title.setColor(t.ink);
            sub.setColor(t.ink2);
            chevron.setTint(t.ink3);
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(isPressed() && isEnabled() ? pressedFill : fill);
            r.set(0, 0, w, h);
            c.drawRoundRect(r, 14f, 14f, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(hairline);
            r.set(0.5f, 0.5f, w - 0.5f, h - 0.5f);
            c.drawRoundRect(r, 13.5f, 13.5f, paint);

            c.drawText(fittedTitle, 16f, 25f, title);
            c.drawText(fittedSub, 16f, 45f, sub);
            if (showChevron) {
                chevron.setBounds(w - 32, (h - 20) / 2, w - 12, (h + 20) / 2);
                chevron.draw(c);
            }
        }
    }

    private static int driveCardHeight() {
        return 38 + (RoadRiskProvider.hasEngine() ? 3 : 1) * ROW_H + 34;
    }

    /** Driving view options: AA navigation toggle plus optional road-hazard toggles when an engine plugin is present. */
    private final class DriveCard extends FrameLayout implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(22);
        private final TextPaint eyebrow = Ui.text(Ui.BOLD, 12.5f, .06f), note = Ui.text(Ui.REGULAR, 13.5f);
        private final ToggleRow aaNavRow;
        private final ToggleRow roadRiskRow;
        private final ToggleRow roadRiskVoiceRow;
        private final int cardH = driveCardHeight();
        private String fittedNote = "";

        DriveCard(Context c) {
            super(c);
            setWillNotDraw(false);
            setClipChildren(false);
            aaNavRow = Ui.place(this, new ToggleRow(c, "AA navigation", on -> {
                DriveOptions.setAaNavEnabled(on);
                actions.aaNavChanged(on);
            }), 0, 38, CARD_W, ROW_H);
            aaNavRow.set(DriveOptions.isAaNavEnabled());
            if (RoadRiskProvider.hasEngine()) {
                roadRiskRow = Ui.place(this, new ToggleRow(c, "Road hazard alerts", on -> {
                    DriveOptions.set(DriveOptions.ROAD_RISK, on);
                    actions.roadRiskChanged(on);
                }), 0, 38 + ROW_H, CARD_W, ROW_H);
                roadRiskVoiceRow = Ui.place(this, new ToggleRow(c, "Hazard voice alerts", on ->
                        DriveOptions.set(DriveOptions.ROAD_RISK_VOICE, on)), 0, 38 + 2 * ROW_H, CARD_W, ROW_H);
                roadRiskRow.set(DriveOptions.raw(DriveOptions.ROAD_RISK));
                roadRiskVoiceRow.set(DriveOptions.raw(DriveOptions.ROAD_RISK_VOICE));
            } else {
                roadRiskRow = null;
                roadRiskVoiceRow = null;
            }
            fittedNote = Ui.fit("Drive mode & map start only during active AA nav.", note, 294);
            applyTheme(Theme.DAY);
        }

        void refresh() {
            aaNavRow.set(DriveOptions.isAaNavEnabled());
            if (roadRiskRow != null) roadRiskRow.set(DriveOptions.raw(DriveOptions.ROAD_RISK));
            if (roadRiskVoiceRow != null) roadRiskVoiceRow.set(DriveOptions.raw(DriveOptions.ROAD_RISK_VOICE));
        }

        @Override public void applyTheme(Theme t) {
            card.theme(t);
            eyebrow.setColor(t.ink3);
            note.setColor(t.ink3);
            aaNavRow.applyTheme(t);
            if (roadRiskRow != null) roadRiskRow.applyTheme(t);
            if (roadRiskVoiceRow != null) roadRiskVoiceRow.applyTheme(t);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            c.drawText("DRIVING VIEW", 19, 27, eyebrow);
            c.drawText(fittedNote, 19, cardH - 16, note);
        }
    }

    /** AI Assistant / Car Bridge settings: bridge link mode, Home shortcut, TTS readback, model & workspace. */
    private final class AgentCard extends FrameLayout implements Theme.Themed {
        private final String[] MODEL_LABELS = {"Neon", "Hydro", "Claude", "Codex"};
        private final String[] MODEL_PROVIDERS = {"antigravity", "antigravity", "claude", "codex"};
        private final String[] MODEL_SLUGS = {"gemini-4-neon", "gemini-4-hydrogen", "claude-sonnet-4-5", "gpt-5-codex"};
        private final String[] PROVIDER_HINTS = {"Antigravity", "Antigravity", "Claude", "Codex"};
        private final String[] MODE_LABELS = {"Main", "New branch"};
        private final CardDrawable card = new CardDrawable(22);
        private final Paint divider = new Paint();
        private final TextPaint eyebrow = Ui.text(Ui.BOLD, 12.5f, .06f),
                label = Ui.text(Ui.MEDIUM, 18f),
                secLabel = Ui.text(Ui.MEDIUM, 16.5f),
                hint = Ui.text(Ui.MEDIUM, 13.5f);
        private final CarBridgeClient bridge;
        private final Btn directBtn;
        private final ToggleRow showBtnRow, ttsRow;
        private final SegmentBar modelBar, modeBar;
        private final Btn openBtn;
        private Theme t = Theme.DAY;
        private String modelHint = PROVIDER_HINTS[0];
        private String modeHint = "Live repo";
        private boolean hasDirectOverride;
        private Dialog configDialog;

        AgentCard(Context c) {
            super(c);
            setWillNotDraw(false);
            setClipChildren(false);
            hint.setTextAlign(Paint.Align.RIGHT);
            bridge = new CarBridgeClient(c);

            directBtn = Ui.place(this, new Btn(c)
                    .label("Auto \u00b7 Phone", Ui.text(Ui.BOLD, 13.5f))
                    .radius(12f)
                    .skin((b, th) -> {
                        if (hasDirectOverride) {
                            b.colors(th.accentSoft, th.fillActive, th.accent)
                                    .stroke(Theme.alpha(th.accent, th.night ? 0.50f : 0.36f), 1f);
                        } else {
                            b.colors(th.fill, th.fillActive, th.ink2).stroke(0, 0f);
                        }
                    }), 179, 38 + (ROW_H - 34) / 2, 134, 34);
            directBtn.setContentDescription("Configure Hizpo Bridge endpoint");
            directBtn.setOnClickListener(v -> showDirectConfigDialog());

            showBtnRow = Ui.place(this, new ToggleRow(c, "Home shortcut", on -> {
                bridge.setShowAiButton(on);
                actions.carBridgeSettingsChanged();
            }), 0, 38 + ROW_H, CARD_W, ROW_H);

            ttsRow = Ui.place(this, new ToggleRow(c, "Voice responses", on -> {
                bridge.setTtsEnabled(on);
                actions.carBridgeSettingsChanged();
            }), 0, 38 + 2 * ROW_H, CARD_W, ROW_H);

            modelBar = Ui.place(this, new SegmentBar(c, MODEL_LABELS, i -> {
                bridge.setSelectedModel(MODEL_PROVIDERS[i], MODEL_SLUGS[i]);
                modelHint = PROVIDER_HINTS[i];
                invalidate(19, 204, 313, 236);
                actions.carBridgeSettingsChanged();
            }), 19, 236, 294, 40);
            modelBar.setContentDescription("Default AI model");

            modeBar = Ui.place(this, new SegmentBar(c, MODE_LABELS, i -> {
                boolean branch = i == 1;
                bridge.setWorkspaceMode(branch ? "worktree" : "direct");
                modeHint = branch ? "Isolated worktree" : "Live repo";
                invalidate(19, 282, 313, 314);
                actions.carBridgeSettingsChanged();
            }), 19, 314, 294, 40);
            modeBar.setContentDescription("Workspace mode");

            openBtn = Ui.place(this, new Btn(c)
                    .icon(R.drawable.ic_sparkle, 18)
                    .label("Open Assistant", Ui.text(Ui.BOLD, 16f))
                    .gap(7f)
                    .radius(14f)
                    .skin((b, th) -> b.colors(th.accent, Theme.over(0x33000000, th.accent), 0xFFFFFFFF)),
                    19, 368, 294, 48);
            openBtn.setContentDescription("Open AI Assistant");
            openBtn.setOnClickListener(v -> actions.openCarBridge());

            refresh();
            applyTheme(Theme.DAY);
        }

        void refresh() {
            showBtnRow.set(bridge.isShowAiButton());
            ttsRow.set(bridge.isTtsEnabled());

            int mIdx = 0;
            String curModel = bridge.getSelectedModel();
            for (int i = 0; i < MODEL_SLUGS.length; i++) {
                if (MODEL_SLUGS[i].equals(curModel)) {
                    mIdx = i;
                    break;
                }
            }
            modelBar.select(mIdx);
            modelHint = PROVIDER_HINTS[mIdx];

            boolean branch = "worktree".equals(bridge.getWorkspaceMode());
            modeBar.select(branch ? 1 : 0);
            modeHint = branch ? "Isolated worktree" : "Live repo";

            String url = bridge.getDirectUrl();
            hasDirectOverride = url != null && !url.trim().isEmpty();
            directBtn.label(hasDirectOverride ? "Direct \u00b7 LAN" : "Auto \u00b7 Phone", Ui.text(Ui.BOLD, 13.5f));
            directBtn.applyTheme(t);
            invalidate();
        }

        private void showDirectConfigDialog() {
            if (configDialog != null && configDialog.isShowing()) {
                configDialog.dismiss();
                configDialog = null;
            }
            final Context c = getContext();
            final Theme th = t;
            final Dialog dialog = new Dialog(c);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

            final int dlgW = 468, pad = 12, margin = 22, innerW = dlgW - margin * 2, dlgH = 278;
            final FrameLayout outer = new FrameLayout(c);
            outer.setPadding(pad, pad, pad, pad);
            outer.setClipChildren(false);
            outer.setClipToPadding(false);

            final CardDrawable cardBg = new CardDrawable(24).theme(th);
            FrameLayout box = new FrameLayout(c) {
                @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
                    cardBg.setBounds(0, 0, w, h);
                }
                @Override protected void onDraw(Canvas canvas) {
                    cardBg.draw(canvas);
                }
            };
            box.setWillNotDraw(false);
            box.setClipChildren(true);
            outer.addView(box, new FrameLayout.LayoutParams(dlgW, dlgH));

            final TextPaint titlePaint = Ui.text(Ui.BOLD, 20f), subPaint = Ui.text(Ui.REGULAR, 13.5f);
            titlePaint.setColor(th.ink);
            subPaint.setColor(th.ink2);
            View header = new View(c) {
                @Override protected void onDraw(Canvas canvas) {
                    canvas.drawText("Direct Bridge Override", 0f, 24f, titlePaint);
                    canvas.drawText("Leave blank to auto-connect via Phone Proxy on AA SoftAP.", 0f, 47f, subPaint);
                }
            };
            Ui.place(box, header, margin, 20, innerW, 54);

            final GradientDrawable urlBg = new GradientDrawable();
            urlBg.setColor(th.surface2);
            urlBg.setCornerRadius(14f);
            urlBg.setStroke(1, th.hairline);

            final EditText urlEd = new EditText(c);
            urlEd.setSingleLine();
            urlEd.setTypeface(Ui.MEDIUM);
            urlEd.setTextSize(15.5f);
            urlEd.setTextColor(th.ink);
            urlEd.setHintTextColor(th.ink3);
            urlEd.setHighlightColor(th.accentSoft);
            urlEd.setPadding(16, 0, 16, 0);
            urlEd.setGravity(Gravity.CENTER_VERTICAL);
            urlEd.setBackground(urlBg);
            urlEd.setSoundEffectsEnabled(false);
            urlEd.setHint("http://192.168.1.180:8765 (optional LAN URL)");
            urlEd.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            urlEd.setImeOptions(EditorInfo.IME_ACTION_NEXT | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
            urlEd.setText(bridge.getDirectUrl());
            urlEd.setSelection(urlEd.getText().length());
            urlEd.setOnFocusChangeListener((v, focus) -> {
                urlBg.setStroke(focus ? 2 : 1, focus ? th.accent : th.hairline);
                urlEd.invalidate();
            });
            Ui.place(box, urlEd, margin, 84, innerW, 48);

            final GradientDrawable tokBg = new GradientDrawable();
            tokBg.setColor(th.surface2);
            tokBg.setCornerRadius(14f);
            tokBg.setStroke(1, th.hairline);

            final EditText tokEd = new EditText(c);
            tokEd.setSingleLine();
            tokEd.setTypeface(Ui.MEDIUM);
            tokEd.setTextSize(15.5f);
            tokEd.setTextColor(th.ink);
            tokEd.setHintTextColor(th.ink3);
            tokEd.setHighlightColor(th.accentSoft);
            tokEd.setPadding(16, 0, 16, 0);
            tokEd.setGravity(Gravity.CENTER_VERTICAL);
            tokEd.setBackground(tokBg);
            tokEd.setSoundEffectsEnabled(false);
            tokEd.setHint("Bridge bearer token (direct LAN only)");
            tokEd.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            tokEd.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
            tokEd.setText(bridge.getDirectToken());
            tokEd.setOnFocusChangeListener((v, focus) -> {
                tokBg.setStroke(focus ? 2 : 1, focus ? th.accent : th.hairline);
                tokEd.invalidate();
            });
            Ui.place(box, tokEd, margin, 142, innerW, 48);

            Runnable commit = () -> {
                bridge.setDirectOverride(urlEd.getText().toString(), tokEd.getText().toString());
                refresh();
                actions.carBridgeSettingsChanged();
                actions.toast(hasDirectOverride ? "Direct LAN bridge saved" : "Using automatic Phone Proxy");
                Ui.dismissDialog(dialog, outer, null);
            };

            tokEd.setOnEditorActionListener((v, id, ev) -> {
                if (id == EditorInfo.IME_ACTION_DONE
                        || (ev != null && ev.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                    if (ev == null || ev.getAction() == KeyEvent.ACTION_DOWN) commit.run();
                    return true;
                }
                return false;
            });

            int btnY = 206, gap = 10;
            int resetW = hasDirectOverride ? 96 : 0;
            int cancelW = 108;
            int saveW = innerW - cancelW - gap - (resetW > 0 ? resetW + gap : 0);
            int x = margin;

            if (resetW > 0) {
                Btn clear = new Btn(c).label("Auto", Ui.text(Ui.BOLD, 15f)).radius(14f);
                clear.colors(Theme.alpha(th.red, th.night ? 0.22f : 0.14f), th.fillActive, th.red);
                clear.setOnClickListener(v -> {
                    bridge.setDirectOverride("", "");
                    refresh();
                    actions.carBridgeSettingsChanged();
                    actions.toast("Reset to automatic Phone Proxy");
                    Ui.dismissDialog(dialog, outer, null);
                });
                Ui.place(box, clear, x, btnY, resetW, 48);
                x += resetW + gap;
            }

            Btn cancel = new Btn(c).label("Cancel", Ui.text(Ui.BOLD, 15.5f)).radius(14f);
            cancel.colors(th.fill, th.fillActive, th.ink2);
            cancel.setOnClickListener(v -> Ui.dismissDialog(dialog, outer, null));
            Ui.place(box, cancel, x, btnY, cancelW, 48);
            x += cancelW + gap;

            Btn save = new Btn(c).label("Save", Ui.text(Ui.BOLD, 15.5f)).radius(14f);
            save.colors(th.accent, Theme.over(0x33000000, th.accent), 0xFFFFFFFF);
            save.setOnClickListener(v -> commit.run());
            Ui.place(box, save, x, btnY, saveW, 48);

            dialog.setContentView(outer);
            dialog.setOnDismissListener(d -> {
                if (configDialog == dialog) configDialog = null;
                InputMethodManager imm = c.getSystemService(InputMethodManager.class);
                if (imm != null && getWindowToken() != null) {
                    imm.hideSoftInputFromWindow(getWindowToken(), 0);
                }
            });
            Window win = dialog.getWindow();
            if (win != null) {
                win.setBackgroundDrawableResource(android.R.color.transparent);
                win.setDimAmount(0.55f);
                win.setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            }
            configDialog = dialog;
            Ui.showDialog(dialog, outer);
        }

        @Override protected void onDetachedFromWindow() {
            if (configDialog != null && configDialog.isShowing()) {
                configDialog.dismiss();
                configDialog = null;
            }
            super.onDetachedFromWindow();
        }

        @Override public void applyTheme(Theme theme) {
            t = theme;
            card.theme(t);
            divider.setColor(t.hairline);
            eyebrow.setColor(t.ink3);
            label.setColor(t.ink);
            secLabel.setColor(t.ink);
            hint.setColor(t.ink2);
            directBtn.applyTheme(t);
            showBtnRow.applyTheme(t);
            ttsRow.applyTheme(t);
            modelBar.applyTheme(t);
            modeBar.applyTheme(t);
            openBtn.applyTheme(t);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            c.drawText("AI ASSISTANT", 19, 27, eyebrow);
            c.drawText("Bridge", 19, 38 + ROW_H / 2f + 6.5f, label);

            int divY = 38 + 3 * ROW_H;
            c.drawRect(19, divY, 313, divY + 1, divider);

            c.drawText("Default model", 19, 226, secLabel);
            c.drawText(modelHint, 313, 226, hint);

            c.drawText("Workspace", 19, 304, secLabel);
            c.drawText(modeHint, 313, 304, hint);
        }
    }

    /** Toggles for showing or hiding optional media tabs on the left rail. */
    private final class TabsCard extends FrameLayout implements Theme.Themed {
        private final String[] keys = {TAB_RADIO, TAB_MUSIC, TAB_VIDEO, TAB_AUX};
        private final String[] labels = {"Radio tab", "Local music tab", "Video tab", "AUX / CD tab"};
        private final CardDrawable card = new CardDrawable(22);
        private final TextPaint eyebrow = Ui.text(Ui.BOLD, 12.5f, .06f);
        private final SharedPreferences prefs;
        private final ToggleRow[] rows = new ToggleRow[keys.length];

        TabsCard(Context c) {
            super(c);
            setWillNotDraw(false);
            setClipChildren(false);
            prefs = c.getSharedPreferences(PREFS_HOME, Context.MODE_PRIVATE);
            for (int i = 0; i < keys.length; i++) {
                final String key = keys[i];
                ToggleRow row = Ui.place(this, new ToggleRow(c, labels[i], on -> {
                    prefs.edit().putBoolean(key, on).apply();
                    actions.tabsChanged();
                }), 0, 38 + i * ROW_H, CARD_W, ROW_H);
                row.set(prefs.getBoolean(key, true));
                rows[i] = row;
            }
            applyTheme(Theme.DAY);
        }

        void refresh() {
            for (int i = 0; i < keys.length; i++) {
                rows[i].set(prefs.getBoolean(keys[i], true));
            }
        }

        @Override public void applyTheme(Theme t) {
            card.theme(t);
            eyebrow.setColor(t.ink3);
            for (ToggleRow row : rows) row.applyTheme(t);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            c.drawText("SIDEBAR TABS", 19, 27, eyebrow);
        }
    }

    /** Fuel type, local pump price per liter, and currency for live Home Trip & 50 L fill cost. */
    private final class FuelCard extends FrameLayout implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(22);
        private final TextPaint eyebrow = Ui.text(Ui.BOLD, 12.5f, .06f), label = Ui.text(Ui.MEDIUM, 18),
                subLabel = Ui.text(Ui.MEDIUM, 17), out = Ui.text(Ui.MEDIUM, 16), note = Ui.text(Ui.REGULAR, 13.5f);
        private final Paint divider = new Paint();
        private final SegmentBar fuelBar, currencyBar;
        private final Btn minusBtn, priceBtn, plusBtn, offBtn;
        private Theme t = Theme.DAY;
        private String fuelType = FuelPrefs.DEFAULT_FUEL_TYPE, currency = FuelPrefs.defaultCurrency();
        private String fittedSummary = "", fittedNote = "";
        private float price;
        private Dialog priceDialog;

        FuelCard(Context c) {
            super(c);
            setWillNotDraw(false);
            setClipChildren(false);
            out.setTextAlign(Paint.Align.RIGHT);

            fuelBar = Ui.place(this, new SegmentBar(c, FuelPrefs.FUEL_TYPES, i -> {
                FuelPrefs.setFuelType(getContext(), FuelPrefs.FUEL_TYPES[i]);
                refresh();
            }), 19, 38, 294, 44);
            fuelBar.setContentDescription("Fuel type");

            currencyBar = Ui.place(this, new SegmentBar(c, new String[]{FuelPrefs.CURRENCY_KR, FuelPrefs.CURRENCY_EUR}, i -> {
                FuelPrefs.setCurrency(getContext(), i == 0 ? FuelPrefs.CURRENCY_KR : FuelPrefs.CURRENCY_EUR);
                refresh();
            }), 209, 100, 104, 38);
            currencyBar.setContentDescription("Fuel currency");

            minusBtn = Ui.place(this, new Btn(c).label("\u2212", Ui.text(Ui.BOLD, 20)).radius(13), 19, 186, 44, 44);
            minusBtn.setContentDescription("Decrease pump price");
            minusBtn.skin((b, th) -> {
                if (b.isEnabled()) b.colors(th.fill, th.fillActive, th.ink);
                else b.colors(th.fill, th.fill, th.ink3);
            });
            minusBtn.setOnClickListener(v -> adjustPrice(-priceStep()));

            priceBtn = Ui.place(this, new Btn(c).label("Off", Ui.text(Ui.BOLD, 15.5f)).radius(13), 69, 186, 136, 44);
            priceBtn.setContentDescription("Edit pump price");
            priceBtn.skin((b, th) -> {
                if (price > 0f) {
                    b.colors(th.accentSoft, Theme.alpha(th.accent, th.night ? 0.38f : 0.28f), th.accent)
                            .stroke(Theme.alpha(th.accent, th.night ? 0.55f : 0.40f), 1f);
                } else {
                    b.colors(th.surface2, th.fillActive, th.ink2)
                            .stroke(th.hairline, 1f);
                }
            });
            priceBtn.setOnClickListener(v -> showPriceDialog());

            plusBtn = Ui.place(this, new Btn(c).label("+", Ui.text(Ui.BOLD, 20)).radius(13), 211, 186, 44, 44);
            plusBtn.setContentDescription("Increase pump price");
            plusBtn.skin((b, th) -> {
                if (b.isEnabled()) b.colors(th.fill, th.fillActive, th.ink);
                else b.colors(th.fill, th.fill, th.ink3);
            });
            plusBtn.setOnClickListener(v -> adjustPrice(priceStep()));

            offBtn = Ui.place(this, new Btn(c).label("Off", Ui.text(Ui.BOLD, 14.5f)).radius(13), 261, 186, 52, 44);
            offBtn.setContentDescription("Turn off fuel price");
            offBtn.skin((b, th) -> {
                if (b.isEnabled()) b.colors(th.fill, th.fillActive, th.ink);
                else b.colors(th.fill, th.fill, th.ink3);
            });
            offBtn.setOnClickListener(v -> {
                FuelPrefs.setPricePerLiter(getContext(), 0f);
                refresh();
            });

            applyTheme(Theme.DAY);
            refresh();
        }

        private float priceStep() {
            return FuelPrefs.CURRENCY_KR.equals(currency) ? 0.50f : 0.10f;
        }

        private void adjustPrice(float delta) {
            float curPrice = FuelPrefs.pricePerLiter(getContext());
            float next = Math.round((curPrice + delta) * 100f) / 100f;
            if (next <= 0.005f) next = 0f;
            else if (next > 999f) next = 999f;
            FuelPrefs.setPricePerLiter(getContext(), next);
            refresh();
        }

        private boolean boundOnce;

        void refresh() {
            Context c = getContext();
            String nextType = FuelPrefs.fuelType(c);
            String nextCur = FuelPrefs.currency(c);
            float nextPrice = FuelPrefs.pricePerLiter(c);
            if (boundOnce && nextType.equals(fuelType) && nextCur.equals(currency) && Float.compare(nextPrice, price) == 0) {
                return;
            }
            boundOnce = true;
            fuelType = nextType;
            for (int i = 0; i < FuelPrefs.FUEL_TYPES.length; i++) {
                if (FuelPrefs.FUEL_TYPES[i].equals(fuelType)) {
                    fuelBar.select(i);
                    break;
                }
            }
            currency = nextCur;
            currencyBar.select(FuelPrefs.CURRENCY_KR.equals(currency) ? 0 : 1);
            price = nextPrice;
            String priceText = price > 0f
                    ? String.format(Locale.US, "%.2f %s/L", price, currency)
                    : "Off";
            priceBtn.label(priceText);
            minusBtn.setEnabled(price > 0f);
            offBtn.setEnabled(price > 0f);
            priceBtn.applyTheme(t);
            minusBtn.applyTheme(t);
            plusBtn.applyTheme(t);
            offBtn.applyTheme(t);
            String summary = fuelType + " \u00b7 " + priceText;
            fittedSummary = Ui.fit(summary, out, 190);
            String rawNote;
            if (price > 0f) {
                String fill50 = FuelPrefs.formatCost(FuelPrefs.TANK_LITERS * price, currency);
                rawNote = "50 L fill " + fill50 + " \u00b7 Live on Home Trip card";
            } else {
                rawNote = "Set pump price for Trip & 50 L fill cost.";
            }
            fittedNote = Ui.fit(rawNote, note, 294);
            invalidate();
        }

        private void showPriceDialog() {
            if (priceDialog != null) priceDialog.dismiss();
            Context c = getContext();
            Theme th = t;
            final Dialog dialog = new Dialog(c);
            priceDialog = dialog;
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            final int dlgW = 420, pad = 12, margin = 24, innerW = dlgW - margin * 2, dlgH = 276;

            FrameLayout outer = new FrameLayout(c);
            outer.setPadding(pad, pad, pad, pad);
            outer.setClipChildren(false);
            outer.setClipToPadding(false);

            final CardDrawable cardBg = new CardDrawable(24).theme(th);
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
            outer.addView(box, new FrameLayout.LayoutParams(dlgW, dlgH));

            final TextPaint title = Ui.text(Ui.BOLD, 20), sub = Ui.text(Ui.REGULAR, 14);
            title.setColor(th.ink);
            sub.setColor(th.ink2);
            final String cur = FuelPrefs.currency(c);
            final String titleText = "Pump price (" + cur + "/L)";
            final String subText = FuelPrefs.fuelType(c) + " \u00b7 Enter price or 0 for Off";
            View header = new View(c) {
                @Override protected void onDraw(Canvas canvas) {
                    canvas.drawText(titleText, 0, 24, title);
                    canvas.drawText(subText, 0, 48, sub);
                }
            };
            Ui.place(box, header, margin, 22, innerW, 56);

            final GradientDrawable inputBg = new GradientDrawable();
            inputBg.setColor(th.surface2);
            inputBg.setCornerRadius(14f);
            inputBg.setStroke(2, th.accent);

            final EditText edit = new EditText(c);
            edit.setSingleLine();
            edit.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
            edit.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
            edit.setFilters(new InputFilter[]{new InputFilter.LengthFilter(7)});
            edit.setGravity(Gravity.CENTER);
            edit.setTypeface(Ui.BOLD);
            edit.setTextSize(20);
            edit.setTextColor(th.ink);
            edit.setHintTextColor(th.ink3);
            edit.setHighlightColor(th.accentSoft);
            edit.setHint(FuelPrefs.CURRENCY_KR.equals(cur) ? "17.50" : "1.85");
            edit.setBackground(inputBg);
            edit.setSoundEffectsEnabled(false);
            float curPrice = FuelPrefs.pricePerLiter(c);
            if (curPrice > 0f) {
                edit.setText(String.format(Locale.US, "%.2f", curPrice));
                edit.setSelection(edit.getText().length());
            }
            Ui.place(box, edit, margin, 88, innerW, 50);

            Runnable commitInput = () -> {
                String raw = edit.getText().toString().trim().replace(',', '.');
                float parsed = 0f;
                if (!raw.isEmpty()) {
                    try {
                        parsed = Float.parseFloat(raw);
                    } catch (NumberFormatException ignored) {
                        return;
                    }
                }
                if (Float.isNaN(parsed) || Float.isInfinite(parsed) || parsed <= 0f) parsed = 0f;
                else parsed = Math.min(999f, Math.round(parsed * 100f) / 100f);
                FuelPrefs.setPricePerLiter(c, parsed);
                refresh();
                Ui.dismissDialog(dialog, outer, null);
            };

            edit.setOnEditorActionListener((v, id, ev) -> {
                if (id == EditorInfo.IME_ACTION_DONE
                        || (ev != null && ev.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                    if (ev == null || ev.getAction() == KeyEvent.ACTION_DOWN) commitInput.run();
                    return true;
                }
                return false;
            });

            float[] presets = FuelPrefs.CURRENCY_KR.equals(cur)
                    ? new float[]{16.50f, 17.50f, 18.50f}
                    : new float[]{1.65f, 1.75f, 1.85f};
            int presetGap = 8, presetW = (innerW - presetGap * 2) / 3;
            for (int i = 0; i < presets.length; i++) {
                final float pVal = presets[i];
                String pLabel = String.format(Locale.US, "%.2f %s", pVal, cur);
                Btn preset = new Btn(c).label(pLabel, Ui.text(Ui.BOLD, 14)).radius(12);
                preset.colors(th.fill, th.fillActive, th.ink);
                preset.setOnClickListener(v -> {
                    FuelPrefs.setPricePerLiter(c, pVal);
                    refresh();
                    Ui.dismissDialog(dialog, outer, null);
                });
                Ui.place(box, preset, margin + i * (presetW + presetGap), 148, presetW, 42);
            }

            Btn off = new Btn(c).label("Off", Ui.text(Ui.BOLD, 15.5f)).radius(14);
            off.colors(th.fill, th.fillActive, th.ink2);
            off.setOnClickListener(v -> {
                FuelPrefs.setPricePerLiter(c, 0f);
                refresh();
                Ui.dismissDialog(dialog, outer, null);
            });
            Ui.place(box, off, margin, 204, 88, 48);

            Btn cancel = new Btn(c).label("Cancel", Ui.text(Ui.BOLD, 15.5f)).radius(14);
            cancel.colors(th.fill, th.fillActive, th.ink);
            cancel.setOnClickListener(v -> Ui.dismissDialog(dialog, outer, null));
            Ui.place(box, cancel, margin + 98, 204, 124, 48);

            Btn save = new Btn(c).label("Save", Ui.text(Ui.BOLD, 15.5f)).radius(14);
            save.colors(th.accent, Theme.over(0x33000000, th.accent), 0xFFFFFFFF);
            save.setOnClickListener(v -> commitInput.run());
            Ui.place(box, save, margin + 232, 204, innerW - 232, 48);

            dialog.setOnDismissListener(d -> {
                InputMethodManager imm = c.getSystemService(InputMethodManager.class);
                if (imm != null) imm.hideSoftInputFromWindow(edit.getWindowToken(), 0);
                if (priceDialog == dialog) priceDialog = null;
            });

            dialog.setContentView(outer);
            Window win = dialog.getWindow();
            if (win != null) {
                win.setBackgroundDrawableResource(android.R.color.transparent);
                win.setDimAmount(0.55f);
                win.setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            }
            Ui.showDialog(dialog, outer);
        }

        @Override protected void onDetachedFromWindow() {
            if (priceDialog != null) {
                priceDialog.dismiss();
                priceDialog = null;
            }
            super.onDetachedFromWindow();
        }

        @Override public void applyTheme(Theme theme) {
            t = theme;
            card.theme(t);
            eyebrow.setColor(t.ink3);
            label.setColor(t.ink);
            subLabel.setColor(t.ink);
            out.setColor(t.ink2);
            note.setColor(t.ink3);
            divider.setColor(t.hairline);
            fuelBar.applyTheme(t);
            currencyBar.applyTheme(t);
            minusBtn.applyTheme(t);
            priceBtn.applyTheme(t);
            plusBtn.applyTheme(t);
            offBtn.applyTheme(t);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            c.drawText("FUEL & TRIP COST", 19, 27, eyebrow);
            c.drawRect(19, 92, 313, 93, divider);
            c.drawText("Currency", 19, 92 + ROW_H / 2f + 6.5f, label);
            c.drawRect(19, 146, 313, 147, divider);
            c.drawText("Pump price", 19, 172, subLabel);
            c.drawText(fittedSummary, 313, 172, out);
            c.drawText(fittedNote, 19, FUEL_H - 16, note);
        }
    }

    private final class StalkCard extends FrameLayout implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(22);
        private final TextPaint eyebrow = Ui.text(Ui.BOLD, 12.5f, .06f), note = Ui.text(Ui.REGULAR, 13.5f);
        private final StalkRow[] rows = new StalkRow[StalkKeys.LABELS.length];
        private final Btn reset;

        StalkCard(Context c) {
            super(c);
            setWillNotDraw(false);
            setClipChildren(false);
            for (int i = 0; i < rows.length; i++) {
                final int slot = i;
                rows[i] = Ui.place(this, new StalkRow(c, i, i > 0, () -> pick(slot)), 0, 38 + i * ROW_H, 332, ROW_H);
            }
            reset = Ui.place(this, new Btn(c).label("Reset defaults", Ui.text(Ui.BOLD, 15)).radius(13),
                    332 - 19 - 150, 38 + rows.length * ROW_H + 6, 150, 44);
            reset.setContentDescription("Reset steering stalk defaults");
            reset.setOnClickListener(v -> {
                StalkKeys.resetAll(getContext());
                refresh();
            });
            applyTheme(Theme.DAY);
        }

        private void pick(int slot) {
            StalkPickerUi.showActionPicker(getContext(), theme, slot, apps, this::refresh);
        }

        void refresh() {
            for (StalkRow row : rows) row.refresh();
        }

        @Override public void applyTheme(Theme t) {
            card.theme(t);
            eyebrow.setColor(t.ink3);
            note.setColor(t.ink3);
            reset.colors(t.fill, t.fillActive, t.ink2);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            c.drawText("STALK & RIGHT KNOB", 19, 27, eyebrow);
            c.drawText(StalkKeys.takenOver(getContext()) ? "Car default is what the buttons did before."
                    : "The car still does its own thing as well.", 19, STALK_H - 17, note);
        }
    }

    /** One stalk button: its name, what it does now (blue once changed) and a chevron. A tap opens the picker. */
    private static final class StalkRow extends View implements Theme.Themed {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint label = Ui.text(Ui.MEDIUM, 18), value = Ui.text(Ui.MEDIUM, 15.5f);
        private final android.animation.ValueAnimator change = android.animation.ValueAnimator.ofFloat(0f, 1f);
        private final Drawable chevron;
        private final int slot;
        private final boolean divider;
        private String action, was, fittedAction, fittedWas; // cached labels (zero onDraw allocation)
        private final float valueRoom;
        private boolean custom;
        private float t = 1f; // the new choice slides up as the old one goes
        private int hairline, accent, quiet;

        StalkRow(Context c, int slot, boolean divider, Runnable open) {
            super(c);
            this.slot = slot;
            this.divider = divider;
            value.setTextAlign(Paint.Align.RIGHT);
            chevron = c.getDrawable(R.drawable.ic_chevron).mutate();
            valueRoom = 291f - 19f - label.measureText(StalkKeys.LABELS[slot]) - 10f;
            action = was = StalkKeys.displayLabel(c, slot);
            fittedAction = fittedWas = Ui.fit(action, value, valueRoom);
            custom = !"default".equals(StalkKeys.actionId(c, slot));
            change.setDuration(300);
            change.setInterpolator(Ui.OUT);
            change.addUpdateListener(a -> {
                t = (float) a.getAnimatedValue();
                invalidate();
            });
            Ui.press(this);
            setClickable(true);
            setContentDescription(StalkKeys.LABELS[slot]);
            setOnClickListener(v -> open.run());
        }

        /** Reads the choice again, and slides the new name in if it has changed. */
        void refresh() {
            String next = StalkKeys.displayLabel(getContext(), slot);
            custom = !"default".equals(StalkKeys.actionId(getContext(), slot));
            if (!next.equals(action)) {
                was = action;
                fittedWas = fittedAction;
                action = next;
                fittedAction = Ui.fit(action, value, valueRoom);
                change.cancel();
                change.start();
            }
            invalidate();
        }

        @Override protected void onDetachedFromWindow() {
            change.cancel();
            t = 1f;
            super.onDetachedFromWindow();
        }

        @Override public void applyTheme(Theme th) {
            label.setColor(th.ink);
            accent = th.accent;
            quiet = th.ink2;
            hairline = th.hairline;
            chevron.setTint(th.ink3);
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            if (divider) {
                paint.setColor(hairline);
                c.drawRect(19, 0, 313, 1, paint);
            }
            float base = ROW_H / 2f + 6.5f;
            c.drawText(StalkKeys.LABELS[slot], 19, base, label);
            chevron.setBounds(297, (ROW_H - 16) / 2, 313, (ROW_H + 16) / 2);
            chevron.draw(c);
            float right = 291;
            value.setColor(custom ? accent : quiet);
            int a = value.getAlpha();
            if (t < 1f) {
                value.setAlpha(Math.round(a * (1f - Math.min(1f, t * 2.5f))));
                c.drawText(fittedWas, right, base - 14 * t, value);
            }
            value.setAlpha(Math.round(a * (t >= 1f ? 1f : Math.max(0f, (t - .1f) / .9f))));
            c.drawText(fittedAction, right, base + 14 * (1f - t), value);
            value.setAlpha(a);
        }
    }

    private static final class SysRow extends View implements Theme.Themed {
        private static final float ICON_TOP = (ROW_H - 38) / 2f;
        private final Bitmap icon;
        private final RectF iconRect = new RectF(19f, ICON_TOP, 19f + 38f, ICON_TOP + 38f);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        // The icon has a paint of its own: the divider's colour is 7% opaque, and drew the icon at 7%
        private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final TextPaint label = Ui.text(Ui.MEDIUM, 18);
        private final Drawable chevron;
        private final String text;
        private final boolean divider;
        private int hairline;

        SysRow(Context c, AppCatalog.App app, boolean divider) {
            super(c);
            this.divider = divider;
            // Draw the pre-rounded 76x76 catalog bitmap directly via GPU-filtered RectF (zero main-thread scaling)
            icon = app.icon;
            text = Ui.fit(app.label, label, 332 - 73 - 19 - 20 - 12);
            chevron = c.getDrawable(R.drawable.ic_chevron).mutate();
            Ui.press(this);
            setClickable(true);
        }

        @Override public void applyTheme(Theme t) {
            label.setColor(t.ink);
            hairline = t.hairline;
            chevron.setTint(t.ink3);
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            if (divider) {
                paint.setColor(hairline);
                c.drawRect(19, 0, 313, 1, paint);
            }
            if (icon != null && !icon.isRecycled()) {
                c.drawBitmap(icon, null, iconRect, iconPaint);
            }
            c.drawText(text, 73, ROW_H / 2f + 6.5f, label);
            chevron.setBounds(293, (ROW_H - 20) / 2, 313, (ROW_H + 20) / 2);
            chevron.draw(c);
        }
    }
}
