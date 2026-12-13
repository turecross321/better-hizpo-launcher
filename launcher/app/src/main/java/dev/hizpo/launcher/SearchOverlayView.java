package dev.hizpo.launcher;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.Editable;
import android.text.InputType;
import android.text.TextPaint;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Full-stage (1024 x 600) Universal Navigation Search overlay modal.
 * Features a themed {@link CardDrawable}(24) with strict child clipping on card and scroll regions,
 * top search bar + voice mic + close button, installed nav-app target switcher chips, Home/Work
 * quick shortcuts, a live "Search '&lt;query&gt;' in &lt;App&gt;" action row, and capped recents.
 */
final class SearchOverlayView extends FrameLayout implements Theme.Themed {
    private static final int STAGE_W = 1024, STAGE_H = 600;
    private static final int CARD_W = 760, CARD_H = 536, SHADOW_PAD = 12;
    private static final int MARGIN = 20, INNER_W = CARD_W - MARGIN * 2;
    private static final int INPUT_Y = 16, INPUT_H = 56;
    private static final int CHIPS_Y = 84, CHIPS_H = 44;
    private static final int SHORTCUTS_Y = 138, SHORTCUTS_H = 68;
    private static final int DIV_Y = 218;
    private static final int FOOTER_H = 38, FOOTER_Y = CARD_H - FOOTER_H;
    private static final int LIST_Y = DIV_Y + 1, LIST_H = FOOTER_Y - LIST_Y - 1;

    private final UniversalSearch.PlaceStore store;
    private final FrameLayout outer, card, searchBox;
    private final CardDrawable cardBg = new CardDrawable(24);
    private final SearchBoxBg searchBoxBg = new SearchBoxBg();
    private final EditText input;
    private final ClearBtn clearBtn;
    private final Btn micBtn;
    private final CloseBtn closeBtn;
    private final HorizontalScrollView chipsScroll;
    private final LinearLayout chipsRow;
    private final ShortcutTile homeTile, workTile;
    private final View topDiv, botDiv;
    private final ScrollView scroll;
    private final LinearLayout listCol;
    private final FooterBar footerBar;

    private Theme theme = Theme.DAY;
    private boolean open;
    private Runnable onClose;
    private Dialog activeDialog;
    private List<UniversalSearch.NavTarget> navTargets = Collections.emptyList();
    private String selectedPkg = "";
    private String statusOverride = "";
    private double lastLat = Double.NaN, lastLon = Double.NaN;
    private final Runnable clearStatus = () -> {
        statusOverride = "";
        updateFooter();
    };

    SearchOverlayView(Context c) {
        super(c);
        store = UniversalSearch.PlaceStore.shared(c);
        setVisibility(GONE);
        setClickable(true);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setOnClickListener(v -> close());

        // Outer wrapper carries the shadow padding so CardDrawable's drop shadow is never clipped.
        outer = new FrameLayout(c);
        outer.setPadding(SHADOW_PAD, SHADOW_PAD, SHADOW_PAD, SHADOW_PAD);
        outer.setClipChildren(false);
        outer.setClipToPadding(false);
        outer.setClickable(false);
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
        // Must clip: scrolled list rows and horizontal chip strips are bounded strictly inside card.
        card.setClipChildren(true);
        card.setClipToPadding(true);
        card.setClickable(true);
        card.setFocusable(true);
        card.setFocusableInTouchMode(true);
        outer.addView(card, new FrameLayout.LayoutParams(CARD_W, CARD_H));

        // ---- 1. Top Search Input Bar + Mic + Close ----------------------------------------------
        int closeSize = 48, micSize = 56, btnGap = 10;
        int searchW = INNER_W - micSize - closeSize - btnGap * 2;

        searchBox = new FrameLayout(c) {
            @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
                searchBoxBg.setBounds(0, 0, w, h);
            }
            @Override protected void onDraw(Canvas canvas) {
                searchBoxBg.draw(canvas);
            }
        };
        searchBox.setWillNotDraw(false);
        searchBox.setClipChildren(true);
        Ui.place(card, searchBox, MARGIN, INPUT_Y, searchW, INPUT_H);

        Ui.place(searchBox, new SearchGlyph(c), 0, 0, 44, INPUT_H);

