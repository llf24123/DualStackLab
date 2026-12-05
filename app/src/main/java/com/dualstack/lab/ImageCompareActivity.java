package com.dualstack.lab;

import android.graphics.*;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.concurrent.Future;

public class ImageCompareActivity extends LabActivity {
    private Layers layers;
    private SeekBar slider;
    private Future<?> job;
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout body=Ui.column(this);
        body.addView(Ui.toolbar(this,"图片对照",this::finish));
        layers=new Layers(); body.addView(layers,new LinearLayout.LayoutParams(-1,0,1));
        slider=new SeekBar(this); slider.setMax(100); slider.setProgress(state==null?50:state.getInt("split",50));
        slider.setContentDescription("图片分界线"); slider.setMinimumHeight(Ui.dp(this,48)); body.addView(slider);
        layers.split=slider.getProgress();
        if(state!=null){layers.zoom=state.getFloat("zoom",1);layers.cx=state.getFloat("x",.5f);layers.cy=state.getFloat("y",.5f);}
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onProgressChanged(SeekBar v,int value,boolean user){layers.split=value;layers.invalidate();}
            public void onStartTrackingTouch(SeekBar v){} public void onStopTrackingTouch(SeekBar v){}
        });
        LinearLayout row=Ui.row(this); body.addView(row);
        for (String label:new String[]{"只看左图","分屏","只看右图","复位"}) {
            Button button=new Button(this); button.setText(label); button.setMinWidth(0);button.setMinimumWidth(0);button.setMinHeight(Ui.dp(this,48));
            row.addView(button,new LinearLayout.LayoutParams(0,-2,1));button.setOnClickListener(v->{
                slider.setProgress(label.equals("只看左图")?100:label.equals("只看右图")?0:50);
                if(label.equals("复位")){layers.cx=layers.cy=.5f;layers.zoom=1;layers.invalidate();}
            });
        }
        Ui.install(this,body);FileStore store=new FileStore(this);
        job = Tasks.IO.submit(() -> {
            Bitmap[] images = new Bitmap[2];
            boolean posted = false;
            try {
                int edge = DecoderMemory.available() >= (384L << 20) ? 4096 : 2048;
                for (int i = 0; i < images.length; i++) {
                    Tasks.Progress.check();
                    FileStore.Node node = store.fromKey(getIntent().getStringExtra(i == 0 ? "left" : "right"));
                    File file = store.materialize(node);
                    try {
                        images[i] = PreviewActivity.decodeThumbnail(file, edge);
                        if (images[i] == null) throw new IOException("图片无法解码");
                    } finally { store.release(node, file); }
                }
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) { recycle(images); return; }
                    layers.images = images;
                    layers.invalidate();
                });
                posted = true;
            } catch (Exception | OutOfMemoryError error) {
                Exception failure = error instanceof Exception e ? e : new IOException("内存不足，无法对照这两张图片", error);
                runOnUiThread(() -> { if (!isDestroyed() && !isFinishing()) Tasks.showError(this, failure); });
            } finally { if (!posted) recycle(images); }
        });
    }
    private static void recycle(Bitmap[] images) {
        if (images == null) return;
        for (Bitmap image : images) if (image != null) image.recycle();
    }
    @Override public void onSaveInstanceState(Bundle state){super.onSaveInstanceState(state);state.putFloat("zoom",layers.zoom);state.putFloat("x",layers.cx);state.putFloat("y",layers.cy);state.putInt("split",layers.split);}
    @Override public void onDestroy() {
        if (job != null) job.cancel(true);
        recycle(layers.images);
        layers.images = null;
        super.onDestroy();
    }
    private final class Layers extends View {
        final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
        final RectF destination=new RectF();
        final ScaleGestureDetector scale;
        final GestureDetector pan;
        Bitmap[] images;
        int split=50,held=-1,reference;
        boolean draggingDivider,multitouch;
        float zoom=1,cx=.5f,cy=.5f,lastFocusX,lastFocusY;
        Layers(){super(ImageCompareActivity.this);setBackgroundColor(Color.BLACK);setContentDescription("双指同步缩放，滑动平移，长按对照另一张");
            scale=new ScaleGestureDetector(getContext(),new ScaleGestureDetector.SimpleOnScaleGestureListener(){
                public boolean onScaleBegin(ScaleGestureDetector g){
                    lastFocusX=g.getFocusX();lastFocusY=g.getFocusY();
                    reference=sideAt(lastFocusX);
                    return images!=null;
                }
                public boolean onScale(ScaleGestureDetector g){
                    Bitmap image=images[reference];
                    float fit=fit(image),old=zoom;
                    float next=Math.max(1,Math.min(8,old*g.getScaleFactor()));
                    cx=anchor(cx,getWidth(),image.getWidth()*fit,old,next,lastFocusX,g.getFocusX());
                    cy=anchor(cy,getHeight(),image.getHeight()*fit,old,next,lastFocusY,g.getFocusY());
                    lastFocusX=g.getFocusX();lastFocusY=g.getFocusY();zoom=next;
                    invalidate();return true;
                }});
            scale.setQuickScaleEnabled(false);
            pan=new GestureDetector(getContext(),new GestureDetector.SimpleOnGestureListener(){
                public boolean onDown(MotionEvent e){return true;}
                public boolean onScroll(MotionEvent a,MotionEvent b,float dx,float dy){
                    if(!multitouch&&images!=null&&b.getPointerCount()==1){
                        Bitmap image=images[reference];float factor=fit(image)*zoom;
                        float width=image.getWidth()*factor,height=image.getHeight()*factor;
                        cx=bounded(bounded(cx,getWidth(),width)+dx/width,getWidth(),width);
                        cy=bounded(bounded(cy,getHeight(),height)+dy/height,getHeight(),height);
                        invalidate();
                    }
                    return true;
                }
                public void onLongPress(MotionEvent e){if(!multitouch){held=1-sideAt(e.getX());invalidate();}}
            });
        }
        private int sideAt(float x){return split==100||split>0&&x<getWidth()*split/100f?0:1;}
        private float fit(Bitmap image){return Math.min((float)getWidth()/image.getWidth(),(float)getHeight()/image.getHeight());}
        @Override public boolean onTouchEvent(MotionEvent e){
            int action=e.getActionMasked();
            if(action==MotionEvent.ACTION_DOWN){
                reference=sideAt(e.getX());multitouch=false;
                draggingDivider=split>0&&split<100&&Math.abs(e.getX()-getWidth()*split/100f)<=Ui.dp(getContext(),24);
            }
            if(action==MotionEvent.ACTION_POINTER_DOWN){multitouch=true;draggingDivider=false;held=-1;invalidate();}
            scale.onTouchEvent(e);
            if(draggingDivider){
                if(action==MotionEvent.ACTION_MOVE)slider.setProgress(Math.round(100*e.getX()/Math.max(1,getWidth())));
                if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL){draggingDivider=false;if(action==MotionEvent.ACTION_UP)performClick();}
                return true;
            }
            pan.onTouchEvent(e);
            if(e.getActionMasked()==MotionEvent.ACTION_UP||e.getActionMasked()==MotionEvent.ACTION_CANCEL){held=-1;invalidate();if(e.getActionMasked()==MotionEvent.ACTION_UP)performClick();}
            return true;
        }
        @Override public boolean performClick(){super.performClick();return true;}
        @Override protected void onDraw(Canvas c){
            if(images==null)return;
            float w=getWidth(),h=getHeight(),edge=w*split/100;
            for(int i=0;i<2;i++){if(held>=0&&i!=held)continue;
                Bitmap b=images[i];float fit=Math.min(w/b.getWidth(),h/b.getHeight())*zoom;
                float dw=b.getWidth()*fit,dh=b.getHeight()*fit;
                float x=w*.5f-dw*bounded(cx,w,dw),y=h*.5f-dh*bounded(cy,h,dh);
                c.save();if(held<0)c.clipRect(i==0?0:edge,0,i==0?edge:w,h);
                destination.set(x,y,x+dw,y+dh);c.drawBitmap(b,null,destination,paint);c.restore();
            }
            if(held<0&&split>0&&split<100){paint.setColor(Color.WHITE);c.drawRect(edge-1,0,edge+1,h,paint);}
        }
    }
    private static float bounded(float center,float viewport,float image){
        if(image<=viewport)return .5f;
        float edge=viewport/(2*image);
        return Math.max(edge,Math.min(1-edge,center));
    }
    static float anchor(float center,float viewport,float fitted,float oldZoom,float newZoom,float from,float to){
        float oldSize=fitted*oldZoom,newSize=fitted*newZoom;
        float pixel=bounded(center,viewport,oldSize)+(from-viewport*.5f)/oldSize;
        return bounded(pixel-(to-viewport*.5f)/newSize,viewport,newSize);
    }
}
