package dev.hizpo.launcher;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.os.Looper;
import android.text.TextPaint;
import android.view.View;
import android.widget.FrameLayout;

import java.util.function.Consumer;

/** The 88 px column on the left: clock, temperature, Wi-Fi, ADB dot, the main views and settings/apps. */
final class RailView extends FrameLayout implements Theme.Themed {
    // 72 px wide and 56-68 tall: a thumb's width on this 6 inch screen. Up to 5 center tabs + AUX sit
    // above SEPARATOR (444), followed by Settings (456) and Apps (524).
    private static final int CENTER_TOP_4 = 92, CENTER_STEP_4 = 74, CENTER_H_4 = 68;
    private static final int CENTER_TOP_5 = 82, CENTER_STEP_5 = 61, CENTER_H_5 = 56;
    static final int SEPARATOR = 444;
    static final int AUX_HEIGHT = 48;
    private static final int CENTER_COUNT = 5;
    private static final int IDX_AA = 1, IDX_RADIO = 2, IDX_MUSIC = 3, IDX_VIDEO = 4;
    private static final int[] TOPS = {82, 143, 204, 265, 326, 456, 524};
    private static final int[] HEIGHTS = {56, 56, 56, 56, 56, 62, 62};
    private static final int[] ICONS = {
            R.drawable.ic_car, R.drawable.ic_aa, R.drawable.ic_radio, R.drawable.ic_music, R.drawable.ic_video,
            R.drawable.ic_sliders, R.drawable.ic_apps
    };
    private static final Screen[] SCREENS = {
            Screen.HOME, Screen.AA, Screen.RADIO, Screen.MUSIC, Screen.VIDEO,
            Screen.SETTINGS, Screen.APPS
    };

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Status status;
    private final Btn[] buttons = new Btn[SCREENS.length];
    private final int[] centerMetrics = new int[3];
    private Theme theme = Theme.DAY;
    private Screen active = Screen.HOME;
    private boolean aaLinked, aaConnecting;
    private int auxTop = CENTER_TOP_5 + CENTER_COUNT * CENTER_STEP_5;

    RailView(Context c, Consumer<Screen> onPick) {
        super(c);
        setWillNotDraw(false);
        status = Ui.place(this, new Status(c), 0, 0, 88, 76);
        for (int i = 0; i < SCREENS.length; i++) {
            boolean util = i >= CENTER_COUNT;
            Btn b = new Btn(c).icon(ICONS[i], util ? 30 : 34).radius(18);
            final Screen s = SCREENS[i];
            b.setOnClickListener(v -> onPick.accept(s));
            b.setContentDescription(s.name());
            buttons[i] = Ui.place(this, b, 8, TOPS[i], 72, HEIGHTS[i]);
        }
        applyTheme(theme);
    }

    /** Computes {top, step, height} for the visible center tabs so AUX stays safely above SEPARATOR. */
    static void computeCenterLayout(int visibleCount, int[] outTopStepHeight) {
        if (visibleCount >= CENTER_COUNT) {
            outTopStepHeight[0] = CENTER_TOP_5;
            outTopStepHeight[1] = CENTER_STEP_5;
            outTopStepHeight[2] = CENTER_H_5;
        } else {
            outTopStepHeight[0] = CENTER_TOP_4;
            outTopStepHeight[1] = CENTER_STEP_4;
            outTopStepHeight[2] = CENTER_H_4;
        }
    }

    void setActive(Screen s) {
        if (active == s) return;
        active = s;
        restyle();
    }

    /** Shows or hides the optional center tabs and compacts their Y positions without blank gaps. */
    void setVisibleTabs(boolean radio, boolean music, boolean video) {
        setVisibleTabs(true, radio, music, video);
    }

