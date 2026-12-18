package com.dualstack.lab;

import android.content.*;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.widget.ListView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.*;
import com.dualstack.lab.TransferLog.Entry;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.*;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class TransferLogInstrumentedTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final FileStore store = new FileStore(context);
    private int savedMode;
    private File work, out;
    private final String prefix = "history-" + UUID.randomUUID().toString().substring(0, 8);

    @Before public void prepare() throws Exception {
        savedMode = TransferLog.mode(context);
        TransferLog.mode(context, TransferLog.ALL);
        RootAccess.setAutomatic(false);
        work = Files.createTempDirectory(context.getCacheDir().toPath(), prefix).toFile();
        out = new File(work, "out");
        assertTrue(out.mkdir());
    }
    @After public void cleanup() throws Exception {
        TransferLog.mode(context, savedMode);
        if (work != null) store.delete(FileStore.local(work));
        RootAccess.setAutomatic(FileManagerSettings.prefs(context).getBoolean("root", true));
    }

    private List<Entry> entries() throws Exception {
        var records = TransferLog.IO.submit(() -> TransferLog.entries(context)).get(10, TimeUnit.SECONDS);
        assertFalse(records.storageIssue());
        return records.rows();
    }
    private Entry record(String id) throws Exception {
        assertFalse(id.isEmpty());
        var all = entries().stream().filter(e -> e.id().equals(id)).toList();
        assertEquals("One record per attempt", 1, all.size());
        return all.get(0);
    }
    private File file(String name) throws IOException {
        File f = new File(work, name);
        Files.write(f.toPath(), new byte[]{3, 1, 4});
        return f;
    }
    private String failure(String text) {
        return TransferLog.failedBeforeStart(context, true, FileStore.local(new File(work, prefix + ".bin")),
                FileStore.local(out), "读取目标目录", new IOException(text));
    }

    @Test public void actualCopyAndMoveTrackTopLevelSourceAndRealOutput() throws Exception {
        File folder = new File(work, prefix);
        assertTrue(folder.mkdir());
        Files.write(new File(folder, "nested.bin").toPath(), new byte[]{4,5,6});
        Tasks.Progress copy = new Tasks.Progress();
        var result = copy.run(() -> store.copy(FileStore.local(folder), FileStore.local(out), false));
        Entry row = record(copy.logId);
        assertEquals(TransferLog.SUCCESS, row.state());
        assertEquals(folder.getName(), row.name());
        assertTrue(row.target().endsWith(result.name));
        assertFalse(row.target().contains(".part"));
        assertTrue(row.routes().contains("流式复制"));
        assertEquals(3, row.bytes());
        assertTrue(row.elapsed() >= 0);
        Tasks.Progress move = new Tasks.Progress();
        var sent = move.run(() -> store.copy(FileStore.local(folder), FileStore.local(out), true));
        Entry moved = record(move.logId);
        assertEquals("移动", moved.action());
        assertEquals(TransferLog.SUCCESS, moved.state());
        assertTrue(moved.target().endsWith(sent.name));
        assertTrue(sent.name.contains("(1)"));
        assertEquals(0, moved.bytes());
        assertTrue(moved.routes().contains("同卷改名"));
        assertFalse(folder.exists());
    }

    @Test public void partialTransferIdentifiesFailureAndLinksRetryWithoutRewriting() throws Exception {
        File a = file("completed.bin"), b = new File(work, "missing.bin");
        TransferPlan plan = TransferPlan.batch(List.of(FileStore.local(a), FileStore.local(b)),
                FileStore.local(out), FileStore.ConflictPolicy.KEEP_BOTH, null);
        Tasks.Progress first = new Tasks.Progress();
        assertThrows(TransferPlan.Incomplete.class, () -> first.run(() -> store.executePlan(plan, false)));
        var failed = record(first.logId);
        assertEquals(TransferLog.PARTIAL, failed.state());
        assertTrue(failed.issue());
        assertEquals(b.getName(), failed.name());
        assertTrue(failed.summary().contains("1 / 2"));
        assertTrue(failed.error().contains("ENOENT"));
        assertTrue(failed.stage().contains("读取"));
        assertTrue(failed.source().endsWith("missing.bin"));
        file("missing.bin");
        Tasks.Progress retry = new Tasks.Progress();
        assertEquals(2, retry.run(() -> store.executePlan(plan, false)).size());
        var succeeded = record(retry.logId);
        assertEquals(first.logId, succeeded.previous());
        assertEquals(3L, succeeded.bytes());
        assertEquals(TransferLog.SUCCESS, succeeded.state());
        assertEquals(2, out.list().length);
    }

    @Test public void loggingModesDoNotChangeExecutionOrCreateEmptyRecords() throws Exception {
        File source = file(prefix + ".txt");
        TransferLog.mode(context, TransferLog.ERRORS);
        Tasks.Progress copy = new Tasks.Progress();
        assertTrue(copy.run(() -> store.copy(FileStore.local(source), FileStore.local(out), false)).file.exists());
        assertFalse(entries().stream().anyMatch(e -> e.id().equals(copy.logId)));
        var error = record(failure("open ENOSPC"));
        assertTrue(error.error().contains("空间不足"));
        assertTrue(error.matches("enospc"));
        assertTrue(error.issue());
        TransferLog.mode(context, TransferLog.OFF);
        Tasks.Progress move = new Tasks.Progress();
        assertTrue(move.run(() -> store.copy(FileStore.local(source), FileStore.local(out), true)).file.exists());
        assertEquals("", move.logId);
        assertEquals("", failure("EACCES"));
        assertEquals(1L, entries().stream().filter(e -> e.name().startsWith(prefix)).count());
    }

    @Test public void cancellationIsSeparateFromFailure() throws Exception {
        var progress = new Tasks.Progress();
        File f = file("cancelled.bin");
        progress.cancelled.set(true);
        assertThrows(Tasks.CancelledException.class,
                () -> progress.run(() -> store.copy(FileStore.local(f), FileStore.local(out), true)));
        Entry entry = record(progress.logId);
        assertEquals(TransferLog.CANCELLED, entry.state());
        assertFalse(entry.issue());
        assertTrue(f.exists());
        assertEquals(0, out.list().length);
    }

    @Test public void errorsOnlyKeepsInterruptedUploadsAndWrappedCleanupFailures() throws Exception {
        TransferLog.mode(context, TransferLog.ERRORS);
        var cancelled = new Tasks.CancelledException();
        cancelled.addSuppressed(new IOException("EIO private-details"));
        for (var reason : List.of(cancelled, new RemoteStorage.InterruptedUpload("private-stage", new Tasks.CancelledException()))) {
            var progress = new Tasks.Progress();
            assertThrows(IOException.class, () -> progress.run(() -> TransferLog.network(context, "上传", () -> {
                throw new IOException("private-wrapper", reason);
            })));
            var entry = record(progress.logId);
            assertEquals(TransferLog.PARTIAL, entry.state());
            assertFalse(entry.detail().contains("private-"));
            assertTrue(entry.error().contains(reason == cancelled ? "清理" : "远程临时文件"));
        }
    }

    @Test public void networkRootLabelAndSessionIdStayOutOfHistoryAndExports() throws Exception {
        var remote = new FileStore.Node("192.0.2.3", null, Uri.parse("netpane://session-id"), true, false, 0, 0);
        var local = FileStore.local(out);
        var error = new IOException("session-id 192.0.2.3 /private-path");
        Entry upload = record(TransferLog.failedBeforeStart(context, false, local, remote, "上传", error));
        Entry download = record(TransferLog.failedBeforeStart(context, false, remote, local, "下载", error));
        assertEquals("网络存储", upload.target());
        assertEquals("网络存储", download.source());
        assertEquals("网络存储", download.name());
        var bytes = new ByteArrayOutputStream();
        TransferLogActivity.writeEntries(bytes, List.of(upload, download));
        String text = bytes.toString(StandardCharsets.UTF_8.name());
        for (String hidden : List.of("192.0.2.3", "session-id", "private-path")) assertFalse(text.contains(hidden));
    }

    @Test public void sanitizedTextExportPreservesCausesButNoCredentialsOrServerReply() throws Exception {
        var error = new AccessDiagnostics.Failure("创建目标", new SecurityException("EACCES sftp://guest:raw-value@host.test/home"));
        error.addSuppressed(new IOException("Password: fixture-value"));
        String id = TransferLog.failedBeforeStart(context, false, FileStore.local(work), FileStore.local(out), "建立传输", error);
        Entry row = record(id);
        assertTrue(row.error().contains("EACCES"));
        assertTrue(row.error().contains("SecurityException"));
        assertTrue(row.error().contains("清理"));
        assertTrue(row.error().contains("权限"));
        var meter = new Tasks.Progress();
        assertThrows(IOException.class, () -> meter.run(() -> TransferLog.network(context, "下载", () -> {
            throw new IOException("private-account /tenant/private 192.0.2.3 server-reply EIO");
        })));
        var network = record(meter.logId);
        assertTrue(network.error().contains("EIO"));
        var bytes = new ByteArrayOutputStream();
        TransferLogActivity.writeEntries(bytes, List.of(row, network));
        String text = bytes.toString(StandardCharsets.UTF_8.name());
        for (String fragment : List.of(BuildConfig.APPLICATION_ID, "fixture-value", "raw-value", "host.test",
                "private-account", "192.0.2.3", "/tenant", "server-reply")) assertFalse(fragment, text.contains(fragment));
        assertTrue(text.contains(id));
        assertTrue(text.contains("下载"));
        for (String input : List.of("Basic private", "Bearer private", "ftp://private@host",
                "user:private@host", "cookie=private", "token: private", "密码：private", "api_key=private"))
            assertFalse(input, TransferLog.clean(input).contains("private"));
    }

    private Entry sample(String id, long time, String state) {
        return new Entry(id, time, "复制", state, id, "a", "b", "测试", "", "", "", 0, 0, "", "test");
    }

    @Test public void boundedHistoryRecoversInterruptedAttemptsAndClearsOnlyTheTestDatabase() {
        String name = prefix + ".db";
        try {
            try (var history = new TransferHistory(context, name)) {
                for (int i = 0; i < TransferLog.LIMIT + 3; i++)
                    history.save(sample("record-" + i, i, TransferLog.SUCCESS));
                history.save(sample("stopped", 900, TransferLog.RUNNING));
                var list = history.entries().rows();
                assertEquals(TransferLog.LIMIT, list.size());
                assertEquals("record-4", list.get(list.size() - 1).id());
                assertEquals(TransferLog.RUNNING, list.get(0).state());
            }
            try (var reopened = new TransferHistory(context, name)) {
                var entry = reopened.entries().rows().get(0);
                assertEquals(TransferLog.INTERRUPTED, entry.state());
                assertTrue(entry.issue());
                reopened.clear();
                assertTrue(reopened.entries().rows().isEmpty());
            }
        } finally { context.deleteDatabase(name); }
    }

    @Test public void failedDatabaseWritesFallBackToBoundedMemoryAndCanBeCleared() {
        try (var history = new TransferHistory(context, null)) {
            history.getWritableDatabase().execSQL("CREATE TRIGGER full BEFORE INSERT ON history BEGIN SELECT RAISE(ABORT, 'full'); END");
            for (int i = 0; i < 23; i++) history.save(sample("entry-" + i, i, TransferLog.FAILED));
            assertTrue(history.entries().storageIssue());
            assertEquals(20, history.entries().rows().size());
            assertEquals("entry-22", history.entries().rows().get(0).id());
            history.clear();
            assertTrue(history.entries().rows().isEmpty());
        }
    }

    @Test public void pendingExportFinishesAfterHistoryScreenCloses() throws Exception {
        String id = failure("ENOENT " + prefix);
        record(id);
        var target = new File(out, "history.txt");
        var unblock = new CountDownLatch(1);
        try (var scenario = ActivityScenario.launch(TransferLogActivity.class)) {
            TransferLog.IO.submit(() -> unblock.await(15, TimeUnit.SECONDS));
            scenario.onActivity(a -> a.exportRecords(Uri.fromFile(target), Set.of(id)));
        } finally { unblock.countDown(); }
        long end = android.os.SystemClock.uptimeMillis() + 6000;
        while (android.os.SystemClock.uptimeMillis() < end) {
            if (target.isFile() && new String(Files.readAllBytes(target.toPath()), StandardCharsets.UTF_8).contains(id)) return;
            Thread.sleep(30);
        }
        fail("The export must not depend on the closed screen");
    }

    @Test public void recoveryDialogKeepsRestoreActionsAndOpensTheMatchingLog() throws Exception {
        var root = Uri.parse(BatchCopyInstrumentedTest.grantFixture(context).getString("uri"));
        var resolver = context.getContentResolver();
        var control = Uri.parse("content://" + CountingDocumentsProvider.AUTHORITY);
        var fixture = new Bundle();
        fixture.putString("name", "record.bin");
        fixture.putString("text", "original");
        var document = resolver.call(control, "seed", null, fixture);
        var node = store.document(DocumentsContract.buildDocumentUriUsingTree(root, document.getString("id")));
        fixture.putString("truncateWriteName", node.name);
        resolver.call(control, "configure", null, fixture);
        var files = work.getCanonicalFile();
        Context isolated = new ContextWrapper(context) {
            @Override public File getFilesDir() { return files; }
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return super.getSharedPreferences(SafRecovery.PREFERENCES.equals(name) ? prefix : name, mode);
            }
        };
        boolean enabled = SafRecovery.enabled(context);
        try {
            if (!enabled) SafRecovery.setEnabled(context, true);
            var error = assertThrows(SafRecovery.RecoveryException.class, () -> SafRecovery.write(isolated, node, file("new.bin")));
            var id = TransferLog.failedBeforeStart(context, false, node, FileStore.local(out), "替换文档", error);
            record(id);
            var device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
            try (var scenario = ActivityScenario.launch(TransferLogActivity.class)) {
                scenario.onActivity(a -> Tasks.showError(a, error, id));
                var link = device.wait(Until.findObject(By.text("查看日志")), 6000);
                assertNotNull(link);
                for (String label : List.of("恢复原件", "查看备份", "稍后")) assertTrue(label, device.hasObject(By.text(label)));
                link.click();
                assertTrue(device.wait(Until.hasObject(By.textContains(id)), 6000));
                device.pressBack();
                device.pressBack();
            }
        } finally {
            if (!enabled) SafRecovery.setEnabled(context, false);
            context.deleteSharedPreferences(prefix);
            resolver.call(control, "reset", null, null);
        }
    }

    @Test public void screenOpensSpecificErrorFiltersAndPreservesSearchAcrossRecreation() throws Exception {
        String id = failure("EACCES " + prefix);
        record(id);
        var device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        var intent = new Intent(context, TransferLogActivity.class).putExtra("record", id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try (var scenario = ActivityScenario.<TransferLogActivity>launch(intent)) {
            assertNotNull(device.wait(Until.findObject(By.textContains(id)), 6000));
            assertNotNull(device.findObject(By.text("复制详情")));
            device.findObject(By.text("关闭")).click();
            device.wait(Until.findObject(By.text("异常")), 5000).click();
            device.findObject(By.desc("搜索传输日志")).setText(prefix);
            scenario.recreate();
            assertNotNull(device.wait(Until.findObject(By.textContains(prefix + ".bin")), 6000));
            scenario.onActivity(a -> {
                ListView list = a.findViewById(android.R.id.list);
                assertEquals(1, list.getCount());
                assertEquals(id, ((Entry) list.getItemAtPosition(0)).id());
            });
            device.findObject(By.desc("导出筛选结果")).click();
            assertNotNull(device.wait(Until.findObject(By.text("导出 1 条记录？")), 5000));
            device.findObject(By.text("取消")).click();
            device.wait(Until.findObject(By.desc("日志设置")), 5000).click();
            assertNotNull(device.wait(Until.findObject(By.text("记录范围")), 5000));
        }
    }
}
