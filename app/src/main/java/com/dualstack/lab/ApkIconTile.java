package com.dualstack.lab;

import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.LruCache;
import android.view.View;
import android.widget.ImageView;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Reads APK icons off the UI thread and keeps only small rasterized icons in memory. */
final class ApkIconTile implements View.OnAttachStateChangeListener {
    private static final long MISS_TTL_MS = 15_000L;
    private static final long MAX_STAGED_APK_BYTES = 256L * 1024 * 1024;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ThreadPoolExecutor WORKER = new ThreadPoolExecutor(
            2, 2, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32), task -> {
                Thread thread = new Thread(task, "apk-file-icons");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());
    private static final LruCache<String, Bitmap> ICONS = new LruCache<>(6 * 1024 * 1024) {
        @Override protected int sizeOf(String key, Bitmap value) { return value.getAllocationByteCount(); }
    };
    private static final LruCache<String, Long> MISSES = new LruCache<>(128);

    private final ImageView view;
    private final Consumer<Bitmap> show;
    private final Runnable reset;
    private FileStore store;
    private FileStore.Node node;
    private String key;
    private FutureTask<Void> job;
    private long generation;

    ApkIconTile(ImageView view, Consumer<Bitmap> show, Runnable reset) {
        this.view = view;
        this.show = show;
        this.reset = reset;
        view.addOnAttachStateChangeListener(this);
    }

    boolean matches(FileStore.Node entry) {
        return Objects.equals(key, keyFor(entry));
    }

    void bind(FileStore reader, FileStore.Node entry) {
        String wanted = keyFor(entry);
        if (!Objects.equals(key, wanted)) {
            cancelJob();
            key = wanted;
            store = reader;
            node = entry;
            reset.run();
        } else {
            store = reader;
            node = entry;
        }
        if (key != null && view.isAttachedToWindow()) schedule();
    }

    private static String keyFor(FileStore.Node entry) {
        if (entry == null || entry.directory || !ApkInstall.isApkName(entry.name)) return null;
        String identity = entry.identity == null ? "" : entry.identity;
        String container = entry.container == null ? "" : ":" + entry.container.size + ":"
                + entry.container.modified + ":" + Objects.toString(entry.container.identity, "");
        return entry.key() + "|" + entry.size + "|" + entry.modified + "|" + identity + container;
    }

    private void schedule() {
        String requested = key;
        if (requested == null || job != null) return;
        Bitmap cached = ICONS.get(requested);
        if (cached != null) {
            show.accept(cached);
            return;
        }
        Long failedAt = MISSES.get(requested);
        if (failedAt != null && SystemClock.uptimeMillis() - failedAt < MISS_TTL_MS) return;

        FileStore reader = store;
        FileStore.Node source = node;
        long ticket = ++generation;
        FutureTask<Void> task = new FutureTask<>(() -> {
            Bitmap icon = null;
            try {
                icon = ICONS.get(requested);
                if (icon == null) icon = readIcon(reader, source);
            } catch (Exception | LinkageError ignored) {
                // Unsupported or unreadable APKs keep the standard package glyph.
            }
            if (Thread.currentThread().isInterrupted()) return null;
            if (icon != null) ICONS.put(requested, icon);
            else MISSES.put(requested, SystemClock.uptimeMillis());
            Bitmap result = icon;
            MAIN.post(() -> {
                if (ticket != generation || !Objects.equals(key, requested)) return;
                job = null;
                if (result != null && view.isAttachedToWindow()) show.accept(result);
            });
            return null;
        });
        job = task;
        try {
            WORKER.execute(task);
        } catch (RejectedExecutionException busy) {
            job = null;
        }
    }

    private static Bitmap readIcon(FileStore store, FileStore.Node node) throws Exception {
        if (store == null || node == null || RemoteMount.owns(node.uri)) return null;
        File source = node.file;
        if (node.container == null && source != null && source.isFile() && source.canRead())
            return parseIcon(store.context(), source);

        if (node.size > MAX_STAGED_APK_BYTES) return null;
        File staged = File.createTempFile("apk-icon-", ".apk", store.context().getCacheDir());
        try {
            try (InputStream input = new BufferedInputStream(store.read(node));
                 BufferedOutputStream output = new BufferedOutputStream(new FileOutputStream(staged))) {
                byte[] buffer = new byte[32 * 1024];
                long copied = 0;
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (Thread.currentThread().isInterrupted()) return null;
                    copied += count;
                    if (copied > MAX_STAGED_APK_BYTES) return null;
                    output.write(buffer, 0, count);
                }
            }
            return parseIcon(store.context(), staged);
        } finally {
            staged.delete();
        }
    }

    private static Bitmap parseIcon(android.content.Context context, File apk) {
        PackageManager manager = context.getPackageManager();
        PackageInfo info = manager.getPackageArchiveInfo(apk.getAbsolutePath(), 0);
        if (info == null || info.applicationInfo == null) return null;
        info.applicationInfo.sourceDir = apk.getAbsolutePath();
        info.applicationInfo.publicSourceDir = apk.getAbsolutePath();
        Drawable drawable = info.applicationInfo.loadIcon(manager);
        if (drawable == null) return null;
        int edge = Math.min(192, Math.max(64,
                Math.round(48 * context.getResources().getDisplayMetrics().density)));
        Bitmap bitmap = Bitmap.createBitmap(edge, edge, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        android.graphics.Rect oldBounds = new android.graphics.Rect(drawable.getBounds());
        try {
            drawable.setBounds(0, 0, edge, edge);
            drawable.draw(canvas);
            return bitmap;
        } catch (RuntimeException failure) {
            bitmap.recycle();
            return null;
        } finally {
            drawable.setBounds(oldBounds);
        }
    }

    private void cancelJob() {
        generation++;
        if (job != null) {
            job.cancel(true);
            WORKER.remove(job);
            job = null;
        }
    }

    @Override public void onViewAttachedToWindow(View view) { schedule(); }

    @Override public void onViewDetachedFromWindow(View view) { cancelJob(); }
}
