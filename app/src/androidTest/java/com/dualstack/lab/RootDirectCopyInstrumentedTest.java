package com.dualstack.lab;

import android.content.Context;
import android.system.Os;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.*;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

/** Exercise the actual helper IPC under the app UID, without requiring a rooted device. */
@RunWith(AndroidJUnit4.class)
public class RootDirectCopyInstrumentedTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final byte[] bytes = new byte[4 * RootFileOps.PAYLOAD_LIMIT + 73];
    private RootMutations.Session session;
    private File work, source, target;

    @Before public void prepare() throws Exception {
        work = Files.createTempDirectory(context.getCacheDir().toPath(), "direct-copy-").toFile();
        source = new File(work, "original.bin");
        target = new File(work, "out/received.bin");
        assertTrue(target.getParentFile().mkdir());
        new Random(42).nextBytes(bytes);
        Files.write(source.toPath(), bytes);
        assertTrue(target.createNewFile());
        session = new RootMutations.Session(context, false);
    }
    @After public void cleanup() throws Exception {
        if (session != null) session.close();
        if (work != null) new FileStore(context).delete(FileStore.local(work));
    }
    private RootFileOps.Spec spec(File file) throws Exception {
        return new RootFileOps.Spec(file.getPath(), FileStore.fileIdentity(Os.lstat(file.getPath())),
                FileStore.fileIdentity(Os.stat(file.getParent())), null, false);
    }
    private RootFileOps.Request request() throws Exception {
        return RootFileOps.Request.copyIntoEmpty(spec(source), spec(target), bytes.length);
    }

    @Test public void directCopyReturnsDigestAndExactProgressWithoutPayloadRequests() throws Exception {
        var progress = new Tasks.Progress();
        var blocks = new ArrayList<Integer>();
        var selected = spec(target);
        var result = progress.run(() -> session.execute(request(), (event, text) -> {
            if (event == RootFileOps.COPY_BYTES) blocks.add(Integer.parseInt(text));
            return true;
        }));
        assertTrue(blocks.size() >= 5);
        assertEquals(bytes.length, blocks.stream().mapToLong(Integer::longValue).sum());
        assertEquals(bytes.length, progress.transferred.get());
        assertEquals(0, progress.done.get());
        assertEquals(bytes.length, result.size);
        assertEquals(selected.identity, result.identity);
        assertEquals(selected.parentIdentity, result.parentIdentity);
        assertEquals(FileStore.digest(new ByteArrayInputStream(bytes)), result.contentDigest);
        assertArrayEquals(bytes, Files.readAllBytes(source.toPath()));
        assertArrayEquals(bytes, Files.readAllBytes(target.toPath()));
        assertThrows(IOException.class, () -> session.execute(request(), null));
        assertArrayEquals(bytes, Files.readAllBytes(target.toPath()));
    }

    @Test public void cancellationReturnsOnlyWrittenPrefixAndSessionCanStillStream() throws Exception {
        var progress = new Tasks.Progress();
        var receipt = new AtomicReference<String>();
        assertThrows(Tasks.CancelledException.class, () -> progress.run(() -> session.execute(request(), (event, text) -> {
            if (event == RootFileOps.COPY_BYTES) progress.cancelled.set(true);
            if (event == RootFileOps.COPY_PREFIX_DIGEST) receipt.set(text);
            return true;
        })));
        int written = (int)progress.transferred.get();
        assertTrue(written > 0 && written < bytes.length);
        assertArrayEquals(Arrays.copyOf(bytes, written), Files.readAllBytes(target.toPath()));
        assertEquals(FileStore.digest(new ByteArrayInputStream(bytes, 0, written)), receipt.get());
        assertArrayEquals(bytes, Files.readAllBytes(source.toPath()));
        // The caller owns rollback, after checking both identity and prefix.
        session.execute(RootFileOps.Request.deleteEmpty(List.of(spec(target))), null);
        assertTrue(target.createNewFile());
        var streamed = new Tasks.Progress();
        var result = streamed.run(() -> session.execute(RootFileOps.Request.writeEmpty(spec(target), 1),
                null, new ByteArrayInputStream(new byte[]{7})));
        assertEquals(1, result.size);
        assertEquals(1, streamed.transferred.get());
        assertEquals(0, streamed.done.get());
    }

    @Test public void cancellationNeverTruncatesAConcurrentWriterOrItsReplacement() throws Exception {
        byte[] other = {2, 7, 1, 8};
        var prefix = new AtomicReference<String>();
        assertThrows(Tasks.CancelledException.class, () -> session.execute(request(), (event, text) -> {
            if (event == RootFileOps.COPY_PREFIX_DIGEST) prefix.set(text);
            if (event != RootFileOps.COPY_BYTES) return true;
            Files.write(target.toPath(), other);
            Files.move(target.toPath(), new File(work, "changed.bin").toPath());
            Files.write(target.toPath(), other);
            return false;
        }));
        assertNotNull(prefix.get());
        assertNotEquals(FileStore.digest(new ByteArrayInputStream(other)), prefix.get());
        assertArrayEquals(other, Files.readAllBytes(target.toPath()));
        assertArrayEquals(other, Files.readAllBytes(new File(work, "changed.bin").toPath()));
        assertArrayEquals(bytes, Files.readAllBytes(source.toPath()));
    }

    @Test public void staleOrMissingGuardsWrongSizeAndSymlinkFailClosed() throws Exception {
        var from = spec(source);
        var to = spec(target);
        for (var invalid : List.of(
                new RootFileOps.Spec(from.path, from.identity, null, null, false),
                new RootFileOps.Spec(from.path, from.identity, "0:0", null, false),
                new RootFileOps.Spec(from.path, null, from.parentIdentity, null, false),
                new RootFileOps.Spec(from.path, "0:0", from.parentIdentity, null, false))) {
            assertThrows(IOException.class, () -> session.execute(RootFileOps.Request.copyIntoEmpty(invalid, to, bytes.length), null));
        }
        assertThrows(IOException.class, () -> session.execute(RootFileOps.Request.copyIntoEmpty(from, to, bytes.length - 1), null));
        File link = new File(work, "link");
        Os.symlink(source.getPath(), link.getPath());
        try {
            assertThrows(IOException.class, () -> session.execute(RootFileOps.Request.copyIntoEmpty(spec(link), to, bytes.length), null));
        } finally { Files.delete(link.toPath()); }
        assertEquals(0, target.length());
        assertArrayEquals(bytes, Files.readAllBytes(source.toPath()));
    }

    @Test public void hardLinkedTargetIsNeverWritten() throws Exception {
        File link = new File(work, "hardlink");
        try { Os.link(target.getPath(), link.getPath()); }
        catch (android.system.ErrnoException e) {
            if (e.errno != android.system.OsConstants.EACCES && e.errno != android.system.OsConstants.EPERM
                    && e.errno != android.system.OsConstants.EOPNOTSUPP) throw e;
            Assume.assumeNoException("Platform forbids app hardlinks", e);
        }
        assertThrows(IOException.class, () -> session.execute(request(), null));
        assertEquals(0, target.length());
        assertArrayEquals(bytes, Files.readAllBytes(source.toPath()));
    }

    @Test public void sameSizeSourceEditAtLastBlockFailsAndLeavesSourceAlone() throws Exception {
        var progress = new Tasks.Progress();
        assertThrows(IOException.class, () -> progress.run(() -> session.execute(request(), (event, text) -> {
            if (event == RootFileOps.COPY_BYTES && progress.transferred.get() == bytes.length) {
                bytes[0] ^= 1;
                Files.write(source.toPath(), bytes);
                Files.setLastModifiedTime(source.toPath(), FileTime.fromMillis(1_600_000_000_000L));
            }
            return true;
        })));
        assertEquals(bytes.length, progress.transferred.get());
        assertArrayEquals(bytes, Files.readAllBytes(source.toPath()));
    }

    @Test public void sameSizeTargetEditBetweenBlocksIsNotOverwritten() throws Exception {
        assertThrows(IOException.class, () -> session.execute(request(), (event, text) -> {
            if (event == RootFileOps.COPY_BYTES) {
                try (var output = new RandomAccessFile(target, "rw")) { output.write(bytes[0] ^ 1); }
                Files.setLastModifiedTime(target.toPath(), FileTime.fromMillis(1_600_000_000_000L));
            }
            return true;
        }));
        assertTrue(target.length() > 0 && target.length() <= RootFileOps.PAYLOAD_LIMIT);
        assertEquals((byte)(bytes[0] ^ 1), Files.readAllBytes(target.toPath())[0]);
    }

    @Test public void changedParentAfterPreparationRejectsBothDirectoryViews() throws Exception {
        File moved = new File(work, "original-out");
        assertThrows(IOException.class, () -> session.execute(request(), (event, text) -> {
            if (event == RootFileOps.PREPARED) {
                Files.move(target.getParentFile().toPath(), moved.toPath());
                Files.createDirectory(target.getParentFile().toPath());
                Files.write(target.toPath(), new byte[]{42});
            }
            return true;
        }));
        assertEquals(0, new File(moved, target.getName()).length());
        assertArrayEquals(new byte[]{42}, Files.readAllBytes(target.toPath()));
        assertArrayEquals(bytes, Files.readAllBytes(source.toPath()));
    }

    @Test public void missingGuardsAndSmallJobsDeclineBeforeOpeningAnyRootSession() throws Exception {
        var from = FileStore.local(source, true);
        var to = FileStore.local(target, true);
        assertNull(RootMutations.copyIntoEmpty(context, from, to, 128));
        from.parentIdentity = null;
        assertNull(RootMutations.copyIntoEmpty(context, from, to, bytes.length));
        assertEquals(0, target.length());
    }
}
