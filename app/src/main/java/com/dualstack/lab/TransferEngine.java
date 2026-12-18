package com.dualstack.lab;

import com.dualstack.lab.FileStore.ConflictPolicy;
import com.dualstack.lab.FileStore.Node;
import com.dualstack.lab.FileStore.OutputVersion;
import com.dualstack.lab.TransferPlan.Item;
import java.io.IOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.util.*;
import java.util.function.Consumer;

/** One attempt at a batch. TransferPlan holds the receipts needed across attempts.
 * An output can be published before its source is removed. Never send it through
 * the writer twice, and never remove an unverified source on a retry. */
final class TransferEngine {
    private final FileStore store;
    private final TransferPlan plan;
    private final boolean move;
    private final Map<String, Set<String>> names = new HashMap<>();
    private final Set<String> checkedRootParents = new HashSet<>();
    private final Map<Node, String> verified = new HashMap<>();
    private final Consumer<Node> retained;
    private final Map<String, List<Item>> archives = new LinkedHashMap<>();

    TransferEngine(FileStore store, TransferPlan plan, boolean move, Consumer<Node> retained) {
        this.store = store;
        this.plan = plan;
        this.move = move;
        this.retained = node -> {
            plan.retainedSourceDirectories++;
            if (retained != null) retained.accept(node);
        };
    }

    List<Node> run() throws IOException {
        List<Node> pending = new ArrayList<>();
        for (Item item : plan.items) {
            String key = item.source().key();
            if (!plan.published.containsKey(key) && !plan.skipped.contains(key)
                    && (plan.archiveMove == null || !plan.archiveMove.published.containsKey(key))) pending.add(item.source());
        }
        Tasks.Progress.replan(pending, move ? "移动文件" : "复制文件");
        try (var log = TransferLog.begin(store.context(), plan, move)) {
            try {
                Tasks.Progress.check();
                prepare();
                if (canUseArchiveSession()) {
                    Item first = plan.items.get(0);
                    if (plan.archiveMove == null)
                        plan.archiveMove = new FileStore.ArchiveMoveRecovery(pending, first.parent(), null);
                    TransferLog.route("批量移出归档");
                    var outputs = store.runArchiveMove(plan.archiveMove, names.get(first.parent().key()), node -> {});
                    log.success(outputs.size(), plan);
                    return outputs;
                }
                transfer();
                if (move) {
                    finishMoves();
                    cleanMergedFolders();
                }
                log.success(plan.published.size(), plan);
                return new ArrayList<>(plan.published.values());
            } catch (IOException | RuntimeException failure) {
                log.failure(failure, plan);
                if (failure instanceof Tasks.PartialTransferException || plan.published.isEmpty()) throw failure;
                if (failure instanceof Tasks.CancelledException && plan.settled.containsAll(plan.published.keySet()))
                    throw failure;
                throw new TransferPlan.Incomplete(plan, failure);
            }
        }
    }

