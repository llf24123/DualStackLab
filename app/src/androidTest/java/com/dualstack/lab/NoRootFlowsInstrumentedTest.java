package com.dualstack.lab;

import android.content.*;
import android.os.SystemClock;
import android.view.*;
import android.widget.ListView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.*;
import org.junit.*;
import org.junit.runner.RunWith;
import java.io.*;
import java.lang.reflect.*;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class NoRootFlowsInstrumentedTest {
    private Context context;
    private UiDevice device;
    private File work, right;
    private SharedPreferences preferences, places;
    private String oldLeft, oldRight, oldBookmarks;
    private ActivityScenario<MainActivity> scenario;
    @Before public void setup() throws Exception {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        device.executeShellCommand("cmd appops set " + context.getPackageName() + " MANAGE_EXTERNAL_STORAGE allow");
        device.executeShellCommand("cmd appops set " + context.getPackageName() + " REQUEST_INSTALL_PACKAGES allow");
        work = Files.createTempDirectory(context.getCacheDir().toPath(), "no-root-flows-").toFile();
        assertTrue(new File(work, "child").mkdir()); right = new File(work, "right"); assertTrue(right.mkdir());
        Files.write(new File(work, "readme.txt").toPath(), new byte[]{1, 2, 3});
        preferences = context.getSharedPreferences("MainActivity", 0); places = context.getSharedPreferences("directory-places", 0);
        oldLeft = preferences.getString("left", null); oldRight = preferences.getString("right", null);
        oldBookmarks = places.getString("bookmarks", null);
        preferences.edit().putString("left", work.getPath()).putString("right", right.getPath()).commit();
    }
    @After public void cleanup() throws Exception {
        if (scenario != null) scenario.close();
        SharedPreferences.Editor editor = preferences.edit();
        if (oldLeft == null) editor.remove("left"); else editor.putString("left", oldLeft);
        if (oldRight == null) editor.remove("right"); else editor.putString("right", oldRight);
        editor.commit();
        if (oldBookmarks == null) places.edit().remove("bookmarks").commit(); else places.edit().putString("bookmarks", oldBookmarks).commit();
        new FileStore(context).delete(FileStore.local(work));
    }
    @Test public void missingBookmarkOpensItsExistingParentAndThePaneRemainsUsable() throws Exception {
        File missing = new File(work, "missing/nested");
        DirectoryPlaces bookmarks = new DirectoryPlaces(context);
        bookmarks.bookmark(DirectoryPlaces.Entry.from(FileStore.directory(missing, false)));
        launch();
        scenario.onActivity(activity -> invoke(activity, "directorySheet"));
        UiObject2 bookmark = device.wait(Until.findObject(By.desc("目录快捷项 nested")), 1500);
        if (bookmark == null) {
            UiObject2 panel = device.wait(Until.findObject(By.desc("最近与书签面板")), 5000); assertNotNull(panel);
            android.graphics.Rect bounds = panel.getVisibleBounds();
            for (int i = 0; i < 4 && bookmark == null; i++) {
                device.swipe(bounds.centerX(), bounds.bottom - 30, bounds.centerX(), bounds.top + 30, 12);
                bookmark = device.wait(Until.findObject(By.desc("目录快捷项 nested")), 1000);
            }
        }
        assertNotNull(bookmark); bookmark.click();
        await(work);
        device.wait(Until.gone(By.desc("最近与书签面板")), 5000);
        UiObject2 child = device.wait(Until.findObject(By.text("child")), 5000); assertNotNull(child); child.click();
        await(new File(work, "child"));
    }
    @Test public void failedNavigationRestoresLocationFilterAndHistory() throws Exception {
        launch();
        scenario.onActivity(activity -> {
            Object pane = field(activity, "left");
            try {
                Field filter = pane.getClass().getDeclaredField("filter"); filter.setAccessible(true); filter.set(pane, "readme");
                invoke(pane, "apply");
            } catch (Exception error) { throw new RuntimeException(error); }
            invoke(pane, "navigate", FileStore.directory(new File(work, "does-not-exist"), false));
        });
        await(work);
        scenario.onActivity(activity -> {
            Object pane = field(activity, "left");
            assertEquals("readme", field(pane, "filter"));
            assertTrue(((Collection<?>) field(pane, "backHistory")).isEmpty());
            assertEquals(right.getPath(), ((FileStore.Node) field(field(activity, "right"), "location")).path());
        });
    }
    @Test public void iconTapOpensDirectoryAndLongPressStillSelects() throws Exception {
        launch();
        scenario.onActivity(activity -> {
            ListView list = (ListView) field(field(activity, "left"), "list");
            ViewGroup row = (ViewGroup) list.getChildAt(1); row.getChildAt(0).performClick();
        });
        await(new File(work, "child"));
        scenario.onActivity(activity -> {
            Object pane = field(activity, "left"); assertTrue(((Set<?>) field(pane, "selected")).isEmpty()); invoke(pane, "up");
        });
        await(work);
        device.waitForIdle();
        UiObject2 child = device.wait(Until.findObject(By.text("child")), 5000); assertNotNull(child); child.longClick();
        AtomicBoolean selected = new AtomicBoolean();
        long deadline = SystemClock.uptimeMillis() + 3000;
        do {
            scenario.onActivity(activity -> selected.set(!((Set<?>) field(field(activity, "left"), "selected")).isEmpty()));
            if (selected.get()) break;
            SystemClock.sleep(50);
        } while (SystemClock.uptimeMillis() < deadline);
        assertTrue("Long press did not select the row", selected.get());
    }
    @Test public void freshBookmarksContainRequestedPathsAndInitializeOnlyOnce() {
        SharedPreferences isolated = context.getSharedPreferences(work.getName(), 0);
        Context wrapper = new ContextWrapper(context) {
            @Override public SharedPreferences getSharedPreferences(String name, int mode) { return isolated; }
        };
        try {
            DirectoryPlaces first = new DirectoryPlaces(wrapper);
            Set<String> paths = new HashSet<>(); for (DirectoryPlaces.Entry entry : first.entries(true)) paths.add(entry.path());
            assertTrue(paths.containsAll(List.of("/storage/emulated/0/Android/data/com.tencent.mobileqq/Tencent/QQfile_recv",
                    "/storage/emulated/0/Download", "/data/adb",
                    "/storage/emulated/0/Android/data/tw.nekomimi.nekogram/files/Telegram/Telegram Files")));
            first.clear(true); assertTrue(new DirectoryPlaces(wrapper).entries(true).isEmpty());
        } finally { isolated.edit().clear().commit(); }
    }
    @Test public void grantedDocumentSubtreeCannotReachSiblingPackages() {
        DataDocumentsProvider provider = new DataDocumentsProvider();
        String parent = "/storage/emulated/0/Android/data/package.a";
        assertTrue(provider.isChildDocument(parent, parent + "/files/item.txt"));
        assertFalse(provider.isChildDocument(parent, parent + "/../package.b/files/item.txt"));
        assertFalse(provider.isChildDocument(parent, parent + "/files/../../package.b"));
        assertFalse(provider.isChildDocument(parent, parent + "/files//item.txt"));
        assertFalse(provider.isChildDocument(parent, parent + ".other/files"));
    }
    @Test public void apkInstallWithoutRootLaunchesTheSystemInstaller() throws Exception {
        Assume.assumeFalse("Requires a device without granted su", RootAccess.available());
        File apk = new File(work, "fixture-0627.apk");
        try (InputStream input = InstrumentationRegistry.getInstrumentation().getContext().getAssets().open("install-fixture.apk")) {
            Files.copy(input, apk.toPath());
        }
        File staged = ApkInstall.stage(context, FileStore.local(apk));
        Intent install = ApkInstall.normalIntent(context, staged); assertNotNull(install.getComponent());
        launch();
        UiObject2 item = device.wait(Until.findObject(By.text(apk.getName())), 5000); assertNotNull(item); item.click();
        UiObject2 button = device.wait(Until.findObject(By.text("安装")), 10000); assertNotNull(button);
        long deadline = SystemClock.uptimeMillis() + 10000;
        while (!button.isEnabled() && SystemClock.uptimeMillis() < deadline) { SystemClock.sleep(50); button = device.findObject(By.text("安装")); }
        assertNotNull(button); assertTrue(button.isEnabled()); button.click();
        assertTrue("System installer did not open", device.wait(Until.hasObject(By.pkg(install.getComponent().getPackageName())), 15000));
        device.pressBack(); Files.deleteIfExists(staged.toPath());
    }
    private void launch() { scenario = ActivityScenario.launch(MainActivity.class); await(work); }
    private void await(File expected) {
        long deadline = SystemClock.uptimeMillis() + 15000;
        do {
            AtomicBoolean ready = new AtomicBoolean();
            scenario.onActivity(activity -> {
                Object pane = field(activity, "left");
                FileStore.Node location = (FileStore.Node) field(pane, "location");
                ListView list = (ListView) field(pane, "list");
                ready.set(location.path().equals(expected.getPath()) && field(pane, "loading") == null && list.isEnabled() && list.getVisibility() == View.VISIBLE);
            });
            if (ready.get()) return;
            SystemClock.sleep(50);
        } while (SystemClock.uptimeMillis() < deadline);
        fail("Pane did not become usable at " + expected);
    }
    private static Object field(Object target, String name) {
        try { Field field = target.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(target); }
        catch (Exception error) { throw new RuntimeException(error); }
    }
    private static void invoke(Object target, String name, Object... arguments) {
        try {
            for (Method method : target.getClass().getDeclaredMethods()) if (method.getName().equals(name) && method.getParameterCount() == arguments.length) {
                method.setAccessible(true); method.invoke(target, arguments); return;
            }
            throw new NoSuchMethodException(name);
        } catch (Exception error) { throw new RuntimeException(error); }
    }
}
