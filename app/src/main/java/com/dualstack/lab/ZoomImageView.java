package com.dualstack.lab;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.VelocityTracker;
import android.view.ViewConfiguration;
import android.widget.ImageView;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;
import java.util.function.IntPredicate;

/** Image preview with pinch zoom (up to 8x of the fitted size), panning and double-tap toggle. */
final class ZoomImageView extends ImageView {
    static final float MAX_ZOOM = 8f;
    private final Matrix matrix = new Matrix();
    private final RectF bounds = new RectF();
    private final float[] values = new float[9];
    private final ScaleGestureDetector scale;
    private final GestureDetector gestures;
    private float fit = 1f;
    private IntConsumer pageChange;
    private IntPredicate canChangePage;
    private IntFunction<Bitmap> adjacentPreview;
    private final RectF previewBounds = new RectF();
    private final Paint previewPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private float pageOffset;
    private ValueAnimator pageMotion, zoomMotion;
    private Bitmap sidePreview;
    private int sideDirection;
    private boolean waiting;
    private Runnable singleTap;
    private Runnable onZoom;
    private float downX, downY;
    private boolean pageCandidate;
    private boolean horizontalDrag;
    private boolean touching;
    private final int touchSlop, minimumFlingVelocity, maximumFlingVelocity;
    private VelocityTracker velocity;
    void setOnPageChangeListener(IntConsumer listener) { pageChange = listener; }
    void setCanChangePageListener(IntPredicate listener) { canChangePage = listener; }
    void setAdjacentPreview(IntFunction<Bitmap> lookup) { adjacentPreview = lookup; }
    float pageOffset() { return pageOffset; }
    void setOnSingleTapListener(Runnable listener) { singleTap = listener; }
    void setOnZoomListener(Runnable listener) { onZoom = listener; }

