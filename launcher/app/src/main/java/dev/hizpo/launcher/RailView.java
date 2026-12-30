package dev.hizpo.launcher;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.Looper;
import android.text.TextPaint;
import android.view.View;
import android.widget.FrameLayout;

import java.util.function.Consumer;

/** The 88 px column on the left: clock, temperature, Wi-Fi, ADB dot, the four views and settings/apps/power. */
final class RailView extends FrameLayout implements Theme.Themed {
    // 72 px wide in the 600 px rail: up to 4 center tabs + AUX sit cleanly above SEPARATOR (408),
    // followed by Settings (418), Apps (478), and Power (538..592).
    private static final int CENTER_TOP_4 = 80, CENTER_STEP_4 = 68, CENTER_H_4 = 62;
    private static final int CENTER_TOP_5 = 78, CENTER_STEP_5 = 55, CENTER_H_5 = 50;
    static final int SEPARATOR = 408;
    static final int AUX_HEIGHT = 46;
    static final int POWER_TOP = 538, POWER_HEIGHT = 54;
    private static final int CENTER_COUNT = 4;
    private static final int IDX_RADIO = 1, IDX_MUSIC = 2, IDX_VIDEO = 3;
    private static final int[] TOPS = {80, 148, 216, 284, 418, 478};
    private static final int[] HEIGHTS = {62, 62, 62, 62, 54, 54};
    private static final int[] ICONS = {
            R.drawable.ic_car, R.drawable.ic_radio, R.drawable.ic_music, R.drawable.ic_video,
            R.drawable.ic_sliders, R.drawable.ic_apps
    };
    private static final Screen[] SCREENS = {
            Screen.HOME, Screen.RADIO, Screen.MUSIC, Screen.VIDEO,
            Screen.SETTINGS, Screen.APPS
    };

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF pillRect = new RectF();
    private final Status status;
    private final Btn[] buttons = new Btn[SCREENS.length];
    private final Btn powerBtn;
    private final int[] btnTops = new int[SCREENS.length];
    private final int[] btnHeights = new int[SCREENS.length];
    private final float[] selectWeight = new float[SCREENS.length];
    private final float[] weightFrom = new float[SCREENS.length];
    private final float[] weightTo = new float[SCREENS.length];
    private final int[] centerMetrics = new int[3];
    private Theme theme = Theme.DAY;
    private Screen active = Screen.HOME;
    private int auxTop = CENTER_TOP_4 + CENTER_COUNT * CENTER_STEP_4;
    private float pillTop = TOPS[0], pillH = HEIGHTS[0], pillAlpha = 1f;
    private float pillTopFrom, pillTopTo, pillHFrom, pillHTo, pillAlphaFrom, pillAlphaTo;
    private ValueAnimator tabAnim;

    RailView(Context c, Consumer<Screen> onPick) {
        this(c, onPick, null);
    }

    RailView(Context c, Consumer<Screen> onPick, Runnable onPower) {
        super(c);
        setWillNotDraw(false);
        status = Ui.place(this, new Status(c), 0, 0, 88, 76);
        for (int i = 0; i < SCREENS.length; i++) {
            boolean util = i >= CENTER_COUNT;
            Btn b = new Btn(c).icon(ICONS[i], util ? 28 : 34).radius(18);
            final Screen s = SCREENS[i];
            b.setOnClickListener(v -> onPick.accept(s));
            b.setContentDescription(s.name());
            btnTops[i] = TOPS[i];
            btnHeights[i] = HEIGHTS[i];
            selectWeight[i] = s == active ? 1f : 0f;
            buttons[i] = Ui.place(this, b, 8, TOPS[i], 72, HEIGHTS[i]);
        }
        Btn p = new Btn(c).icon(R.drawable.ic_power, 26).radius(18);
        p.setContentDescription("Restart head unit");
        p.setOnClickListener(v -> {
            if (onPower != null) onPower.run();
        });
        powerBtn = Ui.place(this, p, 8, POWER_TOP, 72, POWER_HEIGHT);
        applyTheme(theme);
    }

    /** Computes {top, step, height} for the visible center tabs so AUX stays safely above SEPARATOR. */
    static void computeCenterLayout(int visibleCount, int[] outTopStepHeight) {
        if (visibleCount > CENTER_COUNT) {
            outTopStepHeight[0] = CENTER_TOP_5;
            outTopStepHeight[1] = CENTER_STEP_5;
            outTopStepHeight[2] = CENTER_H_5;
        } else {
            outTopStepHeight[0] = CENTER_TOP_4;
            outTopStepHeight[1] = CENTER_STEP_4;
            outTopStepHeight[2] = CENTER_H_4;
        }
    }

