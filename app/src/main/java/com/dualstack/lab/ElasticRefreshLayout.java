package com.dualstack.lab;

import android.animation.ValueAnimator;
import android.content.Context;
import android.os.Build;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;

/** Keeps pointer coordinates and the refresh edge fixed while only the list surface moves. */
final class ElasticRefreshLayout extends FrameLayout {
    private static final android.view.animation.LinearInterpolator CLOCK = new android.view.animation.LinearInterpolator();
    private final View surface, list;
    final PullEdgeView edge;
    private final Runnable refresh;
    private final int slop;
    private final float maxTravel, normalThreshold;
    private float limit, trigger;
    private final Runnable showBusy = () -> showBusy(true);
    private Runnable onOffsetChanged;
    private float downX, downY, startingDistance;
    private float touchFocus, velocity;
    private long lastMove;
    private boolean eligible, dragging, moved, thresholdTicked, refreshing;
    private boolean canRequestOnRelease;
    private ValueAnimator spring;

    ElasticRefreshLayout(Context context, View surface, View list, Runnable refresh) {
        super(context);
        this.surface = surface;
        this.list = list;
        this.refresh = refresh;
        limit = maxTravel = Ui.dp(context, 112);
        trigger = normalThreshold = Ui.dp(context, 56);
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        addView(surface, new LayoutParams(-1, -1));
        edge = new PullEdgeView(context, trigger);
        addView(edge, new LayoutParams(-1, (int) limit));
    }

    void setOnOffsetChanged(Runnable listener) { onOffsetChanged = listener; }
    void setEdgeInset(int top) {
        LayoutParams p = (LayoutParams) edge.getLayoutParams();
        if (p.topMargin != top) { p.topMargin = top; edge.setLayoutParams(p); }
        updateRange(getHeight());
    }
    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (oldh > 0 && oldh != h) resetPull();
        updateRange(h);
    }
    private void updateRange(int height) {
        if (height <= 0) return;
        int available = Math.max(1, height - list.getPaddingTop() - list.getPaddingBottom());
        // Landscape archive tools can leave less than one ordinary pull's worth of space.
        limit = Math.min(maxTravel, Math.max(slop * 2f, available * .65f));
        trigger = Math.min(normalThreshold, Math.max(slop, available * .20f));
        edge.setThreshold(trigger);
    }
    boolean isDragging() { return dragging; }
    boolean isRefreshing() { return refreshing; }
    void setRefreshing(boolean value) {
        if (refreshing == value) return;
        refreshing = value;
        if (value) canRequestOnRelease = false;
        removeCallbacks(showBusy);
        if (value) postDelayed(showBusy, 180);
        else showBusy(false);
    }
    private void showBusy(boolean value) {
        edge.setBusy(value);
        if (Build.VERSION.SDK_INT >= 30) setStateDescription(value ? "加载中" : null);
    }

    private void offset(float value) {
        if (value == surface.getTranslationY()) return;
        surface.setTranslationY(value);
        edge.setDepth(value);
        if (onOffsetChanged != null) onOffsetChanged.run();
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            downX = event.getX();
            downY = event.getY();
            canRequestOnRelease = !refreshing;
            eligible = isEnabled() && list.isEnabled() && !list.canScrollVertically(-1);
            float held = surface.getTranslationY();
            dragging = eligible && held > .5f;
            startingDistance = 0f;
            touchFocus = dragging ? edge.focus() : focusAt(downX);
            velocity = 0f;
            lastMove = event.getEventTime();
            if (dragging) {
                cancelSpring();
                // Invert the drag resistance so catching a returning list starts at exactly this position.
                startingDistance = limit * held / Math.max(1f, limit - held);
            }
            moved = false;
            thresholdTicked = held >= trigger;
        } else if (action == MotionEvent.ACTION_POINTER_DOWN) {
            eligible = false;
            if (dragging) release(false);
        }
        return super.dispatchTouchEvent(event);
    }

    private float focusAt(float x) {
        return .14f + .72f * Math.max(0f, Math.min(1f, x / Math.max(1, getWidth())));
    }

    private boolean startDrag(MotionEvent event) {
        if (!eligible || !isEnabled() || !list.isEnabled()) return false;
        float dy = event.getY() - downY, dx = Math.abs(event.getX() - downX);
        if (dy < -slop || (dx > slop && dx >= Math.abs(dy))) eligible = false;
        if (!eligible || dy <= slop || dy < dx * 1.2f || list.canScrollVertically(-1)) return false;
        cancelSpring();
        dragging = true;
        downY += slop;
        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
        return true;
    }

    private void drag(MotionEvent event) {
        float dy = event.getY() - downY;
        moved |= dy > slop;
        float distance = Math.max(0f, startingDistance + dy);
        float depth = limit * (distance / (limit + distance));
        long dt = event.getEventTime() - lastMove;
        if (dt > 0) {
            float speed = (depth - surface.getTranslationY()) / dt;
            velocity += (speed - velocity) * Math.min(1f, dt / 40f);
            lastMove = event.getEventTime();
        }
        edge.setFocusFraction(touchFocus + (focusAt(event.getX()) - focusAt(downX)));
        offset(depth);
        if (canRequestOnRelease && !thresholdTicked && depth >= trigger) {
            thresholdTicked = true;
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        }
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent event) {
        if (dragging) return true;
        if (event.getActionMasked() == MotionEvent.ACTION_MOVE && startDrag(event)) {
            drag(event);
            return true;
        }
        return false;
    }
    @Override public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: return eligible;
            case MotionEvent.ACTION_MOVE:
                if (dragging || startDrag(event)) drag(event);
                break;
            case MotionEvent.ACTION_UP:
                if (dragging) {
                    drag(event);
                    release(true);
                }
                break;
            case MotionEvent.ACTION_CANCEL:
                if (dragging) release(false);
                break;
        }
        return true;
    }

    private void release(boolean confirmed) {
        float held = surface.getTranslationY();
        boolean request = confirmed && canRequestOnRelease && moved && held >= trigger && !refreshing;
        dragging = false;
        eligible = false;
        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
        if (held < .5f || !Ui.motionEnabled()) offset(0f);
        else {
            long duration = 375 + Math.round(130 * held / limit);
            float speed = confirmed && android.os.SystemClock.uptimeMillis() - lastMove < 80 ? velocity : 0f;
            float launch = Math.max(-3f, Math.min(3f, speed * duration / held));
            spring = ValueAnimator.ofFloat(0f, 1f);
            spring.setDuration(duration);
            spring.setInterpolator(CLOCK);
            spring.addUpdateListener(frame -> {
                float t = frame.getAnimatedFraction();
                // An underdamped return with the finger's closing velocity and one small overshoot.
                double decay = Math.exp(-7.2 * t);
                double height = decay * (Math.cos(7.4 * t) + ((7.2 + launch) / 7.4) * Math.sin(7.4 * t));
                offset(t >= 1f ? 0f : Math.min(limit, held * (float) height));
                edge.setRelease(t >= 1f ? 0f : held, t);
            });
            spring.start();
        }
        if (request) refresh.run();
    }
    private void cancelSpring() {
        if (spring != null) { spring.cancel(); spring = null; }
        edge.setRelease(0f, 0f);
    }
    void resetPull() {
        cancelSpring();
        if (dragging && getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
        dragging = false;
        eligible = false;
        offset(0f);
    }
    @Override public void setEnabled(boolean enabled) {
        super.setEnabled(enabled);
        if (!enabled && surface != null) resetPull();
    }
    @Override protected void onDetachedFromWindow() {
        resetPull();
        setRefreshing(false);
        super.onDetachedFromWindow();
    }
}
