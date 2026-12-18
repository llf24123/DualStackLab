package com.dualstack.lab;

import android.content.Context;
import android.system.Os;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.*;
import org.junit.*;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class TransferEngineInstrumentedTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final FileStore store = new FileStore(context);
    private File work, from, to;

    @Before public void setUp() throws Exception {
        RootAccess.setAutomatic(false);
        work = Files.createTempDirectory(context.getCacheDir().toPath(), "transfer-engine-").toFile();
        from = folder(work, "from");
        to = folder(work, "to");
    }

    @After public void cleanUp() throws Exception {
        try { if (work != null) store.delete(FileStore.local(work)); }
        finally { RootAccess.setAutomatic(FileManagerSettings.prefs(context).getBoolean("root", true)); }
    }

    private static File folder(File parent, String name) {
        File f = new File(parent, name);
        assertTrue(f.mkdir());
        return f;
    }

    private static File file(File parent, String name, int value) throws Exception {
        File f = new File(parent, name);
        Files.write(f.toPath(), new byte[]{(byte)value});
        return f;
    }

    @Test public void replacedSelectionCannotBeCopiedOrMoved() throws Exception {
        for (boolean move : List.of(false, true)) {
            File file = file(from, "item-" + move, 11);
            var selected = FileStore.local(file);
            Files.move(file(work, "other", 22).toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            assertThrows(IOException.class, () -> store.copyAll(List.of(selected), FileStore.local(to), move));
            assertArrayEquals(new byte[]{22}, Files.readAllBytes(file.toPath()));
            assertEquals(0, to.list().length);
        }
    }

    @Test public void changedDestinationDirectoryRejectedBeforePublication() throws Exception {
        var destination = FileStore.local(to);
        assertTrue(to.renameTo(new File(work, "detached")));
        assertTrue(to.mkdir());
        var source = FileStore.local(file(from, "one", 1));
        assertThrows(IOException.class, () -> store.copyAll(List.of(source), destination, false));
        assertEquals(0, to.list().length);
        assertTrue(source.file.exists());
    }

    @Test public void overlappingMovesCannotConsumeAChildBeforeItsParent() throws Exception {
        File dir = folder(from, "tree"), child = file(dir, "child", 9);
        List<FileStore.Node> items = List.of(FileStore.local(child), FileStore.local(dir));
        assertThrows(IOException.class, () -> store.copyAll(items, FileStore.local(to), true));
        assertTrue(child.exists());
        assertEquals(0, to.list().length);
    }

    @Test public void sameSizeEditAfterMoveConfirmationRetainsBothFiles() throws Exception {
        var input = FileStore.local(file(from, "same", 1));
        File previous = file(to, "same", 2);
        var target = FileStore.local(previous);
        String confirmed = store.transferTargetVersion(target, true);
        FileTime time = Files.getLastModifiedTime(previous.toPath());
        Thread.sleep(20);
        Files.write(previous.toPath(), new byte[]{3});
        Files.setLastModifiedTime(previous.toPath(), time);
        TransferPlan plan = new TransferPlan();
        plan.items.add(new TransferPlan.Item(input, FileStore.local(to), FileStore.ConflictPolicy.OVERWRITE, target, confirmed));
        assertThrows(IOException.class, () -> store.executePlan(plan, true));
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(input.file.toPath()));
        assertArrayEquals(new byte[]{3}, Files.readAllBytes(previous.toPath()));
    }

    @Test public void unpublishedBatchNameCannotBecomeAnImplicitOverwrite() throws Exception {
        File a = file(from, "same.txt", 1), b = file(work, "same.txt", 2);
        var inputs = List.of(FileStore.local(a), FileStore.local(b));
        List<FileStore.Node> outputs = store.copyAll(inputs, FileStore.local(to), true,
                FileStore.ConflictPolicy.OVERWRITE, Set.of());
        assertEquals(2, outputs.size());
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(new File(to,"same.txt").toPath()));
        assertArrayEquals(new byte[]{2}, Files.readAllBytes(new File(to,"same (1).txt").toPath()));
        assertFalse(a.exists()); assertFalse(b.exists());
    }

    @Test public void explicitOverwriteCanFollowKeepBothForAnExistingName() throws Exception {
        var a = FileStore.local(file(from, "same.txt", 1));
        var b = FileStore.local(file(work, "same.txt", 2));
        var old = FileStore.local(file(to, "same.txt", 3));
        var destination = FileStore.local(to);
        var plan = TransferPlan.batch(List.of(a), destination, FileStore.ConflictPolicy.KEEP_BOTH, Set.of("same.txt"));
        plan.items.add(new TransferPlan.Item(b, destination, FileStore.ConflictPolicy.OVERWRITE, old,
                store.transferTargetVersion(old, false)));
        assertEquals(2, store.executePlan(plan, false).size());
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(new File(to, "same (1).txt").toPath()));
        assertArrayEquals(new byte[]{2}, Files.readAllBytes(old.file.toPath()));
    }

    @Test public void missingEmptyDestinationCannotConsumeSourceOnRetry() throws Exception {
        var source = FileStore.local(folder(from, "empty"));
        var output = FileStore.local(folder(to, "empty"));
        var plan = TransferPlan.batch(List.of(source), FileStore.local(to), FileStore.ConflictPolicy.KEEP_BOTH, null);
        var members = store.new MoveMembers();
        members.record(source, output);
        plan.published.put(source.key(), output);
        plan.moveMembers.put(source.key(), members);
        Files.move(output.file.toPath(), new File(to, "elsewhere").toPath());
        assertThrows(TransferPlan.Incomplete.class, () -> store.executePlan(plan, true));
        assertTrue(source.file.isDirectory());
        folder(to, "empty");
        assertThrows(TransferPlan.Incomplete.class, () -> store.executePlan(plan, true));
        assertTrue(source.file.isDirectory());
    }

    @Test public void retryRetainsNamesPublishedBeforeFailure() throws Exception {
        File a = file(from, "same.txt", 1), b = new File(work, "same.txt");
        var destination = FileStore.local(to);
        var plan = new TransferPlan();
        plan.directoryNames.put(destination.key(), Set.of());
        for (File f : List.of(a, b))
            plan.items.add(new TransferPlan.Item(FileStore.local(f), destination, FileStore.ConflictPolicy.KEEP_BOTH, null, null));
        assertThrows(TransferPlan.Incomplete.class, () -> store.executePlan(plan, false));
        long first = Os.stat(new File(to, "same.txt").getPath()).st_ino;
        file(to, "same (1).txt", 9);
        file(work, "same.txt", 2);
        assertEquals(2, store.executePlan(plan, false).size());
        assertEquals(first, Os.stat(new File(to, "same.txt").getPath()).st_ino);
        assertArrayEquals(new byte[]{9}, Files.readAllBytes(new File(to, "same (1).txt").toPath()));
        assertArrayEquals(new byte[]{2}, Files.readAllBytes(new File(to, "same (2).txt").toPath()));
    }

    @Test public void refusesToOverwriteAnotherSelectedSourceBeforeWriting() throws Exception {
        File first = file(from, "file", 1), other = file(to, "file", 2);
        var target = FileStore.local(other);
        TransferPlan plan = new TransferPlan();
        plan.items.add(new TransferPlan.Item(FileStore.local(first), FileStore.local(to),
                FileStore.ConflictPolicy.OVERWRITE, target, store.transferTargetVersion(target, true)));
        plan.items.add(new TransferPlan.Item(target, FileStore.local(work), FileStore.ConflictPolicy.KEEP_BOTH, null, null));
        assertThrows(IOException.class, () -> store.executePlan(plan, true));
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(first.toPath()));
        assertArrayEquals(new byte[]{2}, Files.readAllBytes(other.toPath()));
        assertFalse(new File(work, "file").exists());
    }

    @Test public void cannotOverwriteAnUnrelatedParentOrArchiveContainingAnotherInput() throws Exception {
        File first = file(from, "data.zip", 1), archive = file(to, "data.zip", 2);
        var target = FileStore.local(archive);
        var overwrite = FileStore.ConflictPolicy.OVERWRITE;
        String stamp = store.transferTargetVersion(target, false);
        TransferPlan plan = new TransferPlan();
        plan.items.add(new TransferPlan.Item(FileStore.local(first), FileStore.local(work), overwrite, target, stamp));
        assertThrows(IOException.class, () -> store.executePlan(plan, false));
        plan.items.set(0, new TransferPlan.Item(FileStore.local(first), FileStore.local(to), overwrite, target, stamp));
        plan.items.add(new TransferPlan.Item(FileStore.archiveNode(target, "a", false, 0, 0),
                FileStore.local(work), FileStore.ConflictPolicy.KEEP_BOTH, null, null));
        IOException refused = assertThrows(IOException.class, () -> store.executePlan(plan, false));
        assertTrue(refused.getMessage(), refused.getMessage().contains("本批次"));
        assertArrayEquals(new byte[]{2}, Files.readAllBytes(archive.toPath()));
    }

    @Test public void nestedCancellationRestoresOuterStreamAndClosedScopesStayClosed() throws Exception {
        Tasks.Progress progress = new Tasks.Progress();
        List<String> closed = new ArrayList<>();
        progress.run(() -> {
            try (var outer = Tasks.Progress.abortWith(() -> closed.add("outer"))) {
                try (var inner = Tasks.Progress.abortWith(() -> closed.add("inner"))) { }
                progress.cancelled.set(true);
                progress.abortActive();
                progress.abortActive();
                return null;
            }
        });
        assertEquals(List.of("outer"), closed);
    }

    @Test public void cancelledStreamEndsAsCancelledWithOriginalIoFailure() {
        Tasks.Progress progress = new Tasks.Progress();
        ByteArrayOutputStream destination = new ByteArrayOutputStream();
        InputStream blocked = new InputStream() {
            @Override public int read() throws IOException {
                progress.cancelled.set(true);
                throw new IOException("connection closed");
            }
        };
        var error = assertThrows(Tasks.CancelledException.class, () -> progress.run(() -> {
            FileStore.pump(blocked, destination);
            return null;
        }));
        assertEquals("connection closed", error.getCause().getMessage());
        assertEquals(0, destination.size());
    }

    @Test public void copyPublishesCurrentMetadataAndNoStagingFile() throws Exception {
        File input = file(from, "receipt.txt", 3);
        var output = store.copy(FileStore.local(input), FileStore.local(to), false);
        assertEquals(1, output.size);
        assertEquals(FileStore.local(output.file).identity, output.identity);
        assertArrayEquals(new String[]{"receipt.txt"}, to.list());
        assertArrayEquals(Files.readAllBytes(input.toPath()), Files.readAllBytes(output.file.toPath()));
    }

    @Test public void largeFileCopyReportsActualBytesAndNeverReplacesAnExistingFile() throws Exception {
        var source = file(from, "video.mp4", 1);
        byte[] payload = new byte[5 * 1024 * 1024 + 7];
        new Random(844).nextBytes(payload);
        Files.write(source.toPath(), payload);
        var existing = file(to, "video.mp4", 48);
        Tasks.Progress p = new Tasks.Progress();
        var result = p.run(() -> store.copyAll(List.of(FileStore.local(source)), FileStore.local(to), false));
        assertEquals(payload.length, p.transferred.get());
        assertArrayEquals(new byte[]{48}, Files.readAllBytes(existing.toPath()));
        assertArrayEquals(payload, Files.readAllBytes(result.get(0).file.toPath()));
        assertArrayEquals(payload, Files.readAllBytes(source.toPath()));
        assertEquals(2, Objects.requireNonNull(to.list()).length);
    }

    @Test public void directTransferCleanupRejectsChangedDestinationAndSource() throws Exception {
        Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 28);
        var src = file(from, "video", 1);
        var dst = file(to, "video", 0);
        try (var random = new RandomAccessFile(src, "rw")) { random.setLength(2 * 1024 * 1024 + 1); }
        Files.write(dst.toPath(), new byte[0]);
        var source = FileStore.local(src);
        var target = FileStore.local(dst);
        String v = PropertyChecksums.regularIdentity(source);
        var receipt = new KernelTransfer.Receipt(source, v);
        try (var in = PropertyChecksums.openLocal(source, v); var out = LocalMoveCommit.openEmpty(target)) {
            Assume.assumeTrue(KernelTransfer.send(in, out, source.size, receipt));
        }
        assertTrue(receipt.matches(target));
        try (var d = new RandomAccessFile(dst, "rw")) { d.write(2); }
        assertFalse(receipt.matches(target));
        try (var d = new RandomAccessFile(dst, "rw")) { d.write(1); }
        try (var s = new RandomAccessFile(src, "rw")) { s.write(2); }
        assertFalse(receipt.matches(target));
    }

    @Test public void mergedArchiveRetryUsesThePublishedRevision() throws Exception {
        File archive = new File(to, "merged.zip");
        try (var out = new java.util.zip.ZipOutputStream(new FileOutputStream(archive))) {
            out.putNextEntry(new java.util.zip.ZipEntry("inner/"));
            out.closeEntry();
        }
        var dir = FileStore.archiveNode(FileStore.local(archive), "inner/", true, 0, 0);
        var src = FileStore.local(file(from, "keep.dat", 7));
        var plan = TransferPlan.batch(List.of(src), dir, FileStore.ConflictPolicy.KEEP_BOTH, null);
        plan.mergedTargets.put(dir, store.transferDirectoryIdentity(dir));
        plan.published.putAll(store.publishArchiveGroup(plan.items, true, plan));
        assertEquals(1, store.executePlan(plan, true).size());
        assertFalse(src.file.exists());
        assertArrayEquals(new byte[]{7}, ArchiveOps.bytes(archive, "inner/keep.dat", 4));
    }

    @Test public void changedPublishedArchiveCannotConsumeAnEmptyFolderOnRetry() throws Exception {
        File empty = folder(from, "keep-me");
        File archive = new File(to, "dest.zip");
        try (var out = new java.util.zip.ZipOutputStream(new FileOutputStream(archive))) {
            out.putNextEntry(new java.util.zip.ZipEntry("original"));
            out.write(7);
            out.closeEntry();
        }
        var target = FileStore.archiveNode(FileStore.local(archive), "", true, 0, 0);
        var plan = TransferPlan.batch(List.of(FileStore.local(empty)), target, FileStore.ConflictPolicy.KEEP_BOTH, null);
        plan.published.putAll(store.publishArchiveGroup(plan.items, true, plan));
        assertNotNull(plan.committedArchives.get(target.container.key()));
        try (var out = new java.util.zip.ZipOutputStream(new FileOutputStream(archive))) {
            out.putNextEntry(new java.util.zip.ZipEntry("replacement"));
            out.write(8);
            out.closeEntry();
        }
        assertThrows(TransferPlan.Incomplete.class, () -> store.executePlan(plan, true));
        assertTrue(empty.isDirectory());
        assertEquals(List.of("replacement"), ArchiveOps.entryNames(archive));
    }

    @Test public void sourceIsNotRemovedWhenDestinationIsAnotherHardLink() throws Exception {
        File a = file(from, "same", 3), alias = new File(to, "same");
        try { Os.link(a.getPath(), alias.getPath()); }
        catch (android.system.ErrnoException denied) {
            if (denied.errno != android.system.OsConstants.EACCES && denied.errno != android.system.OsConstants.EPERM) throw denied;
            Assume.assumeNoException("Device denies hard links", denied);
        }
        store.copyAll(List.of(FileStore.local(a)), FileStore.local(to), true, FileStore.ConflictPolicy.OVERWRITE, Set.of("same"));
        assertTrue(a.exists());
        assertEquals(Os.stat(a.getPath()).st_ino, Os.stat(alias.getPath()).st_ino);
    }
}
