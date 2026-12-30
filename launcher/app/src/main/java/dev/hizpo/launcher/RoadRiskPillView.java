package dev.hizpo.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.text.TextPaint;
import android.view.View;

/**
 * Sleek translucent road-hazard pill (40 px tall, right-aligned at {@link ThermalPillView#RIGHT_X})
 * plus an expandable {@link DetailCard} popover. Matches {@link ThermalPillView} and
 * {@link CarBridgeOverlayView.PillView} with zero per-frame allocations and WCAG AA Day/Night contrast.
 */
final class RoadRiskPillView extends View implements Theme.Themed {
    static final int HEIGHT = 40;
    static final int RIGHT_X = ThermalPillView.RIGHT_X;
    static final int MIN_WIDTH = 156;
    static final int MAX_WIDTH = 280;

    private final CardDrawable card = new CardDrawable(20f);
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF pressRect = new RectF();
    private final RectF scoreRect = new RectF();
    private final TextPaint scorePaint = Ui.text(Ui.BOLD, 11.5f);
    private final TextPaint titlePaint = Ui.text(Ui.MEDIUM, 13.5f);
    private final Drawable iceIcon, wildlifeIcon, incidentIcon, weatherIcon;

    private Theme theme = Theme.DAY;
    private RoadRiskState shownState = RoadRiskState.INACTIVE;
    private String scoreText = "";
    private String fittedTitle = "";
    private float scoreW;
    private float scoreBoxW;
    private float scoreBaselineY;
    private float titleBaselineY;
    private int desiredW = MIN_WIDTH;
    private int badgeFill, fgColor, titleColor, pressOverlay;
    private Drawable activeIcon;

    RoadRiskPillView(Context c) {
        super(c);
        scorePaint.setFontFeatureSettings("tnum");
        iceIcon = c.getDrawable(R.drawable.ic_risk_ice).mutate();
        wildlifeIcon = c.getDrawable(R.drawable.ic_risk_wildlife).mutate();
        incidentIcon = c.getDrawable(R.drawable.ic_risk_incident).mutate();
        weatherIcon = c.getDrawable(R.drawable.ic_risk_weather).mutate();
        activeIcon = weatherIcon;

        Paint.FontMetrics sfm = scorePaint.getFontMetrics();
        scoreBaselineY = HEIGHT * 0.5f - (sfm.ascent + sfm.descent) * 0.5f;
        Paint.FontMetrics tfm = titlePaint.getFontMetrics();
        titleBaselineY = HEIGHT * 0.5f - (tfm.ascent + tfm.descent) * 0.5f;

        Ui.press(this);
        setClickable(true);
        setVisibility(GONE);
        applyTheme(Theme.DAY);
    }

    @Override public boolean hasOverlappingRendering() {
        return false;
    }

    static int accentFor(Theme t, RoadRiskState s) {
        if (isDangerTone(s)) return t.red;
        if (s != null && s.hazard == RoadRiskState.HazardKind.ICE && !s.iceConfirmed) return t.blue;
        return t.amber;
    }

    static int inkFor(Theme t, RoadRiskState s) {
        if (isDangerTone(s)) return t.redInk;
        if (s != null && s.hazard == RoadRiskState.HazardKind.ICE && !s.iceConfirmed) return t.blueInk;
        return t.amberInk;
    }

    private static boolean isDangerTone(RoadRiskState s) {
        if (s == null) return false;
        return s.severity == RoadRiskState.Severity.DANGER
                || s.hazard == RoadRiskState.HazardKind.INCIDENT
                || s.iceConfirmed;
    }

    boolean update(RoadRiskState state) {
        RoadRiskState next = state != null ? state : RoadRiskState.INACTIVE;
        if (next.equals(shownState) && !scoreText.isEmpty()) return false;
        shownState = next;
        scoreText = next.score + "/10";
        scoreW = scorePaint.measureText(scoreText);
        scoreBoxW = scoreW + 12f;
        float textStartX = 38f + scoreBoxW + 7f;
        float maxTextW = Math.max(40f, MAX_WIDTH - textStartX - 14f);
        String rawTitle = next.headline.isEmpty() ? "Road hazard" : next.headline;
        fittedTitle = Ui.fit(rawTitle, titlePaint, maxTextW);
        float titleW = titlePaint.measureText(fittedTitle);
        desiredW = Math.max(MIN_WIDTH, Math.min(MAX_WIDTH, Math.round(textStartX + titleW + 14f)));
        activeIcon = iconFor(next.hazard);
        setContentDescription("Road hazard " + scoreText + ": " + rawTitle);
        applyColors();
        invalidate();
        return true;
    }

    int desiredWidth() {
        return desiredW;
    }

    private Drawable iconFor(RoadRiskState.HazardKind kind) {
        if (kind == RoadRiskState.HazardKind.ICE) return iceIcon;
        if (kind == RoadRiskState.HazardKind.WILDLIFE) return wildlifeIcon;
        if (kind == RoadRiskState.HazardKind.INCIDENT) return incidentIcon;
        return weatherIcon;
    }