    ZoomImageView(Context context) {
        super(context);
        setScaleType(ScaleType.MATRIX);
        ViewConfiguration configuration = ViewConfiguration.get(context);
        touchSlop = configuration.getScaledTouchSlop();
        minimumFlingVelocity = Math.max(configuration.getScaledMinimumFlingVelocity(), Ui.dp(context, 600));
        maximumFlingVelocity = configuration.getScaledMaximumFlingVelocity();
        scale = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector detector) {
                zoom(detector.getScaleFactor(), detector.getFocusX(), detector.getFocusY()); return true;
            }
        });
        gestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent event) { return true; }
            @Override public boolean onScroll(MotionEvent first, MotionEvent event, float dx, float dy) {
                if (event.getPointerCount() > 1 || pageCandidate) return true;
                matrix.postTranslate(-dx, -dy); clamp(); return true;
            }
            @Override public boolean onDoubleTap(MotionEvent event) {
                pageCandidate = false;
                animateZoom(zoomFactor() > 1.05f ? 1f : 2.5f, event.getX(), event.getY());
                return true;
            }
            @Override public boolean onSingleTapConfirmed(MotionEvent event) {
                if (singleTap != null) singleTap.run();
                return true;
            }
        });
    }
    /** Current scale relative to the fitted size; 1 means the whole image is visible. */
    float zoomFactor() { matrix.getValues(values); return values[Matrix.MSCALE_X] / fit; }
    void zoom(float factor, float x, float y) {
        setZoom(Math.max(1f, Math.min(MAX_ZOOM, zoomFactor() * factor)), x, y);
        if (zoomFactor() > 1.05f && onZoom != null) onZoom.run();
    }

    private void setZoom(float target, float x, float y) {
        float step = target / zoomFactor();
        matrix.postScale(step, step, x, y);
        clamp();
    }

    private void animateZoom(float target, float x, float y) {
        stopZoom();
        if (getDrawable() == null || fit <= 0) return;
        if (!Ui.motionEnabled()) { zoom(target / zoomFactor(), x, y); return; }
        zoomMotion = ValueAnimator.ofFloat(zoomFactor(), target).setDuration(Ui.MOTION_SHORT);
        zoomMotion.setInterpolator(Ui.EASING);
        zoomMotion.addUpdateListener(animation -> {
            setZoom((float) animation.getAnimatedValue(), x, y);
            if (animation.getAnimatedFraction() == 1 && target > 1.05f && onZoom != null) onZoom.run();
        });
        zoomMotion.start();
    }

    private void stopZoom() {
        if (zoomMotion != null) { zoomMotion.cancel(); zoomMotion = null; }
    }
    void replaceWithDetail(Bitmap bitmap) {
        Drawable old = getDrawable();
        if (old == null) { setImageBitmap(bitmap); return; }
        Matrix previous = new Matrix(matrix);
        float oldWidth = old.getIntrinsicWidth(), oldHeight = old.getIntrinsicHeight(), oldFit = fit;
        setImageBitmap(bitmap);
        Drawable current = getDrawable();
        previous.preScale(oldWidth / current.getIntrinsicWidth(), oldHeight / current.getIntrinsicHeight());
        matrix.set(previous); fit = oldFit * oldWidth / current.getIntrinsicWidth(); clamp();
    }
    void reset() {
        stopZoom();
        Drawable drawable = getDrawable();
        if (drawable == null || getWidth() == 0 || getHeight() == 0) return;
        float width = drawable.getIntrinsicWidth(), height = drawable.getIntrinsicHeight();
        fit = Math.min(getWidth() / width, getHeight() / height);
        matrix.setScale(fit, fit);
        matrix.postTranslate((getWidth() - width * fit) / 2f, (getHeight() - height * fit) / 2f);
        setImageMatrix(matrix);
    }
    private void clamp() {
        Drawable drawable = getDrawable();
        if (drawable == null) return;
        bounds.set(0, 0, drawable.getIntrinsicWidth(), drawable.getIntrinsicHeight());
        matrix.mapRect(bounds);
        matrix.postTranslate(offset(bounds.left, bounds.right, getWidth()), offset(bounds.top, bounds.bottom, getHeight()));
        setImageMatrix(matrix);
    }
    /** Centres an axis smaller than the view, otherwise keeps the image covering the view edge to edge. */
    private static float offset(float start, float end, float size) {
        if (end - start <= size) return (size - (end - start)) / 2f - start;
        if (start > 0) return -start;
        return end < size ? size - end : 0;
    }
    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        Drawable drawable = getDrawable();
        if (drawable == null || oldw <= 0 || oldh <= 0 || w <= 0 || h <= 0) { reset(); return; }
        // Keep the same image point at the viewport centre and the same zoom relative to fit.
        float zoom = zoomFactor();
        Matrix inverse = new Matrix();
        if (!matrix.invert(inverse)) { reset(); return; }
        float[] centre = {oldw / 2f, oldh / 2f}; inverse.mapPoints(centre);
        fit = Math.min((float) w / drawable.getIntrinsicWidth(), (float) h / drawable.getIntrinsicHeight());
        float scale = fit * Math.max(1f, Math.min(MAX_ZOOM, zoom));
        matrix.setScale(scale, scale);
        matrix.postTranslate(w / 2f - centre[0] * scale, h / 2f - centre[1] * scale);
        clamp();
    }
    @Override public void setImageDrawable(Drawable drawable) {
        stopZoom();
        Drawable previous = getDrawable();
        if (previous instanceof android.graphics.drawable.Animatable animation)
            animation.stop();
        super.setImageDrawable(drawable);
        if (drawable == null) { matrix.reset(); fit = 1f; setImageMatrix(matrix); }
        else reset();
    }
    @Override protected void onDraw(Canvas canvas) {
        float offset = pageOffset;
        if (offset != 0f) {
            Bitmap preview = sidePreview;
            int direction = sideDirection;
            if (direction == 0 && horizontalDrag && adjacentPreview != null) {
                direction = offset < 0 ? 1 : -1;
                preview = adjacentPreview.apply(direction);
            }
            if (preview != null && !preview.isRecycled()) {
                float ratio = Math.min((float) getWidth() / preview.getWidth(), (float) getHeight() / preview.getHeight());
                float width = preview.getWidth() * ratio, height = preview.getHeight() * ratio;
                float left = offset + direction * getWidth() + (getWidth() - width) / 2f;
                float top = (getHeight() - height) / 2f;
                previewBounds.set(left, top, left + width, top + height);
                canvas.drawBitmap(preview, null, previewBounds, previewPaint);
            }
        }
        int save = canvas.save();
        canvas.translate(offset, 0f);
        super.onDraw(canvas);
        canvas.restoreToCount(save);
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility") // Taps call performClick.
    @Override public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            animate().cancel();
            touching = true;
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            downX = event.getX(); downY = event.getY();
            releaseVelocity(); velocity = VelocityTracker.obtain();
            pageCandidate = pageChange != null && zoomFactor() <= 1.05f;
            stopZoom();
            if (waiting && sidePreview != null && Math.abs(pageOffset) > getWidth() * .45f)
                setImageBitmap(sidePreview);
            clearPageMotion();
            horizontalDrag = false;
            setPageOffset(0f); setAlpha(1f);
        }
        if (velocity != null) velocity.addMovement(event);
        if (event.getPointerCount() > 1 || action == MotionEvent.ACTION_CANCEL) pageCandidate = false;
        scale.onTouchEvent(event); gestures.onTouchEvent(event);
        if (action == MotionEvent.ACTION_MOVE && pageCandidate && zoomFactor() <= 1.05f) {
            float dx = event.getX() - downX, dy = event.getY() - downY;
            if (Math.abs(dx) > touchSlop && Math.abs(dx) > Math.abs(dy) * 1.15f)
                horizontalDrag = true;
            if (horizontalDrag) {
                if (canChangePage != null && !canChangePage.test(dx < 0 ? 1 : -1)) dx *= .22f;
                setPageOffset(Math.max(-getWidth(), Math.min(getWidth(), dx)));
            }
        } else if (action != MotionEvent.ACTION_CANCEL && !pageCandidate && pageOffset != 0f) setPageOffset(0f);
        if (action == MotionEvent.ACTION_UP) {
            touching = false;
            float dx = event.getX() - downX, dy = event.getY() - downY;
            float vx = 0, vy = 0;
            if (velocity != null) {
                velocity.computeCurrentVelocity(1000, maximumFlingVelocity);
                vx = velocity.getXVelocity(); vy = velocity.getYVelocity();
            }
            float threshold = Math.max(Ui.dp(getContext(), 32), touchSlop * 2);
            boolean flick = Math.abs(dx) >= Math.max(Ui.dp(getContext(), 16), touchSlop * 2)
                    && Math.abs(vx) >= minimumFlingVelocity && Math.abs(vx) > Math.abs(vy) * 1.15f
                    && Math.signum(vx) == Math.signum(dx);
            boolean changed = pageCandidate && zoomFactor() <= 1.05f && (Math.abs(dx) >= threshold || flick)
                    && Math.abs(dx) > Math.abs(dy) * 1.15f
                    && pageChange != null && (canChangePage == null || canChangePage.test(dx < 0 ? 1 : -1));
            if (changed) pageChange.accept(dx < 0 ? 1 : -1);
            if (!changed) settle();
            pageCandidate = false;
            if (Math.abs(dx) <= touchSlop && Math.abs(dy) <= touchSlop) performClick();
        } else if (action == MotionEvent.ACTION_CANCEL) { touching = false; pageCandidate = false; settle(); }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            releaseVelocity();
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
        }
        return true;
    }
    private void releaseVelocity() {
        if (velocity != null) { velocity.recycle(); velocity = null; }
    }
    @Override protected void onDetachedFromWindow() {
        stopZoom();
        clearPageMotion(); setPageOffset(0f);
        animate().cancel(); setAlpha(1f);
        releaseVelocity(); pageCandidate = false; touching = false;
        super.onDetachedFromWindow();
    }
    @Override public boolean performClick() { return super.performClick(); }
    private void setPageOffset(float offset) {
        pageOffset = offset;
        invalidate();
    }

    private void stopPaging() {
        if (pageMotion != null) { pageMotion.cancel(); pageMotion = null; }
    }

    private void clearPageMotion() {
        stopPaging();
        waiting = false;
        sidePreview = null;
        sideDirection = 0;
    }

    private void movePage(float target, boolean clearAtEnd) {
        stopPaging();
        if (!Ui.motionEnabled() || Math.abs(pageOffset - target) < 1f) {
            setPageOffset(target);
            if (clearAtEnd) clearPageMotion();
            return;
        }
        pageMotion = ValueAnimator.ofFloat(pageOffset, target).setDuration(Ui.MOTION_SHORT);
        pageMotion.setInterpolator(Ui.EASING);
        pageMotion.addUpdateListener(animation -> {
            setPageOffset((float) animation.getAnimatedValue());
            if (clearAtEnd && animation.getAnimatedFraction() == 1f) {
                waiting = false;
                sidePreview = null;
                sideDirection = 0;
            }
        });
        pageMotion.start();
    }

    private void settle() {
        if (sideDirection == 0 && adjacentPreview != null && pageOffset != 0f) {
            sideDirection = pageOffset < 0f ? 1 : -1;
            sidePreview = adjacentPreview.apply(sideDirection);
        }
        movePage(0f, true);
    }

    void waitForPage(int direction) { waitForPage(direction, null); }

    void waitForPage(int direction, Bitmap preview) {
        if (waiting && sidePreview != null && Math.abs(pageOffset) > getWidth() * .45f) {
            setImageBitmap(sidePreview);
            setPageOffset(0);
        }
        clearPageMotion();
        animate().cancel(); setAlpha(1f);
        if (!Ui.motionEnabled() || direction == 0 || getDrawable() == null || preview == null || zoomFactor() > 1.05f) {
            movePage(0f, true);
            return;
        }
        waiting = true;
        sidePreview = preview;
        sideDirection = direction;
        movePage(-direction * getWidth(), false);
    }

    void presentPage(int direction, boolean first, Bitmap outgoing) {
        boolean continued = waiting && sideDirection == direction;
        float offset = continued ? pageOffset + direction * getWidth() : direction * Ui.dp(getContext(), 22);
        clearPageMotion();
        if (touching || !Ui.motionEnabled()) { setPageOffset(0f); setAlpha(1f); return; }
        if (continued) {
            sidePreview = outgoing;
            sideDirection = -direction;
        } else if (first || direction != 0) {
            animate().cancel(); setAlpha(first ? .82f : .95f);
            animate().alpha(1f).setDuration(Ui.MOTION_SHORT).setInterpolator(Ui.EASING).start();
        }
        setPageOffset(offset);
        movePage(0f, true);
    }
}
