package com.dualstack.lab;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.view.View;
import android.widget.LinearLayout;

/** Draws inset shadows opposite the file pane being used. */
final class DualPaneLayout extends LinearLayout {
    private static final int[] FALL_OFF = {0xff000000, 0x8c000000, 0x38000000, 0x00000000};
    private static final float[] STOPS = {0f, .28f, .62f, 1f};

    private final Paint shadow = new Paint();
    private final int seamDepth, topDepth, bottomDepth;
    private LinearGradient leftSeam, rightSeam, topEdge, bottomEdge;
    private int leftBoundary = -1, rightBoundary = -1;
    private int upperBound = -1, lowerBound = -1;
    private int topInset;
    private float leftShade;
    private boolean leftShadowed;
    private ValueAnimator transition;

    DualPaneLayout(Context context) {
        super(context);
        setOrientation(HORIZONTAL);
        seamDepth = Math.max(1, Ui.dp(context, 6));
        topDepth = Math.max(1, Ui.dp(context, 6));
        bottomDepth = Math.max(1, Ui.dp(context, 5));
    }

    void setShadowTopInset(int top) {
        if (topInset == top) return;
        topInset = top;
        invalidate();
    }

    void setShadowedPane(boolean left) {
        if (leftShadowed == left) return;
        leftShadowed = left;
        if (transition != null) transition.cancel();
        float target = left ? 1f : 0f;
        if (leftShade == target) return;
        if (!isLaidOut() || !isShown() || !Ui.motionEnabled()) {
            shade(target);
            return;
        }
        transition = ValueAnimator.ofFloat(leftShade, target);
        transition.setDuration(Ui.MOTION_FOCUS);
        transition.setInterpolator(Ui.EASING);
        transition.addUpdateListener(frame -> shade((float) frame.getAnimatedValue()));
        transition.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                if (transition == animation) transition = null;
            }
        });
        transition.start();
    }

    private void shade(float amount) {
        leftShade = amount;
        invalidate();
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        if (getChildCount() != 2) return;
        int top = topInset;
        int bottom = getHeight();
        if (bottom <= top) return;

        View first = getChildAt(0), second = getChildAt(1);
        boolean firstOnLeft = first.getLeft() <= second.getLeft();
        View physicalLeft = firstOnLeft ? first : second;
        View physicalRight = firstOnLeft ? second : first;
        float physicalLeftShade = firstOnLeft ? leftShade : 1f - leftShade;
        int upperDepth = Math.min(topDepth, Math.max(1, (bottom - top) / 3));
        int lowerDepth = Math.min(bottomDepth, Math.max(1, (bottom - top) / 3));
        updateGradients(physicalLeft.getRight(), physicalRight.getLeft(), top, bottom, upperDepth, lowerDepth);

        drawPaneShadows(canvas, physicalLeft, leftSeam, true, physicalLeftShade, top, bottom, upperDepth, lowerDepth);
        drawPaneShadows(canvas, physicalRight, rightSeam, false, 1f - physicalLeftShade, top, bottom, upperDepth, lowerDepth);
    }

    private void updateGradients(int left, int right, int top, int bottom, int upperDepth, int lowerDepth) {
        if (leftBoundary != left) {
            leftBoundary = left;
            leftSeam = gradient(left, 0, left - seamDepth, 0);
        }
        if (rightBoundary != right) {
            rightBoundary = right;
            rightSeam = gradient(right, 0, right + seamDepth, 0);
        }
        if (upperBound != top || lowerBound != bottom) {
            upperBound = top;
            lowerBound = bottom;
            topEdge = gradient(0, top, 0, top + upperDepth);
            bottomEdge = gradient(0, bottom, 0, bottom - lowerDepth);
        }
    }

    private static LinearGradient gradient(int x, int y, int endX, int endY) {
        return new LinearGradient(x, y, endX, endY, FALL_OFF, STOPS, Shader.TileMode.CLAMP);
    }

    private void drawPaneShadows(Canvas canvas, View pane, Shader seam, boolean atRight, float amount,
                                 int top, int bottom, int upperDepth, int lowerDepth) {
        int left = pane.getLeft(), right = pane.getRight();
        if (amount <= 0f || right <= left) return;
        int seamLeft = atRight ? Math.max(left, right - seamDepth) : left;
        int seamRight = atRight ? right : Math.min(right, left + seamDepth);
        drawStrip(canvas, seam, seamLeft, top, seamRight, bottom, amount, Ui.dark ? 176 : 106);
        drawStrip(canvas, topEdge, left, top, right, top + upperDepth, amount, Ui.dark ? 148 : 101);
        drawStrip(canvas, bottomEdge, left, bottom - lowerDepth, right, bottom, amount, Ui.dark ? 132 : 83);
    }

    private void drawStrip(Canvas canvas, Shader shader, int left, int top, int right, int bottom,
                           float amount, int opacity) {
        shadow.setShader(shader);
        shadow.setAlpha(Math.round(amount * opacity));
        canvas.drawRect(left, top, right, bottom, shadow);
    }

    @Override protected void onDetachedFromWindow() {
        if (transition != null) transition.cancel();
        leftShade = leftShadowed ? 1f : 0f;
        super.onDetachedFromWindow();
    }
}
