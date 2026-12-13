package com.dualstack.lab;

import com.github.junrar.Archive;
import com.github.junrar.ArchiveOptions;
import com.github.junrar.exception.CrcErrorException;
import com.github.junrar.exception.WrongPasswordException;
import com.github.junrar.rarfile.FileHeader;
import com.github.junrar.rarfile.rar5.Rar5Redirection;
import com.github.junrar.rarfile.rar5.Rar5RedirType;
import java.io.*;
import java.nio.file.Files;
import java.util.*;

final class RarArchiveOps {

    private RarArchiveOps() {}

    static boolean isMultiVolume(File file) throws IOException {
        try (Archive archive = open(file)) {
            var header = archive.getMainHeader();
            return header == null || header.isMultiVolume();
        } catch (Exception error) {
            throw io("无法确认 RAR 卷信息", error);
        }
    }

    static List<ArchiveOps.Item> list(File file, String prefix) throws IOException {
        Map<String, Map<String, ArchiveOps.Item>> folders = new HashMap<>();
        try (Archive archive = open(file)) {
            for (FileHeader header : archive.getFileHeaders()) {
                String raw = normalize(header.getFileName());
                boolean directory = header.isDirectory() || raw.endsWith("/");
                String name = directory && raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
                ArchiveOps.validateEntry(name);
                String[] pieces = name.split("/");
                String parent = "";
                for (int i = 0; i < pieces.length; i++) {
                    if (pieces[i].isEmpty()) throw new IOException("RAR 路径包含空目录名");
                    boolean folder = i < pieces.length - 1 || directory;
                    String child = parent + pieces[i] + (folder ? "/" : "");
                    Map<String, ArchiveOps.Item> children = folders.computeIfAbsent(parent, ignored -> new LinkedHashMap<>());
                    if (!children.containsKey(child)) {
                        long size = folder ? 0 : Math.max(0, header.getFullUnpackSize());
                        long modified = header.getLastModifiedTime() == null ? 0 : header.getLastModifiedTime().toMillis();
                        children.put(child, new ArchiveOps.Item(child, pieces[i], folder, size, modified));
                    }
                    parent = child;
                }
            }
        } catch (Exception error) {
            throw io("无法读取 RAR 归档", error);
        }
        List<ArchiveOps.Item> result = new ArrayList<>(folders.getOrDefault(prefix, Collections.emptyMap()).values());
        sort(result);
        return result;
    }

    static long entrySize(File file, String entry) throws IOException {
        try (Archive archive = open(file)) {
            for (FileHeader header : archive.getFileHeaders()) {
                if (normalize(header.getFileName()).equals(entry)) return header.isDirectory() ? 0 : header.getFullUnpackSize();
            }
        } catch (Exception error) {
            throw io("无法读取 RAR 条目", error);
        }
        return -1;
    }

    static List<String> entryNames(File file) throws IOException {
        List<String> names = new ArrayList<>();
        try (Archive archive = open(file)) {
            for (FileHeader header : archive.getFileHeaders()) names.add(normalize(header.getFileName()));
        } catch (Exception error) {
            throw io("无法读取 RAR 目录", error);
        }
        return names;
    }
    static InputStream openEntry(File file, String entry) throws IOException {
        var reader = openDecoder(file);
        Archive archive = reader.value;
        try {
            FileHeader match = null;
            for (FileHeader header : archive.getFileHeaders()) {
                if (normalize(header.getFileName()).equals(entry)) { match = header; break; }
            }
            if (match == null || match.isDirectory()) throw new IOException("RAR 条目不存在");
            checkReadable(file, match);
            if (match.isEncrypted() || match.isSplitAfter()) {
                File temporary = File.createTempFile("rar-member-", ".tmp");
                try {
                    extractVerified(file, archive, match, temporary, new ExtractionSpace(temporary.getParentFile()).member(match.getFullUnpackSize(), 0));
                    reader.close();
                    return new FilterInputStream(new FileInputStream(temporary)) {
                        @Override public void close() throws IOException {
                            try { super.close(); } finally { Files.deleteIfExists(temporary.toPath()); }
                        }
                    };
                } catch (Exception | OutOfMemoryError error) {
                    Files.deleteIfExists(temporary.toPath());
                    throw error;
                }
            }
            InputStream content = archive.getInputStream(match);
            return new FilterInputStream(content) {
                @Override public int read(byte[] bytes, int start, int length) throws IOException {
                    Tasks.Progress.check();
                    return in.read(bytes, start, length);
                }
                @Override public void close() throws IOException {
                    try { super.close(); } finally { reader.close(); }
                }
            };
        } catch (Exception | OutOfMemoryError error) {
            try { reader.close(); } catch (IOException cleanup) { error.addSuppressed(cleanup); }
            if (error instanceof OutOfMemoryError memory) throw new IOException("当前可用内存不足，无法解码 RAR", memory);
            throw io("无法读取 RAR 条目", (Exception) error);
        }
    }


