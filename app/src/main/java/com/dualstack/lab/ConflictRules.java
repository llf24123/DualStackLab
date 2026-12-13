package com.dualstack.lab;

/** Decisions remembered only for the current batch. No UI, paths or file I/O. */
final class ConflictRules {
    enum Decision { ASK, KEEP_BOTH, SKIP, MERGE, OVERWRITE }

    private Decision file = Decision.ASK;
    private Decision folder = Decision.ASK;

    void remember(Decision choice) {
        switch (choice) {
            case MERGE -> folder = Decision.MERGE;
            case OVERWRITE -> file = Decision.OVERWRITE;
            case KEEP_BOTH, SKIP -> {
                file = choice;
                // A rule for children of a merge must not cancel the parent merge rule.
                if (folder != Decision.MERGE) folder = choice;
            }
            case ASK -> throw new IllegalArgumentException("No decision to remember");
        }
    }

    Decision next(boolean sourceDirectory, boolean targetDirectory, boolean sameBatch) {
        Decision choice = sourceDirectory || targetDirectory ? folder : file;
        // Incoming items are only reserved. There is no committed file to overwrite
        // or directory to expand. Mixed file/directory pairs cannot be merged.
        if (choice == Decision.MERGE && (sameBatch || !sourceDirectory || !targetDirectory))
            return Decision.ASK;
        if (choice == Decision.OVERWRITE && sameBatch) return Decision.ASK;
        return choice;
    }
}
