package enderlink.mod;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipFile;

/**
 * Mods-folder install: the same enderlink.jar is also a Fabric / Forge / NeoForge mod. Each loader's entry class
 * calls {@link #run}, which starts the jar as a Java agent inside this JVM (native/attach) - from then on
 * everything is exactly as with -javaagent: enderlink.agent.Agent runs in the system class loader and patches
 * the classes it needs, retransforming the ones the game already loaded.
 *
 * Must not reference enderlink.agent.*: those classes belong to the system class loader, not to the mod's.
 * Compiled to Java 8 bytecode, like the agent.
 */
public final class SelfAttach {
    private SelfAttach() {}

    private static boolean done;

    private static native int attach0(String instrumentLibrary, byte[] options);

    /** @param loader name of the mod loader, for the log */
    public static synchronized void run(String loader) {
        if (done) return;
        done = true;
        try {
            if (System.getProperty("enderlink.agent.started") != null) {
                log("already running as -javaagent; the copy in the mods folder stays idle");
                return;
            }
            if (!isClient()) {
                log("dedicated server: not starting (set ENDERLINK_HOST_PORT to share this server)");
                return;
            }
            File jar = ownJar();
            if (jar == null) {
                fail("could not find enderlink.jar in the mods folder");
                return;
            }
            File lib = extractAttachLibrary(jar);
            File instrument = instrumentLibrary();
            if (instrument == null) {
                fail("this Java runtime has no instrument library (java.home=" + System.getProperty("java.home") + ")");
                return;
            }
            System.load(lib.getAbsolutePath());
            int rc = attach(instrument, jar);
            if (rc != 0 && !isAscii(jar.getAbsolutePath())) {
                // some Java 8 builds cannot open agent jars whose path is not ASCII (e.g. a Chinese user name)
                File copy = asciiCopy(jar);
                if (copy != null) rc = attach(instrument, copy);
            }
            if (rc != 0 || System.getProperty("enderlink.agent.started") == null) {
                fail("starting the agent failed (code " + rc + ")");
                return;
            }
            log("started from the mods folder (" + loader + ")");
        } catch (Throwable t) {
            fail(t.toString());
        }
    }

    private static int attach(File instrument, File jar) throws Exception {
        return attach0(instrument.getAbsolutePath(), jar.getAbsolutePath().getBytes("UTF-8"));
    }

    private static void log(String msg) {
        System.out.println("[EnderLink] " + msg);
    }

    private static void fail(String why) {
        System.err.println("[EnderLink] could not start from the mods folder: " + why);
        System.err.println("[EnderLink] the game continues without EnderLink; installing it with -javaagent still works");
    }

    // ------------------------------------------------------------------ environment

    /** Game clients always get --assetsDir / --accessToken; dedicated servers never do. */
    private static boolean isClient() {
        if (System.getenv("ENDERLINK_HOST_PORT") != null) return true;
        String cmd = System.getProperty("sun.java.command", "");
        if (cmd.contains("--assetsDir") || cmd.contains("--accessToken")) return true;
        ClassLoader l = SelfAttach.class.getClassLoader();
        return l != null && l.getResource("net/minecraft/client/main/Main.class") != null;
    }

    /** The JDK's instrument library (the one -javaagent uses). */
    private static File instrumentLibrary() {
        String name = System.mapLibraryName("instrument");
        List<String> dirs = new ArrayList<String>();
        String boot = System.getProperty("sun.boot.library.path");
        if (boot != null) {
            for (String d : boot.split(File.pathSeparator)) dirs.add(d);
        }
        String home = System.getProperty("java.home", "");
        dirs.add(home + File.separator + "bin");
        dirs.add(home + File.separator + "lib");
        dirs.add(home + File.separator + "jre" + File.separator + "bin");
        dirs.add(home + File.separator + "jre" + File.separator + "lib");
        for (String d : dirs) {
            File f = new File(d, name);
            if (f.isFile()) return f;
        }
        return null;
    }

    // ------------------------------------------------------------------ where is enderlink.jar?

    private static File ownJar() {
        try {
            java.security.CodeSource cs = SelfAttach.class.getProtectionDomain().getCodeSource();
            if (cs != null && cs.getLocation() != null) {
                File f = fileFromUrl(cs.getLocation().toString());
                if (isOurJar(f)) return f;
            }
        } catch (Throwable ignored) {
        }
        try {
            URL u = SelfAttach.class.getResource("SelfAttach.class");
            if (u != null) {
                File f = fileFromUrl(u.toString());
                if (isOurJar(f)) return f;
            }
        } catch (Throwable ignored) {
        }
        // e.g. Forge 1.13 - 1.16 (modjar://enderlink/...): look in the mods folder
        List<File> modsDirs = new ArrayList<File>();
        String gameDir = launchArg("--gameDir");
        if (gameDir != null) modsDirs.add(new File(gameDir, "mods"));
        modsDirs.add(new File("mods").getAbsoluteFile());
        File best = null;
        for (File mods : modsDirs) {
            File[] top = mods.listFiles();
            if (top == null) continue;
            List<File> candidates = new ArrayList<File>();
            for (File f : top) {
                if (f.isDirectory()) {  // mods/<version>/ (legacy Forge)
                    File[] sub = f.listFiles();
                    if (sub != null) for (File s : sub) candidates.add(s);
                } else {
                    candidates.add(f);
                }
            }
            for (File f : candidates) {
                if (f.getName().toLowerCase().endsWith(".jar") && isOurJar(f)
                        && (best == null || f.lastModified() > best.lastModified())) {
                    best = f;
                }
            }
            if (best != null) return best;
        }
        return null;
    }

