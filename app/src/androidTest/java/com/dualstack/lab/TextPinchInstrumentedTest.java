package com.dualstack.lab;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.termux.view.TerminalView;
import io.github.rosemoe.sora.util.IntPair;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Predicate;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class TextPinchInstrumentedTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();

    @Test public void editorWrapsWhileBothFingersAreDownAndPreservesTheAnchorAndContent() throws Exception {
        var prefs = context.getSharedPreferences("editor-display", 0);
        boolean previousWrap = prefs.getBoolean("wordwrap", false);
        boolean previousPinch = prefs.getBoolean("pinch-zoom", true);
        float previousSize = prefs.getFloat("textSize", 13);
        prefs.edit().putBoolean("wordwrap", false).putBoolean("pinch-zoom", true).putFloat("textSize", 13).commit();
        String content = ("中文 English words and 0123456789 ".repeat(5) + "\n").repeat(140);
        File input = fixture("editor-pinch", ".txt", content);
        try (var screen = ActivityScenario.<EditorActivity>launch(intent(EditorActivity.class, input))) {
            await(screen, activity -> editor(activity).getLineCount() >= 140);
            float[] originalSize = new float[1];
            long[] anchor = new long[1];
            screen.onActivity(activity -> {
                var view = editor(activity);
                assertFalse(view.isWordwrap());
                originalSize[0] = view.getTextSizePx();
                view.getEventHandler().scrollBy(0, view.getRowHeight() * 35);
                anchor[0] = view.getPointPositionOnScreen(focusX(view), focusY(view));
            });
            var pinch = new Pinch<>(screen, TextPinchInstrumentedTest::editor);
            pinch.spread();
            await(screen, activity -> {
                var view = editor(activity);
                return view.getTextSizePx() > originalSize[0] && view.isWordwrap()
                        && view.getLayout().getRowCountForLine(0) > 1
                        && Math.abs(view.getCharOffsetY(IntPair.getFirst(anchor[0]), IntPair.getSecond(anchor[0]))
                            - focusY(view)) <= view.getRowHeight() * 1.5f;
            });
            float[] grown = new float[1];
            screen.onActivity(activity -> {
                var view = editor(activity);
                grown[0] = view.getTextSizePx();
                float anchorBottom = view.getCharOffsetY(IntPair.getFirst(anchor[0]), IntPair.getSecond(anchor[0]));
                assertEquals(focusY(view), anchorBottom, view.getRowHeight() * 1.5f);
                assertEquals(content, view.getText().toString());
            });
            pinch.move(.24f);
            await(screen, activity -> editor(activity).getTextSizePx() < grown[0]);
            pinch.release();
            screen.recreate();
            await(screen, activity -> editor(activity).isWordwrap() && editor(activity).getLineCount() >= 140);
        } finally {
            prefs.edit().putBoolean("wordwrap", previousWrap).putBoolean("pinch-zoom", previousPinch)
                    .putFloat("textSize", previousSize).commit();
            Files.deleteIfExists(input.toPath());
        }
    }

    @Test public void disablingWordWrapWhileMeasuringKeepsEditingAvailable() throws Exception {
        File input = fixture("editor-cancel-wrap", ".txt", ("some text ".repeat(20) + "\n").repeat(2000));
        try (var screen = ActivityScenario.<EditorActivity>launch(intent(EditorActivity.class, input))) {
            await(screen, activity -> editor(activity).getLineCount() >= 2000);
            screen.onActivity(activity -> {
                MultiCursorEditor view = editor(activity);
                view.setWordwrap(false);
                view.setWordwrap(true);
                assertFalse("The wrapped layout is still measuring", view.isEditable());
                view.setWordwrap(false);
                assertTrue("Keep the active wrapped layout until its measurement finishes", view.isWordwrap());
                assertFalse(view.isEditable());
            });
            await(screen, activity -> !editor(activity).isWordwrap() && editor(activity).isEditable());
            screen.onActivity(activity -> {
                MultiCursorEditor view = editor(activity);
                view.setSelection(0, 0);
                view.commitText("X", false, false);
                assertEquals('X', view.getText().charAt(0));
            });
        } finally {
            Files.deleteIfExists(input.toPath());
        }
    }

    @Test public void terminalReflowsBeforeReleaseWithoutRestartingTheSession() throws Exception {
        var prefs = context.getSharedPreferences("terminal-appearance", 0);
        int previousSize = prefs.getInt("textSize", 13);
        float previousFraction = prefs.getFloat("pinchTextSize", previousSize);
        prefs.edit().putInt("textSize", 13).remove("pinchTextSize").commit();
        String line = "ABCDEFGHIJKLMNOPQRSTUVWXYZ".repeat(7);
        StringBuilder script = new StringBuilder("cat <<'PINCH_ROWS'\n");
        for (int i = 0; i < 180; i++) script.append(String.format(java.util.Locale.ROOT, "ROW_%03d\n", i));
        script.append(line).append("\nPINCH_ROWS\nread value\nprintf 'PINCH_KEEP_%s\\n' \"$value\"\n");
        File input = fixture("terminal-pinch", ".sh", script.toString());
        try (var screen = ActivityScenario.<TerminalActivity>launch(intent(TerminalActivity.class, input))) {
            await(screen, activity -> activity.terminalText().contains(line));
            int[] originalColumns = new int[1];
            com.termux.terminal.TerminalSession[] session = new com.termux.terminal.TerminalSession[1];
            String[] history = new String[1];
            screen.onActivity(activity -> {
                TerminalView terminal = activity.terminalView();
                originalColumns[0] = terminal.mEmulator.getColumns();
                terminal.setTopRow(-90);
                history[0] = centerHistoryRow(terminal);
                assertTrue(history[0], history[0].startsWith("ROW_"));
                session[0] = terminal.getCurrentSession();
            });
            var pinch = new Pinch<>(screen, TerminalActivity::terminalView);
            pinch.spread();
            screen.onActivity(activity -> {
                TerminalView terminal = activity.terminalView();
                assertTrue(terminal.mEmulator.getColumns() < originalColumns[0]);
                assertSame(session[0], terminal.getCurrentSession());
                assertEquals(history[0], centerHistoryRow(terminal));
                assertTrue(activity.terminalText().contains(line));
            });
            pinch.release();
            screen.onActivity(activity -> activity.terminalView()
                    .onCreateInputConnection(new android.view.inputmethod.EditorInfo()).commitText("OK\n", 1));
            await(screen, activity -> activity.terminalText().contains("PINCH_KEEP_OK"));
        } finally {
            prefs.edit().putInt("textSize", previousSize).putFloat("pinchTextSize", previousFraction).commit();
            Files.deleteIfExists(input.toPath());
        }
    }

    private static String centerHistoryRow(TerminalView view) {
        int lineHeight = view.mRenderer.getFontLineSpacing();
        int row = view.getTopRow() + (int) (focusY(view) / lineHeight);
        return view.mEmulator.getScreen().getSelectedText(0, row, view.mEmulator.getColumns(), row).trim();
    }

    private static MultiCursorEditor editor(EditorActivity activity) {
        try {
            var editor = EditorActivity.class.getDeclaredField("editor");
            editor.setAccessible(true);
            return (MultiCursorEditor) editor.get(activity);
        } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
    }

    private File fixture(String name, String extension, String content) throws Exception {
        File file = File.createTempFile(name, extension, context.getCacheDir());
        Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private Intent intent(Class<? extends Activity> type, File file) {
        var intent = new Intent(context, type);
        FileStore.local(file).put(intent);
        return intent;
    }

    private static <A extends Activity> void await(ActivityScenario<A> screen, Predicate<A> condition) {
        AtomicBoolean ready = new AtomicBoolean();
        long deadline = SystemClock.uptimeMillis() + 10000;
        do {
            screen.onActivity(activity -> ready.set(condition.test(activity)));
            if (ready.get()) return;
            SystemClock.sleep(35);
        } while (SystemClock.uptimeMillis() < deadline);
        fail("Timed out waiting for the pinch result");
    }

    private static float focusX(View view) { return view.getWidth() * .5f; }
    private static float focusY(View view) { return view.getHeight() * .44f; }

    private static final class Pinch<A extends Activity> {
        private final ActivityScenario<A> screen;
        private final Function<A, ? extends View> view;
        private final long startedAt = SystemClock.uptimeMillis();
        private float distance = .14f;
        Pinch(ActivityScenario<A> screen, Function<A, ? extends View> view) {
            this.screen = screen;
            this.view = view;
        }
        void spread() {
            event(MotionEvent.ACTION_DOWN, 1);
            event(MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2);
            for (float step : new float[]{.19f, .24f, .29f, .35f, .39f}) move(step);
        }
        void move(float next) {
            distance = next;
            event(MotionEvent.ACTION_MOVE, 2);
            SystemClock.sleep(50);
        }
        void release() {
            event(MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2);
            event(MotionEvent.ACTION_UP, 1);
        }
        private void event(int action, int pointers) {
            screen.onActivity(activity -> {
                View target = view.apply(activity);
                var props = new MotionEvent.PointerProperties[pointers];
                var coords = new MotionEvent.PointerCoords[pointers];
                for (int i = 0; i < pointers; i++) {
                    props[i] = new MotionEvent.PointerProperties();
                    props[i].id = i;
                    props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
                    coords[i] = new MotionEvent.PointerCoords();
                    coords[i].x = focusX(target) + (i == 0 ? -distance : distance) * target.getWidth();
                    coords[i].y = focusY(target);
                    coords[i].pressure = coords[i].size = 1f;
                }
                var event = MotionEvent.obtain(startedAt, SystemClock.uptimeMillis(), action, pointers, props, coords,
                        0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
                try { assertTrue(target.dispatchTouchEvent(event)); } finally { event.recycle(); }
            });
        }
    }
}
