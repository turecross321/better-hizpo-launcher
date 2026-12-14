package dev.hizpo.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;

import java.util.function.IntConsumer;

/**
 * Kid-simple external source panel (936x600) with two tabs (AUX | CD / Disc),
 * matching {@link RadioPanelView}'s two-card layout and {@link Theme.Themed} palette.
 */
public class AuxCdPanelView extends FrameLayout implements Theme.Themed {
    public static final int WIDTH = 936;
    public static final int HEIGHT = 600;

    private static final int TAB_AUX = 0;
    private static final int TAB_CD = 1;

    private static final int LX = 16, LY = 12, LW = 452, LH = 576;
    private static final int RX = 482, RW = 438;

    private final AuxCdController controller;
    private final HeroCard heroCard;
    private final DetailCard detailCard;
    private final Seg tabSeg;
    private final StatusPill statusPill;

    private final Btn auxSwitchBtn;
    private final Btn auxVideoBtn;

    private final Btn cdSwitchBtn;
    private final Btn cdPrevBtn;
    private final Btn cdPlayBtn;
    private final Btn cdNextBtn;
    private final EjectBtn cdEjectBtn;

    private Theme theme = Theme.DAY;
    private AuxCdController.State state = AuxCdController.State.EMPTY;
    private int activeTab = TAB_AUX;
    private int lastKnownSourceId = Integer.MIN_VALUE;

    public AuxCdPanelView(Context context) {
        this(context, new AuxCdController(context));
    }

    public AuxCdPanelView(Context context, AuxCdController controller) {
        super(context);
        this.controller = controller;
        setClipChildren(false);

        heroCard = Ui.place(this, new HeroCard(context), LX, LY, LW, LH);
        detailCard = Ui.place(this, new DetailCard(context), RX, LY, RW, LH);

        tabSeg = Ui.place(this, new Seg(context, "AUX", "CD / Disc"), 32, 28, 256, 52);
        tabSeg.onSelect(this::selectTab);

        statusPill = Ui.place(this, new StatusPill(context), 300, 34, 152, 40);

        // AUX controls
        auxSwitchBtn = Ui.place(this,
                new Btn(context).icon(R.drawable.ic_music, 26).label("Switch Audio to AUX", Ui.text(Ui.BOLD, 19))
                        .gap(10).radius(22),
                40, 382, 404, 76);
        auxSwitchBtn.setContentDescription("Switch Audio to AUX");
        auxSwitchBtn.setOnClickListener(v -> {
            if (!v.isEnabled()) return;
            this.controller.activateAux();
            refresh();
        });

        auxVideoBtn = Ui.place(this,
                new Btn(context).icon(R.drawable.ic_video, 24).label("Open AUX Video", Ui.text(Ui.BOLD, 18))
                        .gap(10).radius(20),
                40, 474, 404, 68);
        auxVideoBtn.setContentDescription("Open AUX Video");
        auxVideoBtn.setOnClickListener(v -> {
            if (!v.isEnabled()) return;
            this.controller.openAuxVideo();
            refresh();
        });

        // CD / Disc controls
        cdSwitchBtn = Ui.place(this,
                new Btn(context).icon(R.drawable.ic_music, 24).label("Switch Audio to Disc", Ui.text(Ui.BOLD, 18))
                        .gap(10).radius(18),
                40, 374, 404, 58);
        cdSwitchBtn.setContentDescription("Switch Audio to Disc");
        cdSwitchBtn.setOnClickListener(v -> {
            if (!v.isEnabled()) return;
            this.controller.activateCd();
            refresh();
        });

        cdPrevBtn = Ui.place(this, new Btn(context).icon(R.drawable.ic_prev, 30).radius(34), 50, 462, 68, 68);
        cdPlayBtn = Ui.place(this, new Btn(context).icon(R.drawable.ic_play, 36).radius(44), 140, 452, 88, 88);
        cdNextBtn = Ui.place(this, new Btn(context).icon(R.drawable.ic_next, 30).radius(34), 250, 462, 68, 68);
        cdEjectBtn = Ui.place(this, new EjectBtn(context), 340, 462, 68, 68);

        cdPrevBtn.setContentDescription("Previous track");
        cdPlayBtn.setContentDescription("Play or pause disc");
        cdNextBtn.setContentDescription("Next track");
        cdEjectBtn.setContentDescription("Eject disc");

        cdPrevBtn.setOnClickListener(v -> {
            if (!v.isEnabled()) return;
            this.controller.prevTrack();
        });
        cdPlayBtn.setOnClickListener(v -> {
            if (!v.isEnabled()) return;
            if (!state.isCdActive()) this.controller.activateCd();
            this.controller.playPause();
        });
        cdNextBtn.setOnClickListener(v -> {
            if (!v.isEnabled()) return;
            this.controller.nextTrack();
        });
        cdEjectBtn.setOnClickListener(v -> {
            if (!v.isEnabled()) return;
            this.controller.eject();
        });

        this.controller.setOnStateListener(this::onControllerState);
        applyTheme(theme);
        refresh();
    }

