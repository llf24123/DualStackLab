package com.dualstack.lab;

import android.content.Context;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Completed reports survive recreation; only one page is decoded for presentation. */
final class CompareReport {
    static final int PAGE_SIZE = 200;
    private static final long DAY = 86_400_000L;
    private static final int KEEP_RECENT = 8;
    private static final Set<File> writing = new HashSet<>();
    private static final Set<Stored> readers = Collections.newSetFromMap(new WeakHashMap<>());

    record Row(String name, String label, String left, String right, String detail,
               String leftSha, String rightSha, boolean hashesRequired) {
        Row(String name, String label, String left, String right, String detail) {
            this(name, label, left, right, detail, null, null, false);
        }
    }
    static final class Stored {
        final File directory; final String id, heading; final boolean hashesRequired; final long files; final int count;
        Stored(File directory, String id, JSONObject metadata) throws JSONException {
            this.directory = directory; this.id = id; heading = metadata.getString("heading");
            hashesRequired = metadata.optBoolean("sha256", heading.contains("校验：SHA-256"));
            files = metadata.getLong("files"); count = metadata.getInt("count");
        }
        List<Row> page(int page) throws IOException {
            List<Row> result = new ArrayList<>(); if (page < 0 || (long)page * PAGE_SIZE >= count) return result;
            try (RandomAccessFile data = new RandomAccessFile(new File(directory, id + ".rows"), "r");
                 RandomAccessFile index = new RandomAccessFile(new File(directory, id + ".idx"), "r")) {
                index.seek((long)page * 8); data.seek(index.readLong());
                for (int i = 0; i < Math.min(PAGE_SIZE, count - page * PAGE_SIZE); i++) result.add(readRow(data, hashesRequired));
            } return result;
        }
        void export(OutputStream stream) throws IOException {
            Writer out = new BufferedWriter(new OutputStreamWriter(stream, StandardCharsets.UTF_8)); out.write(heading);
            try (RandomAccessFile data = new RandomAccessFile(new File(directory, id + ".rows"), "r")) {
                for (int i = 0; i < count; i++) {
                    Tasks.Progress.check(); Row row = readRow(data, hashesRequired);
                    out.write(row.label + "\t" + escape(row.name) + "\t当前：" + escape(row.left) + "\t另一：" + escape(row.right));
                    if (!row.detail.isEmpty()) out.write("\t" + escape(row.detail)); out.write('\n');
                }
            } out.flush();
        }
    }
    static Stored create(Context context, FileStore store, FileStore.Node left, FileStore.Node right,
                         DirectoryCompare.Options options, DirectoryCompare.Scan scan) throws Exception {
        File directory = directory(context); String id = UUID.randomUUID().toString();
        File rows = new File(directory, id + ".rows"), index = new File(directory, id + ".idx"), meta = new File(directory, id + ".json");
        synchronized (CompareReport.class) { writing.add(meta); }
        int[] count = {0}; boolean complete = false;
        try {
            DirectoryCompare.Report report;
            try (RandomAccessFile data = new RandomAccessFile(rows, "rw"); RandomAccessFile offsets = new RandomAccessFile(index, "rw")) {
                report = scan.run(store, left, right, options, difference -> {
                    try {
                        if (count[0] % PAGE_SIZE == 0) offsets.writeLong(data.getFilePointer());
                        JSONObject row = new JSONObject().put("name", difference.name()).put("label", difference.label())
                                .put("left", DirectoryCompare.metadata(difference.left())).put("right", DirectoryCompare.metadata(difference.right())).put("detail", difference.detail())
                                .put("leftSha", difference.leftSha()).put("rightSha", difference.rightSha());
                        data.write((row + "\n").getBytes(StandardCharsets.UTF_8)); count[0]++;
                    } catch (JSONException error) { throw new IOException(error); }
                });
                data.getFD().sync(); offsets.getFD().sync();
            }
            String heading = "双栈 Lab 目录校验\n当前窗口：" + left.path() + "\n另一窗口：" + right.path()
                    + "\n范围：" + (options.recursive() ? "递归子目录" : "当前层") + "\n校验：" + (options.sha256() ? "SHA-256 与元数据" : "名称、类型、大小、时间")
                    + "\n比较项目：" + report.files() + "\n差异或错误：" + count[0] + "\n";
            JSONObject metadata = new JSONObject().put("heading", heading).put("sha256", options.sha256()).put("files", report.files()).put("count", count[0]);
            try (FileOutputStream out = new FileOutputStream(meta)) { out.write(metadata.toString().getBytes(StandardCharsets.UTF_8)); out.getFD().sync(); }
            synchronized (CompareReport.class) {
                Stored stored = new Stored(directory, id, metadata);
                readers.add(stored);
                complete = true;
                prune(context);
                return stored;
            }
        } finally {
            synchronized (CompareReport.class) {
                if (!complete) { rows.delete(); index.delete(); meta.delete(); }
                writing.remove(meta);
            }
        }
    }
    static synchronized Stored open(Context context, String id) throws Exception {
        if (id == null || !id.matches("[0-9a-f-]{36}")) throw new IOException("校验记录地址无效");
        File directory = directory(context);
        File meta = new File(directory, id + ".json");
        try (InputStream in = new FileInputStream(meta)) {
            Stored stored = new Stored(directory, id, new JSONObject(new String(FileStore.readBytes(in, 65536), StandardCharsets.UTF_8)));
            readers.add(stored);
            meta.setLastModified(System.currentTimeMillis());
            return stored;
        }
    }
    // Ignore active readers and unfinished writers. Remove the complete file group together,
    // including remnants of an interrupted write after the process has restarted.
    static synchronized void prune(Context context) {
        File directory = new File(context.getFilesDir(), "comparison-reports");
        File[] files = directory.listFiles();
        if (files == null) return;
        Map<String, List<File>> groups = new HashMap<>();
        Set<String> protectedIds = new HashSet<>();
        for (Stored reader : readers) if (reader.directory.equals(directory)) protectedIds.add(reader.id);
        for (File file : files) {
            String name = file.getName();
            int dot = name.lastIndexOf('.');
            if (dot != 36 || !Set.of("rows", "idx", "json").contains(name.substring(dot + 1))) continue;
            String id = name.substring(0, dot);
            try { UUID.fromString(id); } catch (IllegalArgumentException unknown) { continue; }
            groups.computeIfAbsent(id, ignored -> new ArrayList<>()).add(file);
        }
        List<File> completed = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (var group : groups.entrySet()) {
            File meta = new File(directory, group.getKey() + ".json");
            if (writing.contains(meta) || protectedIds.contains(group.getKey())) continue;
            if (meta.isFile()) completed.add(meta);
            else if (group.getValue().stream().allMatch(part -> part.lastModified() < now - DAY))
                for (File part : group.getValue()) part.delete();
        }
        completed.sort(Comparator.comparingLong(File::lastModified).reversed());
        for (int i = 0; i < completed.size(); i++) {
            File meta = completed.get(i);
            if (i >= KEEP_RECENT || meta.lastModified() < now - 7 * DAY)
                for (File part : groups.get(meta.getName().substring(0, 36))) part.delete();
        }
    }
    private static Row readRow(RandomAccessFile file, boolean hashesRequired) throws IOException {
        String raw = file.readLine(); if (raw == null) throw new EOFException("校验记录不完整");
        try {
            JSONObject row = new JSONObject(new String(raw.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8));
            return new Row(row.getString("name"), row.getString("label"), row.getString("left"), row.getString("right"), row.getString("detail"),
                    row.optString("leftSha", null), row.optString("rightSha", null), hashesRequired);
        } catch (JSONException e) { throw new IOException("校验记录损坏", e); }
    }
    private static File directory(Context context) throws IOException {
        File directory = new File(context.getFilesDir(), "comparison-reports");
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("无法保存校验结果"); return directory;
    }
    private static String escape(String s) { return s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r"); }
    private CompareReport() { }
}
