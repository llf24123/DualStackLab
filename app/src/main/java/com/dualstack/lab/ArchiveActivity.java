package com.dualstack.lab;

import android.app.*;
import android.content.*;
import android.graphics.Color;
import android.net.Uri;
import android.os.*;
import android.widget.*;
import android.view.*;
import com.reandroid.arsc.chunk.xml.ResXmlDocument;
import org.jf.dexlib2.*;
import org.jf.dexlib2.iface.*;
import org.jf.baksmali.*;
import java.io.*;
import java.nio.file.Files;
import java.util.*;
import java.util.zip.*;

public class ArchiveActivity extends LabActivity {
    private static final int IMPORT = 301, OUTPUT = 302, EDIT = 303;
    private FileStore store;
    private FileStore.Node source;
    private File archive;
    private File extractedDexDirectory;
    private final ArchiveWorkspace workspace = new ArchiveWorkspace();
    private boolean archiveReady;
    private FileStore.Node displayedArchive;
    private int pickerRequest;
    private String pickerPrefix, pickerEntry, pickerRevision;
    private Uri pickerResult;
    // A revision belongs to the bytes in archive, never to a later observation of source.
    private final Object workspaceLock = new Object();
    private volatile String sourceRevision;
    private record ClassPreview(File file, String revision, String archivePath) {}
    private String prefix = "", dexEntry;
    private TextView path, summary;
    private ListView list;
    private ElasticRefreshLayout refresh;
    private int reloadGeneration;
    private final List<ArchiveOps.Item> items = new ArrayList<>();
    private BaseAdapter adapter;
    private boolean busy, rawDex, rar, splitZip;
    private final Map<String, File> projects = new HashMap<>();
    private LinearLayout tools, browser;
    private OperationProgressView operationProgress;
    private boolean operationResumed;
    private final Handler operationHandler = new Handler(Looper.getMainLooper());
    private final Runnable extractionTick = this::observeExtraction;
    private static volatile Extraction activeExtraction;
    private static final class Extraction {
        final String sourceKey;
        final Tasks.Progress progress = new Tasks.Progress();
        volatile File result;
        volatile Exception error;
        volatile boolean finished;
        Extraction(String sourceKey) { this.sourceKey = sourceKey; }
    }
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (saved != null) {
            prefix = saved.getString("archivePrefix", "");
            pickerRequest = saved.getInt("archivePicker");
            pickerPrefix = saved.getString("pickerPrefix");
            pickerEntry = saved.getString("pickerEntry");
            pickerRevision = saved.getString("pickerRevision");
            pickerResult = saved.getParcelable("pickerResult");
        }
        store = new FileStore(this); LinearLayout root = Ui.column(this);
        LinearLayout top = Ui.toolbar(this, getIntent().getStringExtra("name"), this::finish);
        View toolButton = Ui.icon(this, R.drawable.ic_more, "APK 工具", Color.WHITE, this::toolMenu);
        top.addView(toolButton, lp(48, 52));
        root.addView(top, lp(-1, 52));
        LinearLayout tabs = Ui.row(this); tabs.setBackgroundColor(Ui.PANEL);
        TextView files = tab("归档", () -> { if (!rawDex) { browser.setVisibility(View.VISIBLE); tools.setVisibility(View.GONE); } });
        TextView apk = tab("APK 工具", () -> { browser.setVisibility(View.GONE); tools.setVisibility(View.VISIBLE); });
        tabs.addView(files, new LinearLayout.LayoutParams(0, dp(48), 1));
        tabs.addView(apk, new LinearLayout.LayoutParams(0, dp(48), 1));
        root.addView(tabs); root.addView(Ui.line(this));
        browser = Ui.column(this); browser.setBackgroundColor(Ui.SURFACE);
        LinearLayout location = Ui.row(this); location.setPadding(dp(10), 0, dp(8), 0);
        location.addView(Ui.icon(this, R.drawable.ic_up, "上级目录", Ui.ACCENT, this::up), lp(48, 48));
        path = Ui.single(this, "/", 12, Ui.TEXT); location.addView(path, new LinearLayout.LayoutParams(0, dp(48), 1));
        browser.addView(location); browser.addView(Ui.line(this));
        list = new ListView(this); list.setDivider(null);
        adapter = new BaseAdapter() {
            public int getCount() { return items.size(); }
            public Object getItem(int n) { return items.get(n); }
            public long getItemId(int n) { return n; }
            public View getView(int n, View reuse, ViewGroup parent) {
                ArchiveOps.Item item = items.get(n);
                ArchiveRow row = reuse == null ? new ArchiveRow() : (ArchiveRow) reuse.getTag();
                FileStore.Node preview = !item.directory()
                        && (MediaKind.of(item.name()) == MediaKind.IMAGE || ApkInstall.isApkName(item.name()))
                        ? FileStore.archiveNode(displayedArchive, item.path(), false, item.size(), item.modified()) : null;
                row.iconBinding.bindEntry(store, preview, FileIconTheme.kind(item.name(), item.directory()), false);
                FileIconTheme.nameWeight(row.name,item.directory());
                if(row.name.getCurrentTextColor()!=Ui.TEXT)row.name.setTextColor(Ui.TEXT);
                if(row.meta.getCurrentTextColor()!=Ui.MUTED)row.meta.setTextColor(Ui.MUTED);
                row.name.setText(item.name()); row.meta.setText(item.directory() ? "目录" : FileStore.size(item.size()));
                return row.row;
            }
        };
        list.setAdapter(adapter);
        refresh = new ElasticRefreshLayout(this, list, list, () -> reload(true));
        browser.addView(refresh, new LinearLayout.LayoutParams(-1, 0, 1));
        summary = Ui.single(this, "读取中…", 11, Ui.MUTED); summary.setPadding(dp(14), 0, dp(12), 0);
        browser.addView(summary, lp(-1, 30));
        LinearLayout commands = Ui.row(this); commands.setBackgroundColor(Ui.SURFACE);
        command(commands, R.drawable.ic_plus, "添加", this::importFile);
        command(commands, R.drawable.ic_folder, "新建", this::newEntry);
        command(commands, R.drawable.ic_download, "解压", () -> extract(prefix));
        command(commands, R.drawable.ic_refresh, "刷新", () -> reload(true));
        browser.addView(Ui.line(this)); browser.addView(commands, lp(-1, 58));
        root.addView(browser, new LinearLayout.LayoutParams(-1, 0, 1));
        tools = Ui.column(this); tools.setBackgroundColor(Ui.SURFACE);
        String[] labels = {"APK 信息与 SHA-256", "查看 / 编辑 AndroidManifest.xml", "编辑 ARSC 资源表",
                "DEX 类浏览", "DEX 反汇编到工作区", "Smali 回编译并写回 DEX", "对齐并签名 APK",
                "仅对齐 APK", "验证 APK 签名", "制作共存 APK", "导出当前归档"};
        int[] icons = {R.drawable.ic_package, R.drawable.ic_edit, R.drawable.ic_file, R.drawable.ic_search,
                R.drawable.ic_download, R.drawable.ic_save, R.drawable.ic_check, R.drawable.ic_refresh,
                R.drawable.ic_check, R.drawable.ic_copy, R.drawable.ic_download};
        for (int i = 0; i < labels.length; i++) {
            final int action = i;
            LinearLayout row = Ui.row(this); row.setPadding(dp(12), 0, dp(16), 0); row.setBackground(Ui.ripple(Ui.SURFACE));
            row.addView(Ui.image(this, icons[i], Ui.ACCENT), lp(36, 44));
            TextView toolLabel = Ui.text(this, labels[i], 14, Ui.TEXT);
            toolLabel.setMinHeight(dp(48)); toolLabel.setPadding(0, dp(6), 0, dp(6));
            row.addView(toolLabel, new LinearLayout.LayoutParams(0, -2, 1));
            row.setOnClickListener(v -> tool(action)); tools.addView(row); tools.addView(Ui.line(this));
        }
        ScrollView scroll = new ScrollView(this); scroll.setFillViewport(true); scroll.addView(tools);
        tools.setVisibility(View.GONE);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        operationProgress = new OperationProgressView(this); root.addView(operationProgress);
        scroll.setVisibility(View.GONE);
        apk.setOnClickListener(v -> { browser.setVisibility(View.GONE); scroll.setVisibility(View.VISIBLE); tools.setVisibility(View.VISIBLE); });
        files.setOnClickListener(v -> { if (!rawDex) { browser.setVisibility(View.VISIBLE); scroll.setVisibility(View.GONE); } });
        list.setOnItemClickListener((p, v, pos, id) -> {
            ArchiveOps.Item item = items.get(pos);
            if (item.directory()) { prefix = item.path(); reload(); } else open(item);
        });
        list.setOnItemLongClickListener((p, v, pos, id) -> { itemMenu(items.get(pos)); return true; });
        Ui.install(this, root);
        runWorkspace(() -> {
            source = store.fromIntent(getIntent()); rawDex = source.name.toLowerCase(Locale.ROOT).endsWith(".dex");
            if (source.name.toLowerCase(Locale.ROOT).endsWith(".arsc")) {
                synchronized (workspaceLock) { sourceRevision = store.fingerprint(source); }
                return null;
            }
            File dir = workspace.create(getCacheDir());
            File copy = new File(dir, source.name.replace('/', '_'));
            synchronized (workspaceLock) {
                sourceRevision = copySource(copy, false, "");
                archive = copy;
            }
            return copy;
        }, copy -> {
            if (copy == null) {
                Intent i = new Intent(this, EditorActivity.class); source.put(i); i.putExtra("mode", "arsc-file");
                i.putExtra("sourceRevision", sourceRevision);
                startActivity(i); finish(); return;
            }
            try { splitZip=ArchiveOps.isSplitZip(copy); } catch(IOException error) { Tasks.showError(this,error);finish();return; }
            rar = ArchiveOps.isRar(copy) || ArchiveFormats.supported(copy) || splitZip;
            if (rar) {
                apk.setVisibility(View.GONE); toolButton.setVisibility(View.GONE);
                commands.getChildAt(0).setVisibility(View.GONE);
                commands.getChildAt(1).setVisibility(View.GONE);
            }
            if (rawDex) {
                browser.setVisibility(View.GONE); scroll.setVisibility(View.VISIBLE); tools.setVisibility(View.VISIBLE); dexEntry = "";
                dexBrowser("");
            } else reload();
            archiveReady = true;
            observeExtraction();
            finishPicker();
        }, error -> { workspace.close(); Tasks.showError(this, error); });
    }
    private <T> void runWorkspace(Tasks.Job<T> work, Tasks.Done<T> done) {
        runWorkspace(work, done, error -> Tasks.showError(this, error));
    }
    private <T> void runWorkspace(Tasks.Job<T> work, Tasks.Done<T> done, Tasks.Done<Exception> failed) {
        Tasks.run(this, workspace, work, done, failed);
    }
    @Override protected void onDestroy() {
        operationHandler.removeCallbacks(extractionTick);
        if (operationProgress != null) operationProgress.clear();
        workspace.close();
        super.onDestroy();
    }
    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("archivePrefix", prefix);
        state.putInt("archivePicker", pickerRequest);
        state.putString("pickerPrefix", pickerPrefix);
        state.putString("pickerEntry", pickerEntry);
        state.putString("pickerRevision", pickerRevision);
        state.putParcelable("pickerResult", pickerResult);
    }
    private final class ArchiveRow {
        final LinearLayout row = Ui.row(ArchiveActivity.this);
        final ImageView icon = Ui.image(ArchiveActivity.this, R.drawable.ic_file, Color.WHITE);
        final TextView name = Ui.single(ArchiveActivity.this, "", 14, Ui.TEXT);
        final TextView meta = Ui.single(ArchiveActivity.this, "", 11, Ui.MUTED);
        final android.graphics.drawable.GradientDrawable background = Ui.background(Ui.ICON_BG, dp(5));
        final FileIconTheme.Binding iconBinding = new FileIconTheme.Binding(icon,background,6,5);
        ArchiveRow() {
            row.setTag(this); row.setPadding(dp(14), dp(5), dp(14), dp(5));
            row.setLayoutParams(new AbsListView.LayoutParams(-1, Math.max(dp(58), scaled(42) + dp(10))));
            row.addView(icon, lp(34, 36));
            LinearLayout text = Ui.column(ArchiveActivity.this);
            text.addView(name, new LinearLayout.LayoutParams(-1, scaled(25)));
            text.addView(meta, new LinearLayout.LayoutParams(-1, scaled(17)));
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, -2, 1); p.leftMargin = dp(12); row.addView(text, p);
        }
    }
    @Override protected void onPaletteChanged() {
        if(adapter!=null)adapter.notifyDataSetChanged();
        if (refresh != null) refresh.edge.invalidate();
    }
    private int dp(int n) { return Ui.dp(this, n); }
    private int scaled(int n) { return Math.round(dp(n) * Math.max(1f, getResources().getConfiguration().fontScale)); }
    private LinearLayout.LayoutParams lp(int w, int h) {
        return new LinearLayout.LayoutParams(w < 0 ? w : dp(w), h < 0 ? h : dp(h));
    }
    private TextView tab(String text, Runnable task) {
        TextView v = Ui.text(this, text, 13, Ui.ACCENT); v.setGravity(Gravity.CENTER); v.setBackground(Ui.ripple(Ui.PANEL));
        v.setOnClickListener(x -> task.run()); return v;
    }
    private void command(LinearLayout bar, int icon, String text, Runnable task) {
        bar.addView(Ui.command(this, icon, text, task), new LinearLayout.LayoutParams(0, -1, 1));
    }
    /** Caller holds workspaceLock; publish only bytes observed under one stable source revision. */
    private String copySource(File destination, boolean validate, String current) throws IOException {
        File staging = Files.createTempDirectory(destination.getParentFile().toPath(), "source-").toFile();
        File staged = new File(staging,destination.getName());
        try {
            String before = ArchiveCopies.copy(store, source, staged, () -> false, () -> {
                if (validate && !rawDex) ArchiveOps.list(staged, current);
            });
            if(ArchiveOps.isSplitZip(staged))try(net.lingala.zip4j.ZipFile zip=new net.lingala.zip4j.ZipFile(staged)) {
                for(File part:zip.getSplitZipFiles())if(!part.equals(staged))FileStore.replace(part,new File(destination.getParentFile(),part.getName()));
            }
            FileStore.replace(staged, destination);
            ArchiveOps.forget(destination);
            if (source.file != null) ArchiveOps.copyPassword(source.file, destination);
            return before;
        } finally {
            ArchiveOps.clearPassword(staged); ArchiveOps.forget(staged);
            try(var paths=Files.walk(staging.toPath())){for(var p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}
            catch(IOException cleanup){android.util.Log.w("ArchiveActivity","清理归档临时文件失败",cleanup);}
        }
    }
    private IOException revisionConflict() {
        return new IOException("原文件已变化或工作副本已失效，请刷新或重新打开后再修改；旧工作区不会自动合并");
    }
    private void requireRevision() throws IOException {
        if (sourceRevision == null || !sourceRevision.equals(store.fingerprint(source))) throw revisionConflict();
    }
    private void reload() {
        reload(false);
    }
    private void reload(boolean readSource) {
        if (archive == null || (rawDex && !readSource)) { if (refresh != null) refresh.setRefreshing(false); return; }
        if (readSource && busy) { refresh.setRefreshing(false); return; }
        int token = ++reloadGeneration;
        if (!readSource) refresh.resetPull();
        refresh.setRefreshing(readSource);
        String current = prefix;
        runWorkspace(() -> {
            synchronized (workspaceLock) {
                if (readSource) sourceRevision = copySource(archive, true, current);
                return rawDex ? Collections.<ArchiveOps.Item>emptyList() : ArchiveOps.list(archive, current);
            }
        }, found -> {
            if (token != reloadGeneration || !current.equals(prefix)) return;
            refresh.setRefreshing(false);
            if (readSource) { list.animate().cancel(); list.setAlpha(1f); }
            displayedArchive=new FileStore.Node(archive.getName(),archive,null,false,false,0,0);
            displayedArchive.identity=sourceRevision;
            items.clear(); items.addAll(found); adapter.notifyDataSetChanged();
            path.setText(getString(R.string.archive_path, prefix)); summary.setText(getString(R.string.archive_size, items.size(), FileStore.size(archive.length())));
        }, error -> { if (token == reloadGeneration) { refresh.setRefreshing(false); Tasks.showError(this, error); } });
    }
    private void refreshChangedSource() {
        if (archive == null || busy) return;
        runWorkspace(() -> {
            synchronized (workspaceLock) { return splitZip || !Objects.equals(sourceRevision, store.fingerprint(source)); }
        }, changed -> { if (changed) reload(true); });
    }
    private void up() {
        if (prefix.isEmpty()) return;
        String p = prefix.substring(0, prefix.length() - 1);
        int slash = p.lastIndexOf('/'); prefix = slash < 0 ? "" : p.substring(0, slash + 1); reload();
    }
    private void open(ArchiveOps.Item item) {
        if (PreviewActivity.isImageName(item.name())) {
            FileStore.Node entry = FileStore.archiveNode(source, item.path(), false, item.size(), item.modified());
            Intent preview = new Intent(this, PreviewActivity.class); entry.put(preview);
            preview.putExtra("kind", "image"); startActivity(preview); return;
        }
        if (rar) {
            FileStore.Node entry = FileStore.archiveNode(source, item.path(), false, item.size(), item.modified());
            String name = item.name().toLowerCase(Locale.ROOT);
            String kind = name.matches(".*\\.(png|jpg|jpeg|gif|webp|bmp)$") ? "image"
                    : name.matches(".*\\.(mp3|wav|ogg|m4a|flac|aac)$") ? "audio"
                    : name.matches(".*\\.(mp4|mkv|webm|3gp|avi)$") ? "video"
                    : name.endsWith(".html") || name.endsWith(".htm") ? "html"
                    : name.endsWith(".svg") ? "svg" : null;
            if (kind != null) {
                Intent preview = new Intent(this, PreviewActivity.class); entry.put(preview);
                preview.putExtra("kind", kind); startActivity(preview); return;
            }
            runWorkspace(() -> {
                synchronized (workspaceLock) {
                    if (sourceRevision == null) throw revisionConflict();
                    Intent editor = new Intent(this, EditorActivity.class); entry.put(editor);
                    return editor.putExtra("displayName", item.path()).putExtra("readOnly", true)
                            .putExtra("sourceRevision", sourceRevision);
                }
            }, this::startActivity); return;
        }
        String name = item.name().toLowerCase(Locale.ROOT);
        if (name.endsWith(".dex")) { dexEntry = item.path(); dexBrowser(item.path()); return; }
        if (name.equals("resources.arsc")) { edit(item.path(), "arsc"); return; }
        if (name.endsWith(".xml")) {
            runWorkspace(() -> {
                synchronized (workspaceLock) {
                    boolean binary = ResXmlDocument.isResXmlBlock(ArchiveOps.bytes(archive, item.path(), EditorActivity.LIMIT));
                    return editorIntent(item.path(), binary ? "xml" : null);
                }
            }, this::openEditor); return;
        }
        edit(item.path(), null);
    }
    /** Caller holds workspaceLock so intent metadata describes the selected workspace. */
    private Intent editorIntent(String entry, String mode) throws IOException {
        if (sourceRevision == null) throw revisionConflict();
        Intent i = new Intent(this, EditorActivity.class); source.put(i);
        return i.putExtra("archivePath", archive.getAbsolutePath()).putExtra("archiveEntry", entry)
                .putExtra("displayName", entry).putExtra("mode", mode).putExtra("sourceRevision", sourceRevision);
    }
    private void edit(String entry, String mode) {
        runWorkspace(() -> {
            synchronized (workspaceLock) { return editorIntent(entry, mode); }
        }, this::openEditor);
    }
    private void openEditor(Intent intent) { startActivityForResult(intent, EDIT); }
    private void itemMenu(ArchiveOps.Item item) {
        String[] options = rar ? new String[]{"打开", "解压此项"}
                : new String[]{"打开", "解压此项", "替换资源", "重命名", "删除"};
        MaterialDialogs.builder(this).setTitle(item.name()).setItems(options, (d, n) -> {
                    switch (n) {
                        case 0 -> { if (item.directory()) { prefix = item.path(); reload(); } else open(item); }
                        case 1 -> extract(item.path());
                        case 2 -> {
                            if (item.directory()) { Tasks.toast(this, "请选择文件"); return; }
                            pickImport(item.path());
                        }
                        case 3 -> rename(item);
                        case 4 -> MaterialDialogs.builder(this).setTitle("删除 " + item.name() + "？")
                                .setMessage("将永久删除归档中的此项。")
                                .setNegativeButton("取消", null).setPositiveButton("删除", (x, w) -> change(() -> {
                                    ArchiveOps.rewrite(archive, item.path(), null, Collections.emptyMap()); return true;
                                })).show();
                    }
                }).show();
    }
    private void rename(ArchiveOps.Item item) {
        EditText name = Ui.input(this, "名称"); name.setText(item.name());
        MaterialDialogs.builder(this).setTitle("重命名").setView(name).setNegativeButton("取消", null)
                .setPositiveButton("保存", (d, w) -> {
                    String text = name.getText().toString();
                    change(() -> {
                        FileStore.checkName(text);
                        String to = prefix + text + (item.directory() ? "/" : "");
                        for (ArchiveOps.Item n : ArchiveOps.list(archive, prefix))
                            if (n.path().equals(to)) throw new IOException("同名条目已存在");
                        ArchiveOps.rewrite(archive, item.path(), to, Collections.emptyMap()); return true;
                    });
                }).show();
    }
    private void newEntry() {
        if (rar) { Tasks.toast(this, "此归档格式当前为只读浏览"); return; }
        LinearLayout body = Ui.column(this); EditText name = Ui.input(this, "名称"); body.addView(name);
        CheckBox folder = new CheckBox(this); folder.setText("目录"); body.addView(folder);
        MaterialDialogs.builder(this).setTitle("新建归档条目").setView(body).setNegativeButton("取消", null)
                .setPositiveButton("创建", (d, w) -> {
                    String text = name.getText().toString(); boolean directory = folder.isChecked();
                    change(() -> {
                        FileStore.checkName(text);
                        String entry = prefix + text + (directory ? "/" : "");
                        for (ArchiveOps.Item n : ArchiveOps.list(archive, prefix))
                            if (n.name().equals(text)) throw new IOException("同名条目已存在");
                        Map<String, File> map = new HashMap<>(); map.put(entry, null);
                        ArchiveOps.rewrite(archive, null, null, map); return true;
                    });
                }).show();
    }
    private void importFile() { pickImport(null); }
    private void pickImport(String target) {
        startPicker(IMPORT, target, new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*"));
    }
    private void startPicker(int request, String target, Intent intent) {
        if (!archiveReady || busy || pickerRequest != 0) return;
        pickerRequest = request;
        pickerEntry = target;
        pickerPrefix = prefix;
        pickerRevision = sourceRevision;
        try {
            startActivityForResult(intent.addCategory(Intent.CATEGORY_OPENABLE), request);
        } catch (ActivityNotFoundException error) {
            clearPicker();
            Tasks.showError(this, error);
        }
    }
    private void clearPicker() {
        pickerRequest = 0;
        pickerResult = null;
        pickerEntry = pickerRevision = pickerPrefix = null;
    }
    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == EDIT) { if (result == RESULT_OK && archiveReady) reload(true); return; }
        if (request != IMPORT && request != OUTPUT) return;
        if (request != pickerRequest) {
            if (result == RESULT_OK) Tasks.toast(this, "原操作已失效，请重新选择文件");
            return;
        }
        if (result != RESULT_OK || data == null || data.getData() == null) { clearPicker(); return; }
        pickerResult = data.getData();
        finishPicker();
    }
    private void finishPicker() {
        if (!archiveReady || pickerResult == null) return;
        String target = pickerEntry, current = pickerPrefix, expected = pickerRevision;
        Uri document = pickerResult;
        int request = pickerRequest;
        clearPicker();
        if (expected == null || current == null || !expected.equals(sourceRevision)) {
            Tasks.showError(this, revisionConflict());
            return;
        }
        if (request == IMPORT) {
            change(() -> {
                if (!expected.equals(sourceRevision)) throw revisionConflict();
                FileStore.Node imported = store.document(document);
                String entry = target == null ? current + imported.name : target;
                if (target == null && ArchiveOps.containsEntry(archive, entry))
                    throw new IOException("条目已存在，请使用“替换资源”");
                if (target != null && !ArchiveOps.containsEntry(archive, entry))
                    throw new IOException("待替换的条目已不存在，请重新选择");
                File file = store.materialize(imported);
                try { ArchiveOps.rewrite(archive, null, null, Map.of(entry, file)); return true; }
                finally { store.release(imported, file); }
            });
        } else if (request == OUTPUT) {
            runWorkspace(() -> {
                synchronized (workspaceLock) {
                    if (!expected.equals(sourceRevision)) throw revisionConflict();
                    try (InputStream in = new FileInputStream(archive);
                         OutputStream out = getContentResolver().openOutputStream(document, "wt")) {
                        if (out == null) throw new IOException("输出不可写");
                        FileStore.pump(in, out);
                    }
                }
                return true;
            }, ok -> Tasks.toast(this, "已导出"));
        }
    }
    private <T> void change(Tasks.Job<T> job) {
        if (rar) { Tasks.toast(this, "此归档格式当前为只读浏览"); return; }
        if (busy) { Tasks.toast(this, "请等待当前操作"); return; }
        busy = true; refresh.setEnabled(false); summary.setText("处理并写回中…");
        runWorkspace(() -> applyChange(job), result -> {
            finishChange(); Tasks.toast(this, "已写回原文件");
        }, error -> { finishChange(); Tasks.showError(this, error); });
    }
    private void finishChange() {
        busy = false; refresh.setEnabled(true); reload();
    }
    private <T> T applyChange(Tasks.Job<T> job) throws Exception {
        synchronized (workspaceLock) {
            requireRevision();
            String expected = sourceRevision;
            File backup = File.createTempFile("before-change-", ".bak", archive.getParentFile());
            try {
                Files.copy(archive.toPath(), backup.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                try {
                    T result = job.run();
                    store.write(source, archive, expected);
                    // A post-write fingerprint alone could attach an external update to our old bytes.
                    // Re-copy a stable source snapshot instead, before publishing its matching baseline.
                    sourceRevision = copySource(archive, true, prefix);
                    return result;
                } catch (Exception error) {
                    try {
                        FileStore.replace(backup, archive); ArchiveOps.forget(archive);
                        sourceRevision = expected;
                    } catch (IOException rollback) { sourceRevision = null; error.addSuppressed(rollback); }
                    throw error;
                }
            } finally { Files.deleteIfExists(backup.toPath()); }
        }
    }
    private File outputDir() throws IOException {
        File base;
        if (!FileManagerSettings.workspaceEnabled(this)) {
            base = getExternalFilesDir("projects");
        } else if (FileManagerSettings.prefs(this).contains("workspace")) {
            return FileManagerSettings.openWorkspace(this, "projects");
        } else if (Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()) {
            base = new File(Environment.getExternalStorageDirectory(), "Documents/DualStackLab");
        } else {
            base = getExternalFilesDir("projects");
        }
        if (base == null) throw new IOException("项目输出存储不可用");
        Files.createDirectories(base.toPath());
        return base;
    }
    private void extract(String entry) {
        if (archive == null || busy) return;
        Extraction operation;
        synchronized (ArchiveActivity.class) {
            if (activeExtraction != null && !activeExtraction.finished) { Tasks.toast(this, "请等待当前解压完成"); return; }
            operation = new Extraction(source.key()); activeExtraction = operation;
        }
        busy = true; operationProgress.bind(operation.progress);
        runWorkspace(() -> {
            try {
                operation.result = operation.progress.run(() -> {
                    File dest = new File(outputDir(), source.name + "-extract-" + System.currentTimeMillis());
                    ArchiveOps.extractVisible(archive, List.of(entry), dest, false); return dest;
                });
            } catch (Exception error) { operation.error = error; }
            finally { operation.finished = true; }
            return operation.result;
        }, ignored -> observeExtraction());
        operationHandler.removeCallbacks(extractionTick); operationHandler.postDelayed(extractionTick, 250);
    }
    private void observeExtraction() {
        operationHandler.removeCallbacks(extractionTick);
        if (!operationResumed || isDestroyed() || isFinishing() || source == null) return;
        Extraction operation = activeExtraction;
        if (operation == null || !source.key().equals(operation.sourceKey)) return;
        if (!operation.finished) {
            busy = true; operationProgress.bind(operation.progress);
            operationHandler.postDelayed(extractionTick, 250); return;
        }
        synchronized (ArchiveActivity.class) { if (activeExtraction != operation) return; activeExtraction = null; }
        busy = false; operationProgress.clear();
        if (operation.error instanceof Tasks.CancelledException) Tasks.toast(this, "解压已停止");
        else if (operation.error != null) Tasks.showError(this, operation.error);
        else if (operation.result != null) showOutput(operation.result);
    }
    @Override protected void onPause() { operationResumed = false; operationHandler.removeCallbacks(extractionTick); super.onPause(); }
    @Override protected void onResume() { super.onResume(); operationResumed = true; observeExtraction(); }
    private void showOutput(File file) {
        MaterialDialogs.builder(this).setTitle("已输出").setMessage(file.getAbsolutePath())
                .setNegativeButton("关闭", null).setPositiveButton(file.isDirectory() ? "打开目录" : "浏览输出目录", (d, w) -> {
                    Intent i = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    i.putExtra("navigatePath", file.isDirectory() ? file.getAbsolutePath() : file.getParent());
                    startActivity(i);
                }).show();
    }
    private void toolMenu() {
        MaterialDialogs.builder(this).setTitle("APK 工具").setItems(new String[]{"APK 信息", "DEX 反汇编", "Smali 回编译",
                "对齐并签名", "制作共存包", "导出当前文件"}, (d, n) -> tool(new int[]{0, 4, 5, 6, 9, 10}[n])).show();
    }
    private void tool(int n) {
        if (archive == null || busy) { Tasks.toast(this, "等待读取完成"); return; }
        if (rar) { Tasks.toast(this, "此归档格式支持浏览、查看和解压"); return; }
        if (rawDex && n != 3 && n != 4 && n != 5 && n != 10 && n != 0) { Tasks.toast(this, "此操作需要 APK"); return; }
        switch (n) {
            case 0 -> runWorkspace(() -> metadata(), text -> message("文件信息", text));
            case 1 -> edit("AndroidManifest.xml", "xml");
            case 2 -> edit("resources.arsc", "arsc");
            case 3 -> chooseDex(this::dexBrowser);
            case 4 -> chooseDex(this::disassemble);
            case 5 -> chooseDex(this::assemble);
            case 6 -> outputApk(true, false, null);
            case 7 -> outputApk(false, false, null);
            case 8 -> runWorkspace(() -> ApkTools.verify(archive), text -> message("APK 签名", text));
            case 9 -> cloneDialog();
            case 10 -> export();
        }
    }
    private String metadata() throws Exception {
        StringBuilder out = new StringBuilder(source.name + "\n" + FileStore.size(archive.length())
                + "\n\nSHA-256\n" + ApkTools.sha256(archive));
        if (!rawDex) {
            android.content.pm.PackageInfo info = getPackageManager().getPackageArchiveInfo(archive.getAbsolutePath(), 0);
            if (info != null) out.append("\n\n").append(info.packageName).append("\n版本 ").append(info.versionName)
                    .append("\nSDK ").append(info.applicationInfo.minSdkVersion).append(" / ").append(info.applicationInfo.targetSdkVersion);
        }
        return out.toString();
    }
    private void message(String title, String text) {
        TextView view = Ui.text(this, text, 12, Ui.TEXT); view.setTextIsSelectable(true); view.setPadding(dp(18), dp(12), dp(18), dp(12));
        ScrollView scroll = new ScrollView(this); scroll.addView(view);
        MaterialDialogs.builder(this).setTitle(title).setView(scroll).setPositiveButton("关闭", null).show();
    }
    private interface DexAction { void run(String entry); }
    private void chooseDex(DexAction action) {
        if (rawDex) { action.run(""); return; }
        runWorkspace(() -> {
            List<String> names = new ArrayList<>();
            for (String name : ArchiveOps.entryNames(archive)) if (name.endsWith(".dex")) names.add(name);
            Collections.sort(names); return names;
        }, names -> {
            if (names.isEmpty()) { Tasks.toast(this, "没有 DEX 文件"); return; }
            MaterialDialogs.builder(this).setTitle("选择 DEX").setItems(names.toArray(new String[0]),
                    (d, n) -> { dexEntry = names.get(n); action.run(dexEntry); }).show();
        });
    }
    private File dexFile(String entry) throws IOException {
        if (rawDex) return archive;
        // All callers hold workspaceLock. One private slot is enough, including for encrypted archives
        // whose extractor requires the destination to be absent on every read.
        if (extractedDexDirectory == null)
            extractedDexDirectory = Files.createTempDirectory(archive.getParentFile().toPath(), "dex-").toFile();
        File out = new File(extractedDexDirectory, "input.dex");
        Files.deleteIfExists(out.toPath());
        return ArchiveOps.extractOne(archive, entry, out);
    }
    private File project(String entry) throws Exception {
        File base = outputDir();
        File cached = projects.get(entry);
        if (cached != null && base.equals(cached.getParentFile())) return cached;
        String identity = source.key() + "!" + entry;
        String hash = Integer.toHexString(identity.hashCode());
        File dir = new File(base, source.name + "-" + (entry.isEmpty() ? "dex" : entry.replace('/', '_')) + "-" + hash);
        projects.put(entry, dir); return dir;
    }
    private File projectRevisionFile(File project) {
        return new File(project.getParentFile(), project.getName() + ".source-revision");
    }
    private void recordProjectRevision(File project) throws IOException {
        File revision = projectRevisionFile(project);
        File staged = File.createTempFile("project-revision-", ".tmp", revision.getParentFile());
        try {
            Files.write(staged.toPath(), sourceRevision.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            FileStore.replace(staged, revision);
        } finally { Files.deleteIfExists(staged.toPath()); }
    }
    private File verifiedProject(String entry) throws Exception {
        File project = project(entry), revision = projectRevisionFile(project);
        if (!matchesProjectRevision(revision, sourceRevision))
            throw new IOException("反汇编工作区来自旧版本或缺少来源版本，请刷新/重开并在新工作区反汇编；已有 project 已保留：" + project);
        return project;
    }
    static boolean matchesProjectRevision(File file, String revision) throws IOException {
        if (revision == null || !file.isFile()) return false;
        byte[] expected = revision.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (file.length() != expected.length) return false;
        try (InputStream in = Files.newInputStream(file.toPath())) {
            return Arrays.equals(expected, FileStore.readBytes(in, expected.length + 1));
        }
    }
    private void disassemble(String entry) {
        busy = true; summary.setText(R.string.archive_disassembly);
        runWorkspace(() -> {
            try {
                synchronized (workspaceLock) {
                    requireRevision();
                    File out = project(entry);
                    if (out.exists()) {
                        String[] children = out.list();
                        if (children == null || children.length != 0) {
                            // Explicit re-disassembly gets a fresh directory, never erases a user's project.
                            out = Files.createTempDirectory(out.getParentFile().toPath(), out.getName() + "-").toFile();
                            projects.put(entry, out);
                        }
                    }
                    ApkTools.disassemble(dexFile(entry), out);
                    recordProjectRevision(out); return out;
                }
            } finally { runOnUiThread(() -> busy = false); }
        }, this::showOutput);
    }
    private void assemble(String entry) {
        MaterialDialogs.builder(this).setTitle("回编译并写回 DEX？").setMessage(entry.isEmpty() ? source.name : entry)
                .setNegativeButton("取消", null).setPositiveButton("编译", (d, w) -> change(() -> {
                    File out = File.createTempFile("compiled-", ".dex", archive.getParentFile());
                    try {
                        ApkTools.assemble(verifiedProject(entry), out);
                        if (rawDex) FileStore.replace(out, archive);
                        else ArchiveOps.rewrite(archive, null, null, Map.of(entry, out));
                    } finally { Files.deleteIfExists(out.toPath()); }
                    return true;
                })).show();
    }
    private void dexBrowser(String entry) {
        runWorkspace(() -> {
            synchronized (workspaceLock) {
                List<String> names = new ArrayList<>();
                for (ClassDef def : DexFileFactory.loadDexFile(dexFile(entry), Opcodes.getDefault()).getClasses()) names.add(def.getType());
                Collections.sort(names); return names;
            }
        }, names -> {
            LinearLayout body = Ui.column(this); EditText find = Ui.input(this, "类名过滤"); body.addView(find);
            ListView classes = new ListView(this); body.addView(classes, lp(-1, 420));
            ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, new ArrayList<>(names));
            classes.setAdapter(adapter);
            MainActivity.watch(find, () -> {
                adapter.clear(); String q = find.getText().toString().toLowerCase(Locale.ROOT);
                for (String s : names) if (s.toLowerCase(Locale.ROOT).contains(q)) adapter.add(s);
            });
            AlertDialog dialog = MaterialDialogs.builder(this).setTitle(names.size() + " 个类 · " + (entry.isEmpty() ? source.name : entry))
                    .setView(body).setNegativeButton("关闭", null).setPositiveButton("反汇编到工作区", (d, w) -> disassemble(entry)).create();
            classes.setOnItemClickListener((p, v, pos, id) -> {
                String descriptor = adapter.getItem(pos);
                runWorkspace(() -> classPreview(entry, descriptor), preview -> openEditor(
                        classEditorIntent(entry, descriptor, preview)));
            }); dialog.show();
        });
    }
    private ClassPreview classPreview(String entry, String descriptor) throws Exception {
        synchronized (workspaceLock) {
            if (sourceRevision == null) throw revisionConflict();
            String revision = sourceRevision, archivePath = archive.getAbsolutePath();
            File dex = dexFile(entry), folder = Files.createTempDirectory(getCacheDir().toPath(), "class-").toFile();
            BaksmaliOptions options = new BaksmaliOptions(); options.apiLevel = 28; options.debugInfo = true;
            if (!Baksmali.disassembleDexFile(DexFileFactory.loadDexFile(dex, Opcodes.getDefault()),
                    folder, 1, options, List.of(descriptor))) throw new IOException("类反汇编失败");
            List<File> smali = new ArrayList<>(); collectSmali(folder, smali);
            if (smali.isEmpty()) throw new IOException("未输出 Smali");
            return new ClassPreview(smali.get(0), revision, archivePath);
        }
    }
    private Intent classEditorIntent(String entry, String descriptor, ClassPreview preview) {
        Intent i = new Intent(this, EditorActivity.class); source.put(i);
        return i.putExtra("preview", preview.file().getAbsolutePath()).putExtra("displayName", descriptor)
                .putExtra("mode", "smali-class").putExtra("archivePath", preview.archivePath())
                .putExtra("dexEntry", entry).putExtra("descriptor", descriptor)
                .putExtra("sourceRevision", preview.revision());
    }
    private void collectSmali(File dir, List<File> out) throws IOException {
        File[] children = dir.listFiles(); if (children == null) throw new IOException("工作区不可读取");
        for (File f : children) if (f.isDirectory()) collectSmali(f, out); else if (f.getName().endsWith(".smali")) out.add(f);
    }
    private void cloneDialog() {
        runWorkspace(() -> ApkTools.packageName(archive), old -> {
            EditText input = Ui.input(this, "新包名"); input.setText(getString(R.string.clone_default, old));
            MaterialDialogs.builder(this).setTitle("制作共存 APK").setView(input).setNegativeButton("取消", null)
                    .setPositiveButton("制作并签名", (d, w) -> outputApk(true, true, input.getText().toString())).show();
        });
    }
    private void outputApk(boolean sign, boolean clone, String packageName) {
        if (busy) return; busy = true; summary.setText(sign ? "对齐并签名中…" : "对齐中…");
        runWorkspace(() -> {
            try {
                String base = source.name.replaceFirst("(?i)\\.apk(?:\\.1)?$", "");
                File unsigned = File.createTempFile("aligned-", ".apk", getCacheDir());
                File out = new File(outputDir(), base + (clone ? "-clone" : sign ? "-signed" : "-aligned") + "-" + System.currentTimeMillis() + ".apk");
                try {
                    if (clone) ApkTools.clonePackage(archive, unsigned, packageName); else ApkTools.align(archive, unsigned);
                    if (sign) ApkTools.sign(this, unsigned, out); else Files.copy(unsigned.toPath(), out.toPath());
                    return out;
                } finally { Files.deleteIfExists(unsigned.toPath()); }
            } finally { runOnUiThread(() -> busy = false); }
        }, this::showOutput);
    }
    private void export() {
        startPicker(OUTPUT, null, new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/octet-stream")
                .putExtra(Intent.EXTRA_TITLE, source.name));
    }
    @Override protected void handleBack() {
        if (busy) { Tasks.toast(this, "当前操作正在执行"); return; }
        if (!prefix.isEmpty()) up(); else finish();
    }
}
