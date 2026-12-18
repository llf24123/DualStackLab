package com.dualstack.lab;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.widget.Button;
import android.widget.EditText;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class RemoteDownloadInstrumentedTest {
    private static final String NAME = "download.bin";
    private static final byte[] PAYLOAD = {1, 2, 3, 4};
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final Uri control = Uri.parse("content://" + CountingDocumentsProvider.AUTHORITY);
    private Uri destination;

    @Before public void reserveDocument() throws Exception {
        Uri root = Uri.parse(BatchCopyInstrumentedTest.grantFixture(context).getString("uri"));
        destination = DocumentsContract.createDocument(context.getContentResolver(), root, "application/octet-stream", NAME);
        assertNotNull(destination);
    }

    @Test public void downloadPublishesVerifiedBytesAndPreservesAnOccupiedDestination() throws Exception {
        var log = loggedDownload(false);
        assertEquals(TransferLog.SUCCESS, log.state());
        assertEquals(PAYLOAD.length, log.bytes());
        try (InputStream in = context.getContentResolver().openInputStream(destination)) {
            assertArrayEquals(PAYLOAD, FileStore.readBytes(in, 8));
        }
        assertThrows(IOException.class, () -> receive(false));
        assertTrue(destinationExists());
    }

    @Test public void networkFailureRetainsReservedDocument() throws Exception {
        assertThrows(RemoteDownload.RetainedDestination.class, () -> receive(true));
        assertTrue(destinationExists());
    }

    @Test public void corruptedDestinationIsDetectedAndRetained() throws Exception {
        Bundle config = new Bundle();
        config.putString("corruptWriteName", NAME);
        context.getContentResolver().call(control, "configure", null, config);
        var log = loggedDownload(true);
        assertEquals(TransferLog.PARTIAL, log.state());
        assertEquals("校验下载文件", log.stage());
        assertEquals(PAYLOAD.length, log.bytes());
        assertTrue(log.error().contains("已保留下载目标"));
        assertTrue(destinationExists());
    }

    private TransferLog.Entry loggedDownload(boolean corrupted) throws Exception {
        int saved = TransferLog.mode(context);
        var progress = new Tasks.Progress();
        try {
            TransferLog.mode(context, TransferLog.ALL);
            Tasks.Job<Boolean> download = () -> TransferLog.network(context, "下载", () -> {
                TransferLog.networkFile(NAME, 0, 1);
                receive(false);
                return true;
            });
            if (corrupted) {
                var failure = assertThrows(RemoteDownload.RetainedDestination.class, () -> progress.run(download));
                assertTrue(failure.getMessage(), failure.getMessage().contains("校验失败"));
            } else progress.run(download);
            return TransferLog.IO.submit(() -> TransferLog.entries(context)).get(10, TimeUnit.SECONDS)
                    .rows().stream().filter(e -> e.id().equals(progress.logId)).findFirst().orElseThrow();
        } finally { TransferLog.mode(context, saved); }
    }

    @Test public void stoppingWhileCheckingTheDestinationClosesTheBlockedRead() throws Exception {
        var meter = new Tasks.Progress();
        var worker = Tasks.IO.submit(() -> meter.run(() -> {
            receive(() -> {
                Bundle config = new Bundle();
                config.putString("blockReadName", NAME);
                context.getContentResolver().call(control, "configure", null, config);
            });
            return null;
        }));
        try {
            long end = android.os.SystemClock.uptimeMillis() + 8000;
            while (!readIsBlocked() && android.os.SystemClock.uptimeMillis() < end)
                android.os.SystemClock.sleep(30);
            assertTrue("The worker must reach the provider pipe", readIsBlocked());
            meter.cancelled.set(true);
            Tasks.CONTROL.execute(meter::abortActive);
            var cancelled = assertThrows(ExecutionException.class, () -> worker.get(3, TimeUnit.SECONDS));
            assertTrue(cancelled.getCause() instanceof RemoteDownload.RetainedDestination);
            assertTrue(destinationExists());
            try (InputStream in = context.getContentResolver().openInputStream(destination)) {
                assertNotNull(in);
                assertEquals(-1, in.read());
            }
        } finally {
            context.getContentResolver().call(control, "releaseRead", null, null);
        }
    }

    private boolean readIsBlocked() {
        return context.getContentResolver().call(control, "readState", null, null).getBoolean("prefixWritten");
    }

    @Test public void recreatedScreenKeepsPendingPickerResultAndCanDiscardIt() throws Exception {
        var device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        try (var scenario = ActivityScenario.launch(RemoteStorageActivity.class)) {
            restorePickerResult(scenario, "ftp://127.0.0.1", NAME, PAYLOAD.length);
            assertTrue(device.wait(Until.hasObject(By.textContains("待下载 · " + NAME)), 6000));
            scenario.recreate();
            assertTrue(device.wait(Until.hasObject(By.textContains("待下载 · " + NAME)), 6000));
            var cancel = device.wait(Until.findObject(By.text("放弃待下载文件")), 6000);
            assertNotNull(cancel);
            cancel.click();
            assertTrue(device.wait(Until.gone(By.textContains("待下载 · " + NAME)), 6000));
            assertTrue(destinationExists());
        }
    }

    @Test public void reconnectsAndDownloadsToTheOriginalPickedDocument() throws Exception {
        String endpoint = InstrumentationRegistry.getArguments().getString("ftpEndpoint");
        Assume.assumeNotNull(endpoint);
        var device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        try (var scenario = ActivityScenario.launch(RemoteStorageActivity.class)) {
            var previous = new HashMap<String, String>();
            List<String> keys = List.of("name", "endpoint", "account", "fingerprint");
            scenario.onActivity(screen -> keys.forEach(key -> previous.put(key, screen.getPreferences(0).getString(key, null))));
            try {
                restorePickerResult(scenario, endpoint, "fixture.txt", 7);
                var password = field("password");
                var connect = field("connect");
                var phase = field("phase");
                scenario.onActivity(screen -> {
                    try {
                        ((EditText) password.get(screen)).setText("fixture-password");
                        assertTrue(((Button) connect.get(screen)).performClick());
                    } catch (IllegalAccessException error) { throw new AssertionError(error); }
                });
                RemoteStorageInstrumentedTest.awaitFixtureRow(scenario, device);
                boolean[] done = {false};
                for (int i = 0; i < 80 && !done[0]; i++) {
                    scenario.onActivity(screen -> {
                        try { done[0] = ((String) phase.get(screen)).isEmpty(); }
                        catch (IllegalAccessException error) { throw new AssertionError(error); }
                    });
                    if (!done[0]) Thread.sleep(100);
                }
                assertTrue("Download did not finish", done[0]);
                try (InputStream in = context.getContentResolver().openInputStream(destination)) {
                    assertArrayEquals("fixture".getBytes(StandardCharsets.UTF_8), FileStore.readBytes(in, 8));
                }
            } finally {
                scenario.onActivity(screen -> {
                    var edit = screen.getPreferences(0).edit();
                    previous.forEach(edit::putString);
                    edit.commit();
                });
            }
        }
    }

    @Test public void reconnectUploadsPickedDocumentToItsOriginalSubdirectory() throws Exception {
        String endpoint = InstrumentationRegistry.getArguments().getString("ftpEndpoint");
        Assume.assumeNotNull(endpoint);
        String folder = "resume-" + java.util.UUID.randomUUID();
        try (var server = RemoteStorage.connect(endpoint, "fixture", "fixture-password", "")) {
            server.mkdir(List.of(folder));
            try (OutputStream out = context.getContentResolver().openOutputStream(destination, "wt")) {
                out.write(PAYLOAD);
            }
            try (var scenario = ActivityScenario.launch(RemoteStorageActivity.class)) {
                Object profile = record("Profile", new Class<?>[]{String.class, String.class, String.class, String.class},
                        "测试服务", endpoint, "fixture", "");
                Object picker = record("UploadRequest", new Class<?>[]{profile.getClass(), boolean.class, List.class, List.class},
                        profile, false, List.of(folder), List.of());
                var pending = field("pendingUpload");
                var prefs = context.getSharedPreferences("RemoteStorageActivity", 0);
                var previous = new HashMap<String, String>();
                for (String key : List.of("name", "endpoint", "account", "fingerprint")) previous.put(key, prefs.getString(key, null));
                try {
                    scenario.onActivity(a -> {
                        try { pending.set(a, picker); } catch (IllegalAccessException e) { throw new AssertionError(e); }
                    });
                    scenario.recreate();
                    scenario.onActivity(a -> a.onActivityResult(1, Activity.RESULT_OK, new Intent().setData(destination)));
                    scenario.recreate();
                    var password = field("password"); var connect = field("connect");
                    scenario.onActivity(a -> {
                        try {
                            EditText input = (EditText) password.get(a);
                            assertEquals("", input.getText().toString());
                            input.setText("fixture-password");
                            ((Button) connect.get(a)).performClick();
                        } catch (IllegalAccessException e) { throw new AssertionError(e); }
                    });
                    var device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
                    assertTrue(device.wait(Until.hasObject(By.text(NAME)), 15000));
                    var bytes = new ByteArrayOutputStream();
                    server.download(List.of(folder, NAME), bytes);
                    assertArrayEquals(PAYLOAD, bytes.toByteArray());
                } finally {
                    var edit = prefs.edit(); previous.forEach(edit::putString); edit.commit();
                }
            }
        }
    }

    private void restorePickerResult(ActivityScenario<RemoteStorageActivity> scenario, String endpoint,
                                     String name, long size) throws Exception {
        Object profile = record("Profile", new Class<?>[]{String.class, String.class, String.class, String.class},
                "测试服务", endpoint, "fixture", "");
        Object file = record("RemoteFile", new Class<?>[]{List.class, RemoteStorage.Entry.class},
                List.of(name), new RemoteStorage.Entry(name, false, size));
        Object request = record("DownloadRequest", new Class<?>[]{profile.getClass(), boolean.class, file.getClass(), Uri.class},
                profile, false, file, null);
        var pending = field("pendingDownload");
        scenario.onActivity(screen -> {
            try { pending.set(screen, request); }
            catch (IllegalAccessException error) { throw new AssertionError(error); }
        });
        scenario.recreate();
        scenario.onActivity(screen -> screen.onActivityResult(2, Activity.RESULT_OK, new Intent().setData(destination)));
    }

    private static java.lang.reflect.Field field(String name) throws Exception {
        var field = RemoteStorageActivity.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private boolean destinationExists() {
        return context.getContentResolver().call(control, "stats", null, null).getStringArrayList("paths").contains(NAME);
    }

    private static Object record(String name, Class<?>[] types, Object... values) throws Exception {
        var type = Class.forName(RemoteStorageActivity.class.getName() + "$" + name);
        var constructor = type.getDeclaredConstructor(types);
        constructor.setAccessible(true);
        return constructor.newInstance(values);
    }

    private void receive(boolean interrupted) throws Exception {
        receive(() -> { if (interrupted) throw new IOException("fixture transfer interrupted"); });
    }

    private void receive(Tasks.Progress.Cleanup afterDownload) throws Exception {
        RemoteStorage client = new RemoteStorage() {
            @Override public List<Entry> list(List<String> path) { throw new UnsupportedOperationException(); }
            @Override public void download(List<String> path, OutputStream target) throws IOException {
                target.write(PAYLOAD);
                Tasks.Progress.bytes(PAYLOAD.length);
                afterDownload.run();
            }
            @Override public void upload(List<String> path, InputStream source, long size) { throw new UnsupportedOperationException(); }
            @Override public void mkdir(List<String> path) { throw new UnsupportedOperationException(); }
            @Override public void renameFile(List<String> path, List<String> target) { throw new UnsupportedOperationException(); }
            @Override public void deleteFile(List<String> path) { throw new UnsupportedOperationException(); }
        };
        RemoteDownload.receive(context, client, List.of(NAME), new RemoteStorage.Entry(NAME, false, PAYLOAD.length), destination);
    }
}
