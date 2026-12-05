package com.dualstack.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;

/** A transcript belongs to one PTY, across activity and parked-session handoffs. */
final class TerminalOutput {
    private static boolean sweepScheduled;
    private final File directory;
    private File file;
    private boolean writing, discarded;

    TerminalOutput(File directory) {
        this.directory = directory;
        sweepOldLogs(directory);
    }

    private static synchronized void sweepOldLogs(File directory) {
        if (sweepScheduled) return;
        sweepScheduled = true;
        long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(7);
        Tasks.IO.execute(() -> {
            File[] leftovers = directory.listFiles((parent, name) -> name.matches("terminal-output-[0-9]+\\.txt"));
            if (leftovers != null) for (File log : leftovers) {
                if (log.isFile() && log.lastModified() < cutoff) delete(log);
            }
        });
    }

    synchronized File file() { return file; }

    synchronized void save(String text) {
        if (discarded || writing || file != null) return;
        writing = true;
        Tasks.IO.execute(() -> {
            File result = null;
            try {
                result = File.createTempFile("terminal-output-", ".txt", directory);
                Files.write(result.toPath(), text.getBytes(StandardCharsets.UTF_8));
                synchronized (this) {
                    if (!discarded) { file = result; result = null; }
                }
            } catch (IOException error) { android.util.Log.w("TerminalOutput", "保存终端日志失败", error); }
            finally {
                if (result != null) delete(result);
                synchronized (this) { writing = false; }
            }
        });
    }

    synchronized void discard() {
        discarded = true;
        File old = file;
        file = null;
        if (old != null) Tasks.IO.execute(() -> delete(old));
    }
    private static void delete(File file) {
        try { Files.deleteIfExists(file.toPath()); }
        catch (IOException error) { android.util.Log.w("TerminalOutput", "清理终端日志失败", error); }
    }
}
