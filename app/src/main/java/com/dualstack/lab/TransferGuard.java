package com.dualstack.lab;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import com.dualstack.lab.FileStore.Node;
import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Structural checks are linear in path depth. No recursive scan or payload I/O here. */
final class TransferGuard {
    private TransferGuard() {}

    private final Map<String, String> inputs = new HashMap<>();
    private final Set<String> containers = new HashSet<>();

    static TransferGuard validate(TransferPlan plan, boolean move) throws IOException {
        var guard = new TransferGuard();
        Set<String> keys = new HashSet<>();
        Set<String> folders = new HashSet<>();
        boolean protectPaths = false;
        for (TransferPlan.Item item : plan.items) {
            Tasks.Progress.check();
            Node source = item.source();
            FileStore.checkName(source.name);
            if (!keys.add(source.key())) throw new IOException("传输列表有重复来源：" + source.name);
            if (move && source.directory) folders.add(path(source));
            protectPaths |= item.policy() == FileStore.ConflictPolicy.OVERWRITE || source.container != null
                    || item.parent().container != null;
        }
        if (keys.size() < 2 || !protectPaths && folders.isEmpty()) return guard;
        for (TransferPlan.Item item : plan.items) {
            Tasks.Progress.check();
            Node source = item.source();
            String path = path(source);
            if (guard.inputs.put(path, source.key()) != null)
                throw new IOException("传输列表重复指向同一来源：" + source.name);
            if (move) rejectUnder(path, folders, source.name);
            for (Node container = source.container; container != null; container = container.container) {
                String archive = path(container);
                guard.containers.add(archive);
                if (move) rejectUnder(archive, folders, source.name);
            }
        }
        if (move && !java.util.Collections.disjoint(guard.containers, guard.inputs.keySet()))
            throw new IOException("请分开移动压缩包和包内项目");
        if (move && !folders.isEmpty()) {
            Set<String> checked = new HashSet<>();
            for (TransferPlan.Item item : plan.items) {
                Node target = item.parent();
                if (!checked.add(target.key())) continue;
                for (; target != null; target = target.container) {
                    String path = path(target);
                    if (folders.contains(path)) throw new IOException("不能写入本批次待移动的目录");
                    rejectUnder(path, folders, target.name);
                }
            }
        }
        return guard;
    }

    private static void rejectUnder(String path, Set<String> folders, String name) throws IOException {
        if (folders.isEmpty()) return;
        for (int slash = path.lastIndexOf('/'); slash > 0; slash = path.lastIndexOf('/', slash - 1))
            if (folders.contains(path.substring(0, slash)))
                throw new IOException("移动项目包含已选目录的子项：" + name);
    }

    void checkOverwrite(TransferPlan.Item item) throws IOException {
        Node target = item.existing(), parent = item.parent();
        if (target.file != null && (parent.file == null || target.file.getParentFile() == null
                || !target.file.getParentFile().getCanonicalFile().equals(parent.file.getCanonicalFile())))
            throw new IOException("覆盖目标不在已确认的目录中：" + target.name);
        if (parent.container != null && (target.container == null || !target.container.key().equals(parent.container.key())
                || !target.entry.equals(parent.entry + target.name)))
            throw new IOException("覆盖的归档条目与目标目录不符：" + target.name);
        if (inputs.isEmpty()) return;
        String destination = path(target);
        String other = inputs.get(destination);
        if (containers.contains(destination) || other != null && !other.equals(item.source().key()))
            throw new IOException("不能覆盖本批次的其他来源或其归档：" + target.name);
    }

    private static String path(Node node) throws IOException {
        if (node.container != null) {
            String entry = node.entry;
            return "archive:" + node.container.key() + "!/" + (entry.endsWith("/") ? entry.substring(0, entry.length() - 1) : entry);
        }
        File path = FileStore.storagePath(node);
        if (path != null) return "file:" + StorageNavigation.primaryPath(path.getCanonicalFile());
        if (node.uri != null && android.provider.DocumentsContract.isTreeUri(node.uri)
                && node.uri.getPathSegments().contains("document"))
            return "tree:" + node.uri.getAuthority() + "/" + android.provider.DocumentsContract.getDocumentId(node.uri);
        return node.key();
    }

    static String directory(Node node) throws IOException {
        if (node.root) {
            String id = RootDirectoryReader.stat(node.path(), "%d:%i", true);
            String selected = node.directoryIdentity != null ? node.directoryIdentity : node.identity;
            if (selected != null && !selected.equals(id)) throw new IOException("目标目录已被替换：" + node.name);
            return id;
        }
        try {
            var stat = Os.stat(node.path());
            if (!OsConstants.S_ISDIR(stat.st_mode)) throw new IOException("目标已不是目录：" + node.name);
            String id = FileStore.fileIdentity(stat);
            String selected = node.directoryIdentity == null ? node.identity : node.directoryIdentity;
            if (selected != null && !selected.equals(id)) throw new IOException("目标目录已被替换：" + node.name);
            return id;
        } catch (ErrnoException e) { throw new IOException("无法访问目标目录：" + node.name, e); }
    }

    static void requireDirectory(Node node, String expected) throws IOException {
        if (!expected.equals(directory(node))) throw new IOException("目标目录在传输期间已变化：" + node.name);
    }

    static void requireSelection(Node node) throws IOException {
        if (node.file == null || node.identity == null) return;
        String current;
        if (node.root) {
            current = RootDirectoryReader.stat(node.path(), "%d:%i", node.identityFollowsLinks);
        } else try {
            var stat = node.identityFollowsLinks ? Os.stat(node.path()) : Os.lstat(node.path());
            current = FileStore.fileIdentity(stat);
        } catch (ErrnoException error) { throw new IOException("无法读取已选来源：" + node.name, error); }
        if (!current.equals(node.identity)) throw new IOException("所选来源已被替换，请刷新后重试：" + node.name);
    }
}