    /** Shows or hides the optional center tabs (AA, radio, music, video) and compacts their Y positions. */
    void setVisibleTabs(boolean aa, boolean radio, boolean music, boolean video) {
        boolean[] show = {true, aa, radio, music, video};
        int visibleCount = 0;
        for (boolean s : show) if (s) visibleCount++;
        computeCenterLayout(visibleCount, centerMetrics);
        int top = centerMetrics[0], step = centerMetrics[1], h = centerMetrics[2];
        int slot = 0;
        for (int i = 0; i < CENTER_COUNT; i++) {
            Btn b = buttons[i];
            if (show[i]) {
                b.setVisibility(VISIBLE);
                Ui.move(b, 8, top + slot * step, 72, h);
                slot++;
            } else {
                b.setVisibility(GONE);
            }
        }
        auxTop = top + slot * step;
    }

    /** Y coordinate directly below the last visible center tab where the AUX button sits. */
    int nextAuxY() {
        return auxTop;
    }

    /** Which views have something playing: the little blue dot. */
    void setPlaying(boolean radio, boolean music, boolean video) {
        buttons[IDX_RADIO].setBadge(radio);
        buttons[IDX_MUSIC].setBadge(music);
        buttons[IDX_VIDEO].setBadge(video);
    }

    /** Android Auto connection indicator dot on the AA rail tab (green linked, amber connecting). */
    void setAaStatus(boolean linked, boolean connecting) {
        if (aaLinked == linked && aaConnecting == connecting) return;
        aaLinked = linked;
        aaConnecting = connecting;
        buttons[IDX_AA].badgeColor(linked ? theme.green : (connecting ? theme.amber : theme.accent));
        buttons[IDX_AA].setBadge(linked || connecting);
        buttons[IDX_AA].invalidate();
    }

    void setClock(String s) { status.setClock(s); }
    void setTemp(int t) { status.setTemp(t); }
    void setWifi(int level) { status.setWifi(level); }
    void setAdb(boolean on) { status.setAdb(on); }

    @Override public void applyTheme(Theme t) {
        theme = t;
        restyle();
        status.theme(t);
        invalidate();
    }

    private void restyle() {
        for (int i = 0; i < SCREENS.length; i++) {
            boolean on = SCREENS[i] == active;
            int badgeCol = i == IDX_AA
                    ? (aaLinked ? theme.green : (aaConnecting ? theme.amber : theme.accent))
                    : theme.accent;
            buttons[i].colors(on ? theme.accentSoft : 0, on ? theme.accentSoft : theme.fill, on ? theme.accent : theme.ink2)
                    .badgeColor(badgeCol);
        }
    }

    @Override protected void onDraw(Canvas c) {
        paint.setColor(theme.rail);
        c.drawRect(0, 0, 87, getHeight(), paint);
        paint.setColor(theme.hairline);
        c.drawRect(87, 0, 88, getHeight(), paint);
        // The separator above settings and apps
        c.drawRect(24, SEPARATOR, 64, SEPARATOR + 1, paint);
    }

    /** Clock, temperature and the symbols beside it. */
    private static final class Status extends View {
        private final TextPaint clock = Ui.text(Ui.BOLD, 22, -.02f), temp = Ui.text(Ui.MEDIUM, 14);
        private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Drawable[] wifis = new Drawable[4];
        private final SharedPreferences prefs;
        private final SharedPreferences.OnSharedPreferenceChangeListener prefListener = (sp, key) -> {
            if (key == null || Units.KEY_IMPERIAL.equals(key)) {
                if (Looper.myLooper() == Looper.getMainLooper()) refreshUnits();
                else post(this::refreshUnits);
            }
        };
        private String time = "--:--", tempText = "--\u00b0C";
        private float tempW, tempBase, wifiAmt, dotAmt;
        private int wifi, shownWifi = 4, rawTempC = HomeState.NONE;
        private boolean adb, imperial;
        private ValueAnimator wifiAnim, dotAnim;
        private int amber, ink2;

