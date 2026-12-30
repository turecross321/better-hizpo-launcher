package dev.hizpo.launcher;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextPaint;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.View;
import android.widget.FrameLayout;

import java.util.Locale;
import java.util.function.Consumer;

/**
 * The 360 px column on the right: Android Auto, what is playing (or the call, folded), and the trip
 * computer. Cards are views of their own; only what changes is redrawn.
 */
final class BentoView extends FrameLayout implements Theme.Themed {
    interface Actions {
        void openAuto(); // Android Auto
        void disconnectAuto();
        void openMedia();
        void media(String action);
        void seek(long ms); // the seek bar of what is playing, in milliseconds
        void openCall();
        void endCall();
    }

    // The cards' heights: with controls the media card has room for pills a thumb can find
    // (thumbnail and text; then the seek bar, when the track has a length; then the pills)
    private static final int AUTO_H = 88, MID_Y = 16 + AUTO_H + 12, CALL_H = 104,
            MEDIA_H = 170, MEDIA_SEEK_H = 202, MEDIA_SHORT_H = 100;
    static final int DAY_AMBER_INK = 0xFFA85800;
    static final int DAY_GREEN_CARD_INK = 0xFF187933;
    static final int DAY_AVATAR_ACCENT_INK = 0xFF0062CC;
    static final int NIGHT_AVATAR_ACCENT_INK = 0xFF409CFF;

    static int costPillFill(Theme t, boolean amber) {
        return amber ? Theme.over(Theme.alpha(t.amber, Theme.lerp(0.14f, 0.18f, t.nightAmount)), t.surface) : t.surface2;
    }

    static int costPillBorder(Theme t) {
        return Theme.alpha(t.amber, Theme.lerp(0.28f, 0.36f, t.nightAmount));
    }

    static int costPillInk(Theme t, boolean amber) {
        return amber ? t.amberInk : t.ink2;
    }

    static int amberStatusInk(Theme t) {
        return t.amberInk;
    }

    static int greenCardInk(Theme t) {
        return t.greenInk;
    }

    static int avatarInitialsInk(Theme t) {
        return Theme.lerpColor(DAY_AVATAR_ACCENT_INK, NIGHT_AVATAR_ACCENT_INK, t.nightAmount);
    }

    private final Actions actions;
    private final AutoCard auto;
    private final MediaCard media;
    private final CallCard call;
    private final TripCard trip;
    private final NavCardView nav;
    private final Pager pager;
    private HomeState.Media mediaState;
    private CallInfo callInfo;
    private boolean liveOn;
    private boolean calmOn = true;
    private boolean eqCalmOn = true;

    BentoView(Context c, Actions a) {
        super(c);
        actions = a;
        setClipChildren(false);
        auto = Ui.place(this, new AutoCard(c), 12, 16, 332, AUTO_H);
        media = Ui.place(this, new MediaCard(c), 12, MID_Y, 332, MEDIA_H);
        call = Ui.place(this, new CallCard(c), 12, MID_Y, 332, CALL_H);
        pager = Ui.place(this, new Pager(c), 12, MID_Y, 332, 584 - MID_Y);
        trip = new TripCard(c);
        nav = new NavCardView(c);
        pager.setPages(trip, nav);
        media.setVisibility(GONE);
        call.setVisibility(GONE);
        auto.setOnClickListener(v -> {
            if (auto.isDisconnectShown()) {
                auto.showDisconnect(false);
            } else {
                actions.openAuto();
            }
        });
        auto.setOnLongClickListener(v -> {
            if (auto.canDisconnect()) {
                auto.showDisconnect(true);
                return true;
            }
            return false;
        });
        auto.disconnectBtn.setOnClickListener(v -> {
            auto.showDisconnect(false);
            actions.disconnectAuto();
        });
        media.setOnClickListener(v -> {
            if (mediaState != null && NowPlaying.isThirdPartySource(mediaState.source)) {
                NowPlaying.openSource(getContext(), mediaState.source);
            } else {
                actions.openMedia();
            }
        });
        call.setOnClickListener(v -> actions.openCall());
        media.prev.setOnClickListener(v -> {
            media.hintDirection(-1);
            actions.media("previous");
        });
        media.toggle.setOnClickListener(v -> actions.media("toggle"));
        media.next.setOnClickListener(v -> {
            media.hintDirection(1);
            actions.media("next");
        });
        media.progress.listener = ms -> actions.seek(ms);
        call.hangUp.setOnClickListener(v -> actions.endCall());
        arrange(false);
    }

    @Override public boolean hasOverlappingRendering() {
        return false;
    }

    @Override public void applyTheme(Theme t) {
        // The cards pick the palette up themselves (Ui.theme walks the tree)
    }

    /** The phone link: its mode, AndroidAuto.CONNECTING or "" (HomeState.link), and the phone's name if known. */
    void setLink(String link, String phone) {
        auto.setLink(link, phone);
    }

    /** Android Auto has been asked to open: shows it until it takes the screen over. */
    void setLaunching(boolean on) {
        setLaunching(on, null);
    }

    /** Android Auto is connecting or opening, with an optional live status line on the card. */
    void setLaunching(boolean on, String status) {
        auto.setOpening(on, status);
    }

    /** Shows a temporary diagnostic message on the Android Auto card (null clears it). */
    void setAutoError(String message) {
        auto.setFail(message);
    }

    void setBtState(int btState, String phone) {
        auto.setBtState(btState, phone);
    }

    void setStage(String stage, String error) {
        auto.setStage(stage, error);
    }

    /** The navigation page of the bottom card (null or inactive: the page is gone). */
    void setNav(NavFeed.NavInfo info) {
        boolean on = info != null && info.active;
        nav.setNav(on ? info : NavFeed.NavInfo.INACTIVE);
        nav.setTicking(on);
        pager.navOn(on, on ? info : null);
    }

    void setSpeed(NavCardView.Speed s) {
        nav.setSpeed(s);
    }

    void setTrip(HomeState.Trip t) {
        trip.set(t);
    }

    void setMedia(HomeState.Media m) {
        setMedia(m, true);
    }

    void setMedia(HomeState.Media m, boolean animate) {
        mediaState = m;
        media.set(m, animate);
        arrange(animate);
        syncMediaLive();
    }

    void setCall(CallInfo c) {
        if (callInfo == null && c == null) return;
        callInfo = c;
        call.set(c);
        arrange(true);
    }

    /**
     * Whether anything on the column may move: the bars and the spinner only run while seen. {@code calm}
     * is false while the 3D car stage is actively animating/dragging so SkiaGL's RenderThread does not
     * compete with Filament's 60 fps SurfaceView on PowerVR GE8300.
     */
    void setLive(boolean on, boolean calm) {
        setLive(on, calm, on && calm);
    }

    void setLive(boolean on, boolean calm, boolean autoLive) {
        setLive(on, calm, autoLive, true);
    }

    void setLive(boolean on, boolean calm, boolean autoLive, boolean eqCalm) {
        liveOn = on;
        calmOn = calm;
        eqCalmOn = eqCalm;
        syncMediaLive();
        auto.setLive(autoLive);
    }

    private void syncMediaLive() {
        boolean playing = mediaState != null && mediaState.playing;
        media.eq.setRunning(liveOn && playing);
        if (media.eq instanceof SmoothEqView) {
            ((SmoothEqView) media.eq).setYielding(!eqCalmOn);
        }
        media.progress.setRunning(liveOn && playing);
    }

