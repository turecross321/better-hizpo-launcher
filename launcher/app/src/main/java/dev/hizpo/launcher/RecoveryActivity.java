package dev.hizpo.launcher;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * The way out when the launcher keeps crashing. Runs in its own process (":recovery", see the manifest) so it survives the
 * crashed launcher process being killed, and uses nothing but framework views: no Filament, Theme, Ui, CardDrawable, and no
 * reads that could throw outside a try. It must never be the thing that fails.
 */
public class RecoveryActivity extends Activity {
    private static final int BG = 0xFF0E1216, PANEL = 0xFF171D24, TEXT = 0xFFFFFFFF, MUTED = 0xFFA9B4C0,
            BLUE = 0xFF2979FF, GREY = 0xFF2E3742, RED = 0xFFC62828, MONO_TEXT = 0xFFE6EDF3;
    private static final int BUTTON_DP = 64;

    private float density = 1f;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        try {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            density = getResources().getDisplayMetrics().density;
            setContentView(build());
        } catch (Throwable t) {
            // Last resort: a bare text and one button, built without anything that could fail again
            try { setContentView(bareLayout()); } catch (Throwable ignored) { }
        }
    }

    private int dp(int v) { return Math.round(v * density); }

    private View build() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setBackgroundColor(BG);
        root.setPadding(dp(24), dp(16), dp(24), dp(16));

        // Left: why, and the four ways out (scrolls if the screen is small)
        ScrollView leftScroll = new ScrollView(this);
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        leftScroll.addView(left, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(leftScroll, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        left.addView(label("206 Home Recovery Mode", 30, TEXT, true));
        TextView sub = label("The launcher crashed repeatedly. Choose a safe option below.", 17, MUTED, false);
        sub.setPadding(0, dp(4), 0, dp(14));
        left.addView(sub);

        left.addView(button("Open Stock Launcher", BLUE, () -> {
            if (!SafeFallback.openStockLauncher(this)) toast("Couldn’t open another launcher");
        }));
        left.addView(button("Open Android Settings", GREY, () -> {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Throwable t) {
                toast("Couldn’t open Settings");
            }
        }));
        left.addView(button("Enable ADB Debugging (:5555)", GREY, () -> {
            toast("Enabling ADB debugging\u2026");
            try {
                DeviceControl.enableAdb(this, ok -> toast(ok ? "ADB enabled on :5555" : "Couldn\u2019t enable ADB: opening Settings"));
            } catch (Throwable t) {
                toast("Couldn\u2019t enable ADB");
            }
        }));
        left.addView(button("Retry 206 Launcher", GREY, () -> {
            SafeFallback.resetLauncherState(this);
            try {
                startActivity(new Intent().setClassName(getPackageName(), SafeFallback.HOME_ACTIVITY)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
                finish();
            } catch (Throwable t) {
                toast("Couldn’t start the launcher");
            }
        }));
        left.addView(button("Restart Head Unit", RED, () -> {
            toast("Restarting head unit…");
            try {
                DeviceControl.rebootHeadUnit(this, () -> toast("Couldn’t restart: no root access"));
            } catch (Throwable t) {
                toast("Couldn’t restart: no root access");
            }
        }));

        // Right: what failed, to read or photograph
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        rp.leftMargin = dp(24);
        root.addView(right, rp);
        right.addView(label("What went wrong", 17, MUTED, true));

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(PANEL);
        scroll.setPadding(dp(12), dp(10), dp(12), dp(10));
        TextView trace = new TextView(this);
        trace.setTypeface(Typeface.MONOSPACE);
        trace.setTextSize(13);
        trace.setTextColor(MONO_TEXT);
        trace.setText(diagnostics());
        scroll.addView(trace, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        sp.topMargin = dp(6);
        right.addView(scroll, sp);
        return root;
    }

    /** The crash summary from the intent, else the one on disk, else an honest "nothing recorded". */
    private String diagnostics() {
        String s = null;
        try { s = getIntent().getStringExtra(SafeFallback.EXTRA_SUMMARY); } catch (Throwable ignored) { }
        if (s == null || s.isEmpty()) s = SafeFallback.lastCrash(this); // swallows its own errors
        if (s == null || s.isEmpty()) {
            return "No crash was recorded.\n\nThe launcher probably died without an error we could catch "
                    + "(a graphics driver fault or the system killing it). Try Retry; if it comes back here, "
                    + "use the stock launcher.";
        }
        return s;
    }

    private TextView label(String text, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private Button button(String text, int color, Runnable action) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(21);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(Color.WHITE);
        b.setGravity(Gravity.CENTER);
        b.setBackground(background(color));
        b.setOnClickListener(v -> {
            try { action.run(); } catch (Throwable t) { toast("Something went wrong"); }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(BUTTON_DP));
        lp.bottomMargin = dp(10);
        b.setLayoutParams(lp);
        return b;
    }

    private StateListDrawable background(int color) {
        StateListDrawable d = new StateListDrawable();
        d.addState(new int[]{android.R.attr.state_pressed}, rounded(lighten(color)));
        d.addState(new int[0], rounded(color));
        return d;
    }

    private GradientDrawable rounded(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(14));
        return g;
    }

    private static int lighten(int c) {
        return Color.rgb(Math.min(255, Color.red(c) + 48), Math.min(255, Color.green(c) + 48), Math.min(255, Color.blue(c) + 48));
    }

    private void toast(String s) {
        try { Toast.makeText(getApplicationContext(), s, Toast.LENGTH_LONG).show(); } catch (Throwable ignored) { }
    }

    /** Fallback if the styled layout itself fails: still a way out. */
    private View bareLayout() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackgroundColor(BG);
        l.setPadding(32, 32, 32, 32);
        TextView t = new TextView(this);
        t.setText("206 Home Recovery Mode");
        t.setTextSize(28);
        t.setTextColor(TEXT);
        l.addView(t);
        Button b = new Button(this);
        b.setText("Open Stock Launcher");
        b.setOnClickListener(v -> SafeFallback.openStockLauncher(this));
        l.addView(b, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 160));
        return l;
    }
}
