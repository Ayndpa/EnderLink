package enderlink.overlay;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;

/**
 * Minecraft's GUI scale for versions where we cannot ask the game directly (OpenGL / GLFW path):
 * reads guiScale + forceUnicodeFont from options.txt (re-read when the file changes) and applies the
 * same rule as Window.calculateScale: largest scale that keeps the GUI at least 320x240.
 */
final class GuiScale {
    private final File options;
    private long lastCheck, lastModified = -1;
    private int configured;  // 0 = auto
    private boolean unicode;

    GuiScale() {
        options = locate();
    }

    private static File locate() {
        String[] parts = System.getProperty("sun.java.command", "").split(" ");
        for (int i = 0; i + 1 < parts.length; i++) {
            if ("--gameDir".equals(parts[i])) return new File(parts[i + 1], "options.txt");
        }
        return new File(System.getProperty("user.dir", "."), "options.txt");
    }

    int scale(int fbW, int fbH) {
        long now = System.currentTimeMillis();
        if (now - lastCheck > 1000) {
            lastCheck = now;
            long m = options.lastModified();
            if (m != lastModified) {
                lastModified = m;
                read();
            }
        }
        int i = 1;
        while (i != configured && i < fbW && i < fbH && fbW / (i + 1) >= 320 && fbH / (i + 1) >= 240) i++;
        if (unicode && i % 2 != 0) i++;
        return i;
    }

    private void read() {
        configured = 0;
        unicode = false;
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(options), "UTF-8"));
            try {
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.startsWith("guiScale:")) configured = Integer.parseInt(line.substring(9).trim());
                    else if (line.startsWith("forceUnicodeFont:")) unicode = line.substring(17).trim().equals("true");
                }
            } finally {
                r.close();
            }
        } catch (Exception ignored) {
            // no options.txt yet: auto
        }
    }

    /** Overlay scale (fb px per logical px) for a Minecraft GUI scale: GUI scale 3 = 1:1. */
    static float uiScale(int guiScale, int fbW, int fbH) {
        float s = guiScale / 3f;
        s = Math.min(s, fbW * 0.42f / Ui.PANEL_W);  // panel never wider than ~42% of the screen
        s = Math.min(s, fbH / 560f);                 // and the content always fits vertically
        return Math.max(0.6f, s);
    }
}
