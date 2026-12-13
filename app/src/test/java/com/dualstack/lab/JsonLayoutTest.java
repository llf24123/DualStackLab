package com.dualstack.lab;

import java.io.IOException;
import org.junit.Test;
import static org.junit.Assert.*;

public class JsonLayoutTest {
    @Test public void changesOnlyWhitespace() throws Exception {
        String compact = "{\"id\":123456789012345678901234567890,\"id\":-0,\"n\":0.12345678901234567890,"
                + "\"esc\":\"a  b\\u0020\\n\\\"\\\\\\/\",\"a\":[{},true,false,null,1.00E+003]}";
        String formatted = JsonLayout.format(compact, true);
        assertTrue(formatted.contains("\n  \"id\": -0"));
        assertEquals(compact, JsonLayout.format(formatted, false));
        assertEquals(formatted, JsonLayout.format(formatted, true));
    }
    @Test public void rejectsMalformedAndOverdeepInput() {
        for (String input : new String[]{"[1,]", "[.2]", "[+3]", "[01]", "[-]", "[2e]", "{\"a\":}",
                "{\"key\":\"\\x\"}", "[\"\\u111\"]", "[true] trailing", "[\"x\n\"]", "[".repeat(220) + "]".repeat(220)})
            assertThrows(input, IOException.class, () -> JsonLayout.format(input, true));
    }
}
