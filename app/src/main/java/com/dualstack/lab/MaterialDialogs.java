package com.dualstack.lab;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.LayerDrawable;
import android.view.View;
import android.view.Window;
import android.widget.EditText;

/** A single cohesive alert skin across all themes, including nested dialogs. */
final class MaterialDialogs {
    static AlertDialog.Builder builder(Context context) {
        return builder(context, false);
    }
    static AlertDialog.Builder fileAction(Context context) {
        return builder(context, true);
    }
    static AlertDialog.Builder transfer(Context context, String title) {
        AlertDialog.Builder builder = fileAction(context);
        Context c = builder.getContext();
        var heading = Ui.chromeLabel(c, title, 20, Ui.TEXT);
        heading.setTypeface(null, Typeface.BOLD);
        heading.setPadding(Ui.dp(c, 24), Ui.dp(c, 20), Ui.dp(c, 24), Ui.dp(c, 6));
        if (android.os.Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        return builder.setTitle(title).setCustomTitle(heading);
    }
    static void bind(Activity activity, AlertDialog dialog, Runnable closed) {
        androidx.lifecycle.LifecycleEventObserver observer = (owner, event) -> {
            if (event == androidx.lifecycle.Lifecycle.Event.ON_DESTROY) dialog.dismiss();
        };
        if (activity instanceof androidx.lifecycle.LifecycleOwner owner) owner.getLifecycle().addObserver(observer);
        dialog.setOnDismissListener(d -> {
            closed.run();
            if (activity instanceof androidx.lifecycle.LifecycleOwner owner) owner.getLifecycle().removeObserver(observer);
        });
    }
    static void sizeFileDialog(Activity activity, AlertDialog dialog, int maxWidthDp) {
        Window window = dialog.getWindow();
        if (window == null) return;
        var metrics = activity.getResources().getDisplayMetrics();
        android.graphics.Rect inset = new android.graphics.Rect();
        var background = window.getDecorView().getBackground();
        if (background != null) background.getPadding(inset);
        int width = Math.min(Math.round(metrics.widthPixels * .86f), Ui.dp(activity, maxWidthDp));
        window.setLayout(Math.min(metrics.widthPixels, width + inset.left + inset.right),
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
    }
    private static AlertDialog.Builder builder(Context context, boolean fileAction) {
        if (!fileAction && Ui.material == ThemeMaterial.CLASSIC) {
            AlertDialog.Builder builder = new AlertDialog.Builder(context);
            LabActivity.applyAccent(builder.getContext().getTheme());
            return builder;
        }
        int theme;
        if (Ui.material == ThemeMaterial.CLASSIC) theme = Ui.dark ? R.style.LabAlertNight : R.style.LabAlertDay;
        else if (fileAction && Ui.material == ThemeMaterial.FROST) theme = Ui.dark ? R.style.TransferGlassNight : R.style.TransferGlassDay;
        else theme = Ui.material.alertTheme(Ui.dark);
        AlertDialog.Builder builder = new AlertDialog.Builder(context, theme) {
            @Override public AlertDialog.Builder setView(View view) {
                if (!(view instanceof EditText input)) return super.setView(view);
                SettingsDesign.styleField(input);
                return super.setView(SettingsDesign.framedField(input));
            }
            @Override public AlertDialog create() {
                AlertDialog alert = super.create();
                Window window = alert.getWindow();
                if (window == null) return alert;
                Context c = getContext();
                int radius = Ui.material.dialogRadius();
                int inset = Ui.dp(c, 12);
                int base = Ui.dark ? Ui.PANEL : Ui.SURFACE;
                GradientDrawable card = Ui.material.card(c, base, radius);
                if (fileAction && Ui.wallpaper()) {
                    // Use the cached wallpaper and its configured haze beneath a legible material tint.
                    var wallpaper = PersonalWallpaper.wrap(c, Ui.background(base, Ui.dp(c, radius)));
                    card.setAlpha(148);
                    window.setBackgroundDrawable(new LayerDrawable(new android.graphics.drawable.Drawable[]{wallpaper, card}));
                    window.getDecorView().setClipToOutline(true);
                } else if (fileAction && Ui.material == ThemeMaterial.FROST) {
                    GlassWindow.installDialogBackground(window, card);
                } else {
                    window.setBackgroundDrawable(new InsetDrawable(card, inset, Ui.dp(c, 6), inset, Ui.dp(c, 6)));
                }
                window.setElevation(Ui.dp(c, 12));
                window.setDimAmount(Ui.dark ? .52f : .30f);
                View decor = window.getDecorView();
                decor.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                    @Override public void onViewAttachedToWindow(View v) {
                        ColorStateList primaryText = new ColorStateList(
                                new int[][]{new int[]{-android.R.attr.state_enabled}, new int[0]},
                                new int[]{Ui.blend(base, Ui.MUTED, .65f), Ui.accentText(base)});
                        ColorStateList secondaryText = new ColorStateList(
                                new int[][]{new int[]{-android.R.attr.state_enabled}, new int[0]},
                                new int[]{Ui.blend(base, Ui.MUTED, .55f), Ui.MUTED});
                        var positive = alert.getButton(AlertDialog.BUTTON_POSITIVE);
                        if (positive != null) {
                            positive.setTextColor(primaryText);
                            positive.setTypeface(null, Typeface.BOLD);
                            positive.setAllCaps(false);
                        }
                        var negative = alert.getButton(AlertDialog.BUTTON_NEGATIVE);
                        if (negative != null) {
                            negative.setTextColor(secondaryText);
                            negative.setAllCaps(false);
                        }
                        var neutral = alert.getButton(AlertDialog.BUTTON_NEUTRAL);
                        if (neutral != null) {
                            neutral.setTextColor(primaryText);
                            neutral.setAllCaps(false);
                        }
                        if (alert.getListView() != null) alert.getListView().setCacheColorHint(Color.TRANSPARENT);
                        v.removeOnAttachStateChangeListener(this);
                    }
                    @Override public void onViewDetachedFromWindow(View v) { }
                });
                return alert;
            }
        };
        LabActivity.applyAccent(builder.getContext().getTheme());
        return builder;
    }
    private MaterialDialogs() { }
}
