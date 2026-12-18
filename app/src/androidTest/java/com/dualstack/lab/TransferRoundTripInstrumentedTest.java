package com.dualstack.lab;

import android.content.Context;
import android.os.Build;
import android.os.Environment;
import android.os.SystemClock;
import android.util.Log;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.*;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.*;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

/** Runs only in the test app's own external folder and with uniquely named downloads. */
@RunWith(AndroidJUnit4.class)
public class TransferRoundTripInstrumentedTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final FileStore store = new FileStore(context);
    private final File download = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
    private File folder, source, outside;
    private int mode;
    private final String name = "roundtrip-" + UUID.randomUUID() + ".mp4";

    @Before public void setup() throws Exception {
        mode = TransferLog.mode(context);
        Assume.assumeTrue(Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager());
        Assume.assumeTrue(download.isDirectory() && download.canWrite());
        TransferLog.mode(context, TransferLog.ALL);
        File external = context.getExternalFilesDir(null);
        assertNotNull(external);
        folder = Files.createTempDirectory(external.toPath(), "video-test-").toFile();
        File inner = new File(folder, "Telegram/Telegram Video");
        assertTrue(inner.mkdirs());
        source = new File(inner, name);
        outside = new File(download, name);
        assertFalse(outside.exists());
    }

    @After public void cleanup() throws Exception {
        try {
            TransferLog.mode(context, mode);
            RootAccess.setAutomatic(false);
            if (outside != null) Files.deleteIfExists(outside.toPath());
            if (folder != null) store.delete(FileStore.local(folder));
        } finally { RootAccess.setAutomatic(FileManagerSettings.prefs(context).getBoolean("root", true)); }
    }

    private TransferLog.Entry log(Tasks.Progress p) throws Exception {
        return TransferLog.IO.submit(() -> TransferLog.entries(context)).get(30, TimeUnit.SECONDS)
                .rows().stream().filter(e -> e.id().equals(p.logId)).findFirst().orElseThrow();
    }

    private byte[] write(long size) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[1024 * 1024];
        new Random(83).nextBytes(buf);
        try (FileOutputStream out = new FileOutputStream(source)) {
            for (long left = size; left > 0; left -= buf.length) {
                int n = (int)Math.min(left, buf.length);
                for (int i = 0; i < 8; i++) buf[i] = (byte)(left >>> (8 * i));
                out.write(buf, 0, n);
                digest.update(buf, 0, n);
            }
            out.getFD().sync();
        }
        return digest.digest();
    }

    private void move(File from, File to, byte[] expected, boolean root) throws Exception {
        long bytes = from.length();
        Tasks.Progress progress = new Tasks.Progress();
        long start = SystemClock.elapsedRealtime();
        List<FileStore.Node> result;
        long payloadDone = 0;
        var worker = Executors.newSingleThreadExecutor();
        try {
            var task = worker.submit(() -> progress.run(() -> store.copyAll(List.of(FileStore.local(from, root)),
                    FileStore.directory(to.getParentFile(), root), true, FileStore.ConflictPolicy.KEEP_BOTH, Set.of())));
            while (!task.isDone()) {
                if (payloadDone == 0 && progress.transferred.get() >= bytes) payloadDone = SystemClock.elapsedRealtime();
                SystemClock.sleep(20);
            }
            result = task.get();
        } finally { worker.shutdownNow(); }
        long elapsed = SystemClock.elapsedRealtime() - start;
        assertEquals(1, result.size());
        assertEquals(to, result.get(0).file);
        assertFalse(from.exists());
        assertEquals(bytes, to.length());
        TransferLog.Entry entry = log(progress);
        Log.i("TransferRoundTrip", (to.equals(outside) ? "app-to-download" : "download-to-app")
                + " root=" + root + " fileBytes=" + bytes + " copyBytes=" + progress.transferred.get()
                + " totalMs=" + elapsed + " postWriteMs=" + (payloadDone == 0 ? 0 : elapsed - (payloadDone - start))
                + " route=" + entry.routes());
        assertEquals(TransferLog.SUCCESS, entry.state());
        assertEquals(progress.transferred.get(), entry.bytes());
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = new FileInputStream(to)) {
            byte[] buffer = new byte[1024 * 1024];
            for (int n; (n = input.read(buffer)) != -1;) digest.update(buffer, 0, n);
        }
        assertArrayEquals(expected, digest.digest());
    }

    @Test public void downloadRoundTripPreservesFullContents() throws Exception {
        long bytes = Long.parseLong(InstrumentationRegistry.getArguments().getString("roundTripBytes", "8388645"));
        Assume.assumeTrue(bytes > 0 && bytes < (folder.getUsableSpace() - 512L * 1024 * 1024) / 2);
        boolean root = Boolean.parseBoolean(InstrumentationRegistry.getArguments().getString("roundTripRoot", "false"));
        RootAccess.setAutomatic(root);
        Assume.assumeTrue(!root || RootAccess.available());
        byte[] expected = write(bytes);
        move(source, outside, expected, root);
        move(outside, source, expected, root);
        assertEquals(List.of(name), Arrays.asList(source.getParentFile().list()));
    }

    @Test public void inaccessibleProfileDoesNotBreakPrimaryCopyAndMove() throws Exception {
        String user = InstrumentationRegistry.getArguments().getString("profileUser");
        Assume.assumeTrue("Requires an isolated secondary profile", user != null && user.matches("[1-9][0-9]*"));
        RootAccess.setAutomatic(true);
        Assume.assumeTrue(RootAccess.available());
        File path = new File("/storage/emulated/" + user);
        try {
            RootDirectoryReader.stat(path.getAbsolutePath(), "%d:%i", true);
            Assume.assumeTrue("Profile is accessible on this emulator", false);
        } catch (IOException unavailable) { /* Profile is intentionally inaccessible. */ }
        byte[] expected = write(65539);
        Tasks.Progress failed = new Tasks.Progress();
        assertThrows(IOException.class, () -> failed.run(() -> store.copyAll(List.of(FileStore.local(source)),
                FileStore.directory(path, true), true)));
        assertTrue(source.isFile());
        TransferLog.Entry entry = log(failed);
        assertEquals(TransferLog.FAILED, entry.state());
        assertFalse(entry.error().isEmpty());
        assertTrue(entry.target().contains(path.getPath()));
        Tasks.Progress copy = new Tasks.Progress();
        copy.run(() -> store.copyAll(List.of(FileStore.local(source)), FileStore.directory(download, true), false));
        assertEquals(TransferLog.SUCCESS, log(copy).state());
        assertArrayEquals(Files.readAllBytes(source.toPath()), Files.readAllBytes(outside.toPath()));
        Files.delete(outside.toPath());
        move(source, outside, expected, true);
    }
}