    static void extract(File file, String prefix, File output, boolean selected) throws IOException {
        extract(file, List.of(prefix), output, selected);
    }
    static void extract(File file, List<String> entries, File output, boolean selected) throws IOException {
        if (!output.isDirectory() && !output.mkdirs()) throw new IOException("无法创建输出目录");
        ArchiveSelection selection = new ArchiveSelection(entries, selected);
        ExtractionSpace space = new ExtractionSpace(output);
        long total = 0;
        try (var reader = openDecoder(file)) {
            Archive archive = reader.value;
            long expected = 0;
            for (FileHeader header : archive.getFileHeaders()) {
                Tasks.Progress.check();
                if (!header.isDirectory() && selection.relative(normalize(header.getFileName())) != null) expected = ArchiveOps.addSize(expected, header.getFullUnpackSize());
            }
            space.checkTotal(expected);
            Tasks.Progress.budget("解压文件", expected);
            for (FileHeader header : archive.getFileHeaders()) {
                String path = normalize(header.getFileName());
                Tasks.Progress.step(path);
                checkNoLink(header);
                boolean directory = header.isDirectory() || path.endsWith("/");
                String normalized = directory && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
                ArchiveOps.validateEntry(normalized);
                String relative = selection.relative(directory ? normalized + "/" : normalized);
                if (relative == null) continue;
                File target = ArchiveOps.safeTarget(output, relative);
                if (directory) {
                    if (!target.mkdirs() && !target.isDirectory()) throw new IOException("创建目录失败");
                    continue;
                }
                if (target.exists()) throw new IOException("解压目标已存在：" + relative);
                checkReadable(file, header);
                File parent = target.getParentFile();
                if (!parent.isDirectory() && !parent.mkdirs()) throw new IOException("创建目录失败");
                File tmp = File.createTempFile(".extract-", ".tmp", parent);
                try {
                    total += extractVerified(file, archive, header, tmp, space.member(header.getFullUnpackSize(), total));
                    Tasks.Progress.check();
                    Files.move(tmp.toPath(), target.toPath());
                } finally { Files.deleteIfExists(tmp.toPath()); }
            }
            selection.checkComplete();
        } catch (Exception error) {
            throw io("RAR 解压失败", error);
        } catch (OutOfMemoryError error) {
            throw new IOException("当前可用内存不足，无法解码 RAR", error);
        }
    }

