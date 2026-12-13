package dev.hizpo.launcher;

import android.util.Log;

/**
 * Frame rate comparison on the unit, run by tools/bench.sh: the same orbit once per variant, so one
 * short session shows what costs the time. Each result is logged, then the car is held still for a
 * screenshot.
 */
final class Bench {
    private static final String TAG = "206Bench";
    private static final String[] VARIANTS = {"moving"};
    private static final float WARMUP = 1.5f, MEASURE = 5f, HOLD = 2.5f;

    private final CarStageView stage;
    private int variant = -1;
    private long startNs, workNs;
    private int frames, behind;
    private boolean reported;

    Bench(CarStageView stage) {
        this.stage = stage;
    }

    /** Draws one frame; false when every variant is done and the normal scene is back. */
    boolean frame(long now) {
        if (variant < 0 || (now - startNs) / 1e9f > WARMUP + MEASURE + HOLD) {
            if (++variant == VARIANTS.length) {
                Log.i(TAG, "done");
                return false;
            }
            startNs = now;
            workNs = 0;
            frames = behind = 0;
            reported = false;
        }
        float t = (now - startNs) / 1e9f;
        boolean measuring = t >= WARMUP && t < WARMUP + MEASURE;
        stage.look(t < WARMUP + MEASURE ? 0.8f + (t - WARMUP) * 0.9f : 0.8f);

        long before = System.nanoTime();
        if (stage.swapChain != null) { // drawn even when late, as CarStageView does
            boolean late = !stage.renderer.beginFrame(stage.swapChain, now);
            stage.renderer.render(stage.view);
            stage.renderer.endFrame();
            if (measuring) {
                frames++;
                if (late) behind++;
                workNs += System.nanoTime() - before;
            }
        }
        if (t >= WARMUP + MEASURE && !reported) {
            reported = true;
            Log.i(TAG, String.format("result %s fps=%.1f late=%d ui_ms=%.1f", VARIANTS[variant],
                    frames / MEASURE, behind, workNs / 1e6f / Math.max(1, frames)));
        }
        return true;
    }
}