    @Override public boolean hasOverlappingRendering() {
        return false;
    }

    public AuxCdController controller() {
        return controller;
    }

    public void showAux() {
        selectTab(TAB_AUX);
    }

    public void showCd() {
        selectTab(TAB_CD);
    }

    /** Re-reads hardware state and refreshes the panel UI. */
    public void refresh() {
        onControllerState(controller.refresh());
    }

    /** Updates the currently active MCU source (e.g., 7 = AUX, 1 = DVD/CD) from HomeActivity. */
    public void setActiveSource(int sourceId) {
        boolean sourceChanged = sourceId != lastKnownSourceId;
        lastKnownSourceId = sourceId;
        controller.setActiveSource(sourceId);
        if (sourceChanged) {
            if (sourceId == AuxCdController.SOURCE_ID_DVD && state.cdSupported) {
                activeTab = TAB_CD;
            } else if (sourceId == AuxCdController.SOURCE_ID_AUX) {
                activeTab = TAB_AUX;
            }
        }
        onControllerState(controller.state());
    }

    @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED
                ? WIDTH : MeasureSpec.getSize(widthMeasureSpec);
        int h = MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED
                ? HEIGHT : MeasureSpec.getSize(heightMeasureSpec);
        super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        controller.start();
        refresh();
    }

    @Override protected void onDetachedFromWindow() {
        controller.stop();
        super.onDetachedFromWindow();
    }

    @Override public void applyTheme(Theme t) {
        theme = t;
        setBackgroundColor(t.bg);
        heroCard.applyTheme(t);
        detailCard.applyTheme(t);
        tabSeg.applyTheme(t);
        statusPill.applyTheme(t);
        styleButtons();
        invalidate();
    }

    private void selectTab(int tab) {
        int clamped = tab == TAB_CD ? TAB_CD : TAB_AUX;
        if (activeTab == clamped) return;
        activeTab = clamped;
        updateUi();
    }

    private void onControllerState(AuxCdController.State next) {
        state = next != null ? next : AuxCdController.State.EMPTY;
        updateUi();
    }

    private void updateUi() {
        boolean isCd = activeTab == TAB_CD;
        tabSeg.select(activeTab);

        auxSwitchBtn.setVisibility(isCd ? GONE : VISIBLE);
        auxVideoBtn.setVisibility(isCd ? GONE : VISIBLE);

        cdSwitchBtn.setVisibility(isCd ? VISIBLE : GONE);
        cdPrevBtn.setVisibility(isCd ? VISIBLE : GONE);
        cdPlayBtn.setVisibility(isCd ? VISIBLE : GONE);
        cdNextBtn.setVisibility(isCd ? VISIBLE : GONE);
        cdEjectBtn.setVisibility(isCd ? VISIBLE : GONE);

        // Update button labels & enabled states
        auxSwitchBtn.label(state.isAuxActive() ? "AUX Audio Active" : "Switch Audio to AUX");
        // Allow switching to AUX whenever factory_feature enables AUX (bit 4096)
        auxSwitchBtn.setEnabled(state.auxSupported);
        auxSwitchBtn.setAlpha(state.auxSupported ? 1f : 0.42f);

        boolean auxVideoEnabled = state.auxSupported && state.auxAppInstalled;
        auxVideoBtn.label(state.auxAppInstalled ? "Open AUX Video" : "AUX Video Not Installed");
        auxVideoBtn.setEnabled(auxVideoEnabled);
        auxVideoBtn.setAlpha(auxVideoEnabled ? 1f : 0.42f);

        boolean cdReady = state.cdSupported && state.discInserted;
        cdSwitchBtn.label(state.isCdActive() ? "Disc Audio Active" : "Switch Audio to Disc");
        cdSwitchBtn.setEnabled(cdReady);
        cdSwitchBtn.setAlpha(cdReady ? 1f : 0.42f);

        cdPrevBtn.setEnabled(cdReady);
        cdPlayBtn.setEnabled(cdReady);
        cdNextBtn.setEnabled(cdReady);
        cdEjectBtn.setEnabled(cdReady);

        float cdAlpha = cdReady ? 1f : 0.42f;
        cdPrevBtn.setAlpha(cdAlpha);
        cdPlayBtn.setAlpha(cdAlpha);
        cdNextBtn.setAlpha(cdAlpha);
        cdEjectBtn.setAlpha(cdAlpha);

        if (!isCd) {
            if (state.isAuxActive()) {
                statusPill.set("ACTIVE", theme.greenSoft, theme.green);
            } else if (state.auxSignal) {
                statusPill.set("CONNECTED", theme.accentSoft, theme.accent);
            } else {
                statusPill.set(state.auxSupported ? "STANDBY" : "UNAVAILABLE", theme.fill, theme.ink2);
            }
        } else {
            if (state.isCdActive()) {
                statusPill.set("ACTIVE", theme.greenSoft, theme.green);
            } else if (cdReady) {
                statusPill.set("DISC READY", theme.accentSoft, theme.accent);
            } else if (!state.cdSupported) {
                statusPill.set("NO DRIVE", theme.fill, theme.ink3);
            } else {
                statusPill.set("NO DISC", theme.fill, theme.ink2);
            }
        }

        styleButtons();
        heroCard.update(isCd, state);
        detailCard.update(isCd, state);
    }

    private void styleButtons() {
        int auxPrimary = state.isAuxActive() ? theme.green : theme.accent;
        auxSwitchBtn.colors(auxPrimary, Ui.lerpColor(auxPrimary, 0xFF000000, .15f), 0xFFFFFFFF);

        if (state.auxSupported && state.auxAppInstalled) {
            auxVideoBtn.colors(theme.accentSoft, Theme.over(theme.accentSoft, theme.fill), theme.accent);
        } else {
            auxVideoBtn.colors(theme.fill, theme.fill, theme.ink3);
        }

        boolean cdReady = state.cdSupported && state.discInserted;
        if (cdReady) {
            int cdPrimary = state.isCdActive() ? theme.green : theme.accent;
            cdSwitchBtn.colors(cdPrimary, Ui.lerpColor(cdPrimary, 0xFF000000, .15f), 0xFFFFFFFF);
            cdPrevBtn.colors(theme.fill, theme.fillActive, theme.ink);
            cdNextBtn.colors(theme.fill, theme.fillActive, theme.ink);
            cdPlayBtn.colors(theme.accent, Ui.lerpColor(theme.accent, 0xFF000000, .15f), 0xFFFFFFFF);
            cdEjectBtn.colors(theme.fill, theme.fillActive, theme.ink);
        } else {
            cdSwitchBtn.colors(theme.fill, theme.fill, theme.ink3);
            cdPrevBtn.colors(theme.fill, theme.fill, theme.ink3);
            cdNextBtn.colors(theme.fill, theme.fill, theme.ink3);
            cdPlayBtn.colors(theme.fill, theme.fill, theme.ink3);
            cdEjectBtn.colors(theme.fill, theme.fill, theme.ink3);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Left Hero Card

    private final class HeroCard extends View implements Theme.Themed {
        @Override public boolean hasOverlappingRendering() { return false; }
        private final CardDrawable card = new CardDrawable(22);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final TextPaint titleP = Ui.text(Ui.BOLD, 28, -.015f);
        private final TextPaint subP = Ui.text(Ui.REGULAR, 16);
        private final TextPaint capP = Ui.text(Ui.MEDIUM, 13);

        private boolean isCd;
        private AuxCdController.State st = AuxCdController.State.EMPTY;
        private String titleText = "";
        private String subText = "";
        private StaticLayout subLayout;

        HeroCard(Context c) {
            super(c);
            titleP.setTextAlign(Paint.Align.CENTER);
            capP.setTextAlign(Paint.Align.CENTER);
            applyTheme(theme);
        }

        void update(boolean cdTab, AuxCdController.State s) {
            String t;
            String sub;
            if (!cdTab) {
                if (!s.auxSupported) {
                    t = "AUX Input Unavailable";
                    sub = "AUX input is not enabled on this unit";
                } else if (s.auxSignal) {
                    t = "AUX Connected";
                    sub = s.isAuxActive()
                            ? "AUX audio is active on car speakers"
                            : "External audio/video signal detected";
                } else {
                    t = "No AUX Signal";
                    sub = "No AUX signal detected \u2014 plug in an audio/video cable";
                }
            } else {
                if (!s.cdSupported) {
                    t = "No Disc Drive";
                    sub = "No disc drive detected on this unit";
                } else if (!s.discInserted) {
                    t = "No disc inserted";
                    sub = "Insert an audio CD or DVD disc to enable controls";
                } else {
                    t = "Disc Ready";
                    sub = s.isCdActive()
                            ? "Disc audio is active on car speakers"
                            : "Disc detected \u2014 tap Switch or Play to listen";
                }
            }
            if (cdTab == isCd && s.equals(st) && t.equals(titleText) && sub.equals(subText)) return;
            isCd = cdTab;
            st = s;
            titleText = Ui.fit(t, titleP, 404);
            subText = sub;
            subLayout = StaticLayout.Builder.obtain(subText, 0, subText.length(), subP, 388)
                    .setMaxLines(2)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .build();
            invalidate();
        }

        @Override public void applyTheme(Theme t) {
            card.theme(t);
            titleP.setColor(t.ink);
            subP.setColor(t.ink2);
            capP.setColor(t.ink3);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            float cx = getWidth() / 2f;
            float iconCy = 158f;

            if (!isCd) {
                drawAuxHeroIcon(c, cx, iconCy);
            } else {
                drawDiscHeroIcon(c, cx, iconCy);
            }

            c.drawText(titleText, cx, 266f, titleP);
            if (subLayout != null) {
                c.save();
                c.translate((getWidth() - 388f) / 2f, 284f);
                subLayout.draw(c);
                c.restore();
            }

            if (isCd) {
                // Captions under the 4 transport buttons (coordinates relative to HeroCard at LX=16, LY=12)
                c.drawText("Prev", 68f, 548f, capP);
                c.drawText("Play / Pause", 168f, 548f, capP);
                c.drawText("Next", 268f, 548f, capP);
                c.drawText("Eject", 358f, 548f, capP);
            }
        }

        private void drawAuxHeroIcon(Canvas c, float cx, float cy) {
            boolean connected = st.auxSignal;
            boolean active = st.isAuxActive();
            int ringFill = active ? theme.greenSoft : connected ? theme.accentSoft : theme.surface2;
            int fg = active ? theme.green : connected ? theme.accent : theme.ink3;

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(ringFill);
            r.set(cx - 56f, cy - 56f, cx + 56f, cy + 56f);
            c.drawRoundRect(r, 28f, 28f, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.5f);
            paint.setColor(connected || active ? Theme.alpha(fg, 0.35f) : theme.hairline);
            r.inset(0.75f, 0.75f);
            c.drawRoundRect(r, 27.25f, 27.25f, paint);

            // Stylized 3.5 mm / RCA jack plug
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(fg);
            // Plug body
            r.set(cx - 12f, cy - 10f, cx + 12f, cy + 20f);
            c.drawRoundRect(r, 5f, 5f, paint);
            // Plug collar & tip
            r.set(cx - 6f, cy - 22f, cx + 6f, cy - 10f);
            c.drawRoundRect(r, 2f, 2f, paint);
            r.set(cx - 3.5f, cy - 34f, cx + 3.5f, cy - 22f);
            c.drawRoundRect(r, 2f, 2f, paint);
            // Cable stem
            r.set(cx - 3.5f, cy + 20f, cx + 3.5f, cy + 36f);
            c.drawRoundRect(r, 2f, 2f, paint);

            if (connected || active) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(3f);
                paint.setStrokeCap(Paint.Cap.ROUND);
                r.set(cx - 26f, cy - 26f, cx + 26f, cy + 26f);
                c.drawArc(r, -145f, 40f, false, paint);
                c.drawArc(r, -75f, 40f, false, paint);
            }
        }

        private void drawDiscHeroIcon(Canvas c, float cx, float cy) {
            boolean ready = st.cdSupported && st.discInserted;
            boolean active = st.isCdActive();
            int bgFill = active ? theme.greenSoft : ready ? theme.accentSoft : theme.surface2;
            int fg = active ? theme.green : ready ? theme.accent : theme.ink3;

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(bgFill);
            c.drawCircle(cx, cy, 56f, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(3.5f);
            paint.setColor(fg);
            c.drawCircle(cx, cy, 42f, paint);

            paint.setStrokeWidth(2.5f);
            c.drawCircle(cx, cy, 14f, paint);

            if (ready) {
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeWidth(3f);
                r.set(cx - 28f, cy - 28f, cx + 28f, cy + 28f);
                c.drawArc(r, -60f, 55f, false, paint);
                c.drawArc(r, 120f, 55f, false, paint);
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Right Status & Guidance Card

    private final class DetailCard extends View implements Theme.Themed {
        @Override public boolean hasOverlappingRendering() { return false; }
        private final CardDrawable card = new CardDrawable(22);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final TextPaint headP = Ui.text(Ui.BOLD, 22, -.02f);
        private final TextPaint subHeadP = Ui.text(Ui.REGULAR, 14);
        private final TextPaint rowLabelP = Ui.text(Ui.MEDIUM, 14);
        private final TextPaint rowValP = Ui.text(Ui.BOLD, 18);
        private final TextPaint rowHintP = Ui.text(Ui.REGULAR, 13.5f);
        private final TextPaint noteTitleP = Ui.text(Ui.BOLD, 17);
        private final TextPaint noteBodyP = Ui.text(Ui.REGULAR, 15);

        private boolean isCd;
        private AuxCdController.State st = AuxCdController.State.EMPTY;

        private String heading = "";
        private String subHeading = "";
        private final String[] labels = new String[3];
        private final String[] values = new String[3];
        private final String[] hints = new String[3];
        private final int[] tones = new int[3]; // 0 = neutral, 1 = accent, 2 = green, 3 = muted

        private String noteTitle = "";
        private String noteBody = "";
        private StaticLayout noteLayout;

        DetailCard(Context c) {
            super(c);
            rowValP.setTextAlign(Paint.Align.RIGHT);
            applyTheme(theme);
        }

        void update(boolean cdTab, AuxCdController.State s) {
            if (cdTab == isCd && s.equals(st) && noteLayout != null) return;
            isCd = cdTab;
            st = s;
            if (!cdTab) {
                heading = "AUX Input & Guidance";
                subHeading = "Live signal and audio routing status";
                labels[0] = "Signal Detection";
                values[0] = s.auxSignal ? "AUX Connected" : "No Signal";
                hints[0] = s.auxSignal ? "Audio/video cable signal present" : "Plug in an audio/video cable";
                tones[0] = s.auxSignal ? 2 : 3;

                labels[1] = "Audio Output";
                values[1] = s.isAuxActive() ? "AUX Active (Source 7)" : "Standby";
                hints[1] = s.isAuxActive() ? "Playing through car speakers" : "Tap Switch Audio to AUX to listen";
                tones[1] = s.isAuxActive() ? 2 : 0;

                labels[2] = "AUX Video Preview";
                values[2] = s.auxAppInstalled ? "Installed" : "Not Installed";
                hints[2] = s.auxAppInstalled ? "Opens com.nwd.auxin video view" : "Vendor AUX video app unavailable";
                tones[2] = s.auxAppInstalled ? 1 : 3;

                noteTitle = s.auxSignal ? "Ready to Play" : "How to Connect";
                noteBody = s.auxSignal
                        ? "Signal detected on AUX input. Tap \"Switch Audio to AUX\" to hear sound, or \"Open AUX Video\" to view connected CVBS video."
                        : "1. Connect your device to the AUX RCA or 3.5 mm input.\n2. Tap \"Switch Audio to AUX\" to route sound to the speakers.";
            } else {
                heading = "CD / Disc Status";
                subHeading = "Optical drive and disc sensor status";
                labels[0] = "Disc Drive";
                values[0] = s.cdSupported ? "Drive Detected" : "No Disc Drive";
                hints[0] = s.cdSupported ? "Built-in CD/DVD mechanism ready" : "No disc drive detected on this unit";
                tones[0] = s.cdSupported ? 1 : 3;

                labels[1] = "Disc Sensor";
                values[1] = !s.cdSupported ? "Unavailable" : (s.discInserted ? "Disc Ready" : "No disc inserted");
                hints[1] = !s.cdSupported ? "Drive hardware not fitted"
                        : (s.discInserted ? "Controls enabled for playback" : "Insert a CD or DVD to enable buttons");
                tones[1] = (s.cdSupported && s.discInserted) ? 2 : 3;

                labels[2] = "Audio Output";
                values[2] = s.isCdActive() ? "Disc Active (Source 1)" : "Standby";
                hints[2] = s.isCdActive() ? "Playing disc audio via MCU" : "Switch audio or tap Play when ready";
                tones[2] = s.isCdActive() ? 2 : 0;

                if (!s.cdSupported) {
                    noteTitle = "Hardware Note";
                    noteBody = "No disc drive detected on this unit. Transport controls stay disabled because this head unit has no built-in CD/DVD drive.";
                } else if (!s.discInserted) {
                    noteTitle = "No Disc Inserted";
                    noteBody = "Insert an audio CD or DVD into the disc slot. Prev, Play / Pause, Next, and Eject will unlock automatically once a disc is loaded.";
                } else {
                    noteTitle = "Disc Ready";
                    noteBody = "Use Prev, Play / Pause, Next, or Eject to control disc playback directly from this panel.";
                }
            }

            for (int i = 0; i < 3; i++) {
                values[i] = Ui.fit(values[i], rowValP, 195f);
                hints[i] = Ui.fit(hints[i], rowHintP, RW - 72f);
            }

            noteLayout = StaticLayout.Builder.obtain(noteBody, 0, noteBody.length(), noteBodyP, RW - 76)
                    .setMaxLines(5)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .build();
            invalidate();
        }

        @Override public void applyTheme(Theme t) {
            card.theme(t);
            headP.setColor(t.ink);
            subHeadP.setColor(t.ink2);
            rowLabelP.setColor(t.ink2);
            rowHintP.setColor(t.ink3);
            noteTitleP.setColor(t.ink);
            noteBodyP.setColor(t.ink2);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            c.drawText(heading, 24f, 44f, headP);
            c.drawText(subHeading, 24f, 67f, subHeadP);

            for (int i = 0; i < 3; i++) {
                float top = 88f + i * 88f;
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(theme.surface2);
                r.set(20f, top, getWidth() - 20f, top + 76f);
                c.drawRoundRect(r, 16f, 16f, paint);

                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1f);
                paint.setColor(theme.hairline);
                r.inset(0.5f, 0.5f);
                c.drawRoundRect(r, 15.5f, 15.5f, paint);

                int dotColor = tones[i] == 2 ? theme.green
                        : tones[i] == 1 ? theme.accent
                        : tones[i] == 3 ? theme.ink3 : theme.ink2;
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(dotColor);
                c.drawCircle(40f, top + 27f, 5f, paint);

                c.drawText(labels[i], 54f, top + 31f, rowLabelP);
                rowValP.setColor(tones[i] == 2 ? theme.green : tones[i] == 1 ? theme.accent : theme.ink);
                c.drawText(values[i], getWidth() - 36f, top + 32f, rowValP);
                c.drawText(hints[i], 54f, top + 56f, rowHintP);
            }

            // Bottom guidance / honest note card
            float noteTop = 360f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(theme.surface2);
            r.set(20f, noteTop, getWidth() - 20f, getHeight() - 20f);
            c.drawRoundRect(r, 18f, 18f, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(theme.hairline);
            r.inset(0.5f, 0.5f);
            c.drawRoundRect(r, 17.5f, 17.5f, paint);

            c.drawText(noteTitle, 38f, noteTop + 34f, noteTitleP);
            if (noteLayout != null) {
                c.save();
                c.translate(38f, noteTop + 50f);
                noteLayout.draw(c);
                c.restore();
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Segmented Tab Pill & Status Pill & Eject Button

    private final class Seg extends View implements Theme.Themed {
        @Override public boolean hasOverlappingRendering() { return false; }
        private final String[] labels;
        private int sel;
        private final TextPaint tp = Ui.text(Ui.BOLD, 17);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final float dy;
        private float downX;
        private IntConsumer onSelect;

        Seg(Context c, String... labels) {
            super(c);
            this.labels = labels;
            tp.setTextAlign(Paint.Align.CENTER);
            Paint.FontMetrics fm = tp.getFontMetrics();
            dy = -(fm.ascent + fm.descent) / 2f;
            Ui.press(this);
            setClickable(true);
            setOnClickListener(v -> {
                if (onSelect != null) {
                    int n = this.labels.length;
                    onSelect.accept(Math.max(0, Math.min(n - 1, (int) (downX / (getWidth() / (float) n)))));
                }
            });
        }

        void onSelect(IntConsumer l) {
            onSelect = l;
        }

        void select(int i) {
            if (sel == i) return;
            sel = i;
            invalidate();
        }

        @Override public void applyTheme(Theme t) {
            invalidate();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) downX = e.getX();
            return super.onTouchEvent(e);
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(theme.fill);
            r.set(0, 0, w, h);
            c.drawRoundRect(r, h / 2f, h / 2f, paint);
            int n = labels.length;
            float seg = (w - 8) / n;
            paint.setColor(theme.accent);
            r.set(4 + sel * seg, 4, 4 + (sel + 1) * seg, h - 4);
            c.drawRoundRect(r, (h - 8) / 2f, (h - 8) / 2f, paint);
            for (int i = 0; i < n; i++) {
                tp.setColor(i == sel ? 0xFFFFFFFF : theme.ink2);
                c.drawText(labels[i], 4 + (i + .5f) * seg, h / 2f + dy, tp);
            }
        }
    }

    private final class StatusPill extends View implements Theme.Themed {
        @Override public boolean hasOverlappingRendering() { return false; }
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint tp = Ui.text(Ui.BOLD, 13);
        private final RectF r = new RectF();
        private final float dy;
        private String label = "";
        private int bgColor;
        private int fgColor;

        StatusPill(Context c) {
            super(c);
            tp.setTextAlign(Paint.Align.CENTER);
            Paint.FontMetrics fm = tp.getFontMetrics();
            dy = -(fm.ascent + fm.descent) / 2f;
        }

        void set(String text, int bg, int fg) {
            String fitted = Ui.fit(text, tp, 136f);
            if (fitted.equals(label) && bg == bgColor && fg == fgColor) return;
            label = fitted;
            bgColor = bg;
            fgColor = fg;
            invalidate();
        }

        @Override public void applyTheme(Theme t) {
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(bgColor);
            r.set(0, 0, w, h);
            c.drawRoundRect(r, h / 2f, h / 2f, paint);
            tp.setColor(fgColor);
            c.drawText(label, w / 2f, h / 2f + dy, tp);
        }
    }

    /** Round eject button drawing a crisp vector eject glyph matching {@link Btn}. */
    private final class EjectBtn extends View implements Theme.Themed {
        @Override public boolean hasOverlappingRendering() { return false; }
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path tri = new Path();
        private final RectF r = new RectF();
        private int fill, fillPressed, fg;

        EjectBtn(Context c) {
            super(c);
            Ui.press(this);
            setClickable(true);
        }

        void colors(int fill, int pressed, int fg) {
            this.fill = fill;
            this.fillPressed = pressed;
            this.fg = fg;
            invalidate();
        }

        @Override public void applyTheme(Theme t) {
            invalidate();
        }

        @Override public void setPressed(boolean pressed) {
            boolean was = isPressed();
            super.setPressed(pressed);
            if (was != pressed && fillPressed != fill) invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            float cx = w / 2f, cy = h / 2f;
            int bg = isPressed() && isEnabled() && fillPressed != 0 ? fillPressed : fill;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(bg);
            r.set(0, 0, w, h);
            c.drawRoundRect(r, Math.min(w, h) / 2f, Math.min(w, h) / 2f, paint);

            paint.setColor(fg);
            tri.rewind();
            tri.moveTo(cx, cy - 11f);
            tri.lineTo(cx - 11f, cy + 3f);
            tri.lineTo(cx + 11f, cy + 3f);
            tri.close();
            c.drawPath(tri, paint);

            r.set(cx - 11f, cy + 7f, cx + 11f, cy + 11f);
            c.drawRoundRect(r, 1.5f, 1.5f, paint);
        }
    }
}
