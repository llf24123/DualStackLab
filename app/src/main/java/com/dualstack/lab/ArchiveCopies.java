package com.dualstack.lab;

import java.io.*;
import java.util.*;
import java.util.function.BooleanSupplier;

/** A private archive copy includes all ZIP volumes, with each source checked after copying. */
final class ArchiveCopies {
    interface Validation { void run() throws IOException; }

    static String copy(FileStore store, FileStore.Node source, File destination, BooleanSupplier cancelled) throws IOException {
        return copy(store, source, destination, cancelled, () -> {});
    }
    static String copy(FileStore store, FileStore.Node source, File destination, BooleanSupplier cancelled,
                       Validation validate) throws IOException {
        if (RemoteMount.owns(source.uri)) {
            String digest = copyRemote(store, source, destination, cancelled, true, validate);
            return digest + ":" + digest;
        }
        if (source.file != null && source.container == null && !source.root
                && android.os.Build.VERSION.SDK_INT >= 27 && source.file.isFile() && source.file.canRead()
                && !java.nio.file.Files.isSymbolicLink(source.file.toPath()) && !ArchiveOps.isSplitZip(source.file)) {
            FileStore.Node current = FileStore.local(source.file);
            String precise = PropertyChecksums.regularIdentity(current);
            String identity = store.identity(RootAccess.automatic(source));
            var digest = FileStore.sha256Digest();
            try (InputStream in = PropertyChecksums.openLocal(current, precise);
                 OutputStream out = new java.security.DigestOutputStream(new FileOutputStream(destination), digest)) {
                transfer(in, out, cancelled);
            }
            ArchiveOps.copyPassword(source.file, destination);
            validate.run();
            if (!precise.equals(PropertyChecksums.regularIdentity(current)) || ArchiveOps.isSplitZip(destination))
                throw new IOException("读取期间归档已变化：" + source.name);
            return identity + ":" + FileStore.hexDigest(digest.digest());
        }
        Map<FileStore.Node,String> revisions=new LinkedHashMap<>();
        revisions.put(source,store.fingerprint(source));
        transfer(store,source,destination,cancelled);
        if(source.file!=null)ArchiveOps.copyPassword(source.file,destination);
        if(ArchiveOps.isSplitZip(destination)) {
            FileStore.Node parent=store.parent(source);
            if(parent==null)throw new IOException("无法定位 ZIP 分卷所在目录");
            Map<String,FileStore.Node> siblings=new HashMap<>();
            for(FileStore.Node sibling:store.list(parent))siblings.put(sibling.name,sibling);
            List<File> parts;
            try(net.lingala.zip4j.ZipFile zip=new net.lingala.zip4j.ZipFile(destination)){parts=zip.getSplitZipFiles();}
            for(File part:parts)if(!part.equals(destination)) {
                TextDiff.check(cancelled);FileStore.Node sibling=siblings.get(part.getName());
                if(sibling==null||sibling.directory)throw new IOException("缺少 ZIP 分卷："+part.getName());
                revisions.put(sibling,store.fingerprint(sibling));
            }
            for(File part:parts)if(!part.equals(destination))transfer(store,siblings.get(part.getName()),part,cancelled);
        }
        validate.run();
        for(var entry:revisions.entrySet()) {
            TextDiff.check(cancelled);
            if(!entry.getValue().equals(store.fingerprint(entry.getKey())))throw new IOException("读取期间归档或分卷已变化，请刷新后重试："+entry.getKey().name);
        }
        return revisions.get(source);
    }
    static void copyForComparison(FileStore store,FileStore.Node source,File destination,BooleanSupplier cancelled)throws IOException {
        if(!RemoteMount.owns(source.uri)){
            copy(store,source,destination,cancelled);
            return;
        }
        copyRemote(store, source, destination, cancelled, false, () -> {});
    }
    private static String copyRemote(FileStore store, FileStore.Node source, File destination,
                                     BooleanSupplier cancelled, boolean verifyContent, Validation validate) throws IOException {
        RemoteMount mount=RemoteMount.get(source.uri);
        FileStore.Node parent=store.parent(source);
        if(parent==null)throw new IOException("无法定位归档所在目录");
        Map<String,FileStore.Node> before=entries(store,parent);
        FileStore.Node current=before.get(source.name);
        if(current==null||current.directory)throw new IOException("归档已移动或删除："+source.name);
        List<FileStore.Node> copied=new ArrayList<>();
        mount.downloadTo(store.context(),current,destination,cancelled);
        copied.add(current);
        if(ArchiveOps.isSplitZip(destination)) {
            try(net.lingala.zip4j.ZipFile zip=new net.lingala.zip4j.ZipFile(destination)) {
                for(File part:zip.getSplitZipFiles())if(!part.equals(destination)){
                    FileStore.Node volume=before.get(part.getName());
                    if(volume==null||volume.directory)throw new IOException("缺少 ZIP 分卷："+part.getName());
                    mount.downloadTo(store.context(),volume,part,cancelled);
                    copied.add(volume);
                }
            }
        }
        validate.run();
        Map<String,FileStore.Node> after=entries(store,parent);
        String mainDigest = null;
        for(FileStore.Node file:copied){
            FileStore.Node latest=after.get(file.name);
            if(latest==null||latest.directory||latest.size!=file.size||latest.modified!=file.modified)
                throw new IOException("读取期间归档或分卷已变化，请刷新后重试："+file.name);
            if (verifyContent) {
                TextDiff.check(cancelled);
                File payload = file == current ? destination : new File(destination.getParentFile(), file.name);
                String digest;
                try (InputStream in = new FileInputStream(payload)) { digest = FileStore.digest(in); }
                if (!digest.equals(mount.checkedDigest(latest))) throw new IOException("读取期间远程归档已变化：" + file.name);
                if (file == current) mainDigest = digest;
            }
        }
        TextDiff.check(cancelled);
        return mainDigest;
    }
    private static Map<String,FileStore.Node> entries(FileStore store,FileStore.Node parent)throws IOException {
        Map<String,FileStore.Node> result=new HashMap<>();
        for(FileStore.Node node:store.list(parent))result.put(node.name,node);
        return result;
    }
    private static void transfer(FileStore store,FileStore.Node source,File destination,BooleanSupplier cancelled)throws IOException {
        try(InputStream in=store.read(source);OutputStream out=new FileOutputStream(destination)) {
            transfer(in, out, cancelled);
        }
    }
    private static void transfer(InputStream in, OutputStream out, BooleanSupplier cancelled) throws IOException {
        byte[] buffer = new byte[131072];
        int count;
        while ((count = in.read(buffer)) != -1) {
            TextDiff.check(cancelled); Tasks.Progress.check(); out.write(buffer, 0, count);
        }
        TextDiff.check(cancelled);
    }
    private ArchiveCopies(){}
}
