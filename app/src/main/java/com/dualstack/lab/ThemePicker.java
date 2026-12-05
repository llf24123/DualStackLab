package com.dualstack.lab;

import android.app.*;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.*;
import java.util.EnumMap;

/** Theme studio dialog staging mode, curated material themes, and per-theme icon styles; only Apply writes preferences. */
public final class ThemePicker extends DialogFragment {
    private static final String TAG = "appearance-picker";
    private static final String[] MODES = {"light", "dark", "system"};
    private static final String[] LABELS = {"浅色", "深色", "跟随系统"};
    private ThemeMaterial selected;
    private String mode;
    private final TextView[] buttons = new TextView[MODES.length];
    private final ThemeMaterial[] styles = ThemeMaterial.values();
    private final LinearLayout[] options = new LinearLayout[styles.length];
    private final Sample[] samples = new Sample[styles.length];
    private final SwatchStrip[] swatches = new SwatchStrip[styles.length];
    private final ImageView[] ticks = new ImageView[styles.length];
    private final EnumMap<ThemeMaterial, IconStyle> icons = new EnumMap<>(ThemeMaterial.class);
    private final IconStyle[] choices = IconStyle.values();
    private final TextView[] iconButtons = new TextView[choices.length];
    private ScrollView scroll;
    private TextView iconHeading, iconNote;
    private LinearLayout iconOptions, iconPreview;
    private ImageView previewFolder, previewFile, previewPkg;

    static String modeLabel(String mode) {
        return "dark".equals(mode) ? LABELS[1] : "light".equals(mode) ? LABELS[0] : LABELS[2];
    }
    static void show(Activity a) { show(a, false); }
    static void showIcons(Activity a) { show(a, true); }
    private static void show(Activity a, boolean focusIcons) {
        FragmentManager fm = a.getFragmentManager();
        if (!a.isFinishing() && !fm.isStateSaved() && fm.findFragmentByTag(TAG) == null) {
            ThemePicker picker = new ThemePicker();
            Bundle args = new Bundle();
            args.putBoolean("focus-icons", focusIcons);
            picker.setArguments(args);
            picker.show(fm, TAG);
        }
    }

