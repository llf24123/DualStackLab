package com.dualstack.lab;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.ViewConfiguration;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;
import io.github.rosemoe.sora.event.ContentChangeEvent;
import io.github.rosemoe.sora.event.LayoutStateChangeEvent;
import io.github.rosemoe.sora.event.SelectionChangeEvent;
import io.github.rosemoe.sora.text.TextUtils;
import io.github.rosemoe.sora.util.IntPair;
import io.github.rosemoe.sora.widget.CodeEditor;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/** Secondary selections mirror input in a single undoable batch. Sora owns the primary caret. */
final class MultiCursorEditor extends CodeEditor {
    record Range(int start, int end) { }
    private static final long SOFT_REPEAT_GAP_MS = 180;
    private static final int SOFT_REPEAT_MIN_KEYS = 6;
    private long softDeleteStart, lastSoftDelete;
    private int softDeletes, pendingBackspaces;

    private final Paint marker = new Paint();
    private List<Range> ranges = List.of();
    private List<Range> composing;
    private int primary;
    private boolean applying;
    private Runnable changed;
    private final ScaleGestureDetector pinch;
    private final Runnable pinchFrame = this::applyPinchFrame;
    private final Runnable wordwrapFrame = this::applyDeferredWordwrap;
    private Runnable wrapEnabled;
    private Runnable deferredWordwrap;
    private boolean pinchReflow, multiTouch, layoutBusy, frameQueued, zoomPending, anchorValid;
    private float minZoom, maxZoom, wantedZoom, focusX, focusY, anchorFraction;
    private int anchorLine, anchorColumn;

    MultiCursorEditor(Context context) {
        super(context);
        subscribeEvent(ContentChangeEvent.class, (e, unsubscribe) -> {
            if (pendingBackspaces == 0) resetSoftDelete();
            anchorValid = zoomPending = false;
            if (!applying) clearCursors();
        });
        subscribeEvent(SelectionChangeEvent.class, (e, unsubscribe) -> {
            if (pendingBackspaces == 0) resetSoftDelete();
            if (!applying && hasCursors() && (ranges.get(primary).start != e.getLeft().index
                    || ranges.get(primary).end != e.getRight().index)) clearCursors();
        });
        subscribeEvent(LayoutStateChangeEvent.class, (e, unsubscribe) -> {
            layoutBusy = e.isLayoutBusy();
            if (!layoutBusy) {
                if (deferredWordwrap != null) {
                    postOnAnimation(wordwrapFrame);
                    return;
                }
                restorePinchAnchor();
                if (!multiTouch && !zoomPending) anchorValid = false;
                schedulePinchFrame();
            }
        });
        pinch = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector detector) {
                if (!multiTouch || !pinchReflow) return false;
                wantedZoom = zoomPending ? wantedZoom : getTextSizePx();
                return true;
            }

