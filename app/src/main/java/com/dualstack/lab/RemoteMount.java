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
            if(overwrite==null){uploadTree(store,source,path,new HashSet<>(),0);return node(path,source.directory,source.size);}
            if(expected==null||!expected.equals(identity(overwrite)))throw new IOException("远程目标已变化，请重新选择");
            List<String> stage=RemoteStorage.child(parent.uri.getPathSegments(),".upload-"+UUID.randomUUID());
            List<String> backup=RemoteStorage.child(parent.uri.getPathSegments(),".backup-"+UUID.randomUUID());
            boolean staged=false,backed=false,published=false;
            try {
                uploadTree(store,source,stage,new HashSet<>(),0);staged=true;
                client.renameFile(path,backup);backed=true;
                if(!expected.equals(identity(node(backup,false,overwrite.size))))throw new IOException("替换期间远程目标已变化");
                client.renameFile(stage,path);published=true;staged=false;
                client.deleteFile(backup);backed=false;return node(path,false,source.size);
            }catch(Exception failure){
                if(backed&&!published)try{client.renameFile(backup,path);backed=false;}catch(Exception restore){failure.addSuppressed(restore);}
                if(backed)throw new IOException("请核对目标；原文件备份位于 "+String.join("/",backup),failure);
                throw failure;
            }finally{if(staged)try{client.deleteFile(stage);}catch(Exception ignored){}}
        });
    }
    private void uploadTree(FileStore store,FileStore.Node source,List<String> path,Set<String> seen,int depth)throws Exception{
        Tasks.Progress.check();Tasks.Progress.step(source.name);
        if(source.file!=null){
            int mode=source.root?Integer.parseUnsignedInt(RootDirectoryReader.stat(source.path(),"%f",false),16)
                    :android.system.Os.lstat(source.path()).st_mode;
            if(!(source.directory?android.system.OsConstants.S_ISDIR(mode):android.system.OsConstants.S_ISREG(mode)))
                throw new IOException("远程复制仅支持普通文件和目录："+source.name);
        }
        if(!source.directory){try(InputStream in=store.read(source)){client.upload(path,in,source.size);}return;}
        String identity=source.directoryIdentity!=null?source.directoryIdentity:source.key();
        if(depth>128||!seen.add(identity))throw new IOException("目录循环或层级过深："+source.path());
        client.mkdir(path);var children=store.list(source);Tasks.Progress.discovered(source,children);
        for(var child:children)uploadTree(store,child,RemoteStorage.child(path,child.name),seen,depth+1);
        seen.remove(identity);
    }
}
