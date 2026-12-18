package com.dualstack.lab;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Environment;
import org.json.*;
import java.io.*;
import java.util.*;

final class DirectoryPlaces {
    static final int RECENT_LIMIT = 50;
    static final int DEFAULT_HEIGHT = 50, MIN_HEIGHT = 25, MAX_HEIGHT = 85;
    record Destination(FileStore.Node directory, String focusKey, String focusName) { }
    record Entry(String key, String label, String path, String uri, boolean root, boolean directory, String parentKey, String group) {
        Entry(String key, String label, String path, String uri, boolean root, boolean directory, String parentKey) {
            this(key, label, path, uri, root, directory, parentKey, "");
        }
        Entry(String key, String label, String path, String uri, boolean root) {
            this(key, label, path, uri, root, true, "");
        }
        static Entry from(FileStore.Node node) {
            return from(node, null);
        }
        static Entry from(FileStore.Node node, FileStore.Node parent) {
            String label = node.file != null && node.path().equals(Environment.getExternalStorageDirectory().getAbsolutePath())
                    ? "内部存储" : node.name;
            return new Entry(node.key(), label, node.path(), node.uri == null ? "" : node.uri.toString(), node.root,
                    node.directory, parent == null ? "" : parent.key());
        }
        String displayPath() { return uri.isEmpty() ? path : uri; }
        Entry withGroup(String name) { return new Entry(key, label, path, uri, root, directory, parentKey, name); }
        FileStore.Node resolve(FileStore store) throws IOException {
            if (!directory) return store.fromKey(key);
            if (key.startsWith("zip:")) return store.fromKey(key);
            if (!uri.isEmpty()) return store.document(Uri.parse(uri));
            File directory = new File(path);
            return StorageNavigation.jump(directory);
        }
        Destination destination(FileStore store) throws IOException {
            if (directory) return new Destination(resolve(store), null, null);
            FileStore.Node parent;
            if (!parentKey.isEmpty()) {
                parent = store.fromKey(parentKey);
            } else parent = store.parent(resolve(store));
            if (parent == null) throw new IOException("此文件没有可定位的上级目录");
            if (parent.file != null) parent = StorageNavigation.jump(parent.file);
            String name = path.substring(path.lastIndexOf('/') + 1);
            return new Destination(parent, key, name);
        }
    }
    private final SharedPreferences preferences;
    private final Context context;
    DirectoryPlaces(Context context) {
        this.context = context.getApplicationContext();
        preferences = context.getSharedPreferences("directory-places", Context.MODE_PRIVATE);
        if (!preferences.contains("bookmarks")) {
            List<Entry> defaults = new ArrayList<>();
            File base = Environment.getExternalStorageDirectory();
            for (String path : new String[]{
                    "/storage/emulated/0/Android/data/com.tencent.mobileqq/Tencent/QQfile_recv",
                    "/storage/emulated/0/Download", "/data/adb",
                    "/storage/emulated/0/Android/data/tw.nekomimi.nekogram/files/Telegram/Telegram Files",
                    new File(base, "Documents").getPath()})
                defaults.add(Entry.from(FileStore.directory(new File(path), path.equals("/data/adb"))));
            save("bookmarks", defaults);
        }
    }
    List<Entry> entries(boolean bookmarks) {
        List<Entry> entries = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(preferences.getString(bookmarks ? "bookmarks" : "recent", "[]"));
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.optJSONObject(i); if (item == null) continue;
                String key = item.optString("key"), path = item.optString("path");
                if (key.isEmpty() || path.isEmpty()) continue;
                entries.add(new Entry(key, item.optString("label", path), path,
                        item.optString("uri"), item.optBoolean("root"), item.optBoolean("directory", true), item.optString("parent"),
                        bookmarks ? item.optString("group") : ""));
            }
        } catch (JSONException ignored) { }
        return entries;
    }
    void visit(FileStore.Node node) {
        if (!recordsRecent() || RemoteMount.isRemote(node)) return;
        if (!node.directory) return;
        List<Entry> items = entries(false); items.removeIf(e -> e.key.equals(node.key()));
        items.add(0, Entry.from(node));
        if (items.size() > RECENT_LIMIT) items.subList(RECENT_LIMIT, items.size()).clear();
        save("recent", items);
    }
    boolean recordsRecent() { return preferences.getBoolean("record-recent", true); }
    void recordsRecent(boolean enabled) { preferences.edit().putBoolean("record-recent", enabled).apply(); }
    int height() { return clampHeight(preferences.getInt("sheet-height", DEFAULT_HEIGHT)); }
    void height(int percent) { preferences.edit().putInt("sheet-height", clampHeight(percent)).apply(); }
    static int clampHeight(int percent) { return Math.max(MIN_HEIGHT, Math.min(MAX_HEIGHT, percent)); }
    static boolean validGroup(String group) {
        return !group.isBlank() && group.length() <= 64 && !group.equals("全部书签")
                && !group.equals("未分组") && group.chars().noneMatch(Character::isISOControl);
    }
    List<String> groups() {
        Set<String> names = new LinkedHashSet<>();
        try {
            JSONArray saved = new JSONArray(preferences.getString("bookmark-groups", "[]"));
            for (int i = 0; i < saved.length(); i++) {
                String name = saved.optString(i);
                if (validGroup(name)) names.add(name);
            }
        } catch (JSONException ignored) { }
        for (Entry entry : entries(true)) if (validGroup(entry.group)) names.add(entry.group);
        return new ArrayList<>(names);
    }
    boolean addGroup(String name) {
        List<String> groups = groups();
        if (!validGroup(name) || groups.contains(name)) return false;
        groups.add(name);
        preferences.edit().putString("bookmark-groups", new JSONArray(groups).toString()).apply();
        return true;
    }
    boolean changeGroup(String old, String name) {
        List<String> groups = groups();
        int index = groups.indexOf(old);
        if (index < 0 || !name.isEmpty() && (!validGroup(name) || !old.equals(name) && groups.contains(name))) return false;
        if (name.isEmpty()) groups.remove(index); else groups.set(index, name);
        List<Entry> items = entries(true);
        for (int i = 0; i < items.size(); i++) if (items.get(i).group.equals(old)) items.set(i, items.get(i).withGroup(name));
        preferences.edit().putString("bookmark-groups", new JSONArray(groups).toString())
                .putString("bookmarks", encode(items)).apply();
        return true;
    }
    void assignGroup(String key, String group) {
        if (!group.isEmpty() && !groups().contains(group)) return;
        List<Entry> items = entries(true);
        for (int i = 0; i < items.size(); i++) if (items.get(i).key.equals(key)) {
            items.set(i, items.get(i).withGroup(group));
            save("bookmarks", items);
            return;
        }
    }
    void bookmark(Entry entry) {
        if(entry.key().startsWith("netpane:"))return;
        List<Entry> items = entries(true);
        if (items.stream().anyMatch(e -> e.key.equals(entry.key))) return;
        if (FileManagerSettings.prefs(context).getBoolean("bookmarks-top", false)) items.add(0, entry); else items.add(entry);
        save("bookmarks", items);
    }
    void reauthorize(String key, Entry fresh) {
        List<Entry> items = entries(true);
        // Do not overwrite a different bookmark if the picker returned its location.
        if (!fresh.key.equals(key) && items.stream().anyMatch(e -> e.key.equals(fresh.key))) return;
        for (int i = 0; i < items.size(); i++) {
            Entry old = items.get(i);
            if (old.key.equals(key) && old.directory) {
                items.set(i, new Entry(fresh.key, old.label, fresh.path, fresh.uri, fresh.root, true, "", old.group));
                save("bookmarks", items);
                return;
            }
        }
    }
    void rename(String key, String label) {
        List<Entry> items = entries(true);
        for (int i = 0; i < items.size(); i++) {
            Entry old = items.get(i);
            if (old.key.equals(key)) items.set(i, new Entry(old.key, label, old.path, old.uri, old.root, old.directory, old.parentKey, old.group));
        }
        save("bookmarks", items);
    }
    void move(String key, int direction) { move(key, direction, ""); }
    void move(String key, int direction, String groupFilter) {
        List<Entry> items = entries(true);
        for (int i = 0; i < items.size(); i++) if (items.get(i).key.equals(key)) {
            int to = i + direction;
            while (!groupFilter.isEmpty() && to >= 0 && to < items.size() && !groupFilter.equals(items.get(to).group))
                to += direction;
            if (to >= 0 && to < items.size()) Collections.swap(items, i, to);
            break;
        }
        save("bookmarks", items);
    }
    void remove(boolean bookmarks, String key) {
        List<Entry> items = entries(bookmarks); items.removeIf(e -> e.key.equals(key));
        save(bookmarks ? "bookmarks" : "recent", items);
    }
    void clear(boolean bookmarks) { save(bookmarks ? "bookmarks" : "recent", Collections.emptyList()); }
    private void save(String key, List<Entry> items) {
        preferences.edit().putString(key, encode(items)).apply();
    }
    static String encode(List<Entry> items) {
        JSONArray array = new JSONArray();
        for (Entry entry : items) {
            try {
                array.put(new JSONObject().put("key", entry.key).put("label", entry.label)
                        .put("path", entry.path).put("uri", entry.uri).put("root", entry.root)
                        .put("directory", entry.directory).put("parent", entry.parentKey).put("group", entry.group));
            } catch (JSONException e) { throw new IllegalStateException(e); }
        }
        return array.toString();
    }
}
