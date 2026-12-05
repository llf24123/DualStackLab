package com.dualstack.lab;

import android.content.Context;
import android.content.Intent;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.PixelCopy;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.widget.VideoView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.lifecycle.Lifecycle;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;
import java.io.FileOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class MediaPlaybackInstrumentedTest {
    // Check both decoder output and the composed display: an opaque View background can hide a valid surface.
    @Test public void mp4PreviewRendersMovingFrames() throws Exception {
        Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File video = File.createTempFile("preview-", ".mp4", app.getCacheDir());
        try (var input = InstrumentationRegistry.getInstrumentation().getContext().getAssets().open("video-motion.mp4");
             var output = new FileOutputStream(video)) { FileStore.pump(input, output); }
        try { assertPlayback(FileStore.local(video)); } finally { video.delete(); }
    }
    @Test public void mp4InsideZipRendersMovingFrames() throws Exception {
        Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File archive = File.createTempFile("preview-", ".zip", app.getCacheDir());
        try (var input = InstrumentationRegistry.getInstrumentation().getContext().getAssets().open("video-motion.mp4");
             var output = new ZipOutputStream(new FileOutputStream(archive))) {
            output.putNextEntry(new ZipEntry("nested/video.mp4")); FileStore.pump(input, output); output.closeEntry();
        }
        try { assertPlayback(FileStore.archiveNode(FileStore.local(archive), "nested/video.mp4", false, 0, 0)); }
        finally { archive.delete(); }
    }

    @Test public void fullscreenDoesNotRecreatePlayerAndRestoresPausedSpeedSelection() throws Exception {
        File video = motionVideo();
        try (var screen = ActivityScenario.<PreviewActivity>launch(videoIntent(video))) {
            await(screen, activity -> player(activity) != null && player(activity).isPlaying(), "Video never started");
            clickControl(screen, "play");
            await(screen, activity -> !player(activity).isPlaying(), "Pause did not take effect");
            screen.onActivity(activity -> {
                assertEquals(View.GONE, value(activity, "status", View.class).getVisibility());
                assertEquals(View.VISIBLE, value(activity, "toolbar", View.class).getVisibility());
            });
            chooseRate(screen, "3×", 8);
            VideoView[] original = new VideoView[1];
            MediaPlayer[] originalEngine = new MediaPlayer[1];
            int position = position(screen);
            screen.onActivity(activity -> {
                original[0] = player(activity);
                originalEngine[0] = value(controls(activity), "engine", MediaPlayer.class);
                assertFalse("Changing speed started a paused video", original[0].isPlaying());
            });
            clickControl(screen, "fullscreen");
            if (android.os.Build.VERSION.SDK_INT >= 30) await(screen, activity -> {
                var insets = player(activity).getRootWindowInsets();
                return insets != null && !insets.isVisible(WindowInsets.Type.statusBars())
                        && !insets.isVisible(WindowInsets.Type.navigationBars());
            }, "Fullscreen system bars stayed visible");
            screen.onActivity(activity -> {
                assertSame(original[0], player(activity));
                assertSame(originalEngine[0], value(controls(activity), "engine", MediaPlayer.class));
                assertEquals(position, original[0].getCurrentPosition(), 250);
                assertEquals(View.GONE, value(activity, "toolbar", View.class).getVisibility());
            });
            screen.recreate();
            assertPreparedAndPaused(screen);
            screen.onActivity(activity -> {
                assertEquals(View.GONE, value(activity, "toolbar", View.class).getVisibility());
                assertEquals(3f, controls(activity).selectedSpeed(), .01f);
                activity.getOnBackPressedDispatcher().onBackPressed();
                assertFalse(player(activity).isPlaying());
                assertEquals(View.VISIBLE, value(activity, "toolbar", View.class).getVisibility());
                assertEquals(View.GONE, value(activity, "status", View.class).getVisibility());
            });
            clickControl(screen, "play");
            await(screen, activity -> playbackSpeed(activity) == 3f, "Selected rate was not applied after starting");
        } finally { video.delete(); }
    }

    @Test public void seekableDocumentPlaysWithoutStagingAndResumesAtSavedSpeed() throws Exception {
        var instrumentation = InstrumentationRegistry.getInstrumentation();
        Context app = instrumentation.getTargetContext();
        var root = android.net.Uri.parse(BatchCopyInstrumentedTest.grantFixture(app).getString("uri"));
        var seed = new android.os.Bundle();
        seed.putString("name", "resume-preview.mp4");
        try (var input = instrumentation.getContext().getAssets().open("video-rate-audio.mp4")) {
            seed.putByteArray("bytes", input.readAllBytes());
        }
        var resolver = app.getContentResolver();
        var provider = android.net.Uri.parse("content://" + CountingDocumentsProvider.AUTHORITY);
        var uri = android.provider.DocumentsContract.buildDocumentUriUsingTree(root,
                resolver.call(provider, "seed", null, seed).getString("id"));
        var intent = new Intent(app, PreviewActivity.class).putExtra("kind", "video");
        new FileStore(app).document(uri).put(intent);
        var device = androidx.test.uiautomator.UiDevice.getInstance(instrumentation);
        try (var screen = ActivityScenario.<PreviewActivity>launch(intent)) {
            await(screen, activity -> player(activity) != null && player(activity).isPlaying(), "Document did not play");
            screen.onActivity(activity -> assertNull(value(activity, "file", File.class)));
            chooseRate(screen, "1.5×", 4);
            screen.onActivity(activity -> player(activity).seekTo(6800));
            await(screen, activity -> player(activity).getCurrentPosition() >= 6700, "Seek did not complete");
        }
        try (var screen = ActivityScenario.<PreviewActivity>launch(intent)) {
            var resume = androidx.test.uiautomator.By.text("继续播放");
            assertTrue(device.wait(androidx.test.uiautomator.Until.hasObject(resume), 5000));
            screen.onActivity(activity -> assertFalse(player(activity).isPlaying()));
            screen.recreate();
            var action = device.wait(androidx.test.uiautomator.Until.findObject(resume), 5000);
            assertNotNull(action);
            action.click();
            await(screen, activity -> player(activity).isPlaying() && playbackSpeed(activity) == 1.5f
                    && player(activity).getCurrentPosition() >= 6700, "Saved position and rate were not restored");
        }
        try (var screen = ActivityScenario.<PreviewActivity>launch(intent)) {
            var restart = device.wait(androidx.test.uiautomator.Until.findObject(androidx.test.uiautomator.By.text("从头播放")), 5000);
            assertNotNull(restart);
            restart.click();
            await(screen, activity -> player(activity).isPlaying() && playbackSpeed(activity) == 1f
                    && player(activity).getCurrentPosition() < 3000, "Restart did not clear the saved position and rate");
        }
    }

    @Test public void longPressBoostEndsOnReleaseAndCancellation() throws Exception {
        File video = motionVideo();
        try (var screen = ActivityScenario.<PreviewActivity>launch(videoIntent(video))) {
            await(screen, activity -> player(activity) != null && player(activity).isPlaying(), "Video never started");
            chooseRate(screen, "0.75×", 1);
            await(screen, activity -> playbackSpeed(activity) == .75f, "Selected slow rate was not applied");
            for (int end : new int[]{MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL}) {
                if (end == MotionEvent.ACTION_CANCEL) clickControl(screen, "fullscreen");
                long start = SystemClock.uptimeMillis();
                dispatchVideoTouch(screen, start, MotionEvent.ACTION_DOWN);
                await(screen, activity -> playbackSpeed(activity) == 3f, "Holding the video did not boost speed");
                screen.onActivity(activity -> {
                    var badge = value(controls(activity), "boost", android.widget.TextView.class);
                    assertEquals(View.VISIBLE, badge.getVisibility());
                    assertEquals("3× 倍速播放", badge.getText().toString());
                });
                dispatchVideoTouch(screen, start, end);
                await(screen, activity -> playbackSpeed(activity) == .75f, "Ending the gesture did not restore the selected rate");
                screen.onActivity(activity -> {
                    assertTrue(player(activity).isPlaying());
                    assertEquals(View.GONE, value(controls(activity), "boost", View.class).getVisibility());
                });
            }
            screen.onActivity(activity -> {
                assertEquals(View.GONE, controls(activity).getVisibility());
                player(activity).performClick();
                assertEquals(View.VISIBLE, controls(activity).getVisibility());
            });
        } finally { video.delete(); }
    }

    private static void dispatchVideoTouch(ActivityScenario<PreviewActivity> screen, long start, int action) {
        screen.onActivity(activity -> {
            VideoView video = player(activity);
            MotionEvent event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                    video.getWidth() / 2f, video.getHeight() / 2f, 0);
            try { assertTrue(video.dispatchTouchEvent(event)); } finally { event.recycle(); }
        });
    }

    private static File motionVideo() throws Exception {
        Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File video = File.createTempFile("video-controls-", ".mp4", app.getCacheDir());
        try (var in = InstrumentationRegistry.getInstrumentation().getContext().getAssets().open("video-rate-audio.mp4");
             var out = new FileOutputStream(video)) { FileStore.pump(in, out); }
        return video;
    }

    private static Intent videoIntent(File video) {
        Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Intent intent = new Intent(app, PreviewActivity.class).putExtra("kind", "video");
        FileStore.local(video).put(intent);
        return intent;
    }

    private static void clickControl(ActivityScenario<PreviewActivity> screen, String name) {
        screen.onActivity(activity -> assertTrue(value(controls(activity), name, View.class).performClick()));
    }

    private static void chooseRate(ActivityScenario<PreviewActivity> screen, String label, int option) {
        clickControl(screen, "speed");
        screen.onActivity(activity -> {
            var items = value(controls(activity), "speedMenu", AlertDialog.class).getListView();
            assertEquals(label, items.getItemAtPosition(option));
            assertTrue(items.performItemClick(null, option, items.getItemIdAtPosition(option)));
        });
    }

    private static void await(ActivityScenario<PreviewActivity> screen, Predicate<PreviewActivity> condition, String message) throws Exception {
        long deadline = SystemClock.uptimeMillis() + 5000;
        AtomicBoolean result = new AtomicBoolean();
        do {
            screen.onActivity(activity -> result.set(condition.test(activity)));
            if (result.get()) return;
            Thread.sleep(30);
        } while (SystemClock.uptimeMillis() < deadline);
        fail(message);
    }

    private static float playbackSpeed(PreviewActivity activity) {
        return value(controls(activity), "engine", MediaPlayer.class).getPlaybackParams().getSpeed();
    }

    private static VideoControls controls(PreviewActivity activity) { return value(activity, "videoControls", VideoControls.class); }

    private static <T> T value(Object target, String name, Class<T> type) {
        try {
            var field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return type.cast(field.get(target));
        } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
    }
    static void assertPlayback(FileStore.Node source) throws Exception {
        Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        InstrumentationRegistry.getInstrumentation().getUiAutomation();
        Intent intent = new Intent(app, PreviewActivity.class).putExtra("kind", "video");
        source.put(intent);
        try (ActivityScenario<PreviewActivity> scenario = ActivityScenario.launch(intent)) {
            long deadline = SystemClock.uptimeMillis() + 10000;
            boolean started = false;
            while (SystemClock.uptimeMillis() < deadline && !started) {
                AtomicBoolean ready = new AtomicBoolean();
                scenario.onActivity(activity -> {
                    try {
                        var field = PreviewActivity.class.getDeclaredField("player"); field.setAccessible(true);
                        VideoView view = (VideoView) field.get(activity);
                        ready.set(view != null && view.isPlaying() && view.getCurrentPosition() >= 400);
                    } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
                });
                started = ready.get(); if (!started) Thread.sleep(50);
            }
            assertTrue("MP4 playback did not start", started);
            Bitmap decoded = captureSurface(scenario);
            try { assertTrue("MP4 decoder surface is black", visible(decoded)); } finally { decoded.recycle(); }
            Bitmap first = capture(scenario); Thread.sleep(450); Bitmap second = capture(scenario);
            try {
                try (var output = new FileOutputStream(new File(app.getExternalFilesDir(null), "mp4-preview-frame.png"))) {
                    first.compress(Bitmap.CompressFormat.PNG, 100, output);
                }
                assertTrue("MP4 composed display is black", visible(first));
                assertTrue("MP4 playback frame did not advance", differs(first, second));
            } finally { first.recycle(); second.recycle(); }
            int pausedAt = position(scenario);
            scenario.moveToState(Lifecycle.State.STARTED);
            Thread.sleep(300);
            scenario.moveToState(Lifecycle.State.RESUMED);
            long resumeDeadline = SystemClock.uptimeMillis() + 5000;
            while (SystemClock.uptimeMillis() < resumeDeadline && position(scenario) <= pausedAt) Thread.sleep(50);
            assertTrue("MP4 stayed paused after returning to the preview", position(scenario) > pausedAt);
            scenario.onActivity(activity -> player(activity).pause());
            scenario.moveToState(Lifecycle.State.CREATED);
            scenario.moveToState(Lifecycle.State.RESUMED);
            assertPreparedAndPaused(scenario);
            scenario.recreate();
            assertPreparedAndPaused(scenario);
        }
    }
    private static Bitmap capture(ActivityScenario<PreviewActivity> scenario) throws Exception {
        var automation = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        var window = automation.getRootInActiveWindow();
        long deadline = SystemClock.uptimeMillis() + 3000;
        while (window == null && SystemClock.uptimeMillis() < deadline) {
            Thread.sleep(50); window = automation.getRootInActiveWindow();
        }
        assertNotNull("No active preview window", window);
        assertEquals("Unexpected window covering preview", "com.dualstack.lab", window.getPackageName().toString());
        int[] bounds = new int[4];
        scenario.onActivity(activity -> {
            try {
                var field = PreviewActivity.class.getDeclaredField("player"); field.setAccessible(true);
                VideoView view = (VideoView) field.get(activity);
                view.getLocationOnScreen(bounds); bounds[2] = view.getWidth(); bounds[3] = view.getHeight();
            } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
        });
        Bitmap screen = InstrumentationRegistry.getInstrumentation().getUiAutomation().takeScreenshot();
        assertNotNull("Unable to capture composed display", screen);
        try {
            return Bitmap.createBitmap(screen, bounds[0] + bounds[2] / 4, bounds[1] + bounds[3] / 4,
                    bounds[2] / 2, bounds[3] / 2);
        } finally { screen.recycle(); }
    }
    private static Bitmap captureSurface(ActivityScenario<PreviewActivity> scenario) throws Exception {
        AtomicReference<Bitmap> resultBitmap = new AtomicReference<>();
        AtomicInteger result = new AtomicInteger(-1); CountDownLatch copied = new CountDownLatch(1);
        scenario.onActivity(activity -> {
            try {
                var field = PreviewActivity.class.getDeclaredField("player"); field.setAccessible(true);
                VideoView view = (VideoView) field.get(activity);
                Bitmap bitmap = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
                resultBitmap.set(bitmap);
                PixelCopy.request(view.getHolder().getSurface(), bitmap, code -> { result.set(code); copied.countDown(); },
                        new Handler(Looper.getMainLooper()));
            } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
        });
        assertTrue("Timed out capturing MP4 frame", copied.await(5, TimeUnit.SECONDS));
        assertEquals(PixelCopy.SUCCESS, result.get()); return resultBitmap.get();
    }
    private static int position(ActivityScenario<PreviewActivity> scenario) {
        AtomicInteger result = new AtomicInteger(-1);
        scenario.onActivity(activity -> {
            try {
                var field = PreviewActivity.class.getDeclaredField("player"); field.setAccessible(true);
                VideoView view = (VideoView) field.get(activity);
                if (view != null) result.set(view.getCurrentPosition());
            } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
        });
        return result.get();
    }
    private static VideoView player(PreviewActivity activity) {
        try {
            var field = PreviewActivity.class.getDeclaredField("player"); field.setAccessible(true);
            return (VideoView) field.get(activity);
        } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
    }
    private static void assertPreparedAndPaused(ActivityScenario<PreviewActivity> scenario) throws Exception {
        long deadline = SystemClock.uptimeMillis() + 5000;
        AtomicBoolean prepared = new AtomicBoolean();
        while (!prepared.get() && SystemClock.uptimeMillis() < deadline) {
            scenario.onActivity(activity -> {
                VideoView view = player(activity); prepared.set(view != null && view.getDuration() > 0);
            });
            if (!prepared.get()) Thread.sleep(50);
        }
        assertTrue("MP4 was not prepared after returning", prepared.get());
        Thread.sleep(300);
        scenario.onActivity(activity -> assertFalse("Manually paused video unexpectedly resumed", player(activity).isPlaying()));
    }
    private static boolean visible(Bitmap bitmap) {
        int cx = bitmap.getWidth() / 2, cy = bitmap.getHeight() / 2, count = 0;
        for (int y = cy - bitmap.getHeight() / 4; y < cy + bitmap.getHeight() / 4; y += 5)
            for (int x = cx - bitmap.getWidth() / 4; x < cx + bitmap.getWidth() / 4; x += 5)
                if ((bitmap.getPixel(x, y) & 0x00ffffff) != 0) count++;
        return count > 10;
    }
    private static boolean differs(Bitmap a, Bitmap b) {
        long total = 0;
        for (int y = 0; y < a.getHeight(); y += 8) for (int x = 0; x < a.getWidth(); x += 8) {
            int first = a.getPixel(x, y), second = b.getPixel(x, y);
            total += Math.abs(((first >> 16) & 255) - ((second >> 16) & 255));
            total += Math.abs(((first >> 8) & 255) - ((second >> 8) & 255));
            total += Math.abs((first & 255) - (second & 255));
        }
        return total > 1000;
    }
}
