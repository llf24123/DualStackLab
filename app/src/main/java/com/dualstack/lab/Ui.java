package com.dualstack.lab;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

final class Ui {
    static int INK = Color.rgb(30, 49, 51);
    static int TEXT = Color.rgb(28, 45, 46);
    static int MUTED = Color.rgb(82, 102, 97);
    static int ACCENT = Color.rgb(22, 125, 104);
    static int LINE = Color.rgb(215, 225, 222);
    static int TINT = Color.rgb(233, 246, 242);
    static int SURFACE = 0xfffcfdfe, PANEL = 0xfff0f4f3, WARNING = 0xfff5f1e4, ICON_BG = 0xff2a3436;
    static boolean dark;
    static PersonalWallpaper.Style personal;
    static boolean wallpaper() { return personal != null && !personal.image().isEmpty(); }
    static int paneFill() { return wallpaper() ? Color.TRANSPARENT : SURFACE; }
    static int interfaceInk(int original) { return personal != null && personal.ink() != 0 ? personal.ink() : original; }
    static void chromeText(TextView view, int original) {
        view.setTag(R.id.chrome_ink, original);
        view.setTextColor(interfaceInk(original));
    }
    static TextView chromeLabel(Context c, String s, int size, int original) {
        TextView label=text(c,s,size,original); chromeText(label,original); return label;
    }
    static TextView chromeSingle(Context c, String s, int size, int original) {
        TextView label=single(c,s,size,original); chromeText(label,original); return label;
    }
    static ThemeMaterial material = ThemeMaterial.CLASSIC;
    static IconStyle fileIcons = IconStyle.FOLLOW;
    static int accentIndex = -1;
    private static boolean animations = true;
    static final int GOLD = Color.rgb(193, 143, 42);
    /** Search-hit file-name colour; meets 4.5:1 on the surface, panel and selection tint of its theme. */
    static int HIT = 0xff2b7a42;

