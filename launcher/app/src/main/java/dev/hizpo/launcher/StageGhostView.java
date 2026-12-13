package dev.hizpo.launcher;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

/**
 * The car's outline in a flat tint, shown from the first frame until the 3D car has drawn its first
 * one. Filament draws the same silhouette in the same colour, so the hand-over cannot be seen.
 */
final class StageGhostView extends View implements Theme.Themed {
    /** How strong the silhouette is, as Filament draws it (CarStageView). */
    static final float ALPHA = .16f;
    /**
     * The same silhouette drawn here comes out about twice as strong at the same alpha (measured on the
     * unit: the hand-over showed as a jump in brightness), so this is the alpha that matches Filament's.
     */
    static final float VIEW_ALPHA = ALPHA * .53f;

    /** Night mode lifts the dark-slate silhouette slightly so it reads cleanly against #0A0B0E. */
    static float viewAlpha(Theme t) {
        return t != null && t.night ? VIEW_ALPHA * 1.35f : VIEW_ALPHA;
    }

    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private Bitmap mask;

    StageGhostView(Context c) {
        super(c);
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inPreferredConfig = Bitmap.Config.ALPHA_8;
        try (java.io.InputStream in = c.getAssets().open("ghost.png")) {
            mask = BitmapFactory.decodeStream(in, null, o);
        } catch (java.io.IOException e) {
            mask = null;
        }
        setAlpha(0f);
    }

    @Override public boolean hasOverlappingRendering() {
        return false;
    }

    @Override public void applyTheme(Theme t) {
        paint.setColor(t.ghost);
        if (getAlpha() > 0f && getVisibility() == VISIBLE && mask != null) {
            setAlpha(viewAlpha(t));
        }
        invalidate();
    }

    /**
     * Lets go of the picture once the car has drawn. When the car has its own silhouette on screen, in
     * the same place and strength, this goes at once and nothing changes; when it has none (it came up
     * driving), this fades out instead of vanishing.
     */
    void release(boolean carried) {
        animate().cancel();
        if (carried || getAlpha() == 0f || !isShown()) {
            finish();
        } else {
            animate().alpha(0f).setDuration(220).setInterpolator(Ui.IN).withEndAction(this::finish).start();
        }
    }

    private void finish() {
        setVisibility(GONE);
        Bitmap m = mask;
        mask = null;
        if (m != null) m.recycle();
    }

    @Override protected void onDraw(Canvas c) {
        if (mask != null) c.drawBitmap(mask, 0, 0, paint);
    }
}
