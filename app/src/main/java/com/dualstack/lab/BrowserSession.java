package com.dualstack.lab;

import androidx.lifecycle.ViewModel;
import java.util.*;

/** Navigation state that can survive a configuration change. Never holds a View or Activity. */
public final class BrowserSession extends ViewModel {
    public BrowserSession() {}
    boolean rightFocused;
    // Shared storage has one writer, but each browser keeps its own result across recreation.
    Tasks.Mutation pendingMutation;
    final Map<String, int[]> leftOffsets = new LinkedHashMap<>(), rightOffsets = new LinkedHashMap<>();
    private final Map<String, DirectorySnapshot> snapshots = new LinkedHashMap<>(24, .75f, true);

    DirectorySnapshot cached(String key) { return snapshots.get(key); }
    void forget(String key) { snapshots.remove(key); }
    void clearSnapshots() { snapshots.clear(); }
    void invalidate(java.util.function.Predicate<FileStore.Node> affected) {
        snapshots.values().removeIf(snapshot -> affected.test(snapshot.directory()));
    }

    void remember(DirectorySnapshot snapshot) {
        String key = snapshot.directory().key();
        if (snapshot.nodes().size() > 12000) { snapshots.remove(key); return; }
        snapshots.put(key, snapshot);
        int count = 0;
        for (var entry : snapshots.values()) count += entry.nodes().size();
        var oldest = snapshots.values().iterator();
        while ((snapshots.size() > 24 || count > 24000) && oldest.hasNext()) {
            count -= oldest.next().nodes().size(); oldest.remove();
        }
    }

    /** Run on the listing worker. Row order, timestamps, identities and display preferences all matter. */
    static boolean unchanged(DirectorySnapshot previous, DirectorySnapshot next) {
        if (previous == null || !previous.directory().key().equals(next.directory().key())
                || previous.nodes().size() != next.nodes().size() || !previous.metadata().equals(next.metadata())
                || !Objects.equals(previous.directory().identity, next.directory().identity)) return false;
        for (int i = 0; i < previous.nodes().size(); i++) {
            FileStore.Node a = previous.nodes().get(i), b = next.nodes().get(i);
            if (a.modified != b.modified || a.size != b.size || a.directory != b.directory
                    || a.unixMode != b.unixMode || !a.key().equals(b.key()) || !a.name.equals(b.name)
                    || !Objects.equals(a.identity, b.identity)) return false;
        }
        return true;
    }
    static final class History extends ArrayDeque<FileStore.Node> {
        @Override public void push(FileStore.Node entry) {
            super.push(entry);
            while (size() > 128) removeLast();
        }
    }
    static ArrayList<String> savedKeys(Iterable<FileStore.Node> history) {
        // Four stacks together use at most ~128 KiB of UTF-16 payload in saved state.
        ArrayList<String> result = new ArrayList<>();
        int available = 16384;
        for (var node : history) {
            String key = node.key();
            available -= key.length() + 4;
            if (available < 0 || result.size() >= 128) break;
            result.add(key);
        }
        return result;
    }
}
