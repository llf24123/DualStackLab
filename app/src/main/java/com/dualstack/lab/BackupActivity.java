package com.dualstack.lab;

import android.app.*;
import android.content.*;
import android.os.Bundle;
import android.widget.*;
import java.io.*;

public class BackupActivity extends LabActivity {
    private static final int EXPORT = 1, IMPORT = 2;
    private boolean working;
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved); LinearLayout body = Ui.column(this);
        body.addView(Ui.toolbar(this, "书签与设置备份", this::finish));
        LinearLayout content = Ui.column(this); ScrollView scroll = new ScrollView(this); scroll.addView(content);
        body.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        TextView note = Ui.text(this, "备份书签、最近目录、首页路径、排序、过滤、主题、改名模板及默认打开方式。导入后，外部存储需要重新授权，外部打开应用也需在本设备安装。", 15, Ui.TEXT);
        int pad = Ui.dp(this, 20); note.setPadding(pad, pad, pad, pad); content.addView(note);
        for (int code : new int[]{EXPORT, IMPORT}) {
            Button button = new Button(this); button.setText(code == EXPORT ? "导出备份" : "导入备份"); button.setMinHeight(Ui.dp(this, 48));
            button.setOnClickListener(v -> {
                if (working) return;
                Intent picker = new Intent(code == EXPORT ? Intent.ACTION_CREATE_DOCUMENT : Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE).setType(code == EXPORT ? "application/json" : "*/*");
                if (code == EXPORT) picker.putExtra(Intent.EXTRA_TITLE, "DualStackLab-settings.json");
                try { startActivityForResult(picker, code); } catch (Exception error) { Tasks.showError(this, error); }
            }); content.addView(button);
        }
        Button workspace = new Button(this); workspace.setText("备份到公共数据目录"); workspace.setMinHeight(Ui.dp(this,48)); content.addView(workspace);
        workspace.setOnClickListener(v -> { if (working) return; working=true;
            Tasks.run(this, () -> {
                java.io.File directory=new java.io.File(FileManagerSettings.workspace(this), "backups");
                if (!directory.isDirectory()&&!directory.mkdirs()) throw new IOException("无法创建备份目录");
                java.io.File file=new java.io.File(directory,"settings-"+new java.text.SimpleDateFormat("yyyyMMdd-HHmmss-SSS",java.util.Locale.ROOT).format(new java.util.Date())+".json");
                java.nio.file.Files.write(file.toPath(),SettingsBackup.export(this),java.nio.file.StandardOpenOption.CREATE_NEW);return file;
            },file->{working=false;Tasks.toast(this,"已备份到 "+file.getPath());},error->{working=false;Tasks.showError(this,error);});
        });
        Ui.install(this, body);
    }
    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        var uri = data.getData(); working = true;
        if (request == EXPORT) Tasks.run(this, () -> {
            byte[] bytes = SettingsBackup.export(this);
            try (OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
                if (out == null) throw new IOException("无法写入备份"); out.write(bytes);
            } return true;
        }, done -> { working = false; Tasks.toast(this, "备份已导出"); }, error -> { working = false; Tasks.showError(this, error); });
        else if (request == IMPORT) Tasks.run(this, () -> SettingsBackup.read(getContentResolver().openInputStream(uri)), backup -> {
            working = false;
            long needs = backup.bookmarks().stream().filter(e -> SettingsBackup.needsGrant(this, e)).count();
            new AlertDialog.Builder(this).setTitle("导入设置备份")
                    .setMessage("书签 " + backup.bookmarks().size() + " 个 · 最近目录 " + backup.recent().size() + " 个\n需重新授权的书签 " + needs + " 个\n合并保留已有书签；替换使用备份中的目录清单。两种方式均导入备份中的设置。")
                    .setNegativeButton("取消", null).setNeutralButton("合并导入", (d, w) -> apply(backup, true))
                    .setPositiveButton("替换导入", (d, w) -> apply(backup, false)).show();
        }, error -> { working = false; Tasks.showError(this, error); });
    }
    private void apply(SettingsBackup.Data data, boolean merge) {
        working = true;
        Tasks.run(this, () -> { SettingsBackup.apply(this, data, merge); return true; }, done -> {
            setResult(RESULT_OK); Tasks.toast(this, "设置已导入"); finish();
        }, error -> { working = false; Tasks.showError(this, error); });
    }
}
