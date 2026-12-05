package com.dualstack.lab;

import android.content.Context;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Each complete block has a digest; an interrupted final block is discarded before resuming. */
final class SftpCheckpoint {
    static final int BLOCK=1024*1024;
    record Version(long size,long modified){}
    interface Source { Version version()throws Exception; InputStream open(long offset)throws Exception; }
    private static final Object[] locks=new Object[16];
    static{Arrays.setAll(locks,i->new Object());}
    static void download(Context context,RemoteStorage.Sftp ssh,List<String> path,OutputStream out)throws Exception{
        Version v=ssh.version(path);
        if(v.size()<4L*BLOCK){ssh.download(path,out);return;}
        try(var abort=Tasks.Progress.abortWith(ssh::closeSocket)){
            copy(context,ssh.checkpointScope+"\n"+new org.json.JSONArray(path),new Source(){
                public Version version()throws Exception{return ssh.version(path);}
                public InputStream open(long offset)throws Exception{return ssh.stream(path,offset);}
            },out);
        }
    }
    static void copy(Context c,String key,Source source,OutputStream target)throws Exception{
        Version version=source.version();
        String id=FileStore.hexDigest(FileStore.sha256Digest().digest((key+"\n"+version.size+"\n"+version.modified).getBytes(StandardCharsets.UTF_8)));
        synchronized(locks[(id.hashCode()&Integer.MAX_VALUE)%locks.length]){
            File dir=new File(c.getCacheDir(),"sftp-checkpoints");if(!dir.isDirectory()&&!dir.mkdirs()&&!dir.isDirectory())throw new IOException("无法创建续传缓存");
            long cutoff=System.currentTimeMillis()-7L*86400000;
            File[] old=dir.listFiles();if(old!=null)for(File f:old)if(f.lastModified()<cutoff&&!f.getName().startsWith(id))f.delete();
            File part=new File(dir,id+".part"),hashes=new File(dir,id+".blocks");byte[] block=new byte[BLOCK],expected=new byte[32];
            try(var file=new RandomAccessFile(part,"rw");var manifest=new RandomAccessFile(hashes,"rw")){
                long offset=0;
                while(offset+BLOCK<=Math.min(file.length(),version.size)&&manifest.getFilePointer()+32<=manifest.length()){
                    Tasks.Progress.check();file.readFully(block);manifest.readFully(expected);
                    if(!Arrays.equals(expected,FileStore.sha256Digest().digest(block)))break;
                    offset+=BLOCK;
                }
                if(offset>0){
                    // SFTP size and second-resolution mtime cannot establish content identity.
                    manifest.seek(0);
                    try(DataInputStream probe=new DataInputStream(source.open(0))){
                        for(long pos=0;pos<offset;pos+=BLOCK){
                            Tasks.Progress.check();
                            probe.readFully(block);
                            manifest.readFully(expected);
                            if(!Arrays.equals(expected,FileStore.sha256Digest().digest(block))){
                                offset=pos;
                                break;
                            }
                        }
                    }
                }
                file.setLength(offset);file.seek(offset);manifest.setLength(offset/BLOCK*32);manifest.seek(manifest.length());
                Tasks.Progress.bytes(offset);
                try(InputStream raw=source.open(offset);DataInputStream input=new DataInputStream(raw)){
                    while(offset<version.size){
                        Tasks.Progress.check();int n=(int)Math.min(BLOCK,version.size-offset);input.readFully(block,0,n);
                        file.write(block,0,n);if(n==BLOCK)manifest.write(FileStore.sha256Digest().digest(block));
                        offset+=n;Tasks.Progress.bytes(n);
                    }
                    if(input.read()!=-1)throw new IOException("远程文件长度已变化");
                }
                if(!version.equals(source.version())){manifest.setLength(0);file.setLength(0);throw new IOException("远程文件在传输期间已变化，请重试");}
                file.seek(0);int n;while((n=file.read(block))!=-1){Tasks.Progress.check();target.write(block,0,n);}
            }
            part.delete();hashes.delete();
        }
    }
}
