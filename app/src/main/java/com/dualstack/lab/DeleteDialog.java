package com.dualstack.lab;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.view.View;
import android.widget.*;
import java.util.List;
import java.util.concurrent.Future;

/** The preview is advisory. Neither opening nor closing it should wait for a directory walk. */
final class DeleteDialog {
    private final Activity activity;
    private final List<FileStore.Node> nodes;
    private final FileStatistics.Scan scan = new FileStatistics.Scan();
    private final AlertDialog dialog;
    private final TextView size, files, folders, note;
    private Future<?> job;
    private boolean closed;

    static void show(Activity activity, List<FileStore.Node> nodes, Runnable confirm) {
        if (!nodes.isEmpty()) new DeleteDialog(activity, List.copyOf(nodes), confirm).show();
    }

    private DeleteDialog(Activity activity, List<FileStore.Node> nodes, Runnable confirm) {
        this.activity = activity;
        this.nodes = nodes;
        var builder = MaterialDialogs.transfer(activity, "删除");
        Context c = builder.getContext();
        LinearLayout body = Ui.column(c);
        int pad = Ui.dp(c, 24);
        body.setPadding(pad, Ui.dp(c, 3), pad, Ui.dp(c, 3));
        FileStore.Node first = nodes.get(0);
        String question = nodes.size() == 1
                ? c.getString(first.directory ? R.string.delete_folder : R.string.delete_item, first.name)
                : c.getString(R.string.delete_selection, nodes.size());
        TextView prompt = Ui.chromeLabel(c, question, 16, Ui.TEXT);
        prompt.setPadding(0, 0, 0, Ui.dp(c, 6));
        body.addView(prompt);
        TableLayout table = new TableLayout(c);
        table.setColumnStretchable(1, true);
        table.setColumnShrinkable(1, true);
        size = row(table, "大小", "正在统计…");
        files = row(table, "文件数", "—");
        folders = row(table, "文件夹数", "—");
        body.addView(table);
        note = Ui.text(c, "", 13, Ui.MUTED);
        note.setVisibility(View.GONE);
        note.setPadding(0, Ui.dp(c, 6), 0, 0);
        body.addView(note);
        TextView warning = Ui.text(c, "删除后将无法恢复文件", 13, Ui.dark ? 0xffff9b96 : 0xffc22e2a);
        warning.setPadding(0, Ui.dp(c, 9), 0, Ui.dp(c, 3));
        body.addView(warning);
        ScrollView scroll = new ScrollView(c);
        scroll.addView(body);
        dialog = builder.setView(scroll).setNegativeButton("取消", null)
                .setPositiveButton("确定", (d, w) -> {
                    if (closed || activity.isDestroyed() || activity.isFinishing()) return;
                    stop();
                    confirm.run();
                }).create();
        MaterialDialogs.bind(activity, dialog, this::stop);
    }

    private static TextView row(TableLayout table, String label, String initial) {
        Context c = table.getContext();
        TableRow row = new TableRow(c);
        TextView key = Ui.text(c, label, 15, Ui.MUTED);
        key.setPaddingRelative(0, 0, Ui.dp(c, 8), 0);
        key.setMinHeight(Ui.dp(c, 22));
        TextView value = Ui.text(c, initial, 15, Ui.MUTED);
        value.setMinHeight(Ui.dp(c, 22));
        value.setContentDescription("删除统计 " + label);
        row.addView(key);
        row.addView(value);
        table.addView(row);
        return value;
    }

    private void show() {
        dialog.show();
        MaterialDialogs.sizeFileDialog(activity, dialog, 440);
        job = Tasks.SHELL.submit(() -> {
            try {
                scan.run(new FileStore(activity.getApplicationContext()), nodes,
                        snapshot -> activity.runOnUiThread(() -> {
                            if (visible()) render(snapshot);
                        }));
            } catch (Exception error) {
                activity.runOnUiThread(() -> { if (visible()) size.setText("统计失败"); });
            }
        });
    }

    private boolean visible() {
        return !closed && dialog.isShowing() && !activity.isDestroyed() && !activity.isFinishing();
    }

    private void render(FileStatistics.Snapshot s) {
        if (!s.finished() && s.directories() + s.files() == 0) return;
        boolean unknown = !s.complete() && s.files() + s.directories() == 0;
        String display = unknown || (s.bytes() == 0 && s.unknownFiles() > 0) ? "未知" : FileStore.compactSize(s.bytes());
        String text = s.finished() ? display : "统计中 " + display;
        size.setText(text);
        files.setText(unknown ? "—" : Long.toString(s.files()));
        long parent = nodes.size() == 1 && nodes.get(0).directory ? 1 : 0;
        folders.setText(unknown ? "—" : Long.toString(Math.max(0, s.directories() - parent)));
        String detail = "";
        if (s.errorCount() > 0) detail = activity.getString(R.string.delete_incomplete, s.errorCount());
        else if (s.unknownFiles() > 0) detail = "部分文件大小未知";
        else if (s.skippedLinks() > 0) detail = activity.getString(R.string.delete_links);
        else if (s.duplicateNodes() > 0) detail = "统计已排除重复项";
        note.setText(detail);
        note.setVisibility(detail.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void stop() {
        if (closed) return;
        closed = true;
        if (job != null && !job.isDone()) {
            scan.cancel();
            job.cancel(true);
        }
    }
}
