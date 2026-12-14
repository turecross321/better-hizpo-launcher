package dev.hizpo.launcher;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.text.TextPaint;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import java.util.List;

/**
 * The picker behind a steering stalk row: what the button does, in groups, and (for "Open custom app…") which
 * installed app. Dialogs drawn like the test drive picker (RouteTestUi.showPicker): a card on a dimmed screen,
 * finger-sized rows, the current choice in the accent colour.
 */
final class StalkPickerUi {
    private static final int CARD_W = 480, CARD_H = 500, PAD = 12, HEADER_H = 76, FOOTER_H = 74;
    private static final int LIST_BOTTOM_PAD = 14;
    private static final int ACTION_ROW_H = 54, APP_ROW_H = 56, SECTION_H = 40;

    private StalkPickerUi() { }

    /** Lists every action of the button in slot; saves the one tapped, calls onChanged and closes. */
    static Dialog showActionPicker(Context c, Theme t, int slot, List<AppCatalog.App> installedApps,
                                   Runnable onChanged) {
        String current = StalkKeys.actionId(c, slot);
        Frame f = new Frame(c, t, StalkKeys.LABELS[slot], "Now: " + StalkKeys.displayLabel(c, slot), false);

        int y = 0, activeY = -1;
        String category = null;
        for (StalkKeys.ActionSpec a : StalkKeys.SPECS) {
            if (!a.category.equals(category)) {
                category = a.category;
                f.add(new SectionView(c, t, category.toUpperCase(java.util.Locale.US)), SECTION_H);
                y += SECTION_H;
            }
            boolean app = a.id.equals(StalkKeys.APP);
            boolean active = app ? StalkKeys.isAppAction(current) : a.id.equals(current);
            String detail = app && active ? StalkKeys.displayLabel(c, slot) : null;
            String label = StalkKeys.specLabel(slot, a);
            ActionRow row = new ActionRow(c, t, label, detail, app, active);
            row.setContentDescription(label);
            row.setOnClickListener(v -> {
                if (app) {
                    showAppPicker(c, t, slot, installedApps, onChanged, f.dialog);
                    return;
                }
                StalkKeys.setAction(c, slot, a.id, null);
                if (onChanged != null) onChanged.run();
                f.dismiss();
            });
            f.add(row, ACTION_ROW_H);
            if (active) activeY = y;
            y += ACTION_ROW_H;
        }
        f.scrollTo(activeY);
        f.show();
        return f.dialog;
    }

    /** Every installed app, the chosen one marked; a tap saves it for the button and closes both dialogs. */
    static Dialog showAppPicker(Context c, Theme t, int slot, List<AppCatalog.App> installedApps,
                                Runnable onChanged, Dialog parent) {
        String[] current = StalkKeys.parseAppComponent(StalkKeys.actionId(c, slot));
        Frame f = new Frame(c, t, "Open custom app", StalkKeys.LABELS[slot], true);
        f.back.setOnClickListener(v -> f.dismiss());

        int y = 0, activeY = -1;
        if (installedApps == null || installedApps.isEmpty()) {
            f.add(new EmptyRow(c, t, "No apps found"), 120);
        } else {
            for (AppCatalog.App app : installedApps) {
                boolean active = current != null && current[0].equals(app.pkg)
                        && (current[1].isEmpty() || current[1].equals(app.activity));
                AppRow row = new AppRow(c, t, app, active);
                row.setContentDescription(app.label);
                row.setOnClickListener(v -> {
                    StalkKeys.setAction(c, slot, StalkKeys.formatAppAction(app.pkg, app.activity), app.label);
                    if (onChanged != null) onChanged.run();
                    f.dismiss();
                    if (parent != null) parent.dismiss();
                });
                f.add(row, APP_ROW_H);
                if (active) activeY = y;
                y += APP_ROW_H;
            }
        }
        f.scrollTo(activeY);
        f.show();
        return f.dialog;
    }

    /** The dialog: card, title and subtitle, a close button and a scrolling column (and a Back button if asked). */
    private static final class Frame {
        final Dialog dialog;
        final Btn back;
        private final Context c;
        private final FrameLayout outer;
        private final LinearLayout column;
        private final BounceScrollView scroll;
        private final int listH;

