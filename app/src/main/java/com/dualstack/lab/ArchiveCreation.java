package com.dualstack.lab;

import android.content.Context;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Builds privately, checks all destination names, then publishes the final ZIP volume last. */
final class ArchiveCreation {
    record Options(String name, String format, int level, long splitSize, boolean separately,
                   boolean removeSources, boolean otherPane) {
        String outputName(FileStore.Node source) {
            return separately ? source.name + (level == ArchiveOps.APK_MODE ? ".apk" : "." + format) : name;
        }
    }

    /** Preflight the whole selection before a verified result may remove even the first source. */
    static List<FileStore.Node> run(FileStore store, List<FileStore.Node> sources, FileStore.Node destination,
            Options options, char[] password, java.util.function.Consumer<FileStore.Node> retained) throws IOException {
        try {
            if (destination == null || !destination.directory) throw new IOException("请选择可写入的目标目录");
            if (!options.separately()) return List.of(create(store.context(), store, sources, destination, options.name(),
                    options.format(), password, options.level(), options.splitSize(), options.removeSources(), retained));
            if (sources.isEmpty()) throw new IOException("没有选中文件");
            Set<String> occupied = new HashSet<>();
            for (String old : store.listNames(destination)) {
                String lower = old.toLowerCase(Locale.ROOT);
                occupied.add(lower);
                if (options.splitSize() <= 0) continue;
                int dot = lower.lastIndexOf('.');
                if (dot < 0) continue;
                String suffix = lower.substring(dot + 1);
                if (suffix.matches("z[0-9]{2,}")) occupied.add(lower.substring(0, dot) + ".zip");
                if (ArchiveFormats.splitSevenZ(new File(old))) occupied.add(lower.substring(0, dot));
            }
            for (FileStore.Node source : sources) {
                Tasks.Progress.check();
                String name = options.outputName(source);
                FileStore.checkName(name);
                String key = name.toLowerCase(Locale.ROOT);
                if (!occupied.add(key))
                    throw new IOException("同名文件或分卷已存在：" + name);
                if (source.directory && ArchiveFormats.streamFormat(options.format()))
                    throw new IOException("此格式不能压缩文件夹");
                store.checkCopy(source, destination);
                if (options.removeSources()) FileStore.checkRemoval(source);
            }
            List<FileStore.Node> outputs = new ArrayList<>();
            for (FileStore.Node source : sources) {
                Tasks.Progress.check();
                try {
                    outputs.add(create(store.context(), store, List.of(source), destination, options.outputName(source),
                            options.format(), password, options.level(), options.splitSize(), options.removeSources(), retained));
                } catch (Tasks.CancelledException e) {
                    throw e;
                } catch (IOException e) {
                    throw new IOException(source.name + " 压缩未完成（此前已完成 " + outputs.size() + "/" + sources.size()
                            + "）：" + e.getMessage(), e);
                }
            }
            return outputs;
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    static FileStore.Node create(Context context,FileStore store,List<FileStore.Node> sources,FileStore.Node destination,
            String name,String format,char[] password,int level,long splitSize,boolean removeSources)throws IOException {
        return create(context,store,sources,destination,name,format,password,level,splitSize,removeSources,null);
    }
    static FileStore.Node create(Context context,FileStore store,List<FileStore.Node> sources,FileStore.Node destination,
            String name,String format,char[] password,int level,long splitSize,boolean removeSources,
            java.util.function.Consumer<FileStore.Node> retained)throws IOException {
        FileStore.checkName(name);if(sources.isEmpty())throw new IOException("没有选中文件");
        if (splitSize > 0 && ((!format.equals("zip") && !format.equals("7z")) || destination.container != null))
            throw new IOException("ZIP / 7Z 分卷请保存到普通目录");
        if (!name.toLowerCase(Locale.ROOT).endsWith("." + format)
                && !(level == ArchiveOps.APK_MODE && format.equals("zip") && name.toLowerCase(Locale.ROOT).endsWith(".apk")))
            throw new IOException("文件名需以 ." + format + " 结尾");
        for(FileStore.Node source:sources)store.checkCopy(source,destination);
        Map<FileStore.Node,FileStore.OutputVersion> versions=new LinkedHashMap<>();
        FileStore.MoveMembers members=store.new MoveMembers();
        Map<String,List<FileStore.Node>> archiveGroups=new LinkedHashMap<>();
        Map<String,String> archiveRevisions=new HashMap<>();
        if(removeSources){
            Tasks.Progress.phase("核对来源");
            for(var source:sources){
                FileStore.checkRemoval(source);
                if(source.container!=null){
                    String key=source.container.key();
                    if(!archiveGroups.containsKey(key))archiveRevisions.put(key,store.fingerprint(source.container));
                    archiveGroups.computeIfAbsent(key,ignored->new ArrayList<>()).add(source);
                }
                versions.put(source,store.outputVersion(source));
            }
        }
        File folder=Files.createTempDirectory(context.getCacheDir().toPath(),"archive-create-").toFile();
        File archive=new File(folder,name);
        FileStore.CopyLedger ledger=store.new CopyLedger();boolean complete=false;
        List<String> publishedRemote=new ArrayList<>();
        try{
            Tasks.Progress.phase("压缩文件");
            List<File> parts;
            if(splitSize>0 && format.equals("zip"))parts=ArchiveOps.packSplit(store,sources,archive,password,level,splitSize);
            else{ArchiveOps.pack(store,sources,archive,format,password,level);parts=List.of(archive);}
            if(removeSources){
                Tasks.Progress.phase("校验归档内容");
                for(var source:sources){
                    String entry=ArchiveFormats.single(archive)?ArchiveOps.list(archive,"").get(0).path():source.name+(source.directory?"/":"");
                    FileStore.Node packed=FileStore.archiveNode(FileStore.local(archive),entry,source.directory,source.size,source.modified);
                    if(!versions.get(source).content().equals(store.contentSignature(packed,new HashSet<>())))throw new IOException("归档内容校验不一致，来源保留："+source.name);
                    if(source.container==null)recordPackedMembers(store,members,source,packed);
                }
            }
            File main = archive;
            if (splitSize > 0 && format.equals("7z")) {
                parts = splitSevenZ(archive, splitSize);
                main = parts.get(0);
            }
            // A single local file is published with exclusive create. Do not list a large directory
            // again for every member of an individual compression job.
            boolean splitSeven = format.equals("7z") && splitSize > 0;
            Set<String> existing = parts.size() > 1 || splitSeven || destination.file == null
                    ? store.listNames(destination) : Collections.emptySet();
            if (splitSeven) {
                String prefix = name + ".";
                for (String existingName : existing)
                    if (existingName.startsWith(prefix) && existingName.substring(prefix.length()).matches("\\d{3,5}"))
                        throw new IOException("同名 7Z 分卷已存在：" + existingName);
            }
            for(File part:parts)if(existing.contains(part.getName()))throw new IOException("同名文件或分卷已存在："+part.getName());
            File mainPart = main;
            List<File> ordered=new ArrayList<>(parts);ordered.sort(Comparator.comparing((File f)->f.equals(mainPart)).thenComparing(File::getName));
            boolean remote=RemoteMount.owns(destination.uri);
            Map<FileStore.Node,String> outputDigests=new LinkedHashMap<>();FileStore.Node result=null;
            Tasks.Progress.phase("保存压缩文件");
            for(File part:ordered){
                Tasks.Progress.check();
                FileStore.Node out;
                String expected=null;
                if(removeSources||!remote)try(InputStream input=new BufferedInputStream(new FileInputStream(part))){expected=FileStore.digest(input);}
                if(remote){
                    out=RemoteMount.get(destination.uri).upload(store,FileStore.local(part),destination,part.getName(),null,null);
                    publishedRemote.add(out.name);
                }else{
                    out=store.publishArchivePart(destination,part,ledger,expected);
                }
                if(removeSources)outputDigests.put(out,expected);
                if(part.equals(mainPart))result=out;
            }
            if(result==null)throw new IOException("缺少归档主文件");
            if(password.length>0&&result.file!=null)ArchiveOps.setPassword(result.file,password);
            Tasks.Progress.check();complete=true;
            if(removeSources){
                try{
                    for(var source:sources)if(!versions.get(source).equals(store.outputVersion(source)))throw new IOException("来源发生变化："+source.name);
                    Map<FileStore.Node, String> verifiedStamps = new HashMap<>();
                    ArchiveOps.ArchiveGuard published = () -> {
                        for (var output : outputDigests.entrySet()) {
                            Tasks.Progress.check();
                            FileStore.Node node = output.getKey();
                            String stamp = FileStore.stableLocalVersion(node);
                            if (stamp != null && stamp.equals(verifiedStamps.get(node))) continue;
                            try (InputStream input = store.read(node)) {
                                if (!output.getValue().equals(FileStore.digest(input))
                                        || !Objects.equals(stamp, FileStore.stableLocalVersion(node)))
                                    throw new IOException("目标归档或分卷已变化，来源保留：" + node.name);
                            }
                            if (stamp != null) verifiedStamps.put(node, stamp);
                        }
                    };
                    published.verify();
                    Tasks.Progress.phase("删除已校验来源");
                    members.remove(retained, published);
                    for(var group:archiveGroups.entrySet()){
                        var entries=group.getValue();
                        store.removeArchiveEntries(entries.get(0).container,entries,archiveRevisions.get(group.getKey()), published);
                    }
                }catch(IOException error){throw new IOException("压缩包已保存；部分或全部来源未删除："+error.getMessage(),error);}
            }
            return result;
        }catch(IOException|RuntimeException error){
            if(!complete){
                Tasks.Progress.cleanup(()->ledger.rollback(error));
                if(!publishedRemote.isEmpty())throw new IOException("保存未全部完成，服务器已接收："+String.join("、",publishedRemote)+"。"+error.getMessage(),error);
            }
            throw error;
        }
        finally{
            ArchiveOps.clearPassword(archive);ArchiveOps.forget(archive);
            try(var paths=Files.walk(folder.toPath())){for(Path path:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(path);}
            catch(IOException|RuntimeException cleanup){android.util.Log.w("ArchiveCreation","清理压缩临时文件失败",cleanup);}
        }
    }
    private static void recordPackedMembers(FileStore store,FileStore.MoveMembers members,FileStore.Node source,FileStore.Node packed)throws IOException {
        FileStore.checkRemoval(source);
        members.record(source,packed);
        if(!packed.directory)return;
        Map<String,FileStore.Node> children=new HashMap<>();
        for(var child:store.list(source))children.put(child.name,child);
        for(var entry:store.list(packed)){
            Tasks.Progress.check();
            var child=children.get(entry.name);
            if(child==null||child.directory!=entry.directory)throw new IOException("来源发生变化："+entry.name);
            recordPackedMembers(store,members,child,entry);
        }
    }
    static List<File> splitSevenZ(File archive, long partSize) throws IOException {
        if (partSize <= 0 || (archive.length() - 1) / partSize >= 1024) throw new IOException("分卷大小过小或超过 1024 卷");
        List<File> volumes = new ArrayList<>();
        byte[] buffer = new byte[128 * 1024];
        long remaining = archive.length();
        try (InputStream input = new BufferedInputStream(new FileInputStream(archive))) {
            for (int index = 1; remaining > 0; index++) {
                File volume = new File(archive.getParentFile(), archive.getName() + String.format(Locale.ROOT, ".%03d", index));
                volumes.add(volume);
                long length = Math.min(partSize, remaining);
                try (OutputStream output = Files.newOutputStream(volume.toPath(), StandardOpenOption.CREATE_NEW)) {
                    for (long left = length; left > 0;) {
                        Tasks.Progress.check();
                        int read = input.read(buffer, 0, (int) Math.min(left, buffer.length));
                        if (read < 0) throw new EOFException("7Z 分卷内容不完整");
                        output.write(buffer, 0, read);
                        left -= read;
                    }
                }
                remaining -= length;
            }
        }
        if (volumes.isEmpty()) throw new IOException("7Z 归档为空");
        return volumes;
    }
    private ArchiveCreation(){}
}