    private void prepare() throws IOException {
        TransferLog.stage("检查传输计划");
        TransferGuard guard = TransferGuard.validate(plan, move);
        Set<String> verifiedMerges = new HashSet<>();
        for (var target : plan.mergedTargets.entrySet()) {
            Tasks.Progress.check();
            Node directory = target.getKey();
            Node archive = directory.container;
            String committed = archive == null ? null : plan.committedArchives.get(archive.key());
            if (committed != null) {
                // Our own rewrite changed the inode. Verify the committed archive, never
                // the stale pre-merge inode, before retrying any outstanding cleanup.
                if (verifiedMerges.add(archive.key())) store.checkRevision(archive, committed);
            } else if (!target.getValue().equals(store.transferDirectoryIdentity(directory)))
                throw new IOException("合并目标目录已变化：" + directory.name);
        }
        plan.directoryNames.forEach((key, value) -> names.put(key, new HashSet<>(value)));
        Map<String, Map<String, Node>> overwriteTargets = new HashMap<>();
        Set<String> refreshed = new HashSet<>();
        Set<String> reserved = new HashSet<>();
        // An explicit OVERWRITE from the non-UI API applies to what existed at
        // admission, not to a sibling from this batch that happens to share a name.
        for (int i = 0; i < plan.items.size(); i++) {
            Tasks.Progress.check();
            Item item = plan.items.get(i);
            Node source = item.source(), parent = item.parent();
            String key = source.key();
            TransferLog.item(source, parent, item.policy());
            String targetKey = parent.key() + "\0" + source.name;
            // Keeping a duplicate under a new name does not reserve the existing original.
            // A later explicit overwrite of that original is still a valid user choice.
            boolean usesOriginal = item.policy() != ConflictPolicy.KEEP_BOTH
                    || !plan.directoryNames.getOrDefault(parent.key(), Set.of()).contains(source.name);
            boolean prior = usesOriginal && !reserved.add(targetKey);
            if (plan.settled.contains(key) || plan.skipped.contains(key)) continue;
            if (move) FileStore.checkRemoval(source);
            if (move && (RemoteMount.isRemote(source) || RemoteMount.isRemote(parent)))
                throw new IOException("远程文件请先复制，核对后再删除来源");
            checkParent(parent);
            store.checkCopy(source, parent);
            if (plan.published.containsKey(key)) {
                verifyPending(item);
                continue;
            }
            if ((!plan.published.isEmpty() || plan.archiveMove != null && !plan.archiveMove.published.isEmpty())
                    && item.policy() == ConflictPolicy.KEEP_BOTH && parent.container == null
                    && refreshed.add(parent.key())) {
                TransferLog.stage("复查重试目标");
                names.computeIfAbsent(parent.key(), ignored -> new HashSet<>()).addAll(store.listNames(parent));
            }
            if (item.policy() == ConflictPolicy.OVERWRITE && item.existing() == null) {
                Map<String, Node> targets = overwriteTargets.get(parent.key());
                if (targets == null) {
                    targets = new HashMap<>();
                    for (Node node : store.list(parent)) if (targets.put(node.name, node) != null)
                        throw new IOException("目标存在多个同名项目：" + node.name);
                    overwriteTargets.put(parent.key(), targets);
                    names.putIfAbsent(parent.key(), new HashSet<>(targets.keySet()));
                }
                Node target = prior || !names.get(parent.key()).contains(source.name) ? null : targets.get(source.name);
                if (target == null && !prior && names.get(parent.key()).contains(source.name))
                    throw new IOException("目标项目已变化，请刷新后重试：" + source.name);
                item = target == null ? new Item(source, parent, ConflictPolicy.KEEP_BOTH, null, null)
                        : new Item(source, parent, ConflictPolicy.OVERWRITE, target, store.transferTargetVersion(target, move));
                plan.items.set(i, item);
            }
            if (item.policy() == ConflictPolicy.OVERWRITE) {
                Node target = item.existing();
                if (prior || source.directory || target.directory || !target.name.equals(source.name))
                    throw new IOException("只能替换已确认的同名普通文件：" + source.name);
                guard.checkOverwrite(item);
                store.checkContainerOverwrite(source, target);
                if (!RemoteMount.owns(target.uri) && !store.matchesTransferTarget(target, item.expected()))
                    throw new IOException("目标在确认后发生变化，请重新选择：" + target.name);
            }
            if (parent.container != null)
                archives.computeIfAbsent(parent.container.key(), k -> new ArrayList<>()).add(item);
        }
        for (Item item : plan.items) {
            Node output = plan.published.get(item.source().key());
            Set<String> used = names.get(item.parent().key());
            if (output != null && used != null) used.add(output.name);
        }
    }