    @Override public Dialog onCreateDialog(Bundle state) {
        Activity a = getActivity();
        mode = state == null ? Ui.themeMode(a) : state.getString("mode", Ui.themeMode(a));
        selected = state == null ? null : ThemeMaterial.fromId(state.getString("material"));
        if (selected == null) selected = ThemeMaterial.current(a);
        for (ThemeMaterial m : styles) {
            IconStyle staged = state == null ? null : IconStyle.fromId(state.getString(m.id + "-icons"));
            icons.put(m, m == ThemeMaterial.CLASSIC ? IconStyle.FOLLOW : staged == null ? IconStyle.forMaterial(a, m) : staged);
        }

        LinearLayout body = Ui.column(a);
        body.setPadding(dp(16), dp(2), dp(16), dp(10));

        // 1. Segmented Light / Dark / System mode pill bar
        body.addView(heading("明暗模式"));
        LinearLayout modes = Ui.row(a);
        modes.setPadding(dp(4), dp(4), dp(4), dp(4));
        GradientDrawable modeRail = Ui.background(Ui.PANEL, dp(12));
        modeRail.setStroke(dp(1), Ui.LINE);
        modes.setBackground(modeRail);
        body.addView(modes);
        for (int i = 0; i < MODES.length; i++) {
            String id = MODES[i];
            TextView b = Ui.text(a, LABELS[i], 13, Ui.TEXT);
            buttons[i] = b;
            b.setGravity(Gravity.CENTER);
            b.setMinHeight(dp(48));
            b.setPadding(dp(4), dp(4), dp(4), dp(4));
            choice(b);
            b.setOnClickListener(v -> { mode = id; refresh(); });
            modes.addView(b, new LinearLayout.LayoutParams(0, -2, 1));
        }

        // 2. Curated Theme Gallery Grid (10 themes)
        body.addView(heading("精选主题 (" + styles.length + " 套)"));
        Configuration cfg = getResources().getConfiguration();
        boolean wideStrip = cfg.screenHeightDp < 500 && cfg.screenWidthDp >= 760 && cfg.fontScale <= 1.15f;
        int columns = wideStrip ? 4 : cfg.screenWidthDp < 330 || cfg.fontScale >= 1.5f ? 1 : 2;
        LinearLayout pair = null;
        for (int i = 0; i < styles.length; i++) {
            ThemeMaterial style = styles[i];
            if (i % columns == 0) {
                pair = Ui.row(a);
                pair.setGravity(Gravity.TOP);
                body.addView(pair);
            }
            LinearLayout item = Ui.column(a);
            options[i] = item;
            item.setPadding(dp(8), dp(8), dp(8), dp(8));
            choice(item);
            item.setContentDescription("主题：" + style.title + "，" + style.subtitle);

            Sample sample = new Sample(a, style);
            samples[i] = sample;
            item.addView(sample, new LinearLayout.LayoutParams(-1, dp(wideStrip ? 46 : 68)));

            LinearLayout caption = Ui.row(a);
            caption.setGravity(Gravity.CENTER_VERTICAL);
            caption.setPadding(dp(2), dp(7), dp(2), 0);

            LinearLayout meta = Ui.column(a);
            TextView name = Ui.single(a, style.title, 13, Ui.TEXT);
            name.setTypeface(null, Typeface.BOLD);
            meta.addView(name);
            TextView sub = Ui.single(a, style.subtitle, 10, Ui.MUTED);
            sub.setPadding(0, dp(2), 0, 0);
            meta.addView(sub);
            caption.addView(meta, new LinearLayout.LayoutParams(0, -2, 1));

            SwatchStrip strip = new SwatchStrip(a, style);
            swatches[i] = strip;
            LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(dp(34), dp(12));
            sp.setMarginEnd(dp(5));
            caption.addView(strip, sp);

            ImageView tick = Ui.image(a, R.drawable.ic_check, Color.WHITE);
            tick.setPadding(dp(3), dp(3), dp(3), dp(3));
            ticks[i] = tick;
            caption.addView(tick, new LinearLayout.LayoutParams(dp(18), dp(18)));

            caption.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            item.addView(caption);
            item.setOnClickListener(v -> { selected = style; refresh(); });

            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, -2, 1);
            p.bottomMargin = dp(10);
            if (i % columns != 0) p.setMarginStart(dp(wideStrip ? 6 : 10));
            pair.addView(item, p);
        }
        // Pad last row if odd count in multi-column layout
        if (pair != null && styles.length % columns != 0) {
            int padCount = columns - (styles.length % columns);
            for (int k = 0; k < padCount; k++) {
                View spacer = new View(a);
                LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, 0, 1);
                p.setMarginStart(dp(wideStrip ? 6 : 10));
                pair.addView(spacer, p);
            }
        }

        // 3. File Icon Style Studio
        iconHeading = heading("文件图标样式");
        body.addView(iconHeading);
        LinearLayout sampleRow = Ui.row(a);
        sampleRow.setGravity(Gravity.CENTER_VERTICAL);
        iconPreview = Ui.row(a);
        iconPreview.setGravity(Gravity.CENTER);
        iconPreview.setPadding(dp(8), dp(6), dp(8), dp(6));
        previewFolder = previewIcon(a);
        previewFile = previewIcon(a);
        previewPkg = previewIcon(a);
        iconPreview.addView(previewFolder, new LinearLayout.LayoutParams(dp(30), dp(30)));
        LinearLayout.LayoutParams p2 = new LinearLayout.LayoutParams(dp(30), dp(30));
        p2.setMarginStart(dp(7));
        iconPreview.addView(previewFile, p2);
        LinearLayout.LayoutParams p3 = new LinearLayout.LayoutParams(dp(30), dp(30));
        p3.setMarginStart(dp(7));
        iconPreview.addView(previewPkg, p3);
        iconPreview.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        sampleRow.addView(iconPreview);

        iconNote = Ui.text(a, "", 12, Ui.MUTED);
        iconNote.setPadding(dp(10), 0, 0, 0);
        sampleRow.addView(iconNote, new LinearLayout.LayoutParams(0, -2, 1));
        body.addView(sampleRow);

        iconOptions = Ui.column(a);
        iconOptions.setPadding(0, dp(8), 0, 0);
        body.addView(iconOptions);
        int iconColumns = cfg.screenWidthDp < 380 || cfg.fontScale >= 1.25f ? 2 : 4;
        if (cfg.fontScale >= 1.8f && cfg.screenWidthDp < 360) iconColumns = 1;
        LinearLayout row = null;
        for (int i = 0; i < choices.length; i++) {
            if (i % iconColumns == 0) {
                row = Ui.row(a);
                row.setGravity(Gravity.TOP);
                iconOptions.addView(row);
            }
            IconStyle choice = choices[i];
            TextView b = Ui.text(a, choice.title, 13, Ui.TEXT);
            iconButtons[i] = b;
            b.setMinHeight(dp(48));
            b.setPadding(dp(4), dp(5), dp(4), dp(5));
            b.setGravity(Gravity.CENTER);
            b.setContentDescription("图标样式：" + choice.title);
            choice(b);
            b.setOnClickListener(v -> { if (selected != ThemeMaterial.CLASSIC) { icons.put(selected, choice); refresh(); } });
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, -2, 1);
            p.bottomMargin = dp(6);
            if (i % iconColumns != 0) p.setMarginStart(dp(6));
            row.addView(b, p);
        }

        scroll = new ScrollView(a);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(body);
        refresh();

        boolean focusIcons = getArguments() != null && getArguments().getBoolean("focus-icons");
        int lastY = state == null ? -1 : state.getInt("scroll", -1);
        if (lastY >= 0 || focusIcons) {
            scroll.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                @Override public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                    v.removeOnLayoutChangeListener(this);
                    scroll.scrollTo(0, lastY >= 0 ? lastY : iconHeading.getTop());
                }
            });
        }

        return MaterialDialogs.builder(a).setTitle("主题外观").setView(scroll)
                .setNegativeButton("取消", null).setPositiveButton("应用", (d, w) -> {
                    boolean changed = !mode.equals(Ui.themeMode(a)) || selected != ThemeMaterial.current(a);
                    SharedPreferences.Editor edit = a.getSharedPreferences("appearance", 0).edit();
                    for (ThemeMaterial m : styles) {
                        if (m != ThemeMaterial.CLASSIC && icons.get(m) != IconStyle.forMaterial(a, m)) {
                            IconStyle.write(edit, m, icons.get(m));
                            changed = true;
                        }
                    }
                    if (!changed) return;
                    edit.putString("mode", mode).putString("material", selected.id).apply();
                    if (a instanceof LabActivity lab) lab.applyAppearance(); else a.recreate();
                }).create();
    }

    @Override public void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("mode", mode);
        if (selected != null) out.putString("material", selected.id);
        if (scroll != null) out.putInt("scroll", scroll.getScrollY());
        icons.forEach((m, v) -> out.putString(m.id + "-icons", v.id));
    }

    private ImageView previewIcon(Context a) {
        ImageView v = new ImageView(a);
        v.setScaleType(ImageView.ScaleType.FIT_CENTER);
        return v;
    }
    private int dp(int n) { return Ui.dp(getActivity(), n); }

    private TextView heading(String title) {
        TextView v = Ui.text(getActivity(), title, 12, Ui.accentText(SettingsDesign.card()));
        v.setTypeface(null, Typeface.BOLD);
        v.setLetterSpacing(.03f);
        GradientDrawable mark = Ui.background(Ui.ACCENT, dp(2));
        mark.setBounds(0, 0, dp(3), dp(12));
        v.setCompoundDrawablesRelative(mark, null, null, null);
        v.setCompoundDrawablePadding(dp(7));
        v.setPadding(dp(2), dp(14), 0, dp(8));
        if (android.os.Build.VERSION.SDK_INT >= 28) v.setAccessibilityHeading(true);
        return v;
    }

    private void choice(View v) {
        v.setFocusable(true);
        v.setForeground(SettingsDesign.ripple(getActivity(), Color.TRANSPARENT, 12));
        v.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(RadioButton.class.getName());
                info.setCheckable(true);
                info.setChecked(host.isSelected());
            }
        });
    }

    private void refresh() {
        boolean night = "dark".equals(mode) || ("system".equals(mode) &&
                (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES);

        for (int i = 0; i < buttons.length; i++) {
            boolean checked = MODES[i].equals(mode);
            TextView b = buttons[i];
            b.setSelected(checked);
            GradientDrawable pill = Ui.background(checked ? Ui.SURFACE : Color.TRANSPARENT, dp(9));
            if (checked) pill.setStroke(dp(1), Ui.blend(Ui.LINE, Ui.ACCENT, .35f));
            b.setBackground(pill);
            b.setElevation(checked ? dp(2) : 0);
            b.setTextColor(checked ? Ui.accentText(Ui.SURFACE) : Ui.MUTED);
            b.setTypeface(null, checked ? Typeface.BOLD : Typeface.NORMAL);
        }

        for (int i = 0; i < styles.length; i++) {
            ThemeMaterial m = styles[i];
            boolean checked = selected == m;
            LinearLayout v = options[i];
            v.setSelected(checked);
            int accent = m.accent(night, Ui.accentIndex);
            GradientDrawable frame = Ui.background(checked ? Ui.blend(Ui.PANEL, accent, Ui.dark ? .20f : .10f) : Ui.PANEL, dp(13));
            frame.setStroke(dp(checked ? 2 : 1), checked ? accent : Ui.LINE);
            v.setBackground(frame);
            v.setElevation(checked ? dp(3) : 0);

            ImageView tick = ticks[i];
            tick.setVisibility(checked ? View.VISIBLE : View.INVISIBLE);
            if (checked) {
                tick.setBackground(Ui.background(accent, dp(9)));
                tick.setImageTintList(android.content.res.ColorStateList.valueOf(night ? 0xff101418 : Color.WHITE));
            }
            swatches[i].update(night);
            samples[i].preview(night, icons.get(m));
        }

        boolean fixed = selected == ThemeMaterial.CLASSIC;
        IconStyle style = icons.get(selected);
        iconOptions.setVisibility(fixed ? View.GONE : View.VISIBLE);
        iconNote.setText(fixed ? "经典极简 · 固定原版图标" : selected.title + " · " + style.title);
        ThemeMaterial.Tones selTones = selected.tones(night);
        GradientDrawable previewBg = Ui.background(selTones.surface(), dp(10));
        previewBg.setStroke(dp(1), selTones.line());
        iconPreview.setBackground(previewBg);
        FileIconTheme.previewKind(getActivity(), previewFolder, selected, night, style, FileIconTheme.Kind.FOLDER);
        FileIconTheme.previewKind(getActivity(), previewFile, selected, night, style, FileIconTheme.Kind.FILE);
        FileIconTheme.previewKind(getActivity(), previewPkg, selected, night, style, FileIconTheme.Kind.PACKAGE);

        for (int i = 0; i < choices.length; i++) {
            boolean checked = choices[i] == style;
            TextView b = iconButtons[i];
            b.setSelected(checked);
            b.setTextColor(checked ? Ui.accentText(Ui.TINT) : Ui.TEXT);
            b.setTypeface(null, checked ? Typeface.BOLD : Typeface.NORMAL);
            GradientDrawable base = Ui.background(checked ? Ui.TINT : Ui.PANEL, dp(10));
            base.setStroke(dp(1), checked ? Ui.ACCENT : Ui.LINE);
            b.setBackground(base);
        }
    }

    /** 3-dot miniature colour palette strip (header ink, accent, panel). */
    private static final class SwatchStrip extends View {
        private final ThemeMaterial style;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean night;

        SwatchStrip(Context c, ThemeMaterial style) {
            super(c);
            this.style = style;
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(Math.max(1f, Ui.dp(c, 1) * .7f));
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void update(boolean dark) {
            night = dark;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            ThemeMaterial.Tones t = style.tones(night);
            int[] dots = {t.ink(), style.accent(night, Ui.accentIndex), t.end()};
            float r = Math.min(getHeight() * .42f, getWidth() / 7f);
            float cy = getHeight() * .5f;
            float startX = r + 1f;
            float step = r * 1.55f;
            ring.setColor(night ? 0x44ffffff : 0x26000000);
            for (int i = 0; i < dots.length; i++) {
                float cx = startX + i * step;
                paint.setColor(dots[i]);
                c.drawCircle(cx, cy, r, paint);
                c.drawCircle(cx, cy, r, ring);
            }
        }
    }

    /** High-craft miniature browser preview drawn from the theme's real gradients, active pane indicator, and icons. */
    private static final class Sample extends View {
        final ThemeMaterial style;
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private ThemeMaterial.Tones tones;
        private GradientDrawable header, bodyFill;
        private boolean night;
        private IconStyle iconStyle;
        private int accentColor;
        private final ImageView folder;

        Sample(Context c, ThemeMaterial style) {
            super(c);
            this.style = style;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            folder = new ImageView(c);
            folder.setScaleType(ImageView.ScaleType.FIT_CENTER);
        }

        void preview(boolean dark, IconStyle selectedIcons) {
            int nextAccent = style.accent(dark, Ui.accentIndex);
            if (tones != null && night == dark && iconStyle == selectedIcons && accentColor == nextAccent) return;
            iconStyle = selectedIcons;
            accentColor = nextAccent;
            FileIconTheme.preview(getContext(), folder, style, dark, selectedIcons, true);
            int side = Ui.dp(getContext(), 28), spec = MeasureSpec.makeMeasureSpec(side, MeasureSpec.EXACTLY);
            folder.measure(spec, spec);
            folder.layout(0, 0, side, side);
            night = dark;
            tones = style.tones(dark);
            header = style.fill(ThemeMaterial.Surface.HEADER, dark);
            bodyFill = style.fill(ThemeMaterial.Surface.BODY, dark);
            GradientDrawable clip = Ui.background(tones.surface(), Ui.dp(getContext(), 8));
            clip.setStroke(Math.max(1, Ui.dp(getContext(), 1)), tones.line());
            setBackground(clip);
            setClipToOutline(true);
            invalidate();
        }

        private void rect(Canvas c, float x, float y, float w, float h, float r, int color) {
            paint.setColor(color);
            c.drawRoundRect(x, y, x + w, y + h, r, r, paint);
        }

        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            if (tones == null) return;
            int w = getWidth(), h = getHeight();
            boolean glass = style == ThemeMaterial.FROST;
            bodyFill.setBounds(0, 0, w, h);
            bodyFill.draw(c);
            if (!glass) {
                header.setBounds(0, 0, w, Math.round(h * .29f));
                header.draw(c);
            }
            int s = c.save();
            c.scale(w / 150f, h / 68f);

            if (glass) {
                int face = night ? 0xd0323a44 : 0xe4ffffff;
                int rim = night ? 0x55b8d0e0 : 0x99ffffff;
                paint.setColor(face);
                c.drawCircle(11, 10, 6.2f, paint);
                c.drawRoundRect(22, 3.5f, 128, 16.5f, 6.5f, 6.5f, paint);
                c.drawCircle(139, 10, 6.2f, paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(.8f);
                paint.setColor(rim);
                c.drawRoundRect(22, 3.5f, 128, 16.5f, 6.5f, 6.5f, paint);
                paint.setStyle(Paint.Style.FILL);
                rect(c, 30, 7.5f, 38, 2.2f, 1f, tones.text());
                rect(c, 30, 11.5f, 22, 1.4f, .7f, tones.muted());
                // Active left-pane indicator
                rect(c, 4, 19.5f, 69, 1.6f, .8f, accentColor);
                rect(c, 77, 19.5f, 69, 1.2f, .6f, tones.line());
                // Floating dock
                paint.setColor(face);
                c.drawRoundRect(12, 55, 138, 65, 5f, 5f, paint);
                for (int i = 0; i < 5; i++) rect(c, 26 + i * 23, 58.3f, 4.5f, 3.4f, 1.4f, i == 2 ? accentColor : tones.muted());
            } else {
                // Header title + subtitle + action dot
                rect(c, 8, 6.5f, 34, 2.6f, 1.2f, 0xfff5f8fa);
                rect(c, 8, 11.5f, 20, 1.6f, .8f, 0xbbdce6eb);
                rect(c, 132, 7.5f, 10, 4.5f, 2.2f, 0x44ffffff);
                // Active left-pane indicator line
                rect(c, 0, 19.5f, 75, 1.8f, .9f, accentColor);
                // Footer bar
                rect(c, 0, 58, 150, 10, 0f, tones.panel());
                rect(c, 0, 57.5f, 150, .8f, 0f, tones.line());
                for (int i = 0; i < 5; i++) rect(c, 15 + i * 28, 61.5f, 6, 3f, 1.4f, i == 0 ? accentColor : tones.muted());
            }

            // Dual-pane divider
            rect(c, 74.5f, 21, 1f, glass ? 32 : 36, .5f, tones.line());

            // Highlighted first row on left pane
            int selTint = Ui.blend(tones.surface(), accentColor, night ? .22f : .11f);
            rect(c, 3, 22.5f, 69, 10.5f, 2.4f, selTint);

            // Dual-pane file entries
            for (int side = 0; side < 2; side++) {
                for (int row = 0; row < 3; row++) {
                    float x = side * 75 + 6, y = 24 + row * 11;
                    int save = c.save();
                    c.translate(x, y);
                    c.scale(8.5f / folder.getWidth(), 8.5f / folder.getHeight());
                    folder.draw(c);
                    c.restoreToCount(save);
                    rect(c, x + 11, y + 1.2f, row == 1 ? 26 : 38, 2.2f, 1f,
                            (side == 0 && row == 0) ? accentColor : tones.text());
                    rect(c, x + 11, y + 5.2f, 18, 1.4f, .7f, tones.muted());
                }
            }
            c.restoreToCount(s);
        }
    }
}
