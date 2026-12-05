package com.dualstack.lab;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.View;

/** Application chrome and curated material themes. File icons and selection colours remain orthogonal. */
enum ThemeMaterial {
    CLASSIC("classic", "经典极简", "纯粹双栏",
            new Tones(0xff1e3133, 0xff223638, 0xff263c3e, 0xfffcfdfe, 0xfff0f4f3, 0xff1c2d2e, 0xff526661, 0xffd7e1de),
            new Tones(0xff172324, 0xff192728, 0xff1d2d2f, 0xff131a1b, 0xff1d2829, 0xffe5efed, 0xffa8bdb9, 0xff314141),
            0xff167d68, 0xff6cd4bc, Color.BLACK, 0xff167d68, 14, 16, IconStyle.TILE, IconStyle.TILE),

    TIDE("tide", "潮汐深海", "青蓝流波",
            new Tones(0xff0b5963, 0xff1f557a, 0xff463f78, 0xfff6fbfc, 0xffe8f1f5, 0xff132a36, 0xff466270, 0xffcde0e8),
            new Tones(0xff0e3f47, 0xff1a3650, 0xff372f5e, 0xff0d1821, 0xff172632, 0xffe4f1f6, 0xff96b4c4, 0xff2c404e),
            0xff0f7488, 0xff62d6e2, 0xff186b86, 0xff1a5f7a, 14, 16, IconStyle.DUOTONE, IconStyle.DUOTONE),

    FROST("frost", "冰川雾镜", "液态毛玻璃",
            new Tones(0xff2c4458, 0xff4a6378, 0xff374d64, 0xfff6f8fb, 0xffe9eff4, 0xff17222d, 0xff4f6070, 0xffcfd8e0),
            new Tones(0xff212e3d, 0xff394c5e, 0xff253549, 0xff0a0d12, 0xff1b2028, 0xfff0f4f8, 0xffa8b5c4, 0xff333b46),
            0xff1e67c8, 0xff7db4ff, 0xff344252, 0xff495a6d, 20, 24, IconStyle.OUTLINE, IconStyle.TILE),

    AURORA("aurora", "极光流光", "幻彩星穹",
            new Tones(0xff145c6c, 0xff3c4899, 0xff6d398e, 0xfff5f8fc, 0xffe9eef8, 0xff182038, 0xff515e80, 0xffd2dced),
            new Tones(0xff0f3f4c, 0xff282f6e, 0xff4d276b, 0xff0c1020, 0xff171e36, 0xffebf0ff, 0xff9eaacc, 0xff2e3758),
            0xff5b4ee6, 0xff6be7d8, 0xff4c4fd6, 0xff2c8c9e, 18, 20, IconStyle.DUOTONE, IconStyle.DUOTONE),

    OBSIDIAN("obsidian", "曜石鎏金", "黑金质感",
            new Tones(0xff23211e, 0xff353028, 0xff473d2c, 0xfffaf9f7, 0xfff0ede6, 0xff1c1a17, 0xff615b52, 0xffdfd8cc),
            new Tones(0xff16171c, 0xff22201c, 0xff332b1e, 0xff0d0e11, 0xff191b20, 0xfff3efe6, 0xffa8a195, 0xff34322d),
            0xff9a7028, 0xffe5c07b, 0xff7a5a24, 0xff8c6d32, 12, 14, IconStyle.TILE, IconStyle.DUOTONE),

    PAPER("paper", "宣纸墨韵", "温润书卷",
            new Tones(0xff473b31, 0xff534538, 0xff5e4e3c, 0xfffbf5e8, 0xfff0e6d4, 0xff2f2720, 0xff6a5c4d, 0xffded2be),
            new Tones(0xff2c2721, 0xff362e25, 0xff403529, 0xff1b1814, 0xff2a251f, 0xfff3eadc, 0xffbfb09b, 0xff473e32),
            0xff8a5a2b, 0xffe2bc84, 0xff7b5329, 0xff895e32, 8, 10, IconStyle.DUOTONE, IconStyle.DUOTONE),