    private int indexOf(Screen s) {
        if (s == null) return -1;
        for (int i = 0; i < SCREENS.length; i++) {
            if (SCREENS[i] == s) return i;
        }
        return -1;
    }

    void setActive(Screen s) {
        if (active == s) return;
        active = s;
        transitionIndicator(isAttachedToWindow() && isShown());
    }

    /** Shows or hides the optional center tabs (radio, music, video) and compacts their Y positions smoothly. */
    void setVisibleTabs(boolean radio, boolean music, boolean video) {
        boolean[] show = {true, radio, music, video};
        int visibleCount = 0;
        for (boolean s : show) if (s) visibleCount++;
        computeCenterLayout(visibleCount, centerMetrics);
        int top = centerMetrics[0], step = centerMetrics[1], h = centerMetrics[2];
        int slot = 0;
        boolean animate = isAttachedToWindow() && isShown();
        for (int i = 0; i < CENTER_COUNT; i++) {
            int nextTop = top + slot * step;
            if (show[i]) {
                btnTops[i] = nextTop;
                btnHeights[i] = h;
                slot++;
            }
            placeTab(buttons[i], show[i], nextTop, h, animate);
        }
        auxTop = top + slot * step;
        transitionIndicator(animate);
    }

    // A fading-out button is still VISIBLE. Remember the target so a quick
    // re-enable cancels the exit even if its slot has not moved.
    static void placeTab(Btn button, boolean show, int top, int height, boolean animate) {
        boolean wasVisible = button.getTag() instanceof Boolean
                ? (Boolean) button.getTag() : button.getVisibility() == VISIBLE;
        button.setTag(show);
        if (!show) {
            if (!animate) Ui.hideNow(button);
            else if (wasVisible) Ui.popOut(button, Ui.DUR_FAST);
            return;
        }
        int oldTop = ((LayoutParams) button.getLayoutParams()).topMargin;
        Ui.move(button, 8, top, 72, height);
        if (!animate) {
            Ui.cancelAnim(button);
            button.setAlpha(1f);
            button.setScaleX(1f);
            button.setScaleY(1f);
            button.setTranslationY(0f);
            button.setVisibility(VISIBLE);
        } else if (!wasVisible || oldTop != top) {
            if (button.getVisibility() == VISIBLE) {
                button.setTranslationY(oldTop - top + button.getTranslationY());
            }
            Ui.popIn(button, Ui.DUR_MEDIUM);
        }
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

    void setClock(String s) { status.setClock(s); }
    void setTemp(int t) { status.setTemp(t); }
    void setWeather(WeatherState w) { status.setWeather(w); }
    void setWifi(int level) { status.setWifi(level); }
    void setAdb(boolean on) { status.setAdb(on); }
    void setFan(boolean show) { status.setFan(show); }

    @Override public void applyTheme(Theme t) {
        theme = t;
        for (int i = 0; i < SCREENS.length; i++) {
            buttons[i].badgeColor(t.accent);
        }
        applyButtonColors();
        powerBtn.colors(0, Theme.alpha(t.red, Theme.lerp(0.16f, 0.24f, t.nightAmount)), t.ink2);
        status.theme(t);
        invalidate();
    }

    private void transitionIndicator(boolean animate) {
        if (tabAnim != null) {
            tabAnim.cancel();
            tabAnim = null;
        }
        int idx = indexOf(active);
        boolean hasTarget = idx >= 0 && buttons[idx].getVisibility() == VISIBLE;
        pillTopFrom = pillTop;
        pillHFrom = pillH;
        pillAlphaFrom = pillAlpha;
        if (hasTarget) {
            if (pillAlpha <= 0.01f) {
                pillTopFrom = btnTops[idx];
                pillHFrom = btnHeights[idx];
            }
            pillTopTo = btnTops[idx];
            pillHTo = btnHeights[idx];
            pillAlphaTo = 1f;
        } else {
            pillTopTo = pillTop;
            pillHTo = pillH;
            pillAlphaTo = 0f;
        }
        for (int i = 0; i < SCREENS.length; i++) {
            weightFrom[i] = selectWeight[i];
            weightTo[i] = (hasTarget && i == idx) ? 1f : 0f;
        }
        if (!animate) {
            pillTop = pillTopTo;
            pillH = pillHTo;
            pillAlpha = pillAlphaTo;
            System.arraycopy(weightTo, 0, selectWeight, 0, SCREENS.length);
            applyButtonColors();
            invalidate();
            return;
        }
        ValueAnimator a = ValueAnimator.ofFloat(0f, 1f).setDuration(220L);
        a.setInterpolator(Ui.OUT);
        a.addUpdateListener(anim -> {
            float k = (float) anim.getAnimatedValue();
            pillTop = pillTopFrom + (pillTopTo - pillTopFrom) * k;
            pillH = pillHFrom + (pillHTo - pillHFrom) * k;
            pillAlpha = pillAlphaFrom + (pillAlphaTo - pillAlphaFrom) * k;
            for (int i = 0; i < SCREENS.length; i++) {
                if (weightFrom[i] != weightTo[i]) {
                    selectWeight[i] = weightFrom[i] + (weightTo[i] - weightFrom[i]) * k;
                    applyButtonColor(i);
                }
            }
            invalidate();
        });
        tabAnim = a;
        a.start();
    }

    private void applyButtonColor(int i) {
        float w = selectWeight[i];
        int fg = Ui.lerpColor(theme.ink2, theme.accent, w);
        int pressed = w > 0.5f ? theme.accentSoft : theme.fill;
        buttons[i].colors(0, pressed, fg);
    }

    private void applyButtonColors() {
        for (int i = 0; i < SCREENS.length; i++) {
            applyButtonColor(i);
        }
    }

    @Override protected void onDetachedFromWindow() {
        if (tabAnim != null) {
            tabAnim.cancel();
            tabAnim = null;
        }
        super.onDetachedFromWindow();
    }

    @Override protected void onDraw(Canvas c) {
        paint.setColor(theme.rail);
        c.drawRect(0, 0, 87, getHeight(), paint);
        paint.setColor(theme.hairline);
        c.drawRect(87, 0, 88, getHeight(), paint);
        // The separator above settings and apps
        c.drawRect(24, SEPARATOR, 64, SEPARATOR + 1, paint);
        // Smooth sliding active tab pill drawn behind the rail buttons
        if (pillAlpha > 0.005f) {
            paint.setColor(Theme.alpha(theme.accentSoft, pillAlpha));
            pillRect.set(8f, pillTop, 80f, pillTop + pillH);
            c.drawRoundRect(pillRect, 18f, 18f, paint);
        }
    }

    /** Clock, temperature and the symbols beside it. */
    private static final class Status extends View {
        private final TextPaint clock = Ui.text(Ui.BOLD, 22, -.02f), temp = Ui.text(Ui.MEDIUM, 14);
        private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Drawable[] wifis = new Drawable[4];
        private final Drawable[] weatherIcons = new Drawable[6];
        private final Drawable fanDrawable;
        private final SharedPreferences prefs;
        private final SharedPreferences.OnSharedPreferenceChangeListener prefListener = (sp, key) -> {
            if (key == null || Units.KEY_IMPERIAL.equals(key)) {
                if (Looper.myLooper() == Looper.getMainLooper()) refreshUnits();
                else post(this::refreshUnits);
            }
        };
        private String time = "--:--", tempText = "--\u00b0C";
        private float tempW, tempBase, wifiAmt, fanAmt, dotAmt, weatherAmt;
        private int wifi, shownWifi = 4, rawTempC = HomeState.NONE, shownWeatherIcon = 0;
        private WeatherState weather = WeatherState.INACTIVE;
        private boolean adb, imperial, showFan, weatherShown;
        private ValueAnimator wifiAnim, fanVisAnim, dotAnim, weatherAnim;
        private int amber;

        Status(Context c) {
            super(c);
            Context app = c.getApplicationContext();
            prefs = (app != null ? app : c).getSharedPreferences(Units.PREFS_NAME, Context.MODE_PRIVATE);
            imperial = Units.isImperial(c);
            clock.setTextAlign(Paint.Align.CENTER);
            int[] res = {R.drawable.ic_wifi_1, R.drawable.ic_wifi_2, R.drawable.ic_wifi_3, R.drawable.ic_wifi_4};
            for (int i = 0; i < 4; i++) wifis[i] = c.getDrawable(res[i]).mutate();
            int[] wRes = {
                    R.drawable.ic_weather_sun, R.drawable.ic_weather_cloud, R.drawable.ic_weather_rain,
                    R.drawable.ic_weather_snow, R.drawable.ic_weather_storm, R.drawable.ic_weather_fog
            };
            for (int i = 0; i < wRes.length; i++) weatherIcons[i] = c.getDrawable(wRes[i]).mutate();
            fanDrawable = c.getDrawable(R.drawable.ic_fan).mutate();
            Paint.FontMetrics fm = temp.getFontMetrics();
            tempBase = 50f - (fm.ascent + fm.descent) / 2f;
            tempText = "--" + Units.tempUnit(imperial);
            tempW = temp.measureText(tempText);
        }

        void theme(Theme t) {
            clock.setColor(t.ink);
            temp.setColor(t.ink2);
            amber = t.amber;
            for (Drawable d : wifis) d.setTint(t.ink2);
            for (Drawable d : weatherIcons) d.setTint(t.ink2);
            fanDrawable.setTint(t.ink2);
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

        void setWeather(WeatherState w) {
            WeatherState next = w != null ? w : WeatherState.INACTIVE;
            if (next.equals(weather)) return;
            weather = next;
            int iconIdx = weatherIconIndex(next);
            boolean show = next.active && iconIdx >= 0;
            if (show) shownWeatherIcon = iconIdx;
            updateTempText();
            if (show != weatherShown) {
                weatherShown = show;
                weatherAnim = glide(weatherAnim, weatherAmt, show ? 1f : 0f, v -> weatherAmt = v, 280);
            } else {
                invalidate();
            }
        }

        private static int weatherIconIndex(WeatherState w) {
            if (w == null || !w.active) return -1;
            switch (w.kind) {
                case CLEAR: return 0;
                case PARTLY_CLOUDY:
                case CLOUDY: return 1;
                case DRIZZLE:
                case RAIN:
                case HEAVY_RAIN: return 2;
                case SNOW:
                case HEAVY_SNOW: return 3;
                case STORM: return 4;
                case FOG: return 5;
                default: return -1;
            }
        }

        private void refreshUnits() {
            Units.load(getContext());
            boolean imp = Units.isImperial();
            if (imp == imperial) return;
            imperial = imp;
            updateTempText();
        }

        private void updateTempText() {
            String s;
            if (rawTempC != HomeState.NONE) {
                s = Units.tempC(rawTempC, imperial) + Units.tempUnit(imperial);
            } else if (weather != null && weather.hasTemp()) {
                s = Units.tempC(Math.round(weather.tempC), imperial) + Units.tempUnit(imperial);
            } else {
                s = "--" + Units.tempUnit(imperial);
            }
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
            if (wifiAnim != null) { wifiAnim.cancel(); wifiAnim = null; }
            if (fanVisAnim != null) { fanVisAnim.cancel(); fanVisAnim = null; }
            if (dotAnim != null) { dotAnim.cancel(); dotAnim = null; }
            if (weatherAnim != null) { weatherAnim.cancel(); weatherAnim = null; }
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

        void setFan(boolean show) {
            if (show == showFan) return;
            showFan = show;
            fanVisAnim = glide(fanVisAnim, fanAmt, show ? 1f : 0f, v -> fanAmt = v, 280);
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
            float wIconW = 14f * weatherAmt, wifiW = 15f * wifiAmt, fanW = 15f * fanAmt, dotW = 5f * dotAmt;
            int extras = (wIconW > 0 ? 1 : 0) + (wifiW > 0 ? 1 : 0) + (fanW > 0 ? 1 : 0) + (dotW > 0 ? 1 : 0);
            float gap = extras >= 3 ? 3f : 4.5f;
            float wGap = extras >= 3 ? 2f : 3f;
            float total = (wIconW > 0 ? wIconW + wGap : 0)
                    + tempW
                    + (wifiW > 0 ? gap + wifiW : 0)
                    + (fanW > 0 ? gap + fanW : 0)
                    + (dotW > 0 ? gap + dotW : 0);
            float x = Math.max(3f, 43.5f - total / 2f);
            if (weatherAmt > 0f) {
                Drawable wd = weatherIcons[Math.max(0, Math.min(weatherIcons.length - 1, shownWeatherIcon))];
                wd.setAlpha(Math.round(255 * weatherAmt));
                int ix = Math.round(x), iy = Math.round(50 - 7f);
                wd.setBounds(ix, iy, ix + 14, iy + 14);
                wd.draw(c);
                x += wIconW + wGap;
            }
            c.drawText(tempText, x, tempBase, temp);
            x += tempW;
            if (wifiAmt > 0f) {
                x += gap;
                Drawable d = wifis[Math.max(1, Math.min(4, shownWifi)) - 1];
                d.setAlpha(Math.round(255 * wifiAmt));
                int ix = Math.round(x), iy = Math.round(50 - 7.5f);
                d.setBounds(ix, iy, ix + 15, iy + 15);
                d.draw(c);
                x += wifiW;
            }
            if (fanAmt > 0f) {
                x += gap;
                int ix = Math.round(x), iy = Math.round(50 - 7.5f);
                fanDrawable.setAlpha(Math.round(255 * fanAmt));
                fanDrawable.setBounds(ix, iy, ix + 15, iy + 15);
                fanDrawable.draw(c);
                x += fanW;
            }
            if (dotAmt > 0f) {
                x += gap;
                dot.setColor(amber);
                dot.setAlpha(Math.round(255 * dotAmt));
                c.drawCircle(x + 2.5f, 50f, 2.5f * dotAmt, dot);
            }
        }
    }
}
