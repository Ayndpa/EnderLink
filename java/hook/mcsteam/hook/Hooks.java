package mcsteam.hook;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Loaded by the BOOTSTRAP class loader (appended via Instrumentation), so the
 * bytecode we inject into Netty can call it no matter which loader Netty lives in
 * (vanilla app loader, Fabric Knot, Forge/NeoForge module layers...).
 *
 * Only JDK types may appear in signatures here.
 */
public final class Hooks {
    private Hooks() {}

    /** bridge-side local port (127.0.0.1:port) -> address the server should see instead. */
    public static final ConcurrentHashMap<Integer, InetSocketAddress> PEERS =
            new ConcurrentHashMap<Integer, InetSocketAddress>();

    /** Receives TCP ports that Netty server channels in this JVM bound to. Set by the agent. */
    public static volatile java.util.function.IntConsumer bindListener;

    /** Injected before every ARETURN of io.netty.channel.AbstractChannel#remoteAddress(). */
    public static SocketAddress remoteAddress(SocketAddress original) {
        if (original instanceof InetSocketAddress && !PEERS.isEmpty()) {
            InetSocketAddress isa = (InetSocketAddress) original;
            if (isa.getAddress() != null && isa.getAddress().isLoopbackAddress()) {
                InetSocketAddress mapped = PEERS.get(isa.getPort());
                if (mapped != null) return mapped;
            }
        }
        return original;
    }

    /** Outbound client channels (singleplayer LocalChannel, multiplayer socket, server-list pings). */
    private static final java.util.Set<Object> CLIENT_CHANNELS = java.util.Collections.synchronizedSet(
            java.util.Collections.newSetFromMap(new java.util.WeakHashMap<Object, Boolean>()));

    /** Injected before ARETURN of io.netty.bootstrap.Bootstrap#connect(SocketAddress); arg is the ChannelFuture. */
    public static void clientConnect(Object channelFuture) {
        try {
            Object ch = channelFuture.getClass().getMethod("channel").invoke(channelFuture);
            if (ch != null) CLIENT_CHANNELS.add(ch);
        } catch (Throwable ignored) {
        }
    }

    /** True while this game has any open outbound connection, i.e. it is in (or joining) a world. */
    public static boolean anyClientChannelOpen() {
        Object[] chs;
        synchronized (CLIENT_CHANNELS) {
            chs = CLIENT_CHANNELS.toArray();
        }
        for (Object ch : chs) {
            try {
                java.lang.reflect.Method m = ch.getClass().getMethod("isOpen");
                if (Boolean.TRUE.equals(m.invoke(ch))) return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    /** Injected before RETURN of io.netty.channel.socket.nio.NioServerSocketChannel#doBind(). */
    public static void serverBound(SocketAddress local) {
        try {
            java.util.function.IntConsumer l = bindListener;
            if (l != null && local instanceof InetSocketAddress) {
                l.accept(((InetSocketAddress) local).getPort());
            }
        } catch (Throwable ignored) {
            // never break Netty
        }
    }
}
