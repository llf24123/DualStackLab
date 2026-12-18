package com.dualstack.lab;

import android.os.Build;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

/** Bounded file-to-file transfer for pinned descriptors. Never bypass digest or archive streams. */
final class KernelTransfer {
    private KernelTransfer() {}
    static final long MIN_BYTES = 1024L * 1024;
    private static final int CHUNK = 2 * 1024 * 1024;

    /** Only needed on rollback. A cancelled copy is removable only if its bytes
     * still match the prefix of the original, unchanged file. */
    static final class Receipt {
        private final FileStore.Node source;
        private final String version;
        private long sent;
        Receipt(FileStore.Node source, String version) {
            this.source = source;
            this.version = version;
        }
        boolean matches(FileStore.Node target) throws IOException {
            if (target.file.length() != sent || !version.equals(PropertyChecksums.regularIdentity(source))) return false;
            String stamp = PropertyChecksums.regularIdentity(target);
            byte[] left = new byte[256 * 1024], right = new byte[left.length];
            try (var a = PropertyChecksums.openLocal(source, version);
                 var b = PropertyChecksums.openLocal(target, stamp)) {
                for (long remaining = sent; remaining > 0;) {
                    int count = (int)Math.min(remaining, left.length);
                    if (!readFully(a, left, count) || !readFully(b, right, count)
                            || !java.util.Arrays.equals(left, right)) return false;
                    remaining -= count;
                }
                return b.read() < 0 && stamp.equals(PropertyChecksums.regularIdentity(target))
                        && version.equals(PropertyChecksums.regularIdentity(source));
            }
        }
        private static boolean readFully(InputStream in, byte[] buf, int length) throws IOException {
            for (int pos = 0; pos < length;) {
                int n = in.read(buf, pos, length - pos);
                if (n <= 0) return false;
                pos += n;
            }
            return true;
        }
    }

    /** False means no bytes sent. Partial sends always continue from the exact descriptor offsets. */
    static boolean send(InputStream input, FileOutputStream output, long size, Receipt receipt) throws IOException {
        if (Build.VERSION.SDK_INT < 28 || size < MIN_BYTES || !(input instanceof FileInputStream in)) return false;
        var src = in.getFD();
        var dst = output.getFD();
        String before;
        try {
            var from = Os.fstat(src);
            var to = Os.fstat(dst);
            before = PropertyChecksums.copyStamp(from);
            if (before == null || from.st_size != size || !OsConstants.S_ISREG(to.st_mode)
                    || to.st_size != 0 || Os.lseek(src, 0, OsConstants.SEEK_CUR) != 0
                    || Os.lseek(dst, 0, OsConstants.SEEK_CUR) != 0) return false;
        } catch (ErrnoException unsupported) { return false; }
        long sent = 0;
        try {
            while (sent < size) {
                Tasks.Progress.check();
                long count;
                try { count = Os.sendfile(dst, src, null, Math.min(CHUNK, size - sent)); }
                catch (ErrnoException e) {
                    if (e.errno == OsConstants.EINTR) continue;
                    if (e.errno != OsConstants.EINVAL && e.errno != OsConstants.ENOSYS
                            && e.errno != OsConstants.EOPNOTSUPP && e.errno != OsConstants.EXDEV
                            && e.errno != OsConstants.EPERM) throw e;
                    count = 0;
                }
                if (count == 0) {
                    if (Os.lseek(src, 0, OsConstants.SEEK_CUR) != sent || Os.lseek(dst, 0, OsConstants.SEEK_CUR) != sent)
                        throw new IOException("系统传输位置不一致，已停止写入");
                    if (sent == 0) return false;
                    TransferLog.route("从断点继续流式传输");
                    byte[] buffer = new byte[256 * 1024];
                    while (sent < size) {
                        Tasks.Progress.check();
                        int n = in.read(buffer, 0, (int)Math.min(buffer.length, size - sent));
                        if (n <= 0) throw new IOException("快速传输时来源提前结束");
                        output.write(buffer, 0, n);
                        sent += n;
                        if (receipt != null) receipt.sent = sent;
                        Tasks.Progress.bytes(n);
                    }
                    break;
                }
                if (sent == 0) TransferLog.route("系统直接传输");
                sent += count;
                if (receipt != null) receipt.sent = sent;
                Tasks.Progress.bytes(count);
            }
            Tasks.Progress.check();
            if (sent != size || Os.fstat(dst).st_size != size || !before.equals(PropertyChecksums.copyStamp(Os.fstat(src))))
                throw new IOException("快速传输期间来源发生变化或写入长度不完整");
            return true;
        } catch (ErrnoException error) {
            Tasks.Progress.check();
            throw new IOException("系统传输失败：" + error.getMessage(), error);
        }
    }
}
