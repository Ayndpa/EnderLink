package enderlink.agent;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads live values out of the running game without mappings (works on obfuscated versions):
 * the current GUI scale and the signed-in player's profile.
 */
final class GameInfo {
    private GameInfo() {
    }

    private static Object minecraft() {
        try {
            Class<?> c = AutoJoin.findMinecraft();
            return c == null ? null : AutoJoin.singleton(c);
        } catch (Throwable t) {
            return null;
        }
    }

    private static List<Field> fields(Class<?> c) {
        List<Field> out = new ArrayList<Field>();
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    out.add(f);
                } catch (Throwable ignored) {
                }
            }
        }
        return out;
    }

    /**
     * The game's Window object is the field of Minecraft that holds the GLFW handle in a long field. Its GUI scale is
     * the numeric field s for which some int field equals ceil(framebufferWidth / s) (= guiScaledWidth).
     */
    static final class GuiScaleProbe implements java.util.function.ToIntBiFunction<Long, Integer> {
        private Object window;
        private Field scale;
        private long nextTry;

        @Override
        public synchronized int applyAsInt(Long handle, Integer fbW) {
            if (scale != null) {
                try {
                    double v = scale.getType() == double.class ? scale.getDouble(window) : scale.getInt(window);
                    return v >= 1 && v <= 16 ? (int) v : 0;
                } catch (Throwable t) {
                    scale = null;
                }
            }
            long now = System.currentTimeMillis();
            if (now < nextTry) return 0;
            nextTry = now + 2000;
            try {
                if (window == null) window = findWindow(handle);
                if (window == null) return 0;
                scale = findScale(window, fbW);
                if (scale != null) Bridge.log("gui scale: reading " + window.getClass().getName() + "." + scale.getName());
            } catch (Throwable ignored) {
            }
            return 0;
        }

        private static Object findWindow(long handle) throws Exception {
            Object mc = minecraft();
            if (mc == null) return null;
            for (Field f : fields(mc.getClass())) {
                if (f.getType().isPrimitive() || f.getType().isArray() || f.getType().getName().startsWith("java.")) continue;
                Object o = f.get(mc);
                if (o == null) continue;
                for (Field g : fields(o.getClass())) {
                    if (g.getType() == long.class && g.getLong(o) == handle) return o;
                }
            }
            return null;
        }

        /** Only settles on a field when exactly one candidate fits and the scale is >= 2 (1 matches too much). */
        private static Field findScale(Object w, int fbW) throws Exception {
            List<Field> all = fields(w.getClass());
            List<Integer> ints = new ArrayList<Integer>();
            for (Field f : all) if (f.getType() == int.class) ints.add(f.getInt(w));
            if (!ints.contains(fbW)) return null;
            Field found = null;
            int matches = 0;
            for (Field f : all) {
                double v;
                if (f.getType() == double.class) v = f.getDouble(w);
                else if (f.getType() == int.class) v = f.getInt(w);
                else continue;
                if (v < 2 || v > 16 || v != Math.floor(v)) continue;
                int scaled = (int) Math.ceil(fbW / v);
                if (ints.contains(scaled)) {
                    found = f;
                    matches++;
                }
            }
            return matches == 1 ? found : null;
        }
    }

    /**
     * Launchers like Prism pass --username/--uuid on stdin, so they are not on the command line.
     * Ask the game for its profile once it is up and hand it to the bridge.
     */
    private static volatile String selfName, selfId;

    /** This game's player name, null until the game is up. */
    static String selfName() {
        return selfName;
    }

    /** This game's player UUID as the game prints it, null if unknown. */
    static String selfId() {
        return selfId;
    }

    static void reportIdentityLater() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                long end = System.currentTimeMillis() + 180000;
                while (System.currentTimeMillis() < end) {
                    try {
                        Thread.sleep(1000);
                        String[] id = profile();
                        if (id != null) {
                            selfName = id[0];
                            selfId = id[1];
                            Bridge.nativeCommand("identity " + id[0] + (id[1] == null ? "" : " " + id[1]));
                            return;
                        }
                    } catch (InterruptedException e) {
                        return;
                    } catch (Throwable ignored) {
                        // game not ready yet
                    }
                }
            }
        }, "enderlink-identity");
        t.setDaemon(true);
        t.start();
    }

    /** {name, uuid} from Minecraft's no-arg method returning com.mojang.authlib.GameProfile. */
    private static String[] profile() throws Exception {
        Object mc = minecraft();
        if (mc == null) return null;
        for (Class<?> k = mc.getClass(); k != null && k != Object.class; k = k.getSuperclass()) {
            for (Method m : k.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers()) || m.getParameterTypes().length != 0) continue;
                if (!m.getReturnType().getName().equals("com.mojang.authlib.GameProfile")) continue;
                m.setAccessible(true);
                Object p = m.invoke(mc);
                if (p == null) return null;
                Object name = call(p, "name", "getName"), id = call(p, "id", "getId");
                if (!(name instanceof String) || !((String) name).matches("[A-Za-z0-9_]{1,16}")) return null;
                return new String[]{(String) name, id == null ? null : id.toString()};
            }
        }
        return null;
    }

    private static Object call(Object o, String... names) {
        for (String n : names) {
            try {
                Method m = o.getClass().getMethod(n);
                return m.invoke(o);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }
}
