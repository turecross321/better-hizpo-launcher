package dev.hizpo.launcher;

/**
 * Pure-Java debounce and direction-stabilizer for a noisy/worn rotary volume encoder and its
 * push-to-mute click switch. Zero Android dependencies so all timing rules are deterministic on JVM.
 */
final class VolumeKnobFilter {
    enum Action {
        ACCEPT,
        CORRECT,
        RE_MUTE
    }

    static final class Result {
        final Action action;
        final int targetLevel;

        private Result(Action action, int targetLevel) {
            this.action = action;
            this.targetLevel = targetLevel;
        }

        static Result accept(int level) {
            return new Result(Action.ACCEPT, level);
        }

        static Result correct(int level) {
            return new Result(Action.CORRECT, level);
        }

        static Result reMute(int level) {
            return new Result(Action.RE_MUTE, level);
        }
    }

    static final long MUTE_WOBBLE_MS = 450L;
    static final long GESTURE_WINDOW_MS = 450L;
    static final long FAST_REVERSE_MS = 180L;

    private int lastLevel = -1;
    private int lastDir;
    private int sameDirStreak;
    private int pendingReverse;
    private long lastStepMs;
    private long mutedAtMs;
    private int preMuteLevel = -1;
    private boolean muteWobbleConsumed;

    synchronized void onHardwareMuteChanged(boolean muted, long nowMs, int level) {
        if (muted) {
            mutedAtMs = nowMs;
            preMuteLevel = level;
            muteWobbleConsumed = false;
            lastDir = 0;
            sameDirStreak = 0;
            pendingReverse = 0;
            lastStepMs = 0;
            if (level >= 0) {
                lastLevel = level;
            }
        } else {
            mutedAtMs = 0;
            muteWobbleConsumed = false;
        }
    }

    synchronized Result onHardwareVolume(int newLevel, long nowMs) {
        if (mutedAtMs > 0 && nowMs - mutedAtMs <= MUTE_WOBBLE_MS && !muteWobbleConsumed && preMuteLevel >= 0) {
            int muteDelta = Math.abs(newLevel - preMuteLevel);
            if (muteDelta == 1) {
                muteWobbleConsumed = true;
                lastLevel = preMuteLevel;
                return Result.reMute(preMuteLevel);
            }
            if (muteDelta == 0) {
                return Result.accept(newLevel);
            }
        }
        mutedAtMs = 0;

        if (lastLevel < 0) {
            lastLevel = newLevel;
            lastStepMs = nowMs;
            return Result.accept(newLevel);
        }

        int delta = newLevel - lastLevel;
        if (delta == 0) {
            return Result.accept(newLevel);
        }

        int dir = delta > 0 ? 1 : -1;
        if (lastDir == 0 || lastStepMs == 0 || nowMs - lastStepMs > GESTURE_WINDOW_MS || Math.abs(delta) > 1) {
            lastDir = dir;
            sameDirStreak = 1;
            pendingReverse = 0;
            lastLevel = newLevel;
            lastStepMs = nowMs;
            return Result.accept(newLevel);
        }

        if (dir == lastDir) {
            sameDirStreak++;
            pendingReverse = 0;
            lastLevel = newLevel;
            lastStepMs = nowMs;
            return Result.accept(newLevel);
        }

        // dir == -lastDir and |delta| == 1 within GESTURE_WINDOW_MS
        if (pendingReverse == 0 && (sameDirStreak >= 2 || nowMs - lastStepMs <= FAST_REVERSE_MS)) {
            pendingReverse = 1;
            lastStepMs = nowMs;
            return Result.correct(lastLevel);
        }

        lastDir = dir;
        sameDirStreak = 1;
        pendingReverse = 0;
        lastLevel = newLevel;
        lastStepMs = nowMs;
        return Result.accept(newLevel);
    }

    synchronized void reset(int level) {
        lastLevel = level;
        lastDir = 0;
        sameDirStreak = 0;
        pendingReverse = 0;
        lastStepMs = 0;
        mutedAtMs = 0;
        muteWobbleConsumed = false;
    }
}
