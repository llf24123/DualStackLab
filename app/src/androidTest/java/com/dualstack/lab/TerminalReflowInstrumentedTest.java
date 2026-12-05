package com.dualstack.lab;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalOutput;
import java.nio.charset.StandardCharsets;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.assertEquals;

@RunWith(AndroidJUnit4.class)
public class TerminalReflowInstrumentedTest {
    @Test public void keepsTheWholeLineAndMapsTheCursorAcrossWrap() {
        TerminalEmulator terminal = terminal(12);
        append(terminal, "abcDEFghi\033[5D");
        terminal.resize(4, 10, 12, 24);
        assertEquals("abcDEFghi", terminal.getScreen().getTranscriptText());
        assertEquals(1, terminal.getCursorRow());
        assertEquals(0, terminal.getCursorCol());
        append(terminal, "X");
        assertEquals("abcDXFghi", terminal.getScreen().getTranscriptText());
    }

    @Test public void wideningMovesThePendingCursorPastTheLastCell() {
        TerminalEmulator terminal = terminal(8);
        append(terminal, "ABCDEFGH");
        terminal.resize(12, 10, 8, 16);
        assertEquals(8, terminal.getCursorCol());
        append(terminal, "I");
        assertEquals("ABCDEFGHI", terminal.getScreen().getTranscriptText());
    }

    @Test public void aFullNewRowStillWrapsOnTheNextCharacter() {
        TerminalEmulator terminal = terminal(8);
        append(terminal, "ABCDEFGH");
        terminal.resize(4, 10, 12, 24);
        assertEquals(1, terminal.getCursorRow());
        assertEquals(3, terminal.getCursorCol());
        append(terminal, "I");
        assertEquals("ABCDEFGHI", terminal.getScreen().getTranscriptText());
        assertEquals(2, terminal.getCursorRow());
    }

    @Test public void mapsTheBoundaryAfterAFullWidthCharacter() {
        TerminalEmulator terminal = terminal(8);
        append(terminal, "ABCDEF中");
        terminal.resize(12, 10, 8, 16);
        assertEquals(8, terminal.getCursorCol());
        append(terminal, "I");
        assertEquals("ABCDEF中I", terminal.getScreen().getTranscriptText());
    }

    @Test public void explicitNoWrapDoesNotAdvanceTheCursorFromTheRightMargin() {
        TerminalEmulator terminal = terminal(8);
        append(terminal, "ABCDEFGH\033[?7l");
        terminal.resize(12, 10, 8, 16);
        assertEquals(7, terminal.getCursorCol());
        append(terminal, "I");
        assertEquals("ABCDEFGI", terminal.getScreen().getTranscriptText());
    }

    private static TerminalEmulator terminal(int columns) {
        return new TerminalEmulator(new TerminalOutput() {
            @Override public void write(byte[] data, int offset, int count) {}
            @Override public void titleChanged(String oldTitle, String newTitle) {}
            @Override public void onCopyTextToClipboard(String text) {}
            @Override public void onPasteTextFromClipboard() {}
            @Override public void onBell() {}
            @Override public void onColorsChanged() {}
        }, columns, 10, 10, 20, 10000, null);
    }

    private static void append(TerminalEmulator terminal, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        terminal.append(bytes, bytes.length);
    }
}