    FOREST("forest", "森屿翡翠", "静谧松林",
            new Tones(0xff144b36, 0xff1f6147, 0xff2d6d58, 0xfff4faf6, 0xffe6f2eb, 0xff142b20, 0xff466456, 0xffcae0d4),
            new Tones(0xff113728, 0xff194735, 0xff225242, 0xff0e1813, 0xff182720, 0xffe4f3ea, 0xff95b7a5, 0xff2c4237),
            0xff1b7a54, 0xff6cd9a4, 0xff1f704e, 0xff2c7c5a, 16, 18, IconStyle.DUOTONE, IconStyle.DUOTONE),

    SAKURA("sakura", "晚樱霞光", "绯云柔光",
            new Tones(0xff7d3454, 0xff9c4a6d, 0xffa44869, 0xfffdf7f9, 0xfff5e8ee, 0xff311c26, 0xff755665, 0xffe8d2dc),
            new Tones(0xff4a2135, 0xff5e2c45, 0xff6d3751, 0xff1a1218, 0xff291d26, 0xfff9ebf1, 0xffc5a3b3, 0xff493442),
            0xffb84572, 0xfff29bb8, 0xffa8466e, 0xffb25b7e, 18, 20, IconStyle.DUOTONE, IconStyle.DUOTONE),

    NORD("nord", "北欧霜蓝", "极地极客",
            new Tones(0xff2e3440, 0xff3b4a62, 0xff4c6688, 0xfff4f7fb, 0xffe7eef6, 0xff222a38, 0xff55637a, 0xffcdd8e6),
            new Tones(0xff242933, 0xff2e3848, 0xff3b4d63, 0xff1d222d, 0xff283040, 0xffeceff4, 0xffa5b3c9, 0xff3c475c),
            0xff3b6ea5, 0xff88c0d0, 0xff3c6799, 0xff5e81ac, 14, 16, IconStyle.OUTLINE, IconStyle.DUOTONE),

    SUNSET("sunset", "琥珀暮色", "落日暖铜",
            new Tones(0xff7c3329, 0xffa64b2e, 0xffab4b28, 0xfffdf7f3, 0xfff5e9e1, 0xff311f19, 0xff76584d, 0xffe8d4c8),
            new Tones(0xff4a211c, 0xff632f21, 0xff783f26, 0xff1b1312, 0xff2b1e1c, 0xfff9ece6, 0xffc9aba0, 0xff4b3632),
            0xffc25632, 0xfff2996e, 0xffb35230, 0xffbf683e, 16, 18, IconStyle.DUOTONE, IconStyle.DUOTONE);

    record Tones(int ink, int middle, int end, int surface, int panel, int text, int muted, int line) { }
    enum Surface { HEADER, FOOTER, PAGE, BODY }
    private record Binding(Surface role, android.graphics.drawable.Drawable drawable) { }

    final String id, title, subtitle;
    private final Tones day, night;
    private final int dayAccent, nightAccent;
    private final int folderTint, iconBias;
    private final int cardCorner, dialogCorner;
    private final IconStyle dayIconStyle, nightIconStyle;

    ThemeMaterial(String id, String title, String subtitle, Tones day, Tones night,
                  int dayAccent, int nightAccent, int folderTint, int iconBias,
                  int cardCorner, int dialogCorner, IconStyle dayIconStyle, IconStyle nightIconStyle) {
        this.id = id;
        this.title = title;
        this.subtitle = subtitle;
        this.day = day;
        this.night = night;
        this.dayAccent = dayAccent;
        this.nightAccent = nightAccent;
        this.folderTint = folderTint;
        this.iconBias = iconBias;
        this.cardCorner = cardCorner;
        this.dialogCorner = dialogCorner;
        this.dayIconStyle = dayIconStyle;
        this.nightIconStyle = nightIconStyle;
    }

