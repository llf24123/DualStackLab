package com.dualstack.lab;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.Keyframe;
import android.animation.PropertyValuesHolder;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Build;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.ListView;

import java.util.function.Consumer;

/** Keeps pointer coordinates and the refresh edge fixed while only the list surface moves. */
@android.annotation.SuppressLint("ViewConstructor") // Requires a concrete list surface and refresh callback.
final class ElasticRefreshLayout extends FrameLayout {
    private static final android.view.animation.LinearInterpolator CLOCK = new android.view.animation.LinearInterpolator();
    private static final int REFRESH_OPACITY = 216;
    private static final int WALLPAPER_REFRESH_OPACITY = 58;
    private final View surface;
    private final ListView list;
    final PullEdgeView edge;
    private final Runnable refresh;
    private final int slop;
    private final float maxTravel, normalThreshold;
    private float limit, trigger;
    private final Runnable showBusy = () -> showBusy(true);
    private Consumer<Boolean> onPullMotion;
    private float downX, downY, startingDistance;
    private float touchFocus, velocity;
    private long lastMove;
    private boolean eligible, dragging, moved, thresholdTicked, refreshing;
    private boolean canRequestOnRelease;
    private ValueAnimator spring;
    private final Paint flashPaint = new Paint();
    private ValueAnimator flashFade;

    ElasticRefreshLayout(Context context, View surface, ListView list, Runnable refresh) {
        super(context);
        this.surface = surface;
        this.list = list;
        this.refresh = refresh;
        flashPaint.setAlpha(0);
        limit = maxTravel = Ui.dp(context, 112);
        trigger = normalThreshold = Ui.dp(context, 56);
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        addView(surface, new LayoutParams(-1, -1));
        edge = new PullEdgeView(context);
        addView(edge, new LayoutParams(-1, (int) limit));
        androidx.core.view.ViewCompat.addAccessibilityAction(this, context.getString(R.string.refresh_directory),
                (view, args) -> performClick());
    }

    @Override public boolean performClick() {
        if (!isEnabled() || !list.isEnabled() || refreshing) return false;
        super.performClick();
        refresh.run();
        return true;
    }

    void setOnPullMotion(Consumer<Boolean> listener) { onPullMotion = listener; }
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
    void flashRefresh() {
        cancelRefreshFlash();
        if (!isShown() || !Ui.motionEnabled()) return;
        // Soften the rows with the pane's own colour and keep custom backgrounds visible.
        flashPaint.setColor(Ui.SURFACE & 0x00ffffff);
        int peakAlpha = Ui.wallpaper() ? WALLPAPER_REFRESH_OPACITY : REFRESH_OPACITY;
        Keyframe peak = Keyframe.ofInt(.25f, peakAlpha);
        Keyframe clear = Keyframe.ofInt(1f, 0);
        clear.setInterpolator(Ui.EASING);
        flashFade = ValueAnimator.ofPropertyValuesHolder(PropertyValuesHolder.ofKeyframe(
                "alpha", Keyframe.ofInt(0f, 0), peak, clear));
        flashFade.setDuration(Ui.MOTION_PANEL);
        flashFade.setInterpolator(CLOCK);
        flashFade.addUpdateListener(animation -> setFlashAlpha((int) animation.getAnimatedValue()));
        flashFade.start();
    }

    void cancelRefreshFlash() {
        if (flashFade != null) {
            flashFade.cancel();
            flashFade = null;
        }
        setFlashAlpha(0);
    }

    private void setFlashAlpha(int alpha) {
        if (flashPaint.getAlpha() == alpha) return;
        flashPaint.setAlpha(alpha);
        invalidate();
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        if (flashPaint.getAlpha() == 0) return;
        // The chrome insets exclude controls overlaid on the list by the glass theme.
        int top = edge.getTop();
        int bottom = getHeight() - list.getPaddingBottom();
        if (top < bottom) canvas.drawRect(0, top, getWidth(), bottom, flashPaint);
    }

    private void showBusy(boolean value) {
        edge.setBusy(value);
        if (Build.VERSION.SDK_INT >= 30) setStateDescription(value ? "加载中" : null);
    }

    private void offset(float value) {
        if (value == surface.getTranslationY()) return;
        surface.setTranslationY(value);
        edge.setDepth(value);
    }

    private void notifyPullMotion(boolean moving) {
        if (onPullMotion != null) onPullMotion.accept(moving);
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            downX = event.getX();
            downY = event.getY();
            canRequestOnRelease = !refreshing;
            // The scrollbar offset can reach zero while ".." is still under the glass header.
            // ListView's own boundary includes the measured top padding and partial rows.
            eligible = isEnabled() && list.isEnabled() && !list.canScrollList(-1);
            float held = surface.getTranslationY();
            dragging = eligible && held > .5f;
            startingDistance = 0f;
            touchFocus = dragging ? edge.focus() : focusAt(downX);
            velocity = 0f;
            lastMove = event.getEventTime();
            if (dragging) {
                cancelSpring();
                notifyPullMotion(true);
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
        if (!eligible || dy <= slop || dy < dx * 1.2f || list.canScrollList(-1)) return false;
        cancelSpring();
        dragging = true;
        notifyPullMotion(true);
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
                    if (release(true)) performClick();
                }
                break;
            case MotionEvent.ACTION_CANCEL:
                if (dragging) release(false);
                break;
        }
        return true;
    }

    private boolean release(boolean confirmed) {
        float held = surface.getTranslationY();
        boolean request = confirmed && canRequestOnRelease && moved && held >= trigger && !refreshing;
        dragging = false;
        eligible = false;
        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
        if (held < .5f || !Ui.motionEnabled()) {
            offset(0f);
            notifyPullMotion(false);
        } else {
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
            spring.addListener(new AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(Animator animation) {
                    if (spring != animation) return;
                    spring = null;
                    notifyPullMotion(false);
                }
            });
            spring.start();
        }
        return request;
    }
    private void cancelSpring() {
        ValueAnimator previous = spring;
        spring = null;
        if (previous != null) previous.cancel();
        edge.setRelease(0f, 0f);
    }
    void resetPull() {
        cancelSpring();
        if (dragging && getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
        dragging = false;
        eligible = false;
        offset(0f);
        notifyPullMotion(false);
    }
    @Override public void setEnabled(boolean enabled) {
        super.setEnabled(enabled);
        if (!enabled && surface != null) {
            resetPull();
            cancelRefreshFlash();
        }
    }
    @Override protected void onDetachedFromWindow() {
        cancelRefreshFlash();
        resetPull();
        setRefreshing(false);
        super.onDetachedFromWindow();
    }
}
