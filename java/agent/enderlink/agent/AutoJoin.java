package enderlink.agent;

import java.io.DataInputStream;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;

import enderlink.hook.Hooks;

/**
 * A join request (room code from the panel or join.request) -> make the running client connect to the tunnel.
 *
 * Works without mappings, so it survives obfuscated vanilla, Fabric (intermediary), Forge/NeoForge
 * (mojmap) and unobfuscated 26.x alike:
 *  - Minecraft      : the loaded singleton class (static no-arg getter returning itself) that runs tasks
 *  - ConnectScreen  : found by walking class references from Minecraft and looking for the
 *                     "connect.connecting" translation key, then verified by shape:
 *                       1.17+ : static void startConnecting(Screen, Minecraft, ServerAddress, ServerData, ...)
 *                       <=1.16: new ConnectScreen(Screen, Minecraft, String host, int port) + setScreen
 * If anything does not match, the world simply stays in the LAN list (never worse than before).
 */
final class AutoJoin {
    private AutoJoin() {}

    static volatile Instrumentation inst;

    private static final String[] MINECRAFT_NAMES = {
            "net.minecraft.client.Minecraft",          // mojmap: NeoForge/Forge 1.20.5+, vanilla 26.x
            "net.minecraft.class_310",                 // Fabric intermediary
            "net.minecraft.client.MinecraftClient",    // yarn (dev)
    };
    private static final String[] CONNECT_SCREEN_NAMES = {
            "net.minecraft.client.gui.screens.ConnectScreen",
            "net.minecraft.class_412",
            "net.minecraft.client.gui.screen.ConnectingScreen",
            "net.minecraft.client.gui.screen.multiplayer.ConnectScreen",
            "net.minecraft.client.multiplayer.GuiConnecting",
    };

