package com.dualstack.lab;

import android.content.Context;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.*;
import org.junit.*;
import org.junit.runner.RunWith;
import java.io.File;
import java.nio.file.Files;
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
            end(MotionEvent.ACTION_UP);
            assertEquals("Release starts at the held position", held, ((View) list.getParent()).getTranslationY(), 1f);
        });
        assertRest();
        assertTrue("Release above threshold must refresh", generation() > generation);
    }

    @Test public void cancelledPullNeverRefreshesAndReturnsBothSurfacesToRest() {
        int generation = generation();
        main(() -> { begin(); move(Ui.dp(context, 200)); end(MotionEvent.ACTION_CANCEL); });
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
            begin(); move(Ui.dp(context, 50)); end(MotionEvent.ACTION_UP);
            try {
                Object pane = get(activity, "left");
                var navigate = pane.getClass().getDeclaredMethod("navigate", FileStore.Node.class);
                navigate.setAccessible(true);
                navigate.invoke(pane, FileStore.local(work));
            } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
            assertEquals(0f, ((View) list.getParent()).getTranslationY(), .1f);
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
        int[] location = new int[2]; panel.getLocationOnScreen(location);
        originX = location[0] + list.getWidth() * fractionX; originY = location[1] + Ui.dp(context, 50);
        downTime = SystemClock.uptimeMillis(); send(MotionEvent.ACTION_DOWN, 0);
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
    private void send(int action, float distance) {
        lastDistance = distance;
        int[] location = new int[2]; panel.getLocationOnScreen(location);
        MotionEvent event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                originX, originY + distance, 0);
        event.offsetLocation(-location[0], -location[1]);
        panel.dispatchTouchEvent(event); event.recycle();
    }
    private void assertRest() {
        SystemClock.sleep(800);
        main(() -> {
            assertEquals(0f, ((View) list.getParent()).getTranslationY(), .5f);
            assertEquals(0f, edge(true).depth(), .5f);
            assertEquals(0f, edge(false).depth(), .5f);
        });
    }
    private int generation() {
        int[] result = {0}; main(() -> result[0] = (Integer) get(get(activity, "left"), "generation")); return result[0];
    }
    private PullEdgeView edge(boolean left) { return ((ElasticRefreshLayout) get(get(activity, left ? "left" : "right"), "refresh")).edge; }
    private static void main(Runnable task) { InstrumentationRegistry.getInstrumentation().runOnMainSync(task); }
    private static Object get(Object target, String name) {
        try { java.lang.reflect.Field field = target.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(target); }
        catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }
}
