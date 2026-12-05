package com.dualstack.lab;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.util.*;
import org.json.*;

final class PaneBookmarks {
    record Side(String key, String filter, boolean regex, int sort) {
        JSONObject json() throws JSONException {
            return new JSONObject().put("key", key).put("filter", filter).put("regex", regex).put("sort", sort);
        }
        static Side read(JSONObject json) throws JSONException, IOException {
            String key = json.getString("key"), filter = json.getString("filter");
            int sort = json.getInt("sort"); boolean regex = json.getBoolean("regex");
            if(key.startsWith("netplace:"))RemoteMount.validateBookmark(android.net.Uri.parse(key));
            else SettingsBackup.validateLocation(key);
            if (sort < 0 || sort > 2 || filter.length() > 16384) throw new IOException("书签组的筛选或排序无效");
            try { FileNameFilter.compile(filter, regex); }
            catch (java.util.regex.PatternSyntaxException invalid) { throw new IOException("书签组的正则表达式无效", invalid); }
            return new Side(key, filter, regex, sort);
        }
        FileStore.Node resolve(FileStore store) throws IOException {
            FileStore.Node node = store.fromKey(key);
            if (node.file != null) node = FileStore.directory(node.file, node.root);
            node = AndroidDataAccess.resolve(store.context(), store, node);
            if (!node.directory) throw new IOException("书签指向的项目不是目录");
            if (node.container != null && !node.entry.isEmpty() &&
                    store.list(store.parent(node)).stream().noneMatch(child -> child.directory && key.equals(child.key())))
                throw new IOException("压缩包内的目录已不存在");
            if (node.file != null && node.file.canRead()) {
                try (var entries = java.nio.file.Files.newDirectoryStream(node.file.toPath())) {
                    entries.iterator().hasNext();
                }
            } else store.listNames(node);
            return node;
        }
    }
    record Group(String name, Side left, Side right, boolean activeRight) {}
    private final SharedPreferences prefs;
    PaneBookmarks(Context context) { prefs = context.getSharedPreferences("directory-places", 0); }
    List<Group> groups() {
        try { return decode(new JSONArray(prefs.getString("paneGroups", "[]"))); }
        catch (JSONException | IOException invalid) { return List.of(); }
    }
    void save(List<Group> groups) {
        try { prefs.edit().putString("paneGroups", encode(groups).toString()).apply(); }
        catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }
    static JSONArray encode(Collection<Group> groups) throws JSONException {
        JSONArray array = new JSONArray();
        for (Group g : groups) array.put(new JSONObject().put("name", g.name).put("left", g.left.json())
                .put("right", g.right.json()).put("activeRight", g.activeRight));
        return array;
    }
    static List<Group> decode(JSONArray array) throws JSONException, IOException {
        List<Group> groups = new ArrayList<>(); Set<String> names = new HashSet<>();
        for (int i = 0; i < array.length(); i++) {
            JSONObject g = array.getJSONObject(i); String name = g.getString("name");
            if (name.isBlank() || name.length() > 256 || !names.add(name)) throw new IOException("书签组名称无效或重复");
            groups.add(new Group(name, Side.read(g.getJSONObject("left")), Side.read(g.getJSONObject("right")), g.getBoolean("activeRight")));
        }
        return groups;
    }
}
