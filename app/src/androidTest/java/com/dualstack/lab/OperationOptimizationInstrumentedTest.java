package com.dualstack.lab;

import android.content.*;
import android.net.Uri;
import android.os.*;
import android.provider.DocumentsContract;
import android.widget.TextView;
import androidx.lifecycle.Lifecycle;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.UiDevice;
import androidx.test.uiautomator.Until;
import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;
import java.io.*;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
import java.util.zip.*;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

@RunWith(AndroidJUnit4.class)
public class OperationOptimizationInstrumentedTest {
    private Context context;
    private File work;
    private FileStore store;

    @Before public void setup() throws Exception {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        store = new FileStore(context);
        work = Files.createTempDirectory(context.getFilesDir().toPath(), "optimization-test-").toFile();
    }
    @After public void cleanup() throws Exception {
        ArchiveOps.testRewriteBoundary = null;
        store.delete(FileStore.local(work));
    }
    @Test public void crossFilesystemMovePreservesAllBytes() throws Exception {
        File external = context.getExternalFilesDir(null);
        assumeTrue("external and private app storage must be separate filesystems",
                android.system.Os.stat(external.getAbsolutePath()).st_dev
                        != android.system.Os.stat(context.getFilesDir().getAbsolutePath()).st_dev);
        File source = File.createTempFile("large-move-", ".bin", external);
        File target = new File(work, source.getName());
        byte[] block = new byte[128 * 1024];
        for (int i = 0; i < block.length; i++) block[i] = (byte) (i * 31);
        try {
            try (OutputStream output = new BufferedOutputStream(new FileOutputStream(source))) {
                for (int i = 0; i < 64; i++) output.write(block);
                output.write(97);
            }
            var progress = new Tasks.Progress();
            var executor = Executors.newSingleThreadExecutor();
            boolean[] reread = {false};
            List<FileStore.Node> moved;
            try {
                var task = executor.submit(() -> progress.run(() -> store.copyAll(List.of(FileStore.local(source)),
                        FileStore.directory(work, false), true)));
                while (!task.isDone()) {
                    if ("核对移动内容".equals(progress.phase) || "校验文件".equals(progress.phase)) reread[0] = true;
                    SystemClock.sleep(10);
                }
                moved = task.get();
            } finally { executor.shutdownNow(); }
            assertEquals(1, moved.size());
            assertFalse("cross-filesystem move must verify the streamed write without rereading the whole file", reread[0]);
            assertFalse("successful move removes its source", source.exists());
            assertTrue(target.isFile());
            assertEquals(8L * 1024 * 1024 + 1, target.length());
            try (InputStream input = new FileInputStream(target)) {
                for (int i = 0; i < 64; i++) assertArrayEquals(block, FileStore.readBytes(input, block.length));
                assertEquals(97, input.read());
                assertEquals(-1, input.read());
            }
        } finally {
            Files.deleteIfExists(source.toPath());
            Files.deleteIfExists(target.toPath());
        }
    }
    @Test public void videoFromAppDataToDownloadUsesOnePass() throws Exception {
        File folder = new File(context.getExternalFilesDir(null), "Telegram/Telegram Video");
        Files.createDirectories(folder.toPath());
        File source = File.createTempFile("dsl-video-", ".mp4", folder);
        File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        File output = new File(downloads, source.getName());
        long size = Long.parseLong(InstrumentationRegistry.getArguments().getString("videoBytes", "33554433"));
        try {
            try (RandomAccessFile f = new RandomAccessFile(source, "rw")) {
                f.setLength(size); f.write(91); f.seek(size - 1); f.write(127);
            }
            var progress = new Tasks.Progress();
            long start = SystemClock.elapsedRealtime();
            long[] lastCopy = {start};
            boolean[] scanned = {false};
            var executor = Executors.newSingleThreadExecutor();
            try {
                var task = executor.submit(() -> progress.run(() -> store.copyAll(List.of(FileStore.local(source)),
                        FileStore.local(downloads), true, FileStore.ConflictPolicy.KEEP_BOTH, Set.of())));
                while (!task.isDone()) {
                    if ("核对移动内容".equals(progress.phase) || "校验文件".equals(progress.phase)) scanned[0] = true;
                    if (progress.transferred.get() < size) lastCopy[0] = SystemClock.elapsedRealtime();
                    SystemClock.sleep(10);
                }
                assertEquals(output, task.get().get(0).file);
            } finally { executor.shutdownNow(); }
            long end = SystemClock.elapsedRealtime();
            android.util.Log.i("DownloadMovePerf", "bytes=" + progress.transferred.get() + " totalMs=" + (end-start)
                    + " afterCopyMs=" + (end-lastCopy[0]) + " reread=" + scanned[0]);
            assertFalse(scanned[0]);
            assertFalse(source.exists());
            try (RandomAccessFile result = new RandomAccessFile(output, "r")) {
                assertEquals(size, result.length()); assertEquals(91, result.read());
                result.seek(size - 1); assertEquals(127, result.read());
            }
        } finally {
            Files.deleteIfExists(source.toPath());
            Files.deleteIfExists(output.toPath());
        }
    }
    @Test public void publishedDownloadMoveRetryDeletesSourceWithoutSecondRead() throws Exception {
        File folder = new File(context.getExternalFilesDir(null), "Telegram/Telegram Video");
        Files.createDirectories(folder.toPath());
        File source = File.createTempFile("dsl-retry-video-", ".mp4", folder);
        File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        File output = new File(downloads, source.getName());
        long size = 16L * 1024 * 1024 + 7;
        try {
            try (RandomAccessFile file = new RandomAccessFile(source, "rw")) {
                file.setLength(size); file.write(41); file.seek(size - 1); file.write(93);
            }
            var progress = new Tasks.Progress();
            var executor = Executors.newSingleThreadExecutor();
            boolean[] reread = {false};
            long[] copyFinished = {Long.MAX_VALUE};
            try {
                var task = executor.submit(() -> progress.run(() -> {
                    DownloadMove receipt = DownloadMove.copy(store, FileStore.local(source), FileStore.local(downloads), source.getName());
                    assertNotNull("MediaStore should publish the completed file", receipt);
                    assertTrue(output.isFile());
                    copyFinished[0] = progress.transferred.get();
                    FileStore.MoveMembers cleanup = store.new MoveMembers();
                    cleanup.recordDownload(FileStore.local(source), receipt.output(), receipt);
                    cleanup.remove(null);
                    return true;
                }));
                while (!task.isDone()) {
                    if (progress.transferred.get() >= size
                            && ("核对移动内容".equals(progress.phase) || "校验文件".equals(progress.phase)))
                        reread[0] = true;
                    SystemClock.sleep(10);
                }
                assertTrue(task.get());
            } finally { executor.shutdownNow(); }
            assertEquals(size, copyFinished[0]);
            assertFalse("retry cleanup must not hash or compare the complete files", reread[0]);
            assertFalse("successful retry cleanup removes only the unchanged source", source.exists());
            try (RandomAccessFile result = new RandomAccessFile(output, "r")) {
                assertEquals(size, result.length()); assertEquals(41, result.read());
                result.seek(size - 1); assertEquals(93, result.read());
            }
        } finally {
            Files.deleteIfExists(source.toPath());
            Files.deleteIfExists(output.toPath());
        }
    }
    @Test public void externalTreeMovesLargeFileWithoutStreaming() throws Exception {
        var device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        String folder = "tree-move-" + UUID.randomUUID();
        device.executeShellCommand("mkdir /sdcard/Documents/" + folder);
        String rootId = "primary:Documents/" + folder;
        String authority = "com.android.externalstorage.documents";
        Uri tree = DocumentsContract.buildTreeDocumentUri(authority, rootId);
        Uri fixture = DocumentsContract.buildDocumentUriUsingTree(tree, rootId);
        var resolver = context.getContentResolver();
        try (var screen = ActivityScenario.launch(MainActivity.class)) {
            Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).putExtra(DocumentsContract.EXTRA_INITIAL_URI,
                    DocumentsContract.buildDocumentUri(authority, rootId));
            screen.onActivity(activity -> activity.startActivityForResult(picker, 9184));
            var select = device.wait(Until.findObject(By.text(java.util.regex.Pattern.compile("(?i)use this folder|使用此文件夹|使用这个文件夹"))), 15000);
            assertNotNull(select);
            assertTrue(select.isEnabled());
            select.click();
            var allow = device.wait(Until.findObject(By.text(java.util.regex.Pattern.compile("(?i)allow|允许"))), 8000);
            assertNotNull(allow);
            allow.click();
            assertTrue(device.wait(Until.hasObject(By.pkg(context.getPackageName()).depth(0)), 10000));
            String directory = DocumentsContract.Document.MIME_TYPE_DIR;
            Uri target = DocumentsContract.createDocument(resolver, fixture, directory, "dest");
            Uri source = DocumentsContract.createDocument(resolver, fixture, "application/octet-stream", "large.bin");
            assertNotNull(target);
            assertNotNull(source);
            long length = 3L * 1024 * 1024 * 1024;
            try (var fd = resolver.openFileDescriptor(source, "rw")) {
                android.system.Os.ftruncate(fd.getFileDescriptor(), length);
                android.system.Os.pwrite(fd.getFileDescriptor(), new byte[]{73}, 0, 1, length - 1);
            }
            var progress = new Tasks.Progress();
            var moved = progress.run(() -> store.copyAll(List.of(store.document(source)), store.document(target), true));
            assertEquals(0, progress.transferred.get());
            assertEquals(1, moved.size());
            try (var fd = resolver.openFileDescriptor(moved.get(0).uri, "r")) {
                assertEquals(length, android.system.Os.fstat(fd.getFileDescriptor()).st_size);
                byte[] last = new byte[1];
                assertEquals(1, android.system.Os.pread(fd.getFileDescriptor(), last, 0, 1, length - 1));
                assertEquals(73, last[0]);
            }
            assertEquals(Set.of("dest"), store.listNames(store.document(fixture)));
        } finally {
            device.executeShellCommand("rm -rf /sdcard/Documents/" + folder);
        }
    }
    @Test public void archiveDirectoryCannotCopyOrMoveIntoItsOwnNestedArchive() throws Exception {
        File inner = zip("inner.zip", Map.of("keep", "keep"));
        File outer = new File(work, "outer.zip");
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(outer))) {
            zip.putNextEntry(new ZipEntry("dir/inner.zip"));
            zip.write(Files.readAllBytes(inner.toPath())); zip.closeEntry();
        }
        byte[] before = Files.readAllBytes(outer.toPath());
        FileStore.Node container = FileStore.local(outer);
        FileStore.Node source = FileStore.archiveNode(container, "dir/", true, 0, 0);
        FileStore.Node target = FileStore.archiveNode(member(container, "dir/inner.zip"), "", true, 0, 0);
        for (boolean move : new boolean[]{false, true}) {
            try { store.copyAll(List.of(source), target, move); fail("Nested self-target must be rejected"); }
            catch (IOException expected) { }
            assertArrayEquals(before, Files.readAllBytes(outer.toPath()));
        }
    }
    @Test public void copyIntoNestedArchiveVerifiesThePublishedOuterVersion() throws Exception {
        File inner = zip("inner.zip", Map.of("keep.txt", "kept"));
        File neighbour = file(work, "outside.txt", "outside");
        File outer = new File(work, "outer-target.zip");
        ArchiveOps.pack(store, List.of(FileStore.local(inner), FileStore.local(neighbour)), outer);
        FileStore.Node embedded = FileStore.archiveNode(FileStore.local(outer), "inner.zip", false, 0, 0);
        FileStore.Node target = FileStore.archiveNode(embedded, "", true, 0, 0);
        File input = file(work, "added.txt", "new bytes");
        List<FileStore.Node> copied = store.copyAll(List.of(FileStore.local(input)), target, false);
        try (InputStream in = store.read(copied.get(0))) {
            assertEquals("new bytes", new String(FileStore.readBytes(in, 100), StandardCharsets.UTF_8));
        }
        assertEquals("outside", entry(outer, "outside.txt"));
        assertEquals(List.of("keep.txt"), ArchiveOps.entryNames(inner));
    }
    @Test public void copyOuterMemberIntoInnerArchiveReadsBackLiveBytes() throws Exception {
        File inner = zip("inner.zip", Map.of("keep.txt", "kept"));
        File payload = file(work, "payload.txt", "member bytes");
        File outer = new File(work, "same-outer.zip");
        ArchiveOps.pack(store, List.of(FileStore.local(inner), FileStore.local(payload)), outer);
        FileStore.Node container = FileStore.local(outer);
        FileStore.Node source = member(container, "payload.txt");
        FileStore.Node embedded = member(container, "inner.zip");
        FileStore.Node target = FileStore.archiveNode(embedded, "", true, 0, 0);
        List<FileStore.Node> copied = store.copyAll(List.of(source), target, false);
        try (InputStream in = store.read(copied.get(0))) {
            assertEquals("member bytes", new String(FileStore.readBytes(in, 100), StandardCharsets.UTF_8));
        }
        assertEquals("member bytes", entry(outer, "payload.txt"));
    }

    @Test public void nestedMovesCommitBothSidesTogether() throws Exception {
        File inner = zip("inner.zip", Map.of("keep.txt", "kept"));
        File note = file(work, "note.txt", "move");
        File outer = new File(work, "nested-move.zip");
        ArchiveOps.pack(store, List.of(FileStore.local(inner), FileStore.local(note)), outer);
        var root = FileStore.local(outer);
        var nested = FileStore.archiveNode(member(root, "inner.zip"), "", true, 0, 0);
        byte[] untouched = Files.readAllBytes(outer.toPath());
        AtomicInteger count = new AtomicInteger();
        ArchiveOps.testRewriteBoundary = f -> {
            if (count.incrementAndGet() == 2) throw new IOException("outer rebuild failed");
        };
        assertThrows(IOException.class, () -> store.copyAll(List.of(member(root, "note.txt")), nested, true));
        assertEquals(2, count.get());
        assertArrayEquals(untouched, Files.readAllBytes(outer.toPath()));
        ArchiveOps.testRewriteBoundary = null;
        var outputs = store.copyAll(List.of(member(root, "note.txt")), nested, true);
        assertEquals(List.of("inner.zip"), ArchiveOps.entryNames(outer));
        try (var in = store.read(outputs.get(0))) {
            assertEquals("move", new String(FileStore.readBytes(in, 100), StandardCharsets.UTF_8));
        }
        var updated = FileStore.local(outer);
        store.copyAll(List.of(member(member(updated, "inner.zip"), "note.txt")),
                FileStore.archiveNode(updated, "", true, 0, 0), true);
        assertEquals("move", entry(outer, "note.txt"));
        var dir = FileStore.archiveNode(member(FileStore.local(outer), "inner.zip"), "", true, 0, 0);
        assertEquals(Set.of("keep.txt"), new HashSet<>(store.listNames(dir)));
    }

    @Test public void targetArchiveCopiesManyFilesWithOneRebuildAndKeepsCollision() throws Exception {
        File archive = zip("target.zip", Map.of("item.txt", "existing", "keep.txt", "keep"));
        File input = directory("input");
        List<FileStore.Node> sources = new ArrayList<>();
        for (int i = 0; i < 12; i++) sources.add(FileStore.local(file(input, i == 0 ? "item.txt" : "file-" + i, "payload-" + i)));
        AtomicInteger rewrites = new AtomicInteger(); ArchiveOps.testRewriteBoundary = a -> rewrites.incrementAndGet();
        List<FileStore.Node> outputs = store.copyAll(sources, FileStore.archiveNode(FileStore.local(archive), "", true, 0, 0), false);
        assertEquals(1, rewrites.get()); assertEquals(12, outputs.size());
        assertEquals("item (1).txt", outputs.get(0).name);
        assertEquals("existing", entry(archive, "item.txt")); assertEquals("payload-0", entry(archive, "item (1).txt"));
        assertEquals("keep", entry(archive, "keep.txt"));
    }
    @Test public void sameArchiveMovePublishesAdditionsAndRemovalsTogether() throws Exception {
        File archive = zip("move.zip", Map.of("a.txt", "A", "b.txt", "B", "dest/a.txt", "existing", "ab.txt", "prefix"));
        FileStore.Node container = FileStore.local(archive);
        AtomicInteger rewrites = new AtomicInteger(); ArchiveOps.testRewriteBoundary = a -> rewrites.incrementAndGet();
        store.copyAll(List.of(member(container, "a.txt"), member(container, "b.txt")), FileStore.archiveNode(container, "dest/", true, 0, 0), true);
        assertEquals(1, rewrites.get()); List<String> names = ArchiveOps.entryNames(archive);
        assertFalse(names.contains("a.txt")); assertFalse(names.contains("b.txt"));
        assertEquals("A", entry(archive, "dest/a (1).txt")); assertEquals("B", entry(archive, "dest/b.txt"));
        assertEquals("existing", entry(archive, "dest/a.txt")); assertEquals("prefix", entry(archive, "ab.txt"));
    }
    @Test public void movingArchiveMembersOutRebuildsSourceOnce() throws Exception {
        File archive = zip("move-out.zip", Map.of("a", "A", "b", "B", "keep", "keep"));
        FileStore.Node container = FileStore.local(archive);
        File output = directory("move-output");
        AtomicInteger rewrites = new AtomicInteger();
        ArchiveOps.testRewriteBoundary = a -> rewrites.incrementAndGet();
        store.copyAll(List.of(member(container, "a"), member(container, "b")), FileStore.local(output), true);
        assertEquals(1, rewrites.get());
        assertEquals(List.of("keep"), ArchiveOps.entryNames(archive));
        assertEquals("A", readText(new File(output, "a").toPath()));
        assertEquals("B", readText(new File(output, "b").toPath()));
    }
    @Test public void movingOutPreservesZipEditedInPlaceWithRestoredTimestamp() throws Exception {
        File archive = new File(work, "same-size-edit.zip");
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(archive))) {
            zip.setComment("before");
            zip.putNextEntry(new ZipEntry("a"));
            zip.write('A');
            zip.closeEntry();
        }
        var modified = Files.getLastModifiedTime(archive.toPath());
        FileStore.Node container = FileStore.local(archive);
        File output = directory("same-size-output");
        ArchiveOps.testRewriteBoundary = editing -> {
            assertEquals(archive, editing);
            try (var file = new java.io.RandomAccessFile(archive, "rw")) {
                file.seek(file.length() - 6);
                file.writeBytes("edited");
            }
            Files.setLastModifiedTime(archive.toPath(), modified);
        };
        assertThrows(Tasks.PartialTransferException.class, () ->
                store.copyAll(List.of(member(container, "a")), FileStore.local(output), true));
        try (var zip = new java.util.zip.ZipFile(archive)) {
            assertEquals("edited", zip.getComment());
            assertNotNull(zip.getEntry("a"));
        }
        assertEquals("A", readText(new File(output, "a").toPath()));
    }
    @Test public void crossArchiveMoveRebuildsEachArchiveOnce() throws Exception {
        File source = zip("from.zip", Map.of("a", "A", "b", "B", "keep", "keep"));
        File target = zip("to.zip", Map.of("a", "existing"));
        FileStore.Node container = FileStore.local(source);
        AtomicInteger rewrites = new AtomicInteger();
        ArchiveOps.testRewriteBoundary = a -> rewrites.incrementAndGet();
        store.copyAll(List.of(member(container, "a"), member(container, "b")), FileStore.archiveNode(FileStore.local(target), "", true, 0, 0), true);
        assertEquals(2, rewrites.get());
        assertEquals(List.of("keep"), ArchiveOps.entryNames(source));
        assertEquals("existing", entry(target, "a"));
        assertEquals("A", entry(target, "a (1)"));
        assertEquals("B", entry(target, "b"));
    }
    @Test public void movingIntoNestedArchiveVerifiesTheFreshPublishedMember() throws Exception {
        File source = zip("nested-move-source.zip", Map.of("moved.txt", "moved bytes", "keep.txt", "kept"));
        File inner = zip("nested-move-inner.zip", Map.of("inside.txt", "inside"));
        File sibling = file(work, "sibling.txt", "sibling"); File outer = new File(work, "nested-move-outer.zip");
        ArchiveOps.pack(store, List.of(FileStore.local(inner), FileStore.local(sibling)), outer);
        FileStore.Node embedded = member(FileStore.local(outer), inner.getName());
        List<FileStore.Node> moved = store.copyAll(List.of(member(FileStore.local(source), "moved.txt")),
                FileStore.archiveNode(embedded, "", true, 0, 0), true);
        try (InputStream input = store.read(moved.get(0))) { assertEquals("moved bytes", new String(input.readAllBytes(), StandardCharsets.UTF_8)); }
        assertEquals(List.of("keep.txt"), ArchiveOps.entryNames(source)); assertEquals("sibling", entry(outer, "sibling.txt"));
    }
    @Test public void cancelledArchiveCopyKeepsCompletedOutputAndSource() throws Exception {
        File archive = zip("copy-out.zip", Map.of("a", "A", "b", "B"));
        FileStore.Node container = FileStore.local(archive);
        File output = directory("copy-output");
        Tasks.Progress progress = new Tasks.Progress();
        try {
            progress.run(() -> {
                store.copyArchiveBatch(List.of(member(container, "a"), member(container, "b")), FileStore.local(output), null,
                        node -> progress.cancelled.set(true));
                return null;
            });
            fail("Copy must stop between members");
        } catch (Tasks.CancelledException expected) { }
        assertEquals("A", readText(new File(output, "a").toPath()));
        assertFalse(new File(output, "b").exists());
        assertEquals("A", entry(archive, "a"));
        assertEquals("B", entry(archive, "b"));
    }
    @Test public void changedEarlierMoveOutputPreventsSourceRemoval() throws Exception {
        File archive = zip("move-output-conflict.zip", Map.of("a", "A", "b", "B"));
        FileStore.Node container = FileStore.local(archive);
        File output = directory("conflict-output");
        AtomicInteger published = new AtomicInteger();
        try {
            store.moveArchiveBatch(List.of(member(container, "a"), member(container, "b")), FileStore.local(output), node -> {
                if (published.incrementAndGet() == 2) Files.delete(new File(output, "a").toPath());
            });
            fail("Source removal must recheck every output");
        } catch (IOException expected) { }
        assertEquals("A", entry(archive, "a"));
        assertEquals("B", entry(archive, "b"));
        assertEquals("B", readText(new File(output, "b").toPath()));
    }

    @Test public void archiveCopyConflictDoesNotOverwriteExternalRevision() throws Exception {
        File archive = zip("copy-conflict.zip", Map.of("old", "old"));
        File a = file(work, "a", "A"), b = file(work, "b", "B");
        ArchiveOps.testRewriteBoundary = ignored -> writeZip(archive, Map.of("external", "new"));
        try { store.copyAll(List.of(FileStore.local(a), FileStore.local(b)), FileStore.archiveNode(FileStore.local(archive), "", true, 0, 0), false); fail("Conflict must stop publication"); }
        catch (IOException expected) { }
        assertEquals(List.of("external"), ArchiveOps.entryNames(archive));
    }

    @Test public void readOnlyResumeKeepsExistingArchiveWorkspace() throws Exception {
        File archive = zip("resume.zip", Map.of("a", "old")); Intent intent = new Intent(context, ArchiveActivity.class); FileStore.local(archive).put(intent);
        try (ActivityScenario<ArchiveActivity> screen = ActivityScenario.launch(intent)) {
            AtomicReference<File> workspace = new AtomicReference<>();
            await(() -> { screen.onActivity(a -> { try { workspace.set((File) field(a, "archive")); } catch (Exception e) { throw new RuntimeException(e); } }); return workspace.get() != null; });
            byte[] original = Files.readAllBytes(workspace.get().toPath());
            screen.moveToState(Lifecycle.State.CREATED); writeZip(archive, Map.of("external", "new")); screen.moveToState(Lifecycle.State.RESUMED);
            Thread.sleep(500); assertArrayEquals(original, Files.readAllBytes(workspace.get().toPath()));
            screen.onActivity(a -> { try { Method result = ArchiveActivity.class.getDeclaredMethod("onActivityResult", int.class, int.class, Intent.class); result.setAccessible(true); result.invoke(a, 303, android.app.Activity.RESULT_OK, null); } catch (Exception e) { throw new RuntimeException(e); } });
            await(() -> { try { return ArchiveOps.entryNames(workspace.get()).contains("external"); } catch (IOException e) { return false; } });
        }
    }

    private File directory(String name) throws IOException { File directory = new File(work, name); Files.createDirectories(directory.toPath()); return directory; }
    private static File file(File parent, String name, String text) throws IOException { File file = new File(parent, name); writeText(file.toPath(), text); return file; }
    private File zip(String name, Map<String, String> entries) throws IOException { File file = new File(work, name); writeZip(file, entries); return file; }
    private static void writeZip(File file, Map<String, String> entries) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(file))) {
            for (Map.Entry<String, String> entry : entries.entrySet()) { zip.putNextEntry(new ZipEntry(entry.getKey())); zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8)); zip.closeEntry(); }
        }
        ArchiveOps.forget(file);
    }
    private static String readText(java.nio.file.Path path) throws IOException { return new String(Files.readAllBytes(path), StandardCharsets.UTF_8); }
    private static void writeText(java.nio.file.Path path, String text) throws IOException { Files.write(path, text.getBytes(StandardCharsets.UTF_8)); }
    private static FileStore.Node member(FileStore.Node container, String name) { return FileStore.archiveNode(container, name, false, 0, 0); }
    private static String entry(File archive, String name) throws IOException { return new String(ArchiveOps.bytes(archive, name, 100000), StandardCharsets.UTF_8); }
    private static Object field(Object object, String name) throws Exception { Field field = object.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(object); }
    private static void await(BooleanSupplier condition) throws Exception { long until = SystemClock.uptimeMillis() + 20000; while (!condition.getAsBoolean() && SystemClock.uptimeMillis() < until) Thread.sleep(30); assertTrue("Timed out", condition.getAsBoolean()); }
}
