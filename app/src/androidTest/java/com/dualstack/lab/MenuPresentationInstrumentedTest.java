package com.dualstack.lab;

import android.app.Dialog;
import android.content.Context;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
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
    void checkTargets(View root){if(root.isClickable()&&root.isEnabled()&&root.getVisibility()==View.VISIBLE){assertTrue(root.getContentDescription()+" width",root.getWidth()>=Ui.dp(context,48));assertTrue(root.getContentDescription()+" height",root.getHeight()>=Ui.dp(context,48));}if(root instanceof ViewGroup group)for(int i=0;i<group.getChildCount();i++)checkTargets(group.getChildAt(i));}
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
    @Test public void drawerAndMorePreserveNavigation(){
        for(String mode:List.of("light","dark")){theme(mode);try(var screen=ActivityScenario.launch(MainActivity.class)){
            object(By.desc("位置与工具")).click();object(By.text("内部存储"));screenshot("drawer-"+mode);
            device.pressBack();assertTrue(device.wait(Until.gone(By.text("内部存储")),5000));
            object(By.desc("更多操作")).click();object(By.desc("搜索"));screenshot("more-"+mode);
            object(By.desc("搜索")).click();assertTrue(device.wait(Until.hasObject(By.textContains("搜索")),5000));
        }}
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
                    LinearLayout standard=drawerRow(root,"设备信息");
                    for(String title:List.of("内部存储","公共数据目录")){
                        LinearLayout row=drawerRow(root,title);
                        assertEquals(LinearLayout.HORIZONTAL,row.getOrientation());
                        assertEquals(standard.getMinimumHeight(),row.getMinimumHeight());
                        assertEquals(standard.getPaddingTop(),row.getPaddingTop());
                        assertEquals(standard.getChildCount(),row.getChildCount());
                        ImageView icon=(ImageView)row.getChildAt(0);
                        ImageView standardIcon=(ImageView)standard.getChildAt(0);
                        assertEquals(standardIcon.getPaddingLeft(),icon.getPaddingLeft());
                        assertEquals(standardIcon.getImageTintList(),icon.getImageTintList());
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
    @Test public void chosenDestinationUsesConflictPanel()throws Exception{
        theme("light");File destination=new File(work,"目标");assertTrue(destination.mkdir());Files.write(new File(destination,"菜单测试.txt").toPath(),"existing".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        try(var screen=ActivityScenario.launch(MainActivity.class)){
            object(By.text("菜单测试.txt")).longClick();UiObject2 list=object(By.desc("文件操作列表"));
            for(int n=0;n<4&&!device.hasObject(By.text("复制到指定目录…"));n++)list.scroll(Direction.DOWN,.7f);
            object(By.text("复制到指定目录…")).click();object(By.clazz("android.widget.EditText")).setText(destination.getPath());object(By.text("复制")).click();
            object(By.textContains("保留两个"));assertEquals("existing",new String(Files.readAllBytes(new File(destination,"菜单测试.txt").toPath()),java.nio.charset.StandardCharsets.UTF_8));device.pressBack();
        }
    }
}
