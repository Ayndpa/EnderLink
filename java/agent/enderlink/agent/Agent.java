package enderlink.agent;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.jar.JarFile;

/**
 * -javaagent entry point. Compiled to Java 8 bytecode so it runs on every
 * Minecraft version from 1.7.10 to current.
 *
 * Responsibilities (deliberately small):
 *  1. extract natives + helper jars,
 *  2. put Hooks on the bootstrap class path,
 *  3. install the Netty transformer (in an isolated loader with its own ASM),
 *  4. start the native bridge.
 */
public final class Agent {
    private Agent() {}

    private static volatile boolean started;

    public static void premain(String args, Instrumentation inst) {
        start(args, inst);
    }

    public static void agentmain(String args, Instrumentation inst) {
        start(args, inst);
    }

    /** Set once the agent runs, so a second copy (-javaagent and the mods folder at once) stays idle. */
    static final String STARTED_PROPERTY = "enderlink.agent.started";

    private static synchronized void start(String args, Instrumentation inst) {
        if (started || System.getProperty(STARTED_PROPERTY) != null) return;
        started = true;
        System.setProperty(STARTED_PROPERTY, "1");
        try {
            File dir = extractDir();
            File hookJar = extract("payload/hook.jar", dir);
            File xformJar = extract("payload/xform.jar", dir);
            File asmJar = extract("payload/asm.jar", dir);
            final File overlayJar = extract("payload/overlay.jar", dir);
            String[] natives = nativesForThisOs();
            File sdkLib = extract(natives[0], dir);
            File bridgeDll = extract(natives[1], dir);

            inst.appendToBootstrapClassLoaderSearch(new JarFile(hookJar));
            AutoJoin.inst = inst;

            ClassLoader isolated = new URLClassLoader(
                    new URL[]{xformJar.toURI().toURL(), asmJar.toURI().toURL()},
                    Agent.class.getClassLoader());
            ClassFileTransformer t = (ClassFileTransformer) isolated
                    .loadClass("enderlink.xform.NettyTransformer").getConstructor().newInstance();
            // retransform-capable: when installed from the mods folder (see enderlink.mod.SelfAttach) the agent
            // starts after the game has loaded LWJGL, Netty, ... and patches those classes in place
            inst.addTransformer(t, inst.isRetransformClassesSupported());

            System.load(sdkLib.getAbsolutePath());  // EOS SDK first: the bridge links against it
            System.load(bridgeDll.getAbsolutePath());

            enderlink.hook.Hooks.bindListener = new java.util.function.IntConsumer() {
                @Override
                public void accept(int port) {
                    Bridge.log("netty server bound on port " + port);
                    Bridge.nativeServerBound(port);
                }
            };

            enderlink.hook.Hooks.lanAnnounceListener = new java.util.function.Consumer<String>() {
                @Override
                public void accept(String packet) {
                    Bridge.nativeLanAnnounce(packet);
                }
            };
            final String config = buildConfig(args, dir);
            for (String line : config.split("\n")) {  // later lines win, like in the native config
                if (line.startsWith("lang=")) enderlink.hook.Hooks.lang = line.substring(5).trim();
                if (line.startsWith("allow_unverified="))
                    enderlink.hook.Hooks.allowUnverified = !line.substring(17).trim().equals("0");
            }
            ServerAuth.start();
            installOverlay(config, overlayJar);
            enderlink.hook.Hooks.guiScaleProbe = new GameInfo.GuiScaleProbe();
            // only now: a retransformed GLFW / Display may call into the overlay on the very next frame
            retransformLoaded(inst, t);
            GameInfo.reportIdentityLater();
            // EOS login runs on the native pump thread; never delay game start for it.
            Thread th = new Thread(new Runnable() {
                @Override
                public void run() {
                    boolean ok = Bridge.nativeStart(config);
                    Bridge.log(ok ? "bridge started (EOS)" : "bridge NOT started");
                }
            }, "enderlink-init");
            th.setDaemon(true);
            th.start();

            Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
                @Override
                public void run() {
                    try { Bridge.nativeStop(); } catch (Throwable ignored) {}
                }
            }, "enderlink-shutdown"));
        } catch (Throwable t) {
            System.err.println("[EnderLink] agent failed to start, game continues without it:");
            t.printStackTrace();
        }
    }

    /**
     * Patches the target classes that were loaded before the agent started. With -javaagent that is at most
     * java.net.DatagramSocket; from the mods folder it is usually LWJGL (GLFW / Display / Keyboard / Mouse /
     * SDL) and sometimes Netty. Callbacks the game registered with GLFW before that are wrapped on the next frame.
     */
    @SuppressWarnings("unchecked")
    private static void retransformLoaded(Instrumentation inst, ClassFileTransformer t) {
        if (!inst.isRetransformClassesSupported() || !(t instanceof java.util.function.Predicate)) return;
        java.util.function.Predicate<String> wanted = (java.util.function.Predicate<String>) t;
        for (Class<?> c : inst.getAllLoadedClasses()) {
            String n = c.getName();
            if (!wanted.test(n) || !inst.isModifiableClass(c)) continue;
            try {
                if (n.equals("org.lwjgl.glfw.GLFW")) enderlink.hook.Hooks.rewrapGlfwCallbacks = true;
                inst.retransformClasses(c);
            } catch (Throwable e) {
                Bridge.log("could not patch already loaded " + n + ": " + e);
            }
        }
    }

    /**
     * Config is passed to native as "key=value" lines. Sources (later wins):
     * eos.properties embedded in the jar (EOS product credentials), Minecraft's --username,
     * agent args "k=v,k=v", then env vars ENDERLINK_*.
     */
    private static String buildConfig(String args, File dir) {
        StringBuilder sb = new StringBuilder();
        sb.append("workdir=").append(dir.getAbsolutePath()).append('\n');
        try {
            InputStream in = Agent.class.getClassLoader().getResourceAsStream("eos.properties");
            if (in != null) sb.append(new String(readAll(in), "UTF-8")).append('\n');
        } catch (Exception ignored) {
        }
        String name = minecraftUsername();
        if (name != null) sb.append("name=").append(name).append('\n');
        String uuid = launchArg("--uuid", "[0-9a-fA-F-]{32,36}");
        if (uuid != null) sb.append("uuid=").append(uuid).append('\n');  // friends draw our head like the game does
        if (args != null && !args.trim().isEmpty()) {
            for (String kv : args.split(",")) sb.append(kv.trim()).append('\n');
        }
        for (java.util.Map.Entry<String, String> e : System.getenv().entrySet()) {
            String k = e.getKey();
            if (k.toUpperCase().startsWith("ENDERLINK_")) {
                sb.append(k.substring("ENDERLINK_".length()).toLowerCase()).append('=').append(e.getValue()).append('\n');
            }
        }
        return sb.toString();
    }

    /**
     * In-game overlay (F9 or Shift+F3). Its classes are compiled against LWJGL 3, so they are loaded lazily,
     * on the first GLFW call, in a child loader of whatever loader holds LWJGL in this game.
     */
    private static void installOverlay(String config, final File overlayJar) {
        enderlink.hook.Hooks.commandSink = new java.util.function.Consumer<String>() {
            @Override
            public void accept(String c) {
                Bridge.nativeCommand(c);
            }
        };
        if (config.contains("\noverlay=0")) return;
        String os = System.getProperty("os.name", "").toLowerCase();
        // the overlay draws its UI with Java2D off-screen; never let that touch the AppKit toolkit
        // (not on LWJGL 2 / Minecraft <= 1.12: those versions use AWT themselves, e.g. for the clipboard)
        boolean lwjgl2 = ClassLoader.getSystemResource("org/lwjgl/opengl/Display.class") != null;
        if (os.contains("mac") && !lwjgl2 && System.getProperty("java.awt.headless") == null) {
            System.setProperty("java.awt.headless", "true");
        }
        enderlink.hook.Hooks.overlayFactory = new java.util.function.Function<ClassLoader, Object>() {
            @Override
            public Object apply(ClassLoader lwjgl) {
                try {
                    ClassLoader l = new URLClassLoader(new URL[]{overlayJar.toURI().toURL()}, lwjgl);
                    Object o = l.loadClass("enderlink.overlay.Overlay").getConstructor().newInstance();
                    Bridge.log("overlay ready (F9 / Shift+F3)");
                    return o;
                } catch (Throwable t) {
                    throw new RuntimeException(t);
                }
            }
        };
    }

    /** Player name from the launch command (--username X), shown to friends as the host name. */
    private static String minecraftUsername() {
        return launchArg("--username", "[A-Za-z0-9_]{1,32}");
    }

    private static String launchArg(String key, String pattern) {
        String[] parts = System.getProperty("sun.java.command", "").split(" ");
        for (int i = 0; i + 1 < parts.length; i++) {
            if (key.equals(parts[i]) && parts[i + 1].matches(pattern)) return parts[i + 1];
        }
        return null;
    }

    /** {EOS SDK, bridge} resource paths for the running OS. The SDK must be loaded first. */
    private static String[] nativesForThisOs() {
        String os = System.getProperty("os.name", "").toLowerCase();
        String arch = System.getProperty("os.arch", "").toLowerCase();
        if (os.contains("win")) {
            if (!arch.contains("64")) throw new IllegalStateException("32-bit Java is not supported");
            return new String[]{"natives/windows-x64/EOSSDK-Win64-Shipping.dll", "natives/windows-x64/mc_eos_bridge.dll"};
        }
        if (os.contains("mac") || os.contains("darwin")) {  // universal: arm64 + x86_64
            return new String[]{"natives/macos/libEOSSDK-Mac-Shipping.dylib", "natives/macos/libmc_eos_bridge.dylib"};
        }
        throw new IllegalStateException("unsupported OS: " + os + " / " + arch);
    }

    private static File extractDir() throws Exception {
        String base = System.getenv("LOCALAPPDATA");
        if (base == null) {
            String os = System.getProperty("os.name", "").toLowerCase();
            String home = System.getProperty("user.home");
            base = os.contains("mac") ? home + "/Library/Application Support" : System.getProperty("java.io.tmpdir");
        }
        // version the directory by the agent jar's content so upgrades never mix files
        String tag = "dev";
        URL self = Agent.class.getProtectionDomain().getCodeSource().getLocation();
        if (self != null) {
            File f = new File(self.toURI());
            tag = Long.toHexString(f.length()) + "-" + Long.toHexString(f.lastModified());
        }
        File dir = new File(base, "enderlink" + File.separator + tag);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IllegalStateException("cannot create " + dir);
        return dir;
    }

    private static File extract(String resource, File dir) throws Exception {
        String name = resource.substring(resource.lastIndexOf('/') + 1);
        File out = new File(dir, name);
        InputStream in = Agent.class.getClassLoader().getResourceAsStream(resource);
        if (in == null) throw new IllegalStateException("missing resource " + resource);
        byte[] data = readAll(in);
        if (out.isFile() && out.length() == data.length && sameBytes(out, data)) return out;
        File tmp = new File(dir, name + ".tmp" + System.nanoTime());
        OutputStream os = new FileOutputStream(tmp);
        try { os.write(data); } finally { os.close(); }
        if (out.exists() && !out.delete()) {
            // DLL may be locked by another running instance; it is identical (same tag dir) - use it.
            tmp.delete();
            return out;
        }
        if (!tmp.renameTo(out)) throw new IllegalStateException("cannot write " + out);
        return out;
    }

    /**
     * Plain byte comparison, not a digest: SHA-256 over the ~50 MB universal EOS dylib took ~110 s at
     * startup on Java 8 / arm64 (no SHA intrinsics, still interpreted that early); this takes well under 1 s.
     */
    private static boolean sameBytes(File f, byte[] data) throws Exception {
        InputStream in = new java.io.FileInputStream(f);
        try {
            byte[] buf = new byte[1 << 20];
            int off = 0, n;
            while ((n = in.read(buf)) > 0) {
                if (off + n > data.length) return false;
                for (int i = 0; i < n; i++) {
                    if (buf[i] != data[off + i]) return false;
                }
                off += n;
            }
            return off == data.length;
        } finally {
            in.close();
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        try {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toByteArray();
        } finally {
            in.close();
        }
    }
}