    @Override public void applyTheme(Theme t) {
        theme = t;
        applyColors();
        invalidate();
    }

    private void applyColors() {
        Theme t = theme;
        float n = t.nightAmount;
        int accent = accentFor(t, shownState);
        fgColor = inkFor(t, shownState);
        titleColor = t.ink;
        int tintedSurface = Theme.over(Theme.alpha(accent, Theme.lerp(0.14f, 0.22f, n)), t.surface);
        int fill = Theme.alpha(tintedSurface, Theme.lerp(0.93f, 0.90f, n));
        int border = Theme.alpha(accent, Theme.lerp(0.54f, 0.72f, n));
        badgeFill = Theme.alpha(accent, Theme.lerp(0.15f, 0.22f, n));
        pressOverlay = Theme.alpha(accent, Theme.lerp(0.12f, 0.18f, n));

        card.theme(t).fill(fill).border(border);
        scorePaint.setColor(fgColor);
        titlePaint.setColor(titleColor);
        iceIcon.setTint(fgColor);
        wildlifeIcon.setTint(fgColor);
        incidentIcon.setTint(fgColor);
        weatherIcon.setTint(fgColor);
    }

    @Override public void setPressed(boolean pressed) {
        boolean was = isPressed();
        super.setPressed(pressed);
        if (was != pressed) invalidate();
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        card.setBounds(0, 0, w, h);
        pressRect.set(0f, 0f, w, h);
    }

    @Override protected void onDraw(Canvas c) {
        card.draw(c);
        if (isPressed()) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(pressOverlay);
            c.drawRoundRect(pressRect, 20f, 20f, paint);
        }
        // Circular icon badge
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(badgeFill);
        c.drawCircle(20f, 20f, 13f, paint);
        activeIcon.setBounds(11, 11, 29, 29);
        activeIcon.draw(c);

        // Score chip
        float chipL = 38f;
        float chipR = chipL + scoreBoxW;
        scoreRect.set(chipL, 10f, chipR, 30f);
        paint.setColor(badgeFill);
        c.drawRoundRect(scoreRect, 10f, 10f, paint);
        c.drawText(scoreText, chipL + 6f, scoreBaselineY, scorePaint);

