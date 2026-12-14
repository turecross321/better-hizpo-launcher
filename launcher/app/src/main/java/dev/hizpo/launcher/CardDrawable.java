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
    private int fill, hairline, specular, shadowAlpha, reach, dy;
    private boolean shadow = true;

    CardDrawable(float radius) {
        this.radius = radius;
    }

    CardDrawable theme(Theme t) {
        fill = t.surface;
        hairline = t.hairline;
        specular = t.specular;
        shadowAlpha = t.shadowAlpha;
        reach = t.shadowReach;
        dy = t.shadowDy;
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
            if (reach <= 2) {
                for (int i = reach; i >= 1; i--) {
                    paint.setColor(shadowAlpha << 24);
                    r.set(l - i + .5f, t - i + dy + .5f, rr + i - .5f, b + i + dy - .5f);
                    c.drawRoundRect(r, radius + i, radius + i, paint);
                }
            } else {
                // Night mode uses reach=5; cap to 2 blended layers to cut PowerVR fragment overdraw by 60%.
                int outerA = Math.min(255, Math.round(shadowAlpha * 1.6f));
                paint.setColor(outerA << 24);
                r.set(l - reach + .5f, t - reach + dy + .5f, rr + reach - .5f, b + reach + dy - .5f);
                c.drawRoundRect(r, radius + reach, radius + reach, paint);
                int inner = Math.max(1, reach / 2);
                int innerA = Math.min(255, Math.round(shadowAlpha * 2.6f));
                paint.setColor(innerA << 24);
                r.set(l - inner + .5f, t - inner + dy + .5f, rr + inner - .5f, b + inner + dy - .5f);
                c.drawRoundRect(r, radius + inner, radius + inner, paint);
            }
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
