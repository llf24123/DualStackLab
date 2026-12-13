package com.dualstack.lab;

import android.content.Context;
import android.os.SystemClock;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.*;
import org.junit.*;
import org.junit.runner.RunWith;
import java.io.File;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class CopyExperienceInstrumentedTest {
    private Context context;
    private UiDevice device;
    private File work;
    private ActivityScenario<MainActivity> screen;
    @Before public void setup() throws Exception {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        work = Files.createTempDirectory(context.getFilesDir().toPath(), "copy-experience-").toFile();
        context.getSharedPreferences("MainActivity", 0).edit().clear()
                .putString("left", work.getPath()).putString("right", work.getPath()).commit();
        screen = ActivityScenario.launch(MainActivity.class);
    }
    @After public void cleanup() throws Exception {
        screen.close(); new FileStore(context).delete(FileStore.local(work));
        context.getSharedPreferences("MainActivity", 0).edit().clear().commit();
    }
    @Test public void copyingCanRunWithoutAProgressDialog() throws Exception {
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1), ended = new CountDownLatch(1);
        CountDownLatch occupied = new CountDownLatch(3), freeIo = new CountDownLatch(1);
        try {
            for (int i = 0; i < 3; i++) Tasks.IO.execute(() -> {
                occupied.countDown();
                try { assertTrue(freeIo.await(10, TimeUnit.SECONDS)); }
                catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new AssertionError(error); }
            });
            assertTrue(occupied.await(5, TimeUnit.SECONDS));
            screen.onActivity(activity -> {
                try {
                    Method method = MainActivity.class.getDeclaredMethod("mutate", Tasks.Job.class, Tasks.Done.class, boolean.class);
                    method.setAccessible(true);
                    Tasks.Job<Boolean> job = () -> {
                        started.countDown();
                        try { assertTrue(release.await(10, TimeUnit.SECONDS)); return true; }
                        finally { ended.countDown(); }
                    };
                    method.invoke(activity, job, (Tasks.Done<Boolean>) value -> {}, false);
                } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
            });
            assertTrue(started.await(2, TimeUnit.SECONDS)); SystemClock.sleep(800);
            assertFalse("Copy must not open the old modal progress dialog", device.hasObject(By.text("正在处理")));
            find(By.desc("左窗口文件列表"));
        } finally { release.countDown(); freeIo.countDown(); assertTrue(ended.await(5, TimeUnit.SECONDS)); }
    }
    @Test public void apkInformationUsesCompactRowsAndKeepsPathActions() throws Exception {
        screen.onActivity(activity -> {
            try {
                Method method = MainActivity.class.getDeclaredMethod("apkDialog", FileStore.Node.class); method.setAccessible(true);
                method.invoke(activity, FileStore.local(new File(context.getApplicationInfo().sourceDir)));
            } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
        });
        UiObject2 packageName = find(By.desc("包名 " + context.getPackageName()));
        assertEquals(Ui.dp(context, 30), packageName.getVisibleBounds().height());
        UiObject2 path = find(By.descStartsWith("数据目录 1 "));
        android.graphics.Rect first = path.getVisibleBounds();
        android.graphics.Rect second = find(By.descStartsWith("数据目录 2 ")).getVisibleBounds();
        UiObject2 apkPath = find(By.descStartsWith("APK 路径 "));
        android.graphics.Rect apk = apkPath.getVisibleBounds();
        assertEquals(packageName.getVisibleBounds().height(), first.height());
        assertEquals(first.height(), second.height()); assertEquals(second.height(), apk.height());
        assertEquals(first.bottom, second.top); assertEquals(second.bottom, apk.top);
        find(By.descStartsWith("UID "));
        find(By.descStartsWith("签名状态 V"));
        find(By.desc("加固状态 未检测到加固特征"));
        assertTrue(device.takeScreenshot(new File(context.getExternalFilesDir(null), "apk-info-0619.png")));
        apkPath.longClick();
        var clipboard = context.getSystemService(android.content.ClipboardManager.class);
        assertEquals(context.getApplicationInfo().sourceDir, clipboard.getPrimaryClip().getItemAt(0).getText().toString());
        path.click();
        assertTrue(device.wait(Until.gone(By.desc("包名 " + context.getPackageName())), 5000));
    }

    @Test public void copyingRefreshesOnlyTheDestinationPane() throws Exception {
        File from = new File(work, "from"), to = new File(work, "to");
        assertTrue(from.mkdir()); assertTrue(to.mkdir());
        File original = new File(from, "copy-only.txt");
        byte[] payload = "payload".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.write(original.toPath(), payload);
        screen.close();
        context.getSharedPreferences("MainActivity", 0).edit()
                .putString("left", from.getPath()).putString("right", to.getPath()).commit();
        screen = ActivityScenario.launch(MainActivity.class);
        find(By.desc("左窗口文件列表"));
        int[] generations = new int[2];
        screen.onActivity(activity -> {
            try {
                Object left = field(activity, "left"), right = field(activity, "right");
                generations[0] = (int) field(left, "generation");
                generations[1] = (int) field(right, "generation");
                Method transfer = MainActivity.class.getDeclaredMethod("transfer", java.util.List.class,
                        left.getClass(), right.getClass(), boolean.class);
                transfer.setAccessible(true);
                transfer.invoke(activity, java.util.List.of(FileStore.local(original)), left, right, false);
            } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
        });
        long deadline = SystemClock.uptimeMillis() + 7000;
        var refreshed = new java.util.concurrent.atomic.AtomicBoolean();
        do {
            screen.onActivity(activity -> {
                try {
                    Object left = field(activity, "left"), right = field(activity, "right");
                    assertEquals(generations[0], field(left, "generation"));
                    refreshed.set((int) field(right, "generation") > generations[1]);
                } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
            });
            if (refreshed.get()) break;
            SystemClock.sleep(40);
        } while (SystemClock.uptimeMillis() < deadline);
        assertTrue(refreshed.get());
        assertArrayEquals(payload, Files.readAllBytes(new File(to, original.getName()).toPath()));
    }

    private static Object field(Object target, String name) throws ReflectiveOperationException {
        var field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
    private UiObject2 find(BySelector selector) {
        UiObject2 item = device.wait(Until.findObject(selector), 10000);
        assertNotNull(selector.toString(), item); return item;
    }
}
