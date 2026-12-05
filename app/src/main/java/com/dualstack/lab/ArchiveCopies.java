package com.dualstack.lab;

import java.io.*;
import java.util.*;
import java.util.function.BooleanSupplier;

/** A private archive copy includes all ZIP volumes, with each source checked after copying. */
final class ArchiveCopies {
    static String copy(FileStore store, FileStore.Node source, File destination, BooleanSupplier cancelled) throws IOException {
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
        Map<String,FileStore.Node> after=entries(store,parent);
        for(FileStore.Node file:copied){
            FileStore.Node latest=after.get(file.name);
            if(latest==null||latest.directory||latest.size!=file.size||latest.modified!=file.modified)
                throw new IOException("读取期间归档或分卷已变化，请刷新后重试："+file.name);
        }
        TextDiff.check(cancelled);
    }
    private static Map<String,FileStore.Node> entries(FileStore store,FileStore.Node parent)throws IOException {
        Map<String,FileStore.Node> result=new HashMap<>();
        for(FileStore.Node node:store.list(parent))result.put(node.name,node);
        return result;
    }
    private static void transfer(FileStore store,FileStore.Node source,File destination,BooleanSupplier cancelled)throws IOException {
        try(InputStream in=store.read(source);OutputStream out=new FileOutputStream(destination)) {
            byte[] buffer=new byte[131072];int count;
            while((count=in.read(buffer))!=-1){TextDiff.check(cancelled);Tasks.Progress.check();out.write(buffer,0,count);}
        }
    }
    private ArchiveCopies(){}
}
