package com.dualstack.lab;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

public class LogReaderActivity extends LabActivity {
    private static final int WINDOW=256*1024;
    record Page(long start,long end,long size,String revision,List<String> lines){}
    private final Handler handler=new Handler(Looper.getMainLooper());
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final Runnable poll=this::read;
    private Future<?> task;
    private int generation;
    private boolean live=true,visible;
    private long requested=-1;
    private Page page;
    private FileStore store;
    private ListView list;
    private TextView status;
    private EditText filter;
    private Button toggle;
    private List<Integer> matches=List.of();
    @Override public void onCreate(Bundle saved){
        super.onCreate(saved);store=new FileStore(this);LinearLayout body=Ui.column(this);body.addView(Ui.toolbar(this,"日志阅读",this::finish));
        filter=Ui.input(this,"按关键字过滤当前窗口");filter.setSingleLine();body.addView(filter);
        status=Ui.text(this,"读取中…",13,Ui.MUTED);body.addView(status);
        list=new ListView(this);list.setId(android.R.id.list);list.setContentDescription("日志行");body.addView(list,new LinearLayout.LayoutParams(-1,0,1));LinearLayout buttons=Ui.row(this);body.addView(buttons);
        button(buttons,"上一段",()->{if(page!=null&&page.start>0){live=false;requested=page.start;schedule();}});
        toggle=button(buttons,"暂停跟随",()->{live=!live;if(live)requested=-1;else if(page!=null)requested=page.end;schedule();});
        button(buttons,"下一段",()->{if(page!=null&&page.end<page.size){live=false;requested=Math.min(page.size,page.end+WINDOW);schedule();}});
        Ui.install(this,body);if(saved!=null){live=saved.getBoolean("live",true);requested=saved.getLong("end",-1);filter.setText(saved.getString("query",""));}
        MainActivity.watch(filter,this::display);list.setOnItemClickListener((p,v,i,id)->context(i));
    }
    private Button button(LinearLayout parent,String name,Runnable action){Button b=new Button(this);b.setText(name);b.setMinWidth(0);b.setMinimumWidth(0);
        parent.addView(b,new LinearLayout.LayoutParams(0,-2,1));b.setOnClickListener(v->action.run());return b;}
    private void schedule(){toggle.setText(live?"暂停跟随":"继续跟随");handler.removeCallbacks(poll);read();}
    private void read(){
        if(!visible)return;int ticket=++generation;if(task!=null)task.cancel(true);
        long end=requested;Page old=page;
        task=worker.submit(()->{try{
            FileStore.Node node=store.fromKey(getIntent().getStringExtra("node"));
            String rev=RemoteMount.owns(node.uri)?RemoteMount.get(node.uri).logRevision(node):store.identity(node);
            Page next=old!=null&&rev.equals(old.revision)&&(end<0?old.end==old.size:Math.min(end,old.size)==old.end)?old:readWindow(store,node,end,rev);
            runOnUiThread(()->{if(ticket!=generation||!visible)return;if(page!=next){page=next;display();}if(live)handler.postDelayed(poll,1000);});
        }catch(Exception e){runOnUiThread(()->{if(ticket==generation&&visible){status.setText(getString(R.string.read_error, Objects.toString(e.getMessage(),"来源不可用")));if(live)handler.postDelayed(poll,3000);}});}});
    }
    static Page readWindow(FileStore store,FileStore.Node node,long requested,String revision)throws IOException {
        if(RemoteMount.owns(node.uri)){
            Page remote=RemoteMount.get(node.uri).logPage(node,requested,revision);
            if(remote!=null)return remote;
        }
        if(node.file!=null){
            try(RandomAccessFile in=new RandomAccessFile(node.file,"r")){
                if(!node.root||FileStore.fileIdentity(android.system.Os.fstat(in.getFD())).equals(RootDirectoryReader.stat(node.path(),"%d:%i",true)))
                    return window(in.length(),requested,revision,(pos,len)->{in.seek(pos);byte[] data=new byte[len];in.readFully(data);return data;});
            }catch(android.system.ErrnoException|FileNotFoundException e){if(!node.root)throw new IOException(e);}
            long size=Long.parseLong(RootDirectoryReader.stat(node.path(),"%s",true));
            return window(size,requested,revision,(pos,len)->{
                Process process=RootShell.command("/system/bin/toybox tail -c +"+(pos+1)+" -- "+FileStore.quote(node.path())+
                        " | /system/bin/toybox head -c "+len).start();
                try(InputStream output=process.getInputStream()){return FileStore.readBytes(output,len);}
                finally{process.destroy();}
            });
        }
        if(node.uri!=null&&!RemoteMount.owns(node.uri)){
            var fd=store.context().getContentResolver().openFileDescriptor(node.uri,"r");
            if(fd==null)throw new IOException("无法打开日志");
            try(var in=new ParcelFileDescriptor.AutoCloseInputStream(fd)){
                long size=fd.getStatSize();
                if(size>=0)return window(size,requested,revision,(pos,len)->{
                    in.getChannel().position(pos);return FileStore.readBytes(in,len);
                });
            }
        }
        File file=store.materialize(node);
        try(RandomAccessFile in=new RandomAccessFile(file,"r")){
            return window(in.length(),requested,revision,(pos,len)->{in.seek(pos);byte[] data=new byte[len];in.readFully(data);return data;});
        }finally{store.release(node,file);}
    }
    interface Range { byte[] read(long offset,int length)throws IOException; }
    static Page window(long length,long requested,String revision,Range range)throws IOException{
        long end=requested<0?length:Math.min(length,requested),start=Math.max(0,end-WINDOW);
        long offset=start==0?0:start-1;
        byte[] bytes=range.read(offset,(int)(end-offset));
        if(bytes.length!=end-offset)throw new EOFException("日志在读取时发生变化");
        int first=start==0?0:1;
        if(start>0&&bytes[0]!='\n'){
            int i=first;while(i<bytes.length&&bytes[i]!='\n')i++;
            if(i+1<bytes.length)first=i+1;
        }
        String text=TextCodec.decodeForEditor(Arrays.copyOfRange(bytes,first,bytes.length),null,true).text();
        return new Page(offset+first,end,length,revision,List.of(text.split("\\r?\\n",-1)));
    }
    private void display(){
        if(page==null)return;String q=filter.getText().toString().toLowerCase(Locale.ROOT);
        ArrayList<Integer> indices=new ArrayList<>();ArrayList<String> rows=new ArrayList<>();
        for(int i=0;i<page.lines.size();i++){String line=page.lines.get(i);if(line.toLowerCase(Locale.ROOT).contains(q)){indices.add(i);rows.add(line.length()>500?line.substring(0,500)+"…":line);}}
        matches=indices;list.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_list_item_1,rows));
        status.setText(getString(R.string.log_page, FileStore.size(page.start), FileStore.size(page.end), FileStore.size(page.size), rows.size()));
        if(live&&!rows.isEmpty())list.setSelection(rows.size()-1);
    }
    private void context(int index){if(page==null||index>=matches.size())return;int line=matches.get(index);
        String content=String.join("\n",page.lines.subList(Math.max(0,line-20),Math.min(page.lines.size(),line+21)));
        TextView text=Ui.text(this,content,14,Ui.TEXT);text.setTextIsSelectable(true);ScrollView scroll=new ScrollView(this);scroll.addView(text);
        MaterialDialogs.builder(this).setTitle("上下文 · 前后各 20 行").setView(scroll).setNegativeButton("关闭",null)
            .setPositiveButton("复制上下文",(d,n)->getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("日志",content))).show();}
    @Override protected void onResume(){super.onResume();visible=true;schedule();}
    @Override protected void onPause(){visible=false;generation++;handler.removeCallbacks(poll);if(task!=null)task.cancel(true);super.onPause();}
    @Override public void onSaveInstanceState(Bundle b){super.onSaveInstanceState(b);b.putBoolean("live",live);b.putLong("end",requested);b.putString("query",filter.getText().toString());}
    @Override public void onDestroy(){worker.shutdownNow();super.onDestroy();}
}
