package com.dualstack.lab;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.*;
import org.junit.*;
import org.junit.runner.RunWith;
import java.io.File;
import java.nio.file.Files;
import java.util.*;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class MenuPresentationInstrumentedTest {
    Context context; UiDevice device; File work; Map<String, Map<String, ?>> prefs = new HashMap<>();
    @Before public void setup() throws Exception {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext(); device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        for(String name:List.of("appearance","MainActivity","file-manager")) prefs.put(name,new HashMap<>(context.getSharedPreferences(name,0).getAll()));
        work=Files.createTempDirectory(context.getCacheDir().toPath(),"menus45-").toFile(); Files.write(new File(work,"菜单测试.txt").toPath(),"keep original".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        context.getSharedPreferences("MainActivity",0).edit().clear().putString("left",work.getPath()).putString("right",work.getPath()).commit();
        context.getSharedPreferences("file-manager",0).edit().putBoolean("root",false).putBoolean("animations",true).commit();
    }
    @After public void cleanup() throws Exception {
        for(var group:prefs.entrySet()){var edit=context.getSharedPreferences(group.getKey(),0).edit().clear();for(var entry:group.getValue().entrySet()){
            Object value=entry.getValue();String key=entry.getKey();if(value instanceof String v)edit.putString(key,v);else if(value instanceof Boolean v)edit.putBoolean(key,v);else if(value instanceof Integer v)edit.putInt(key,v);else if(value instanceof Long v)edit.putLong(key,v);else if(value instanceof Float v)edit.putFloat(key,v);
        }edit.commit();}
        try(var paths=Files.walk(work.toPath())){for(var path:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(path);}
    }
    UiObject2 object(BySelector selector){UiObject2 value=device.wait(Until.findObject(selector),6000);assertNotNull(selector.toString(),value);return value;}
    UiObject2 setting(String title) {
        BySelector row = By.descStartsWith(title + "，");
        UiObject2 scroll = object(By.desc("设置内容"));
        UiObject2 value = scroll.findObject(row);
        for (int step=0; value==null && step<10; step++) {
            boolean more = scroll.scroll(Direction.DOWN, .6f);
            device.waitForIdle();
            value = scroll.findObject(row);
            if (!more) break;
        }
        assertNotNull(title, value); return value;
    }
    void screenshot(String name){device.waitForIdle();SystemClock.sleep(250);assertTrue(device.takeScreenshot(new File(context.getExternalFilesDir(null),"0645-"+name+".png")));}
    View find(View root,String description){if(description.contentEquals(root.getContentDescription()==null?"":root.getContentDescription()))return root;if(root instanceof ViewGroup group)for(int i=0;i<group.getChildCount();i++){View match=find(group.getChildAt(i),description);if(match!=null)return match;}return null;}
    void checkTargets(View root) {
        if (!root.isShown()) return;
        if (root.isClickable() && root.isEnabled()) {
            assertTrue(root.getContentDescription() + " width", root.getWidth() >= Ui.dp(context, 48));
            assertTrue(root.getContentDescription() + " height", root.getHeight() >= Ui.dp(context, 48));
        }
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) checkTargets(group.getChildAt(i));
        }
    }
    void theme(String mode){context.getSharedPreferences("appearance",0).edit().putString("mode",mode).commit();}
    @Test public void settingsLightDarkAndCategoryRemainNavigable(){
        for(String mode:List.of("light","dark")){theme(mode);try(var screen=ActivityScenario.launch(SettingsActivity.class)){
            object(By.desc("设置分类：外观与显示"));screenshot("settings-"+mode);
            screen.onActivity(a->find(a.getWindow().getDecorView(),"设置分类：外观与显示").performClick());
            setting("主题颜色");screenshot("appearance-"+mode);
            device.pressBack();object(By.desc("设置分类：外观与显示"));
        }}
    }
    @Test public void fileActionsHaveTouchTargetsAndCancellationClearsSelection(){
        for(String mode:List.of("light","dark")){theme(mode);try(var screen=ActivityScenario.launch(MainActivity.class)){
            object(By.text("菜单测试.txt")).longClick();object(By.desc("文件操作 复制"));screenshot("file-menu-"+mode);
            screen.onActivity(a->{Dialog menu=(Dialog)ManualAlignmentInstrumentedTest.field(a,"fileMenu");assertNotNull(menu);assertEquals(android.view.Gravity.CENTER,menu.getWindow().getAttributes().gravity);checkTargets(menu.getWindow().getDecorView());assertNotNull(find(menu.getWindow().getDecorView(),"关闭文件操作"));});
            object(By.desc("关闭文件操作")).click();screen.onActivity(a->{Object pane=ManualAlignmentInstrumentedTest.field(a,"active");assertTrue(((Set<?>)ManualAlignmentInstrumentedTest.field(pane,"selected")).isEmpty());});
        }}
    }
    @Test public void drawerAndMorePreserveNavigation() {
        FileManagerSettings.prefs(context).edit().putBoolean("sidebar-bookmarks", true).commit();
        for (ThemeMaterial material : List.of(ThemeMaterial.CLASSIC, ThemeMaterial.FROST)) {
            String mode = material == ThemeMaterial.FROST ? "dark" : "light";
            context.getSharedPreferences("appearance", 0).edit()
                    .putString("material", material.id).putString("mode", mode).commit();
            try (var screen = ActivityScenario.launch(MainActivity.class)) {
                object(By.desc("位置与工具")).click();
                UiObject2 drawer = object(By.desc("位置与工具列表"));
                assertFalse(drawer.isScrollable());
                assertNull(drawer.findObject(By.clazz(ScrollView.class)));
                assertFalse(device.hasObject(By.text("文本编辑器")));
                object(By.text("内部存储"));
                for (String tool : List.of("终端模拟器", "设备信息", "已安装应用", "网络存储", "书签")) {
                    object(By.text(tool));
                }
                screen.onActivity(activity -> {
                    Dialog panel = (Dialog) ManualAlignmentInstrumentedTest.field(activity, "drawer");
                    View content = panel.getWindow().findViewById(android.R.id.content);
                    View entries = find(content, "位置与工具列表");
                    checkTargets(content);
                    Rect listBounds = new Rect();
                    assertTrue(entries.getGlobalVisibleRect(listBounds));
                    int bottom = listBounds.top;
                    for (String name : List.of("根目录", "内部存储", "终端模拟器", "设备信息", "已安装应用", "网络存储", "书签", "设置")) {
                        View row = drawerRow(entries, name);
                        Rect bounds = new Rect();
                        assertTrue(name, row.getGlobalVisibleRect(bounds));
                        assertEquals(name, row.getHeight(), bounds.height());
                        assertTrue(name + " must start on a new row", bounds.top >= bottom);
                        assertEquals(name, drawerRow(entries, "设置").getWidth(), bounds.width());
                        bottom = bounds.bottom;
                    }
                    assertTrue("Leave a modest bottom inset on a roomy drawer", entries.getPaddingBottom() >= Ui.dp(context, 8));
                    assertEquals(listBounds.bottom - entries.getPaddingBottom(), bottom);
                    Rect bookmarks = new Rect(), settings = new Rect();
                    assertTrue(drawerRow(entries, "书签").getGlobalVisibleRect(bookmarks));
                    assertTrue(drawerRow(entries, "设置").getGlobalVisibleRect(settings));
                    assertTrue("Settings should have space above its card", settings.top - bookmarks.bottom >= Ui.dp(context, 12));
                });
                screenshot("drawer-" + mode);
                object(By.text("书签")).click();
                object(By.desc("最近与书签面板"));
                device.pressBack();
                assertTrue(device.wait(Until.gone(By.desc("最近与书签面板")), 5000));
                object(By.desc("位置与工具")).click();
                UiObject2 settings = device.findObject(By.desc("设置"));
                if (settings == null) settings = object(By.text("设置"));
                settings.click();
                object(By.desc("设置分类：外观与显示"));
                device.pressBack();
                object(By.desc("更多操作")).click();
                object(By.desc("搜索"));
                screen.onActivity(activity -> {
                    View menu = material == ThemeMaterial.FROST
                            ? ((Dialog) ManualAlignmentInstrumentedTest.field(activity, "frostMore")).getWindow().getDecorView()
                            : ((PopupWindow) ManualAlignmentInstrumentedTest.field(activity, "popupMenu")).getContentView();
                    for (String removed : List.of("设置", "退出", "最近与书签", "全选", "打开终端", "刷新")) {
                        assertNull(removed, find(menu, removed));
                    }
                    for (String command : List.of("隐藏文件", "反选当前列表", "添加书签", "交换窗口")) {
                        assertNotNull(command, find(menu, command));
                    }
                });
                screenshot("more-" + mode);
                object(By.desc("搜索")).click();
                assertTrue(device.wait(Until.hasObject(By.textContains("搜索")), 5000));
            }
        }
    }
    @Test public void shortDrawerPagesReachEveryCommandWithoutScrolling() {
        var prefs = FileManagerSettings.prefs(context);
        prefs.edit().putBoolean(FileManagerSettings.WORKSPACE_ENABLED, true).putBoolean("sidebar-bookmarks", true).commit();
        try (var screen = ActivityScenario.launch(MainActivity.class)) {
            object(By.desc("位置与工具")).click();
            object(By.text("根目录"));
            screen.onActivity(activity -> {
                Dialog drawer = (Dialog) ManualAlignmentInstrumentedTest.field(activity, "drawer");
                var window = drawer.getWindow();
                window.setLayout(window.getAttributes().width, Ui.dp(context, 320));
            });
            object(By.textStartsWith("下一页"));
            Set<String> missing = new LinkedHashSet<>(List.of("根目录", "内部存储", "终端模拟器",
                    "公共数据目录", "设备信息", "已安装应用", "网络存储", "书签", "设置"));
            for (int page = 0; page < 5; page++) {
                UiObject2 list = object(By.desc("位置与工具列表"));
                assertFalse(list.isScrollable());
                missing.removeIf(name -> list.findObject(By.text(name)) != null);
                UiObject2 next = device.findObject(By.textStartsWith("下一页"));
                if (next == null) break;
                next.click();
                device.waitForIdle();
            }
            assertTrue("Missing entries on fixed pages: " + missing, missing.isEmpty());
            object(By.textStartsWith("回到第一页")).click();
            object(By.text("根目录"));
        }
    }

    @Test public void internalAndPublicStorageUseTheStandardDrawerRows() throws Exception {
        var settings=FileManagerSettings.prefs(context);
        File workspace=new File(work,"drawer-workspace");
        settings.edit().putBoolean(FileManagerSettings.WORKSPACE_ENABLED,true).putString("workspace",workspace.getPath()).commit();
        for(ThemeMaterial material:List.of(ThemeMaterial.CLASSIC,ThemeMaterial.FROST)){
            context.getSharedPreferences("appearance",0).edit().putString("material",material.id).putString("mode","light").commit();
            try(var screen=ActivityScenario.launch(MainActivity.class)){
                object(By.desc("位置与工具")).click();
                object(By.text("内部存储"));
                for (var selector : List.of(By.desc("主题切换"), By.descStartsWith("当前主题，"))) {
                    var area = object(selector).getVisibleBounds();
                    assertTrue(area.width() >= Ui.dp(context, 48));
                    assertTrue(area.height() >= Ui.dp(context, 48));
                }
                screen.onActivity(a->{
                    Dialog drawer=(Dialog)ManualAlignmentInstrumentedTest.field(a,"drawer");
                    View root=drawer.getWindow().getDecorView();
                    LinearLayout standard = drawerRow(root, "设备信息");
                    ImageView standardIcon = (ImageView) standard.getChildAt(0);
                    for (String title : List.of("根目录", "内部存储", "公共数据目录")) {
                        LinearLayout row = drawerRow(root, title);
                        assertEquals(LinearLayout.HORIZONTAL, row.getOrientation());
                        assertTrue(row.getHeight() >= Ui.dp(context, 48));
                        ImageView icon = (ImageView) row.getChildAt(0);
                        assertEquals(standardIcon.getPaddingLeft(), icon.getPaddingLeft());
                        assertEquals(standardIcon.getImageTintList(), icon.getImageTintList());
                    }
                    LinearLayout rootRow = drawerRow(root, "根目录");
                    LinearLayout internal = drawerRow(root, "内部存储");
                    assertTrue(rootRow.getTop() < internal.getTop());
                    for (LinearLayout row : List.of(rootRow, internal)) {
                        LinearLayout labels = (LinearLayout) row.getChildAt(1);
                        LinearLayout capacity = (LinearLayout) labels.getChildAt(1);
                        assertTrue(capacity.getChildAt(0) instanceof ProgressBar);
                    }
                });
                assertFalse(workspace.exists());
                if(material==ThemeMaterial.FROST){
                    screenshot("drawer-storage-072");
                    var bitmap=android.graphics.BitmapFactory.decodeFile(new File(context.getExternalFilesDir(null),"0645-drawer-storage-072.png").getPath());
                    try{
                        // Sample the clear area between the status clock and system icons.
                        int background=bitmap.getPixel(bitmap.getWidth()/3,Ui.dp(context,12));
                        assertTrue("状态栏图标对比度不足",1.05/(android.graphics.Color.luminance(background)+.05)>=4.5);
                    }finally{bitmap.recycle();}
                }
                device.pressBack();
            }
        }
    }
    private LinearLayout drawerRow(View root,String title){
        TextView label=label(root,title);
        assertNotNull(title,label);
        return (LinearLayout)((View)label.getParent()).getParent();
    }
    private TextView label(View root,String title){
        if(root instanceof TextView text&&title.contentEquals(text.getText()))return text;
        if(root instanceof ViewGroup group)for(int i=0;i<group.getChildCount();i++){
            TextView match=label(group.getChildAt(i),title);if(match!=null)return match;
        }
        return null;
    }

    @Test public void publicWorkspaceToggleGatesCreationAndBothEntryPoints() throws Exception {
        File selected=new File(work,"custom-public-data").getCanonicalFile();
        var prefs=FileManagerSettings.prefs(context);
        prefs.edit().putBoolean(FileManagerSettings.WORKSPACE_ENABLED,true).commit();
        try(var screen=ActivityScenario.launch(SettingsActivity.class)){
            object(By.desc("设置分类：文件管理")).click();
            var toggle=By.descStartsWith("启用公共数据目录，");
            object(toggle);
            device.waitForIdle();SystemClock.sleep(250);
            object(toggle).click();
            screen.onActivity(a->assertFalse(FileManagerSettings.workspaceEnabled(a)));
            setting("公共数据目录").click();
            UiObject2 input=object(By.clazz("android.widget.EditText"));
            input.setText(selected.getPath());
            assertEquals(selected.getPath(),input.getText());
            device.waitForIdle();SystemClock.sleep(250);
            object(By.text("保存")).click();
            assertTrue(device.wait(Until.gone(By.text("保存")),8000));
            assertEquals(selected,FileManagerSettings.workspace(context));
            object(By.desc("公共数据目录，"+selected.getPath()));
            assertFalse(selected.exists());
        }
        assertThrows(java.io.IOException.class,()->FileManagerSettings.openWorkspace(context,null));
        assertThrows(java.io.IOException.class,()->FileManagerSettings.openWorkspace(context,"backups"));
        assertFalse(selected.exists());
        org.json.JSONObject saved=SettingsExtras.export(context).getJSONObject("file-manager");
        assertFalse(saved.getBoolean(FileManagerSettings.WORKSPACE_ENABLED));
        assertEquals(selected.getPath(),saved.getString("workspace"));
        try(var screen=ActivityScenario.launch(BackupActivity.class)){
            object(By.text("导出备份"));
            assertFalse(device.hasObject(By.text("备份到公共数据目录")));
        }
        try(var screen=ActivityScenario.launch(MainActivity.class)){
            object(By.desc("位置与工具")).click();
            object(By.text("内部存储"));
            screen.onActivity(a->{
                Dialog drawer=(Dialog)ManualAlignmentInstrumentedTest.field(a,"drawer");
                assertNull(label(drawer.getWindow().getDecorView(),"公共数据目录"));
            });
            assertFalse(selected.exists());
            device.pressBack();
        }
        prefs.edit().putBoolean(FileManagerSettings.WORKSPACE_ENABLED,true).commit();
        assertFalse(selected.exists());
        assertEquals(selected,FileManagerSettings.openWorkspace(context,null));
        File existing=new File(selected,"keep.txt");Files.write(existing.toPath(),new byte[]{42});
        prefs.edit().putBoolean(FileManagerSettings.WORKSPACE_ENABLED,false).commit();
        assertThrows(java.io.IOException.class,()->FileManagerSettings.openWorkspace(context,"backups"));
        assertArrayEquals(new byte[]{42},Files.readAllBytes(existing.toPath()));
    }
    @Test public void editingLegacyMenuOrderKeepsBasketAndDropsRetiredItem() {
        FileManagerSettings.prefs(context).edit().putString("menu-order", "[11,12,7,6,3,0]").commit();
        try (var screen = ActivityScenario.launch(MainActivity.class)) {
            object(By.text("菜单测试.txt"));
            screen.onActivity(FileMenuOrder::show);
            object(By.text("文件操作菜单排序"));
            assertFalse(device.hasObject(By.text("文件对比")));
            object(By.text("加入文件篮")).click();
            object(By.text("下移")).click();
            device.waitForIdle();
            String saved = FileManagerSettings.prefs(context).getString("menu-order", "");
            assertEquals("[7,12,6,3,0,1,2,4,5,8,9,10]", saved);
            object(By.text("关闭")).click();
            object(By.text("菜单测试.txt")).longClick();
            Rect properties = object(By.desc("文件操作 属性")).getVisibleBounds();
            Rect basket = object(By.desc("文件操作 加入文件篮")).getVisibleBounds();
            assertEquals(properties.top, basket.top);
            assertTrue(properties.left < basket.left);
            assertFalse(device.hasObject(By.desc("文件操作 文件对比")));
        }
    }
    @Test public void onlyOppositePaneCommandsRemainAndUseConflictPanel()throws Exception{
        theme("light");File destination=new File(work,"目标");assertTrue(destination.mkdir());Files.write(new File(destination,"菜单测试.txt").toPath(),"existing".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        context.getSharedPreferences("MainActivity", 0).edit().putString("right", destination.getPath()).commit();
        FileManagerSettings.prefs(context).edit().putString("menu-order", "[11,6,12,0,1]").commit();
        try(var screen=ActivityScenario.launch(MainActivity.class)){
            object(By.desc("左窗口文件列表").hasDescendant(By.text("菜单测试.txt"))).findObject(By.text("菜单测试.txt")).longClick();
            object(By.desc("文件操作列表"));
            screen.onActivity(a -> {
                Dialog menu = (Dialog) ManualAlignmentInstrumentedTest.field(a, "fileMenu");
                View root = menu.getWindow().getDecorView();
                assertNull(label(root, "复制到指定目录…"));
                assertNull(label(root, "移动到指定目录…"));
                assertNull(find(root, "文件操作 文件对比"));
                assertNull(find(root, "文件操作 解压"));
                View copy = find(root, "文件操作 复制");
                View basket = find(root, "文件操作 加入文件篮");
                assertSame(basket.getParent(), copy.getParent());
                assertTrue(basket.getLeft() < copy.getLeft());
                assertFalse(copy.isLongClickable());
                assertFalse(find(root, "文件操作 移动").isLongClickable());
            });
            object(By.desc("文件操作 复制")).click();
            object(By.textContains("保留两个"));assertEquals("existing",new String(Files.readAllBytes(new File(destination,"菜单测试.txt").toPath()),java.nio.charset.StandardCharsets.UTF_8));device.pressBack();
        }
    }
}
