package com.dualstack.lab;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.widget.ImageView;
import java.util.Locale;

/** File art belongs to the rendered entry; folder, archive and search rows share the same ink. */
final class FileIconTheme {
    enum Kind {
        FOLDER(R.drawable.ic_folder, 0),
        FILE(R.drawable.ic_entry_plain, R.drawable.ic_entry_plain_outline, 0xff7d7d7d),
        TEXT(R.drawable.ic_entry_text, R.drawable.ic_file, 0xff405fa8),
        SCRIPT(R.drawable.ic_entry_script, R.drawable.ic_entry_script_outline, 0xff405fa8),
        PACKAGE(R.drawable.ic_package, 0xff247860),
        ARCHIVE(R.drawable.ic_entry_archive, R.drawable.ic_archive, 0xff74564c),
        IMAGE(R.drawable.ic_image, 0xff4f6ea8),
        AUDIO(R.drawable.ic_music, 0xff8d5486),
        VIDEO(R.drawable.ic_video, 0xff675a9e);
        final int glyph, outlineGlyph, color;
        Kind(int glyph, int color) { this(glyph, glyph, color); }
        Kind(int glyph, int outlineGlyph, int color) {
            this.glyph = glyph; this.outlineGlyph = outlineGlyph; this.color = color;
        }
    }

    static void nameWeight(android.widget.TextView label, boolean directory) {
        boolean bold = directory && (Ui.material != ThemeMaterial.CLASSIC);
        var face = label.getTypeface();
        if ((face != null && face.isBold()) != bold)
            label.setTypeface(bold ? android.graphics.Typeface.DEFAULT_BOLD : android.graphics.Typeface.DEFAULT);
    }

