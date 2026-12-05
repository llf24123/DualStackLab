package com.dualstack.lab;

import android.content.*;
import android.database.Cursor;
import android.database.sqlite.*;
import java.io.*;
import java.util.*;

final class DirectoryTimeline extends SQLiteOpenHelper {
    record Snapshot(long id,long time,boolean hashes,long files,long bytes) {}
    record Pending(FileStore.Node directory,String prefix,int depth) {}
    DirectoryTimeline(Context c){super(c,"directory-timeline.db",null,1);}
    @Override public void onConfigure(SQLiteDatabase db){db.setForeignKeyConstraintsEnabled(true);}
    @Override public void onCreate(SQLiteDatabase db){
        db.execSQL("CREATE TABLE snapshot(id INTEGER PRIMARY KEY,root TEXT NOT NULL,time INTEGER,hashes INTEGER,files INTEGER,bytes INTEGER)");
        db.execSQL("CREATE INDEX timeline_root ON snapshot(root,id)");
        db.execSQL("CREATE TABLE member(snap INTEGER REFERENCES snapshot(id) ON DELETE CASCADE,path TEXT,dir INTEGER,size INTEGER,mtime INTEGER,hash TEXT,PRIMARY KEY(snap,path))");
    }
    @Override public void onUpgrade(SQLiteDatabase db,int oldVersion,int newVersion){throw new IllegalStateException();}
    List<Snapshot> list(String root){
        var out=new ArrayList<Snapshot>();
        try(Cursor c=getReadableDatabase().rawQuery("SELECT id,time,hashes,files,bytes FROM snapshot WHERE root=? ORDER BY id DESC",new String[]{root})){
            while(c.moveToNext())out.add(new Snapshot(c.getLong(0),c.getLong(1),c.getInt(2)!=0,c.getLong(3),c.getLong(4)));
        }return out;
    }
    long capture(FileStore store,FileStore.Node root,boolean hashes)throws IOException {
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{
            ContentValues header=new ContentValues();header.put("root",historyKey(root));header.put("time",System.currentTimeMillis());header.put("hashes",hashes);
            long id=db.insertOrThrow("snapshot",null,header),bytes=0,files=0;
            var pending=new ArrayDeque<Pending>();pending.add(new Pending(root,"",0));Set<String> seen=new HashSet<>();
            try(var insert=db.compileStatement("INSERT INTO member VALUES(?,?,?,?,?,?)")){
                while(!pending.isEmpty()){
                    Tasks.Progress.check();Pending dir=pending.removeFirst();
                    String identity=dir.directory.directoryIdentity!=null?dir.directory.directoryIdentity:dir.directory.key();
                    if(dir.depth>128||!seen.add(identity))throw new IOException("目录层级过深或重复："+dir.prefix);
                    for(var n:store.listForStats(dir.directory)){
                        Tasks.Progress.check();FileStore.checkName(n.name);String path=dir.prefix+n.name;
                        insert.clearBindings();insert.bindLong(1,id);insert.bindString(2,path);insert.bindLong(3,n.directory?1:0);
                        insert.bindLong(4,n.directory?0:n.size);insert.bindLong(5,n.modified);
                        if(n.directory)pending.add(new Pending(n,path+"/",dir.depth+1));
                        else{
                            files++;bytes+=Math.max(0,n.size);
                            if(hashes && (n.unixMode<0||android.system.OsConstants.S_ISREG(n.unixMode))){
                                String before=store.identity(n);
                                try(InputStream in=store.read(n)){insert.bindString(6,FileStore.digest(in));}
                                if(!before.equals(store.identity(n)))throw new IOException("扫描期间文件发生变化："+path);
                            }
                        }
                        insert.executeInsert();
                    }
                }
            }
            db.execSQL("UPDATE snapshot SET bytes=?,files=? WHERE id=?",new Object[]{bytes,files,id});
            Tasks.Progress.check();db.setTransactionSuccessful();return id;
        }finally{db.endTransaction();}
    }
    static String historyKey(FileStore.Node node)throws IOException{return RemoteMount.owns(node.uri)?RemoteMount.bookmarkKey(node):node.key();}
    void remove(long id){getWritableDatabase().delete("snapshot","id=?",new String[]{Long.toString(id)});}
    List<String> diff(long older,long newer){
        String sql="SELECT a.path, CASE WHEN b.path IS NULL THEN '删除' ELSE '修改' END, coalesce(b.size,0)-a.size FROM member a LEFT JOIN member b ON b.snap=? AND b.path=a.path WHERE a.snap=? AND (b.path IS NULL OR a.dir<>b.dir OR a.size<>b.size OR a.mtime<>b.mtime OR (a.hash IS NOT NULL AND b.hash IS NOT NULL AND a.hash<>b.hash)) UNION ALL SELECT b.path,'新增',b.size FROM member b LEFT JOIN member a ON a.snap=? AND a.path=b.path WHERE b.snap=? AND a.path IS NULL ORDER BY 1";
        String a=Long.toString(older),b=Long.toString(newer);List<String> out=new ArrayList<>();
        try(Cursor c=getReadableDatabase().rawQuery(sql,new String[]{b,a,a,b})){
            while(c.moveToNext()){long delta=c.getLong(2);out.add(c.getString(1)+"　"+c.getString(0)+(delta==0?"":"　"+(delta>0?"+":"−")+FileStore.size(Math.abs(delta))));}
        }return out;
    }
}
