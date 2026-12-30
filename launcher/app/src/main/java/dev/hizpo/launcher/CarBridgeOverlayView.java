package dev.hizpo.launcher;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.media.MediaRecorder;
import android.os.IBinder;
import android.speech.tts.TextToSpeech;
import android.text.Editable;
import android.text.InputType;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Base64;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.LinearInterpolator;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Full-stage (1024 x 600) automotive AI Assistant overlay modal.
 *
 * <p>Matches {@link SearchOverlayView} and {@link AaPreviewOverlayView} in craft: {@link CardDrawable}(24)
 * with soft drop shadow and night specular edge, full {@link Theme#DAY} / {@link Theme#NIGHT} fidelity,
 * top-anchored voice &amp; text prompt bar (never occluded by the bottom soft keyboard), {@link BounceScrollView}
 * conversation body, zero main-thread disk I/O, and floating 60 fps Plan / Build-Ready / Confirm-Install docks.
 */
final class CarBridgeOverlayView extends FrameLayout implements Theme.Themed {
    private static final int STAGE_W = 1024, STAGE_H = 600;
    private static final int CARD_W = 820, CARD_H = 536, SHADOW_PAD = 12;
    private static final int MARGIN = 20, INNER_W = CARD_W - MARGIN * 2;
    private static final int HEADER_Y = 14, HEADER_H = 42;
    private static final int INPUT_Y = 68, INPUT_H = 54;
    private static final int DIV_Y = 134;
    private static final int STAGE_Y = 146, STAGE_BODY_H = CARD_H - STAGE_Y - MARGIN;
    private static final int DOCK_W = INNER_W - 24, DOCK_H = 60, DOCK_Y = STAGE_BODY_H - DOCK_H - 12;

    private static final String WELCOME_BODY =
            "Speak or type a question, inspect live car & Android Auto logs, or propose a feature change.\n"
            + "Questions answer directly; code and system changes propose a safe Plan before building on Pi 5.";

    private static final String[] FALLBACK_LABELS = {
            "Gemini 4 Neon", "Gemini 4 Hydrogen", "Claude Sonnet 4.5", "GPT-5 Codex"
    };
    private static final String[] FALLBACK_PROVIDERS = {
            "antigravity", "antigravity", "claude", "codex"
    };
    private static final String[] FALLBACK_SLUGS = {
            "gemini-4-neon", "gemini-4-hydrogen", "claude-sonnet-4-5", "gpt-5-codex"
    };

    private static final int TONE_NEUTRAL = 0;
    private static final int TONE_ACCENT = 1;
    private static final int TONE_AMBER = 2;
    private static final int TONE_GREEN = 3;
    private static final int TONE_RED = 4;

    interface StatusListener {
        void onStatusChanged(String pillLabel, boolean active);
    }

    private final CarBridgeClient client;
    private final ExecutorService audioIo = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "206CarBridgeAudio");
        t.setDaemon(true);
        return t;
    });

    private StatusListener statusListener;
    private boolean sessionActive;
    private String activePillLabel = "";

    private final View scrim;
    private final FrameLayout outer, card, promptBox, replySurface;
    private final CardDrawable cardBg = new CardDrawable(24);
    private final InputBoxBg promptBoxBg = new InputBoxBg();
    private final SurfaceBoxBg replySurfaceBg = new SurfaceBoxBg(18f);
    private final View topDiv;

    private final BrandTitleView brandView;
    private final ConnectionPill connPill;
    private final TextPaint headerBtnPaint = Ui.text(Ui.BOLD, 13.5f);
    private final Btn modelBtn, modeBtn, newBtn;
    private final CloseBtn closeBtn;

    private final VoiceRecordBtn micBtn;
    private final EditText inputBox;
    private final ClearBtn clearBtn;
    private final Btn hideKbBtn, sendBtn;

    private final StateHeaderView stateHeader;
    private final Btn replayTtsBtn;
    private final BounceScrollView replyScroll;
    private final LinearLayout scrollCol;
    private final PromptQuoteView promptQuote;
    private final TextView replyBody;
    private final LinearLayout quickChipsRow;

    private final PlanDockView planActions;
    private final ApplyDockView applyActions;
    private final ConfirmDockView confirmApplyCard;

    private final List<CarBridgeClient.ModelOption> models = new ArrayList<>();
    private int modelIndex = 0;
    private Theme theme = Theme.DAY;
    private Runnable onClose;
    private boolean open;
    private boolean busy;
    private boolean recording;
    private boolean inputFocused;
    private boolean hasInputText;
    private boolean idleWelcomeState = true;
    private int replyTone = TONE_NEUTRAL;

    private MediaRecorder recorder;
    private File recordingFile;
    private TextToSpeech tts;
    private boolean ttsReady;
    private String activeThreadId;
    private String pendingBuildId;
    private String pendingBuildSummary;
    private String lastSpoken = "";

    private final Runnable finishClose = this::completeClose;

    private void completeClose() {
        if (!open) {
            Ui.hideNow(scrim);
            Ui.hideNow(outer);
            setVisibility(GONE);
            if (onClose != null) onClose.run();
        }
    }

    CarBridgeOverlayView(Context c) {
        super(c);
        this.client = new CarBridgeClient(c);
        setVisibility(GONE);
        setClickable(true);
        setFocusable(true);
        setFocusableInTouchMode(true);

        tts = new TextToSpeech(c.getApplicationContext(), status -> {
            if (status == TextToSpeech.SUCCESS && tts != null) {
                tts.setLanguage(Locale.US);
                ttsReady = true;
            }
        });

        scrim = new View(c);
        scrim.setVisibility(GONE);
        scrim.setOnClickListener(v -> close());
        Ui.place(this, scrim, 0, 0, STAGE_W, STAGE_H);

        // Outer wrapper carries drop-shadow padding so CardDrawable's shadow is never clipped.
        outer = new FrameLayout(c);
        outer.setPadding(SHADOW_PAD, SHADOW_PAD, SHADOW_PAD, SHADOW_PAD);
        outer.setClipChildren(false);
        outer.setClipToPadding(false);
        outer.setClickable(false);
        outer.setVisibility(GONE);
        int outerX = (STAGE_W - CARD_W) / 2 - SHADOW_PAD;
        int outerY = (STAGE_H - CARD_H) / 2 - SHADOW_PAD;
        Ui.place(this, outer, outerX, outerY, CARD_W + SHADOW_PAD * 2, CARD_H + SHADOW_PAD * 2);

        card = new FrameLayout(c) {
            @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
                cardBg.setBounds(0, 0, w, h);
            }
            @Override protected void onDraw(Canvas canvas) {
                cardBg.draw(canvas);
            }
        };
        card.setWillNotDraw(false);
        card.setClipChildren(true);
        card.setClipToPadding(true);
        card.setClickable(true);
        card.setFocusable(true);
        card.setFocusableInTouchMode(true);
        card.setOnClickListener(v -> hideKeyboard());
        outer.addView(card, new FrameLayout.LayoutParams(CARD_W, CARD_H));

        // ---- 1. Header Bar ----------------------------------------------------------------------
        brandView = Ui.place(card, new BrandTitleView(c), MARGIN, HEADER_Y, 146, HEADER_H);
        brandView.setOnClickListener(v -> hideKeyboard());

        connPill = Ui.place(card, new ConnectionPill(c), MARGIN + 150, HEADER_Y + 4, 138, 34);
        connPill.setContentDescription("Bridge connection status");
        connPill.setOnClickListener(v -> {
            hideKeyboard();
            refreshConnection();
        });

        modelBtn = new Btn(c)
                .icon(R.drawable.ic_sliders, 15)
                .trailing(R.drawable.ic_chevron_down, 14)
                .label(resolveModelLabel(), headerBtnPaint)
                .gap(6f)
                .radius(13f)
                .skin((b, t) -> b.colors(t.surface2, t.fillActive, t.ink).stroke(t.hairline, 1f));
        modelBtn.setContentDescription("Switch AI model");
        modelBtn.setOnClickListener(v -> {
            hideKeyboard();
            cycleModel();
        });
        Ui.place(card, modelBtn, 390, HEADER_Y + 1, 180, 40);

        modeBtn = new Btn(c)
                .icon(R.drawable.ic_branch, 15)
                .label(modeLabel(), Ui.text(Ui.BOLD, 13.5f))
                .gap(6f)
                .radius(13f)
                .skin((b, t) -> {
                    boolean branch = "worktree".equals(client.getWorkspaceMode());
                    if (branch) {
                        b.colors(t.accentSoft, t.fillActive, t.accent)
                                .stroke(Theme.alpha(t.accent, t.night ? 0.45f : 0.34f), 1f);
                    } else {
                        b.colors(t.surface2, t.fillActive, t.ink2).stroke(t.hairline, 1f);
                    }
                });
        modeBtn.setContentDescription("Switch workspace mode");
        modeBtn.setOnClickListener(v -> {
            hideKeyboard();
            toggleMode();
        });
        Ui.place(card, modeBtn, 578, HEADER_Y + 1, 90, 40);

        newBtn = new Btn(c)
                .icon(R.drawable.ic_plus, 15)
                .label("New", Ui.text(Ui.BOLD, 13.5f))
                .gap(5f)
                .radius(13f)
                .skin((b, t) -> b.colors(t.fill, t.fillActive, t.ink2));
        newBtn.setContentDescription("Start new thread");
        newBtn.setOnClickListener(v -> {
            hideKeyboard();
            resetThread();
        });
        Ui.place(card, newBtn, 676, HEADER_Y + 1, 76, 40);

        closeBtn = new CloseBtn(c);
        closeBtn.setContentDescription("Close assistant");
        closeBtn.setOnClickListener(v -> close());
        Ui.place(card, closeBtn, CARD_W - MARGIN - 40, HEADER_Y + 1, 40, 40);

        layoutHeaderControls();

        // ---- 2. Top Voice & Text Prompt Bar (Stays clear above soft keyboard) -------------------
        int micW = 132, btnGap = 10, kbW = 52, sendW = 106;
        int boxW = INNER_W - micW - kbW - sendW - btnGap * 3; // 460 px

        micBtn = Ui.place(card, new VoiceRecordBtn(c),
                MARGIN - VoiceRecordBtn.PAD, INPUT_Y - VoiceRecordBtn.PAD,
                micW + VoiceRecordBtn.PAD * 2, INPUT_H + VoiceRecordBtn.PAD * 2);
        micBtn.setContentDescription("Voice prompt");
        micBtn.setOnClickListener(v -> {
            hideKeyboard();
            toggleVoiceRecording();
        });

        int boxX = MARGIN + micW + btnGap;
        promptBox = new FrameLayout(c) {
            @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
                promptBoxBg.setBounds(0, 0, w, h);
            }
            @Override protected void onDraw(Canvas canvas) {
                promptBoxBg.draw(canvas);
            }
        };
        promptBox.setWillNotDraw(false);
        promptBox.setClipChildren(true);
        Ui.place(card, promptBox, boxX, INPUT_Y, boxW, INPUT_H);

        inputBox = new EditText(c);
        inputBox.setBackground(null);
        inputBox.setSingleLine(true);
        inputBox.setTypeface(Ui.MEDIUM);
        inputBox.setTextSize(TypedValue.COMPLEX_UNIT_PX, 16.5f);
        inputBox.setPadding(0, 0, 0, 0);
        inputBox.setGravity(Gravity.CENTER_VERTICAL);
        inputBox.setEllipsize(TextUtils.TruncateAt.END);
        inputBox.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        inputBox.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        inputBox.setHint("Ask a question, check logs, or describe a change\u2026");
        inputBox.setSoundEffectsEnabled(false);
        Ui.place(promptBox, inputBox, 16, 0, boxW - 16 - 46, INPUT_H);

        clearBtn = new ClearBtn(c);
        clearBtn.setContentDescription("Clear prompt");
        clearBtn.setVisibility(GONE);
        clearBtn.setOnClickListener(v -> inputBox.setText(""));
        Ui.place(promptBox, clearBtn, boxW - 44, (INPUT_H - 40) / 2, 38, 40);

        int kbX = boxX + boxW + btnGap;
        hideKbBtn = new Btn(c)
                .icon(R.drawable.ic_keyboard_hide, 21)
                .radius(16f)
                .skin((b, t) -> {
                    if (inputFocused) {
                        b.colors(t.accentSoft, t.fillActive, t.accent)
                                .stroke(Theme.alpha(t.accent, t.night ? 0.42f : 0.30f), 1f);
                    } else {
                        b.colors(t.fill, t.fillActive, t.ink3).stroke(0, 0f);
                    }
                });
        hideKbBtn.setContentDescription("Hide keyboard");
        hideKbBtn.setOnClickListener(v -> hideKeyboard());
        Ui.place(card, hideKbBtn, kbX, INPUT_Y, kbW, INPUT_H);

        int sendX = kbX + kbW + btnGap;
        sendBtn = new Btn(c)
                .icon(R.drawable.ic_send, 17)
                .label("Send", Ui.text(Ui.BOLD, 15f))
                .gap(6f)
                .radius(16f)
                .skin((b, t) -> {
                    if (hasInputText && !busy) {
                        b.colors(t.accent, Theme.over(0x33000000, t.accent), 0xFFFFFFFF);
                    } else {
                        b.colors(t.fill, t.fill, t.ink3);
                    }
                });
        sendBtn.setContentDescription("Send prompt");
        sendBtn.setOnClickListener(v -> submitFromInput());
        Ui.place(card, sendBtn, sendX, INPUT_Y, sendW, INPUT_H);

        inputBox.setOnFocusChangeListener((v, hasFocus) -> {
            inputFocused = hasFocus;
            promptBoxBg.focused(hasFocus);
            promptBox.invalidate();
            hideKbBtn.applyTheme(theme);
        });
        inputBox.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                boolean nonEmpty = s != null && s.toString().trim().length() > 0;
                boolean hasRaw = s != null && s.length() > 0;
                if (hasRaw && clearBtn.getVisibility() != VISIBLE) {
                    Ui.popIn(clearBtn, Ui.DUR_FAST);
                } else if (!hasRaw && clearBtn.getVisibility() == VISIBLE) {
                    Ui.popOut(clearBtn, Ui.DUR_FAST);
                }
                if (nonEmpty != hasInputText) {
                    hasInputText = nonEmpty;
                    sendBtn.applyTheme(theme);
                }
            }
        });
        inputBox.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND
                    || actionId == EditorInfo.IME_ACTION_DONE
                    || actionId == EditorInfo.IME_ACTION_GO
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                if (event == null || event.getAction() == KeyEvent.ACTION_DOWN) {
                    submitFromInput();
                }
                return true;
            }
            return false;
        });

        topDiv = new View(c);
        Ui.place(card, topDiv, 0, DIV_Y, CARD_W, 1);

        // ---- 3. Conversation & Reply Stage ------------------------------------------------------
        replySurface = new FrameLayout(c) {
            @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
                replySurfaceBg.setBounds(0, 0, w, h);
            }
            @Override protected void onDraw(Canvas canvas) {
                replySurfaceBg.draw(canvas);
            }
        };
        replySurface.setWillNotDraw(false);
        replySurface.setClipChildren(true);
        replySurface.setClipToPadding(true);
        replySurface.setOnClickListener(v -> hideKeyboard());
        Ui.place(card, replySurface, MARGIN, STAGE_Y, INNER_W, STAGE_BODY_H);

        stateHeader = Ui.place(replySurface, new StateHeaderView(c), 0, 0, INNER_W, 42);
        stateHeader.setState("READY", TONE_NEUTRAL, false);

        replayTtsBtn = new Btn(c)
                .icon(R.drawable.ic_vol_2, 15)
                .label("Read", Ui.text(Ui.BOLD, 12.5f))
                .gap(5f)
                .radius(10f)
                .skin((b, t) -> b.colors(t.fill, t.fillActive, t.ink2));
        replayTtsBtn.setContentDescription("Read reply aloud");
        replayTtsBtn.setVisibility(GONE);
        replayTtsBtn.setOnClickListener(v -> {
            hideKeyboard();
            speakForced(lastSpoken);
        });
        Ui.place(replySurface, replayTtsBtn, INNER_W - 94, 6, 80, 30);

        replyScroll = new BounceScrollView(c);
        replyScroll.setVerticalScrollBarEnabled(false);
        Ui.place(replySurface, replyScroll, 0, 42, INNER_W, STAGE_BODY_H - 42);

        scrollCol = new LinearLayout(c);
        scrollCol.setOrientation(LinearLayout.VERTICAL);
        scrollCol.setPadding(20, 14, 20, 18);
        scrollCol.setOnClickListener(v -> hideKeyboard());
        replyScroll.addView(scrollCol, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        promptQuote = new PromptQuoteView(c);
        promptQuote.setVisibility(GONE);
        LinearLayout.LayoutParams quoteLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        quoteLp.bottomMargin = 12;
        scrollCol.addView(promptQuote, quoteLp);

        replyBody = new TextView(c);
        replyBody.setTypeface(Ui.REGULAR);
        replyBody.setTextSize(TypedValue.COMPLEX_UNIT_PX, 17.5f);
        replyBody.setLineSpacing(5f, 1.16f);
        replyBody.setText(WELCOME_BODY);
        replyBody.setOnClickListener(v -> hideKeyboard());
        scrollCol.addView(replyBody, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        quickChipsRow = new LinearLayout(c);
        quickChipsRow.setOrientation(LinearLayout.HORIZONTAL);
        quickChipsRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams chipsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chipsLp.topMargin = 16;
        addStarterChip(c, "Inspect recent logs",
                "Check recent head unit and Android Auto logs for any errors or warnings.", 0);
        addStarterChip(c, "Android Auto link",
                "Check the current Android Auto wireless link and receiver status.", 8);
        addStarterChip(c, "Thermals & CPU",
                "How are the head unit CPU/GPU temperatures and system load right now?", 8);
        scrollCol.addView(quickChipsRow, chipsLp);

        // ---- 4. Floating Bottom Action Docks (Zero Layout Snap) ---------------------------------
        planActions = new PlanDockView(c,
                () -> {
                    hideKeyboard();
                    approve("direct");
                },
                () -> {
                    hideKeyboard();
                    approve("worktree");
                },
                () -> {
                    hideKeyboard();
                    showActionDock(null);
                    notifySession(false, "");
                });
        planActions.setVisibility(GONE);
        Ui.place(replySurface, planActions, 12, DOCK_Y, DOCK_W, DOCK_H);

        applyActions = new ApplyDockView(c, () -> {
            hideKeyboard();
            showConfirmApply();
        });
        applyActions.setVisibility(GONE);
        Ui.place(replySurface, applyActions, 12, DOCK_Y, DOCK_W, DOCK_H);

        confirmApplyCard = new ConfirmDockView(c,
                () -> {
                    hideKeyboard();
                    executeApply();
                },
                () -> {
                    hideKeyboard();
                    if (pendingBuildId != null) {
                        showActionDock(applyActions);
                    } else {
                        showActionDock(null);
                    }
                });
        confirmApplyCard.setVisibility(GONE);
        Ui.place(replySurface, confirmApplyCard, 12, DOCK_Y, DOCK_W, DOCK_H);

        applyTheme(Theme.DAY);
    }

    private void addStarterChip(Context c, String label, String prompt, int leftMargin) {
        TextPaint tp = Ui.text(Ui.BOLD, 13.5f);
        Btn chip = new Btn(c)
                .label(label, tp)
                .radius(13f)
                .skin((b, t) -> b.colors(t.surface, t.fillActive, t.ink2).stroke(t.hairline, 1f));
        chip.setOnClickListener(v -> {
            hideKeyboard();
            submitText(prompt);
        });
        int w = Math.round(tp.measureText(label) + 30f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, 40);
        lp.leftMargin = leftMargin;
        quickChipsRow.addView(chip, lp);
    }

    // ---- Public & Package-Private Hooks ---------------------------------------------------------

    void setOnClose(Runnable onClose) { this.onClose = onClose; }
    void setStatusListener(StatusListener l) { this.statusListener = l; }
    boolean isOpen() { return open; }
    boolean hasActiveSession() { return sessionActive; }
    boolean isSessionActive() { return sessionActive; }
    String activePillLabel() { return activePillLabel; }
    String getActivePillLabel() { return activePillLabel; }

    /** Syncs model and workspace pills if preferences were updated in SettingsSheetView. */
    void syncSettings() {
        syncModelSelectionFromPrefs();
        updateModelAndModePills();
    }

    private void notifySession(boolean active, String label) {
        sessionActive = active;
        activePillLabel = active && label != null ? label : "";
        if (statusListener != null) statusListener.onStatusChanged(activePillLabel, sessionActive);
    }

    @Override
    public void applyTheme(Theme t) {
        if (t == null) return;
        this.theme = t;
        scrim.setBackgroundColor(t.night ? 0xB2000000 : 0x8A000000);
        cardBg.theme(t);
        card.invalidate();

        brandView.applyTheme(t);
        connPill.applyTheme(t);
        modelBtn.applyTheme(t);
        modeBtn.applyTheme(t);
        newBtn.applyTheme(t);
        closeBtn.applyTheme(t);

        micBtn.applyTheme(t);
        promptBoxBg.theme(t);
        promptBox.invalidate();
        inputBox.setTextColor(t.ink);
        inputBox.setHintTextColor(t.ink3);
        inputBox.setHighlightColor(t.accentSoft);
        clearBtn.applyTheme(t);
        hideKbBtn.applyTheme(t);
        sendBtn.applyTheme(t);

        topDiv.setBackgroundColor(t.hairline);

        replySurfaceBg.theme(t, toneBorderColor(t, replyTone));
        replySurface.invalidate();
        stateHeader.applyTheme(t);
        replayTtsBtn.applyTheme(t);
        promptQuote.applyTheme(t);
        replyBody.setTextColor(idleWelcomeState ? t.ink2 : t.ink);
        for (int i = 0; i < quickChipsRow.getChildCount(); i++) {
            View child = quickChipsRow.getChildAt(i);
            if (child instanceof Theme.Themed) ((Theme.Themed) child).applyTheme(t);
        }

        planActions.applyTheme(t);
        applyActions.applyTheme(t);
        confirmApplyCard.applyTheme(t);
    }

    void open() {
        removeCallbacks(finishClose);
        if (open) {
            bringToFront();
            return;
        }
        open = true;
        setVisibility(VISIBLE);
        bringToFront();
        syncSettings();
        card.requestFocus();
        Ui.fade(scrim, true, Ui.DUR_FAST);
        Ui.panelIn(outer);
        refreshConnection();
    }

    void close() {
        if (!open) return;
        open = false;
        removeCallbacks(finishClose);
        hideKeyboard();
        stopRecordingQuietly();
        connPill.setPulsing(false);
        stateHeader.setPulsing(false);
        Ui.fade(scrim, false, Ui.DUR_EXIT);
        Ui.panelOut(outer);
        postDelayed(finishClose, Ui.DUR_EXIT + 20L);
    }

    private void hideKeyboard() {
        InputMethodManager imm = getContext().getSystemService(InputMethodManager.class);
        if (imm != null) {
            IBinder tok = inputBox.getWindowToken();
            if (tok == null) tok = getWindowToken();
            if (tok != null) imm.hideSoftInputFromWindow(tok, 0);
        }
        inputBox.clearFocus();
        card.requestFocus();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (open && event.getKeyCode() == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
            if (inputBox.hasFocus()) {
                hideKeyboard();
            } else {
                close();
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(finishClose);
        connPill.setPulsing(false);
        stateHeader.setPulsing(false);
        micBtn.stopRecordingAnim();
        super.onDetachedFromWindow();
    }

    void destroy() {
        removeCallbacks(finishClose);
        stopRecordingQuietly();
        connPill.setPulsing(false);
        stateHeader.setPulsing(false);
        audioIo.shutdownNow();
        client.shutdown();
        if (tts != null) {
            tts.stop();
            tts.shutdown();
            tts = null;
        }
    }

    // ---- Layout & State Helpers -----------------------------------------------------------------

    private void layoutHeaderControls() {
        int y = HEADER_Y + 1;
        int h = 40;
        int gap = 8;
        int right = CARD_W - MARGIN;

        int closeW = 40;
        right -= closeW;
        Ui.move(closeBtn, right, y, closeW, h);

        int newW = 76;
        right -= (gap + newW);
        Ui.move(newBtn, right, y, newW, h);

        String modeText = modeLabel();
        modeBtn.label(modeText);
        int modeW = Math.max(82, Math.round(15f + 6f + headerBtnPaint.measureText(modeText) + 26f));
        right -= (gap + modeW);
        Ui.move(modeBtn, right, y, modeW, h);

        String rawModel = resolveModelLabel();
        String fittedModel = Ui.fit(rawModel, headerBtnPaint, 148f);
        modelBtn.label(fittedModel, headerBtnPaint);
        int modelW = Math.max(118, Math.round(15f + 6f + headerBtnPaint.measureText(fittedModel) + 6f + 14f + 26f));
        right -= (gap + modelW);
        Ui.move(modelBtn, right, y, modelW, h);

        int connW = connPill.desiredWidth();
        int maxConnW = Math.max(96, right - gap - (MARGIN + 150));
        Ui.move(connPill, MARGIN + 150, HEADER_Y + 4, Math.min(connW, maxConnW), 34);
    }

    private void syncModelSelectionFromPrefs() {
        String cur = client.getSelectedModel();
        if (!models.isEmpty()) {
            for (int i = 0; i < models.size(); i++) {
                if (models.get(i).model.equals(cur)) {
                    modelIndex = i;
                    return;
                }
            }
        } else {
            for (int i = 0; i < FALLBACK_SLUGS.length; i++) {
                if (FALLBACK_SLUGS[i].equals(cur)) {
                    modelIndex = i;
                    return;
                }
            }
        }
    }

    private String resolveModelLabel() {
        if (!models.isEmpty() && modelIndex >= 0 && modelIndex < models.size()) {
            CarBridgeClient.ModelOption m = models.get(modelIndex);
            return m.label + (m.available ? "" : " \u00b7 Offline");
        }
        String slug = client.getSelectedModel();
        for (int i = 0; i < FALLBACK_SLUGS.length; i++) {
            if (FALLBACK_SLUGS[i].equals(slug)) return FALLBACK_LABELS[i];
        }
        return slug == null || slug.isEmpty() ? FALLBACK_LABELS[0] : slug;
    }

    private void updateModelAndModePills() {
        modeBtn.applyTheme(theme);
        modelBtn.applyTheme(theme);
        layoutHeaderControls();
    }

    private void showActionDock(View target) {
        View[] docks = {planActions, applyActions, confirmApplyCard};
        for (View d : docks) {
            if (d == target) {
                if (d.getVisibility() != VISIBLE) {
                    Ui.sheetIn(d);
                }
            } else if (d.getVisibility() == VISIBLE) {
                Ui.sheetOut(d);
            }
        }
        int bottomPad = target != null ? 86 : 18;
        if (scrollCol.getPaddingBottom() != bottomPad) {
            scrollCol.setPadding(20, 14, 20, bottomPad);
        }
    }

    private void setReplyTone(int tone, String stateLabel, boolean pulsing) {
        this.replyTone = tone;
        replySurfaceBg.theme(theme, toneBorderColor(theme, tone));
        replySurface.invalidate();
        stateHeader.setState(stateLabel, tone, pulsing);
    }

    private void setIdleWelcome(boolean welcome) {
        if (this.idleWelcomeState == welcome) return;
        this.idleWelcomeState = welcome;
        replyBody.setTextColor(welcome ? theme.ink2 : theme.ink);
        if (welcome) {
            Ui.fade(quickChipsRow, true, Ui.DUR_FAST);
        } else {
            Ui.hideNow(quickChipsRow);
        }
    }

    private void setReplaySpoken(String spoken) {
        lastSpoken = spoken == null ? "" : spoken.trim();
        boolean show = !lastSpoken.isEmpty() && !busy;
        if (show && replayTtsBtn.getVisibility() != VISIBLE) {
            Ui.popIn(replayTtsBtn, Ui.DUR_FAST);
        } else if (!show && replayTtsBtn.getVisibility() == VISIBLE) {
            Ui.popOut(replayTtsBtn, Ui.DUR_FAST);
        }
    }

    // ---- Network & Agent Interactions -----------------------------------------------------------

    private void refreshConnection() {
        connPill.setConnecting("Connecting\u2026", open);
        layoutHeaderControls();
        client.discoverAndFetchModels(new CarBridgeClient.Callback<List<CarBridgeClient.ModelOption>>() {
            @Override
            public void onSuccess(List<CarBridgeClient.ModelOption> result) {
                models.clear();
                if (result != null) models.addAll(result);
                syncModelSelectionFromPrefs();
                connPill.setConnected(client.getConnectionLabel());
                updateModelAndModePills();
                // Flush any offline queued prompt automatically once bridge links up
                String queued = client.popQueuedPrompt();
                if (queued != null && !busy) {
                    submitText(queued);
                }
            }

            @Override
            public void onError(String message) {
                connPill.setOffline(client.hasQueuedPrompts() ? "Queued \u00b7 Retry" : "Offline \u00b7 Retry");
                layoutHeaderControls();
            }
        });
    }

    private void cycleModel() {
        if (!models.isEmpty()) {
            modelIndex = (modelIndex + 1) % models.size();
            CarBridgeClient.ModelOption m = models.get(modelIndex);
            client.setSelectedModel(m.provider, m.model);
        } else {
            int idx = 0;
            String cur = client.getSelectedModel();
            for (int i = 0; i < FALLBACK_SLUGS.length; i++) {
                if (FALLBACK_SLUGS[i].equals(cur)) {
                    idx = (i + 1) % FALLBACK_SLUGS.length;
                    break;
                }
            }
            modelIndex = idx;
            client.setSelectedModel(FALLBACK_PROVIDERS[idx], FALLBACK_SLUGS[idx]);
        }
        updateModelAndModePills();
    }

    private void toggleMode() {
        String next = "worktree".equals(client.getWorkspaceMode()) ? "direct" : "worktree";
        client.setWorkspaceMode(next);
        updateModelAndModePills();
    }

    private String modeLabel() {
        return "worktree".equals(client.getWorkspaceMode()) ? "Branch" : "Main";
    }

    private void resetThread() {
        if (busy) return;
        activeThreadId = null;
        pendingBuildId = null;
        pendingBuildSummary = null;
        showActionDock(null);
        setReplaySpoken("");
        Ui.hideNow(promptQuote);
        setIdleWelcome(true);
        setReplyTone(TONE_NEUTRAL, "NEW THREAD", false);
        replyBody.setText(WELCOME_BODY);
        replyScroll.scrollTo(0, 0);
        notifySession(false, "");
    }

    private void submitFromInput() {
        CharSequence cs = inputBox.getText();
        String txt = cs == null ? "" : cs.toString().trim();
        hideKeyboard();
        if (!txt.isEmpty() && !busy) {
            inputBox.setText("");
            submitText(txt);
        }
    }

    private void toggleVoiceRecording() {
        if (busy) return;
        if (recording) {
            stopAndSendRecording();
        } else {
            startRecording();
        }
    }

    private void startRecording() {
        try {
            File dir = getContext().getCacheDir();
            recordingFile = new File(dir, "car_voice_" + System.currentTimeMillis() + ".m4a");
            recorder = new MediaRecorder();
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioSamplingRate(16000);
            recorder.setAudioEncodingBitRate(32000);
            recorder.setOutputFile(recordingFile.getAbsolutePath());
            recorder.prepare();
            recorder.start();
            recording = true;
            micBtn.setRecording(true);
            setIdleWelcome(false);
            setReplaySpoken("");
            setReplyTone(TONE_RED, "LISTENING", true);
            replyBody.setText("Speak your question, diagnostic check, or change request, then tap Stop to send.");
        } catch (Exception e) {
            stopRecordingQuietly();
            setIdleWelcome(false);
            setReplyTone(TONE_RED, "MICROPHONE UNAVAILABLE", false);
            replyBody.setText("Could not record audio: " + e.getMessage());
        }
    }

    private void stopAndSendRecording() {
        final File file = recordingFile;
        recordingFile = null;
        stopRecordingQuietly();
        if (file == null) return;

        setIdleWelcome(false);
        promptQuote.bind("Voice prompt");
        if (promptQuote.getVisibility() != VISIBLE) Ui.fade(promptQuote, true, Ui.DUR_FAST);
        setBusy(true, "TRANSCRIBING & THINKING", "Encoding voice clip and sending to Hizpo Bridge\u2026");
        notifySession(true, "Thinking\u2026");

        // Perform all disk read, Base64 encoding, and temp file deletion off the main UI thread.
        audioIo.execute(() -> {
            try {
                if (!file.exists() || file.length() <= 0) {
                    post(() -> {
                        setBusy(false, "NO AUDIO CAPTURED", "Recording was empty. Tap Speak and try again.");
                        notifySession(false, "");
                    });
                    return;
                }
                byte[] bytes = new byte[(int) file.length()];
                int off = 0;
                try (FileInputStream fis = new FileInputStream(file)) {
                    while (off < bytes.length) {
                        int n = fis.read(bytes, off, bytes.length - off);
                        if (n < 0) break;
                        off += n;
                    }
                }
                final String b64 = Base64.encodeToString(bytes, 0, off, Base64.NO_WRAP);
                post(() -> client.sendPrompt(null, b64, activeThreadId, handleReplyCallback()));
            } catch (Exception e) {
                final String err = "Failed reading voice recording: " + e.getMessage();
                post(() -> {
                    setBusy(false, "AUDIO ERROR", err);
                    notifySession(false, "");
                });
            } finally {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
        });
    }

    private void stopRecordingQuietly() {
        recording = false;
        micBtn.setRecording(false);
        final MediaRecorder rec = recorder;
        recorder = null;
        final File leftover = recordingFile;
        recordingFile = null;
        if (rec != null) {
            try { rec.stop(); } catch (Exception ignored) {}
            try { rec.release(); } catch (Exception ignored) {}
        }
        if (leftover != null) {
            audioIo.execute(() -> {
                //noinspection ResultOfMethodCallIgnored
                leftover.delete();
            });
        }
    }

    private void submitText(String text) {
        if (busy) return;
        setIdleWelcome(false);
        showActionDock(null);
        promptQuote.bind(text);
        if (promptQuote.getVisibility() != VISIBLE) Ui.fade(promptQuote, true, Ui.DUR_FAST);
        String modelTitle = resolveModelLabel().toUpperCase(Locale.US);
        setBusy(true, "THINKING \u00b7 " + modelTitle, "Waiting for response\u2026");
        notifySession(true, "Thinking\u2026");
        client.sendPrompt(text, null, activeThreadId, handleReplyCallback());
    }

    private void approve(String workspaceMode) {
        if (busy || activeThreadId == null) return;
        showActionDock(null);
        String wsLabel = "worktree".equals(workspaceMode) ? "New Branch" : "Main Workspace";
        setBusy(true, "BUILDING & TESTING ON PI 5",
                "Approved (" + wsLabel + "). Running implementation, unit tests, and APK build off-device\u2026");
        notifySession(true, "Building\u2026");
        client.approvePlan(activeThreadId, workspaceMode, handleReplyCallback());
    }

    private CarBridgeClient.Callback<CarBridgeClient.PromptReply> handleReplyCallback() {
        return new CarBridgeClient.Callback<CarBridgeClient.PromptReply>() {
            @Override
            public void onSuccess(CarBridgeClient.PromptReply r) {
                setBusy(false, null, null);
                activeThreadId = r.threadId;
                setIdleWelcome(false);
                speak(r.spoken);
                setReplaySpoken(r.spoken);
                replyBody.setText(r.fullReply);
                replyScroll.post(() -> replyScroll.scrollTo(0, 0));

                if ("PLAN".equals(r.mode)) {
                    setReplyTone(TONE_AMBER, "PROPOSED PLAN", false);
                    showActionDock(planActions);
                    notifySession(true, "Plan ready");
                } else if (r.buildId != null) {
                    pendingBuildId = r.buildId;
                    String target = (r.targetsLabel == null || r.targetsLabel.isEmpty()) ? "Update" : r.targetsLabel;
                    pendingBuildSummary = target + (r.spoken == null || r.spoken.isEmpty() ? "" : " \u00b7 " + r.spoken);
                    applyActions.setSummary(pendingBuildSummary);
                    confirmApplyCard.setSummary(pendingBuildSummary);
                    setReplyTone(TONE_GREEN, "UPDATE READY \u00b7 " + r.buildId.toUpperCase(Locale.US), false);
                    showActionDock(applyActions);
                    notifySession(true, "Update ready");
                } else {
                    showActionDock(null);
                    setReplyTone(TONE_ACCENT, "RESPONSE", false);
                    notifySession(false, "");
                }
            }

            @Override
            public void onError(String message) {
                boolean queued = message != null && message.toLowerCase(Locale.ROOT).contains("queued");
                setBusy(false, queued ? "QUEUED OFFLINE" : "REQUEST FAILED", message);
                if (queued) {
                    setReplyTone(TONE_AMBER, "QUEUED FOR RECONNECT", false);
                    connPill.setOffline("Queued \u00b7 Retry");
                    layoutHeaderControls();
                }
                notifySession(false, "");
            }
        };
    }

    private void showConfirmApply() {
        if (pendingBuildId == null) return;
        confirmApplyCard.setSummary(pendingBuildSummary);
        showActionDock(confirmApplyCard);
    }

    private void executeApply() {
        if (pendingBuildId == null || busy) return;
        String id = pendingBuildId;
        showActionDock(null);
        setBusy(true, "INSTALLING UPDATE", "Applying build " + id + " via Hizpo Bridge\u2026");
        notifySession(true, "Installing\u2026");
        client.applyBuild(id, new CarBridgeClient.Callback<String>() {
            @Override
            public void onSuccess(String result) {
                pendingBuildId = null;
                setBusy(false, null, null);
                setReplyTone(TONE_GREEN, "UPDATE APPLIED", false);
                replyBody.setText(result);
                notifySession(false, "");
                speak("Update installed.");
            }

            @Override
            public void onError(String message) {
                setBusy(false, "INSTALL FAILED", message);
                if (pendingBuildId != null) {
                    showActionDock(applyActions);
                }
            }
        });
    }

    private void setBusy(boolean value, String heading, String body) {
        busy = value;
        micBtn.setBusy(value);
        sendBtn.applyTheme(theme);
        if (value) {
            setReplaySpoken("");
        }
        if (heading != null) {
            setReplyTone(value ? TONE_ACCENT : TONE_RED, heading, value);
        }
        if (body != null) {
            replyBody.setText(body);
        }
    }

    private void speak(String text) {
        if (ttsReady && tts != null && client.isTtsEnabled() && text != null && !text.isEmpty()) {
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "206-car-bridge");
        }
    }

    private void speakForced(String text) {
        if (ttsReady && tts != null && text != null && !text.isEmpty()) {
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "206-car-bridge-manual");
        }
    }

    private static int amberInk(Theme t) {
        return t.amberInk;
    }

    private static int greenInk(Theme t) {
        return t.greenInk;
    }

    private static int redInk(Theme t) {
        return t.redInk;
    }

    private static int toneInk(Theme t, int tone) {
        switch (tone) {
            case TONE_ACCENT: return t.accent;
            case TONE_AMBER: return amberInk(t);
            case TONE_GREEN: return greenInk(t);
            case TONE_RED: return redInk(t);
            default: return t.ink3;
        }
    }

    private static int toneDotColor(Theme t, int tone) {
        switch (tone) {
            case TONE_AMBER: return t.amber;
            case TONE_GREEN: return t.green;
            case TONE_RED: return t.red;
            case TONE_ACCENT:
            default: return t.accent;
        }
    }

    private static int toneBorderColor(Theme t, int tone) {
        switch (tone) {
            case TONE_AMBER: return Theme.alpha(t.amber, Theme.lerp(0.36f, 0.48f, t.nightAmount));
            case TONE_GREEN: return Theme.alpha(t.green, Theme.lerp(0.36f, 0.48f, t.nightAmount));
            case TONE_RED: return Theme.alpha(t.red, Theme.lerp(0.34f, 0.46f, t.nightAmount));
            default: return t.hairline;
        }
    }

    // ---- Custom Automotive Components & Drawables -----------------------------------------------

    /**
     * Sleek Home screen status/shortcut pill matching {@link ThermalPillView} &amp; Reset Camera pill.
     * Dynamically sizes to its label, shows a crisp sparkle badge when idle, and tints semantically
     * when a background session has a Plan Ready, Update Ready, or in-flight Thinking/Building job.
     */
    static final class PillView extends View implements Theme.Themed {
        static final int HEIGHT = 40;
        private static final int MIN_WIDTH = 114;
        private static final int MAX_WIDTH = 220;

        private final CardDrawable card = new CardDrawable(20f);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF pressRect = new RectF();
        private final TextPaint labelPaint = Ui.text(Ui.BOLD, 13.5f);
        private final Drawable icon;

        private Theme theme = Theme.DAY;
        private String shownLabel = "Assistant";
        private boolean activeSession;
        private int tone = TONE_ACCENT;
        private int desiredW = MIN_WIDTH;
        private float baselineY;
        private int badgeFill, fgColor, textColor, pressOverlay;

        PillView(Context c) {
            super(c);
            icon = c.getDrawable(R.drawable.ic_sparkle).mutate();
            Paint.FontMetrics fm = labelPaint.getFontMetrics();
            baselineY = HEIGHT * 0.5f - (fm.ascent + fm.descent) * 0.5f;
            Ui.press(this);
            setClickable(true);
            setVisibility(GONE);
            updateStatus("", false);
            applyTheme(Theme.DAY);
        }

        @Override public boolean hasOverlappingRendering() {
            return false;
        }

        boolean updateStatus(String statusLabel, boolean active) {
            String nextLabel = (active && statusLabel != null && !statusLabel.isEmpty())
                    ? statusLabel : "Assistant";
            int nextTone = TONE_ACCENT;
            if (active && statusLabel != null) {
                String low = statusLabel.toLowerCase(Locale.ROOT);
                if (low.contains("plan")) nextTone = TONE_AMBER;
                else if (low.contains("ready") || low.contains("update")) nextTone = TONE_GREEN;
            }
            if (nextLabel.equals(shownLabel) && active == activeSession && nextTone == tone && desiredW > 0) {
                return false;
            }
            shownLabel = nextLabel;
            activeSession = active;
            tone = nextTone;
            float textW = labelPaint.measureText(shownLabel);
            desiredW = Math.max(MIN_WIDTH, Math.min(MAX_WIDTH, Math.round(40f + textW + 16f)));
            setContentDescription("AI Assistant: " + shownLabel);
            applyColors();
            invalidate();
            return true;
        }

        int desiredWidth() {
            return desiredW;
        }

        @Override public void applyTheme(Theme t) {
            theme = t;
            applyColors();
            invalidate();
        }

        private void applyColors() {
            Theme t = theme;
            if (!activeSession) {
                fgColor = t.accent;
                textColor = t.ink;
                badgeFill = t.accentSoft;
                pressOverlay = t.fill;
                card.theme(t);
            } else {
                int base = toneDotColor(t, tone);
                fgColor = toneInk(t, tone);
                textColor = t.ink;
                float n = t.nightAmount;
                int tinted = Theme.over(Theme.alpha(base, Theme.lerp(0.12f, 0.20f, n)), t.surface);
                int border = Theme.alpha(base, Theme.lerp(0.48f, 0.65f, n));
                badgeFill = Theme.alpha(base, Theme.lerp(0.15f, 0.22f, n));
                pressOverlay = Theme.alpha(base, Theme.lerp(0.12f, 0.18f, n));
                card.theme(t).fill(tinted).border(border);
            }
            labelPaint.setColor(textColor);
            icon.setTint(fgColor);
        }

        @Override public void setPressed(boolean pressed) {
            boolean was = isPressed();
            super.setPressed(pressed);
            if (was != pressed) invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
            pressRect.set(0f, 0f, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            if (isPressed()) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(pressOverlay);
                c.drawRoundRect(pressRect, 20f, 20f, paint);
            }
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(badgeFill);
            c.drawCircle(20f, 20f, 13f, paint);
            icon.setBounds(12, 12, 28, 28);
            icon.draw(c);
            c.drawText(shownLabel, 40f, baselineY, labelPaint);
        }
    }

    private static final class BrandTitleView extends View implements Theme.Themed {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF badge = new RectF();
        private final TextPaint title = Ui.text(Ui.BOLD, 19.5f, -0.01f);
        private final Drawable icon;
        private int badgeFill;

        BrandTitleView(Context c) {
            super(c);
            icon = c.getDrawable(R.drawable.ic_sparkle).mutate();
        }

        @Override public void applyTheme(Theme t) {
            badgeFill = t.accentSoft;
            title.setColor(t.ink);
            icon.setTint(t.accent);
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            int h = getHeight();
            float bSize = 34f;
            float by = (h - bSize) * 0.5f;
            badge.set(0f, by, bSize, by + bSize);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(badgeFill);
            c.drawRoundRect(badge, 10.5f, 10.5f, paint);

            int ix = Math.round((bSize - 18f) * 0.5f);
            int iy = Math.round(by + (bSize - 18f) * 0.5f);
            icon.setBounds(ix, iy, ix + 18, iy + 18);
            icon.draw(c);

            Paint.FontMetrics fm = title.getFontMetrics();
            float base = h * 0.5f - (fm.ascent + fm.descent) * 0.5f;
            c.drawText("Assistant", bSize + 10f, base, title);
        }
    }

    private static final class ConnectionPill extends View implements Theme.Themed {
        private static final int STATE_CONNECTING = 0, STATE_CONNECTED = 1, STATE_OFFLINE = 2;

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final TextPaint text = Ui.text(Ui.BOLD, 12.5f);
        private final ValueAnimator pulse = ValueAnimator.ofFloat(0f, 1f);
        private Theme theme = Theme.DAY;
        private int state = STATE_CONNECTING;
        private String label = "Connecting\u2026";
        private String fitted = label;
        private float pulseT;

        ConnectionPill(Context c) {
            super(c);
            Ui.press(this);
            setClickable(true);
            pulse.setDuration(1200L);
            pulse.setRepeatCount(ValueAnimator.INFINITE);
            pulse.setRepeatMode(ValueAnimator.RESTART);
            pulse.setInterpolator(new LinearInterpolator());
            pulse.addUpdateListener(a -> {
                pulseT = (float) a.getAnimatedValue();
                invalidate();
            });
        }

        int desiredWidth() {
            return Math.max(104, Math.min(206, Math.round(25f + text.measureText(label) + 13f)));
        }

        void setConnecting(String msg, boolean animate) {
            state = STATE_CONNECTING;
            label = msg;
            refit(getWidth());
            setPulsing(animate);
            invalidate();
        }

        void setConnected(String endpoint) {
            state = STATE_CONNECTED;
            label = (endpoint == null || endpoint.isEmpty()) ? "Connected" : endpoint;
            refit(getWidth());
            setPulsing(false);
            invalidate();
        }

        void setOffline(String msg) {
            state = STATE_OFFLINE;
            label = msg;
            refit(getWidth());
            setPulsing(false);
            invalidate();
        }

        void setPulsing(boolean on) {
            if (on) {
                if (!pulse.isStarted()) pulse.start();
            } else if (pulse.isStarted()) {
                pulse.cancel();
                pulseT = 0f;
            }
        }

        @Override public void applyTheme(Theme t) {
            theme = t;
            invalidate();
        }

        @Override public void setPressed(boolean pressed) {
            boolean was = isPressed();
            super.setPressed(pressed);
            if (was != pressed) invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            refit(w);
        }

        private void refit(int w) {
            float avail = w > 0 ? Math.max(48f, w - 36f) : 160f;
            fitted = Ui.fit(label, text, avail);
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;

            int fill, border, dot, fg;
            if (state == STATE_CONNECTED) {
                fill = isPressed() ? theme.fillActive : theme.greenSoft;
                border = Theme.alpha(theme.green, theme.night ? 0.42f : 0.30f);
                dot = theme.green;
                fg = greenInk(theme);
            } else if (state == STATE_OFFLINE) {
                fill = isPressed() ? theme.fillActive : Theme.alpha(theme.amber, theme.night ? 0.20f : 0.13f);
                border = Theme.alpha(theme.amber, theme.night ? 0.45f : 0.32f);
                dot = theme.amber;
                fg = amberInk(theme);
            } else {
                fill = isPressed() ? theme.fillActive : theme.surface2;
                border = theme.hairline;
                float breath = 0.45f + 0.55f * (0.5f * (1f - (float) Math.cos(pulseT * Math.PI * 2.0)));
                dot = Theme.alpha(theme.accent, pulse.isStarted() ? breath : 0.85f);
                fg = theme.ink2;
            }

            float rad = h * 0.5f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(fill);
            r.set(0f, 0f, w, h);
            c.drawRoundRect(r, rad, rad, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(border);
            r.set(0.5f, 0.5f, w - 0.5f, h - 0.5f);
            c.drawRoundRect(r, rad - 0.5f, rad - 0.5f, paint);

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(dot);
            c.drawCircle(14f, h * 0.5f, 3.6f, paint);

            text.setColor(fg);
            Paint.FontMetrics fm = text.getFontMetrics();
            c.drawText(fitted, 24f, h * 0.5f - (fm.ascent + fm.descent) * 0.5f, text);
        }

        @Override protected void onDetachedFromWindow() {
            setPulsing(false);
            super.onDetachedFromWindow();
        }
    }

    private static final class VoiceRecordBtn extends View implements Theme.Themed {
        static final int PAD = 5;

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF box = new RectF();
        private final RectF halo = new RectF();
        private final TextPaint text = Ui.text(Ui.BOLD, 15f);
        private final Drawable micIcon, stopIcon;
        private final ValueAnimator pulse = ValueAnimator.ofFloat(0f, 1f);

        private Theme theme = Theme.DAY;
        private boolean recording;
        private boolean busy;
        private float pulseT;

        VoiceRecordBtn(Context c) {
            super(c);
            micIcon = c.getDrawable(R.drawable.ic_mic).mutate();
            stopIcon = c.getDrawable(R.drawable.ic_stop).mutate();
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(1.8f);
            Ui.press(this);
            setClickable(true);

            pulse.setDuration(1100L);
            pulse.setRepeatCount(ValueAnimator.INFINITE);
            pulse.setRepeatMode(ValueAnimator.RESTART);
            pulse.setInterpolator(new LinearInterpolator());
            pulse.addUpdateListener(a -> {
                pulseT = (float) a.getAnimatedValue();
                invalidate();
            });
        }

        void setRecording(boolean rec) {
            if (this.recording == rec) return;
            this.recording = rec;
            if (rec) {
                pulseT = 0f;
                if (!pulse.isStarted()) pulse.start();
            } else {
                stopRecordingAnim();
            }
            invalidate();
        }

        void stopRecordingAnim() {
            if (pulse.isStarted()) pulse.cancel();
            pulseT = 0f;
        }

        void setBusy(boolean b) {
            if (this.busy == b) return;
            this.busy = b;
            setEnabled(!b);
            animate().cancel();
            if (isShown()) {
                animate().alpha(b ? 0.42f : 1f).setDuration(Ui.DUR_FAST).setInterpolator(Ui.OUT).start();
            } else {
                setAlpha(b ? 0.42f : 1f);
            }
        }

        @Override public void applyTheme(Theme t) {
            theme = t;
            invalidate();
        }

        @Override public void setPressed(boolean pressed) {
            boolean was = isPressed();
            super.setPressed(pressed);
            if (was != pressed) invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            box.set(PAD, PAD, w - PAD, h - PAD);
        }

        @Override protected void onDraw(Canvas c) {
            if (box.width() <= 0 || box.height() <= 0) return;

            if (recording) {
                float expand = PAD * pulseT;
                float ringA = (1f - pulseT) * (1f - pulseT) * 0.55f;
                if (ringA > 0.01f) {
                    halo.set(box.left - expand, box.top - expand, box.right + expand, box.bottom + expand);
                    ringPaint.setColor(Theme.alpha(theme.red, ringA));
                    c.drawRoundRect(halo, 16f + expand, 16f + expand, ringPaint);
                }
                int fill = isPressed() ? Theme.over(0x33000000, theme.red) : theme.red;
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(fill);
                c.drawRoundRect(box, 16f, 16f, paint);

                drawIconAndLabel(c, stopIcon, 18, "Stop", 0xFFFFFFFF);
            } else {
                int fill = isPressed() ? theme.fillActive : theme.accentSoft;
                int border = Theme.alpha(theme.accent, theme.night ? 0.44f : 0.30f);
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(fill);
                c.drawRoundRect(box, 16f, 16f, paint);

                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1f);
                paint.setColor(border);
                halo.set(box.left + 0.5f, box.top + 0.5f, box.right - 0.5f, box.bottom - 0.5f);
                c.drawRoundRect(halo, 15.5f, 15.5f, paint);

                drawIconAndLabel(c, micIcon, 20, "Speak", theme.accent);
            }
        }

        private void drawIconAndLabel(Canvas c, Drawable ic, int icSize, String lbl, int fg) {
            ic.setTint(fg);
            text.setColor(fg);
            float tw = text.measureText(lbl);
            float gap = 6f;
            float total = icSize + gap + tw;
            float startX = box.centerX() - total * 0.5f;
            int ix = Math.round(startX);
            int iy = Math.round(box.centerY() - icSize * 0.5f);
            ic.setBounds(ix, iy, ix + icSize, iy + icSize);
            ic.draw(c);

            Paint.FontMetrics fm = text.getFontMetrics();
            float base = box.centerY() - (fm.ascent + fm.descent) * 0.5f;
            c.drawText(lbl, startX + icSize + gap, base, text);
        }

        @Override protected void onDetachedFromWindow() {
            stopRecordingAnim();
            super.onDetachedFromWindow();
        }
    }

    private static final class InputBoxBg extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private int fill, hairline, focusBorder;
        private boolean isFocused;

        InputBoxBg theme(Theme t) {
            fill = t.surface2;
            hairline = t.hairline;
            focusBorder = t.accent;
            invalidateSelf();
            return this;
        }

        void focused(boolean f) {
            if (isFocused == f) return;
            isFocused = f;
            invalidateSelf();
        }

        @Override public void draw(Canvas c) {
            int w = getBounds().width(), h = getBounds().height();
            if (w <= 0 || h <= 0) return;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(fill);
            r.set(0f, 0f, w, h);
            c.drawRoundRect(r, 16f, 16f, paint);

            paint.setStyle(Paint.Style.STROKE);
            float sw = isFocused ? 1.8f : 1f;
            paint.setStrokeWidth(sw);
            paint.setColor(isFocused ? focusBorder : hairline);
            float inset = sw * 0.5f;
            r.set(inset, inset, w - inset, h - inset);
            c.drawRoundRect(r, 16f - inset, 16f - inset, paint);
        }

        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(ColorFilter cf) {}
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    private static final class SurfaceBoxBg extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final float radius;
        private int fill, border;

        SurfaceBoxBg(float radius) {
            this.radius = radius;
        }

        void theme(Theme t, int borderColor) {
            fill = t.surface2;
            border = borderColor;
            invalidateSelf();
        }

        void themeSurface(Theme t) {
            fill = t.surface;
            border = t.hairline;
            invalidateSelf();
        }

        @Override public void draw(Canvas c) {
            int w = getBounds().width(), h = getBounds().height();
            if (w <= 0 || h <= 0) return;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(fill);
            r.set(0f, 0f, w, h);
            c.drawRoundRect(r, radius, radius, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(border);
            r.set(0.5f, 0.5f, w - 0.5f, h - 0.5f);
            c.drawRoundRect(r, radius - 0.5f, radius - 0.5f, paint);
        }

        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(ColorFilter cf) {}
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    private static final class StateHeaderView extends View implements Theme.Themed {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint eyebrow = Ui.text(Ui.BOLD, 12f, 0.06f);
        private final ValueAnimator pulse = ValueAnimator.ofFloat(0f, 1f);
        private Theme theme = Theme.DAY;
        private String label = "READY";
        private String fitted = "READY";
        private int tone = TONE_NEUTRAL;
        private float pulseT;

        StateHeaderView(Context c) {
            super(c);
            pulse.setDuration(1100L);
            pulse.setRepeatCount(ValueAnimator.INFINITE);
            pulse.setRepeatMode(ValueAnimator.RESTART);
            pulse.setInterpolator(new LinearInterpolator());
            pulse.addUpdateListener(a -> {
                pulseT = (float) a.getAnimatedValue();
                invalidate();
            });
        }

        void setState(String text, int tone, boolean pulsing) {
            this.label = text == null ? "" : text;
            this.tone = tone;
            refit(getWidth());
            setPulsing(pulsing);
            invalidate();
        }

        void setPulsing(boolean on) {
            if (on) {
                if (!pulse.isStarted()) pulse.start();
            } else if (pulse.isStarted()) {
                pulse.cancel();
                pulseT = 0f;
            }
        }

        @Override public void applyTheme(Theme t) {
            theme = t;
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            refit(w);
        }

        private void refit(int w) {
            float avail = w > 0 ? Math.max(120f, w - 140f) : 560f;
            fitted = Ui.fit(label, eyebrow, avail);
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;

            int dotBase = toneDotColor(theme, tone);
            float cy = (h - 1) * 0.5f;
            if (pulse.isStarted()) {
                float breath = 0.5f * (1f - (float) Math.cos(pulseT * Math.PI * 2.0));
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Theme.alpha(dotBase, 0.16f + 0.18f * breath));
                c.drawCircle(24f, cy, 6.2f + 2.2f * breath, paint);
                paint.setColor(Theme.alpha(dotBase, 0.55f + 0.45f * breath));
                c.drawCircle(24f, cy, 3.6f, paint);
            } else {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(tone == TONE_NEUTRAL ? Theme.alpha(theme.accent, 0.75f) : dotBase);
                c.drawCircle(24f, cy, 3.5f, paint);
            }

            eyebrow.setColor(toneInk(theme, tone));
            Paint.FontMetrics fm = eyebrow.getFontMetrics();
            c.drawText(fitted, 36f, cy - (fm.ascent + fm.descent) * 0.5f, eyebrow);

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(theme.hairline);
            c.drawRect(18f, h - 1f, w - 18f, h, paint);
        }

        @Override protected void onDetachedFromWindow() {
            setPulsing(false);
            super.onDetachedFromWindow();
        }
    }

    private static final class PromptQuoteView extends LinearLayout implements Theme.Themed {
        private final SurfaceBoxBg bg = new SurfaceBoxBg(13f);
        private final TextView tag;
        private final TextView text;

        PromptQuoteView(Context c) {
            super(c);
            setOrientation(VERTICAL);
            setPadding(14, 9, 14, 10);
            setBackground(bg);

            tag = new TextView(c);
            tag.setTypeface(Ui.BOLD);
            tag.setTextSize(TypedValue.COMPLEX_UNIT_PX, 10.5f);
            tag.setLetterSpacing(0.06f);
            tag.setText("YOUR PROMPT");
            addView(tag);

            text = new TextView(c);
            text.setTypeface(Ui.MEDIUM);
            text.setTextSize(TypedValue.COMPLEX_UNIT_PX, 15f);
            text.setMaxLines(2);
            text.setEllipsize(TextUtils.TruncateAt.END);
            LayoutParams lp = new LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = 2;
            addView(text, lp);
        }

        void bind(String prompt) {
            text.setText(prompt == null ? "" : prompt);
        }

        @Override public void applyTheme(Theme t) {
            bg.themeSurface(t);
            tag.setTextColor(t.ink3);
            text.setTextColor(t.ink2);
            invalidate();
        }
    }

    private static final class PlanDockView extends FrameLayout implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(15f);
        private final TextPaint title = Ui.text(Ui.BOLD, 14f);
        private final TextPaint sub = Ui.text(Ui.REGULAR, 12.5f);
        private final Btn approveMainBtn, approveBranchBtn, cancelBtn;

        PlanDockView(Context c, Runnable onMain, Runnable onBranch, Runnable onDismiss) {
            super(c);
            setWillNotDraw(false);
            setClickable(true);

            approveMainBtn = new Btn(c)
                    .icon(R.drawable.ic_check, 16)
                    .label("Approve Main", Ui.text(Ui.BOLD, 14f))
                    .gap(6f)
                    .radius(12f)
                    .skin((b, t) -> b.colors(t.green, Theme.over(0x33000000, t.green), 0xFFFFFFFF));
            approveMainBtn.setOnClickListener(v -> onMain.run());

            approveBranchBtn = new Btn(c)
                    .icon(R.drawable.ic_branch, 15)
                    .label("New Branch", Ui.text(Ui.BOLD, 14f))
                    .gap(6f)
                    .radius(12f)
                    .skin((b, t) -> b.colors(t.accent, Theme.over(0x33000000, t.accent), 0xFFFFFFFF));
            approveBranchBtn.setOnClickListener(v -> onBranch.run());

            cancelBtn = new Btn(c)
                    .label("Dismiss", Ui.text(Ui.BOLD, 14f))
                    .radius(12f)
                    .skin((b, t) -> b.colors(t.fill, t.fillActive, t.ink2));
            cancelBtn.setOnClickListener(v -> onDismiss.run());

            int cancelW = 92, branchW = 148, mainW = 158, gap = 8;
            int cancelX = DOCK_W - 10 - cancelW;
            int branchX = cancelX - gap - branchW;
            int mainX = branchX - gap - mainW;
            Ui.place(this, approveMainBtn, mainX, 8, mainW, 44);
            Ui.place(this, approveBranchBtn, branchX, 8, branchW, 44);
            Ui.place(this, cancelBtn, cancelX, 8, cancelW, 44);
        }

        @Override public void applyTheme(Theme t) {
            int tinted = Theme.over(Theme.alpha(t.amber, t.night ? 0.14f : 0.08f), t.surface);
            int border = Theme.alpha(t.amber, t.night ? 0.46f : 0.34f);
            card.theme(t).fill(tinted).border(border);
            title.setColor(t.ink);
            sub.setColor(t.ink2);
            approveMainBtn.applyTheme(t);
            approveBranchBtn.applyTheme(t);
            cancelBtn.applyTheme(t);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            c.drawText("Approve implementation plan", 16f, 25f, title);
            c.drawText("Builds & runs unit tests off-device on Pi 5", 16f, 44f, sub);
        }
    }

    private static final class ApplyDockView extends FrameLayout implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(15f);
        private final TextPaint title = Ui.text(Ui.BOLD, 14f);
        private final TextPaint sub = Ui.text(Ui.REGULAR, 12.5f);
        private final Btn reviewBtn;
        private String rawSummary = "";
        private String fittedSummary = "";

        ApplyDockView(Context c, Runnable onReview) {
            super(c);
            setWillNotDraw(false);
            setClickable(true);

            reviewBtn = new Btn(c)
                    .icon(R.drawable.ic_check, 16)
                    .label("Review & Install\u2026", Ui.text(Ui.BOLD, 14f))
                    .gap(6f)
                    .radius(12f)
                    .skin((b, t) -> b.colors(t.green, Theme.over(0x33000000, t.green), 0xFFFFFFFF));
            reviewBtn.setOnClickListener(v -> onReview.run());
            Ui.place(this, reviewBtn, DOCK_W - 10 - 196, 8, 196, 44);
        }

        void setSummary(String summary) {
            rawSummary = summary == null ? "" : summary;
            refit(getWidth());
            invalidate();
        }

        @Override public void applyTheme(Theme t) {
            int tinted = Theme.over(Theme.alpha(t.green, t.night ? 0.16f : 0.09f), t.surface);
            int border = Theme.alpha(t.green, t.night ? 0.48f : 0.36f);
            card.theme(t).fill(tinted).border(border);
            title.setColor(greenInk(t));
            sub.setColor(t.ink2);
            reviewBtn.applyTheme(t);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
            refit(w);
        }

        private void refit(int w) {
            float avail = w > 0 ? Math.max(140f, w - 236f) : 480f;
            String src = rawSummary.isEmpty() ? "Verified APK ready on Hizpo Bridge" : rawSummary;
            fittedSummary = Ui.fit(src, sub, avail);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            c.drawText("Build & unit tests passed", 16f, 25f, title);
            c.drawText(fittedSummary, 16f, 44f, sub);
        }
    }

    private static final class ConfirmDockView extends FrameLayout implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(15f);
        private final TextPaint title = Ui.text(Ui.BOLD, 14f);
        private final TextPaint sub = Ui.text(Ui.MEDIUM, 12.5f);
        private final Btn laterBtn, installBtn;
        private String rawSummary = "";
        private String fittedSummary = "";

        ConfirmDockView(Context c, Runnable onInstall, Runnable onLater) {
            super(c);
            setWillNotDraw(false);
            setClickable(true);

            int installW = 138, laterW = 88, gap = 8;
            int installX = DOCK_W - 10 - installW;
            int laterX = installX - gap - laterW;

            laterBtn = new Btn(c)
                    .label("Later", Ui.text(Ui.BOLD, 14f))
                    .radius(12f)
                    .skin((b, t) -> b.colors(t.fill, t.fillActive, t.ink));
            laterBtn.setOnClickListener(v -> onLater.run());
            Ui.place(this, laterBtn, laterX, 8, laterW, 44);

            installBtn = new Btn(c)
                    .label("Install Now", Ui.text(Ui.BOLD, 14f))
                    .radius(12f)
                    .skin((b, t) -> b.colors(t.red, Theme.over(0x33000000, t.red), 0xFFFFFFFF));
            installBtn.setOnClickListener(v -> onInstall.run());
            Ui.place(this, installBtn, installX, 8, installW, 44);
        }

        void setSummary(String summary) {
            rawSummary = summary == null ? "" : summary;
            refit(getWidth());
            invalidate();
        }

        @Override public void applyTheme(Theme t) {
            int tinted = Theme.over(Theme.alpha(t.amber, t.night ? 0.20f : 0.12f), t.surface);
            int border = Theme.alpha(t.amber, t.night ? 0.65f : 0.50f);
            card.theme(t).fill(tinted).border(border);
            title.setColor(t.ink);
            sub.setColor(t.ink2);
            laterBtn.applyTheme(t);
            installBtn.applyTheme(t);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
            refit(w);
        }

        private void refit(int w) {
            float avail = w > 0 ? Math.max(120f, w - 270f) : 450f;
            String src = rawSummary.isEmpty() ? "Only install while safely parked" : rawSummary;
            fittedSummary = Ui.fit(src, sub, avail);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            c.drawText("Install update & restart (~2 s)?", 16f, 25f, title);
            c.drawText(fittedSummary, 16f, 44f, sub);
        }
    }

    private static final class ClearBtn extends View implements Theme.Themed {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int fill, fillPressed, fg;

        ClearBtn(Context c) {
            super(c);
            Ui.press(this);
            setClickable(true);
            applyTheme(Theme.DAY);
        }

        @Override public void applyTheme(Theme t) {
            fill = t.fill;
            fillPressed = t.fillActive;
            fg = t.ink2;
            invalidate();
        }

        @Override public void setPressed(boolean pressed) {
            boolean was = isPressed();
            super.setPressed(pressed);
            if (was != pressed) invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            float cx = getWidth() * 0.5f, cy = getHeight() * 0.5f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(isPressed() ? fillPressed : fill);
            c.drawCircle(cx, cy, 13f, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setColor(fg);
            float d = 4.2f;
            c.drawLine(cx - d, cy - d, cx + d, cy + d, paint);
            c.drawLine(cx - d, cy + d, cx + d, cy - d, paint);
        }
    }

    private static final class CloseBtn extends View implements Theme.Themed {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int fill, fillPressed, fg;

        CloseBtn(Context c) {
            super(c);
            Ui.press(this);
            setClickable(true);
            applyTheme(Theme.DAY);
        }

        @Override public void applyTheme(Theme t) {
            fill = t.fill;
            fillPressed = t.fillActive;
            fg = t.ink2;
            invalidate();
        }

        @Override public void setPressed(boolean pressed) {
            boolean was = isPressed();
            super.setPressed(pressed);
            if (was != pressed) invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            float cx = getWidth() * 0.5f, cy = getHeight() * 0.5f, rad = Math.min(cx, cy);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(isPressed() ? fillPressed : fill);
            c.drawCircle(cx, cy, rad, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2.1f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setColor(fg);
            float d = 5.2f;
            c.drawLine(cx - d, cy - d, cx + d, cy + d, paint);
            c.drawLine(cx - d, cy + d, cx + d, cy - d, paint);
        }
    }
}
