package com.dualstack.lab;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.*;
import android.os.SystemClock;
import android.widget.ListView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry;
import androidx.test.runner.lifecycle.Stage;
import androidx.test.uiautomator.*;
import org.junit.*;
import org.junit.runner.RunWith;
import java.io.File;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class ExternalTaskInstrumentedTest {
    private final android.app.Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private final Context app = instrumentation.getTargetContext();
    private final UiDevice device = UiDevice.getInstance(instrumentation);
    private final SharedPreferences prefs = app.getSharedPreferences("MainActivity", 0);
    private final File archive = new File("/storage/emulated/0/Download/dualstack-external-069/from-sender.zip");
    private Map<String, ?> saved;
    private File work, left, right;
    private MainActivity original;
    private ActivityScenario<MainActivity> scenario;
    private boolean created;
    private final CountDownLatch release = new CountDownLatch(1);

    private UiObject2 ui(BySelector selector) {
        UiObject2 view = device.wait(Until.findObject(selector), 10000);
        assertNotNull(selector.toString(), view);
        return view;
    }
    private static Object field(Object item, String key) { return ManualAlignmentInstrumentedTest.field(item, key); }
    private MainActivity current() {
        AtomicReference<MainActivity> result = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            for (Activity a : ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED))
                if (a instanceof MainActivity main) result.set(main);
        });
        assertNotNull(result.get());
        return result.get();
    }
    @Before public void setup() throws Exception {
        String sender = instrumentation.getContext().getPackageName();
        device.executeShellCommand("cmd appops set " + sender + " MANAGE_EXTERNAL_STORAGE allow");
        saved = new HashMap<>(prefs.getAll());
        work = Files.createTempDirectory(app.getCacheDir().toPath(), "new-task-").toFile();
        left = new File(work, "left"); right = new File(work, "right");
        assertTrue(left.mkdir()); assertTrue(right.mkdir());
        for (int i = 0; i < 80; i++) Files.write(new File(left, "row-" + i + ".txt").toPath(), new byte[0]);
        Files.write(new File(right, "right.txt").toPath(), new byte[0]);
        assertTrue(archive.getParentFile().isDirectory() || archive.getParentFile().mkdirs());
        assertTrue(archive.createNewFile()); created = true;
        Files.write(archive.toPath(), ExternalFixtureProvider.zipBytes());
        prefs.edit().clear().putString("left", left.getPath()).putString("right", right.getPath())
                .putString("filter-left", "row-").putInt("sort-left", 0).commit();
        scenario = ActivityScenario.launch(MainActivity.class);
        ui(By.text("right.txt")); ui(By.text("row-0.txt"));
        scenario.onActivity(a -> {
            original = a;
            Object pane = field(a, "left");
            ((ListView) field(pane, "list")).setSelectionFromTop(31, -6);
            ManualAlignmentInstrumentedTest.invoke(a, "activate", field(a, "right"));
        });
        device.waitForIdle();
        assertOriginal();
    }
    @After public void cleanup() throws Exception {
        release.countDown();
        if (scenario != null) scenario.close();
        if (created) Files.deleteIfExists(archive.toPath());
        if (work != null) new FileStore(app).delete(FileStore.local(work));
        if (saved == null) return;
        SharedPreferences.Editor edit = prefs.edit().clear();
        saved.forEach((k, v) -> {
            if (v instanceof String s) edit.putString(k, s);
            if (v instanceof Integer i) edit.putInt(k, i);
            if (v instanceof Boolean b) edit.putBoolean(k, b);
            if (v instanceof Long n) edit.putLong(k, n);
        });
        edit.commit();
    }
    private void assertOriginal() {
        instrumentation.runOnMainSync(() -> {
            assertFalse(original.isDestroyed());
            Object l = field(original, "left"), r = field(original, "right");
            assertSame(r, field(original, "active"));
            assertEquals(left, ((FileStore.Node) field(l, "location")).file);
            assertEquals(right, ((FileStore.Node) field(r, "location")).file);
            assertEquals("row-", field(l, "filter"));
            assertEquals(31, ((ListView) field(l, "list")).getFirstVisiblePosition());
        });
        assertEquals(left.getPath(), prefs.getString("left", null));
        assertEquals(right.getPath(), prefs.getString("right", null));
        assertEquals("row-", prefs.getString("filter-left", null));
    }
    private String sender() {
        Intent open = new Intent().setClassName(instrumentation.getContext().getPackageName(), ExternalSenderActivity.class.getName())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
        instrumentation.runOnMainSync(() -> original.startActivity(open));
        return ui(By.textStartsWith("来源任务 ")).getText();
    }
    private void returnToMain() {
        device.pressBack();
        ui(By.text("right.txt")); device.waitForIdle();
        assertSame(original, current());
        assertOriginal();
    }
    @Test public void openShareAndClipDataLeaveBothCallerAndDesktopIntact() {
        String source = sender();
        Set<Integer> ids = new HashSet<>();
        for (String button : List.of("外部打开", "外部分享", "剪贴数据分享", "打开只读流")) {
            ui(By.text(button)).click();
            boolean pipe = button.equals("打开只读流");
            ui(By.text(pipe ? "provider.txt" : archive.getName()));
            MainActivity document = current();
            assertNotSame(original, document);
            assertNotEquals(original.getTaskId(), document.getTaskId());
            assertNotEquals(source, "来源任务 " + document.getTaskId());
            assertTrue(ids.add(document.getTaskId()));
            assertTrue(document.isTaskRoot());
            assertFalse(document.getIntent().hasExtra("searchResult"));
            assertFalse(document.getIntent().hasExtra("navigatePath"));
            assertOriginal();
            if (pipe) {
                device.pressBack();
                ui(By.desc("双栈 Lab · " + left.getPath()));
            } else {
                instrumentation.runOnMainSync(() -> assertEquals(archive.getPath(), field(field(document, "left"), "marked")));
            }
            device.pressBack();
            ui(By.text(source));
        }
        returnToMain();
    }
    @Test public void desktopIconReopensOriginalWhileExternalDocumentIsStillOpen() {
        sender();
        ui(By.text("外部打开")).click(); ui(By.text(archive.getName()));
        MainActivity document = current();
        Intent launch = app.getPackageManager().getLaunchIntentForPackage(app.getPackageName());
        assertNotNull(launch);
        instrumentation.runOnMainSync(() -> document.startActivity(launch));
        ui(By.text("row-31.txt")); device.waitForIdle();
        assertSame(original, current()); assertOriginal();
        assertFalse(document.isDestroyed());
        ActivityManager manager = app.getSystemService(ActivityManager.class);
        int documentId = document.getTaskId();
        ActivityManager.AppTask other = manager.getAppTasks().stream()
                .filter(task -> task.getTaskInfo().id == documentId).findFirst().orElseThrow();
        other.moveToFront(); ui(By.text(archive.getName()));
        assertSame(document, current());
        device.pressBack();
        assertTrue(device.wait(Until.gone(By.text(archive.getName())), 5000));
        device.waitForIdle();
        assertFalse(manager.getAppTasks().stream().anyMatch(task -> task.getTaskInfo().id == documentId));
        // After a Recents switch, Android may return to Home. Bring the surviving card to the front.
        manager.getAppTasks().stream().filter(task -> task.getTaskInfo().id == original.getTaskId())
                .findFirst().orElseThrow().moveToFront();
        ui(By.text("right.txt")); assertSame(original, current()); assertOriginal();
    }
    @Test public void completionStaysWithItsOwnerWhenAnotherTaskIsInFront() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        AtomicInteger delivered = new AtomicInteger();
        Tasks.Job<String> work = () -> {
            started.countDown();
            if (!release.await(30, TimeUnit.SECONDS)) throw new java.io.IOException("test timeout");
            return "complete";
        };
        scenario.onActivity(a -> ManualAlignmentInstrumentedTest.invoke(a, "mutate", work,
                (Tasks.Done<String>) result -> delivered.incrementAndGet()));
        assertTrue(started.await(3, TimeUnit.SECONDS));
        String source = sender();
        ui(By.text("外部分享")).click(); ui(By.text(archive.getName()));
        MainActivity document = current();
        instrumentation.runOnMainSync(() -> assertEquals(false, field(document, "busy")));
        assertFalse(device.hasObject(By.desc("文件操作进度")));
        release.countDown();
        long end = SystemClock.uptimeMillis() + 5000;
        while (Tasks.activeMutation() != null && SystemClock.uptimeMillis() < end) SystemClock.sleep(20);
        assertNull(Tasks.activeMutation());
        assertEquals(0, delivered.get());
        device.pressBack(); ui(By.text(source)); returnToMain();
        assertEquals(1, delivered.get());
    }
}
