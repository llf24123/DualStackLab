package com.dualstack.lab;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.graphics.drawable.Drawable;

/** Foreground liquid-glass optics over a separately drawn backdrop. Never samples or blurs its children. */
final class FrostLensDrawable extends Drawable {
    private enum Part { HEADER, DOCK, BUTTON }

    private static final float[] FACE_STOPS = {0f, .14f, .52f, .88f, 1f};
    private static final float[] RIM_STOPS = {0f, .13f, .25f, .40f, .51f, .66f, .77f, .89f, 1f};
    // Specular upper rim reflects sky/ice; lower rim carries subtle depth absorption.
    private static final int[] DAY_RIM = {0x907e94a4, 0x7c5c7080, 0x68728592, 0xb6dbe7ee,
            0xe8ffffff, 0xf6ffffff, 0xc8f6fcff, 0xa8cde0ea, 0x907e94a4};
    private static final int[] NIGHT_RIM = {0x6a9ab0c0, 0x70657684, 0x7a768694, 0x98c6d8e6,
            0xc4eef7fc, 0xccffffff, 0xaef6fcff, 0x72bdd0de, 0x6a9ab0c0};
    private static final int[] DAY_HEADER = {0xe2ffffff, 0xc4f8fcff, 0xa2ebf3f8, 0xaee3ecf2, 0xc4f7fbff};
    private static final int[] DAY_DOCK = {0xe8ffffff, 0xcaf7fbfe, 0xa6e7eff4, 0xb4dfe9f0, 0xcef5fafe};
    private static final int[] DAY_BUTTON = {0xf0ffffff, 0xd8ffffff, 0xb8eff5f9, 0xc6e4edf2, 0xe0f7fbfe};
    private static final int[] NIGHT_HEADER = {0xd846525e, 0xb22a333d, 0xa41f262e, 0xb01e242b, 0xba343e48};
    private static final int[] NIGHT_DOCK = {0xd64e5a66, 0xc0323b45, 0xb220272f, 0xbc1f252c, 0xc43b454f};
    private static final int[] NIGHT_BUTTON = {0xd85a6774, 0xc23b4550, 0xb82b333c, 0xc4262d35, 0xcc444f5a};

    private final Paint face = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Paint bevel = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final RectF panel = new RectF(), outer = new RectF(), inner = new RectF();
    private final boolean dark;
    private final int[] faceColors;
    private final float edgePx, bevelPx;
    private float radius, outerRadius, innerRadius;
    private int alpha = 255;

    static FrostLensDrawable header(Context c, boolean dark) { return new FrostLensDrawable(c, dark, Part.HEADER); }
    static FrostLensDrawable dock(Context c, boolean dark) { return new FrostLensDrawable(c, dark, Part.DOCK); }
    static FrostLensDrawable button(Context c, boolean dark) { return new FrostLensDrawable(c, dark, Part.BUTTON); }

    private FrostLensDrawable(Context c, boolean dark, Part part) {
        this.dark = dark;
        faceColors = switch (part) {
            case HEADER -> dark ? NIGHT_HEADER : DAY_HEADER;
            case DOCK -> dark ? NIGHT_DOCK : DAY_DOCK;
            case BUTTON -> dark ? NIGHT_BUTTON : DAY_BUTTON;
        };
        float density = c.getResources().getDisplayMetrics().density;
        edgePx = Math.max(1f, density * (part == Part.DOCK ? 1.25f : 1.05f));
        bevelPx = Math.max(.75f, density * .85f);
        rim.setStyle(Paint.Style.STROKE);
        bevel.setStyle(Paint.Style.STROKE);
    }

    @Override protected void onBoundsChange(Rect bounds) {
        panel.set(bounds);
        if (panel.isEmpty()) return;
        radius = Math.min(panel.width(), panel.height()) * .5f;
        float edge = Math.min(edgePx, radius * .4f), lip = Math.min(bevelPx, radius * .4f);
        outer.set(panel);
        outer.inset(edge * .5f, edge * .5f);
        inner.set(panel);
        inner.inset(edge + lip * .5f, edge + lip * .5f);
        outerRadius = radius - edge * .5f;
        innerRadius = radius - edge - lip * .5f;
        rim.setStrokeWidth(edge);
        bevel.setStrokeWidth(lip);
        face.setShader(new LinearGradient(0f, panel.top, 0f, panel.bottom, faceColors, FACE_STOPS, Shader.TileMode.CLAMP));
        rim.setShader(new SweepGradient(panel.centerX(), panel.centerY(), dark ? NIGHT_RIM : DAY_RIM, RIM_STOPS));
        bevel.setShader(new LinearGradient(0f, panel.top, 0f, panel.bottom,
                dark ? 0x48ffffff : 0xc8ffffff, dark ? 0x2a000000 : 0x264c5a66, Shader.TileMode.CLAMP));
    }

    @Override public void draw(Canvas canvas) {
        if (panel.isEmpty() || alpha == 0) return;
        canvas.drawRoundRect(panel, radius, radius, face);
        canvas.drawRoundRect(outer, outerRadius, outerRadius, rim);
        canvas.drawRoundRect(inner, innerRadius, innerRadius, bevel);
    }

    @Override public void getOutline(Outline outline) {
        if (getBounds().isEmpty()) { outline.setEmpty(); return; }
        outline.setRoundRect(getBounds(), radius);
        outline.setAlpha(alpha / 255f);
    }

    @Override public void setAlpha(int value) {
        value = Math.max(0, Math.min(255, value));
        if (value == alpha) return;
        alpha = value;
        face.setAlpha(value);
        rim.setAlpha(value);
        bevel.setAlpha(value);
        invalidateSelf();
    }

    @Override public int getAlpha() { return alpha; }
    @Override public void setColorFilter(ColorFilter filter) {
        face.setColorFilter(filter);
        rim.setColorFilter(filter);
        bevel.setColorFilter(filter);
        invalidateSelf();
    }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
