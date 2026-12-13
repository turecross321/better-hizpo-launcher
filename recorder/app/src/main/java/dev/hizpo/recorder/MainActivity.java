package dev.hizpo.recorder;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Map;

public class MainActivity extends Activity {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView text;
    private Button toggle;
    private int marks;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout buttons = new LinearLayout(this);
        Button mark = button("MARK", v -> {
            RecorderService s = RecorderService.running;
            if (s != null) {
                s.record("mark", String.valueOf(++marks));
                ((Button) v).setText("MARK (" + marks + ")");
            }
        });
        toggle = button("STOP", v -> {
            if (RecorderService.running != null) stopService(new Intent(this, RecorderService.class));
            else start();
        });
        buttons.addView(mark, new LinearLayout.LayoutParams(0, 120, 2));
        buttons.addView(toggle, new LinearLayout.LayoutParams(0, 120, 1));

        text = new TextView(this);
        text.setTextSize(18);
        text.setTypeface(Typeface.MONOSPACE);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(text);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(24, 48, 24, 48); // clear of the system bars
        root.addView(buttons);
        root.addView(scroll);
        setContentView(root);

        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            start();
        } else {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, 1);
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        start();
    }

    private Button button(String label, View.OnClickListener click) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(24);
        b.setOnClickListener(click);
        return b;
    }

    private void start() {
        startForegroundService(new Intent(this, RecorderService.class));
    }

    @Override protected void onResume() {
        super.onResume();
        handler.post(refresh);
    }

    @Override protected void onPause() {
        handler.removeCallbacks(refresh);
        super.onPause();
    }

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            render();
            handler.postDelayed(this, 500);
        }
    };

    private void render() {
        RecorderService s = RecorderService.running;
        toggle.setText(s != null ? "STOP" : "START");
        if (s == null) {
            text.setText("Not recording");
            return;
        }
        StringBuilder out = new StringBuilder();
        boolean live = s.lastFrameAt > 0 && SystemClock.elapsedRealtime() - s.lastFrameAt < 3000;
        out.append(live ? "CAN: receiving" : "CAN: NO DATA").append("   frames ").append(s.frames);
        synchronized (s.frameTypes) {
            for (Map.Entry<Integer, Integer> e : s.frameTypes.entrySet()) {
                out.append(String.format("  [%02X]=%d", e.getKey(), e.getValue()));
            }
        }
        out.append("\nGPS: ").append(s.gps).append("   fixes ").append(s.fixes);
        out.append("\nFile: ").append(s.file.getName()).append("  ").append(s.file.length() / 1024).append(" kB\n");
        if (!s.error.isEmpty()) out.append("ERROR: ").append(s.error).append('\n');
        out.append('\n').append(s.status).append("\n\n");
        synchronized (s.recent) {
            for (String line : s.recent) {
                out.append(line.length() > 90 ? line.substring(0, 90) : line).append('\n');
            }
        }
        text.setText(out);
    }
}