        Frame(Context c, Theme t, String title, String subtitle, boolean withBack) {
            this.c = c;
            dialog = new Dialog(c);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

            outer = new FrameLayout(c);
            outer.setPadding(PAD, PAD, PAD, PAD);
            outer.setClipChildren(false);
            outer.setClipToPadding(false);

            final CardDrawable cardBg = new CardDrawable(24).theme(t);
            FrameLayout card = new FrameLayout(c) {
                @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
                    cardBg.setBounds(0, 0, w, h);
                }

                @Override protected void onDraw(Canvas canvas) {
                    cardBg.draw(canvas);
                }
            };
            card.setWillNotDraw(false);
            // Must clip: the card's children (the scrolling list above all) are cut to their own bounds by this
            // flag. With it off, rows scrolled past the list's edges drew over the header and below the card.
            card.setClipChildren(true);
            card.setClipToPadding(true);
            outer.addView(card, new FrameLayout.LayoutParams(CARD_W, CARD_H));

            Ui.place(card, new HeaderView(c, t, title, subtitle), 0, 0, CARD_W - 22 - 40 - 12, HEADER_H);
            CloseBtn close = new CloseBtn(c, t);
            close.setContentDescription("Close");
            close.setOnClickListener(v -> dismiss());
            Ui.place(card, close, CARD_W - 22 - 40, (HEADER_H - 40) / 2, 40, 40);
            View topDiv = new View(c);
            topDiv.setBackgroundColor(t.hairline);
            Ui.place(card, topDiv, 0, HEADER_H, CARD_W, 1);

            // The list ends at the footer (Back button) or, without one, a little above the card's rounded bottom
            // edge so scrolled rows never reach the corners.
            int footer = withBack ? FOOTER_H + 1 : LIST_BOTTOM_PAD;
            listH = CARD_H - HEADER_H - 1 - footer;
            scroll = new BounceScrollView(c);
            scroll.setClipChildren(true);
            scroll.setClipToPadding(true);
            scroll.setVerticalScrollBarEnabled(false);
            scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
            column = new LinearLayout(c);
            column.setOrientation(LinearLayout.VERTICAL);
            column.setPadding(0, 4, 0, 8);
            scroll.addView(column, new FrameLayout.LayoutParams(CARD_W, ViewGroup.LayoutParams.WRAP_CONTENT));
            Ui.place(card, scroll, 0, HEADER_H + 1, CARD_W, listH);

            if (withBack) {
                View botDiv = new View(c);
                botDiv.setBackgroundColor(t.hairline);
                Ui.place(card, botDiv, 0, CARD_H - FOOTER_H - 1, CARD_W, 1);
                back = new Btn(c).label("Back", Ui.text(Ui.BOLD, 15.5f)).radius(13);
                back.colors(t.fill, t.fillActive, t.ink2);
                back.setContentDescription("Back");
                Ui.place(card, back, CARD_W - 22 - 110, CARD_H - FOOTER_H + (FOOTER_H - 46) / 2, 110, 46);
            } else {
                back = null;
            }
            dialog.setContentView(outer);
        }

        void add(View row, int height) {
            column.addView(row, new LinearLayout.LayoutParams(CARD_W, height));
        }

        /** Brings the row at this offset into the upper third of the list (not at all if it shows already). */
        void scrollTo(int y) {
            if (y < 0) return;
            int target = Math.max(0, y + 4 - listH / 3);
            if (target > 0) scroll.post(() -> scroll.scrollTo(0, target));
        }

        void show() {
            Window w = dialog.getWindow();
            if (w != null) {
                w.setBackgroundDrawableResource(android.R.color.transparent);
                w.setDimAmount(0.55f);
                w.setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            }
            Ui.showDialog(dialog, outer);
        }

