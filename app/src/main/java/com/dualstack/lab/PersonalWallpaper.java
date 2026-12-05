package com.dualstack.lab;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.*;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import androidx.exifinterface.media.ExifInterface;
import java.io.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** One private, bounded image. Decoding and blur never run in a view's draw pass. */
final class PersonalWallpaper {
    static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    static final String IMAGE = "wallpaper-file", ENABLED = "wallpaper-enabled", HAZE = "wallpaper-haze", INK = "interface-ink";
    private static final int MAX_EDGE = 1920;
    static final String TOP = "wallpaper-top", DOCK = "wallpaper-dock", BOOKMARK = "wallpaper-bookmark-footer";
    record Style(String image, int haze, int ink, boolean top, boolean dock, boolean bookmark) {}
    private static String sourceName;
    private static Bitmap source, blurred;
    private static int blurredHaze = -1;

    static void releaseCache() {
        WORKER.execute(()->{source=null;blurred=null;sourceName=null;blurredHaze=-1;});
    }
    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("appearance", 0); }
    static int haze(Context c) { return Math.max(0, Math.min(100, prefs(c).getInt(HAZE, 35))); }
    static String saved(Context c) {
        String name = prefs(c).getString(IMAGE, "");
        return name.startsWith("wall-") && !name.contains("/") && new File(c.getNoBackupFilesDir(), name).isFile() ? name : "";
    }
    static Style style(Context c, boolean dark) {
        if (dark) return new Style("", 0, 0,false,false,false);
        SharedPreferences p = prefs(c);
        String image = p.getBoolean(ENABLED, false) ? saved(c) : "";
        SharedPreferences settings=FileManagerSettings.prefs(c);
        boolean on=!image.isEmpty();
        return new Style(image, on ? haze(c) : 0, p.getInt(INK, 0),
                on && settings.getBoolean(TOP,true), on && settings.getBoolean(DOCK,true),
                on && settings.getBoolean(BOOKMARK,true));
    }

    static void importImage(Context c, Uri uri) throws IOException {
        if (!"content".equals(uri.getScheme())) throw new IOException("请选择系统文件选择器中的图片");
        Bitmap bitmap;
        if (Build.VERSION.SDK_INT >= 28) {
            bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.getContentResolver(), uri), (d, info, src) -> {
                int width = info.getSize().getWidth(), height = info.getSize().getHeight();
                float scale = Math.min(1f, (float) MAX_EDGE / Math.max(width, height));
                d.setTargetSize(Math.max(1, Math.round(width * scale)), Math.max(1, Math.round(height * scale)));
                d.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                d.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB));
            });
        } else {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            try (InputStream in = open(c, uri)) { BitmapFactory.decodeStream(in, null, options); }
            if (options.outWidth <= 0 || options.outHeight <= 0) throw new IOException("无法识别所选图片");
            options.inJustDecodeBounds = false;
            options.inSampleSize = 1;
            while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > MAX_EDGE) options.inSampleSize *= 2;
            try (InputStream in = open(c, uri)) { bitmap = BitmapFactory.decodeStream(in, null, options); }
            if (bitmap == null) throw new IOException("图片解码失败");
            int orientation = ExifInterface.ORIENTATION_NORMAL;
            try (InputStream in = open(c, uri)) { orientation = new ExifInterface(in).getAttributeInt(ExifInterface.TAG_ORIENTATION, orientation); }
            catch (IOException ignored) { }
            bitmap = PreviewActivity.orientBitmap(bitmap, orientation);
        }
        File dest = File.createTempFile("wall-", ".png", c.getNoBackupFilesDir());
        String old = saved(c);
        boolean installed = false;
        try {
            try (FileOutputStream out = new FileOutputStream(dest)) {
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) throw new IOException("无法保存背景图片");
                out.getFD().sync();
            }
            if (!prefs(c).edit().putString(IMAGE, dest.getName()).putBoolean(ENABLED, true).commit())
                throw new IOException("无法保存背景设置");
            installed = true;
            if (!old.isEmpty()) new File(c.getNoBackupFilesDir(), old).delete();
        } finally {
            if (!installed) dest.delete();
            bitmap.recycle();
        }
    }

    private static InputStream open(Context c, Uri uri) throws IOException {
        InputStream stream = c.getContentResolver().openInputStream(uri);
        if (stream == null) throw new IOException("无法打开所选图片");
        return stream;
    }
    static Drawable wrap(Context c, Drawable fallback) {
        Style style = Ui.personal;
        return style == null || style.image().isEmpty() ? fallback
                : new Picture(c, fallback, style.image(), style.haze(), 0x69ffffff);
    }
    /** Paint the same wallpaper coordinates as the activity body, without sampling scrolling rows. */
    static Drawable bar(android.view.View bar, int radiusDp) {
        return new Bar(bar, Ui.dp(bar.getContext(),radiusDp));
    }
    private static final class Bar extends Drawable implements Drawable.Callback {
        final android.view.View view;
        final Drawable picture;
        final int radius;
        final int[] rootAt=new int[2], barAt=new int[2];
        Bar(android.view.View view,int radius) {
            this.view=view;this.radius=radius;
            picture=wrap(view.getContext(),Ui.background(Ui.SURFACE,0));picture.setCallback(this);
        }
        @Override public void draw(Canvas c) {
            android.view.View root=view;
            while(!Boolean.TRUE.equals(root.getTag(R.id.wallpaper_host)) && root.getParent() instanceof android.view.View parent) root=parent;
            root.getLocationInWindow(rootAt);view.getLocationInWindow(barAt);
            picture.setBounds(0,0,root.getWidth(),root.getHeight());
            int state=c.save();c.clipRect(getBounds());
            c.translate(rootAt[0]-barAt[0],rootAt[1]-barAt[1]);picture.draw(c);
            c.drawColor(0x32ffffff);c.restoreToCount(state);
        }
        @Override public void getOutline(Outline outline){outline.setRoundRect(getBounds(),radius);}
        @Override public void setAlpha(int alpha){picture.setAlpha(alpha);}
        @Override public void setColorFilter(ColorFilter filter){picture.setColorFilter(filter);}
        @Override public int getOpacity(){return PixelFormat.TRANSLUCENT;}
        @Override public void invalidateDrawable(Drawable who){invalidateSelf();}
        @Override public void scheduleDrawable(Drawable who,Runnable what,long when){scheduleSelf(what,when);}
        @Override public void unscheduleDrawable(Drawable who,Runnable what){unscheduleSelf(what);}
    }
    static Drawable preview(Context c, String file, int amount) {
        return new Picture(c, Ui.background(Ui.PANEL, 0), file, amount, 0x69ffffff);
    }
    private static final class Picture extends Drawable {
        final Drawable fallback;
        final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        final Matrix matrix = new Matrix();
        final int veil;
        Bitmap bitmap;
        Picture(Context c, Drawable fallback, String name, int amount, int veil) {
            this.fallback = fallback; this.veil = veil;
            File file = new File(c.getNoBackupFilesDir(), name);
            WORKER.execute(() -> {
                Bitmap result = load(file, amount);
                if (result != null) MAIN.post(() -> { bitmap = result; onBoundsChange(getBounds()); invalidateSelf(); });
            });
        }
        @Override protected void onBoundsChange(Rect b) {
            fallback.setBounds(b);
            if (bitmap == null) return;
            float scale = Math.max((float)b.width()/bitmap.getWidth(), (float)b.height()/bitmap.getHeight());
            matrix.setScale(scale, scale);
            matrix.postTranslate(b.exactCenterX()-bitmap.getWidth()*scale/2, b.exactCenterY()-bitmap.getHeight()*scale/2);
        }
        @Override public void draw(Canvas c) {
            fallback.draw(c);
            if (bitmap == null) return;
            int save = c.save();
            c.clipRect(getBounds());
            c.drawBitmap(bitmap, matrix, paint);
            c.drawColor(veil);
            c.restoreToCount(save);
        }
        @Override public void getOutline(Outline o) { fallback.getOutline(o); }
        @Override public void setAlpha(int value) { paint.setAlpha(value); invalidateSelf(); }
        @Override public void setColorFilter(ColorFilter value) { paint.setColorFilter(value); invalidateSelf(); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
    // Accessed only by WORKER. Full-resolution and most recent blurred images are shared across pages.
    private static Bitmap load(File file, int amount) {
        if (!file.getName().equals(sourceName) || source == null) {
            source = BitmapFactory.decodeFile(file.getPath());
            sourceName = file.getName(); blurred = null;
        }
        if (source == null || amount == 0) return source;
        if (blurred == null || blurredHaze != amount) {
            blurred = blur(source, amount); blurredHaze = amount;
        }
        return blurred;
    }
    static Bitmap blur(Bitmap original, int amount) {
        if (amount <= 0) return original;
        float scale = Math.min(1f, 640f/Math.max(original.getWidth(),original.getHeight()));
        int w = Math.max(1, Math.round(original.getWidth()*scale)), h = Math.max(1, Math.round(original.getHeight()*scale));
        Bitmap small = Bitmap.createScaledBitmap(original,w,h,true);
        int[] pixels = new int[w*h], scratch = new int[w*h];
        small.getPixels(pixels,0,w,0,0,w,h);
        int radius = Math.max(1, Math.round(Math.max(w,h)*.023f*Math.min(amount,100)/100));
        for (int pass=0;pass<2;pass++) {
            blurRows(pixels,scratch,w,h,radius);
            blurRows(scratch,pixels,h,w,radius);
        }
        return Bitmap.createBitmap(pixels,w,h,Bitmap.Config.ARGB_8888);
    }
    // Sliding window with edge extension and a transposed output for the vertical pass.
    private static void blurRows(int[] input,int[] output,int w,int h,int radius) {
        int count=2*radius+1;
        for(int y=0;y<h;y++) {
            int row=y*w, a=0,r=0,g=0,b=0;
            for(int dx=-radius;dx<=radius;dx++){
                int p=input[row+Math.min(w-1,Math.max(dx,0))];
                a+=Color.alpha(p);r+=Color.red(p);g+=Color.green(p);b+=Color.blue(p);
            }
            for(int x=0;x<w;x++){
                output[x*h+y]=Color.argb(a/count,r/count,g/count,b/count);
                int old=input[row+Math.max(0,x-radius)], next=input[row+Math.min(w-1,x+radius+1)];
                a+=Color.alpha(next)-Color.alpha(old);r+=Color.red(next)-Color.red(old);
                g+=Color.green(next)-Color.green(old);b+=Color.blue(next)-Color.blue(old);
            }
        }
    }
    private PersonalWallpaper() {}
}
