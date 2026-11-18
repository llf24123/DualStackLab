package com.dualstack.lab;

import android.app.*;
import android.content.*;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.widget.*;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Keeps installation confirmation in a foreground activity, including system callbacks. */
public class SplitInstallActivity extends LabActivity {
    private static final String RESULT = "com.dualstack.lab.SPLIT_INSTALL_RESULT";
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private TextView status;
    private int sessionId = -1;
    private boolean working, waitingPermission, committed;
    private SplitApks.Prepared preview;
    private LinearLayout body;
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        LinearLayout root = Ui.column(this); body = root;
        root.addView(Ui.toolbar(this, "安装 APKS", this::finish));
        status = Ui.text(this, "正在准备拆分安装包…", 16, Ui.TEXT);
        status.setPadding(Ui.dp(this, 20), Ui.dp(this, 24), Ui.dp(this, 20), Ui.dp(this, 24));
        root.addView(status); Ui.install(this, root);
        if (RESULT.equals(getIntent().getAction())) { result(getIntent()); return; }
        if (saved != null) {
            sessionId = saved.getInt("session", -1); committed = saved.getBoolean("committed");
            if (committed && installer().getSessionInfo(sessionId) != null) {
                status.setText("正在等待系统安装结果…"); return;
            }
            abandon();
        }
        begin();
    }
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (RESULT.equals(intent.getAction())) result(intent);
    }
    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out); out.putInt("session", sessionId); out.putBoolean("committed", committed);
    }
    @Override protected void onResume() {
        super.onResume();
        if (waitingPermission) {
            waitingPermission = false;
            if (getPackageManager().canRequestPackageInstalls()) begin();
            else error("尚未允许双栈 Lab 安装应用");
        }
    }
    private void begin() {
        if (working) return;
        if (!getPackageManager().canRequestPackageInstalls()) {
            new AlertDialog.Builder(this).setTitle("允许安装应用")
                    .setMessage("请在系统设置中允许双栈 Lab 安装应用，返回后继续安装。")
                    .setNegativeButton("取消", (d, w) -> finish()).setOnCancelListener(d -> finish())
                    .setPositiveButton("打开设置", (d, w) -> {
                        waitingPermission = true;
                        try { startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName()))); }
                        catch (Exception e) { waitingPermission = false; error(e.getMessage()); }
                    }).show();
            return;
        }
        working = true;
        Tasks.SHELL.execute(() -> {
            try {
                SplitApks.Prepared prepared = SplitApks.prepare(this, new FileStore(this).fromIntent(getIntent()), cancelled);
                runOnUiThread(() -> {
                    if (cancelled.get() || isFinishing() || isDestroyed()) { Tasks.IO.execute(prepared::close); return; }
                    preview = prepared; showSelection(prepared);
                });
            } catch (Exception e) {
                runOnUiThread(() -> { if (!isFinishing() && !isDestroyed()) error(e.getMessage()); });
            }
        });
    }
    private void showSelection(SplitApks.Prepared prepared) {
        String message = prepared.label + "\n" + prepared.packageName + "\n" + prepared.selection
                + "\n选中 " + prepared.parts.size() + " 个 APK · " + FileStore.size(prepared.bytes) + "\n未选中 " + prepared.excluded.size() + " 个";
        status.setText(message);
        java.util.List<String> lines = new java.util.ArrayList<>();
        for (SplitApks.Part part : prepared.parts) lines.add("安装 · " + part.name() + "\n" + FileStore.size(part.file().length()));
        for (String name : prepared.excluded) lines.add("未选择 · " + name);
        ListView list = new ListView(this); list.setContentDescription("APKS 设备选择结果");
        body.removeView(status); list.addHeaderView(status, null, false);
        list.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, lines));
        body.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        java.util.Set<SplitApks.Part> selection = new java.util.LinkedHashSet<>(prepared.parts);
        var optional = prepared.parts.stream().filter(SplitApks::optional).toList();
        if (!optional.isEmpty()) {
            Button options = new Button(this);
            options.setText("选择语言分包");
            options.setMinHeight(Ui.dp(this, 48));
            options.setOnClickListener(v -> {
                boolean[] marks = new boolean[optional.size()];
                String[] names = new String[marks.length];
                for (int i = 0; i < marks.length; i++) {
                    marks[i] = selection.contains(optional.get(i));
                    names[i] = optional.get(i).name();
                }
                new AlertDialog.Builder(this).setTitle("可选语言分包")
                        .setMultiChoiceItems(names, marks, (d, index, marked) -> marks[index] = marked)
                        .setNegativeButton("取消", null).setPositiveButton("确定", (d, w) -> {
                            for (int i = 0; i < marks.length; i++) {
                                if (marks[i]) selection.add(optional.get(i)); else selection.remove(optional.get(i));
                            }
                            for (int i = 0; i < prepared.parts.size(); i++) {
                                SplitApks.Part part = prepared.parts.get(i);
                                lines.set(i, (selection.contains(part) ? "安装 · " : "已取消 · ") + part.name()
                                        + "\n" + FileStore.size(part.file().length()));
                            }
                            ((ArrayAdapter<?>) ((HeaderViewListAdapter) list.getAdapter()).getWrappedAdapter()).notifyDataSetChanged();
                            status.setText(message + "\n本次将安装 " + selection.size() + " 个 APK");
                        }).show();
            });
            body.addView(options);
        }
        Button install = new Button(this); install.setText("确认安装所选 APK"); install.setMinHeight(Ui.dp(this, 48)); body.addView(install);
        install.setOnClickListener(v -> {
            try { SplitApks.retainSelection(prepared, selection); }
            catch (IOException error) { error(error.getMessage()); return; }
            install.setEnabled(false); preview = null; status.setText(message + "\n正在交给系统安装器…");
            Tasks.SHELL.execute(() -> {
                int id = -1;
                try (SplitApks.Prepared owned = prepared) {
                    id = SplitApks.writeSession(this, owned, cancelled); int ready = id;
                    runOnUiThread(() -> {
                        if (cancelled.get() || isFinishing() || isDestroyed()) { installer().abandonSession(ready); return; }
                        sessionId = ready; commit();
                    });
                } catch (Exception error) {
                    if (id != -1) installer().abandonSession(id);
                    runOnUiThread(() -> { if (!isFinishing() && !isDestroyed()) error(error.getMessage()); });
                }
            });
        });
    }
    private PackageInstaller installer() { return getPackageManager().getPackageInstaller(); }
    private void commit() {
        try (PackageInstaller.Session session = installer().openSession(sessionId)) {
            Intent callback = new Intent(this, SplitInstallActivity.class).setAction(RESULT)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
            Bundle options = null;
            if (Build.VERSION.SDK_INT >= 35) options = ActivityOptions.makeBasic()
                    .setPendingIntentCreatorBackgroundActivityStartMode(Build.VERSION.SDK_INT >= 36
                            ? ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS
                            : ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED).toBundle();
            PendingIntent result = PendingIntent.getActivity(this, sessionId, callback, flags, options);
            session.commit(result.getIntentSender()); committed = true;
        } catch (Exception e) { abandon(); error(e.getMessage()); }
    }
    private void result(Intent intent) {
        sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId);
        int result = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (result == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm == null) { abandon(); error("系统未返回安装确认界面"); return; }
            status.setText("请在系统安装器中确认安装");
            try { startActivity(confirm); } catch (Exception e) { abandon(); error(e.getMessage()); }
        } else if (result == PackageInstaller.STATUS_SUCCESS) {
            sessionId = -1; Tasks.toast(this, "安装成功"); finish();
        } else {
            sessionId = -1;
            if (result == PackageInstaller.STATUS_FAILURE_ABORTED) { Tasks.toast(this, "已取消安装"); finish(); }
            else error("安装失败\n" + intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
        }
    }
    private void abandon() {
        if (sessionId == -1) return;
        try { installer().abandonSession(sessionId); } catch (RuntimeException ignored) { }
        sessionId = -1;
    }
    private void error(String message) {
        status.setText("无法安装");
        new AlertDialog.Builder(this).setTitle("安装失败").setMessage(message == null ? "无法读取安装包" : message)
                .setPositiveButton("确定", (d, w) -> finish()).setOnCancelListener(d -> finish()).show();
    }
    @Override protected void onDestroy() {
        cancelled.set(true);
        if (preview != null) { SplitApks.Prepared close = preview; preview = null; Tasks.IO.execute(close::close); }
        if (isFinishing()) abandon();
        super.onDestroy();
    }
}
