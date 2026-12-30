package dev.hizpo.launcher;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.view.View;

/**
 * The car's outline in a flat tint, shown from the first frame until the 3D car has drawn its first
 * one. Filament draws the same silhouette in the same colour and alpha (unlit sRGB blend without
 * post-processing), so the hand-over cannot be seen.
 */
final class StageGhostView extends View implements Theme.Themed {
    /**
     * How strong the silhouette is, matching Filament's {@code fx_unlit} ({@code hasTex == 2}) direct
     * sRGB premultiplied blend in {@link CarStageView} when drawn from an {@code ALPHA_8} mask tinted
     * with {@link Theme#ghost}.
     */
    static final float ALPHA = .16f;
    static final float VIEW_ALPHA = ALPHA;

    /** Night mode lifts the light-slate silhouette smoothly so it matches Filament on every crossfade frame. */
    static float viewAlpha(Theme t) {
        return t == null ? VIEW_ALPHA : VIEW_ALPHA * (1f + 0.35f * t.nightAmount);
    }

    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Rect dst = new Rect();
    private Bitmap mask;
    private boolean ready, released, fadeInStarted;
    private Theme theme = Theme.DAY;

    StageGhostView(Context c) {
        super(c);
        setAlpha(0f);
    }

    void setMask(Bitmap bitmap) {
        if (released) {
            bitmap.recycle();
            return;
        }
        mask = bitmap;
        invalidate();
        if (ready) showWhenReady();
    }

    void showWhenReady() {
        ready = true;
        if (mask == null || released) return;
        fadeInStarted = true;
        animate().alpha(viewAlpha(theme)).setDuration(220).setInterpolator(Ui.OUT).start();
    }

    /** True once the 2D silhouette has reached full target alpha so Filament can take over seamlessly. */
    boolean isHandoverReady() {
        return mask != null && getVisibility() == VISIBLE && getAlpha() >= viewAlpha(theme) * 0.95f;
    }

    @Override public boolean hasOverlappingRendering() {
        return false;
    }

    @Override public void applyTheme(Theme t) {
        theme = t;
        paint.setColor(t.ghost);
        if (ready && !released && mask != null) {
            if (fadeInStarted && getAlpha() >= VIEW_ALPHA * 0.95f) {
                animate().cancel();
                setAlpha(viewAlpha(t));
            } else {
                showWhenReady();
            }
        }
        invalidate();
    }

    /**
     * Lets go of the picture once the car has drawn. When the car has its own silhouette on screen, in
     * the same place, colour, and strength, this goes on the exact same frame as the cover and nothing
     * changes; when it has none (it came up driving or before fade-in completed), this fades out cleanly.
     */
    void release(boolean carried) {
        released = true;
        animate().cancel();
        if (carried || getAlpha() == 0f || !isShown()) {
            finish();
        } else {
            animate().alpha(0f).setDuration(200).setInterpolator(Ui.IN).withEndAction(this::finish).start();
        }
    }

    private void finish() {
        setVisibility(GONE);
        Bitmap m = mask;
        mask = null;
        if (m != null) m.recycle();
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        dst.set(0, 0, w, h);
    }

    @Override protected void onDraw(Canvas c) {
        if (mask != null) c.drawBitmap(mask, null, dst, paint);
    }
}
