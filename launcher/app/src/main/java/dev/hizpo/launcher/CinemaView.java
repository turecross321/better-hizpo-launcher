package dev.hizpo.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.text.TextPaint;
import android.view.View;
import android.widget.FrameLayout;

/**
 * Full-screen video controls over the video surface: a back pill, title and clock along the top, a
 * dark pill with seek bar and transport along the bottom. They fade away 3.5 s after the video starts
 * and a tap on the picture brings them back.
 */
final class CinemaView extends FrameLayout {
    interface Actions {
        void library();
        void toggle();
        void next();
        void prev();
        void seek(int ms);
    }

    private static final int GLASS = 0xD614161A, EDGE = 0x24FFFFFF, HIDE_MS = 3500;

    private final Actions actions;
    private final Top top;
    private final Bottom bottom;
    private boolean hudVisible = true, playing;

    CinemaView(Context c, Actions a) {
        super(c);
        actions = a;
        setClipChildren(false);
        top = Ui.place(this, new Top(c), 0, 0, 1024, 88);
        bottom = Ui.place(this, new Bottom(c), 172, 404, 680, 178);
        setOnClickListener(v -> setHud(!hudVisible));
        setSoundEffectsEnabled(false);
        setVisibility(GONE);
    }

    void setClock(String s) {
        top.setClock(s);
    }

    void open() {
        animate().cancel();
        if (getVisibility() != VISIBLE) {
            setAlpha(0f);
            setVisibility(VISIBLE);
        }
        animate().alpha(1f).setDuration(240L).setInterpolator(Ui.OUT).withEndAction(null).start();
        setHud(true);
    }

    void close() {
        removeCallbacks(hide);
        top.animate().cancel();
        bottom.animate().cancel();
        animate().cancel();
        if (getVisibility() != VISIBLE) return;
        animate().alpha(0f).setDuration(180L).setInterpolator(Ui.IN).withEndAction(() -> {
            setVisibility(GONE);
            setAlpha(1f);
        }).start();
    }

    void update(LocalMedia.State s) {
        boolean wasPlaying = playing;
        playing = s.playing;
        top.setTitle(s.title.isEmpty() ? "Select a video" : MediaPanelView.cleanTitle(s.title, "Untitled"));
        bottom.update(s);
        if (playing != wasPlaying) schedule();
    }

    private final Runnable hide = () -> {
        if (playing && !CinemaView.this.bottom.seek.dragging()) setHud(false);
    };

    private void schedule() {
        removeCallbacks(hide);
        if (playing && hudVisible) postDelayed(hide, HIDE_MS);
    }

    private void setHud(boolean show) {
        hudVisible = show;
        top.animate().cancel();
        bottom.animate().cancel();
        if (show) {
            top.setVisibility(VISIBLE);
            bottom.setVisibility(VISIBLE);
            top.animate().alpha(1f).translationY(0).setDuration(240).setInterpolator(Ui.OUT).withLayer().withEndAction(null).start();
            bottom.animate().alpha(1f).translationY(0).setDuration(240).setInterpolator(Ui.OUT).withLayer().withEndAction(null).start();
            schedule();
        } else {
            removeCallbacks(hide);
            top.animate().alpha(0f).translationY(-14).setDuration(240).setInterpolator(Ui.IN).withLayer()
                    .withEndAction(() -> top.setVisibility(INVISIBLE)).start();
            bottom.animate().alpha(0f).translationY(16).setDuration(240).setInterpolator(Ui.IN).withLayer()
                    .withEndAction(() -> bottom.setVisibility(INVISIBLE)).start();
        }
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(hide);
        top.animate().cancel();
        bottom.animate().cancel();
        super.onDetachedFromWindow();
    }

    private final class Top extends FrameLayout {
        private final Paint paint = new Paint();
        private final TextPaint title = Ui.text(Ui.BOLD, 18), clock = Ui.text(Ui.BOLD, 15);
        private final Btn back;
        private String titleText = "Select a video", time = Ui.clock();

