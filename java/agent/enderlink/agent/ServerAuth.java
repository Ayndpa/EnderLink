package enderlink.agent;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.List;

import enderlink.hook.Hooks;

/**
 * Host side, while a room is open: lets players whose accounts the game cannot verify (offline / third-party
 * logins) into the world. Vanilla "Open to LAN" makes the integrated server verify every joining player with
 * Mojang (online mode), so such players are dropped right after the encryption request. Who may join a room is
 * already decided by its code, password, lock and ban list.
 *
 * Works without mappings, like AutoJoin:
 *  - integrated server: the object held by a field of Minecraft whose class hierarchy declares a
 *                       java.security.KeyPair field (MinecraftServer, every version)
 *  - online-mode flag : IntegratedServer's start-up method calls this.setUsesAuthentication(true) first
 *                       (setOnlineMode(true) in <= 1.12) - read from the bytecode, then the boolean field that
 *                       setter stores its argument in
 * The flag is put back when the room closes or the host turns the option off. While it is off, ProfileFix gives
 * premium players their own UUID and skin back.
 */
final class ServerAuth {
    private ServerAuth() {}

    private static Class<?> mcClass;
    private static Field serverField;      // Minecraft's field holding the integrated server
    private static Object server;          // the server we look after
    private static Field onlineMode;       // its online-mode flag, null if not found
    private static boolean original;       // the flag before we changed it

    static void start() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                for (;;) {
                    try {
                        Thread.sleep(1000);
                        tick();
                    } catch (InterruptedException e) {
                        return;
                    } catch (Throwable e) {
                        Bridge.log("account verification switch failed: " + e);
                        server = null;
                        onlineMode = null;
                        ProfileFix.setActive(false);
                    }
                }
            }
        }, "enderlink-serverauth");
        t.setDaemon(true);
        t.start();
    }

    private static void tick() throws Exception {
        Object srv = hosting() ? findServer() : null;
        if (server != null && srv != server) restore();
        if (srv == null) return;
        if (srv != server) {
            server = srv;
            onlineMode = onlineModeField(srv.getClass());
            Hooks.unverifiedSupported = onlineMode != null;
            if (onlineMode == null) {
                Bridge.log("could not find the server's account verification flag; only verified accounts can join");
                return;
            }
            original = onlineMode.getBoolean(srv);
        }
        if (onlineMode == null) return;
        boolean want = Hooks.allowUnverified ? false : original;
        if (onlineMode.getBoolean(srv) != want) {
            onlineMode.setBoolean(srv, want);
            Bridge.log(want ? "account verification on: only verified accounts can join"
                    : "account verification off: offline / third-party accounts can join");
        }
        // the server now gives everyone an offline profile: give premium players theirs back
        ProfileFix.setActive(!want && original);
    }

    private static void restore() {
        ProfileFix.setActive(false);
        try {
            if (onlineMode != null && onlineMode.getBoolean(server) != original) {
                onlineMode.setBoolean(server, original);
                Bridge.log("account verification restored");
            }
        } catch (Throwable ignored) {
        }
        server = null;
        onlineMode = null;
    }

    private static boolean hosting() {
        String s = "\n" + Hooks.overlayState;
        return s.contains("\nhosting\t1\n");
    }

    // ------------------------------------------------------------------ discovery

    private static Object findServer() throws Exception {
        if (mcClass == null) mcClass = AutoJoin.findMinecraft();
        if (mcClass == null) return null;
        Object mc = AutoJoin.singleton(mcClass);
        if (mc == null) return null;
        if (serverField != null) return serverField.get(mc);
        for (Class<?> k = mcClass; k != null && k != Object.class; k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                Class<?> t = f.getType();
                if (Modifier.isStatic(f.getModifiers()) || t.isPrimitive() || t.isArray() || t.getName().startsWith("java."))
                    continue;
                try {
                    f.setAccessible(true);
                    Object v = f.get(mc);
                    if (v != null && serverBase(v.getClass()) != null) {
                        serverField = f;
                        return v;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    /** The class in c's hierarchy that declares a java.security.KeyPair field (MinecraftServer), or null. */
    static Class<?> serverBase(Class<?> c) {
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            try {
                for (Field f : k.getDeclaredFields())
                    if (f.getType() == java.security.KeyPair.class && !Modifier.isStatic(f.getModifiers())) return k;
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    /** MinecraftServer's online-mode field for a server of class c, or null if it cannot be told apart. */
    static Field onlineModeField(Class<?> c) {
        Class<?> base = serverBase(c);
        if (base == null || c == base) return null;
        Class<?> integrated = c;
        while (integrated.getSuperclass() != base) integrated = integrated.getSuperclass();
        try {
            Field f = base.getDeclaredField("onlineMode");  // mojmap (NeoForge, 26.x) and MCP
            if (f.getType() == boolean.class) {
                f.setAccessible(true);
                return f;
            }
        } catch (Throwable ignored) {
        }
        List<AutoJoin.MethodCode> methods = AutoJoin.MethodCode.readAll(integrated);
        if (methods == null) return null;
        String[] call = null;
        // the start-up method logs "Starting integrated minecraft server version ..."; its first this.x(true) is
        // setUsesAuthentication / setOnlineMode in every version (then pvp, flight, ...)
        for (AutoJoin.MethodCode m : methods) {
            if (!m.loadsString("integrated minecraft server")) continue;
            List<String[]> calls = m.setsSelfTrue();
            if (!calls.isEmpty()) {
                call = calls.get(0);
                break;
            }
        }
        if (call == null) {  // string not found (e.g. built with string templates): the one method with a run of them
            for (AutoJoin.MethodCode m : methods) {
                List<String[]> calls = m.setsSelfTrue();
                if (calls.size() < 2) continue;
                if (call != null) return null;  // ambiguous: better verified than the wrong flag
                call = calls.get(0);
            }
        }
        if (call == null) return null;
        for (Class<?> k = integrated; k != null && k != Object.class; k = k.getSuperclass()) {
            AutoJoin.MethodCode setter = AutoJoin.MethodCode.read(k, call[1], "(Z)V");
            if (setter == null) continue;
            String[] field = setter.storesBoolArg();
            if (field == null) return null;
            for (Class<?> o = k; o != null && o != Object.class; o = o.getSuperclass()) {
                try {
                    Field f = o.getDeclaredField(field[1]);
                    if (f.getType() != boolean.class || Modifier.isStatic(f.getModifiers())) return null;
                    f.setAccessible(true);
                    return f;
                } catch (NoSuchFieldException ignored) {
                }
            }
            return null;
        }
        return null;
    }
}