    private void checkParent(Node parent) throws IOException {
        if (!parent.directory) throw new IOException("目标不是目录：" + parent.name);
        if (parent.file == null) return;
        Node effective = RootAccess.automatic(parent);
        // The Root helper also checks the pinned directory at every mutation.
        if (effective.root && !checkedRootParents.add(parent.key())) return;
        String guard = plan.directoryGuards.get(parent.key());
        if (guard == null) {
            guard = TransferGuard.directory(effective);
            plan.directoryGuards.put(parent.key(), guard);
            if (parent.directoryIdentity == null) parent.directoryIdentity = guard;
        } else TransferGuard.requireDirectory(effective, guard);
    }

    private void verifyPending(Item item) throws IOException {
        String key = item.source().key();
        if (plan.moveMembers.containsKey(key)) return; // A partly consumed tree is verified member by member.
        TransferLog.stage("核对上次写入");
        OutputVersion version = plan.versions.get(key);
        OutputVersion current = store.verifiedOutputVersion(plan.published.get(key), verified);
        if (version == null && store.contentSignature(item.source(), new HashSet<>()).equals(current.content())) {
            plan.versions.put(key, current);
        } else if (!current.equals(version)) throw new IOException("已写入的文件发生变化，请检查后重新操作：" + item.source().name);
    }

    private boolean canUseArchiveSession() {
        if (!move || plan.items.isEmpty() || !plan.merged.isEmpty() || !plan.published.isEmpty()) return false;
        Item first = plan.items.get(0);
        if (!FileStore.canBatchArchiveMove(first.source(), first.parent())) return false;
        for (Item item : plan.items)
            if (item.policy() != ConflictPolicy.KEEP_BOTH || item.source().container == null
                    || !first.source().container.key().equals(item.source().container.key())
                    || !first.parent().key().equals(item.parent().key())) return false;
        return true;
    }

    private void transfer() throws IOException {
        try (var views = store.new ArchiveReads()) {
            // Capture all archive baselines before any destination is changed.
            if (move) for (Item item : plan.items) {
                Node container = item.source().container;
                if (container != null && !plan.settled.contains(item.source().key())
                        && !plan.archiveRevisions.containsKey(container.key())) {
                    TransferLog.item(item.source(), item.parent(), item.policy());
                    TransferLog.stage("检查来源归档");
                    plan.archiveRevisions.put(container.key(), store.fingerprint(container));
                }
            }
            for (Item item : plan.items) {
                Node source = item.source(), parent = item.parent();
                String key = source.key();
                if (plan.published.containsKey(key) || plan.skipped.contains(key) || parent.container != null) continue;
                TransferLog.item(source, parent, item.policy());
                Tasks.Progress.check();
                checkParent(parent);
                TransferGuard.requireSelection(RootAccess.automatic(source));
                boolean removeEntry = move && source.container != null;
                Node output = store.transferOne(item, move && !removeEntry, names, null, retained, (published, members) -> {
                    plan.published.put(key, published);
                    plan.moveMembers.put(key, members);
                });
                if (output == null) { plan.skipped.add(key); Tasks.Progress.noPayload(source); continue; }
                plan.published.put(key, output);
                if (removeEntry) plan.versions.put(key, store.verifiedOutputVersion(output, verified));
                else {
                    plan.settled.add(key);
                    plan.moveMembers.remove(key);
                }
            }
        }
        // Release read sessions before replacing their underlying ZIP/7z.
        for (List<Item> group : archives.values()) {
            Map<String, Node> outputs = store.publishArchiveGroup(group, move, plan);
            plan.published.putAll(outputs);
            for (Item item : group) {
                Node source = item.source();
                String key = source.key();
                if (!outputs.containsKey(key)) { plan.skipped.add(key); Tasks.Progress.noPayload(source); continue; }
                boolean same = source.container != null && FileStore.sameOuterArchive(source.container, item.parent().container);
                if (!move || same) plan.settled.add(key);
                else if (!plan.moveMembers.containsKey(key)) plan.versions.put(key, store.outputVersion(outputs.get(key)));
            }
        }
    }

