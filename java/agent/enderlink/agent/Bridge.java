package enderlink.agent;

import java.net.InetAddress;
import java.net.InetSocketAddress;

import enderlink.hook.Hooks;

/** JNI surface of the native EOS bridge (mc_eos_bridge). Keep it tiny. */
public final class Bridge {
    private Bridge() {}

    // ---- Java -> native ----
    /** Starts EOS + the pump threads. Returns false if the bridge could not start. */
    static native boolean nativeStart(String configLines);
    /** A Netty server channel in this JVM bound a TCP port (candidate LAN world port). */
    static native void nativeServerBound(int port);
    /** This game's own LAN announcement, seen in-process (see Hooks.datagramSend). */
    static native void nativeLanAnnounce(String packet);
    static native void nativeStop();
    /** Overlay commands, e.g. "join K7Q2-9FMX". */
    static native void nativeCommand(String command);

    /** Bridge state snapshot for the in-game overlay. */
    static void state(String s) {
        Hooks.setState(s);
    }

    /** Toast for the in-game overlay. */
    static void event(String kind, String title, String body) {
        if (kind.startsWith("login;")) {  // host side: Login Start through a room tunnel (title = name)
            ProfileFix.login(title, kind.substring(6));
            return;
        }
        Hooks.overlayEvents.add(kind + "\t" + title + "\t" + body);
        while (Hooks.overlayEvents.size() > 16) Hooks.overlayEvents.poll();
    }

    // ---- native -> Java (called from native threads) ----
    static void log(String msg) {
        System.out.println("[EnderLink] " + msg);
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

    /** Client side: a join was requested for a room; the world is on this local port. */
    static void joinRequested(int localPort, String title) {
        AutoJoin.request(localPort, title);
    }
}
