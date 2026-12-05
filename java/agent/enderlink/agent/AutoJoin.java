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
            Bridge.event("error", "@join.inworld", "@join.inworld.body");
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
                candidates.add(m);
            }
        }
        if (candidates.size() <= 1) return candidates.isEmpty() ? null : candidates.get(0);
        // obfuscated <= 1.16 has several void(Screen) methods (setScreen, clearLevel, updateScreenAndTick, ...;
        // vanilla 1.16.5: djz.a/b/c/d(dot)): setScreen is the one that stores its argument into Minecraft's Screen
        // field. Read from the bytecode, so it works for every obfuscated version, not one hard-coded name.
        String owner = mcClass.getName().replace('.', '/');
        String screenDesc = "L" + screenClass.getName().replace('.', '/') + ";";
        Method hit = null;
        for (Method m : candidates) {
            MethodCode mc = MethodCode.read(mcClass, m.getName(), "(" + screenDesc + ")V");
            if (mc == null || !mc.storesArgInto(owner, screenDesc)) continue;
            if (hit != null) return null;  // still ambiguous: better no auto-join than the wrong method
            hit = m;
        }
        return hit;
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

    /** One method's bytecode plus the constant pool needed to resolve its field references. */
    static final class MethodCode {
        final String name, desc;
        final byte[] code;
        final int[][] cp;      // {tag, a, b} per constant pool index
        final String[] utf;

        private MethodCode(String name, String desc, byte[] code, int[][] cp, String[] utf) {
            this.name = name;
            this.desc = desc;
            this.code = code;
            this.cp = cp;
            this.utf = utf;
        }

        /** The Code of name+desc in c's class file, or null. */
        static MethodCode read(Class<?> c, String name, String desc) {
            List<MethodCode> all = read(c, name, desc, false);
            return all == null || all.isEmpty() ? null : all.get(0);
        }

        /** Every method of c's class file that has code, in class-file order; null if unreadable. */
        static List<MethodCode> readAll(Class<?> c) {
            return read(c, null, null, true);
        }

        private static List<MethodCode> read(Class<?> c, String name, String desc, boolean all) {
            List<MethodCode> out = new ArrayList<MethodCode>();
            ClassLoader cl = c.getClassLoader();
            String res = c.getName().replace('.', '/') + ".class";
            InputStream in = cl == null ? ClassLoader.getSystemResourceAsStream(res) : cl.getResourceAsStream(res);
            if (in == null) return null;
            try {
                DataInputStream d = new DataInputStream(new java.io.BufferedInputStream(in));
                if (d.readInt() != 0xCAFEBABE) return null;
                d.readUnsignedShort();
                d.readUnsignedShort();
                int n = d.readUnsignedShort();
                int[][] cp = new int[n][];
                String[] utf = new String[n];
                for (int i = 1; i < n; i++) {
                    int tag = d.readUnsignedByte();
                    switch (tag) {
                        case 1: utf[i] = d.readUTF(); cp[i] = new int[]{1, 0, 0}; break;
                        case 7: case 8: case 16: case 19: case 20: cp[i] = new int[]{tag, d.readUnsignedShort(), 0}; break;
                        case 15: cp[i] = new int[]{tag, d.readUnsignedByte(), d.readUnsignedShort()}; break;
                        case 9: case 10: case 11: case 12: case 17: case 18:
                            cp[i] = new int[]{tag, d.readUnsignedShort(), d.readUnsignedShort()};
                            break;
                        case 3: case 4: d.readInt(); cp[i] = new int[]{tag, 0, 0}; break;
                        case 5: case 6: d.readLong(); cp[i] = new int[]{tag, 0, 0}; i++; break;
                        default: return null;
                    }
                }
                d.readUnsignedShort();  // access
                d.readUnsignedShort();  // this
                d.readUnsignedShort();  // super
                int ifaces = d.readUnsignedShort();
                for (int i = 0; i < ifaces; i++) d.readUnsignedShort();
                int fields = d.readUnsignedShort();
                for (int i = 0; i < fields; i++) {
                    d.readUnsignedShort();
                    d.readUnsignedShort();
                    d.readUnsignedShort();
                    int attrs = d.readUnsignedShort();
                    for (int a = 0; a < attrs; a++) {
                        d.readUnsignedShort();
                        d.skipBytes(d.readInt());
                    }
                }
                int methods = d.readUnsignedShort();
                for (int i = 0; i < methods; i++) {
                    d.readUnsignedShort();
                    String mn = utf[d.readUnsignedShort()], md = utf[d.readUnsignedShort()];
                    boolean want = all || (name.equals(mn) && desc.equals(md));
                    int attrs = d.readUnsignedShort();
                    for (int a = 0; a < attrs; a++) {
                        String an = utf[d.readUnsignedShort()];
                        int len = d.readInt();
                        if (want && "Code".equals(an)) {
                            d.readUnsignedShort();  // max_stack
                            d.readUnsignedShort();  // max_locals
                            byte[] code = new byte[d.readInt()];
                            d.readFully(code);
                            out.add(new MethodCode(mn, md, code, cp, utf));
                            if (!all) return out;
                            d.skipBytes(len - 8 - code.length);
                            continue;
                        }
                        d.skipBytes(len);
                    }
                }
                return out;
            } catch (Throwable e) {
                return null;
            } finally {
                try { in.close(); } catch (Throwable ignored) {}
            }
        }

        /** True if the code contains aload_0; aload_1; putfield owner.?:fieldDesc, i.e. this.field = arg. */
        boolean storesArgInto(String owner, String fieldDesc) {
            int prev2 = -1, prev1 = -1;
            for (int pc = 0; pc < code.length; ) {
                int op = code[pc] & 0xFF;
                if (op == 0xB5 && prev2 == 0x2A && prev1 == 0x2B && pc + 2 < code.length) {
                    int idx = ((code[pc + 1] & 0xFF) << 8) | (code[pc + 2] & 0xFF);
                    if (idx > 0 && idx < cp.length && cp[idx] != null && cp[idx][0] == 9) {
                        int[] cls = cp[cp[idx][1]], nat = cp[cp[idx][2]];
                        if (cls != null && nat != null && owner.equals(utf[cls[1]]) && fieldDesc.equals(utf[nat[2]]))
                            return true;
                    }
                }
                int len = length(pc);
                if (len <= 0) return false;
                prev2 = prev1;
                prev1 = op;
                pc += len;
            }
            return false;
        }

        /** {owner, name} of every {@code this.x(true)} call: aload_0; iconst_1; invokevirtual/special ?.x(Z)V. */
        List<String[]> setsSelfTrue() {
            List<String[]> out = new ArrayList<String[]>();
            int prev2 = -1, prev1 = -1;
            for (int pc = 0; pc < code.length; ) {
                int op = code[pc] & 0xFF;
                if ((op == 0xB6 || op == 0xB7) && prev2 == 0x2A && prev1 == 0x04) {
                    String[] ref = ref(pc, 10);
                    if (ref != null && "(Z)V".equals(ref[2])) out.add(new String[]{ref[0], ref[1]});
                }
                int len = length(pc);
                if (len <= 0) break;
                prev2 = prev1;
                prev1 = op;
                pc += len;
            }
            return out;
        }

        /** {owner, name} of the boolean field a setter stores its argument in: aload_0; iload_1; putfield ?.f:Z. */
        String[] storesBoolArg() {
            int prev2 = -1, prev1 = -1;
            for (int pc = 0; pc < code.length; ) {
                int op = code[pc] & 0xFF;
                if (op == 0xB5 && prev2 == 0x2A && prev1 == 0x1B) {
                    String[] ref = ref(pc, 9);
                    if (ref != null && "Z".equals(ref[2])) return new String[]{ref[0], ref[1]};
                }
                int len = length(pc);
                if (len <= 0) break;
                prev2 = prev1;
                prev1 = op;
                pc += len;
            }
            return null;
        }

        /** True if the code loads (ldc / ldc_w) a string constant containing {@code part}. */
        boolean loadsString(String part) {
            for (int pc = 0; pc < code.length; ) {
                int op = code[pc] & 0xFF;
                int idx = op == 0x12 && pc + 1 < code.length ? code[pc + 1] & 0xFF
                        : op == 0x13 && pc + 2 < code.length ? ((code[pc + 1] & 0xFF) << 8) | (code[pc + 2] & 0xFF) : 0;
                if (idx > 0 && idx < cp.length && cp[idx] != null && cp[idx][0] == 8) {
                    String s = utf[cp[idx][1]];
                    if (s != null && s.contains(part)) return true;
                }
                int len = length(pc);
                if (len <= 0) break;
                pc += len;
            }
            return false;
        }

        /** {owner, name, desc} of the field/method reference (constant pool tag 9 or 10) at the instruction at pc. */
        private String[] ref(int pc, int tag) {
            if (pc + 2 >= code.length) return null;
            int idx = ((code[pc + 1] & 0xFF) << 8) | (code[pc + 2] & 0xFF);
            if (idx <= 0 || idx >= cp.length || cp[idx] == null || cp[idx][0] != tag) return null;
            int[] cls = cp[cp[idx][1]], nat = cp[cp[idx][2]];
            if (cls == null || nat == null) return null;
            return new String[]{utf[cls[1]], utf[nat[1]], utf[nat[2]]};
        }

        /** Length of the instruction at pc, opcode included. */
        private int length(int pc) {
            int op = code[pc] & 0xFF;
            switch (op) {
                case 0x10: case 0x12: case 0x15: case 0x16: case 0x17: case 0x18: case 0x19:
                case 0x36: case 0x37: case 0x38: case 0x39: case 0x3A: case 0xA9: case 0xBC:
                    return 2;
                case 0x11: case 0x13: case 0x14: case 0x84: case 0xBB: case 0xBD: case 0xC0: case 0xC1:
                case 0xC6: case 0xC7:
                    return 3;
                case 0xC5:
                    return 4;
                case 0xB9: case 0xBA: case 0xC8: case 0xC9:
                    return 5;
                case 0xC4:  // wide
                    return pc + 1 < code.length && (code[pc + 1] & 0xFF) == 0x84 ? 6 : 4;
                case 0xAA: {  // tableswitch
                    int p = (pc + 4) & ~3;
                    return p + 12 + (readInt(p + 8) - readInt(p + 4) + 1) * 4 - pc;
                }
                case 0xAB: {  // lookupswitch
                    int p = (pc + 4) & ~3;
                    return p + 8 + readInt(p + 4) * 8 - pc;
                }
                default:
                    if (op >= 0x99 && op <= 0xA8) return 3;  // if* / goto / jsr
                    if (op >= 0xB2 && op <= 0xB8) return 3;  // field access / invoke*
                    return 1;
            }
        }

        private int readInt(int p) {
            if (p < 0 || p + 3 >= code.length) return 0;
            return ((code[p] & 0xFF) << 24) | ((code[p + 1] & 0xFF) << 16) | ((code[p + 2] & 0xFF) << 8)
                    | (code[p + 3] & 0xFF);
        }
    }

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