    static String themeMode(Context context) { return context.getSharedPreferences("appearance", 0).getString("mode", "system"); }
    static boolean isDark(Context context) {
        String mode = themeMode(context);
        return mode.equals("dark") || (mode.equals("system") &&
                (context.getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                        == android.content.res.Configuration.UI_MODE_NIGHT_YES);
    }
    static void configure(Context context) {
        dark = isDark(context);
        boolean hadWallpaper=wallpaper();
        personal = PersonalWallpaper.style(context,dark);
        if(hadWallpaper && !wallpaper())PersonalWallpaper.releaseCache();
        animations = FileManagerSettings.prefs(context).getBoolean("animations", true);
        material = ThemeMaterial.current(context);
        fileIcons = IconStyle.forMaterial(context, material);
        ThemeMaterial.Tones tones = material.tones(dark);
        INK = tones.ink();
        TEXT = tones.text();
        MUTED = tones.muted();
        int savedAccent = FileManagerSettings.prefs(context).getInt("accent", -1);
        accentIndex = ThemeAccent.at(savedAccent) == null ? -1 : savedAccent;
        ACCENT = material.accent(dark, accentIndex);
        LINE = tones.line();
        SURFACE = tones.surface();
        PANEL = tones.panel();
        TINT = blend(SURFACE, ACCENT, dark ? .22f : .12f);
        WARNING = dark ? blend(SURFACE, 0xffd4a948, .22f) : blend(SURFACE, 0xffe4b64c, .16f);
        ICON_BG = material == ThemeMaterial.CLASSIC ? Color.BLACK : dark ? 0xff0d1114 : 0xff2a3436;
        HIT = dark ? 0xff9be4ad : 0xff24743b;
    }
    static void chooseTheme(Activity activity) {
        ThemePicker.show(activity);
    }
    static int[] palette() { return new int[]{SURFACE, PANEL, TEXT, MUTED, ACCENT, LINE, TINT, WARNING, INK, HIT, ICON_BG}; }
    static void updateTheme(Activity activity, int[] old) {
        configure(activity);
        int[] now = palette();
        repaint(activity.getWindow().getDecorView(), old, now);
        activity.getWindow().setStatusBarColor(INK);
        activity.getWindow().setNavigationBarColor(SURFACE);
        activity.getWindow().getDecorView().setSystemUiVisibility(dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
    }
    private static int mapped(int color, int[] old, int[] now, boolean text) {
        for (int i = text ? 2 : 0; i < old.length; i++) if (old[i] == color) return now[i];
        return color;
    }
    private static void repaint(View view, int[] old, int[] now) {
        android.graphics.drawable.Drawable background = view.getBackground();
        if (!ThemeMaterial.repaint(view)) repaintDrawable(background, old, now);
        if (view instanceof TextView text) {
            if (view.getTag(R.id.chrome_ink) instanceof Integer original)
                chromeText(text, mapped(original,old,now,true));
            else text.setTextColor(mapped(text.getCurrentTextColor(), old, now, true));
            text.setHintTextColor(mapped(text.getCurrentHintTextColor(), old, now, true));
        }
        if (view instanceof ImageView image && image.getImageTintList() != null)
            image.setImageTintList(ColorStateList.valueOf(mapped(image.getImageTintList().getDefaultColor(), old, now, true)));
        if (view instanceof android.widget.CheckBox check) check.setButtonTintList(ColorStateList.valueOf(ACCENT));
        if (view instanceof android.view.ViewGroup group)
            for (int i = 0; i < group.getChildCount(); i++) repaint(group.getChildAt(i), old, now);
        view.invalidate();
    }
    private static void repaintDrawable(android.graphics.drawable.Drawable drawable, int[] old, int[] now) {
        if (drawable instanceof android.graphics.drawable.ColorDrawable color)
            color.setColor(mapped(color.getColor(), old, now, false));
        else if (drawable instanceof GradientDrawable gradient && gradient.getColor() != null)
            gradient.setColor(mapped(gradient.getColor().getDefaultColor(), old, now, false));
        else if (drawable instanceof android.graphics.drawable.LayerDrawable layers)
            for (int i = 0; i < layers.getNumberOfLayers(); i++) repaintDrawable(layers.getDrawable(i), old, now);
    }

    static int dp(Context c, int n) {
        return Math.round(c.getResources().getDisplayMetrics().density * n);
    }

    static int blend(int base, int color, float amount) {
        return android.graphics.Color.rgb(
                Math.round(Color.red(base) + (Color.red(color) - Color.red(base)) * amount),
                Math.round(Color.green(base) + (Color.green(color) - Color.green(base)) * amount),
                Math.round(Color.blue(base) + (Color.blue(color) - Color.blue(base)) * amount));
    }

    static int accentText(int background) {
        if (textContrast(ACCENT, background) >= 4.5) return ACCENT;
        int mutedAccent = blend(ACCENT, TEXT, .30f);
        return textContrast(mutedAccent, background) >= 4.5 ? mutedAccent : TEXT;
    }
    private static double textContrast(int foreground, int background) {
        double a = Color.luminance(foreground), b = Color.luminance(background);
        return (Math.max(a, b) + .05) / (Math.min(a, b) + .05);
    }
    static int rippleColor() { return (ACCENT & 0x00ffffff) | (dark ? 0x3a000000 : 0x24000000); }

    static LinearLayout column(Context c) {
        LinearLayout v = new LinearLayout(c);
        v.setOrientation(LinearLayout.VERTICAL);
        return v;
    }

    static LinearLayout row(Context c) {
        LinearLayout v = new LinearLayout(c);
        v.setOrientation(LinearLayout.HORIZONTAL);
        v.setGravity(Gravity.CENTER_VERTICAL);
        return v;
    }

    static TextView text(Context c, String s, int size, int color) {
        TextView v = new TextView(c);
        v.setText(s);
        v.setTextSize(size);
        v.setTextColor(color);
        v.setIncludeFontPadding(false);
        v.setGravity(Gravity.CENTER_VERTICAL);
        return v;
    }

    static TextView single(Context c, String s, int size, int color) {
        TextView v = text(c, s, size, color);
        v.setSingleLine(true);
        v.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        return v;
    }

    static EditText input(Context c, String hint) {
        EditText v = new EditText(c);
        v.setTextSize(14);
        v.setTextColor(TEXT);
        v.setHintTextColor(MUTED);
        v.setHint(hint);
        v.setSingleLine(true);
        v.setPadding(dp(c, 12), dp(c, 8), dp(c, 12), dp(c, 8));
        v.setMinHeight(dp(c, 48));
        return v;
    }

    static ImageView image(Context c, int drawable, int color) {
        ImageView v = new ImageView(c);
        v.setImageResource(drawable);
        v.setImageTintList(ColorStateList.valueOf(color));
        v.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        return v;
    }

    static ImageView icon(Context c, int drawable, String description, int color, Runnable action) {
        ImageView v = image(c, drawable, color);
        v.setPadding(dp(c, 12), dp(c, 12), dp(c, 12), dp(c, 12));
        v.setContentDescription(description);
        v.setTooltipText(description);
        v.setBackground(ripple(Color.TRANSPARENT));
        v.setFocusable(true);
        v.setOnClickListener(x -> action.run());
        v.setMinimumWidth(dp(c, 48));
        v.setMinimumHeight(dp(c, 48));
        return v;
    }

    static View command(Context c, int drawable, String title, Runnable action) {
        LinearLayout v = column(c);
        v.setGravity(Gravity.CENTER);
        ImageView icon = image(c, drawable, TEXT);
        v.addView(icon, new LinearLayout.LayoutParams(dp(c, 21), dp(c, 21)));
        TextView label = chromeSingle(c, title, 10, TEXT);
        label.setGravity(Gravity.CENTER);
        label.setLetterSpacing(.02f);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, dp(c, 18));
        p.topMargin = dp(c, 3);
        v.addView(label, p);
        v.setContentDescription(title);
        v.setTooltipText(title);
        v.setBackground(ripple(Color.TRANSPARENT));
        v.setOnClickListener(x -> action.run());
        v.setMinimumHeight(dp(c, 48));
        v.setMinimumWidth(dp(c, 48));
        v.setFocusable(true);
        return v;
    }

    static GradientDrawable background(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        return d;
    }

    static RippleDrawable ripple(int color) {
        return new RippleDrawable(ColorStateList.valueOf(rippleColor()),
                background(color, 0), background(Color.WHITE, 0));
    }

    static View line(Context c) {
        View v = new View(c);
        v.setBackgroundColor(LINE);
        v.setLayoutParams(new LinearLayout.LayoutParams(-1, Math.max(1, dp(c, 1))));
        return v;
    }

    static final int MOTION_FOCUS = 90;
    static final int MOTION_SHORT = 190;
    static final int MOTION_PANEL = 210;
    static final android.view.animation.Interpolator EASING = new android.view.animation.PathInterpolator(.2f, 0f, 0f, 1f);
    static boolean motionEnabled() { return animations && android.animation.ValueAnimator.areAnimatorsEnabled(); }
    /** Cross-fades a solid background; a colour already showing, or a view not on screen, switches at once. */
    static void fadePaneIndicator(View view, int to) {
        Object running = view.getTag(R.id.motion_color);
        if (running instanceof android.animation.ValueAnimator animator) animator.cancel();
        int from = view.getBackground() instanceof android.graphics.drawable.ColorDrawable color ? color.getColor() : to;
        if (from == to || !view.isShown() || !motionEnabled()) { view.setBackgroundColor(to); return; }
        android.animation.ValueAnimator animator = android.animation.ValueAnimator.ofArgb(from, to).setDuration(MOTION_FOCUS);
        animator.setInterpolator(EASING);
        android.graphics.drawable.ColorDrawable fill = (android.graphics.drawable.ColorDrawable) view.getBackground();
        animator.addUpdateListener(a -> fill.setColor((int) a.getAnimatedValue()));
        animator.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator a) { view.setTag(R.id.motion_color, null); }
        });
        view.setTag(R.id.motion_color, animator);
        animator.start();
    }
    /** Fades a view in from a dimmed but still visible state, so it never disappears from accessibility. */
    static void fadeIn(View view) {
        if (!motionEnabled()) { view.animate().cancel(); view.setAlpha(1f); return; }
        view.animate().cancel();
        view.setAlpha(.4f);
        view.animate().alpha(1f).setDuration(MOTION_SHORT).setInterpolator(EASING).start();
    }
    static void enterDirectory(View view, int direction) {
        view.animate().cancel();
        view.setTranslationX(0f);
        view.setAlpha(1f);
        if (direction == 0 || !view.isShown() || !motionEnabled()) return;
        view.setTranslationX(dp(view.getContext(), 8) * Integer.signum(direction));
        view.setAlpha(.82f);
        view.animate().translationX(0f).alpha(1f).setDuration(MOTION_SHORT).setInterpolator(EASING).start();
    }

    static void install(Activity a, LinearLayout root) {
        a.getWindow().setStatusBarColor(INK);
        a.getWindow().setNavigationBarColor(SURFACE);
        a.getWindow().getDecorView().setSystemUiVisibility(dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        root.setTag(R.id.wallpaper_host, Boolean.TRUE);
        ThemeMaterial.paint(root, ThemeMaterial.Surface.BODY);
        View statusGuard = new View(a);
        ThemeMaterial.paint(statusGuard, ThemeMaterial.Surface.HEADER);
        root.addView(statusGuard, 0, new LinearLayout.LayoutParams(-1, 0));
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top;
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                top = bars.top;
                v.setPadding(bars.left, 0, bars.right, bars.bottom);
            } else {
                top = insets.getSystemWindowInsetTop();
                v.setPadding(insets.getSystemWindowInsetLeft(), 0,
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            if (statusGuard.getLayoutParams().height != top) {
                statusGuard.getLayoutParams().height = top;
                statusGuard.requestLayout();
            }
            return insets;
        });
        a.setContentView(root);
        root.requestApplyInsets();
    }

    static LinearLayout toolbar(Activity a, String title, Runnable back) {
        LinearLayout bar = row(a);
        ThemeMaterial.paint(bar, ThemeMaterial.Surface.HEADER);
        bar.setElevation(dp(a, 2));
        bar.addView(icon(a, R.drawable.ic_back, "返回", Color.WHITE, back),
                new LinearLayout.LayoutParams(dp(a, 48), dp(a, 54)));
        TextView label = chromeSingle(a, title, 17, Color.WHITE);
        label.setTypeface(null, Typeface.BOLD);
        label.setLetterSpacing(.01f);
        bar.addView(label, new LinearLayout.LayoutParams(0, -1, 1));
        return bar;
    }

    private Ui() {}
}
