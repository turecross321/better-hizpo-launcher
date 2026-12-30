package dev.hizpo.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.TextPaint;
import android.view.View;

/** "R REVERSE" at the bottom of the stage while the gear is in. */
final class ReversePill extends View implements Theme.Themed {
    static final int HEIGHT = 40;

    private final CardDrawable card = new CardDrawable(20);
    private final TextPaint r = Ui.text(Ui.BOLD, 16), word = Ui.text(Ui.BOLD, 12, .07f);
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int width;
    private int red;
    private boolean shown;

    ReversePill(Context c) {
        super(c);
        r.setTextAlign(Paint.Align.CENTER);
        width = 44 + Math.round(word.measureText("REVERSE")) + 16;
        setContentDescription("Reverse gear");
        setVisibility(GONE);
        applyTheme(Theme.DAY);
    }

    int width() {
        return width;
    }

    @Override public void applyTheme(Theme t) {
        card.theme(t);
        r.setColor(0xFFFFFFFF);
        word.setColor(t.ink);
        red = Theme.lerpColor(0xFFD92B2B, 0xFFE03A3A, t.nightAmount);
        invalidate();
    }

    void show(boolean on) {
        if (shown == on) return;
        shown = on;
        if (on) Ui.popIn(this, 250L);
        else Ui.popOut(this, Ui.DUR_EXIT);
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        card.setBounds(0, 0, w, h);
    }

    @Override protected void onDraw(Canvas c) {
        card.draw(c);
        paint.setColor(red);
        c.drawCircle(20, 20, 14, paint);
        c.drawText("R", 20, 26, r);
        c.drawText("REVERSE", 44, 24, word);
    }
}
