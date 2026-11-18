package com.dualstack.lab;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.RippleDrawable;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** The settings surface is deliberately independent of the compact file-list styling. */
final class SettingsDesign {
    static int page() { return Ui.dark ? 0xff161c1c : 0xfff2f5f5; }
    static int card() { return Ui.dark ? 0xff232b2b : Color.WHITE; }
    static int tint() { return blend(card(), Ui.ACCENT, Ui.dark ? .15f : .09f); }
    static int line() { return blend(card(), Ui.MUTED, .14f); }
    static int blend(int base, int color, float amount) {
        return Color.rgb(Math.round(Color.red(base) * (1 - amount) + Color.red(color) * amount),
                Math.round(Color.green(base) * (1 - amount) + Color.green(color) * amount),
                Math.round(Color.blue(base) * (1 - amount) + Color.blue(color) * amount));
    }
    static RippleDrawable ripple(Context context, int color, int radius) {
        return new RippleDrawable(ColorStateList.valueOf(blend(color, Ui.ACCENT, .16f)),
                Ui.background(color, Ui.dp(context, radius)), Ui.background(Color.WHITE, Ui.dp(context, radius)));
    }
    static LinearLayout card(Context context) {
        LinearLayout view = Ui.column(context);
        view.setBackground(Ui.background(card(), Ui.dp(context, 20)));
        view.setClipToOutline(true);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = Ui.dp(context, 16);
        view.setLayoutParams(params);
        return view;
    }
    static TextView label(Context context, String text) {
        TextView label = Ui.text(context, text, 12, Ui.MUTED);
        label.setTypeface(null, Typeface.BOLD);
        label.setLetterSpacing(.04f);
        label.setPadding(Ui.dp(context, 6), Ui.dp(context, 8), Ui.dp(context, 6), Ui.dp(context, 10));
        if (android.os.Build.VERSION.SDK_INT >= 28) label.setAccessibilityHeading(true);
        return label;
    }
    static ImageView icon(Context context, int drawable) {
        ImageView icon = Ui.image(context, drawable, Ui.ACCENT);
        icon.setPadding(Ui.dp(context, 10), Ui.dp(context, 10), Ui.dp(context, 10), Ui.dp(context, 10));
        icon.setBackground(Ui.background(tint(), Ui.dp(context, 13)));
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return icon;
    }
    static ImageView chevron(Context context) {
        ImageView arrow = Ui.image(context, R.drawable.ic_chevron_down, Ui.MUTED);
        arrow.setRotation(-90);
        arrow.setAlpha(.65f);
        arrow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return arrow;
    }
    static void separator(LinearLayout card, int inset) {
        Context context = card.getContext();
        View line = new View(context);
        line.setBackgroundColor(line());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, Math.max(1, Ui.dp(context, 1)));
        params.leftMargin = Ui.dp(context, inset);
        params.rightMargin = Ui.dp(context, 16);
        card.addView(line, params);
    }
    static void enter(View view, int direction) {
        view.animate().cancel();
        view.setAlpha(1f);
        view.setTranslationX(0f);
        if (!Ui.motionEnabled()) return;
        view.setAlpha(.65f);
        view.setTranslationX(Ui.dp(view.getContext(), 10) * Integer.signum(direction));
        view.animate().alpha(1f).translationX(0f).setDuration(Ui.MOTION_PANEL).setInterpolator(Ui.EASING).start();
    }
    private SettingsDesign() { }
}
