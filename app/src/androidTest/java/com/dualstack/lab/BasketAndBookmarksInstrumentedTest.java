package com.dualstack.lab;

import android.content.*;
import android.graphics.*;
import android.os.CancellationSignal;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.*;
import org.junit.*;
import org.junit.runner.RunWith;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.zip.*;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class BasketAndBookmarksInstrumentedTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final UiDevice device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
    private final Map<SharedPreferences, Map<String, ?>> previous = new LinkedHashMap<>();
    private File root, left, right;
    private FileStore store;
    @Before public void setup() throws Exception {
        root = Files.createTempDirectory(context.getCacheDir().toPath(), "basket-check-").toFile();
        left = new File(root, "left"); right = new File(root, "right"); assertTrue(left.mkdir()); assertTrue(right.mkdir());
        store = new FileStore(context);
        for (String key : List.of("file-basket", "directory-places", "MainActivity")) {
            var prefs = context.getSharedPreferences(key, 0); previous.put(prefs, new HashMap<>(prefs.getAll())); prefs.edit().clear().commit();
        }
        context.getSharedPreferences("MainActivity", 0).edit().putString("left", left.getPath()).putString("right", right.getPath())
                .putString("home-left", left.getPath()).putString("home-right", right.getPath()).commit();
    }
    @After public void cleanup() throws Exception {
        for (var p : previous.entrySet()) {
            var ed = p.getKey().edit().clear();
            p.getValue().forEach((key, value) -> {
                if (value instanceof String s) ed.putString(key,s); else if (value instanceof Integer n) ed.putInt(key,n);
                else if (value instanceof Boolean b) ed.putBoolean(key,b); else if (value instanceof Long n) ed.putLong(key,n);
            });
            ed.commit();
        }
        store.delete(FileStore.local(root));
    }
    private File text(File parent, String name, String content) throws IOException {
        File file = new File(parent, name); Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8)); return file;
    }
    private UiObject2 item(BySelector by) {
        UiObject2 view = device.wait(Until.findObject(by), 8000); assertNotNull(by.toString(), view); return view;
    }
    private void addFromMenu() {
        var selector = By.desc("文件操作 加入文件篮");
        UiObject2 scroll = item(By.desc("文件操作列表"));
        for (int i = 0; i < 4; i++) {
            UiObject2 row = device.findObject(selector);
            if (row != null && row.getVisibleBounds().height() >= Math.round(40 * context.getResources().getDisplayMetrics().density)) break;
            if (!scroll.scroll(Direction.DOWN, .34f, 460)) break;
        }
        // A fling still in progress consumes the first tap on short screens.
        device.waitForIdle(2000);
        item(selector).click();
        assertTrue(device.wait(Until.gone(By.desc("文件操作列表")), 4000));
    }
    @Test public void collectThenPasteAfterRecreationAndResolveBatchDuplicates() throws Exception {
        text(left, "note.txt", "普通来源");
        File zip = new File(left, "pack.zip"); byte[] data = "归档来源".getBytes(StandardCharsets.UTF_8);
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(zip))) {
            out.putNextEntry(new ZipEntry("note.txt")); out.write(data); out.closeEntry();
        }
        File destination = new File(right, "destination"); assertTrue(destination.mkdir());
        try (var screen = ActivityScenario.launch(MainActivity.class)) {
            item(By.text("note.txt")).longClick(); addFromMenu(); item(By.text("文件篮 · 1 项"));
            item(By.text("pack.zip")).click();
            // Both locations contain note.txt. Wait for the previous listing to be replaced.
            assertTrue(device.wait(Until.gone(By.text("pack.zip")), 8000));
            item(By.text("note.txt")).longClick(); addFromMenu(); item(By.text("文件篮 · 2 项"));
            screen.recreate(); item(By.text("文件篮 · 2 项")); item(By.text("destination")).click();
            item(By.text("粘贴到右窗")).click(); item(By.text("本批次有同名项目"));
            item(By.desc("同名处理 预览差异")).click(); item(By.textContains("文本差异 1 行"));
            item(By.text("返回处理")).click(); item(By.desc("同名处理 另存")).click(); item(By.text("确定")).click();
            item(By.text("note (1).txt"));
            assertEquals("普通来源", new String(Files.readAllBytes(new File(destination, "note.txt").toPath()), StandardCharsets.UTF_8));
            assertArrayEquals(data, Files.readAllBytes(new File(destination, "note (1).txt").toPath()));
            item(By.text("文件篮 · 2 项")).click(); item(By.text("清空")).click(); item(By.text("清空")).click();
            assertTrue(device.wait(Until.gone(By.textContains("文件篮 · ")), 4000));
            assertTrue(zip.isFile());
        }
    }
    @Test public void staleSourceIsReportedAndDuplicateReferenceIsDeduplicated() throws Exception {
        File f = text(left, "gone.txt", "a");
        var b = new FileBasket(context); var parent = FileStore.local(left); var file = FileStore.local(f);
        assertEquals(1, b.add(parent, List.of(file))); assertEquals(0, b.add(parent, List.of(file)));
        assertTrue(f.delete());
        try { FileBasket.resolve(store, new FileBasket(context).items()); fail("stale source"); }
        catch (IOException e) { assertTrue(e.getMessage().contains(f.getPath())); }
    }
    @Test public void bookmarksFollowTheLastPulledPaneInBothDirections() throws Exception {
        text(left, "left-before.txt", "l");
        text(right, "right-before.txt", "r");
        DirectoryPlaces places = new DirectoryPlaces(context);
        places.clear(true);
        for (String name : List.of("to-right", "to-left")) {
            File destination = new File(root, name);
            assertTrue(destination.mkdir());
            text(destination, name + ".txt", name);
            places.bookmark(DirectoryPlaces.Entry.from(FileStore.local(destination)));
        }
        SharedPreferences settings = FileManagerSettings.prefs(context);
        boolean selectByPosition = settings.getBoolean("gesture-side", false);
        if (selectByPosition) settings.edit().putBoolean("gesture-side", false).commit();
        try (var screen = ActivityScenario.launch(MainActivity.class)) {
            item(By.desc("双栈 Lab · " + left.getPath()));
            item(By.text("right-before.txt"));
            pullThenOpenBookmark("右窗口文件列表", "to-right");
            item(By.desc("左窗口文件列表").hasDescendant(By.text("left-before.txt")));
            pullThenOpenBookmark("左窗口文件列表", "to-left");
            item(By.desc("右窗口文件列表").hasDescendant(By.text("to-right.txt")));
        } finally {
            if (selectByPosition) settings.edit().putBoolean("gesture-side", true).commit();
        }
    }

    private void pullThenOpenBookmark(String pane, String name) {
        Rect list = item(By.desc(pane)).getVisibleBounds();
        int y = list.top + Ui.dp(context, 105);
        assertTrue(device.swipe(list.centerX(), y, list.centerX(), y + Ui.dp(context, 185), 30));
        openSheet();
        item(By.desc("目录快捷项 " + name)).click();
        item(By.desc(pane).hasDescendant(By.text(name + ".txt")));
        item(By.desc("双栈 Lab · " + new File(root, name).getPath()));
    }

    @Test public void groupSavedThroughSheetRestoresBothPanesFiltersAndFocusedSide() throws Exception {
        File target = new File(right, "project"); assertTrue(target.mkdir()); text(target, "right.txt", "r");
        text(left, "keep.txt", "y"); text(left, "hide.bin", "n");
        var prefs = context.getSharedPreferences("MainActivity", 0);
        prefs.edit().putString("filter-left", "^keep").putBoolean("regex-left", true).putInt("sort-left", 2).commit();
        try (var screen = ActivityScenario.launch(MainActivity.class)) {
            item(By.text("keep.txt")); item(By.text("project")).click(); item(By.text("right.txt"));
            openGroups(); item(By.text("保存当前双窗")).click(); item(By.clazz(android.widget.EditText.class)).setText("常用工作区");
            item(By.text("保存")).click(); item(By.text("常用工作区")); item(By.text("关闭")).click();
            item(By.desc("上一级")).click(); item(By.text("project"));
            openGroups(); item(By.text("常用工作区")).click(); item(By.text("right.txt")); item(By.text("keep.txt"));
            assertFalse(device.hasObject(By.text("hide.bin")));
            assertEquals(2, prefs.getInt("sort-left", 0)); assertTrue(prefs.getBoolean("regex-left", false));
            item(By.descContains("双栈 Lab · " + target.getPath()));
            var saved = SettingsBackup.read(new ByteArrayInputStream(SettingsBackup.export(context))).paneGroups();
            assertEquals(1, saved.size()); assertTrue(saved.get(0).activeRight()); assertEquals("^keep", saved.get(0).left().filter());
        }
    }
    private void openSheet() {
        Rect bar = item(By.desc("底部操作栏")).getVisibleBounds();
        assertTrue(device.swipe(bar.centerX(), bar.centerY(), bar.centerX(), bar.top - Ui.dp(context, 110), 20));
    }
    private void openGroups() {
        openSheet();
        item(By.desc("双窗书签组")).click();
    }
    @Test public void unavailablePartnerLeavesBothPanesAndSavedGroupsIntact() throws Exception {
        File another = new File(root, "another"); assertTrue(another.mkdir());
        text(left, "left-stays.txt", "l"); text(right, "right-stays.txt", "r");
        var groups = new PaneBookmarks(context);
        var group = new PaneBookmarks.Group("离线设备", new PaneBookmarks.Side(another.getPath(), "", false, 0),
                new PaneBookmarks.Side(new File(root, "unmounted").getPath(), "", false, 0), false);
        groups.save(List.of(group));
        var backup = SettingsBackup.read(new ByteArrayInputStream(SettingsBackup.export(context)));
        groups.save(List.of()); SettingsBackup.apply(context, backup, false);
        assertEquals(List.of(group), groups.groups());
        try (var screen = ActivityScenario.launch(MainActivity.class)) {
            item(By.text("left-stays.txt")); openGroups(); item(By.text("离线设备")).click();
            item(By.textContains("无法打开双窗书签组")); item(By.text("确定")).click();
            item(By.text("left-stays.txt")); item(By.text("right-stays.txt"));
        }
    }
    @Test public void textLimitImageAndApkPreviewsAreReadOnly() throws Exception {
        String prefix = "a".repeat(32768);
        File a = text(left, "a.txt", prefix + "x"), b = text(right, "a.txt", prefix + "y");
        var signal = new CancellationSignal();
        var textResult = ConflictPreview.read(store, FileStore.local(a), FileStore.local(b), signal);
        assertTrue(textResult.summary().contains("最多 32 KiB")); assertTrue(textResult.summary().contains("文本行内容一致"));
        File image = new File(left, "image.png");
        Bitmap bitmap = Bitmap.createBitmap(50, 30, Bitmap.Config.ARGB_8888);
        try (OutputStream out = new FileOutputStream(image)) { bitmap.compress(Bitmap.CompressFormat.PNG, 100, out); }
        bitmap.recycle();
        var imageResult = ConflictPreview.read(store, FileStore.local(image), FileStore.local(image), signal);
        assertEquals(50, imageResult.first().image().getWidth()); assertEquals(30, imageResult.second().image().getHeight());
        var apk = FileStore.local(new File(context.getApplicationInfo().sourceDir));
        var apkResult = ConflictPreview.read(store, apk, apk, signal);
        assertEquals("当前签名证书一致", apkResult.summary()); assertTrue(apkResult.first().description().contains("版本 "));
        assertTrue(apkResult.first().signers().iterator().next().matches("[a-f0-9]{64}"));
    }
}
