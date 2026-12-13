package com.dualstack.lab;

import org.junit.Test;
import static org.junit.Assert.*;

public class NetworkScopeTest {
    @Test public void privateAndPublicHostsAreDifferent() throws Exception {
        for (String local : new String[]{"10.0.0.1","192.168.1.2","172.31.0.4","169.254.2.1","fd00::7","fe80::1","NAS.local"})
            assertTrue(local, NetworkScope.requiresLan(local));
        for (String publicHost : new String[]{"127.0.0.1","::1","8.8.8.8","2001:4860:4860::8888"})
            assertFalse(publicHost, NetworkScope.requiresLan(publicHost));
    }
}
