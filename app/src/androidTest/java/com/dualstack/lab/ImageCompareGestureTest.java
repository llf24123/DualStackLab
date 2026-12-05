package com.dualstack.lab;

import android.content.Intent;
import android.graphics.*;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.*;
import java.io.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import static org.junit.Assert.*;

public class ImageCompareGestureTest {
    @Test public void pinchThenDragKeepsLetterboxedImageCentered()throws Exception{
        var inst=InstrumentationRegistry.getInstrumentation();
        var context=inst.getTargetContext();
        File file=File.createTempFile("wide-image-",".png",context.getCacheDir());
        Bitmap source=Bitmap.createBitmap(800,60,Bitmap.Config.ARGB_8888);source.eraseColor(Color.RED);
        try(var out=new FileOutputStream(file)){source.compress(Bitmap.CompressFormat.PNG,100,out);}finally{source.recycle();}
        var intent=new Intent(context,ImageCompareActivity.class).putExtra("left",file.getPath()).putExtra("right",file.getPath());
        try(var scenario=ActivityScenario.<ImageCompareActivity>launch(intent)){
            var device=UiDevice.getInstance(inst);
            var canvas=device.wait(Until.findObject(By.descStartsWith("双指同步缩放")),5000);
            assertNotNull(canvas);
            var bounds=canvas.getVisibleBounds();
            Rect initial=redBand(scenario);
            canvas.pinchOpen(.68f,900);
            Rect zoomed=redBand(scenario);
            assertTrue("双指手势没有放大图片",zoomed.height()>initial.height()*1.15f);
            int x=bounds.left+bounds.width()/4;
            device.swipe(x,bounds.centerY(),x,bounds.centerY()-bounds.height()/5,20);
            Rect dragged=redBand(scenario);
            assertEquals(zoomed.centerY(),dragged.centerY(),2);
            device.findObject(By.text("复位")).click();
            assertEquals(initial,redBand(scenario));
        }finally{file.delete();}
    }
    private Rect redBand(ActivityScenario<ImageCompareActivity> scene)throws Exception{
        AtomicReference<Rect> result=new AtomicReference<>();
        long end=SystemClock.uptimeMillis()+4000;
        do{
            scene.onActivity(activity->{
                View view=find(activity.getWindow().getDecorView());
                if(view==null||view.getHeight()==0)return;
                Bitmap strip=Bitmap.createBitmap(1,view.getHeight(),Bitmap.Config.ARGB_8888);
                try{
                    Canvas canvas=new Canvas(strip);canvas.translate(-view.getWidth()/4f,0);view.draw(canvas);
                    int top=-1,bottom=-1;
                    for(int y=0;y<strip.getHeight();y++)if(Color.red(strip.getPixel(0,y))>180){
                        if(top==-1)top=y;bottom=y+1;
                    }
                    if(top>=0)result.set(new Rect(0,top,1,bottom));
                }finally{strip.recycle();}
            });
            if(result.get()!=null)return result.get();
            Thread.sleep(40);
        }while(SystemClock.uptimeMillis()<end);
        throw new AssertionError("图片未绘制");
    }
    private View find(View root){
        if(String.valueOf(root.getContentDescription()).startsWith("双指同步缩放"))return root;
        if(root instanceof ViewGroup group)for(int i=0;i<group.getChildCount();i++){
            View match=find(group.getChildAt(i));if(match!=null)return match;
        }
        return null;
    }
}
