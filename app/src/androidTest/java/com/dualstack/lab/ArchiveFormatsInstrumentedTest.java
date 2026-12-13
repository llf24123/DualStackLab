package com.dualstack.lab;

import android.content.Context;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.apache.commons.compress.MemoryLimitException;
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZFile;
import org.apache.commons.compress.archivers.sevenz.SevenZMethod;
import org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration;
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile;
import org.tukaani.xz.LZMA2Options;
import org.junit.*;
import org.junit.runner.RunWith;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.List;
import java.util.zip.CRC32;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class ArchiveFormatsInstrumentedTest {
    private File work;
    private FileStore store;

    @Before public void setup() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        work = Files.createTempDirectory(context.getCacheDir().toPath(), "tar-test-").toFile();
        store = new FileStore(context);
    }

    @After public void cleanup() throws Exception {
        if (work != null && work.exists()) store.delete(FileStore.local(work));
    }

    @Test public void tarAndGzipRoundTripLongUnicodeNamesAndEmptyDirectories() throws Exception {
        File source = new File(work, "source"); assertTrue(source.mkdir());
        String longName = "中文目录-".repeat(18);
        File nested = new File(source, longName); assertTrue(nested.mkdir());
        assertTrue(new File(source, "empty").mkdir());
        File text = new File(nested, "说明.txt");
        byte[] expected = "streaming TAR 中文内容".getBytes(StandardCharsets.UTF_8);
        Files.write(text.toPath(), expected);
        for (String format : List.of("tar", "tar.gz", "tar.bz2", "tar.xz", "tar.lz4")) {
            File archive = new File(work, "sample." + format);
            ArchiveFormats.pack(store, List.of(FileStore.local(source)), archive, format);
            assertTrue(ArchiveFormats.supported(archive));
            assertEquals("source", ArchiveFormats.list(archive, "").get(0).name());
            assertTrue(ArchiveFormats.list(archive, "source/").stream()
                    .anyMatch(item -> item.name().equals("empty") && item.directory()));
            String entry = "source/" + longName + "/说明.txt";
            try (InputStream input = ArchiveFormats.openEntry(archive, entry)) {
                assertArrayEquals(expected, FileStore.readBytes(input, 1024));
            }
            File output = new File(work, "extract-" + format);
            ArchiveFormats.extract(archive, "", output, false);
            assertArrayEquals(expected, Files.readAllBytes(new File(output, entry).toPath()));
            assertTrue(new File(output, "source/empty").isDirectory());
        }
    }

    @Test public void implicitDirectoriesAndSelectedPrefixKeepTheirNames() throws Exception {
        File archive = new File(work, "implicit.tar");
        try (TarArchiveOutputStream output = output(archive)) {
            add(output, "nested/sub/note.txt", "value");
            add(output, "nested-extra/keep.txt", "keep");
        }
        assertEquals("nested", ArchiveFormats.list(archive, "").get(0).name());
        assertEquals("sub", ArchiveFormats.list(archive, "nested/").get(0).name());
        File selected = new File(work, "selected");
        ArchiveFormats.extract(archive, "nested/", selected, true);
        assertTrue(new File(selected, "nested/sub/note.txt").isFile());
        assertFalse(new File(selected, "nested-extra").exists());
        File current = new File(work, "current");
        ArchiveFormats.extract(archive, "nested/", current, false);
        assertTrue(new File(current, "sub/note.txt").isFile());
        File one = new File(work, "one");
        ArchiveFormats.extract(archive, "nested/sub/note.txt", one, true);
        assertEquals("value", new String(Files.readAllBytes(new File(one, "note.txt").toPath()), StandardCharsets.UTF_8));
    }

    @Test public void conflictingTargetRemainsUnchangedAndEarlierNewFilesAreRolledBack() throws Exception {
        File archive = new File(work, "conflict.tar");
        try (TarArchiveOutputStream output = output(archive)) {
            add(output, "new.txt", "new");
            add(output, "keep.txt", "replace");
        }
        File destination = new File(work, "destination"); assertTrue(destination.mkdir());
        File keep = new File(destination, "keep.txt"); Files.write(keep.toPath(), "original".getBytes(StandardCharsets.UTF_8));
        try { ArchiveFormats.extract(archive, "", destination, false); fail("Existing file overwritten"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("已存在")); }
        assertEquals("original", new String(Files.readAllBytes(keep.toPath()), StandardCharsets.UTF_8));
        assertArrayEquals(new String[]{"keep.txt"}, destination.list());
    }

    @Test public void visibleDestinationRetainsCompletedFilesAfterAnExtractionFailure() throws Exception {
        File archive = new File(work, "visible.tar");
        try (TarArchiveOutputStream output = output(archive)) {
            add(output, "new.txt", "new");
            add(output, "keep.txt", "replace");
        }
        File destination = new File(work, "visible");
        assertTrue(destination.mkdir());
        File keep = new File(destination, "keep.txt");
        Files.write(keep.toPath(), "original".getBytes(StandardCharsets.UTF_8));
        assertThrows(IOException.class, () -> ArchiveOps.extractVisible(archive, List.of(""), destination, false));
        assertEquals("new", new String(Files.readAllBytes(new File(destination, "new.txt").toPath()), StandardCharsets.UTF_8));
        assertEquals("original", new String(Files.readAllBytes(keep.toPath()), StandardCharsets.UTF_8));
        assertEquals(2, destination.list().length);
    }

    @Test public void traversalAndLinksFailWithoutLeavingExtractedFiles() throws Exception {
        for (String kind : List.of("traversal", "symlink", "hardlink")) {
            File archive = new File(work, kind + ".tar");
            try (TarArchiveOutputStream output = output(archive)) {
                add(output, "first.txt", "first");
                if (kind.equals("traversal")) add(output, "../escape.txt", "escape");
                else {
                    TarArchiveEntry link = new TarArchiveEntry("link", kind.equals("symlink")
                            ? TarConstants.LF_SYMLINK : TarConstants.LF_LINK);
                    link.setLinkName("../outside"); output.putArchiveEntry(link); output.closeArchiveEntry();
                }
            }
            try { ArchiveFormats.list(archive, ""); fail("Hostile TAR listed"); }
            catch (IOException expected) { }
            File destination = new File(work, "extract-" + kind);
            try { ArchiveFormats.extract(archive, "", destination, false); fail("Hostile TAR extracted"); }
            catch (IOException expected) { }
            assertFalse(destination.exists());
            assertFalse(new File(work, "escape.txt").exists());
        }
    }

    @Test public void failedPackLeavesExistingOutputUntouched() throws Exception {
        File first = new File(work, "first"), second = new File(work, "second");
        assertTrue(first.mkdir()); assertTrue(second.mkdir());
        File a = new File(first, "same.txt"), b = new File(second, "same.txt");
        Files.write(a.toPath(), "a".getBytes(StandardCharsets.UTF_8));
        Files.write(b.toPath(), "b".getBytes(StandardCharsets.UTF_8));
        File archive = new File(work, "preserve.tar");
        Files.write(archive.toPath(), "preserve".getBytes(StandardCharsets.UTF_8));
        try { ArchiveFormats.pack(store, List.of(FileStore.local(a), FileStore.local(b)), archive, "tar"); fail("Duplicate accepted"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("同名")); }
        assertEquals("preserve", new String(Files.readAllBytes(archive.toPath()), StandardCharsets.UTF_8));
    }

    @Test public void sevenZRoundTripReadsExtractsAndRejectsTraversal() throws Exception {
        File source = new File(work, "seven"); assertTrue(source.mkdir());
        File nested = new File(source, "目录"); assertTrue(nested.mkdir());
        byte[] expected = "7z 中文内容".getBytes(StandardCharsets.UTF_8);
        Files.write(new File(nested, "note.txt").toPath(), expected);
        File archive = new File(work, "sample.7z");
        ArchiveFormats.pack(store, List.of(FileStore.local(source)), archive, "7z");
        assertTrue(ArchiveFormats.supported(archive));
        assertEquals("seven", ArchiveFormats.list(archive, "").get(0).name());
        try (InputStream input = ArchiveFormats.openEntry(archive, "seven/目录/note.txt")) {
            assertArrayEquals(expected, FileStore.readBytes(input, 1024));
        }
        File output = new File(work, "seven-extract");
        ArchiveFormats.extract(archive, "", output, false);
        assertArrayEquals(expected, Files.readAllBytes(new File(output, "seven/目录/note.txt").toPath()));
    }

    @Test public void archiveByteCountsMatchPayloadAndSevenZCannotPackIntoItself() throws Exception {
        byte[] bytes = new byte[300_123]; new java.util.Random(41).nextBytes(bytes);
        File source = new File(work, "payload.bin"); Files.write(source.toPath(), bytes);
        for (String format : List.of("tar", "tar.bz2", "7z")) {
            File archive = new File(work, "count." + format);
            Tasks.Progress packing = new Tasks.Progress();
            packing.run(() -> { ArchiveFormats.pack(store, List.of(FileStore.local(source)), archive, format); return null; });
            assertEquals(format + " pack bytes", bytes.length, packing.transferred.get());
            Tasks.Progress extracting = new Tasks.Progress(); File target = new File(work, "count-" + format);
            extracting.run(() -> { ArchiveFormats.extract(archive, "", target, false); return null; });
            assertEquals(format + " extract bytes", bytes.length, extracting.transferred.get());
            assertArrayEquals(bytes, Files.readAllBytes(new File(target, "payload.bin").toPath()));
        }
        File nested = new File(work, "inside.7z");
        try { ArchiveFormats.pack(store, List.of(FileStore.local(work)), nested, "7z"); fail("Self-inclusion accepted"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("内部")); }
        assertFalse(nested.exists());
    }

    @Test public void sevenZWith256MiBDictionaryCopiesAndMovesToAnotherDirectory() throws Exception {
        copyAndMoveSevenZ(32);
    }

    @Test public void sevenZWith384MiBDictionaryCopiesAndMovesToAnotherDirectory() throws Exception {
        copyAndMoveSevenZ(33);
    }

    private void copyAndMoveSevenZ(int dictionaryProperty) throws Exception {
        File archive = new File(work, "large-dictionary.7z");
        byte[] payload = new byte[8 * 1024 * 1024];
        byte[] pattern = new byte[8192];
        new java.util.Random(79).nextBytes(pattern);
        for (int offset = 0; offset < payload.length; offset += pattern.length)
            System.arraycopy(pattern, 0, payload, offset, pattern.length);
        byte[] kept = {12, 34, 56};
        try (SevenZOutputFile out = new SevenZOutputFile(archive)) {
            var options = new LZMA2Options(1);
            options.setDictSize(64 * 1024);
            out.setContentMethods(List.of(new SevenZMethodConfiguration(SevenZMethod.LZMA2, options)));
            addSevenZFile(out, "folder/large.bin", payload);
            addSevenZFile(out, "folder/keep.bin", kept);
        }
        setFirstLzma2DictionaryProperty(archive, dictionaryProperty);
        // The payload needs an 8 MiB window even if the archive advertises a much larger one.
        try (SevenZFile limited = SevenZFile.builder().setFile(archive).setMaxMemoryLimitKiB(4096).get()) {
            var limit = assertThrows(MemoryLimitException.class, limited::getNextEntry);
            assertTrue(limit.getMemoryNeededInKb() >= 8192);
            assertTrue(limit.getMemoryNeededInKb() < 16 * 1024);
        }
        try (SevenZFile bounded = SevenZFile.builder().setFile(archive).setMaxMemoryLimitKiB(16 * 1024).get()) {
            assertEquals(payload.length, bounded.getNextEntry().getSize());
        }

        var source = FileStore.local(archive);
        var entry = FileStore.archiveNode(source, "folder/large.bin", false, payload.length, 0);
        File copied = new File(work, "copied");
        File moved = new File(work, "moved");
        assertTrue(copied.mkdir());
        assertTrue(moved.mkdir());
        store.copyAll(List.of(entry), FileStore.local(copied), false);
        assertArrayEquals(payload, Files.readAllBytes(new File(copied, entry.name).toPath()));
        var entries = ArchiveFormats.list(archive, "folder/");
        assertEquals(2, entries.size());
        assertTrue(entries.stream().allMatch(item -> item.modified() == 0));
        store.copyAll(List.of(entry), FileStore.local(moved), true);
        assertArrayEquals(payload, Files.readAllBytes(new File(moved, entry.name).toPath()));
        assertEquals(List.of("keep.bin"), ArchiveFormats.list(archive, "folder/").stream().map(ArchiveOps.Item::name).toList());
        try (InputStream input = ArchiveFormats.openEntry(archive, "folder/keep.bin")) {
            assertArrayEquals(kept, input.readAllBytes());
        }
    }

    @Test public void encryptedSevenZWriteBackKeepsOriginalArchive() throws Exception {
        File source = new File(work, "private.txt");
        Files.write(source.toPath(), new byte[]{7, 9});
        File archive = new File(work, "private.7z");
        char[] password = "fixture".toCharArray();
        ArchiveFormats.pack(store, List.of(FileStore.local(source)), archive, "7z", 1, password);
        byte[] original = Files.readAllBytes(archive.toPath());
        ArchiveOps.setPassword(archive, password);
        try {
            var error = assertThrows(IOException.class, () -> ArchiveOps.removeAll(archive, java.util.Set.of("private.txt")));
            assertTrue(error.getMessage().contains("加密设置"));
            assertArrayEquals(original, Files.readAllBytes(archive.toPath()));
        } finally { ArchiveOps.clearPassword(archive); }
    }

    private static void addSevenZFile(SevenZOutputFile out, String name, byte[] bytes) throws IOException {
        SevenZArchiveEntry entry = new SevenZArchiveEntry();
        entry.setName(name);
        out.putArchiveEntry(entry);
        out.write(bytes);
        out.closeArchiveEntry();
    }

    /** Use a small encoder dictionary and increase the first folder's advertised decoder
     * dictionary. All encoded distances still fit. Update the two 7z header CRCs. */
    private static void setFirstLzma2DictionaryProperty(File file, int property) throws IOException {
        byte[] archive = Files.readAllBytes(file.toPath());
        ByteBuffer fields = ByteBuffer.wrap(archive).order(ByteOrder.LITTLE_ENDIAN);
        int header = 32 + Math.toIntExact(fields.getLong(12));
        int length = Math.toIntExact(fields.getLong(20));
        int position = header;
        while (position + 3 < header + length
                && !(archive[position] == 0x21 && archive[position + 1] == 0x21
                && archive[position + 2] == 1 && archive[position + 3] == 8)) position++;
        assertTrue("LZMA2 folder missing", position + 3 < header + length);
        archive[position + 3] = (byte) property;
        CRC32 crc = new CRC32();
        crc.update(archive, header, length);
        fields.putInt(28, (int) crc.getValue());
        crc.reset();
        crc.update(archive, 12, 20);
        fields.putInt(8, (int) crc.getValue());
        Files.write(file.toPath(), archive);
    }

    @Test public void cancellingLargeBzipEntryRollsBackPartialOutput() throws Exception {
        File source = new File(work, "large.bin");
        try (RandomAccessFile file = new RandomAccessFile(source, "rw")) { file.setLength(32L * 1024 * 1024); }
        File archive = new File(work, "large.tar.bz2");
        ArchiveFormats.pack(store, List.of(FileStore.local(source)), archive, "tar.bz2");
        File destination = new File(work, "cancelled"); Tasks.Progress progress = new Tasks.Progress();
        java.util.concurrent.atomic.AtomicReference<Throwable> result = new java.util.concurrent.atomic.AtomicReference<>();
        Thread worker = new Thread(() -> { try { progress.run(() -> { ArchiveFormats.extract(archive, "", destination, false); return null; }); }
            catch (Throwable error) { result.set(error); } }); worker.start();
        long deadline = android.os.SystemClock.uptimeMillis() + 10000;
        while (worker.isAlive() && progress.transferred.get() == 0 && android.os.SystemClock.uptimeMillis() < deadline) Thread.sleep(1);
        assertTrue("No payload processed", progress.transferred.get() > 0);
        progress.cancelled.set(true); worker.join(5000);
        assertFalse("Cancellation did not finish", worker.isAlive());
        assertTrue(String.valueOf(result.get()), result.get() instanceof Tasks.CancelledException);
        assertFalse("Partial output retained", destination.exists());
        assertEquals(32L * 1024 * 1024, source.length());
    }

    private static TarArchiveOutputStream output(File file) throws IOException {
        TarArchiveOutputStream output = new TarArchiveOutputStream(new FileOutputStream(file), "UTF-8");
        output.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
        output.setAddPaxHeadersForNonAsciiNames(true);
        return output;
    }

    private static void add(TarArchiveOutputStream output, String name, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        TarArchiveEntry entry = new TarArchiveEntry(name); entry.setSize(bytes.length);
        output.putArchiveEntry(entry); output.write(bytes); output.closeArchiveEntry();
    }
}
