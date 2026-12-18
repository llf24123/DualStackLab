package com.dualstack.lab;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.*;
import android.widget.*;
import java.io.IOException;
import java.util.*;
import java.util.function.IntPredicate;

/** Options are local to this dialog. Neither the password nor removal choice is persisted. */
final class CompressionDialog {
    interface Submit { void start(ArchiveCreation.Options options, char[] password); }
    private static final String[] LEVELS = {"仅存储", "极速压缩", "快速压缩", "标准压缩", "最大压缩", "极限压缩", "APK模式"};
    private static final int[] VALUES = {0, 1, 3, 6, 8, 9, ArchiveOps.APK_MODE};
    private static final int STANDARD = 3;
    private static final int[] VOLUMES = {0, -1, 10, 50, 100, 200, 500, 1024, 2048, 4096};
    private final Activity activity;
    private final Context c;
    private final AlertDialog dialog;
    private final EditText name, password, split;
    private final Picker formats, levels, volumes;
    private final Switch separate, remove, other;
    private final TextView note, unit;
    private final boolean one, onlyFiles;
    private final FileStore.Node here, there;
    private final Submit submit;
    private String extension = ".zip";
    private String savedName;
    private boolean automatic;

    static void show(Activity activity, List<FileStore.Node> sources, FileStore.Node here, FileStore.Node there, Submit submit) {
        if (sources.isEmpty()) return;
        new CompressionDialog(activity, sources, here, there, submit).show();
    }

    private CompressionDialog(Activity activity, List<FileStore.Node> sources,
                              FileStore.Node here, FileStore.Node there, Submit submit) {
        this.activity = activity;
        this.here = here;
        this.there = there;
        this.submit = submit;
        one = sources.size() == 1;
        onlyFiles = sources.stream().noneMatch(n -> n.directory);
        var builder = MaterialDialogs.transfer(activity, "创建压缩文件");
        c = builder.getContext();
        LinearLayout body = Ui.column(c);
        body.setPadding(dp(24), dp(2), dp(24), 0);
        name = input("压缩文件名称");
        String base = one || here == null ? sources.get(0).name : here.name;
        if (base.isBlank() || base.equals("/")) base = sources.get(0).name;
        savedName = c.getString(R.string.archive_default_name, base, extension);
        name.setText(savedName);
        body.addView(field("文件名", name));

        LinearLayout choices = Ui.row(c);
        choices.setBaselineAligned(false);
        String[] formatsShown = ArchiveFormats.PACK_FORMATS.clone();
        for (int i = 0; i < formatsShown.length; i++) {
            formatsShown[i] = switch (formatsShown[i]) {
                case "gz" -> "gzip";
                case "zst" -> "zstd";
                case "bz2" -> "bzip2";
                default -> formatsShown[i];
            };
        }
        formats = new Picker("压缩格式", formatsShown, this::allowed);
        levels = new Picker("压缩级别", LEVELS, this::levelAllowed);
        levels.choose(STANDARD);
        choices.addView(field("格式", formats), weight());
        choices.addView(field("压缩级别", levels), weight());
        body.addView(choices);

        password = input("压缩密码");
        password.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setSaveEnabled(false);
        password.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        body.addView(field("密码 (不加密请留空)", password));

        LinearLayout size = Ui.row(c);
        size.setBaselineAligned(false);
        String[] presets = Arrays.stream(VOLUMES).mapToObj(v -> v == 0 ? "无" : v < 0 ? "自定义"
                : v >= 1024 ? v / 1024 + " GB" : v + " MB").toArray(String[]::new);
        volumes = new Picker("分卷预设", presets, i -> true);
        size.addView(field("分卷大小", volumes), weight());
        split = input("ZIP 分卷大小");
        split.setInputType(InputType.TYPE_CLASS_NUMBER);
        LinearLayout number = Ui.row(c);
        number.addView(split, weight());
        unit = Ui.text(c, "MB", 14, Ui.MUTED);
        unit.setPaddingRelative(dp(8), 0, dp(4), 0);
        number.addView(unit);
        size.addView(field("", number, split), weight());
        body.addView(size);

        separate = toggle("单独压缩每个文件/文件夹");
        remove = toggle("压缩后删除源文件");
        other = toggle("压缩到另一窗口路径");
        other.setEnabled(there != null && there.directory);
        body.addView(separate);
        body.addView(remove);
        body.addView(other);
        note = Ui.text(c, "", 13, Ui.MUTED);
        note.setPadding(0, dp(4), 0, dp(4));
        note.setVisibility(View.GONE);
        body.addView(note);
        ScrollView scroll = new ScrollView(c);
        scroll.addView(body);
        dialog = builder.setView(scroll).setNegativeButton("取消", null).setPositiveButton("确定", null).create();
        MaterialDialogs.bind(activity, dialog, () -> password.getText().clear());

        separate.setOnCheckedChangeListener((v, checked) -> {
            if (checked) savedName = name.getText().toString();
            automatic = checked;
            if (!allowed(formats.position)) formats.choose(0);
            update(true);
            if (!checked) selectBase();
        });
        other.setOnCheckedChangeListener((v, checked) -> update(false));
        remove.setOnCheckedChangeListener((v, checked) -> update(false));
    }

