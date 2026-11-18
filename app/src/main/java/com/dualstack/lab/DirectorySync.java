package com.dualstack.lab;

import java.io.IOException;
import java.nio.file.Files;
import java.util.*;

/** A copy plan built from selected comparison rows. Every overwrite is guarded. */
final class DirectorySync {
    record Operation(String relative, FileStore.Node source, String sourceVersion,
                     FileStore.Node parent, FileStore.Node target, String targetVersion) { }
    record Preview(List<Operation> operations, List<String> skipped) { }

    static Preview preview(FileStore store, FileStore.Node from, FileStore.Node to,
                           Collection<CompareReport.Row> rows, boolean leftToRight) throws IOException {
        List<Operation> operations = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        Map<String, Map<String, FileStore.Node>> listings = new HashMap<>();
        for (CompareReport.Row row : rows) {
            Tasks.Progress.check();
            String priorSource = leftToRight ? row.left() : row.right();
            String priorTarget = leftToRight ? row.right() : row.left();
            try {
                if (row.label().equals("未能校验") || row.label().equals("类型不同")
                        || priorSource.equals("无") || priorSource.startsWith("目录"))
                    throw new IOException("此方向仅支持已校验的文件");
                String[] path = row.name().split("/", -1);
                for (String part : path) FileStore.checkName(part);
                FileStore.Node sourceParent = findParent(store, from, path, listings);
                FileStore.Node targetParent = findParent(store, to, path, listings);
                String name = path[path.length - 1];
                FileStore.Node source = children(store, sourceParent, listings).get(name);
                FileStore.Node target = children(store, targetParent, listings).get(name);
                if (source == null || source.directory || link(source) || target != null && (target.directory || link(target)))
                    throw new IOException("文件不存在，或当前类型不支持同步");
                if (!priorSource.equals(DirectoryCompare.metadata(source)) || !priorTarget.equals(DirectoryCompare.metadata(target)))
                    throw new IOException("比较后项目已变化，请重新校验");
                store.validateCopy(source, targetParent);
                operations.add(new Operation(row.name(), source, store.identity(source), targetParent, target,
                        target == null ? null : store.identity(target)));
            } catch (IOException rejected) { skipped.add(row.name() + " · " + rejected.getMessage()); }
        }
        return new Preview(List.copyOf(operations), List.copyOf(skipped));
    }

    static int apply(FileStore store, Preview preview, FileStore.ConflictPolicy conflict) throws IOException {
        TransferPlan plan = new TransferPlan();
        Map<String, Map<String, FileStore.Node>> listings = new HashMap<>();
        for (Operation operation : preview.operations) {
            Tasks.Progress.check();
            if (!operation.sourceVersion.equals(store.identity(operation.source))) throw new IOException("来源已变化：" + operation.relative);
            FileStore.Node current = children(store, operation.parent, listings).get(operation.source.name);
            if (current == null ? operation.target != null : operation.target == null
                    || !current.key().equals(operation.target.key()) || !Objects.equals(operation.targetVersion, store.identity(current)))
                throw new IOException("目标已变化，请重新预览：" + operation.relative);
            if (current != null && conflict == FileStore.ConflictPolicy.SKIP) continue;
            plan.items.add(new TransferPlan.Item(operation.source, operation.parent, conflict, current, operation.targetVersion));
            plan.directoryNames.put(operation.parent.key(), listings.get(operation.parent.key()).keySet());
        }
        return plan.items.isEmpty() ? 0 : store.executePlan(plan, false).size();
    }

    private static FileStore.Node findParent(FileStore store, FileStore.Node directory, String[] path,
                                             Map<String, Map<String, FileStore.Node>> listings) throws IOException {
        for (int i = 0; i < path.length - 1; i++) {
            directory = children(store, directory, listings).get(path[i]);
            if (directory == null || !directory.directory || link(directory))
                throw new IOException("父目录不存在或为链接，请先准备目标目录");
        }
        return directory;
    }

    private static Map<String, FileStore.Node> children(FileStore store, FileStore.Node parent,
                                                        Map<String, Map<String, FileStore.Node>> listings) throws IOException {
        Map<String, FileStore.Node> known = listings.get(parent.key());
        if (known != null) return known;
        Map<String, FileStore.Node> index = new HashMap<>();
        for (FileStore.Node node : store.list(parent)) {
            if (index.putIfAbsent(node.name, node) != null) throw new IOException("目录内有重复名称");
        }
        listings.put(parent.key(), index);
        return index;
    }

    private static boolean link(FileStore.Node node) throws IOException {
        if (node.file == null) return false;
        if (!node.root) return Files.isSymbolicLink(node.file.toPath());
        int mode = Integer.parseUnsignedInt(RootDirectoryReader.stat(node.path(), "%f", false), 16);
        return android.system.OsConstants.S_ISLNK(mode);
    }

    private DirectorySync() { }
}
