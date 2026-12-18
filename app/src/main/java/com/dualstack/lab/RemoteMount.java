package com.dualstack.lab;

import android.content.Context;
import android.net.Uri;
import java.io.*;
import java.nio.file.Files;
import java.security.DigestOutputStream;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Only the opaque session ID crosses the Activity boundary. */
final class RemoteMount {
    /** The UI needs the exact recovery path. Only the fixed advice belongs in exported logs. */
    static final class UnfinishedUpload extends IOException {
        final String advice;
        private UnfinishedUpload(String message, String advice, Exception cause) {
            super(message, cause);
            this.advice = advice;
        }
    }
    private static final Map<String,RemoteMount> sessions=new ConcurrentHashMap<>();
    final RemoteStorage client;
    final String name,profileId,id=UUID.randomUUID().toString();
    private RemoteMount(RemoteStorage client,String name,String profileId){this.client=client;this.name=name;this.profileId=profileId;}
    static Uri attach(RemoteStorage client,String label,List<String> path)throws IOException{
        return attach(client,label,path,null);
    }
    static Uri attach(RemoteStorage client,String label,List<String> path,String profileId)throws IOException{
        RemoteMount m=new RemoteMount(client,label,profileId);Uri uri=m.uri(path);sessions.put(m.id,m);return uri;
    }
    static boolean bookmark(Uri uri){return uri!=null&&"netplace".equals(uri.getScheme());}
    static String bookmarkKey(FileStore.Node node)throws IOException{
        if(!owns(node.uri))throw new IOException("请在远程归档的上级目录保存书签组");
        String profile=get(node.uri).profileId;
        if(profile==null)throw new IOException("请重新登录并保存服务器");
        return node.uri.buildUpon().scheme("netplace").authority(profile).build().toString();
    }
    static void validateBookmark(Uri uri)throws IOException{
        if(!bookmark(uri)||uri.getAuthority()==null||!uri.getAuthority().matches("[0-9a-f]{64}")
                ||uri.getQuery()!=null||uri.getFragment()!=null)throw new IOException("网络目录书签无效");
        for(var part:uri.getPathSegments())RemoteStorage.component(part);
    }
    static RemoteMount connected(Set<String> owned,String profile){
        for(String id:owned){RemoteMount m=sessions.get(id);if(m!=null&&profile.equals(m.profileId)&&!m.client.reconnectRequired())return m;}
        return null;
    }
    static boolean owns(Uri uri){return uri!=null&&"netpane".equals(uri.getScheme());}
    static boolean isRemote(FileStore.Node node){
        return sessionId(node)!=null;
    }
    static String sessionId(FileStore.Node node){
        while(node!=null&&node.container!=null)node=node.container;
        return node!=null&&owns(node.uri)?node.uri.getAuthority():null;
    }
    private static RemoteMount lookup(Uri uri) {
        String id = owns(uri) ? uri.getAuthority() : null;
        return id == null ? null : sessions.get(id);
    }
    static RemoteMount get(Uri uri)throws IOException{
        RemoteMount m=lookup(uri);if(m==null)throw new IOException("网络会话已结束，请重新连接");return m;
    }
    static void close(String id){RemoteMount m=sessions.remove(id);if(m!=null)Tasks.CONTROL.execute(()->{try{m.client.close();}catch(Exception ignored){}});}
    Uri uri(List<String> path)throws IOException{Uri.Builder b=new Uri.Builder().scheme("netpane").authority(id);for(String part:path)b.appendPath(RemoteStorage.component(part));return b.build();}
    static String display(Uri uri){RemoteMount m=lookup(uri);return (m==null?"网络存储":m.name)+"/"+String.join("/",uri.getPathSegments());}
    private FileStore.Node node(List<String> path,boolean directory,long size)throws IOException{
        return node(path,directory,size,0);
    }
    private FileStore.Node node(List<String> path,boolean directory,long size,long modified)throws IOException{
        return new FileStore.Node(path.isEmpty()?name:path.get(path.size()-1),null,uri(path),directory,false,size,modified);
    }
    static FileStore.Node parent(FileStore.Node n){
        List<String> p=n.uri.getPathSegments();if(p.isEmpty())return null;
        try{return get(n.uri).node(p.subList(0,p.size()-1),true,0);}catch(IOException e){return null;}
    }
    private interface Job<T>{T run()throws Exception;}
    FileStore.Node create(Uri parent,String name,boolean directory)throws IOException{return call(()->{
        var path=RemoteStorage.child(parent.getPathSegments(),name);
        if(directory)client.mkdir(path);
        else client.upload(path,new ByteArrayInputStream(new byte[0]),0);
        return node(path,directory,0);
    });}
    FileStore.Node rename(FileStore.Node source,String name)throws IOException{return call(()->{
        var path=source.uri.getPathSegments();
        if(source.directory||path.isEmpty())throw new IOException("网络目录只支持重命名单个普通文件");
        var target=RemoteStorage.child(path.subList(0,path.size()-1),name);
        if(path.equals(target))return source;
        client.renameFile(path,target);return node(target,false,source.size,source.modified);
    });}
    private synchronized <T>T call(Job<T> job)throws IOException{
        try{Tasks.Progress.check();return job.run();}catch(IOException e){throw e;}catch(Exception e){throw new IOException(Objects.toString(e.getMessage(),"网络操作失败"),e);}
    }
    List<FileStore.Node> list(Uri uri)throws IOException{return call(()->{
        List<String> path=uri.getPathSegments();List<FileStore.Node> out=new ArrayList<>();
        for(var entry:client.list(path))out.add(node(RemoteStorage.child(path,entry.name()),entry.directory(),entry.size(),entry.modified()));return out;
    });}
    FileStore.Node stat(Uri uri)throws IOException{
        var path=uri.getPathSegments();if(path.isEmpty())return node(path,true,0);
        for(var n:list(uri(path.subList(0,path.size()-1))))if(n.uri.equals(uri))return n;
        throw new FileNotFoundException(display(uri));
    }
    void downloadTo(Context c,FileStore.Node source,File file,java.util.function.BooleanSupplier cancelled)throws IOException{
        call(()->{
            var path=source.uri.getPathSegments();
            long expected=client instanceof RemoteStorage.Sftp ssh?ssh.version(path).size():source.size;
            try(var phase=Tasks.Progress.stage("下载远程文件");OutputStream out=new FilterOutputStream(Files.newOutputStream(file.toPath())){
                @Override public void write(byte[] bytes,int off,int len)throws IOException{
                    TextDiff.check(cancelled);this.out.write(bytes,off,len);
                }
                @Override public void write(int value)throws IOException{TextDiff.check(cancelled);this.out.write(value);}
            }){
                TextDiff.check(cancelled);
                Tasks.Progress.budget("下载传输",expected);
                if(client instanceof RemoteStorage.Sftp ssh)SftpCheckpoint.download(c,ssh,path,out);
                else client.download(path,out);
            }
            TextDiff.check(cancelled);
            Tasks.Progress.check();
            if(expected>=0&&file.length()!=expected)throw new IOException("远程文件大小已变化，请刷新目录后重试");
            return null;
        });
    }
    InputStream read(Context c,FileStore.Node source)throws IOException{
        File tmp=File.createTempFile("network-read-", ".part", c.getCacheDir());
        try {
            downloadTo(c,source,tmp,()->false);
            FileInputStream in=new FileInputStream(tmp);
            try{Files.delete(tmp.toPath());}catch(IOException e){in.close();throw e;}
            return in;
        }finally{tmp.delete();}
    }
    String identity(FileStore.Node n)throws IOException{return call(()->{
        if(n.directory)return n.key();
        var digest=FileStore.sha256Digest();
        try(var phase=Tasks.Progress.stage("校验远程内容");var out=new DigestOutputStream(new OutputStream(){public void write(int b){}public void write(byte[] b,int o,int l){}},digest)){client.download(n.uri.getPathSegments(),out);}
        return FileStore.hexDigest(digest.digest());
    });}
    String checkedDigest(FileStore.Node listed) throws IOException {
        return call(() -> {
            String before = logRevision(listed);
            String sha = identity(listed);
            FileStore.Node current = client instanceof RemoteStorage.Sftp ? listed : stat(listed.uri);
            if (!before.equals(logRevision(current)) || current.directory)
                throw new IOException("校验期间远程文件已变化：" + listed.name);
            return sha;
        });
    }
    String logRevision(FileStore.Node node)throws IOException{return call(()->client instanceof RemoteStorage.Sftp ssh
            ?ssh.version(node.uri.getPathSegments()).toString():node.size+":"+node.modified);}
    LogReaderActivity.Page logPage(FileStore.Node node,long end,String revision)throws IOException{return call(()->{
        if(!(client instanceof RemoteStorage.Sftp ssh))return null;
        var parts=node.uri.getPathSegments();
        return LogReaderActivity.window(ssh.version(parts).size(),end,revision,(offset,length)->{
            try(InputStream in=ssh.stream(parts,offset)){return FileStore.readBytes(in,length);}
            catch(Exception e){throw new IOException("无法读取远程日志片段",e);}
        });
    });}
    FileStore.Node upload(FileStore store,FileStore.Node source,FileStore.Node parent,String name,FileStore.Node overwrite,String expected)throws IOException{
        return call(()->{
            var path=RemoteStorage.child(parent.uri.getPathSegments(),name);
            if (overwrite == null) {
                if (source.directory) return uploadDirectory(store, source, path, false);
                uploadFile(store, source, path);
                return node(path, false, source.size);
            }
            // The backup is hashed immediately before publication. Avoid downloading
            // the same file again both here and in the plan preflight.
            if (expected == null) throw new IOException("缺少远程文件确认信息");
            FileStore.Node current = stat(overwrite.uri);
            if (current.directory || (current.size >= 0 && overwrite.size >= 0 && current.size != overwrite.size)
                    || (current.modified > 0 && overwrite.modified > 0 && current.modified != overwrite.modified))
                throw new IOException("远程目标已变化，请重新选择");
            List<String> stage=RemoteStorage.child(parent.uri.getPathSegments(),".upload-"+UUID.randomUUID());
            List<String> backup=RemoteStorage.child(parent.uri.getPathSegments(),".backup-"+UUID.randomUUID());
            boolean staged=false,backed=false,published=false;
            try {
                uploadFile(store,source,stage);staged=true;
                TransferLog.stage("备份远程目标");
                client.renameFile(path,backup);backed=true;
                TransferLog.stage("核对远程备份");
                if(!expected.equals(identity(node(backup,false,overwrite.size))))throw new IOException("替换期间远程目标已变化");
                TransferLog.stage("提交远程文件");
                client.renameFile(stage,path);published=true;staged=false;
                TransferLog.stage("清理远程备份");
                client.deleteFile(backup);backed=false;return node(path,false,source.size);
            }catch(Exception failure){
                // Cancellation belongs to the transfer, never to rollback. All clients
                // must refuse a rename over a newly arrived file at the old path.
                if (backed && !published) try {
                    rollback(() -> client.renameFile(backup, path));
                    backed = false;
                } catch (IOException restore) { failure.addSuppressed(restore); }
                boolean leftover = false;
                if (staged) try { rollback(() -> client.deleteFile(stage)); }
                catch (IOException cleanup) { failure.addSuppressed(cleanup); leftover = true; }
                if (backed || leftover) {
                    String message = published ? "新文件已发布，请核对远程目录" : "远程替换未完成，请核对远程目录";
                    if (backed) message += "\n原文件备份位置 " + String.join("/", backup);
                    if (leftover) message += "\n待清理的临时文件 " + String.join("/", stage);
                    throw new UnfinishedUpload(message, backed
                            ? "原文件备份仍在远程目录，请核对备份和目标文件。"
                            : "远程目录仍有临时文件，请核对后清理。", failure);
                }
                throw failure;
            }
        });
    }
    private interface Recovery { void run() throws Exception; }
    private static void rollback(Recovery action) throws IOException {
        Tasks.Progress.cleanup(() -> {
            try { action.run(); }
            catch (IOException e) { throw e; }
            catch (Exception e) { throw new IOException("远程恢复失败", e); }
        });
    }
    private static final class UploadCount {
        int files;
        String last;
        void confirm(List<String> path) { files++; last = String.join("/", path); }
    }
    static String uploadMarker(FileStore.Node source) {
        String key = source.file == null ? source.key() : source.file.getAbsolutePath();
        return "UPLOAD-INCOMPLETE-" + UUID.nameUUIDFromBytes(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)) + ".partial";
    }
    private static final byte[] MARKER_CONTENT = "DualStackLab directory upload v1\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    private Map<String, RemoteStorage.Entry> children(List<String> path) throws Exception {
        Map<String, RemoteStorage.Entry> result = new HashMap<>();
        for (var child : client.list(path)) result.put(child.name(), child);
        return result;
    }
    private boolean hasMarker(List<String> path, String name) throws Exception {
        RemoteStorage.Entry marker = children(path).get(name);
        if (marker == null || marker.directory() || (marker.size() >= 0 && marker.size() != MARKER_CONTENT.length)) return false;
        return identity(node(RemoteStorage.child(path, name), false, MARKER_CONTENT.length))
                .equals(FileStore.hexDigest(FileStore.sha256Digest().digest(MARKER_CONTENT)));
    }
    boolean canResume(FileStore.Node source, FileStore.Node target) throws IOException {
        return call(() -> hasMarker(target.uri.getPathSegments(), uploadMarker(source)));
    }
    FileStore.Node resume(FileStore store, FileStore.Node source, FileStore.Node target) throws IOException {
        return call(() -> uploadDirectory(store, source, target.uri.getPathSegments(), true));
    }
    private FileStore.Node uploadDirectory(FileStore store, FileStore.Node source, List<String> path,
                                           boolean resume) throws Exception {
        String marker = uploadMarker(source);
        List<String> markerPath = RemoteStorage.child(path, marker);
        checkUploadType(source);
        if (resume) {
            if (!hasMarker(path, marker)) throw new IOException("上传标记已变化，请刷新目录");
        } else {
            client.mkdir(path);
        }
        UploadCount completed = new UploadCount();
        try {
            if (!resume) client.upload(markerPath, new ByteArrayInputStream(MARKER_CONTENT), MARKER_CONTENT.length);
            uploadChildren(store, source, path, marker, resume, new HashSet<>(), completed);
            Tasks.Progress.check();
            if (!hasMarker(path, marker)) throw new IOException("上传标记已变化");
            client.deleteFile(markerPath);
            return node(path, true, 0);
        } catch (Exception failure) {
            throw new UnfinishedUpload("目录上传未完成：" + display(uri(path)) + "\n本次已上传或确认 " + completed.files + " 个文件。"
                    + (completed.last == null ? "" : "\n最后确认：" + completed.last) + "\n重新复制时可选择“继续未完成的上传”；若标记未建立，请选择合并目录。另存的目录可打开后再次复制原目录。\n"
                    + Objects.toString(failure.getMessage(), "网络操作失败"),
                    "目录上传未完成，已上传或确认 " + completed.files + " 个文件，请检查远程目录。", failure);
        }
    }
    private void uploadChildren(FileStore store, FileStore.Node source, List<String> path, String marker,
                                boolean resume, Set<String> seen, UploadCount completed) throws Exception {
        Tasks.Progress.check();
        String id = source.directoryIdentity == null ? source.key() : source.directoryIdentity;
        if (seen.size() >= 128 || !seen.add(id)) throw new IOException("目录循环或层级过深：" + source.path());
        var local = store.list(source);
        Tasks.Progress.discovered(source, local);
        Map<String, RemoteStorage.Entry> existing = resume ? children(path) : new HashMap<>();
        if (marker != null) existing.remove(marker);
        for (var child : local) {
            Tasks.Progress.check();
            if (child.name.equals(marker)) throw new IOException("来源含同名上传标记，请重命名：" + marker);
            var target = RemoteStorage.child(path, child.name);
            var prior = existing.remove(child.name);
            if (child.directory || prior != null) checkUploadType(child);
            if (prior != null && prior.directory() != child.directory) throw new IOException("目标类型已变化：" + display(uri(target)));
            if (child.directory) {
                if (prior == null) client.mkdir(target);
                uploadChildren(store, child, target, null, prior != null, seen, completed);
            } else {
                if (prior == null) uploadFile(store, child, target);
                else try (InputStream in = store.read(child)) {
                    if ((child.size >= 0 && prior.size() >= 0 && child.size != prior.size()) ||
                            !FileStore.digest(in).equals(identity(node(target, false, prior.size()))))
                        throw new IOException("同名文件内容不同，请处理冲突后继续：" + display(uri(target)));
                }
                completed.confirm(target);
            }
        }
        if (!existing.isEmpty()) throw new IOException("目标目录有来源之外的文件，请核对：" + display(uri(path)));
        seen.remove(id);
    }
    private void uploadFile(FileStore store, FileStore.Node source, List<String> path) throws Exception {
        checkUploadType(source);
        Tasks.Progress.step(source.name);
        try (InputStream in = store.read(source)) { client.upload(path, in, source.size); }
    }
    private static void checkUploadType(FileStore.Node source) throws Exception {
        if(source.file!=null){
            int mode=source.root?Integer.parseUnsignedInt(RootDirectoryReader.stat(source.path(),"%f",false),16)
                    :android.system.Os.lstat(source.path()).st_mode;
            if(!(source.directory?android.system.OsConstants.S_ISDIR(mode):android.system.OsConstants.S_ISREG(mode)))
                throw new IOException("远程复制仅支持普通文件和目录："+source.name);
        }
    }
}
