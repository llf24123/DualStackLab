package com.dualstack.lab;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.view.View;

/** The pulled surface is anchored at the sides of this pane and weighted beneath the finger. */
final class PullEdgeView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Path contour = new Path();
    private final Matrix shaderMatrix = new Matrix();
    private final float density;
    private float trigger, depth, busyStrength;
    private float focus = .5f, releasePhase, releaseDepth;
    private boolean busy;
    private ValueAnimator fade;
    private LinearGradient face;
    private int cachedInk, cachedAccent, cachedEnd, lipColor;

    PullEdgeView(Context context, float trigger) {
        super(context);
        this.trigger = trigger;
        density = getResources().getDisplayMetrics().density;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setClickable(false);
    }

    void setDepth(float value) {
        depth = Math.max(0f, value);
        invalidate();
    }

    float depth() { return depth; }
    void setThreshold(float value) { trigger = value; }

    float focus() { return focus; }
    void setFocusFraction(float value) {
        focus = Math.max(.14f, Math.min(.86f, value));
        invalidate();
    }

    void setRelease(float from, float phase) {
        releaseDepth = from;
        releasePhase = phase;
        invalidate();
    }

    void setBusy(boolean value) {
        if (busy == value) return;
        busy = value;
        if (fade != null) fade.cancel();
        float target = value ? 1f : 0f;
        if (!isShown() || !Ui.motionEnabled()) {
            busyStrength = target;
            invalidate();
            return;
        }
        fade = ValueAnimator.ofFloat(busyStrength, target);
        fade.setDuration(Ui.MOTION_SHORT);
        fade.setInterpolator(Ui.EASING);
        fade.addUpdateListener(frame -> { busyStrength = (float) frame.getAnimatedValue(); invalidate(); });
        fade.start();
    }

    private void palette() {
        int ink = Ui.INK, accent = Ui.ACCENT, end = Ui.material.tones(Ui.dark).end();
        if (face != null && ink == cachedInk && accent == cachedAccent && end == cachedEnd) return;
        cachedInk = ink;
        cachedAccent = accent;
        cachedEnd = end;
        int lower = Ui.blend(end, accent, .79f);
        face = new LinearGradient(0f, 0f, 0f, 1f,
                new int[]{ink, Ui.blend(end, accent, .29f), lower},
                new float[]{0f, .60f, 1f}, Shader.TileMode.CLAMP);
        lipColor = Ui.blend(accent, Color.WHITE, .31f);
    }

    // Match tangents where segments join. During release the shoulders carry the wave
    // away from the contact point independently of the list's displacement.
    private void wave(float left, float right, float peak, float height, float echo, float travel) {
        float shoulder = .47f + .40f * travel;
        float x1 = peak - (peak - left) * shoulder;
        float x2 = peak + (right - peak) * shoulder;
        float y = height * .36f * (1f - travel) + echo;
        float leftSlope = height * (1f - travel) / Math.max(1f, peak - left);
        float rightSlope = height * (1f - travel) / Math.max(1f, right - peak);
        float outerLeft = (x1 - left) * .4f, innerLeft = (peak - x1) * .4f;
        float outerRight = (right - x2) * .4f, innerRight = (x2 - peak) * .4f;
        contour.rewind();
        contour.moveTo(left, 0f);
        contour.cubicTo(left + outerLeft, 0f, x1 - outerLeft, y - outerLeft * leftSlope, x1, y);
        contour.cubicTo(x1 + innerLeft, y + innerLeft * leftSlope, peak - (peak - x1) * .65f, height, peak, height);
        contour.cubicTo(peak + (x2 - peak) * .65f, height, x2 - innerRight, y + innerRight * rightSlope, x2, y);
        contour.cubicTo(x2 + outerRight, y - outerRight * rightSlope, right - outerRight, 0f, right, 0f);
        contour.close();
    }

    @Override protected void onDraw(Canvas canvas) {
        float t = releasePhase;
        float pulse = (float) Math.sin(Math.PI * t);
        float echo = releaseDepth * .40f * pulse * pulse * (1f - t);
        float height = Math.max(depth, busyStrength * 4.5f * density);
        if (height < .25f && echo < .25f) return;
        palette();

        float w = getWidth(), peak = w * focus;
        float spread = Math.min(1f, (depth + echo) / (14f * density));
        float half = (27f + 10f * busyStrength) * density;
        float left = Math.max(0f, (peak - half) * (1f - spread));
        float right = Math.min(w, w - (w - peak - half) * (1f - spread));
        float reveal = Math.min(1f, (height + echo) / (3f * density));
        float drift = (right - left) * .09f + ((left + right) * .5f - peak) * .24f;

        paint.setStyle(Paint.Style.FILL);
        paint.setShader(null);
        paint.setColor(lipColor);
        paint.setAlpha(Math.round(205 * reveal));
        wave(left, right, peak + drift, height, echo, t);
        canvas.drawPath(contour, paint);

        shaderMatrix.setScale(1f, Math.max(1f, height + echo));
        face.setLocalMatrix(shaderMatrix);
        paint.setColor(Color.WHITE);
        paint.setShader(face);
        paint.setAlpha(Math.round(246 * reveal));
        float lip = Math.min(height * .14f, 3.5f * density);
        wave(left, right, peak, height - lip, echo * .67f, t);
        canvas.drawPath(contour, paint);
        paint.setShader(null);

        // The chevron folds upward around the release threshold; it goes home with the surface.
        float fraction = depth / trigger;
        if (fraction > .30f) {
            float visible = Math.min(1f, (fraction - .30f) / .38f);
            float fold = Math.max(0f, Math.min(1f, (fraction - .78f) / .22f));
            fold = fold * fold * (3f - 2f * fold);
            float arm = (4.5f + visible) * density;
            float y = (height - lip) * .53f;
            float bend = (1f - 2f * fold) * 1.65f * density;
            contour.rewind();
            contour.moveTo(peak - arm, y - bend);
            contour.lineTo(peak, y + bend);
            contour.lineTo(peak + arm, y - bend);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeWidth(1.6f * density);
            paint.setColor(Color.WHITE);
            paint.setAlpha(Math.round(226 * visible));
            canvas.drawPath(contour, paint);
        }
    }

    @Override protected void onDetachedFromWindow() {
        if (fade != null) fade.cancel();
        busy = false;
        busyStrength = 0f;
        super.onDetachedFromWindow();
    }
}