        void dismiss() {
            Ui.dismissDialog(dialog, outer, null);
        }
    }

    private static final class HeaderView extends View {
        private final TextPaint title = Ui.text(Ui.BOLD, 20), sub = Ui.text(Ui.REGULAR, 14);
        private final String titleText, subText;

        HeaderView(Context c, Theme t, String title, String subtitle) {
            super(c);
            this.title.setColor(t.ink);
            sub.setColor(t.ink2);
            titleText = title;
            subText = subtitle;
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth() - 22 - 8;
            c.drawText(Ui.fit(titleText, title, w), 22, 33, title);
            c.drawText(Ui.fit(subText, sub, w), 22, 56, sub);
        }
    }

    private static final class CloseBtn extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int fill, fillPressed, fg;

        CloseBtn(Context c, Theme t) {
            super(c);
            fill = t.fill;
            fillPressed = t.fillActive;
            fg = t.ink2;
            Ui.press(this);
            setClickable(true);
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

    private static final class SectionView extends View {
        private final TextPaint eyebrow = Ui.text(Ui.BOLD, 12.5f, .06f);
        private final String text;

        SectionView(Context c, Theme t, String text) {
            super(c);
            this.text = text;
            eyebrow.setColor(t.ink3);
        }

        @Override protected void onDraw(Canvas c) {
            c.drawText(Ui.fit(text, eyebrow, getWidth() - 22 - 22), 22, getHeight() - 10, eyebrow);
        }
    }

    private static final class EmptyRow extends View {
        private final TextPaint text = Ui.text(Ui.MEDIUM, 16);
        private final String message;

        EmptyRow(Context c, Theme t, String message) {
            super(c);
            this.message = message;
            text.setColor(t.ink3);
            text.setTextAlign(Paint.Align.CENTER);
        }

        @Override protected void onDraw(Canvas c) {
            c.drawText(message, getWidth() / 2f, getHeight() / 2f + 6, text);
        }
    }

    /** What both kinds of row share: a rounded highlight when active or pressed, and the dot of the chosen one. */
    private abstract static class PickRow extends View {
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final RectF r = new RectF();
        final Theme t;
        final boolean active;

        PickRow(Context c, Theme t, boolean active) {
            super(c);
            this.t = t;
            this.active = active;
            setClickable(true);
            setSoundEffectsEnabled(false);
            setHapticFeedbackEnabled(false);
        }

        @Override public void setPressed(boolean pressed) {
            boolean was = isPressed();
            super.setPressed(pressed);
            if (was != pressed) invalidate();
        }

        void drawBackground(Canvas c) {
            if (!active && !isPressed()) return;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(isPressed() ? t.fillActive : t.accentSoft);
            r.set(10, 3, getWidth() - 10, getHeight() - 3);
            c.drawRoundRect(r, 14, 14, paint);
        }

        void drawDot(Canvas c, float cx) {
            if (!active) return;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(t.accent);
            c.drawCircle(cx, getHeight() / 2f, 5f, paint);
        }
    }

    /** An action: a dot for the chosen one, its name, and for "Open custom app…" the app chosen and a chevron. */
    private static final class ActionRow extends PickRow {
        private final TextPaint title = Ui.text(Ui.MEDIUM, 17), detail = Ui.text(Ui.MEDIUM, 15);
        private final Drawable chevron;
        private final String name, extra;
        private final boolean more;

        ActionRow(Context c, Theme t, String name, String extra, boolean more, boolean active) {
            super(c, t, active);
            this.name = name;
            this.extra = extra;
            this.more = more;
            title.setColor(active ? t.accent : t.ink);
            detail.setColor(t.accent);
            detail.setTextAlign(Paint.Align.RIGHT);
            chevron = more ? c.getDrawable(R.drawable.ic_chevron).mutate() : null;
            if (chevron != null) chevron.setTint(t.ink3);
        }

        @Override protected void onDraw(Canvas c) {
            drawBackground(c);
            drawDot(c, 32);
            float base = getHeight() / 2f + 6f;
            float right = getWidth() - 24;
            if (more) {
                chevron.setBounds((int) right - 16, (getHeight() - 16) / 2, (int) right, (getHeight() + 16) / 2);
                chevron.draw(c);
                right -= 24;
                if (extra != null) c.drawText(Ui.fit(extra, detail, 150), right, base - .5f, detail);
            }
            c.drawText(Ui.fit(name, title, (extra != null ? right - 160 : right) - 52), 52, base, title);
        }
    }

    /** An installed app: icon, name and the dot of the chosen one. */
    private static final class AppRow extends PickRow {
        private final TextPaint title = Ui.text(Ui.MEDIUM, 17);
        private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Rect src = new Rect(), dst = new Rect();
        private final Bitmap icon;
        private final String name;

        AppRow(Context c, Theme t, AppCatalog.App app, boolean active) {
            super(c, t, active);
            icon = app.icon;
            name = Ui.fit(app.label, title, CARD_W - 22 - 52 - 52 - 24);
            title.setColor(active ? t.accent : t.ink);
        }

        @Override protected void onDraw(Canvas c) {
            drawBackground(c);
            if (icon != null && !icon.isRecycled()) {
                src.set(0, 0, icon.getWidth(), icon.getHeight());
                dst.set(22, (getHeight() - 38) / 2, 22 + 38, (getHeight() + 38) / 2);
                c.drawBitmap(icon, src, dst, iconPaint);
            }
            c.drawText(name, 74, getHeight() / 2f + 6f, title);
            drawDot(c, getWidth() - 34);
        }
    }
}