        Top(Context c) {
            super(c);
            setWillNotDraw(false);
            title.setColor(0xFFFFFFFF);
            clock.setColor(0xBFFFFFFF);
            clock.setTextAlign(Paint.Align.RIGHT);
            paint.setShader(new LinearGradient(0, 0, 0, 88, 0x9E000000, 0x00000000, Shader.TileMode.CLAMP));
            back = Ui.place(this, new Btn(c).icon(R.drawable.ic_chevron_left, 24)
                    .label("Videos", Ui.text(Ui.BOLD, 18)).gap(8), 20, 14, 136, 60);
            back.colors(GLASS, 0xE6000000, 0xFFFFFFFF).stroke(EDGE, 1);
            back.setOnClickListener(v -> actions.library());
        }

        void setTitle(String s) {
            if (s.equals(titleText)) return;
            titleText = Ui.fit(s, title, 700);
            invalidate();
        }

        void setClock(String s) {
            if (s.equals(time)) return;
            time = s;
            invalidate(900, 0, 1024, 88);
        }

        @Override protected void onDraw(Canvas c) {
            c.drawRect(0, 0, 1024, 88, paint);
            c.drawText(titleText, 172, 50, title);
            c.drawText(time, 1004, 50, clock);
        }
    }

    private final class Bottom extends FrameLayout {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final TextPaint time = Ui.text(Ui.REGULAR, 13.5f);
        final SliderView seek;
        private final Btn prev, toggle, next;
        private String cur = "0:00", dur = "0:00";
        private boolean isPlaying;

        Bottom(Context c) {
            super(c);
            setWillNotDraw(false);
            time.setColor(0xB8FFFFFF);
            seek = Ui.place(this, new SliderView(c, 8, 13).range(0, 1, 0), 25, 8, 630, 52);
            seek.colors(0xFF0A84FF, 0x3DFFFFFF);
            seek.setLive(false);
            seek.listener(new SliderView.Listener() {
                @Override public void onStart() { CinemaView.this.removeCallbacks(hide); }
                @Override public void onChange(float v) {
                    cur = Ui.duration((long) v);
                    invalidate(0, 56, 680, 82);
                }
                @Override public void onStop(float v) {
                    actions.seek((int) v);
                    schedule();
                }
            });
            prev = Ui.place(this, new Btn(c).icon(R.drawable.ic_prev, 32), 206, 90, 72, 72);
            toggle = Ui.place(this, new Btn(c).icon(R.drawable.ic_play, 36), 298, 82, 84, 84);
            next = Ui.place(this, new Btn(c).icon(R.drawable.ic_next, 32), 402, 90, 72, 72);
            prev.colors(0, 0x29FFFFFF, 0xFFFFFFFF);
            next.colors(0, 0x29FFFFFF, 0xFFFFFFFF);
            toggle.colors(0xFFFFFFFF, 0xFFDDDDDD, 0xFF111111);
            prev.setOnClickListener(v -> { actions.prev(); schedule(); });
            next.setOnClickListener(v -> { actions.next(); schedule(); });
            toggle.setOnClickListener(v -> { actions.toggle(); schedule(); });
            setClickable(true); // a tap on the pill is not a tap on the picture
            setSoundEffectsEnabled(false);
        }

        void update(LocalMedia.State s) {
            boolean p = s.playing;
            if (p != isPlaying) {
                isPlaying = p;
                toggle.iconDrawable(p ? R.drawable.ic_pause : R.drawable.ic_play);
            }
            long d = Math.max(0, s.durationMs), pos = Math.max(0, Math.min(s.positionMs, d > 0 ? d : s.positionMs));
            if (seek.syncPlayback(s.path, d, pos)) cur = Ui.duration(pos);
            dur = Ui.duration(d);
            invalidate(0, 56, 680, 82);
        }

        @Override protected void onDraw(Canvas c) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(GLASS);
            r.set(0, 0, 680, 178);
            c.drawRoundRect(r, 26, 26, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1);
            paint.setColor(EDGE);
            r.set(.5f, .5f, 679.5f, 177.5f);
            c.drawRoundRect(r, 25.5f, 25.5f, paint);
            time.setTextAlign(Paint.Align.LEFT);
            c.drawText(cur, 25, 72, time);
            time.setTextAlign(Paint.Align.RIGHT);
            c.drawText(dur, 655, 72, time);
        }
    }
}
