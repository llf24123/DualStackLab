package com.dualstack.lab;

import android.app.*;
import android.provider.DocumentsContract.Document;
import java.io.*;
import java.util.*;

final class AccessDiagnostics {
    interface Operation<T>{T run()throws IOException;}
    static final class Failure extends IOException{
        final String stage;
        Failure(String stage,Exception cause){super(stage+"失败："+cause.getMessage(),cause);this.stage=stage;}
    }
    static <T>T at(String stage,Operation<T> operation)throws IOException{
        try{return operation.run();}
        catch(IOException|SecurityException error){
            if(error instanceof Failure||!denied(error))throw error;
            throw new Failure(stage,error);
        }
    }
    static boolean denied(Throwable error) {
        for(Throwable e=error;e!=null;e=e.getCause()){
            String msg=Objects.toString(e.getMessage(),"").toLowerCase(Locale.ROOT);
            if(e instanceof SecurityException||e instanceof java.nio.file.AccessDeniedException||msg.contains("permission")
                    ||msg.contains("eacces")||msg.contains("eperm")||msg.contains("read-only")||msg.contains("权限")||msg.contains("只读"))return true;
        }return false;
    }
    static void show(Activity a,FileStore store,FileStore.Node source,FileStore.Node target,Exception error,boolean move){
        Tasks.run(a,()->{
            StringBuilder out=new StringBuilder();
            for(Throwable cause=error;cause!=null;cause=cause.getCause())if(cause instanceof Failure failure){
                out.append("失败阶段　").append(failure.stage).append("\n");break;
            }
            if(error!=null)out.append("操作返回：").append(error.getMessage()).append("\n\n");
            out.append("读取来源　").append(describe(store,source,false)).append("\n").append(source.path());
            if(target!=null)out.append("\n\n写入目标　").append(describe(store,target,true)).append("\n").append(target.path());
            if(move){var parent=store.parent(source);out.append("\n\n移除来源　");
                if(source.uri!=null)out.append(flags(store,source,Document.FLAG_SUPPORTS_DELETE));
                else if(parent!=null)out.append(describe(store,parent,true));else out.append("来源未提供父目录");}
            return out.toString();
        },msg->MaterialDialogs.builder(a).setTitle("访问权限诊断").setMessage(msg).setPositiveButton("关闭",null).show());
    }
    static String describe(FileStore store,FileStore.Node selected,boolean write){
        try{
            var n=RootAccess.automatic(selected);String backend=n.container!=null?"归档":RemoteMount.owns(n.uri)?"网络存储":
                    DataDocumentsProvider.owns(n.uri)?"Shizuku":n.uri!=null?"系统目录授权":n.root?"ROOT":"普通文件访问";
            if(write){
                if(n.uri!=null&&!RemoteMount.owns(n.uri))return backend+" · "+flags(store,n,n.directory?Document.FLAG_DIR_SUPPORTS_CREATE:Document.FLAG_SUPPORTS_WRITE);
                if(n.file!=null&&!n.root)return backend+" · "+(n.file.canWrite()?"系统报告可写":"系统报告不可写");
                return backend+" · 写入由后端在实际操作时确认";
            }
            if(n.directory)store.listNames(n);
            else if(n.unixMode>=0&&!android.system.OsConstants.S_ISREG(n.unixMode))return backend+" · 特殊文件";
            else if(RemoteMount.owns(n.uri))return backend+" · "+store.document(n.uri).name;
            else try(InputStream in=store.read(n)){in.read();}
            return backend+" · 已验证可读";
        }catch(Exception e){return "检查失败："+Objects.toString(e.getMessage(),e.getClass().getSimpleName());}
    }
    private static String flags(FileStore store,FileStore.Node n,int bit){
        try(var c=store.context().getContentResolver().query(n.uri,new String[]{Document.COLUMN_FLAGS},null,null,null)){
            if(c==null||!c.moveToFirst()||c.isNull(0))return "提供方未返回权限信息";
            return (c.getInt(0)&bit)!=0?"提供方声明支持":"提供方未声明支持";
        }catch(Exception e){return Objects.toString(e.getMessage(),"授权不可用");}
    }
}
