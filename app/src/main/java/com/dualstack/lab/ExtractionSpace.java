package com.dualstack.lab;

import android.system.ErrnoException;
import android.system.Os;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;

/** Staging files are created beside their destination and published by rename. */
final class ExtractionSpace {
    private final long total;
    private final long maxFile;

    ExtractionSpace(File directory) throws IOException {
        File volume = directory.getAbsoluteFile();
        while (volume != null && !volume.isDirectory()) volume = volume.getParentFile();
        if (volume == null) throw new IOException("无法确定解压目标所在卷");
        StorageNavigation.Capacity capacity = StorageNavigation.Capacity.read(volume);
        if (capacity.total() == 0) throw new IOException("无法读取解压目标的可用空间");
        long usable = capacity.available();
        total = usable - Math.min(64L << 20, usable / 16);
        String type = "";
        try (BufferedReader mounts = new BufferedReader(new FileReader("/proc/self/mountinfo"))) {
            type = RootFileOps.filesystemType(Os.stat(volume.getPath()).st_dev, mounts);
        } catch (IOException | ErrnoException | SecurityException ignored) {
            // Access to mountinfo varies by Android release. The kernel still validates all writes.
        }
        maxFile = java.util.Set.of("msdos", "vfat", "fat", "fat32").contains(type) ? 0xffffffffL : Long.MAX_VALUE;
    }
    void checkTotal(long size) throws IOException {
        if (size > total) throw new IOException("解压目标空间不足，需要 " + FileStore.size(size) + "，可用 " + FileStore.size(total));
    }
    long member(long size, long written) throws IOException {
        if (size > maxFile) throw new IOException("目标文件系统的单文件上限为 4 GiB 减 1 字节");
        long remaining = Math.min(maxFile, total - written);
        if (remaining < 0 || size >= 0 && size > remaining) throw new IOException("解压目标空间不足");
        return remaining;
    }
}
