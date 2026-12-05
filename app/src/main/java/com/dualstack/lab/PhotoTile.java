package com.dualstack.lab;

import android.graphics.*;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.system.OsConstants;
import android.util.LruCache;
import android.util.Size;
import android.view.View;
import android.widget.ImageView;
import java.io.*;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.*;

/** The foreground is owned by a single recycled file row. The themed icon remains underneath. */
final class PhotoTile implements View.OnAttachStateChangeListener {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ThreadPoolExecutor DECODERS = new ThreadPoolExecutor(
            2, 2, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
            job -> new Thread(job, "file-photo-preview"));
    private static final LruCache<Key, Bitmap> CACHE = new LruCache<>(6 * 1024 * 1024) {
        @Override protected int sizeOf(Key key, Bitmap value) { return value.getAllocationByteCount(); }
    };
    private static final LruCache<Key, Long> MISSES = new LruCache<>(128);
    private static final int STREAM_LIMIT = 16 * 1024 * 1024;
    private record Key(String path, long size, long modified, Object identity, String archiveVersion, int edge) {}

    private final ImageView view;
    private final int edge;
    private final Runnable enqueue = this::enqueue;
    private FileStore store;
    private FileStore.Node node;
    private Key key;
    private FutureTask<Void> job;
    private CancellationSignal signal;

    PhotoTile(ImageView view) {
        this.view = view;
        edge = Math.min(192, Math.max(64, Ui.dp(view.getContext(), 40)));
        view.addOnAttachStateChangeListener(this);
    }

    private Key keyFor(FileStore.Node entry) {
        if (entry == null || RemoteMount.owns(entry.uri)) return null;
        if (entry.unixMode >= 0 && !OsConstants.S_ISREG(entry.unixMode)) return null;
        FileStore.Node archive = entry.container;
        String revision = "";
        if (archive != null) {
            // Reading a row must not materialize a remote/solid archive just to show its icon.
            if (archive.file == null || ArchiveFormats.supported(archive.file)
                    || archive.name.toLowerCase(Locale.ROOT).endsWith(".rar")) return null;
            revision = archive.modified + "/" + archive.size + "/" + archive.identity;
        }
        Object identity = entry.identity == null && entry.modified <= 0 ? entry : entry.identity;
        return new Key(entry.key(), entry.size, entry.modified, identity, revision, edge);
    }

    void bind(FileStore store, FileStore.Node next) {
        Key wanted = keyFor(next);
        if (Objects.equals(key, wanted)) {
            if (key != null && view.isAttachedToWindow() && job == null && view.getForeground() == null) schedule();
            return;
        }
        cancel();
        view.setForeground(null);
        this.store = store;
        node = next;
        key = wanted;
        if (view.isAttachedToWindow()) schedule();
    }

    private void schedule() {
        MAIN.removeCallbacks(enqueue);
        if (key == null) return;
        Bitmap hit = CACHE.get(key);
        if (hit != null) {
            show(hit);
            return;
        }
        Long failed = MISSES.get(key);
        if (failed == null || SystemClock.uptimeMillis() - failed > 15_000) MAIN.postDelayed(enqueue, 60);
    }

    private void enqueue() {
        Key request = key;
        FileStore.Node source = node;
        FileStore reader = store;
        if (request == null) return;
        CancellationSignal stop = new CancellationSignal();
        signal = stop;
        job = new FutureTask<>(() -> {
            Bitmap bitmap = CACHE.get(request);
            if (bitmap == null) {
                try {
                    bitmap = decode(reader, source, request.edge(), stop);
                } catch (IOException | RuntimeException ignored) {
                    // Missing read access and unsupported formats retain the normal file icon.
                }
                if (stop.isCanceled() || Thread.currentThread().isInterrupted()) return null;
                if (bitmap != null) CACHE.put(request, bitmap);
                else MISSES.put(request, SystemClock.uptimeMillis());
            }
            Bitmap ready = bitmap;
            MAIN.post(() -> {
                if (stop != signal || request != key) return;
                job = null;
                signal = null;
                if (view.isAttachedToWindow() && ready != null) show(ready);
            });
            return null;
        });
        DECODERS.execute(job);
    }

