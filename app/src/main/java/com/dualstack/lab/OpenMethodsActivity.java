package com.dualstack.lab;

import android.app.AlertDialog;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import java.util.*;

public class OpenMethodsActivity extends LabActivity {
    private LinearLayout content;
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved); LinearLayout root = Ui.column(this);
        root.addView(Ui.toolbar(this, "默认打开方式", this::finish)); content = Ui.column(this);
        root.addView(content, new LinearLayout.LayoutParams(-1, 0, 1)); Ui.install(this, root); refresh();
    }
    private void refresh() {
        content.removeAllViews();
        Button order = new Button(this); order.setText("内置打开方式排序"); order.setMinHeight(Ui.dp(this, 48));
        order.setOnClickListener(v -> OpenMethods.reorder(this)); content.addView(order);
        try {
            var values = OpenMethods.load(this); List<String> keys = new ArrayList<>(values.keySet());
            if (keys.isEmpty()) {
                TextView empty = Ui.text(this, "尚未设置默认方式\n在文件的“打开方式”中长按一项，即可按后缀记住。", 14, Ui.MUTED);
                int pad = Ui.dp(this, 20); empty.setPadding(pad, pad, pad, pad); content.addView(empty); return;
            }
            ListView list = new ListView(this); content.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
            list.setAdapter(new BaseAdapter() {
                public int getCount() { return keys.size(); }
                public Object getItem(int p) { return keys.get(p); }
                public long getItemId(int p) { return p; }
                public View getView(int p, View reuse, ViewGroup parent) {
                    String key = keys.get(p); OpenMethods.Choice choice = values.get(key);
                    LinearLayout row = Ui.column(OpenMethodsActivity.this); int pad = Ui.dp(OpenMethodsActivity.this, 16); row.setPadding(pad, pad / 2, pad, pad / 2);
                    row.setMinimumHeight(Ui.dp(OpenMethodsActivity.this, 56)); row.addView(Ui.text(OpenMethodsActivity.this, key, 16, Ui.TEXT));
                    row.addView(Ui.text(OpenMethodsActivity.this, choice.label(), 13, Ui.MUTED));
                    if (choice.external()) row.addView(Ui.text(OpenMethodsActivity.this, choice.component(), 11, Ui.MUTED)); return row;
                }
            });
            java.util.function.IntConsumer remove = p -> new AlertDialog.Builder(this).setTitle(keys.get(p)).setItems(new String[]{"删除默认方式"}, (d,n) -> {
                try { OpenMethods.forget(this, keys.get(p)); refresh(); } catch (Exception error) { Tasks.showError(this, error); }
            }).show();
            list.setOnItemClickListener((p,v,pos,id) -> remove.accept(pos)); list.setOnItemLongClickListener((p,v,pos,id) -> { remove.accept(pos); return true; });
            Button clear = new Button(this); clear.setText("清除所有默认方式"); clear.setMinHeight(Ui.dp(this, 48)); content.addView(clear);
            clear.setOnClickListener(v -> new AlertDialog.Builder(this).setTitle("清除所有默认方式？").setNegativeButton("取消", null).setPositiveButton("清除", (d,w) -> {
                getSharedPreferences(OpenMethods.PREFS, 0).edit().remove("values").apply(); refresh();
            }).show());
        } catch (Exception error) { Tasks.showError(this, error); }
    }
}
