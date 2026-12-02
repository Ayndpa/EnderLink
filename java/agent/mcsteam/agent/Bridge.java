package mcsteam.agent;

import java.net.InetAddress;
import java.net.InetSocketAddress;

import mcsteam.hook.Hooks;

/** JNI surface of mc_steam_bridge.dll. Keep it tiny. */
public final class Bridge {
    private Bridge() {}

    // ---- Java -> native ----
    /** Starts Steam + the pump threads. Returns false if Steam is unavailable. */
    static native boolean nativeStart(String configLines);
    /** A Netty server channel in this JVM bound a TCP port (candidate LAN world port). */
    static native void nativeServerBound(int port);
    static native void nativeStop();

    // ---- native -> Java (called from native threads) ----
    static void log(String msg) {
        System.out.println("[mcsteam] " + msg);
    }

    /** Host side: a tunnel opened a loopback socket from 127.0.0.1:localPort for a remote player. */
    static void peerMapped(int localPort, String ip, String description) {
        try {
            // literal address, no DNS lookup
            InetAddress addr = InetAddress.getByName(ip);
            Hooks.PEERS.put(localPort, new InetSocketAddress(addr, localPort));
            log("peer " + description + " -> /" + ip + " (loopback port " + localPort + ")");
        } catch (Throwable t) {
            log("peerMapped failed: " + t);
        }
    }

    static void peerUnmapped(int localPort) {
        Hooks.PEERS.remove(localPort);
    }

    /** Client side: user clicked "Join game" / accepted an invite in Steam; world is on local port. */
    static void joinRequested(int localPort, String title) {
        AutoJoin.request(localPort, title);
    }
}
