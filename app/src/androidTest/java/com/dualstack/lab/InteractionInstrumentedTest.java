package com.dualstack.lab;

import android.content.*;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.net.Uri;
import android.os.SystemClock;
import android.view.*;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.*;
import org.junit.*;
import org.junit.runner.RunWith;
import java.io.*;
import java.nio.file.*;
import java.util.zip.*;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class InteractionInstrumentedTest {
    Context context; UiDevice device; File work, left, right, evidence;
    ActivityScenario<?> scenario;
    @Before public void setup() throws Exception {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        device.setOrientationNatural(); device.waitForIdle();
        device.executeShellCommand("cmd appops set " + context.getPackageName() + " MANAGE_EXTERNAL_STORAGE allow");
        work = Files.createTempDirectory(context.getExternalFilesDir(null).toPath(), "interaction-").toFile();
        left = new File(work, "left"); right = new File(work, "right");
        assertTrue(left.mkdir()); assertTrue(right.mkdir());
        evidence = new File(context.getExternalFilesDir(null), "interaction-review-063"); evidence.mkdirs();
        context.getSharedPreferences("MainActivity", 0).edit().clear().putString("left", left.getPath())
                .putString("right", right.getPath()).commit();
        context.getSharedPreferences("terminal-appearance", 0).edit().clear().commit();
    }
    @After public void cleanup() throws Exception {
        if (scenario != null) scenario.close();
        device.unfreezeRotation(); device.setOrientationNatural();
        device.executeShellCommand("cmd uimode night no");
        new FileStore(context).delete(FileStore.local(work));
        context.getSharedPreferences("MainActivity", 0).edit().clear().commit();
        context.getSharedPreferences("terminal-appearance", 0).edit().clear().commit();
    }
    UiObject2 find(BySelector selector) {
        UiObject2 found = device.wait(Until.findObject(selector), 10000);
        if (found == null) try { capture("missing-element-066"); } catch (Exception ignored) { }
        assertNotNull(selector.toString(), found); return found;
    }
    void main() { scenario = ActivityScenario.launch(MainActivity.class); find(By.desc("左窗口文件列表")); }
    void awaitContents(File file, String expected) throws Exception {
        long deadline = SystemClock.uptimeMillis() + 10000;
        while (SystemClock.uptimeMillis() < deadline) {
            if (file.isFile() && new String(Files.readAllBytes(file.toPath())).equals(expected)) return;
            SystemClock.sleep(50);
        }
        fail("Copy not complete: " + file);
    }
    void awaitMode(File file, int expected) throws Exception {
        long deadline = SystemClock.uptimeMillis() + 10000;
        while (SystemClock.uptimeMillis() < deadline) {
            if ((android.system.Os.stat(file.getPath()).st_mode & 07777) == expected) return;
            SystemClock.sleep(50);
        }
        assertEquals(expected, android.system.Os.stat(file.getPath()).st_mode & 07777);
    }
    File zip() throws Exception {
        File file = new File(left, "external.zip");
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(file))) {
            out.putNextEntry(new ZipEntry("inside.txt")); out.write("ZIP_OK".getBytes()); out.closeEntry();
        }
        return file;
    }
    void capture(String name) throws Exception {
        device.waitForIdle(); assertTrue(device.takeScreenshot(new File(evidence, name + ".png")));
        device.dumpWindowHierarchy(new File(evidence, name + ".xml"));
    }
    @Test public void createDialogOffersFileAndFolderDirectly() throws Exception {
        main();
        find(By.desc("新建")).click();
        UiObject2 name = find(By.desc("新建名称"));
        assertFalse(device.hasObject(By.clazz("android.widget.Spinner")));
        capture("create-file-0102");
        name.setText("new-folder");
        find(By.text("文件夹").clazz(android.widget.Button.class)).click();
        find(By.text("new-folder"));
        assertTrue(new File(left, "new-folder").isDirectory());
        find(By.desc("新建")).click();
        find(By.desc("新建名称")).setText("new-file.txt");
        find(By.text("文件").clazz(android.widget.Button.class)).click();
        find(By.text("new-file.txt"));
        assertTrue(new File(left, "new-file.txt").isFile());
    }
    @Test public void extractionCanUseThisPaneAndDeleteOnlyACompletedArchive() throws Exception {
        File archive = zip();
        main();
        find(By.text(archive.getName())).longClick();
        find(By.desc("文件操作 解压")).click();
        assertTrue(find(By.desc("解压文件夹名称")).getText().startsWith("external"));
        capture("extract-0103");
        find(By.text("解压到当前目录").clazz(android.widget.RadioButton.class)).click();
        find(By.text("解压到另一窗口路径").clazz(android.widget.CheckBox.class)).click();
        find(By.text("解压后删除源文件").clazz(android.widget.CheckBox.class)).click();
        find(By.text("确定").clazz(android.widget.Button.class)).click();
        awaitContents(new File(left, "inside.txt"), "ZIP_OK");
        assertTrue(device.wait(Until.gone(By.text(archive.getName())), 10000));
        assertFalse(archive.exists());
        assertFalse(new File(right, "inside.txt").exists());
    }
    @Test public void compressionNamesFollowTheSelectedFileAndFolder() throws Exception {
        File file = new File(left, "笔记.txt");
        Files.write(file.toPath(), new byte[]{42});
        assertTrue(new File(left, "照片.12").mkdir());
        main();
        find(By.text(file.getName())).longClick();
        find(By.desc("文件操作 压缩")).click();
        assertEquals("笔记.txt.zip", find(By.desc("压缩文件名称")).getText());
        find(By.text("取消").clazz(android.widget.Button.class)).click();
        find(By.text("照片.12")).longClick();
        find(By.desc("文件操作 压缩")).click();
        assertEquals("照片.12.zip", find(By.desc("压缩文件名称")).getText());
        find(By.desc("压缩格式")).click();
        find(By.text("7z")).click();
        assertEquals("照片.12.7z", find(By.desc("压缩文件名称")).getText());
    }
    @Test public void batchExtractKeepsArchivePathsAndShowsHiddenEntriesIndependently() throws Exception {
        context.getSharedPreferences("MainActivity", 0).edit().putBoolean("showHidden", false).commit();
        File first = new File(left, "first.zip");
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(first))) {
            out.putNextEntry(new ZipEntry(".hidden/entry.txt")); out.write(42); out.closeEntry();
        }
        File second = new File(left, "second.zip");
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(second))) {
            out.putNextEntry(new ZipEntry("entry.txt")); out.write(91); out.closeEntry();
        }
        Files.write(new File(left, ".local-hidden").toPath(), "hidden".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(new File(right, "first").mkdir());
        main(); find(By.text("first.zip")).click();
        find(By.text(".hidden"));
        device.pressBack(); find(By.text("first.zip"));
        assertFalse(device.hasObject(By.text(".local-hidden")));
        swipeRow(true, "first.zip", true);
        swipeRow(true, "second.zip", true);
        find(By.textContains("已选择 2 项"));
        find(By.desc("操作")).click();
        find(By.desc("文件操作 批量解压"));
        assertFalse(device.hasObject(By.desc("文件操作 批量重命名")));
        assertFalse(device.hasObject(By.desc("文件操作 文件对比")));
        capture("batch-archives");
        find(By.desc("文件操作 批量解压")).click();
        find(By.text("确定").clazz(android.widget.Button.class)).click();
        awaitContents(new File(right, "first (1)/.hidden/entry.txt"), "*");
        awaitContents(new File(right, "second/entry.txt"), "[");
        assertEquals(0, new File(right, "first").list().length);
    }
    @Test public void restoredDirectoryBackGoesToParent() throws Exception {
        Files.write(new File(left, "back.txt").toPath(), "back".getBytes()); main(); find(By.text("back.txt"));
        device.pressBack(); find(By.desc("双栈 Lab · " + work.getPath()));
        assertTrue(device.hasObject(By.desc("左窗口文件列表"))); capture("back-parent");
    }
    @Test public void rootNeedsTwoBackActionsToExit() throws Exception {
        Intent intent = new Intent(context, MainActivity.class).putExtra("navigatePath", "/");
        scenario = ActivityScenario.launch(intent); find(By.desc("双栈 Lab · /"));
        device.pressBack(); assertTrue(device.hasObject(By.desc("双栈 Lab · /")));
        device.pressBack(); assertTrue(device.wait(Until.gone(By.desc("左窗口文件列表")), 5000));
    }
    @Test public void longPressMenuCopiesRenamesAndBookmarks() throws Exception {
        Files.write(new File(left, "note.txt").toPath(), "COPY_OK".getBytes());
        File folder = new File(left, "bookmarked"); assertTrue(folder.mkdir()); main();
        find(By.text("note.txt")).longClick();
        for (String label : new String[]{"复制", "移动", "删除", "重命名", "工具", "压缩", "属性", "分享", "打开方式…", "添加书签"})
            find(By.desc("文件操作 " + label));
        assertNoExtraction();
        capture("file-actions-light"); find(By.desc("文件操作 复制")).click();
        assertTrue(device.wait(Until.findObject(By.desc("右窗口文件列表")), 5000) != null);
        long end = SystemClock.uptimeMillis() + 10000;
        awaitContents(new File(right, "note.txt"), "COPY_OK");
        assertTrue(device.wait(Until.gone(By.desc("取消")), 5000));
        assertEquals("COPY_OK", new String(Files.readAllBytes(new File(right, "note.txt").toPath())));
        find(By.desc("左窗口文件列表")).findObject(By.text("note.txt")).longClick();
        find(By.desc("文件操作 重命名")).click(); find(By.clazz(android.widget.EditText.class)).setText("renamed.txt");
        find(By.text("保存")).click(); find(By.text("renamed.txt"));
        find(By.text("bookmarked")).longClick(); assertFalse(find(By.desc("文件操作 分享")).isEnabled());
        assertNoExtraction();
        assertFalse(find(By.desc("文件操作 打开方式…")).isEnabled()); capture("folder-actions-light");
        assertTrue(find(By.desc("文件操作 添加书签")).isEnabled());
        find(By.desc("文件操作 添加书签")).click();
        assertTrue("Bookmark action did not close menu", device.wait(Until.gone(By.desc("文件操作 添加书签")), 5000));
        end = SystemClock.uptimeMillis() + 5000;
        while (new DirectoryPlaces(context).entries(true).stream().noneMatch(e -> e.path().equals(folder.getPath()))
                && SystemClock.uptimeMillis() < end) SystemClock.sleep(50);
        assertTrue("Expected " + folder.getPath() + "; actual " + new DirectoryPlaces(context).entries(true),
                new DirectoryPlaces(context).entries(true).stream().anyMatch(e -> e.path().equals(folder.getPath())));
    }
    @Test public void externalViewNavigatesToContainingDirectoryAndBrowsesZip() throws Exception {
        File file = zip();
        Intent intent = ExternalOpenActivity.document(context, new Intent(Intent.ACTION_VIEW, Uri.fromFile(file)));
        scenario = ActivityScenario.launch(intent); find(By.desc("双栈 Lab · " + left.getPath()));
        find(By.text(file.getName())); assertLocated(file);
        find(By.text(file.getName())).click(); find(By.text("inside.txt")); capture("external-zip");
        device.pressBack(); find(By.desc("双栈 Lab · " + left.getPath()));
    }
    @Test public void externalLocationScrollsToTheFileAndKeepsItsMarkAcrossRecreation() throws Exception {
        for (int i = 0; i < 100; i++) Files.write(new File(left, "item-" + i + ".txt").toPath(), new byte[0]);
        File late = new File(left, "z-located.txt");
        Files.write(late.toPath(), new byte[]{65});
        Intent original = ExternalOpenActivity.document(context, new Intent(Intent.ACTION_VIEW, Uri.fromFile(late)));
        scenario = ActivityScenario.launch(original);
        find(By.text(late.getName()));
        assertLocated(late);
        scenario.recreate();
        find(By.text(late.getName()));
        assertLocated(late);
        File hidden = new File(left, ".hidden-located.txt");
        Files.write(hidden.toPath(), new byte[]{66});
        scenario.close();
        context.getSharedPreferences("MainActivity", 0).edit().putBoolean("showHidden", false).commit();
        scenario = ActivityScenario.launch(ExternalOpenActivity.document(context, new Intent(Intent.ACTION_VIEW, Uri.fromFile(hidden))));
        find(By.text(hidden.getName()));
        assertLocated(hidden);
    }
    @Test public void explicitFilterExcludesMarkedExternalFileFromSelectAll() throws Exception {
        File marked = new File(left, "external-mark.txt");
        File match = new File(left, "visible-result.txt");
        Files.write(marked.toPath(), new byte[]{65});
        Files.write(match.toPath(), new byte[]{66});
        Intent original = ExternalOpenActivity.document(context, new Intent(Intent.ACTION_VIEW, Uri.fromFile(marked)));
        scenario = ActivityScenario.launch(original);
        find(By.text(marked.getName()));
        assertLocated(marked);

        find(By.desc("同步另一窗口")).longClick();
        find(By.desc("快速过滤关键字")).setText("visible-result");
        find(By.desc("完成过滤")).click();
        assertTrue(device.wait(Until.gone(By.text(marked.getName())), 10000));
        find(By.text(match.getName()));
        scenario.onActivity(activity -> {
            Object pane = ManualAlignmentInstrumentedTest.field(activity, "left");
            ManualAlignmentInstrumentedTest.invoke(pane, "selectAll");
            assertEquals(java.util.Set.of(FileStore.local(match, ((FileStore.Node) ManualAlignmentInstrumentedTest.field(pane, "location")).root).key()),
                    ManualAlignmentInstrumentedTest.field(pane, "selected"));
        });
    }

    private void assertLocated(File file) throws Exception {
        String canonical = file.getCanonicalPath();
        scenario.onActivity(a -> {
            Object pane = ManualAlignmentInstrumentedTest.field(a, "left");
            assertEquals(canonical, ManualAlignmentInstrumentedTest.field(pane, "marked"));
            assertTrue(((java.util.Set<?>)ManualAlignmentInstrumentedTest.field(pane, "selected")).isEmpty());
        });
    }
    @Test public void archiveNavigationShowsItsLocationBeforeTheIndexFinishes() throws Exception {
        zip(); main(); find(By.text("external.zip"));
        java.util.concurrent.CountDownLatch locked = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Tasks.IO.execute(() -> {
            synchronized (ArchiveOps.class) {
                locked.countDown();
                try { release.await(10, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        });
        assertTrue(locked.await(5, java.util.concurrent.TimeUnit.SECONDS));
        try {
            find(By.text("external.zip")).click();
            boolean[] entered = {false};
            long deadline = SystemClock.uptimeMillis() + 2000;
            while (!entered[0] && SystemClock.uptimeMillis() < deadline) {
                scenario.onActivity(a -> {
                    try {
                        java.lang.reflect.Field leftField = MainActivity.class.getDeclaredField("left"); leftField.setAccessible(true);
                        Object pane = leftField.get(a);
                        java.lang.reflect.Field location = pane.getClass().getDeclaredField("location"); location.setAccessible(true);
                        entered[0] = ((FileStore.Node) location.get(pane)).container != null;
                    } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
                });
                if (!entered[0]) SystemClock.sleep(20);
            }
            assertTrue("Navigation waited for a redundant preflight listing", entered[0]);
        } finally { release.countDown(); }
        find(By.text("inside.txt"));
        device.pressBack(); find(By.text("external.zip"));
    }
    @Test public void externalFileProviderNavigatesToOriginalWithoutImport() throws Exception {
        File shared = new File(context.getCacheDir(), "shared"); shared.mkdirs();
        File file = new File(shared, "stream.zip"); Files.copy(zip().toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        Uri uri = androidx.core.content.FileProvider.getUriForFile(context, context.getPackageName() + ".files", file);
        Intent intent = new Intent(Intent.ACTION_SEND).setType("application/zip").putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).setClass(context, MainActivity.class);
        scenario = ActivityScenario.launch(ExternalOpenActivity.document(context, intent)); find(By.desc("双栈 Lab · " + shared.getCanonicalPath()));
        assertTrue(file.exists()); find(By.text("stream.zip")); assertLocated(file);
        find(By.text("stream.zip")).click(); find(By.text("inside.txt"));
        capture("external-stream-zip");
    }
    @Test public void externalAppContentUriLocatesOriginalAndPipeDoesNotImport() throws Exception {
        device.executeShellCommand("cmd appops set com.dualstack.lab.test MANAGE_EXTERNAL_STORAGE allow");
        File base = new File("/storage/emulated/0/Download/dualstack-external-069");
        assertTrue(base.isDirectory() || base.mkdirs());
        File original = new File(base, "external-app.zip"); Files.write(original.toPath(), ExternalFixtureProvider.zipBytes());
        try {
            Uri disk = Uri.parse("content://" + ExternalFixtureProvider.AUTHORITY + "/disk").buildUpon()
                    .appendQueryParameter("path", original.getPath()).build();
            Intent intent = new Intent(Intent.ACTION_VIEW, disk).setClass(context, MainActivity.class)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            scenario = ActivityScenario.launch(ExternalOpenActivity.document(context, intent));
            find(By.desc("双栈 Lab · " + base.getPath())); find(By.text("external-app.zip"));
            find(By.text("external-app.zip")).click(); find(By.text("provider.txt")); device.pressBack();
            find(By.desc("双栈 Lab · " + base.getPath())); scenario.close(); scenario = null;
            File imported = new File(context.getFilesDir(), "received-files");
            int before = imported.exists() ? imported.list().length : 0;
            Intent pipe = new Intent(Intent.ACTION_VIEW, Uri.parse("content://" + ExternalFixtureProvider.AUTHORITY + "/pipe"))
                    .setClass(context, MainActivity.class).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            scenario = ActivityScenario.launch(ExternalOpenActivity.document(context, pipe));
            find(By.text("provider.txt")); capture("external-uri-original-069");
            assertEquals(before, imported.exists() ? imported.list().length : 0); assertTrue(original.exists());
            device.pressBack(); find(By.desc("双栈 Lab · " + left.getPath()));
        } finally { Files.deleteIfExists(original.toPath()); }
    }
    @Test public void propertiesEditOctalAndCheckboxesForFileAndDirectory() throws Exception {
        File privateWork = Files.createTempDirectory(context.getCacheDir().toPath(), "permissions-ui-").toFile();
        File file = new File(privateWork, "mode.txt"), folder = new File(privateWork, "mode-folder");
        Files.write(file.toPath(), new byte[]{65}); assertTrue(folder.mkdir()); android.system.Os.chmod(file.getPath(), 0644);
        try {
            Intent incoming = new Intent(context, MainActivity.class).putExtra("navigatePath", privateWork.getPath());
            scenario = ActivityScenario.launch(incoming); find(By.text("mode.txt")).longClick();
            find(By.desc("文件操作 属性")).click();
            find(By.text("更多").clazz(android.widget.Button.class)).click(); find(By.text("文件权限")).click();
            UiObject2 octal = find(By.desc("八进制权限")); octal.setText("900");
            assertFalse(find(By.text("保存权限")).isEnabled());
            octal.setText("600"); find(By.desc("所有者执行")).click();
            assertEquals("700", find(By.desc("八进制权限")).getText());
            capture("permissions-file-069"); find(By.text("保存权限")).click();
            assertTrue(device.wait(Until.gone(By.desc("八进制权限")), 5000));
            awaitMode(file, 0700);
            find(By.text("关闭").clazz(android.widget.Button.class)).click();
            find(By.text("mode-folder")).longClick(); find(By.desc("文件操作 属性")).click();
            find(By.text("更多").clazz(android.widget.Button.class)).click(); find(By.text("文件权限")).click();
            find(By.desc("八进制权限")).setText("750"); capture("permissions-folder-069");
            find(By.text("保存权限")).click();
            assertTrue(device.wait(Until.gone(By.desc("八进制权限")), 5000));
            awaitMode(folder, 0750);
            find(By.text("关闭").clazz(android.widget.Button.class)).click();
        } finally { new FileStore(context).delete(FileStore.local(privateWork)); }
    }
    private void assertNoExtraction() {
        find(By.desc("文件操作 复制"));
        scenario.onActivity(activity -> {
            var dialog = (android.app.Dialog) ManualAlignmentInstrumentedTest.field(activity, "fileMenu");
            var matches = new java.util.ArrayList<View>();
            // Include buttons below the visible area of the scroll view.
            dialog.getWindow().getDecorView().findViewsWithText(matches, "解压", View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
            assertTrue(matches.isEmpty());
        });
    }
    @Test public void mixedSelectionHidesExtractionWithoutChangingArchiveMenu() throws Exception {
        zip();
        Files.write(new File(left, "note.txt").toPath(), "plain".getBytes());
        main(); find(By.text("external.zip"));
        swipeRow(true, "external.zip", true);
        swipeRow(true, "note.txt", true);
        find(By.textContains("已选择 2 项"));
        find(By.desc("操作")).click();
        assertNoExtraction();
        assertFalse(device.hasObject(By.desc("文件操作 重命名")));
        find(By.desc("关闭文件操作")).click();
        find(By.text("external.zip")).longClick();
        assertTrue(find(By.desc("文件操作 重命名")).isEnabled());
        UiObject2 menu = find(By.desc("文件操作列表"));
        if (!device.hasObject(By.desc("文件操作 解压"))) menu.scroll(Direction.DOWN, .5f);
        assertTrue(find(By.desc("文件操作 解压")).isEnabled());
        capture("single-archive");
    }
    @Test public void mainArchiveMenuExtractsWholeArchiveAndCopiesOrdinaryMembers() throws Exception {
        File archive = zip(); main(); find(By.text("external.zip")).longClick();
        find(By.desc("文件操作 解压")).click(); find(By.desc("解压文件夹名称")).setText("whole");
        find(By.text("确定").clazz(android.widget.Button.class)).click();
        awaitContents(new File(right, "whole/inside.txt"), "ZIP_OK"); find(By.text("whole"));
        find(By.desc("左窗口文件列表")).findObject(By.text("external.zip")).click(); find(By.text("inside.txt")).longClick();
        assertNoExtraction();
        find(By.desc("文件操作 复制")).click();
        awaitContents(new File(right, "inside.txt"), "ZIP_OK");
        assertTrue(archive.exists()); assertTrue(new File(right, "whole/inside.txt").exists());
    }
    @Test public void onlyArchiveFilesOfferExtractionIncludingNestedArchives() throws Exception {
        File archive = zip();
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(new File(left, "outer.zip")))) {
            out.putNextEntry(new ZipEntry("inner.ZIP"));
            Files.copy(archive.toPath(), out);
            out.closeEntry();
            out.putNextEntry(new ZipEntry("folder.zip/")); out.closeEntry();
        }
        main(); find(By.text("outer.zip")).click();
        find(By.text("folder.zip")).longClick();
        assertNoExtraction();
        find(By.desc("关闭文件操作")).click();
        find(By.text("inner.ZIP")).longClick();
        find(By.desc("文件操作 解压")).click();
        assertEquals("inner", find(By.desc("解压文件夹名称")).getText());
        find(By.text("确定").clazz(android.widget.Button.class)).click();
        awaitContents(new File(right, "inner/inside.txt"), "ZIP_OK");
        assertFalse(new File(right, "inner/inner.ZIP").exists());
    }
    @Test public void manifestResolvesExternalZipViewAndShare() {
        Intent view = new Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("content://example/document.zip"), "application/zip")
                .addCategory(Intent.CATEGORY_DEFAULT).setPackage(context.getPackageName());
        assertEquals(ExternalOpenActivity.class.getName(), context.getPackageManager().resolveActivity(view, 0).activityInfo.name);
        Intent share = new Intent(Intent.ACTION_SEND).setType("application/octet-stream").setPackage(context.getPackageName());
        assertEquals(ExternalOpenActivity.class.getName(), context.getPackageManager().resolveActivity(share, 0).activityInfo.name);
    }
    @Test public void repeatedExternalIntentReturnsToSourceAndRecreationPreservesLocation() throws Exception {
        File file = zip();
        Intent incoming = ExternalOpenActivity.document(context, new Intent(Intent.ACTION_VIEW, Uri.fromFile(file)));
        scenario = ActivityScenario.launch(incoming); find(By.text("external.zip")); assertLocated(file);
        find(By.desc("上一级")).click(); find(By.desc("双栈 Lab · " + work.getPath()));
        int[] firstTask = {-1};
        scenario.onActivity(a -> firstTask[0] = a.getTaskId());
        scenario.onActivity(a -> ((MainActivity)a).onNewIntent(new Intent(Intent.ACTION_VIEW, Uri.fromFile(file))));
        find(By.desc("双栈 Lab · " + left.getPath()));
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            var current = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED);
            assertTrue(current.stream().anyMatch(a -> a instanceof MainActivity && a.getTaskId() != firstTask[0] && a.isTaskRoot()));
        });
        device.pressBack(); find(By.desc("双栈 Lab · " + work.getPath()));
        scenario.recreate();
        find(By.desc("双栈 Lab · " + work.getPath()));
    }
    @Test public void multiSelectionMenuMovesToOppositePaneWithoutBatchRename() throws Exception {
        Files.write(new File(left, "one.txt").toPath(), "one".getBytes());
        Files.write(new File(left, "two.txt").toPath(), "two".getBytes());
        main(); find(By.text("one.txt"));
        swipeRow(true, "one.txt", true); swipeRow(true, "two.txt", true); find(By.desc("操作")).click();
        assertNoExtraction();
        for (String label : new String[]{"重命名", "批量重命名", "文件对比"})
            assertFalse(device.hasObject(By.desc("文件操作 " + label)));
        assertTrue(find(By.desc("文件操作 分享")).isEnabled()); find(By.desc("文件操作 移动")).click();
        awaitContents(new File(right, "one.txt"), "one");
        awaitContents(new File(right, "two.txt"), "two");
        assertTrue(device.wait(Until.gone(By.desc("取消")), 5000));
        assertEquals("two", new String(Files.readAllBytes(new File(right, "two.txt").toPath())));
        assertFalse(new File(left, "one.txt").exists()); assertFalse(new File(left, "two.txt").exists());
    }
    private void swipeRow(boolean leftPane, String name, boolean rightwards) {
        android.graphics.Rect bounds = find(By.desc(leftPane ? "左窗口文件列表" : "右窗口文件列表")).getVisibleBounds();
        int y = find(By.text(name)).getVisibleBounds().centerY();
        int a = bounds.left + bounds.width() * 27 / 100, b = bounds.left + bounds.width() * 86 / 100;
        assertTrue(device.swipe(rightwards ? a : b, y, rightwards ? b : a, y, 18));
    }
    @Test public void sidewaysSelectionCopiesFilesAndFoldersAndDoesNotOpenRows() throws Exception {
        Files.write(new File(left, "one.txt").toPath(), "one".getBytes());
        File folder = new File(left, "folder"); assertTrue(folder.mkdir());
        Files.write(new File(folder, "child.txt").toPath(), "child".getBytes());
        main(); find(By.text("one.txt")); swipeRow(true, "folder", true);
        find(By.desc("操作")); assertTrue(device.hasObject(By.text("one.txt")));
        swipeRow(true, "one.txt", false); find(By.textContains("已选择 2 项"));
        find(By.desc("操作")).click(); find(By.desc("文件操作 复制")).click();
        awaitContents(new File(right, "one.txt"), "one"); awaitContents(new File(right, "folder/child.txt"), "child");
        assertTrue(device.wait(Until.gone(By.desc("取消")), 5000));
        swipeRow(false, "one.txt", true); find(By.desc("取消"));
        swipeRow(false, "one.txt", false); assertTrue(device.wait(Until.gone(By.desc("取消")), 5000));
    }
    @Test public void shortOrSlantedStrokesDoNotStartSelection() throws Exception {
        for (int i = 0; i < 30; i++) Files.write(new File(left, String.format(java.util.Locale.ROOT, "row-%02d.txt", i)).toPath(), new byte[]{65});
        main(); scenario.onActivity(activity -> activity.setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT));
        find(By.text("row-05.txt"));
        android.graphics.Rect bounds = find(By.desc("左窗口文件列表")).getVisibleBounds();
        int y = find(By.text("row-05.txt")).getVisibleBounds().centerY(), x = bounds.left + bounds.width() / 3;
        assertTrue("Short sideways nudge", device.swipe(x, y, x + Ui.dp(context, 30), y, 12));
        assertFalse("A short sideways stroke opened the file", device.hasObject(By.desc("保存")));
        assertTrue("Slanted scroll", device.swipe(x, y, x + Ui.dp(context, 60), y - Ui.dp(context, 45), 18));
        SystemClock.sleep(400);
        assertFalse("A short or slanted stroke selected a row", device.hasObject(By.desc("取消")));
        assertTrue("Deliberate swipe", device.swipe(x, y, bounds.left + bounds.width() * 86 / 100, y, 18));
        find(By.desc("取消"));
    }
    @Test public void horizontalThenVerticalStrokeTogglesOnlyTheStartingFile() throws Exception {
        for (int i = 0; i < 3; i++) Files.write(new File(left, "row-" + i + ".txt").toPath(), ("row" + i).getBytes());
        main(); find(By.text("row-2.txt"));
        android.graphics.Rect bounds = find(By.desc("左窗口文件列表")).getVisibleBounds();
        int x = bounds.left + bounds.width() * 28 / 100, end = bounds.left + bounds.width() * 85 / 100;
        int top = find(By.text("row-0.txt")).getVisibleBounds().centerY();
        int bottom = find(By.text("row-2.txt")).getVisibleBounds().centerY();
        for (int count : new int[]{1, 0}) {
            assertTrue(device.swipe(new android.graphics.Point[]{new android.graphics.Point(x, top),
                    new android.graphics.Point(end, top), new android.graphics.Point(end, bottom)}, 14));
            if (count > 0) {
                capture("single-file-stroke");
                assertTrue(find(By.textContains("已选择 ")).getText(),
                        device.hasObject(By.textContains("已选择 1 项")));
            }
            else assertTrue(device.wait(Until.gone(By.desc("取消")), 5000));
        }
        find(By.text("row-0.txt")).click(); find(By.desc("保存"));
    }
    private <T> T descendant(android.view.View view, Class<T> type) {
        if (type.isInstance(view)) return type.cast(view);
        if (view instanceof android.view.ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                T found = descendant(group.getChildAt(i), type); if (found != null) return found;
            }
        }
        return null;
    }
    @Test public void paneShadowsFollowFocusAtAllThreeEdges() throws Exception {
        SharedPreferences appearance = context.getSharedPreferences("appearance", 0);
        String savedMode = appearance.getString("mode", null);
        String savedMaterial = appearance.getString("material", null);
        try {
            for (boolean dark : new boolean[]{false, true}) {
                String mode = dark ? "dark" : "light";
                appearance.edit().putString("mode", mode)
                        .putString("material", dark ? ThemeMaterial.FROST.id : ThemeMaterial.CLASSIC.id).commit();
                main();
                find(By.desc("双栈 Lab · " + left.getPath()));
                assertShadows(true);
                capture("pane-shadows-" + mode + "-left");

                focusPane(false);
                assertShadows(false);
                capture("pane-shadows-" + mode + "-right");
                focusPane(true);
                assertShadows(true);

                device.setOrientationLeft();
                find(By.desc("右窗口文件列表"));
                assertShadows(true);
                scenario.close();
                scenario = null;
                device.setOrientationNatural();
            }
        } finally {
            if (scenario != null) { scenario.close(); scenario = null; }
            appearance.edit().putString("mode", savedMode).putString("material", savedMaterial).commit();
        }
    }

    private void focusPane(boolean useLeft) throws Exception {
        var bounds = find(By.desc(useLeft ? "左窗口文件列表" : "右窗口文件列表")).getVisibleBounds();
        assertTrue(device.click(bounds.centerX(), bounds.centerY()));
        find(By.desc("双栈 Lab · " + (useLeft ? left : right).getPath()));
        SystemClock.sleep(Ui.MOTION_SHORT + 110);
    }

    private void assertShadows(boolean leftActive) {
        scenario.onActivity(activity -> {
            DualPaneLayout panes = descendant(activity.getWindow().getDecorView(), DualPaneLayout.class);
            assertNotNull(panes);
            assertEquals(2, panes.getChildCount());
            int seam = panes.getChildAt(0).getRight();
            assertEquals(seam, panes.getChildAt(1).getLeft());
            assertFalse(panes.isClickable());
            assertFalse(panes.isFocusable());
            SwipeSelectListView list = descendant(panes, SwipeSelectListView.class);
            int top = list.getPaddingTop();
            int bottom = panes.getHeight() - list.getPaddingBottom();
            int y = (top + bottom) / 2;
            Bitmap buffer = Bitmap.createBitmap(panes.getWidth(), panes.getHeight(), Bitmap.Config.ARGB_8888);
            try {
                buffer.eraseColor(Ui.SURFACE);
                panes.draw(new Canvas(buffer));
                for (int side = 0; side < 2; side++) {
                    View pane = panes.getChildAt(side);
                    int x = (pane.getLeft() + pane.getRight()) / 2;
                    int middle = buffer.getPixel(x, y);
                    assertEquals("The centre of the pane stays at its theme colour", Ui.SURFACE, middle);
                    int boundaryX = side == 0 ? seam - 1 : seam + 1;
                    boolean inactive = (side == 0) != leftActive;
                    int[] edgeColours = {
                            buffer.getPixel(boundaryX, y),
                            buffer.getPixel(x, top + Ui.dp(context, 3)),
                            buffer.getPixel(x, bottom - Ui.dp(context, 2))
                    };
                    for (int colour : edgeColours) {
                        if (inactive) assertTrue("Missing inactive gradient in pane " + side, brightness(colour) < brightness(middle));
                        else assertEquals("Gradient spilled into the active pane", middle, colour);
                    }
                    if (top > Ui.dp(context, 3)) assertEquals(middle, buffer.getPixel(x, top - Ui.dp(context, 3)));
                    if (list.getPaddingBottom() > Ui.dp(context, 3)) {
                        assertEquals(middle, buffer.getPixel(x, bottom + Ui.dp(context, 3)));
                    }
                }
            } finally {
                buffer.recycle();
            }
        });
    }

    private static int brightness(int color) { return Color.red(color) + Color.green(color) + Color.blue(color); }

    @Test public void verticalScrollAndParentRowSwipeDoNotSelectFiles() throws Exception {
        for (int i = 0; i < 80; i++) Files.write(new File(left, String.format("vertical-%03d.txt", i)).toPath(), new byte[]{65});
        main(); find(By.text("vertical-000.txt")); swipeRow(true, "..", true);
        assertFalse(device.hasObject(By.desc("取消")));
        android.graphics.Rect bounds = find(By.desc("左窗口文件列表")).getVisibleBounds();
        assertTrue(device.swipe(bounds.centerX(), bounds.bottom - 120, bounds.centerX(), bounds.top + 100, 35));
        assertFalse(device.hasObject(By.desc("取消")));
        capture("vertical-scroll-066");
        scenario.onActivity(a -> {
            SwipeSelectListView list = descendant(a.getWindow().getDecorView(), SwipeSelectListView.class);
            assertTrue("Vertical scroll was blocked", list.getFirstVisiblePosition() > 0);
        });
        assertTrue(device.hasObject(By.desc("双栈 Lab · " + left.getPath())));
    }
    @Test public void selectionStrokeDoesNotSelectNeighboursOrAutoScroll() throws Exception {
        for (int i = 0; i < 100; i++) Files.write(new File(left, String.format("range-%03d.txt", i)).toPath(), new byte[]{65});
        main(); find(By.text("range-000.txt"));
        UiObject2 pane = find(By.desc("左窗口文件列表"));
        android.graphics.Rect bounds = pane.getVisibleBounds();
        int x = bounds.left + bounds.width() * 28 / 100, endX = bounds.left + bounds.width() * 85 / 100;
        int y = find(By.text("range-000.txt")).getVisibleBounds().centerY();
        android.graphics.Point[] points = new android.graphics.Point[24];
        points[0] = new android.graphics.Point(x, y); points[1] = new android.graphics.Point(endX, y);
        for (int i = 2; i < points.length; i++) points[i] = new android.graphics.Point(endX, bounds.bottom - 80);
        assertTrue(device.swipe(points, 16));
        String selected = find(By.textContains("已选择 ")).getText();
        java.util.regex.Matcher count = java.util.regex.Pattern.compile("已选择 (\\d+) 项").matcher(selected);
        assertTrue(selected, count.find());
        assertEquals("A sideways stroke selects only its starting row", 1, Integer.parseInt(count.group(1)));
        assertNotNull(pane.findObject(By.text("range-000.txt")));
        capture("swipe-single-no-autoscroll"); find(By.desc("取消")).click();
        assertTrue(device.wait(Until.gone(By.desc("取消")), 5000));
    }
    @Test public void fileActionsFollowDarkThemeAndFitLandscape() throws Exception {
        Files.write(new File(left, "theme.txt").toPath(), "theme".getBytes());
        device.executeShellCommand("cmd uimode night yes"); main(); find(By.text("theme.txt")).longClick();
        find(By.desc("文件操作 打开方式…")); capture("file-actions-dark");
        find(By.desc("关闭文件操作")).click();
        try {
            device.setOrientationLeft();
            find(By.text("theme.txt")).longClick(); find(By.desc("文件操作 复制")); capture("file-actions-landscape");
            UiObject2 menu = find(By.desc("文件操作列表"));
            for (int i = 0; i < 4 && !device.hasObject(By.desc("文件操作 加入文件篮")); i++)
                menu.scroll(Direction.DOWN, .65f);
            assertTrue(find(By.desc("文件操作 加入文件篮")).isEnabled());
        } finally {
            device.setOrientationNatural();
            device.waitForIdle();
        }
    }
    @Test public void terminalFontBoundsAndPreferencePersist() throws Exception {
        File script = new File(left, "size.sh"); Files.write(script.toPath(), "printf SIZE_READY; sleep 120\n".getBytes());
        Intent intent = new Intent(context, TerminalActivity.class); FileStore.local(script).put(intent);
        scenario = ActivityScenario.launch(intent); find(By.desc("终端输入与输出"));
        scenario.onActivity(a -> {
            TerminalActivity terminal = (TerminalActivity)a;
            for (int i = 0; i < 60; i++) terminal.terminalView().mClient.onScale(1.2f);
            assertEquals(30, terminal.terminalTextSize());
            for (int i = 0; i < 60; i++) terminal.terminalView().mClient.onScale(.8f);
            assertEquals(10, terminal.terminalTextSize());
        });
        scenario.close(); scenario = ActivityScenario.launch(intent);
        scenario.onActivity(a -> assertEquals(10, ((TerminalActivity)a).terminalTextSize()));
    }
    @Test public void terminalPinchChangesSizeAndKeepsRunningSession() throws Exception {
        File script = new File(left, "pinch.sh"); Files.write(script.toPath(), "printf PINCH_READY; read value; printf 'PINCH_INPUT_%s' \"$value\"\n".getBytes());
        Intent intent = new Intent(context, TerminalActivity.class); FileStore.local(script).put(intent);
        scenario = ActivityScenario.launch(intent); find(By.desc("终端输入与输出"));
        long deadline = SystemClock.uptimeMillis() + 10000;
        boolean[] ready = {false}; while (!ready[0] && SystemClock.uptimeMillis() < deadline) {
            scenario.onActivity(a -> ready[0] = ((TerminalActivity) a).terminalText().contains("PINCH_READY")); SystemClock.sleep(50);
        }
        assertTrue(ready[0]); float[] before = {0}, after = {0};
        scenario.onActivity(a -> before[0] = ((TerminalActivity)a).terminalView().mRenderer.getFontWidth());
        find(By.desc("终端输入与输出")).pinchOpen(.65f, 1200);
        scenario.onActivity(a -> after[0] = ((TerminalActivity)a).terminalView().mRenderer.getFontWidth());
        assertTrue("Pinch must increase text size", after[0] > before[0]);
        capture("terminal-pinch-large");
        find(By.desc("终端输入与输出")).pinchClose(.65f, 1200);
        scenario.onActivity(a -> assertTrue(((TerminalActivity)a).terminalView().mRenderer.getFontWidth() < after[0]));
        capture("terminal-pinch-small");
        scenario.onActivity(a -> {
            TerminalActivity t = (TerminalActivity)a;
            t.terminalView().onCreateInputConnection(new android.view.inputmethod.EditorInfo()).commitText("OK\n", 1);
        });
        deadline = SystemClock.uptimeMillis() + 10000; ready[0] = false;
        while (!ready[0] && SystemClock.uptimeMillis() < deadline) {
            scenario.onActivity(a -> ready[0] = ((TerminalActivity) a).terminalText().contains("PINCH_INPUT_OK")); SystemClock.sleep(50);
        }
        assertTrue("Pinch must preserve live input", ready[0]);
    }
}
