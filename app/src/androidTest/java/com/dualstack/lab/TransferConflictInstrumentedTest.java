package com.dualstack.lab;

import android.content.Context;
import android.os.SystemClock;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.UiDevice;
import androidx.test.uiautomator.UiObject2;
import androidx.test.uiautomator.Until;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class TransferConflictInstrumentedTest {
    @Test @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    public void conflictAndPreviewUseCurrentMaterialAndAccent() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        UiDevice device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        var appearance = PersonalWallpaper.prefs(context);
        var settings = FileManagerSettings.prefs(context);
        String mode = appearance.getString("mode", null), material = appearance.getString("material", null);
        String image = appearance.getString(PersonalWallpaper.IMAGE, null);
        boolean enabled = appearance.getBoolean(PersonalWallpaper.ENABLED, false);
        boolean hadAccent = settings.contains("accent"); int oldAccent = settings.getInt("accent", -1);
        FileStore store = new FileStore(context);
        File root = Files.createTempDirectory(context.getCacheDir().toPath(), "dialog-theme-").toFile();
        File wallpaper = File.createTempFile("wall-test-", ".png", context.getNoBackupFilesDir());
        try (var screen = ActivityScenario.launch(MainActivity.class)) {
            var bmp = android.graphics.Bitmap.createBitmap(128,128,android.graphics.Bitmap.Config.ARGB_8888);
            var canvas = new android.graphics.Canvas(bmp);
            canvas.drawColor(0xff3968a1); var paint = new android.graphics.Paint(); paint.setColor(0xffcf8b85);
            canvas.drawCircle(16,36,60,paint);
            try (var out = new java.io.FileOutputStream(wallpaper)) { assertTrue(bmp.compress(android.graphics.Bitmap.CompressFormat.PNG,100,out)); }
            finally { bmp.recycle(); }
            File dest = new File(root,"目标"); assertTrue(dest.mkdir());
            File source = new File(root,"阅读清单.txt"); Files.write(source.toPath(),new byte[]{65,66});
            Files.write(new File(dest,source.getName()).toPath(),new byte[]{67});
            for (String variant : List.of("classic", "frost", "aurora", "wallpaper")) {
                boolean paper = variant.equals("wallpaper"), night = variant.equals("aurora");
                settings.edit().putInt("accent",night ? 2 : -1).commit();
                appearance.edit().putString("material",paper ? "frost" : variant).putString("mode",night ? "dark" : "light")
                        .putString(PersonalWallpaper.IMAGE,wallpaper.getName()).putBoolean(PersonalWallpaper.ENABLED,paper).commit();
                screen.onActivity(a -> {
                    a.applyAppearance();
                    TransferPlan.resolve(a, store, List.of(FileStore.local(source)), FileStore.directory(dest,false), night,
                            ignored -> fail("取消不应执行传输"));
                });
                UiObject2 replace = object(device, By.text(night ? "移动并替换" : "复制并替换"));
                assertTrue(replace.isChecked());
                screen.onActivity(a -> {
                    var found = new java.util.ArrayList<android.view.View>();
                    for (var view : android.view.inspector.WindowInspector.getGlobalWindowViews())
                        view.findViewsWithText(found,"同名处理 覆盖",android.view.View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
                    var radio = (android.widget.RadioButton)found.get(0);
                    assertEquals(((android.view.View)radio.getParent()).getWidth(), radio.getWidth());
                    var tint = radio.getButtonTintList();
                    assertEquals(Ui.ACCENT,tint.getColorForState(new int[]{android.R.attr.state_checked},0));
                    assertEquals(Ui.MUTED,tint.getDefaultColor());
                    assertEquals(Ui.interfaceInk(Ui.TEXT),radio.getCurrentTextColor());
                });
                if (paper) PersonalWallpaper.WORKER.submit(() -> {}).get();
                device.waitForIdle();
                assertTrue(device.takeScreenshot(new File(context.getExternalFilesDir(null),"conflict-093-"+variant+".png")));
                object(device,By.desc("同名处理 另存")).click();
                object(device,By.desc("同名处理 预览差异")).click();
                object(device,By.text("同名文件预览")); object(device,By.text("返回处理")).click();
                assertTrue(object(device,By.desc("同名处理 另存")).isChecked());
                object(device,By.text("取消")).click();
                assertTrue(device.wait(Until.gone(By.text("文件已存在")),4000));
            }
        } finally {
            appearance.edit().putString("mode",mode).putString("material",material).putString(PersonalWallpaper.IMAGE,image)
                    .putBoolean(PersonalWallpaper.ENABLED,enabled).commit();
            var edit = settings.edit(); if(hadAccent) edit.putInt("accent",oldAccent); else edit.remove("accent"); edit.commit();
            Ui.configure(context); Files.deleteIfExists(wallpaper.toPath()); store.delete(FileStore.local(root));
        }
    }

    @Test public void sameVolumeThreeGiBMovesKeepTheInode() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        FileStore store = new FileStore(context);
        for (File base : List.of(context.getCacheDir(), context.getExternalFilesDir(null))) {
            File root = Files.createTempDirectory(base.toPath(), "large-move-").toFile();
            try {
                File targetDir = new File(root, "dest"); assertTrue(targetDir.mkdir());
                for (boolean replace : List.of(false, true)) {
                    File source = new File(root, "large-" + replace + ".bin");
                    File target = new File(targetDir, source.getName());
                    if (replace) Files.write(target.toPath(), new byte[]{1});
                    long length = 3L * 1024 * 1024 * 1024 + 19;
                    try (var data = new java.io.RandomAccessFile(source, "rw")) {
                        data.write(31); data.seek(length - 1); data.write(73);
                    }
                    long inode = android.system.Os.stat(source.getPath()).st_ino;
                    Tasks.Progress progress = new Tasks.Progress();
                    var timer = new java.util.Timer(true);
                    timer.schedule(new java.util.TimerTask() {
                        @Override public void run() { progress.cancelled.set(true); }
                    }, 15000);
                    long start = SystemClock.elapsedRealtime();
                    try {
                        if (replace) {
                            TransferPlan plan = new TransferPlan();
                            var dest = FileStore.directory(targetDir, false);
                            var existing = FileStore.local(target);
                            plan.directoryNames.put(dest.key(), Set.of(source.getName()));
                            plan.items.add(new TransferPlan.Item(FileStore.local(source), dest, FileStore.ConflictPolicy.OVERWRITE,
                                    existing, store.identity(existing)));
                            progress.run(() -> store.executePlan(plan, true));
                        } else {
                            progress.run(() -> store.copyAll(List.of(FileStore.local(source)), FileStore.directory(targetDir, false), true));
                        }
                    } finally { timer.cancel(); }
                    long elapsed = SystemClock.elapsedRealtime() - start;
                    assertEquals(inode, android.system.Os.stat(target.getPath()).st_ino);
                    assertFalse(source.exists()); assertEquals(length, target.length()); assertEquals(0, progress.transferred.get());
                    try (var data = new java.io.RandomAccessFile(target, "r")) {
                        assertEquals(31, data.read()); data.seek(length - 1); assertEquals(73, data.read());
                    }
                    android.util.Log.i("Transfer92Perf", "3GiB " + (base.equals(context.getCacheDir()) ? "private" : "shared")
                            + " replace=" + replace + " elapsed=" + elapsed + "ms payload=0");
                }
            } finally { store.delete(FileStore.local(root)); }
        }
    }

    @Test public void crossVolumeOverwriteVerifiesSixtyFourMiBAndRemovesSource() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        FileStore store = new FileStore(context);
        File from = Files.createTempDirectory(context.getCacheDir().toPath(), "cross-move-").toFile();
        File to = Files.createTempDirectory(context.getExternalFilesDir(null).toPath(), "cross-move-").toFile();
        try {
            org.junit.Assume.assumeTrue(android.system.Os.stat(from.getPath()).st_dev != android.system.Os.stat(to.getPath()).st_dev);
            File source = new File(from, "sample.bin"), target = new File(to, "sample.bin");
            byte[] block = new byte[1024 * 1024];
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            new java.util.Random(93).nextBytes(block);
            try (var out = new java.io.FileOutputStream(source)) {
                for (int i = 0; i < 64; i++) { block[0] = (byte)i; out.write(block); digest.update(block); }
            }
            Files.write(target.toPath(), new byte[]{22});
            long start = SystemClock.elapsedRealtime();
            store.copyAll(List.of(FileStore.local(source)), FileStore.directory(to, false), true,
                    FileStore.ConflictPolicy.OVERWRITE, Set.of(target.getName()));
            long elapsed = SystemClock.elapsedRealtime() - start;
            assertFalse(source.exists()); assertEquals(64L * block.length, target.length());
            byte[] expected = digest.digest();
            try (var input = new java.io.FileInputStream(target)) {
                for (int n; (n = input.read(block)) != -1;) digest.update(block, 0, n);
            }
            assertArrayEquals(expected, digest.digest());
            android.util.Log.i("Transfer92Perf", "64MiB cross-volume replace elapsed=" + elapsed + "ms sha256=ok");
        } finally { store.delete(FileStore.local(from)); store.delete(FileStore.local(to)); }
    }

    @Test public void moveConflictCancelAndApplyToRemainingConflicts() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        FileStore store = new FileStore(context);
        UiDevice device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        File root = Files.createTempDirectory(context.getCacheDir().toPath(), "batch-choice-").toFile();
        try (var screen = ActivityScenario.launch(MainActivity.class)) {
            File dest = new File(root, "dest"); assertTrue(dest.mkdir());
            var sources = new java.util.ArrayList<FileStore.Node>();
            for (String name : List.of("first.bin", "second.bin")) {
                File source = new File(root, name); Files.write(source.toPath(), new byte[]{9,8,7});
                Files.write(new File(dest, name).toPath(), new byte[]{1}); sources.add(FileStore.local(source));
            }
            var result = new java.util.concurrent.LinkedBlockingQueue<TransferPlan>();
            for (boolean cancel : List.of(true, false)) {
                screen.onActivity(a -> TransferPlan.resolve(a, store, sources, FileStore.directory(dest, false), true, result::add));
                object(device, By.text("文件已存在"));
                assertTrue(object(device, By.text("移动并替换")).isChecked());
                object(device, By.textContains("待写入项: ")); object(device, By.textContains("已存在项: "));
                object(device, By.text("移动但保留两个文件"));
                if (cancel) {
                    object(device, By.text("跳过该文件")).click(); object(device, By.text("取消")).click();
                    assertTrue(result.isEmpty()); assertTrue(sources.get(0).file.exists());
                } else {
                    object(device, By.text("为后续冲突执行相同操作")).click();
                    assertTrue(device.takeScreenshot(new File(context.getExternalFilesDir(null), "move-conflict-preview.png")));
                    object(device, By.text("确定")).click();
                    TransferPlan plan = result.poll(10, java.util.concurrent.TimeUnit.SECONDS);
                    assertNotNull(plan); assertEquals(2, plan.items.size()); store.executePlan(plan, true);
                    for (var source : sources) {
                        assertFalse(source.file.exists()); assertArrayEquals(new byte[]{9,8,7}, Files.readAllBytes(new File(dest, source.name).toPath()));
                    }
                }
            }
        } finally { store.delete(FileStore.local(root)); }
    }

    @Test public void overwriteReplacesOnlyRegularTargetsAndMoveRemovesSourceAfterCommit() throws Exception {
        File root = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath(),
                "copy-overwrite-").toFile();
        File sourceDir = new File(root, "source"), targetDir = new File(root, "target");
        assertTrue(sourceDir.mkdir()); assertTrue(targetDir.mkdir());
        FileStore store = new FileStore(InstrumentationRegistry.getInstrumentation().getTargetContext());
        try {
            File source = new File(sourceDir, "same.txt"), target = new File(targetDir, "same.txt");
            Files.write(source.toPath(), "new bytes".getBytes(StandardCharsets.UTF_8));
            Files.write(target.toPath(), "old bytes".getBytes(StandardCharsets.UTF_8));
            List<FileStore.Node> replaced = store.copyAll(List.of(FileStore.local(source)), FileStore.directory(targetDir, false), false,
                    FileStore.ConflictPolicy.OVERWRITE, Set.of("same.txt"));
            assertEquals(1, replaced.size()); assertEquals(target.getCanonicalPath(), replaced.get(0).file.getCanonicalPath());
            assertEquals("new bytes", read(target)); assertTrue(source.isFile());

            File moveSource = new File(sourceDir, "move.txt"), moveTarget = new File(targetDir, "move.txt");
            Files.write(moveSource.toPath(), "replacement".getBytes(StandardCharsets.UTF_8));
            Files.write(moveTarget.toPath(), "old".getBytes(StandardCharsets.UTF_8));
            store.copyAll(List.of(FileStore.local(moveSource)), FileStore.directory(targetDir, false), true,
                    FileStore.ConflictPolicy.OVERWRITE, Set.of("move.txt"));
            assertFalse(moveSource.exists()); assertEquals("replacement", read(moveTarget));

            File directorySource = new File(sourceDir, "blocked"); assertTrue(directorySource.mkdir());
            File directoryTarget = new File(targetDir, "blocked"); assertTrue(directoryTarget.mkdir());
            Files.write(new File(directoryTarget, "keep.txt").toPath(), new byte[]{1});
            try {
                store.copyAll(List.of(FileStore.local(directorySource)), FileStore.directory(targetDir, false), false,
                        FileStore.ConflictPolicy.OVERWRITE, Set.of("blocked"));
                fail("Directory conflict must not be replaced");
            } catch (java.io.IOException expected) { assertTrue(expected.getMessage().contains("普通文件")); }
            assertTrue(new File(directoryTarget, "keep.txt").isFile());
        } finally { store.delete(FileStore.local(root)); }
    }

    @Test public void keepBothPreservesExistingAndSkipLeavesSourceUntouched() throws Exception {
        File root = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath(),
                "copy-conflict-").toFile();
        File sourceDir = new File(root, "source"), targetDir = new File(root, "target");
        assertTrue(sourceDir.mkdir()); assertTrue(targetDir.mkdir());
        FileStore store = new FileStore(InstrumentationRegistry.getInstrumentation().getTargetContext());
        try {
            File source = new File(sourceDir, "same.txt"), existing = new File(targetDir, "same.txt");
            Files.write(source.toPath(), "new".getBytes(StandardCharsets.UTF_8));
            Files.write(existing.toPath(), "old".getBytes(StandardCharsets.UTF_8));
            List<FileStore.Node> kept = store.copyAll(List.of(FileStore.local(source)), FileStore.directory(targetDir, false), false,
                    FileStore.ConflictPolicy.KEEP_BOTH, Set.of("same.txt"));
            assertEquals(1, kept.size()); assertNotEquals("same.txt", kept.get(0).name);
            assertEquals("old", new String(Files.readAllBytes(existing.toPath()), StandardCharsets.UTF_8));
            assertEquals("new", new String(Files.readAllBytes(kept.get(0).file.toPath()), StandardCharsets.UTF_8));

            File moveSource = new File(sourceDir, "same.txt");
            List<FileStore.Node> skipped = store.copyAll(List.of(FileStore.local(moveSource)), FileStore.directory(targetDir, false), true,
                    FileStore.ConflictPolicy.SKIP, Set.of("same.txt"));
            assertTrue(skipped.isEmpty()); assertTrue(moveSource.isFile());
            assertEquals("old", new String(Files.readAllBytes(existing.toPath()), StandardCharsets.UTF_8));
        } finally { store.delete(FileStore.local(root)); }
    }

    @Test @androidx.test.filters.SdkSuppress(minSdkVersion = 27)
    public void guardedLocalOverwriteDoesNotReadTheOldPayload() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        FileStore store = new FileStore(context);
        var work = Files.createTempDirectory(context.getCacheDir().toPath(), "overwrite-io-").toFile();
        var left = new File(work, "left"); var right = new File(work, "right");
        assertTrue(left.mkdir()); assertTrue(right.mkdir());
        File source = new File(left, "same.txt"), target = new File(right, "same.txt");
        try {
            Files.write(source.toPath(), new byte[]{7, 9});
            try (var file = new java.io.RandomAccessFile(target, "rw")) { file.setLength(16L * 1024 * 1024); }
            FileStore.Node existing = FileStore.local(target), parent = FileStore.local(right);
            String version = store.transferTargetVersion(existing, false);
            org.junit.Assume.assumeTrue(version.startsWith("copy-stamp:"));
            var plan = new TransferPlan();
            plan.items.add(new TransferPlan.Item(FileStore.local(source), parent, FileStore.ConflictPolicy.OVERWRITE, existing, version));
            long before = readChars();
            assertEquals(1, store.executePlan(plan, false).size());
            assertTrue("Unexpected read of the old target payload", readChars() - before < 1024 * 1024);
            assertArrayEquals(new byte[]{7, 9}, Files.readAllBytes(target.toPath()));
        } finally { store.delete(FileStore.local(work)); }
    }
    private static long readChars() throws Exception {
        try (var input = new java.io.BufferedReader(new java.io.FileReader("/proc/thread-self/io"))) {
            for (String line; (line = input.readLine()) != null;)
                if (line.startsWith("rchar:")) return Long.parseLong(line.substring(6).trim());
        }
        throw new java.io.IOException("无法获取读取字节统计");
    }
    @Test public void keepBothForRemainingConflictsAlsoAppliesToDirectories() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        UiDevice device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        FileStore store = new FileStore(context);
        File work = Files.createTempDirectory(context.getCacheDir().toPath(), "mixed-conflict-").toFile();
        File left = new File(work, "left"), right = new File(work, "right");
        assertTrue(new File(left, "folder").mkdirs()); assertTrue(new File(right, "folder").mkdirs());
        File source = new File(left, "file.txt"), existing = new File(right, "file.txt");
        byte[] newContent = {4}, oldContent = {9};
        Files.write(source.toPath(), newContent); Files.write(existing.toPath(), oldContent);
        try (var scenario = ActivityScenario.launch(MainActivity.class)) {
            var result = new java.util.concurrent.ArrayBlockingQueue<TransferPlan>(1);
            var nodes = List.of(FileStore.local(source), FileStore.local(new File(left, "folder")));
            scenario.onActivity(activity -> TransferPlan.resolve(activity, store, nodes, FileStore.local(right), false, result::add));
            object(device, By.desc("同名处理 另存")).click();
            object(device, By.text("为后续冲突执行相同操作")).click();
            object(device, By.text("确定")).click();
            TransferPlan plan = result.poll(8, java.util.concurrent.TimeUnit.SECONDS);
            assertNotNull("A compatible directory conflict should not prompt again", plan);
            assertEquals(2, store.executePlan(plan, false).size());
            assertArrayEquals(oldContent, Files.readAllBytes(existing.toPath()));
            assertArrayEquals(newContent, Files.readAllBytes(new File(right, "file (1).txt").toPath()));
            assertTrue(new File(right, "folder (1)").isDirectory());
        } finally { store.delete(FileStore.local(work)); }
    }
    @Test public void mergeAllExpandsBothDirectoriesAndAppliesOverwriteToNestedFiles() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        UiDevice device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        FileStore store = new FileStore(context);
        File work = Files.createTempDirectory(context.getCacheDir().toPath(), "merge-ui-").toFile();
        File left = new File(work, "left"), right = new File(work, "right");
        for (String name : List.of("A", "B")) {
            File source = new File(left, name), target = new File(right, name);
            assertTrue(source.mkdirs()); assertTrue(target.mkdirs());
            Files.write(new File(source, "same.txt").toPath(), ("new " + name).getBytes(StandardCharsets.UTF_8));
            Files.write(new File(source, "added.txt").toPath(), ("added").getBytes(StandardCharsets.UTF_8));
            Files.write(new File(target, "same.txt").toPath(), ("old").getBytes(StandardCharsets.UTF_8));
            Files.write(new File(target, "keep.txt").toPath(), ("keep").getBytes(StandardCharsets.UTF_8));
        }
        try (var scenario = ActivityScenario.launch(MainActivity.class)) {
            var result = new java.util.concurrent.ArrayBlockingQueue<TransferPlan>(1);
            var sources = List.of(FileStore.local(new File(left, "A")), FileStore.local(new File(left, "B")));
            scenario.onActivity(activity -> TransferPlan.resolve(activity, store, sources, FileStore.local(right), false, result::add));
            object(device, By.desc("同名处理 合并")).click();
            object(device, By.text("为后续冲突执行相同操作")).click();
            object(device, By.text("确定")).click();
            object(device, By.desc("同名处理 覆盖")).click();
            object(device, By.text("为后续冲突执行相同操作")).click();
            object(device, By.text("确定")).click();
            TransferPlan plan = result.poll(8, java.util.concurrent.TimeUnit.SECONDS);
            assertNotNull(plan);
            assertEquals(2, plan.mergedTargets.size());
            assertEquals(4, store.executePlan(plan, false).size());
            for (String name : List.of("A", "B")) {
                File target = new File(right, name);
                assertEquals("new " + name, read(new File(target, "same.txt")));
                assertEquals("added", read(new File(target, "added.txt")));
                assertEquals("keep", read(new File(target, "keep.txt")));
            }
        } finally { store.delete(FileStore.local(work)); }
    }
    @Test public void transferDialogOffersKeepBothAndSkipForExistingNames() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        UiDevice device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        var preferences = context.getSharedPreferences("MainActivity", 0); Map<String, ?> previous = new HashMap<>(preferences.getAll());
        File root = Files.createTempDirectory(context.getCacheDir().toPath(), "copy-conflict-ui-").toFile();
        File left = new File(root, "left"), right = new File(root, "right"); assertTrue(left.mkdir()); assertTrue(right.mkdir());
        File source = new File(left, "same.txt"), existing = new File(right, "same.txt");
        Files.write(source.toPath(), "new".getBytes(StandardCharsets.UTF_8)); Files.write(existing.toPath(), "old".getBytes(StandardCharsets.UTF_8));
        ActivityScenario<MainActivity> scenario = null;
        try {
            device.executeShellCommand("cmd appops set " + context.getPackageName() + " MANAGE_EXTERNAL_STORAGE allow");
            preferences.edit().clear().putString("left", left.getPath()).putString("right", right.getPath()).commit();
            scenario = ActivityScenario.launch(MainActivity.class);
            longPressLeftRow(device, "same.txt");
            object(device, By.desc("文件操作 复制")).click();
            object(device, By.text("文件已存在")); object(device, By.desc("同名处理 预览差异")).click();
            object(device, By.textContains("文本差异 1 行")); object(device, By.text("返回处理")).click();
            object(device, By.desc("同名处理 另存")).click(); object(device, By.text("确定")).click();
            File renamed = new File(right, "same (1).txt"); awaitContent(renamed, "new");
            assertEquals("old", read(existing)); assertEquals("new", read(renamed));
            waitNotBusy(scenario);

            scenario.onActivity(TransferConflictInstrumentedTest::reloadLeft);
            longPressLeftRow(device, "same.txt"); object(device, By.desc("文件操作 复制")).click();
            object(device, By.text("文件已存在")); object(device, By.text("复制但保留两个文件"));
            object(device, By.desc("同名处理 覆盖")).click(); object(device, By.text("确定")).click();
            awaitContent(existing, "new"); assertEquals("new", read(existing));
            waitNotBusy(scenario);

            File skippedSource = new File(left, "skip.txt"), skippedTarget = new File(right, "skip.txt");
            Files.write(skippedSource.toPath(), "source".getBytes(StandardCharsets.UTF_8));
            Files.write(skippedTarget.toPath(), "target".getBytes(StandardCharsets.UTF_8));
            scenario.onActivity(TransferConflictInstrumentedTest::reloadLeft);
            longPressLeftRow(device, "skip.txt");
            object(device, By.desc("文件操作 复制")).click();
            object(device, By.text("文件已存在")); object(device, By.desc("同名处理 跳过")).click(); object(device, By.text("确定")).click();
            assertEquals("source", read(skippedSource)); assertEquals("target", read(skippedTarget));
        } finally {
            if (scenario != null) scenario.close();
            var editor = preferences.edit().clear();
            for (Map.Entry<String, ?> entry : previous.entrySet()) {
                Object value = entry.getValue();
                if (value instanceof String text) editor.putString(entry.getKey(), text);
                else if (value instanceof Boolean flag) editor.putBoolean(entry.getKey(), flag);
                else if (value instanceof Integer number) editor.putInt(entry.getKey(), number);
                else if (value instanceof Long number) editor.putLong(entry.getKey(), number);
            }
            editor.commit(); new FileStore(context).delete(FileStore.local(root));
        }
    }
    @Test public void partialBatchFailureReportsOnlyUnfinishedSourcesForRetry() throws Exception {
        File root = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath(),
                "copy-partial-").toFile();
        File sourceDir = new File(root, "source"), targetDir = new File(root, "target");
        assertTrue(sourceDir.mkdir()); assertTrue(targetDir.mkdir());
        FileStore store = new FileStore(InstrumentationRegistry.getInstrumentation().getTargetContext());
        try {
            File first = new File(sourceDir, "first.txt"), missing = new File(sourceDir, "missing.txt");
            Files.write(first.toPath(), "done".getBytes(StandardCharsets.UTF_8));
            try {
                store.copyAll(List.of(FileStore.local(first), FileStore.local(missing)), FileStore.directory(targetDir, false), false,
                        FileStore.ConflictPolicy.KEEP_BOTH, Set.of());
                fail("Missing second source should report a partial transfer");
            } catch (Tasks.PartialTransferException partial) {
                assertEquals(1, partial.completed.size()); assertEquals("first.txt", partial.completed.get(0).name);
                assertEquals(List.of(FileStore.local(missing).key()), partial.remaining.stream().map(FileStore.Node::key).toList());
                assertEquals("done", read(new File(targetDir, "first.txt")));
            }
        } finally { store.delete(FileStore.local(root)); }
    }
    @Test public void overwriteWorksForArchiveDestinationsAndArchiveMovesOut() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext(); FileStore store = new FileStore(context);
        File root = Files.createTempDirectory(context.getCacheDir().toPath(), "archive-overwrite-").toFile();
        try {
            File source = new File(root, "same.txt"), archive = new File(root, "target.zip"), target = new File(root, "output");
            Files.write(source.toPath(), "new".getBytes(StandardCharsets.UTF_8)); assertTrue(target.mkdir());
            try (var zip = new java.util.zip.ZipOutputStream(new java.io.FileOutputStream(archive))) {
                zip.putNextEntry(new java.util.zip.ZipEntry("same.txt")); zip.write("old".getBytes(StandardCharsets.UTF_8)); zip.closeEntry();
            }
            FileStore.Node destination = FileStore.archiveNode(FileStore.local(archive), "", true, 0, 0);
            store.copyAll(List.of(FileStore.local(source)), destination, false, FileStore.ConflictPolicy.OVERWRITE, Set.of("same.txt"));
            assertEquals("new", new String(ArchiveOps.bytes(archive, "same.txt", 100), StandardCharsets.UTF_8));
            Files.write(source.toPath(), "move into archive".getBytes(StandardCharsets.UTF_8));
            store.copyAll(List.of(FileStore.local(source)), destination, true, FileStore.ConflictPolicy.OVERWRITE, Set.of("same.txt"));
            assertFalse(source.exists());
            File output = new File(target, "same.txt"); Files.write(output.toPath(), "old target".getBytes(StandardCharsets.UTF_8));
            store.copyAll(List.of(FileStore.archiveNode(FileStore.local(archive), "same.txt", false, 17, 0)),
                    FileStore.directory(target, false), true, FileStore.ConflictPolicy.OVERWRITE, Set.of("same.txt"));
            assertEquals("move into archive", read(output)); assertTrue(ArchiveOps.entryNames(archive).isEmpty());
        } finally { store.delete(FileStore.local(root)); }
    }

    private static UiObject2 object(UiDevice device, androidx.test.uiautomator.BySelector selector) {
        UiObject2 found = device.wait(Until.findObject(selector), 8000); assertNotNull(selector.toString(), found); return found;
    }
    private static void longPressLeftRow(UiDevice device, String name) {
        leftRow(device, name);
        // A refresh can move the row after the accessibility node first appears.
        device.waitForIdle();
        leftRow(device, name).longClick();
    }
    private static UiObject2 leftRow(UiDevice device, String name) {
        UiObject2 pane = object(device, By.desc("左窗口文件列表").hasDescendant(By.text(name)));
        UiObject2 row = pane.findObject(By.text(name)); assertNotNull(name, row); return row;
    }
    private static void reloadLeft(MainActivity activity) {
        try {
            java.lang.reflect.Field field = MainActivity.class.getDeclaredField("left"); field.setAccessible(true);
            Object pane = field.get(activity); java.lang.reflect.Method reload = pane.getClass().getDeclaredMethod("reload");
            reload.setAccessible(true); reload.invoke(pane);
        } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
    }
    private static void waitNotBusy(ActivityScenario<MainActivity> scenario) {
        boolean[] busy = {true}; long until = SystemClock.uptimeMillis() + 10000;
        while (busy[0] && SystemClock.uptimeMillis() < until) {
            scenario.onActivity(activity -> {
                try { var field = MainActivity.class.getDeclaredField("busy"); field.setAccessible(true); busy[0] = field.getBoolean(activity); }
                catch (ReflectiveOperationException error) { throw new AssertionError(error); }
            });
            if (busy[0]) SystemClock.sleep(25);
        }
        assertFalse("Transfer should finish before the next UI action", busy[0]);
    }
    private static String read(File file) throws Exception { return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8); }
    private static void await(File file) {
        long until = SystemClock.uptimeMillis() + 8000;
        while (!file.isFile() && SystemClock.uptimeMillis() < until) SystemClock.sleep(40);
        assertTrue(file.toString(), file.isFile());
    }
    private static void awaitContent(File file, String expected) throws Exception {
        long until = SystemClock.uptimeMillis() + 8000;
        while (SystemClock.uptimeMillis() < until && (!file.isFile() || !expected.equals(read(file)))) SystemClock.sleep(40);
        assertTrue(file.toString(), file.isFile()); assertEquals(expected, read(file));
    }
}
