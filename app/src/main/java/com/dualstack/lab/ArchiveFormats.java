package com.dualstack.lab;

import org.apache.commons.compress.MemoryLimitException;
import org.apache.commons.compress.PasswordRequiredException;
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZFile;
import org.apache.commons.compress.archivers.sevenz.SevenZMethod;
import org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration;
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream;
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream;
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream;
import org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorInputStream;
import org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorOutputStream;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.*;

final class ArchiveFormats {
    static boolean extractable(FileStore.Node node) {
        return !node.directory && (isArchiveName(node.name) || ApkInstall.isApkName(node.name));
    }

    static boolean isArchiveName(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".zip") || lower.endsWith(".rar") || lower.endsWith(".jar")
                || lower.endsWith(".apks") || lower.endsWith(".xapk") || supported(new File(name));
    }

    static final String[] PACK_FORMATS = {"zip", "7z", "tar", "tar.gz", "tar.xz", "tar.zst", "tar.bz2", "tar.lz4",
            "gz", "xz", "zst", "bz2", "lz4"};
    static boolean streamFormat(String format) {
        return switch (format) {
            case "gz", "xz", "zst", "bz2", "lz4" -> true;
            default -> false;
        };
    }
    static boolean supported(File file) {
        String name = file.getName().toLowerCase(Locale.ROOT);
        return name.endsWith(".tar") || name.endsWith(".tar.gz") || name.endsWith(".tgz")
                || name.endsWith(".tar.bz2") || name.endsWith(".tbz2") || name.endsWith(".tbz") || sevenZ(file)
                || name.endsWith(".tar.xz") || name.endsWith(".txz") || name.endsWith(".tar.lz4") || name.endsWith(".tar.zst")
                || single(file);
    }
    static boolean single(File file) {
        String name=file.getName().toLowerCase(Locale.ROOT);
        int extension = name.lastIndexOf('.');
        if (extension < 0 || (extension >= 4 && name.regionMatches(extension - 4, ".tar", 0, 4))) return false;
        return streamFormat(name.substring(extension + 1));
    }
    private static String streamName(File file)throws IOException {
        String name=file.getName().replaceFirst("(?i)\\.(gz|bz2|xz|lz4|zst)$","");
        if(name.isEmpty())name="content";ArchiveOps.validateEntry(name);return name;
    }
    static boolean sevenZ(File file) {
        return file.getName().toLowerCase(Locale.ROOT).endsWith(".7z") || splitSevenZ(file);
    }
    static boolean splitSevenZ(File file) {
        String name = file.getName();
        int dot = name.lastIndexOf('.');
        int digits = name.length() - dot - 1;
        if (dot < 3 || digits < 3 || digits > 5 || !name.regionMatches(true, dot - 3, ".7z", 0, 3)) return false;
        for (int i = dot + 1; i < name.length(); i++)
            if (name.charAt(i) < '0' || name.charAt(i) > '9') return false;
        return true;
    }
    static boolean encryptedSevenZ(File file) {
        try (var reader = openSevenZ(file, true, DecoderMemory.MAX)) {
            SevenZFile archive = reader.value;
            // Plain headers can describe encrypted payloads. Probe the first stream without reading its contents.
            SevenZArchiveEntry entry;
            while ((entry = archive.getNextEntry()) != null) {
                if (entry.hasStream()) return encryptedSevenZEntry(entry);
            }
            return false;
        } catch (ArchiveOps.PasswordRequired | PasswordRequiredException required) { return true; }
        catch (IOException | RuntimeException | OutOfMemoryError error) { return false; }
    }
    private static boolean encryptedSevenZEntry(SevenZArchiveEntry entry) {
        if (entry.getContentMethods() == null) return false;
        for (var method : entry.getContentMethods()) {
            if (method.getMethod() == org.apache.commons.compress.archivers.sevenz.SevenZMethod.AES256SHA256) return true;
        }
        return false;
    }
    private static DecoderMemory.Reader<SevenZFile> openSevenZ(File file, boolean usePassword, long requested) throws IOException {
        DecoderMemory.Lease lease = DecoderMemory.acquire(requested);
        var builder = SevenZFile.builder().setMaxMemoryLimitKiB(lease.kib());
        java.nio.channels.SeekableByteChannel channel = null;
        char[] password = usePassword ? ArchiveOps.password(file) : null;
        try {
            if (splitSevenZ(file)) {
                String name = file.getName(), base = name.substring(0, name.lastIndexOf('.') + 1);
                File parent = file.getAbsoluteFile().getParentFile();
                File[] siblings = parent.listFiles();
                if (siblings == null) throw new IOException("无法读取 7Z 分卷所在目录");
                Map<Integer, File> parts = new TreeMap<>();
                for (File sibling : siblings) {
                    String candidate = sibling.getName();
                    if (!candidate.startsWith(base)) continue;
                    String sequence = candidate.substring(base.length());
                    if (!sequence.matches("\\d{3,5}")) continue;
                    if (!Files.isRegularFile(sibling.toPath(), LinkOption.NOFOLLOW_LINKS)
                            || parts.putIfAbsent(Integer.parseInt(sequence), sibling) != null)
                        throw new IOException("7Z 分卷名称重复或无效");
                }
                if (parts.isEmpty() || parts.size() > 1024) throw new IOException("7Z 分卷缺失或超过 1024 卷");
                int expected = 1;
                for (int index : parts.keySet()) if (index != expected++) throw new IOException("缺少 7Z 分卷");
                channel = org.apache.commons.compress.utils.MultiReadOnlySeekableByteChannel.forFiles(parts.values().toArray(new File[0]));
                builder.setSeekableByteChannel(channel).setDefaultName(base);
            } else builder.setFile(file);
            if (password != null) builder.setPassword(password);
            return new DecoderMemory.Reader<>(builder.get(), lease);
        } catch (IOException | RuntimeException | OutOfMemoryError error) {
            lease.close();
            if (channel != null) try { channel.close(); } catch (IOException close) { error.addSuppressed(close); }
            if (error instanceof IOException io) throw sevenZReadFailure(file, io);
            if (error instanceof OutOfMemoryError memory) throw sevenZOutOfMemory(memory);
            throw error;
        } finally { if (password != null) Arrays.fill(password, '\0'); }
    }

    private static IOException sevenZReadFailure(File file, IOException error) {
        if (error instanceof PasswordRequiredException) return new ArchiveOps.PasswordRequired(file);
        if (error instanceof MemoryLimitException limit) {
            return new IOException("7Z 解码需要 " + FileStore.size(limit.getMemoryNeededInKb() * 1024)
                    + " 内存，当前解码上限为 " + FileStore.size((long) limit.getMemoryLimitInKb() * 1024)
                    + "。请在其他解压或预览结束后重试，或使用较小的压缩字典。", limit);
        }
        return error;
    }

    private static IOException sevenZOutOfMemory(OutOfMemoryError error) {
        return new IOException("当前可用内存不足，无法处理该 7Z。请关闭占用内存的预览后重试。", error);
    }

    static List<ArchiveOps.Item> list(File file, String prefix) throws IOException {
        if(single(file))return prefix.isEmpty()?List.of(new ArchiveOps.Item(streamName(file),streamName(file),false,-1,file.lastModified())):List.of();
        if (sevenZ(file)) return listSevenZ(file, prefix);
        String parent = selection(prefix);
        Map<String, ArchiveOps.Item> items = new LinkedHashMap<>();
        try (TarArchiveInputStream input = open(file)) {
            TarArchiveEntry entry;
            while ((entry = input.getNextEntry()) != null) {
                String path = path(entry, input);
                if (path.isEmpty() || !path.startsWith(parent) || path.equals(parent)) continue;
                String suffix = path.substring(parent.length());
                int slash = suffix.indexOf('/');
                boolean directory = slash >= 0 || entry.isDirectory();
                String name = slash >= 0 ? suffix.substring(0, slash) : suffix;
                String child = parent + name + (directory ? "/" : "");
                ArchiveOps.Item item = new ArchiveOps.Item(child, name, directory,
                        directory ? 0 : entry.getSize(), entry.getLastModifiedDate().getTime());
                items.putIfAbsent(child, item);
            }
        }
        List<ArchiveOps.Item> result = new ArrayList<>(items.values());
        result.sort((a, b) -> a.directory() != b.directory() ? (a.directory() ? -1 : 1)
                : a.name().compareToIgnoreCase(b.name()));
        return result;
    }

    static InputStream openEntry(File file, String entry) throws IOException {
        if(single(file)){if(!streamName(file).equals(entry))throw new IOException("压缩流条目不存在");return compressedInput(file);}
        if (sevenZ(file)) return openSevenZEntry(file, entry);
        String requested = selection(entry);
        TarArchiveInputStream input = open(file);
        try {
            TarArchiveEntry item;
            while ((item = input.getNextEntry()) != null) {
                String path = path(item, input);
                if (!path.equals(requested)) continue;
                if (item.isDirectory()) throw new IOException("请选择 TAR 内的文件");
                return input;
            }
            throw new IOException("TAR 条目不存在：" + entry);
        } catch (IOException | RuntimeException error) {
            try { input.close(); } catch (IOException cleanup) { error.addSuppressed(cleanup); }
            throw error;
        }
    }

    static void extract(File file, String prefix, File output, boolean selected) throws IOException {
        extract(file, List.of(prefix), output, selected, true);
    }
    static void extract(File file, List<String> entries, File output, boolean selected, boolean privateOutput) throws IOException {
        Tasks.Progress.budget("解压文件", -1);
        ArchiveSelection selection = new ArchiveSelection(entries, selected);
        if (single(file)) {
            String name = streamName(file);
            String relative = selection.relative(name);
            selection.checkComplete();
            if (relative != null) extractStream(file, relative, output, privateOutput);
            return;
        }
        if (sevenZ(file)) { extractSevenZ(file, selection, output, privateOutput); return; }
        ExtractionSpace space = new ExtractionSpace(output);
        List<Path> created = new ArrayList<>();
        long total = 0;
        try {
            directories(output.toPath(), created);
            try (TarArchiveInputStream input = open(file)) {
                TarArchiveEntry entry;
                while ((entry = input.getNextEntry()) != null) {
                    String path = path(entry, input);
                    if (path.isEmpty()) continue;
                    Tasks.Progress.step(path);
                    String relative = selection.relative(path);
                    if (relative == null) continue;
                    Path target = ArchiveOps.safeTarget(output, relative).toPath();
                    if (entry.isDirectory()) {
                        directories(target, created);
                        continue;
                    }
                    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS))
                        throw new IOException("解压目标已存在：" + relative);
                    long remaining = space.member(entry.getRealSize(), total);
                    directories(target.getParent(), created);
                    Path temporary = Files.createTempFile(target.getParent(), ".tar-entry-", ".tmp");
                    try {
                        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(temporary))) {
                            long copied = copy(input, out, remaining);
                            if (copied != entry.getRealSize()) throw new EOFException("TAR 条目内容不完整：" + path);
                            total += copied;
                        }
                        Tasks.Progress.check();
                        FileTimes.extracted(temporary.toFile(),entry.getLastModifiedDate().getTime());
                        Files.move(temporary, target);
                        created.add(target);
                    } finally { Files.deleteIfExists(temporary); }
                }
            }
            selection.checkComplete();
        } catch (IOException | RuntimeException error) {
            if (privateOutput) rollback(created, error);
            throw error;
        }
    }

    static void pack(FileStore store, List<FileStore.Node> nodes, File output, String format) throws IOException {
        pack(store,nodes,output,format,6);
    }
    static void pack(FileStore store, List<FileStore.Node> nodes, File output, String format,int level) throws IOException {
        pack(store, nodes, output, format, level, new char[0]);
    }
    static void pack(FileStore store, List<FileStore.Node> nodes, File output, String format, int level, char[] password) throws IOException {
        if (!Set.of("tar", "tar.gz", "tar.bz2", "tar.xz", "tar.lz4", "tar.zst", "7z", "gz", "bz2", "xz", "lz4", "zst").contains(format)) throw new IOException("不支持的压缩格式：" + format);
        Path destination = output.getCanonicalFile().toPath();
        for (FileStore.Node node : nodes) {
            if (node.file == null) continue;
            Path source = node.file.getCanonicalFile().toPath();
            if (destination.equals(source) || node.directory && destination.startsWith(source))
                throw new IOException("归档输出不能位于所选文件夹内部");
        }
        if (format.equals("7z")) { packSevenZ(store, nodes, output, level, password); return; }
        if(!format.startsWith("tar")){packStream(store,nodes,output,format,level);return;}
        Path temporary = Files.createTempFile(output.getAbsoluteFile().getParentFile().toPath(), ".tar-pack-", ".tmp");
        try {
            try (OutputStream file = new BufferedOutputStream(Files.newOutputStream(temporary));
                 OutputStream compressed = compressedOutput(file,format.equals("tar")?"tar":format.substring(4),level);
                 TarArchiveOutputStream tar = new TarArchiveOutputStream(compressed, "UTF-8")) {
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
                tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);
                tar.setAddPaxHeadersForNonAsciiNames(true);
                Set<String> seen = new HashSet<>(), written = new HashSet<>();
                for (FileStore.Node node : nodes) packNode(store, node, node.name, tar, seen, written, 0);
            }
            Tasks.Progress.check();
            FileStore.replace(temporary.toFile(), output);
        } finally { Files.deleteIfExists(temporary); }
    }

    private static void packNode(FileStore store, FileStore.Node node, String path, TarArchiveOutputStream output,
                                 Set<String> seen, Set<String> written, int depth) throws IOException {
        Tasks.Progress.step(path);
        ArchiveOps.validateEntry(path);
        if (node.file != null && Files.isSymbolicLink(node.file.toPath()))
            throw new IOException("TAR 压缩不跟随符号链接：" + path);
        String key = node.file != null ? node.file.getCanonicalPath() : node.key();
        if (depth > 256 || !seen.add(key)) throw new IOException("目录包含循环引用或嵌套过深");
        if (!written.add(path)) throw new IOException("归档存在同名条目：" + path);
        File payload = null;
        try {
            TarArchiveEntry entry = new TarArchiveEntry(path + (node.directory ? "/" : ""));
            if (node.modified > 0) entry.setModTime(node.modified);
            if (!node.directory) {
                if (node.file == null || node.root || node.size <= 0) payload = store.materialize(node);
                entry.setSize(payload != null ? payload.length()
                        : node.file != null ? node.file.length() : node.size);
            }
            output.putArchiveEntry(entry);
            if (!node.directory) try (InputStream input = payload == null ? store.read(node)
                    : new BufferedInputStream(new FileInputStream(payload))) {
                FileStore.pump(input, output);
            }
            output.closeArchiveEntry();
            if (node.directory) for (FileStore.Node child : store.list(node))
                packNode(store, child, path + "/" + child.name, output, seen, written, depth + 1);
        } finally {
            seen.remove(key);
            if (payload != null) store.release(node, payload);
        }
    }

    private static List<ArchiveOps.Item> listSevenZ(File file, String prefix) throws IOException {
        try { return listSevenZ(file, prefix, 16 * DecoderMemory.MIB); }
        catch (IOException e) {
            if (!(e.getCause() instanceof MemoryLimitException)) throw e;
            return listSevenZ(file, prefix, DecoderMemory.MAX);
        }
    }
    private static List<ArchiveOps.Item> listSevenZ(File file, String prefix, long requestedMemory) throws IOException {
        String parent = selection(prefix);
        Map<String, ArchiveOps.Item> items = new LinkedHashMap<>();
        try (var reader = openSevenZ(file, true, requestedMemory)) {
            SevenZFile archive = reader.value;
            for (SevenZArchiveEntry entry : archive.getEntries()) {
                String path = sevenPath(entry);
                if (path.isEmpty() || !path.startsWith(parent) || path.equals(parent)) continue;
                String suffix = path.substring(parent.length());
                int slash = suffix.indexOf('/');
                boolean directory = slash >= 0 || entry.isDirectory();
                String name = slash >= 0 ? suffix.substring(0, slash) : suffix;
                String child = parent + name + (directory ? "/" : "");
                items.putIfAbsent(child, new ArchiveOps.Item(child, name, directory,
                        directory ? 0 : entry.getSize(), entry.getHasLastModifiedDate() ? entry.getLastModifiedTime().toMillis() : 0));
            }
        }
        List<ArchiveOps.Item> result = new ArrayList<>(items.values());
        result.sort((a, b) -> a.directory() != b.directory() ? (a.directory() ? -1 : 1)
                : a.name().compareToIgnoreCase(b.name()));
        return result;
    }

    private static InputStream openSevenZEntry(File file, String entry) throws IOException {
        String requested = selection(entry);
        try { return openSevenZEntry(file, requested, 16 * DecoderMemory.MIB); }
        catch (IOException e) {
            if (!(e.getCause() instanceof MemoryLimitException limit)) throw e;
            long memory = Math.min(DecoderMemory.MAX, Math.max(32 * DecoderMemory.MIB, limit.getMemoryNeededInKb() * 1024L));
            try { return openSevenZEntry(file, requested, memory); }
            catch (IOException retry) {
                if (memory == DecoderMemory.MAX || !(retry.getCause() instanceof MemoryLimitException larger)
                        || larger.getMemoryNeededInKb() * 1024L <= memory) throw retry;
                return openSevenZEntry(file, requested, DecoderMemory.MAX);
            }
        }
    }
    private static InputStream openSevenZEntry(File file, String requested, long requestedMemory) throws IOException {
        var reader = openSevenZ(file, true, requestedMemory);
        SevenZFile archive = reader.value;
        try {
            for (SevenZArchiveEntry item : archive.getEntries()) {
                if (!sevenPath(item).equals(requested)) continue;
                if (item.isDirectory()) throw new IOException("请选择 7Z 内的文件");
                InputStream input = archive.getInputStream(item);
                if (encryptedSevenZEntry(item) && !ArchiveOps.hasPassword(file)) throw new ArchiveOps.PasswordRequired(file);
                return new FilterInputStream(input) {
                    @Override public int read() throws IOException {
                        Tasks.Progress.check();
                        try { return super.read(); }
                        catch (OutOfMemoryError error) { throw sevenZOutOfMemory(error); }
                    }
                    @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                        Tasks.Progress.check();
                        try { return in.read(bytes, offset, length); }
                        catch (OutOfMemoryError error) { throw sevenZOutOfMemory(error); }
                    }
                    @Override public void close() throws IOException {
                        try { super.close(); } finally { reader.close(); }
                    }
                };
            }
            throw new IOException("7Z 条目不存在：" + requested);
        } catch (IOException | RuntimeException | OutOfMemoryError error) {
            try { reader.close(); } catch (IOException cleanup) { error.addSuppressed(cleanup); }
            if (error instanceof IOException io) throw sevenZReadFailure(file, io);
            if (error instanceof OutOfMemoryError memory) throw sevenZOutOfMemory(memory);
            throw error;
        }
    }

    private static void extractSevenZ(File file, ArchiveSelection selection, File output, boolean privateOutput) throws IOException {
        ExtractionSpace space = new ExtractionSpace(output);
        List<Path> created = new ArrayList<>();
        long total = 0;
        try {
            directories(output.toPath(), created);
            try (var reader = openSevenZ(file, true, DecoderMemory.MAX)) {
                SevenZFile archive = reader.value;
                long expected = 0;
                for (SevenZArchiveEntry header : archive.getEntries()) {
                    Tasks.Progress.check();
                    if (!header.isDirectory() && selection.relative(sevenPath(header)) != null) expected = ArchiveOps.addSize(expected, header.getSize());
                }
                space.checkTotal(expected);
                Tasks.Progress.budget("解压文件", expected);
                SevenZArchiveEntry item;
                while ((item = archive.getNextEntry()) != null) {
                    Tasks.Progress.check();
                    String path = sevenPath(item);
                    if (path.isEmpty()) continue;
                    Tasks.Progress.step(path);
                    String relative = selection.relative(path);
                    if (relative == null) continue;
                    Path target = ArchiveOps.safeTarget(output, relative).toPath();
                    if (item.isDirectory()) { directories(target, created); continue; }
                    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS))
                        throw new IOException("解压目标已存在：" + relative);
                    long remaining = space.member(item.getSize(), total);
                    directories(target.getParent(), created);
                    Path temporary = Files.createTempFile(target.getParent(), ".7z-entry-", ".tmp");
                    try {
                        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(temporary))) {
                            long copied = copySevenZ(archive, out, remaining);
                            if (copied != item.getSize()) throw new EOFException("7Z 条目内容不完整：" + path);
                            total += copied;
                        }
                        Tasks.Progress.check();
                        if (item.getHasLastModifiedDate()) FileTimes.extracted(temporary.toFile(), item.getLastModifiedTime().toMillis());
                        Files.move(temporary, target);
                        created.add(target);
                    } finally { Files.deleteIfExists(temporary); }
                }
            }
            selection.checkComplete();
        } catch (IOException | RuntimeException | OutOfMemoryError error) {
            if (privateOutput) rollback(created, error);
            if (error instanceof IOException io) throw sevenZReadFailure(file, io);
            if (error instanceof OutOfMemoryError memory) throw sevenZOutOfMemory(memory);
            throw error;
        }
    }

    static void rebuildSevenZWithout(File source, File destination, Set<String> removals) throws IOException {
        // The writer cannot preserve encrypted headers. Open without a password so write-back
        // stops on *any* encrypted stream, including one after an unencrypted first entry.
        try (var reader = openSevenZ(source, false, DecoderMemory.MAX);
             SevenZOutputFile output = new SevenZOutputFile(destination)) {
            SevenZFile input = reader.value;
            var options = new org.tukaani.xz.LZMA2Options(1);
            output.setContentMethods(List.of(new SevenZMethodConfiguration(SevenZMethod.LZMA2, options)));
            Set<String> seen = new HashSet<>();
            Set<String> matched = new HashSet<>();
            byte[] buffer = new byte[128 * 1024];
            for (SevenZArchiveEntry entry; (entry = input.getNextEntry()) != null; ) {
                Tasks.Progress.check();
                String path = sevenPath(entry);
                if (!seen.add(path)) throw new IOException("7Z 内有同名条目，无法确定移动来源：" + path);
                boolean remove = false;
                for (String selected : removals) {
                    if (ArchiveOps.matchesSelection(path, selected)) {
                        matched.add(selected);
                        remove = true;
                    }
                }
                Tasks.Progress.step(path);
                if (!remove) output.putArchiveEntry(sevenZMetadata(entry));
                long bytes = 0;
                while (bytes < entry.getSize()) {
                    Tasks.Progress.check();
                    int read = input.read(buffer, 0, (int) Math.min(buffer.length, entry.getSize() - bytes));
                    if (read < 0) throw new EOFException("7Z 条目内容不完整：" + path);
                    if (!remove) output.write(buffer, 0, read);
                    bytes += read;
                    Tasks.Progress.bytes(read);
                }
                if (!remove) output.closeArchiveEntry();
            }
            if (!matched.containsAll(removals)) throw new IOException("待移除的 7Z 条目已变化");
        } catch (ArchiveOps.PasswordRequired | PasswordRequiredException error) {
            throw new IOException("加密 7Z 支持复制条目。移动需要写回原包，当前无法保留原包的加密设置。", error);
        } catch (IOException error) {
            throw sevenZReadFailure(source, error);
        } catch (OutOfMemoryError error) {
            throw sevenZOutOfMemory(error);
        }
    }

    private static SevenZArchiveEntry sevenZMetadata(SevenZArchiveEntry entry) {
        SevenZArchiveEntry retained = new SevenZArchiveEntry();
        retained.setName(entry.getName());
        retained.setDirectory(entry.isDirectory());
        if (entry.getHasCreationDate()) retained.setCreationTime(entry.getCreationTime());
        if (entry.getHasAccessDate()) retained.setAccessTime(entry.getAccessTime());
        if (entry.getHasLastModifiedDate()) retained.setLastModifiedTime(entry.getLastModifiedTime());
        if (entry.getHasWindowsAttributes()) {
            retained.setHasWindowsAttributes(true);
            retained.setWindowsAttributes(entry.getWindowsAttributes());
        }
        return retained;
    }

    private static void packSevenZ(FileStore store, List<FileStore.Node> nodes, File output, int level, char[] password) throws IOException {
        Path temporary = Files.createTempFile(output.getAbsoluteFile().getParentFile().toPath(), ".7z-pack-", ".tmp");
        try {
            try (SevenZOutputFile archive = new SevenZOutputFile(temporary.toFile(), password.length == 0 ? null : password)) {
                if(level==0)archive.setContentCompression(org.apache.commons.compress.archivers.sevenz.SevenZMethod.COPY);
                else archive.setContentMethods(List.of(new org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration(org.apache.commons.compress.archivers.sevenz.SevenZMethod.LZMA2,lzmaOptions(level))));
                Set<String> seen = new HashSet<>(), written = new HashSet<>();
                for (FileStore.Node node : nodes) packSevenZNode(store, node, node.name, archive, seen, written, 0);
            }
            Tasks.Progress.check();
            FileStore.replace(temporary.toFile(), output);
        } finally { Files.deleteIfExists(temporary); }
    }

    private static void packSevenZNode(FileStore store, FileStore.Node node, String path,
            SevenZOutputFile output, Set<String> seen, Set<String> written, int depth) throws IOException {
        Tasks.Progress.step(path);
        ArchiveOps.validateEntry(path);
        if (node.file != null && Files.isSymbolicLink(node.file.toPath()))
            throw new IOException("7Z 压缩不跟随符号链接：" + path);
        String key = node.file != null ? node.file.getCanonicalPath() : node.key();
        if (depth > 256 || !seen.add(key)) throw new IOException("目录包含循环引用或嵌套过深");
        if (!written.add(path)) throw new IOException("归档存在同名条目：" + path);
        File payload = null;
        try {
            SevenZArchiveEntry entry = new SevenZArchiveEntry();
            entry.setName(path + (node.directory ? "/" : ""));
            entry.setDirectory(node.directory);
            if (node.modified > 0) entry.setLastModifiedDate(new Date(node.modified));
            if (!node.directory) {
                if (node.file == null || node.root || node.size <= 0) payload = store.materialize(node);
                long length = payload != null ? payload.length() : node.file != null ? node.file.length() : node.size;
                entry.setSize(length); entry.setHasStream(true);
            }
            output.putArchiveEntry(entry);
            if (!node.directory) try (InputStream input = payload == null ? store.read(node)
                    : new BufferedInputStream(new FileInputStream(payload))) {
                byte[] buffer = new byte[131072]; int count;
                while (true) {
                    Tasks.Progress.check(); count = input.read(buffer); if (count < 0) break;
                    if (count > 0) { Tasks.Progress.check(); output.write(buffer, 0, count); Tasks.Progress.bytes(count); }
                }
            }
            output.closeArchiveEntry();
            if (node.directory) for (FileStore.Node child : store.list(node))
                packSevenZNode(store, child, path + "/" + child.name, output, seen, written, depth + 1);
        } finally {
            seen.remove(key);
            if (payload != null) store.release(node, payload);
        }
    }

    private static String sevenPath(SevenZArchiveEntry entry) throws IOException {
        if (entry.isAntiItem()) throw new IOException("7Z 反条目不受支持：" + entry.getName());
        String name = entry.getName();
        while (name.startsWith("./")) name = name.substring(2);
        if (name.isEmpty() || entry.isDirectory() && name.equals(".")) return "";
        ArchiveOps.validateEntry(name);
        for (String piece : name.split("/")) if (piece.isEmpty()) throw new IOException("7Z 路径包含空目录名");
        if (name.matches("^[A-Za-z]:.*")) throw new IOException("7Z 条目路径无效：" + name);
        return entry.isDirectory() && !name.endsWith("/") ? name + "/" : name;
    }

    private static long copySevenZ(SevenZFile input, OutputStream output, long remaining) throws IOException {
        byte[] buffer = new byte[128 * 1024];
        long count = 0;
        int read;
        while (true) {
            Tasks.Progress.check(); read = input.read(buffer, 0, buffer.length); if (read < 0) break;
            if (read == 0) continue;
            if (read > remaining - count) throw new IOException("解压输出超过目标磁盘可用空间或文件系统单文件限制");
            Tasks.Progress.check();
            output.write(buffer, 0, read);
            Tasks.Progress.bytes(read);
            count += read;
        }
        return count;
    }

    private static TarArchiveInputStream open(File file) throws IOException {
        return new TarArchiveInputStream(compressedInput(file),"UTF-8");
    }
    private static InputStream compressedInput(File file)throws IOException {
        BufferedInputStream input = new BufferedInputStream(new FilterInputStream(new FileInputStream(file)) {
            @Override public int read() throws IOException { Tasks.Progress.check(); return super.read(); }
            @Override public int read(byte[] b, int off, int len) throws IOException { Tasks.Progress.check(); return in.read(b, off, len); }
            @Override public long skip(long n) throws IOException { Tasks.Progress.check(); return in.skip(n); }
        });
        try {
            input.mark(6);
            byte[] signature = new byte[6]; int length = input.read(signature);
            input.reset();
            InputStream content = length >= 2 && signature[0] == 0x1f && (signature[1] & 255) == 0x8b ? new GzipCompressorInputStream(input, true)
                    : BZip2CompressorInputStream.matches(signature,length) ? new BZip2CompressorInputStream(input, true)
                    : XZCompressorInputStream.matches(signature,length) ? openXz(input)
                    : FramedLZ4CompressorInputStream.matches(signature,length) ? new FramedLZ4CompressorInputStream(input, true)
                    : length>=4 && (signature[0]&255)==0x28 && (signature[1]&255)==0xb5 && (signature[2]&255)==0x2f && (signature[3]&255)==0xfd ? new com.github.luben.zstd.ZstdInputStream(input) : input;
            if (content == input && single(file)) throw new IOException("压缩流格式无效");
            return content;
        } catch (IOException | RuntimeException error) {
            try { input.close(); } catch (IOException cleanup) { error.addSuppressed(cleanup); }
            throw error;
        }
    }
    private static InputStream openXz(InputStream input) throws IOException {
        DecoderMemory.XzArrays arrays = new DecoderMemory.XzArrays();
        try {
            InputStream decoder = new org.tukaani.xz.XZInputStream(input, (int) (DecoderMemory.MAX / 1024), arrays);
            return new InputStream() {
                private final byte[] single = new byte[1];
                @Override public int read() throws IOException {
                    return read(single, 0, 1) < 0 ? -1 : single[0] & 255;
                }
                @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                    try { return decoder.read(bytes, offset, length); }
                    catch (DecoderMemory.XzLimit error) { throw new IOException(error.getMessage(), error); }
                    catch (org.tukaani.xz.MemoryLimitException error) {
                        throw new IOException("XZ 字典超过应用解码上限，需要 " + FileStore.size(error.getMemoryNeeded() * 1024L), error);
                    } catch (OutOfMemoryError error) { throw new IOException("当前可用内存不足，无法解码 XZ", error); }
                }
                @Override public void close() throws IOException {
                    try { decoder.close(); } finally { arrays.close(); }
                }
            };
        } catch (IOException | RuntimeException | OutOfMemoryError failure) {
            arrays.close();
            if (failure instanceof DecoderMemory.XzLimit || failure instanceof OutOfMemoryError)
                throw new IOException("当前可用内存不足，无法解码 XZ", failure);
            throw failure;
        }
    }

    private static org.tukaani.xz.LZMA2Options lzmaOptions(int level)throws IOException {
        org.tukaani.xz.LZMA2Options options=new org.tukaani.xz.LZMA2Options(level);
        options.setDictSize(Math.min(options.getDictSize(),8*1024*1024));return options;
    }
    private static OutputStream compressedOutput(OutputStream out,String format,int level)throws IOException {
        return switch(format){case "gz"->{var parameters=new org.apache.commons.compress.compressors.gzip.GzipParameters();parameters.setCompressionLevel(level);yield new GzipCompressorOutputStream(out,parameters);}
            case "bz2"->new BZip2CompressorOutputStream(out,Math.max(1,level));case "xz"->new org.tukaani.xz.XZOutputStream(out,lzmaOptions(level));
            case "lz4"->new FramedLZ4CompressorOutputStream(out);case "zst"->new com.github.luben.zstd.ZstdOutputStream(out,Math.max(1,level));default->out;};
    }
    private static void packStream(FileStore store,List<FileStore.Node> nodes,File output,String format,int level)throws IOException {
        if(nodes.size()!=1||nodes.get(0).directory)throw new IOException("独立压缩流仅支持一个文件；文件夹或多个文件请使用 TAR."+format.toUpperCase(Locale.ROOT));
        FileStore.Node node=nodes.get(0);if(node.file!=null&&Files.isSymbolicLink(node.file.toPath()))throw new IOException("压缩不跟随符号链接");
        Path temporary=Files.createTempFile(output.getAbsoluteFile().getParentFile().toPath(),".stream-",".tmp");
        try {try(InputStream in=store.read(node);OutputStream file=Files.newOutputStream(temporary);OutputStream out=compressedOutput(file,format,level)){FileStore.pump(in,out);}
            Tasks.Progress.check();FileStore.replace(temporary.toFile(),output);
        }finally{Files.deleteIfExists(temporary);}
    }
    private static void extractStream(File file, String name, File output, boolean privateOutput) throws IOException {
        ExtractionSpace space = new ExtractionSpace(output);
        List<Path> created = new ArrayList<>();
        try {
            directories(output.toPath(), created);
            Path target = ArchiveOps.safeTarget(output, name).toPath();
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw new IOException("解压目标已存在：" + name);
            Path temporary = Files.createTempFile(output.toPath(), ".stream-entry-", ".tmp");
            try {
                try (InputStream in = compressedInput(file); OutputStream out = Files.newOutputStream(temporary)) {
                    copy(in, out, space.member(-1, 0));
                }
                Tasks.Progress.check();
                Files.move(temporary, target);
            } finally { Files.deleteIfExists(temporary); }
        } catch (IOException | RuntimeException error) {
            if (privateOutput) rollback(created, error);
            throw error;
        }
    }

    private static void rollback(List<Path> created, Throwable error) {
        for (int i = created.size() - 1; i >= 0; i--) {
            try { Files.deleteIfExists(created.get(i)); }
            catch (IOException cleanup) { error.addSuppressed(cleanup); }
        }
    }

    private static String path(TarArchiveEntry entry, TarArchiveInputStream input) throws IOException {
        if (entry.isSymbolicLink() || entry.isLink()) throw new IOException("TAR 链接条目不支持读取或解压");
        if ((!entry.isFile() && !entry.isDirectory()) || !input.canReadEntryData(entry))
            throw new IOException("不支持的 TAR 条目类型：" + entry.getName());
        String name = entry.getName();
        while (name.startsWith("./")) name = name.substring(2);
        if (entry.isDirectory() && (name.isEmpty() || name.equals("."))) return "";
        ArchiveOps.validateEntry(name);
        for (String piece : name.split("/")) if (piece.isEmpty()) throw new IOException("TAR 路径包含空目录名");
        if (name.matches("^[A-Za-z]:.*")) throw new IOException("TAR 条目路径无效：" + name);
        return entry.isDirectory() && !name.endsWith("/") ? name + "/" : name;
    }

    private static String selection(String value) throws IOException {
        if (!value.isEmpty()) {
            ArchiveOps.validateEntry(value);
            for (String piece : value.split("/")) if (piece.isEmpty()) throw new IOException("TAR 路径包含空目录名");
        }
        return value;
    }

    private static void directories(Path directory, List<Path> created) throws IOException {
        if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory))
                throw new IOException("解压目录不是普通文件夹：" + directory);
            return;
        }
        Path parent = directory.getParent();
        if (parent != null) directories(parent, created);
        Files.createDirectory(directory);
        created.add(directory);
    }

    private static long copy(InputStream input, OutputStream output, long remaining) throws IOException {
        byte[] buffer = new byte[128 * 1024];
        long count = 0;
        int read;
        while (true) {
            Tasks.Progress.check(); read = input.read(buffer); if (read < 0) break;
            if (read == 0) continue;
            if (read > remaining - count) throw new IOException("解压输出超过目标磁盘可用空间或文件系统单文件限制");
            Tasks.Progress.check();
            output.write(buffer, 0, read);
            Tasks.Progress.bytes(read);
            count += read;
        }
        return count;
    }

    private ArchiveFormats() { }
}
