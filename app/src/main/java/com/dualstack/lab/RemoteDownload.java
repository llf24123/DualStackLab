package com.dualstack.lab;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.provider.DocumentsContract;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.security.DigestOutputStream;
import java.util.List;

/** Publishes a verified transfer to the empty document reserved by the system picker. */
final class RemoteDownload {
    static void receive(Context context, RemoteStorage client, List<String> path,
                        RemoteStorage.Entry entry, Uri destination) throws Exception {
        ContentResolver resolver = context.getContentResolver();
        TransferLog.stage("检查下载位置");
        if (!DocumentsContract.isDocumentUri(context, destination)) throw new IOException("下载目标不是系统文档");
        File stage = null;
        boolean owned = false;
        try {
            if (!empty(resolver, destination)) throw new IOException("下载目标已有内容，请重新选择保存位置");
            owned = true;
            Tasks.Progress.check();
            Tasks.Progress.budget("下载传输", entry.size());
            TransferLog.stage("下载文件");
            Tasks.Progress.step(entry.name());
            stage = File.createTempFile("network-download-", ".tmp", context.getCacheDir());
            var digest = FileStore.sha256Digest();
            try (var out = new DigestOutputStream(Files.newOutputStream(stage.toPath()), digest)) {
                if(client instanceof RemoteStorage.Sftp ssh) SftpCheckpoint.download(context,ssh,path,out);
                else client.download(path, out);
            }
            String expected = FileStore.hexDigest(digest.digest());
            long size = stage.length();
            TransferLog.downloadReceived(size);
            TransferLog.stage("核对下载长度");
            if (entry.size() >= 0 && size != entry.size()) throw new IOException("文件大小已变化，请刷新目录后再下载");
            Tasks.Progress.check();
            TransferLog.stage("保存到设备");
            if (!empty(resolver, destination)) throw new IOException("下载目标已改变，请重新选择保存位置");
            try (var ignored = Tasks.Progress.stage("保存到设备");
                 InputStream in = Files.newInputStream(stage.toPath());
                 AssetFileDescriptor target = open(resolver, destination, "wt");
                 OutputStream out = target.createOutputStream();
                 var abort = Tasks.Progress.abortWith(() -> {
                     try { out.close(); } catch (IOException ignoredClose) { }
                 })) {
                FileStore.pump(in, out, size);
            }
            TransferLog.stage("校验下载文件");
            try (var ignored = Tasks.Progress.stage("校验下载文件")) {
                if (!expected.equals(read(resolver, destination, FileStore::digest))) throw new IOException("下载目标校验失败");
            }
            Tasks.Progress.check();
        } catch (Exception failure) {
            // A document URI can still name a file changed by another writer. The
            // provider offers no conditional delete against the version we wrote.
            if (owned) throw new RetainedDestination(failure);
            throw failure;
        } finally {
            if (stage != null && !stage.delete()) android.util.Log.w("RemoteDownload", "清理下载缓存失败");
        }
    }

    private static boolean empty(ContentResolver resolver, Uri destination) throws IOException {
        return read(resolver, destination, in -> in.read() < 0);
    }

    private interface DocumentRead<T> { T read(InputStream in) throws IOException; }

    private static <T> T read(ContentResolver resolver, Uri destination, DocumentRead<T> operation) throws IOException {
        try (AssetFileDescriptor descriptor = open(resolver, destination, "r");
             InputStream in = descriptor.createInputStream();
             var abort = FileStore.abortRead(in)) {
            Tasks.Progress.check();
            T result = operation.read(in);
            Tasks.Progress.check();
            return result;
        }
    }

    private static AssetFileDescriptor open(ContentResolver resolver, Uri destination, String mode) throws IOException {
        var signal = new CancellationSignal();
        try (var abort = Tasks.Progress.abortWith(signal::cancel)) {
            Tasks.Progress.check();
            AssetFileDescriptor descriptor = resolver.openAssetFileDescriptor(destination, mode, signal);
            if (descriptor == null) throw new IOException(mode.equals("r") ? "无法读取下载目标" : "无法写入下载目标");
            return descriptor;
        }
    }

    static final class RetainedDestination extends IOException {
        RetainedDestination(Exception cause) {
            super("下载未完成，已保留目标文件，请检查保存位置。"
                    + (cause.getMessage() == null ? "" : "\n" + cause.getMessage()), cause);
        }
    }

    private RemoteDownload() { }
}
