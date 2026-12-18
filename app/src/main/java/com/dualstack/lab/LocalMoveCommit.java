package com.dualstack.lab;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.*;

/** Stage app-private transfers. Shared destinations require independent verification. */
final class LocalMoveCommit {
    private LocalMoveCommit() {}

    static boolean isolated(Context context, File directory) throws IOException {
        return directory.getCanonicalFile().toPath().startsWith(context.getDataDir().getCanonicalFile().toPath());
    }

    static boolean canStage(Context context, FileStore.Node parent) throws IOException {
        if (!parent.root) return isolated(context, parent.file);
        // No app-side canonicalization or traversal of an unrelated root-only path.
        if (!parent.file.toPath().normalize().startsWith(context.getDataDir().toPath())
                || !parent.file.canWrite() || !isolated(context, parent.file)) return false;
        try {
            var local = Os.stat(parent.path());
            return OsConstants.S_ISDIR(local.st_mode) && local.st_uid == android.os.Process.myUid()
                    && FileStore.fileIdentity(local).equals(TransferGuard.directory(parent));
        } catch (ErrnoException denied) { return false; }
    }

    static FileStore.Node stage(File directory) throws IOException {
        return FileStore.local(File.createTempFile(".dualstack-move-", ".part", directory));
    }

    static FileStore.Node publish(FileStore.Node staged, File destination, String expected) throws IOException {
        Tasks.Progress.check();
        if (!expected.equals(PropertyChecksums.regularIdentity(staged)))
            throw new IOException("传输暂存文件发生变化，已保留来源");
        FileStore.Node parent = FileStore.local(destination.getParentFile());
        FileStore.Node output = RootMutations.publishLocal(staged, parent, destination.getName());
        if (output == null || staged.identity == null || !staged.identity.equals(output.identity))
            throw new IOException("无法确认传输目标，已保留来源：" + destination.getName());
        return output;
    }

    static FileOutputStream openEmpty(FileStore.Node target) throws IOException {
        // No O_TRUNC. Check the open descriptor before the first write.
        try {
            FileDescriptor fd = Os.open(target.path(), OsConstants.O_WRONLY | OsConstants.O_NOFOLLOW
                    | OsConstants.O_NONBLOCK, 0);
            FileOutputStream out = SafRecovery.ownedOutput(fd);
            try {
                var stat = Os.fstat(out.getFD());
                if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_size != 0 || stat.st_nlink != 1
                        || !FileStore.fileIdentity(stat).equals(target.identity))
                    throw new IOException("新建文件已变化，已停止写入");
                return out;
            } catch (Exception e) { out.close(); throw e; }
        } catch (ErrnoException e) { throw new IOException("无法打开新建目标", e); }
    }
}
