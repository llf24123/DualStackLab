package com.dualstack.lab;

import android.app.Activity;
import android.content.*;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** A read-only diagnostic view. A log entry is never used to reconstruct or replay a transfer. */
public final class TransferLogActivity extends LabActivity {
    private static final String RECORD = "record";
    private static final String[] FILTERS = {"全部", "异常", "复制", "移动"};
    private static final Set<String> COPY_ACTIONS = Set.of("复制", "上传", "下载");
    private List<TransferLog.Entry> rows = List.of();
    private final List<TransferLog.Entry> shown = new ArrayList<>();
    private final List<TextView> tabs = new ArrayList<>();
    private final ArrayList<String> exportIds = new ArrayList<>();
    private final ActivityResultLauncher<String> export = registerForActivityResult(
            new ActivityResultContracts.CreateDocument("text/plain"), this::writeExport);
    private final Runnable refresh = this::reload;
    private EditText query;
    private TextView info, empty;
    private ListView list;
    private BaseAdapter adapter;
    private String requested, opened;
    private int filter, generation;
    private boolean storageIssue;

    static void open(Activity activity, String id) {
        activity.startActivity(new Intent(activity, TransferLogActivity.class).putExtra(RECORD, id));
    }

    static void addLink(Activity activity, android.app.AlertDialog.Builder dialog, String logId) {
        if (logId == null || logId.isEmpty()) return;
        // Keep retry, diagnostics and close available even after returning from details.
        Context context = dialog.getContext();
        TextView link = Ui.text(context, "查看日志", 15, Ui.accentText(Ui.PANEL));
        link.setGravity(Gravity.CENTER_VERTICAL);
        link.setPadding(Ui.dp(context, 24), 0, Ui.dp(context, 24), 0);
        link.setMinHeight(Ui.dp(context, 48));
        link.setFocusable(true);
        link.setBackground(Ui.ripple(Color.TRANSPARENT));
        link.setOnClickListener(v -> open(activity, logId));
        dialog.setView(link);
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        requested = state == null ? getIntent().getStringExtra(RECORD) : state.getString(RECORD);
        if (state != null) {
            filter = state.getInt("filter");
            var saved = state.getStringArrayList("export");
            if (saved != null) exportIds.addAll(saved);
        }
        LinearLayout body = Ui.column(this);
        LinearLayout bar = Ui.toolbar(this, "传输日志", this::finish);
        bar.addView(Ui.icon(this, R.drawable.ic_download, "导出筛选结果", Color.WHITE,
                () -> confirmExport(List.copyOf(shown))), dp(48), dp(54));
        bar.addView(Ui.icon(this, R.drawable.ic_more, "日志设置", Color.WHITE, this::options), dp(48), dp(54));
        body.addView(bar);
        LinearLayout controls = Ui.column(this);
        controls.setPadding(dp(16), dp(14), dp(16), dp(4));
        query = Ui.input(this, "搜索文件名、路径或报错");
        query.setContentDescription("搜索传输日志");
        SettingsDesign.styleField(query, true);
        controls.addView(query);
        LinearLayout filters = Ui.row(this);
        for (int i = 0; i < FILTERS.length; i++) {
            int index = i;
            TextView tab = Ui.single(this, FILTERS[i], 14, Ui.MUTED);
            tab.setGravity(Gravity.CENTER);
            tab.setMinHeight(dp(48));
            tab.setFocusable(true);
            tab.setOnClickListener(v -> { filter = index; display(); list.setSelection(0); });
            tabs.add(tab);
            filters.addView(tab, new LinearLayout.LayoutParams(0, -2, 1));
        }
        controls.addView(filters);
        info = Ui.text(this, "读取中…", 12, Ui.MUTED);
        info.setPadding(dp(2), dp(4), dp(2), dp(6));
        controls.addView(info);
        body.addView(controls);
        FrameLayout results = new FrameLayout(this);
        empty = Ui.text(this, "", 15, Ui.MUTED);
        empty.setGravity(Gravity.CENTER);
        empty.setLineSpacing(dp(4), 1);
        empty.setPadding(dp(20), 0, dp(20), dp(24));
        results.addView(empty);
        list = new ListView(this);
        list.setContentDescription("传输记录");
        list.setId(android.R.id.list);
        list.setDivider(null);
        list.setPadding(dp(12), 0, dp(12), dp(16));
        list.setClipToPadding(false);
        list.setSelector(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        adapter = new BaseAdapter() {
            public int getCount() { return shown.size(); }
            public TransferLog.Entry getItem(int index) { return shown.get(index); }
            public long getItemId(int index) { return getItem(index).id().hashCode(); }
            public View getView(int index, View reuse, ViewGroup parent) {
                Row row = reuse == null ? new Row() : (Row)reuse.getTag();
                row.bind(getItem(index));
                return row.view;
            }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener((p,v,index,id) -> details(shown.get(index)));
        results.addView(list);
        list.setEmptyView(empty);
        body.addView(results, new LinearLayout.LayoutParams(-1, 0, 1));
        Ui.install(this, body);
        if (state != null) query.setText(state.getString("query", ""));
        MainActivity.watch(query, this::display);
    }

    private final class Row {
        final LinearLayout view = Ui.column(TransferLogActivity.this);
        final LinearLayout card = Ui.column(TransferLogActivity.this);
        final TextView title = Ui.single(TransferLogActivity.this, "", 15, Ui.TEXT);
        final TextView state = Ui.single(TransferLogActivity.this, "", 13, Ui.MUTED);
        final TextView subtitle = Ui.single(TransferLogActivity.this, "", 13, Ui.MUTED);
        final TextView meta = Ui.single(TransferLogActivity.this, "", 12, Ui.MUTED);
        Row() {
            view.setTag(this);
            view.setPadding(0, dp(4), 0, dp(4));
            card.setPadding(dp(15), dp(13), dp(15), dp(13));
            card.setBackground(MenuSurfaces.surface(TransferLogActivity.this, Ui.PANEL, 14));
            LinearLayout head = Ui.row(TransferLogActivity.this);
            title.setTypeface(null, Typeface.BOLD);
            head.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
            state.setPadding(dp(9), dp(3), dp(9), dp(3));
            head.addView(state);
            card.addView(head);
            subtitle.setPadding(0, dp(6), 0, dp(7));
            subtitle.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(subtitle);
            card.addView(meta);
            view.addView(card);
        }
        void bind(TransferLog.Entry e) {
            title.setText(getString(R.string.transfer_log_title, e.action(), e.name()));
            boolean success = TransferLog.SUCCESS.equals(e.state());
            int tint = e.issue() ? (Ui.dark ? 0xffffad9f : 0xffaa3025) : success ? Ui.ACCENT : Ui.MUTED;
            int fill = Ui.blend(Ui.PANEL, tint, .11f);
            int ink = e.issue() ? tint : success ? Ui.accentText(fill) : Ui.MUTED;
            state.setTextColor(ink);
            state.setBackground(Ui.background(fill, dp(10)));
            state.setText(e.state());
            subtitle.setText(e.issue() ? e.stage() + " · " + (e.error().isEmpty() ? e.summary() : e.error().split("\n", 2)[0])
                    : e.summary() + (e.routes().isEmpty() ? "" : " · " + e.routes().split("\n", 2)[0]));
            StringJoiner details = new StringJoiner("  ·  ").add(e.date());
            if (e.elapsed() >= 0) details.add(elapsed(e.elapsed()));
            if (e.bytes() > 0) details.add(FileStore.size(e.bytes()));
            meta.setText(details.toString());
        }
    }
    private String elapsed(long ms) {
        return ms < 1000 ? ms + " ms" : String.format(Locale.getDefault(), "%.1f 秒", ms / 1000d);
    }

    @Override protected void onResume() { super.onResume(); reload(); }
    @Override protected void onPause() { list.removeCallbacks(refresh); generation++; super.onPause(); }
    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("filter", filter);
        out.putString("query", query.getText().toString());
        out.putString(RECORD, opened == null ? requested : opened);
        out.putStringArrayList("export", exportIds);
    }
    private void reload() {
        list.removeCallbacks(refresh);
        int ticket = ++generation;
        Tasks.run(this, TransferLog.IO, () -> TransferLog.entries(this), result -> {
            if (ticket != generation) return;
            rows = result.rows();
            storageIssue = result.storageIssue();
            display();
            if (requested != null && !requested.isEmpty()) {
                String id = requested;
                requested = null;
                var match = rows.stream().filter(e -> e.id().equals(id)).findFirst();
                if (match.isPresent()) details(match.get());
                else Tasks.toast(this, "未找到该次记录");
            }
            if (rows.stream().anyMatch(e -> TransferLog.RUNNING.equals(e.state())))
                list.postDelayed(refresh, 1500);
        }, error -> { if (ticket == generation) info.setText("日志暂时不可用"); });
    }

    private void display() {
        String term = query.getText().toString().trim().toLowerCase(Locale.ROOT);
        shown.clear();
        for (var e : rows) {
            if (filter == 1 && !e.issue()) continue;
            if (filter == 2 && !COPY_ACTIONS.contains(e.action())) continue;
            if (filter == 3 && !"移动".equals(e.action())) continue;
            if (e.matches(term)) shown.add(e);
        }
        for (int i = 0; i < tabs.size(); i++) {
            TextView tab = tabs.get(i);
            boolean active = filter == i;
            tab.setSelected(active);
            tab.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
            tab.setTextColor(active ? Ui.accentText(Ui.TINT) : Ui.MUTED);
            tab.setBackground(active ? MenuSurfaces.surface(this, Ui.TINT, 12) : Ui.ripple(Color.TRANSPARENT));
        }
        info.setText(storageIssue ? "部分记录仅在本次运行中可用，请检查存储空间"
                : shown.size() + " 条  ·  " + TransferLog.MODES[TransferLog.mode(this)] + "  ·  本机保留最近 " + TransferLog.LIMIT + " 条");
        empty.setText(rows.isEmpty() ? TransferLog.mode(this) == TransferLog.OFF ? "记录已关闭\n可在右上角的日志设置中开启"
                : "还没有传输记录\n复制或移动文件后可在这里查看结果" : "没有符合条件的记录");
        adapter.notifyDataSetChanged();
    }

    private void details(TransferLog.Entry entry) {
        opened = entry.id();
        TextView text = Ui.text(this, entry.detail(), 14, Ui.TEXT);
        text.setTextIsSelectable(true);
        text.setLineSpacing(dp(4), 1);
        text.setPadding(dp(22), dp(10), dp(22), dp(14));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(text);
        MaterialDialogs.transfer(this, entry.action() + " · " + entry.state())
                .setView(scroll)
                .setPositiveButton("关闭", null)
                .setNeutralButton("复制详情", (d, w) -> {
                    getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("传输详情", entry.detail()));
                    Tasks.toast(this, "已复制详情");
                }).setNegativeButton("导出", (d,w) -> confirmExport(List.of(entry)))
                .setOnDismissListener(d -> opened = null).show();
    }