        // Concise fitted headline
        if (!fittedTitle.isEmpty()) {
            c.drawText(fittedTitle, chipR + 7f, titleBaselineY, titlePaint);
        }
    }

    /** Expandable popover card anchored directly below {@link RoadRiskPillView}. */
    static final class DetailCard extends View implements Theme.Themed {
        static final int WIDTH = 296;
        static final int RIGHT_X = ThermalPillView.RIGHT_X;
        static final long AUTO_DISMISS_MS = 8_000L;
        private static final int MAX_LINES = 4;
        private static final int HEADER_H = 50;
        private static final int LINE_H = 20;
        private static final int FOOTER_H = 28;

        private final CardDrawable card = new CardDrawable(18f);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF pressRect = new RectF();
        private final RectF scoreRect = new RectF();
        private final TextPaint scorePaint = Ui.text(Ui.BOLD, 12f);
        private final TextPaint titlePaint = Ui.text(Ui.BOLD, 14.5f);
        private final TextPaint detailPaint = Ui.text(Ui.REGULAR, 13f);
        private final TextPaint hintPaint = Ui.text(Ui.REGULAR, 11.5f);
        private final Drawable iceIcon, wildlifeIcon, incidentIcon, weatherIcon;

        private final String[] lines = new String[MAX_LINES];
        private int lineCount;

        private Theme theme = Theme.DAY;
        private RoadRiskState shownState = RoadRiskState.INACTIVE;
        private String scoreText = "";
        private String fittedTitle = "";
        private float scoreW, scoreBoxW;
        private float headerBaselineY;
        private int desiredH = HEADER_H + LINE_H + FOOTER_H + 8;
        private int badgeFill, fgColor, dividerColor, pressOverlay;
        private Drawable activeIcon;
        private Runnable onDismiss;

        private final Runnable autoDismissTask = () -> {
            if (onDismiss != null) onDismiss.run();
        };

        DetailCard(Context c) {
            super(c);
            scorePaint.setFontFeatureSettings("tnum");
            iceIcon = c.getDrawable(R.drawable.ic_risk_ice).mutate();
            wildlifeIcon = c.getDrawable(R.drawable.ic_risk_wildlife).mutate();
            incidentIcon = c.getDrawable(R.drawable.ic_risk_incident).mutate();
            weatherIcon = c.getDrawable(R.drawable.ic_risk_weather).mutate();
            activeIcon = weatherIcon;

            Paint.FontMetrics tfm = titlePaint.getFontMetrics();
            headerBaselineY = 26f - (tfm.ascent + tfm.descent) * 0.5f;

            Ui.press(this);
            setClickable(true);
            setVisibility(GONE);
            setOnClickListener(v -> {
                removeCallbacks(autoDismissTask);
                if (onDismiss != null) onDismiss.run();
            });
            applyTheme(Theme.DAY);
        }

        @Override public boolean hasOverlappingRendering() {
            return false;
        }

        void setOnDismissListener(Runnable listener) {
            this.onDismiss = listener;
        }

        void resetAutoDismissTimer() {
            removeCallbacks(autoDismissTask);
            postDelayed(autoDismissTask, AUTO_DISMISS_MS);
        }

        void cancelAutoDismissTimer() {
            removeCallbacks(autoDismissTask);
        }

        void update(RoadRiskState state) {
            RoadRiskState next = state != null ? state : RoadRiskState.INACTIVE;
            shownState = next;
            scoreText = next.score + "/10";
            scoreW = scorePaint.measureText(scoreText);
            scoreBoxW = scoreW + 12f;
            float titleStartX = 46f + scoreBoxW + 8f;
            String rawTitle = next.headline.isEmpty() ? "Road hazard" : next.headline;
            fittedTitle = Ui.fit(rawTitle, titlePaint, WIDTH - titleStartX - 16f);

            lineCount = 0;
            if (!next.detail.isEmpty()) {
                String[] raw = next.detail.split("\\n");
                for (String s : raw) {
                    if (lineCount >= MAX_LINES) break;
                    String trimmed = s.trim();
                    if (!trimmed.isEmpty()) {
                        lines[lineCount++] = Ui.fit(trimmed, detailPaint, WIDTH - 32f);
                    }
                }
            }
            if (lineCount == 0) {
                lines[lineCount++] = Ui.fit("Exercise caution ahead", detailPaint, WIDTH - 32f);
            }
            desiredH = HEADER_H + 10 + lineCount * LINE_H + FOOTER_H;
            activeIcon = iconFor(next.hazard);
            applyColors();
            invalidate();
        }

        int desiredHeight() {
            return desiredH;
        }

        private Drawable iconFor(RoadRiskState.HazardKind kind) {
            if (kind == RoadRiskState.HazardKind.ICE) return iceIcon;
            if (kind == RoadRiskState.HazardKind.WILDLIFE) return wildlifeIcon;
            if (kind == RoadRiskState.HazardKind.INCIDENT) return incidentIcon;
            return weatherIcon;
        }

        @Override public void applyTheme(Theme t) {
            theme = t;
            applyColors();
            invalidate();
        }

        private void applyColors() {
            Theme t = theme;
            float n = t.nightAmount;
            int accent = accentFor(t, shownState);
            fgColor = inkFor(t, shownState);
            int tintedSurface = Theme.over(Theme.alpha(accent, Theme.lerp(0.10f, 0.16f, n)), t.surface);
            int fill = Theme.alpha(tintedSurface, Theme.lerp(0.96f, 0.94f, n));
            int border = Theme.alpha(accent, Theme.lerp(0.45f, 0.65f, n));
            badgeFill = Theme.alpha(accent, Theme.lerp(0.15f, 0.22f, n));
            dividerColor = t.hairline;
            pressOverlay = Theme.alpha(accent, Theme.lerp(0.10f, 0.16f, n));

            card.theme(t).fill(fill).border(border);
            scorePaint.setColor(fgColor);
            titlePaint.setColor(t.ink);
            detailPaint.setColor(t.ink2);
            hintPaint.setColor(t.ink3);
            iceIcon.setTint(fgColor);
            wildlifeIcon.setTint(fgColor);
            incidentIcon.setTint(fgColor);
            weatherIcon.setTint(fgColor);
        }

        @Override public void setPressed(boolean pressed) {
            boolean was = isPressed();
            super.setPressed(pressed);
            if (was != pressed) invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
            pressRect.set(0f, 0f, w, h);
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(autoDismissTask);
            super.onDetachedFromWindow();
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            if (isPressed()) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(pressOverlay);
                c.drawRoundRect(pressRect, 18f, 18f, paint);
            }
            // Header icon
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(badgeFill);
            c.drawCircle(27f, 26f, 13f, paint);
            activeIcon.setBounds(18, 17, 36, 35);
            activeIcon.draw(c);

            // Header score chip
            float chipL = 46f;
            float chipR = chipL + scoreBoxW;
            scoreRect.set(chipL, 16f, chipR, 36f);
            paint.setColor(badgeFill);
            c.drawRoundRect(scoreRect, 10f, 10f, paint);
            c.drawText(scoreText, chipL + 6f, headerBaselineY, scorePaint);

            // Header title
            if (!fittedTitle.isEmpty()) {
                c.drawText(fittedTitle, chipR + 8f, headerBaselineY, titlePaint);
            }

            // Hairline divider
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(dividerColor);
            c.drawRect(16f, HEADER_H, WIDTH - 16f, HEADER_H + 1f, paint);

            // Detail lines
            float y = HEADER_H + 22f;
            for (int i = 0; i < lineCount; i++) {
                c.drawText(lines[i], 16f, y, detailPaint);
                y += LINE_H;
            }

            // Subtle dismiss hint
            c.drawText("Tap to dismiss", 16f, getHeight() - 11f, hintPaint);
        }
    }
}
