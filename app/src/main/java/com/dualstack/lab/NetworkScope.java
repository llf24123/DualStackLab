package com.dualstack.lab;

import java.net.*;
import java.util.Locale;

/** Called on the connection worker. Public hosts and loopback do not need a LAN prompt. */
final class NetworkScope {
    private NetworkScope() {}
    static boolean local(InetAddress ip) {
        if (ip.isLoopbackAddress() || ip.isAnyLocalAddress()) return false;
        byte[] bytes = ip.getAddress();
        return ip.isSiteLocalAddress() || ip.isLinkLocalAddress() || ip.isMulticastAddress()
                || bytes.length == 16 && (bytes[0] & 0xfe) == 0xfc;
    }
    static boolean requiresLan(String host) throws UnknownHostException {
        String name = host.toLowerCase(Locale.ROOT);
        if (name.endsWith(".local") || name.endsWith(".local.")) return true;
        for (InetAddress ip : InetAddress.getAllByName(host)) if (local(ip)) return true;
        return false;
    }
}