    /** Which of the cards in the middle shows, and where the trip card then starts. */
    private void arrange(boolean animate) {
        boolean callOn = callInfo != null;
        boolean mediaOn = mediaState != null && !callOn;
        int y = MID_Y;
        if (callOn) y += CALL_H + 12;
        else if (mediaOn) y += mediaHeight(mediaState) + 12;
        if (mediaOn) Ui.move(media, 12, MID_Y, 332, mediaHeight(mediaState));
        showCard(media, mediaOn, animate);
        showCard(call, callOn, animate);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) pager.getLayoutParams();
        int oldY = lp != null ? lp.topMargin : y;
        Ui.move(pager, 12, y, 332, 584 - y);
        if (animate && oldY != y && isShown()) {
            float startDy = (oldY - y) + pager.getTranslationY();
            pager.animate().cancel();
            pager.setTranslationY(startDy);
            pager.animate().translationY(0f).setDuration(280L).setInterpolator(Ui.OUT)
                    .withEndAction(null).start();
        } else if (!animate) {
            pager.animate().cancel();
            pager.setTranslationY(0f);
        }
    }

    private static int mediaHeight(HomeState.Media m) {
        return !m.controls ? MEDIA_SHORT_H : m.hasProgress() ? MEDIA_SEEK_H : MEDIA_H;
    }

    private void showCard(View card, boolean show, boolean animate) {
        if (!animate || !isShown()) {
            Ui.cancelAnim(card);
            card.setAlpha(1f);
            card.setScaleX(1f);
            card.setScaleY(1f);
            card.setTranslationY(0f);
            card.setVisibility(show ? VISIBLE : GONE);
        } else if (show != (card.getVisibility() == VISIBLE)) {
            if (show) Ui.popIn(card, 260L);
            else Ui.popOut(card, Ui.DUR_EXIT);
        }
    }

    // ---------------------------------------------------------------------------------------------

    private abstract static class Card extends View implements Theme.Themed {
        final CardDrawable card = new CardDrawable(22);
        Theme t = Theme.DAY;

        Card(Context c) {
            super(c);
            card.theme(t);
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override public void applyTheme(Theme theme) {
            t = theme;
            card.theme(theme);
            themed(theme);
            invalidate();
        }

        abstract void themed(Theme t);
    }

    /**
     * The Android Auto card. Shows Bluetooth + session state: waiting for Bluetooth, connecting BT,
     * BT ready (tap to connect), connecting AA, connected, opening, or a brief failure hint.
     */
    private static final class AutoCard extends FrameLayout implements Theme.Themed {
        private static final int IDLE = 0, OPENING = 1, CONNECTING = 2, CONNECTED = 3, FAILED = 4,
                BT_CONNECTING = 5, BT_READY = 6;
        private static volatile Bitmap cachedLogo;
        private final CardDrawable card = new CardDrawable(22);
        private Bitmap logo;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        // The picture is drawn with a paint of its own: sharing the ring's (a hairline, 7% opaque)
        // drew the logo at 7%, which is why it looked white on white
        private final Paint logoPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final TextPaint title = Ui.text(Ui.BOLD, 19, -.01f), sub = Ui.text(Ui.REGULAR, 14.5f);
        private final Drawable chevron;
        private final SpinnerView spinner;
        final Btn disconnectBtn;
        private final ValueAnimator change = ValueAnimator.ofFloat(0f, 1f);
        private final Runnable hideDisconnect = () -> showDisconnect(false);
        private boolean available = true;
        private Theme t = Theme.DAY;
        private String link = "", phone = "", launchText = "", failText = "", stage = "idle", error = "";
        private int btState;
        private boolean opening, live, disconnectShown;
        private int phase = IDLE;
        private String titleText = "Android Auto", subText = "", prevSubText = "";
        private Typeface subFace = Ui.REGULAR, prevFace = Ui.REGULAR;
        private int subColor, prevColor, fillFrom, fillTo, borderFrom, borderTo;
        private float k = 1f; // 0..1 through the change in flight
        private float busyFrom, busyTo; // how far the spinner has replaced the chevron

        AutoCard(Context c) {
            super(c);
            setWillNotDraw(false);
            setClipChildren(false);
            Ui.press(this);
            setClickable(true);
            logo = cachedLogo;
            final Context app = c.getApplicationContext();
            Thread initThread = new Thread(() -> {
                boolean aaOk = AndroidAuto.installed(app);
                Bitmap bmp = cachedLogo;
                if (bmp == null) {
                    Bitmap src = BitmapFactory.decodeResource(app.getResources(), R.drawable.android_auto);
                    if (src != null) {
                        Bitmap half = Bitmap.createScaledBitmap(src, 64, 64, true); // in two steps, or it aliases
                        bmp = Bitmap.createScaledBitmap(half, 34, 34, true);
                        if (half != bmp) half.recycle();
                        src.recycle();
                        cachedLogo = bmp;
                    }
                }
                final Bitmap ready = bmp;
                post(() -> {
                    boolean dirty = false;
                    if (available != aaOk) {
                        available = aaOk;
                        if (phase == IDLE) {
                            subText = idleText();
                            dirty = true;
                        }
                    }
                    if (ready != null && logo != ready) {
                        logo = ready;
                        dirty = true;
                    }
                    if (dirty) invalidate();
                });
            }, "AaCardInit");
            initThread.setDaemon(true);
            initThread.start();
            chevron = c.getDrawable(R.drawable.ic_chevron).mutate();
            spinner = Ui.place(this, new SpinnerView(c), 295, 36, 18, 18);
            spinner.setAlpha(0f);
            disconnectBtn = Ui.place(this, new Btn(c).icon(R.drawable.ic_disconnect, 20), 274, 22, 44, 44);
            disconnectBtn.radius(14);
            disconnectBtn.colors(0xFFD93025, 0xFFB3261E, 0xFFFFFFFF);
            disconnectBtn.setContentDescription("Disconnect Android Auto");
            disconnectBtn.setVisibility(GONE);
            change.setDuration(300);
            change.setInterpolator(Ui.OUT);
            change.addUpdateListener(a -> {
                k = (float) a.getAnimatedValue();
                frame();
                invalidate();
            });
            subText = idleText();
            applyTheme(t);
        }

        private String idleText() {
            return available ? "Waiting for Bluetooth" : "AA receiver not installed";
        }

        boolean canDisconnect() {
            return !link.isEmpty() || opening;
        }

        boolean isDisconnectShown() {
            return disconnectShown;
        }

        void showDisconnect(boolean show) {
            removeCallbacks(hideDisconnect);
            boolean want = show && canDisconnect();
            if (want == disconnectShown) {
                if (want) postDelayed(hideDisconnect, 4000L);
                return;
            }
            disconnectShown = want;
            disconnectBtn.animate().cancel();
            disconnectBtn.setPivotX(22f);
            disconnectBtn.setPivotY(22f);
            if (want) {
                disconnectBtn.setVisibility(VISIBLE);
                disconnectBtn.setAlpha(0f);
                disconnectBtn.setScaleX(0.72f);
                disconnectBtn.setScaleY(0.72f);
                disconnectBtn.animate()
                        .alpha(1f).scaleX(1f).scaleY(1f)
                        .setDuration(180L).setInterpolator(Ui.OUT).withLayer()
                        .withEndAction(null)
                        .start();
                spinner.setVisibility(INVISIBLE);
                postDelayed(hideDisconnect, 4000L);
            } else {
                disconnectBtn.animate()
                        .alpha(0f).scaleX(0.72f).scaleY(0.72f)
                        .setDuration(140L).setInterpolator(Ui.IN).withLayer()
                        .withEndAction(() -> {
                            if (!disconnectShown) {
                                disconnectBtn.setVisibility(GONE);
                                spinner.setVisibility(VISIBLE);
                            }
                        })
                        .start();
            }
            invalidate();
        }

        void setBtState(int btState, String phone) {
            String nextPhone = phone == null ? "" : phone;
            if (this.btState == btState && this.phone.equals(nextPhone)) return;
            this.btState = btState;
            this.phone = nextPhone;
            refresh();
        }

        void setLink(String link, String phone) {
            String nextLink = link == null ? "" : link;
            String nextPhone = phone == null ? "" : phone;
            if (this.link.equals(nextLink) && this.phone.equals(nextPhone)) return;
            this.link = nextLink;
            this.phone = nextPhone;
            if (!nextLink.isEmpty()) failText = "";
            if (!canDisconnect() && isDisconnectShown()) showDisconnect(false);
            refresh();
        }

        void setOpening(boolean on, String status) {
            String nextLaunch = on && status != null ? status : "";
            if (opening == on && launchText.equals(nextLaunch)) return;
            opening = on;
            launchText = nextLaunch;
            if (on) failText = "";
            refresh();
        }

        void setFail(String message) {
            String nextFail = message == null ? "" : message;
            if (failText.equals(nextFail)) return;
            failText = nextFail;
            refresh();
        }

        void setStage(String stage, String error) {
            String nextStage = stage == null ? "idle" : stage;
            String nextErr = error == null ? "" : error;
            if (this.stage.equals(nextStage) && this.error.equals(nextErr)) return;
            this.stage = nextStage;
            this.error = nextErr;
            refresh();
        }

        void setLive(boolean on) {
            live = on;
            spinner.setRunning(live && busyTo > 0f, busyTo > 0f);
        }

        private static String stageText(String st, String fallback) {
            if ("bt_waking".equals(st)) return "Waking Bluetooth\u2026";
            if ("softap".equals(st)) return "Starting hotspot\u2026";
            if ("tcp_wait".equals(st)) return "Waiting for phone Wi-Fi\u2026";
            if ("tls".equals(st)) return "Handshaking\u2026";
            return fallback;
        }

        private static String errorText(String err) {
            if (err == null || err.isEmpty()) return "";
            if ("softap_failed".equals(err)) return "Hotspot failed \u00b7 Tap retry";
            if ("tcp_timeout".equals(err)) return "Phone didn\u2019t join Wi-Fi \u00b7 Tap retry";
            if ("session_failed".equals(err)) return "Session error \u00b7 Tap retry";
            return err;
        }

        /** Works out the look the card should have and, if it is a new one, moves to it. */
        private void refresh() {
            boolean connected = !link.isEmpty() && !link.equals(AndroidAuto.CONNECTING);
            boolean connecting = link.equals(AndroidAuto.CONNECTING);
            String stageErr = !failText.isEmpty() ? failText : errorText(error);
            int next = connected ? CONNECTED
                    : connecting ? CONNECTING
                    : opening ? OPENING
                    : !stageErr.isEmpty() ? FAILED
                    : btState == 1 ? BT_CONNECTING
                    : btState >= 2 ? BT_READY
                    : IDLE;
            String nextTitle = AndroidAuto.title(link);
            String nextSub;
            switch (next) {
                case CONNECTED:
                    String how = AndroidAuto.how(link);
                    nextSub = !phone.isEmpty() ? "Connected \u00b7 " + phone
                            : how.isEmpty() ? "Connected" : "Connected \u00b7 " + how;
                    break;
                case CONNECTING:
                    nextSub = stageText(stage, !phone.isEmpty() ? "Connecting " + phone + "\u2026" : "Connecting phone\u2026");
                    break;
                case OPENING:
                    nextSub = !launchText.isEmpty() ? launchText : stageText(stage, "Starting link\u2026");
                    break;
                case FAILED:
                    nextSub = stageErr;
                    break;
                case BT_CONNECTING:
                    nextSub = "Connecting Bluetooth\u2026";
                    break;
                case BT_READY:
                    nextSub = !phone.isEmpty() ? phone + " \u00b7 Tap to connect" : "Bluetooth ready \u00b7 Tap to connect";
                    break;
                default:
                    nextSub = idleText();
            }
            int maxTextW = disconnectShown ? 178 : 198;
            String fittedTitle = Ui.fit(nextTitle, title, maxTextW);
            sub.setTypeface(next == IDLE ? Ui.REGULAR : Ui.MEDIUM);
            String fitted = Ui.fit(nextSub, sub, maxTextW);
            if (next == phase && fittedTitle.equals(titleText) && fitted.equals(subText)) return;
            // the next change starts from what is on screen now
            fillFrom = Ui.lerpColor(fillFrom, fillTo, k);
            borderFrom = Ui.lerpColor(borderFrom, borderTo, k);
            busyFrom = busyFrom + (busyTo - busyFrom) * k;
            boolean textChanged = !fitted.equals(subText);
            if (textChanged) {
                prevSubText = subText;
                prevFace = subFace;
                prevColor = subColor;
            }
            phase = next;
            titleText = fittedTitle;
            subText = fitted;
            targets();
            setContentDescription(titleText + ", " + subText);
            change.cancel();
            if (isShown()) {
                k = 0f;
                change.start();
            } else {
                k = 1f;
                prevSubText = "";
                busyFrom = busyTo;
                fillFrom = fillTo;
                borderFrom = borderTo;
                frame();
                invalidate();
            }
            spinner.setRunning(live && busyTo > 0f, busyTo > 0f);
        }

        /** The colours and spinner the current look ends with. */
        private void targets() {
            boolean connected = phase == CONNECTED;
            fillTo = connected ? t.greenCard : t.surface;
            borderTo = connected ? t.greenBorder : t.hairline;
            subColor = connected ? greenCardInk(t) : phase == FAILED ? amberStatusInk(t) : phase == IDLE ? t.ink2 : t.accent;
            subFace = phase == IDLE ? Ui.REGULAR : Ui.MEDIUM;
            busyTo = (phase == OPENING || phase == CONNECTING || phase == BT_CONNECTING) ? 1f : 0f;
        }

        /** Applies the point k of the change to the card and the spinner. */
        private void frame() {
            card.fill(Ui.lerpColor(fillFrom, fillTo, k)).border(Ui.lerpColor(borderFrom, borderTo, k));
            float busy = busyFrom + (busyTo - busyFrom) * k;
            spinner.setAlpha(busy);
            chevron.setAlpha(Math.round(255 * (1f - busy)));
        }

        @Override public void applyTheme(Theme theme) {
            t = theme;
            title.setColor(t.ink);
            chevron.setTint(t.ink3);
            spinner.applyTheme(t);
            change.cancel(); // a change of palette mid-step simply finishes the step
            k = 1f;
            prevSubText = "";
            targets();
            fillFrom = fillTo;
            borderFrom = borderTo;
            busyFrom = busyTo;
            card.theme(t);
            frame();
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(hideDisconnect);
            change.cancel();
            k = 1f;
            super.onDetachedFromWindow();
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xFFFFFFFF);
            c.drawCircle(46, 44, 26, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1);
            paint.setColor(t.hairline);
            c.drawCircle(46, 44, 25.5f, paint);
            if (logo != null && !logo.isRecycled()) c.drawBitmap(logo, 29, 27, logoPaint);
            c.drawText(titleText, 88, 40, title);
            if (k >= 1f) {
                drawSub(c, subText, subFace, subColor, 1f, 0f);
            } else {
                if (!prevSubText.isEmpty()) drawSub(c, prevSubText, prevFace, prevColor, 1f - Math.min(1f, k * 2.5f), -6f * k);
                drawSub(c, subText, subFace, subColor, Math.max(0f, (k - .15f) / .85f), 6f * (1f - k));
            }
            int a = chevron.getAlpha();
            if (a > 0 && !isDisconnectShown()) {
                chevron.setBounds(295, 36, 313, 54);
                chevron.draw(c);
            }
        }

        private void drawSub(Canvas c, String text, Typeface face, int color, float alpha, float dy) {
            sub.setTypeface(face);
            sub.setColor(Theme.alpha(color, alpha));
            c.drawText(text, 88, 63 + dy, sub);
        }
    }

    /**
     * 18 px activity indicator, the twelve-spoke kind: drawn once, with a tail that fades behind the
     * lit spoke. Rotates smoothly at 60 fps via Choreographer's frame callback on its rotation property,
     * so the render thread applies the turn with no view invalidations, and stops cleanly when hidden or detached.
     */
    private static final class SpinnerView extends View {
        private static final int SPOKES = 12;
        private static final long PERIOD_MS = 900L;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float[] line = new float[SPOKES * 4];
        private int color = 0xFF007AFF;
        private boolean running, attached, viewVisible, choreoActive, keepAngleOnPause;
        private long startMs;
        private float pausedAngle;
        private final Choreographer.FrameCallback frame = new Choreographer.FrameCallback() {
            @Override public void doFrame(long frameTimeNanos) {
                if (!choreoActive || !running || !attached || !viewVisible) {
                    choreoActive = false;
                    return;
                }
                long elapsed = SystemClock.uptimeMillis() - startMs;
                setRotation((pausedAngle + (elapsed % PERIOD_MS) * (360f / PERIOD_MS)) % 360f);
                Choreographer.getInstance().postFrameCallback(this);
            }
        };

        SpinnerView(Context c) {
            super(c);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            for (int i = 0; i < SPOKES; i++) { // spoke 0 is at the top, the others follow it anticlockwise
                double a = Math.toRadians(-i * 360.0 / SPOKES);
                float sin = (float) Math.sin(a), cos = (float) Math.cos(a);
                line[i * 4] = 9 + sin * 4.5f;
                line[i * 4 + 1] = 9 - cos * 4.5f;
                line[i * 4 + 2] = 9 + sin * 8f;
                line[i * 4 + 3] = 9 - cos * 8f;
            }
        }

        @Override public boolean hasOverlappingRendering() {
            return false;
        }

        void applyTheme(Theme t) {
            color = t.accent;
            invalidate();
        }

        void setRunning(boolean on, boolean keepAngle) {
            keepAngleOnPause = keepAngle;
            if (on == running) {
                if (!on && !keepAngle && getRotation() != 0f) {
                    pausedAngle = 0f;
                    setRotation(0f);
                }
                return;
            }
            running = on;
            syncAnim();
        }

        private void syncAnim() {
            boolean active = running && attached && viewVisible;
            if (active == choreoActive) return;
            choreoActive = active;
            Choreographer ch = Choreographer.getInstance();
            ch.removeFrameCallback(frame);
            if (active) {
                startMs = SystemClock.uptimeMillis();
                ch.postFrameCallback(frame);
            } else if (!running) {
                if (keepAngleOnPause) {
                    pausedAngle = getRotation();
                } else {
                    pausedAngle = 0f;
                    if (getRotation() != 0f) setRotation(0f);
                }
            }
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            attached = true;
            viewVisible = isShown() && getWindowVisibility() == VISIBLE;
            syncAnim();
        }

        @Override public void onVisibilityAggregated(boolean isVisible) {
            super.onVisibilityAggregated(isVisible);
            viewVisible = isVisible;
            syncAnim();
        }

        @Override protected void onDetachedFromWindow() {
            attached = false;
            viewVisible = false;
            syncAnim();
            super.onDetachedFromWindow();
        }

        @Override protected void onDraw(Canvas c) {
            for (int i = 0; i < SPOKES; i++) {
                paint.setColor(Theme.alpha(color, 1f - i * .07f));
                c.drawLine(line[i * 4], line[i * 4 + 1], line[i * 4 + 2], line[i * 4 + 3], paint);
            }
        }
    }

    /**
     * What is playing: its cover (or an icon for the source), the title, the seek bar when the track has a
     * length, and the buttons. The cover is a 96 px square made once (NowPlaying) and drawn through a
     * shader, so a frame allocates nothing; the seek bar is a view of its own that redraws only itself.
     */
    private static final class MediaCard extends FrameLayout implements Theme.Themed {
        private static final int ART = 52, ART_X = 19, ART_Y = 34, TEXT_X = ART_X + ART + 12;
        private static final long SKIP_HINT_MS = 2500L;
        private final CardDrawable card = new CardDrawable(22);
        private final TextPaint eyebrow = Ui.text(Ui.BOLD, 12.5f, .06f), title = Ui.text(Ui.BOLD, 19, -.01f),
                sub = Ui.text(Ui.REGULAR, 14.5f);
        private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint prevThumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint thumbBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF thumb = new RectF(ART_X, ART_Y, ART_X + ART, ART_Y + ART);
        private final RectF thumbBorder = new RectF(ART_X + 0.5f, ART_Y + 0.5f, ART_X + ART - 0.5f, ART_Y + ART - 0.5f);
        private final RectF eyebrowClip = new RectF(17, 6, 290, 29);
        private final RectF textClip = new RectF(TEXT_X - 2, 29, 316, 90);
        private final Matrix thumbMatrix = new Matrix();
        private final Drawable iconRadio, iconMusic, iconVideo, iconAa;
        private Drawable fallback, prevFallback;
        private Bitmap currentThumbBmp, prevThumbBmp;
        private int eyebrowColor, titleColor, subColor, thumbFill, thumbBorderColor;
        private String artKey = "";
        private boolean hasArt, prevHasArt, boundOnce, cancelingArt;
        final EqView eq;
        final Btn prev, toggle, next;
        private final Btn[] pills;
        final ProgressView progress;
        private String source = "NOW PLAYING", titleText = "", subText = "";
        private String prevSource = "", prevTitle = "", prevSub = "";
        private final ValueAnimator textAnim = ValueAnimator.ofFloat(0f, 1f);
        private final ValueAnimator artAnim = ValueAnimator.ofFloat(0f, 1f);
        private float textAnimT = 1f, artAnimT = 1f;
        private int textSlideDir, pendingSkipDir;
        private long lastSkipTapMs;
        private boolean playing, controls = true;
        private int lastPillsY = 98;

        MediaCard(Context c) {
            super(c);
            setWillNotDraw(false);
            setClipChildren(false);
            setClickable(true);
            setSoundEffectsEnabled(false);
            thumbBorderPaint.setStyle(Paint.Style.STROKE);
            thumbBorderPaint.setStrokeWidth(1f);
            iconRadio = c.getDrawable(R.drawable.ic_radio).mutate();
            iconMusic = c.getDrawable(R.drawable.ic_music).mutate();
            iconVideo = c.getDrawable(R.drawable.ic_video).mutate();
            iconAa = c.getDrawable(R.drawable.ic_aa).mutate();
            fallback = iconMusic;
            eq = Ui.place(this, new SmoothEqView(c), 298, 14, 15, 14);
            progress = Ui.place(this, new ProgressView(c), 9, 92, 314, 36);
            progress.setVisibility(GONE);
            prev = pill(c, R.drawable.ic_prev, 19, 94);
            toggle = pill(c, R.drawable.ic_play, 123, 86);
            next = pill(c, R.drawable.ic_next, 219, 94);
            prev.setContentDescription("Previous");
            toggle.setContentDescription("Play or pause");
            next.setContentDescription("Next");
            pills = new Btn[]{prev, toggle, next};

            textAnim.setDuration(280);
            textAnim.setInterpolator(Ui.OUT);
            textAnim.addUpdateListener(a -> {
                textAnimT = (float) a.getAnimatedValue();
                invalidate();
            });
            textAnim.addListener(new AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(Animator animation) {
                    prevSource = "";
                    prevTitle = "";
                    prevSub = "";
                }
            });

            artAnim.setDuration(300);
            artAnim.setInterpolator(Ui.OUT);
            artAnim.addUpdateListener(a -> {
                artAnimT = (float) a.getAnimatedValue();
                invalidate();
            });
            artAnim.addListener(new AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(Animator animation) {
                    if (!cancelingArt) clearPrevArt();
                }
            });

            applyTheme(Theme.DAY);
        }

        void hintDirection(int dir) {
            pendingSkipDir = dir;
            lastSkipTapMs = SystemClock.uptimeMillis();
        }

        private Btn pill(Context c, int icon, int x, int w) {
            return Ui.place(this, new Btn(c).icon(icon, 28), x, 98, w, 56);
        }

        private void cancelArtAnim() {
            cancelingArt = true;
            artAnim.cancel();
            cancelingArt = false;
        }

        private void clearPrevArt() {
            prevHasArt = false;
            prevThumbBmp = null;
            prevFallback = null;
            prevThumbPaint.setShader(null);
        }

        private void applyCurrentArt(Bitmap bmp, boolean artPresent, Drawable nextFallback) {
            currentThumbBmp = bmp;
            hasArt = artPresent && bmp != null && !bmp.isRecycled();
            fallback = nextFallback;
            if (hasArt) {
                BitmapShader shader = new BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                float k = ART / (float) bmp.getWidth();
                thumbMatrix.setScale(k, k);
                thumbMatrix.postTranslate(ART_X, ART_Y);
                shader.setLocalMatrix(thumbMatrix);
                thumbPaint.setShader(shader);
            } else {
                thumbPaint.setShader(null);
            }
        }

        void set(HomeState.Media m, boolean animate) {
            if (m == null) return;
            String nextSource = "com.nwd.radio".equals(m.source) ? "FM RADIO"
                    : "com.nwd.android.music.ui".equals(m.source) ? "LOCAL MUSIC"
                    : "com.nwd.android.video.ui".equals(m.source) ? "VIDEO"
                    : AndroidAuto.PACKAGE.equals(m.source) ? (!m.aaApp.isEmpty()
                            ? Ui.fit(m.aaApp.toUpperCase(Locale.ROOT) + " \u00b7 AA", eyebrow, 271)
                            : "ANDROID AUTO")
                    : !m.source.isEmpty() ? Ui.fit(NowPlaying.appName(getContext(), m.source).toUpperCase(Locale.ROOT), eyebrow, 271)
                    : "BLUETOOTH";
            String nextTitle = Ui.fit(m.title, title, 332 - TEXT_X - 19);
            String nextSub = Ui.fit(m.artist, sub, 332 - TEXT_X - 19);
            Drawable nextFallback = "com.nwd.radio".equals(m.source) ? iconRadio
                    : "com.nwd.android.video.ui".equals(m.source) ? iconVideo
                    : AndroidAuto.PACKAGE.equals(m.source) ? iconAa
                    : iconMusic;

            if (hasArt && (currentThumbBmp == null || currentThumbBmp.isRecycled())) {
                hasArt = false;
                currentThumbBmp = null;
                thumbPaint.setShader(null);
            }
            boolean artDirty = !m.art.equals(artKey) || (!hasArt && !m.art.isEmpty());
            Bitmap nextBmp = currentThumbBmp;
            boolean nextHasArt = hasArt;
            if (artDirty) {
                artKey = m.art;
                nextBmp = NowPlaying.art(artKey);
                nextHasArt = nextBmp != null && !nextBmp.isRecycled();
            }

            boolean shownNow = animate && boundOnce && isShown();
            boolean textChanged = !nextTitle.equals(titleText) || !nextSub.equals(subText) || !nextSource.equals(source);
            if (textChanged) {
                textAnim.cancel();
                if (shownNow) {
                    prevSource = source;
                    prevTitle = titleText;
                    prevSub = subText;
                    source = nextSource;
                    titleText = nextTitle;
                    subText = nextSub;
                    if (SystemClock.uptimeMillis() - lastSkipTapMs <= SKIP_HINT_MS) {
                        textSlideDir = pendingSkipDir;
                        lastSkipTapMs = 0L;
                    } else {
                        textSlideDir = 0;
                    }
                    textAnimT = 0f;
                    textAnim.start();
                } else {
                    prevSource = "";
                    prevTitle = "";
                    prevSub = "";
                    source = nextSource;
                    titleText = nextTitle;
                    subText = nextSub;
                    textAnimT = 1f;
                }
            } else if (!shownNow && textAnimT < 1f) {
                textAnim.cancel();
                prevSource = "";
                prevTitle = "";
                prevSub = "";
                textAnimT = 1f;
            }

            boolean artChanged = nextBmp != currentThumbBmp || (nextBmp == null && nextFallback != fallback);
            if (artChanged) {
                cancelArtAnim();
                if (shownNow) {
                    prevHasArt = hasArt;
                    prevThumbBmp = currentThumbBmp;
                    prevFallback = fallback;
                    prevThumbPaint.setShader(thumbPaint.getShader());
                    applyCurrentArt(nextBmp, nextHasArt, nextFallback);
                    artAnimT = 0f;
                    artAnim.start();
                } else {
                    clearPrevArt();
                    applyCurrentArt(nextBmp, nextHasArt, nextFallback);
                    artAnimT = 1f;
                }
            } else if (!shownNow && artAnimT < 1f) {
                cancelArtAnim();
                clearPrevArt();
                artAnimT = 1f;
            }

            boundOnce = true;
            controls = m.controls;
            if (playing != m.playing) {
                playing = m.playing;
                toggle.iconDrawable(playing ? R.drawable.ic_pause : R.drawable.ic_play);
            }
            boolean bar = controls && m.hasProgress();
            lastPillsY = bar ? 132 : 98;
            for (Btn b : pills) {
                b.setVisibility(controls ? VISIBLE : GONE);
            }
            Ui.move(prev, 19, lastPillsY, 92, 56);
            Ui.move(toggle, 123, lastPillsY, 86, 56);
            Ui.move(next, 219, lastPillsY, 92, 56);
            progress.setVisibility(bar ? VISIBLE : GONE);
            if (bar) progress.set(m);
            invalidate();
        }

        @Override public boolean hasOverlappingRendering() {
            return false;
        }

        @Override public void applyTheme(Theme t) {
            card.theme(t);
            eyebrowColor = t.ink3;
            titleColor = t.ink;
            subColor = t.ink2;
            eyebrow.setColor(eyebrowColor);
            title.setColor(titleColor);
            sub.setColor(subColor);
            eq.setColor(t.accent);
            thumbFill = t.fill;
            thumbBorderColor = t.hairline;
            iconRadio.setTint(t.ink3);
            iconMusic.setTint(t.ink3);
            iconVideo.setTint(t.ink3);
            iconAa.setTint(t.ink3);
            progress.applyTheme(t);
            for (Btn b : pills) b.colors(t.fill, t.fillActive, t.ink);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDetachedFromWindow() {
            textAnim.cancel();
            prevSource = "";
            prevTitle = "";
            prevSub = "";
            textAnimT = 1f;
            cancelArtAnim();
            clearPrevArt();
            artAnimT = 1f;
            super.onDetachedFromWindow();
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            drawEyebrow(c);
            drawArt(c);
            drawTitleAndSub(c);
        }

        private void drawEyebrow(Canvas c) {
            if (textAnimT < 1f && !prevSource.equals(source)) {
                c.save();
                c.clipRect(eyebrowClip);
                float outA = Ui.clamp(1f - textAnimT * 2f, 0f, 1f);
                float inA = Ui.clamp((textAnimT - 0.2f) / 0.8f, 0f, 1f);
                if (outA > 0.01f && !prevSource.isEmpty()) {
                    eyebrow.setAlpha(Math.round(Color.alpha(eyebrowColor) * outA));
                    c.drawText(prevSource, 19, 24, eyebrow);
                }
                if (inA > 0.01f && !source.isEmpty()) {
                    eyebrow.setAlpha(Math.round(Color.alpha(eyebrowColor) * inA));
                    c.drawText(source, 19, 24, eyebrow);
                }
                eyebrow.setColor(eyebrowColor);
                c.restore();
            } else {
                c.drawText(source, 19, 24, eyebrow);
            }
        }

        private void drawTitleAndSub(Canvas c) {
            if (textAnimT >= 1f) {
                c.drawText(titleText, TEXT_X, 56, title);
                c.drawText(subText, TEXT_X, 77, sub);
                return;
            }
            c.save();
            c.clipRect(textClip);
            float outA = Ui.clamp(1f - textAnimT * 1.9f, 0f, 1f);
            float inA = Ui.clamp((textAnimT - 0.15f) / 0.85f, 0f, 1f);
            float outDx, inDx, outDy, inDy;
            if (textSlideDir != 0) {
                outDx = -textSlideDir * 14f * textAnimT;
                inDx = textSlideDir * 14f * (1f - textAnimT);
                outDy = 0f;
                inDy = 0f;
            } else {
                outDx = 0f;
                inDx = 0f;
                outDy = -7f * textAnimT;
                inDy = 8f * (1f - textAnimT);
            }
            if (outA > 0.01f) {
                if (!prevTitle.isEmpty()) {
                    title.setAlpha(Math.round(Color.alpha(titleColor) * outA));
                    c.drawText(prevTitle, TEXT_X + outDx, 56 + outDy, title);
                }
                if (!prevSub.isEmpty()) {
                    sub.setAlpha(Math.round(Color.alpha(subColor) * outA));
                    c.drawText(prevSub, TEXT_X + outDx, 77 + outDy, sub);
                }
            }
            if (inA > 0.01f) {
                if (!titleText.isEmpty()) {
                    title.setAlpha(Math.round(Color.alpha(titleColor) * inA));
                    c.drawText(titleText, TEXT_X + inDx, 56 + inDy, title);
                }
                if (!subText.isEmpty()) {
                    sub.setAlpha(Math.round(Color.alpha(subColor) * inA));
                    c.drawText(subText, TEXT_X + inDx, 77 + inDy, sub);
                }
            }
            title.setColor(titleColor);
            sub.setColor(subColor);
            c.restore();
        }

        private void drawArt(Canvas c) {
            boolean curOk = hasArt && currentThumbBmp != null && !currentThumbBmp.isRecycled();
            boolean prevOk = prevHasArt && prevThumbBmp != null && !prevThumbBmp.isRecycled();
            int cx = ART_X + ART / 2, cy = ART_Y + ART / 2;
            if (artAnimT < 1f) {
                float outA = (curOk && prevOk) ? 1f : (1f - artAnimT);
                if (outA > 0.01f) {
                    drawThumb(c, prevOk, prevThumbPaint, prevFallback, outA, 1f, cx, cy);
                }
                float inScale = 0.96f + 0.04f * artAnimT;
                drawThumb(c, curOk, thumbPaint, fallback, artAnimT, inScale, cx, cy);
                if (curOk || prevOk) {
                    float borderA = (curOk && prevOk) ? 1f : curOk ? artAnimT : (1f - artAnimT);
                    thumbBorderPaint.setColor(Theme.alpha(thumbBorderColor, borderA));
                    c.drawRoundRect(thumbBorder, 10.5f, 10.5f, thumbBorderPaint);
                }
                thumbPaint.setAlpha(255);
                prevThumbPaint.setAlpha(255);
            } else {
                drawThumb(c, curOk, thumbPaint, fallback, 1f, 1f, cx, cy);
                if (curOk) {
                    thumbBorderPaint.setColor(thumbBorderColor);
                    c.drawRoundRect(thumbBorder, 10.5f, 10.5f, thumbBorderPaint);
                }
            }
        }

        private void drawThumb(Canvas c, boolean hasBmp, Paint paint, Drawable icon,
                               float alpha, float scale, int cx, int cy) {
            boolean scaled = scale < 0.999f;
            if (scaled) {
                c.save();
                c.scale(scale, scale, cx, cy);
            }
            if (hasBmp) {
                paint.setColor(0xFFFFFFFF); // the fallback's translucent fill would otherwise tint the cover
                paint.setAlpha(Math.round(255 * alpha));
                c.drawRoundRect(thumb, 11, 11, paint);
            } else {
                paint.setShader(null);
                paint.setColor(Theme.alpha(thumbFill, alpha));
                c.drawRoundRect(thumb, 11, 11, paint);
                if (icon != null) {
                    icon.setAlpha(Math.round(255 * alpha));
                    icon.setBounds(cx - 13, cy - 13, cx + 13, cy + 13);
                    icon.draw(c);
                    icon.setAlpha(255);
                }
            }
            if (scaled) c.restore();
        }
    }

    /**
     * The seek bar: a 4 px track, the part played, and (when the player takes seeks) a small thumb that grows
     * under a finger. Times sit under the ends. While the track plays it redraws itself twice a second, only
     * while it is seen; the position is worked out from the player's own clock, so nothing is polled.
     */
    private static final class ProgressView extends View {
        interface Listener { void seek(long ms); }

        private static final int INSET = 10, TRACK_Y = 10;
        Listener listener;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final TextPaint times = Ui.text(Ui.MEDIUM, 12);
        private int track, played, ink3;
        private HomeState.Media m;
        private boolean running, attached, dragging;
        private long dragMs, shownElapsed = -1, shownLeft = -1;
        private String elapsedText = "0:00", leftText = "-0:00";
        private final Runnable beat = new Runnable() {
            @Override public void run() {
                if (!running || !attached || !isShown()) return;
                invalidate();
                postDelayed(this, 500);
            }
        };

        ProgressView(Context c) {
            super(c);
            times.setFontFeatureSettings("tnum"); // equal-width digits: the times do not shimmy
            setSoundEffectsEnabled(false);
        }

        void applyTheme(Theme t) {
            track = t.fillActive;
            played = t.accent;
            ink3 = t.ink3;
            times.setColor(t.ink3);
            invalidate();
        }

        void set(HomeState.Media media) {
            m = media;
            invalidate();
        }

        void setRunning(boolean on) {
            if (running == on) return;
            running = on;
            removeCallbacks(beat);
            if (on && attached && isShown()) postDelayed(beat, 500);
            invalidate();
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            attached = true;
            if (running && isShown()) postDelayed(beat, 500);
        }

        @Override protected void onDetachedFromWindow() {
            attached = false;
            removeCallbacks(beat);
            super.onDetachedFromWindow();
        }

        @Override public void onVisibilityAggregated(boolean visible) {
            super.onVisibilityAggregated(visible);
            removeCallbacks(beat);
            if (visible && running && attached) postDelayed(beat, 500);
        }

        private float trackW() {
            return getWidth() - 2f * INSET;
        }

        @Override protected void onDraw(Canvas c) {
            HomeState.Media media = m;
            if (media == null || media.duration <= 0) return;
            long pos = dragging ? dragMs : media.positionAt(SystemClock.elapsedRealtime());
            float f = Math.max(0f, Math.min(1f, pos / (float) media.duration)), w = trackW();
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(track);
            r.set(INSET, TRACK_Y - 2, INSET + w, TRACK_Y + 2);
            c.drawRoundRect(r, 2, 2, paint);
            paint.setColor(played);
            r.right = INSET + w * f;
            if (r.right - r.left >= 4f) c.drawRoundRect(r, 2, 2, paint);
            if (media.seekable) {
                float x = INSET + w * f, rad = dragging ? 8f : 6f;
                paint.setColor(0x14000000);
                c.drawCircle(x, TRACK_Y + 1f, rad + 1.5f, paint);
                paint.setColor(0xFFFFFFFF);
                c.drawCircle(x, TRACK_Y, rad, paint);
            }
            long rem = Math.max(0L, media.duration - pos);
            long e = pos / 1000, left = rem / 1000;
            if (e != shownElapsed) {
                shownElapsed = e;
                elapsedText = Ui.duration(pos);
            }
            if (left != shownLeft) {
                shownLeft = left;
                leftText = media.duration > 0 ? "-" + Ui.duration(rem + 999) : "";
            }
            times.setTextAlign(Paint.Align.LEFT);
            c.drawText(elapsedText, INSET, 29, times);
            times.setTextAlign(Paint.Align.RIGHT);
            c.drawText(leftText, INSET + w, 29, times);
        }

        private long msAt(MotionEvent e) {
            float f = Math.max(0f, Math.min(1f, (e.getX() - INSET) / Math.max(1f, trackW())));
            return (long) (f * m.duration);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (m == null || !m.seekable || m.duration <= 0) return false; // the card behind takes the tap
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    dragging = true;
                    getParent().requestDisallowInterceptTouchEvent(true);
                    dragMs = msAt(e);
                    invalidate();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (dragging) {
                        dragMs = msAt(e);
                        invalidate();
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (dragging) {
                        dragging = false;
                        if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                            dragMs = msAt(e);
                            // Where the finger let go is where the bar stays until the player says otherwise
                            m = new HomeState.Media(m.title, m.artist, m.source, m.playing, m.controls, m.art, m.duration,
                                    dragMs, SystemClock.elapsedRealtime(), m.speed, m.seekable, m.aaApp);
                            if (listener != null) listener.seek(dragMs);
                        }
                        invalidate();
                    }
                    return true;
            }
            return true;
        }
    }

    private final class CallCard extends FrameLayout implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(22);
        private final TextPaint initials = Ui.text(Ui.BOLD, 17), name = Ui.text(Ui.BOLD, 17), time = Ui.text(Ui.BOLD, 13);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint photoPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Matrix photoMatrix = new Matrix();
        private final Drawable person;
        final Btn hangUp;
        private CallInfo info;
        private Bitmap photoBmp;
        private BitmapShader photoShader;
        private String nameText = "", timeText = "";
        private int avatarFill, accentSoft, hairline;
        private final Runnable tick = new Runnable() {
            @Override public void run() {
                if (info == null || info.phase != CallInfo.ACTIVE || !isShown()) return;
                refresh();
                postDelayed(this, 1000 - (SystemClock.elapsedRealtime() - info.talkingSince) % 1000);
            }
        };

        CallCard(Context c) {
            super(c);
            setWillNotDraw(false);
            setClipChildren(false);
            setClickable(true);
            setSoundEffectsEnabled(false);
            person = c.getDrawable(R.drawable.ic_phone).mutate();
            initials.setTextAlign(Paint.Align.CENTER);
            hangUp = Ui.place(this, new Btn(c).icon(R.drawable.ic_hangup, 28), 252, 20, 64, 64);
            hangUp.setContentDescription("Hang up");
            applyTheme(Theme.DAY);
        }

        void set(CallInfo i) {
            removeCallbacks(tick);
            info = i;
            if (i == null) {
                photoBmp = null;
                photoShader = null;
                photoPaint.setShader(null);
                return;
            }
            if (i.photo != photoBmp) {
                photoBmp = i.photo;
                if (photoBmp != null) {
                    float scale = 44f / Math.min(photoBmp.getWidth(), photoBmp.getHeight());
                    photoMatrix.setScale(scale, scale);
                    photoMatrix.postTranslate(41f - photoBmp.getWidth() * scale * 0.5f,
                            52f - photoBmp.getHeight() * scale * 0.5f);
                    photoShader = new BitmapShader(photoBmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                    photoShader.setLocalMatrix(photoMatrix);
                    photoPaint.setShader(photoShader);
                } else {
                    photoShader = null;
                    photoPaint.setShader(null);
                }
            }
            nameText = Ui.fit(i.cardTitle(), name, 164);
            refresh();
            invalidate();
            if (i.phase == CallInfo.ACTIVE) postDelayed(tick, 1000);
        }

        private void refresh() {
            String text = info.phase == CallInfo.INCOMING ? "Incoming call" : info.phase == CallInfo.OUTGOING ? "Calling…"
                    : info.talkingSince > 0 ? Ui.duration(SystemClock.elapsedRealtime() - info.talkingSince) : "In call";
            if (!text.equals(timeText)) {
                timeText = text;
                invalidate(77, 54, 250, 78);
            }
            invalidate(77, 30, 250, 54);
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (info != null && info.phase == CallInfo.ACTIVE) postDelayed(tick, 1000);
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(tick);
            super.onDetachedFromWindow();
        }

        @Override public boolean hasOverlappingRendering() {
            return false;
        }

        @Override public void applyTheme(Theme t) {
            card.theme(t).fill(t.greenCard).border(t.greenBorder);
            avatarFill = t.surface;
            accentSoft = Theme.over(t.accentSoft, t.surface);
            hairline = t.hairline;
            initials.setColor(avatarInitialsInk(t));
            name.setColor(t.ink);
            time.setColor(greenCardInk(t));
            person.setTint(t.ink2);
            hangUp.colors(0xFFD64545, 0xFFB93A3A, 0xFFFFFFFF);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            boolean hasPhoto = info != null && info.photo != null && photoShader != null;
            boolean hasInitials = !hasPhoto && info != null && !info.initials.isEmpty();
            if (hasPhoto) {
                c.drawCircle(41, 52, 22, photoPaint);
            } else {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(hasInitials ? accentSoft : avatarFill);
                c.drawCircle(41, 52, 22, paint);
            }
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1);
            paint.setColor(hairline);
            c.drawCircle(41, 52, 21.5f, paint);
            if (hasInitials) {
                c.drawText(info.initials, 41, 52 + 6f, initials);
            } else if (!hasPhoto) {
                person.setBounds(30, 41, 52, 63);
                person.draw(c);
            }
            c.drawText(nameText, 77, 49, name);
            c.drawText(timeText, 77, 66, time);
        }
    }

    /**
     * The bottom card as pages: the trip computer, and while navigation runs, the next maneuver. Swipe sideways to
     * change page (the pages slide a little and cross-fade, a row of dots at the bottom says which). Close to a
     * maneuver it turns to the navigation page by itself and turns back afterwards, but never within a few seconds of
     * the driver's own swipe.
     */
    private static final class Pager extends FrameLayout {
        static final float AUTO_NEAR_M = 300f, AUTO_FAR_M = 360f;
        static final long USER_HOLD_MS = 6000L;
        private View first, second;
        private final Dots dots;
        private final int slop;
        private float pos, downX, downY, startPos;
        private boolean dragging, navOn, wantNav, pendingAuto;
        private long lastUserMs = -100_000L;
        private ValueAnimator anim;
        private final Runnable recheck = this::evaluateAuto;
        private NavFeed.NavInfo info;

        Pager(Context c) {
            super(c);
            slop = ViewConfiguration.get(c).getScaledTouchSlop();
            dots = new Dots(c);
            dots.setVisibility(GONE);
            setClipChildren(false);
        }

        void setPages(View a, View b) {
            first = a;
            second = b;
            addView(a, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
            addView(b, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
            LayoutParams lp = new LayoutParams(LayoutParams.MATCH_PARENT, 14);
            lp.gravity = android.view.Gravity.BOTTOM;
            addView(dots, lp);
            apply();
        }

        void navOn(boolean on, NavFeed.NavInfo i) {
            info = i;
            if (on != navOn) {
                navOn = on;
                dots.setVisibility(on ? VISIBLE : GONE);
                if (!on) {
                    wantNav = false;
                    pendingAuto = false;
                    goTo(0f, true);
                } else {
                    // Show active navigation immediately even while parked / before pulling off.
                    wantNav = true;
                    pendingAuto = false;
                    goTo(1f, !isAttachedToWindow());
                }
            }
            if (on) evaluateAuto();
        }

        private void evaluateAuto() {
            removeCallbacks(recheck);
            if (!navOn || info == null) return;
            Maneuver m = Maneuver.of(info);
            boolean close = info.distanceMeters >= 0 && m.kind != Maneuver.Kind.STRAIGHT
                    && info.distanceMeters <= AUTO_NEAR_M;
            if (close && !wantNav) {
                wantNav = true;
                pendingAuto = true;
            }
            if (pendingAuto) {
                long idle = SystemClock.elapsedRealtime() - lastUserMs;
                if (dragging || idle < USER_HOLD_MS) {
                    postDelayed(recheck, Math.max(300L, USER_HOLD_MS - idle + 50L)); // do not fight the driver's swipe
                } else {
                    pendingAuto = false;
                    goTo(wantNav ? 1f : 0f, false);
                }
            }
        }

        private void setPageLayers(int layerType) {
            if (first != null && first.getLayerType() != layerType) first.setLayerType(layerType, null);
            if (second != null && second.getLayerType() != layerType) second.setLayerType(layerType, null);
        }

        void goTo(float target, boolean immediate) {
            if (anim != null) anim.cancel();
            if (immediate || !isAttachedToWindow()) {
                setPageLayers(LAYER_TYPE_NONE);
                pos = target;
                apply();
                return;
            }
            setPageLayers(LAYER_TYPE_HARDWARE);
            anim = ValueAnimator.ofFloat(pos, target);
            anim.setDuration(Math.round(120 + 200 * Math.abs(target - pos)));
            anim.setInterpolator(Ui.OUT);
            anim.addUpdateListener(a -> {
                pos = (Float) a.getAnimatedValue();
                apply();
            });
            anim.addListener(new AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(Animator animation) {
                    setPageLayers(LAYER_TYPE_NONE);
                }
                @Override public void onAnimationCancel(Animator animation) {
                    setPageLayers(LAYER_TYPE_NONE);
                }
            });
            anim.start();
        }

        private void apply() {
            if (first == null) return;
            float p = navOn ? pos : 0f;
            first.setAlpha(1f - p);
            first.setTranslationX(-p * 56f);
            first.setVisibility(p >= 0.999f ? INVISIBLE : VISIBLE);
            second.setAlpha(p);
            second.setTranslationX((1f - p) * 56f);
            second.setVisibility(p <= 0.001f ? INVISIBLE : VISIBLE);
            dots.set(p);
        }

        @Override public boolean onInterceptTouchEvent(MotionEvent e) {
            if (!navOn) return false;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getX();
                    downY = e.getY();
                    startPos = pos;
                    dragging = false;
                    break;
                case MotionEvent.ACTION_MOVE:
                    float dx = e.getX() - downX, dy = e.getY() - downY;
                    if (Math.abs(dx) > slop && Math.abs(dx) > Math.abs(dy) * 1.2f) {
                        dragging = true;
                        if (anim != null) anim.cancel();
                        getParent().requestDisallowInterceptTouchEvent(true);
                        return true;
                    }
                    break;
                default:
                    break;
            }
            return false;
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (!navOn) return false;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getX();
                    downY = e.getY();
                    startPos = pos;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    // The page itself may not consume DOWN. In that case this pager is the
                    // touch target and onInterceptTouchEvent never starts the drag for us.
                    if (!dragging && Math.abs(e.getX() - downX) > slop
                            && Math.abs(e.getX() - downX) > Math.abs(e.getY() - downY) * 1.2f) {
                        dragging = true;
                        if (anim != null) anim.cancel();
                        getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    if (dragging) {
                        pos = Math.max(0f, Math.min(1f, startPos - (e.getX() - downX) / Math.max(1f, getWidth() * 0.7f)));
                        apply();
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (dragging) {
                        dragging = false;
                        lastUserMs = SystemClock.elapsedRealtime();
                        float moved = pos - startPos;
                        goTo(Math.abs(moved) > 0.18f ? (moved > 0 ? 1f : 0f) : Math.round(startPos), false);
                        pendingAuto = false; // the driver chose
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    if (dragging) {
                        dragging = false;
                        goTo(Math.round(startPos), false);
                    }
                    return true;
                default:
                    return true;
            }
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(recheck);
            if (anim != null) anim.cancel();
            setPageLayers(LAYER_TYPE_NONE);
            super.onDetachedFromWindow();
        }
    }

    /** The page dots ("a .. thing in the bottom"): two small dots, the current one longer and brighter. */
    private static final class Dots extends View implements Theme.Themed {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private int on = 0xFF1C1C1E, off = 0x33000000;
        private float p;

        Dots(Context c) {
            super(c);
            setClickable(false);
        }

        void set(float page) {
            if (Math.abs(page - p) < 0.003f) return;
            p = page;
            invalidate();
        }

        @Override public boolean hasOverlappingRendering() {
            return false;
        }

        @Override public void applyTheme(Theme t) {
            on = t.ink;
            off = t.ink3;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            float cy = getHeight() - 7.5f, cx = getWidth() / 2f, gap = 14f, h = 5f;
            for (int i = 0; i < 2; i++) {
                float a = i == 0 ? 1f - p : p; // how much this dot is the current page
                float w = h + 8f * a;
                float x = cx + (i == 0 ? -gap / 2f - w / 2f + 2f : gap / 2f + w / 2f - 2f);
                paint.setColor(blend(off, on, a));
                r.set(x - w / 2f, cy - h / 2f, x + w / 2f, cy + h / 2f);
                c.drawRoundRect(r, h / 2f, h / 2f, paint);
            }
        }

        private static int blend(int a, int b, float t) {
            return android.graphics.Color.argb(
                    Math.round(android.graphics.Color.alpha(a) + (android.graphics.Color.alpha(b) - android.graphics.Color.alpha(a)) * t),
                    Math.round(android.graphics.Color.red(a) + (android.graphics.Color.red(b) - android.graphics.Color.red(a)) * t),
                    Math.round(android.graphics.Color.green(a) + (android.graphics.Color.green(b) - android.graphics.Color.green(a)) * t),
                    Math.round(android.graphics.Color.blue(a) + (android.graphics.Color.blue(b) - android.graphics.Color.blue(a)) * t));
        }
    }

    /**
     * Smooth 60 fps Choreographer-driven 3-bar equalizer for the Now Playing card (zero per-frame
     * allocations). Gently eases down to rest when paused or hidden.
     */
    private static final class SmoothEqView extends EqView {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF barRect = new RectF();
        private int barColor = 0xFF007AFF;
        private boolean running, yielding, attached, viewVisible, choreoActive;
        private long lastFrameNs;
        private float phaseSec, envelope;
        private final Choreographer.FrameCallback frame = new Choreographer.FrameCallback() {
            @Override public void doFrame(long frameTimeNanos) {
                if (!choreoActive || !attached || !viewVisible) {
                    choreoActive = false;
                    return;
                }
                float dt = lastFrameNs == 0L ? 0.016f
                        : Math.max(0.001f, Math.min(0.08f, (frameTimeNanos - lastFrameNs) / 1_000_000_000f));
                lastFrameNs = frameTimeNanos;
                phaseSec += dt;
                if (running) {
                    envelope = Math.min(1f, envelope + dt * 5.5f);
                } else {
                    envelope = Math.max(0f, envelope - dt * 5.0f);
                }
                invalidate();
                if (running || envelope > 0.001f) {
                    Choreographer ch = Choreographer.getInstance();
                    if (yielding) ch.postFrameCallbackDelayed(this, 50L);
                    else ch.postFrameCallback(this);
                } else {
                    envelope = 0f;
                    choreoActive = false;
                }
            }
        };

        SmoothEqView(Context c) {
            super(c);
        }

        @Override public boolean hasOverlappingRendering() {
            return false;
        }

        @Override void setColor(int c) {
            barColor = c;
            invalidate();
        }

        @Override void setRunning(boolean on) {
            if (running == on) return;
            running = on;
            syncAnim();
        }

        /** Throttles visualizer redraws to ~22 fps while actively dragging the 3D car camera. */
        void setYielding(boolean yield) {
            if (yielding == yield) return;
            yielding = yield;
            if (!yielding && choreoActive) {
                Choreographer ch = Choreographer.getInstance();
                ch.removeFrameCallback(frame);
                ch.postFrameCallback(frame);
            }
        }

        private void syncAnim() {
            boolean want = attached && viewVisible && (running || envelope > 0.001f);
            if (want == choreoActive) return;
            choreoActive = want;
            Choreographer ch = Choreographer.getInstance();
            ch.removeFrameCallback(frame);
            if (want) {
                lastFrameNs = System.nanoTime();
                if (yielding) ch.postFrameCallbackDelayed(frame, 50L);
                else ch.postFrameCallback(frame);
            } else if (!running) {
                envelope = 0f;
                invalidate();
            }
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            attached = true;
            viewVisible = isShown() && getWindowVisibility() == VISIBLE;
            syncAnim();
        }

        @Override public void onVisibilityAggregated(boolean isVisible) {
            super.onVisibilityAggregated(isVisible);
            viewVisible = isVisible;
            syncAnim();
        }

        @Override protected void onDetachedFromWindow() {
            attached = false;
            viewVisible = false;
            choreoActive = false;
            Choreographer.getInstance().removeFrameCallback(frame);
            super.onDetachedFromWindow();
        }

        @Override protected void onDraw(Canvas c) {
            paint.setColor(barColor);
            float h = getHeight();
            if (h <= 0f) return;
            float t = phaseSec;
            float b0 = 0.50f + 0.34f * (float) Math.sin(t * 5.2f) + 0.16f * (float) Math.sin(t * 11.4f + 0.7f);
            float b1 = 0.52f + 0.34f * (float) Math.sin(t * 6.4f + 2.1f) + 0.14f * (float) Math.sin(t * 13.1f + 1.5f);
            float b2 = 0.48f + 0.35f * (float) Math.sin(t * 4.7f + 4.0f) + 0.17f * (float) Math.sin(t * 10.3f + 2.8f);
            drawBar(c, 0f, h, b0);
            drawBar(c, 6f, h, b1);
            drawBar(c, 12f, h, b2);
        }

        private void drawBar(Canvas c, float x, float h, float level) {
            float bar = 3.5f + envelope * Math.max(0f, h - 3.5f) * Ui.clamp(level, 0.08f, 1f);
            barRect.set(x, h - bar, x + 3f, h);
            c.drawRoundRect(barRect, 1.5f, 1.5f, paint);
        }
    }

    private static final class TripCard extends Card {
        private final TextPaint eyebrow = Ui.text(Ui.BOLD, 12.5f, .06f), hero = Ui.text(Ui.MEDIUM, 74, -.035f),
                km = Ui.text(Ui.MEDIUM, 20), value = Ui.text(Ui.BOLD, 24, -.02f), unit = Ui.text(Ui.MEDIUM, 11.5f),
                label = Ui.text(Ui.REGULAR, 12.5f), costPill = Ui.text(Ui.BOLD, 11.5f);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF tray = new RectF(), pillRect = new RectF(), pillBorderRect = new RectF();
        private final Drawable fuel;
        private final SharedPreferences prefs;
        private final SharedPreferences.OnSharedPreferenceChangeListener prefListener = (sp, key) -> {
            if (key == null || key.startsWith("fuel_") || Units.KEY_IMPERIAL.equals(key)) {
                if (Looper.myLooper() == Looper.getMainLooper()) refreshPrefs();
                else post(this::refreshPrefs);
            }
        };
        private HomeState.Trip lastTrip;
        private boolean imperial;
        private String range = "--", fuelText = "--", speedText = "--", distText = "--",
                rangeUnitText = "km", fuelUnitText = "L/100km", speedUnitText = "km/h",
                tripUnitText = "km", costPillText = "";
        private float costPillW, rangeW, rangeUnitW;
        private boolean costPillAmber;

        TripCard(Context c) {
            super(c);
            Context app = c.getApplicationContext();
            prefs = (app != null ? app : c).getSharedPreferences(FuelPrefs.PREFS_NAME, Context.MODE_PRIVATE);
            imperial = Units.isImperial(c);
            rangeUnitText = Units.distanceKmUnit(imperial);
            fuelUnitText = Units.fuelUnit(imperial);
            speedUnitText = Units.speedUnit(imperial);
            tripUnitText = rangeUnitText;
            rangeW = hero.measureText(range);
            rangeUnitW = km.measureText(rangeUnitText);
            fuel = c.getDrawable(R.drawable.ic_fuel).mutate();
            value.setTextAlign(Paint.Align.CENTER);
            unit.setTextAlign(Paint.Align.CENTER);
            label.setTextAlign(Paint.Align.CENTER);
            costPill.setTextAlign(Paint.Align.CENTER);
            applyTheme(t);
        }

        void set(HomeState.Trip tr) {
            lastTrip = tr;
            applyTrip(tr);
        }

        private void refreshPrefs() {
            Units.load(getContext());
            imperial = Units.isImperial();
            applyTrip(lastTrip);
        }

        private void applyTrip(HomeState.Trip tr) {
            boolean imp = imperial;
            String r = tr == null || tr.range == HomeState.NONE ? "--"
                    : String.valueOf(Units.distanceKm(tr.range, imp));
            String f = tr == null || Float.isNaN(tr.avgFuel) || (imp && tr.avgFuel <= 0f) ? "--"
                    : String.format(Locale.US, "%.1f", Units.fuelConsumption(tr.avgFuel, imp));
            String s = tr == null || tr.avgSpeed == HomeState.NONE ? "--"
                    : String.valueOf(Units.speed(tr.avgSpeed, imp));
            String d = tr == null || tr.distance == HomeState.NONE ? "--"
                    : String.valueOf(Units.distanceKm(tr.distance, imp));
            String ru = Units.distanceKmUnit(imp);
            String fu = Units.fuelUnit(imp);
            String su = Units.speedUnit(imp);
            boolean textChanged = !r.equals(range) || !f.equals(fuelText) || !s.equals(speedText)
                    || !d.equals(distText) || !ru.equals(rangeUnitText) || !fu.equals(fuelUnitText)
                    || !su.equals(speedUnitText);
            boolean fuelChanged = computeFuelText();
            if (!textChanged && !fuelChanged) return;
            range = r;
            fuelText = f;
            speedText = s;
            distText = d;
            rangeUnitText = ru;
            fuelUnitText = fu;
            speedUnitText = su;
            rangeW = hero.measureText(range);
            rangeUnitW = km.measureText(rangeUnitText);
            invalidate();
        }

        private boolean computeFuelText() {
            String baseUnit = Units.distanceKmUnit(imperial);
            String nextPill = "";
            boolean nextAmber = false;
            float price = FuelPrefs.pricePerLiter(getContext());
            if (price > 0f && lastTrip != null) {
                String cur = FuelPrefs.currency(getContext());
                float rCost = FuelPrefs.refuelCost(lastTrip.range, lastTrip.avgFuel, price);
                if (rCost > 0f) {
                    String formatted = FuelPrefs.formatCost(rCost, cur);
                    if (!formatted.isEmpty()) {
                        nextPill = Ui.fit("Fill " + formatted, costPill, 114f);
                        nextAmber = true;
                    }
                }
                if (nextPill.isEmpty()) {
                    float tCost = FuelPrefs.tripCost(
                            lastTrip.distance == HomeState.NONE ? -1f : (float) lastTrip.distance,
                            lastTrip.avgFuel,
                            price);
                    if (tCost > 0f) {
                        String formatted = FuelPrefs.formatCost(tCost, cur);
                        if (!formatted.isEmpty()) nextPill = Ui.fit("Trip " + formatted, costPill, 114f);
                    }
                }
            }
            if (baseUnit.equals(tripUnitText) && nextPill.equals(costPillText) && nextAmber == costPillAmber) {
                return false;
            }
            tripUnitText = baseUnit;
            costPillText = nextPill;
            costPillAmber = nextAmber;
            costPillW = nextPill.isEmpty() ? 0f : Math.min(132f, costPill.measureText(nextPill) + 18f);
            return true;
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            prefs.registerOnSharedPreferenceChangeListener(prefListener);
            refreshPrefs();
        }

        @Override protected void onDetachedFromWindow() {
            prefs.unregisterOnSharedPreferenceChangeListener(prefListener);
            super.onDetachedFromWindow();
        }

        @Override void themed(Theme t) {
            eyebrow.setColor(t.ink3);
            hero.setColor(t.ink);
            km.setColor(t.ink2);
            value.setColor(t.ink);
            unit.setColor(t.ink3);
            label.setColor(t.ink2);
            fuel.setTint(t.ink3);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            int h = getHeight();
            fuel.setBounds(19, 16, 34, 31);
            fuel.draw(c);
            c.drawText("ESTIMATED RANGE", 40, 29, eyebrow);
            if (!costPillText.isEmpty()) {
                pillRect.set(313 - costPillW, 13, 313, 35);
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(costPillFill(t, costPillAmber));
                c.drawRoundRect(pillRect, 11, 11, paint);
                if (costPillAmber) {
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(1f);
                    paint.setColor(costPillBorder(t));
                    pillBorderRect.set(pillRect.left + 0.5f, pillRect.top + 0.5f,
                            pillRect.right - 0.5f, pillRect.bottom - 0.5f);
                    c.drawRoundRect(pillBorderRect, 10.5f, 10.5f, paint);
                }
                costPill.setColor(costPillInk(t, costPillAmber));
                c.drawText(costPillText, pillRect.centerX(), 28f, costPill);
            }
            float trayTop = h - 96; // the tray sits 96 px above the card's bottom
            float base = ((33 + trayTop) / 2f) + 25;
            float w = rangeW + 8 + rangeUnitW;
            float x = 166 - w / 2f;
            c.drawText(range, x, base, hero);
            c.drawText(rangeUnitText, x + rangeW + 8, base, km);
            tray.set(19, trayTop, 313, trayTop + 81);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(t.surface2);
            c.drawRoundRect(tray, 14, 14, paint);
            paint.setColor(t.hairline);
            c.drawRect(119, trayTop + 17, 120, trayTop + 64, paint);
            c.drawRect(213, trayTop + 17, 214, trayTop + 64, paint);
            column(c, 72, trayTop, fuelText, fuelUnitText, "Avg. fuel");
            column(c, 166, trayTop, speedText, speedUnitText, "Avg. speed");
            column(c, 260, trayTop, distText, tripUnitText, "Trip");
        }

        private void column(Canvas c, float cx, float top, String v, String u, String l) {
            c.drawText(v, cx, top + 32, value);
            c.drawText(u, cx, top + 49, unit);
            c.drawText(l, cx, top + 65.5f, label);
        }
    }
}