    private static Bitmap decode(FileStore reader, FileStore.Node source, int edge, CancellationSignal stop) throws IOException {
        if (source.file != null && source.file.isFile() && source.file.canRead())
            return PreviewActivity.decodeThumbnail(source.file, edge);
        if (source.file != null && source.unixMode < 0) return null;
        var context = reader.context();
        if (source.uri != null && Build.VERSION.SDK_INT >= 29) {
            try {
                return context.getContentResolver().loadThumbnail(source.uri, new Size(edge, edge), stop);
            } catch (IOException | UnsupportedOperationException unavailable) {
                // Some document providers implement openFile only.
            }
        }
        FileStore.Node archive = source.container;
        if (archive != null && (!archive.file.isFile() || !archive.file.canRead() || ArchiveOps.isRar(archive.file))) return null;
        if (source.size > STREAM_LIMIT || stop.isCanceled()) return null;
        File tmp = File.createTempFile("photo-tile-", ".img", context.getCacheDir());
        try {
            try (InputStream in = archive == null ? reader.readForSearch(source, stop) : ArchiveOps.openEntry(archive.file, source.entry);
                 OutputStream out = new FileOutputStream(tmp)) {
                byte[] block = new byte[32768];
                int count, total = 0;
                while (!stop.isCanceled() && (count = in.read(block)) != -1) {
                    total += count;
                    if (total > STREAM_LIMIT) return null;
                    out.write(block, 0, count);
                }
            }
            return stop.isCanceled() ? null : PreviewActivity.decodeThumbnail(tmp, edge);
        } finally {
            tmp.delete();
        }
    }

    private void show(Bitmap bitmap) {
        view.setForeground(new Crop(bitmap, Ui.dp(view.getContext(), 5)));
    }

    private void cancel() {
        MAIN.removeCallbacks(enqueue);
        if (signal != null) {
            signal.cancel();
            signal = null;
        }
        if (job != null) {
            job.cancel(true);
            DECODERS.remove(job);
            job = null;
        }
    }

    @Override public void onViewAttachedToWindow(View v) { schedule(); }
    @Override public void onViewDetachedFromWindow(View v) {
        cancel();
        view.setForeground(null);
    }

    private static final class Crop extends Drawable {
        private final Bitmap bitmap;
        private final BitmapShader shader;
        private final Paint brush = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint backing = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF frame = new RectF();
        private final int radius;

        Crop(Bitmap bitmap, int radius) {
            this.bitmap = bitmap;
            this.radius = radius;
            shader = new BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            brush.setShader(shader);
            backing.setColor(Ui.SURFACE);
        }

        @Override protected void onBoundsChange(Rect bounds) {
            frame.set(bounds);
            float scale = Math.max(frame.width() / bitmap.getWidth(), frame.height() / bitmap.getHeight());
            Matrix matrix = new Matrix();
            matrix.setScale(scale, scale);
            matrix.postTranslate(frame.centerX() - bitmap.getWidth() * scale / 2,
                    frame.centerY() - bitmap.getHeight() * scale / 2);
            shader.setLocalMatrix(matrix);
        }

        @Override public void draw(Canvas canvas) {
            canvas.drawRoundRect(frame, radius, radius, backing);
            canvas.drawRoundRect(frame, radius, radius, brush);
        }
        @Override public void setAlpha(int alpha) {
            brush.setAlpha(alpha);
            backing.setAlpha(alpha);
            invalidateSelf();
        }
        @Override public void setColorFilter(ColorFilter filter) {
            brush.setColorFilter(filter);
            invalidateSelf();
        }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
