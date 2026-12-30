package dev.hizpo.launcher;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.text.TextPaint;
import android.view.View;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;

import java.util.function.Consumer;

/**
 * The call screen, in a window over whatever is showing: the caller on a card, a keypad beside it
 * while dialling tones, a bar of buttons along the bottom, and, folded, a small pill with a hang-up
 * button. Laid out for the whole 1024x600 screen, or the 480x116 window of the pill.
 */
final class CallView extends FrameLayout {
    private static final int RED = 0xFFD64545, GREEN = 0xFF2DA44E;
    // The bar along the bottom is 96 px high with 76 px buttons; the caller's card is what is left above it
    private static final int BAR_Y = 490, BAR_H = 96, BTN_H = 76, WHO_H = BAR_Y - 14 - 14;

    private final Consumer<String> act;
    private final Who who;
    private final Pad pad;
    private final FrameLayout bar;
    private final Bar barBg;
    private final Pill pill;
    private final Btn mute, keys, phone, end, answer, fold;
    private final Btn[] digits = new Btn[12];
    private Theme theme = Theme.DAY;
    private CallInfo info;
    private boolean keysOpen;
    private String typed = "";
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (info == null || info.phase != CallInfo.ACTIVE) return;
            who.refreshStatus();
            pill.refreshStatus();
            postDelayed(this, 1000 - (SystemClock.elapsedRealtime() - info.talkingSince) % 1000);
        }
    };

    CallView(Context c, Consumer<String> act) {
        super(c);
        this.act = act;
        setClipChildren(false);
        who = Ui.place(this, new Who(c), 16, 14, 992, WHO_H);
        pad = Ui.place(this, new Pad(c), 648, 14, 360, WHO_H);
        pad.setVisibility(GONE);
        String[] keyLabels = {"1", "2", "3", "4", "5", "6", "7", "8", "9", "*", "0", "#"};
        for (int i = 0; i < 12; i++) {
            final String key = keyLabels[i];
            Btn b = new Btn(c).label(key, Ui.text(Ui.LIGHT, 30)).radius(14);
            b.setOnClickListener(v -> {
                typed += key;
                pad.invalidate();
                act.accept("key" + key);
            });
            digits[i] = b;
            Ui.place(pad, b, 11 + Math.round(i % 3 * 112.67f), 55 + i / 3 * 100, 113, 100);
        }
        fold = Ui.place(this, new Btn(c).icon(R.drawable.ic_minimise, 34), 922, 26, 72, 72);
        fold.setContentDescription("Minimise");
        fold.setOnClickListener(v -> act.accept("fold"));

        barBg = Ui.place(this, new Bar(c), 0, BAR_Y, 536, BAR_H);
        bar = barBg;
        mute = button(c, R.drawable.ic_mic, "Mute", 15);
        keys = button(c, R.drawable.ic_keypad, "Keys", 15);
        phone = button(c, R.drawable.ic_handset, "Use phone", 15);
        end = button(c, R.drawable.ic_hangup, "Decline", 18);
        answer = button(c, R.drawable.ic_phone, "Answer", 18);
        mute.setOnClickListener(v -> act.accept("mute"));
        phone.setOnClickListener(v -> act.accept("phone"));
        end.setOnClickListener(v -> act.accept("hangup"));
        answer.setOnClickListener(v -> act.accept("answer"));
        keys.setOnClickListener(v -> {
            keysOpen = !keysOpen;
            layoutFull();
            styleButtons();
        });
        pill = Ui.place(this, new Pill(c), 10, 10, 460, 96);
        pill.setVisibility(GONE);
        applyTheme(Theme.DAY);
    }

    private Btn button(Context c, int icon, String label, float size) {
        Btn b = new Btn(c).icon(icon, 34).label(label, Ui.text(Ui.MEDIUM, size + 2)).gap(10);
        bar.addView(b, new FrameLayout.LayoutParams(140, BTN_H));
        return b;
    }

    private void applyTheme(Theme t) {
        theme = t;
        setBackgroundColor(info != null && info.folded ? 0 : t.bg);
        Ui.theme(this, t);
        styleButtons();
    }

    private void styleButtons() {
        Theme t = theme;
        boolean muted = info != null && info.muted, onPhone = info != null && info.onPhone;
        mute.colors(muted ? t.accent : 0, muted ? t.accent : t.fill, muted ? 0xFFFFFFFF : t.ink)
                .iconDrawable(muted ? R.drawable.ic_mic_off : R.drawable.ic_mic);
        keys.colors(keysOpen ? t.accent : 0, keysOpen ? t.accent : t.fill, keysOpen ? 0xFFFFFFFF : t.ink);
        phone.colors(onPhone ? t.accent : 0, onPhone ? t.accent : t.fill, onPhone ? 0xFFFFFFFF : t.ink);
        end.colors(RED, 0xFFB93A3A, 0xFFFFFFFF);
        answer.colors(GREEN, 0xFF248241, 0xFFFFFFFF);
        fold.colors(0, t.fill, t.ink2);
        for (Btn b : digits) b.colors(0, t.bg, t.ink);
    }

    /** New facts about the call. */
    void show(CallInfo next) {
        boolean phaseChanged = info == null || info.phase != next.phase;
        boolean foldChanged = info == null || info.folded != next.folded;
        boolean nightChanged = info == null || info.night != next.night;
        info = next;
        if (phaseChanged) {
            typed = "";
            keysOpen = false;
        }
        if (nightChanged) applyTheme(Theme.of(next.night));
        else if (foldChanged) setBackgroundColor(next.folded ? 0 : theme.bg);
        who.set(next);
        pill.set(next);
        who.setVisibility(next.folded ? GONE : VISIBLE);
        fold.setVisibility(next.folded || next.phase == CallInfo.INCOMING ? GONE : VISIBLE);
        barBg.setVisibility(next.folded ? GONE : VISIBLE);
        pill.setVisibility(next.folded ? VISIBLE : GONE);
        layoutFull();
        styleButtons();
        removeCallbacks(tick);
        if (next.phase == CallInfo.ACTIVE) postDelayed(tick, 1000 - (SystemClock.elapsedRealtime() - next.talkingSince) % 1000);
    }

    private void layoutFull() {
        if (info == null) return;
        boolean incoming = info.phase == CallInfo.INCOMING, outgoing = info.phase == CallInfo.OUTGOING;
        boolean showKeys = keysOpen && info.phase == CallInfo.ACTIVE;
        Ui.move(who, 16, 14, showKeys ? 620 : 992, WHO_H);
        Ui.move(fold, showKeys ? 550 : 922, 26, 72, 72);
        pad.setVisibility(showKeys && !info.folded ? VISIBLE : GONE);
        mute.setVisibility(incoming ? GONE : VISIBLE);
        keys.setVisibility(incoming || outgoing ? GONE : VISIBLE);
        phone.setVisibility(incoming ? GONE : VISIBLE);
        answer.setVisibility(incoming ? VISIBLE : GONE);
        end.label(incoming ? "Decline" : "");
        int x = 10;
        for (Btn b : new Btn[]{mute, keys, phone, end, answer}) {
            if (b.getVisibility() != VISIBLE) continue;
            int w = b == end ? (incoming ? 220 : 150) : b == answer ? 220 : 140;
            Ui.move(b, x, (BAR_H - BTN_H) / 2, w, BTN_H);
            x += w + 10;
        }
        int barW = x - 10 + 10;
        Ui.move(barBg, (1024 - barW) / 2, BAR_Y, barW, BAR_H);
    }

    /** Slides and fades in. */
    void enter() {
        removeCallbacks(tick);
        if (info != null && info.phase == CallInfo.ACTIVE) postDelayed(tick, 1000);
        animate().cancel();
        setAlpha(0f);
        View[] cards = {who, pad};
        for (View v : cards) {
            v.animate().cancel();
            v.setScaleX(.93f);
            v.setScaleY(.93f);
        }
        barBg.animate().cancel();
        barBg.setTranslationY(48);
        pill.animate().cancel();
        pill.setTranslationY(-28);
        pill.setScaleX(.9f);
        pill.setScaleY(.9f);
        // The window's first frame is a long one: what is shown starts after it, or it pops in
        Ui.afterFirstFrame(this, () -> {
            animate().alpha(1f).setDuration(260).setInterpolator(Ui.OUT).withLayer().withEndAction(null).start();
            for (View v : cards) v.animate().scaleX(1f).scaleY(1f).setDuration(380).setInterpolator(Ui.POP).start();
            barBg.animate().translationY(0).setDuration(380).setInterpolator(Ui.POP).start();
            pill.animate().translationY(0).scaleX(1f).scaleY(1f).setDuration(380).setInterpolator(Ui.POP).start();
        });
    }

    /** Fades out; the window is removed after Overlay.LEAVE_MS. */
    void hide() {
        removeCallbacks(tick);
        animate().cancel();
        animate().alpha(0f).setDuration(200).setInterpolator(Ui.IN).withLayer().withEndAction(null).start();
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(tick);
        who.stopRing();
        super.onDetachedFromWindow();
    }

    // ---------------------------------------------------------------------------------------------

    private String status() {
        if (info.phase == CallInfo.INCOMING) return "Incoming call";
        if (info.phase == CallInfo.OUTGOING) return "Calling…";
        long s = Math.max(0, (SystemClock.elapsedRealtime() - info.talkingSince) / 1000);
        return s >= 3600 ? String.format("%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                : String.format("%d:%02d", s / 60, s % 60);
    }

    private final class Who extends View implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(22);
        private final TextPaint name = Ui.text(Ui.BOLD, 40, -.025f), number = Ui.text(Ui.REGULAR, 18),
                stat = Ui.text(Ui.MEDIUM, 15), initials = Ui.text(Ui.MEDIUM, 40);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint photoPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Matrix photoMatrix = new Matrix();
        private final Drawable person;
        private Bitmap photoBmp;
        private BitmapShader photoShader;
        private String nameText = "", numberText = "", statusText = "";
        private float ring;
        private ValueAnimator ringAnim;
        private boolean active;
        private int surface, accentSoft, hairline, green;

        Who(Context c) {
            super(c);
            person = c.getDrawable(R.drawable.ic_person).mutate();
            name.setTextAlign(Paint.Align.CENTER);
            number.setTextAlign(Paint.Align.CENTER);
            stat.setTextAlign(Paint.Align.CENTER);
            initials.setTextAlign(Paint.Align.CENTER);
        }

        @Override public void applyTheme(Theme t) {
            card.theme(t);
            name.setColor(t.ink);
            number.setColor(t.ink2);
            initials.setColor(t.accent);
            person.setTint(t.ink2);
            surface = t.surface;
            accentSoft = Theme.over(t.accentSoft, t.surface);
            hairline = t.hairline;
            green = t.green;
            invalidate();
        }

        void set(CallInfo i) {
            active = i.phase == CallInfo.ACTIVE;
            nameText = i.title();
            numberText = (i.name.isEmpty() || i.name.equals(i.number)) ? "" : i.number;
            stat.setTypeface(active ? Ui.BOLD : Ui.MEDIUM);
            if (i.photo != photoBmp) {
                photoBmp = i.photo;
                if (photoBmp != null) {
                    float scale = 112f / Math.min(photoBmp.getWidth(), photoBmp.getHeight());
                    photoMatrix.setScale(scale, scale);
                    photoMatrix.postTranslate(-photoBmp.getWidth() * scale * 0.5f,
                            -photoBmp.getHeight() * scale * 0.5f);
                    photoShader = new BitmapShader(photoBmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                    photoShader.setLocalMatrix(photoMatrix);
                    photoPaint.setShader(photoShader);
                } else {
                    photoShader = null;
                    photoPaint.setShader(null);
                }
            }
            refreshStatus();
            if (i.phase == CallInfo.INCOMING && !i.folded) startRing();
            else stopRing();
            invalidate();
        }

        void refreshStatus() {
            statusText = status();
            invalidate();
        }

        private void startRing() {
            if (ringAnim != null) return;
            ringAnim = ValueAnimator.ofFloat(0f, 1f).setDuration(1400);
            ringAnim.setRepeatCount(ValueAnimator.INFINITE);
            ringAnim.setInterpolator(new LinearInterpolator());
            ringAnim.addUpdateListener(a -> {
                ring = (float) a.getAnimatedValue();
                int cx = getWidth() / 2, cy = 174;
                invalidate(cx - 90, cy - 90, cx + 90, cy + 90);
            });
            ringAnim.start();
        }

        void stopRing() {
            if (ringAnim != null) ringAnim.cancel();
            ringAnim = null;
            ring = 0;
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            float cx = getWidth() / 2f, cy = 174; // the avatar's centre
            if (ringAnim != null) { // ease-out: fast at first
                float e = 1f - (1f - ring) * (1f - ring);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(28f * e);
                paint.setColor(Theme.alpha(0xFF34C759, .5f * (1f - e)));
                c.drawCircle(cx, cy, 56 + 14f * e, paint);
            }
            boolean hasPhoto = info != null && info.photo != null && photoShader != null;
            boolean hasInitials = !hasPhoto && info != null && !info.initials.isEmpty();
            if (hasPhoto) {
                c.save();
                c.translate(cx, cy);
                c.drawCircle(0, 0, 56, photoPaint);
                c.restore();
            } else {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(hasInitials ? accentSoft : surface);
                c.drawCircle(cx, cy, 56, paint);
            }
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1);
            paint.setColor(hairline);
            c.drawCircle(cx, cy, 55.5f, paint);
            if (hasInitials) {
                c.drawText(info.initials, cx, cy + 14f, initials);
            } else if (!hasPhoto) {
                person.setBounds((int) cx - 24, (int) cy - 24, (int) cx + 24, (int) cy + 24);
                person.draw(c);
            }
            float max = getWidth() - 48;
            c.drawText(Ui.fit(nameText, name, max), cx, 284, name);
            c.drawText(Ui.fit(numberText, number, max), cx, 318, number);
            stat.setColor(active ? green : number.getColor());
            c.drawText(statusText, cx, 354, stat);
        }
    }

    private final class Pad extends FrameLayout implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(22);
        private final TextPaint text = Ui.text(Ui.REGULAR, 24);

        Pad(Context c) {
            super(c);
            setWillNotDraw(false);
            setClipChildren(false);
            text.setTextAlign(Paint.Align.CENTER);
        }

        @Override public void applyTheme(Theme t) {
            card.theme(t);
            text.setColor(t.ink);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            // Digits that do not fit drop off at the start
            String s = typed;
            while (s.length() > 1 && text.measureText(s) > 320) s = s.substring(1);
            c.drawText(s, 180, 10 + 22 + 8, text);
        }
    }

    private final class Bar extends FrameLayout implements Theme.Themed {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int fill;

        Bar(Context c) {
            super(c);
            setWillNotDraw(false);
        }

        @Override public void applyTheme(Theme t) {
            fill = t.surface;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            paint.setColor(fill);
            c.drawRoundRect(0, 0, getWidth(), getHeight(), BAR_H / 2f, BAR_H / 2f, paint);
        }
    }

    private final class Pill extends FrameLayout implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(48);
        private final TextPaint name = Ui.text(Ui.MEDIUM, 19), time = Ui.text(Ui.REGULAR, 14);
        private final Btn hang;
        private String nameText = "", timeText = "";

        Pill(Context c) {
            super(c);
            setWillNotDraw(false);
            setClipChildren(false);
            hang = Ui.place(this, new Btn(c).icon(R.drawable.ic_hangup, 28), 379, 14, 68, 68);
            hang.colors(RED, 0xFFB93A3A, 0xFFFFFFFF);
            hang.setContentDescription("Hang up");
            hang.setOnClickListener(v -> act.accept("hangup"));
            time.setColor(GREEN);
            setClickable(true);
            setSoundEffectsEnabled(false);
            setOnClickListener(v -> act.accept("unfold"));
        }

        void set(CallInfo i) {
            nameText = Ui.fit(i.title(), name, 330);
            refreshStatus();
        }

        void refreshStatus() {
            timeText = status();
            invalidate();
        }

        @Override public void applyTheme(Theme t) {
            card.theme(t);
            name.setColor(t.ink);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            c.drawText(nameText, 24, 46, name);
            c.drawText(timeText, 24, 68, time);
        }
    }
}
