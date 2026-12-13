package com.dualstack.lab;

import java.util.List;
import java.util.Map;

/** A listing captured on the browse worker. No references to views or their lifecycle. */
record DirectorySnapshot(FileStore.Node directory, List<FileStore.Node> nodes,
                         Map<String, String> metadata, long space, long totalSpace, long time) {
    DirectorySnapshot {
        nodes = List.copyOf(nodes);
        metadata = Map.copyOf(metadata);
    }
}