    private void show() {
        if (dialog.getWindow() != null) dialog.getWindow().setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        dialog.setOnShowListener(d -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> confirm());
            update(false);
            selectBase();
        });
        dialog.show();
        MaterialDialogs.sizeFileDialog(activity, dialog, 440);
    }

    private boolean allowed(int position) {
        return position >= 0 && (!ArchiveFormats.streamFormat(ArchiveFormats.PACK_FORMATS[position])
                || onlyFiles && (one || automatic));
    }
    private String format() { return ArchiveFormats.PACK_FORMATS[formats.position]; }
    private boolean levelAllowed(int position) {
        return position >= 0 && (position != 0 || format().equals("7z") || format().equals("zip"))
                && (VALUES[position] != ArchiveOps.APK_MODE || format().equals("zip"));
    }
    private int level() { return levels.isEnabled() ? VALUES[levels.position] : VALUES[STANDARD]; }
    private FileStore.Node target() { return other.isChecked() ? there : here; }
    private void selectBase() {
        name.requestFocus();
        name.setSelection(0, Math.max(0, name.length() - extension.length()));
    }

    private void update(boolean modeChanged) {
        String format = format();
        boolean enabled = !format.equals("tar") && !format.endsWith("lz4");
        levels.setEnabled(enabled);
        levels.setAlpha(enabled ? 1f : .45f);
        if (!enabled) {
            int fixed = format.equals("tar") ? 0 : STANDARD;
            if (levels.position != fixed) levels.choose(fixed);
        } else if (!levelAllowed(levels.position)) levels.choose(STANDARD);
        boolean apk = level() == ArchiveOps.APK_MODE;
        String suffix = apk ? ".apk" : "." + format;
        if (modeChanged || !extension.equals(suffix)) {
            if (!modeChanged && !automatic) savedName = name.getText().toString();
            if (!extension.equals(suffix)) {
                if (savedName.toLowerCase(Locale.ROOT).endsWith(extension))
                    savedName = savedName.substring(0, savedName.length() - extension.length());
                extension = suffix;
                savedName += extension;
            }
            name.setError(null);
            name.setEnabled(!automatic);
            if (automatic) {
                String placeholder = "文件/文件夹名";
                SpannableString value = new SpannableString(placeholder + extension);
                value.setSpan(new ForegroundColorSpan(Ui.accentText(Ui.SURFACE)), 0, placeholder.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                value.setSpan(new ForegroundColorSpan(Ui.MUTED), placeholder.length(), value.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                name.setText(value);
            } else {
                name.setText(savedName);
                if (name.hasFocus()) selectBase();
            }
        }
        boolean secure = supportsPassword();
        boolean canSplit = secure && target() != null && target().container == null;
        password.setEnabled(secure || password.length() != 0);
        password.setAlpha(password.isEnabled() ? 1f : .45f);
        if (secure) password.setError(null);
        volumes.setEnabled(canSplit);
        volumes.setAlpha(canSplit ? 1f : .45f);
        int preset = VOLUMES[volumes.position];
        split.setContentDescription(format.equals("7z") ? "7Z 分卷大小" : "ZIP 分卷大小");
        boolean custom = canSplit && preset < 0;
        split.setEnabled(custom);
        split.setHint(canSplit && preset > 0 ? Integer.toString(preset) : "");
        split.setAlpha(canSplit && preset != 0 ? 1f : .48f);
        unit.setAlpha(split.getAlpha());
        if (!custom) { split.setText(""); split.setError(null); }
        List<String> hints = new ArrayList<>();
        if (apk) hints.add("APK 模式仅打包和对齐资源，不会自动签名。");
        if (remove.isChecked()) hints.add("逐个校验压缩包，成功后删除对应源文件。");
        if (other.isChecked() && there != null) hints.add("保存到 " + there.path());
        note.setText(String.join("\n", hints));
        note.setVisibility(hints.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void confirm() {
        String fileName = name.getText().toString();
        if (!automatic) {
            try { FileStore.checkName(fileName); }
            catch (IOException e) { name.setError(e.getMessage()); return; }
            if (!fileName.toLowerCase(Locale.ROOT).endsWith(extension) || fileName.length() == extension.length()) {
                name.setError("请输入文件名，后缀为 " + extension);
                name.requestFocus();
                return;
            }
        }
        long bytes = 0;
        if (volumes.isEnabled()) {
            int preset = VOLUMES[volumes.position];
            try {
                long mb = preset < 0 ? Long.parseLong(split.getText().toString().trim()) : preset;
                if (preset < 0 && mb <= 0) throw new NumberFormatException();
                bytes = Math.multiplyExact(mb, 1024L * 1024L);
            } catch (ArithmeticException | NumberFormatException e) {
                split.requestFocus(); split.setError("请输入至少 1 MB 的整数"); return;
            }
        }
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (Tasks.activeMutation() != null) { Tasks.toast(activity, "请等待当前文件操作完成"); return; }
        if (!supportsPassword() && password.length() != 0) {
            password.requestFocus();
            password.setError("当前模式不支持加密，请清空密码或选择 ZIP、7z");
            return;
        }
        char[] secret = new char[password.length()];
        password.getText().getChars(0, secret.length, secret, 0);
        var options = new ArchiveCreation.Options(fileName, format(), level(), bytes, automatic, remove.isChecked(), other.isChecked());
        dialog.dismiss();
        submit.start(options, secret);
    }

    private boolean supportsPassword() {
        return level() != ArchiveOps.APK_MODE && (format().equals("zip") || format().equals("7z"));
    }
    private int dp(int value) { return Ui.dp(c, value); }
    private LinearLayout.LayoutParams weight() { return new LinearLayout.LayoutParams(0, -2, 1); }
    private LinearLayout field(String value, View control) {
        return field(value, control, control);
    }
    private LinearLayout field(String value, View control, View target) {
        LinearLayout wrapper = Ui.column(c);
        TextView view = Ui.chromeLabel(c, value, 14, Ui.TEXT);
        view.setPadding(0, dp(3), 0, 0);
        wrapper.addView(view);
        wrapper.addView(control, new LinearLayout.LayoutParams(-1, -2));
        // Extend each compact editor/picker into its own label, without stealing adjacent taps.
        target.setId(View.generateViewId());
        if (!value.isEmpty()) view.setLabelFor(target.getId());
        wrapper.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (target.getHeight() >= dp(48)) { wrapper.setTouchDelegate(null); return; }
            wrapper.setTouchDelegate(new TouchDelegate(
                    new android.graphics.Rect(0, Math.max(0, b - t - dp(48)), r - l, b - t), target));
        });
        return wrapper;
    }
    private EditText input(String description) {
        EditText field = Ui.input(c, "");
        field.setContentDescription(description);
        field.setTextSize(16);
        field.setMinHeight(dp(39));
        field.setMinimumHeight(dp(39));
        field.setPaddingRelative(dp(3), dp(3), dp(3), dp(5));
        field.setBackgroundTintList(new ColorStateList(new int[][]{{android.R.attr.state_focused}, {}},
                new int[]{Ui.ACCENT, Ui.MUTED}));
        return field;
    }
    private Switch toggle(String text) {
        Switch toggle = new Switch(c);
        toggle.setText(text);
        toggle.setTextSize(14);
        Ui.chromeText(toggle, Ui.TEXT);
        toggle.setMinHeight(dp(48));
        toggle.setSwitchPadding(dp(6));
        toggle.setBackground(Ui.ripple(Color.TRANSPARENT));
        int[][] states = {{android.R.attr.state_checked}, {}};
        toggle.setThumbTintList(new ColorStateList(states, new int[]{Ui.ACCENT, Ui.dark ? Ui.MUTED : Ui.SURFACE}));
        toggle.setTrackTintList(new ColorStateList(states, new int[]{Ui.blend(Ui.SURFACE, Ui.ACCENT, .48f),
                Ui.blend(Ui.SURFACE, Ui.TEXT, .48f)}));
        return toggle;
    }
    /** The current option is marked in place. Opening a long list keeps its first choice reachable. */
    private final class Picker extends TextView {
        private final String[] labels;
        private final IntPredicate enabled;
        private ListPopupWindow popup;
        private int position;

        Picker(String description, String[] labels, IntPredicate enabled) {
            super(CompressionDialog.this.c);
            this.labels = labels;
            this.enabled = enabled;
            setContentDescription(description);
            setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            setMinimumHeight(dp(39));
            setPaddingRelative(dp(6), 0, dp(12), 0);
            setTextSize(14);
            setFocusable(true);
            setBackground(Ui.ripple(Color.TRANSPARENT));
            Ui.chromeText(this, Ui.TEXT);
            var arrow = c.getDrawable(R.drawable.ic_chevron_down).mutate();
            arrow.setTint(Ui.MUTED);
            arrow.setBounds(0, 0, dp(17), dp(17));
            setCompoundDrawablesRelative(null, null, arrow, null);
            setOnClickListener(v -> open());
            choose(0);
        }
        void choose(int index) {
            position = index;
            setText(labels[index]);
        }
        private void open() {
            if (popup != null) return;
            ListPopupWindow list = new ListPopupWindow(c);
            popup = list;
            list.setModal(true);
            list.setAnchorView(this);
            list.setVerticalOffset(-getHeight());
            list.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
            list.setWidth(Math.max(getWidth(), dp(112)));
            list.setBackgroundDrawable(Ui.material.card(c, Ui.dark ? Ui.PANEL : Ui.SURFACE, Ui.material.dialogRadius()));
            list.setAdapter(new BaseAdapter() {
                @Override public int getCount() { return labels.length; }
                @Override public String getItem(int i) { return labels[i]; }
                @Override public long getItemId(int i) { return i; }
                @Override public boolean areAllItemsEnabled() { return false; }
                @Override public boolean isEnabled(int i) { return enabled.test(i); }
                @Override public View getView(int i, View recycled, ViewGroup parent) {
                    boolean selected = i == position;
                    TextView row = Ui.text(c, labels[i], 15, selected ? Ui.accentText(Ui.dark ? Ui.PANEL : Ui.SURFACE) : Ui.TEXT);
                    row.setSelected(selected);
                    row.setEnabled(isEnabled(i));
                    row.setAlpha(row.isEnabled() ? 1f : .4f);
                    row.setMinHeight(dp(48));
                    row.setPaddingRelative(dp(12), dp(4), dp(12), dp(4));
                    return row;
                }
            });
            list.setOnItemClickListener((p, v, i, id) -> {
                if (!enabled.test(i)) return;
                list.dismiss();
                choose(i);
                update(false);
            });
            list.setOnDismissListener(() -> popup = null);
            list.show();
        }
        @Override protected void onDetachedFromWindow() {
            if (popup != null) popup.dismiss();
            super.onDetachedFromWindow();
        }
    }
}
