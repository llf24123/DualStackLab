package com.dualstack.lab;

import android.os.Bundle;
import android.widget.*;
import java.text.DateFormat;
import java.util.*;
import java.util.concurrent.*;

public class TimelineActivity extends LabActivity {
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private Future<?> pending;
    private DirectoryTimeline timeline;
    private ListView list;
    private TextView status;
    private Button capture;
    private String key;
    private String historyKey;
    private List<DirectoryTimeline.Snapshot> history=List.of();
    @Override public void onCreate(Bundle state){
        super.onCreate(state);key=getIntent().getStringExtra("directory");timeline=new DirectoryTimeline(this);
        LinearLayout body=Ui.column(this);body.addView(Ui.toolbar(this,"目录变化时间线",this::finish));
        status=Ui.text(this,"",14,Ui.MUTED);status.setPadding(Ui.dp(this,16),Ui.dp(this,8),Ui.dp(this,16),Ui.dp(this,8));body.addView(status);
        list=new ListView(this);body.addView(list,new LinearLayout.LayoutParams(-1,0,1));
        capture=new Button(this);capture.setText("保存当前快照");body.addView(capture);
        capture.setOnClickListener(v->MaterialDialogs.builder(this).setTitle("保存快照").setItems(new String[]{"记录大小与修改时间","同时计算文件 SHA-256"},(d,n)->{
            status.setText("正在扫描目录…");run(()->{FileStore store=new FileStore(this);timeline.capture(store,store.fromKey(key),n==1);return timeline.list(historyKey);},this::display);
        }).show());Ui.install(this,body);run(()->{historyKey=DirectoryTimeline.historyKey(new FileStore(this).fromKey(key));return timeline.list(historyKey);},this::display);
    }
    private <T> void run(Tasks.Job<T> job,Tasks.Done<T> done){
        capture.setEnabled(false);list.setEnabled(false);
        pending=worker.submit(()->{try{T result=job.run();runOnUiThread(()->{if(isFinishing()||isDestroyed())return;capture.setEnabled(true);list.setEnabled(true);done.accept(result);});}
            catch(Exception e){runOnUiThread(()->{if(isFinishing()||isDestroyed())return;capture.setEnabled(true);list.setEnabled(true);status.setText("操作未完成");Tasks.showError(this,e);});}});
    }
    private String label(DirectoryTimeline.Snapshot s){return DateFormat.getDateTimeInstance().format(new Date(s.time()))+"　"+s.files()+" 文件 · "+FileStore.size(s.bytes())+(s.hashes()?" · SHA-256":"");}
    private void display(List<DirectoryTimeline.Snapshot> values){
        history=values;status.setText(values.isEmpty()?"保存第一份快照后即可开始记录变化。":"点按快照可与较早的记录比较，长按可删除。");
        list.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_list_item_1,values.stream().map(this::label).toList()));
        list.setOnItemClickListener((p,v,i,id)->{
            if(i+1>=history.size()){Tasks.toast(this,"这是最早的快照");return;}
            var newer=history.get(i);var earlier=history.subList(i+1,history.size());
            MaterialDialogs.builder(this).setTitle("选择比较基准").setItems(earlier.stream().map(this::label).toArray(String[]::new),(d,j)->
                run(()->timeline.diff(earlier.get(j).id(),newer.id()),rows->MaterialDialogs.builder(this).setTitle("目录变化 · "+rows.size()+" 项")
                    .setItems(rows.toArray(String[]::new),null).setPositiveButton("关闭",null).show())).show();
        });
        list.setOnItemLongClickListener((p,v,i,id)->{var snap=history.get(i);
            MaterialDialogs.builder(this).setTitle("删除此快照？").setMessage(label(snap)).setNegativeButton("取消",null)
                .setPositiveButton("删除",(d,n)->run(()->{timeline.remove(snap.id());return timeline.list(historyKey);},this::display)).show();return true;});
    }
    @Override public void onDestroy(){if(pending!=null)pending.cancel(true);worker.execute(timeline::close);worker.shutdown();super.onDestroy();}
}