            @Override public boolean onScale(ScaleGestureDetector detector) {
                float factor = detector.getScaleFactor();
                if (Float.isFinite(factor) && factor > 0) {
                    focusX = detector.getFocusX();
                    focusY = detector.getFocusY();
                    wantedZoom = Math.max(minZoom, Math.min(maxZoom, wantedZoom * factor));
                    zoomPending = true;
                    schedulePinchFrame();
                }
                return true;
            }
        });
        pinch.setQuickScaleEnabled(false);
        pinch.setStylusScaleEnabled(false);
    }

    void setPinchReflow(boolean enabled, Runnable onWrapEnabled) {
        pinchReflow = enabled;
        wrapEnabled = onWrapEnabled;
    }

    @Override public void setWordwrap(boolean enabled, boolean keepWords, boolean supportRtl) {
        deferredWordwrap = null;
        if (!enabled) {
            anchorValid = zoomPending = false;
            if (pinchReflow && isWordwrap() && layoutBusy) {
                // Finish the current measurement before changing layouts. The replacement
                // layout owns its own busy state until its rows are ready for editing.
                deferredWordwrap = () -> super.setWordwrap(false, keepWords, supportRtl);
                return;
            }
        }
        super.setWordwrap(enabled, keepWords, supportRtl);
    }

    private void applyDeferredWordwrap() {
        if (layoutBusy || deferredWordwrap == null) return;
        Runnable update = deferredWordwrap;
        deferredWordwrap = null;
        anchorValid = zoomPending = false;
        update.run();
    }

    @Override public void setScaleTextSizes(float minSize, float maxSize) {
        super.setScaleTextSizes(minSize, maxSize);
        minZoom = minSize;
        maxZoom = maxSize;
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    @Override public boolean onTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) resetSoftDelete();
        if (!pinchReflow || !isScalable() || !isEnabled() || event.isFromSource(InputDevice.SOURCE_MOUSE))
            return super.onTouchEvent(event);
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            multiTouch = false;
            anchorValid = false;
        } else if (action == MotionEvent.ACTION_POINTER_DOWN && !multiTouch && !isFormatting()
                && !getEventHandler().hasAnyHeldHandle()) {
            multiTouch = true;
            MotionEvent cancel = MotionEvent.obtain(event);
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            super.onTouchEvent(cancel);
            cancel.recycle();
            getParent().requestDisallowInterceptTouchEvent(true);
        }
        pinch.onTouchEvent(event);
        if (!multiTouch) return super.onTouchEvent(event);
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) multiTouch = false;
        return true;
    }

    private void schedulePinchFrame() {
        if (!zoomPending || frameQueued || layoutBusy || deferredWordwrap != null || !isAttachedToWindow()) return;
        frameQueued = true;
        postOnAnimation(pinchFrame);
    }

    private void applyPinchFrame() {
        frameQueued = false;
        if (!zoomPending || layoutBusy || deferredWordwrap != null || !pinchReflow || !isScalable()) return;
        zoomPending = false;
        if (Math.abs(wantedZoom - getTextSizePx()) < .05f) return;
        if (!anchorValid) {
            long position = getPointPositionOnScreen(focusX, focusY);
            anchorLine = IntPair.getFirst(position);
            anchorColumn = IntPair.getSecond(position);
            anchorFraction = Math.max(0f, Math.min(1f,
                    (focusY - getCharOffsetY(anchorLine, anchorColumn) + getRowHeight()) / getRowHeight()));
            anchorValid = true;
        }
        setTextSizePxDirect(wantedZoom);
        restorePinchAnchor();
        if (!isWordwrap()) {
            setWordwrap(true, isAntiWordBreaking(), isWordwrapRtlDisplaySupport());
            if (wrapEnabled != null) wrapEnabled.run();
        } else {
            // Keep displaying the previous rows until the next wrapped layout is ready.
            createLayout(false);
        }
        invalidate();
    }

    private void restorePinchAnchor() {
        if (!anchorValid) return;
        int line = Math.min(anchorLine, getLineCount() - 1);
        int column = Math.min(anchorColumn, getText().getColumnCount(line));
        float targetY = getCharOffsetY(line, column) - (1f - anchorFraction) * getRowHeight();
        getEventHandler().scrollBy(isWordwrap() ? -getOffsetX() : 0, targetY - focusY);
    }

    @Override protected void onFocusChanged(boolean focused, int direction, android.graphics.Rect previous) {
        if (!focused) resetSoftDelete();
        super.onFocusChanged(focused, direction, previous);
    }

    @Override protected void onDetachedFromWindow() {
        resetSoftDelete();
        removeCallbacks(pinchFrame);
        removeCallbacks(wordwrapFrame);
        deferredWordwrap = null;
        frameQueued = zoomPending = multiTouch = anchorValid = false;
        super.onDetachedFromWindow();
    }

    boolean hasCursors() { return ranges.size() > 1; }
    int cursorCount() { return ranges.size(); }
    boolean applyingCursorEdit() { return applying; }
    void onCursorEdit(Runnable action) { changed = action; }

    void setCursors(List<Range> selections, int anchor) {
        if (selections.size() < 2) return;
        int end = -1;
        for (Range range : selections) {
            if (end >= range.start || range.start > range.end || range.end > getText().length()) return;
            end = range.end;
        }
        primary = anchor;
        ranges = List.copyOf(selections);
        composing = null;
        applying = true;
        try { selectPrimary(); } finally { applying = false; }
        invalidate();
    }

    void clearCursors() {
        if (!hasCursors()) return;
        ranges = List.of(); composing = null;
        invalidate();
    }

    @Override public void commitText(CharSequence text, boolean indent, boolean completeSymbol) {
        if (hasCursors() && isEditable()) applyText(text, 1, false);
        else super.commitText(text, indent, completeSymbol);
    }

    @Override public void deleteText() {
        if (hasCursors() && isEditable()) erase(1, 0, true, true);
        else if (pendingBackspaces > 1 && canAccelerateBackspace()) deleteBackwards(pendingBackspaces);
        else super.deleteText();
    }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_DEL && event.hasNoModifiers() && canAccelerateBackspace()) {
            int steps = 1;
            if (event.getRepeatCount() > 0) {
                resetSoftDelete();
                long repeatTime = event.getEventTime() - event.getDownTime() - ViewConfiguration.getKeyRepeatTimeout();
                steps = backspaceSteps(repeatTime);
            } else if ((event.getFlags() & KeyEvent.FLAG_SOFT_KEYBOARD) != 0
                    || event.getDeviceId() == KeyCharacterMap.VIRTUAL_KEYBOARD) {
                steps = softBackspaceSteps(event.getEventTime());
            } else {
                resetSoftDelete();
            }
            return runBackspace(steps, () -> super.onKeyDown(keyCode, event));
        }
        resetSoftDelete();
        if (hasCursors() && isEditable() && keyCode == KeyEvent.KEYCODE_FORWARD_DEL) {
            erase(0, 1, true, true); return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private boolean canAccelerateBackspace() {
        return isEditable() && isEnabled() && !getCursor().isSelected() && !hasCursors() && !hasComposingText();
    }

    private void resetSoftDelete() { softDeletes = 0; }

    private int softBackspaceSteps(long time) {
        long gap = time - lastSoftDelete;
        if (softDeletes == 0 || gap <= 0 || gap > SOFT_REPEAT_GAP_MS) {
            softDeleteStart = time;
            resetSoftDelete();
        }
        lastSoftDelete = time;
        // A soft keyboard can send a down/up pair per repeat. Wait for a sustained cadence.
        return ++softDeletes < SOFT_REPEAT_MIN_KEYS ? 1 : backspaceSteps(time - softDeleteStart);
    }

    private static int backspaceSteps(long repeatingMs) {
        if (repeatingMs < 480) return 1;
        if (repeatingMs < 800) return 4;
        if (repeatingMs < 1350) return 12;
        if (repeatingMs < 2100) return 32;
        if (repeatingMs < 3000) return 64;
        return 96;
    }

    private boolean runBackspace(int steps, BooleanSupplier action) {
        pendingBackspaces = steps;
        try { return action.getAsBoolean(); }
        finally { pendingBackspaces = 0; }
    }

    private void deleteBackwards(int steps) {
        var text = getText();
        int endLine = getCursor().getLeftLine();
        int endColumn = getCursor().getLeftColumn();
        int line = endLine;
        int column = endColumn;
        for (int i = 0; i < steps; i++) {
            if (column > 0) {
                column = TextUtils.getOffsetForBackspaceKey(text.getLine(line), column);
            } else {
                if (line == 0) break;
                column = text.getColumnCount(--line);
            }
        }
        // Use one content edit for the whole range, including complete CRLF separators.
        if (line != endLine || column != endColumn) text.delete(line, column, endLine, endColumn);
    }

    @Override public InputConnection onCreateInputConnection(EditorInfo info) {
        resetSoftDelete();
        InputConnection normal = super.onCreateInputConnection(info);
        if (normal == null) return null;
        return new InputConnectionWrapper(normal, false) {
            private boolean active() { return hasCursors() && isEditable(); }
            @Override public boolean commitText(CharSequence text, int position) {
                return active() ? applyText(text, position, false) : super.commitText(text, position);
            }
            @Override public boolean setComposingText(CharSequence text, int position) {
                resetSoftDelete();
                return active() ? applyText(text, position, true) : super.setComposingText(text, position);
            }
            @Override public boolean setComposingRegion(int start, int end) {
                resetSoftDelete();
                if (!active()) return super.setComposingRegion(start, end);
                Range main = ranges.get(primary);
                List<Range> all = new ArrayList<>();
                for (Range range : ranges) {
                    int left = range.start + start - main.start, right = range.start + end - main.start;
                    if (left < 0 || right < left || right > getText().length() || (!all.isEmpty() && left < all.get(all.size() - 1).end))
                        return false;
                    all.add(new Range(left, right));
                }
                composing = List.copyOf(all); return true;
            }
            @Override public boolean finishComposingText() {
                composing = null;
                return super.finishComposingText();
            }
            @Override public boolean deleteSurroundingText(int before, int after) {
                if (before == 1 && after == 0 && canAccelerateBackspace()) {
                    return runBackspace(softBackspaceSteps(SystemClock.uptimeMillis()),
                            () -> super.deleteSurroundingText(before, after));
                }
                resetSoftDelete();
                return active() ? erase(before, after, false, false) : super.deleteSurroundingText(before, after);
            }
            @Override public boolean deleteSurroundingTextInCodePoints(int before, int after) {
                if (before == 1 && after == 0 && canAccelerateBackspace()) {
                    // For one backward character Sora's normal delete uses Unicode-aware boundaries.
                    // Route both IME APIs through it and share the same repeat state.
                    return deleteSurroundingText(1, 0);
                }
                resetSoftDelete();
                return active() ? erase(before, after, true, false) : super.deleteSurroundingTextInCodePoints(before, after);
            }
        };
    }

    private boolean applyText(CharSequence text, int cursorPosition, boolean keepComposing) {
        List<Range> targets = composing == null ? ranges : composing;
        return replace(targets, text.toString(), cursorPosition, keepComposing);
    }

    private boolean erase(int before, int after, boolean codePoints, boolean selectionFirst) {
        List<Range> targets = new ArrayList<>(ranges.size());
        var text = getText();
        for (Range caret : ranges) {
            if (selectionFirst && caret.start != caret.end) { targets.add(caret); continue; }
            if (caret.start != caret.end) return false;
            int first = before > caret.start ? 0 : caret.start - Math.max(0, before);
            int last = after > text.length() - caret.end ? text.length() : caret.end + Math.max(0, after);
            if (codePoints) {
                first = caret.start; last = caret.end;
                for (int i = 0; i < before && first > 0; i++) first -= Character.charCount(Character.codePointBefore(text, first));
                for (int i = 0; i < after && last < text.length(); i++) last += Character.charCount(Character.codePointAt(text, last));
            }
            targets.add(new Range(first, last));
        }
        return replace(targets, "", 1, false);
    }

    private boolean replace(List<Range> targets, String value, int position, boolean keepComposing) {
        var text = getText();
        List<Range> next = new ArrayList<>(targets.size());
        List<Range> pending = new ArrayList<>(targets.size());
        int delta = 0, previous = -1;
        for (Range target : targets) {
            if (target.start < previous || target.end > text.length()) return false;
            previous = target.end;
            int start = target.start + delta, end = start + value.length();
            long rawCaret = position > 0 ? (long) end + position - 1 : (long) start + position;
            // Keep relative cursor movement inside its inserted text so secondary selections never cross.
            int caret = (int) Math.max(start, Math.min((long) end, rawCaret));
            next.add(new Range(caret, caret));
            pending.add(new Range(start, end));
            delta += value.length() - (target.end - target.start);
        }
        for (int i = 1; i < next.size(); i++) if (next.get(i).start <= next.get(i - 1).start) return false;
        applying = true;
        text.beginBatchEdit();
        try {
            for (int i = targets.size() - 1; i >= 0; i--) {
                Range range = targets.get(i);
                if (range.start == range.end && value.isEmpty()) continue;
                var first = text.getIndexer().getCharPosition(range.start);
                var last = text.getIndexer().getCharPosition(range.end);
                text.replace(first.line, first.column, last.line, last.column, value);
            }
            ranges = List.copyOf(next);
            composing = keepComposing ? List.copyOf(pending) : null;
            selectPrimary();
        } finally {
            text.endBatchEdit();
            applying = false;
        }
        if (changed != null) changed.run();
        invalidate();
        return true;
    }

    private void selectPrimary() {
        Range main = ranges.get(primary);
        var cursor = getText().getIndexer();
        var first = cursor.getCharPosition(main.start);
        var last = cursor.getCharPosition(main.end);
        setSelectionRegion(first.line, first.column, last.line, last.column);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (!hasCursors()) return;
        float floor = measureTextRegionOffset() - getOffsetX();
        float width = Ui.dp(getContext(), 2);
        var indexer = getText().getIndexer();
        for (int i = 0; i < ranges.size(); i++) {
            if (i == primary) continue;
            Range range = ranges.get(i);
            if (range.end > getText().length()) continue;
            var start = indexer.getCharPosition(range.start);
            var end = indexer.getCharPosition(range.end);
            float bottom = getCharOffsetY(start.line, start.column);
            if (bottom <= 0 || bottom - getRowHeight() >= getHeight()) continue;
            float x = getCharOffsetX(start.line, start.column);
            float right = range.start == range.end ? x + width : getCharOffsetX(end.line, end.column);
            marker.setColor(Ui.ACCENT);
            marker.setAlpha(range.start == range.end ? 240 : 95);
            canvas.drawRect(Math.max(floor, Math.min(x, right)), bottom - getRowHeight(), Math.max(x, right), bottom, marker);
        }
    }
}
