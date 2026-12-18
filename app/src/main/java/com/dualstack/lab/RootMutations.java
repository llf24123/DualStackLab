package com.dualstack.lab;

import android.content.Context;
import android.os.Looper;
import android.os.SystemClock;
import android.system.OsConstants;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Background-only, serialized, reusable app_process mutation channel. Integration is deliberately
 * separate from FileStore/RootAccess: callers supply the root-context guards carried by Node.
 * A missing guard is snapshotted by the helper, NEVER inferred using app-side stat/canonicalPath.
 * No request, especially an interrupted mutation, is ever automatically replayed.
 */
final class RootMutations {
    private static final long REQUEST_WAIT_MS = 30000, IDLE_MS = 15000, LIFETIME_MS = 30000;
    private static final ScheduledExecutorService TIMER = Executors.newScheduledThreadPool(2, task -> {
        Thread thread = new Thread(task, "root-mutations-timer"); thread.setDaemon(true); return thread;
    });
    private static Session cached;
    private static boolean cachedRoot;
    private static ScheduledFuture<?> idle;

    static FileStore.Node create(Context context, FileStore.Node parent, String name, boolean directory) throws IOException {
        IOException localFailure = null;
        if (StorageNavigation.appManagedStorage(parent.file)) try {
            return createShared(parent, name, directory);
        } catch (RootFileOps.SharedPreparationFailure unavailable) {
            // Only a preflight failure can fall back. No create request has run or been replayed.
            // The root helper checks the original ROOT-observed guards in its own mount view.
            localFailure = unavailable;
        }
        try { return node(call(context, RootFileOps.Request.create(directorySpec(parent), name, directory))); }
        catch (IOException error) { if (localFailure != null) error.addSuppressed(localFailure); throw error; }
    }
    static String writeEmpty(Context context, FileStore.Node target, InputStream payload, long size) throws IOException {
        RootFileOps.Spec targetSpec = new RootFileOps.Spec(target.path(), target.identity, target.parentIdentity, null, false);
        RootFileOps.Result result = call(context, RootFileOps.Request.writeEmpty(targetSpec, size), true, payload);
        if (result == null || !Objects.equals(target.identity, result.identity) || !Objects.equals(target.parentIdentity, result.parentIdentity))
            throw new IOException("新文件写入返回了不同的目标身份");
        if (result.contentDigest == null || !result.contentDigest.matches("[0-9a-f]{64}"))
            throw new IOException("ROOT 写入未返回有效的目标摘要");
        return result.contentDigest;
    }
    static String copyIntoEmpty(Context context, FileStore.Node source, FileStore.Node target, long size) throws IOException {
        return copyIntoEmpty(context, source, target, size, null);
    }
    /** Null is a local admission decision only. Never replay a request sent to the helper. */
    static String copyIntoEmpty(Context context, FileStore.Node source, FileStore.Node target, long size,
                                java.util.function.Consumer<String> onPartialDigest) throws IOException {
        if (size < 4L * 1024 * 1024 || !directCandidate(source) || !directCandidate(target)) return null;
        requireWorker();
        Tasks.Progress.check();
        var from = new RootFileOps.Spec(source.path(), source.identity, source.parentIdentity, null, false);
        var to = new RootFileOps.Spec(target.path(), target.identity, target.parentIdentity, null, false);
        var result = call(context, RootFileOps.Request.copyIntoEmpty(from, to, size), true, null,
                onPartialDigest == null ? null : (event, text) -> {
                    if (event == RootFileOps.COPY_PREFIX_DIGEST) onPartialDigest.accept(text);
                    return true;
                });
        if (result == null || !to.path.equals(result.path) || !to.identity.equals(result.identity)
                || !to.parentIdentity.equals(result.parentIdentity) || !OsConstants.S_ISREG(result.mode)
                || result.size != size || result.contentDigest == null || !result.contentDigest.matches("[0-9a-f]{64}"))
            throw new IOException("ROOT 直接复制返回的目标身份、长度或摘要无效");
        return result.contentDigest;
    }
    private static boolean directCandidate(FileStore.Node node) {
        return node != null && node.root && !node.directory && node.file != null && node.container == null
                && node.uri == null && node.identity != null && node.parentIdentity != null && node.directoryIdentity == null
                && (node.unixMode < 0 || OsConstants.S_ISREG(node.unixMode));
    }
    static String replace(Context context, FileStore.Node target, InputStream payload, long size, String expected) throws IOException {
        requireWorker();
        return replace(context, target, payload, size, expected, null);
    }
    static String replace(Context context, FileStore.Node target, InputStream payload, long size, String expected,
                          ArchiveOps.ArchiveGuard destination) throws IOException {
        return replaceNode(context, target, payload, size, expected, destination).identity;
    }
    static FileStore.Node replaceNode(Context context, FileStore.Node target, InputStream payload, long size, String expected,
                                      ArchiveOps.ArchiveGuard destination) throws IOException {
        requireWorker();
        String[] fields = expected.split(":", 3);
        if (fields.length != 3 || !fields[0].matches("[0-9]+") || !fields[1].matches("[0-9]+"))
            throw new IOException("ROOT 保存基线无效");
        String parent = RootDirectoryReader.stat(target.file.getParent(), "%d:%i", true);
        RootFileOps.Spec selected = new RootFileOps.Spec(target.path(), fields[0] + ":" + fields[1], parent, null, false);
        RootFileOps.Result result = call(context, RootFileOps.Request.replace(selected, size, expected), true, payload,
                destination == null ? null : (event, name) -> { if (event == RootFileOps.STEP) destination.verify(); return true; });
        if (result == null || result.size != size || !parent.equals(result.parentIdentity)) throw new IOException("ROOT 保存返回无效结果");
        return node(result);
    }
    static FileStore.Node createShared(FileStore.Node parent, String name, boolean directory) throws IOException {
        requireWorker();
        if (!StorageNavigation.appManagedStorage(parent.file)) throw new IOException("目标不是应用可写的共享存储");
        return node(RootFileOps.createShared(RootFileOps.Request.create(sharedDirectorySpec(parent), name, directory)));
    }
    /** Same UID only. The bytes were already counted while streaming into the staging file. */
    static FileStore.Node publishLocal(FileStore.Node stage, FileStore.Node parent, String name) throws IOException {
        RootFileOps.Result result = RootFileOps.publishLocal(RootFileOps.Request.rename(spec(stage), directorySpec(parent), name, true));
        return result == null ? null : FileStore.local(new File(result.path));
    }
    static FileStore.Node moveLocal(FileStore.Node source, FileStore.Node parent, String name) throws IOException {
        RootFileOps.Result result = RootFileOps.moveShared(RootFileOps.Request.rename(spec(source), directorySpec(parent), name, true));
        return result == null ? null : FileStore.local(new File(result.path));
    }
    static FileStore.Node moveShared(FileStore.Node source, FileStore.Node parent, String name) throws IOException {
        requireWorker();
        FileStore.Node sourceParent = FileStore.directory(source.file.getParentFile(), true);
        sourceParent.directoryIdentity = source.parentIdentity;
        if (!StorageNavigation.appManagedStorage(sourceParent.file) || !StorageNavigation.appManagedStorage(parent.file))
            throw new IOException("移动路径不是应用可写的共享存储");
        String[] observed = source.identityFollowsLinks
                ? RootDirectoryReader.identities(sourceParent.path(), parent.path(), source.path())
                : RootDirectoryReader.identities(sourceParent.path(), parent.path());
        RootFileOps.Spec fromParent = sharedDirectorySpec(sourceParent, observed[0]), toParent = sharedDirectorySpec(parent, observed[1]);
        String sourceIdentity = source.identityFollowsLinks ? observed[2] : RootDirectoryReader.stat(source.path(), "%d:%i", false);
        if (source.identity != null && !source.identity.equals(sourceIdentity)) throw new IOException("移动来源在操作前已变化");
        RootFileOps.Spec from = new RootFileOps.Spec(source.path(), sourceIdentity, fromParent.directoryIdentity, source.directoryIdentity, source.identityFollowsLinks);
        return node(RootFileOps.moveShared(RootFileOps.Request.rename(from, toParent, name, true)), source);
    }
    private static RootFileOps.Spec sharedDirectorySpec(FileStore.Node directory) throws IOException {
        return sharedDirectorySpec(directory, RootDirectoryReader.stat(directory.path(), "%d:%i", true));
    }
    private static RootFileOps.Spec sharedDirectorySpec(FileStore.Node directory, String observed) throws IOException {
        String expected = directory.directoryIdentity != null ? directory.directoryIdentity : directory.identity;
        if (expected != null && !expected.equals(observed)) throw new IOException("共享目录在操作前已变化");
        return new RootFileOps.Spec(directory.path(), null, null, observed, true);
    }
    static FileStore.Node rename(Context context, FileStore.Node source, FileStore.Node parent, String name) throws IOException {
        return node(call(context, RootFileOps.Request.rename(spec(source), directorySpec(parent), name, false)), source);
    }
    /** Returns null when the non-copying fast path is unavailable and its owned staging is gone. */
    static FileStore.Node moveIfSameFileSystem(Context context, FileStore.Node source, FileStore.Node parent, String name) throws IOException {
        return node(call(context, RootFileOps.Request.rename(spec(source), directorySpec(parent), name, true)), source);
    }
    static FileStore.Node moveReplace(Context context, FileStore.Node source, FileStore.Node target, String expected) throws IOException {
        RootFileOps.Request request = RootFileOps.Request.moveReplace(spec(source), spec(target), expected);
        RootFileOps.Result result = source.root || target.root ? call(context, request) : RootFileOps.moveReplaceLocal(request);
        if (result == null) return null;
        return target.root ? node(result) : FileStore.local(target.file);
    }
    static void delete(Context context, Collection<FileStore.Node> nodes) throws IOException {
        List<RootFileOps.Spec> specs = new ArrayList<>();
        for (FileStore.Node node : nodes) specs.add(spec(node));
        call(context, RootFileOps.Request.delete(specs));
    }
    /** Owned-inode rollback: removes one entry, never recursively clears a directory. */
    static void removeEmpty(Context context, FileStore.Node node) throws IOException {
        call(context, RootFileOps.Request.deleteEmpty(List.of(spec(node))));
    }
    /** Delete only the backed-up members; new children make rmdir fail instead of being traversed. */
    static void removeBacked(Context context, List<FileStore.Node> nodes) throws IOException {
        requireWorker();
        boolean root = nodes.stream().anyMatch(node -> node.root);
        Map<Integer, List<RootFileOps.Spec>> levels = new TreeMap<>(Comparator.reverseOrder());
        for (FileStore.Node node : nodes) {
            int depth = 0; for (int i = 0; i < node.path().length(); i++) if (node.path().charAt(i) == '/') depth++;
            levels.computeIfAbsent(depth, ignored -> new ArrayList<>()).add(spec(node));
        }
        for (List<RootFileOps.Spec> specs : levels.values())
            for (int i = 0; i < specs.size(); i += 4096)
                call(context, RootFileOps.Request.deleteEmpty(specs.subList(i, Math.min(i + 4096, specs.size()))), root);
    }
    static FilePermissions.State chmod(Context context, FileStore.Node source, int mode) throws IOException {
        RootFileOps.Result result = call(context, RootFileOps.Request.chmod(spec(source), mode));
        if (result == null) throw new IOException("chmod 响应没有结果");
        return new FilePermissions.State(result.mode & 07777, result.uid, result.gid, true, false);
    }
    static void owner(Context context, FileStore.Node source, Long uid, Long gid) throws IOException {
        RootFileOps.validateOwner(uid, gid);
        RootFileOps.Result result = call(context, RootFileOps.Request.owner(spec(source), uid, gid));
        if (result == null) throw new IOException("所有者修改响应没有结果");
    }
    static void times(Context context, FileStore.Node source, Long modified, Long accessed) throws IOException {
        RootFileOps.validateTimes(modified, accessed);
        RootFileOps.Result result = call(context, RootFileOps.Request.times(spec(source), modified, accessed));
        if (result == null) throw new IOException("时间修改响应没有结果");
    }
    private static RootFileOps.Spec directorySpec(FileStore.Node node) throws IOException {
        RootFileOps.Spec selected = spec(node);
        if (node.directoryIdentity == null) return selected;
        return new RootFileOps.Spec(selected.path, null, null, node.directoryIdentity, true);
    }
    private static RootFileOps.Spec spec(FileStore.Node node) throws IOException {
        if (node == null || node.file == null || node.uri != null || node.container != null) throw new IOException("ROOT mutation 只支持本地文件系统节点");
        return new RootFileOps.Spec(node.path(), node.identity, node.parentIdentity, node.directoryIdentity, node.identityFollowsLinks);
    }
    private static FileStore.Node node(RootFileOps.Result result) { return node(result, null); }
    private static FileStore.Node node(RootFileOps.Result result, FileStore.Node source) {
        if (result == null) return null;
        File file = new File(result.path);
        boolean link = source != null && OsConstants.S_ISLNK(result.mode);
        FileStore.Node node = new FileStore.Node(file.getName(), file, null,
                link ? source.directory : OsConstants.S_ISDIR(result.mode), true, result.size, result.modified);
        node.identity = result.identity; node.parentIdentity = result.parentIdentity;
        // Preserve the observed navigation target, without stat'ing through the newly moved path.
        // Mutation identity remains the real no-follow link inode returned by the helper.
        node.directoryIdentity = link ? source.directoryIdentity : result.directoryIdentity;
        node.identityFollowsLinks = false;
        return node;
    }
    private static RootFileOps.Result call(Context context, RootFileOps.Request request) throws IOException {
        return call(context, request, true);
    }
    private static RootFileOps.Result call(Context context, RootFileOps.Request request, boolean root) throws IOException {
        return call(context, request, root, null);
    }
    private static RootFileOps.Result call(Context context, RootFileOps.Request request, boolean root, InputStream payload) throws IOException {
        return call(context, request, root, payload, null);
    }
    private static RootFileOps.Result call(Context context, RootFileOps.Request request, boolean root, InputStream payload, EventHook hook) throws IOException {
        // Do not let the UI wait on a class monitor held by an IO worker or by su authorization.
        requireWorker();
        synchronized (RootMutations.class) {
            if (idle != null) { idle.cancel(false); idle = null; }
            if (cached != null && (cachedRoot != root || !cached.isAlive() || SystemClock.elapsedRealtime() - cached.created >= LIFETIME_MS)) close();
            try {
                if (cached == null) { cached = new Session(context.getApplicationContext(), root); cachedRoot = root; }
                return cached.execute(request, hook, payload);
            } catch (DirectoryNotEmptyException retained) {
                throw retained;
            } catch (IOException | RuntimeException failure) {
                // A failed cross-profile/filesystem operation must not carry helper state into
                // the next transfer. Do not replay: the failed request may have partly completed.
                close();
                throw failure;
            } finally {
                if (cached != null && !cached.isAlive()) { cached.close(); cached = null; }
                idle = TIMER.schedule(RootMutations::close, IDLE_MS, TimeUnit.MILLISECONDS);
            }
        }
    }
    static synchronized void close() {
        if (idle != null) { idle.cancel(false); idle = null; }
        if (cached != null) { cached.close(); cached = null; }
    }
    private static void requireWorker() throws IOException {
        if (Looper.myLooper() == Looper.getMainLooper()) throw new IOException("ROOT mutation 必须在后台线程调用");
    }

