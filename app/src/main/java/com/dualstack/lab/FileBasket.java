package com.dualstack.lab;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.util.*;
import org.json.*;

/** A basket holds references. Reading and copying start only when the user pastes. */
final class FileBasket {
    record Ref(String key, String parent, String name, String path, boolean directory) {}
    private final SharedPreferences prefs;
    private final LinkedHashMap<String, Ref> refs = new LinkedHashMap<>();
    private String loaded;

    FileBasket(Context context) {
        prefs = context.getSharedPreferences("file-basket", Context.MODE_PRIVATE);
        reload();
    }
    void reload() {
        String raw = prefs.getString("items", "[]");
        if (raw.equals(loaded)) return;
        loaded = raw; refs.clear();
        try {
            JSONArray items = new JSONArray(raw);
            for (int i = 0; i < items.length(); i++) {
                JSONArray row = items.optJSONArray(i);
                if (row == null || row.length() != 5) continue;
                try {
                    Ref ref = new Ref(row.getString(0), row.getString(1), row.getString(2), row.getString(3), row.getBoolean(4));
                    refs.put(ref.key, ref);
                } catch (JSONException invalidRow) { /* Other entries are still usable. */ }
            }
        } catch (JSONException ignored) { }
    }
    int size() { return refs.size(); }
    List<Ref> items() { return List.copyOf(refs.values()); }
    int add(FileStore.Node parent, List<FileStore.Node> nodes) {
        reload();
        int before = refs.size();
        for (FileStore.Node node : nodes) {
            String path = node.uri == null ? node.path() : parent.path() + "/" + node.name;
            refs.putIfAbsent(node.key(), new Ref(node.key(), parent.key(), node.name, path, node.directory));
        }
        if (refs.size() != before) save();
        return refs.size() - before;
    }
    void remove(Collection<Ref> removed) {
        reload();
        for (Ref ref : removed) refs.remove(ref.key);
        save();
    }
    private void save() {
        JSONArray items = new JSONArray();
        for (Ref ref : refs.values()) items.put(new JSONArray().put(ref.key).put(ref.parent).put(ref.name).put(ref.path).put(ref.directory));
        loaded = items.toString(); prefs.edit().putString("items", loaded).apply();
    }
    static List<FileStore.Node> resolve(FileStore store, List<Ref> refs) throws IOException {
        Map<String, Map<String, FileStore.Node>> directories = new HashMap<>();
        List<FileStore.Node> sources = new ArrayList<>();
        for (Ref ref : refs) {
            try {
                boolean virtual = ref.key.startsWith("zip:") || ref.key.startsWith("content:");
                FileStore.Node node = virtual ? null : store.fromKey(ref.key);
                // Archive keys lack size/time and ordinary stat cannot see every ROOT directory.
                if (node == null || node.identity == null) {
                    Map<String, FileStore.Node> children = directories.get(ref.parent);
                    if (children == null) {
                        children = new HashMap<>();
                        for (FileStore.Node child : store.list(store.fromKey(ref.parent))) children.put(child.key(), child);
                        directories.put(ref.parent, children);
                    }
                    node = children.get(ref.key);
                }
                if (node == null || node.directory != ref.directory) throw new IOException("项目已移除或类型已改变");
                sources.add(node);
            } catch (IOException | RuntimeException e) {
                throw new IOException("无法读取文件篮来源：" + ref.path + "\n" + e.getMessage(), e);
            }
        }
        return sources;
    }
}
