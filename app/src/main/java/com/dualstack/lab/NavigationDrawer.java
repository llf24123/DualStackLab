package com.dualstack.lab;

import android.app.*;
import android.content.*;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Environment;
import android.view.*;
import android.widget.*;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** Fixed navigation panel for storage locations and tools. */
final class NavigationDrawer {
    private enum Section {
        STORAGE("存储空间"), REMOVABLE(null), TOOLS("常用工具"), SETTINGS(null);

        final String title;
        Section(String title) { this.title = title; }
    }
    private record Entry(Section section, View row, int weight) { }

    private static int card() { return SettingsDesign.card(); }
    private static int accentTint() { return Ui.blend(card(), Ui.ACCENT, Ui.dark ? .18f : .10f); }

    static Dialog show(Activity activity, Runnable root, Runnable internal, Runnable installed,
                       Consumer<RemovableStorage.Volume> removable, Runnable authorize,
                       Runnable bookmarks, Runnable settings, Runnable shell) {
        Dialog dialog = GlassWindow.dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        Rect visible = new Rect();
        activity.getWindow().getDecorView().getWindowVisibleDisplayFrame(visible);
        int width = Math.max(1, Math.min(Ui.dp(activity, 340), Math.round(visible.width() * .82f)));
        LinearLayout body = Ui.column(activity);
        GradientDrawable backdrop = Ui.material.fill(ThemeMaterial.Surface.PAGE, Ui.dark);
        int corner = Ui.dp(activity, 24);
        backdrop.setCornerRadii(new float[]{0, 0, corner, corner, corner, corner, 0, 0});
        body.setBackground(PersonalWallpaper.wrap(activity, backdrop));
        body.setClipToOutline(true);
        LinearLayout header = header(activity, dialog);
        body.addView(header);

        LinearLayout removableSection = Ui.column(activity);
        removableSection.setVisibility(View.GONE);
        removableSection.setContentDescription("可移除存储分组");
        LinearLayout volumes = Ui.column(activity);
        removableSection.addView(volumes, new LinearLayout.LayoutParams(-1, -2, 1));
        divider(activity, removableSection);
        LinearLayout grant = row(activity, "授权 U 盘 / SD 卡", R.drawable.ic_plus, null,
                () -> { dialog.dismiss(); authorize.run(); });
        grant.setContentDescription("授权 U 盘 / SD 卡");
        removableSection.addView(grant, new LinearLayout.LayoutParams(-1, -2, 1));

        List<Entry> entries = new ArrayList<>();
        entries.add(new Entry(Section.STORAGE, storageRow(activity, "根目录", new File("/"),
                R.drawable.ic_home, dialog, root), 1));
        entries.add(new Entry(Section.STORAGE, storageRow(activity, "内部存储", Environment.getExternalStorageDirectory(),
                R.drawable.ic_folder, dialog, internal), 1));
        entries.add(new Entry(Section.REMOVABLE, removableSection, 2));
        for (View tool : tools(activity, dialog, installed, bookmarks, shell)) {
            entries.add(new Entry(Section.TOOLS, tool, 1));
        }
        entries.add(new Entry(Section.SETTINGS, row(activity, "设置", R.drawable.ic_settings,
                summary(activity, "外观、操作与偏好"), () -> { dialog.dismiss(); settings.run(); }), 1));
        Pages pages = new Pages(activity, body, header, entries);
        pages.resize(width, visible.height());
        body.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            if (r - l != oldR - oldL || b - t != oldB - oldT) {
                body.post(() -> pages.resize(body.getWidth(), body.getHeight()));
            }
        });

        dialog.setContentView(body);
        Window window = dialog.getWindow();
        if (window == null) return dialog;
        if (Ui.material == ThemeMaterial.FROST) GlassWindow.install(window, body, 24, true);
        else window.setBackgroundDrawableResource(android.R.color.transparent);
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        boolean lightHeader = (activity.getWindow().getDecorView().getSystemUiVisibility() & View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR) != 0;
        window.setDimAmount(lightHeader ? .54f : Ui.dark ? .46f : .34f);
        window.setGravity(Gravity.START | Gravity.TOP);
        window.setWindowAnimations(Ui.motionEnabled() ? R.style.NavigationDrawerAnimation : 0);
        window.setNavigationBarColor(SettingsDesign.page());
        window.getDecorView().setSystemUiVisibility(Ui.dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        window.setLayout(width, -1);

        int[] generation = {0};
        Runnable reload = () -> {
            int token = ++generation[0];
            Tasks.run(activity, () -> RemovableStorage.volumes(activity), found -> {
                if (!dialog.isShowing() || token != generation[0]) return;
                renderRemovable(activity, dialog, removableSection, volumes, found, removable);
                pages.update();
            }, error -> {
                if (!dialog.isShowing() || token != generation[0]) return;
                renderRemovable(activity, dialog, removableSection, volumes, List.of(), removable);
                pages.update();
            });
        };
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) { reload.run(); }
        };
        IntentFilter changes = new IntentFilter();
        changes.addDataScheme("file");
        for (String action : new String[]{Intent.ACTION_MEDIA_MOUNTED, Intent.ACTION_MEDIA_UNMOUNTED, Intent.ACTION_MEDIA_EJECT,
                Intent.ACTION_MEDIA_REMOVED, Intent.ACTION_MEDIA_BAD_REMOVAL, Intent.ACTION_MEDIA_CHECKING,
                Intent.ACTION_MEDIA_NOFS, Intent.ACTION_MEDIA_UNMOUNTABLE}) changes.addAction(action);
        if (Build.VERSION.SDK_INT >= 33) activity.registerReceiver(receiver, changes, Context.RECEIVER_NOT_EXPORTED);
        else activity.registerReceiver(receiver, changes);
        dialog.setOnDismissListener(d -> {
            generation[0]++;
            volumes.animate().cancel();
            activity.unregisterReceiver(receiver);
        });
        dialog.show();
        reload.run();
        return dialog;
    }

    private static LinearLayout header(Activity activity, Dialog dialog) {
        LinearLayout header = Ui.row(activity);
        header.setPadding(Ui.dp(activity, 16), Ui.dp(activity, 6), Ui.dp(activity, 12), Ui.dp(activity, 4));
        ImageView brand = Ui.image(activity, R.drawable.ic_app, Ui.ACCENT);
        brand.setImageTintList(null);
        brand.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        header.addView(brand, size(activity, 34, 38));

        LinearLayout title = Ui.column(activity);
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.setPadding(Ui.dp(activity, 10), 0, Ui.dp(activity, 6), 0);
        title.setMinimumHeight(Ui.dp(activity, 48));
        TextView name = Ui.chromeSingle(activity, "双栈 Lab", 19, Ui.TEXT);
        name.setTypeface(null, Typeface.BOLD);
        title.addView(name);
        title.addView(Ui.chromeSingle(activity, Ui.material.title, 11, Ui.ACCENT));
        Runnable chooseTheme = () -> { dialog.dismiss(); Ui.chooseTheme(activity); };
        title.setContentDescription("当前主题，" + Ui.material.title + "，切换主题");
        title.setFocusable(true);
        title.setOnClickListener(v -> chooseTheme.run());
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        ImageView theme = Ui.icon(activity, R.drawable.ic_theme, "主题切换", Ui.ACCENT, chooseTheme);
        theme.setBackground(ripple(activity, accentTint(), SettingsDesign.radius(14)));
        header.addView(theme, size(activity, 48, 48));
        return header;
    }

    private static List<View> tools(Activity activity, Dialog dialog, Runnable installed, Runnable bookmarks, Runnable shell) {
        List<View> entries = new ArrayList<>();
        LinearLayout terminal = row(activity, "终端模拟器", R.drawable.ic_terminal, summary(activity, "命令行与多会话"), () -> { dialog.dismiss(); TerminalSessions.open(activity, Environment.getExternalStorageDirectory().getPath()); });
        terminal.setTooltipText("长按在当前目录打开 Shell");
        terminal.setOnLongClickListener(v -> { dialog.dismiss(); shell.run(); return true; });
        entries.add(terminal);
        if (FileManagerSettings.workspaceEnabled(activity)) {
            entries.add(row(activity, "公共数据目录", R.drawable.ic_folder, summary(activity, "导出与备份文件"), () -> {
                dialog.dismiss();
                Tasks.run(activity, () -> FileManagerSettings.openWorkspace(activity, null),
                        folder -> activity.startActivity(new Intent(activity, MainActivity.class)
                                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra("navigatePath", folder.getPath())));
            }));
        }
        entries.add(row(activity, "设备信息", R.drawable.ic_info, summary(activity, "系统、硬件与设备标识"), () -> {
            dialog.dismiss();
            activity.startActivity(new Intent(activity, DeviceInfoActivity.class));
        }));
        entries.add(row(activity, "已安装应用", R.drawable.ic_package, summary(activity, "查看应用与安装信息"),
                () -> { dialog.dismiss(); installed.run(); }));
        entries.add(row(activity, "网络存储", R.drawable.ic_globe, summary(activity, "FTP、SFTP、WebDAV 与 SMB"), () -> {
            dialog.dismiss();
            Intent intent = new Intent(activity, RemoteStorageActivity.class);
            if (activity instanceof MainActivity) activity.startActivityForResult(intent, MainActivity.REMOTE_PANE);
            else activity.startActivity(intent);
        }));
        if (FileManagerSettings.prefs(activity).getBoolean("sidebar-bookmarks", false)) {
            entries.add(row(activity, "书签", R.drawable.ic_bookmark, null, () -> { dialog.dismiss(); bookmarks.run(); }));
        }
        return entries;
    }

    private static TextView summary(Activity activity, String value) {
        TextView detail = Ui.chromeSingle(activity, value, 11, Ui.MUTED);
        detail.setPadding(0, Ui.dp(activity, 2), 0, 0);
        return detail;
    }

    /** Gives each visible action a full-width row and shares the free height between rows. */
    private static final class Pages {
        private final Activity activity;
        private final View header;
        private final List<Entry> entries;
        private final LinearLayout content;
        private final TextView next;
        private final int inset, bottom, compactGap, sectionGap, extraTop, extraBottom, divider, buttonHeight;
        private int width, height, page;
        private boolean roomy;
        private List<List<Entry>> pages = List.of();

        Pages(Activity activity, LinearLayout body, View header, List<Entry> entries) {
            this.activity = activity;
            this.header = header;
            this.entries = entries;
            inset = Ui.dp(activity, 16);
            bottom = Ui.dp(activity, 10);
            compactGap = Ui.dp(activity, 8);
            sectionGap = Ui.dp(activity, 15);
            extraTop = Ui.dp(activity, 6);
            extraBottom = Ui.dp(activity, 12);
            divider = Math.max(1, Ui.dp(activity, 1));
            buttonHeight = Ui.dp(activity, 48);
            body.setPadding(0, 0, 0, bottom);
            content = Ui.column(activity);
            content.setPadding(inset, 0, inset, 0);
            content.setContentDescription("位置与工具列表");
            body.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
            next = Ui.chromeSingle(activity, "", 13, Ui.ACCENT);
            next.setGravity(Gravity.CENTER);
            next.setFocusable(true);
            next.setBackground(ripple(activity, accentTint(), SettingsDesign.radius(16)));
            next.setOnClickListener(v -> {
                page = (page + 1) % pages.size();
                showPage();
            });
            LinearLayout.LayoutParams controls = new LinearLayout.LayoutParams(-1, buttonHeight);
            controls.setMargins(inset, compactGap, inset, 0);
            body.addView(next, controls);
        }

        void resize(int width, int height) {
            if (width <= inset * 2 || height <= 0 || (this.width == width && this.height == height)) return;
            this.width = width;
            this.height = height;
            update();
        }

        void update() {
            if (width <= inset * 2) return;
            int available = height - bottom - naturalHeight(header, width);
            List<Entry> visible = entries.stream().filter(e -> e.row().getVisibility() != View.GONE).toList();
            roomy = minimumHeight(visible, true) + extraTop + extraBottom <= available;
            content.setPadding(inset, roomy ? extraTop : 0, inset, roomy ? extraBottom : 0);
            if (roomy || minimumHeight(visible, false) <= available) {
                pages = List.of(visible);
            } else {
                pages = split(visible, available - buttonHeight - compactGap);
            }
            page = Math.min(page, pages.size() - 1);
            showPage();
        }

        private List<List<Entry>> split(List<Entry> visible, int available) {
            List<List<Entry>> result = new ArrayList<>();
            List<Entry> current = new ArrayList<>();
            for (Entry entry : visible) {
                current.add(entry);
                if (current.size() > 1 && minimumHeight(current, false) > available) {
                    current.remove(current.size() - 1);
                    result.add(current);
                    current = new ArrayList<>();
                    current.add(entry);
                }
            }
            result.add(current);
            return result;
        }

        private int minimumHeight(List<Entry> items, boolean spacious) {
            int rowWidth = width - 2 * inset;
            int total = 0;
            Section last = null;
            for (Entry entry : items) {
                Section section = entry.section();
                if (section == last) total += divider;
                else if (section.title != null) total += naturalHeight(section(activity, section.title, spacious), rowWidth);
                else if (last != null) total += spacious ? sectionGap : compactGap;
                total += naturalHeight(entry.row(), rowWidth);
                last = section;
            }
            return total;
        }

        private void showPage() {
            content.removeAllViews();
            Section previous = null;
            LinearLayout group = null;
            for (Entry entry : pages.get(page)) {
                Section section = entry.section();
                if (section != previous) {
                    if (section.title != null) content.addView(section(activity, section.title, roomy));
                    group = group(activity);
                    if (section == Section.SETTINGS) {
                        group.setBackground(Ui.background(accentTint(), Ui.dp(activity, SettingsDesign.radius(16))));
                    }
                    LinearLayout.LayoutParams block = new LinearLayout.LayoutParams(-1, -2);
                    if (previous != null && section.title == null) block.topMargin = roomy ? sectionGap : compactGap;
                    content.addView(group, block);
                } else {
                    divider(activity, group);
                }
                View row = entry.row();
                if (row.getParent() instanceof ViewGroup parent) parent.removeView(row);
                group.addView(row, new LinearLayout.LayoutParams(-1, -2, entry.weight()));
                ((LinearLayout.LayoutParams) group.getLayoutParams()).weight += entry.weight();
                previous = section;
            }
            next.setVisibility(pages.size() == 1 ? View.GONE : View.VISIBLE);
            next.setText(activity.getString(R.string.drawer_page, activity.getString(page + 1 == pages.size() ? R.string.drawer_first : R.string.drawer_next), page + 1, pages.size()));
        }

        private static int naturalHeight(View view, int width) {
            view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            return view.getMeasuredHeight();
        }
    }

    /** One row opens the connected drives. Authorization has its own row below it. */
    static void renderRemovable(Activity activity, Dialog dialog, LinearLayout section, LinearLayout volumes,
                                List<RemovableStorage.Volume> found, Consumer<RemovableStorage.Volume> open) {
        volumes.animate().cancel();
        volumes.removeAllViews();
        List<RemovableStorage.Volume> connected = found.stream().filter(RemovableStorage.Volume::mounted).toList();
        section.setVisibility(connected.isEmpty() ? View.GONE : View.VISIBLE);
        if (connected.isEmpty()) return;
        if (connected.size() == 1) {
            RemovableStorage.Volume volume = connected.get(0);
            LinearLayout entry = storageRow(activity, volume.title(), volume.directory(), R.drawable.ic_folder,
                    dialog, () -> open.accept(volume));
            entry.setContentDescription("可移除存储 " + volume.id());
            if (activity instanceof MainActivity main) {
                entry.setTooltipText("长按设置此设备的快捷动作");
                entry.setOnLongClickListener(v -> { dialog.dismiss(); main.usbActions(volume); return true; });
            }
            volumes.addView(entry, new LinearLayout.LayoutParams(-1, -2, 1));
        } else {
            LinearLayout entry = row(activity, "U 盘 / SD 卡", R.drawable.ic_folder,
                    summary(activity, "已连接 " + connected.size() + " 个设备"),
                    () -> { dialog.dismiss(); chooseVolume(activity, connected, open); });
            volumes.addView(entry, new LinearLayout.LayoutParams(-1, -2, 1));
        }
        Ui.fadeIn(volumes);
    }

    private static void chooseVolume(Activity activity, List<RemovableStorage.Volume> volumes,
                                     Consumer<RemovableStorage.Volume> open) {
        String[] names = volumes.stream().map(RemovableStorage.Volume::title).toArray(String[]::new);
        AlertDialog chooser = MaterialDialogs.builder(activity).setTitle("U 盘 / SD 卡")
                .setItems(names, (dialog, which) -> open.accept(volumes.get(which))).show();
        if (activity instanceof MainActivity main) {
            chooser.getListView().setOnItemLongClickListener((list, item, which, id) -> {
                chooser.dismiss();
                main.usbActions(volumes.get(which));
                return true;
            });
        }
    }

    private static LinearLayout group(Activity activity) {
        LinearLayout group = Ui.column(activity);
        decorateGroup(activity, group);
        return group;
    }

    private static void decorateGroup(Activity activity, View group) {
        GradientDrawable background = Ui.material.card(activity, card(), SettingsDesign.radius(16));
        if (Ui.material == ThemeMaterial.FROST) background.setAlpha(192);
        group.setBackground(background);
        group.setClipToOutline(true);
    }

    private static RippleDrawable ripple(Activity activity, int color, int radius) {
        return new RippleDrawable(ColorStateList.valueOf((Ui.ACCENT & 0x00ffffff) | 0x24000000),
                Ui.background(color, Ui.dp(activity, radius)), Ui.background(Color.WHITE, Ui.dp(activity, radius)));
    }

    private static TextView section(Activity activity, String title, boolean roomy) {
        TextView text = Ui.chromeLabel(activity, title, 12, Ui.material == ThemeMaterial.CLASSIC ? Ui.MUTED : Ui.ACCENT);
        text.setTypeface(null, Typeface.BOLD);
        text.setPadding(Ui.dp(activity, 4), Ui.dp(activity, roomy ? 12 : 8), 0, Ui.dp(activity, roomy ? 8 : 5));
        if (Build.VERSION.SDK_INT >= 28) text.setAccessibilityHeading(true);
        return text;
    }

    private static void divider(Activity activity, LinearLayout parent) {
        View line = new View(activity);
        line.setBackgroundColor(Ui.blend(card(), Ui.MUTED, .13f));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, Math.max(1, Ui.dp(activity, 1)));
        params.setMarginStart(Ui.dp(activity, 60));
        params.setMarginEnd(Ui.dp(activity, 12));
        parent.addView(line, params);
    }

    private static ImageView icon(Activity activity, int drawable) {
        ImageView icon = Ui.image(activity, drawable, Ui.ACCENT);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        GradientDrawable badge = Ui.background(accentTint(), Ui.dp(activity, SettingsDesign.radius(10)));
        if (Ui.material != ThemeMaterial.CLASSIC) {
            badge.setStroke(Math.max(1, Ui.dp(activity, 1)), Ui.blend(accentTint(), Ui.ACCENT, .22f));
        }
        icon.setBackground(badge);
        icon.setPadding(Ui.dp(activity, 8), Ui.dp(activity, 8), Ui.dp(activity, 8), Ui.dp(activity, 8));
        return icon;
    }

    private static LinearLayout row(Activity activity, String name, int drawable, View detail, Runnable action) {
        LinearLayout row = Ui.row(activity);
        row.setMinimumHeight(Ui.dp(activity, 48));
        row.setPaddingRelative(Ui.dp(activity, 14), Ui.dp(activity, 7), Ui.dp(activity, 12), Ui.dp(activity, 7));
        row.addView(icon(activity, drawable), size(activity, 34, 34));
        LinearLayout labels = Ui.column(activity);
        labels.setPaddingRelative(Ui.dp(activity, 12), 0, 0, 0);
        TextView label = Ui.chromeLabel(activity, name, 15, Ui.TEXT);
        label.setTypeface(null, Typeface.BOLD);
        label.setSingleLine();
        label.setEllipsize(android.text.TextUtils.TruncateAt.END);
        labels.addView(label);
        if (detail != null) labels.addView(detail);
        row.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
        ImageView next = Ui.image(activity, R.drawable.ic_back, Ui.MUTED);
        next.setRotation(180);
        next.setAlpha(.65f);
        next.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams params = size(activity, 16, 16);
        params.setMarginStart(Ui.dp(activity, 6));
        row.addView(next, params);
        row.setBackground(ripple(activity, Color.TRANSPARENT, 0));
        row.setFocusable(true);
        row.setOnClickListener(v -> action.run());
        return row;
    }

    private static LinearLayout storageRow(Activity activity, String title, File file, int drawable,
                                           Dialog dialog, Runnable action) {
        LinearLayout detail = Ui.column(activity);
        ProgressBar capacity = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        capacity.setProgressTintList(ColorStateList.valueOf(Ui.ACCENT));
        capacity.setProgressBackgroundTintList(ColorStateList.valueOf(accentTint()));
        capacity.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams track = new LinearLayout.LayoutParams(-1, Ui.dp(activity, 4));
        track.topMargin = Ui.dp(activity, 3);
        detail.addView(capacity, track);
        TextView value = Ui.chromeSingle(activity, "读取容量…", 11, Ui.MUTED);
        detail.addView(value);
        LinearLayout row = row(activity, title, drawable, detail, () -> { dialog.dismiss(); action.run(); });
        if (file == null) {
            capacity.setVisibility(View.GONE);
            value.setText("点按选择或授权目录");
        } else {
            loadCapacity(activity, row, file, dialog, value, capacity);
        }
        return row;
    }

    private static void loadCapacity(Activity activity, View row, File file, Dialog dialog, TextView value, ProgressBar capacity) {
        Tasks.IO.execute(() -> {
            StorageNavigation.Capacity volume = StorageNavigation.Capacity.read(file);
            long space = volume.total(), available = volume.available();
            activity.runOnUiThread(() -> {
                if (!dialog.isShowing() || row.getParent() == null) return;
                long used = Math.max(0, space - available);
                capacity.setProgress(space == 0 ? 0 : (int) Math.min(100, (double) used * 100 / space));
                value.setText(space == 0 ? "容量不可用" : FileStore.size(available) + " 可用 / 共 " + FileStore.size(space));
            });
        });
    }

    private static LinearLayout.LayoutParams size(Activity activity, int width, int height) {
        return new LinearLayout.LayoutParams(Ui.dp(activity, width), Ui.dp(activity, height));
    }

    private NavigationDrawer() { }
}
