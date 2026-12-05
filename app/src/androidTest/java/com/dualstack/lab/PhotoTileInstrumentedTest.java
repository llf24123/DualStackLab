package com.dualstack.lab;

import android.content.*;
import android.graphics.*;
import android.os.SystemClock;
import android.view.*;
import android.widget.*;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.*;
import java.nio.file.Files;
import java.util.zip.*;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class PhotoTileInstrumentedTest {
    @Test public void thumbnailUsesPhotoAndRestoresCheckAndRecycledIcons() throws Exception {
        Context c=InstrumentationRegistry.getInstrumentation().getTargetContext();
        File dir=Files.createTempDirectory(c.getCacheDir().toPath(),"photo-row").toFile();
        File jpg=new File(dir,"sample.jpg"),zip=new File(dir,"photos.zip");
        Bitmap red=Bitmap.createBitmap(320,160,Bitmap.Config.ARGB_8888);red.eraseColor(Color.RED);
        try(OutputStream out=new FileOutputStream(jpg)){assertTrue(red.compress(Bitmap.CompressFormat.JPEG,95,out));}
        red.eraseColor(Color.BLUE);
        try(ZipOutputStream out=new ZipOutputStream(new FileOutputStream(zip))){
            out.putNextEntry(new ZipEntry("blue.png"));assertTrue(red.compress(Bitmap.CompressFormat.PNG,100,out));out.closeEntry();
        }
        red.recycle();
        FileStore reader=new FileStore(c);FileStore.Node photo=FileStore.local(jpg),entry=FileStore.archiveNode(FileStore.local(zip),"blue.png",false,jpg.length(),1);
        ImageView[] icon={null};FileIconTheme.Binding[] binding={null};
        try(var screen=ActivityScenario.launch(SettingsActivity.class)){
            screen.onActivity(a->{
                FrameLayout frame=new FrameLayout(a);icon[0]=Ui.image(a,R.drawable.ic_image,0);frame.addView(icon[0],new FrameLayout.LayoutParams(72,72));a.setContentView(frame);
                binding[0]=new FileIconTheme.Binding(icon[0],Ui.background(Ui.SURFACE,5),5,5);
                binding[0].bindEntry(reader,photo,FileIconTheme.Kind.IMAGE,false);
            });
            awaitColor(screen,a -> icon[0],Color.RED);
            screen.onActivity(a->{
                binding[0].bindEntry(reader,photo,FileIconTheme.Kind.IMAGE,true);assertNull(icon[0].getForeground());
                binding[0].bindEntry(reader,entry,FileIconTheme.Kind.IMAGE,false);
                binding[0].bindEntry(reader,null,FileIconTheme.Kind.FOLDER,false);assertNull(icon[0].getForeground());
            });
            screen.onActivity(a->binding[0].bindEntry(reader,entry,FileIconTheme.Kind.IMAGE,false));
            awaitColor(screen,a -> icon[0],Color.BLUE);
            screen.onActivity(a->binding[0].bindEntry(reader,photo,FileIconTheme.Kind.IMAGE,false));
            awaitColor(screen,a -> icon[0],Color.RED);
        }finally{reader.delete(FileStore.local(dir));}
    }
    @Test public void openedDirectoryDisplaysPhotoInTheActualBrowserRow() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File dir = Files.createTempDirectory(context.getCacheDir().toPath(), "browser-photo-").toFile();
        File photo = new File(dir, "visible-preview.png");
        SharedPreferences panes = context.getSharedPreferences("MainActivity", 0);
        String left = panes.getString("left", null), right = panes.getString("right", null);
        Bitmap source = Bitmap.createBitmap(80, 120, Bitmap.Config.ARGB_8888);
        source.eraseColor(Color.MAGENTA);
        try {
            try (OutputStream out = new FileOutputStream(photo)) {
                assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, out));
            }
            Intent open = new Intent(context, MainActivity.class).putExtra("searchResult", photo.getPath());
            try (ActivityScenario<MainActivity> screen = ActivityScenario.launch(open)) {
                awaitColor(screen, activity -> {
                    var views = new java.util.ArrayList<View>();
                    activity.getWindow().getDecorView().findViewsWithText(views, photo.getName(),
                            View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
                    for (View view : views) if (view instanceof ImageView image) return image;
                    return null;
                }, Color.MAGENTA);
            }
        } finally {
            panes.edit().putString("left", left).putString("right", right).commit();
            source.recycle();
            new FileStore(context).delete(FileStore.local(dir));
        }
    }
    private static <A extends android.app.Activity> void awaitColor(ActivityScenario<A> screen,
            java.util.function.Function<A,ImageView> findImage,int expected){
        long until=SystemClock.uptimeMillis()+5000;boolean[] match={false};
        while(SystemClock.uptimeMillis()<until && !match[0]){
            screen.onActivity(a->{
                ImageView view = findImage.apply(a);
                if(view==null || view.getWidth()<=0 || view.getForeground()==null)return;
                Bitmap frame=Bitmap.createBitmap(view.getWidth(),view.getHeight(),Bitmap.Config.ARGB_8888);
                view.draw(new Canvas(frame));
                int actual = frame.getPixel(frame.getWidth()/2,frame.getHeight()/2);
                match[0] = Math.abs(Color.red(actual) - Color.red(expected)) <= 2
                        && Math.abs(Color.green(actual) - Color.green(expected)) <= 2
                        && Math.abs(Color.blue(actual) - Color.blue(expected)) <= 2;
                frame.recycle();
            });
            if(!match[0])SystemClock.sleep(30);
        }
        assertTrue("缩略图应显示当前照片的原始颜色",match[0]);
    }
    @Test public void rootOutputUsesPathComponents() throws Exception {
        File root=new File("/");
        assertEquals(new File("/folder/photo.jpg"),ArchiveOps.safeTarget(root,"folder/photo.jpg"));
        try { ArchiveOps.safeTarget(root,"../photo.jpg");fail(); }catch(IOException expected){}
        try { ArchiveOps.safeTarget(root,".");fail(); }catch(IOException expected){}
        FileStore store=new FileStore(InstrumentationRegistry.getInstrumentation().getTargetContext());
        try{ ArchiveFormats.pack(store,java.util.List.of(FileStore.local(root)),new File("/not-written.7z"),"7z");fail(); }
        catch(IOException expected){assertTrue(expected.getMessage().contains("所选文件夹内部"));}
    }
}
