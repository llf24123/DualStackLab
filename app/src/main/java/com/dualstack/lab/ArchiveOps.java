package com.dualstack.lab;

import net.lingala.zip4j.model.FileHeader;
import java.io.*;
import java.nio.file.Files;
import java.util.*;
import java.util.zip.*;

final class ArchiveOps {
    private static final Object CACHE_LOCK = new Object();
    private static final Map<String, java.lang.ref.WeakReference<Object>> locks = new HashMap<>();
    static Object lock(String key) {
        synchronized (locks) {
            if (locks.size() > 256) locks.entrySet().removeIf(e -> e.getValue().get() == null);
            var reference = locks.get(key); Object monitor = reference == null ? null : reference.get();
            if (monitor == null) { monitor = new Object(); locks.put(key, new java.lang.ref.WeakReference<>(monitor)); }
            return monitor;
        }
    }
    static Object lock(File file) throws IOException { return lock(file.getCanonicalPath()); }

    interface RewriteBoundary { void beforeRewrite(File archive) throws IOException; }
    static volatile RewriteBoundary testRewriteBoundary;
    record Item(String path, String name, boolean directory, long size, long modified) {}
    private record Stamp(long size, long modified, long device, long inode, long change, long changeNanos, long modifiedNanos) {}
    // Store only noncanonical spellings. All other names can use the ZIP's own lookup table.
    private record Index(Stamp stamp, Map<String, List<Item>> folders, Map<String, String> aliases) {}
    private static Stamp stamp(File file) throws IOException {
        try {
            android.system.StructStat stat = android.system.Os.stat(file.getPath());
            if (android.os.Build.VERSION.SDK_INT >= 27)
                return new Stamp(stat.st_size, stat.st_mtime, stat.st_dev, stat.st_ino,
                        stat.st_ctim.tv_sec, stat.st_ctim.tv_nsec, stat.st_mtim.tv_nsec);
            return new Stamp(stat.st_size, file.lastModified(), stat.st_dev, stat.st_ino, stat.st_ctime, 0, 0);
        } catch (android.system.ErrnoException error) { throw new IOException(error); }
    }
    private static final Map<String, Index> indexes = new LinkedHashMap<>(8, .75f, true);
    private static final Map<String, char[]> passwords = new HashMap<>();
    static final class PasswordRequired extends IOException {
        final File file;
        PasswordRequired(File file) { super("此归档已加密，请输入正确密码"); this.file = file; }
    }
    static synchronized void setPassword(File file, char[] password) {
        try {
            char[] previous = passwords.put(file.getCanonicalPath(), password.clone());
            if (previous != null) Arrays.fill(previous, '\0');
        } catch (IOException ignored) { }
    }
    static synchronized void copyPassword(File source, File staged) {
        char[] value = cachedPassword(source);
        if (value != null) setPassword(staged, value);
    }
    static synchronized void clearPassword(File file) {
        try {
            char[] removed = passwords.remove(file.getCanonicalPath());
            if (removed != null) Arrays.fill(removed, '\0');
        } catch (IOException ignored) { }
    }
    private static char[] cachedPassword(File file) {
        try { return passwords.get(file.getCanonicalPath()); } catch (IOException ignored) { return null; }
    }
    // Readers own their copy. Clearing or replacing a password cannot corrupt a running transfer.
    static synchronized char[] password(File file) {
        char[] value = cachedPassword(file);
        return value == null ? null : value.clone();
    }
    private static boolean encrypted(String message) {
        return message != null && message.toLowerCase(Locale.ROOT).contains("encrypted");
    }
    static boolean isEncrypted(File file) {
        if (isRar(file)) return RarArchiveOps.encrypted(file);
        if (ArchiveFormats.sevenZ(file)) return ArchiveFormats.encryptedSevenZ(file);
        return isEncryptedZip(file);
    }
    private record SplitStamp(Stamp stamp,boolean split){}
    private static final Map<String,SplitStamp> splitChecks=new LinkedHashMap<>(8,.75f,true);
    static boolean isSplitZip(File file)throws IOException {
        String key=file.getCanonicalPath();Stamp current=stamp(file);
        synchronized(CACHE_LOCK){SplitStamp checked=splitChecks.get(key);if(checked!=null&&checked.stamp.equals(current))return checked.split;}
        boolean split=false;
        try(RandomAccessFile in=new RandomAccessFile(file,"r")){
            int length=(int)Math.min(in.length(),65557);byte[] tail=new byte[length];in.seek(in.length()-length);in.readFully(tail);
            for(int i=length-22;i>=0;i--)if(tail[i]==0x50&&tail[i+1]==0x4b&&tail[i+2]==5&&tail[i+3]==6){
                int comment=(tail[i+20]&255)|((tail[i+21]&255)<<8);if(i+22+comment!=length)continue;
                split=tail[i+4]!=0||tail[i+5]!=0||tail[i+6]!=0||tail[i+7]!=0;break;
            }
        }
        synchronized(CACHE_LOCK){splitChecks.put(key,new SplitStamp(current,split));while(splitChecks.size()>8)splitChecks.remove(splitChecks.keySet().iterator().next());}return split;
    }
    static synchronized boolean hasPassword(File file) { return cachedPassword(file) != null; }
    private static boolean isEncryptedZip(File file) {
        if (isRar(file) || ArchiveFormats.supported(file)) return false;
        try {
            String key = file.getCanonicalPath(); Stamp current = stamp(file);
            Fallback checked; synchronized (CACHE_LOCK) { checked = encryptionChecks.get(key); }
            if (checked != null && checked.stamp.equals(current)) return checked.encrypted;
            try (net.lingala.zip4j.ZipFile zip = new net.lingala.zip4j.ZipFile(file)) {
                boolean encrypted = zip.isEncrypted();
                synchronized (CACHE_LOCK) {
                    encryptionChecks.put(key, new Fallback(current, encrypted));
                    while (encryptionChecks.size() > CACHE_LIMIT) encryptionChecks.remove(encryptionChecks.keySet().iterator().next());
                }
                return encrypted;
            }
        }
        catch (Exception ignored) { return false; }
    }
    private static void cachePassword(File archive, char[] password) {
        if (password != null && password.length > 0) setPassword(archive, password);
    }
    static List<Item> list(File file, String prefix) throws IOException {
        synchronized (lock(file)) { return listLocked(file, prefix.isEmpty() ? prefix : zipPath(prefix)); }
    }
    private static List<Item> listLocked(File file, String prefix) throws IOException {
        if (isRar(file)) return cachedFolder(file, prefix, () -> RarArchiveOps.list(file, prefix));
        if (ArchiveFormats.splitSevenZ(file)) return ArchiveFormats.list(file, prefix);
        if (ArchiveFormats.supported(file)) return cachedFolder(file, prefix, () -> ArchiveFormats.list(file, prefix));
        if(isSplitZip(file))return cachedFolder(file,prefix,()->listZip4j(file,prefix));
        String key = file.getCanonicalPath();
        Stamp current = stamp(file);
        Fallback fallback;
        synchronized (CACHE_LOCK) {
            Index cached = indexes.get(key);
            if (cached != null && cached.stamp.equals(current))
                return new ArrayList<>(cached.folders.getOrDefault(prefix, Collections.emptyList()));
            if (cached != null) { indexes.remove(key); indexItems.remove(key); }
            fallback = fallbacks.get(key);
            if (fallback != null && !fallback.stamp.equals(current)) { fallbacks.remove(key); fallback = null; }
        }
        final Fallback selectedFallback = fallback;
        if (fallback != null && fallback.stamp.equals(current))
            return cachedFolder(file, prefix, () -> selectedFallback.encrypted ? listZip4j(file, prefix) : listPrefix(file, prefix));
        Map<String, Map<String, Item>> folders = new HashMap<>();
        Set<String> names = new HashSet<>();
        Map<String, String> aliases = new HashMap<>();
        int indexed = 0;
        try (ZipFile zip = new ZipFile(file)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                Tasks.Progress.check();
                ZipEntry entry = entries.nextElement();
                String path = zipPath(entry.getName());
                if (path.isEmpty()) continue; // Conventional ./ root directory marker.
                if (!path.equals(entry.getName())) aliases.put(path, entry.getName());
                if (!names.add(path)) throw new IOException("归档存在规范化后重名的条目：" + path);
                String parent = "";
                String[] pieces = path.split("/");
                for (int i = 0; i < pieces.length; i++) {
                    String name = pieces[i]; if (name.isEmpty()) throw new IOException("归档路径包含空目录名");
                    boolean folder = i < pieces.length - 1 || path.endsWith("/");
                    String child = parent + name + (folder ? "/" : "");
                    Map<String, Item> children = folders.computeIfAbsent(parent, p -> new LinkedHashMap<>());
                    if (!children.containsKey(child)) {
                        children.put(child, new Item(child, name, folder, folder ? 0 : entry.getSize(), entry.getTime()));
                        if (++indexed > INDEX_LIMIT) {
                            rememberFallback(key, current, false);
                            return cachedFolder(file, prefix, () -> listPrefix(file, prefix));
                        }
                    }
                    parent = child;
                }
            }
        } catch (ZipException error) {
            if (encrypted(error.getMessage())) {
                rememberFallback(key, current, true);
                return cachedFolder(file, prefix, () -> listZip4j(file, prefix));
            }
            throw error;
        }
        Map<String, List<Item>> lists = new HashMap<>();
        folders.forEach((parent, items) -> {
            List<Item> children = new ArrayList<>(items.values());
            children.sort((a, b) -> a.directory != b.directory ? (a.directory ? -1 : 1) : NaturalOrder.compare(a.name, b.name));
            lists.put(parent, children);
        });
        int total = lists.values().stream().mapToInt(List::size).sum();
        if (!current.equals(stamp(file))) throw new IOException("读取目录时压缩包已变化，请刷新");
        if (total <= INDEX_LIMIT) {
            synchronized (CACHE_LOCK) {
                indexes.put(key, new Index(current, lists, aliases)); indexItems.put(key, total); trimIndexes();
            }
        }
        return new ArrayList<>(lists.getOrDefault(prefix, Collections.emptyList()));
    }
    /** Whole-archive ZIP indexes up to this many entries; one APK of this size costs a few MiB of heap. */
    private static final int INDEX_LIMIT = 60000, INDEX_BUDGET = 120000, FOLDER_BUDGET = 30000;
    private static final int CACHE_LIMIT = 8, PREFIX_LIMIT = 32;
    private static final Map<String, Integer> indexItems = new HashMap<>();
    private record Folders(Stamp stamp, Map<String, List<Item>> lists) {}
    private record Fallback(Stamp stamp, boolean encrypted) {}
    private static final Map<String, Fallback> fallbacks = new LinkedHashMap<>(8, .75f, true);
    private static final Map<String, Fallback> encryptionChecks = new LinkedHashMap<>(8, .75f, true);
    private static final Map<String, Folders> folderCache = new LinkedHashMap<>(8, .75f, true);
    private interface Lister { List<Item> list() throws IOException; }
    private static void rememberFallback(String key, Stamp stamp, boolean encrypted) {
        synchronized (CACHE_LOCK) {
            fallbacks.put(key, new Fallback(stamp, encrypted));
            while (fallbacks.size() > CACHE_LIMIT) fallbacks.remove(fallbacks.keySet().iterator().next());
        }
    }
    private static List<Item> cachedFolder(File file, String prefix, Lister lister) throws IOException {
        String key = file.getCanonicalPath();
        Stamp current = stamp(file);
        synchronized (CACHE_LOCK) {
            Folders cached = folderCache.get(key);
            if (cached != null && cached.stamp.equals(current)) {
                List<Item> known = cached.lists.get(prefix); if (known != null) return new ArrayList<>(known);
            }
        }
        List<Item> known = lister.list();
        synchronized (CACHE_LOCK) {
            Folders folders = folderCache.get(key);
            if (folders == null || !folders.stamp.equals(current)) {
                folders = new Folders(current, new LinkedHashMap<>(8, .75f, true)); folderCache.put(key, folders);
            }
            if (known.size() <= FOLDER_BUDGET) {
                folders.lists.put(prefix, known);
                while (folders.lists.size() > PREFIX_LIMIT) folders.lists.remove(folders.lists.keySet().iterator().next());
            }
            trimFolders();
        }
        return new ArrayList<>(known);
    }
    private static void trimIndexes() {
        int total = 0; for (int count : indexItems.values()) total += count;
        Iterator<String> oldest = indexes.keySet().iterator();
        while ((total > INDEX_BUDGET || indexes.size() > CACHE_LIMIT) && oldest.hasNext()) {
            String key = oldest.next(); Integer removed = indexItems.remove(key);
            total -= removed == null ? 0 : removed; oldest.remove();
        }
    }
    private static void trimFolders() {
        int total = 0;
        for (Folders folders : folderCache.values()) for (List<Item> items : folders.lists.values()) total += items.size();
        Iterator<Folders> oldest = folderCache.values().iterator();
        while ((total > FOLDER_BUDGET || folderCache.size() > CACHE_LIMIT) && oldest.hasNext()) {
            for (List<Item> items : oldest.next().lists.values()) total -= items.size();
            oldest.remove();
        }
    }
    /** Drops cached listings after an archive is rewritten in place. */
    static synchronized void forget(File archive) {
        try {
            String key = archive.getCanonicalPath();
            synchronized (CACHE_LOCK) {
                indexes.remove(key); indexItems.remove(key); folderCache.remove(key); fallbacks.remove(key); encryptionChecks.remove(key);splitChecks.remove(key);
            }
        } catch (IOException ignored) { }
    }
    private static List<Item> listZip4j(File file, String prefix) throws IOException {
        Map<String, Map<String, Item>> folders = new HashMap<>();
        Set<String> names = new HashSet<>();
        try (net.lingala.zip4j.ZipFile zip = new net.lingala.zip4j.ZipFile(file)) {
            for (FileHeader header : zip.getFileHeaders()) {
                String path = zipPath(header.getFileName());
                if (path.isEmpty()) continue;
                if (!names.add(path)) throw new IOException("归档存在规范化后重名的条目：" + path);
                boolean directory = header.isDirectory() || path.endsWith("/");
                validateEntry(directory && path.endsWith("/") ? path.substring(0, path.length() - 1) : path);
                String[] pieces = path.split("/");
                String parent = "";
                for (int i = 0; i < pieces.length; i++) {
                    if (pieces[i].isEmpty()) throw new IOException("归档路径包含空目录名");
                    boolean folder = i < pieces.length - 1 || directory;
                    String child = parent + pieces[i] + (folder ? "/" : "");
                    folders.computeIfAbsent(parent, ignored -> new LinkedHashMap<>()).putIfAbsent(child,
                            new Item(child, pieces[i], folder, folder ? 0 : Math.max(0, header.getUncompressedSize()),
                                    Math.max(0, header.getLastModifiedTimeEpoch())));
                    parent = child;
                }
            }
        } catch (Exception error) {
            throw new IOException("无法读取 ZIP 目录：" + error.getMessage(), error);
        }
        List<Item> result = new ArrayList<>(folders.getOrDefault(prefix, Collections.emptyMap()).values());
        result.sort((a, b) -> a.directory != b.directory ? (a.directory ? -1 : 1) : NaturalOrder.compare(a.name, b.name));
        return result;
    }
    private static List<Item> listPrefix(File file, String prefix) throws IOException {
        Map<String, Item> items = new LinkedHashMap<>();
        Set<String> names = new HashSet<>();
        try (ZipFile zip = new ZipFile(file)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement(); String path = zipPath(entry.getName());
                if (path.isEmpty()) continue;
                if (!names.add(path)) throw new IOException("归档存在规范化后重名的条目：" + path);
                if (!path.startsWith(prefix) || path.equals(prefix)) continue;
                String suffix = path.substring(prefix.length()); int slash = suffix.indexOf('/');
                boolean folder = slash >= 0 || path.endsWith("/");
                String name = slash >= 0 ? suffix.substring(0, slash) : suffix;
                if (name.isEmpty()) continue;
                String key = prefix + name + (folder ? "/" : "");
                items.putIfAbsent(key, new Item(key, name, folder, folder ? 0 : entry.getSize(), entry.getTime()));
            }
        }
        List<Item> result = new ArrayList<>(items.values());
        result.sort((a, b) -> a.directory != b.directory ? (a.directory ? -1 : 1) : NaturalOrder.compare(a.name, b.name));
        return result;
    }
    static long entrySize(File file, String entry) throws IOException {
        if (ArchiveFormats.supported(file)) {
            for (Item item : list(file, entry.contains("/") ? entry.substring(0, entry.lastIndexOf('/') + 1) : ""))
                if (item.path().equals(entry)) return item.size();
            return -1;
        }
        if (isRar(file)) return RarArchiveOps.entrySize(file, entry);
        try (ReadSession reader = new ReadSession(file)) { return reader.size(entry); }
        catch (MissingEntry missing) { return -1; }
    }
    static boolean containsEntry(File file, String entry) throws IOException {
        if(ArchiveFormats.single(file))return list(file,"").stream().anyMatch(item->item.path().equals(entry));
        return entrySize(file, entry) >= 0;
    }
    static List<String> entryNames(File file) throws IOException {
        if (ArchiveFormats.supported(file)) {
            List<String> names = new ArrayList<>();
            ArrayDeque<String> pending = new ArrayDeque<>(); pending.add("");
            while (!pending.isEmpty()) for (Item item : list(file, pending.remove())) {
                names.add(item.path()); if (item.directory()) pending.add(item.path());
            }
            return names;
        }
        if (isRar(file)) return RarArchiveOps.entryNames(file);
        List<String> names = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (isSplitZip(file) || isEncryptedZip(file)) {
            try (net.lingala.zip4j.ZipFile zip = new net.lingala.zip4j.ZipFile(file)) {
                for (FileHeader header : zip.getFileHeaders()) addEntryName(names, seen, header.getFileName());
            }
            return names;
        }
        try (ZipFile zip = new ZipFile(file)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) addEntryName(names, seen, entries.nextElement().getName());
        }
        return names;
    }
    private static void addEntryName(List<String> names, Set<String> seen, String raw) throws IOException {
        String path = zipPath(raw);
        if (path.isEmpty()) return;
        if (!seen.add(path)) throw new IOException("归档存在规范化后重名的条目：" + path);
        names.add(path);
    }
    static byte[] bytes(File file, String entry, int limit) throws IOException {
        try (InputStream in = openEntry(file, entry)) {
            byte[] data = FileStore.readBytes(in, limit + 1);
            if (data.length > limit) throw new IOException("条目超过编辑上限 " + FileStore.size(limit));
            return data;
        }
    }
    static InputStream openEntry(File file, String entry) throws IOException {
        if (isRar(file)) return RarArchiveOps.openEntry(file, entry);
        if (ArchiveFormats.supported(file)) return ArchiveFormats.openEntry(file, entry);
        ReadSession reader = new ReadSession(file);
        try {
            return new FilterInputStream(reader.open(entry)) {
                @Override public void close() throws IOException {
                    try { super.close(); } finally { reader.close(); }
                }
            };
        } catch (IOException | RuntimeException error) {
            try { reader.close(); } catch (IOException close) { error.addSuppressed(close); }
            throw error;
        }
    }
    private static final class MissingEntry extends IOException {
        MissingEntry() { super("归档条目不存在"); }
    }
    /** One copy operation owns this reader; entry streams close independently of its archive. */
    static final class ReadSession implements AutoCloseable {
        private final File file;
        private ZipFile zip;
        private net.lingala.zip4j.ZipFile encryptedZip;
        private char[] secret;
        private final Map<String, Long> sizes = new HashMap<>();
        private final Set<String> sizeFolders = new HashSet<>();
        private boolean namesScanned;
        private Map<String, String> rawNames, validatedAliases;

        ReadSession(File file) throws IOException {
            this.file = file;
            if (isRar(file) || ArchiveFormats.supported(file)) return;
            if(isSplitZip(file)){openEncrypted();return;}
            String key = file.getCanonicalPath();
            Index index;
            synchronized (CACHE_LOCK) { index = indexes.get(key); }
            boolean canReuse = index != null && index.stamp.changeNanos != 0 && index.stamp.equals(stamp(file));
            try { zip = new ZipFile(file); }
            catch (ZipException error) {
                if (!encrypted(error.getMessage())) throw error;
                openEncrypted();
            }
            if (zip != null && canReuse) {
                try {
                    if (!index.stamp.equals(stamp(file))) throw new IOException("打开时压缩包已变化，请刷新");
                    validatedAliases = index.aliases;
                } catch (IOException | RuntimeException error) {
                    zip.close();
                    throw error;
                }
            }
        }
        private void openEncrypted() throws IOException {
            secret = password(file);
            if (secret == null && isEncryptedZip(file)) throw new PasswordRequired(file);
            encryptedZip = new net.lingala.zip4j.ZipFile(file, secret);
        }
        InputStream open(String entry) throws IOException {
            Tasks.Progress.check(); entry = zipPath(entry);
            if (zip != null) {
                String raw = rawName(entry); ZipEntry item = raw == null ? null : zip.getEntry(raw);
                if (item == null || entry.endsWith("/")) throw new MissingEntry();
                return checkedZipStream(zip, item);
            }
            if (encryptedZip != null) {
                String raw = rawName(entry); FileHeader header = raw == null ? null : encryptedZip.getFileHeader(raw);
                if (header == null || header.isDirectory() || entry.endsWith("/")) throw new MissingEntry();
                return encryptedZip.getInputStream(header);
            }
            return openEntry(file, entry);
        }
        long size(String entry) throws IOException {
            entry = zipPath(entry);
            if (zip != null) {
                String raw = rawName(entry); ZipEntry item = raw == null ? null : zip.getEntry(raw);
                if (item == null || entry.endsWith("/")) throw new MissingEntry();
                return item.getSize();
            }
            if (encryptedZip != null) {
                String raw = rawName(entry); FileHeader item = raw == null ? null : encryptedZip.getFileHeader(raw);
                if (item == null || item.isDirectory() || entry.endsWith("/")) throw new MissingEntry();
                return item.getUncompressedSize();
            }
            String prefix = entry.substring(0, entry.lastIndexOf('/') + 1);
            if (sizeFolders.add(prefix))
                for (Item item : list(file, prefix)) sizes.put(item.path(), item.size());
            Long size = sizes.get(entry);
            if (size == null) throw new MissingEntry();
            return size;
        }
        private java.util.stream.Stream<String> names() throws IOException {
            return zip != null ? zip.stream().map(ZipEntry::getName)
                    : encryptedZip.getFileHeaders().stream().map(FileHeader::getFileName);
        }
        private String rawName(String entry) throws IOException {
            if (validatedAliases != null) return validatedAliases.getOrDefault(entry, entry);
            if (!namesScanned) {
                rawNames = new HashMap<>();
                try (java.util.stream.Stream<String> names = names()) {
                    Iterator<String> iterator = names.iterator();
                    while (iterator.hasNext()) {
                        Tasks.Progress.check(); String raw = iterator.next(), path = zipPath(raw);
                        if (path.isEmpty()) continue;
                        if (rawNames.putIfAbsent(path, raw) != null) throw new IOException("归档存在规范化后重名的条目：" + path);
                        if (rawNames.size() > INDEX_LIMIT) { rawNames = null; break; }
                    }
                }
                namesScanned = true;
            }
            if (rawNames != null) return rawNames.get(entry);
            String result = null;
            try (java.util.stream.Stream<String> names = names()) {
                Iterator<String> iterator = names.iterator();
                while (iterator.hasNext()) {
                    Tasks.Progress.check(); String raw = iterator.next();
                    if (!zipPath(raw).equals(entry)) continue;
                    if (result != null) throw new IOException("归档存在规范化后重名的条目：" + entry);
                    result = raw;
                }
            }
            return result;
        }
        @Override public void close() throws IOException {
            if (zip != null) zip.close();
            try { if (encryptedZip != null) encryptedZip.close(); }
            finally { if (secret != null) Arrays.fill(secret, '\0'); }
        }
    }
    private static InputStream checkedZipStream(ZipFile zip, ZipEntry entry) throws IOException {
        InputStream input = zip.getInputStream(entry);
        return new InputStream() {
            private final CRC32 crc = new CRC32();
            private long size;

            @Override public int read() throws IOException {
                int value = input.read();
                if (value >= 0) { crc.update(value); size++; }
                verify(value < 0);
                return value;
            }

            @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                if (length == 0) return 0;
                int count = input.read(bytes, offset, length);
                if (count > 0) { crc.update(bytes, offset, count); size += count; }
                verify(count < 0);
                return count;
            }

            private void verify(boolean endOfEntry) throws IOException {
                if (size > entry.getSize() || endOfEntry && size != entry.getSize())
                    throw new IOException("ZIP 条目大小不匹配：" + entry.getName());
                if (endOfEntry && crc.getValue() != entry.getCrc())
                    throw new IOException("ZIP 条目 CRC32 不匹配：" + entry.getName());
            }

            @Override public int available() throws IOException { return input.available(); }
            @Override public void close() throws IOException { input.close(); }
        };
    }
    static boolean isRar(File file) {
        String name = file.getName().toLowerCase(Locale.ROOT);
        if (name.endsWith(".rar")) return true;
        if (file.length() < 7) return false;
        try (InputStream in = new FileInputStream(file)) {
            byte[] signature = new byte[8]; int count = in.read(signature);
            return count >= 7 && signature[0] == 'R' && signature[1] == 'a' && signature[2] == 'r'
                    && signature[3] == '!' && signature[4] == 0x1a && signature[5] == 0x07
                    && (signature[6] == 0x00 || (count >= 8 && signature[6] == 0x01 && signature[7] == 0x00));
        } catch (IOException ignored) { return false; }
    }
    static File extractOne(File archive, String entry, File target) throws IOException {
        boolean keepExisting = isRar(archive) || ArchiveFormats.supported(archive) || isEncryptedZip(archive) || isSplitZip(archive);
        File parent = target.getAbsoluteFile().getParentFile();
        if (!parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) throw new IOException("无法创建输出目录");
        if (keepExisting && target.exists()) throw new IOException("解压目标已存在：" + target.getName());
        File tmp = File.createTempFile(".archive-entry-", ".tmp", parent);
        try {
            try (InputStream in = openEntry(archive, entry); OutputStream out = new FileOutputStream(tmp)) {
                copyBounded(in, out, new ExtractionSpace(parent).member(-1, 0));
            }
            Tasks.Progress.check();
            if (keepExisting) Files.move(tmp.toPath(), target.toPath());
            else FileStore.replace(tmp, target);
            return target;
        } finally { Files.deleteIfExists(tmp.toPath()); }
    }
    static File safeTarget(File root, String path) throws IOException {
        if (path.startsWith("/") || path.startsWith("\\") || path.contains("\\") || path.indexOf('\0') >= 0)
            throw new IOException("归档路径无效：" + path);
        File target = new File(root, path);
        java.nio.file.Path base=root.getCanonicalFile().toPath(), resolved=target.getCanonicalFile().toPath();
        if (java.util.Arrays.asList(path.split("/")).contains("..") || resolved.equals(base) || !resolved.startsWith(base))
            throw new IOException("归档条目越过输出目录：" + path);
        return target;
    }
    static void extract(File archive, String prefix, File output) throws IOException {
        extract(archive, List.of(prefix), output, false, true);
    }
    static void extractSelected(File archive, List<String> entries, File output) throws IOException {
        extract(archive, entries, output, true, true);
    }
    // Completed files in a visible destination may have been edited during extraction.
    static void extractVisible(File archive, List<String> entries, File output, boolean selected) throws IOException {
        extract(archive, entries, output, selected, false);
    }
    private static void extract(File archive, List<String> entries, File output, boolean selected, boolean privateOutput) throws IOException {
        Tasks.Progress.budget("解压文件", -1);
        if (ArchiveFormats.supported(archive)) {
            ArchiveFormats.extract(archive, entries, output, selected, privateOutput);
            return;
        }
        if (isRar(archive)) {
            RarArchiveOps.extract(archive, entries, output, selected);
            return;
        }
        if (!output.isDirectory() && !output.mkdirs()) throw new IOException("无法创建输出目录");
        ZipExtraction extraction = new ZipExtraction(entries, selected);
        try (ReadSession reader = new ReadSession(archive)) {
            if (reader.zip != null) {
                Enumeration<? extends ZipEntry> members = reader.zip.entries();
                while (members.hasMoreElements()) {
                    ZipEntry member = members.nextElement();
                    extraction.add(member.getName(), member.isDirectory(), member.getSize(), member.getTime(),
                            () -> checkedZipStream(reader.zip, member));
                }
            } else {
                for (FileHeader member : reader.encryptedZip.getFileHeaders()) {
                    extraction.add(member.getFileName(), member.isDirectory(), member.getUncompressedSize(),
                            member.getLastModifiedTimeEpoch(), () -> reader.encryptedZip.getInputStream(member));
                }
            }
            extraction.write(output);
        }
    }
    private interface MemberInput { InputStream open() throws IOException; }
    private record ExtractMember(String path, String relative, boolean directory, long size, long modified, MemberInput source) { }
    private static final class ZipExtraction {
        private final Map<String, String> prefixes = new HashMap<>();
        private final Set<String> names = new HashSet<>();
        private final Set<String> missing = new LinkedHashSet<>();
        private final List<ExtractMember> members = new ArrayList<>();
        private final boolean selected;
        private long expected;

        ZipExtraction(List<String> entries, boolean selected) throws IOException {
            this.selected = selected;
            for (String entry : entries) {
                String prefix = entry.isEmpty() ? entry : zipPath(entry);
                String base = prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix;
                if (selected && !prefix.isEmpty()) missing.add(prefix);
                prefixes.put(prefix, base.substring(base.lastIndexOf('/') + 1));
            }
        }

        void add(String raw, boolean directory, long size, long modified, MemberInput source) throws IOException {
            Tasks.Progress.check();
            String path = zipPath(raw);
            if (path.isEmpty()) return;
            if (!names.add(path)) throw new IOException("归档存在规范化后重名的条目：" + path);
            directory |= path.endsWith("/");
            if (prefixes.containsKey("")) add(path, path, directory, size, modified, source);
            missing.remove(path);
            String exact = prefixes.get(path);
            if (exact != null && (selected || !path.endsWith("/")))
                add(path, selected ? exact : path, directory, size, modified, source);
            for (int slash = path.indexOf('/'); slash >= 0 && slash + 1 < path.length(); slash = path.indexOf('/', slash + 1)) {
                String ancestor = path.substring(0, slash + 1);
                String base = prefixes.get(ancestor);
                if (base == null) continue;
                missing.remove(ancestor);
                String relative = selected ? base + path.substring(slash) : path.substring(slash + 1);
                add(path, relative, directory, size, modified, source);
            }
        }

        private void add(String path, String relative, boolean directory, long size, long modified, MemberInput source) {
            members.add(new ExtractMember(path, relative, directory, size, modified, source));
            if (!directory) expected = addSize(expected, size);
        }

        void write(File output) throws IOException {
            if (!missing.isEmpty()) throw new IOException("归档中找不到所选条目：\n" + String.join("\n", missing));
            Tasks.Progress.budget("解压文件", expected);
            ExtractionSpace space = new ExtractionSpace(output);
            space.checkTotal(expected);
            long written = 0;
            for (ExtractMember member : members) {
                Tasks.Progress.step(member.path());
                File target = safeTarget(output, member.relative());
                if (member.directory()) {
                    if (!target.mkdirs() && !target.isDirectory()) throw new IOException("创建目录失败");
                    continue;
                }
                if (target.exists()) throw new IOException("解压目标已存在：" + member.relative());
                File parent = target.getParentFile();
                if (!parent.isDirectory() && !parent.mkdirs()) throw new IOException("创建目录失败");
                File tmp = File.createTempFile(".extract-", ".tmp", parent);
                try {
                    try (InputStream in = member.source().open(); OutputStream out = new FileOutputStream(tmp)) {
                        long count = copyBounded(in, out, space.member(member.size(), written));
                        if (member.size() >= 0 && count != member.size()) throw new IOException("ZIP 条目内容不完整：" + member.path());
                        written += count;
                    }
                    Tasks.Progress.check();
                    FileTimes.extracted(tmp, member.modified());
                    Files.move(tmp.toPath(), target.toPath());
                } finally { Files.deleteIfExists(tmp.toPath()); }
            }
        }
    }
    // Rebuild beside the archive and commit only after every entry has been written.
    static void rewrite(File archive, String remove, String rename, Map<String, File> additions) throws IOException {
        rewrite(archive, remove, rename, additions, Collections.emptySet());
    }
    static void removeAll(File archive, Set<String> removals) throws IOException {
        rewriteBatch(archive, Collections.emptyMap(), removals);
    }
    static void rewriteBatch(File archive, Map<String, File> additions, Set<String> removals) throws IOException {
        rewrite(archive, null, null, additions, normalizedRemovals(removals));
    }
    static void renameAll(File archive, Map<String, String> renames) throws IOException {
        synchronized (lock(archive)) { renameAllLocked(archive, renames); }
    }
    private static void renameAllLocked(File archive, Map<String, String> renames) throws IOException {
        if (isRar(archive) || ArchiveFormats.supported(archive) || isEncryptedZip(archive) || isSplitZip(archive))
            throw new IOException("此格式暂不支持直接重命名，请先解压");
        renames = normalizedRenames(renames);
        FileStore.FileState before = FileStore.FileState.read(archive);
        File temp = File.createTempFile(".archive-renames-", ".zip", archive.getParentFile());
        try {
            Set<String> written = new HashSet<>();
            try (org.apache.commons.compress.archivers.zip.ZipFile zip = org.apache.commons.compress.archivers.zip.ZipFile.builder().setFile(archive).get();
                 org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream out = new org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream(temp)) {
                Enumeration<org.apache.commons.compress.archivers.zip.ZipArchiveEntry> entries = zip.getEntriesInPhysicalOrder();
                while (entries.hasMoreElements()) {
                    Tasks.Progress.check();
                    var entry = entries.nextElement(); String name = zipPath(entry.getName()), target = name;
                    if (name.isEmpty()) continue;
                    if (ApkInstall.isApkName(archive.getName()) && isSignature(name)) continue;
                    for (var rename : renames.entrySet()) if (name.equals(rename.getKey()) || rename.getKey().endsWith("/") && name.startsWith(rename.getKey())) {
                        target = rename.getValue() + name.substring(rename.getKey().length()); break;
                    }
                    if (!written.add(target)) throw new IOException("重命名后归档条目冲突：" + target);
                    var next = new org.apache.commons.compress.archivers.zip.ZipArchiveEntry(target);
                    next.setMethod(entry.getMethod()); next.setSize(entry.getSize()); next.setCompressedSize(entry.getCompressedSize()); next.setCrc(entry.getCrc());
                    if (entry.getTime() >= 0) next.setTime(entry.getTime());
                    if (entry.getComment() != null) next.setComment(entry.getComment());
                    next.setUnixMode(entry.getUnixMode()); next.setInternalAttributes(entry.getInternalAttributes()); next.setExternalAttributes(entry.getExternalAttributes());
                    InputStream raw = zip.getRawInputStream(entry);
                    if (raw == null) throw new IOException("无法读取压缩数据：" + name);
                    try (InputStream in = new FilterInputStream(raw) {
                        @Override public int read(byte[] b, int off, int len) throws IOException { Tasks.Progress.check(); return super.read(b, off, len); }
                        @Override public int read() throws IOException { Tasks.Progress.check(); return super.read(); }
                    }) { out.addRawArchiveEntry(next, in); }
                }
            }
            Tasks.Progress.check(); FileStore.publish(temp, archive, before); forget(archive);
        } finally { Files.deleteIfExists(temp.toPath()); }
    }
    private static void rewrite(File archive, String remove, String rename, Map<String, File> additions,
                                Set<String> removals) throws IOException {
        synchronized (lock(archive)) { rewriteLocked(archive, remove, rename, additions, removals); }
    }
    private static void rewriteLocked(File archive, String remove, String rename, Map<String, File> additions,
                                      Set<String> removals) throws IOException {
        rewriteLocked(archive, remove, rename, additions, removals, null, null, false, null);
    }
    interface ArchiveGuard { void verify() throws IOException; }
    static void removeVerified(File archive, Set<String> removals, FileStore.FileState state, ArchiveGuard guard,
                               boolean trustedVersion, ArchiveGuard destination) throws IOException {
        synchronized (lock(archive)) {
            rewriteLocked(archive, null, null, Collections.emptyMap(), removals, state, guard, trustedVersion, destination);
        }
    }
    private static void rewriteLocked(File archive, String remove, String rename, Map<String, File> additions,
                                      Set<String> removals, FileStore.FileState known, ArchiveGuard guard, boolean trustedVersion, ArchiveGuard destination) throws IOException {
        try (Tasks.Progress.Phase stage = Tasks.Progress.stage("重建归档")) {
            RewriteBoundary boundary = testRewriteBoundary; if (boundary != null) boundary.beforeRewrite(archive);
            Tasks.Progress.check();
            if (guard != null) guard.verify();
            FileStore.FileState before = known == null ? FileStore.FileState.read(archive) : known;
            additions = normalizedAdditions(additions);
            removals = normalizedRemovals(removals);
            if (remove != null) remove = entryPath(remove);
            if (rename != null) rename = entryPath(rename);
            boolean sevenZ = ArchiveFormats.sevenZ(archive);
            if (sevenZ) {
                if (ArchiveFormats.splitSevenZ(archive)) throw new IOException("分卷 7Z 请先合并为单卷，再移动包内条目");
                if (rename != null || !additions.isEmpty() || (remove == null && removals.isEmpty()))
                    throw new IOException("7Z 写回仅支持移除条目");
                if (remove != null) removals.add(remove);
            } else if (isRar(archive) || ArchiveFormats.supported(archive) || isEncryptedZip(archive) || isSplitZip(archive)) {
                throw new IOException("此归档格式暂不支持直接修改，请先解压后编辑");
            }
            File tmp = File.createTempFile(".archive-", sevenZ ? ".7z" : ".zip", archive.getParentFile());
            boolean apk = ApkInstall.isApkName(archive.getName());
            try {
                if (sevenZ) ArchiveFormats.rebuildSevenZWithout(archive, tmp, removals);
                else rewriteCompressed(archive, tmp, remove, rename, additions, removals, apk);
                Tasks.Progress.check();
                if (guard != null) guard.verify();
                FileStore.publish(tmp, archive, before, trustedVersion ? guard : null, destination);
                forget(archive);
            } finally { Files.deleteIfExists(tmp.toPath()); }
        }
    }
    private static void rewriteCompressed(File archive, File output, String remove, String rename, Map<String, File> additions, Set<String> removals, boolean apk) throws IOException {
        try (ZipFile metadata = new ZipFile(archive);
                org.apache.commons.compress.archivers.zip.ZipFile zip = org.apache.commons.compress.archivers.zip.ZipFile.builder()
                        .setUseUnicodeExtraFields(false).setFile(archive).get();
                org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream out = new org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream(output)) {
            if (metadata.getComment() != null) out.setComment(metadata.getComment());
            Set<String> deleted = new HashSet<>(removals);
            if (remove != null && rename == null) deleted.add(remove);
            rewriteCompressedEntries(zip, out, rename == null ? Map.of() : Map.of(remove, rename), additions, deleted, apk);
        }
    }

    static void rewriteSplitCompressed(File archive, java.nio.file.Path[] volumes, File output, long volumeSize, Map<String, String> renames,
                                       Map<String, File> additions, Set<String> removals) throws IOException {
        renames = normalizedRenames(renames);
        additions = normalizedAdditions(additions);
        removals = normalizedRemovals(removals);
        writeSplitZipResult(archive, volumes, output, volumeSize, renames, additions, removals);
        if (!isSplitZip(output)) {
            // Commons Compress leaves a split signature even when the result fits into one disk.
            // Re-emit the small result as a standard ZIP so Android and other ZIP readers accept it.
            Files.delete(output.toPath());
            forget(output);
            writeSplitZipResult(archive, volumes, output, 0, renames, additions, removals);
        }
    }

    private static void writeSplitZipResult(File archive, java.nio.file.Path[] volumes, File output, long volumeSize,
                                            Map<String, String> renames, Map<String, File> additions, Set<String> removals) throws IOException {
        try (var metadata = new net.lingala.zip4j.ZipFile(archive);
             var channel = org.apache.commons.compress.archivers.zip.ZipSplitReadOnlySeekableByteChannel.forPaths(volumes);
             var zip = org.apache.commons.compress.archivers.zip.ZipFile.builder().setUseUnicodeExtraFields(false)
                     .setSeekableByteChannel(channel).get();
             var out = volumeSize == 0 ? new org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream(output)
                     : new org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream(output, volumeSize)) {
            if (metadata.getComment() != null) out.setComment(metadata.getComment());
            rewriteCompressedEntries(zip, out, renames, additions, removals, false);
        }
    }

    private static void rewriteCompressedEntries(org.apache.commons.compress.archivers.zip.ZipFile zip,
             org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream out, Map<String, String> renames,
             Map<String, File> additions, Set<String> removals, boolean apk) throws IOException {
            Set<String> names = new HashSet<>(), written = new HashSet<>();
            Enumeration<org.apache.commons.compress.archivers.zip.ZipArchiveEntry> entries = zip.getEntriesInPhysicalOrder();
            while (entries.hasMoreElements()) {
                Tasks.Progress.check();
                org.apache.commons.compress.archivers.zip.ZipArchiveEntry entry = entries.nextElement();
                String name = zipPath(entry.getName());
                if (name.isEmpty()) continue;
                if (!names.add(name)) throw new IOException("归档存在规范化后重名的条目：" + name);
                if (removals.contains(name) || removedParent(name, removals) || apk && isSignature(name)
                        || additions.containsKey(name)) continue;
                String target = name;
                for (var rename : renames.entrySet()) {
                    String old = rename.getKey();
                    if (name.equals(old) || old.endsWith("/") && name.startsWith(old)) {
                        target = rename.getValue() + name.substring(old.length()); break;
                    }
                }
                if (!written.add(target)) throw new IOException("归档存在重复条目：" + target);
                var next = new org.apache.commons.compress.archivers.zip.ZipArchiveEntry(entry);
                if (!target.equals(entry.getName())) {
                    next = new org.apache.commons.compress.archivers.zip.ZipArchiveEntry(target);
                    next.setMethod(entry.getMethod()); next.setSize(entry.getSize()); next.setCompressedSize(entry.getCompressedSize()); next.setCrc(entry.getCrc());
                    if (entry.getTime() >= 0) next.setTime(entry.getTime());
                    if (entry.getComment() != null) next.setComment(entry.getComment());
                    next.setUnixMode(entry.getUnixMode()); next.setInternalAttributes(entry.getInternalAttributes()); next.setExternalAttributes(entry.getExternalAttributes());
                }
                InputStream compressed = zip.getRawInputStream(entry);
                if (compressed == null) throw new IOException("无法读取归档成员的压缩数据：" + name);
                try (InputStream input = new FilterInputStream(compressed) {
                    @Override public int read(byte[] buffer, int offset, int length) throws IOException {
                        Tasks.Progress.check(); int count = super.read(buffer, offset, length);
                        if (count > 0) Tasks.Progress.bytes(count); return count;
                    }
                    @Override public int read() throws IOException {
                        Tasks.Progress.check(); int value = super.read();
                        if (value >= 0) Tasks.Progress.bytes(1); return value;
                    }
                }) {
                    out.addRawArchiveEntry(next, input);
                }
            }
            for (Map.Entry<String, File> addition : additions.entrySet()) {
                Tasks.Progress.check();
                if (!written.add(addition.getKey())) throw new IOException("归档条目冲突：" + addition.getKey());
                var entry = new org.apache.commons.compress.archivers.zip.ZipArchiveEntry(addition.getKey());
                if (addition.getValue() != null) entry.setTime(addition.getValue().lastModified());
                out.putArchiveEntry(entry);
                if (addition.getValue() != null) try (InputStream input = new FileInputStream(addition.getValue())) { FileStore.pump(input, out); }
                out.closeArchiveEntry();
            }
    }

    private static boolean removedParent(String name, Set<String> removals) {
        for (int slash = name.indexOf('/'); slash >= 0; slash = name.indexOf('/', slash + 1))
            if (removals.contains(name.substring(0, slash + 1))) return true;
        return false;
    }
    static boolean isSignature(String name) {
        String upper = name.toUpperCase(Locale.ROOT);
        return upper.equals("META-INF/MANIFEST.MF") || (upper.startsWith("META-INF/")
                && (upper.endsWith(".SF") || upper.endsWith(".RSA") || upper.endsWith(".DSA")
                || upper.endsWith(".EC") || upper.startsWith("META-INF/SIG-")));
    }
    static void validateEntry(String name) throws IOException {
        if (name.contains("\\")) throw new IOException("归档路径无效");
        // New names stay canonical; legacy ZIP member names are mapped separately by zipPath.
        if (!entryPath(name).equals(name)) throw new IOException("归档路径无效");
    }
    private static boolean drivePrefix(String name) {
        if (name.length() < 2 || name.charAt(1) != ':') return false;
        char c = name.charAt(0);
        return c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z';
    }
    /** Map legacy ZIP separators and harmless dot segments to one public member name. */
    private static String zipPath(String raw) throws IOException {
        String path = raw.replace('\\', '/');
        if (path.isEmpty() || path.startsWith("/") || path.indexOf('\0') >= 0
                || drivePrefix(path)) throw new IOException("归档路径无效");
        // Most entries are already canonical. Avoid two regex compilations, split and
        // reassembly for every name, while treating .hidden as a regular file.
        if (!path.startsWith(".") && !path.contains("/.") && !path.contains("//")) return path;
        String[] pieces = path.split("/", -1);
        StringJoiner normalized = new StringJoiner("/");
        for (int i = 0; i < pieces.length; i++) {
            String piece = pieces[i];
            if (piece.equals("..") || piece.isEmpty() && i != pieces.length - 1)
                throw new IOException("归档路径无效");
            if (!piece.isEmpty() && !piece.equals(".")) normalized.add(piece);
        }
        String result = normalized.toString();
        if (drivePrefix(result)) throw new IOException("归档路径无效");
        return !result.isEmpty() && (path.endsWith("/") || path.endsWith("/.")) ? result + "/" : result;
    }
    private static String entryPath(String name) throws IOException {
        String path = zipPath(name);
        if (path.isEmpty()) throw new IOException("不能操作归档根目录");
        return path;
    }
    private static Map<String, File> normalizedAdditions(Map<String, File> additions) throws IOException {
        Map<String, File> result = new LinkedHashMap<>();
        for (var entry : additions.entrySet()) {
            String path = entryPath(entry.getKey());
            if (result.containsKey(path)) throw new IOException("归档存在规范化后重名的条目：" + path);
            result.put(path, entry.getValue());
        }
        return result;
    }
    private static Map<String, String> normalizedRenames(Map<String, String> renames) throws IOException {
        Map<String, String> result = new LinkedHashMap<>();
        for (var entry : renames.entrySet()) {
            String path = entryPath(entry.getKey());
            if (result.putIfAbsent(path, entryPath(entry.getValue())) != null)
                throw new IOException("归档存在规范化后重名的条目：" + path);
        }
        return result;
    }
    private static Set<String> normalizedRemovals(Set<String> removals) throws IOException {
        Set<String> result = new HashSet<>();
        for (String name : removals) result.add(entryPath(name));
        return result;
    }
    private static long copyBounded(InputStream in, OutputStream out, long limit) throws IOException {
        byte[] buffer = new byte[131072]; long total = 0; int n;
        while (true) {
            Tasks.Progress.check();n=in.read(buffer);if(n<0)break;if(n==0)continue;
            if (n > limit - total) throw new IOException("解压输出超过目标磁盘可用空间或文件系统单文件限制");
            Tasks.Progress.check();
            total += n;
            out.write(buffer, 0, n);
            Tasks.Progress.bytes(n);
        }
        return total;
    }
    static boolean matchesSelection(String path, String prefix) {
        return prefix.isEmpty() || path.equals(prefix) || prefix.endsWith("/") && path.startsWith(prefix);
    }
    static long addSize(long total, long size) { return total < 0 || size < 0 || total > Long.MAX_VALUE - size ? -1 : total + size; }
    static void pack(FileStore store, List<FileStore.Node> nodes, File output) throws IOException {
        pack(store, nodes, output, "zip", new char[0]);
    }
    static void pack(FileStore store, List<FileStore.Node> nodes, File output, String format, char[] password) throws IOException {
        pack(store, nodes, output, format, password, 6);
    }
    static final int APK_MODE = 10;
    static void pack(FileStore store, List<FileStore.Node> nodes, File output, String format, char[] password, int level) throws IOException {
        if (level == APK_MODE) {
            if (!"zip".equals(format) || password.length != 0) throw new IOException("APK 模式仅适用于未加密的 ZIP");
            try (var out = new org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream(output)) {
                out.setLevel(6);
                packZipEntries(store, nodes, (node, path) -> {
                    var entry = new org.apache.commons.compress.archivers.zip.ZipArchiveEntry(path);
                    if (node.modified > 0) entry.setTime(node.modified);
                    int alignment = apkAlignment(path);
                    if (alignment > 0) {
                        entry.setMethod(ZipEntry.STORED);
                        entry.setAlignment(alignment);
                    }
                    out.putArchiveEntry(entry);
                    if (!node.directory) try (InputStream in = store.read(node)) { FileStore.pump(in, out); }
                    out.closeArchiveEntry();
                });
            }
            return;
        }
        if (level < 0 || level > 9) throw new IOException("压缩级别无效");
        try (Tasks.Progress.Phase stage = Tasks.Progress.stage("压缩文件")) {
            if (!format.equals("zip")) {
                if (password.length != 0 && !format.equals("7z")) throw new IOException("此格式不支持压缩密码，请使用 ZIP 或 7Z");
                ArchiveFormats.pack(store, nodes, output, format, level, password);
                if (password.length != 0) cachePassword(output, password);
                return;
            }
            if (password.length == 0 && level != 0) {
                try (ZipOutputStream out = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(output)))) {
                    out.setLevel(level);
                    packZipEntries(store, nodes, (node, path) -> {
                        ZipEntry entry = new ZipEntry(path);
                        if (node.modified > 0) entry.setTime(node.modified);
                        out.putNextEntry(entry);
                        if (!node.directory) try (InputStream in = store.read(node)) { FileStore.pump(in, out); }
                        out.closeEntry();
                    });
                }
            } else try (net.lingala.zip4j.io.outputstream.ZipOutputStream out = new net.lingala.zip4j.io.outputstream.ZipOutputStream(
                    new BufferedOutputStream(new FileOutputStream(output)), password)) {
                Set<String> seen = new HashSet<>();
                for (FileStore.Node node : nodes) packEncrypted(store, node, node.name, out, seen, level, password.length > 0);
                if (password.length > 0) cachePassword(output, password);
            }
        }
    }
    /** Caller owns an empty staging directory; the .zip part is published last. */
    static List<File> packSplit(FileStore store,List<FileStore.Node> nodes,File output,char[] password,int level,long splitSize)throws IOException {
        if(splitSize<65536)throw new IOException("ZIP 分卷至少 64 KiB");
        if(level < 0 || level > 9) throw new IOException("分卷压缩级别无效");
        try(net.lingala.zip4j.io.outputstream.SplitOutputStream sink=new net.lingala.zip4j.io.outputstream.SplitOutputStream(output,splitSize);
            net.lingala.zip4j.io.outputstream.ZipOutputStream out=new net.lingala.zip4j.io.outputstream.ZipOutputStream(sink,password)){
            Set<String> seen=new HashSet<>();for(FileStore.Node node:nodes)packEncrypted(store,node,node.name,out,seen,level,password.length>0);
        }
        Tasks.Progress.check();cachePassword(output,password);
        try(net.lingala.zip4j.ZipFile zip=new net.lingala.zip4j.ZipFile(output,password)){return new ArrayList<>(zip.getSplitZipFiles());}
    }
    private static void packEncrypted(FileStore store, FileStore.Node node, String path,
            net.lingala.zip4j.io.outputstream.ZipOutputStream out, Set<String> seen, int level, boolean encrypted) throws IOException {
        String key = node.file != null ? node.file.getCanonicalPath() : node.key();
        if (!seen.add(key)) throw new IOException("目录包含循环引用");
        Tasks.Progress.step(path);
        validateEntry(path);
        net.lingala.zip4j.model.ZipParameters parameters = new net.lingala.zip4j.model.ZipParameters();
        parameters.setFileNameInZip(path + (node.directory ? "/" : ""));
        parameters.setEncryptFiles(!node.directory && encrypted);
        parameters.setCompressionMethod(level == 0 ? net.lingala.zip4j.model.enums.CompressionMethod.STORE : net.lingala.zip4j.model.enums.CompressionMethod.DEFLATE);
        if (level != 0) for (var candidate : net.lingala.zip4j.model.enums.CompressionLevel.values()) {
            if (candidate.getLevel() == level) { parameters.setCompressionLevel(candidate); break; }
        }
        parameters.setEncryptionMethod(net.lingala.zip4j.model.enums.EncryptionMethod.AES);
        parameters.setAesKeyStrength(net.lingala.zip4j.model.enums.AesKeyStrength.KEY_STRENGTH_256);
        if (node.modified > 0) parameters.setLastModifiedFileTime(node.modified);
        File payload = null;
        try {
            if (!node.directory && level == 0) { payload = store.materialize(node); parameters.setEntrySize(payload.length()); }
            else if (node.directory) parameters.setEntrySize(0);
            out.putNextEntry(parameters);
            if (!node.directory) try (InputStream input = payload == null ? store.read(node) : new BufferedInputStream(new FileInputStream(payload))) { FileStore.pump(input, out); }
            out.closeEntry();
        } finally { if (payload != null) store.release(node, payload); }
        if (node.directory) for (FileStore.Node child : store.list(node))
            packEncrypted(store, child, path + "/" + child.name, out, seen, level, encrypted);
        seen.remove(key);
    }
    private static int apkAlignment(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".so")) return 16384;
        return switch (lower.substring(lower.lastIndexOf('.') + 1)) {
            case "arsc", "png", "jpg", "jpeg", "gif", "webp", "avif", "mp3", "ogg", "wav", "m4a",
                    "mp4", "webm", "mkv", "3gp", "flac", "aac" -> 4;
            default -> 0;
        };
    }
    private interface EntryWriter { void write(FileStore.Node node, String path) throws IOException; }
    private static void packZipEntries(FileStore store, List<FileStore.Node> nodes, EntryWriter writer) throws IOException {
        Set<String> seen = new HashSet<>(), written = new HashSet<>();
        for (FileStore.Node node : nodes) packNode(store, node, node.name, writer, seen, written);
    }
    private static void packNode(FileStore store, FileStore.Node node, String path, EntryWriter writer,
                                 Set<String> seen, Set<String> written) throws IOException {
        String canonical = node.file != null ? node.file.getCanonicalPath() : node.key();
        if (!seen.add(canonical)) throw new IOException("目录包含循环引用");
        Tasks.Progress.step(path);
        validateEntry(path);
        if (!written.add(path)) throw new IOException("归档存在同名条目：" + path);
        writer.write(node, path + (node.directory ? "/" : ""));
        if (node.directory) for (FileStore.Node n : store.list(node)) packNode(store, n, path + "/" + n.name, writer, seen, written);
        seen.remove(canonical);
    }
    private ArchiveOps() {}
}