        input = new EditText(c);
        input.setBackground(null);
        input.setSingleLine(true);
        input.setTypeface(Ui.MEDIUM);
        input.setTextSize(17);
        input.setPadding(0, 0, 0, 0);
        input.setGravity(Gravity.CENTER_VERTICAL);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        input.setHint("Search destination or address\u2026");
        input.setSoundEffectsEnabled(false);
        input.setOnFocusChangeListener((v, hasFocus) -> {
            searchBoxBg.focused(hasFocus);
            searchBox.invalidate();
        });
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                clearBtn.setVisibility(s.length() > 0 ? VISIBLE : GONE);
                rebuildList();
            }
        });
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_GO
                    || actionId == EditorInfo.IME_ACTION_DONE
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                if (event == null || event.getAction() == KeyEvent.ACTION_DOWN) {
                    submitQuery(currentQuery());
                }
                return true;
            }
            return false;
        });
        Ui.place(searchBox, input, 44, 0, searchW - 44 - 44, INPUT_H);

        clearBtn = new ClearBtn(c);
        clearBtn.setContentDescription("Clear search");
        clearBtn.setVisibility(GONE);
        clearBtn.setOnClickListener(v -> {
            input.setText("");
            rebuildList();
        });
        Ui.place(searchBox, clearBtn, searchW - 44, (INPUT_H - 40) / 2, 40, 40);

        micBtn = new Btn(c).icon(R.drawable.ic_mic, 22).radius(16);
        micBtn.setContentDescription("Voice search");
        micBtn.skin((b, t) -> {
            boolean aa = UniversalSearch.isAndroidAutoConnected();
            if (aa) b.colors(t.accentSoft, t.fillActive, t.accent);
            else b.colors(t.fill, t.fillActive, t.ink);
        });
        micBtn.setOnClickListener(v -> onMicTapped());
        Ui.place(card, micBtn, MARGIN + searchW + btnGap, INPUT_Y, micSize, micSize);

        closeBtn = new CloseBtn(c);
        closeBtn.setContentDescription("Close search");
        closeBtn.setOnClickListener(v -> close());
        Ui.place(card, closeBtn, MARGIN + INNER_W - closeSize, INPUT_Y + (INPUT_H - closeSize) / 2, closeSize, closeSize);

        // ---- 2. Nav App Target Switcher Chips --------------------------------------------------
        chipsScroll = new HorizontalScrollView(c);
        chipsScroll.setHorizontalScrollBarEnabled(false);
        chipsScroll.setOverScrollMode(OVER_SCROLL_NEVER);
        chipsScroll.setClipChildren(true);
        chipsScroll.setClipToPadding(true);

        chipsRow = new LinearLayout(c);
        chipsRow.setOrientation(LinearLayout.HORIZONTAL);
        chipsRow.setGravity(Gravity.CENTER_VERTICAL);
        chipsScroll.addView(chipsRow, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, CHIPS_H));
        Ui.place(card, chipsScroll, MARGIN, CHIPS_Y, INNER_W, CHIPS_H);

        // ---- 3. Quick Shortcuts: Home & Work -----------------------------------------------------
        int tileGap = 12;
        int tileW = (INNER_W - tileGap) / 2;
        homeTile = Ui.place(card, new ShortcutTile(c, true), MARGIN, SHORTCUTS_Y, tileW, SHORTCUTS_H);
        homeTile.setOnClickListener(v -> onShortcutTap(true));
        homeTile.setOnLongClickListener(v -> {
            showEditShortcutDialog(true);
            return true;
        });

        workTile = Ui.place(card, new ShortcutTile(c, false), MARGIN + tileW + tileGap, SHORTCUTS_Y, tileW, SHORTCUTS_H);
        workTile.setOnClickListener(v -> onShortcutTap(false));
        workTile.setOnLongClickListener(v -> {
            showEditShortcutDialog(false);
            return true;
        });

        // ---- 4. Scrollable Action + Recents List -------------------------------------------------
        topDiv = new View(c);
        Ui.place(card, topDiv, 0, DIV_Y, CARD_W, 1);

        scroll = new ScrollView(c);
        scroll.setClipChildren(true);
        scroll.setClipToPadding(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(OVER_SCROLL_NEVER);

        listCol = new LinearLayout(c);
        listCol.setOrientation(LinearLayout.VERTICAL);
        listCol.setPadding(12, 6, 12, 8);
        scroll.addView(listCol, new FrameLayout.LayoutParams(CARD_W, ViewGroup.LayoutParams.WRAP_CONTENT));
        Ui.place(card, scroll, 0, LIST_Y, CARD_W, LIST_H);

        // ---- 5. Bottom Footer Bar ----------------------------------------------------------------
        botDiv = new View(c);
        Ui.place(card, botDiv, 0, FOOTER_Y - 1, CARD_W, 1);
        footerBar = Ui.place(card, new FooterBar(c), 0, FOOTER_Y, CARD_W, FOOTER_H);

        applyTheme(Theme.DAY);
    }

    // ---- Public Hooks --------------------------------------------------------------------------

    void setOnClose(Runnable onClose) {
        this.onClose = onClose;
    }

    boolean isOpen() {
        return open;
    }

    void setLastLocation(double lat, double lon) {
        if (!UniversalSearch.hasCoords(lat, lon)) return;
        this.lastLat = lat;
        this.lastLon = lon;
    }

    void refreshTargets() {
        UniversalSearch.detectNavAppsAsync(getContext(), true, targets -> {
            navTargets = targets != null ? targets : Collections.emptyList();
            selectedPkg = UniversalSearch.resolvePreferredNavPkg(getContext(), navTargets);
            rebuildChips();
            rebuildList();
            updateFooter();
        });
    }

    void open() {
        open(null);
    }

    void open(String initialQuery) {
        open = true;
        statusOverride = "";
        removeCallbacks(clearStatus);
        setVisibility(VISIBLE);
        bringToFront();

        // Keep keyboard hidden until the user taps the search field unless query was injected.
        card.requestFocus();
        if (initialQuery != null) {
            input.setText(initialQuery);
            input.setSelection(input.getText().length());
        } else {
            input.setText("");
        }
        clearBtn.setVisibility(input.getText().length() > 0 ? VISIBLE : GONE);

        List<UniversalSearch.NavTarget> cached = UniversalSearch.cachedNavApps();
        if (!cached.isEmpty()) {
            navTargets = cached;
            selectedPkg = UniversalSearch.resolvePreferredNavPkg(getContext(), navTargets);
        } else {
            selectedPkg = UniversalSearch.getPreferredNavPkg(getContext());
            if ((AndroidAuto.installed(getContext()) || UniversalSearch.isAndroidAutoConnected())
                    && (selectedPkg.isEmpty()
                            || (UniversalSearch.isAndroidAutoConnected() && !UniversalSearch.isOfflineCapable(selectedPkg)))) {
                selectedPkg = UniversalSearch.PKG_ANDROID_AUTO;
            }
        }

        rebuildChips();
        refreshShortcuts();
        rebuildList();
        updateFooter();
        micBtn.applyTheme(theme);

        // Refresh installed nav apps off the main thread.
        UniversalSearch.detectNavAppsAsync(getContext(), cached.isEmpty(), targets -> {
            if (!open) return;
            navTargets = targets != null ? targets : Collections.emptyList();
            selectedPkg = UniversalSearch.resolvePreferredNavPkg(getContext(), navTargets);
            rebuildChips();
            rebuildList();
            updateFooter();
        });

        Ui.panelIn(outer);
    }

    void close() {
        if (!open && getVisibility() == GONE) return;
        open = false;
        removeCallbacks(clearStatus);
        hideKeyboard();
        dismissDialog();
        outer.animate().cancel();
        Ui.hideNow(this);
        if (onClose != null) onClose.run();
    }

    @Override public void applyTheme(Theme t) {
        theme = t;
        setBackgroundColor(t.night ? 0xA8000000 : 0x8A000000);
        cardBg.theme(t);
        searchBoxBg.theme(t);
        input.setTextColor(t.ink);
        input.setHintTextColor(t.ink3);
        topDiv.setBackgroundColor(t.hairline);
        botDiv.setBackgroundColor(t.hairline);
        card.invalidate();
        searchBox.invalidate();
        clearBtn.applyTheme(t);
        micBtn.applyTheme(t);
        closeBtn.applyTheme(t);
        homeTile.applyTheme(t);
        workTile.applyTheme(t);
        footerBar.applyTheme(t);
        for (int i = 0; i < chipsRow.getChildCount(); i++) {
            View child = chipsRow.getChildAt(i);
            if (child instanceof Theme.Themed) ((Theme.Themed) child).applyTheme(t);
        }
        for (int i = 0; i < listCol.getChildCount(); i++) {
            View child = listCol.getChildAt(i);
            if (child instanceof Theme.Themed) ((Theme.Themed) child).applyTheme(t);
        }
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (open && event.getKeyCode() == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
            close();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(clearStatus);
        outer.animate().cancel();
        dismissDialog();
        super.onDetachedFromWindow();
    }

    // ---- Interactions & State Sync -------------------------------------------------------------

    private String currentQuery() {
        CharSequence cs = input.getText();
        return cs == null ? "" : cs.toString().trim();
    }

    private String selectedAppLabel() {
        for (UniversalSearch.NavTarget t : navTargets) {
            if (t.pkg.equals(selectedPkg)) return t.label;
        }
        return UniversalSearch.displayNameForPackage(selectedPkg);
    }

    private boolean isAndroidAutoSelected() {
        return UniversalSearch.PKG_ANDROID_AUTO.equals(selectedPkg);
    }

    private void selectNavTarget(String pkg) {
        selectedPkg = pkg == null ? "" : pkg;
        UniversalSearch.setPreferredNavPkg(getContext(), selectedPkg);
        for (int i = 0; i < chipsRow.getChildCount(); i++) {
            View child = chipsRow.getChildAt(i);
            if (child instanceof NavChip) {
                NavChip chip = (NavChip) child;
                chip.setSelectedTarget(chip.target.pkg.equals(selectedPkg));
            }
        }
        rebuildList();
        updateFooter();
    }

    private void onMicTapped() {
        hideKeyboard();
        boolean aa = UniversalSearch.isAndroidAutoConnected();
        boolean ok = UniversalSearch.triggerVoiceSearch(getContext(), aa);
        if (aa) {
            setTemporaryStatus("Listening on phone via Android Auto\u2026");
        } else if (!ok) {
            setTemporaryStatus("No voice search app available");
        }
    }

    private void onAndroidAutoVoiceBannerTapped() {
        hideKeyboard();
        if (UniversalSearch.isAndroidAutoConnected()) {
            AndroidAuto.sendMediaKey(getContext(), UniversalSearch.AA_VOICE_KEYCODE);
            setTemporaryStatus("Listening on phone via Android Auto\u2026");
        } else if (AndroidAuto.open(getContext())) {
            close();
        } else {
            setTemporaryStatus("AA receiver is not installed");
        }
    }

    private void onAndroidAutoMapsTapped() {
        hideKeyboard();
        if (UniversalSearch.isAndroidAutoConnected()) {
            AndroidAuto.sendMediaKey(getContext(), UniversalSearch.AA_NAV_KEYCODE);
            AndroidAuto.open(getContext());
            close();
        } else if (AndroidAuto.open(getContext())) {
            close();
        } else {
            setTemporaryStatus("AA receiver is not installed");
        }
    }

    private void setTemporaryStatus(String msg) {
        statusOverride = msg == null ? "" : msg;
        updateFooter();
        removeCallbacks(clearStatus);
        postDelayed(clearStatus, 2600);
    }

    private void submitQuery(String query) {
        if (query.isEmpty()) return;
        UniversalSearch.Place p = new UniversalSearch.Place(
                "", query, "", null, null, selectedPkg, System.currentTimeMillis());
        launchAndRemember(p);
    }

    private void onShortcutTap(boolean isHome) {
        UniversalSearch.Place p = isHome ? store.getHome() : store.getWork();
        if (p == null) {
            showEditShortcutDialog(isHome);
            return;
        }
        launchAndRemember(p);
    }

    private void launchAndRemember(UniversalSearch.Place place) {
        if (place == null) return;
        String pkg = selectedPkg;
        UniversalSearch.Place toStore = place.copy();
        toStore.navPkg = pkg;
        toStore.updatedMs = System.currentTimeMillis();
        store.addRecent(toStore);

        String queryOrLabel = place.label;
        boolean launched = UniversalSearch.launch(
                getContext(), pkg, queryOrLabel, place.latOrNaN(), place.lonOrNaN());
        if (launched) {
            close();
        } else {
            setTemporaryStatus("Couldn\u2019t open " + selectedAppLabel());
        }
    }

    private void rebuildChips() {
        chipsRow.removeAllViews();
        if (navTargets.isEmpty()) {
            EmptyChip chip = new EmptyChip(getContext());
            chip.applyTheme(theme);
            chipsRow.addView(chip, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, 40));
            return;
        }
        for (int i = 0; i < navTargets.size(); i++) {
            UniversalSearch.NavTarget target = navTargets.get(i);
            NavChip chip = new NavChip(getContext(), target, target.pkg.equals(selectedPkg));
            chip.applyTheme(theme);
            chip.setOnClickListener(v -> selectNavTarget(target.pkg));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, 40);
            if (i > 0) lp.leftMargin = 10;
            chipsRow.addView(chip, lp);
        }
    }

    private void refreshShortcuts() {
        homeTile.bind(store.getHome());
        workTile.bind(store.getWork());
    }

    private void rebuildList() {
        listCol.removeAllViews();
        String query = currentQuery();
        String appName = selectedAppLabel();
        List<UniversalSearch.Place> recents = store.getRecents();
        int rowW = CARD_W - 24;

        if (isAndroidAutoSelected()) {
            AndroidAutoBanner aaBanner = new AndroidAutoBanner(getContext(),
                    this::onAndroidAutoVoiceBannerTapped,
                    this::onAndroidAutoMapsTapped);
            aaBanner.applyTheme(theme);
            listCol.addView(aaBanner, new LinearLayout.LayoutParams(rowW, 112));
        }

        if (!query.isEmpty()) {
            String subLabel = isAndroidAutoSelected()
                    ? (UniversalSearch.isAndroidAutoConnected()
                            ? "Tap or press Enter to ask Android Auto Voice on phone"
                            : "Tap or press Enter to open Android Auto")
                    : "Tap or press Enter to open " + appName;
            DirectSearchRow directRow = new DirectSearchRow(getContext(), query, appName, subLabel);
            directRow.applyTheme(theme);
            directRow.setOnClickListener(v -> submitQuery(query));
            listCol.addView(directRow, new LinearLayout.LayoutParams(rowW, 64));

            String qLower = query.toLowerCase(Locale.ROOT);
            List<UniversalSearch.Place> matches = new ArrayList<>();
            for (int i = 0; i < recents.size(); i++) {
                UniversalSearch.Place p = recents.get(i);
                if (p.label.toLowerCase(Locale.ROOT).contains(qLower)
                        || p.address.toLowerCase(Locale.ROOT).contains(qLower)) {
                    matches.add(p);
                }
            }
            if (!matches.isEmpty()) {
                SectionHeader header = new SectionHeader(getContext(), "MATCHING RECENTS", false);
                header.applyTheme(theme);
                listCol.addView(header, new LinearLayout.LayoutParams(rowW, 30));

                int shownCount = 0;
                for (int i = 0; i < recents.size(); i++) {
                    final int idx = i;
                    UniversalSearch.Place p = recents.get(i);
                    if (!p.label.toLowerCase(Locale.ROOT).contains(qLower)
                            && !p.address.toLowerCase(Locale.ROOT).contains(qLower)) {
                        continue;
                    }
                    RecentRow row = new RecentRow(getContext(), p, shownCount > 0);
                    shownCount++;
                    row.applyTheme(theme);
                    row.setOnClickListener(v -> launchAndRemember(p));
                    row.setOnLongClickListener(v -> {
                        showRecentActionsDialog(p, idx);
                        return true;
                    });
                    listCol.addView(row, new LinearLayout.LayoutParams(rowW, 60));
                }
            }
            scroll.scrollTo(0, 0);
            return;
        }

        SectionHeader header = new SectionHeader(getContext(), "RECENTS", !recents.isEmpty());
        header.applyTheme(theme);
        header.setOnClear(() -> {
            store.clearRecents();
            rebuildList();
        });
        listCol.addView(header, new LinearLayout.LayoutParams(rowW, 32));

        if (recents.isEmpty()) {
            EmptyListRow empty = new EmptyListRow(getContext(),
                    "No recent destinations yet \u2014 search above or tap Home / Work");
            empty.applyTheme(theme);
            listCol.addView(empty, new LinearLayout.LayoutParams(rowW, 130));
        } else {
            for (int i = 0; i < recents.size(); i++) {
                final int idx = i;
                UniversalSearch.Place p = recents.get(i);
                RecentRow row = new RecentRow(getContext(), p, i > 0);
                row.applyTheme(theme);
                row.setOnClickListener(v -> launchAndRemember(p));
                row.setOnLongClickListener(v -> {
                    showRecentActionsDialog(p, idx);
                    return true;
                });
                listCol.addView(row, new LinearLayout.LayoutParams(rowW, 60));
            }
        }
        scroll.scrollTo(0, 0);
    }

    private void updateFooter() {
        String left;
        if (!statusOverride.isEmpty()) {
            left = statusOverride;
        } else if (isAndroidAutoSelected()) {
            left = UniversalSearch.isAndroidAutoConnected()
                    ? "Android Auto active \u00b7 phone internet & voice ready"
                    : "Android Auto disconnected \u00b7 tap above to open Android Auto";
        } else if (UniversalSearch.isAndroidAutoConnected()) {
            left = "Android Auto active \u00b7 mic triggers phone voice";
        } else if (navTargets.isEmpty()) {
            left = "No nav app detected \u00b7 using geo: intent";
        } else {
            left = "Long-press Home, Work, or any recent to edit";
        }
        String right = navTargets.isEmpty() ? "" : "Target: " + selectedAppLabel();
        footerBar.update(left, right, !statusOverride.isEmpty());
    }

    private void hideKeyboard() {
        InputMethodManager imm = getContext().getSystemService(InputMethodManager.class);
        if (imm != null && getWindowToken() != null) {
            imm.hideSoftInputFromWindow(getWindowToken(), 0);
        }
        input.clearFocus();
        card.requestFocus();
    }

    private void dismissDialog() {
        if (activeDialog != null) {
            activeDialog.dismiss();
            activeDialog = null;
        }
    }

    // ---- Modal Sub-Dialogs (Set Home / Work, Recent Actions) -----------------------------------

    private void showEditShortcutDialog(boolean isHome) {
        dismissDialog();
        Context c = getContext();
        Theme t = theme;
        UniversalSearch.Place existing = isHome ? store.getHome() : store.getWork();
        String title = (existing == null ? "Set " : "Edit ") + (isHome ? "Home" : "Work");
        boolean hasGps = UniversalSearch.hasCoords(lastLat, lastLon);

        Dialog dialog = new Dialog(c);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        int dw = 480, pad = 12, margin = 22;
        int innerW = dw - margin * 2;
        int dh = hasGps ? 268 : 214;

        FrameLayout dOuter = new FrameLayout(c);
        dOuter.setPadding(pad, pad, pad, pad);
        dOuter.setClipChildren(false);
        dOuter.setClipToPadding(false);

        final CardDrawable dBg = new CardDrawable(24).theme(t);
        FrameLayout dCard = new FrameLayout(c) {
            @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
                dBg.setBounds(0, 0, w, h);
            }
            @Override protected void onDraw(Canvas canvas) {
                dBg.draw(canvas);
            }
        };
        dCard.setWillNotDraw(false);
        dCard.setClipChildren(true);
        dOuter.addView(dCard, new FrameLayout.LayoutParams(dw, dh));

        DialogTitle titleView = new DialogTitle(c, t, title,
                existing != null && existing.hasCoords()
                        ? UniversalSearch.formatCoord(existing.lat) + ", " + UniversalSearch.formatCoord(existing.lon)
                        : "Enter an address or place name");
        Ui.place(dCard, titleView, margin, 18, innerW - 48, 48);

        CloseBtn dClose = new CloseBtn(c);
        dClose.applyTheme(t);
        dClose.setOnClickListener(v -> dialog.dismiss());
        Ui.place(dCard, dClose, dw - margin - 40, 18, 40, 40);

        final SearchBoxBg fieldBg = new SearchBoxBg().theme(t);
        EditText field = new EditText(c);
        field.setSingleLine(true);
        field.setTypeface(Ui.MEDIUM);
        field.setTextSize(16);
        field.setTextColor(t.ink);
        field.setHintTextColor(t.ink3);
        field.setPadding(16, 0, 16, 0);
        field.setBackground(fieldBg);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        field.setHint(isHome ? "e.g. Mannerheimintie 10, Helsinki" : "e.g. Office address");
        if (existing != null && !existing.label.isEmpty()) {
            field.setText(existing.label);
        } else if (!currentQuery().isEmpty()) {
            field.setText(currentQuery());
        }
        field.setSelection(field.getText().length());
        field.setOnFocusChangeListener((v, focus) -> {
            fieldBg.focused(focus);
            field.invalidate();
        });
        Ui.place(dCard, field, margin, 78, innerW, 52);

        int y = 144;
        if (hasGps) {
            Btn gpsBtn = new Btn(c)
                    .label("Use current GPS (" + UniversalSearch.formatCoord(lastLat)
                            + ", " + UniversalSearch.formatCoord(lastLon) + ")", Ui.text(Ui.BOLD, 13.5f))
                    .radius(13);
            gpsBtn.colors(t.accentSoft, t.fillActive, t.accent);
            gpsBtn.setOnClickListener(v -> {
                String lbl = field.getText() == null ? "" : field.getText().toString().trim();
                if (lbl.isEmpty()) lbl = isHome ? "Home" : "Work";
                UniversalSearch.Place p = new UniversalSearch.Place(
                        isHome ? "home" : "work", lbl, "", lastLat, lastLon, selectedPkg, System.currentTimeMillis());
                if (isHome) store.setHome(p);
                else store.setWork(p);
                refreshShortcuts();
                setTemporaryStatus((isHome ? "Home" : "Work") + " saved to current GPS");
                dialog.dismiss();
            });
            Ui.place(dCard, gpsBtn, margin, y, innerW, 44);
            y += 54;
        }

        int btnGap = 10;
        int clearW = existing != null ? 96 : 0;
        int cancelW = 96;
        int saveW = innerW - cancelW - btnGap - (clearW > 0 ? clearW + btnGap : 0);
        int x = margin;

        if (clearW > 0) {
            Btn clearShortcut = new Btn(c).label("Clear", Ui.text(Ui.BOLD, 15)).radius(13);
            clearShortcut.colors(Theme.alpha(t.red, t.night ? 0.24f : 0.14f), t.fillActive, t.red);
            clearShortcut.setOnClickListener(v -> {
                if (isHome) store.clearHome();
                else store.clearWork();
                refreshShortcuts();
                setTemporaryStatus((isHome ? "Home" : "Work") + " cleared");
                dialog.dismiss();
            });
            Ui.place(dCard, clearShortcut, x, y, clearW, 48);
            x += clearW + btnGap;
        }

        Btn cancel = new Btn(c).label("Cancel", Ui.text(Ui.BOLD, 15)).radius(13);
        cancel.colors(t.fill, t.fillActive, t.ink2);
        cancel.setOnClickListener(v -> dialog.dismiss());
        Ui.place(dCard, cancel, x, y, cancelW, 48);
        x += cancelW + btnGap;

        Btn save = new Btn(c).label("Save", Ui.text(Ui.BOLD, 15)).radius(13);
        save.colors(t.accent, Theme.over(0x33000000, t.accent), 0xFFFFFFFF);
        save.setOnClickListener(v -> {
            String lbl = field.getText() == null ? "" : field.getText().toString().trim();
            if (lbl.isEmpty()) return;
            UniversalSearch.Place p = new UniversalSearch.Place(
                    isHome ? "home" : "work", lbl, "",
                    existing != null && existing.label.equals(lbl) ? existing.lat : null,
                    existing != null && existing.label.equals(lbl) ? existing.lon : null,
                    selectedPkg, System.currentTimeMillis());
            if (isHome) store.setHome(p);
            else store.setWork(p);
            refreshShortcuts();
            setTemporaryStatus((isHome ? "Home" : "Work") + " updated");
            dialog.dismiss();
        });
        Ui.place(dCard, save, x, y, saveW, 48);

        dialog.setContentView(dOuter);
        dialog.setOnDismissListener(d -> {
            if (activeDialog == dialog) activeDialog = null;
        });
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setDimAmount(0.55f);
            w.setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        activeDialog = dialog;
        dialog.show();
    }

    private void showRecentActionsDialog(UniversalSearch.Place place, int recentIdx) {
        dismissDialog();
        Context c = getContext();
        Theme t = theme;

        Dialog dialog = new Dialog(c);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        int dw = 420, pad = 12, margin = 20;
        int innerW = dw - margin * 2;
        boolean canRemove = recentIdx >= 0;
        int dh = canRemove ? 268 : 212;

        FrameLayout dOuter = new FrameLayout(c);
        dOuter.setPadding(pad, pad, pad, pad);
        dOuter.setClipChildren(false);
        dOuter.setClipToPadding(false);

        final CardDrawable dBg = new CardDrawable(24).theme(t);
        FrameLayout dCard = new FrameLayout(c) {
            @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
                dBg.setBounds(0, 0, w, h);
            }
            @Override protected void onDraw(Canvas canvas) {
                dBg.draw(canvas);
            }
        };
        dCard.setWillNotDraw(false);
        dCard.setClipChildren(true);
        dOuter.addView(dCard, new FrameLayout.LayoutParams(dw, dh));

        DialogTitle titleView = new DialogTitle(c, t, place.label, place.subtitle());
        Ui.place(dCard, titleView, margin, 18, innerW - 48, 48);

        CloseBtn dClose = new CloseBtn(c);
        dClose.applyTheme(t);
        dClose.setOnClickListener(v -> dialog.dismiss());
        Ui.place(dCard, dClose, dw - margin - 40, 18, 40, 40);

        int y = 80;
        Btn setHome = new Btn(c).label("Set as Home", Ui.text(Ui.BOLD, 15)).radius(13);
        setHome.colors(t.fill, t.fillActive, t.ink);
        setHome.setOnClickListener(v -> {
            store.setHome(place);
            refreshShortcuts();
            setTemporaryStatus("Saved \"" + place.label + "\" as Home");
            dialog.dismiss();
        });
        Ui.place(dCard, setHome, margin, y, innerW, 48);
        y += 56;

        Btn setWork = new Btn(c).label("Set as Work", Ui.text(Ui.BOLD, 15)).radius(13);
        setWork.colors(t.fill, t.fillActive, t.ink);
        setWork.setOnClickListener(v -> {
            store.setWork(place);
            refreshShortcuts();
            setTemporaryStatus("Saved \"" + place.label + "\" as Work");
            dialog.dismiss();
        });
        Ui.place(dCard, setWork, margin, y, innerW, 48);
        y += 56;

        if (canRemove) {
            Btn remove = new Btn(c).label("Remove from Recents", Ui.text(Ui.BOLD, 15)).radius(13);
            remove.colors(Theme.alpha(t.red, t.night ? 0.24f : 0.14f), t.fillActive, t.red);
            remove.setOnClickListener(v -> {
                store.removeRecent(recentIdx);
                rebuildList();
                dialog.dismiss();
            });
            Ui.place(dCard, remove, margin, y, innerW, 48);
        }

        dialog.setContentView(dOuter);
        dialog.setOnDismissListener(d -> {
            if (activeDialog == dialog) activeDialog = null;
        });
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setDimAmount(0.55f);
            w.setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        activeDialog = dialog;
        dialog.show();
    }

    // ---- Custom Views & Drawables --------------------------------------------------------------

    private static final class SearchBoxBg extends android.graphics.drawable.Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private int fill, hairline, focusBorder;
        private boolean isFocused;

        SearchBoxBg theme(Theme t) {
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
            r.set(0, 0, w, h);
            c.drawRoundRect(r, 16f, 16f, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(isFocused ? 1.8f : 1f);
            paint.setColor(isFocused ? focusBorder : hairline);
            float inset = isFocused ? 0.9f : 0.5f;
            r.set(inset, inset, w - inset, h - inset);
            c.drawRoundRect(r, 16f - inset, 16f - inset, paint);
        }

        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(android.graphics.ColorFilter cf) {}
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    private final class SearchGlyph extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        SearchGlyph(Context c) {
            super(c);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override protected void onDraw(Canvas c) {
            float cx = getWidth() / 2f - 1.5f;
            float cy = getHeight() / 2f - 1.5f;
            float r = 7.5f;
            paint.setStrokeWidth(2.2f);
            paint.setColor(theme.ink2);
            c.drawCircle(cx, cy, r, paint);
            c.drawLine(cx + r * 0.72f, cy + r * 0.72f, cx + r + 5.5f, cy + r + 5.5f, paint);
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
            float cx = getWidth() / 2f, cy = getHeight() / 2f, rad = 13f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(isPressed() ? fillPressed : fill);
            c.drawCircle(cx, cy, rad, paint);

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
            float cx = getWidth() / 2f, cy = getHeight() / 2f, rad = Math.min(cx, cy);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(isPressed() ? fillPressed : fill);
            c.drawCircle(cx, cy, rad, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2.2f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setColor(fg);
            float d = 5.5f;
            c.drawLine(cx - d, cy - d, cx + d, cy + d, paint);
            c.drawLine(cx - d, cy + d, cx + d, cy - d, paint);
        }
    }

    private static final class NavChip extends View implements Theme.Themed {
        final UniversalSearch.NavTarget target;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final TextPaint text = Ui.text(Ui.MEDIUM, 14f);
        private final TextPaint badgePaint = Ui.text(Ui.BOLD, 11f);
        private final RectF r = new RectF();
        private final RectF iconRect = new RectF();
        private Theme theme = Theme.DAY;
        private boolean selected;
        private float textW;
        private String badgeText = "";
        private float badgePillW;

        NavChip(Context c, UniversalSearch.NavTarget target, boolean selected) {
            super(c);
            this.target = target;
            this.selected = selected;
            Ui.press(this);
            setClickable(true);
            measureLabel();
        }

        void setSelectedTarget(boolean selected) {
            if (this.selected == selected) return;
            this.selected = selected;
            measureLabel();
            requestLayout();
            invalidate();
        }

        private void measureLabel() {
            text.setTypeface(selected ? Ui.BOLD : Ui.MEDIUM);
            textW = text.measureText(target.label);
            if (target.isOnlinePhone) {
                badgeText = UniversalSearch.isAndroidAutoConnected()
                        ? "Phone \u00b7 Live"
                        : "Phone \u00b7 Connect AA";
                badgePillW = badgePaint.measureText(badgeText) + 14f;
            } else {
                badgeText = "";
                badgePillW = 0f;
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

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            measureLabel();
            int iconSpace = target.icon != null ? 24 + 8 : 16;
            int badgeSpace = badgePillW > 0f ? Math.round(8f + badgePillW) : 0;
            int dotSpace = target.offlineCapable ? 12 : 0;
            int w = Math.round(14 + iconSpace + textW + badgeSpace + dotSpace + 14);
            setMeasuredDimension(Math.max(88, w), 40);
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;

            int bg = selected ? theme.accentSoft : (isPressed() ? theme.fillActive : theme.surface2);
            int border = selected ? theme.accent : theme.hairline;
            float strokeW = selected ? 1.5f : 1f;

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(bg);
            r.set(0, 0, w, h);
            c.drawRoundRect(r, 13f, 13f, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(strokeW);
            paint.setColor(border);
            float inset = strokeW / 2f;
            r.set(inset, inset, w - inset, h - inset);
            c.drawRoundRect(r, 13f - inset, 13f - inset, paint);

            float x = 14f;
            if (target.icon != null && !target.icon.isRecycled()) {
                float top = (h - 24f) / 2f;
                iconRect.set(x, top, x + 24f, top + 24f);
                c.drawBitmap(target.icon, null, iconRect, paint);
                x += 24f + 8f;
            } else {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(selected ? theme.accent : theme.ink3);
                c.drawCircle(x + 4f, h / 2f, 4f, paint);
                x += 16f;
            }

            text.setTypeface(selected ? Ui.BOLD : Ui.MEDIUM);
            text.setColor(selected ? theme.accent : theme.ink2);
            Paint.FontMetrics fm = text.getFontMetrics();
            c.drawText(target.label, x, h / 2f - (fm.ascent + fm.descent) / 2f, text);
            x += textW;

            if (!badgeText.isEmpty()) {
                boolean live = UniversalSearch.isAndroidAutoConnected();
                float bx = x + 8f;
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(live ? theme.greenSoft : theme.fill);
                r.set(bx, h / 2f - 10f, bx + badgePillW, h / 2f + 10f);
                c.drawRoundRect(r, 10f, 10f, paint);

                badgePaint.setColor(live ? theme.green : theme.ink2);
                badgePaint.setTextAlign(Paint.Align.CENTER);
                Paint.FontMetrics bfm = badgePaint.getFontMetrics();
                c.drawText(badgeText, bx + badgePillW / 2f,
                        h / 2f - (bfm.ascent + bfm.descent) / 2f, badgePaint);
            } else if (target.offlineCapable) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(theme.green);
                c.drawCircle(x + 8f, h / 2f, 3.2f, paint);
            }
        }
    }

    private static final class EmptyChip extends View implements Theme.Themed {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint text = Ui.text(Ui.MEDIUM, 13.5f);
        private final RectF r = new RectF();
        private final String label = "Default geo: navigation";
        private Theme theme = Theme.DAY;

        EmptyChip(Context c) {
            super(c);
        }

        @Override public void applyTheme(Theme t) {
            theme = t;
            invalidate();
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            setMeasuredDimension(Math.round(text.measureText(label) + 28f), 40);
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(theme.surface2);
            r.set(0, 0, w, h);
            c.drawRoundRect(r, 13f, 13f, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(theme.hairline);
            r.set(0.5f, 0.5f, w - 0.5f, h - 0.5f);
            c.drawRoundRect(r, 12.5f, 12.5f, paint);

            text.setColor(theme.ink2);
            Paint.FontMetrics fm = text.getFontMetrics();
            c.drawText(label, 14f, h / 2f - (fm.ascent + fm.descent) / 2f, text);
        }
    }

    private static final class ShortcutTile extends View implements Theme.Themed {
        private final boolean isHome;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final android.graphics.Path housePath = new android.graphics.Path();
        private final TextPaint titlePaint = Ui.text(Ui.BOLD, 15.5f);
        private final TextPaint subPaint = Ui.text(Ui.REGULAR, 13f);
        private Theme theme = Theme.DAY;
        private UniversalSearch.Place place;
        private String fittedSub = "";

        ShortcutTile(Context c, boolean isHome) {
            super(c);
            this.isHome = isHome;
            float cx = 34f, cy = 34f;
            housePath.moveTo(cx - 8f, cy - 1f);
            housePath.lineTo(cx, cy - 8.5f);
            housePath.lineTo(cx + 8f, cy - 1f);
            housePath.lineTo(cx + 6.5f, cy - 1f);
            housePath.lineTo(cx + 6.5f, cy + 7.5f);
            housePath.lineTo(cx - 6.5f, cy + 7.5f);
            housePath.close();
            Ui.press(this);
            setClickable(true);
            setLongClickable(true);
            bind(null);
        }

        void bind(UniversalSearch.Place p) {
            this.place = p;
            refit(getWidth());
            invalidate();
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
            String raw = place != null ? place.label : "Long-press to set";
            float avail = w > 0 ? Math.max(80f, w - 76f) : 240f;
            fittedSub = Ui.fit(raw, subPaint, avail);
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;

            boolean set = place != null;
            int bg = isPressed() ? theme.fillActive : theme.surface2;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(bg);
            r.set(0, 0, w, h);
            c.drawRoundRect(r, 16f, 16f, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(set ? Theme.alpha(isHome ? theme.accent : theme.green, 0.35f) : theme.hairline);
            r.set(0.5f, 0.5f, w - 0.5f, h - 0.5f);
            c.drawRoundRect(r, 15.5f, 15.5f, paint);

            // Icon badge
            int badgeBg = set
                    ? (isHome ? theme.accentSoft : theme.greenSoft)
                    : theme.fill;
            int badgeFg = set
                    ? (isHome ? theme.accent : theme.green)
                    : theme.ink2;

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(badgeBg);
            r.set(14f, 14f, 54f, 54f);
            c.drawRoundRect(r, 12f, 12f, paint);

            drawGlyph(c, 34f, 34f, badgeFg);

            titlePaint.setColor(theme.ink);
            c.drawText(isHome ? "Home" : "Work", 66f, 29f, titlePaint);

            subPaint.setColor(set ? theme.ink2 : theme.ink3);
            c.drawText(fittedSub, 66f, 49f, subPaint);
        }

        private void drawGlyph(Canvas c, float cx, float cy, int color) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setColor(color);
            if (isHome) {
                c.drawPath(housePath, paint);
            } else {
                r.set(cx - 8f, cy - 4.5f, cx + 8f, cy + 7.5f);
                c.drawRoundRect(r, 2.2f, 2.2f, paint);
                r.set(cx - 3.5f, cy - 8f, cx + 3.5f, cy - 4.5f);
                c.drawRoundRect(r, 1.2f, 1.2f, paint);
            }
        }
    }

    private static final class AndroidAutoBanner extends FrameLayout implements Theme.Themed {
        private static final String SUBTITLE =
                "Android Auto uses your phone's internet \u00b7 Voice navigates directly";

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final TextPaint subPaint = Ui.text(Ui.REGULAR, 13f);
        private final Btn askBtn;
        private final Btn mapsBtn;
        private String fittedSub = SUBTITLE;
        private Theme theme = Theme.DAY;

        AndroidAutoBanner(Context c, Runnable onVoice, Runnable onMaps) {
            super(c);
            setWillNotDraw(false);
            setClickable(true);
            setOnClickListener(v -> onVoice.run());

            askBtn = new Btn(c)
                    .icon(R.drawable.ic_mic, 20)
                    .label("Ask Android Auto (Voice Search)", Ui.text(Ui.BOLD, 15f))
                    .radius(13f)
                    .skin((b, t) -> b.colors(t.accent, Theme.over(0x33000000, t.accent), 0xFFFFFFFF));
            askBtn.setOnClickListener(v -> onVoice.run());
            Ui.place(this, askBtn, 20, 14, 438, 46);

            mapsBtn = new Btn(c)
                    .icon(R.drawable.ic_guide, 18)
                    .label("Open Android Auto Maps", Ui.text(Ui.BOLD, 13.5f))
                    .radius(13f)
                    .skin((b, t) -> b.colors(t.surface, t.fillActive, t.accent)
                            .stroke(Theme.alpha(t.accent, 0.35f), 1f));
            mapsBtn.setOnClickListener(v -> onMaps.run());
            Ui.place(this, mapsBtn, 468, 14, 248, 46);
        }

        @Override public void applyTheme(Theme t) {
            theme = t;
            askBtn.applyTheme(t);
            mapsBtn.applyTheme(t);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            float avail = w > 0 ? Math.max(120f, w - 44f) : 680f;
            fittedSub = Ui.fit(SUBTITLE, subPaint, avail);
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(theme.accentSoft);
            r.set(8f, 3f, w - 8f, h - 3f);
            c.drawRoundRect(r, 14f, 14f, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(Theme.alpha(theme.accent, 0.35f));
            r.set(8.5f, 3.5f, w - 8.5f, h - 3.5f);
            c.drawRoundRect(r, 13.5f, 13.5f, paint);

            subPaint.setColor(theme.ink2);
            c.drawText(fittedSub, 22f, 88f, subPaint);
        }
    }

    private static final class DirectSearchRow extends View implements Theme.Themed {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final TextPaint title = Ui.text(Ui.BOLD, 16f);
        private final TextPaint sub = Ui.text(Ui.REGULAR, 13f);
        private final String rawTitle, subLabel;
        private String fittedTitle = "", fittedSub = "";
        private Theme theme = Theme.DAY;

        DirectSearchRow(Context c, String query, String appName, String subLabel) {
            super(c);
            this.rawTitle = "Search \u201c" + query + "\u201d in " + appName;
            this.subLabel = subLabel;
            Ui.press(this);
            setClickable(true);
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
            float avail = w > 0 ? Math.max(120f, w - 92f) : 520f;
            fittedTitle = Ui.fit(rawTitle, title, avail);
            fittedSub = Ui.fit(subLabel, sub, avail);
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(isPressed() ? theme.fillActive : theme.accentSoft);
            r.set(8f, 3f, w - 8f, h - 3f);
            c.drawRoundRect(r, 14f, 14f, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(Theme.alpha(theme.accent, 0.35f));
            r.set(8.5f, 3.5f, w - 8.5f, h - 3.5f);
            c.drawRoundRect(r, 13.5f, 13.5f, paint);

            // Search circle badge
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(theme.accent);
            c.drawCircle(36f, h / 2f, 15f, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setColor(0xFFFFFFFF);
            c.drawCircle(34.5f, h / 2f - 1.5f, 5.2f, paint);
            c.drawLine(38.5f, h / 2f + 2.5f, 42.5f, h / 2f + 6.5f, paint);

            title.setColor(theme.accent);
            c.drawText(fittedTitle, 64f, 28f, title);

            sub.setColor(theme.ink2);
            c.drawText(fittedSub, 64f, 47f, sub);

            // Right arrow
            paint.setColor(theme.accent);
            float ax = w - 28f, ay = h / 2f;
            c.drawLine(ax - 5f, ay - 5f, ax, ay, paint);
            c.drawLine(ax - 5f, ay + 5f, ax, ay, paint);
        }
    }

    private static final class SectionHeader extends View implements Theme.Themed {
        private final TextPaint labelPaint = Ui.text(Ui.BOLD, 11.5f, 0.06f);
        private final TextPaint clearPaint = Ui.text(Ui.BOLD, 12.5f);
        private final String label;
        private final boolean showClear;
        private Runnable onClear;
        private Theme theme = Theme.DAY;

        SectionHeader(Context c, String label, boolean showClear) {
            super(c);
            this.label = label;
            this.showClear = showClear;
            clearPaint.setTextAlign(Paint.Align.RIGHT);
            if (showClear) {
                setClickable(true);
                setSoundEffectsEnabled(false);
                setOnClickListener(v -> {
                    if (onClear != null) onClear.run();
                });
            }
        }

        void setOnClear(Runnable r) {
            onClear = r;
        }

        @Override public void applyTheme(Theme t) {
            theme = t;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            labelPaint.setColor(theme.ink3);
            Paint.FontMetrics fm = labelPaint.getFontMetrics();
            float base = h / 2f - (fm.ascent + fm.descent) / 2f + 2f;
            c.drawText(label, 14f, base, labelPaint);

            if (showClear) {
                clearPaint.setColor(theme.accent);
                c.drawText("Clear", w - 16f, base, clearPaint);
            }
        }
    }

    private static final class RecentRow extends View implements Theme.Themed {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final TextPaint title = Ui.text(Ui.MEDIUM, 16f);
        private final TextPaint sub = Ui.text(Ui.REGULAR, 13f);
        private final TextPaint appTag = Ui.text(Ui.BOLD, 11.5f);
        private final UniversalSearch.Place place;
        private final boolean divider;
        private final String appTagText;
        private String fittedTitle = "", fittedSub = "";
        private float tagW;
        private Theme theme = Theme.DAY;

        RecentRow(Context c, UniversalSearch.Place place, boolean divider) {
            super(c);
            this.place = place;
            this.divider = divider;
            this.appTagText = place.navPkg != null && !place.navPkg.isEmpty()
                    ? UniversalSearch.displayNameForPackage(place.navPkg)
                    : "";
            this.tagW = appTagText.isEmpty() ? 0f : appTag.measureText(appTagText) + 18f;
            Ui.press(this);
            setClickable(true);
            setLongClickable(true);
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
            float avail = w > 0 ? Math.max(120f, w - 88f - (tagW > 0 ? tagW + 16f : 24f)) : 480f;
            fittedTitle = Ui.fit(place.label, title, avail);
            fittedSub = Ui.fit(place.subtitle(), sub, avail);
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;

            if (divider && !isPressed()) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(theme.hairline);
                c.drawRect(60f, 0f, w - 16f, 1f, paint);
            }
            if (isPressed()) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(theme.fill);
                r.set(8f, 2f, w - 8f, h - 2f);
                c.drawRoundRect(r, 13f, 13f, paint);
            }

            // Left icon badge (pin if coords, clock if text query)
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(theme.fill);
            c.drawCircle(34f, h / 2f, 16f, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.8f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setColor(place.hasCoords() ? theme.accent : theme.ink2);
            if (place.hasCoords()) {
                c.drawCircle(34f, h / 2f - 2f, 5f, paint);
                c.drawLine(34f, h / 2f + 3f, 34f, h / 2f + 7f, paint);
            } else {
                c.drawCircle(34f, h / 2f, 6.5f, paint);
                c.drawLine(34f, h / 2f - 3.5f, 34f, h / 2f, paint);
                c.drawLine(34f, h / 2f, 36.8f, h / 2f + 1.8f, paint);
            }

            title.setColor(theme.ink);
            c.drawText(fittedTitle, 62f, 27f, title);

            sub.setColor(theme.ink2);
            c.drawText(fittedSub, 62f, 46f, sub);

            if (tagW > 0) {
                float px = w - 16f - tagW;
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(theme.fill);
                r.set(px, h / 2f - 12f, px + tagW, h / 2f + 12f);
                c.drawRoundRect(r, 11f, 11f, paint);

                appTag.setColor(theme.ink2);
                appTag.setTextAlign(Paint.Align.CENTER);
                Paint.FontMetrics fm = appTag.getFontMetrics();
                c.drawText(appTagText, px + tagW / 2f, h / 2f - (fm.ascent + fm.descent) / 2f, appTag);
            }
        }
    }

    private static final class EmptyListRow extends View implements Theme.Themed {
        private final TextPaint text = Ui.text(Ui.MEDIUM, 14.5f);
        private final String msg;
        private Theme theme = Theme.DAY;

        EmptyListRow(Context c, String msg) {
            super(c);
            this.msg = msg;
            text.setTextAlign(Paint.Align.CENTER);
        }

        @Override public void applyTheme(Theme t) {
            theme = t;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            text.setColor(theme.ink3);
            Paint.FontMetrics fm = text.getFontMetrics();
            c.drawText(msg, getWidth() / 2f, getHeight() / 2f - (fm.ascent + fm.descent) / 2f, text);
        }
    }

    private static final class FooterBar extends View implements Theme.Themed {
        private final TextPaint leftPaint = Ui.text(Ui.MEDIUM, 12.5f);
        private final TextPaint rightPaint = Ui.text(Ui.BOLD, 12.5f);
        private String left = "", right = "";
        private boolean highlight;
        private Theme theme = Theme.DAY;

        FooterBar(Context c) {
            super(c);
            rightPaint.setTextAlign(Paint.Align.RIGHT);
        }

        void update(String left, String right, boolean highlight) {
            this.left = left == null ? "" : left;
            this.right = right == null ? "" : right;
            this.highlight = highlight;
            invalidate();
        }

        @Override public void applyTheme(Theme t) {
            theme = t;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            Paint.FontMetrics fm = leftPaint.getFontMetrics();
            float base = h / 2f - (fm.ascent + fm.descent) / 2f;

            float rightW = right.isEmpty() ? 0f : rightPaint.measureText(right) + 16f;
            float leftAvail = Math.max(120f, w - 40f - rightW);

            leftPaint.setColor(highlight ? theme.accent : theme.ink3);
            c.drawText(Ui.fit(left, leftPaint, leftAvail), 20f, base, leftPaint);

            if (!right.isEmpty()) {
                rightPaint.setColor(theme.ink2);
                c.drawText(right, w - 20f, base, rightPaint);
            }
        }
    }

    private static final class DialogTitle extends View {
        private final TextPaint titlePaint = Ui.text(Ui.BOLD, 19f);
        private final TextPaint subPaint = Ui.text(Ui.REGULAR, 13f);
        private final String title, sub;

        DialogTitle(Context c, Theme t, String title, String sub) {
            super(c);
            this.title = title == null ? "" : title;
            this.sub = sub == null ? "" : sub;
            titlePaint.setColor(t.ink);
            subPaint.setColor(t.ink2);
        }

        @Override protected void onDraw(Canvas c) {
            float w = Math.max(80f, getWidth());
            c.drawText(Ui.fit(title, titlePaint, w), 0f, 22f, titlePaint);
            c.drawText(Ui.fit(sub, subPaint, w), 0f, 43f, subPaint);
        }
    }
}