    Tones tones(boolean dark) { return dark ? night : day; }
    int folderTint() { return folderTint; }
    int iconBias() { return iconBias; }
    int cardRadius(int fallback) { return this == CLASSIC ? fallback : Math.min(cardCorner, fallback); }
    int dialogRadius() { return dialogCorner; }
    IconStyle defaultIcons(boolean dark) { return dark ? nightIconStyle : dayIconStyle; }
    boolean hasColoredHeader() { return this != CLASSIC && this != FROST; }

    int accent(boolean dark, int index) {
        ThemeAccent preset = ThemeAccent.at(index);
        return preset == null ? (dark ? nightAccent : dayAccent) : preset.color(dark);
    }

    int activityTheme(boolean dark) {
        return switch (this) {
            case CLASSIC -> dark ? R.style.Theme_DualStack_Dark : R.style.Theme_DualStack;
            case TIDE -> dark ? R.style.LabTideNight : R.style.LabTideDay;
            case FROST -> dark ? R.style.LabFrostNight : R.style.LabFrostDay;
            case AURORA -> dark ? R.style.LabAuroraNight : R.style.LabAuroraDay;
            case OBSIDIAN -> dark ? R.style.LabObsidianNight : R.style.LabObsidianDay;
            case PAPER -> dark ? R.style.LabPaperNight : R.style.LabPaperDay;
            case FOREST -> dark ? R.style.LabForestNight : R.style.LabForestDay;
            case SAKURA -> dark ? R.style.LabSakuraNight : R.style.LabSakuraDay;
            case NORD -> dark ? R.style.LabNordNight : R.style.LabNordDay;
            case SUNSET -> dark ? R.style.LabSunsetNight : R.style.LabSunsetDay;
        };
    }

    int alertTheme(boolean dark) {
        return switch (this) {
            case TIDE -> dark ? R.style.AlertTideNight : R.style.AlertTideDay;
            case FROST -> dark ? R.style.AlertFrostNight : R.style.AlertFrostDay;
            case AURORA -> dark ? R.style.AlertAuroraNight : R.style.AlertAuroraDay;
            case OBSIDIAN -> dark ? R.style.AlertObsidianNight : R.style.AlertObsidianDay;
            case PAPER -> dark ? R.style.AlertPaperNight : R.style.AlertPaperDay;
            case FOREST -> dark ? R.style.AlertForestNight : R.style.AlertForestDay;
            case SAKURA -> dark ? R.style.AlertSakuraNight : R.style.AlertSakuraDay;
            case NORD -> dark ? R.style.AlertNordNight : R.style.AlertNordDay;
            case SUNSET -> dark ? R.style.AlertSunsetNight : R.style.AlertSunsetDay;
            default -> throw new IllegalStateException("Classic uses the platform alert");
        };
    }

    static ThemeMaterial fromId(String id) {
        for (ThemeMaterial style : values()) if (style.id.equals(id)) return style;
        return null;
    }

    static ThemeMaterial current(Context c) {
        ThemeMaterial style = fromId(c.getSharedPreferences("appearance", 0).getString("material", null));
        return style == null ? CLASSIC : style;
    }

    private static GradientDrawable gradient(GradientDrawable.Orientation angle, int... stops) {
        GradientDrawable d = new GradientDrawable(angle, stops);
        d.setDither(true);
        return d;
    }

