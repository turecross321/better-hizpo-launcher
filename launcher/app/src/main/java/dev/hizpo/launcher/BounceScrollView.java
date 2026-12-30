package dev.hizpo.launcher;

import android.content.Context;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.ScrollView;

/**
 * ScrollView with iOS-style rubber-band overscroll at top and bottom edges, residual-velocity fling
 * bounce, and a damped spring settle driven purely via child translationY (zero relayout, zero
 * per-frame allocations).
 */
class BounceScrollView extends ScrollView {
    static final float MAX_OVERSCROLL_PX = 140f;
    private static final float RUBBER_BAND_COEFF = 0.55f;
    private static final float FLING_BOUNCE_GAIN = 0.30f;
    private static final float MAX_IMPULSE_VEL = 2200f;
    private static final float MIN_FLING_EDGE_VEL = 120f;

    private final Spring spring = new Spring();
    private final Runnable springTick = this::stepSpring;

    private int touchSlop;
    private int minFlingVelocity;
    private int maxFlingVelocity;

    private VelocityTracker velocityTracker;
    private int activePointerId = MotionEvent.INVALID_POINTER_ID;
    private float downX;
    private float downY;
    private float lastTouchY;
    private float scrollAccum;
    private boolean isBeingDraggedVertically;

    private float rawOverscroll;
    private float overscrollY;
    private int bounceSign;
    private boolean springRunning;
    private long springLastNs;

    private boolean flingActive;
    private int flingDirection;
    private float lastFlingVelocity;
    private long lastFlingSampleNs;
    private long lastFlingMovedNs;

    BounceScrollView(Context context) {
        super(context);
        init(context);
    }