    static Kind kind(String name, boolean directory) {
        if (directory) return Kind.FOLDER;
        String lower = name.substring(name.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        if (ApkInstall.isApkName(lower)) return Kind.PACKAGE;
        int dot = lower.lastIndexOf('.');
        String ext = dot < 0 ? "" : lower.substring(dot + 1);
        if (ext.equals("apks") || ext.equals("dex")) return Kind.PACKAGE;
        MediaKind media = MediaKind.of(lower);
        if (media != null) return switch (media) { case IMAGE -> Kind.IMAGE; case AUDIO -> Kind.AUDIO; case VIDEO -> Kind.VIDEO; };
        return switch (ext) {
            case "txt", "json", "xml", "md", "log", "csv", "ini", "cfg", "conf", "properties", "yaml", "yml", "toml" -> Kind.TEXT;
            case "bat", "cmd", "ps1", "sh", "bash", "zsh", "js", "py", "java", "kt", "kts", "smali", "gradle", "html", "css" -> Kind.SCRIPT;
            case "zip", "rar", "jar", "xapk", "7z", "tar", "tgz", "tbz2", "tbz", "txz", "gz", "bz2", "xz", "lz4", "zst" -> Kind.ARCHIVE;
            case "exe", "dll", "pck" -> Kind.FILE;
            default -> {
                boolean split = ext.length() >= 3 && ext.length() <= 5 && dot >= 3 && lower.startsWith(".7z", dot - 3);
                for (int i = 0; split && i < ext.length(); i++) split = ext.charAt(i) >= '0' && ext.charAt(i) <= '9';
                yield split ? Kind.ARCHIVE : Kind.FILE;
            }
        };
    }

    private record Art(int glyph, int ink, int fill, int end, int border, boolean large) { }

    private static Art art(Kind kind, ThemeMaterial material, boolean dark, IconStyle chosen, int accent, boolean checked) {
        int glyph = checked ? R.drawable.ic_check : kind.glyph;
        if (material == ThemeMaterial.CLASSIC) {
            int fill = switch (kind) {
                case FOLDER -> material.folderTint();
                case PACKAGE -> accent;
                default -> kind.color;
            };
            return new Art(glyph, Color.WHITE, fill, fill, 0, false);
        }
        IconStyle style = chosen == IconStyle.FOLLOW ? material.defaultIcons(dark) : chosen;
        if (checked) return new Art(glyph, dark ? 0xff101c1f : Color.WHITE, accent, accent, 0, false);

        ThemeMaterial.Tones t = material.tones(dark);
        boolean frost = material == ThemeMaterial.FROST;
        int base = kind == Kind.FOLDER ? material.folderTint() : kind.color;
        if (!frost && kind != Kind.FOLDER && kind != Kind.FILE) base = Ui.blend(base, material.iconBias(), .22f);
        int ink = dark ? Ui.blend(base, Color.WHITE, .64f) : base;

        boolean blackFolder = !dark && kind == Kind.FOLDER;
        if (blackFolder) ink = Color.BLACK;
        if (style == IconStyle.OUTLINE) {
            int line = switch (kind) {
                case FILE, TEXT, SCRIPT, ARCHIVE -> ink;
                default -> frost && !blackFolder ? t.text() : ink;
            };
            return new Art(kind == Kind.FOLDER ? R.drawable.ic_folder_outline : kind.outlineGlyph,
                    line, Color.TRANSPARENT, Color.TRANSPARENT, 0, true);
        }
        if (style == IconStyle.TILE) {
            if (blackFolder) return new Art(glyph, Color.WHITE, Color.BLACK, Color.BLACK, 0, false);
            int fill = frost && kind == Kind.FOLDER ? (dark ? 0xff454e59 : 0xff52606e)
                    : dark ? Ui.blend(base, t.surface(), .22f) : base;
            int end = kind == Kind.FILE ? fill : Ui.blend(fill, dark ? t.end() : material.iconBias(), .38f);
            int border = dark ? Ui.blend(fill, Color.WHITE, .16f) : 0;
            return new Art(glyph, Color.WHITE, fill, end, border, false);
        }
        // Duotone glass/tinted badge
        int fill = dark ? Ui.blend(t.surface(), base, .32f) : Ui.blend(t.surface(), base, .13f);
        int end = kind == Kind.FILE ? Ui.blend(t.panel(), base, dark ? .24f : .16f)
                : Ui.blend(t.panel(), material.iconBias(), dark ? .24f : .16f);
        int border = Ui.blend(t.line(), base, dark ? .32f : .20f);
        return new Art(kind == Kind.FOLDER ? R.drawable.ic_folder_duotone : glyph, ink, fill, end, border, false);
    }

    /** One binding per recycled row. Repeated selection/display updates do not allocate a drawable. */
    static final class Binding {
        private final ImageView image;
        private final GradientDrawable tile;
        private final ImageView.ScaleType glyphScale;
        private GradientDrawable gradient;
        private final int padding, radius, stroke;
        private Kind lastKind;
        private ThemeMaterial lastMaterial;
        private IconStyle lastStyle;
        private int lastAccent, lastGlyph;
        private boolean lastDark, lastChecked;
        private android.graphics.Bitmap displayedApk;
        private ApkIconTile apkIconTile;

        Binding(ImageView image, GradientDrawable tile, int paddingDp, int radiusDp) {
            this.image = image;
            this.tile = tile;
            glyphScale = image.getScaleType();
            Context c = image.getContext();
            padding = Ui.dp(c, paddingDp);
            stroke = Math.max(1, Ui.dp(c, 1));
            radius = Ui.dp(c, radiusDp);
            tile.setCornerRadius(radius);
            image.setBackground(tile);
        }

        private PhotoTile photo;
        void bindEntry(FileStore store, FileStore.Node node, Kind kind, boolean checked) {
            apply(kind, Ui.material, Ui.dark, Ui.fileIcons, Ui.ACCENT, checked);
            boolean picture = !checked && node!=null && !node.directory && MediaKind.of(node.name)==MediaKind.IMAGE;
            if (picture && photo==null) photo=new PhotoTile(image);
            if (photo!=null) photo.bind(store,picture?node:null);
            boolean apk = !checked && node != null && !node.directory && kind == Kind.PACKAGE
                    && ApkInstall.isApkName(node.name);
            if (apk) {
                if (apkIconTile == null) apkIconTile = new ApkIconTile(image, this::showApkIcon, this::restoreApkGlyph);
                apkIconTile.bind(store, node);
            } else if (apkIconTile != null) {
                apkIconTile.bind(null, null);
            }
        }
        void bind(Kind kind, boolean checked) {
            if (apkIconTile != null) apkIconTile.bind(null, null);
            apply(kind, Ui.material, Ui.dark, Ui.fileIcons, Ui.ACCENT, checked);
        }

        private void showApkIcon(android.graphics.Bitmap bitmap) {
            if (displayedApk == bitmap) return;
            image.setImageTintList(null);
            image.setBackground(null);
            image.setPadding(0, 0, 0, 0);
            image.setScaleType(ImageView.ScaleType.FIT_XY);
            image.setImageBitmap(bitmap);
            displayedApk = bitmap;
        }

        private void restoreApkGlyph() {
            if (displayedApk == null) return;
            lastGlyph = 0;
            drawGlyph();
        }

        private void apply(Kind kind, ThemeMaterial material, boolean dark, IconStyle style, int accent, boolean checked) {
            if (lastKind == kind && lastMaterial == material && lastStyle == style
                    && lastAccent == accent && lastDark == dark && lastChecked == checked) return;
            lastKind = kind;
            lastMaterial = material;
            lastStyle = style;
            lastAccent = accent;
            lastDark = dark;
            lastChecked = checked;
            if (displayedApk == null || kind != Kind.PACKAGE || checked) drawGlyph();
        }

        private void drawGlyph() {
            Art art = art(lastKind, lastMaterial, lastDark, lastStyle, lastAccent, lastChecked);
            GradientDrawable plate;
            if (art.fill == art.end) {
                plate = tile;
                plate.setColor(art.fill);
            } else {
                if (gradient == null) {
                    gradient = new GradientDrawable();
                    gradient.setOrientation(GradientDrawable.Orientation.TL_BR);
                    gradient.setCornerRadius(radius);
                }
                plate = gradient;
                plate.setColors(new int[]{art.fill, art.end});
            }
            plate.setStroke(art.border == 0 ? 0 : stroke, art.border);
            if (image.getBackground() != plate) image.setBackground(plate);
            int pad = art.large ? Ui.dp(image.getContext(), 2) : padding;
            if (image.getPaddingLeft() != pad || image.getPaddingTop() != pad
                    || image.getPaddingRight() != pad || image.getPaddingBottom() != pad)
                image.setPadding(pad, pad, pad, pad);
            if (lastGlyph != art.glyph || displayedApk != null) {
                image.setImageResource(art.glyph);
                lastGlyph = art.glyph;
            }
            if (image.getImageTintList() == null || image.getImageTintList().getDefaultColor() != art.ink)
                image.setImageTintList(ColorStateList.valueOf(art.ink));
            if (displayedApk != null) {
                displayedApk = null;
                image.setScaleType(glyphScale);
            }
        }
    }

    /** Draws a candidate material without touching live application preferences. */
    static void preview(Context c, ImageView v, ThemeMaterial material, boolean dark, IconStyle style, boolean directory) {
        previewKind(c, v, material, dark, style, directory ? Kind.FOLDER : Kind.FILE);
    }

    static void previewKind(Context c, ImageView v, ThemeMaterial material, boolean dark, IconStyle style, Kind kind) {
        Binding renderer = new Binding(v, new GradientDrawable(), 5, 7);
        renderer.apply(kind, material, dark, style, material.accent(dark, Ui.accentIndex), false);
    }

    private FileIconTheme() { }
}
