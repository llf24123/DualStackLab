package com.dualstack.lab;

import static org.junit.Assert.*;

import android.content.Context;
import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.*;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.*;
import org.junit.*;

public class StorageReliabilityInstrumentedTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final FileStore store = new FileStore(context);
    private File tmp;

    @Before public void setup() throws Exception {
        tmp = Files.createTempDirectory(context.getCacheDir().toPath(), "reliability-").toFile();
    }

    @After public void clean() throws Exception {
        if (tmp != null) store.delete(FileStore.local(tmp));
    }

    @Test public void rollbackRestoresStringSetsAndReportsFailedWrites() {
        var prefs = context.getSharedPreferences("rollback-test", 0);
        var failure = new IOException("import");
        try {
            SettingsBackup.restore(prefs, Map.of("ids", Set.of("a", "b"), "value", 42), failure);
            assertEquals(Set.of("a", "b"), prefs.getStringSet("ids", Set.of()));
            assertEquals(42, prefs.getInt("value", -1));
            assertEquals(0, failure.getSuppressed().length);
            android.content.SharedPreferences unavailable = (android.content.SharedPreferences)
                    java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                            new Class<?>[]{android.content.SharedPreferences.class}, (proxy, method, args) -> {
                                throw new IllegalStateException("unavailable");
                            });
            SettingsBackup.restore(unavailable, Map.of(), failure);
            assertEquals(1, failure.getSuppressed().length);
            assertEquals("unavailable", failure.getSuppressed()[0].getMessage());
        } finally { prefs.edit().clear().apply(); }
    }

    @Test public void sharedAliasesRespectBoundariesAndCurrentUser() {
        String home = android.os.Environment.getExternalStorageDirectory().getAbsolutePath();
        for (String alias : List.of("/sdcard", "/storage/self/primary", "/mnt/sdcard")) {
            assertEquals(home, StorageNavigation.primaryPath(new File(alias)));
            assertEquals(new File(home, "Android/data"), AndroidDataAccess.path(new File(alias, "Android/data")));
            assertNull(AndroidDataAccess.path(new File(alias + "2/Android/data")));
        }
        assertEquals("/storage/emulated/999/Download",
                StorageNavigation.primaryPath(new File("/storage/emulated/999/Download")));
        assertTrue(StorageNavigation.Capacity.read(tmp).available() > 0);
    }

    @Test public void externalWriteDuringMoveCannotDestroyTheLastIntactSource() throws Exception {
        File dir = Files.createTempDirectory(context.getExternalCacheDir().toPath(), "reliability-").toFile();
        File src = new File(tmp, "test.bin"), out = new File(dir, "test.bin");
        ExecutorService writer = Executors.newSingleThreadExecutor();
        try {
            long size = 64L << 20;
            try (var file = new RandomAccessFile(src, "rw")) { file.setLength(size); }
            Future<Long> changedAt = writer.submit(() -> {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                while (System.nanoTime() < deadline && !Thread.interrupted()) {
                    long length = out.length();
                    if (length >= 1048576 && length < size / 2) {
                        try (var file = new RandomAccessFile(out, "rw")) {
                            file.write(42);
                            return file.length();
                        }
                    }
                    Thread.sleep(1);
                }
                return -1L;
            });
            IOException failure = null;
            try { store.copy(FileStore.local(src), FileStore.local(dir), true); }
            catch (IOException error) { failure = error; }
            long offset = changedAt.get();
            // A device too fast to intercept is inconclusive, not a successful race test.
            Assume.assumeTrue("Concurrent writer missed the transfer", offset > 0 && offset < size);
            assertNotNull(failure);
            assertEquals(size, src.length());
            try (var in = new FileInputStream(src)) { assertEquals(0, in.read()); }
            try (var in = new FileInputStream(out)) { assertEquals(42, in.read()); }
        } finally {
            writer.shutdownNow();
            writer.awaitTermination(2, TimeUnit.SECONDS);
            Files.deleteIfExists(out.toPath());
            Files.deleteIfExists(dir.toPath());
        }
    }

    @Test public void mergedZipDirectoriesDisappearOnlyWhenEmpty() throws Exception {
        checkMerge(false);
        checkMerge(true);
    }

    private void checkMerge(boolean keepSibling) throws Exception {
        File zip = new File(tmp, keepSibling ? "sibling.zip" : "empty.zip");
        File dst = new File(tmp, zip.getName() + ".out/a/b");
        assertTrue(dst.mkdirs());
        try (var out = new ZipOutputStream(new FileOutputStream(zip))) {
            for (String path : List.of("a/", "a/b/", "a/b/x", "a/b/keep")) {
                if (path.endsWith("keep") && !keepSibling) continue;
                out.putNextEntry(new ZipEntry(path));
                if (!path.endsWith("/")) out.write(42);
                out.closeEntry();
            }
        }
        var root = FileStore.local(zip);
        var plan = new TransferPlan();
        plan.merged.add(FileStore.archiveNode(root, "a/", true, 0, 0));
        plan.merged.add(FileStore.archiveNode(root, "a/b/", true, 0, 0));
        plan.items.add(new TransferPlan.Item(FileStore.archiveNode(root, "a/b/x", false, 1, 0),
                FileStore.local(dst), FileStore.ConflictPolicy.KEEP_BOTH, null, null));
        store.executePlan(plan, true);
        try (var result = new ZipFile(zip)) {
            assertNull(result.getEntry("a/b/x"));
            if (keepSibling) {
                assertNotNull(result.getEntry("a/"));
                assertNotNull(result.getEntry("a/b/"));
                assertEquals(42, result.getInputStream(result.getEntry("a/b/keep")).read());
            } else assertEquals(0, result.size());
        }
        assertArrayEquals(new byte[]{42}, Files.readAllBytes(new File(dst, "x").toPath()));
    }

    /** Cancel exactly when verification begins, after the original has been renamed. */
    private static final class CancellingServer implements RemoteStorage {
        final Tasks.Progress progress = new Tasks.Progress();
        final Map<String, Integer> files = new HashMap<>(Map.of("file", 1));
        boolean injectNewFile;

        @Override public List<Entry> list(List<String> path) {
            List<Entry> entries = new ArrayList<>();
            for (String name : files.keySet()) entries.add(new Entry(name, false, 1));
            return entries;
        }
        @Override public void download(List<String> path, OutputStream out) throws Exception {
            if (path.get(0).startsWith(".backup-")) {
                if (injectNewFile) files.put("file", 3);
                progress.cancelled.set(true);
            }
            Tasks.Progress.check();
            out.write(files.get(path.get(0)));
        }
        @Override public void upload(List<String> path, InputStream in, long size) throws Exception {
            Tasks.Progress.check();
            files.put(path.get(0), in.read());
        }
        @Override public void mkdir(List<String> path) { throw new AssertionError(); }
        @Override public void renameFile(List<String> path, List<String> target) throws Exception {
            Tasks.Progress.check();
            if (files.containsKey(target.get(0))) throw new IOException("Name already taken");
            Integer value = files.remove(path.get(0));
            if (value == null) throw new FileNotFoundException();
            files.put(target.get(0), value);
        }
        @Override public void deleteFile(List<String> path) throws Exception {
            Tasks.Progress.check();
            files.remove(path.get(0));
        }
    }

    @Test public void remoteCancellationRestoresOriginalAndRemovesStage() throws Exception {
        var server = new CancellingServer();
        cancelUpload(server);
        assertEquals(Map.of("file", 1), server.files);
    }

    @Test public void rollbackProtectsNewArrivalAndReportsTheBackupName() throws Exception {
        var server = new CancellingServer();
        server.injectNewFile = true;
        int saved = TransferLog.mode(context);
        IOException error;
        try {
            TransferLog.mode(context, TransferLog.ERRORS);
            error = cancelUpload(server);
        } finally { TransferLog.mode(context, saved); }
        assertEquals(2, server.files.size());
        assertEquals(Integer.valueOf(3), server.files.get("file"));
        String backup = server.files.keySet().stream().filter(n -> n.startsWith(".backup-")).findFirst().get();
        assertEquals(Integer.valueOf(1), server.files.get(backup));
        assertTrue(error.getMessage().contains(backup));
        var log = TransferLog.IO.submit(() -> TransferLog.entries(context)).get(10, TimeUnit.SECONDS)
                .rows().stream().filter(e -> e.id().equals(server.progress.logId)).findFirst().orElseThrow();
        assertEquals(TransferLog.PARTIAL, log.state());
        assertEquals("核对远程备份", log.stage());
        assertTrue(log.error().contains("原文件备份"));
        assertFalse(log.detail().contains(backup));
        assertFalse(log.detail().contains("Name already taken"));
    }

    private IOException cancelUpload(CancellingServer server) throws Exception {
        var uri = RemoteMount.attach(server, "mock", List.of());
        var mount = RemoteMount.get(uri);
        try {
            File src = new File(tmp, "file");
            Files.write(src.toPath(), new byte[]{2});
            var old = mount.list(uri).get(0);
            String version = mount.identity(old);
            var plan = new TransferPlan();
            plan.items.add(new TransferPlan.Item(FileStore.local(src), mount.stat(uri),
                    FileStore.ConflictPolicy.OVERWRITE, old, version));
            IOException failure = assertThrows(IOException.class, () -> server.progress.run(() -> store.executePlan(plan, false)));
            assertTrue(server.progress.cancelled.get());
            return failure;
        } finally { RemoteMount.close(mount.id); }
    }

    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        var f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(owner);
    }

    private interface PaneAction { void run(Object pane) throws Exception; }

    private void withLeft(ActivityScenario<MainActivity> screen, PaneAction action) {
        screen.onActivity(activity -> {
            try { action.run(field(activity, "left")); }
            catch (Exception e) { throw new AssertionError(e); }
        });
    }

    private static void call(Object pane, String method, Class<?>[] types, Object... args) throws Exception {
        var m = pane.getClass().getDeclaredMethod(method, types);
        m.setAccessible(true);
        m.invoke(pane, args);
    }

    private void navigate(ActivityScenario<MainActivity> screen, File target) {
        withLeft(screen, pane -> call(pane, "navigate", new Class<?>[]{FileStore.Node.class}, FileStore.local(target)));
    }

    private void awaitRows(ActivityScenario<MainActivity> screen, String... expected) throws Exception {
        AtomicReference<Set<String>> seen = new AtomicReference<>();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        do {
            withLeft(screen, pane -> {
                if ((boolean) field(pane, "resultsPending") || field(pane, "loading") != null) return;
                Set<String> actual = new HashSet<>();
                actual.add(((FileStore.Node) field(pane, "location")).name + "/");
                for (Object row : (List<?>) field(pane, "entries")) actual.add(((FileStore.Node) row).name);
                seen.set(actual);
            });
            if (Set.of(expected).equals(seen.get())) return;
            Thread.sleep(40);
        } while (System.nanoTime() < end);
        assertEquals(Set.of(expected), seen.get());
    }

    @Test public void backRevalidatesUnwatchedParent() throws Exception {
        File parent = new File(tmp, "parent"), child = new File(parent, "child");
        assertTrue(child.mkdirs());
        assertTrue(new File(parent, "before").createNewFile());
        try (var screen = ActivityScenario.launch(MainActivity.class)) {
            navigate(screen, parent);
            awaitRows(screen, "parent/", "child", "before");
            navigate(screen, child);
            awaitRows(screen, "child/");
            assertTrue(new File(parent, "after").createNewFile());
            withLeft(screen, pane -> call(pane, "back", new Class<?>[0]));
            awaitRows(screen, "parent/", "child", "before", "after");
        }
    }

    @Test public void resumeKeepsInFlightFilterWhenListingIsUnchanged() throws Exception {
        assertTrue(new File(tmp, "alpha").createNewFile());
        assertTrue(new File(tmp, "beta").createNewFile());
        try (var screen = ActivityScenario.launch(MainActivity.class)) {
            navigate(screen, tmp);
            awaitRows(screen, tmp.getName() + "/", "alpha", "beta");
            withLeft(screen, pane -> {
                var filter = pane.getClass().getDeclaredField("filter");
                filter.setAccessible(true);
                filter.set(pane, "/^alpha$");
                call(pane, "apply", new Class<?>[0]);
                assertEquals(true, field(pane, "resultsPending"));
                call(pane, "reload", new Class<?>[]{boolean.class, boolean.class, int.class}, false, true, 0);
            });
            awaitRows(screen, tmp.getName() + "/", "alpha");
        }
    }

    @Test public void observerDoesNotRebindAnUnchangedListButStillSeesNewFiles() throws Exception {
        assertTrue(new File(tmp, "first").createNewFile());
        try (var screen = ActivityScenario.launch(MainActivity.class)) {
            navigate(screen, tmp);
            awaitRows(screen, tmp.getName() + "/", "first");
            var changes = new java.util.concurrent.atomic.AtomicInteger();
            withLeft(screen, pane -> {
                var adapter = (android.widget.BaseAdapter) field(pane, "adapter");
                adapter.registerDataSetObserver(new android.database.DataSetObserver() {
                    @Override public void onChanged() { changes.incrementAndGet(); }
                });
                call(pane, "refreshExternal", new Class<?>[0]);
                assertNotNull(field(pane, "loading"));
            });
            awaitRows(screen, tmp.getName() + "/", "first");
            assertEquals(0, changes.get());
            assertTrue(new File(tmp, "second").createNewFile());
            awaitRows(screen, tmp.getName() + "/", "first", "second");
            assertTrue(changes.get() > 0);
        }
    }

    @Test public void noReplacePublishRetainsConcurrentFile() throws Exception {
        var stage = LocalMoveCommit.stage(tmp);
        Files.write(stage.file.toPath(), new byte[]{1});
        var dst = new File(tmp, "other");
        Files.write(dst.toPath(), new byte[]{2});
        String stamp = PropertyChecksums.regularIdentity(stage);
        assertThrows(IOException.class, () -> LocalMoveCommit.publish(stage, dst, stamp));
        assertArrayEquals(new byte[]{2}, Files.readAllBytes(dst.toPath()));
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(stage.file.toPath()));
    }

    @Test public void replacingAnEmptyTargetCannotTruncateTheNewObject() throws Exception {
        var empty = LocalMoveCommit.stage(tmp);
        Files.move(empty.file.toPath(), new File(tmp, "old").toPath());
        Files.write(empty.file.toPath(), new byte[]{7});
        assertThrows(IOException.class, () -> LocalMoveCommit.openEmpty(empty));
        assertArrayEquals(new byte[]{7}, Files.readAllBytes(empty.file.toPath()));
    }

    @Test public void failedShareCleansEarlierSessions() throws Exception {
        File first = new File(tmp, "ok"), absent = new File(tmp, "missing");
        assertTrue(first.createNewFile());
        File shared = new File(context.getCacheDir(), "shared");
        Set<String> before = new HashSet<>(Arrays.asList(Optional.ofNullable(shared.list()).orElse(new String[0])));
        assertThrows(IOException.class, () -> new ShareBatch(context).prepare(
                List.of(FileStore.local(first), FileStore.local(absent))));
        for (String child : Objects.requireNonNull(shared.list())) assertTrue(before.contains(child));
    }

    @Test public void historyIsBoundedInMemoryAndWhenSaved() {
        var history = new BrowserSession.History();
        for (int i = 0; i < 220; i++)
            history.push(FileStore.local(new File(tmp, "history-" + "a".repeat(135) + i)));
        assertEquals(128, history.size());
        var keys = BrowserSession.savedKeys(history);
        assertEquals(history.peek().key(), keys.get(0));
        assertTrue(keys.stream().mapToInt(String::length).sum() <= 16384);
    }
}
