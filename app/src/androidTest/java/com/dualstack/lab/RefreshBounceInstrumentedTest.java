package com.dualstack.lab;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.widget.TextView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.*;
import org.junit.*;
import org.junit.runner.RunWith;
import java.io.File;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class RefreshBounceInstrumentedTest {
    private Context context;
    private File work;
    private ActivityScenario<MainActivity> scenario;
    private MainActivity activity;
    private SwipeSelectListView list;
    private ElasticRefreshLayout panel;
    private long downTime;
    private float originX, originY, lastDistance;

    @Before public void setup() throws Exception {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        UiDevice device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        device.executeShellCommand("cmd appops set " + context.getPackageName() + " MANAGE_EXTERNAL_STORAGE allow");
        work = Files.createTempDirectory(context.getCacheDir().toPath(), "refresh-bounce-").toFile();
        for (int i = 0; i < 30; i++) Files.write(new File(work, "row" + i + ".ini").toPath(), new byte[]{65});
        context.getSharedPreferences("MainActivity", 0).edit().clear()
                .putString("left", work.getPath()).putString("right", work.getPath()).commit();
        scenario = ActivityScenario.launch(MainActivity.class);
        assertNotNull(device.wait(Until.findObject(By.text("row0.ini")), 15000));
        scenario.onActivity(value -> {
            activity = value;
            Object pane = get(value, "left");
            list = (SwipeSelectListView) get(pane, "list");
            panel = (ElasticRefreshLayout) get(pane, "refresh");
        });
        SystemClock.sleep(350);
    }

    @After public void cleanup() throws Exception {
        if (scenario != null) scenario.close();
        new FileStore(context).delete(FileStore.local(work));
        context.getSharedPreferences("MainActivity", 0).edit().clear().commit();
    }

    @Test public void accessibilityRefreshSelectsOnlyItsPaneAndIgnoresRepeatedClicks() {
        main(() -> {
            Object right = get(activity, "right");
            ElasticRefreshLayout refresh = (ElasticRefreshLayout) get(right, "refresh");
            Object left = get(activity, "left");
            int leftBefore = (int) get(left, "generation"), rightBefore = (int) get(right, "generation");
            assertTrue(refresh.performClick());
            assertSame(right, get(activity, "active"));
            assertEquals(leftBefore, (int) get(left, "generation"));
            assertTrue((int) get(right, "generation") > rightBefore);
            refresh.setRefreshing(true);
            assertFalse(refresh.performClick());
        });
    }

    @Test public void shortPullFollowsFingerAndDrawsOnlyItsOwnCurvedEdge() {
        int generation = generation();
        main(() -> {
            begin(); move(Ui.dp(context, 22));
            float first = ((View) list.getParent()).getTranslationY();
            move(Ui.dp(context, 50));
            assertTrue(first > 0f);
            assertTrue(((View) list.getParent()).getTranslationY() > first);
            assertEquals(((View) list.getParent()).getTranslationY(), edge(true).depth(), .5f);
            assertEquals(0f, edge(false).depth(), .5f);
            end(MotionEvent.ACTION_UP);
            assertEquals(0, flashAlpha(true));
        });
        assertRest();
        assertEquals("A short pull must not refresh", generation, generation());
    }

    @Test public void confirmedPullRefreshesWithoutSnappingToZeroAtRelease() {
        int generation = generation();
        main(() -> {
            begin(); move(Ui.dp(context, 180));
            float held = ((View) list.getParent()).getTranslationY();
            assertTrue(held >= Ui.dp(context, 64));
            assertEquals(0, flashAlpha(true));
            end(MotionEvent.ACTION_UP);
            assertEquals("Release starts at the held position", held, ((View) list.getParent()).getTranslationY(), 1f);
            assertEquals("Feedback must fade in from clear", 0, flashAlpha(true));
            assertEquals(0, flashAlpha(false));

            Bitmap frame = Bitmap.createBitmap(120, 240, Bitmap.Config.ARGB_8888);
            try {
                Canvas canvas = new Canvas(frame);
                canvas.scale((float) frame.getWidth() / panel.getWidth(), (float) frame.getHeight() / panel.getHeight());
                frame.eraseColor(Ui.SURFACE);
                panel.draw(canvas);
                int[] samples = new int[9];
                int offset = 0;
                for (int y : new int[]{48, 120, 192}) {
                    for (int x : new int[]{6, 60, 114}) samples[offset++] = frame.getPixel(x, y);
                }
                seekPulsePeak(true);
                int alpha = flashAlpha(true);
                assertTrue("The pulse must remain translucent", alpha > 0 && alpha < 230);
                assertEquals(0, flashAlpha(false));
                offset = 0;
                frame.eraseColor(Ui.SURFACE);
                panel.draw(canvas);
                for (int y : new int[]{48, 120, 192}) {
                    for (int x : new int[]{6, 60, 114}) {
                        int base = samples[offset++];
                        int expected = Ui.blend(base, Ui.SURFACE, alpha / 255f);
                        int actual = frame.getPixel(x, y);
                        assertEquals(Color.red(expected), Color.red(actual), 2);
                        assertEquals(Color.green(expected), Color.green(actual), 2);
                        assertEquals(Color.blue(expected), Color.blue(actual), 2);
                    }
                }
            } finally { frame.recycle(); }
        });
        assertRest();
        assertTrue("Release above threshold must refresh", generation() > generation);
    }

    @Test public void pullToRefreshActivatesThePulledPaneAndKeepsItsHeaderStable() throws Exception {
        File directory = Files.createTempDirectory(context.getCacheDir().toPath(), "refresh-right-").toFile();
        Files.write(new File(directory, "right-refresh.ini").toPath(), new byte[]{65});
        try {
            main(() -> navigate(get(activity, "right"), directory));
            UiDevice device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
            assertNotNull(device.wait(Until.findObject(By.text("right-refresh.ini")), 10000));
            device.waitForIdle();
            int[] initial = new int[2];
            String[] header = new String[2];

            main(() -> {
                Object left = get(activity, "left"), right = get(activity, "right");
                initial[0] = (int) get(left, "generation");
                initial[1] = (int) get(right, "generation");
                ElasticRefreshLayout target = refreshPanel(false);
                begin(target, .5f, 105);
                assertSame(left, get(activity, "active"));
                assertFalse("Touching the right pane alone must not move the shadows", leftShadowed());
                float distance = Ui.dp(context, 185);
                send(target, MotionEvent.ACTION_MOVE, distance);
                assertTrue("The left pane must gain the shadows while the right pane is pulled", leftShadowed());
                assertSame(right, get(activity, "active"));
                header[0] = text("title");
                header[1] = text("subtitle");
                assertEquals(directory.getPath() + "/", header[0]);
                assertTrue(topBackdropHeld());
                send(target, MotionEvent.ACTION_UP, distance);
                assertTrue(topBackdropHeld());
                assertSame(right, get(activity, "active"));
                assertEquals(header[0], text("title"));
                assertEquals(header[1], text("subtitle"));
                assertEquals(initial[1] + 1, get(right, "generation"));
            });
            assertRest();
            main(() -> {
                assertFalse(topBackdropHeld());
                assertSame(get(activity, "right"), get(activity, "active"));
                assertEquals(initial[0], get(get(activity, "left"), "generation"));
                assertEquals(header[0], text("title"));
                assertEquals(header[1], text("subtitle"));
                assertEquals(1f, (float) get(panes(), "leftShade"), .01f);

                begin(panel, .5f, 145);
                move(-Ui.dp(context, 48));
                assertSame(get(activity, "left"), get(activity, "active"));
                assertFalse("Scrolling the left pane must move the shadows back", leftShadowed());
                end(MotionEvent.ACTION_CANCEL);
            });
        } finally {
            new FileStore(context).delete(FileStore.local(directory));
        }
    }

    @Test public void pullClearsMoveResultsOnlyInTheRefreshedPane() throws Exception {
        FileStore store = new FileStore(context);
        File from = Files.createDirectory(new File(work, "source").toPath()).toFile();
        File file = Files.write(new File(from, "a-moved.ini").toPath(), new byte[]{65}).toFile();
        File folder = Files.createDirectory(new File(from, "a-folder").toPath()).toFile();
        File copy = Files.write(new File(from, "a-copy.ini").toPath(), new byte[]{66}).toFile();
        FileStore.Node source = FileStore.local(from);
        FileStore.Node destination = FileStore.local(work);
        List<FileStore.Node> moving = List.of(FileStore.local(file), FileStore.local(folder));
        List<FileStore.Node> copying = List.of(FileStore.local(copy));
        List<FileStore.Node> moved = store.copyAll(moving, destination, true);
        List<FileStore.Node> copied = store.copyAll(copying, destination, false);
        assertFalse(file.exists());
        assertFalse(folder.exists());
        assertTrue(new File(work, folder.getName()).isDirectory());
        assertArrayEquals(new byte[]{65}, Files.readAllBytes(new File(work, file.getName()).toPath()));
        String copiedPath = new File(work, copy.getName()).getPath();

        var publish = MainActivity.class.getDeclaredMethod("refreshTransferDirectories", Tasks.Transfer.class, List.class);
        publish.setAccessible(true);
        main(() -> {
            try {
                publish.invoke(activity, new Tasks.Transfer(moving, source, destination, false, true, true), moved);
                publish.invoke(activity, new Tasks.Transfer(copying, source, destination, false, true, false), copied);
            } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
            Map<?, ?> left = (Map<?, ?>) get(get(activity, "left"), "resultHighlights");
            Map<?, ?> right = (Map<?, ?>) get(get(activity, "right"), "resultHighlights");
            assertEquals(3, left.size());
            assertEquals(left, right);
            begin(); move(Ui.dp(context, 180)); end(MotionEvent.ACTION_UP);
            assertEquals(List.of(copiedPath), List.copyOf(left.keySet()));
            assertEquals(3, right.size());
        });
        assertRest();
    }

    @Test public void cancelledPullNeverRefreshesAndReturnsBothSurfacesToRest() {
        int generation = generation();
        main(() -> {
            begin(); move(Ui.dp(context, 200)); end(MotionEvent.ACTION_CANCEL);
            assertEquals(0, flashAlpha(true));
        });
        assertRest();
        assertEquals(generation, generation());
    }

    @Test public void liftingBelowThresholdAfterALongPullCancelsRefresh() {
        int previous = generation();
        main(() -> { begin(); move(Ui.dp(context, 180)); send(MotionEvent.ACTION_UP, Ui.dp(context, 16)); });
        assertRest();
        assertEquals(previous, generation());
    }

    @Test public void loadingFinishingUnderTheFingerDoesNotQueueAnotherRefresh() {
        int previous = generation();
        main(() -> {
            panel.setRefreshing(true);
            begin(); move(Ui.dp(context, 180));
            panel.setRefreshing(false);
            end(MotionEvent.ACTION_UP);
        });
        assertRest();
        assertEquals(previous, generation());
    }

    @Test public void navigationCancelsAnInFlightRebound() {
        main(() -> {
            begin(); move(Ui.dp(context, 180)); end(MotionEvent.ACTION_UP);
            seekPulsePeak(true);
            assertTrue(flashAlpha(true) > 0);
            navigate(get(activity, "left"), work);
            assertEquals(0f, ((View) list.getParent()).getTranslationY(), .1f);
            assertEquals(0, flashAlpha(true));
        });
        assertRest();
    }

    @Test public void catchingAReboundKeepsItsOffsetAndTappingDoesNotRefreshAgain() {
        int previous = generation();
        main(() -> {
            begin(); move(Ui.dp(context, 190)); end(MotionEvent.ACTION_UP);
            float held = edge(true).depth();
            assertTrue(held > Ui.dp(context, 56));
            begin();
            assertEquals(held, edge(true).depth(), 1f);
            move(-Ui.dp(context, 15));
            assertTrue(edge(true).depth() < held);
            end(MotionEvent.ACTION_UP);
        });
        assertRest();
        assertEquals(previous + 1, generation());
    }

    @Test public void disabledMotionReturnsImmediatelyAndStillRefreshes() {
        int previous = generation();
        main(() -> {
            var prefs = FileManagerSettings.prefs(context);
            boolean hadSetting = prefs.contains("animations"), original = prefs.getBoolean("animations", true);
            try {
                prefs.edit().putBoolean("animations", false).commit();
                Ui.configure(context);
                begin(); move(Ui.dp(context, 180)); end(MotionEvent.ACTION_UP);
                assertEquals(0f, edge(true).depth(), 0f);
                assertEquals(0, flashAlpha(true));
            } finally {
                var editor = prefs.edit();
                if (hadSetting) editor.putBoolean("animations", original); else editor.remove("animations");
                editor.commit();
                Ui.configure(context);
            }
        });
        assertEquals(previous + 1, generation());
    }

    @Test public void pullInArchiveReadsTheChangedZip() throws Exception {
        File zip = new File(work, "refresh.zip");
        writeZip(zip, "before.txt");
        android.content.Intent open = new android.content.Intent(context, ArchiveActivity.class);
        FileStore.local(zip).put(open);
        try (var archive = ActivityScenario.<ArchiveActivity>launch(open)) {
            var device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
            assertNotNull(device.wait(Until.findObject(By.text("before.txt")), 10000));
            writeZip(zip, "after-refresh.txt");
            int[] point = new int[3];
            archive.onActivity(a -> swipePoints((View) get(a, "refresh"), point));
            assertTrue(device.swipe(point[0], point[1], point[0], point[2], 40));
            assertNotNull(device.wait(Until.findObject(By.text("after-refresh.txt")), 10000));
        }
    }

    @Test public void installedAppsRefreshesEvenWhenSearchResultsAreEmpty() throws Exception {
        try (var apps = ActivityScenario.launch(InstalledAppsActivity.class)) {
            var device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
            boolean[] loaded = {false};
            long deadline = SystemClock.uptimeMillis() + 10000;
            do {
                apps.onActivity(a -> loaded[0] = !((ElasticRefreshLayout) get(a, "refresh")).isRefreshing());
                if (!loaded[0]) SystemClock.sleep(40);
            } while (!loaded[0] && SystemClock.uptimeMillis() < deadline);
            assertTrue(loaded[0]);
            int[] point = new int[3], initial = new int[1];
            apps.onActivity(a -> {
                ((android.widget.EditText) get(a, "query")).setText("no-such-app-fixture");
                assertEquals(View.VISIBLE, ((View) get(a, "empty")).getVisibility());
                swipePoints((View) get(a, "refresh"), point);
                initial[0] = (int) get(a, "generation");
            });
            assertTrue(device.swipe(point[0], point[1], point[0], point[2], 40));
            apps.onActivity(a -> assertEquals(initial[0] + 1, get(a, "generation")));
        }
    }

    private static void swipePoints(View view, int[] point) {
        int[] at = new int[2];
        view.getLocationOnScreen(at);
        point[0] = at[0] + view.getWidth() / 2;
        point[1] = at[1] + view.getHeight() / 6;
        point[2] = at[1] + view.getHeight() * 3 / 4;
    }

    private static void writeZip(File file, String name) throws Exception {
        try (var out = new java.util.zip.ZipOutputStream(Files.newOutputStream(file.toPath()))) {
            out.putNextEntry(new java.util.zip.ZipEntry(name));
            out.write(65);
            out.closeEntry();
        }
    }

    @Test public void pulledPaneShowsItsThemeColouredEdge() {
        main(() -> {
            begin(); move(Ui.dp(context, 100));
            assertTrue(edge(true).depth() > 0f);
        });
        SystemClock.sleep(160);
        try {
            File evidence = new File(context.getExternalFilesDir(null), "final-ui-evidence");
            assertTrue(evidence.isDirectory() || evidence.mkdirs());
            assertTrue(UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
                    .takeScreenshot(new File(evidence, "elastic-pull-curve.png")));
        } finally { main(() -> end(MotionEvent.ACTION_CANCEL)); }
        assertRest();
    }

    private void begin() {
        begin(.6f);
    }

    private void begin(float fractionX) {
        begin(panel, fractionX, 50);
    }

    private void begin(ElasticRefreshLayout target, float fractionX, int yDp) {
        int[] location = new int[2];
        target.getLocationOnScreen(location);
        originX = location[0] + target.getWidth() * fractionX;
        originY = location[1] + Ui.dp(context, yDp);
        downTime = SystemClock.uptimeMillis();
        send(target, MotionEvent.ACTION_DOWN, 0);
    }
    @Test public void visibleWaveFollowsTheFingerAcrossThePaneAndDisappearsAfterCancel() {
        main(() -> {
            begin(.18f);
            move(Ui.dp(context, 150));
            PullEdgeView edge = edge(true);
            int width = edge.getWidth();
            int y = Math.round(edge.depth() * .72f);
            assertTrue(y > 0);
            android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(width, edge.getHeight(),
                    android.graphics.Bitmap.Config.ARGB_8888);
            try {
                android.graphics.Canvas canvas = new android.graphics.Canvas(bitmap);
                edge.draw(canvas);
                assertTrue(android.graphics.Color.alpha(bitmap.getPixel(width / 4, y)) > 180);
                assertEquals(0, bitmap.getPixel(3 * width / 4, y));
                originX += width * .64f;
                move(Ui.dp(context, 150));
                bitmap.eraseColor(0);
                edge.draw(canvas);
                assertTrue(android.graphics.Color.alpha(bitmap.getPixel(3 * width / 4, y)) > 180);
                assertEquals(0, bitmap.getPixel(width / 4, y));
                end(MotionEvent.ACTION_CANCEL);
            } finally { bitmap.recycle(); }
        });
        assertRest();
    }
    private void move(float distance) { send(MotionEvent.ACTION_MOVE, distance); }
    private void end(int action) { send(action, lastDistance); }
    private void send(int action, float distance) { send(panel, action, distance); }
    private void send(ElasticRefreshLayout target, int action, float distance) {
        lastDistance = distance;
        int[] location = new int[2]; target.getLocationOnScreen(location);
        MotionEvent event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                originX, originY + distance, 0);
        event.offsetLocation(-location[0], -location[1]);
        target.dispatchTouchEvent(event); event.recycle();
    }
    private void assertRest() {
        SystemClock.sleep(800);
        main(() -> {
            assertEquals(0f, ((View) list.getParent()).getTranslationY(), .5f);
            assertEquals(0f, edge(true).depth(), .5f);
            assertEquals(0f, edge(false).depth(), .5f);
            assertEquals(0, flashAlpha(true));
            assertEquals(0, flashAlpha(false));
        });
    }
    private int generation() {
        int[] result = {0}; main(() -> result[0] = (Integer) get(get(activity, "left"), "generation")); return result[0];
    }
    private ElasticRefreshLayout refreshPanel(boolean left) {
        return (ElasticRefreshLayout) get(get(activity, left ? "left" : "right"), "refresh");
    }
    private PullEdgeView edge(boolean left) { return refreshPanel(left).edge; }
    private void seekPulsePeak(boolean left) {
        ValueAnimator animation = (ValueAnimator) get(refreshPanel(left), "flashFade");
        assertNotNull(animation);
        animation.setCurrentFraction(.25f);
    }
    private int flashAlpha(boolean left) { return ((Paint) get(refreshPanel(left), "flashPaint")).getAlpha(); }
    private String text(String field) { return ((TextView) get(activity, field)).getText().toString(); }
    private boolean topBackdropHeld() { return (boolean) get(get(get(activity, "chrome"), "topSample"), "scrolling"); }
    private Object panes() { return get(get(activity, "chrome"), "panes"); }
    private boolean leftShadowed() { return (boolean) get(panes(), "leftShadowed"); }
    private static void navigate(Object pane, File directory) {
        try {
            var method = pane.getClass().getDeclaredMethod("navigate", FileStore.Node.class);
            method.setAccessible(true);
            method.invoke(pane, FileStore.local(directory));
        } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }
    private static void main(Runnable task) { InstrumentationRegistry.getInstrumentation().runOnMainSync(task); }
    private static Object get(Object target, String name) {
        try { java.lang.reflect.Field field = target.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(target); }
        catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }
}