    GradientDrawable fill(Surface role, boolean dark) {
        Tones t = tones(dark);
        if (role == Surface.HEADER) {
            return this == CLASSIC ? Ui.background(t.ink, 0)
                    : gradient(GradientDrawable.Orientation.LEFT_RIGHT, t.ink, t.middle, t.end);
        }
        int base = role == Surface.PAGE ? (dark ? t.surface : t.panel) : t.surface;
        if (this == CLASSIC) return Ui.background(base, 0);
        if (role == Surface.BODY) {
            int mid = Ui.blend(t.surface, t.panel, dark ? .38f : .44f);
            int tail = this == AURORA || this == SAKURA || this == SUNSET
                    ? Ui.blend(t.surface, t.end, dark ? .06f : .035f) : t.surface;
            return gradient(GradientDrawable.Orientation.TL_BR, t.surface, mid, tail);
        }
        float mix = role == Surface.PAGE ? .12f : .075f;
        if (dark) mix += .055f;
        int leftTint = this == FROST ? 0xff8eaec2 : this == OBSIDIAN ? (dark ? 0xff4b3e26 : 0xffd7c8ab) : t.ink;
        int rightTint = this == FROST ? 0xffb1adc9 : this == OBSIDIAN ? (dark ? 0xff2b2926 : 0xffe4dcd0) : t.end;
        int left = Ui.blend(base, leftTint, mix);
        int right = Ui.blend(base, rightTint, mix);
        return gradient(role == Surface.PAGE ? GradientDrawable.Orientation.TL_BR : GradientDrawable.Orientation.LEFT_RIGHT,
                left, base, right);
    }

    GradientDrawable card(Context c, int base, int radius) {
        if (this == CLASSIC) return Ui.background(base, Ui.dp(c, radius));
        Tones t = tones(Ui.dark);
        GradientDrawable d = switch (this) {
            case FROST -> gradient(GradientDrawable.Orientation.TL_BR,
                    Ui.blend(base, Color.WHITE, Ui.dark ? .11f : .58f),
                    base,
                    Ui.blend(base, t.line, .28f));
            case AURORA -> gradient(GradientDrawable.Orientation.TL_BR,
                    Ui.blend(base, t.ink, Ui.dark ? .18f : .06f),
                    base,
                    Ui.blend(base, t.end, Ui.dark ? .18f : .07f));
            case OBSIDIAN -> gradient(GradientDrawable.Orientation.TL_BR,
                    Ui.blend(base, Ui.dark ? 0xff2f2a22 : Color.WHITE, Ui.dark ? .35f : .50f),
                    base,
                    Ui.blend(base, Ui.dark ? 0xff161513 : t.line, .22f));
            case PAPER -> gradient(GradientDrawable.Orientation.TOP_BOTTOM,
                    Ui.blend(base, t.panel, .16f),
                    base,
                    Ui.blend(base, t.line, Ui.dark ? .16f : .12f));
            default -> gradient(GradientDrawable.Orientation.TL_BR,
                    Ui.blend(base, t.ink, Ui.dark ? .15f : .055f),
                    base,
                    Ui.blend(base, t.end, Ui.dark ? .12f : .05f));
        };
        d.setCornerRadius(Ui.dp(c, radius));
        int strokeColor = switch (this) {
            case FROST -> Ui.blend(base, Ui.dark ? 0xffcce2ec : Color.WHITE, Ui.dark ? .34f : .92f);
            case OBSIDIAN -> Ui.blend(t.line, accent(Ui.dark, -1), Ui.dark ? .26f : .18f);
            case AURORA -> Ui.blend(t.line, accent(Ui.dark, -1), Ui.dark ? .22f : .14f);
            default -> t.line;
        };
        d.setStroke(Ui.dp(c, 1), strokeColor);
        return d;
    }

    static void paint(View view, Surface role) {
        android.graphics.drawable.Drawable drawable = Ui.material.fill(role, Ui.dark);
        if (role == Surface.PAGE || (role == Surface.BODY && Boolean.TRUE.equals(view.getTag(R.id.wallpaper_host))))
            drawable = PersonalWallpaper.wrap(view.getContext(), drawable);
        view.setBackground(drawable);
        view.setTag(R.id.material_surface, new Binding(role, drawable));
    }

    static boolean repaint(View view) {
        if (!(view.getTag(R.id.material_surface) instanceof Binding b)) return false;
        // Some tools intentionally override their toolbar or status colour after installation.
        if (view.getBackground() != b.drawable) {
            view.setTag(R.id.material_surface, null);
            return false;
        }
        paint(view, b.role);
        return true;
    }
}
