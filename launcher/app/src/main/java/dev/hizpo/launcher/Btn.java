package dev.hizpo.launcher;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.text.TextPaint;
import android.view.MotionEvent;
import android.view.View;

/**
 * Every button on the screen: a rounded fill, an icon, a label, a trailing icon, in a row. Colours
 * come from a skin that is applied again whenever the palette changes. Pressing shrinks it
 * (Ui.press) and shows its pressed fill; neither redraws anything but the button.
 */
class Btn extends View implements Theme.Themed {
    interface Skin { void apply(Btn b, Theme t); }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private Drawable icon, trailing;
    private int iconSize, trailSize;
    private String label;
    private TextPaint text;
    private float textW, baselineDy, gap = 8f, radius = -1f, strokeW;
    private int fill, fillPressed, fg, stroke;
    private Skin skin;
    private float badge; // 0..1, the little blue dot of a rail button
    private int badgeColor;
    private boolean badgeOn;
    private ValueAnimator badgeAnim;
    private CardDrawable card;

    Btn(Context c) {
        super(c);
        Ui.press(this);
        setClickable(true);
    }

    @Override public boolean hasOverlappingRendering() {
        return false;
    }

    Btn skin(Skin s) {
        skin = s;
        return this;
    }

    @Override public void applyTheme(Theme t) {
        if (skin != null) skin.apply(this, t);
        invalidate();
    }

    Btn icon(int res, int size) {
        icon = getContext().getDrawable(res).mutate();
        iconSize = size;
        tint();
        invalidate();
        return this;
    }

    Btn iconDrawable(int res) {
        Drawable next = getContext().getDrawable(res).mutate();
        icon = next;
        tint();
        invalidate();
        return this;
    }

    Btn trailing(int res, int size) {
        trailing = getContext().getDrawable(res).mutate();
        trailSize = size;
        tint();
        invalidate();
        return this;
    }

    Btn label(String s, TextPaint p) {
        text = p;
        return label(s);
    }

    Btn label(String s) {
        label = s;
        textW = s == null || text == null ? 0 : text.measureText(s);
        if (text != null) {
            Paint.FontMetrics fm = text.getFontMetrics();
            baselineDy = -(fm.ascent + fm.descent) / 2f;
        }
        invalidate();
        return this;
    }

    /** A card behind it: fill, hairline and shadow. */
    Btn card(CardDrawable d) {
        card = d;
        invalidate();
        return this;
    }

    CardDrawable card() {
        return card;
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        if (card != null) card.setBounds(0, 0, w, h);
    }

    Btn gap(float g) {
        gap = g;
        return this;
    }

    /** A negative radius is a pill. */
    Btn radius(float rad) {
        radius = rad;
        return this;
    }

    Btn colors(int fill, int pressed, int fg) {
        if (this.fill == fill && this.fillPressed == pressed && this.fg == fg) return this;
        this.fill = fill;
        this.fillPressed = pressed;
        this.fg = fg;
        if (text != null) text.setColor(fg);
        tint();
        invalidate();
        return this;
    }

    Btn stroke(int color, float width) {
        stroke = color;
        strokeW = width;
        invalidate();
        return this;
    }

    Btn badgeColor(int color) {
        badgeColor = color;
        return this;
    }

    void setBadge(boolean on) {
        if (badgeOn == on) return;
        badgeOn = on;
        if (badgeAnim != null) badgeAnim.cancel();
        if (!isShown()) {
            badge = on ? 1f : 0f;
            invalidate();
            return;
        }
        badgeAnim = ValueAnimator.ofFloat(badge, on ? 1f : 0f).setDuration(on ? 250 : 200);
        badgeAnim.setInterpolator(Ui.POP);
        badgeAnim.addUpdateListener(a -> {
            badge = (float) a.getAnimatedValue();
            invalidate(getWidth() - 24, 0, getWidth(), 24);
        });
        badgeAnim.start();
    }

    private void tint() {
        if (icon != null) icon.setTint(fg);
        if (trailing != null) trailing.setTint(fg);
    }

    @Override public void setPressed(boolean pressed) {
        boolean was = isPressed();
        super.setPressed(pressed);
        if (was != pressed && fillPressed != fill) invalidate();
    }

    @Override protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        int bg = isPressed() && fillPressed != 0 ? fillPressed : fill;
        float rad = radius < 0 ? Math.min(w, h) / 2f : radius;
        if (card != null) card.draw(c);
        if ((bg >>> 24) != 0) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(bg);
            r.set(0, 0, w, h);
            c.drawRoundRect(r, rad, rad, paint);
        }
        if (strokeW > 0 && (stroke >>> 24) != 0) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(strokeW);
            paint.setColor(stroke);
            r.set(strokeW / 2, strokeW / 2, w - strokeW / 2, h - strokeW / 2);
            c.drawRoundRect(r, rad - strokeW / 2, rad - strokeW / 2, paint);
        }
        boolean hasLabel = label != null && !label.isEmpty();
        float iw = icon != null ? iconSize : 0, tw = hasLabel ? textW : 0, rw = trailing != null ? trailSize : 0;
        float total = iw + (iw > 0 && hasLabel ? gap : 0) + tw + (rw > 0 ? gap : 0) + rw;
        float x = (w - total) / 2f;
        if (icon != null) {
            int ix = Math.round(x), iy = Math.round((h - iconSize) / 2f);
            icon.setBounds(ix, iy, ix + iconSize, iy + iconSize);
            icon.draw(c);
            x += iw + (hasLabel ? gap : 0);
        }
        if (hasLabel) {
            c.drawText(label, x, h / 2f + baselineDy, text);
            x += tw + gap;
        }
        if (trailing != null) {
            int ix = Math.round(x), iy = Math.round((h - trailSize) / 2f);
            trailing.setBounds(ix, iy, ix + trailSize, iy + trailSize);
            trailing.draw(c);
        }
        if (badge > 0f) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(badgeColor);
            c.drawCircle(w - 11f, 11f, 3f * badge, paint);
        }
    }

    @Override protected void onDetachedFromWindow() {
        if (badgeAnim != null) badgeAnim.cancel();
        super.onDetachedFromWindow();
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        return super.onTouchEvent(e);
    }
}
