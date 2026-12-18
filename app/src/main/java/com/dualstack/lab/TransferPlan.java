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
    // The every-day path and the conflict dialog produce the same executable plan.
    static TransferPlan batch(Collection<FileStore.Node> sources, FileStore.Node parent,
                              FileStore.ConflictPolicy policy, Set<String> existing) {
        TransferPlan plan = new TransferPlan();
        for (FileStore.Node source : new ArrayList<>(sources)) plan.items.add(new Item(source, parent, policy, null, null));
        if (existing != null) plan.directoryNames.put(parent.key(), new HashSet<>(existing));
        return plan;
    }
    final List<Item> items = new ArrayList<>();
    final Map<String, Set<String>> directoryNames = new HashMap<>();
    final List<FileStore.Node> merged = new ArrayList<>();
    final Map<FileStore.Node, String> mergedTargets = new LinkedHashMap<>();
    final Set<String> skipped = new HashSet<>();
    final Map<String, FileStore.Node> published = new LinkedHashMap<>();
    final Map<String, FileStore.OutputVersion> versions = new HashMap<>();
    final Map<String, String> archiveRevisions = new HashMap<>();
    final Map<String, String> committedArchives = new HashMap<>();
    final Map<String, String> directoryGuards = new HashMap<>();
    String previousLog;
    FileStore.ArchiveMoveRecovery archiveMove;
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
    private record Pending(FileStore.Node source, FileStore.Node parent, FileStore.Node existing, int depth, boolean self) { }
    static void resolve(Activity activity, FileStore store, List<FileStore.Node> sources, FileStore.Node parent, boolean move, Consumer<TransferPlan> ready) {
        resolve(activity, store, sources, parent, move, ready, e -> Tasks.showError(activity, e), () -> {});
    }
    static void resolve(Activity activity, FileStore store, List<FileStore.Node> sources, FileStore.Node parent,
                        boolean move, Consumer<TransferPlan> ready, Consumer<Exception> failed, Runnable cancel) {
        new Resolver(activity, store, move, ready, failed, cancel).start(sources, parent);
    }
    private static final class Resolver {
        final Activity activity; final FileStore store; final Consumer<TransferPlan> ready;
        final Consumer<Exception> onFailure;
        final Runnable onCancel;
        final TransferPlan plan = new TransferPlan(); final Deque<Pending> pending = new ArrayDeque<>();
        final Set<String> visited = new HashSet<>();
        final Map<String, Map<String, FileStore.Node>> reserved = new HashMap<>();
        final ConflictRules rules = new ConflictRules();
        final boolean move;
        boolean cancelled;
        Resolver(Activity activity, FileStore store, boolean move, Consumer<TransferPlan> ready,
                 Consumer<Exception> failed, Runnable cancel) {
            this.onFailure = failed; this.onCancel = cancel;
            this.activity = activity; this.store = store; this.move = move; this.ready = ready;
        }
        void start(List<FileStore.Node> sources, FileStore.Node parent) {
            Tasks.run(activity, Tasks.BROWSE, () -> collect(sources, parent, 0), entries -> { pending.addAll(entries); next(); }, this::failed);
        }
        List<Pending> collect(List<FileStore.Node> sources, FileStore.Node parent, int depth) throws IOException {
            if (depth > 128) throw new IOException("合并目录层级超过 128 层");
            Map<String, FileStore.Node> existing = new HashMap<>();
            for (var child : store.list(parent))
                if (existing.put(child.name, child) != null)
                    throw new IOException("目标目录内有多个同名项目，无法确定覆盖对象：" + child.name);
            plan.directoryNames.put(parent.key(), new HashSet<>(existing.keySet()));
            List<Pending> list = new ArrayList<>();
            for (var source : sources) {
                FileStore.Node other = existing.get(source.name);
                boolean self = other != null && !RemoteMount.isRemote(source) && !RemoteMount.isRemote(other)
                        && store.sameStorageObject(source, other);
                list.add(new Pending(source, parent, other, depth, self));
            }
            return list;
        }
        void next() {
            if (cancelled || activity.isFinishing() || activity.isDestroyed()) return;
            while (!pending.isEmpty()) {
                Pending p = pending.removeFirst();
                FileStore.Node prior = reserved.getOrDefault(p.parent.key(), Collections.emptyMap()).get(p.source.name);
                FileStore.Node other = prior != null ? prior : p.existing;
                if (other == null) {
                    add(p, FileStore.ConflictPolicy.KEEP_BOTH, null);
                    continue;
                }
                switch (rules.next(p.source.directory, other.directory, prior != null || p.self)) {
                    case SKIP -> plan.skipped.add(p.source.key());
                    case KEEP_BOTH -> {
                        if (prior == null) add(p, FileStore.ConflictPolicy.KEEP_BOTH, null);
                        else plan.items.add(new Item(p.source, p.parent, FileStore.ConflictPolicy.KEEP_BOTH, null, null));
                    }
                    case MERGE -> { merge(p); return; }
                    case OVERWRITE -> { confirmOverwrite(p); return; }
                    case ASK -> {
                        if (prior != null) showIncoming(p, prior);
                        else askExisting(p);
                        return;
                    }
                }
            }
            ready.accept(plan);
        }
        private void askExisting(Pending p) {
            if (p.self) {
                conflictDialog(p, p.existing, false, null, false, false);
                return;
            }
            boolean dirs = p.source.directory && p.existing.directory;
            Tasks.run(activity, Tasks.BROWSE, () -> {
                boolean resumable = dirs && !move && RemoteMount.owns(p.existing.uri)
                        && RemoteMount.get(p.existing.uri).canResume(p.source, p.existing);
                String version = !dirs && !p.source.directory && !p.existing.directory && !RemoteMount.owns(p.existing.uri)
                        ? store.transferTargetVersion(p.existing, move) : null;
                return new Existing(version, resumable);
            }, info -> conflictDialog(p, p.existing, false, info.identity(), dirs, info.resumable()), this::failed);
        }
        private record Existing(String identity, boolean resumable) {}
        private void conflictDialog(Pending p, FileStore.Node other, boolean incoming, String expected, boolean dirs, boolean resumable) {
            String verb = move ? "移动" : "复制";
            boolean folder = p.source.directory || other.directory;
            String title = incoming ? "本批次有同名项目" : p.self ? "来源与目标相同" : dirs ? "目录已存在" : folder ? "同名项目已存在" : "文件已存在";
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
            if (!incoming && !p.self && (dirs || !p.source.directory && !other.directory))
                replace = option(choices, dirs ? "合并目录" : verb + "并替换", dirs ? "合并" : "覆盖");
            RadioButton resume = resumable ? option(choices, "继续未完成的上传", "继续上传") : null;
            RadioButton skip = option(choices, p.source.directory ? "跳过该目录" : "跳过该文件", "跳过");
            RadioButton keep = option(choices, verb + (folder ? "但保留两项" : "但保留两个文件"), "另存");
            choices.check(resume != null ? resume.getId() : replace != null ? replace.getId() : keep.getId());
            CheckBox all = new CheckBox(c);
            styleChoice(all, "为后续冲突执行相同操作"); body.addView(all);
            if (resume != null) {
                all.setEnabled(choices.getCheckedRadioButtonId() != resume.getId());
                choices.setOnCheckedChangeListener((group, selected) -> all.setEnabled(selected != resume.getId()));
            }
            ScrollView scroll = new ScrollView(c); scroll.addView(body);
            builder.setView(scroll)
                    .setNegativeButton("取消", (d,w) -> cancel()).setOnCancelListener(d -> cancel())
                    .setPositiveButton("确定", (d,w) -> {
                        int checked = choices.getCheckedRadioButtonId();
                        if (resume != null && checked == resume.getId()) {
                            add(p, FileStore.ConflictPolicy.RESUME_UPLOAD, p.existing.key()); next(); return;
                        }
                        if (dirs && checked != skip.getId() && checked != keep.getId()) {
                            if (all.isChecked()) rules.remember(ConflictRules.Decision.MERGE);
                            merge(p); return;
                        }
                        var policy = checked == skip.getId() ? FileStore.ConflictPolicy.SKIP
                                : checked == keep.getId() ? FileStore.ConflictPolicy.KEEP_BOTH : FileStore.ConflictPolicy.OVERWRITE;
                        if (all.isChecked()) rules.remember(switch (policy) {
                            case SKIP -> ConflictRules.Decision.SKIP;
                            case KEEP_BOTH -> ConflictRules.Decision.KEEP_BOTH;
                            case OVERWRITE -> ConflictRules.Decision.OVERWRITE;
                            case RESUME_UPLOAD -> throw new IllegalStateException("Resume must be explicit");
                        });
                        if (policy == FileStore.ConflictPolicy.SKIP) plan.skipped.add(p.source.key());
                        else if (incoming) plan.items.add(new Item(p.source, p.parent, policy, null, null));
                        else if (policy == FileStore.ConflictPolicy.OVERWRITE && expected == null) { confirmOverwrite(p); return; }
                        else add(p, policy, policy == FileStore.ConflictPolicy.OVERWRITE ? expected : null);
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
        void confirmOverwrite(Pending p) {
            Tasks.run(activity, Tasks.BROWSE, () -> store.transferTargetVersion(p.existing, move), expected -> {
                add(p, FileStore.ConflictPolicy.OVERWRITE, expected); next();
            }, this::failed);
        }
        void add(Pending p, FileStore.ConflictPolicy policy, String expected) {
            plan.items.add(new Item(p.source, p.parent, policy,
                    policy == FileStore.ConflictPolicy.KEEP_BOTH ? null : p.existing, expected));
            if (p.existing == null || policy == FileStore.ConflictPolicy.OVERWRITE || policy == FileStore.ConflictPolicy.RESUME_UPLOAD)
                reserved.computeIfAbsent(p.parent.key(), k -> new HashMap<>()).put(p.source.name, p.source);
        }
        void showIncoming(Pending p, FileStore.Node prior) {
            conflictDialog(p, prior, true, null, false, false);
        }
        void merge(Pending p) {
            Tasks.run(activity, Tasks.BROWSE, () -> {
                if (!visited.add(p.source.key() + "\n" + p.existing.key())) throw new IOException("检测到重复合并目录");
                plan.mergedTargets.put(p.existing, store.transferDirectoryIdentity(p.existing));
                if (p.source.file != null && java.nio.file.Files.isSymbolicLink(p.source.file.toPath())) throw new IOException("符号链接目录不能合并");
                store.validateCopy(p.source, p.existing);
                return collect(store.list(p.source), p.existing, p.depth + 1);
            }, entries -> { plan.merged.add(p.source); for (int i = entries.size() - 1; i >= 0; i--) pending.addFirst(entries.get(i)); next(); }, this::failed);
        }
        void cancel() { if (!cancelled) { cancelled = true; onCancel.run(); } }
        void failed(Exception error) { if (!cancelled) { cancelled = true; onFailure.accept(error); } }
    }
}
