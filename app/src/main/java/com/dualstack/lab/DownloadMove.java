package com.dualstack.lab;

import android.annotation.SuppressLint;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.*;

/** Publish a complete Download through MediaStore. A pending item is private to its owner. */
// Every entry point is reached only after eligible() has checked API 30 or newer.
@SuppressLint("NewApi")
record DownloadMove(FileStore.Node output, String sourceVersion, String outputVersion) {
    static boolean eligible(Context context, FileStore.Node source, FileStore.Node parent) {
        if (Build.VERSION.SDK_INT < 30 || source.directory || source.container != null || parent.file == null
                || !Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).equals(parent.file)
                || source.size < 0 || source.name.startsWith(".")) return false;
        if (source.uri != null && "com.android.externalstorage.documents".equals(source.uri.getAuthority())
                && DocumentsContract.isDocumentUri(context, source.uri))
            return DocumentsContract.getDocumentId(source.uri).startsWith("primary:Android/data/");
        File path = AndroidDataAccess.path(source);
        return path != null && path.toPath().startsWith(new File(Environment.getExternalStorageDirectory(), "Android/data").toPath());
    }

    private static String sourceVersion(FileStore store, FileStore.Node source) throws IOException {
        if (source.file != null) return PropertyChecksums.regularIdentity(source);
        try (ParcelFileDescriptor fd = store.context().getContentResolver().openFileDescriptor(source.uri, "r")) {
            if (fd == null) return null;
            StructStat stat = Os.fstat(fd.getFileDescriptor());
            return OsConstants.S_ISREG(stat.st_mode) && stat.st_size == source.size && stat.st_ctim.tv_nsec != 0
                    ? PropertyChecksums.localIdentity(stat) : null;
        } catch (ErrnoException error) { throw new IOException(error); }
    }

    static DownloadMove copy(FileStore store, FileStore.Node source, FileStore.Node parent, String name) throws IOException {
        String before = sourceVersion(store, source);
        if (before == null) return null;
        var resolver = store.context().getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, OpenMethods.mime(name));
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri row;
        try { row = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values); }
        catch (IllegalArgumentException | UnsupportedOperationException | SecurityException unsupported) { return null; }
        if (row == null) return null;
        boolean published = false;
        try {
            Tasks.Progress.step(source.name);
            Tasks.Progress.phase("移动文件");
            String fdVersion;
            try (ParcelFileDescriptor fd = resolver.openFileDescriptor(row, "rw")) {
                if (fd == null) throw new IOException("无法打开待写入的下载项");
                var raw = fd.getFileDescriptor();
                StructStat start = Os.fstat(raw);
                if (!OsConstants.S_ISREG(start.st_mode) || start.st_size != 0) return null;
                try (InputStream in = store.readMoveSource(source, before); var abort = FileStore.abortRead(in);
                     FileOutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(raw))) {
                    if (!KernelTransfer.send(in, out, source.size, null)) FileStore.pump(in, out, source.size);
                }
                if (source.modified > 0 && FileManagerSettings.prefs(store.context()).getBoolean("preserve-time", true)) {
                    FileTimes.extracted(new File("/proc/self/fd/" + fd.getFd()), source.modified);
                }
                Os.fsync(raw);
                StructStat done = Os.fstat(raw);
                if (done.st_size != source.size) throw new IOException("下载项长度不完整，已保留来源");
                fdVersion = done.st_ino + ":" + done.st_size + ":" + done.st_mtime + ":" + done.st_mtim.tv_nsec;
            }
            if (!before.equals(sourceVersion(store, source))) throw new IOException("移动期间来源已变化，已保留来源");
            Tasks.Progress.check();
            values.clear();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(row, values, null, null) != 1) throw new IOException("下载项发布失败，已保留来源");
            published = true;
            String[] columns = {MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH};
            try (var cursor = resolver.query(row, columns, null, null, null)) {
                if (cursor == null || !cursor.moveToFirst() || !"Download/".equals(cursor.getString(1)))
                    throw new IOException("无法确认已发布的下载项，已保留来源");
                String actual = cursor.getString(0);
                FileStore.checkName(actual);
                FileStore.Node output = FileStore.local(new File(parent.file, actual));
                StructStat live = Os.lstat(output.path());
                // The media provider may expose a lower-filesystem FD through a different device ID.
                if (!fdVersion.equals(live.st_ino + ":" + live.st_size + ":" + live.st_mtime + ":" + live.st_mtim.tv_nsec)
                        || !OsConstants.S_ISREG(live.st_mode))
                    throw new IOException("下载项身份或长度已变化，已保留来源");
                return new DownloadMove(output, before, PropertyChecksums.localIdentity(live));
            }
        } catch (ErrnoException error) { throw new IOException(error); }
        finally { if (!published) resolver.delete(row, null, null); }
    }

    void checkPublished(FileStore store, FileStore.Node source) throws IOException {
        if (!sourceVersion.equals(sourceVersion(store, source))
                || !outputVersion.equals(PropertyChecksums.regularIdentity(output)))
            throw new IOException("来源或下载项在移动期间已变化，已保留来源");
    }
}