    BounceScrollView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init(context);
    }

    BounceScrollView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init(context);
    }

    private void init(Context context) {
        setOverScrollMode(OVER_SCROLL_NEVER);
        setClipChildren(true);
        setClipToPadding(true);
        ViewConfiguration vc = ViewConfiguration.get(context);
        touchSlop = vc.getScaledTouchSlop();
        minFlingVelocity = vc.getScaledMinimumFlingVelocity();
        maxFlingVelocity = vc.getScaledMaximumFlingVelocity();
    }

    @Override public boolean hasOverlappingRendering() {
        return false;
    }

    @Override public boolean shouldDelayChildPressedState() {
        return true;
    }

    static boolean shouldAbsorbDown(boolean flingActive, boolean springRunning,
                                    float overscrollY, boolean superIntercepted) {
        return flingActive || springRunning || Math.abs(overscrollY) > 0.5f || superIntercepted;
    }

    static boolean isVerticalDrag(float dx, float dy, int touchSlop) {
        float adx = Math.abs(dx);
        float ady = Math.abs(dy);
        return ady > touchSlop && ady > adx;
    }

    /**
     * Tracks pointer slop and bounds for tap controls inside {@link BounceScrollView} so scroll
     * swipes, diagonal drags, and {@code ACTION_CANCEL} never trigger accidental clicks.
     */
    static final class TapGuard {
        private final int touchSlop;
        private boolean active;
        private float downX;
        private float downY;

        TapGuard(int touchSlop) {
            this.touchSlop = Math.max(0, touchSlop);
        }

        void onDown(float x, float y) {
            active = true;
            downX = x;
            downY = y;
        }

        boolean onMove(float x, float y, boolean inBounds) {
            if (!active) return false;
            if (!inBounds || Math.abs(x - downX) > touchSlop || Math.abs(y - downY) > touchSlop) {
                active = false;
                return false;
            }
            return true;
        }

        boolean onUp(float x, float y, boolean inBounds) {
            boolean tap = active && inBounds
                    && Math.abs(x - downX) <= touchSlop
                    && Math.abs(y - downY) <= touchSlop;
            active = false;
            return tap;
        }

        void cancel() {
            active = false;
        }

        boolean isActive() {
            return active;
        }

        boolean onClickableTouch(MotionEvent e, boolean inBounds,
                                 java.util.function.Predicate<MotionEvent> superTouch) {
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                onDown(e.getX(), e.getY());
                return superTouch.test(e);
            }
            if (action == MotionEvent.ACTION_MOVE) {
                if (!active) return false;
                if (!onMove(e.getX(), e.getY(), inBounds)) {
                    MotionEvent cancel = MotionEvent.obtain(e);
                    if (cancel != null) {
                        cancel.setAction(MotionEvent.ACTION_CANCEL);
                        superTouch.test(cancel);
                        cancel.recycle();
                    }
                    return false;
                }
                return superTouch.test(e);
            }
            if (action == MotionEvent.ACTION_UP) {
                if (!onUp(e.getX(), e.getY(), inBounds)) return false;
                return superTouch.test(e);
            }
            if (action == MotionEvent.ACTION_CANCEL) {
                cancel();
                return superTouch.test(e);
            }
            return superTouch.test(e);
        }
    }

    /** Asymptotic rubber-band curve: odd, monotonic, sub-linear, and strictly bounded by maxDim. */
    static float rubberBand(float delta, float maxDim) {
        if (delta == 0f || maxDim <= 0f || Float.isNaN(delta) || Float.isNaN(maxDim)) return 0f;
        float abs = Math.abs(delta);
        float sign = delta > 0f ? 1f : -1f;
        return sign * (1f - 1f / (abs * RUBBER_BAND_COEFF / maxDim + 1f)) * maxDim;
    }

    /** Exact inverse of {@link #rubberBand(float, float)} for seamless touch catching & unwinding. */
    static float invRubberBand(float damped, float maxDim) {
        if (damped == 0f || maxDim <= 0f || Float.isNaN(damped) || Float.isNaN(maxDim)) return 0f;
        float abs = Math.abs(damped);
        float limit = maxDim * 0.99f;
        if (abs > limit) abs = limit;
        float sign = damped > 0f ? 1f : -1f;
        return sign * (abs * maxDim) / (RUBBER_BAND_COEFF * (maxDim - abs));
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    /** Critically/slightly-underdamped spring returning overscroll displacement to 0. */
    static final class Spring {
        static final float DEFAULT_STIFFNESS = 260f;
        static final float DEFAULT_DAMPING = 28f;
        static final float SETTLE_POS = 0.25f;
        static final float SETTLE_VEL = 5f;

        final float stiffness;
        final float damping;
        float value;
        float velocity;

        Spring() {
            this(DEFAULT_STIFFNESS, DEFAULT_DAMPING);
        }

        Spring(float stiffness, float damping) {
            this.stiffness = stiffness;
            this.damping = damping;
        }

        void reset(float value, float velocity) {
            this.value = value;
            this.velocity = velocity;
        }

        /**
         * Advances the spring by {@code dt} seconds (clamped and sub-stepped for stability).
         * Returns {@code true} while still animating, {@code false} once settled at {@code 0}.
         */
        boolean step(float dt) {
            if (dt <= 0f || Float.isNaN(dt) || Float.isInfinite(dt)) return !isSettled();
            float remaining = Math.min(dt, 0.05f);
            while (remaining > 0f) {
                float h = Math.min(remaining, 1f / 120f);
                float accel = -stiffness * value - damping * velocity;
                velocity += accel * h;
                value += velocity * h;
                remaining -= h;
            }
            if (isSettled()) {
                value = 0f;
                velocity = 0f;
                return false;
            }
            return true;
        }

        boolean isSettled() {
            return Math.abs(value) < SETTLE_POS && Math.abs(velocity) < SETTLE_VEL;
        }
    }

    private float maxOverscrollDim() {
        int h = getHeight();
        return h > 0 ? Math.min(MAX_OVERSCROLL_PX, h * 0.45f) : MAX_OVERSCROLL_PX;
    }

    private int maxScrollY() {
        if (getChildCount() == 0) return 0;
        View child = getChildAt(0);
        int contentHeight = child.getHeight();
        ViewGroup.LayoutParams lp = child.getLayoutParams();
        if (lp instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
            contentHeight += mlp.topMargin + mlp.bottomMargin;
        }
        int availHeight = getHeight() - getPaddingTop() - getPaddingBottom();
        return Math.max(0, contentHeight - availHeight);
    }

    private void setOverscrollY(float y) {
        overscrollY = y;
        applyOverscroll();
    }

    private void applyOverscroll() {
        if (getChildCount() > 0) {
            getChildAt(0).setTranslationY(overscrollY);
        }
    }

    private void startSpring() {
        springLastNs = System.nanoTime();
        if (!springRunning) {
            springRunning = true;
            removeCallbacks(springTick);
            postOnAnimation(springTick);
        }
    }

    private void stopSpring() {
        if (springRunning) {
            springRunning = false;
            removeCallbacks(springTick);
        }
    }

    private void stepSpring() {
        if (!springRunning) return;
        long nowNs = System.nanoTime();
        float dt = (nowNs - springLastNs) * 1e-9f;
        springLastNs = nowNs;
        if (dt <= 0f) dt = 1f / 60f;

        boolean moving = spring.step(dt);
        // Prevent micro-overshoot across 0 into the opposite edge on return
        if ((bounceSign > 0 && spring.value <= 0f) || (bounceSign < 0 && spring.value >= 0f)) {
            spring.value = 0f;
            spring.velocity = 0f;
            moving = false;
        }
        rawOverscroll = invRubberBand(spring.value, maxOverscrollDim());
        setOverscrollY(spring.value);

        if (moving) {
            postOnAnimation(springTick);
        } else {
            springRunning = false;
            bounceSign = 0;
        }
    }

    private void recycleVelocityTracker() {
        if (velocityTracker != null) {
            velocityTracker.recycle();
            velocityTracker = null;
        }
    }

    @Override public boolean dispatchTouchEvent(MotionEvent ev) {
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            if (velocityTracker == null) {
                velocityTracker = VelocityTracker.obtain();
            } else {
                velocityTracker.clear();
            }
            velocityTracker.addMovement(ev);
        } else if (velocityTracker != null && action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL) {
            velocityTracker.addMovement(ev);
        }

        boolean handled = super.dispatchTouchEvent(ev);

        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            recycleVelocityTracker();
            if (!springRunning && Math.abs(overscrollY) > 0.01f) {
                releaseOverscrollWithVelocity(0f);
            }
        }
        return handled;
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent ev) {
        int action = ev.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                boolean wasFling = flingActive;
                boolean wasSpring = springRunning;
                float prevOverscroll = overscrollY;
                flingActive = false;
                stopSpring();
                activePointerId = ev.getPointerId(0);
                downX = ev.getX();
                downY = ev.getY();
                lastTouchY = downY;
                scrollAccum = 0f;
                rawOverscroll = invRubberBand(overscrollY, maxOverscrollDim());
                boolean superIntercepted = super.onInterceptTouchEvent(ev);
                // Wait for touchSlop before setting isBeingDraggedVertically so a tap that stops
                // an active fling or bounce is absorbed without starting a false fling.
                isBeingDraggedVertically = false;
                boolean absorb = shouldAbsorbDown(wasFling, wasSpring, prevOverscroll, superIntercepted);
                if (absorb) {
                    ViewParent parent = getParent();
                    if (parent != null) parent.requestDisallowInterceptTouchEvent(true);
                }
                return absorb;
            }

            case MotionEvent.ACTION_MOVE: {
                if (isBeingDraggedVertically) return true;
                if (getChildCount() == 0) return false;
                int idx = ev.findPointerIndex(activePointerId);
                if (idx < 0) return false;
                float x = ev.getX(idx);
                float y = ev.getY(idx);
                if (isVerticalDrag(x - downX, y - downY, touchSlop)) {
                    isBeingDraggedVertically = true;
                    lastTouchY = y;
                    scrollAccum = 0f;
                    rawOverscroll = invRubberBand(overscrollY, maxOverscrollDim());
                    ViewParent parent = getParent();
                    if (parent != null) parent.requestDisallowInterceptTouchEvent(true);
                    return true;
                }
                return false;
            }

            case MotionEvent.ACTION_POINTER_UP:
                onSecondaryPointerUp(ev);
                return false;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                isBeingDraggedVertically = false;
                activePointerId = MotionEvent.INVALID_POINTER_ID;
                return super.onInterceptTouchEvent(ev);
        }
        return super.onInterceptTouchEvent(ev);
    }

    @Override public boolean onTouchEvent(MotionEvent ev) {
        if (getChildCount() == 0) return false;
        int action = ev.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                flingActive = false;
                stopSpring();
                super.onTouchEvent(ev);
                activePointerId = ev.getPointerId(0);
                downX = ev.getX();
                downY = ev.getY();
                lastTouchY = downY;
                scrollAccum = 0f;
                rawOverscroll = invRubberBand(overscrollY, maxOverscrollDim());
                return true;

            case MotionEvent.ACTION_POINTER_DOWN: {
                int idx = ev.getActionIndex();
                activePointerId = ev.getPointerId(idx);
                downX = ev.getX(idx);
                downY = ev.getY(idx);
                lastTouchY = downY;
                return true;
            }

            case MotionEvent.ACTION_MOVE: {
                int idx = ev.findPointerIndex(activePointerId);
                if (idx < 0) return false;
                float x = ev.getX(idx);
                float y = ev.getY(idx);
                if (!isBeingDraggedVertically) {
                    if (isVerticalDrag(x - downX, y - downY, touchSlop)) {
                        isBeingDraggedVertically = true;
                        lastTouchY = y;
                        scrollAccum = 0f;
                        rawOverscroll = invRubberBand(overscrollY, maxOverscrollDim());
                        ViewParent parent = getParent();
                        if (parent != null) parent.requestDisallowInterceptTouchEvent(true);
                    } else {
                        return true;
                    }
                }
                float deltaY = y - lastTouchY;
                lastTouchY = y;
                handleDragDelta(deltaY);
                return true;
            }

            case MotionEvent.ACTION_POINTER_UP:
                onSecondaryPointerUp(ev);
                return true;

            case MotionEvent.ACTION_UP: {
                boolean wasDragging = isBeingDraggedVertically;
                isBeingDraggedVertically = false;
                int pointerId = activePointerId;
                activePointerId = MotionEvent.INVALID_POINTER_ID;

                float vy = 0f;
                if (wasDragging && velocityTracker != null && pointerId != MotionEvent.INVALID_POINTER_ID) {
                    velocityTracker.computeCurrentVelocity(1000, maxFlingVelocity);
                    vy = velocityTracker.getYVelocity(pointerId);
                }

                if (Math.abs(overscrollY) > 0.01f) {
                    releaseOverscrollWithVelocity(vy);
                } else if (wasDragging && Math.abs(vy) >= minFlingVelocity) {
                    startFlingWithVelocity(vy);
                }
                return true;
            }

            case MotionEvent.ACTION_CANCEL:
                isBeingDraggedVertically = false;
                activePointerId = MotionEvent.INVALID_POINTER_ID;
                if (Math.abs(overscrollY) > 0.01f) {
                    releaseOverscrollWithVelocity(0f);
                }
                return true;
        }
        return super.onTouchEvent(ev);
    }

    private void onSecondaryPointerUp(MotionEvent ev) {
        int pointerIndex = ev.getActionIndex();
        if (ev.getPointerId(pointerIndex) == activePointerId) {
            int newIndex = pointerIndex == 0 ? 1 : 0;
            if (newIndex < ev.getPointerCount()) {
                activePointerId = ev.getPointerId(newIndex);
                downX = ev.getX(newIndex);
                downY = ev.getY(newIndex);
                lastTouchY = downY;
            }
        }
    }

    private void handleDragDelta(float deltaY) {
        if (deltaY == 0f || getChildCount() == 0) return;
        float dim = maxOverscrollDim();
        int maxScroll = maxScrollY();

        if (overscrollY != 0f) {
            if ((overscrollY > 0f && deltaY > 0f) || (overscrollY < 0f && deltaY < 0f)) {
                rawOverscroll += deltaY;
                setOverscrollY(rubberBand(rawOverscroll, dim));
                return;
            }
            float nextRaw = rawOverscroll + deltaY;
            if ((overscrollY > 0f && nextRaw > 0f) || (overscrollY < 0f && nextRaw < 0f)) {
                rawOverscroll = nextRaw;
                setOverscrollY(rubberBand(rawOverscroll, dim));
                return;
            }
            rawOverscroll = 0f;
            setOverscrollY(0f);
            deltaY = nextRaw;
            if (deltaY == 0f) return;
        }

        int curScroll = getScrollY();
        if (maxScroll > 0) {
            scrollAccum += -deltaY;
            int wantDelta = (int) scrollAccum;
            int targetScroll = curScroll + wantDelta;
            if (targetScroll >= 0 && targetScroll <= maxScroll) {
                scrollAccum -= wantDelta;
                if (wantDelta != 0) scrollBy(0, wantDelta);
                return;
            }
            float totalFingerDelta = -scrollAccum;
            scrollAccum = 0f;
            if (targetScroll < 0) {
                float consumedFinger = curScroll;
                if (curScroll > 0) scrollTo(0, 0);
                float leftover = totalFingerDelta - consumedFinger;
                if (leftover > 0f) {
                    rawOverscroll = leftover;
                    setOverscrollY(rubberBand(rawOverscroll, dim));
                }
            } else {
                float consumedFinger = -(maxScroll - curScroll);
                if (curScroll < maxScroll) scrollTo(0, maxScroll);
                float leftover = totalFingerDelta - consumedFinger;
                if (leftover < 0f) {
                    rawOverscroll = leftover;
                    setOverscrollY(rubberBand(rawOverscroll, dim));
                }
            }
        } else {
            scrollAccum = 0f;
            rawOverscroll += deltaY;
            setOverscrollY(rubberBand(rawOverscroll, dim));
        }
    }

    private void releaseOverscrollWithVelocity(float vy) {
        bounceSign = overscrollY > 0f ? 1 : -1;
        float initialVel = (overscrollY * vy > 0f)
                ? clamp(vy * 0.22f, -900f, 900f)
                : clamp(vy * 0.25f, -450f, 450f);
        spring.reset(overscrollY, initialVel);
        startSpring();
    }

    private void startFlingWithVelocity(float vy) {
        int curScroll = getScrollY();
        int maxScroll = maxScrollY();
        if ((vy > 0f && curScroll <= 0) || (vy < 0f && curScroll >= maxScroll)) {
            triggerFlingEdgeBounce(vy > 0f ? 1 : -1, vy);
            return;
        }
        if (maxScroll <= 0) return;

        flingActive = true;
        flingDirection = vy > 0f ? 1 : -1;
        lastFlingVelocity = vy;
        lastFlingSampleNs = System.nanoTime();
        lastFlingMovedNs = lastFlingSampleNs;
        super.fling((int) -vy);
    }

    private void triggerFlingEdgeBounce(int dir, float residualVel) {
        if (dir * residualVel <= MIN_FLING_EDGE_VEL) return;
        float impulse = clamp(residualVel * FLING_BOUNCE_GAIN, -MAX_IMPULSE_VEL, MAX_IMPULSE_VEL);
        bounceSign = dir;
        spring.reset(overscrollY, impulse);
        startSpring();
    }

    @Override public void computeScroll() {
        int prevY = getScrollY();
        long nowNs = System.nanoTime();
        super.computeScroll();
        if (!flingActive) return;

        int currY = getScrollY();
        int maxScroll = maxScrollY();

        if (currY != prevY) {
            lastFlingMovedNs = nowNs;
            if (currY > 0 && currY < maxScroll) {
                float dt = (nowNs - lastFlingSampleNs) * 1e-9f;
                if (dt > 1e-4f && dt < 0.1f) {
                    lastFlingVelocity = (prevY - currY) / dt;
                }
                lastFlingSampleNs = nowNs;
            }
        }

        if (flingDirection > 0 && currY <= 0) {
            flingActive = false;
            triggerFlingEdgeBounce(1, lastFlingVelocity);
        } else if (flingDirection < 0 && currY >= maxScroll) {
            flingActive = false;
            triggerFlingEdgeBounce(-1, lastFlingVelocity);
        } else if (currY == prevY && (nowNs - lastFlingMovedNs) > 50_000_000L) {
            flingActive = false;
        }
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        applyOverscroll();
    }

    @Override protected void onDetachedFromWindow() {
        stopSpring();
        flingActive = false;
        recycleVelocityTracker();
        super.onDetachedFromWindow();
    }
}
