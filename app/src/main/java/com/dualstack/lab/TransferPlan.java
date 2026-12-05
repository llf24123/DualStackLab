package com.dualstack.lab;

import android.app.*;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.function.Consumer;

/** Resolve all choices before starting; merging expands only directories that already exist. */
final class TransferPlan {
    record Item(FileStore.Node source, FileStore.Node parent, FileStore.ConflictPolicy policy,
                FileStore.Node existing, String expected) { }
    final List<Item> items = new ArrayList<>();
    final Map<String, Set<String>> directoryNames = new HashMap<>();
    final List<FileStore.Node> merged = new ArrayList<>();
    final Set<String> skipped = new HashSet<>();
    final Map<String, FileStore.Node> published = new LinkedHashMap<>();
    final Map<String, FileStore.OutputVersion> versions = new HashMap<>();
    final Map<String, String> archiveRevisions = new HashMap<>();
    final Set<String> removedArchives = new HashSet<>();
    final Set<String> removedSources = new HashSet<>();
    final Set<String> settled = new HashSet<>();
    final Map<String, FileStore.MoveMembers> moveMembers = new HashMap<>();
    int retainedSourceDirectories, retainedEmptyDirectories;
    static final class Incomplete extends IOException {
        final TransferPlan plan;
        Incomplete(TransferPlan plan, Exception cause) {
            super("已写入 " + plan.published.size() + " 项，操作未完成。重试会校验并复用已写入的文件。\n" + cause.getMessage(), cause); this.plan = plan;
        }
    }
    private record Pending(FileStore.Node source, FileStore.Node parent, FileStore.Node existing, int depth) { }
    static void resolve(Activity activity, FileStore store, List<FileStore.Node> sources, FileStore.Node parent, boolean move, Consumer<TransferPlan> ready) {
        new Resolver(activity, store, move, ready).start(sources, parent);
    }
    private static final class Resolver {
        final Activity activity; final FileStore store; final Consumer<TransferPlan> ready;
        final TransferPlan plan = new TransferPlan(); final Deque<Pending> pending = new ArrayDeque<>();
        final Set<String> visited = new HashSet<>();
        final Map<String, Map<String, FileStore.Node>> reserved = new HashMap<>();
        FileStore.ConflictPolicy allFiles, allDirectories;
        final boolean move;
        boolean mergeAll, cancelled;
        Resolver(Activity activity, FileStore store, boolean move, Consumer<TransferPlan> ready) {
            this.activity = activity; this.store = store; this.move = move; this.ready = ready;
        }
        void start(List<FileStore.Node> sources, FileStore.Node parent) {
            Tasks.run(activity, Tasks.BROWSE, () -> collect(sources, parent, 0), entries -> { pending.addAll(entries); next(); }, this::failed);
        }
        List<Pending> collect(List<FileStore.Node> sources, FileStore.Node parent, int depth) throws IOException {
            if (depth > 128) throw new IOException("合并目录层级超过 128 层");
            Map<String, FileStore.Node> existing = new HashMap<>(); for (var child : store.list(parent)) existing.put(child.name, child);
            plan.directoryNames.put(parent.key(), new HashSet<>(existing.keySet()));
            List<Pending> list = new ArrayList<>(); for (var source : sources) list.add(new Pending(source, parent, existing.get(source.name), depth)); return list;
        }
        void next() {
            if (cancelled || activity.isFinishing() || activity.isDestroyed()) return;
            while (!pending.isEmpty()) {
                Pending p = pending.peek();
                FileStore.Node prior = reserved.getOrDefault(p.parent.key(), Collections.emptyMap()).get(p.source.name);
                if (prior != null) {
                    pending.removeFirst();
                    FileStore.ConflictPolicy all = p.source.directory || prior.directory ? allDirectories : allFiles;
                    if (all == FileStore.ConflictPolicy.SKIP) { plan.skipped.add(p.source.key()); continue; }
                    if (all == FileStore.ConflictPolicy.KEEP_BOTH) {
                        plan.items.add(new Item(p.source, p.parent, all, null, null));
                        continue;
                    }
                    showIncoming(p, prior);
                    return;
                }
                if (p.existing == null) { pending.removeFirst(); add(p, FileStore.ConflictPolicy.KEEP_BOTH, null); }
                else if ((p.source.directory || p.existing.directory ? allDirectories : allFiles) == FileStore.ConflictPolicy.SKIP
                        && !(p.source.directory && p.existing.directory && mergeAll)) {
                    pending.removeFirst(); plan.skipped.add(p.source.key());
                } else break;
            }
            if (pending.isEmpty()) { ready.accept(plan); return; }
            Pending p = pending.removeFirst();
            boolean dirs = p.source.directory && p.existing.directory;
            FileStore.ConflictPolicy all = p.source.directory || p.existing.directory ? allDirectories : allFiles;
            if (dirs && mergeAll) { merge(p); return; }
            if (all != null && (all != FileStore.ConflictPolicy.OVERWRITE || !p.source.directory && !p.existing.directory)) { choose(p, all); return; }
            Tasks.run(activity, Tasks.BROWSE, () -> store.identity(p.existing), expected -> show(p, expected, dirs), this::failed);
        }
        void show(Pending p, String expected, boolean dirs) {
            conflictDialog(p, p.existing, false, expected, dirs);
        }
        private void conflictDialog(Pending p, FileStore.Node other, boolean incoming, String expected, boolean dirs) {
            String verb = move ? "移动" : "复制";
            boolean folder = p.source.directory || other.directory;
            String title = incoming ? "本批次有同名项目" : dirs ? "目录已存在" : folder ? "同名项目已存在" : "文件已存在";
            var builder = MaterialDialogs.transfer(activity, title);
            Context c = builder.getContext();
            LinearLayout body = Ui.column(c);
            int inset = Ui.dp(c, 24);
            body.setPadding(inset, Ui.dp(c, 8), inset, 0);
            body.addView(Ui.text(c, p.source.name, 18, Ui.TEXT));
            TextView metadata = Ui.text(c, "待写入项: " + summary(p.source) + "\n"
                    + (incoming ? "同批来源: " : "已存在项: ") + summary(other), 14, Ui.MUTED);
            metadata.setPadding(0, Ui.dp(c, 8), 0, Ui.dp(c, 10));
            body.addView(metadata);
            RadioGroup choices = new RadioGroup(c);
            body.addView(choices);
            RadioButton replace = null;
            if (!incoming && (dirs || !p.source.directory && !other.directory))
                replace = option(choices, dirs ? "合并目录" : verb + "并替换", dirs ? "合并" : "覆盖");
            RadioButton skip = option(choices, p.source.directory ? "跳过该目录" : "跳过该文件", "跳过");
            RadioButton keep = option(choices, verb + (folder ? "但保留两项" : "但保留两个文件"), "另存");
            choices.check(replace != null ? replace.getId() : keep.getId());
            CheckBox all = new CheckBox(c);
            styleChoice(all, "为后续冲突执行相同操作"); body.addView(all);
            ScrollView scroll = new ScrollView(c); scroll.addView(body);
            builder.setView(scroll)
                    .setNegativeButton("取消", (d,w) -> cancelled = true).setOnCancelListener(d -> cancelled = true)
                    .setPositiveButton("确定", (d,w) -> {
                        int checked = choices.getCheckedRadioButtonId();
                        if (dirs && checked != skip.getId() && checked != keep.getId()) {
                            if (all.isChecked()) { mergeAll = true; allDirectories = null; }
                            merge(p); return;
                        }
                        var policy = checked == skip.getId() ? FileStore.ConflictPolicy.SKIP
                                : checked == keep.getId() ? FileStore.ConflictPolicy.KEEP_BOTH : FileStore.ConflictPolicy.OVERWRITE;
                        if (all.isChecked()) {
                            if (folder) { allDirectories = policy; mergeAll = false; } else allFiles = policy;
                        }
                        if (policy == FileStore.ConflictPolicy.SKIP) plan.skipped.add(p.source.key());
                        else if (incoming) plan.items.add(new Item(p.source, p.parent, policy, null, null));
                        else add(p, policy, expected);
                        next();
                    });
            boolean preview = ConflictPreview.supports(p.source, other);
            if (preview) builder.setNeutralButton("预览差异", null);
            AlertDialog dialog = builder.show();
            if (preview) {
                Button button = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
                button.setContentDescription("同名处理 预览差异");
                button.setOnClickListener(v -> ConflictPreview.show(activity, store, p.source, other, incoming ? "先加入的来源" : "目标"));
            }
        }
        private RadioButton option(RadioGroup choices, String label, String description) {
            RadioButton button = new RadioButton(choices.getContext());
            button.setId(android.view.View.generateViewId());
            styleChoice(button, label);
            button.setContentDescription("同名处理 " + description);
            choices.addView(button, new RadioGroup.LayoutParams(RadioGroup.LayoutParams.MATCH_PARENT,
                    RadioGroup.LayoutParams.WRAP_CONTENT));
            return button;
        }
        private static void styleChoice(CompoundButton button, String label) {
            Context c = button.getContext();
            button.setText(label);
            Ui.chromeText(button, Ui.TEXT);
            button.setMinHeight(Ui.dp(c, 48));
            int[] checked = {android.R.attr.state_checked};
            button.setButtonTintList(new ColorStateList(new int[][]{checked, new int[0]}, new int[]{Ui.ACCENT, Ui.MUTED}));
            int radius = Ui.dp(c, Ui.material.cardRadius(12));
            StateListDrawable fill = new StateListDrawable();
            if (Ui.material != ThemeMaterial.CLASSIC && button instanceof RadioButton) {
                int tint = (Ui.ACCENT & 0x00ffffff) | (Ui.dark ? 0x38000000 : 0x20000000);
                fill.addState(checked, Ui.background(tint, radius));
            }
            fill.addState(new int[0], Ui.background(Color.TRANSPARENT, radius));
            button.setBackground(new RippleDrawable(ColorStateList.valueOf(Ui.rippleColor()), fill, Ui.background(Color.WHITE, radius)));
        }
        private static String summary(FileStore.Node node) {
            String date = node.modified > 0 ? new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                    .format(new Date(node.modified)) : "日期未知";
            if (node.directory) return date + " · 目录";
            if (node.size < 0) return date + " · 大小未知";
            if (node.size < 1024) return date + " · " + node.size + " B";
            String[] units = {"KB", "MB", "GB", "TB", "PB", "EB"};
            double size = node.size / 1024d; int unit = 0;
            while (size >= 1024 && unit + 1 < units.length) { size /= 1024; unit++; }
            return date + " · " + String.format(Locale.getDefault(), "%.2f %s", size, units[unit]);
        }
        void choose(Pending p, FileStore.ConflictPolicy policy) {
            if (policy == FileStore.ConflictPolicy.SKIP) { plan.skipped.add(p.source.key()); next(); return; }
            Tasks.run(activity, Tasks.BROWSE, () -> store.identity(p.existing), expected -> { add(p, policy, expected); next(); }, this::failed);
        }
        void add(Pending p, FileStore.ConflictPolicy policy, String expected) {
            plan.items.add(new Item(p.source, p.parent, policy, p.existing, expected));
            if (p.existing == null || policy == FileStore.ConflictPolicy.OVERWRITE)
                reserved.computeIfAbsent(p.parent.key(), k -> new HashMap<>()).put(p.source.name, p.source);
        }
        void showIncoming(Pending p, FileStore.Node prior) {
            conflictDialog(p, prior, true, null, false);
        }
        void merge(Pending p) {
            Tasks.run(activity, Tasks.BROWSE, () -> {
                if (!visited.add(p.source.key())) throw new IOException("检测到重复合并目录");
                if (p.source.file != null && java.nio.file.Files.isSymbolicLink(p.source.file.toPath())) throw new IOException("符号链接目录不能合并");
                store.validateCopy(p.source, p.existing);
                return collect(store.list(p.source), p.existing, p.depth + 1);
            }, entries -> { plan.merged.add(p.source); for (int i = entries.size() - 1; i >= 0; i--) pending.addFirst(entries.get(i)); next(); }, this::failed);
        }
        void failed(Exception error) { cancelled = true; Tasks.showError(activity, error); }
    }
}
