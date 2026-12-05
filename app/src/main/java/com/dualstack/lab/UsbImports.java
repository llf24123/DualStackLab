package com.dualstack.lab;

import android.content.Context;
import java.io.*;
import java.util.*;
import org.json.*;

final class UsbImports {
    record Result(int imported,int unchanged){}
    private record Folder(FileStore.Node node,String relative){}
    static Result photos(FileStore store,FileStore.Node root,FileStore.Node target,String volume)throws Exception{
        store.validateCopy(root,target);
        File sourcePath=storagePath(root),targetPath=storagePath(target);
        if(sourcePath!=null&&targetPath!=null&&targetPath.getCanonicalFile().toPath().startsWith(sourcePath.getCanonicalFile().toPath()))
            throw new IOException("请选择照片来源目录以外的备份位置");
        var prefs=store.context().getSharedPreferences("usb-imports",Context.MODE_PRIVATE);
        String key=volume+"\n"+target.key();
        JSONObject manifest=new JSONObject(prefs.getString(key,"{}"));
        String name="U盘照片-"+volume.replaceAll("[^A-Za-z0-9_-]","_");
        FileStore.Node base=folder(store,target,name);
        Map<String,FileStore.Node> destinations=new HashMap<>();destinations.put("",base);
        int added=0,unchanged=0;
        var queue=new ArrayDeque<Folder>();queue.add(new Folder(root,""));Set<String> seen=new HashSet<>();
        int pending=0;
        try{while(!queue.isEmpty()){
            Folder dir=queue.removeFirst();
            if(!seen.add(dir.node.directoryIdentity==null?dir.node.key():dir.node.directoryIdentity))continue;
            Map<String,FileStore.Node> files=null;
            Map<String,Set<String>> names=new HashMap<>();
            for(var file:store.listForStats(dir.node)){
                Tasks.Progress.check();FileStore.checkName(file.name);String path=dir.relative+file.name;
                if(file.directory){if(path.split("/").length>128)throw new IOException("照片目录层级过深");queue.add(new Folder(file,path+"/"));continue;}
                if(!PreviewActivity.isImageName(file.name)||file.unixMode>=0&&!android.system.OsConstants.S_ISREG(file.unixMode))continue;
                String digest=hash(store,file);JSONObject old=manifest.optJSONObject(path);
                if(old!=null&&digest.equals(old.optString("hash"))&&matches(store,old.optString("key"),digest)){unchanged++;continue;}
                FileStore.Node parent=destinations.get(dir.relative);
                if(parent==null){
                    parent=base;String prefix="";
                    for(String part:dir.relative.split("/")){prefix+=part+"/";FileStore.Node child=destinations.get(prefix);
                        if(child==null){child=folder(store,parent,part);destinations.put(prefix,child);}parent=child;}
                }
                if(files==null){
                    files=new HashMap<>();
                    for(var child:store.list(parent))files.put(child.name,child);
                    names.put(parent.key(),new HashSet<>(files.keySet()));
                }
                FileStore.Node match=files.get(file.name);
                if(match!=null&&(match.directory||!digest.equals(hash(store,match))))match=null;
                if(match==null){
                    match=store.copy(file,parent,false,names);
                    if(!digest.equals(hash(store,match)))throw new IOException("导入校验失败："+path);
                    files.put(match.name,match);
                    added++;
                }else unchanged++;
                manifest.put(path,new JSONObject().put("key",match.key()).put("hash",digest));
                if(++pending==32){save(prefs,key,volume,manifest);pending=0;}
            }
        }}catch(Exception e){
            if(pending>0)try{save(prefs,key,volume,manifest);}catch(IOException failure){e.addSuppressed(failure);}
            throw e;
        }
        save(prefs,key,volume,manifest);
        return new Result(added,unchanged);
    }
    private static void save(android.content.SharedPreferences prefs,String key,String volume,JSONObject manifest)throws IOException{
        if(!prefs.edit().putString(key,manifest.toString()).putString("last:"+volume,key).commit())throw new IOException("导入记录保存失败");
    }
    private static File storagePath(FileStore.Node n){
        if(n.file!=null)return n.file;
        if(DataDocumentsProvider.owns(n.uri))return new File(DataDocumentsProvider.path(n.uri));
        if(n.uri==null||!"com.android.externalstorage.documents".equals(n.uri.getAuthority()))return null;
        String id=android.provider.DocumentsContract.getDocumentId(n.uri);
        int split=id.indexOf(':');if(split<=0)return null;
        String volume=id.substring(0,split);
        File base="primary".equalsIgnoreCase(volume)?android.os.Environment.getExternalStorageDirectory():new File("/storage",volume);
        return new File(base,id.substring(split+1));
    }
    static String verify(FileStore store,String volume)throws Exception{
        var p=store.context().getSharedPreferences("usb-imports",0);String key=p.getString("last:"+volume,null);
        if(key==null)throw new IOException("此设备还没有照片导入记录");
        JSONObject m=new JSONObject(p.getString(key,"{}"));int ok=0,bad=0;StringBuilder detail=new StringBuilder();
        for(Iterator<String> it=m.keys();it.hasNext();){Tasks.Progress.check();String path=it.next();var item=m.getJSONObject(path);
            if(matches(store,item.getString("key"),item.getString("hash")))ok++;
            else if(++bad<=50)detail.append("\n").append(path);}
        return "校验通过 "+ok+" 项，缺失、不可读或内容变化 "+bad+" 项"+detail;
    }
    private static boolean matches(FileStore store,String key,String digest){
        try{return digest.equals(hash(store,store.fromKey(key)));}catch(IOException e){return false;}
    }
    private static String hash(FileStore store,FileStore.Node n)throws IOException{try(InputStream in=store.read(n)){return FileStore.digest(in);}}
    private static FileStore.Node folder(FileStore store,FileStore.Node parent,String name)throws IOException{
        for(var child:store.list(parent))if(child.name.equals(name)){if(child.directory)return child;throw new IOException("同名文件占用了导入目录："+name);}
        return store.create(parent,name,true);
    }
}
