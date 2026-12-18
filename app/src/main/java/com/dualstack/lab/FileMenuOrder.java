package com.dualstack.lab;

import android.app.*;
import android.content.Context;
import android.widget.*;
import java.io.IOException;
import java.util.*;
import org.json.*;

final class FileMenuOrder {
    // IDs are persisted in settings and backups. Never reuse the retired comparison ID.
    private static final int RETIRED_COMPARE = 11;
    enum Action {
        COPY(0, "复制", R.drawable.ic_copy),
        MOVE(1, "移动", R.drawable.ic_cut),
        DELETE(2, "删除", R.drawable.ic_trash),
        RENAME(3, "重命名", R.drawable.ic_edit),
        TOOLS(4, "工具", R.drawable.ic_tools),
        COMPRESS(5, "压缩", R.drawable.ic_download),
        EXTRACT(6, "解压", R.drawable.ic_archive),
        PROPERTIES(7, "属性", R.drawable.ic_info),
        SHARE(8, "分享", R.drawable.ic_share),
        OPEN_WITH(9, "打开方式", R.drawable.ic_check),
        BOOKMARK(10, "添加书签", R.drawable.ic_bookmark),
        BASKET(12, "加入文件篮", R.drawable.ic_copy);

        final int id, icon;
        final String label;
        Action(int id, String label, int icon) {
            this.id = id;
            this.label = label;
            this.icon = icon;
        }
    }

    private static final Map<Integer, Action> actions = new LinkedHashMap<>();
    static {
        for (Action action : Action.values()) actions.put(action.id, action);
    }

    static List<Integer> parse(String value) throws IOException {
        try {
            JSONArray array = new JSONArray(value);
            Set<Integer> order = new LinkedHashSet<>();
            for (int i = 0; i < array.length(); i++) {
                Object item = array.get(i);
                if (!(item instanceof Integer n) || (n != RETIRED_COMPARE && !actions.containsKey(n)) || !order.add(n))
                    throw new IOException("文件菜单顺序无效");
            }
            order.remove(RETIRED_COMPARE);
            order.addAll(actions.keySet());
            return new ArrayList<>(order);
        } catch (JSONException e) { throw new IOException("文件菜单顺序无效", e); }
    }
    static List<Integer> load(Context c) {
        try { return parse(FileManagerSettings.prefs(c).getString("menu-order", "[]")); }
        catch (IOException e) { return new ArrayList<>(actions.keySet()); }
    }
    static List<Action> visible(Context context, boolean single, boolean allArchives) {
        List<Action> visible = new ArrayList<>();
        for (int id : load(context)) {
            Action action = actions.get(id);
            if (action == Action.RENAME && !single) continue;
            if (action == Action.EXTRACT && !allArchives) continue;
            visible.add(action);
        }
        return visible;
    }
    static void show(Activity activity) {
        List<Integer> order = load(activity); List<String> names = new ArrayList<>();
        Runnable labels = () -> { names.clear(); for (int id : order) names.add(actions.get(id).label); }; labels.run();
        ListView list = new ListView(activity);
        ArrayAdapter<String> adapter = SettingsDesign.sortRows(list, names);
        Runnable save = () -> { FileManagerSettings.prefs(activity).edit().putString("menu-order", new JSONArray(order).toString()).apply(); labels.run(); adapter.notifyDataSetChanged(); };
        DragOrder.install(list, (from, to) -> { order.add(to, order.remove((int) from)); save.run(); });
        list.setOnItemClickListener((p, v, at, id) -> MaterialDialogs.builder(activity).setTitle(names.get(at))
                .setItems(new String[]{"上移", "下移", "置顶"}, (d, n) -> { int to = n == 0 ? Math.max(0, at - 1) : n == 1 ? Math.min(order.size()-1, at+1) : 0;
                    order.add(to, order.remove(at)); save.run(); }).show());
        MaterialDialogs.builder(activity).setTitle("文件操作菜单排序").setView(list).setNegativeButton("关闭", null)
                .setNeutralButton("恢复默认", (d, n) -> FileManagerSettings.prefs(activity).edit().remove("menu-order").apply()).show();
    }
    private FileMenuOrder() { }
}
