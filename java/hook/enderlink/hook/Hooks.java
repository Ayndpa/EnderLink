package enderlink.hook;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongConsumer;

/**
 * Loaded by the BOOTSTRAP class loader (appended via Instrumentation), so the
 * bytecode we inject into Netty / LWJGL can call it no matter which loader those live in
 * (vanilla app loader, Fabric Knot, Forge/NeoForge module layers...).
 *
 * Only JDK types may appear in signatures here.
 */
public final class Hooks {
    private Hooks() {}

    // ================================================================ Netty: per-player addresses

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

    /** channel -> when it was opened (System.currentTimeMillis) */
    private static final java.util.Map<Object, Long> CLIENT_OPENED = java.util.Collections.synchronizedMap(
            new java.util.WeakHashMap<Object, Long>());

    /** Injected before ARETURN of io.netty.bootstrap.Bootstrap#connect(SocketAddress); arg is the ChannelFuture. */
    public static void clientConnect(Object channelFuture) {
        try {
            Object ch = channelFuture.getClass().getMethod("channel").invoke(channelFuture);
            if (ch != null) {
                CLIENT_CHANNELS.add(ch);
                CLIENT_OPENED.put(ch, System.currentTimeMillis());
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * True while this game plays on a server it does not own (a multiplayer server, or a room joined through
     * EnderLink): a network connection that has been up for a few seconds. Server-list pings close within a second.
     */
    public static boolean inMultiplayer() {
        Object[] chs;
        synchronized (CLIENT_CHANNELS) {
            chs = CLIENT_CHANNELS.toArray();
        }
        long now = System.currentTimeMillis();
        for (Object ch : chs) {
            if (ch.getClass().getName().endsWith(".LocalChannel")) continue;
            Long opened = CLIENT_OPENED.get(ch);
            if (opened == null || now - opened < 3000) continue;
            try {
                Method m = ch.getClass().getMethod("isActive");
                if (Boolean.TRUE.equals(m.invoke(ch))) return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    /** True while this game has any open outbound connection, i.e. it is in (or joining) a world. */
    public static boolean anyClientChannelOpen() {
        Object[] chs;
        synchronized (CLIENT_CHANNELS) {
            chs = CLIENT_CHANNELS.toArray();
        }
        for (Object ch : chs) {
            try {
                Method m = ch.getClass().getMethod("isOpen");
                if (Boolean.TRUE.equals(m.invoke(ch))) return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    /** True while this game plays a singleplayer world (the client talks to its integrated server over a LocalChannel). */
    public static boolean inSingleplayer() {
        Object[] chs;
        synchronized (CLIENT_CHANNELS) {
            chs = CLIENT_CHANNELS.toArray();
        }
        for (Object ch : chs) {
            if (!ch.getClass().getName().endsWith(".LocalChannel")) continue;
            try {
                Method m = ch.getClass().getMethod("isOpen");
                if (Boolean.TRUE.equals(m.invoke(ch))) return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    /** Injected before RETURN of #doBind() in the NIO / KQueue / Epoll ServerSocketChannel. */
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

    /**
     * Injected at the end of Simple Voice Chat's VoicechatSocketImpl#open: the voice chat server of this game
     * (an integrated server picks a random UDP port) is listening on {@code port}. The bridge relays friends'
     * voice datagrams to it.
     */
    public static void voiceServerBound(int port) {
        try {
            if (port > 0 && port < 65536) command("voiceport " + port);
        } catch (Throwable ignored) {
            // never break the voice chat mod
        }
    }

    /** Receives this game's own "Open to LAN" announcements ("[MOTD]..[/MOTD][AD]port[/AD]"). Set by the agent. */
    public static volatile Consumer<String> lanAnnounceListener;

    /**
     * Injected at the start of java.net.DatagramSocket#send(DatagramPacket). Lets the host see its own LAN
     * announcement in-process instead of relying on multicast loopback, which macOS drops without the
     * Local Network permission (or when a VPN / TUN owns the route).
     * NeoForge announces on the IPv6 group FF75:230::60 instead of 224.0.2.60 when the machine has IPv6
     * (DualStackUtils.getMulticastGroup), so both groups count.
     */
    public static void datagramSend(java.net.DatagramPacket p) {
        try {
            if (p == null || p.getPort() != 4445) return;
            java.net.InetAddress a = p.getAddress();
            if (a == null || !isLanGroup(a)) return;
            Consumer<String> l = lanAnnounceListener;
            if (l == null) return;
            String s = new String(p.getData(), p.getOffset(), p.getLength(), "UTF-8");
            if (s.contains("[MOTD]") && s.contains("[AD]")) l.accept(s);
        } catch (Throwable ignored) {
            // never break the game's socket
        }
    }

    /** 224.0.2.60 (vanilla) or FF75:230::60 (NeoForge on IPv6), compared by bytes: no DNS lookup. */
    private static boolean isLanGroup(java.net.InetAddress a) {
        byte[] b = a.getAddress();
        if (b.length == 4) return (b[0] & 0xff) == 224 && b[1] == 0 && b[2] == 2 && b[3] == 60;
        if (b.length != 16) return false;
        for (int i = 4; i < 15; i++) if (b[i] != 0) return false;
        return (b[0] & 0xff) == 0xff && b[1] == 0x75 && b[2] == 0x02 && (b[3] & 0xff) == 0x30 && b[15] == 0x60;
    }

    // ================================================================ host: account verification

    /**
     * Host option: let players the game cannot verify with Mojang (offline / third-party logins) into the room's
     * world. On by default ("allow_unverified=0" in the config turns it off); toggled from the overlay.
     */
    public static volatile boolean allowUnverified = true;
    /** False when this game's server flag could not be found: only verified accounts can join. Set by the agent. */
    public static volatile boolean unverifiedSupported = true;

    /**
     * Profile fix while unverified accounts are allowed (the server then gives every player an offline profile):
     * set by the agent (enderlink.agent.ProfileFix), null when off. Called from com.mojang.authlib.GameProfile's
     * constructors with the id and name being built. Answers the id to use (a premium player's own UUID instead
     * of the offline one); {@link #profileProps} / {@link #profileBuilt} then add that player's signed skin.
     */
    public static volatile ProfileFixer profileFixer;

    public interface ProfileFixer {
        /** The id to build a profile for (name, id) with; id itself when nothing changes. */
        java.util.UUID id(java.util.UUID id, String name);
        /** {value, signature} of the "textures" property for a profile the fixer gave this id, or null. */
        String[] textures(java.util.UUID id, String name);
    }

    /** Injected at the start of GameProfile(UUID, String[, PropertyMap]): replaces the id argument. */
    public static java.util.UUID profileId(java.util.UUID id, String name) {
        ProfileFixer f = profileFixer;
        if (f == null || id == null || name == null) return id;
        try {
            return f.id(id, name);
        } catch (Throwable t) {
            return id;
        }
    }

    /**
     * authlib 7+ (GameProfile is a record): injected at the start of GameProfile(UUID, String, PropertyMap) after
     * {@link #profileId}; answers the PropertyMap to build with (a copy with the skin added, or props itself).
     */
    public static Object profileProps(Object props, java.util.UUID id, String name) {
        ProfileFixer f = profileFixer;
        if (f == null || props == null || id == null || name == null) return props;
        try {
            String[] tex = f.textures(id, name);
            if (tex == null || hasTextures(props)) return props;
            ClassLoader l = props.getClass().getClassLoader();
            Class<?> multimap = Class.forName("com.google.common.collect.Multimap", false, l);
            Object copy = Class.forName("com.google.common.collect.LinkedHashMultimap", false, l)
                    .getMethod("create", multimap).invoke(null, props);
            multimap.getMethod("put", Object.class, Object.class).invoke(copy, "textures", property(l, tex));
            return props.getClass().getConstructor(multimap).newInstance(copy);
        } catch (Throwable t) {
            return props;
        }
    }

    /** authlib <= 6 (mutable properties): injected before GameProfile(UUID, String) returns. */
    public static void profileBuilt(Object profile) {
        ProfileFixer f = profileFixer;
        if (f == null || profile == null) return;
        try {
            Class<?> c = profile.getClass();
            java.util.UUID id = (java.util.UUID) c.getMethod("getId").invoke(profile);
            String name = (String) c.getMethod("getName").invoke(profile);
            if (id == null || name == null) return;
            String[] tex = f.textures(id, name);
            if (tex == null) return;
            Object props = c.getMethod("getProperties").invoke(profile);
            if (hasTextures(props)) return;
            props.getClass().getMethod("put", Object.class, Object.class)
                    .invoke(props, "textures", property(c.getClassLoader(), tex));
        } catch (Throwable ignored) {
        }
    }

    private static boolean hasTextures(Object props) throws Exception {
        return (Boolean) props.getClass().getMethod("containsKey", Object.class).invoke(props, "textures");
    }

    private static Object property(ClassLoader l, String[] tex) throws Exception {
        return Class.forName("com.mojang.authlib.properties.Property", false, l)
                .getConstructor(String.class, String.class, String.class).newInstance("textures", tex[0], tex[1]);
    }

    // ================================================================ in-game overlay (LWJGL 3 / GLFW)

    /** Bridge state snapshot ("key\tvalue" lines), written by the agent, read by the overlay. */
    public static volatile String overlayState = "";
    public static volatile int overlayStateVersion;
    /** Toasts: "kind\ttitle\tbody". */
    public static final ConcurrentLinkedQueue<String> overlayEvents = new ConcurrentLinkedQueue<String>();
    /** Overlay -> bridge commands ("join CODE"). Set by the agent. */
    public static volatile Consumer<String> commandSink;
    /** Creates the overlay inside a loader that can see LWJGL. Set by the agent; null = overlay disabled. */
    public static volatile Function<ClassLoader, Object> overlayFactory;
    /** (GLFW window handle, framebuffer width) -> the game's current GUI scale, 0 = unknown. Set by the agent. */
    public static volatile java.util.function.ToIntBiFunction<Long, Integer> guiScaleProbe;
    /** Overlay language from the "lang" config key (e.g. "en_us"); "" / "auto" = follow the game. Set by the agent. */
    public static volatile String lang = "";

    /** The overlay: LongConsumer (render, window) + BiFunction<String, Object[], Boolean> (input filter). */
    private static volatile Object overlay;
    private static volatile boolean overlayBroken;

    public static void setState(String s) {
        overlayState = s;
        overlayStateVersion++;
    }

    public static void command(String c) {
        Consumer<String> sink = commandSink;
        if (sink != null) sink.accept(c);
    }

    private static Object overlay(ClassLoader lwjglLoader) {
        Object o = overlay;
        if (o != null || overlayBroken) return o;
        synchronized (Hooks.class) {
            if (overlay == null && !overlayBroken) {
                try {
                    Function<ClassLoader, Object> f = overlayFactory;
                    if (f == null) {
                        overlayBroken = true;
                        return null;
                    }
                    overlay = f.apply(lwjglLoader);
                } catch (Throwable t) {
                    overlayBroken = true;
                    System.err.println("[EnderLink] overlay disabled: " + t);
                }
            }
            return overlay;
        }
    }

    public static void disableOverlay(Throwable why) {
        if (!overlayBroken) System.err.println("[EnderLink] overlay disabled after error: " + why);
        overlayBroken = true;
        overlay = null;
        legacyMouseCaptured = false;  // never leave the camera frozen
    }

    // ---------------------------------------------------------------- Minecraft 1.7 - 1.12 (LWJGL 2)

    /** True while the overlay owns the mouse: Mouse.getDX/getDY return 0 so the camera doesn't turn. */
    public static volatile boolean legacyMouseCaptured;

    /** Injected at entry of org.lwjgl.opengl.Display#update(boolean), right before the frame is shown. */
    public static void legacyFrame(Class<?> display) {
        if (overlayBroken) return;
        try {
            Object o = overlay(display.getClassLoader());
            if (o != null) route(o, "L2Frame", null);
        } catch (Throwable t) {
            disableOverlay(t);
        }
    }

    /**
     * LWJGL 2 Keyboard.next() / Mouse.next() become {@code while (next$enderlink()) if (!legacyInput(..)) return true;}
     * so the overlay sees each event first; true = consumed, the game never sees it.
     */
    public static boolean legacyInput(Class<?> cls, String kind) {
        if (overlayBroken || overlayFactory == null) return false;
        try {
            Object o = overlay(cls.getClassLoader());
            return o != null && Boolean.TRUE.equals(route(o, kind, null));
        } catch (Throwable t) {
            disableOverlay(t);
            return false;
        }
    }

    /** Wraps Mouse.getX()/getY(): far outside the window while the overlay is open, so nothing under it is hovered. */
    public static int legacyPos(int p) {
        return legacyMouseCaptured ? -10000 : p;
    }

    /** Wraps the return value of Mouse.getDX()/getDY()/getDWheel(). */
    public static int legacyDelta(int d) {
        return legacyMouseCaptured ? 0 : d;
    }

    /**
     * Set by the agent when GLFW was already loaded when it started (mods-folder install): the game may have
     * registered its input callbacks before glfwSet*Callback was patched, so they are wrapped on the next frame.
     */
    public static volatile boolean rewrapGlfwCallbacks;
    /** Callback kinds that went through the patched glfwSet*Callback (already wrapped, never wrap twice). */
    private static final Set<String> WRAPPED_KINDS = java.util.Collections.newSetFromMap(
            new ConcurrentHashMap<String, Boolean>());
    private static final String[] GLFW_CALLBACKS = {"Key", "Char", "CharMods", "MouseButton", "CursorPos", "Scroll"};

    /** Re-registers the window's current callbacks through the patched setters, which wrap them. Render thread. */
    private static void rewrapCallbacks(Class<?> glfw, long window) {
        for (String kind : GLFW_CALLBACKS) {
            if (WRAPPED_KINDS.contains(kind)) continue;
            try {
                Method set = null;
                for (Method m : glfw.getMethods()) {
                    Class<?>[] p = m.getParameterTypes();
                    if (m.getName().equals("glfwSet" + kind + "Callback") && p.length == 2 && p[0] == long.class
                            && p[1].getName().endsWith("GLFW" + kind + "CallbackI")) {
                        set = m;
                        break;
                    }
                }
                if (set == null) continue;
                Object previous = set.invoke(null, window, null);
                if (previous != null) set.invoke(null, window, previous);  // patched entry wraps it
            } catch (Throwable t) {
                System.err.println("[EnderLink] could not wrap GLFW " + kind + " callback: " + t);
            }
        }
    }

    /** Injected at entry of org.lwjgl.glfw.GLFW#glfwSwapBuffers(long). */
    public static void beforeSwap(Class<?> glfw, long window) {
        if (overlayBroken) return;
        if (rewrapGlfwCallbacks && overlayFactory != null) {
            rewrapGlfwCallbacks = false;
            rewrapCallbacks(glfw, window);
        }
        try {
            Object o = overlay(glfw.getClassLoader());
            if (o != null) ((LongConsumer) o).accept(window);
        } catch (Throwable t) {
            disableOverlay(t);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object route(Object o, String kind, Object arg) {
        return ((BiFunction<String, Object[], Object>) (BiFunction) o).apply(kind, new Object[]{arg});
    }

    /**
     * Minecraft 26.x: injected at the end of ToastManager#extractRenderState(GuiGraphicsExtractor),
     * the last GUI layer of the frame. The overlay draws through the game's own GUI pipeline, so it
     * works with every graphics backend (OpenGL, Vulkan, D3D12).
     */
    public static void guiExtract(Object graphics) {
        if (overlayBroken || graphics == null) return;
        try {
            Object o = overlay(graphics.getClass().getClassLoader());
            if (o != null) route(o, "Gui", graphics);
        } catch (Throwable t) {
            disableOverlay(t);
        }
    }

    /**
     * Minecraft 26.x (SDL3): called for every event SDL_PollEvent returns; true = consumed by the overlay,
     * the game never sees it.
     */
    public static boolean sdlEvent(Object event) {
        if (overlayBroken || event == null || overlayFactory == null) return false;
        try {
            Object o = overlay(event.getClass().getClassLoader());
            return o != null && Boolean.TRUE.equals(route(o, "SDL", event));
        } catch (Throwable t) {
            disableOverlay(t);
            return false;
        }
    }

    /**
     * Injected at entry of GLFW#glfwSet{Key,Char,MouseButton,CursorPos,Scroll}Callback:
     * wraps the game's callback so the overlay can consume input while it is open.
     */
    public static Object wrapCallback(final Object cb, final String kind) {
        if (cb == null || overlayFactory == null || Proxy.isProxyClass(cb.getClass())) return cb;
        WRAPPED_KINDS.add(kind);
        try {
            final Class<?> iface = findCallbackInterface(cb.getClass(), kind);
            if (iface == null) return cb;
            final ClassLoader lwjgl = iface.getClassLoader();
            InvocationHandler h = new InvocationHandler() {
                @Override
                public Object invoke(Object proxy, Method m, Object[] args) throws Throwable {
                    if (m.getDeclaringClass() == Object.class) {
                        if ("equals".equals(m.getName())) return proxy == args[0];
                        if ("hashCode".equals(m.getName())) return System.identityHashCode(proxy);
                        return "enderlink-wrapped " + cb;
                    }
                    if ("invoke".equals(m.getName()) && m.getDeclaringClass() == iface) {
                        if (!overlayBroken) {
                            try {
                                Object o = overlay(lwjgl);
                                if (o != null && Boolean.TRUE.equals(
                                        ((BiFunction<String, Object[], Object>) (BiFunction) o).apply(kind, args))) {
                                    return null;  // consumed by the overlay
                                }
                            } catch (Throwable t) {
                                disableOverlay(t);
                            }
                        }
                        return m.invoke(cb, args);
                    }
                    if (m.isDefault()) return invokeDefault(proxy, m, args);  // callback(), address(), ...
                    return m.invoke(cb, args);
                }
            };
            return Proxy.newProxyInstance(lwjgl, new Class<?>[]{iface}, h);
        } catch (Throwable t) {
            return cb;
        }
    }

    /** org.lwjgl.glfw.GLFW<Kind>CallbackI among the callback's interfaces. */
    private static Class<?> findCallbackInterface(Class<?> c, String kind) {
        String want = "GLFW" + kind + "CallbackI";
        Set<Class<?>> seen = new LinkedHashSet<Class<?>>();
        for (Class<?> k = c; k != null; k = k.getSuperclass()) collect(k, seen);
        for (Class<?> i : seen) if (i.getName().endsWith("." + want)) return i;
        return null;
    }

    private static void collect(Class<?> k, Set<Class<?>> out) {
        for (Class<?> i : k.getInterfaces()) if (out.add(i)) collect(i, out);
    }

    private static final ConcurrentHashMap<Method, java.lang.invoke.MethodHandle> DEFAULTS =
            new ConcurrentHashMap<Method, java.lang.invoke.MethodHandle>();
    private static volatile Method invokeDefault16;
    private static volatile boolean invokeDefault16Missing;

    /** Calls the interface's default implementation on the proxy (Java 8 .. 21+). */
    private static Object invokeDefault(Object proxy, Method m, Object[] args) throws Throwable {
        if (!invokeDefault16Missing) {  // Java 16+
            try {
                Method id = invokeDefault16;
                if (id == null) {
                    id = InvocationHandler.class.getMethod("invokeDefault", Object.class, Method.class, Object[].class);
                    invokeDefault16 = id;
                }
                return id.invoke(null, proxy, m, args);
            } catch (NoSuchMethodException e) {
                invokeDefault16Missing = true;
            } catch (java.lang.reflect.InvocationTargetException e) {
                throw e.getCause();
            }
        }
        java.lang.invoke.MethodHandle mh = DEFAULTS.get(m);
        if (mh == null) {
            mh = lookupFor(m.getDeclaringClass()).unreflectSpecial(m, m.getDeclaringClass());
            DEFAULTS.put(m, mh);
        }
        Object[] all = new Object[(args == null ? 0 : args.length) + 1];
        all[0] = proxy;
        if (args != null) System.arraycopy(args, 0, all, 1, args.length);
        return mh.invokeWithArguments(all);
    }

    private static java.lang.invoke.MethodHandles.Lookup lookupFor(Class<?> decl) throws Throwable {
        java.lang.invoke.MethodHandles.Lookup lookup;
        try {  // Java 9 .. 15
            Method pli = java.lang.invoke.MethodHandles.class.getMethod("privateLookupIn", Class.class,
                    java.lang.invoke.MethodHandles.Lookup.class);
            lookup = (java.lang.invoke.MethodHandles.Lookup) pli.invoke(null, decl, java.lang.invoke.MethodHandles.lookup());
        } catch (NoSuchMethodException e) {  // Java 8
            java.lang.reflect.Constructor<java.lang.invoke.MethodHandles.Lookup> c =
                    java.lang.invoke.MethodHandles.Lookup.class.getDeclaredConstructor(Class.class, int.class);
            c.setAccessible(true);
            lookup = c.newInstance(decl, java.lang.invoke.MethodHandles.Lookup.PRIVATE);
        }
        return lookup;
    }
}