        Status(Context c) {
            super(c);
            Context app = c.getApplicationContext();
            prefs = (app != null ? app : c).getSharedPreferences(Units.PREFS_NAME, Context.MODE_PRIVATE);
            imperial = Units.isImperial(c);
            clock.setTextAlign(Paint.Align.CENTER);
            int[] res = {R.drawable.ic_wifi_1, R.drawable.ic_wifi_2, R.drawable.ic_wifi_3, R.drawable.ic_wifi_4};
            for (int i = 0; i < 4; i++) wifis[i] = c.getDrawable(res[i]).mutate();
            Paint.FontMetrics fm = temp.getFontMetrics();
            tempBase = 50f - (fm.ascent + fm.descent) / 2f;
            tempText = "--" + Units.tempUnit(imperial);
            tempW = temp.measureText(tempText);
        }

        void theme(Theme t) {
            clock.setColor(t.ink);
            temp.setColor(t.ink2);
            amber = t.amber;
            ink2 = t.ink2;
            for (Drawable d : wifis) d.setTint(t.ink2);
            invalidate();
        }

        void setClock(String s) {
            if (s.equals(time)) return;
            time = s;
            invalidate();
        }

        void setTemp(int t) {
            rawTempC = t;
            updateTempText();
        }

        private void refreshUnits() {
            Units.load(getContext());
            boolean imp = Units.isImperial();
            if (imp == imperial) return;
            imperial = imp;
            updateTempText();
        }

        private void updateTempText() {
            String s = rawTempC == HomeState.NONE
                    ? "--" + Units.tempUnit(imperial)
                    : Units.tempC(rawTempC, imperial) + Units.tempUnit(imperial);
            if (s.equals(tempText)) return;
            tempText = s;
            tempW = temp.measureText(s);
            invalidate();
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            prefs.registerOnSharedPreferenceChangeListener(prefListener);
            refreshUnits();
        }

        @Override protected void onDetachedFromWindow() {
            prefs.unregisterOnSharedPreferenceChangeListener(prefListener);
            super.onDetachedFromWindow();
        }

        void setWifi(int level) {
            if (level == wifi) return;
            wifi = level;
            if (level > 0) shownWifi = level;
            wifiAnim = glide(wifiAnim, wifiAmt, level > 0 ? 1f : 0f, v -> wifiAmt = v, 280);
        }

        void setAdb(boolean on) {
            if (on == adb) return;
            adb = on;
            dotAnim = glide(dotAnim, dotAmt, on ? 1f : 0f, v -> dotAmt = v, 250);
        }

        private interface Setter { void set(float v); }

        private ValueAnimator glide(ValueAnimator old, float from, float to, Setter s, long ms) {
            if (old != null) old.cancel();
            if (!isShown()) {
                s.set(to);
                invalidate();
                return null;
            }
            ValueAnimator a = ValueAnimator.ofFloat(from, to).setDuration(ms);
            a.setInterpolator(Ui.OUT);
            a.addUpdateListener(x -> {
                s.set((float) x.getAnimatedValue());
                invalidate();
            });
            a.start();
            return a;
        }

        @Override protected void onDraw(Canvas c) {
            c.drawText(time, 43.5f, 33f, clock);
            float wifiW = 16f * wifiAmt, dotW = 5f * dotAmt;
            float total = tempW + (wifiW > 0 ? 5 + wifiW : 0) + (dotW > 0 ? 5 + dotW : 0);
            float x = 43.5f - total / 2f;
            c.drawText(tempText, x, tempBase, temp);
            x += tempW;
            if (wifiAmt > 0f) {
                x += 5;
                Drawable d = wifis[Math.max(1, Math.min(4, shownWifi)) - 1];
                d.setAlpha(Math.round(255 * wifiAmt));
                int ix = Math.round(x + .5f), iy = Math.round(50 - 7.5f);
                d.setBounds(ix, iy, ix + 15, iy + 15);
                d.draw(c);
                x += wifiW;
            }
            if (dotAmt > 0f) {
                x += 5;
                dot.setColor(amber);
                dot.setAlpha(Math.round(255 * dotAmt));
                c.drawCircle(x + 2.5f, 50f, 2.5f * dotAmt, dot);
            }
        }
    }
}