    private void options() {
        String[] choices = {"记录范围", "刷新记录", "清空日志"};
        MaterialDialogs.builder(this).setTitle("日志设置").setItems(choices, (d,w) -> {
            if (w == 0) MaterialDialogs.builder(this).setTitle("记录范围")
                    .setSingleChoiceItems(TransferLog.MODES, TransferLog.mode(this), (choice, selected) -> {
                        TransferLog.mode(this, selected);
                        choice.dismiss();
                        display();
                    }).setNegativeButton("取消", null).show();
            else if (w == 1) reload();
            else MaterialDialogs.builder(this).setTitle("清空传输日志？")
                    .setMessage("将删除本机的全部传输记录，文件和正在进行的传输不受影响。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("清空", (dialog, which) -> Tasks.run(this, TransferLog.IO,
                            () -> { TransferLog.clear(this); return true; }, ignored -> reload(), e -> Tasks.showError(this, e))).show();
        }).show();
    }

    private void confirmExport(List<TransferLog.Entry> selection) {
        if (selection.isEmpty()) { Tasks.toast(this, "没有可导出的记录"); return; }
        MaterialDialogs.builder(this).setTitle("导出 " + selection.size() + " 条记录？")
                .setMessage("文本中包含本地文件名、路径和错误信息。分享给他人前请检查隐私内容。")
                .setNegativeButton("取消", null).setPositiveButton("选择位置", (d,w) -> {
                    exportIds.clear();
                    for (var e : selection) exportIds.add(e.id());
                    try { export.launch("传输日志-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date()) + ".txt"); }
                    catch (ActivityNotFoundException unavailable) { exportIds.clear(); Tasks.toast(this, "未找到系统文件选择器"); }
                }).show();
    }

    private void writeExport(Uri uri) {
        Set<String> ids = Set.copyOf(exportIds);
        exportIds.clear();
        if (uri == null || ids.isEmpty()) return;
        exportRecords(uri, ids);
    }

    void exportRecords(Uri uri, Set<String> ids) {
        // Only UI feedback depends on this activity. A slow document provider must not block the journal.
        Context app = getApplicationContext();
        var snapshot = TransferLog.IO.submit(() -> TransferLog.entries(app));
        Tasks.run(this, () -> {
            var selected = snapshot.get().rows().stream().filter(e -> ids.contains(e.id())).toList();
            if (selected.size() != ids.size()) throw new IOException("部分记录已被清理，请重新选择");
            try (OutputStream stream = app.getContentResolver().openOutputStream(uri, "wt")) {
                if (stream == null) throw new IOException("无法写入所选位置");
                writeEntries(stream, selected);
            }
            return selected.size();
        }, count -> Tasks.toast(this, "已导出 " + count + " 条记录"));
    }

    static void writeEntries(OutputStream stream, List<TransferLog.Entry> entries) throws IOException {
        Writer text = new BufferedWriter(new OutputStreamWriter(stream, StandardCharsets.UTF_8));
        for (var entry : entries) {
            text.write(entry.detail());
            text.write("\n\n────────────────────────\n\n");
        }
        text.flush();
    }
    private int dp(int n) { return Ui.dp(this, n); }
}
