package com.dualstack.lab;

import android.content.Context;
import android.content.SharedPreferences;
import java.nio.charset.StandardCharsets;

final class PlaybackHistory {
    private static final int MAX_ENTRIES = 48;
    private final SharedPreferences preferences;

    PlaybackHistory(Context context) {
        preferences = context.getSharedPreferences("video_positions", Context.MODE_PRIVATE);
    }

    record Position(int milliseconds, float speed, long savedAt) {}

    static String key(FileStore.Node node, String version) {
        return FileStore.hexDigest(FileStore.sha256Digest()
                .digest((node.key() + "\n" + version).getBytes(StandardCharsets.UTF_8)));
    }

    Position get(String key) {
        return key == null ? null : parse(preferences.getString(key, ""));
    }

    void save(String key, int position, float speed) {
        if (key == null) return;
        SharedPreferences.Editor change = preferences.edit();
        var entries = preferences.getAll();
        if (!entries.containsKey(key) && entries.size() >= MAX_ENTRIES) {
            String oldestKey = null;
            long oldestTime = Long.MAX_VALUE;
            for (var entry : entries.entrySet()) {
                Position saved = parse(entry.getValue().toString());
                long time = saved == null ? 0 : saved.savedAt;
                if (time < oldestTime) { oldestTime = time; oldestKey = entry.getKey(); }
            }
            if (oldestKey != null) change.remove(oldestKey);
        }
        change.putString(key, position + "," + speed + "," + System.currentTimeMillis()).apply();
    }

    void clear(String key) {
        if (key != null) preferences.edit().remove(key).apply();
    }

    private static Position parse(String value) {
        String[] parts = value.split(",");
        if (parts.length == 3) try {
            return new Position(Integer.parseInt(parts[0]), Float.parseFloat(parts[1]), Long.parseLong(parts[2]));
        } catch (NumberFormatException ignored) { }
        return null;
    }
}