    static void request(final int port, final String title) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    join(port, title);
                } catch (Throwable e) {
                    Bridge.log("auto-join failed (" + e + "); the world is in Multiplayer > LAN");
                }
            }
        }, "enderlink-autojoin");
        t.setDaemon(true);
        t.start();
    }

    private static void join(int port, String title) throws Exception {
        // server-list pings open short-lived connections; a real world keeps one open
        for (int i = 0; i < 12 && Hooks.anyClientChannelOpen(); i++) Thread.sleep(500);
        if (Hooks.anyClientChannelOpen()) {
            Bridge.log("join request: you are in a world; leave it and pick \"" + title + "\" under Multiplayer > LAN");
            return;
        }
        final Class<?> mcClass = findMinecraft();
        if (mcClass == null) throw new IllegalStateException("Minecraft class not found");
        final Object mc = singleton(mcClass);
        if (mc == null) throw new IllegalStateException("Minecraft instance not available yet");
        Class<?> cs = findConnectScreen(mcClass);
        if (cs == null) throw new IllegalStateException("ConnectScreen not found");
        final Class<?> screenClass = cs.getSuperclass();
        final String host = "127.0.0.1";

        final Runnable task;
        final Method start = startConnecting(cs, mcClass);
        if (start != null) {
            Class<?>[] p = start.getParameterTypes();
            final Object[] args = new Object[p.length];
            args[1] = mc;
            args[2] = serverAddress(p[2], host, port);
            args[3] = serverData(p[3], title, host + ":" + port);
            for (int i = 4; i < p.length; i++) args[i] = p[i] == boolean.class ? Boolean.FALSE : null;
            start.setAccessible(true);
            task = new Runnable() {
                @Override
                public void run() {
                    try {
                        args[0] = currentScreen(mc, mcClass, screenClass);
                        start.invoke(null, args);
                    } catch (Throwable e) {
                        Bridge.log("auto-join failed on render thread: " + rootCause(e));
                    }
                }
            };
        } else {
            final Constructor<?> ctor = cs.getDeclaredConstructor(screenClass, mcClass, String.class, int.class);
            final Method show = setScreen(mcClass, screenClass);
            if (show == null) throw new IllegalStateException("setScreen not found");
            ctor.setAccessible(true);
            show.setAccessible(true);
            final int fport = port;
            task = new Runnable() {
                @Override
                public void run() {
                    try {
                        Object parent = currentScreen(mc, mcClass, screenClass);
                        show.invoke(mc, ctor.newInstance(parent, mc, host, fport));
                    } catch (Throwable e) {
                        Bridge.log("auto-join failed on render thread: " + rootCause(e));
                    }
                }
            };
        }
        runOnMainThread(mc, mcClass, task);
        Bridge.log("joining \"" + title + "\"");
    }

    // ------------------------------------------------------------------ discovery

    static Class<?> findMinecraft() {
        Class<?>[] loaded = inst.getAllLoadedClasses();
        for (String n : MINECRAFT_NAMES) {
            for (Class<?> c : loaded) if (n.equals(c.getName())) return c;
        }
        // obfuscated vanilla: singleton + task runner + a java.io.File field (game directory)
        for (Class<?> c : loaded) {
            String n = c.getName();
            if (n.startsWith("java.") || n.startsWith("jdk.") || n.startsWith("sun.") || n.startsWith("io.netty.")
                    || n.startsWith("com.google.") || n.startsWith("org.") || n.startsWith("enderlink.")
                    || c.isArray() || c.isInterface()) continue;
            try {
                if (singletonGetter(c) == null) continue;
                if (!Executor.class.isAssignableFrom(c) && legacyScheduler(c) == null) continue;
                boolean file = false;
                for (Field f : c.getDeclaredFields()) if (f.getType() == java.io.File.class) file = true;
                if (file) return c;
            } catch (Throwable ignored) {
                // classes that fail to link
            }
        }
        return null;
    }

    private static Method singletonGetter(Class<?> c) {
        for (Method m : c.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers()) && m.getParameterTypes().length == 0 && m.getReturnType() == c)
                return m;
        }
        return null;
    }

    static Object singleton(Class<?> c) throws Exception {
        Method m = singletonGetter(c);
        if (m != null) {
            m.setAccessible(true);
            Object o = m.invoke(null);
            if (o != null) return o;
        }
        for (Field f : c.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) && f.getType() == c) {
                f.setAccessible(true);
                Object o = f.get(null);
                if (o != null) return o;
            }
        }
        return null;
    }

    private static Class<?> findConnectScreen(Class<?> mcClass) {
        ClassLoader cl = mcClass.getClassLoader();
        for (String n : CONNECT_SCREEN_NAMES) {
            try {
                Class<?> c = Class.forName(n, false, cl);
                if (looksLikeConnectScreen(c, mcClass)) return c;
            } catch (Throwable ignored) {
            }
        }
        // walk class references from Minecraft (ConnectScreen is 1-2 hops away in every version)
        ArrayDeque<String> queue = new ArrayDeque<String>();
        ArrayDeque<Integer> depth = new ArrayDeque<Integer>();
        Set<String> seen = new HashSet<String>();
        String start = mcClass.getName().replace('.', '/');
        queue.add(start);
        depth.add(0);
        seen.add(start);
        int budget = 4000;
        while (!queue.isEmpty() && budget-- > 0) {
            String name = queue.poll();
            int d = depth.poll();
            ConstantPool cp = ConstantPool.read(cl, name);
            if (cp == null) continue;
            if (cp.utf8.contains("connect.connecting")) {
                try {
                    Class<?> c = Class.forName(name.replace('/', '.'), false, cl);
                    if (looksLikeConnectScreen(c, mcClass)) return c;
                } catch (Throwable ignored) {
                }
            }
            if (d >= 3) continue;
            for (String ref : cp.classes) {
                if (ref.startsWith("[") || ref.startsWith("java/") || ref.startsWith("javax/") || ref.startsWith("jdk/")
                        || ref.startsWith("sun/") || ref.startsWith("io/netty/") || ref.startsWith("com/google/")
                        || ref.startsWith("org/") || ref.startsWith("it/unimi/") || ref.startsWith("com/mojang/")
                        || ref.startsWith("enderlink/")) continue;
                if (seen.add(ref)) {
                    queue.add(ref);
                    depth.add(d + 1);
                }
            }
        }
        return null;
    }

    private static boolean looksLikeConnectScreen(Class<?> c, Class<?> mcClass) {
        if (c.getSuperclass() == null) return false;
        if (startConnecting(c, mcClass) != null) return true;
        try {
            c.getDeclaredConstructor(c.getSuperclass(), mcClass, String.class, int.class);
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    private static Method startConnecting(Class<?> cs, Class<?> mcClass) {
        for (Method m : cs.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (Modifier.isStatic(m.getModifiers()) && m.getReturnType() == void.class && p.length >= 4
                    && p[0] == cs.getSuperclass() && p[1] == mcClass) return m;
        }
        return null;
    }

    // ------------------------------------------------------------------ arguments

    private static Object serverAddress(Class<?> type, String host, int port) throws Exception {
        if (type == String.class) return host + ":" + port;
        try {
            Constructor<?> c = type.getDeclaredConstructor(String.class, int.class);
            c.setAccessible(true);
            return c.newInstance(host, port);
        } catch (NoSuchMethodException e) {
            for (Method m : type.getDeclaredMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (Modifier.isStatic(m.getModifiers()) && m.getReturnType() == type && p.length == 1 && p[0] == String.class) {
                    m.setAccessible(true);
                    return m.invoke(null, host + ":" + port);
                }
            }
            throw e;
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object serverData(Class<?> type, String name, String ip) throws Exception {
        for (Constructor<?> c : type.getDeclaredConstructors()) {
            Class<?>[] p = c.getParameterTypes();
            if (p.length != 3 || p[0] != String.class || p[1] != String.class) continue;
            c.setAccessible(true);
            if (p[2] == boolean.class) return c.newInstance(name, ip, Boolean.TRUE);  // isLan
            if (p[2].isEnum()) {
                Object kind;
                try {
                    kind = Enum.valueOf((Class) p[2], "LAN");  // enum names survive obfuscation
                } catch (IllegalArgumentException e) {
                    kind = p[2].getEnumConstants()[0];
                }
                return c.newInstance(name, ip, kind);
            }
        }
        throw new IllegalStateException("no ServerData(String,String,?) constructor in " + type.getName());
    }

    private static Object currentScreen(Object mc, Class<?> mcClass, Class<?> screenClass) {
        for (Class<?> k = mcClass; k != null && k != Object.class; k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && f.getType() == screenClass) {
                    try {
                        f.setAccessible(true);
                        return f.get(mc);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return null;
    }

    private static Method setScreen(Class<?> mcClass, Class<?> screenClass) {
        List<Method> candidates = new ArrayList<Method>();
        for (Method m : mcClass.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (!Modifier.isStatic(m.getModifiers()) && m.getReturnType() == void.class && p.length == 1 && p[0] == screenClass) {
                String n = m.getName();
                if (n.equals("displayGuiScreen") || n.equals("setScreen") || n.equals("func_147108_a") || n.equals("method_1507"))
                    return m;
                // Mojang's official vanilla 1.16.5 mapping: Minecraft=djz, Screen=dot.
                if (mcClass.getName().equals("djz") && screenClass.getName().equals("dot") && n.equals("a"))
                    return m;
                candidates.add(m);
            }
        }
        return candidates.size() == 1 ? candidates.get(0) : null;
    }

    private static Method legacyScheduler(Class<?> c) {
        for (Method m : c.getMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 1 && p[0] == Runnable.class
                    && m.getReturnType().getName().endsWith("util.concurrent.ListenableFuture")) return m;
        }
        return null;
    }

    private static void runOnMainThread(Object mc, Class<?> mcClass, Runnable task) throws Exception {
        if (mc instanceof Executor) {  // 1.14+
            ((Executor) mc).execute(task);
            return;
        }
        Method m = legacyScheduler(mcClass);  // 1.8 - 1.13 addScheduledTask
        if (m == null) throw new IllegalStateException("no main-thread scheduler (pre-1.8?)");
        m.setAccessible(true);
        m.invoke(mc, task);
    }

    private static String rootCause(Throwable t) {
        while (t.getCause() != null) t = t.getCause();
        return t.toString();
    }

    // ------------------------------------------------------------------ tiny class-file reader

    static final class ConstantPool {
        final Set<String> utf8 = new HashSet<String>();
        final List<String> classes = new ArrayList<String>();

        static ConstantPool read(ClassLoader cl, String internalName) {
            InputStream in = cl == null ? ClassLoader.getSystemResourceAsStream(internalName + ".class")
                    : cl.getResourceAsStream(internalName + ".class");
            if (in == null) return null;
            try {
                DataInputStream d = new DataInputStream(new java.io.BufferedInputStream(in));
                if (d.readInt() != 0xCAFEBABE) return null;
                d.readUnsignedShort();
                d.readUnsignedShort();
                int n = d.readUnsignedShort();
                String[] strings = new String[n];
                int[] classIdx = new int[n];
                int classCount = 0;
                for (int i = 1; i < n; i++) {
                    int tag = d.readUnsignedByte();
                    switch (tag) {
                        case 1: strings[i] = d.readUTF(); break;
                        case 7: classIdx[classCount++] = d.readUnsignedShort(); break;
                        case 8: case 16: case 19: case 20: d.readUnsignedShort(); break;
                        case 15: d.readUnsignedByte(); d.readUnsignedShort(); break;
                        case 3: case 4: case 9: case 10: case 11: case 12: case 17: case 18: d.readInt(); break;
                        case 5: case 6: d.readLong(); i++; break;
                        default: return null;
                    }
                }
                ConstantPool cp = new ConstantPool();
                for (String s : strings) if (s != null) cp.utf8.add(s);
                for (int i = 0; i < classCount; i++) {
                    String s = strings[classIdx[i]];
                    if (s != null) cp.classes.add(s);
                }
                return cp;
            } catch (Throwable e) {
                return null;
            } finally {
                try { in.close(); } catch (Throwable ignored) {}
            }
        }
    }
}
