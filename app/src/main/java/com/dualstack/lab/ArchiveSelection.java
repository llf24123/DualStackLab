package com.dualstack.lab;

import java.io.IOException;
import java.util.*;

/** Resolve every selected file and subtree in one sequential pass, including implicit directories. */
final class ArchiveSelection {
    private final Map<String, String> prefixes = new HashMap<>();
    private final Set<String> missing = new LinkedHashSet<>();
    private final boolean selected;

    ArchiveSelection(List<String> entries, boolean selected) throws IOException {
        this.selected = selected;
        for (String path : entries) {
            if (!path.isEmpty()) ArchiveOps.validateEntry(path);
            String bare = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
            prefixes.put(path, bare.substring(bare.lastIndexOf('/') + 1));
            if (selected && !path.isEmpty()) missing.add(path);
        }
    }

    String relative(String path) {
        String match = prefixes.containsKey("") ? "" : null;
        for (int i = path.indexOf('/'); i >= 0; i = path.indexOf('/', i + 1)) {
            String parent = path.substring(0, i + 1);
            if (prefixes.containsKey(parent)) {
                missing.remove(parent);
                if (match == null) match = parent;
            }
        }
        if (prefixes.containsKey(path)) { missing.remove(path); if (match == null) match = path; }
        if (match == null || path.isEmpty()) return null;
        if (match.isEmpty()) return path;
        if (!match.endsWith("/")) return selected ? prefixes.get(match) : path;
        String suffix = path.substring(match.length());
        if (selected) return suffix.isEmpty() ? prefixes.get(match) : prefixes.get(match) + "/" + suffix;
        return suffix.isEmpty() ? null : suffix;
    }

    void checkComplete() throws IOException {
        if (!missing.isEmpty()) throw new IOException("归档中找不到所选条目：" + missing.iterator().next());
    }
}
