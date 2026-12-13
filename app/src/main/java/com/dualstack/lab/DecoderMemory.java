package com.dualstack.lab;

import android.app.ActivityManager;
import android.content.Context;
import java.io.Closeable;
import java.io.IOException;

/** Reserve each decoder's configured worst case until its reader is closed. */
final class DecoderMemory {
    static final long MIB = 1024L * 1024;
    static final long MAX = 1056 * MIB;
    private static long reserved, allocatedXz;
    private static volatile ActivityManager manager;

    static void initialize(Context context) {
        if (manager == null) manager = context.getSystemService(ActivityManager.class);
    }

    static synchronized long available() {
        Runtime runtime = Runtime.getRuntime();
        long heap = runtime.maxMemory();
        long reserve = headroom(heap);
        long free = heap - (runtime.totalMemory() - runtime.freeMemory());
        long budget = free - reserve - reserved;
        ActivityManager service = manager;
        if (service != null) {
            ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
            service.getMemoryInfo(info);
            budget = Math.min(budget, info.availMem - info.threshold - reserved);
            if (info.lowMemory) budget = Math.min(budget, 16 * MIB);
        }
        return Math.max(0, Math.min(MAX - reserved - allocatedXz, budget));
    }

    private static long headroom(long heap) {
        return Math.min(64 * MIB, heap / 4);
    }

    static synchronized Lease acquire(long requested) throws IOException {
        long available = available();
        // A large, recently closed dictionary may still be waiting for collection.
        Runtime runtime = Runtime.getRuntime();
        long heap = runtime.maxMemory();
        long headroom = headroom(heap);
        long expected = requested == MAX ? Math.min(MAX, heap - headroom - 32 * MIB) : requested;
        long used = runtime.totalMemory() - runtime.freeMemory();
        if (expected > 128 * MIB && reserved == 0 && available < expected && used >= 32 * MIB) {
            runtime.gc();
            available = available();
        }
        long granted = Math.min(requested, available);
        if (requested == MAX && granted < MAX) granted -= Math.min(12 * MIB, available / 8);
        granted = granted / 1024 * 1024;
        if (granted < MIB) throw new IOException("解码内存正被占用，请在其他解压或预览结束后重试");
        reserved += granted;
        return new Lease(granted);
    }

    static final class Lease implements Closeable {
        final long bytes;
        private boolean released;
        private Lease(long bytes) { this.bytes = bytes; }
        int kib() { return (int) (bytes / 1024); }
        public void close() {
            synchronized (DecoderMemory.class) {
                if (!released) { reserved -= bytes; released = true; }
            }
        }

    }

    // XZ requests its actual dictionary and range buffer as each block opens. The heap
    // already reflects those arrays, so only the shared ceiling needs separate accounting.
    static final class XzArrays extends org.tukaani.xz.ArrayCache implements Closeable {
        private long held;
        private boolean closed;

        private void require(long bytes) {
            if (closed) throw new IllegalStateException("XZ 解码器已关闭");
            long free = available();
            // A recently closed dictionary may still be pending collection. Retry only
            // on actual pressure, never relax the heap or system headroom limits.
            if (bytes > free && bytes >= 16 * MIB) {
                Runtime.getRuntime().gc();
                free = available();
            }
            if (bytes > free) throw new XzLimit(bytes, free);
        }
        @Override public byte[] getByteArray(int size, boolean zero) {
            synchronized (DecoderMemory.class) {
                require(size);
                byte[] array = new byte[size];
                held += size; allocatedXz += size;
                return array;
            }
        }
        @Override public int[] getIntArray(int size, boolean zero) {
            long bytes = 4L * size;
            synchronized (DecoderMemory.class) {
                require(bytes);
                int[] array = new int[size];
                held += bytes; allocatedXz += bytes;
                return array;
            }
        }
        @Override public void putArray(byte[] array) { release(array.length); }
        @Override public void putArray(int[] array) { release(4L * array.length); }
        private void release(long bytes) {
            synchronized (DecoderMemory.class) { if (!closed) { held -= bytes; allocatedXz -= bytes; } }
        }
        @Override public void close() {
            synchronized (DecoderMemory.class) { allocatedXz -= held; held = 0; closed = true; }
        }
    }
    static final class XzLimit extends RuntimeException {
        XzLimit(long needed, long free) {
            super("XZ 解码申请 " + FileStore.size(needed) + " 内存，当前可用 " + FileStore.size(free));
        }
    }
    static final class Reader<T extends Closeable> implements Closeable {
        final T value;
        private final Lease lease;
        Reader(T value, Lease lease) { this.value = value; this.lease = lease; }
        public void close() throws IOException {
            try { value.close(); } finally { lease.close(); }
        }
    }
    private DecoderMemory() {}
}
