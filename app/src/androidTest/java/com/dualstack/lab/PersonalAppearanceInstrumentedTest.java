package com.dualstack.lab;

import android.content.*;
import android.graphics.*;
import android.net.Uri;
import android.provider.MediaStore;
import android.widget.*;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.*;
import java.io.*;
import java.util.Map;
import org.junit.*;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class PersonalAppearanceInstrumentedTest {
    final Context c=InstrumentationRegistry.getInstrumentation().getTargetContext();
    final UiDevice device=UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
    final SharedPreferences prefs=PersonalWallpaper.prefs(c);
    Map<String,?> before;
    String installed;
    @Before public void prepare(){
        before=prefs.getAll();
        prefs.edit().putString("mode","light").remove(PersonalWallpaper.IMAGE).remove(PersonalWallpaper.INK)
                .remove(PersonalWallpaper.ENABLED).remove(PersonalWallpaper.HAZE).commit();
    }
    @After public void restore(){
        var e=prefs.edit().clear();
        for(var v:before.entrySet()){
            Object o=v.getValue();String key=v.getKey();
            if(o instanceof String x)e.putString(key,x);else if(o instanceof Boolean x)e.putBoolean(key,x);
            else if(o instanceof Integer x)e.putInt(key,x);else if(o instanceof Long x)e.putLong(key,x);
            else if(o instanceof Float x)e.putFloat(key,x);
        }
        e.commit();
        if(installed!=null)new File(c.getNoBackupFilesDir(),installed).delete();
        Ui.configure(c);
    }
    UiObject2 find(BySelector q){UiObject2 v=device.wait(Until.findObject(q),6000);assertNotNull(q.toString(),v);return v;}
    @Test public void pickedImageSurvivesDeletionAndDarkModeAndCanBeDisabled() throws Exception {
        ContentValues v=new ContentValues();v.put(MediaStore.Images.Media.DISPLAY_NAME,"theme-test.png");v.put(MediaStore.Images.Media.MIME_TYPE,"image/png");
        Uri uri=c.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,v);
        Bitmap photo=Bitmap.createBitmap(240,160,Bitmap.Config.ARGB_8888);
        Canvas canvas=new Canvas(photo);canvas.drawColor(Color.BLACK);Paint paint=new Paint();paint.setColor(Color.WHITE);
        canvas.drawRect(120,0,240,160,paint);
        assertSame(photo,PersonalWallpaper.blur(photo,0));
        Bitmap softened=PersonalWallpaper.blur(photo,100);
        assertTrue(Color.red(softened.getPixel(120,80))<250 && Color.red(softened.getPixel(119,80))>0);
        try{
            try(OutputStream out=c.getContentResolver().openOutputStream(uri)){assertTrue(photo.compress(Bitmap.CompressFormat.PNG,100,out));}
            try(var settings=ActivityScenario.launch(SettingsActivity.class)){
                settings.onActivity(a->a.onActivityResult(PersonalAppearanceDialog.PICK,-1,new Intent().setData(uri)));
                for(int i=0;i<100 && PersonalWallpaper.saved(c).isEmpty();i++)Thread.sleep(60);
                installed=PersonalWallpaper.saved(c);assertFalse(installed.isEmpty());
                c.getContentResolver().delete(uri,null,null);
                settings.onActivity(a->{a.applyAppearance();assertTrue(Ui.wallpaper());PersonalAppearanceDialog.show(a,PersonalAppearanceDialog.HAZE);});
                find(By.desc(PersonalAppearanceDialog.HAZE));find(By.text("应用")).click();
                settings.onActivity(a->PersonalAppearanceDialog.show(a,PersonalAppearanceDialog.BACKGROUND));
                find(By.text("不使用背景图片")).click();
                assertTrue(device.wait(Until.gone(By.text("不使用背景图片")),4000));
                assertFalse(prefs.getBoolean(PersonalWallpaper.ENABLED,true));
                settings.onActivity(a->PersonalAppearanceDialog.show(a,PersonalAppearanceDialog.BACKGROUND));
                find(By.text("使用上次选择的图片")).click();
                assertTrue(device.wait(Until.gone(By.text("使用上次选择的图片")),4000));
                assertEquals(installed,PersonalWallpaper.style(c,false).image());
                settings.recreate();
                settings.onActivity(a->{assertTrue(Ui.wallpaper());prefs.edit().putString("mode","dark").commit();a.applyAppearance();assertFalse(Ui.wallpaper());
                    prefs.edit().putString("mode","light").commit();a.applyAppearance();assertTrue(Ui.wallpaper());});
            }
        }finally{c.getContentResolver().delete(uri,null,null);}
    }
    @Test public void barsFollowOnlyTheirOwnSwitchAndOnlyInLightMode() throws Exception {
        String[] keys={PersonalWallpaper.TOP, PersonalWallpaper.DOCK, PersonalWallpaper.BOOKMARK};
        SharedPreferences settings=FileManagerSettings.prefs(c);
        Map<String,?> initial=settings.getAll();
        File image=File.createTempFile("wall-",".png",c.getNoBackupFilesDir());
        installed=image.getName();
        Bitmap solid=Bitmap.createBitmap(32,32,Bitmap.Config.ARGB_8888);solid.eraseColor(Color.RED);
        try(FileOutputStream stream=new FileOutputStream(image)){assertTrue(solid.compress(Bitmap.CompressFormat.PNG,100,stream));}
        prefs.edit().putString("material","frost").putString(PersonalWallpaper.IMAGE,installed)
                .putBoolean(PersonalWallpaper.ENABLED,true).commit();
        try(var screen=ActivityScenario.launch(MainActivity.class)){
            for(int mask:new int[]{7,6,5,3,0}){
                boolean top=(mask&1)!=0,dock=(mask&2)!=0,bookmark=(mask&4)!=0;
                settings.edit().putBoolean(keys[0],top).putBoolean(keys[1],dock).putBoolean(keys[2],bookmark).commit();
                screen.onActivity(a->a.applyAppearance());
                PersonalWallpaper.WORKER.submit(()->{}).get();
                screen.onActivity(a->{
                    android.view.View header=(android.view.View)Iteration38InstrumentedTest.field(a,"headerHost");
                    android.view.View actions=(android.view.View)Iteration38InstrumentedTest.field(a,"actions");
                    assertEquals(top,isRedWallpaper(header));assertEquals(dock,isRedWallpaper(actions));
                    DirectorySheet sheet=new DirectorySheet(a,new DirectoryPlaces(a),FileStore.local(c.getCacheDir()), entry->{},()->{});
                    LinearLayout body=(LinearLayout)Iteration38InstrumentedTest.field(sheet,"body");
                    android.graphics.drawable.Drawable footer=body.getChildAt(body.getChildCount()-1).getBackground();
                    assertEquals(bookmark,footer instanceof android.graphics.drawable.ColorDrawable fill && fill.getColor()==Color.TRANSPARENT);
                });
            }
            settings.edit().putBoolean(keys[0],true).putBoolean(keys[1],true).putBoolean(keys[2],true).commit();
            prefs.edit().putString("mode","dark").commit();
            screen.onActivity(a->{a.applyAppearance();assertFalse(Ui.personal.top());assertFalse(Ui.personal.dock());assertFalse(Ui.personal.bookmark());});
        }finally{
            var restore=settings.edit();
            for(String key:keys){if(initial.containsKey(key))restore.putBoolean(key,(boolean)initial.get(key));else restore.remove(key);}
            restore.commit();
        }
    }
    private static boolean isRedWallpaper(android.view.View v) {
        Bitmap sample=Bitmap.createBitmap(v.getWidth(),v.getHeight(),Bitmap.Config.ARGB_8888);
        v.getBackground().draw(new Canvas(sample));
        int color=sample.getPixel(sample.getWidth()/2,sample.getHeight()/2);sample.recycle();
        return Color.alpha(color)>200 && Color.red(color)>Color.green(color)+65;
    }
    @Test public void paletteOnlyChangesInterfaceText(){
        int custom=0xff6243ae;
        try(var settings=ActivityScenario.launch(SettingsActivity.class)){
            settings.onActivity(a->PersonalAppearanceDialog.show(a,PersonalAppearanceDialog.INK));
            find(By.desc("十六进制颜色")).setText("#6243AE");
            settings.onActivity(a->{
                var fragment=(PersonalAppearanceDialog)a.getFragmentManager().findFragmentByTag("custom-appearance");
                var dialog=(android.app.AlertDialog)fragment.getDialog();
                assertTrue(dialog.getButton(-1).isEnabled());dialog.getButton(-1).performClick();
            });
            assertTrue(device.wait(Until.gone(By.desc("十六进制颜色")),4000));
            assertEquals(custom,prefs.getInt(PersonalWallpaper.INK,0));
        }
        try(var browser=ActivityScenario.launch(MainActivity.class)){
            find(By.desc("左窗口文件列表"));
            browser.onActivity(a->{
                TextView title=(TextView)Iteration38InstrumentedTest.field(a,"title");assertEquals(custom,title.getCurrentTextColor());
                Object pane=Iteration38InstrumentedTest.field(a,"left");
                ListView list=(ListView)Iteration38InstrumentedTest.field(pane,"list");
                Object row=list.getAdapter().getView(0,null,list).getTag();
                assertEquals(Ui.material.tones(false).text(),((TextView)Iteration38InstrumentedTest.field(row,"name")).getCurrentTextColor());
                assertEquals(Ui.material.tones(false).muted(),((TextView)Iteration38InstrumentedTest.field(row,"meta")).getCurrentTextColor());
                prefs.edit().putString("mode","dark").commit();a.applyAppearance();assertNotEquals(custom,title.getCurrentTextColor());
            });
        }
    }
}
