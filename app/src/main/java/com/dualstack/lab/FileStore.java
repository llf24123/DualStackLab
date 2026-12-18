package com.dualstack.lab;

import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

final class FileStore {
    enum ConflictPolicy { KEEP_BOTH, SKIP, OVERWRITE, RESUME_UPLOAD }
    static final class Node {
        final String name;
        final File file;
        final Uri uri;
        final boolean directory, root;
        final long size, modified;
        final Node container;
        final String entry;
        volatile String identity, parentIdentity, directoryIdentity;
        boolean identityFollowsLinks = true;
        int unixMode=-1;
        private String cachedKey;
        Node(String name, File file, Uri uri, boolean directory, boolean root, long size, long modified) {
            this(name, file, uri, directory, root, size, modified, null, null);
        }
        Node(String name, File file, Uri uri, boolean directory, boolean root, long size, long modified,
             Node container, String entry) {
            this.name = name; this.file = file; this.uri = uri; this.directory = directory;
            this.root = root; this.size = size; this.modified = modified;
            this.container = container; this.entry = entry;
        }
        String key() {
            if (cachedKey != null) return cachedKey;
            if (container != null) return cachedKey = new Uri.Builder().scheme("zip").authority("entry")
                    .appendQueryParameter("source", container.key()).appendQueryParameter("entry", entry)
                    .appendQueryParameter("dir", directory ? "1" : "0").build().toString();
            return cachedKey = uri != null ? uri.toString() : (root ? "root:" : "") + file.getAbsolutePath();
        }
        String path() { return container != null ? container.path() + "!/" + entry : file != null ? file.getAbsolutePath()
                : RemoteMount.owns(uri) ? RemoteMount.display(uri) : DataDocumentsProvider.owns(uri) ? DataDocumentsProvider.path(uri) : name; }
        void put(Intent i) {
            if (container != null) { i.putExtra("archiveKey", key()).putExtra("name", name); return; }
            i.putExtra("name", name).putExtra("root", root);
            if (file != null) i.putExtra("path", file.getAbsolutePath());
            if (uri != null) i.putExtra("uri", uri.toString());
        }
    }
    private final Context context;
    // Only the transferring thread may see mutable staging copies, never the other pane or preview workers.
    private final ThreadLocal<Map<String, File>> archiveSnapshots = ThreadLocal.withInitial(HashMap::new);
    private final ThreadLocal<ArchiveReads> copyingArchives = new ThreadLocal<>();
    private final ThreadLocal<Boolean> freshArchiveReads = new ThreadLocal<>();
    private final ThreadLocal<android.os.CancellationSignal> previewReads = new ThreadLocal<>();
    FileStore(Context c) { context = c.getApplicationContext(); DecoderMemory.initialize(context); }
    Context context() { return context; }
    static Node local(File f) { return local(f, false); }
    static Node local(File f, boolean root) {
        Node node;
        try {
            java.nio.file.attribute.BasicFileAttributes attributes = Files.readAttributes(f.toPath(),
                    java.nio.file.attribute.BasicFileAttributes.class);
            node = new Node(f.getName().isEmpty() ? "/" : f.getName(), f, null, attributes.isDirectory(), root,
                    attributes.size(), attributes.lastModifiedTime().toMillis());
        } catch (IOException ignored) {
            node = new Node(f.getName().isEmpty() ? "/" : f.getName(), f, null,
                    f.isDirectory(), root, f.length(), f.lastModified());
        }
        identifyLocal(node);
        return node;
    }
    private static void identifyLocal(Node node) {
        try {
            android.system.StructStat stat;
            try { stat = android.system.Os.stat(node.path()); }
            catch (android.system.ErrnoException unavailable) {
                stat = android.system.Os.lstat(node.path()); node.identityFollowsLinks = false;
            }
            node.identity = fileIdentity(stat);
            node.unixMode=stat.st_mode;
            if (android.system.OsConstants.S_ISDIR(stat.st_mode)) node.directoryIdentity = node.identity;
            File parent = node.file.getParentFile();
            if (parent != null) node.parentIdentity = fileIdentity(android.system.Os.stat(parent.getAbsolutePath()));
        } catch (android.system.ErrnoException ignored) { }
    }
    static String fileIdentity(android.system.StructStat stat) { return stat.st_dev + ":" + stat.st_ino; }
    static Node directory(File f, boolean root) {
        Node node = new Node(f.getName(), f, null, true, root, 0, 0);
        identifyLocal(node);
        return node;
    }
    Node fromIntent(Intent i) throws IOException {
        if (i.hasExtra("archiveKey")) return fromKey(i.getStringExtra("archiveKey"));
        if (i.hasExtra("uri")) return document(Uri.parse(i.getStringExtra("uri")));
        File path = new File(Objects.requireNonNull(i.getStringExtra("path")));
        recoverSplitZip(path);
        return RootAccess.automatic(local(path, i.getBooleanExtra("root", false)));
    }
    Node fromKey(String key) throws IOException {
        if (key.startsWith("netpane:")) return document(Uri.parse(key));
        if (key.startsWith("zip:")) {
            Uri value = Uri.parse(key);
            Node source = fromKey(Objects.requireNonNull(value.getQueryParameter("source")));
            String entry = Objects.requireNonNull(value.getQueryParameter("entry"));
            if (!entry.isEmpty()) ArchiveOps.validateEntry(entry);
            return archiveNode(source, entry, "1".equals(value.getQueryParameter("dir")), 0, 0);
        }
        if (key.startsWith("content:")) return document(Uri.parse(key));
        boolean root = key.startsWith("root:");
        File file = new File(root ? key.substring(5) : key);
        recoverSplitZip(file);
        return local(file, root);
    }
    private static void recoverSplitZip(File file) throws IOException {
        if (file.getName().toLowerCase(Locale.ROOT).endsWith(".zip") && file.getParentFile() != null)
            SplitZipEdits.recoverDirectory(file.getParentFile());
    }
    static Node archiveNode(Node source, String entry, boolean directory, long size, long modified) {
        String trimmed = entry.endsWith("/") ? entry.substring(0, entry.length() - 1) : entry;
        String name = entry.isEmpty() ? source.name : trimmed.substring(trimmed.lastIndexOf('/') + 1);
        return new Node(name, null, null, directory, false, size, modified, source, entry);
    }
    Node parent(Node node) {
        if (RemoteMount.owns(node.uri)) return RemoteMount.parent(node);
        if (node.container != null) {
            if (node.entry.isEmpty()) return parent(node.container);
            String value = node.entry.endsWith("/") ? node.entry.substring(0, node.entry.length() - 1) : node.entry;
            int slash = value.lastIndexOf('/');
            return archiveNode(node.container, slash < 0 ? "" : value.substring(0, slash + 1), true, 0, 0);
        }
        if (DataDocumentsProvider.owns(node.uri)) {
            File path = new File(DataDocumentsProvider.path(node.uri)), parent = path.getParentFile();
            if (AndroidDataAccess.path(parent) == null) return directory(parent, false);
            return new Node(parent.getName(), null, DataDocumentsProvider.uri(parent.getPath()), true, false, 0, 0);
        }
        if (node.file == null || node.file.getParentFile() == null) return null;
        Node parent = directory(node.file.getParentFile(), node.root);
        if (node.parentIdentity != null) { parent.identity = node.parentIdentity; parent.directoryIdentity = node.parentIdentity; }
        return parent;
    }
    Node document(Uri uri) throws IOException {
        if (RemoteMount.owns(uri)) return RemoteMount.get(uri).stat(uri);
        try (Cursor c = context.getContentResolver().query(uri, null, null, null, null)) {
            String name = null, mime = context.getContentResolver().getType(uri);
            long size = -1, modified = 0;
            if (c != null && c.moveToFirst()) {
                int n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME), s = c.getColumnIndex(OpenableColumns.SIZE);
                int m = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE);
                int t = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED);
                if (n >= 0 && !c.isNull(n)) name = c.getString(n);
                if (m >= 0 && !c.isNull(m)) mime = c.getString(m);
                if (s >= 0 && !c.isNull(s)) size = c.getLong(s);
                if (t >= 0 && !c.isNull(t)) modified = c.getLong(t);
            }
            return new Node(documentName(name, uri.getLastPathSegment()), null, uri,
                    DocumentsContract.Document.MIME_TYPE_DIR.equals(mime), false, size, modified);
        } catch (Exception e) { throw new IOException("目录授权失效或不可读取：" + e.getMessage(), e); }
    }
    // A provider document ID can contain a full path. Only a leaf may become a local output name.
    static String documentName(String display, String id) {
        String value = display == null || display.isBlank() ? id : display;
        if (value == null) return "document";
        int split = Math.max(value.lastIndexOf('/'), value.lastIndexOf('\\'));
        String leaf = value.substring(split + 1);
        return leaf.isBlank() || leaf.equals(".") || leaf.equals("..") || leaf.indexOf('\0') >= 0 ? "document" : leaf;
    }
    List<Node> list(Node parent) throws IOException {
        return list(parent, null);
    }
    /** Conflict preflight needs names only; avoid stat and sorting every ordinary directory entry. */
    Set<String> listNames(Node requested) throws IOException {
        Node parent = RootAccess.automatic(requested);
        Set<String> names = new HashSet<>();
        if (RemoteMount.owns(parent.uri)) { for(var child:list(parent))names.add(child.name);return names; }
        if (parent.container == null && parent.uri != null) {
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(parent.uri, DocumentsContract.getDocumentId(parent.uri));
            try (Cursor cursor = context.getContentResolver().query(children,
                    new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_DOCUMENT_ID}, null, null, null)) {
                if (cursor == null) throw new IOException("存储提供方没有返回目录");
                int name = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
                int id = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID);
                while (cursor.moveToNext()) {
                    Tasks.Progress.check();
                    names.add(documentName(name < 0 ? null : cursor.getString(name), id < 0 ? null : cursor.getString(id)));
                }
            } catch (RuntimeException error) { throw new IOException("目录读取失败：" + error.getMessage(), error); }
        } else if (parent.container == null && !parent.root && parent.file != null) {
            try (var entries = Files.newDirectoryStream(parent.file.toPath())) {
                for (var entry : entries) { Tasks.Progress.check(); names.add(entry.getFileName().toString()); }
            }
        } else for (Node child : list(parent)) names.add(child.name);
        return names;
    }
    /** Small ordinary transfers probe only requested names; uncertain metadata falls back to listing. */
    Set<String> transferNames(Node requested, Collection<Node> sources) throws IOException {
        Node parent = RootAccess.automatic(requested);
        if (sources.size() > 8 || parent.root || parent.uri != null || parent.container != null || parent.file == null)
            return listNames(parent);
        for (Node source : sources) {
            if (source.name.contains("/") || source.name.equals("..") || source.name.equals(".")) return listNames(parent);
            try { android.system.Os.lstat(new File(parent.file, source.name).getPath()); return listNames(parent); }
            catch (android.system.ErrnoException error) {
                if (error.errno != android.system.OsConstants.ENOENT) return listNames(parent);
            }
        }
        return new HashSet<>();
    }
    List<Node> list(Node parent, android.os.CancellationSignal signal) throws IOException {
        if (signal != null) signal.throwIfCanceled();
        parent = RootAccess.automatic(parent);
        List<Node> out = new ArrayList<>();
        if (RemoteMount.owns(parent.uri)) return RemoteMount.get(parent.uri).list(parent.uri);
        if (parent.container != null) {
            File archive = archiveView(parent.container);
            try {
                for (ArchiveOps.Item item : ArchiveOps.list(archive, parent.entry))
                    out.add(archiveNode(parent.container, item.path(), item.directory(), item.size(), item.modified()));
            } finally { release(parent.container, archive); }
        } else if (parent.uri != null) {
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(parent.uri,
                    DocumentsContract.getDocumentId(parent.uri));
            String[] projection = {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED};
            try (Cursor c = DataDocumentsProvider.owns(parent.uri)
                    ? DataDocumentsProvider.children(context, DocumentsContract.getDocumentId(parent.uri), projection, signal)
                    : context.getContentResolver().query(children, projection, null, null, null, signal)) {
                if (c == null) throw new IOException("存储提供方没有返回目录");
                while (c.moveToNext()) {
                    if (signal != null) signal.throwIfCanceled();
                    out.add(new Node(documentName(c.getString(1), c.getString(0)), null,
                        DocumentsContract.buildDocumentUriUsingTree(parent.uri, c.getString(0)),
                        DocumentsContract.Document.MIME_TYPE_DIR.equals(c.getString(2)),
                        false, c.isNull(3) ? -1 : c.getLong(3), c.isNull(4) ? 0 : c.getLong(4)));
                }
            } catch (Exception e) { throw new IOException("目录读取失败：" + e.getMessage(), e); }
        } else if (parent.root) {
            RootDirectoryReader.Listing snapshot = RootDirectoryReader.snapshot(parent.path());
            parent.directoryIdentity = snapshot.identity();
            for (Node child : parseRootListing(snapshot.output())) {
                if (!child.file.getAbsoluteFile().getParentFile().toPath().normalize().equals(
                        parent.file.getAbsoluteFile().toPath().normalize()))
                    throw new IOException("ROOT 目录条目超出当前目录，请检查文件名");
                child.parentIdentity = snapshot.identity();
                out.add(child);
            }
        } else {
            File[] files = parent.file.listFiles();
            if (files == null) {
                if (StorageNavigation.storageContainer(parent.file)) out.add(StorageNavigation.knownStorageChild(parent.file));
                else throw new IOException("无法读取 " + parent.path() + "，请检查存储权限");
            } else {
                if (SplitZipEdits.recoverForListing(parent.file, files)) {
                    files = parent.file.listFiles();
                    if (files == null) throw new IOException("无法读取 " + parent.path() + "，请检查存储权限");
                }
                for (File f : files) {
                    if (signal != null) signal.throwIfCanceled();
                    out.add(local(f));
                }
            }
        }
        if (signal != null) signal.throwIfCanceled();
        out.sort((a, b) -> a.directory != b.directory ? (a.directory ? -1 : 1) : NaturalOrder.compare(a.name, b.name));
        return out;
    }
    static String rootListCommand(String path) { return rootListCommand(path, true); }
    static String rootListCommand(String path, boolean followLinks) {
        String stat = "/system/bin/toybox stat " + (followLinks ? "-L " : "") + "-c '%f|%s|%Y|%d|%i|%n' \"$@\"";
        String batch = followLinks ? "if ! " + stat + " 2>/dev/null; then "
                + "for entry do if [ -L \"$entry\" ] && [ ! -e \"$entry\" ]; then "
                + "/system/bin/toybox stat -c '%f|%s|%Y|%d|%i|%n' \"$entry\" 2>/dev/null; fi; done; fi; exit 0" : stat;
        String quoted = quote(path);
        // Do not exit the persistent reader shell on a bad path, and never interpolate a path into shell code.
        return "if [ -d " + quoted + " ]; then /system/bin/toybox find -H " + quoted
                + " -mindepth 1 -maxdepth 1 -exec /system/bin/sh -c " + quote(batch) + " sh {} +; else "
                + "printf '%s\\n' " + quote("not a directory: " + path) + " >&2; false; fi";
    }
    List<Node> listForStats(Node requested) throws IOException {
        Node node = RootAccess.automatic(requested);
        if (node.file == null) return list(node);
        if (node.root) return parseRootListing(RootDirectoryReader.list(node.path(), false), true);
        List<Node> children = new ArrayList<>();
        try (java.nio.file.DirectoryStream<java.nio.file.Path> stream = Files.newDirectoryStream(node.file.toPath())) {
            for (java.nio.file.Path entry : stream) if (!Files.isSymbolicLink(entry)) children.add(local(entry.toFile()));
        }
        return children;
    }
    static List<Node> parseRootListing(String output) throws IOException { return parseRootListing(output, false); }
    private static List<Node> parseRootListing(String output, boolean skipLinks) throws IOException {
        List<Node> out = new ArrayList<>();
        for (String line : output.split("\n")) {
            String[] fields = line.split("\\|", 6);
            if (fields.length != 6) continue;
            try {
                int mode = Integer.parseInt(fields[0], 16);
                if (skipLinks && (mode & 0xf000) == 0xa000) continue;
                File f = new File(fields[5]);
                Node node = new Node(f.getName(), f, null, (mode & 0xf000) == 0x4000,
                        true, Long.parseLong(fields[1]), Long.parseLong(fields[2]) * 1000);
                node.identity = Long.parseLong(fields[3]) + ":" + Long.parseLong(fields[4]);
                node.unixMode=mode;
                node.identityFollowsLinks = (mode & 0xf000) != 0xa000;
                if (node.directory) node.directoryIdentity = node.identity;
                out.add(node);
            } catch (NumberFormatException e) { throw new IOException("ROOT 目录解析失败", e); }
        }
        return out;
    }
    InputStream read(Node requested) throws IOException {
        var signal = previewReads.get();
        if (signal != null && requested.container == null && requested.uri != null)
            return readForSearch(requested, signal);
        return read(requested, null);
    }
    InputStream readForSearch(Node requested, android.os.CancellationSignal signal) throws IOException {
        signal.throwIfCanceled();
        if(RemoteMount.owns(requested.uri))return RemoteMount.get(requested.uri).read(context,requested);
        Node node = RootAccess.automatic(requested);
        if (node.container != null || node.uri == null) return read(node);
        android.content.res.AssetFileDescriptor descriptor = context.getContentResolver()
                .openAssetFileDescriptor(node.uri, "r", signal);
        if (descriptor == null) throw new IOException("无法打开文件");
        try {
            signal.throwIfCanceled();
            return descriptor.createInputStream();
        } catch (IOException | RuntimeException error) {
            try { descriptor.close(); } catch (IOException ignored) { }
            throw error;
        }
    }
    private InputStream read(Node requested, String rootIdentity) throws IOException {
        Node node = RootAccess.automatic(requested);
        if(RemoteMount.owns(node.uri))return RemoteMount.get(node.uri).read(context,node);
        if (node.container != null) {
            ArchiveReads copying = copyingArchives.get();
            if (copying != null) return copying.reader(node.container).open(node.entry);
            File archive = archiveView(node.container);
            try {
                return new FilterInputStream(ArchiveOps.openEntry(archive, node.entry)) {
                    @Override public void close() throws IOException {
                        try { super.close(); } finally { release(node.container, archive); }
                    }
                };
            } catch (IOException | RuntimeException e) {
                release(node.container, archive); throw e;
            }
        }
        if (node.uri != null) {
            InputStream in = context.getContentResolver().openInputStream(node.uri);
            if (in == null) throw new IOException("无法打开文件");
            return in;
        }
        if (!node.root) return new BufferedInputStream(new FileInputStream(node.file));
        // A readable app-side descriptor is usable only when it names the same inode in ROOT's view.
        // Keep ROOT-only and mount-namespace-specific files on the ROOT stream path.
        try {
            FileInputStream local = new FileInputStream(node.file);
            try {
                String expected = rootIdentity == null ? identity(node) : rootIdentity;
                android.system.StructStat opened = android.system.Os.fstat(local.getFD());
                String dataIdentity = fileIdentity(opened) + ":" + opened.st_size + ":" + opened.st_mtime;
                // FUSE can expose different mode/owner mappings in the app and ROOT views.
                // Data must still belong to the same inode and version. fingerprint() separately
                // rechecks ROOT's complete metadata before and after hashing that data.
                if (expected.startsWith(dataIdentity + ":"))
                    return new BufferedInputStream(local);
            } catch (android.system.ErrnoException | IOException error) {
                local.close(); throw error;
            }
            local.close();
        } catch (android.system.ErrnoException | IOException unavailable) { }
        // The app and ROOT may legitimately see different mounts. Only fall back
        // to ROOT if its current view still matches the pinned read version.
        if (rootIdentity != null && !rootIdentity.equals(identity(node)))
            throw new IOException("读取前原文件已变化，请重新打开");
        return rootReadStream("cat " + quote(node.path()));
    }
    InputStream readMoveSource(Node source, String version) throws IOException {
        if (source.file == null) {
            var fd = context.getContentResolver().openFileDescriptor(source.uri, "r");
            if (fd == null) throw new IOException("无法打开移动来源");
            try {
                if (!version.equals(PropertyChecksums.localIdentity(android.system.Os.fstat(fd.getFileDescriptor()))))
                    throw new IOException("移动来源已变化");
                return new android.os.ParcelFileDescriptor.AutoCloseInputStream(fd);
            } catch (android.system.ErrnoException | IOException error) { fd.close(); throw new IOException(error); }
        }
        if (!source.root) return PropertyChecksums.openLocal(source, version);
        // Prefer a pinned same-inode app descriptor. Sending large shared files through
        // an su pipe is unnecessary when the two views point to the same data.
        try {
            var stat = android.system.Os.lstat(source.path());
            if (android.system.OsConstants.S_ISREG(stat.st_mode) && version.startsWith(fileIdentity(stat)
                    + ":" + stat.st_size + ":" + stat.st_mtime + ":" + stat.st_ctime + ":")
                    && version.equals(PropertyChecksums.regularIdentity(source)))
                return PropertyChecksums.openLocal(source, PropertyChecksums.localIdentity(stat));
        } catch (android.system.ErrnoException | IOException unavailable) {
            Tasks.Progress.check();
        }
        // Check the open descriptor, including inode and change time, before sending any bytes.
        // The descriptor belongs to the root-shell process.  /proc/self points at
        // the app process in some su implementations, so use the shell's own pid.
        String command = "exec 3< " + quote(source.path()) + " && [ \"$(/system/bin/toybox stat -L -c "
                + "'%d:%i:%s:%Y:%Z:%y:%z:%a:%u:%g' /proc/$$/fd/3)\" = " + quote(version)
                + " ] && exec /system/bin/toybox cat <&3";
        return rootReadStream(command);
    }
    private InputStream rootReadStream(String command) throws IOException {
        Process p = RootShell.command(command).start();
        ByteArrayOutputStream errorText = new ByteArrayOutputStream();
        Thread stderr = new Thread(() -> {
            try (InputStream error = p.getErrorStream()) {
                byte[] buffer = new byte[1024]; int count;
                while ((count = error.read(buffer)) != -1) synchronized (errorText) {
                    int keep = Math.min(count, 4096 - errorText.size());
                    if (keep > 0) errorText.write(buffer, 0, keep);
                }
            } catch (IOException ignored) { }
        }, "root-file-read-stderr");
        stderr.setDaemon(true); stderr.start();
        return new FilterInputStream(p.getInputStream()) {
            @Override public void close() throws IOException {
                super.close();
                try {
                    if (!p.waitFor(10, TimeUnit.SECONDS)) { p.destroyForcibly(); throw new IOException("ROOT 读取超时"); }
                    stderr.join(1000);
                    if (p.exitValue() != 0) {
                        String detail;
                        synchronized (errorText) { detail = new String(errorText.toByteArray(), java.nio.charset.StandardCharsets.UTF_8).trim(); }
                        throw new IOException("ROOT 读取失败（exit " + p.exitValue() + ")" + (detail.isEmpty() ? "" : "：" + detail));
                    }
                } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(e); }
            }
        };
    }
    void checkWritable(Node node) throws IOException {
        while (node.container != null) node = node.container;
        if(RemoteMount.owns(node.uri))throw new IOException("请将文件复制到本地编辑，再复制回服务器");
        node = RootAccess.automatic(node);
        if (node.file == null) return;
        if (node.root) {
            int mode = Integer.parseUnsignedInt(RootDirectoryReader.stat(node.path(), "%f", false), 16);
            if (android.system.OsConstants.S_ISLNK(mode)) throw new IOException("不能直接保存符号链接，请打开真实文件");
            if (!android.system.OsConstants.S_ISREG(mode)) throw new IOException("保存目标不是普通文件");
        } else FileState.metadata(node.file);
    }
    String fingerprint(Node requested) throws IOException {
        try (Tasks.Progress.Phase stage = Tasks.Progress.stage("校验来源")) {
            Node node = requested;
            while (node.container != null) node = node.container;
            node = RootAccess.automatic(node);
            if (SplitZipEdits.canEdit(node)) return SplitZipEdits.fingerprint(node.file);
            String before = identity(node);
            String digest;
            try (InputStream input = node.file != null && !node.root
                    ? new FileInputStream(node.file) : read(node, before)) { digest = digest(input); }
            if (!before.equals(identity(node))) throw new IOException("读取期间原文件已变化，请重新打开");
            return before + ":" + digest;
        }
    }
    String identity(Node node) throws IOException {
        if(RemoteMount.owns(node.uri))return RemoteMount.get(node.uri).identity(node);
        if (node.container != null) return identity(node.container) + "!/" + node.entry;
        if (node.file != null) {
            if (!node.root) {
                try { return statIdentity(android.system.Os.stat(node.path())); }
                catch (android.system.ErrnoException error) { throw new IOException(error); }
            }
            return RootDirectoryReader.stat(node.path(), "%d:%i:%s:%Y:%a:%u:%g", true);
        }
        Node current = document(node.uri);
        return node.uri + ":" + current.size + ":" + current.modified;
    }
    static String statIdentity(android.system.StructStat stat) {
        return stat.st_dev + ":" + stat.st_ino + ":" + stat.st_size + ":" + stat.st_mtime + ":"
                + Integer.toOctalString(stat.st_mode & 07777) + ":" + stat.st_uid + ":" + stat.st_gid;
    }
    static String digest(InputStream input) throws IOException {
        return digest(input, null);
    }
    private static String digest(InputStream input, Tasks.Progress.Phase checking) throws IOException {
        MessageDigest digest = sha256Digest();
        byte[] buffer = new byte[checking == null ? 128 * 1024 : 512 * 1024];
        for (int count; (count = input.read(buffer)) != -1;) {
            Tasks.Progress.check();
            digest.update(buffer, 0, count);
            if (checking != null) checking.checked(count);
        }
        return hexDigest(digest.digest());
    }
    void checkRevision(Node node, String expected) throws IOException {
        if (expected != null && !expected.equals(fingerprint(node)))
            throw new IOException("原文件已在外部改变，请刷新或重新打开后合并修改");
    }
    void write(Node node, File content) throws IOException { write(node, content, null); }
    String write(Node node, File content, String expected) throws IOException {
        return write(node, content, expected, null);
    }
    private String write(Node node, File content, String expected, ArchiveOps.ArchiveGuard destination) throws IOException {
        // Publication checks must read the new archive instead of a copy operation's pinned view.
        ArchiveReads copying = copyingArchives.get();
        Boolean fresh = freshArchiveReads.get();
        copyingArchives.remove();
        freshArchiveReads.set(true);
        try {
            try (Tasks.Progress.Phase stage = Tasks.Progress.stage("提交修改")) {
                Tasks.Progress.check();
                checkWritable(node);
                checkRevision(node, expected);
                Node requested = node;
                String observed = requested.identity;
                String published = null;
                node = RootAccess.automatic(node);
                if (node.container != null) {
                    editArchive(node.container, null, null, Map.of(node.entry, content), expected, Collections.emptySet(), destination);
                } else if (node.uri != null) {
                    SafRecovery.write(context, node, content, expected, destination);
                } else if (node.root) {
                    if (destination == null)
                        published = applyRoot(new FileInputStream(content), content.length(), node, expected);
                    else try (InputStream in = new FileInputStream(content)) {
                        published = RootMutations.replace(context, node, in, content.length(), expected, destination);
                    }
                } else {
                    FileState before = FileState.read(node.file);
                    if (expected != null && !expected.equals(before.fingerprint()))
                        throw new IOException("原文件已在外部改变，请重新打开");
                    File tmp = File.createTempFile(".dualstack-", ".tmp", node.file.getParentFile());
                    try {
                        Files.copy(content.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING);
                        Tasks.Progress.check();
                        published = publish(tmp, node.file, before, null, destination);
                    } finally { Files.deleteIfExists(tmp.toPath()); }
                }
                if (node.file != null) ArchiveOps.forget(node.file);
                String revision = fingerprint(node);
                String expectedDigest;
                try (InputStream input = new FileInputStream(content)) { expectedDigest = digest(input); }
                String actualDigest = revision.substring(revision.lastIndexOf(':') + 1);
                if (node.container != null || revision.startsWith("split-zip:")) {
                    try (InputStream input = read(node)) { actualDigest = digest(input); }
                    checkRevision(node, revision);
                }
                if (!expectedDigest.equals(actualDigest)) throw new IOException("写入后的来源内容与待保存内容不一致，请重新核对来源文件");
                if (published != null && !revision.startsWith("split-zip:")) {
                    // Atomic save replaces the inode. Accept only the writer's own receipt,
                    // never a new inode found by stat'ing the path after publication.
                    if (!published.matches("[0-9]+:[0-9]+") || !revision.startsWith(published + ":"))
                        throw new IOException("保存后的文件已被替换，请重新打开");
                    synchronized (requested) {
                        if (!Objects.equals(observed, requested.identity))
                            throw new IOException("保存期间文件已变化，请刷新");
                        requested.identity = published;
                    }
                }
                return revision;
            }

        } finally {
            if (copying != null) copyingArchives.set(copying);
            if (fresh == null) freshArchiveReads.remove(); else freshArchiveReads.set(fresh);
        }
    }
    private String applyRoot(InputStream payload, long size, Node node, String expected) throws IOException {
        if (expected != null && size >= 0) {
            try (InputStream input = payload) { return RootMutations.replace(context, node, input, size, expected); }
        }
        String temporary = node.path() + ".dualstack-" + UUID.randomUUID();
        String command = rootWriteCommand(context.getApplicationInfo().sourceDir, node.path(), temporary, size, expected);
        try (InputStream input = payload) {
            ShellRunner.Result result = new ShellRunner().run(command, null, true, 300000, null, true, input);
            if (result.timedOut()) throw new IOException("ROOT 写入超时");
            if (result.exitCode() != 0) throw new IOException("ROOT 写入失败\n" + result.output());
            String[] lines = result.output().trim().split("\n");
            return lines[lines.length - 1].trim();
        }
    }

    Node create(Node parent, String name, boolean directory) throws IOException {
        parent = RootAccess.automatic(parent);
        checkName(name);
        for (Node n : list(parent)) if (name.equals(n.name)) throw new IOException("同名文件已存在");
        return createAbsent(parent, name, directory);
    }
    Node publishArchivePart(Node parent,File part,CopyLedger ledger,String expectedDigest)throws IOException{
        String name=part.getName();
        if(parent.container!=null){
            String baseline=fingerprint(parent.container);
            if(listNames(parent).contains(name))throw new IOException("同名文件已存在："+name);
            String entry=parent.entry+name;
            editArchive(parent.container,null,null,Map.of(entry,part),baseline);
            return archiveNode(parent.container,entry,false,part.length(),part.lastModified());
        }
        checkName(name);
        // Both the local and ROOT file creators use exclusive creation. Document providers may
        // auto-rename, so retain the provider preflight and verify the returned name below.
        Node out = parent.file != null ? createAbsent(RootAccess.automatic(parent), name, false) : create(parent,name,false);
        ledger.record(out);
        if(out.uri!=null)ledger.recordEmptyDocument(out);
        if(!name.equals(out.name))throw new IOException("目标提供方更改了文件名，已取消保存："+out.name);
        String baseline=fingerprint(out);
        if(!baseline.endsWith(":"+hexDigest(sha256Digest().digest())))
            throw new IOException("新建目标已被写入："+name);
        String revision=write(out,part,baseline);
        ledger.recordPublication(out,revision,expectedDigest);
        return out.uri!=null?document(out.uri):local(out.file,out.root);
    }
    private Node createAbsent(Node parent, String name, boolean directory) throws IOException {
        return AccessDiagnostics.at("写入目标",()->createNewNode(parent,name,directory));
    }
    private Node createNewNode(Node parent,String name,boolean directory)throws IOException{
        checkName(name);
        if(RemoteMount.owns(parent.uri))return RemoteMount.get(parent.uri).create(parent.uri,name,directory);
        if(RemoteMount.isRemote(parent))throw new IOException("请先将远程归档复制到本地再修改");
        if (parent.container != null) {
            String entry = parent.entry + name + (directory ? "/" : "");
            Map<String, File> additions = new HashMap<>(); additions.put(entry, null);
            editArchive(parent.container, null, null, additions);
            return archiveNode(parent.container, entry, directory, 0, System.currentTimeMillis());
        }
        if (parent.uri != null) {
            Uri u = DocumentsContract.createDocument(context.getContentResolver(), parent.uri,
                    directory ? DocumentsContract.Document.MIME_TYPE_DIR : "application/octet-stream", name);
            if (u == null) throw new IOException("无法创建");
            return document(u);
        }
        File f = new File(parent.file, name);
        if (parent.root) try {
            return RootMutations.create(context, parent, name, directory);
        } catch (IOException error) {
            throw new IOException("无法在目标目录创建" + (directory ? "文件夹" : "文件") + "：" + f.getPath()
                    + "\n" + error.getMessage(), error);
        }
        if (!(directory ? f.mkdir() : f.createNewFile())) throw new IOException("无法创建 " + name);
        return local(f);
    }
    Node rename(Node node, String name) throws IOException {
        Tasks.Progress.check();
        if(RemoteMount.owns(node.uri)){checkName(name);return RemoteMount.get(node.uri).rename(node,name);}
        checkRemoval(node);
        node = RootAccess.automatic(node);
        checkName(name);
        if (node.container != null) {
            Node parent = parent(node);
            for (Node sibling : list(parent)) if (sibling.name.equals(name)) throw new IOException("同名文件已存在");
            String entry = parent.entry + name + (node.directory ? "/" : "");
            editArchive(node.container, node.entry, entry, Collections.emptyMap());
            return archiveNode(node.container, entry, node.directory, node.size, node.modified);
        }
        if (node.uri != null) {
            Uri u = DocumentsContract.renameDocument(context.getContentResolver(), node.uri, name);
            if (u == null) throw new IOException("无法重命名");
            return document(u);
        }
        File to = new File(node.file.getParentFile(), name);
        if (node.root) return RootMutations.rename(context, node, parent(node), name);
        if (to.exists()) throw new IOException("同名文件已存在");
        Files.move(node.file.toPath(), to.toPath());
        return local(to);
    }
    List<Node> renameArchiveBatch(Map<Node, String> requests, String expected) throws IOException {
        if (requests.isEmpty()) return List.of();
        Node container = requests.keySet().iterator().next().container;
        synchronized (archiveLock(container)) {
            checkWritable(container); checkRevision(container, expected);
            Map<String, String> renames = new LinkedHashMap<>(); List<Node> outputs = new ArrayList<>();
            for (var request : requests.entrySet()) {
                Node source = request.getKey(); checkName(request.getValue()); checkRemoval(source);
                if (source.container == null || !container.key().equals(source.container.key()) || source.entry.isEmpty()) throw new IOException("归档来源不一致");
                String entry = parent(source).entry + request.getValue() + (source.directory ? "/" : "");
                renames.put(source.entry, entry); outputs.add(archiveNode(container, entry, source.directory, source.size, source.modified));
            }
            Node direct = RootAccess.automatic(container);
            if (SplitZipEdits.canEdit(direct)) {
                SplitZipEdits.rewrite(direct.file, expected, renames, Collections.emptyMap(), Collections.emptySet());
                return outputs;
            }
            File archive = File.createTempFile("archive-renames-", "-" + container.name.replaceAll("[^a-zA-Z0-9.]", "_"), context.getCacheDir());
            try {
                try (InputStream in = read(container); OutputStream out = new FileOutputStream(archive)) { pump(in, out); }
                if (container.file != null) ArchiveOps.copyPassword(container.file, archive);
                checkRevision(container, expected); ArchiveOps.renameAll(archive, renames); write(container, archive, expected);
                return outputs;
            } finally { release(container, archive); }
        }
    }
    void delete(Node node) throws IOException {
        Tasks.Progress.check();
        checkRemoval(node);
        node = RootAccess.automatic(node);
        if (node.container != null) {
            if (node.entry.isEmpty()) throw new IOException("不能删除归档根目录");
            Tasks.Progress.step(node.name);
            editArchive(node.container, node.entry, null, Collections.emptyMap());
        } else if (node.uri != null) {
            Tasks.Progress.step(node.name);
            if (!DocumentsContract.deleteDocument(context.getContentResolver(), node.uri)) throw new IOException("删除失败");
        } else if (node.root) {
            RootMutations.delete(context, List.of(node));
        } else {
            deleteLocal(node.file.toPath());
        }
    }
    void deleteAll(Collection<Node> requested) throws IOException {
        Tasks.Progress.check();
        for (Node node : requested) {
            checkRemoval(node);
            if (node.container != null && node.entry.isEmpty()) throw new IOException("不能删除归档根目录");
        }
        Map<String, Node> roots = new LinkedHashMap<>();
        Map<String, List<Node>> archives = new LinkedHashMap<>();
        List<Node> ordinary = new ArrayList<>();
        List<Node> localFiles = new ArrayList<>();
        for (Node original : requested) {
            Node node = RootAccess.automatic(original);
            if (node.container != null) archives.computeIfAbsent(node.container.key(), key -> new ArrayList<>()).add(node);
            else if (node.root) roots.put(node.path(), node);
            else if (node.file != null && !node.directory) localFiles.add(node);
            else ordinary.add(node);
        }
        if (!roots.isEmpty()) RootMutations.delete(context, roots.values());
        for (List<Node> entries : archives.values()) removeArchiveEntries(entries.get(0).container, entries, null);
        for (Node node : localFiles) {
            Tasks.Progress.step(node.name);
            Files.deleteIfExists(node.file.toPath());
        }
        for (Node node : ordinary) delete(node);
    }
    /** Resolves a path outside the app's ordinary view of the filesystem; falls back to the plain path. */
    static String physical(File file) {
        String fallback;
        try { fallback = file.getCanonicalPath(); }
        catch (IOException ignored) { fallback = file.getAbsolutePath(); }
        if (!RootAccess.known()) return fallback;
        try { return RootDirectoryReader.realPath(file.getAbsolutePath()); }
        catch (IOException ignored) { return fallback; }
    }
    private static void deleteLocal(java.nio.file.Path path) throws IOException {
        // Walk without following links or enumerating/sorting metadata for display.
        Files.walkFileTree(path, new java.nio.file.SimpleFileVisitor<>() {
            @Override public java.nio.file.FileVisitResult visitFile(java.nio.file.Path file,
                    java.nio.file.attribute.BasicFileAttributes attributes) throws IOException {
                Tasks.Progress.step(file.getFileName().toString());
                Files.delete(file); return java.nio.file.FileVisitResult.CONTINUE;
            }
            @Override public java.nio.file.FileVisitResult postVisitDirectory(java.nio.file.Path directory,
                    IOException error) throws IOException {
                if (error != null) throw error;
                Tasks.Progress.step(directory.getFileName().toString());
                Files.delete(directory); return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
    }
    void validateCopy(Node source, Node target) throws IOException { checkCopy(source, target); }
    void verifyComparedHash(Node node, String expected) throws IOException {
        String actual;
        if (RemoteMount.owns(node.uri)) actual = RemoteMount.get(node.uri).checkedDigest(node);
        else try (InputStream input = read(node)) { actual = digest(input); }
        if (!expected.equals(actual)) throw new IOException("比较后文件内容已变化：" + node.name);
    }

    Node copyComparedFile(Node source, Node parent, Node target, String sourceSha, String targetSha) throws IOException {
        checkCopy(source, parent);
        if (target != null) checkContainerOverwrite(source, target);
        checkName(source.name);
        File directory = Files.createTempDirectory(context.getCacheDir().toPath(), "sync-").toFile();
        File staged = new File(directory, source.name);
        try {
            try (InputStream in = read(source); OutputStream out = new FileOutputStream(staged)) {
                if (!sourceSha.equals(pumpAndDigest(in, out))) throw new IOException("比较后来源内容已变化：" + source.name);
            }
            FileTimes.extracted(staged, source.modified);
            if (target == null)
                return copyAll(List.of(local(staged)), parent, false, ConflictPolicy.SKIP, null).stream().findFirst().orElse(null);
            if (RemoteMount.owns(target.uri))
                return RemoteMount.get(target.uri).upload(this, local(staged), parent, target.name, target, targetSha);
            String baseline = fingerprint(target);
            if (target.container != null || baseline.startsWith("split-zip:")) verifyComparedHash(target, targetSha);
            else if (!baseline.endsWith(":" + targetSha)) throw new IOException("比较后目标内容已变化：" + target.name);
            if (!sameStorageObject(source, target)) {
                write(target, staged, baseline);
                FileTimes.copied(context, source, target);
            }
            return target;
        } finally {
            Files.deleteIfExists(staged.toPath());
            Files.deleteIfExists(directory.toPath());
        }
    }
    String transferDirectoryIdentity(Node node) throws IOException {
        if (node.file == null) return node.container != null ? identity(node) : node.key();
        if (node.root) return RootDirectoryReader.stat(node.path(), "%d:%i:%f", false);
        try {
            var stat = android.system.Os.lstat(node.path());
            if (!android.system.OsConstants.S_ISDIR(stat.st_mode)) throw new IOException("合并目标不是普通目录：" + node.name);
            return fileIdentity(stat);
        } catch (android.system.ErrnoException error) { throw new IOException(error); }
    }
    private static final String COPY_STAMP = "copy-stamp:";
    String transferTargetVersion(Node node, boolean move) throws IOException {
        if (SplitZipEdits.canEdit(node)) return SplitZipEdits.fingerprint(node.file);
        if (node.file != null) {
            String stamp = PropertyChecksums.copyStamp(node);
            if (stamp != null) return COPY_STAMP + stamp;
        }
        return identity(node);
    }
    boolean matchesTransferTarget(Node node, String expected) throws IOException {
        if (expected == null) return false;
        if (expected.startsWith("split-zip:")) return SplitZipEdits.canEdit(node) && expected.equals(SplitZipEdits.fingerprint(node.file));
        if (expected.startsWith(COPY_STAMP)) return expected.substring(COPY_STAMP.length()).equals(PropertyChecksums.copyStamp(node));
        return expected.equals(identity(node));
    }
    List<Node> executePlan(TransferPlan plan, boolean move) throws IOException {
        return new TransferEngine(this, plan, move, null).run();
    }

    Node copy(Node source, Node parent, boolean move) throws IOException {
        return copyAll(List.of(source), parent, move).get(0);
    }

    List<Node> copyAll(Collection<Node> sources, Node parent, boolean move) throws IOException {
        return copyAll(sources, parent, move, ConflictPolicy.KEEP_BOTH, null);
    }

    List<Node> copyAll(Collection<Node> sources, Node parent, boolean move, ConflictPolicy conflicts,
                       Set<String> existingNames) throws IOException {
        return copyAll(sources, parent, move, conflicts, existingNames, null);
    }

    List<Node> copyAll(Collection<Node> sources, Node parent, boolean move, ConflictPolicy conflicts,
                       Set<String> existingNames, java.util.function.Consumer<Node> retained) throws IOException {
        TransferPlan plan = TransferPlan.batch(sources, parent, conflicts, existingNames);
        try {
            return new TransferEngine(this, plan, move, retained).run();
        } catch (TransferPlan.Incomplete error) {
            // Preserve the legacy partial-result contract for callers without a resolver.
            if (!plan.settled.containsAll(plan.published.keySet()) || !plan.merged.isEmpty()) throw error;
            List<Node> remaining = plan.items.stream().map(TransferPlan.Item::source)
                    .filter(n -> !plan.published.containsKey(n.key()) && !plan.skipped.contains(n.key())).toList();
            if (remaining.isEmpty()) throw error;
            throw new Tasks.PartialTransferException(new ArrayList<>(plan.published.values()), remaining, (Exception)error.getCause());
        }
    }

    Node copy(Node source, Node parent, boolean move, Map<String, Set<String>> names) throws IOException {
        String key = RootAccess.automatic(parent).key();
        Set<String> used = names.get(key);
        if (used == null) {
            used = new HashSet<>(listNames(parent));
            names.put(key, used);
        }
        Node output = copyAll(List.of(source), parent, move, ConflictPolicy.KEEP_BOTH, used).get(0);
        used.add(output.name);
        return output;
    }

    interface MovePublication { void published(Node output, MoveMembers members); }

    /** Execute one resolved item. Archive writes and archive removals belong to the batch. */
    Node transferOne(TransferPlan.Item item, boolean move, Map<String, Set<String>> names, MessageDigest digest,
                     java.util.function.Consumer<Node> retained, MovePublication publication) throws IOException {
        Tasks.Progress.check();
        Node source = RootAccess.automatic(item.source()), parent = RootAccess.automatic(item.parent());
        ConflictPolicy conflicts = item.policy();
        Node existing = item.existing();
        if (parent.container != null || move && source.container != null)
            throw new IOException("归档写入和移除必须通过批量计划提交");
        if (move && source.file != null && parent.file != null && source.file.getParentFile() != null
                && source.file.getParentFile().getCanonicalFile().equals(parent.file.getCanonicalFile())) return source;
        Set<String> used = names.get(item.parent().key());
        if (used == null) {
            used = new HashSet<>(listNames(parent));
            names.put(item.parent().key(), used);
        }
        if (conflicts == ConflictPolicy.SKIP && used.contains(source.name)) return null;
        if (RemoteMount.owns(parent.uri)) {
            TransferLog.route("网络上传");
            if (move) throw new IOException("请先复制并核对远程文件");
            if (conflicts == ConflictPolicy.RESUME_UPLOAD) {
                if (!source.directory || existing == null || !existing.directory
                        || !existing.uri.equals(RemoteMount.get(parent.uri).uri(RemoteStorage.child(parent.uri.getPathSegments(), source.name))))
                    throw new IOException("待继续上传的目录已变化");
                return RemoteMount.get(parent.uri).resume(this, source, existing);
            }
            if (source.directory && conflicts == ConflictPolicy.KEEP_BOTH && used.contains(RemoteMount.uploadMarker(source))
                    && !parent.uri.getPathSegments().isEmpty())
                return RemoteMount.get(parent.uri).resume(this, source, parent);
            boolean replace = conflicts == ConflictPolicy.OVERWRITE;
            String targetName = replace ? source.name : unique(used, source.name);
            Node output = RemoteMount.get(parent.uri).upload(this, source, parent, targetName, replace ? existing : null, item.expected());
            used.add(output.name);
            return output;
        }
        if (conflicts == ConflictPolicy.OVERWRITE) {
            TransferLog.stage("核对覆盖目标");
            if (existing == null || !matchesTransferTarget(existing, item.expected()))
                throw new IOException("目标在确认后发生变化，请重新选择：" + source.name);
            used.add(source.name);
            return transferReplacement(source, existing, item.expected(), move, publication, retained);
        }
        String name = unique(used, source.name);
        if (move) {
            Node result = directMove(source, parent, name, publication);
            if (result != null) {
                used.add(result.name);
                return result;
            }
        }
        TransferLog.route(source.container != null ? "读取归档条目" : RemoteMount.owns(source.uri) ? "网络下载"
                : move ? "流式移动" : "流式复制");
        MoveMembers members = move ? new MoveMembers() : null;
        CopyLedger ledger = new CopyLedger();
        Node made;
        try {
            made = copyNew(source, parent, name, new HashSet<>(), ledger, digest, members);
        } catch (IOException | RuntimeException error) {
            ledger.rollback(error);
            throw error;
        }
        used.add(name);
        used.add(made.name);
        if (members != null) {
            publication.published(made, members);
            members.remove(retained);
        }
        return made;
    }

    /** Null is a positive "no mutation" verdict. Do not replay a failed or ambiguous rename. */
    private Node directMove(Node source, Node parent, String name, MovePublication publication) throws IOException {
        if (name.equals(source.name) && (source.uri != null || parent.uri != null)) {
            TransferLog.stage("检查系统目录移动授权");
            Node result = ExternalTreeMove.tryMove(this, source, parent);
            if (result != null) { TransferLog.route("系统目录移动"); Tasks.Progress.noPayload(source); return result; }
        }
        if (source.file != null && parent.file != null) {
            Tasks.Progress.phase("移动文件");
            TransferLog.stage("尝试同卷改名");
            Node result;
            if (source.root || parent.root) {
                boolean appView = StorageNavigation.appManagedStorage(source.file.getParentFile())
                        && StorageNavigation.appManagedStorage(parent.file);
                result = appView ? RootMutations.moveShared(source, parent, name) : null;
                // Only an explicit no-write verdict may try another mount view.
                if (result == null) {
                    Tasks.Progress.check();
                    TransferLog.stage("尝试 ROOT 同卷改名");
                    result = RootMutations.moveIfSameFileSystem(context, source, parent, name);
                    if (result != null) TransferLog.route("ROOT 同卷改名");
                }
            } else {
                result = RootMutations.moveLocal(source, parent, name);
            }
            if (result != null) { TransferLog.route("同卷改名"); Tasks.Progress.noPayload(source); return result; }
            TransferLog.route("不可直接改名");
        }
        if (DownloadMove.eligible(context, source, parent)) {
            TransferLog.route("下载目录暂存");
            DownloadMove receipt;
            long start = android.os.SystemClock.elapsedRealtime();
            try { receipt = DownloadMove.copy(this, source, parent, name); }
            finally { TransferLog.timed(start, false); }
            if (receipt != null) {
                MoveMembers cleanup = new MoveMembers();
                cleanup.recordDownload(source, receipt.output(), receipt);
                publication.published(receipt.output(), cleanup);
                receipt.checkPublished(this, source);
                removeSingleSource(source);
                return receipt.output();
            }
        }
        return null;
    }

    private Node transferReplacement(Node source, Node existing, String confirmed, boolean move, MovePublication publication,
                                     java.util.function.Consumer<Node> retained) throws IOException {
        if (sameStorageObject(source, existing)) {
            Tasks.Progress.noPayload(source);
            TransferLog.route("目标与来源相同，保留原件");
            return existing;
        }
        if (SplitZipEdits.canEdit(existing) || SplitZipEdits.canEdit(source))
            throw new IOException("不能单独覆盖分卷 ZIP 的主卷，请合并为单卷或选择另存");
        if (!move && existing.file != null) {
            TransferLog.route("暂存后替换");
            Node copied = replaceCopy(source, existing, confirmed);
            if (copied != null) return copied;
        }
        if (move && source.file != null && existing.file != null) {
            TransferLog.route("同卷替换");
            String expected = confirmed.startsWith(COPY_STAMP) ? confirmed.substring(COPY_STAMP.length()) : confirmed;
            Node moved = RootMutations.moveReplace(context, source, existing, expected);
            if (moved != null) { Tasks.Progress.noPayload(source); return moved; }
            TransferLog.route("流式替换");
            return streamMoveReplacement(source, existing, expected, publication, retained);
        }
        TransferLog.route("存储提供方替换");
        boolean opaque = source.container == null && (source.uri != null || existing.uri != null)
                && (storageObjectIdentity(source) == null || storageObjectIdentity(existing) == null);
        if (opaque && move) throw new IOException("提供方无法确认来源与目标是不同文件，请先另存一份");
        String sourceVersion = move ? fingerprint(source) : null;
        File staged = materialize(source);
        if (opaque && staged.equals(source.file)) {
            File snapshot = File.createTempFile("overwrite-", ".tmp", context.getCacheDir());
            try (InputStream in = new FileInputStream(staged); OutputStream out = new FileOutputStream(snapshot)) {
                pump(in, out, staged.length());
            } catch (IOException | RuntimeException e) { Files.deleteIfExists(snapshot.toPath()); throw e; }
            staged = snapshot;
        }
        String outputVersion;
        try {
            if (move) checkRevision(source, sourceVersion);
            String targetRevision = fingerprint(existing);
            // The confirmation can be a nanosecond change stamp, while a provider
            // write requires a full revision. They are different encodings of the same file.
            if (!matchesTransferTarget(existing, confirmed))
                throw new IOException("目标在确认后发生变化，请重新选择：" + existing.name);
            outputVersion = write(existing, staged, targetRevision);
        } finally { release(source, staged); }
        if (move) {
            MoveMembers members = new MoveMembers();
            members.record(source, existing);
            checkRevision(existing, outputVersion);
            checkRevision(source, sourceVersion);
            publication.published(existing, members);
            members.remove(retained);
        }
        FileTimes.copied(context, source, existing);
        return existing;
    }

    /** Copy straight into a sibling staging file while retaining the confirmed target version. */
    private Node replaceCopy(Node source, Node target, String confirmed) throws IOException {
        String stamp = PropertyChecksums.copyStamp(target);
        if (stamp == null) return null;
        long length = copyLength(source);
        if (target.root && length < 0) {
            File staged = materialize(source);
            try { return replaceCopy(local(staged), target, confirmed); }
            finally { release(source, staged); }
        }
        if (confirmed != null && !confirmed.equals(COPY_STAMP + stamp) && !confirmed.equals(identity(target)))
            throw new IOException("目标在确认后发生变化：" + target.name);
        Tasks.Progress.step(source.name);
        Node result;
        try (InputStream in = read(source); var abort = abortRead(in)) {
            if (target.root) {
                result = RootMutations.replaceNode(context, target, in, length, stamp + ":copy", null);
            } else {
                FileState before = FileState.metadata(target.file);
                File tmp = File.createTempFile(".dualstack-", ".tmp", target.file.getParentFile());
                try {
                    try (OutputStream out = new FileOutputStream(tmp)) { pump(in, out, length); }
                    publish(tmp, target.file, before, () -> {
                        Tasks.Progress.check();
                        if (!stamp.equals(PropertyChecksums.copyStamp(target))) throw new IOException("复制期间目标已变化：" + target.name);
                    });
                    result = local(target.file);
                } finally { Files.deleteIfExists(tmp.toPath()); }
            }
        }
        ArchiveOps.forget(target.file);
        FileTimes.copied(context, source, result);
        return result;
    }

    private Node streamMoveReplacement(Node source, Node target, String expected, MovePublication publication,
                                       java.util.function.Consumer<Node> retained) throws IOException {
        checkWritable(target);
        MoveMembers members = new MoveMembers();
        MoveMembers.Member member = members.record(source, target);
        String sourceStamp = PropertyChecksums.regularIdentity(source);
        String trustedSource = trustedMoveStamp(source);
        ArchiveOps.ArchiveGuard sourceGuard = () -> {
            Tasks.Progress.check();
            if (!sourceStamp.equals(PropertyChecksums.regularIdentity(source))) throw new IOException("移动期间来源已变化：" + source.name);
        };
        MessageDigest copied = sha256Digest();
        String publishedId;
        Node result;
        try (InputStream input = new java.security.DigestInputStream(read(source, member.version), copied);
             var abort = abortRead(input)) {
            if (target.root) {
                String stamp = PropertyChecksums.copyStamp(target);
                String baseline = stamp == null ? fingerprint(target) : stamp + ":copy";
                if (!baseline.startsWith(expected + ":")) throw new IOException("目标在确认后发生变化：" + target.name);
                result = RootMutations.replaceNode(context, target, input, source.size, baseline, sourceGuard);
                publishedId = result.identity;
            } else {
                String targetStamp = PropertyChecksums.copyStamp(target);
                FileState before = targetStamp == null ? FileState.read(target.file) : FileState.metadata(target.file);
                if (!before.fingerprint().startsWith(expected + ":") && !expected.equals(targetStamp))
                    throw new IOException("目标在确认后发生变化：" + target.name);
                File tmp = File.createTempFile(".dualstack-", ".tmp", target.file.getParentFile());
                try {
                    try (OutputStream out = new FileOutputStream(tmp)) { pump(input, out, source.size); }
                    FileState staged = FileState.metadata(tmp);
                    publishedId = staged.device + ":" + staged.inode;
                    publish(tmp, target.file, before, targetStamp == null ? null : () -> {
                        Tasks.Progress.check();
                        if (!targetStamp.equals(PropertyChecksums.copyStamp(target)))
                            throw new IOException("移动期间目标已变化，来源保留：" + target.name);
                    }, sourceGuard);
                    result = local(target.file);
                } finally { Files.deleteIfExists(tmp.toPath()); }
            }
        }
        String output = identity(target), hash = ":" + hexDigest(copied.digest());
        if (!output.startsWith(publishedId + ":")) throw new IOException("移动目标已被替换，已保留来源：" + source.name);
        member.sourceRevision = member.version + hash;
        member.target = result;
        member.targetRevision = output + hash;
        member.verifiedSourceStamp = trustedSource;
        if (publication != null) publication.published(result, members);
        members.remove(retained);
        FileTimes.copied(context, source, result);
        return result;
    }
    /** One private rebuild and one guarded publication for a target archive. */
    Map<String, Node> publishArchiveGroup(List<TransferPlan.Item> items, boolean move, TransferPlan plan) throws IOException {
        Node container = items.get(0).parent().container;
        synchronized (archiveLock(container)) {
            TransferLog.route("批量写入归档");
            String baseline = plan.archiveRevisions.get(container.key());
            if (baseline == null) baseline = fingerprint(container);
            else checkRevision(container, baseline);
            Map<String, Set<String>> names = new HashMap<>();
            Set<String> removals = new LinkedHashSet<>();
            List<Node> nestedRemovals = new ArrayList<>();
            Map<String, File> additions = new LinkedHashMap<>();
            Map<String, Node> outputs = new LinkedHashMap<>();
            Map<String, MoveMembers> cleanup = new HashMap<>();
            try (ArchiveInputs inputs = new ArchiveInputs()) {
                for (TransferPlan.Item item : items) {
                    Node source = RootAccess.automatic(item.source()), parent = item.parent();
                    TransferLog.item(source, parent, item.policy());
                    TransferLog.stage("准备归档条目");
                    Tasks.Progress.check();
                    checkCopy(source, parent);
                    TransferGuard.requireSelection(source);
                    Set<String> used = names.get(parent.key());
                    if (used == null) {
                        used = new HashSet<>(listNames(parent));
                        names.put(parent.key(), used);
                    }
                    if (item.policy() == ConflictPolicy.SKIP && used.contains(source.name)) continue;
                    boolean overwrite = item.policy() == ConflictPolicy.OVERWRITE;
                    if (overwrite) {
                        if (item.existing() == null || source.directory || item.existing().directory
                                || !used.contains(source.name) || !matchesTransferTarget(item.existing(), item.expected()))
                            throw new IOException("归档内的目标在确认后已变化：" + source.name);
                        checkContainerOverwrite(source, item.existing());
                    }
                    boolean same = source.container != null && source.container.key().equals(container.key());
                    if (source.container != null)
                        inputs.pin(source.container, same ? baseline : plan.archiveRevisions.get(source.container.key()));
                    String name = overwrite ? source.name : unique(used, source.name);
                    used.add(name);
                    String entry = parent.entry + name + (source.directory ? "/" : "");
                    MoveMembers members = move && source.container == null ? new MoveMembers() : null;
                    archiveAdditions(source, entry, additions, inputs.staged, new HashSet<>(), container, members);
                    if (members != null) cleanup.put(item.source().key(), members);
                    if (move && same) removals.add(source.entry);
                    else if (move && source.container != null && sameOuterArchive(source.container, container))
                        nestedRemovals.add(source);
                    outputs.put(item.source().key(), archiveNode(container, entry, source.directory, source.size, source.modified));
                }
                if (additions.isEmpty() && removals.isEmpty()) return outputs;
                for (String addition : additions.keySet()) {
                    if (removals.contains(addition)) throw new IOException("移动目标与待移除的归档条目重叠");
                    for (int slash = addition.lastIndexOf('/'); slash >= 0; slash = addition.lastIndexOf('/', slash - 1))
                        if (removals.contains(addition.substring(0, slash + 1)))
                            throw new IOException("移动目标位于待移除的归档目录内");
                }
                for (ArchiveSnapshot view : inputs.views.values()) view.verify();
                TransferLog.stage("提交归档");
                String revision = nestedRemovals.isEmpty()
                        ? editArchive(container, null, null, additions, baseline, removals, null)
                        : editNestedMove(container, additions, removals, nestedRemovals, baseline);
                // No cleanup receipt is valid until the entire target archive is committed.
                plan.committedArchives.put(container.key(), revision);
                plan.moveMembers.putAll(cleanup);
                return outputs;
            }
        }
    }

    // A move between levels of one ZIP has a single publication boundary. Rebuild
    // every affected child in cache and propagate it up to the common outer file.
    private static final class ArchiveChange {
        final Node archive;
        final Map<String, File> additions = new LinkedHashMap<>();
        final Set<String> removals = new LinkedHashSet<>();
        final Map<String, ArchiveChange> children = new LinkedHashMap<>();
        ArchiveChange(Node archive) { this.archive = archive; }

        ArchiveChange forArchive(Node node) throws IOException {
            if (node.container == null) {
                if (!archive.key().equals(node.key())) throw new IOException("来源和目标不属于同一归档");
                return this;
            }
            return forArchive(node.container).children.computeIfAbsent(node.entry, k -> new ArchiveChange(node));
        }
    }

    private String editNestedMove(Node container, Map<String, File> additions, Set<String> removals,
                                  List<Node> nested, String baseline) throws IOException {
        Node outer = container;
        while (outer.container != null) outer = outer.container;
        ArchiveChange root = new ArchiveChange(outer);
        ArchiveChange target = root.forArchive(container);
        target.additions.putAll(additions);
        target.removals.addAll(removals);
        for (Node source : nested) root.forArchive(source.container).removals.add(source.entry);
        List<File> staged = new ArrayList<>();
        try {
            TransferLog.route("同一归档跨层移动");
            rebuildChildren(root, staged);
            return editArchive(outer, null, null, root.additions, baseline, root.removals, null);
        } finally {
            for (File temp : staged) try {
                ArchiveOps.forget(temp);
                Files.deleteIfExists(temp.toPath());
            } catch (IOException | RuntimeException error) { TransferLog.warning(error); }
        }
    }

    private void rebuildChildren(ArchiveChange parent, List<File> staged) throws IOException {
        for (ArchiveChange child : parent.children.values()) {
            Tasks.Progress.check();
            Node node = child.archive;
            String path = node.entry;
            if (parent.additions.containsKey(path) || parent.additions.containsKey(path + "/")
                    || parent.removals.contains(path)) throw new IOException("不能覆盖正在编辑的内层归档");
            for (int i = path.indexOf('/'); i >= 0; i = path.indexOf('/', i + 1))
                if (parent.removals.contains(path.substring(0, i + 1)))
                    throw new IOException("不能移除正在编辑的内层归档所在目录");
            rebuildChildren(child, staged);
            File temp = File.createTempFile("archive-move-", "-" + node.name.replaceAll("[^a-zA-Z0-9.]", "_"), context.getCacheDir());
            staged.add(temp);
            try (InputStream in = read(node); var abort = abortRead(in); OutputStream out = new FileOutputStream(temp)) {
                pump(in, out);
            }
            ArchiveOps.rewriteBatch(temp, child.additions, child.removals);
            parent.additions.put(path, temp);
        }
    }

    ArchiveOps.ArchiveGuard committedArchiveGuard(Node container, String revision) throws IOException {
        if (revision == null) throw new IOException("缺少目标归档的写入记录，已保留来源");
        Node outer = container;
        while (outer.container != null) outer = outer.container;
        Node file = RootAccess.automatic(outer);
        boolean split = revision.startsWith("split-zip:");
        return new ArchiveOps.ArchiveGuard() {
            private String verified;
            @Override public void verify() throws IOException {
                Tasks.Progress.check();
                String before = split ? null : PropertyChecksums.copyStamp(file);
                if (before != null && before.equals(verified)) return;
                checkRevision(file, revision);
                if (before != null && !before.equals(PropertyChecksums.copyStamp(file)))
                    throw new IOException("核对时目标归档已变化，已保留来源");
                verified = before;
            }
        };
    }

    private final class ArchiveInputs implements AutoCloseable {
        final Map<Node, File> staged = new LinkedHashMap<>();
        final Map<String, ArchiveSnapshot> views = new LinkedHashMap<>();
        void pin(Node container, String expected) throws IOException {
            if (!views.containsKey(container.key()) && !archiveSnapshots.get().containsKey(container.key()))
                views.put(container.key(), new ArchiveSnapshot(container, expected));
        }
        @Override public void close() {
            // A cache cleanup failure must not make a committed write look retryable.
            for (var item : staged.entrySet()) try { release(item.getKey(), item.getValue()); }
            catch (IOException | RuntimeException error) { TransferLog.warning(error); }
            for (ArchiveSnapshot view : views.values()) try { view.close(); }
            catch (IOException | RuntimeException error) { TransferLog.warning(error); }
        }
    }

    private List<Node> writeArchiveBatch(List<Node> sources, Node parent, boolean move, String expected) throws IOException {
        TransferPlan plan = TransferPlan.batch(sources, parent, ConflictPolicy.KEEP_BOTH, null);
        if (expected != null) plan.archiveRevisions.put(parent.container.key(), expected);
        return new ArrayList<>(publishArchiveGroup(plan.items, move, plan).values());
    }

    void removeArchiveEntries(Node container, Collection<Node> entries, String expected) throws IOException {
        removeArchiveEntries(container, entries, expected, null);
    }
    void removeArchiveEntries(Node container, Collection<Node> entries, String expected, ArchiveOps.ArchiveGuard destination) throws IOException {
        Tasks.Progress.phase("重建归档");
        editArchive(container, null, null, Collections.emptyMap(), expected, archiveRemovals(container, entries), destination);
    }
    private Set<String> archiveRemovals(Node container, Collection<Node> entries) throws IOException {
        Set<String> removals = new LinkedHashSet<>();
        for (Node entry : entries) {
            checkRemoval(entry);
            if (entry.container == null || !entry.container.key().equals(container.key()) || entry.entry.isEmpty())
                throw new IOException("归档批量删除来源无效");
            removals.add(entry.entry);
        }
        return removals;
    }
    interface Copied { void published(Node node) throws IOException; }
    void copyArchiveBatch(List<Node> sources, Node target, String expected, Copied copied) throws IOException {
        try (ArchiveSnapshot snapshot = new ArchiveSnapshot(sources.get(0).container, expected)) {
            Tasks.Progress.phase("传输文件");
            Map<String, Set<String>> names = new HashMap<>();
            for (Node source : sources) copied.published(copy(source, target, false, names));
        }
    }
    static boolean canBatchArchiveMove(Node source, Node target) {
        if (source.container == null || target == null) return false;
        if (target.container == null || target.container.key().equals(source.container.key())) return true;
        return !sameOuterArchive(source.container, target.container);
    }
    static boolean sameOuterArchive(Node a, Node b) {
        while (a.container != null) a = a.container;
        while (b.container != null) b = b.container;
        return a.key().equals(b.key());
    }
    List<Node> moveArchiveBatch(List<Node> sources, Node target, Copied copied) throws IOException {
        return moveArchiveBatch(sources, target, null, copied);
    }
    List<Node> moveArchiveBatch(List<Node> sources, Node target, String expected, Copied copied) throws IOException {
        return moveArchiveBatch(sources, target, expected, null, copied);
    }
    private List<Node> moveArchiveBatch(List<Node> sources, Node target, String expected, Set<String> existingNames,
                                        Copied copied) throws IOException {
        return runArchiveMove(new ArchiveMoveRecovery(sources, target, expected), existingNames, copied);
    }
    static final class ArchiveMoveRecovery {
        final List<Node> sources;
        final Node target;
        String expected;
        final Map<String, Node> published = new LinkedHashMap<>();
        ArchiveMoveRecovery(List<Node> sources, Node target, String expected) {
            this.sources = List.copyOf(sources); this.target = target; this.expected = expected;
        }
    }
    List<Node> resumeArchiveMove(ArchiveMoveRecovery recovery) throws IOException {
        TransferPlan plan = TransferPlan.batch(recovery.sources, recovery.target, ConflictPolicy.KEEP_BOTH, null);
        plan.archiveMove = recovery;
        return executePlan(plan, true);
    }
    List<Node> runArchiveMove(ArchiveMoveRecovery recovery, Set<String> existingNames, Copied copied) throws IOException {
        List<Node> sources = recovery.sources; Node target = recovery.target;
        if (sources.isEmpty()) return List.of();
        for (Node source : sources) checkRemoval(source);
        Node container = sources.get(0).container;
        if (target.container != null && target.container.key().equals(container.key())) {
            List<Node> outputs = writeArchiveBatch(sources, target, true, recovery.expected);
            for (Node output : outputs) copied.published(output);
            return outputs;
        }
        synchronized (archiveLock(container)) {
        boolean removed = false;
        try (ArchiveSnapshot snapshot = new ArchiveSnapshot(container, recovery.expected, target.container == null);
                    ArchiveReads reads = target.container == null ? new ArchiveReads() : null) {
                if (ArchiveOps.isSplitZip(snapshot.copy) && (!snapshot.directSplit || ArchiveOps.isEncrypted(snapshot.copy)))
                    throw new IOException("此分卷 ZIP 请先合并为单卷再移动内部文件");
                recovery.expected = snapshot.revision;
                Tasks.Progress.phase("传输文件");
                List<Node> outputs = new ArrayList<>();
                Map<Node, OutputVersion> versions = new LinkedHashMap<>();
                Map<Node, String> verifiedLocal = new LinkedHashMap<>();
                if (target.container != null) {
                    // A target archive publishes the complete batch in one rewrite.
                    if (recovery.published.isEmpty()) {
                        outputs.addAll(writeArchiveBatch(sources, target, false, null));
                        for (int i = 0; i < sources.size(); i++) recovery.published.put(sources.get(i).key(), outputs.get(i));
                    } else for (Node source : sources) outputs.add(recovery.published.get(source.key()));
                } else {
                    Map<String, Set<String>> names = new HashMap<>();
                    if (existingNames != null) names.put(target.key(), new HashSet<>(existingNames));
                    for (Node source : sources) {
                        TransferLog.item(source, target, ConflictPolicy.KEEP_BOTH);
                        Tasks.Progress.phase("传输文件");
                        Node output = recovery.published.get(source.key());
                        MessageDigest copiedDigest = output == null && !source.directory ? sha256Digest() : null;
                        if (output == null) {
                            output = transferOne(new TransferPlan.Item(source, target, ConflictPolicy.KEEP_BOTH, null, null),
                                    false, names, copiedDigest, null, null);
                            recovery.published.put(source.key(), output);
                        }
                        outputs.add(output);
                        TransferLog.stage("核对归档移出结果");
                        Tasks.Progress.phase("校验移动输出");
                        OutputVersion version = verifiedOutputVersion(output, verifiedLocal);
                        String expected = copiedDigest == null ? contentSignature(source, new HashSet<>())
                                : "file:" + hexDigest(copiedDigest.digest());
                        if (!expected.equals(version.content)) throw new IOException("移动输出内容校验失败，来源保留");
                        versions.put(output, version); copied.published(output);
                    }
                }
                try (ArchiveSnapshot targetView = target.container == null ? null : new ArchiveSnapshot(target.container, null)) {
                    Tasks.Progress.phase("校验移动输出");
                    if (targetView != null) {
                        for (int i = 0; i < sources.size(); i++) {
                            if (!contentSignature(sources.get(i), new HashSet<>()).equals(contentSignature(outputs.get(i), new HashSet<>())))
                                throw new IOException("移动输出内容校验失败，来源保留");
                            copied.published(outputs.get(i));
                        }
                    }
                    TransferLog.stage("移除归档中的来源");
                    snapshot.removeEntries(sources, () -> {
                        if (targetView != null) { targetView.verify(); return; }
                        for (var version : versions.entrySet()) verifyOutput(version.getKey(), version.getValue(), verifiedLocal);
                    });
                    removed = true;
                }
                return outputs;
            } catch (IOException | RuntimeException error) {
                if (!removed && !recovery.published.isEmpty())
                    throw new Tasks.PartialTransferException(recovery, error);
                throw error;
            }
        }
    }
    record OutputVersion(String identity, String content) { }
    static String stableLocalVersion(Node node) throws IOException {
        if (node.directory || node.file == null || node.root || Build.VERSION.SDK_INT < 27) return null;
        return PropertyChecksums.regularIdentity(node);
    }
    void checkContainerOverwrite(Node source, Node target) throws IOException {
        for (Node ancestor = source.container; ancestor != null; ancestor = ancestor.container)
            if (sameStorageObject(ancestor, target))
                throw new IOException("不能覆盖来源文件所在的压缩包，请选择另存一份");
    }
    boolean sameStorageObject(Node a, Node b) throws IOException {
        if (a.key().equals(b.key())) return true;
        if (a.container != null || b.container != null)
            return a.container != null && b.container != null && a.entry.equals(b.entry)
                    && sameStorageObject(a.container, b.container);
        File af = a.file != null ? a.file : DataDocumentsProvider.owns(a.uri) ? new File(DataDocumentsProvider.path(a.uri)) : null;
        File bf = b.file != null ? b.file : DataDocumentsProvider.owns(b.uri) ? new File(DataDocumentsProvider.path(b.uri)) : null;
        if (af != null && bf != null) {
            if (physical(af).equals(physical(bf))) return true;
            try { return fileIdentity(android.system.Os.stat(af.getPath())).equals(fileIdentity(android.system.Os.stat(bf.getPath()))); }
            catch (android.system.ErrnoException ignored) { }
        }
        if (a.uri != null && b.uri != null && Objects.equals(a.uri.getAuthority(), b.uri.getAuthority())) {
            try { if (DocumentsContract.getDocumentId(a.uri).equals(DocumentsContract.getDocumentId(b.uri))) return true; }
            catch (IllegalArgumentException ignored) { }
        }
        if (a.uri != null || b.uri != null) {
            String ai = storageObjectIdentity(a), bi = storageObjectIdentity(b);
            if (ai != null && ai.equals(bi)) return true;
        }
        return false;
    }
    private String storageObjectIdentity(Node node) {
        try {
            if (node.file != null) return node.root ? RootDirectoryReader.stat(node.path(), "%d:%i", true)
                    : fileIdentity(android.system.Os.stat(node.path()));
            try (android.os.ParcelFileDescriptor descriptor = context.getContentResolver().openFileDescriptor(node.uri, "r")) {
                if (descriptor == null) return null;
                android.system.StructStat stat = android.system.Os.fstat(descriptor.getFileDescriptor());
                return android.system.OsConstants.S_ISREG(stat.st_mode) ? fileIdentity(stat) : null;
            }
        } catch (IOException | android.system.ErrnoException | RuntimeException ignored) { return null; }
    }
    private void verifyOutput(Node output, OutputVersion expected) throws IOException {
        if (!expected.equals(outputVersion(output))) throw new IOException("移动输出已被修改或替换，来源保留：" + output.name);
    }
    OutputVersion verifiedOutputVersion(Node output, Map<Node, String> verified) throws IOException {
        String stamp = moveOutputStamp(output);
        OutputVersion version = outputVersion(output);
        if (stamp != null) {
            if (!stamp.equals(moveOutputStamp(output))) throw new IOException("校验期间目标文件已变化，来源保留：" + output.name);
            verified.put(output, stamp);
        }
        return version;
    }
    void verifyOutput(Node output, OutputVersion expected, Map<Node, String> verified) throws IOException {
        String stamp = verified.get(output);
        if (stamp == null) verifyOutput(output, expected);
        else if (!stamp.equals(moveOutputStamp(output))) throw new IOException("移动输出已被修改或替换，来源保留：" + output.name);
    }
    private String moveOutputStamp(Node node) throws IOException {
        if (node.root) return trustedMoveStamp(node);
        if (node.directory || node.file == null || Build.VERSION.SDK_INT < 27) return null;
        try {
            // FAT and some document-backed mounts expose only whole-second change times.
            if (android.system.Os.lstat(node.path()).st_ctim.tv_nsec == 0) return null;
        } catch (android.system.ErrnoException error) { throw new IOException(error); }
        return stableLocalVersion(node);
    }
    private String trustedMoveStamp(Node node) throws IOException {
        if (node.directory || node.file == null || Build.VERSION.SDK_INT < 27) return null;
        // Match ROOT's view with the same high-resolution data-volume inode in the app's namespace.
        try {
            var stat = android.system.Os.lstat(node.path());
            if (!android.system.OsConstants.S_ISREG(stat.st_mode) || stat.st_ctim.tv_nsec == 0
                    || stat.st_dev != android.system.Os.stat(context.getFilesDir().getPath()).st_dev) return null;
            if (!node.root) return PropertyChecksums.localIdentity(stat);
            String stamp = PropertyChecksums.regularIdentity(node);
            return stamp.startsWith(fileIdentity(stat) + ":") ? stamp + ":" + PropertyChecksums.localIdentity(stat) : null;
        } catch (android.system.ErrnoException unavailable) { return null; }
    }
    OutputVersion outputVersion(Node node) throws IOException {
        String before = identity(node), content = contentSignature(node, new HashSet<>());
        if (!before.equals(identity(node))) throw new IOException("校验期间移动输出发生变化，来源保留");
        return new OutputVersion(before, content);
    }
    String contentSignature(Node node, Set<String> seen) throws IOException {
        Tasks.Progress.phase("校验文件");
        Tasks.Progress.check();
        if (!node.directory) try (InputStream input = read(node)) { return "file:" + digest(input); }
        if (!seen.add(node.key())) throw new IOException("目录包含循环引用");
        StringBuilder members = new StringBuilder();
        try {
            List<Node> children = list(node);
            children.sort(Comparator.comparing(child -> child.name));
            for (Node child : children) {
                checkName(child.name);
                members.append(child.name.length()).append(':').append(child.name).append(':').append(contentSignature(child, seen)).append('\n');
            }
            try (InputStream input = new ByteArrayInputStream(members.toString().getBytes(StandardCharsets.UTF_8))) { return "dir:" + digest(input); }
        } finally { seen.remove(node.key()); }
    }
    /** Local paths exposed by providers whose document IDs have a filesystem contract. */
    static File storagePath(Node node) {
        if (node.container != null) return null;
        if (node.file != null) return node.file;
        Uri uri = node.uri;
        if (uri == null) return null;
        try {
            if (DataDocumentsProvider.owns(uri)) return new File(DataDocumentsProvider.path(uri));
            if ("com.android.providers.downloads.documents".equals(uri.getAuthority())) {
                String id = DocumentsContract.getDocumentId(uri);
                if (id.startsWith("raw:/")) return new File(id.substring(4));
                return null;
            }
            if (!"com.android.externalstorage.documents".equals(uri.getAuthority())) return null;
            String id = DocumentsContract.getDocumentId(uri);
            int colon = id.indexOf(':');
            if (colon <= 0) return null;
            String volume = id.substring(0, colon), relative = id.substring(colon + 1);
            if (!volume.matches("[a-zA-Z0-9_-]+") || relative.startsWith("/")) return null;
            for (String segment : relative.split("/")) if (segment.equals("..") || segment.equals(".")) return null;
            File base;
            if (volume.equalsIgnoreCase("primary")) base = android.os.Environment.getExternalStorageDirectory();
            else if (volume.equals("home")) base = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOCUMENTS);
            else base = new File("/storage", volume);
            return new File(base, relative);
        } catch (IllegalArgumentException invalidDocument) {
            return null;
        }
    }
    void checkCopy(Node source, Node parent) throws IOException {
        if(RemoteMount.isRemote(parent)&&parent.container!=null)throw new IOException("请先将远程归档复制到本地再修改");
        if(RemoteMount.isRemote(source)&&RemoteMount.isRemote(parent))throw new IOException("远程目录之间请通过本地目录中转");
        if(RemoteMount.isRemote(source)||RemoteMount.isRemote(parent))return;
        if (source.key().equals(parent.key())) throw new IOException("不能复制到自身");
        for (Node ancestor = parent; ancestor != null; ancestor = ancestor.container) {
            if (source.key().equals(ancestor.key())) throw new IOException("不能将归档放入自身");
            if (source.container != null && ancestor.container != null && source.directory
                    && source.container.key().equals(ancestor.container.key()) && ancestor.entry.startsWith(source.entry))
                throw new IOException("不能复制到自己的子目录或其包含的内层归档");
        }
        if (source.directory || parent.container != null) {
            Node outer = parent;
            while (outer.container != null) outer = outer.container;
            File from = storagePath(source), to = storagePath(outer);
            if (from != null && to != null) {
                boolean rootPaths = source.root || outer.root;
                var fromPath = rootPaths ? new File(physical(from)).toPath() : from.getCanonicalFile().toPath();
                var toPath = rootPaths ? new File(physical(to)).toPath() : to.getCanonicalFile().toPath();
                if (source.directory && toPath.startsWith(fromPath)) throw new IOException("不能复制到自身或自己的子目录");
                if (parent.container != null && toPath.equals(fromPath)) throw new IOException("不能将归档复制到自身");
            }
        }
        if (source.uri != null && parent.uri != null && source.directory) {
            String a = DocumentsContract.getDocumentId(source.uri);
            String b = DocumentsContract.getDocumentId(parent.uri);
            boolean child = source.uri.getAuthority().equals(parent.uri.getAuthority())
                    && (b.equals(a) || b.startsWith(a + "/"));
            if (Build.VERSION.SDK_INT >= 29 && !child && source.uri.getAuthority().equals(parent.uri.getAuthority()))
                child = DocumentsContract.isChildDocument(context.getContentResolver(), source.uri, parent.uri);
            if (child) throw new IOException("不能复制到自己的子目录");
        }
    }
    private void archiveAdditions(Node source, String entry, Map<String, File> additions, Map<Node, File> staged,
                                  Set<String> seen, Node container, MoveMembers members) throws IOException {
        if (seen.size() >= 256) throw new IOException("归档目录层级过深：" + source.name);
        checkName(source.name);
        if (additions.containsKey(entry)) throw new IOException("归档写入路径重复：" + entry);
        if (members != null) members.record(source, archiveNode(container, entry, source.directory, source.size, source.modified));
        Tasks.Progress.step(source.name);
        String key = source.file != null ? source.file.getCanonicalPath() : source.key();
        if (!seen.add(key)) throw new IOException("目录包含循环引用");
        if (source.directory) {
            additions.put(entry, null);
            for (Node child : list(source)) archiveAdditions(child, entry + child.name + (child.directory ? "/" : ""), additions, staged, seen, container, members);
        } else {
            File payload = materialize(source); staged.put(source, payload); additions.put(entry, payload);
        }
        seen.remove(key);
    }
    /** Files eligible for deletion come from the enumeration made for this copy. A content
     * provider has no nonrecursive rmdir contract, so its empty source folders must be retained. */
    final class MoveMembers {
        private final class Member {
            final Node source;
            Node target;
            final String version;
            String targetDirectory;
            MoveStamp stamp;
            String copiedHash;
            String expectedContent;
            String sourceRevision, targetRevision, verifiedSourceStamp;
            String transferSourceVersion, transferTargetVersion;
            String rootWrittenHash;
            long transferBytes;
            boolean kernelCopy;
            boolean transferVerified;
            DownloadMove download;
            Member(Node source, Node target, String version) {
                this.source = source;
                this.target = target;
                this.version = version;
            }
        }
        private final List<Member> entries = new ArrayList<>();
        private final Set<String> completed = new HashSet<>();

        Member record(Node source, Node target) throws IOException {
            if (source.container != null) throw new IOException("归档成员必须通过归档写回移除");
            if (source.file != null && (source.root
                    ? !RootDirectoryReader.stat(source.path(), "%f", false).matches(source.directory ? "4[0-9a-fA-F]{3}" : "8[0-9a-fA-F]{3}")
                    : Files.isSymbolicLink(source.file.toPath())))
                throw new IOException("跨存储移动不跟随符号链接：" + source.name);
            Member member = new Member(source, target, source.directory ? directoryIdentity(source) : identity(source));
            if (source.directory && target.container == null)
                member.targetDirectory = directoryIdentity(target);
            entries.add(member);
            return member;
        }
        Member recordDownload(Node source, Node target, DownloadMove receipt) throws IOException {
            Member member = record(source, target);
            member.download = Objects.requireNonNull(receipt);
            return member;
        }
        private String directoryIdentity(Node node) throws IOException {
            if (node.uri != null) {
                if (!document(node.uri).directory) throw new IOException("来源目录已改变：" + node.name);
                return node.key();
            }
            if (node.root) return RootDirectoryReader.stat(node.path(), "%d:%i", false);
            try {
                var stat = android.system.Os.lstat(node.path());
                if (!android.system.OsConstants.S_ISDIR(stat.st_mode)) throw new IOException("来源目录已改变：" + node.name);
                return fileIdentity(stat);
            } catch (android.system.ErrnoException error) { throw new IOException(error); }
        }
        void remove(java.util.function.Consumer<Node> retained) throws IOException {
            remove(retained, null);
        }
        void remove(java.util.function.Consumer<Node> retained, ArchiveOps.ArchiveGuard publishedArchive) throws IOException {
            Tasks.Progress.phase("删除来源");
            for (int i = entries.size() - 1; i >= 0; i--) {
                Member entry = entries.get(i);
                Node source = entry.source;
                if (completed.contains(source.key())) continue;
                TransferLog.file(source, entry.target);
                TransferLog.stage("核对移动结果");
                Tasks.Progress.check();
                if (source.directory) {
                    if (!entry.version.equals(directoryIdentity(source))) throw new IOException("来源目录已改变：" + source.name);
                    if (entry.targetDirectory != null && !entry.targetDirectory.equals(directoryIdentity(entry.target)))
                        throw new IOException("移动目标目录已被替换，已保留来源：" + source.name);
                    if (source.uri != null) {
                        // Never call deleteDocument on a directory: it can recursively delete a late arrival.
                        if (retained != null) retained.accept(source);
                    } else {
                        if (publishedArchive != null) publishedArchive.verify();
                        try { removeSingleSource(source); }
                        catch (java.nio.file.DirectoryNotEmptyException kept) {
                            if (retained != null) retained.accept(source);
                        }
                    }
                } else if (entry.transferVerified) {
                    if (entry.transferSourceVersion == null || entry.transferTargetVersion == null
                            || !entry.transferSourceVersion.equals(PropertyChecksums.regularIdentity(source))
                            || !entry.transferTargetVersion.equals(PropertyChecksums.regularIdentity(entry.target)))
                        throw new IOException("来源或移动目标在复制后发生变化，已保留来源：" + source.name);
                    removeSingleSource(source);
                } else if (entry.sourceRevision != null) {
                    String sourceStamp = PropertyChecksums.regularIdentity(source);
                    if (entry.verifiedSourceStamp == null) checkRevision(source, entry.sourceRevision);
                    else if (!entry.verifiedSourceStamp.equals(trustedMoveStamp(source)))
                        throw new IOException("移动期间来源已变化，已保留来源：" + source.name);
                    checkRevision(entry.target, entry.targetRevision);
                    if (!sourceStamp.equals(PropertyChecksums.regularIdentity(source))
                            || entry.verifiedSourceStamp != null && !entry.verifiedSourceStamp.equals(trustedMoveStamp(source))
                            || !entry.targetRevision.startsWith(identity(entry.target) + ":"))
                        throw new IOException("来源或目标文件已变化，已保留来源：" + source.name);
                    removeSingleSource(source);
                } else if (entry.download != null) {
                    // DownloadMove already copied through a pending MediaStore row,
                    // fsynced it, published it, and checked both source and output
                    // identities.  Re-reading both files here would turn a fast move
                    // into a second full transfer.  Keep the lightweight source/output
                    // guards for retries, then unlink only the original source.
                    entry.download.checkPublished(FileStore.this, source);
                    if (!entry.version.equals(identity(source)))
                        throw new IOException("来源文件已变化，已保留来源：" + source.name);
                    removeSingleSource(source);
                } else {
                    String targetBefore = identity(entry.target);
                    String sourceBefore = source.file == null ? null : PropertyChecksums.regularIdentity(source);
                    boolean equal;
                    if (entry.copiedHash != null) {
                        equal = ("file:" + entry.copiedHash).equals(contentSignature(entry.target, new HashSet<>()));
                    } else if (entry.expectedContent != null) {
                        equal = entry.expectedContent.equals(contentSignature(source, new HashSet<>()))
                                && entry.expectedContent.equals(contentSignature(entry.target, new HashSet<>()));
                    } else {
                        equal = sameFileBytes(source, entry.target);
                    }
                    if (!equal || !targetBefore.equals(identity(entry.target))
                            || !entry.version.equals(identity(source))
                            || sourceBefore != null && !sourceBefore.equals(PropertyChecksums.regularIdentity(source))
                            || entry.stamp != null && !entry.stamp.equals(currentMoveStamp(source)))
                        throw new IOException("来源或目标文件已变化，已保留来源：" + source.name);
                    if (publishedArchive != null) {
                        publishedArchive.verify();
                        if (!entry.version.equals(identity(source))) throw new IOException("来源文件已改变：" + source.name);
                    }
                    removeSingleSource(source);
                }
                completed.add(source.key());
            }
        }
    }
    /** Both streams need reading when no trusted source version is available. Compare bytes directly. */
    private boolean sameFileBytes(Node source, Node target) throws IOException {
        Tasks.Progress.phase("核对移动内容");
        try (InputStream from = read(source); InputStream to = read(target)) {
            byte[] left = new byte[128 * 1024], right = new byte[left.length];
            while (true) {
                int count = readBlock(from, left);
                if (count != readBlock(to, right)) return false;
                if (count < left.length) {
                    for (int i = 0; i < count; i++) if (left[i] != right[i]) return false;
                    return true;
                }
                if (!Arrays.equals(left, right)) return false;
            }
        }
    }
    private static int readBlock(InputStream input, byte[] block) throws IOException {
        int count = 0;
        while (count < block.length) {
            Tasks.Progress.check();
            int n = input.read(block, count, block.length - count);
            if (n < 0) break;
            count += n;
        }
        return count;
    }
    private void removeSingleSource(Node source) throws IOException {
        TransferLog.stage("移除来源");
        AccessDiagnostics.at("移除来源",()->{removeVerifiedSource(source);return null;});
    }
    private void removeVerifiedSource(Node source)throws IOException{
        Tasks.Progress.phase("删除来源");
        checkRemoval(source);
        Tasks.Progress.check();
        if (source.root) RootMutations.removeEmpty(context, source);
        else if (source.file != null) {
            TransferGuard.requireSelection(source);
            Files.delete(source.file.toPath());
        }
        else if (source.directory || document(source.uri).directory
                || !DocumentsContract.deleteDocument(context.getContentResolver(), source.uri))
            throw new IOException("未能安全移除来源：" + source.name);
    }
    final class CopyLedger {
        private static final class Owned {
            KernelTransfer.Receipt kernel;
            String identity;
            MessageDigest written;
            private String digest;
            Owned(String identity, MessageDigest written) { this.identity = identity; this.written = written; }
            String digest() {
                if (digest == null) digest = hexDigest(written.digest());
                return digest;
            }
        }
        private final Map<Node, Owned> created = new LinkedHashMap<>();
        void recordDigest(Node target, String digest) {
            created.get(target).digest = digest;
        }
        void published(Node stage, Node target) {
            created.put(target, created.remove(stage));
        }
        void recordEmptyDocument(Node node){
            Owned owned=created.get(node);
            owned.identity=storageObjectIdentity(node);
            owned.written=sha256Digest();
        }
        void recordPublication(Node node,String revision,String expectedDigest)throws IOException{
            String publishedIdentity=identity(node);
            checkRevision(node,revision);
            Owned owned=created.get(node);
            // A local atomic replacement gets a fresh inode. SAF keeps its original descriptor identity.
            if(node.uri==null)owned.identity=publishedIdentity;
            owned.digest=expectedDigest;
        }
        void record(Node node) throws IOException {
            // A document ID can name a replaced file. SAF ownership is recorded from the actual
            // writable descriptor below, avoiding another provider open on the ordinary copy path.
            String owned = node.uri != null ? null
                    : node.root && node.identity != null ? node.identity : identity(node);
            created.put(node, new Owned(owned, node.uri == null && !node.directory ? sha256Digest() : null));
        }
        private String identity(Node node) throws IOException {
            if (node.uri != null) return storageObjectIdentity(node);
            if (node.root) return RootDirectoryReader.stat(node.path(), "%d:%i", false);
            try {
                android.system.StructStat stat = android.system.Os.lstat(node.path());
                return fileIdentity(stat);
            } catch (android.system.ErrnoException error) { throw new IOException(error); }
        }
        void rollback(Exception failure) {
            List<Node> nodes = new ArrayList<>(created.keySet());
            Collections.reverse(nodes);
            for (Node node : nodes) try { Tasks.Progress.cleanup(() -> {
                // deleteDocument(directory) is recursive, including on a newly created directory.
                // SAF has no atomic nonrecursive rmdir, so preserve every directory at every level.
                if (node.uri != null && node.directory) return;
                Owned owned = created.get(node);
                if (owned.identity == null || !owned.identity.equals(identity(node))) return;
                // An unchanged inode can contain writes from another app. Compare the bytes that
                // this copy actually wrote before removing a file from any backend.
                if (!node.directory) {
                    if (node.file != null) {
                        if (node.root) {
                            if (!"1".equals(RootDirectoryReader.stat(node.path(), "%h", false))) return;
                        } else try {
                            if (android.system.Os.lstat(node.path()).st_nlink != 1) return;
                        } catch (android.system.ErrnoException error) { throw new IOException(error); }
                    }
                    if (owned.kernel != null) {
                        if (!owned.kernel.matches(node)) return;
                    } else if (owned.written == null || (node.uri != null && document(node.uri).directory)
                            || !contentSignature(node, new HashSet<>()).equals("file:" + owned.digest())) return;
                    if (!owned.identity.equals(identity(node))) return;
                }
                if (node.uri != null) {
                    if (!DocumentsContract.deleteDocument(context.getContentResolver(), node.uri))
                        throw new IOException("无法清理未完成的复制：" + node.name);
                } else if (node.root) {
                    RootMutations.removeEmpty(context, node);
                } else Files.deleteIfExists(node.file.toPath());
            });
            } catch (IOException | RuntimeException cleanup) { failure.addSuppressed(cleanup); }
        }
        OutputStream recording(Node node, OutputStream output) {
            Owned owned = created.get(node);
            if (owned == null || node.directory) return output;
            if (node.uri == null) return new java.security.DigestOutputStream(output, owned.written);
            if (!(output instanceof FileOutputStream file)) return output;
            try {
                android.system.StructStat stat = android.system.Os.fstat(file.getFD());
                if (!android.system.OsConstants.S_ISREG(stat.st_mode)) return output;
                owned.identity = fileIdentity(stat); owned.written = sha256Digest();
                return new java.security.DigestOutputStream(output, owned.written);
            } catch (IOException | android.system.ErrnoException unavailable) { return output; }
        }
        InputStream recordingRootPayload(Node node, InputStream input) {
            return new java.security.DigestInputStream(input, created.get(node).written);
        }
        String digest(Node node) {
            Owned owned = created.get(node);
            return owned == null || owned.written == null ? null : owned.digest();
        }
    }
    private record MoveStamp(long device, long inode, long size, long ctime, long ctimeNanos, long mtime, long mtimeNanos) { }

    private MoveStamp moveStamp(Node source, android.system.StructStat stat) throws android.system.ErrnoException {
        if (Build.VERSION.SDK_INT < 27 || source.root || !android.system.OsConstants.S_ISREG(stat.st_mode)
                || stat.st_dev != android.system.Os.stat(context.getFilesDir().getPath()).st_dev
                || stat.st_ctim.tv_nsec == 0
                || source.uri != null && source.size != stat.st_size) return null;
        return new MoveStamp(stat.st_dev, stat.st_ino, stat.st_size, stat.st_ctime, stat.st_ctim.tv_nsec,
                stat.st_mtime, stat.st_mtim.tv_nsec);
    }

    private MoveStamp streamMoveStamp(Node source, InputStream input) {
        if (!(input instanceof FileInputStream stream)) return null;
        try {
            var descriptor = stream.getFD();
            MoveStamp stamp = moveStamp(source, android.system.Os.fstat(descriptor));
            return stamp != null && android.system.Os.lseek(descriptor, 0, android.system.OsConstants.SEEK_CUR) == 0 ? stamp : null;
        }
        catch (IOException | android.system.ErrnoException unavailable) { return null; }
    }

    private MoveStamp currentMoveStamp(Node source) throws IOException {
        if (source.uri != null) try (InputStream in = read(source)) { return streamMoveStamp(source, in); }
        try { return moveStamp(source, android.system.Os.lstat(source.path())); }
        catch (android.system.ErrnoException error) { throw new IOException(error); }
    }

    private InputStream readCopy(Node source, MessageDigest digest, MoveMembers.Member member) throws IOException {
        TransferLog.stage("读取来源");
        InputStream stream = AccessDiagnostics.at("读取来源", () -> openCopySource(source, digest, member));
        TransferLog.stage("写入目标");
        return stream;
    }
    private InputStream openCopySource(Node source,MessageDigest digest,MoveMembers.Member member)throws IOException{
        boolean localMove = member != null && source.file != null && !RootAccess.automatic(source).root;
        InputStream input = member != null && member.transferSourceVersion != null
                ? readMoveSource(source, member.transferSourceVersion)
                : localMove ? new FileInputStream(source.file) : read(source);
        if (member != null && member.transferSourceVersion != null) {
            input = new FilterInputStream(input) {
                @Override public int read() throws IOException {
                    int value = super.read();
                    if (value >= 0) member.transferBytes++;
                    return value;
                }
                @Override public int read(byte[] buffer, int offset, int length) throws IOException {
                    int count = super.read(buffer, offset, length);
                    if (count > 0) member.transferBytes += count;
                    return count;
                }
            };
        } else if (member != null && (member.stamp = streamMoveStamp(source, input)) != null) {
            input = new java.security.DigestInputStream(input, sha256Digest()) {
                private long copied;
                private boolean closed;
                @Override public int read() throws IOException {
                    int value = super.read();
                    if (value != -1) copied++;
                    return value;
                }
                @Override public int read(byte[] buffer, int offset, int length) throws IOException {
                    int count = super.read(buffer, offset, length);
                    if (count > 0) copied += count;
                    return count;
                }
                @Override public void close() throws IOException {
                    if (closed) return;
                    closed = true;
                    super.close();
                    if (copied != member.stamp.size()) throw new IOException("移动来源在读取期间改变了大小：" + source.name);
                    member.copiedHash = hexDigest(getMessageDigest().digest());
                }
            };
        }
        if (localMove) input = new BufferedInputStream(input);
        return digest == null ? input : new java.security.DigestInputStream(input, digest);
    }
    private Node copyNew(Node source, Node parent, String name, Set<String> seen, CopyLedger ledger,
                         MessageDigest digest, MoveMembers members) throws IOException {
        checkName(name);
        if (seen.size() >= 256) throw new IOException("目录层级过深：" + source.name);
        TransferLog.file(source, parent);
        TransferLog.stage("创建目标");
        // An automatically elevated view may still point at our own private data.
        // Only stage through the app UID when both views agree on that exact directory.
        boolean isolated = !source.directory && (members == null || source.file != null)
                && parent.file != null && LocalMoveCommit.canStage(context, parent);
        if (parent.file != null && !parent.root) TransferGuard.directory(parent);
        if (isolated) TransferLog.route("私有目录暂存");
        Node target = isolated ? LocalMoveCommit.stage(parent.file) : createAbsent(parent, name, source.directory);
        if (target.uri != null) {
            if (target.directory != source.directory || !target.directory && target.size > 0
                    || target.key().equals(parent.key()) || target.key().equals(source.key()))
                throw new IOException("系统返回的目标不是新建项目，已停止写入：" + name);
        }
        ledger.record(target);
        MoveMembers.Member member = copyContent(source, target, seen, ledger, digest, members, isolated);
        if (members == null && target.file != null && !target.root) {
            TransferLog.stage("核对写入位置");
            TransferGuard.requireSelection(target);
            if (source.file != null && !source.root) TransferGuard.requireSelection(source);
        }
        if (!isolated) {
            if (!target.directory && target.file != null && !target.root && seen.isEmpty()) {
                Node actual = local(target.file);
                if (actual.identity == null || !actual.identity.equals(target.identity))
                    throw new IOException("传输完成时目标已变化：" + name);
                return actual;
            }
            return target;
        }
        TransferLog.stage("提交暂存文件");
        if (parent.root && !LocalMoveCommit.canStage(context, parent))
            throw new IOException("暂存目录的访问位置已变化，保留来源");
        TransferGuard.directory(parent);
        String expected = member == null ? PropertyChecksums.regularIdentity(target) : member.transferTargetVersion;
        Node output = LocalMoveCommit.publish(target, new File(parent.file, name), expected);
        ledger.published(target, output);
        if (parent.root) {
            if (!output.identity.equals(RootDirectoryReader.stat(output.path(), "%d:%i", false)))
                throw new IOException("暂存提交后 ROOT 与应用视图不一致，已保留来源");
            output = RootAccess.cachedAccess(output);
        }
        if (member != null) {
            member.target = output;
            member.transferTargetVersion = PropertyChecksums.regularIdentity(output);
        }
        return output;
    }
    private MoveMembers.Member copyContent(Node source, Node target, Set<String> seen, CopyLedger ledger,
                                          MessageDigest digest, MoveMembers members, boolean isolated) throws IOException {
        TransferLog.stage(source.directory ? "读取来源目录" : "读取来源");
        Tasks.Progress.phase(members == null ? "复制文件" : "移动文件");
        MoveMembers.Member member = members == null ? null : members.record(source, target);
        if (member != null && !source.directory && source.file != null && target.file != null && target.uri == null) {
            member.transferSourceVersion = PropertyChecksums.regularIdentity(source);
        }
        Tasks.Progress.step(source.name);
        String key = source.file != null ? source.file.getCanonicalPath() : source.key();
        if (!seen.add(key)) throw new IOException("目录包含循环引用");
        if (source.directory) {
            List<Node> children = list(source);
            Tasks.Progress.discovered(source, children);
            for (Node n : children) {
                copyNew(n, target, n.name, seen, ledger, null, members);
            }
        } else {
            long start = android.os.SystemClock.elapsedRealtime();
            try { writeNewFile(source, target, digest, member, ledger, isolated, members != null); }
            finally { TransferLog.timed(start, false); }
        }
        FileTimes.copied(context,source,target);
        if (member != null && member.transferSourceVersion != null) finishMoveTransfer(member, source, target, ledger, isolated);
        seen.remove(key);
        return member;
    }

    private void writeNewFile(Node source, Node target, MessageDigest digest, MoveMembers.Member member,
                              CopyLedger ledger, boolean isolated, boolean move) throws IOException {
        // Targets are newly created; direct streaming needs no second complete cache copy.
        if (target.root) {
            if (!copyCreatedFileLocally(source, target, ledger, digest, member)) {
                long size = copySourceSize(source);
                String direct = null;
                if (digest == null && source.root && source.file != null && size >= 4L * 1024 * 1024
                        && source.identity != null && source.parentIdentity != null && !isRootLink(source)) {
                    TransferLog.stage("ROOT 直接传输");
                    direct = RootMutations.copyIntoEmpty(context, source, target, size, hash -> ledger.recordDigest(target, hash));
                }
                if (direct != null) {
                    TransferLog.route("ROOT 直接传输");
                    ledger.recordDigest(target, direct);
                    if (member != null) member.transferBytes = size;
                } else try (InputStream in = ledger.recordingRootPayload(target, readCopy(source, digest, member))) {
                    String writtenHash = RootMutations.writeEmpty(context, target, in, size);
                    if (member != null) member.rootWrittenHash = writtenHash;
                }
            }
        } else if (digest != null || member != null && !isolated || !copyWithKernel(source, target, ledger, member)) {
            // Shared moves need a hash of the streamed input to detect other writers.
            long expected = member != null && member.transferSourceVersion != null ? source.size : copyLength(source);
            try (InputStream in = readCopy(source, digest, member); var abort = abortRead(in);
                 OutputStream out = target.uri != null
                         ? context.getContentResolver().openOutputStream(target.uri, "wt")
                         : LocalMoveCommit.openEmpty(target)) {
                if (out == null) throw new IOException("目标目录只读");
                pump(in, ledger.recording(target, out), expected);
                if (out instanceof FileOutputStream file && target.file != null) {
                    try {
                        var stat = android.system.Os.fstat(file.getFD());
                        if (expected >= 0 && stat.st_size != expected)
                            throw new IOException("目标文件长度不完整：" + target.name);
                        if (move) file.getFD().sync();
                    } catch (android.system.ErrnoException error) { throw new IOException(error); }
                }
            }
        }
    }
    private boolean isRootLink(Node source) throws IOException {
        return !RootDirectoryReader.stat(source.path(), "%f", false).matches("8[0-9a-fA-F]{3}");
    }

    private boolean copyWithKernel(Node source, Node target, CopyLedger ledger, MoveMembers.Member member) throws IOException {
        if (source.size < KernelTransfer.MIN_BYTES || Build.VERSION.SDK_INT < 28 || source.file == null
                || source.root || target.file == null || target.root || Files.isSymbolicLink(source.file.toPath())) return false;
        String stamp = member != null ? member.transferSourceVersion : PropertyChecksums.copyStamp(source);
        if (stamp == null) return false;
        TransferGuard.requireSelection(source);
        TransferLog.stage("系统直接传输");
        var ownership = ledger.created.get(target);
        try (InputStream in = PropertyChecksums.openLocal(source, stamp); var abort = abortRead(in);
             FileOutputStream out = LocalMoveCommit.openEmpty(target)) {
            ownership.kernel = new KernelTransfer.Receipt(source, stamp);
            if (!KernelTransfer.send(in, out, source.size, ownership.kernel)) {
                ownership.kernel = null;
                return false;
            }
            if (!stamp.equals(PropertyChecksums.regularIdentity(source)))
                throw new IOException("传输过程中来源已变化：" + source.name);
            if (member != null) {
                out.getFD().sync();
                member.kernelCopy = true;
                member.transferBytes = source.size;
            }
            return true;
        }
    }

    private void finishMoveTransfer(MoveMembers.Member member, Node source, Node target, CopyLedger ledger, boolean isolated) throws IOException {
        TransferLog.stage("核对移动结果");
        if (member.transferBytes < 0 || !member.transferSourceVersion.equals(PropertyChecksums.regularIdentity(source)))
            throw new IOException("移动期间来源已变化，来源保留：" + source.name);
        long targetSize;
        if (target.root) targetSize = Long.parseLong(RootDirectoryReader.stat(target.path(), "%s", true));
        else try { targetSize = android.system.Os.lstat(target.path()).st_size; }
        catch (android.system.ErrnoException error) { throw new IOException("无法确认移动目标长度，来源保留：" + target.name, error); }
        if (targetSize != member.transferBytes || source.size >= 0 && member.transferBytes != source.size)
            throw new IOException("移动目标长度与已传输字节数不一致，来源保留：" + source.name);
        // The exact bytes passed to the writer are also the rollback receipt.
        // Only the pipe transport needs a second digest from its receiving process.
        member.copiedHash = member.kernelCopy ? null : ledger.digest(target);
        if (member.kernelCopy ? !isolated : member.copiedHash == null
                || member.rootWrittenHash != null && !member.copiedHash.equals(member.rootWrittenHash))
            throw new IOException("移动期间写入字节与读取字节不一致，来源保留：" + source.name);
        // Protected-storage targets may have an app-view inode/metadata mapping that
        // differs from ROOT's FUSE view. Record and later compare the target using the
        // same privileged stat path used by source cleanup.
        member.transferTargetVersion = PropertyChecksums.regularIdentity(target);
        if (!isolated) {
            // The stream digest cannot detect another writer modifying already-written bytes.
            // Pin the read to the same object and compare against the original input digest.
            TransferLog.stage("核对移动内容");
            long start = android.os.SystemClock.elapsedRealtime();
            try (var phase = Tasks.Progress.checking(targetSize);
                 InputStream actual = target.root ? read(target) : PropertyChecksums.openLocal(target, member.transferTargetVersion);
                 var abort = abortRead(actual)) {
                if (!member.copiedHash.equals(digest(actual, phase))
                        || !member.transferTargetVersion.equals(PropertyChecksums.regularIdentity(target)))
                    throw new IOException("移动目标内容发生变化，已保留来源：" + source.name);
            } finally { TransferLog.timed(start, true); }
        }
        member.transferVerified = true;
    }
    /** Fast path for a newly created ROOT target also writable by the app, with ROOT inode guards. */
    private boolean copyCreatedFileLocally(Node source, Node target, CopyLedger ledger, MessageDigest digest, MoveMembers.Member member) throws IOException {
        if (source.directory || target.file == null
                || target.identity == null || target.parentIdentity == null) return false;
        java.io.FileDescriptor descriptor;
        try {
            descriptor = openEmptyCopyTarget(target);
        } catch (android.system.ErrnoException unavailable) { return false; }
        if (descriptor == null) return false;
        try (FileOutputStream output = SafRecovery.ownedOutput(descriptor)) {
            android.system.StructStat opened = android.system.Os.fstat(output.getFD());
            if (!android.system.OsConstants.S_ISREG(opened.st_mode) || opened.st_size != 0 || opened.st_nlink != 1
                    || !target.identity.equals(fileIdentity(opened))
                    || !target.parentIdentity.equals(fileIdentity(android.system.Os.stat(target.file.getParent())))) return false;
            if (!target.identity.equals(RootDirectoryReader.stat(target.path(), "%d:%i", true)))
                throw new IOException("新建目标身份已变化，复制已停止");
            long expectedSize = copySourceSize(source);
            try (InputStream input = readCopy(source, digest, member); var abort = abortRead(input)) { pump(input, ledger.recording(target, output), expectedSize); }
            output.flush(); output.getFD().sync();
            if (expectedSize >= 0 && android.system.Os.fstat(output.getFD()).st_size != expectedSize)
                throw new IOException("来源长度在复制期间发生变化");
            String[] current = RootDirectoryReader.identities(target.path(), target.file.getParent());
            if (!target.identity.equals(current[0]) || !target.parentIdentity.equals(current[1]))
                throw new IOException("复制期间目标位置已变化");
            return true;
        } catch (android.system.ErrnoException error) { throw new IOException(error); }
    }
    private java.io.FileDescriptor openEmptyCopyTarget(Node target) throws IOException, android.system.ErrnoException {
        java.io.FileDescriptor raw = android.system.Os.open(target.path(), RootFileOps.O_PATH
                | android.system.OsConstants.O_NOFOLLOW | android.system.OsConstants.O_NONBLOCK, 0);
        try (android.os.ParcelFileDescriptor pinned = android.os.ParcelFileDescriptor.dup(raw)) {
            android.system.StructStat observed = android.system.Os.fstat(pinned.getFileDescriptor());
            if (!android.system.OsConstants.S_ISREG(observed.st_mode) || observed.st_size != 0 || observed.st_nlink != 1
                    || !target.identity.equals(fileIdentity(observed))) return null;
            return android.system.Os.open("/proc/self/fd/" + pinned.getFd(),
                    android.system.OsConstants.O_WRONLY | android.system.OsConstants.O_NONBLOCK, 0);
        } finally { android.system.Os.close(raw); }
    }
    private long copyLength(Node source) throws IOException {
        if (source.container != null && source.size != 0) return source.size;
        if (source.file != null && !source.root) {
            try {
                var stat = android.system.Os.stat(source.path());
                if (source.identity != null && !source.identity.equals(fileIdentity(stat)))
                    throw new IOException("来源已被替换：" + source.name);
                if (!android.system.OsConstants.S_ISREG(stat.st_mode)) throw new IOException("不能复制特殊文件：" + source.name);
                // Virtual files (such as procfs) can be readable with a reported size of zero.
                if (stat.st_size == 0 && (source.path().startsWith("/proc/") || source.path().startsWith("/sys/"))) return -1;
                return stat.st_size;
            } catch (android.system.ErrnoException error) { throw new IOException("无法读取来源：" + source.name, error); }
        }
        return copySourceSize(source);
    }
    private long copySourceSize(Node source) throws IOException {
        if (source.container != null) {
            ArchiveReads copying = copyingArchives.get();
            if (copying != null) return copying.reader(source.container).size(source.entry);
            File archive = archiveView(source.container);
            try (ArchiveOps.ReadSession reader = new ArchiveOps.ReadSession(archive)) { return reader.size(source.entry); }
            finally { release(source.container, archive); }
        }
        if (source.file == null) return source.size;
        return source.root ? Long.parseLong(RootDirectoryReader.stat(source.path(), "%s", true)) : source.file.length();
    }
    static String extractionName(Node source) {
        String base = source.name.replaceFirst("(?i)\\.(zip|rar|jar|apk(?:\\.1)?|apks|xapk|tar\\.(?:gz|bz2|xz|lz4|zst)|tar|tgz|tbz2?|txz|7z(?:\\.\\d{3,5})?|gz|bz2|xz|lz4|zst)$", "");
        return base.isBlank() ? "extracted" : base;
    }
    record BatchExtraction(List<Node> outputs, List<String> errors, int requested, boolean batch) {}

    BatchExtraction extractSelection(List<Node> sources, Node parent, String folderName, boolean batch,
                                     boolean deleteOriginals) throws IOException {
        List<Node> outputs = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        if (!batch) {
            // The menu extracts an inner archive itself. A directory inside it still selects its entries.
            boolean wholeArchive = sources.size() == 1 && ArchiveFormats.extractable(sources.get(0));
            outputs.add(extract(sources, parent, folderName, wholeArchive, deleteOriginals, errors));
        } else for (Node source : sources) {
            Tasks.Progress.check();
            Tasks.Progress.step(source.name);
            try {
                String name = folderName == null ? null : extractionName(source);
                outputs.add(extract(List.of(source), parent, name, true, deleteOriginals, errors));
            } catch (Tasks.CancelledException stopped) {
                throw stopped;
            } catch (IOException | SecurityException error) {
                Tasks.Progress.check();
                errors.add(source.name + " · " + Objects.toString(error.getMessage(), "无法解压"));
            }
        }
        return new BatchExtraction(List.copyOf(outputs), List.copyOf(errors), sources.size(), batch);
    }

    Node extract(List<Node> sources, Node parent, String folderName) throws IOException {
        return extract(sources, parent, folderName, false, false, new ArrayList<>());
    }

    private Node extract(List<Node> sources, Node parent, String folderName, boolean wholeArchive,
                         boolean deleteOriginal, List<String> warnings) throws IOException {
        Tasks.Progress.budget("准备解压", -1);
        if (sources.isEmpty()) throw new IOException("请选择压缩包或包内条目");
        if (folderName != null) checkName(folderName);
        if (!parent.directory || parent.container != null) throw new IOException("请选择压缩包以外的解压目录");
        try (FileTimes.Scope times = new FileTimes.Scope(context)) {
            return extractTo(sources, RootAccess.automatic(parent), folderName, wholeArchive, deleteOriginal, warnings);
        }
    }

    private Node extractTo(List<Node> sources, Node parent, String folderName, boolean wholeArchive,
                           boolean deleteOriginal, List<String> warnings) throws IOException {
        if (parent.file != null && !parent.root && !parent.file.isDirectory())
            throw new IOException("解压目标目录已不存在：" + parent.path());
        Node output = folderName == null ? parent : create(parent, unique(parent, folderName), true);
        if (sources.size() == 1 && (wholeArchive || sources.get(0).container == null)) {
            extractWhole(sources.get(0), output, deleteOriginal, warnings);
        } else {
            Map<String, List<Node>> selections = new LinkedHashMap<>();
            for (Node source : sources) {
                if (source.container == null) throw new IOException("请选择同一压缩包内的条目");
                selections.computeIfAbsent(source.container.key(), key -> new ArrayList<>()).add(source);
            }
            if (output.file != null && !output.root && selections.size() == 1) {
                List<Node> selection = selections.values().iterator().next();
                Node container = selection.get(0).container;
                File archive = archiveView(container);
                try {
                    ArchiveOps.extractVisible(archive, selection.stream().map(node -> node.entry).toList(), output.file, true);
                } finally { release(container, archive); }
            } else {
                File staged = Files.createTempDirectory(context.getCacheDir().toPath(), "extract-").toFile();
                try {
                    try (ArchiveReads reads = new ArchiveReads()) {
                        for (List<Node> selection : selections.values()) {
                            File archive = archiveView(selection.get(0).container);
                            ArchiveOps.extractSelected(archive, selection.stream().map(node -> node.entry).toList(), staged);
                        }
                    }
                    publishExtracted(staged, output, null, null);
                } finally { Tasks.Progress.cleanup(() -> delete(local(staged))); }
            }
        }
        return output;
    }

    private void extractWhole(Node requested, Node output, boolean deleteOriginal, List<String> warnings) throws IOException {
        Node source = RootAccess.automatic(requested);
        File workspace = null;
        File staged = null;
        File archive = null;
        File snapshot = null;
        String revision = null;
        try {
            if (deleteOriginal && canDeleteAfterExtraction(source)) {
                checkRemoval(source);
                if (source.file != null) PropertyChecksums.regularIdentity(source);
                workspace = Files.createTempDirectory(context.getCacheDir().toPath(), "extract-source-").toFile();
                checkName(source.name);
                snapshot = new File(workspace, source.name);
                archive = snapshot;
                revision = ArchiveCopies.copy(this, source, snapshot, () -> false);
                if (ArchiveOps.isSplitZip(snapshot)) revision = null;
                else if (ArchiveOps.isRar(snapshot) && RarArchiveOps.isMultiVolume(snapshot)) {
                    revision = null;
                    archive = archiveView(source);
                }
            } else {
                archive = archiveView(source);
            }
            if (output.file != null && !output.root && revision == null) {
                ArchiveOps.extractVisible(archive, List.of(""), output.file, false);
                if (deleteOriginal) warnings.add(source.name + " · 分卷或非本地来源已保留");
            } else {
                staged = Files.createTempDirectory(context.getCacheDir().toPath(), "extract-").toFile();
                ArchiveOps.extract(archive, "", staged);
                try {
                    publishExtracted(staged, output, source, revision);
                    if (deleteOriginal && revision == null) warnings.add(source.name + " · 分卷或非本地来源已保留");
                } catch (ExtractedSourceRetained retained) {
                    warnings.add(source.name + " · 解压文件已保存，来源保留：" + retained.getMessage());
                }
            }
        } finally {
            try {
                if (archive != null && archive != snapshot) release(source, archive);
            } finally {
                try {
                    if (workspace != null) {
                        if (snapshot != null) { ArchiveOps.clearPassword(snapshot); ArchiveOps.forget(snapshot); }
                        File temporary = workspace;
                        Tasks.Progress.cleanup(() -> delete(local(temporary)));
                    }
                } finally {
                    if (staged != null) {
                        File temporary = staged;
                        Tasks.Progress.cleanup(() -> delete(local(temporary)));
                    }
                }
            }
        }
    }

    static boolean canDeleteAfterExtraction(Node source) {
        return source.container == null && !source.directory && !RemoteMount.isRemote(source)
                && !ArchiveFormats.splitSevenZ(new File(source.name));
    }

    private void publishExtracted(File staged, Node destination, Node original, String revision) throws IOException {
        List<Node> children = list(local(staged));
        Tasks.Progress.replan(children, "写入解压目录");
        List<Node> copied = copyAll(children, destination, false);
        if (revision == null) return;

        try (var phase = Tasks.Progress.stage("确认解压内容")) {
            Map<Node, String> stamps = new HashMap<>();
            Map<Node, OutputVersion> verified = new LinkedHashMap<>();
            if (children.size() != copied.size()) throw new IOException("解压输出不完整");
            for (int i = 0; i < children.size(); i++) {
                Node target = copied.get(i);
                OutputVersion actual = verifiedOutputVersion(target, stamps);
                if (!contentSignature(children.get(i), new HashSet<>()).equals(actual.content()))
                    throw new IOException("解压输出内容不一致：" + target.name);
                verified.put(target, actual);
            }
            checkRevision(original, revision);
            for (var item : verified.entrySet()) verifyOutput(item.getKey(), item.getValue(), stamps);
            removeSingleSource(original);
        } catch (Tasks.CancelledException stopped) {
            throw stopped;
        } catch (IOException | SecurityException error) {
            throw new ExtractedSourceRetained(error);
        }
    }

    private static final class ExtractedSourceRetained extends IOException {
        ExtractedSourceRetained(Exception cause) { super(cause.getMessage(), cause); }
    }

    String unique(Node parent, String original) throws IOException {
        Set<String> names = new HashSet<>();
        for (Node n : list(parent)) names.add(n.name);
        return unique(names, original);
    }
    private static String unique(Set<String> names, String original) {
        if (!names.contains(original)) return original;
        int dot = original.lastIndexOf('.');
        String base = dot > 0 ? original.substring(0, dot) : original;
        String ext = dot > 0 ? original.substring(dot) : "";
        for (int i = 1;; i++) {
            String n = base + " (" + i + ")" + ext;
            if (!names.contains(n)) return n;
        }
    }
    File materialize(Node n) throws IOException {
        n = RootAccess.automatic(n);
        if (n.file != null && !n.root) return n.file;
        File f = File.createTempFile("import-", "-" + n.name.replaceAll("[^a-zA-Z0-9.]", "_"), context.getCacheDir());
        if (RemoteMount.owns(n.uri)) {
            var signal = previewReads.get();
            try {
                RemoteMount.get(n.uri).downloadTo(context, n, f, () -> signal != null && signal.isCanceled());
                return f;
            } catch (IOException | RuntimeException error) { Files.deleteIfExists(f.toPath()); throw error; }
        }
        try (Tasks.Progress.Phase stage = previewReads.get() == null ? Tasks.Progress.stage("准备来源") : null;
             InputStream in = read(n); var abort = previewReads.get() == null ? null : abortRead(in);
             OutputStream out = new FileOutputStream(f)) { pump(in, out); }
        catch (IOException | RuntimeException e) { Files.deleteIfExists(f.toPath()); throw e; }
        if (n.file != null) ArchiveOps.copyPassword(n.file, f);
        return f;
    }
    File materializePreview(Node node, android.os.CancellationSignal signal) throws IOException {
        previewReads.set(signal);
        try { return materialize(node); } finally { previewReads.remove(); }
    }
    static Tasks.Progress.AbortScope abortRead(InputStream in) {
        return Tasks.Progress.abortWith(() -> {
            try { in.close(); } catch (IOException ignored) { }
        });
    }
    void release(Node source, File file) throws IOException {
        ArchiveReads copying = copyingArchives.get();
        if (copying != null && copying.retains(file)) return;
        if (file.equals(archiveSnapshots.get().get(source.key()))) return;
        File volumes=splitStaging.remove(file);
        if(volumes!=null){try(var paths=Files.walk(volumes.toPath())){for(var path:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(path);}ArchiveOps.clearPassword(file);ArchiveOps.forget(file);return;}
        if (source.file == null || !source.file.equals(file)) {
            ArchiveOps.clearPassword(file);
            ArchiveOps.forget(file);
            Files.deleteIfExists(file.toPath());
        }
    }
    File archiveView(Node container) throws IOException {
        ArchiveReads copying = copyingArchives.get();
        return copying == null ? uncachedArchiveView(container) : copying.view(container).file;
    }
    private final Map<File,File> splitStaging=new java.util.concurrent.ConcurrentHashMap<>();
    private File uncachedArchiveView(Node container) throws IOException {
        try (Tasks.Progress.Phase stage = Tasks.Progress.stage("准备归档")) {
        File snapshot = Boolean.TRUE.equals(freshArchiveReads.get()) ? null : archiveSnapshots.get().get(container.key());
        if (snapshot != null) return snapshot;
        Node node = RootAccess.automatic(container);
        if (node.file != null && node.container == null && node.file.isFile() && node.file.canRead()) return node.file;
        // Protected and provider-backed inputs keep private lifetimes; metadata alone cannot prove their freshness.
        File staged=materialize(node);
        if(staged.equals(node.file))return staged;
        if(!ArchiveOps.isSplitZip(staged))return staged;
        checkName(node.name);
        File folder=Files.createTempDirectory(context.getCacheDir().toPath(),"split-archive-").toFile();
        File main=new File(folder,node.name);
        try{
            Files.move(staged.toPath(),main.toPath());ArchiveOps.copyPassword(staged,main);ArchiveOps.clearPassword(staged);ArchiveOps.forget(staged);
            Map<String,Node> siblings=new HashMap<>();Node parent=parent(node);if(parent==null)throw new IOException("无法定位 ZIP 分卷所在目录");for(Node sibling:list(parent))siblings.put(sibling.name,sibling);
            try(net.lingala.zip4j.ZipFile zip=new net.lingala.zip4j.ZipFile(main)){
                for(File part:zip.getSplitZipFiles()){if(part.equals(main))continue;Node sibling=siblings.get(part.getName());if(sibling==null||sibling.directory)throw new IOException("缺少 ZIP 分卷："+part.getName());
                    try(InputStream in=read(sibling);OutputStream out=new FileOutputStream(part)){pump(in,out);}}
            }
            splitStaging.put(main,folder);return main;
        }catch(IOException|RuntimeException error){try(var paths=Files.walk(folder.toPath())){for(var path:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(path);}Files.deleteIfExists(staged.toPath());throw error;}
        }
    }
    final class ArchiveReads implements AutoCloseable {
        private final boolean owner = copyingArchives.get() == null;
        private final Map<String, Source> sources = new LinkedHashMap<>();
        private final class Source {
            final Node node;
            final File file;
            ArchiveOps.ReadSession reader;
            Source(Node node, File file) { this.node = node; this.file = file; }
        }
        ArchiveReads() { if (owner) copyingArchives.set(this); }
        Source view(Node node) throws IOException {
            Source source = sources.get(node.key());
            if (source == null) {
                source = new Source(node, uncachedArchiveView(node));
                sources.put(node.key(), source);
            }
            return source;
        }
        ArchiveOps.ReadSession reader(Node node) throws IOException {
            Source source = view(node);
            if (source.reader == null) source.reader = new ArchiveOps.ReadSession(source.file);
            return source.reader;
        }
        boolean retains(File file) {
            for (Source source : sources.values()) if (source.file.equals(file)) return true;
            return false;
        }
        @Override public void close() throws IOException {
            if (!owner) return;
            copyingArchives.remove();
            IOException failure = null;
            List<Source> reverse = new ArrayList<>(sources.values()); Collections.reverse(reverse);
            for (Source source : reverse) {
                try { if (source.reader != null) source.reader.close(); }
                catch (IOException error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
                try { release(source.node, source.file); }
                catch (IOException error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
            }
            sources.clear();
            if (failure != null) throw failure;
        }
    }
    /** A bounded-lifetime, verified source view. Real-source fingerprint checks bypass this map. */
    final class ArchiveSnapshot implements AutoCloseable {
        final Node source;
        final String revision;
        private File copy;
        private final FileState directState;
        private final String directVersion;
        private final MoveStamp directStamp;
        private final boolean directSplit;
        ArchiveSnapshot(Node source, String expected) throws IOException {
            this(source, expected, false);
        }
        ArchiveSnapshot(Node source, String expected, boolean allowDirectZip) throws IOException {
            try (Tasks.Progress.Phase stage = Tasks.Progress.stage("准备归档")) {
            this.source = source;
            Node direct = RootAccess.automatic(source);
            directSplit = SplitZipEdits.canEdit(direct);
            if (directSplit) {
                directState = null;
                directVersion = null;
                directStamp = null;
                copy = direct.file;
                revision = SplitZipEdits.fingerprint(copy);
                if (expected != null && !expected.equals(revision)) throw new IOException("归档分卷已变化，请重新选择");
                return;
            }
            if (allowDirectZip && source.file != null && !source.root && Build.VERSION.SDK_INT >= 27
                    && source.name.toLowerCase(Locale.ROOT).endsWith(".zip")
                    && !Files.isSymbolicLink(source.file.toPath()) && source.file.getParentFile().canWrite()
                    && !ArchiveOps.isEncrypted(source.file) && !ArchiveOps.isSplitZip(source.file)) {
                directVersion = PropertyChecksums.regularIdentity(source);
                directStamp = currentMoveStamp(source);
                directState = FileState.read(source.file);
                revision = directState.fingerprint();
                verifyDirect();
                if (expected != null && !expected.equals(revision)) throw new IOException("归档来源已变化，请刷新后重新选择");
                copy = source.file;
                return;
            }
            directState = null;
            directVersion = null;
            directStamp = null;
            Node identitySource = source;
            while (identitySource.container != null) identitySource = identitySource.container;
            identitySource = RootAccess.automatic(identitySource);
            String before = identity(identitySource);
            String nestedRevision = source.container == null ? null : fingerprint(source);
            copy = File.createTempFile("archive-snapshot-", "-" + source.name.replaceAll("[^a-zA-Z0-9.]", "_"), context.getCacheDir());
            try {
                String copied;
                try (InputStream in = read(source); OutputStream out = new FileOutputStream(copy)) { copied = pumpAndDigest(in, out); }
                if (!before.equals(identity(identitySource))) throw new IOException("读取期间归档来源已变化");
                revision = nestedRevision == null ? before + ":" + copied : nestedRevision;
                if (nestedRevision != null) checkRevision(source, nestedRevision);
                if (expected != null && !expected.equals(revision)) throw new IOException("归档来源已变化，请刷新后重新选择");
                if (source.file != null) ArchiveOps.copyPassword(source.file, copy);
                if(ArchiveOps.isSplitZip(copy)) {
                    checkName(source.name);File folder=Files.createTempDirectory(context.getCacheDir().toPath(),"split-snapshot-").toFile();
                    File main=new File(folder,source.name);
                    try {
                        String completeRevision=ArchiveCopies.copy(FileStore.this,source,main,()->false);
                        if(!revision.equals(completeRevision))throw new IOException("读取期间归档来源已变化");
                        release(source,copy);copy=main;splitStaging.put(main,folder);
                    }catch(IOException|RuntimeException error){try(var paths=Files.walk(folder.toPath())){for(var path:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(path);}catch(IOException cleanup){error.addSuppressed(cleanup);}throw error;}
                }
                archiveSnapshots.get().put(source.key(), copy);
            } catch (IOException | RuntimeException e) { release(source, copy); throw e; }
            }
        }
        void verify() throws IOException { checkRevision(source, revision); }
        private void verifyDirect() throws IOException {
            if (!directVersion.equals(PropertyChecksums.regularIdentity(source)))
                throw new IOException("归档来源已变化，请刷新后重新选择");
            if (directStamp != null && !directStamp.equals(currentMoveStamp(source)))
                throw new IOException("归档来源已变化，请刷新后重新选择");
        }
        void removeEntries(Collection<Node> entries, ArchiveOps.ArchiveGuard destination) throws IOException {
            Set<String> removals = archiveRemovals(source, entries);
            if (directSplit) {
                SplitZipEdits.rewrite(copy, revision, Collections.emptyMap(), Collections.emptyMap(), removals, destination);
                return;
            }
            if (directState != null) {
                ArchiveOps.removeVerified(copy, removals, directState, this::verifyDirect, directStamp != null, destination);
                return;
            }
            // Rewrite the verified private snapshot in place; write() still checks the live
            // source revision before publishing it, including same-size/same-time edits.
            ArchiveOps.rewriteBatch(copy, Collections.emptyMap(), removals);
            write(source, copy, revision, destination);
        }
        public void close() throws IOException {
            if (directState == null && !directSplit) {
                Map<String, File> snapshots = archiveSnapshots.get();
                snapshots.remove(source.key(), copy);
                if (snapshots.isEmpty()) archiveSnapshots.remove();
                release(source, copy);
            }
        }
    }
    static void checkRemoval(Node node) throws IOException {
        if(RemoteMount.isRemote(node))throw new IOException("请在网络存储页面管理远程文件");
        if (node.container != null && ArchiveFormats.splitSevenZ(new File(node.container.name)))
            throw new IOException("分卷 7Z 请先合并为单卷，再移动或删除包内条目");
        if (node.file != null && RootAccess.protectedStorageDirectory(node.file))
            throw new IOException("不能删除、移动或重命名存储根目录及 Android/data、Android/obb");
    }
    private Object archiveLock(Node node) throws IOException {
        while (node.container != null) node = node.container;
        return node.file != null ? ArchiveOps.lock(node.file) : ArchiveOps.lock(node.key());
    }
    private void editArchive(Node source, String remove, String rename, Map<String, File> additions) throws IOException {
        editArchive(source, remove, rename, additions, null);
    }
    private void editArchive(Node source, String remove, String rename, Map<String, File> additions, String expected) throws IOException {
        editArchive(source, remove, rename, additions, expected, Collections.emptySet());
    }
    private void editArchive(Node source, String remove, String rename, Map<String, File> additions, String expected,
                             Set<String> removals) throws IOException {
        editArchive(source, remove, rename, additions, expected, removals, null);
    }
    private String editArchive(Node source, String remove, String rename, Map<String, File> additions, String expected,
                             Set<String> removals, ArchiveOps.ArchiveGuard destination) throws IOException {
        try (Tasks.Progress.Phase stage = Tasks.Progress.stage("准备归档")) {
            synchronized (archiveLock(source)) {
                checkWritable(source);
                source = RootAccess.automatic(source);
                String baseline = expected == null ? fingerprint(source) : expected;
                checkRevision(source, baseline);
                if (SplitZipEdits.canEdit(source)) {
                    Map<String, String> renames = rename == null ? Collections.emptyMap() : Map.of(remove, rename);
                    Set<String> deleted = new HashSet<>(removals);
                    if (remove != null && rename == null) deleted.add(remove);
                    SplitZipEdits.rewrite(source.file, baseline, renames, additions, deleted, destination);
                    return fingerprint(source);
                }
                File archive = File.createTempFile("archive-edit-", "-" + source.name.replaceAll("[^a-zA-Z0-9.]", "_"), context.getCacheDir());
                try {
                    try (InputStream input = read(source); OutputStream output = new FileOutputStream(archive)) { pump(input, output); }
                    if (source.file != null) ArchiveOps.copyPassword(source.file, archive);
                    checkRevision(source, baseline);
                    Tasks.Progress.phase("重建归档");
                    if (removals.isEmpty()) ArchiveOps.rewrite(archive, remove, rename, additions);
                    else ArchiveOps.rewriteBatch(archive, additions, removals);
                    return write(source, archive, baseline, destination);
                } finally { release(source, archive); }
            }
        }
    }
    static void pump(InputStream in, OutputStream out) throws IOException {
        pump(in, out, -1);
    }
    static void pump(InputStream in, OutputStream out, long expectedSize) throws IOException {
        byte[] buffer = new byte[128 * 1024];
        long total = 0;
        while (true) {
            Tasks.Progress.check();
            int count;
            try { count = in.read(buffer); }
            catch (IOException | SecurityException error) { throw streamFailure("读取来源", error); }
            Tasks.Progress.check();
            if (count == -1) break;
            if (count == 0) continue;
            if (expectedSize >= 0 && count > expectedSize - total) {
                TransferLog.stage("读取来源");
                throw new IOException("来源超过声明长度 " + expectedSize + " 字节");
            }
            try { out.write(buffer, 0, count); }
            catch (IOException | SecurityException error) { throw streamFailure("写入目标", error); }
            Tasks.Progress.bytes(count);
            total += count;
        }
        try { out.flush(); }
        catch (IOException | SecurityException error) { throw streamFailure("写入目标", error); }
        if (expectedSize >= 0 && total != expectedSize) {
            TransferLog.stage("核对文件长度");
            throw new IOException("写入内容长度不完整，预期 " + expectedSize + " 字节，实际 " + total + " 字节");
        }
    }
    private static IOException streamFailure(String stage, Exception error) {
        TransferLog.stage(stage);
        if (error instanceof Tasks.CancelledException cancelled) return cancelled;
        if (Tasks.Progress.stopping() || Thread.currentThread().isInterrupted()) {
            var cancelled = new Tasks.CancelledException();
            cancelled.initCause(error);
            return cancelled;
        }
        if (AccessDiagnostics.denied(error)) return new AccessDiagnostics.Failure(stage, error);
        return error instanceof IOException io ? io : new IOException(stage, error);
    }
    private static String pumpAndDigest(InputStream in, OutputStream out) throws IOException {
        MessageDigest digest = sha256Digest();
        byte[] buffer = new byte[128 * 1024]; int count;
        while ((count = in.read(buffer)) != -1) if (count > 0) {
            Tasks.Progress.check(); out.write(buffer, 0, count); digest.update(buffer, 0, count); Tasks.Progress.bytes(count);
        }
        out.flush(); return hexDigest(digest.digest());
    }
    static MessageDigest sha256Digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    static String hexDigest(byte[] bytes) {
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            int b = value & 255; hex.append("0123456789abcdef".charAt(b >>> 4)).append("0123456789abcdef".charAt(b & 15));
        }
        return hex.toString();
    }
    static byte[] readBytes(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(limit, 128 * 1024));
        byte[] buffer = new byte[Math.min(128 * 1024, Math.max(1, limit))];
        int total = 0;
        while (total < limit) {
            int n = in.read(buffer, 0, Math.min(buffer.length, limit - total));
            if (n < 0) break;
            if (n == 0) continue;
            out.write(buffer, 0, n); total += n;
        }
        return out.toByteArray();
    }
    static void skip(InputStream in, long count) throws IOException {
        long left = count;
        while (left > 0) {
            long skipped = in.skip(left);
            if (skipped > 0) { left -= skipped; continue; }
            if (in.read() < 0) throw new EOFException("文件已到末尾");
            left--;
        }
    }
    record FileState(long device, long inode, long size, long modified, int mode, int uid, int gid, String digest) {
        private static FileState metadata(File file) throws IOException {
            try {
                android.system.StructStat stat = android.system.Os.lstat(file.getAbsolutePath());
                if (android.system.OsConstants.S_ISLNK(stat.st_mode))
                    throw new IOException("不能直接保存符号链接，请打开真实文件");
                if (!android.system.OsConstants.S_ISREG(stat.st_mode)) throw new IOException("保存目标不是普通文件");
                return new FileState(stat.st_dev, stat.st_ino, stat.st_size, stat.st_mtime,
                        stat.st_mode & 07777, stat.st_uid, stat.st_gid, null);
            } catch (android.system.ErrnoException error) { throw new IOException(error); }
        }
        static FileState read(File file) throws IOException {
            FileState before = metadata(file);
            String digest;
            try (InputStream input = new FileInputStream(file)) { digest = FileStore.digest(input); }
            if (!before.equals(metadata(file))) throw new IOException("读取期间文件已变化");
            return new FileState(before.device, before.inode, before.size, before.modified,
                    before.mode, before.uid, before.gid, digest);
        }
        String fingerprint() {
            return device + ":" + inode + ":" + size + ":" + modified + ":" + Integer.toOctalString(mode)
                    + ":" + uid + ":" + gid + ":" + digest;
        }
        private boolean sameMetadata(FileState other) {
            return device == other.device && inode == other.inode && size == other.size && modified == other.modified
                    && mode == other.mode && uid == other.uid && gid == other.gid;
        }
    }
    static void publish(File tmp, File target, FileState before) throws IOException {
        publish(tmp, target, before, null);
    }
    static void publish(File tmp, File target, FileState before, ArchiveOps.ArchiveGuard trustedVersion) throws IOException {
        publish(tmp, target, before, trustedVersion, null);
    }
    static String publish(File tmp, File target, FileState before, ArchiveOps.ArchiveGuard trustedVersion,
                          ArchiveOps.ArchiveGuard destination) throws IOException {
        try {
            FileState staged = FileState.metadata(tmp);
            if ((staged.mode & 0200) == 0) android.system.Os.chmod(tmp.getAbsolutePath(), staged.mode | 0200);
            try (RandomAccessFile output = new RandomAccessFile(tmp, "rw")) { output.getFD().sync(); }
            if (staged.uid != before.uid || staged.gid != before.gid)
                android.system.Os.chown(tmp.getAbsolutePath(), before.uid, before.gid);
            if (FileState.metadata(tmp).mode != before.mode) android.system.Os.chmod(tmp.getAbsolutePath(), before.mode);
            FileState ready = FileState.metadata(tmp);
            if (ready.uid != before.uid || ready.gid != before.gid || ready.mode != before.mode)
                throw new IOException("无法保留原文件权限，原文件未替换");
            String sourceStamp = destination == null || Build.VERSION.SDK_INT < 27 ? null
                    : PropertyChecksums.regularIdentity(local(target));
            if (trustedVersion == null) {
                if (!before.equals(FileState.read(target))) throw new IOException("保存目标已在外部改变，请重新打开");
            } else {
                if (!before.sameMetadata(FileState.metadata(target))) throw new IOException("保存目标已在外部改变，请重新打开");
                trustedVersion.verify();
            }
            if (destination != null) {
                destination.verify();
                if (sourceStamp != null && !sourceStamp.equals(PropertyChecksums.regularIdentity(local(target))))
                    throw new IOException("核对移动目标期间归档已变化，来源保留");
                if (sourceStamp == null && !before.sameMetadata(FileState.metadata(target)))
                    throw new IOException("核对移动目标期间归档已变化，来源保留");
                Tasks.Progress.check();
            }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return ready.device + ":" + ready.inode;
        } catch (android.system.ErrnoException error) { throw new IOException(error); }
    }
    static void replace(File tmp, File to) throws IOException {
        try { Files.move(tmp.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(tmp.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }
    static void checkName(String name) throws IOException {
        if (name.trim().isEmpty() || name.equals(".") || name.equals("..") ||
                name.contains("/") || name.contains("\\") || name.indexOf('\0') >= 0)
            throw new IOException("文件名无效");
    }
    static String quote(String s) { return "'" + s.replace("'", "'\\''") + "'"; }
    static String rootWriteCommand(String apk, String path, String temporary, long size, String expected) {
        return "CLASSPATH=" + quote(apk) + " /system/bin/app_process /system/bin " + RootWriter.class.getName() + " "
                + quote(path) + " " + quote(temporary) + " " + size + " " + quote(expected == null ? "" : expected);
    }
    static String shell(String command, boolean root) throws IOException {
        ShellRunner.Result result = new ShellRunner().run(command, null, root, 45000, null, false);
        if (result.timedOut()) throw new IOException("命令超过 45 秒，已停止");
        if (result.exitCode() != 0) throw new IOException("exit " + result.exitCode() + "\n" + result.output());
        return result.output();
    }
    private static void await(Process p) throws IOException {
        try {
            if (!p.waitFor(30, TimeUnit.SECONDS)) { p.destroyForcibly(); throw new IOException("ROOT 写入超时"); }
            if (p.exitValue() != 0) throw new IOException("ROOT 写入失败");
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(e); }
    }
    static String compactSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        double value = bytes;
        int unit = 0;
        while (value >= 1024 && unit < 6) { unit++; value /= 1024; }
        return String.format(Locale.ROOT, "%.2f%c", value, "BKMGTPE".charAt(unit));
    }
    static String size(long n) {
        if (n < 0) return "?";
        if (n < 1024) return n + " B";
        if (n < 1048576) return String.format(Locale.US, "%.1f K", n / 1024.0);
        if (n < 1073741824L) return String.format(Locale.US, "%.1f M", n / 1048576.0);
        return String.format(Locale.US, "%.1f G", n / 1073741824.0);
    }
}