    /** Launch-only shell syntax; no requested file path/name is ever interpolated into a shell. */
    static String helperCommand(Context context) {
        return "CLASSPATH=" + FileStore.quote(context.getApplicationInfo().sourceDir)
                + " exec /system/bin/app_process /system/bin com.dualstack.lab.RootFileOps";
    }
    /** Runs on the calling thread. Prefix receipts are informational, including during cancellation. */
    interface EventHook { boolean onEvent(int event, String name) throws IOException; }
    private static final class Received {
        final RootFileOps.Event event;
        final IOException error;
        Received(RootFileOps.Event event, IOException error) { this.event = event; this.error = error; }
    }

    static final class Session implements AutoCloseable {
        final long created = SystemClock.elapsedRealtime();
        final Process process;
        final int helperPid, helperUid;
        private final DataOutputStream input;
        private final BlockingQueue<Received> events = new ArrayBlockingQueue<>(32);
        private final ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        private final AtomicBoolean closed = new AtomicBoolean();
        private final Thread reader, errors;
        private volatile ScheduledFuture<?> timeout;
        private volatile InputStream activePayload;

        Session(Context context, boolean root) throws IOException {
            this(root ? RootShell.command(helperCommand(context))
                    : new ProcessBuilder("/system/bin/sh", "-c", helperCommand(context)), root);
        }
        static Session runAsForTest(Context context) throws IOException {
            return new Session(new ProcessBuilder("/system/bin/run-as", context.getPackageName(), "/system/bin/sh", "-c", helperCommand(context)), false);
        }
        private Session(ProcessBuilder builder, boolean root) throws IOException {
            requireWorker();
            process = builder.redirectErrorStream(false).start();
            input = new DataOutputStream(new BufferedOutputStream(process.getOutputStream()));
            reader = new Thread(() -> {
                try (DataInputStream output = new DataInputStream(new BufferedInputStream(process.getInputStream()))) {
                    while (!closed.get()) events.put(new Received(RootFileOps.Event.read(output), null));
                } catch (IOException error) { events.offer(new Received(null, error)); }
                catch (InterruptedException error) { Thread.currentThread().interrupt(); }
            }, "root-mutations-output");
            errors = new Thread(() -> {
                try (InputStream error = process.getErrorStream()) {
                    byte[] buffer = new byte[2048]; int count;
                    while ((count = error.read(buffer)) != -1) synchronized (stderr) {
                        int keep = Math.min(count, 8192 - stderr.size());
                        if (keep > 0) stderr.write(buffer, 0, keep);
                        // Continue draining after the cap so verbose ART/su stderr cannot block the helper.
                    }
                } catch (IOException ignored) { }
            }, "root-mutations-stderr");
            reader.setDaemon(true); errors.setDaemon(true); reader.start(); errors.start();
            int pid, uid;
            armTimeout();
            try {
                RootFileOps.Event ready = next();
                if (ready.code != RootFileOps.READY) throw new IOException("ROOT helper 没有 READY");
                pid = ready.pid; uid = ready.uid;
                if (pid <= 0 || (root ? uid != 0 : uid != android.os.Process.myUid())) throw new IOException("helper UID 不符合请求：" + uid);
            } catch (IOException error) { abort(); throw diagnostic(error); }
            finally { disarmTimeout(); }
            helperPid = pid; helperUid = uid;
        }

