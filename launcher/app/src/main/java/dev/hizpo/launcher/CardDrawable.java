package dev.hizpo.launcher;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

/**
 * A card: rounded fill, a 1 px hairline inside its edge, a soft shadow made of a few stacked
 * rounded rectangles (blur shadows are not drawn by the hardware canvas for shapes) and, at night,
 * a lit top edge. Draws within its bounds plus the shadow's reach.
 */
final class CardDrawable extends Drawable {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private float radius;
    private float nightAmount;
    private int fill, hairline, specular, shadowAlpha;
    private boolean shadow = true;

    CardDrawable(float radius) {
        this.radius = radius;
    }

    CardDrawable theme(Theme t) {
        fill = t.surface;
        hairline = t.hairline;
        specular = t.specular;
        shadowAlpha = t.shadowAlpha;
        nightAmount = t.nightAmount;
        invalidateSelf();
        return this;
    }

    CardDrawable fill(int color) {
        fill = color;
        invalidateSelf();
        return this;
    }

    CardDrawable border(int color) {
        hairline = color;
        invalidateSelf();
        return this;
    }

    CardDrawable noShadow() {
        shadow = false;
        return this;
    }

    @Override public void draw(Canvas c) {
        float l = getBounds().left, t = getBounds().top, rr = getBounds().right, b = getBounds().bottom;
        paint.setStyle(Paint.Style.FILL);
        if (shadow && shadowAlpha > 0) {
            // Smooth 2-layer shadow across Day (n=0: offsets 2/1, dy=1, alpha 5/5) -> Night (n=1: offsets 5/2, dy=2, alpha 32/52)
            float n = nightAmount;
            float outerOff = 2f + 3f * n;
            float innerOff = 1f + n;
            float sdy = 1f + n;
            int outerA = Math.min(255, Math.round(5f + 27f * n));
            int innerA = Math.min(255, Math.round(5f + 47f * n));
            paint.setColor(outerA << 24);
            r.set(l - outerOff + .5f, t - outerOff + sdy + .5f, rr + outerOff - .5f, b + outerOff + sdy - .5f);
            c.drawRoundRect(r, radius + outerOff, radius + outerOff, paint);
            paint.setColor(innerA << 24);
            r.set(l - innerOff + .5f, t - innerOff + sdy + .5f, rr + innerOff - .5f, b + innerOff + sdy - .5f);
            c.drawRoundRect(r, radius + innerOff, radius + innerOff, paint);
        }
        paint.setColor(fill);
        r.set(l, t, rr, b);
        c.drawRoundRect(r, radius, radius, paint);
        if ((hairline >>> 24) != 0) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(hairline);
            r.set(l + .5f, t + .5f, rr - .5f, b - .5f);
            c.drawRoundRect(r, radius - .5f, radius - .5f, paint);
        }
        if ((specular >>> 24) != 0) { // the lit top edge: a 1 px line between the corners
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(specular);
            c.drawRect(l + radius * .7f, t + 1f, rr - radius * .7f, t + 2f, paint);
        }
    }

    @Override public void setAlpha(int alpha) { }
    @Override public void setColorFilter(ColorFilter cf) { }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