    private static Archive open(File file) throws IOException {
        return open(file, DecoderMemory.MAX);
    }
    private static DecoderMemory.Reader<Archive> openDecoder(File file) throws IOException {
        var lease = DecoderMemory.acquire(DecoderMemory.MAX);
        try { return new DecoderMemory.Reader<>(open(file, lease.bytes), lease); }
        catch (OutOfMemoryError failure) {
            lease.close();
            throw new IOException("当前可用内存不足，无法解码 RAR", failure);
        } catch (IOException | RuntimeException failure) {
            lease.close();
            throw failure;
        }
    }
    private static Archive open(File file, long dictionaryLimit) throws IOException {
        char[] password = ArchiveOps.password(file);
        try {
            var options = ArchiveOptions.builder().maxDictionarySize(dictionaryLimit);
            if (password != null) options.password(password);
            return new Archive(file, options.build());
        } catch (WrongPasswordException wrongPassword) {
            ArchiveOps.clearPassword(file);
            throw new ArchiveOps.PasswordRequired(file);
        } catch (Exception error) {
            throw io("不是可读取的 RAR/RAR5 文件，或归档已损坏", error);
        } finally { if (password != null) Arrays.fill(password, '\0'); }
    }

    static boolean encrypted(File file) {
        try (Archive archive = open(file)) { return archive.isPasswordProtected(); }
        catch (ArchiveOps.PasswordRequired required) { return true; }
        catch (Exception error) { return false; }
    }

    private static void checkReadable(File file, FileHeader header) throws IOException {
        checkNoLink(header);
        if (header.isEncrypted() && !ArchiveOps.hasPassword(file)) throw new ArchiveOps.PasswordRequired(file);
        if (header.isSplitBefore()) throw new IOException("请从第一卷打开 RAR");
    }

    private static void checkNoLink(FileHeader header) throws IOException {
        Rar5Redirection link = header.getRedirection();
        if (link != null && link.getType() != null && link.getType() != Rar5RedirType.NONE)
            throw new IOException("为避免路径越界，RAR 链接条目不支持读取或解压");
    }

    private static String normalize(String name) throws IOException {
        if (name == null || name.isEmpty()) throw new IOException("RAR 条目名称为空");
        String normalized = name.replace('\\', '/');
        if (normalized.startsWith("/") || normalized.matches("^[A-Za-z]:.*") || normalized.contains(":"))
            throw new IOException("RAR 条目路径无效：" + name);
        return normalized;
    }

    private static long extractVerified(File file, Archive archive, FileHeader header, File output, long limit) throws Exception {
        if (header.getFullUnpackSize() > limit) throw new IOException("解压输出超过目标磁盘可用空间或文件系统单文件限制");
        long[] bytes = {0};
        try (OutputStream target = new BufferedOutputStream(new FileOutputStream(output))) {
            archive.extractFile(header, new OutputStream() {
                @Override public void write(int value) throws IOException { write(new byte[]{(byte) value}, 0, 1); }
                @Override public void write(byte[] data, int start, int count) throws IOException {
                    Tasks.Progress.check();
                    if (count > limit - bytes[0]) throw new IOException("解压输出超过目标磁盘可用空间或文件系统单文件限制");
                    target.write(data, start, count);
                    bytes[0] += count;
                    Tasks.Progress.bytes(count);
                }
            });
        } catch (WrongPasswordException wrongPassword) {
            ArchiveOps.clearPassword(file);
            throw new ArchiveOps.PasswordRequired(file);
        } catch (CrcErrorException checksumFailure) {
            String message = header.isEncrypted() && header.isSplitAfter()
                    ? "加密 RAR 跨卷条目校验失败，请检查密码及分卷是否完整"
                    : "RAR 条目校验失败，请检查归档和密码";
            throw new IOException(message, checksumFailure);
        }
        if (bytes[0] != header.getFullUnpackSize()) throw new IOException("RAR 条目不完整，请检查所有分卷与密码");
        return bytes[0];
    }

    private static void sort(List<ArchiveOps.Item> items) {
        items.sort((a, b) -> a.directory() != b.directory() ? (a.directory() ? -1 : 1)
                : a.name().compareToIgnoreCase(b.name()));
    }

    private static IOException io(String message, Exception error) {
        return error instanceof IOException value ? value : new IOException(message + ": " + error.getMessage(), error);
    }
}