        RootFileOps.Result execute(RootFileOps.Request request, EventHook hook) throws IOException {
            return execute(request, hook, null);
        }
        synchronized RootFileOps.Result execute(RootFileOps.Request request, EventHook hook, InputStream payload) throws IOException {
            requireWorker();
            boolean streaming = request.operation == RootFileOps.WRITE_EMPTY || request.operation == RootFileOps.REPLACE;
            if (streaming && payload == null) throw new IOException("写入请求缺少来源流");
            byte[] requestBytes = request.encode(); // Serialize completely BEFORE touching the helper's pipe.
            byte[] buffer = streaming ? new byte[RootFileOps.PAYLOAD_LIMIT] : null;
            if (!isAlive()) throw new IOException("ROOT helper 已关闭；请求未发送");
            boolean prepared = false, cancelling = false, prefixReceived = false;
            long bytesSent = 0;
            IOException callbackFailure = null;
            activePayload = payload;
            armTimeout();
            try {
                input.writeInt(requestBytes.length); input.write(requestBytes); input.flush();
                while (true) {
                    RootFileOps.Event event = next();
                    armTimeout();
                    if (prefixReceived && event.code != RootFileOps.ERROR && event.code != RootFileOps.CANCELLED)
                        throw new IOException("ROOT 直接复制在失败摘要后仍有数据");
                    switch (event.code) {
                        case RootFileOps.PREPARED:
                            if (prepared) throw new IOException("重复 PREPARED");
                            prepared = true;
                            if (hook != null) try { if (!hook.onEvent(event.code, event.text)) cancelling = true; }
                            catch (IOException error) { callbackFailure = error; cancelling = true; }
                            break;
                        case RootFileOps.STEP:
                            if (!prepared) throw new IOException("STEP 早于 PREPARED");
                            if (!cancelling) try {
                                // FileStore already counted this file. Writer and sync gates only check cancellation.
                                if (request.operation == RootFileOps.COPY_INTO_EMPTY || request.operation == RootFileOps.WRITE_EMPTY)
                                    Tasks.Progress.check();
                                else Tasks.Progress.step(event.text);
                                if (hook != null && !hook.onEvent(event.code, event.text)) cancelling = true;
                            } catch (IOException error) { callbackFailure = error; cancelling = true; }
                            input.writeBoolean(!cancelling); input.flush();
                            break;
                        case RootFileOps.OK:
                            if (!prepared || cancelling) throw new IOException("ROOT helper 非法 OK 边界");
                            if (request.operation == RootFileOps.COPY_INTO_EMPTY && bytesSent != request.size)
                                throw new IOException("ROOT 直接复制进度与目标长度不符");
                            return event.result;
                        case RootFileOps.COPY_BYTES:
                            if (!prepared || cancelling || request.operation != RootFileOps.COPY_INTO_EMPTY)
                                throw new IOException("ROOT 直接复制进度次序错误");
                            int block;
                            try { block = Integer.parseInt(event.text); }
                            catch (NumberFormatException invalid) { throw new IOException("ROOT 直接复制进度无效", invalid); }
                            if (block <= 0 || block > RootFileOps.PAYLOAD_LIMIT || block > request.size - bytesSent)
                                throw new IOException("ROOT 直接复制进度越界");
                            bytesSent += block;
                            Tasks.Progress.bytes(block);
                            try {
                                if (hook != null && !hook.onEvent(event.code, event.text)) cancelling = true;
                                Tasks.Progress.check();
                            } catch (IOException error) { callbackFailure = error; cancelling = true; }
                            input.writeBoolean(!cancelling); input.flush();
                            break;
                        case RootFileOps.COPY_PREFIX_DIGEST:
                            if (!prepared || request.operation != RootFileOps.COPY_INTO_EMPTY || !event.text.matches("[0-9a-f]{64}"))
                                throw new IOException("ROOT 直接复制失败摘要无效");
                            prefixReceived = true;
                            if (hook != null) hook.onEvent(event.code, event.text);
                            break;
                        case RootFileOps.READ_PAYLOAD:
                            if (!prepared || cancelling || buffer == null) throw new IOException("ROOT helper 非法数据请求边界");
                            int count;
                            try {
                                Tasks.Progress.check(); count = payload.read(buffer);
                                if (count == 0) {
                                    int single = payload.read(); count = single == -1 ? -1 : 1;
                                    if (single != -1) buffer[0] = (byte) single;
                                }
                                // Pipes often yield only a few KiB per read. Fill a frame for large,
                                // known-length files before paying another helper round trip.
                                int frame = (int) Math.min(buffer.length, Math.max(0L, request.size - bytesSent));
                                while (request.size >= buffer.length && count > 0 && count < frame) {
                                    Tasks.Progress.check();
                                    int more = payload.read(buffer, count, frame - count);
                                    if (more <= 0) break;
                                    count += more;
                                }
                                Tasks.Progress.check();
                            } catch (IOException error) { callbackFailure = error; cancelling = true; count = -2; }
                            input.writeInt(count);
                            if (count > 0) input.write(buffer, 0, count);
                            input.flush();
                            if (count > 0) { bytesSent += count; Tasks.Progress.bytes(count); }
                            break;
                        case RootFileOps.VERIFY:
                            if (!prepared || request.operation != RootFileOps.REPLACE) throw new IOException("ROOT helper 非法校验边界");
                            if (!cancelling) try {
                                Tasks.Progress.check(); Tasks.Progress.phase("校验来源");
                                if (hook != null && !hook.onEvent(event.code, event.text)) cancelling = true;
                            } catch (IOException error) { callbackFailure = error; cancelling = true; }
                            input.writeBoolean(!cancelling); input.flush();
                            break;
                        case RootFileOps.ERROR:
                            // A complete ERROR terminates exactly one request; it is not a transport retry.
                            if (request.operation == RootFileOps.DELETE_EMPTY && event.errno == OsConstants.ENOTEMPTY)
                                throw new DirectoryNotEmptyException(event.text);
                            throw new RemoteFailure(event.text);
                        case RootFileOps.CANCELLED:
                            if (!prepared || !cancelling) throw new IOException("意外 CANCELLED");
                            if (callbackFailure instanceof Tasks.CancelledException) throw callbackFailure;
                            if (callbackFailure != null) throw new SourceFailure(callbackFailure);
                            throw new Tasks.CancelledException();
                        default: throw new IOException("ROOT helper 响应顺序错误");
                    }
                }
            } catch (DirectoryNotEmptyException | RemoteFailure | SourceFailure | Tasks.CancelledException error) {
                throw error;
            } catch (IOException error) {
                abort(); throw diagnostic(error);
            } catch (RuntimeException error) {
                abort(); throw new IOException("STEP 回调失败；已关闭会话，绝不重放请求", error);
            } finally { activePayload = null; disarmTimeout(); }
        }
        private RootFileOps.Event next() throws IOException {
            try {
                Received received = events.poll(REQUEST_WAIT_MS, TimeUnit.MILLISECONDS);
                if (received == null) throw new IOException("ROOT helper 响应超过 30 秒；已停止，未重放，部分操作可能已完成");
                if (received.error != null) throw received.error;
                return received.event;
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt(); throw new IOException("ROOT helper 等待已中断；部分操作可能已完成", error);
            }
        }
        boolean isAlive() { return !closed.get() && process.isAlive(); }
        private void armTimeout() {
            disarmTimeout(); timeout = TIMER.schedule(this::abort, REQUEST_WAIT_MS, TimeUnit.MILLISECONDS);
        }
        private void disarmTimeout() { ScheduledFuture<?> timer = timeout; if (timer != null) timer.cancel(false); timeout = null; }
        private IOException diagnostic(IOException cause) {
            String details;
            synchronized (stderr) { details = new String(stderr.toByteArray(), StandardCharsets.UTF_8).trim(); }
            return new IOException(cause.getMessage() + (details.isEmpty() ? "" : "\n" + details), cause);
        }
        private void abort() {
            if (!closed.compareAndSet(false, true)) return;
            InputStream payload = activePayload; activePayload = null;
            if (payload != null) {
                // Closing an Android pipe/source releases a blocked read on the caller. Keep
                // source-specific close implementations off the protocol watchdog thread.
                Thread closeSource = new Thread(() -> { try { payload.close(); } catch (IOException ignored) { } }, "root-copy-close-source");
                closeSource.setDaemon(true); closeSource.start();
            }
            // Destroy first: a writer blocked on a full pipe must not prevent the timeout thread closing it.
            process.destroy(); if (process.isAlive()) process.destroyForcibly();
            try { process.getOutputStream().close(); } catch (IOException ignored) { }
            try { process.getInputStream().close(); } catch (IOException ignored) { }
            try { process.getErrorStream().close(); } catch (IOException ignored) { }
            reader.interrupt(); errors.interrupt();
            events.offer(new Received(null, new IOException("ROOT helper 会话已终止；未重放请求")));
            // If a su supervisor outlives Process.destroy, EOF or the helper's own 29s watchdog
            // terminates the ART child. We never kill arbitrary pids or run a broad pkill command.
        }
        void closeGracefullyForTest() throws IOException {
            if (closed.get()) return;
            try {
                input.close(); // stdin EOF is the normal helper shutdown protocol, including idle retirement.
                if (!process.waitFor(2, TimeUnit.SECONDS)) throw new IOException("ROOT helper 未在 EOF 后退出");
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt(); throw new IOException("等待 helper 退出已中断", error);
            } finally { disarmTimeout(); abort(); }
        }
        @Override public void close() {
            try { closeGracefullyForTest(); } catch (IOException ignored) { abort(); }
        }
    }
    private static final class RemoteFailure extends IOException { RemoteFailure(String message) { super(message); } }
    private static final class SourceFailure extends IOException {
        SourceFailure(IOException cause) { super(cause.getMessage(), cause); }
    }
    private RootMutations() { }
}
