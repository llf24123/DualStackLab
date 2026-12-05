package com.dualstack.lab;

import android.app.*;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.function.Consumer;

final class PaneBookmarkDialog {
    static void show(Activity activity, PaneBookmarks.Group current, Consumer<PaneBookmarks.Group> open) {
        PaneBookmarks storage = new PaneBookmarks(activity);
        List<PaneBookmarks.Group> groups = new ArrayList<>(storage.groups());
        ListView list = new ListView(activity);
        AlertDialog.Builder builder = MaterialDialogs.builder(activity).setTitle("双窗书签组");
        if (groups.isEmpty()) builder.setMessage("保存左右目录、排序和过滤条件，下次可一起打开。");
        else builder.setView(list);
        AlertDialog dialog = builder.setNegativeButton("关闭", null).setPositiveButton("保存当前双窗", null).create();
        Runnable refresh = () -> { dialog.dismiss(); show(activity, current, open); };
        list.setAdapter(new BaseAdapter() {
            public int getCount() { return groups.size(); }
            public Object getItem(int i) { return groups.get(i); }
            public long getItemId(int i) { return i; }
            public View getView(int i, View convert, ViewGroup parent) {
                var group = groups.get(i);
                LinearLayout row = Ui.row(activity);
                TextView name = Ui.text(activity, group.name(), 16, Ui.TEXT);
                name.setPadding(Ui.dp(activity, 18), 0, 0, 0); name.setMinHeight(Ui.dp(activity, 52));
                name.setOnClickListener(v -> { dialog.dismiss(); open.accept(group); });
                name.setFocusable(true); row.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
                row.addView(Ui.icon(activity, R.drawable.ic_more, "管理书签组 " + group.name(), Ui.MUTED, () ->
                    MaterialDialogs.builder(activity).setTitle(group.name()).setItems(new String[]{"重命名", "删除书签组"}, (d, n) -> {
                        if (n == 0) edit(activity, storage, groups, group, group, refresh);
                        else MaterialDialogs.builder(activity).setTitle("删除书签组“" + group.name() + "”？")
                                .setNegativeButton("取消", null).setPositiveButton("删除", (confirm, which) -> {
                                    groups.remove(group); storage.save(groups); refresh.run();
                                }).show();
                    }).show()), new LinearLayout.LayoutParams(Ui.dp(activity, 48), Ui.dp(activity, 52)));
                return row;
            }
        });
        dialog.setOnShowListener(d -> dialog.getButton(-1).setOnClickListener(v -> edit(activity, storage, groups, null, current, refresh)));
        dialog.show();
    }
    private static void edit(Activity a, PaneBookmarks storage, List<PaneBookmarks.Group> groups,
                             PaneBookmarks.Group original, PaneBookmarks.Group values, Runnable refresh) {
        EditText input = Ui.input(a, "书签组名称"); input.setSingleLine();
        input.setText(values.name()); input.selectAll();
        AlertDialog dialog = MaterialDialogs.builder(a).setTitle(original == null ? "保存当前双窗" : "重命名书签组")
                .setView(input).setPositiveButton("保存", null).setNegativeButton("取消", null).create();
        dialog.setOnShowListener(d -> dialog.getButton(-1).setOnClickListener(v -> {
            String name = input.getText().toString().trim();
            if (name.isEmpty() || name.length() > 256) { input.setError("请输入 1 至 256 个字符"); return; }
            if (groups.stream().anyMatch(g -> g != original && name.equals(g.name()))) { input.setError("已有同名书签组"); return; }
            var group = new PaneBookmarks.Group(name, values.left(), values.right(), values.activeRight());
            if (original == null) groups.add(group); else groups.set(groups.indexOf(original), group);
            storage.save(groups); dialog.dismiss(); refresh.run();
        }));
        dialog.show();
    }
}