    /** "jar:file:/a/b.jar!/x", "union:/C:/a/b.jar%23123!/", "file:/a/b.jar" ... -> /a/b.jar */
    static File fileFromUrl(String s) throws Exception {
        if (s.startsWith("jar:")) s = s.substring(4);
        int bang = s.indexOf("!/");
        if (bang >= 0) s = s.substring(0, bang);
        s = s.replaceAll("(%23|#)\\d+$", "");  // union file system: "<path>#<n>"
        int colon = s.indexOf(':');
        if (colon > 1) s = s.substring(colon + 1);  // drop the scheme (but not a bare "C:")
        if (s.startsWith("//")) s = s.substring(2);
        s = java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8");
        if (File.separatorChar == '\\' && s.matches("^/[A-Za-z]:.*")) s = s.substring(1);
        return new File(s);
    }

    private static boolean isOurJar(File f) {
        if (f == null || !f.isFile()) return false;
        try {
            ZipFile z = new ZipFile(f);
            try {
                return z.getEntry("enderlink/agent/Agent.class") != null
                        && z.getEntry("enderlink/mod/SelfAttach.class") != null;
            } finally {
                z.close();
            }
        } catch (Exception e) {
            return false;
        }
    }

    private static String launchArg(String key) {
        String[] parts = System.getProperty("sun.java.command", "").split(" ");
        for (int i = 0; i + 1 < parts.length; i++) {
            if (key.equals(parts[i])) return parts[i + 1];
        }
        return null;
    }

    // ------------------------------------------------------------------ files

    private static boolean isMac() {
        String os = System.getProperty("os.name", "").toLowerCase();
        return os.contains("mac") || os.contains("darwin");
    }

    private static String tag(File jar) {
        return Long.toHexString(jar.length()) + "-" + Long.toHexString(jar.lastModified());
    }

    private static File extractAttachLibrary(File jar) throws Exception {
        String os = System.getProperty("os.name", "").toLowerCase();
        String resource;
        if (os.contains("win")) {
            if (!System.getProperty("os.arch", "").contains("64")) throw new IllegalStateException("32-bit Java is not supported");
            resource = "natives/windows-x64/enderlink_attach.dll";
        } else if (isMac()) {
            resource = "natives/macos/libenderlink_attach.dylib";
        } else {
            throw new IllegalStateException("unsupported OS: " + os);
        }
        String base = System.getenv("LOCALAPPDATA");
        if (base == null) {
            base = isMac() ? System.getProperty("user.home") + "/Library/Application Support"
                    : System.getProperty("java.io.tmpdir");
        }
        File dir = new File(base, "enderlink" + File.separator + "attach-" + tag(jar));
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IllegalStateException("cannot create " + dir);
        File out = new File(dir, resource.substring(resource.lastIndexOf('/') + 1));
        byte[] data = readEntry(jar, resource);
        if (out.isFile() && out.length() == data.length) return out;  // same jar (tag) -> same file
        File tmp = new File(dir, out.getName() + ".tmp" + System.nanoTime());
        write(tmp, data);
        if (out.exists() && !out.delete()) {  // in use by another running game: it is the same file
            tmp.delete();
            return out;
        }
        if (!tmp.renameTo(out)) throw new IllegalStateException("cannot write " + out);
        return out;
    }

    /** A copy of the jar under an ASCII-only path (%PUBLIC%\enderlink, /Users/Shared/enderlink). */
    private static File asciiCopy(File jar) {
        try {
            String base = isMac() ? "/Users/Shared" : System.getenv("PUBLIC");
            if (base == null || !isAscii(base)) return null;
            File dir = new File(base, "enderlink" + File.separator + "mods");
            if (!dir.isDirectory() && !dir.mkdirs()) return null;
            File out = new File(dir, "enderlink-" + tag(jar) + ".jar");
            if (!out.isFile() || out.length() != jar.length()) {
                InputStream in = new FileInputStream(jar);
                try {
                    File tmp = new File(dir, out.getName() + ".tmp" + System.nanoTime());
                    write(tmp, readAll(in));
                    out.delete();
                    if (!tmp.renameTo(out)) return null;
                } finally {
                    in.close();
                }
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isAscii(String s) {
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) > 0x7e) return false;
        return true;
    }

    private static byte[] readEntry(File jar, String name) throws Exception {
        ZipFile z = new ZipFile(jar);
        try {
            java.util.zip.ZipEntry e = z.getEntry(name);
            if (e == null) throw new IllegalStateException("missing " + name + " in " + jar.getName());
            return readAll(z.getInputStream(e));
        } finally {
            z.close();
        }
    }

    private static void write(File f, byte[] data) throws Exception {
        OutputStream os = new FileOutputStream(f);
        try {
            os.write(data);
        } finally {
            os.close();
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
