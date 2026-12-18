package com.dualstack.lab;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;
import android.system.ErrnoException;
import com.dualstack.lab.FileStore.Node;
import java.io.File;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/** One local diagnostic record per attempt. Storage and pruning are serialized off the file and UI threads.
 * The journal is observational only: a logging failure must never interrupt a transfer or replay it. */
final class TransferLog implements AutoCloseable {
    static final int LIMIT = 200;
    static final int ALL = 0, ERRORS = 1, OFF = 2;
    static final String[] MODES = {"记录全部", "只记异常", "关闭记录"};
    static final String RUNNING = "进行中", SUCCESS = "成功", FAILED = "失败", PARTIAL = "未完成",
            CANCELLED = "已取消", INTERRUPTED = "已中断", WARNING = "有提醒";
    static final ExecutorService IO = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "transfer-history");
        thread.setDaemon(true);
        return thread;
    });
    private static final ThreadLocal<TransferLog> CURRENT = new ThreadLocal<>();
    private static final Pattern URI = Pattern.compile("(?i)\\b[a-z][a-z0-9+.-]*://[^\\s]+");
    private static final Pattern USER_INFO = Pattern.compile("(?i)(?:[^\\s:/@]+):[^\\s/@]+@[^\\s/]+");
    private static final Pattern SECRET = Pattern.compile(
            "(?i)(?:password|passwd|pwd|passphrase|secret|token|authorization|cookie|api[-_]?key|private[-_]?key|密码|口令)\\s*[=:：]\\s*.*");
    private static final Pattern BEARER = Pattern.compile("(?i)\\b(?:Basic|Bearer)\\s+\\S+");
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cntrl}\\u202a-\\u202e\\u2066-\\u2069]");
    private static final Pattern ERRNO = Pattern.compile("\\b(?:E[A-Z]{2,14}|[45]\\d\\d)\\b");
    private static final Set<String> PUBLIC_CODES = Set.of("ENOENT","EACCES","EPERM","EIO","EROFS","ENOSPC",
            "ENOTDIR","ENOTEMPTY","EXDEV","EEXIST","ENAMETOOLONG","EBADF","ERANGE","ETIMEDOUT","EINVAL","EPIPE");
    private static TransferHistory db;

    record Entry(String id, long started, String action, String state, String name, String source, String target,
                 String stage, String routes, String summary, String error, long elapsed, long bytes, String previous,
                 String environment) {
        boolean issue() {
            return FAILED.equals(state) || PARTIAL.equals(state) || INTERRUPTED.equals(state) || WARNING.equals(state);
        }
        boolean matches(String term) {
            if (term.isEmpty()) return true;
            for (String part : new String[] {name, state, action, stage, source, target, error, summary, routes, id, previous})
                if (part.toLowerCase(Locale.ROOT).contains(term)) return true;
            return false;
        }
        String date() {
            return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(new Date(started));
        }
        String detail() {
            return date() + "    " + action + " · " + state + "\n" + summary
                    + "\n\n文件　" + name + "\n来源　" + source + "\n目标　" + target
                    + "\n步骤　" + stage + (routes.isEmpty() ? "" : "\n方式　" + routes)
                    + (elapsed < 0 ? "" : "\n耗时　" + elapsed + " ms")
                    + (bytes < 0 ? "" : "\n处理字节　" + bytes)
                    + (error.isEmpty() ? "" : "\n\n" + error)
                    + "\n\n" + environment + "\n记录　" + id + (previous.isEmpty() ? "" : "\n重试自　" + previous);
        }
    }

    record Entries(List<Entry> rows, boolean storageIssue) {}

    static int mode(Context context) {
        int mode = context.getSharedPreferences("transfer-log", 0).getInt("mode", ALL);
        return mode >= ALL && mode <= OFF ? mode : OFF;
    }
    static void mode(Context context, int mode) {
        if (mode < ALL || mode > OFF) throw new IllegalArgumentException("日志设置无效");
        context.getSharedPreferences("transfer-log", 0).edit().putInt("mode", mode).apply();
    }
    private static int safeMode(Context context) {
        try { return mode(context); } catch (RuntimeException unavailable) { return OFF; }
    }

    private final Context context;
    private final TransferLog parent;
    private final String action, id, previous;
    private final int mode;
    private final long started = System.currentTimeMillis(), startTick = SystemClock.elapsedRealtime();
    private final long startBytes = Tasks.Progress.transferredBytes();
    private final Set<String> routes = new LinkedHashSet<>();
    private final int count;
    private Node source, target;
    private String stage = "准备传输", warning = "";
    private String networkFile;
    private int networkCompleted, networkCount;
    private long receivedBytes = -1;
    private long checkingMillis, writingMillis;
    private boolean checked, wrote;
    private boolean finished, remote;

    static TransferLog begin(Context context, TransferPlan plan, boolean move) {
        TransferPlan.Item first = plan.items.isEmpty() ? null : plan.items.get(0);
        int total = plan.items.size() + plan.skipped.size();
        if (!plan.skipped.isEmpty()) for (var item : plan.items)
            if (plan.skipped.contains(item.source().key())) total--;
        TransferLog log = new TransferLog(context, move ? "移动" : "复制", first == null ? null : first.source(),
                first == null ? null : first.parent(), total, plan.previousLog, false);
        plan.previousLog = log.id;
        return log;
    }

    static String failedBeforeStart(Context context, boolean move, Node source, Node target, String phase, Exception error) {
        try (TransferLog log = new TransferLog(context, move ? "移动" : "复制", source, target, 0, null, false)) {
            log.stage = error instanceof AccessDiagnostics.Failure denied ? denied.stage : phase;
            log.end(FAILED, "未开始写入", error);
            return log.id;
        }
    }

    static <T> T network(Context context, String action, Tasks.Job<T> work) throws Exception {
        try (TransferLog log = new TransferLog(context, action, null, null, 0, null, true)) {
            log.stage = action;
            try {
                T value = work.run();
                log.end(SUCCESS, value instanceof Integer n ? "完成 " + n + " 项" : "已完成", null);
                return value;
            } catch (Exception e) {
                String state = needsReview(e) || log.networkCompleted > 0 ? PARTIAL : stopped(e) ? CANCELLED : FAILED;
                String summary = log.networkCount > 0 ? "完成 " + log.networkCompleted + " / " + log.networkCount + " 项" : "网络传输未完成";
                log.end(state, summary, e);
                throw e;
            }
        }
    }

    private TransferLog(Context context, String action, Node source, Node target, int count, String previous, boolean remote) {
        this.context = context.getApplicationContext();
        this.action = action;
        this.count = count;
        this.source = source;
        this.target = target;
        this.remote = remote || RemoteMount.isRemote(source) || RemoteMount.isRemote(target);
        this.parent = CURRENT.get();
        this.previous = Objects.toString(previous, "");
        this.mode = parent == null ? safeMode(context) : OFF;
        this.id = mode == OFF ? "" : UUID.randomUUID().toString();
        CURRENT.set(this);
        if (mode != OFF) {
            Tasks.Progress.logId(id);
            if (mode == ALL) write(RUNNING, count > 0 ? "共 " + count + " 项" : "准备中", null);
        }
    }

    static void networkFile(String name, int completed, int total) {
        TransferLog log = CURRENT.get();
        if (log == null || !log.remote) return;
        log.networkFile = name;
        log.networkCompleted = completed;
        log.networkCount = total;
    }

    static void stage(String stage) {
        TransferLog log = CURRENT.get();
        if (log != null) log.stage = stage;
    }
    static void timed(long start, boolean checking) {
        TransferLog log = CURRENT.get();
        if (log == null || log.mode == OFF) return;
        long interval = SystemClock.elapsedRealtime() - start;
        if (checking) { log.checked = true; log.checkingMillis += interval; }
        else { log.wrote = true; log.writingMillis += interval; }
    }
    private String methodDetail() {
        String method = String.join(" → ", routes);
        if (wrote || checked) method += "\n分段　" + (wrote ? "传输及同步 " + writingMillis + " ms" : "")
                + (wrote && checked ? " · " : "") + (checked ? "核对内容 " + checkingMillis + " ms" : "");
        return method;
    }
    static void downloadReceived(long bytes) {
        TransferLog log = CURRENT.get();
        if (log != null && "下载".equals(log.action)) log.receivedBytes = bytes;
    }
    static void file(Node source, Node target) {
        TransferLog log = CURRENT.get();
        if (log == null) return;
        log.source = source;
        log.target = target;
        log.remote |= RemoteMount.isRemote(source) || RemoteMount.isRemote(target);
    }
    static void item(Node source, Node target, FileStore.ConflictPolicy policy) {
        file(source, target);
        stage("检查来源与目标");
        if (policy == FileStore.ConflictPolicy.OVERWRITE) route("确认覆盖");
        if (policy == FileStore.ConflictPolicy.RESUME_UPLOAD) route("继续上传");
    }
    static void route(String route) {
        TransferLog log = CURRENT.get();
        if (log != null) {
            log.stage = route;
            if (log.routes.size() < 12) log.routes.add(route);
        }
    }
    static void warning(Exception warning) {
        TransferLog log = CURRENT.get();
        if (log != null) log.warning = "清理临时文件时出错　" + describe(warning, log.remote);
    }
    void success(int outputs, TransferPlan plan) {
        int kept = plan.retainedEmptyDirectories + plan.retainedSourceDirectories;
        stage = "完成";
        if (!plan.items.isEmpty()) {
            // Report the selected top-level item, not whichever descendant happened to finish last.
            var first = plan.items.get(0);
            source = first.source();
            var published = plan.archiveMove == null ? plan.published : plan.archiveMove.published;
            target = outputs == 1 && count == 1 ? published.getOrDefault(source.key(), first.parent()) : first.parent();
        }
        end(kept > 0 || !warning.isEmpty() ? WARNING : SUCCESS,
                "完成 " + outputs + " 项" + (plan.skipped.isEmpty() ? "" : " · 跳过 " + plan.skipped.size() + " 项")
                        + (kept == 0 ? "" : " · 保留 " + kept + " 个来源目录"), null);
    }

    void failure(Exception failure, TransferPlan plan) {
        int published = plan.archiveMove == null ? plan.published.size() : plan.archiveMove.published.size();
        int completed = plan.settled.size();
        boolean stopping = stopped(failure);
        Throwable cause = failure;
        for (int i = 0; cause != null && i < 8; i++, cause = cause.getCause())
            if (cause instanceof AccessDiagnostics.Failure at) { stage = at.stage; break; }
        String state = needsReview(failure) || !warning.isEmpty() || published > completed ? PARTIAL
                : stopping ? CANCELLED : published > 0 ? PARTIAL : FAILED;
        String summary = "完成 " + completed + " / " + count + " 项";
        if (stopping && !state.equals(CANCELLED)) summary += " · 已停止";
        if (published > completed) summary += " · 已写入 " + (published - completed) + " 项待核对";
        if (!plan.skipped.isEmpty()) summary += " · 跳过 " + plan.skipped.size() + " 项";
        end(state, summary, failure);
    }
    // A cancelled transfer can still leave a backup, a partial upload or an unrestored document.
    // The failed rollback is often attached to the underlying cancellation rather than the wrapper.
    private static boolean needsReview(Throwable error) {
        for (int i = 0; error != null && i < 8; i++, error = error.getCause())
            if (error.getSuppressed().length > 0 || error instanceof RemoteMount.UnfinishedUpload
                    || error instanceof RemoteStorage.InterruptedUpload || error instanceof RemoteDownload.RetainedDestination
                    || error instanceof SafRecovery.RecoveryException) return true;
        return false;
    }
    private static boolean stopped(Throwable e) {
        if (Tasks.Progress.stopping()) return true;
        for (int i = 0; e != null && i < 8; i++, e = e.getCause())
            if (e instanceof Tasks.CancelledException || e instanceof InterruptedException) return true;
        return false;
    }
    private void end(String state, String summary, Exception error) {
        finished = true;
        if (mode == OFF || mode == ERRORS && (state.equals(SUCCESS) || state.equals(CANCELLED))) return;
        write(state, summary, error);
    }
    @Override public void close() {
        if (parent == null) CURRENT.remove(); else CURRENT.set(parent);
        if (!finished && mode == ALL) write(INTERRUPTED, "操作中断，请核对两侧文件", null);
    }

    private void write(String state, String summary, Exception failure) {
        try {
            long elapsed = RUNNING.equals(state) ? -1 : SystemClock.elapsedRealtime() - startTick;
            long bytes = Tasks.Progress.transferredBytes();
            String message = failure == null ? "" : describe(failure, remote);
            if (!warning.isEmpty()) message += (message.isEmpty() ? "" : "\n") + warning;
            String name = source != null ? displayName(source) : networkFile != null ? clean(networkFile) : remote ? "网络存储" : "所选项目";
            String from = location(source), to = location(target);
            if (networkFile != null) {
                boolean upload = action.equals("上传");
                from = upload ? "系统授权" : "网络存储";
                to = upload ? "网络存储" : "系统授权";
            }
            Entry row = new Entry(id, started, action, state, name, from, to, stage, methodDetail(), summary, message,
                    elapsed, receivedBytes >= 0 ? receivedBytes : bytes < 0 || startBytes < 0 ? -1 : Math.max(0L, bytes - startBytes), previous,
                    "双栈 Lab " + BuildConfig.VERSION_NAME + " · Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
            Context app = context;
            IO.execute(() -> {
                try { history(app).save(row); }
                catch (RuntimeException ignored) { /* The worker may outlive the storage context. */ }
            });
        } catch (RuntimeException ignored) { /* Never let diagnostics change the result of a file operation. */ }
    }

    private static String displayName(Node node) {
        if (RemoteMount.owns(node.uri) && node.uri.getPathSegments().isEmpty()) return "网络存储";
        return clean(node.name);
    }
    private static String location(Node node) {
        if (node == null) return "—";
        if (RemoteMount.isRemote(node)) return "网络存储";
        if (node.container != null) return "归档 · " + clean(node.path());
        if (DataDocumentsProvider.owns(node.uri)) return "Shizuku · " + clean(node.path());
        if (node.uri != null) {
            File path = FileStore.storagePath(node);
            return "系统授权 · " + clean(path == null ? node.name : path.getAbsolutePath());
        }
        return (node.root ? "Root · " : "本地 · ") + clean(node.path());
    }

    static String clean(String value) {
        if (value == null) return "";
        String s = CONTROL.matcher(value.substring(0, Math.min(value.length(), 2048))).replaceAll(" ");
        s = URI.matcher(s).replaceAll("[地址已隐藏]");
        s = USER_INFO.matcher(s).replaceAll("[地址已隐藏]");
        s = SECRET.matcher(s).replaceAll("[凭据已隐藏]");
        s = BEARER.matcher(s).replaceAll("[凭据已隐藏]");
        s = s.replace(BuildConfig.APPLICATION_ID, "[本应用]");
        return s.length() <= 720 ? s : s.substring(0, 358) + " … " + s.substring(s.length() - 358);
    }
    static String describe(Throwable failure, boolean privateMessage) {
        StringBuilder text = new StringBuilder();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        String hint = "";
        for (Throwable e = failure; e != null && seen.size() < 6 && seen.add(e); e = e.getCause()) {
            String message = Objects.toString(e.getMessage(), "");
            if (hint.isEmpty()) {
                if (message.contains("ENOSPC") || message.contains("No space left on device")) hint = "目标空间不足，请检查剩余空间。";
                else if (e instanceof SecurityException || message.contains("EACCES") || message.contains("EPERM")
                        || message.contains("Permission denied") || message.contains("Operation not permitted")) hint = "请核对来源读取权限和目标写入权限。";
                else if (message.contains("ENOENT") || message.contains("No such file or directory")) hint = "文件或目录已不存在，请刷新两侧目录。";
                else if (message.contains("EROFS")) hint = "目标存储为只读。";
            }
            if (text.length() > 0) text.append("\n原因　");
            text.append(e.getClass().getSimpleName());
            if (e instanceof ErrnoException errno) text.append(" (errno ").append(errno.errno).append(")");
            if (privateMessage) {
                // Do not record server replies, session IDs, paths, account names or authorization headers.
                if (e instanceof RemoteMount.UnfinishedUpload upload) text.append(" · ").append(upload.advice);
                else if (e instanceof RemoteStorage.InterruptedUpload) text.append(" · 请重新连接并检查远程临时文件。");
                else if (e instanceof RemoteDownload.RetainedDestination) text.append(" · 已保留下载目标，请检查保存位置。");
                var match = ERRNO.matcher(message);
                while (match.find()) if (PUBLIC_CODES.contains(match.group())) { text.append(" · ").append(match.group()); break; }
            } else if (!message.isBlank()) text.append(" · ").append(clean(message));
            for (Throwable other : e.getSuppressed()) {
                if (text.length() > 3000) break;
                text.append("\n清理　").append(other.getClass().getSimpleName());
                if (!privateMessage) text.append(" · ").append(clean(other.getMessage()));
            }
            if (text.length() > 3000) break;
        }
        if (privateMessage) text.append("\n已隐藏网络地址和服务器返回内容");
        for (StackTraceElement frame : failure.getStackTrace()) {
            if (frame.getClassName().startsWith(TransferLog.class.getPackage().getName() + ".")) {
                text.append("\n位置　").append(frame.getFileName()).append(" · ").append(frame.getMethodName())
                        .append(" (").append(frame.getLineNumber()).append(")");
                break;
            }
        }
        if (!hint.isEmpty()) text.append("\n\n").append(hint);
        return text.toString();
    }

    /** Only called on IO, never stored in public storage or settings backups. */
    private static TransferHistory history(Context context) {
        if (db == null) db = new TransferHistory(context.getApplicationContext(), "transfer-history.db");
        return db;
    }
    static Entries entries(Context context) { return history(context).entries(); }
    static void clear(Context context) { history(context).clear(); }
}