    private void finishMoves() throws IOException {
        Map<String, List<Node>> removals = new LinkedHashMap<>();
        Map<String, ArchiveOps.ArchiveGuard> guards = new HashMap<>();
        for (Item item : plan.items) {
            Node source = item.source();
            String key = source.key();
            Node output = plan.published.get(key);
            if (output == null || plan.settled.contains(key)) continue;
            TransferLog.item(source, output, item.policy());
            TransferLog.stage("核对移动结果");
            Tasks.Progress.check();
            var members = plan.moveMembers.get(key);
            if (members != null) {
                ArchiveOps.ArchiveGuard archive = null;
                if (output.container != null) {
                    String target = output.container.key();
                    archive = guards.get(target);
                    if (archive == null) {
                        archive = store.committedArchiveGuard(output.container, plan.committedArchives.get(target));
                        guards.put(target, archive);
                    }
                }
                members.remove(retained, archive);
                plan.settled.add(key);
                plan.moveMembers.remove(key);
            } else {
                if (source.container == null || !plan.versions.containsKey(key))
                    throw new IOException("缺少来源清理记录，已保留来源：" + source.name);
                OutputVersion version = plan.versions.get(key);
                store.verifyOutput(output, version, verified);
                if (!store.contentSignature(source, new HashSet<>()).equals(version.content()))
                    throw new IOException("移动来源内容发生变化，来源保留：" + source.name);
                removals.computeIfAbsent(source.container.key(), k -> new ArrayList<>()).add(source);
            }
        }
        for (List<Node> entries : removals.values()) {
            Node container = entries.get(0).container;
            TransferLog.file(container, plan.published.get(entries.get(0).key()));
            TransferLog.stage("移除归档中的来源");
            store.removeArchiveEntries(container, entries, plan.archiveRevisions.get(container.key()), () -> {
                for (Node entry : entries) store.verifyOutput(plan.published.get(entry.key()), plan.versions.get(entry.key()), verified);
            });
            for (Node entry : entries) plan.settled.add(entry.key());
        }
    }

    private void cleanMergedFolders() throws IOException {
        if (plan.merged.isEmpty()) return;
        TransferLog.stage("清理已合并的空目录");
        List<Node> directories = new ArrayList<>(plan.merged);
        Collections.reverse(directories);
        directories.sort(Comparator.comparingInt((Node n) -> n.entry == null ? 0 : n.entry.length()).reversed());
        Map<String, List<Node>> empty = new LinkedHashMap<>();
        Map<String, String> revisions = new HashMap<>();
        Set<String> pending = new HashSet<>();
        for (Node directory : directories) {
            Tasks.Progress.check();
            if (plan.removedSources.contains(directory.key())) continue;
            TransferLog.file(directory, null);
            if (directory.container != null) {
                String key = directory.container.key();
                if (!revisions.containsKey(key)) revisions.put(key, store.fingerprint(directory.container));
                if (store.list(directory).stream().anyMatch(child -> !pending.contains(child.key()))) continue;
                pending.add(directory.key());
                empty.computeIfAbsent(key, k -> new ArrayList<>()).add(directory);
            } else {
                FileStore.checkRemoval(directory);
                TransferGuard.requireSelection(directory);
                if (!store.list(directory).isEmpty()) continue;
                try {
                    if (directory.root) RootMutations.removeEmpty(store.context(), directory);
                    else if (directory.file != null) {
                        TransferGuard.requireSelection(directory);
                        Files.delete(directory.file.toPath());
                    } else plan.retainedEmptyDirectories++; // No non-recursive rmdir in SAF.
                } catch (DirectoryNotEmptyException concurrentArrival) { plan.retainedEmptyDirectories++; }
                plan.removedSources.add(directory.key());
            }
        }
        for (var group : empty.entrySet()) {
            List<Node> nodes = group.getValue();
            TransferLog.file(nodes.get(0).container, null);
            store.removeArchiveEntries(nodes.get(0).container, nodes, revisions.get(group.getKey()));
            for (Node folder : nodes) plan.removedSources.add(folder.key());
        }
    }
}
