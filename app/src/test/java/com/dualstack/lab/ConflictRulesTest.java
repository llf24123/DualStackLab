package com.dualstack.lab;

import static com.dualstack.lab.ConflictRules.Decision.*;
import static org.junit.Assert.assertEquals;
import org.junit.Test;

public class ConflictRulesTest {
    @Test public void nestedFileChoicesDoNotCancelDirectoryMerges() {
        for (var choice : new ConflictRules.Decision[]{OVERWRITE, KEEP_BOTH, SKIP}) {
            var rules = new ConflictRules();
            rules.remember(MERGE);
            rules.remember(choice);
            assertEquals(choice, rules.next(false, false, false));
            assertEquals(MERGE, rules.next(true, true, false));
            assertEquals(ASK, rules.next(false, true, false));
            assertEquals(ASK, rules.next(true, true, true));
        }
    }

    @Test public void reservationsCannotOverwriteAnotherIncomingFile() {
        var rules = new ConflictRules();
        rules.remember(OVERWRITE);
        assertEquals(ASK, rules.next(false, false, true));
        assertEquals(ASK, rules.next(true, false, false));
        assertEquals(OVERWRITE, rules.next(false, false, false));
        rules.remember(KEEP_BOTH);
        assertEquals(KEEP_BOTH, rules.next(true, false, false));
        assertEquals(KEEP_BOTH, rules.next(false, false, true));
        assertEquals(ASK, new ConflictRules().next(false, false, false));
    }
}
