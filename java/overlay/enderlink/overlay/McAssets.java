package enderlink.overlay;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import javax.imageio.ImageIO;

/**
 * Minecraft's own GUI textures and font, read at runtime from the installed game (client jar on the
 * classpath + the launcher's assets folder). Nothing is bundled with EnderLink.
 *
 * Everything is in Minecraft "GUI pixels"; callers scale by the game's GUI scale.
 */
final class McAssets {
    static volatile ClassLoader gameLoader;  // set from a Minecraft object when we have one
    private static McAssets instance;

    static synchronized McAssets get() {
        if (instance == null) instance = new McAssets();
        return instance;
    }

    private final Map<String, BufferedImage> textures = new HashMap<String, BufferedImage>();
    private final Map<String, int[]> slices = new HashMap<String, int[]>();
    final McFont font = new McFont();

    private McAssets() {
        font.loadBitmaps(this);
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                font.loadUnifont();
            }
        }, "enderlink-unifont");
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------------ resources

    static InputStream open(String path) {
        String p = "assets/minecraft/" + path;
        ClassLoader[] ls = {gameLoader, Thread.currentThread().getContextClassLoader(), McAssets.class.getClassLoader(),
                ClassLoader.getSystemClassLoader()};
        for (ClassLoader l : ls) {
            if (l == null) continue;
            InputStream in = l.getResourceAsStream(p);
            if (in != null) return in;
        }
        return null;
    }

    static String text(String path) {
        InputStream in = open(path);
        if (in == null) return null;
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            return new String(bo.toByteArray(), "UTF-8");
        } catch (Exception e) {
            return null;
        } finally {
            try { in.close(); } catch (Exception ignored) {}
        }
    }

    /** e.g. "gui/sprites/widget/button" (under textures/, no .png). Null if this version doesn't have it. */
    synchronized BufferedImage texture(String name) {
        if (textures.containsKey(name)) return textures.get(name);
        BufferedImage img = null;
        InputStream in = open("textures/" + name + ".png");
        if (in != null) {
            try {
                BufferedImage raw = ImageIO.read(in);
                img = new BufferedImage(raw.getWidth(), raw.getHeight(), BufferedImage.TYPE_INT_ARGB);
                Graphics2D g = img.createGraphics();
                g.drawImage(raw, 0, 0, null);
                g.dispose();
            } catch (Exception ignored) {
            } finally {
                try { in.close(); } catch (Exception ignored) {}
            }
        }
        if (img == null) img = legacySprite(name);
        textures.put(name, img);
        return img;
    }

    /** Sprite name -> {texture, x, y, w, h} in a 256 px atlas (scaled for HD packs). Before 1.20.2. */
    private static final Object[][] LEGACY_SPRITES = {
            {"gui/sprites/widget/button", "gui/widgets", 0, 66, 200, 20},
            {"gui/sprites/widget/button_highlighted", "gui/widgets", 0, 86, 200, 20},
            {"gui/sprites/widget/button_disabled", "gui/widgets", 0, 46, 200, 20},
            {"gui/sprites/widget/tab", "gui/widgets", 0, 46, 200, 20},  // other tabs: dark (disabled look)
            {"gui/sprites/widget/tab_highlighted", "gui/widgets", 0, 66, 200, 20},
            {"gui/sprites/widget/tab_selected", "gui/widgets", 0, 66, 200, 20},  // current tab: normal button
            {"gui/sprites/widget/tab_selected_highlighted", "gui/widgets", 0, 86, 200, 20},
            {"gui/sprites/toast/advancement", "gui/toasts", 0, 0, 160, 32},  // 1.12+
            {"gui/sprites/toast/system", "gui/toasts", 0, 64, 160, 32},
    };

    /** Nine-slice borders for the legacy cut-outs (the system toast keeps its "!" icon out of the stretched middle). */
    private static int[] legacyBorders(String name) {
        return name.equals("gui/sprites/toast/system") ? new int[]{12, 4, 4, 4} : null;
    }

    private BufferedImage legacySprite(String name) {
        for (Object[] e : LEGACY_SPRITES) {
            if (!e[0].equals(name)) continue;
            BufferedImage atlas = texture((String) e[1]);
            if (atlas == null) return null;
            float k = atlas.getWidth() / 256f;
            int x = Math.round((Integer) e[2] * k), y = Math.round((Integer) e[3] * k);
            int w = Math.round((Integer) e[4] * k), h = Math.round((Integer) e[5] * k);
            if (x + w > atlas.getWidth() || y + h > atlas.getHeight()) return null;
            BufferedImage out = new BufferedImage((Integer) e[4], (Integer) e[5], BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = out.createGraphics();
            g.drawImage(atlas, 0, 0, out.getWidth(), out.getHeight(), x, y, x + w, y + h, null);
            g.dispose();
            return out;
        }
        return null;
    }

    /** Nine-slice borders {left, top, right, bottom} from the sprite's .mcmeta (gui sprites, 1.20.2+). */
    synchronized int[] borders(String name, int def) {
        if (slices.containsKey(name)) return slices.get(name);
        int[] b = {def, def, def, def};
        int[] lb = legacyBorders(name);
        if (lb != null) b = lb;
        String meta = text("textures/" + name + ".png.mcmeta");
        if (meta != null) {
            try {
                Object scaling = path(Json.parse(meta), "gui", "scaling");
                Object border = scaling instanceof Map ? ((Map<?, ?>) scaling).get("border") : null;
                if (border instanceof Number) {
                    int v = ((Number) border).intValue();
                    b = new int[]{v, v, v, v};
                } else if (border instanceof Map) {
                    Map<?, ?> m = (Map<?, ?>) border;
                    b = new int[]{num(m.get("left")), num(m.get("top")), num(m.get("right")), num(m.get("bottom"))};
                }
            } catch (Exception ignored) {
            }
        }
        slices.put(name, b);
        return b;
    }

    private static int num(Object o) {
        return o instanceof Number ? ((Number) o).intValue() : 0;
    }

    static Object path(Object o, String... keys) {
        for (String k : keys) {
            if (!(o instanceof Map)) return null;
            o = ((Map<?, ?>) o).get(k);
        }
        return o;
    }

    /**
     * Draws a sprite nine-sliced (edges and centre tiled, like Minecraft) into dest gui-px rect, scale = fb px per gui px.
     * Returns false if the sprite doesn't exist in this version.
     */
    boolean nineSlice(Graphics2D g, String name, int defBorder, int x, int y, int w, int h, int scale) {
        BufferedImage t = texture(name);
        if (t == null) return false;
        int[] b = borders(name, defBorder);
        int sw = t.getWidth(), sh = t.getHeight();
        int l = Math.min(b[0], w / 2), r = Math.min(b[2], w - l), tp = Math.min(b[1], h / 2), bt = Math.min(b[3], h - tp);
        int[] dx = {0, l, w - r, w}, sx = {0, b[0], sw - b[2], sw};
        int[] dy = {0, tp, h - bt, h}, sy = {0, b[1], sh - b[3], sh};
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 3; j++) {
                int dw = dx[i + 1] - dx[i], dh = dy[j + 1] - dy[j], tw = sx[i + 1] - sx[i], th = sy[j + 1] - sy[j];
                if (dw <= 0 || dh <= 0 || tw <= 0 || th <= 0) continue;
                for (int oy = 0; oy < dh; oy += th) {      // tile
                    for (int ox = 0; ox < dw; ox += tw) {
                        int cw = Math.min(tw, dw - ox), ch = Math.min(th, dh - oy);
                        int X = (x + dx[i] + ox) * scale, Y = (y + dy[j] + oy) * scale;
                        g.drawImage(t, X, Y, X + cw * scale, Y + ch * scale,
                                sx[i], sy[j], sx[i] + cw, sy[j] + ch, null);
                    }
                }
            }
        }
        return true;
    }

    /** Tiles a whole texture over a gui-px rect (menu backgrounds, separators). */
    boolean tile(Graphics2D g, String name, int x, int y, int w, int h, int scale) {
        BufferedImage t = texture(name);
        if (t == null) return false;
        for (int oy = 0; oy < h; oy += t.getHeight()) {
            for (int ox = 0; ox < w; ox += t.getWidth()) {
                int cw = Math.min(t.getWidth(), w - ox), ch = Math.min(t.getHeight(), h - oy);
                int X = (x + ox) * scale, Y = (y + oy) * scale;
                g.drawImage(t, X, Y, X + cw * scale, Y + ch * scale, 0, 0, cw, ch, null);
            }
        }
        return true;
    }

    /** Default-skin face (with hat layer) picked by name, like players without a skin. */
    // ================================================================== player heads

    /** Bumps when a downloaded skin arrives, so cached images that show heads can be redrawn. */
    volatile int skinVersion;
    private final Map<String, BufferedImage> skins = new HashMap<String, BufferedImage>();  // uuid -> real skin
    private final java.util.Set<String> skinRequested = new java.util.HashSet<String>();

    private static final String[] DEFAULT_SKINS = {
            "slim/alex", "slim/ari", "slim/efe", "slim/kai", "slim/makena", "slim/noor", "slim/steve", "slim/sunny", "slim/zuri",
            "wide/alex", "wide/ari", "wide/efe", "wide/kai", "wide/makena", "wide/noor", "wide/steve", "wide/sunny", "wide/zuri"};

    /** The UUID a server gives a player it could not verify (offline / non-premium). */
    static java.util.UUID offlineUuid(String name) {
        return java.util.UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /**
     * Same choice as the game: a premium player (random v4 UUID whose Mojang profile has this name) shows their real
     * skin; everyone else gets DefaultPlayerSkin for the offline UUID, exactly like the server assigns it.
     */
    private BufferedImage skinFor(String name, String uuid) {
        java.util.UUID u = null;
        try {
            if (uuid != null && !uuid.isEmpty()) {
                String h = uuid.replace("-", "");
                if (h.length() == 32) u = new java.util.UUID(Long.parseUnsignedLong(h.substring(0, 16), 16),
                        Long.parseUnsignedLong(h.substring(16), 16));
            }
        } catch (Exception ignored) {
        }
        if (u != null && u.version() == 4 && name != null) {
            String key = u.toString();
            synchronized (this) {
                if (skins.containsKey(key)) {
                    BufferedImage t = skins.get(key);
                    if (t != null) return t;
                } else if (skinRequested.add(key)) {
                    fetchSkin(key, name);
                }
            }
        }
        java.util.UUID off = offlineUuid(name == null ? "" : name);
        String path = DEFAULT_SKINS[Math.floorMod(off.hashCode(), DEFAULT_SKINS.length)];
        BufferedImage t = texture("entity/player/" + path);
        if (t == null && (off.hashCode() & 1) == 1) t = texture("entity/alex");  // DefaultPlayerSkin before 1.19.3
        if (t == null) t = texture("entity/steve");
        return t;
    }

    private void fetchSkin(final String uuid, final String name) {
        Thread th = new Thread(new Runnable() {
            @Override
            public void run() {
                BufferedImage img = null;
                try {
                    String prof = httpText("https://sessionserver.mojang.com/session/minecraft/profile/" + uuid.replace("-", ""));
                    Object root = prof == null ? null : Json.parse(prof);
                    Object pname = path(root, "name");
                    if (pname instanceof String && ((String) pname).equalsIgnoreCase(name)) {
                        Object props = path(root, "properties");
                        if (props instanceof List) {
                            for (Object p : (List<?>) props) {
                                if (!"textures".equals(path(p, "name"))) continue;
                                String json = new String(java.util.Base64.getDecoder().decode((String) path(p, "value")), "UTF-8");
                                Object url = path(Json.parse(json), "textures", "SKIN", "url");
                                if (url instanceof String && ((String) url).matches("https?://textures\\.minecraft\\.net/.*")) {
                                    java.net.URLConnection c = new URL(((String) url).replace("http://", "https://")).openConnection();
                                    c.setConnectTimeout(8000);
                                    c.setReadTimeout(8000);
                                    InputStream in = c.getInputStream();
                                    try {
                                        img = ImageIO.read(in);
                                    } finally {
                                        in.close();
                                    }
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
                synchronized (McAssets.this) {
                    skins.put(uuid, img);  // null = no real skin: keep the default
                }
                if (img != null) skinVersion++;
            }
        }, "enderlink-skin");
        th.setDaemon(true);
        th.start();
    }

    private static byte[] readAll(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) > 0; ) bo.write(buf, 0, n);
        return bo.toByteArray();
    }

    private static String httpText(String url) throws Exception {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        if (c.getResponseCode() != 200) return null;
        InputStream in = c.getInputStream();
        try {
            return new String(readAll(in), "UTF-8");
        } finally {
            in.close();
        }
    }

    void head(Graphics2D g, String name, String uuid, int x, int y, int size, int scale) {
        BufferedImage t = skinFor(name, uuid);
        int X = x * scale, Y = y * scale, S = size * scale;
        if (t == null) {
            g.setColor(new Color(0x6B4A2E));
            g.fillRect(X, Y, S, S);
            return;
        }
        g.drawImage(face(t), X, Y, S, S, null);
    }

    private final Map<BufferedImage, BufferedImage> faces = new java.util.WeakHashMap<BufferedImage, BufferedImage>();

    /**
     * The 8x8 face exactly as the game shows it (HttpTexture skin processing): the base layer is drawn fully opaque
     * (transparent pixels keep their colour, usually black), the hat layer keeps its alpha, and on old 64x32 skins a
     * hat layer without any transparent pixel is ignored ("Notch transparency hack").
     */
    private synchronized BufferedImage face(BufferedImage t) {
        BufferedImage f = faces.get(t);
        if (f != null) return f;
        int u = Math.max(1, t.getWidth() / 64);  // HD skins
        boolean legacy = t.getHeight() * 2 == t.getWidth();
        f = new BufferedImage(8 * u, 8 * u, BufferedImage.TYPE_INT_ARGB);
        boolean hatOpaque = true;
        for (int y = 0; y < 8 * u; y++) {
            for (int x = 0; x < 8 * u; x++) {
                f.setRGB(x, y, t.getRGB(8 * u + x, 8 * u + y) | 0xFF000000);
                if ((t.getRGB(40 * u + x, 8 * u + y) >>> 24) < 128) hatOpaque = false;
            }
        }
        if (!(legacy && hatOpaque)) {
            Graphics2D fg = f.createGraphics();
            fg.drawImage(t, 0, 0, 8 * u, 8 * u, 40 * u, 8 * u, 48 * u, 16 * u, null);
            fg.dispose();
        }
        faces.put(t, f);
        return f;
    }

    // ================================================================== font

    /** Minecraft's default font: bitmap providers (ascii.png, ...) + GNU Unifont for everything else (CJK). */
    static final class McFont {
        static final class Glyph {
            int[] rows;      // bit x set = pixel (x counted from the left of the glyph cell)
            int cellW;       // bitmap width in source pixels
            float px;        // gui px per source pixel (1 for 8px bitmaps, 0.5 for unifont)
            int left, width; // occupied columns
            float advance;   // gui px
            float top;       // gui px from the line top
        }

        private final Map<Integer, Glyph> bitmap = new HashMap<Integer, Glyph>();
        private volatile Map<Integer, String> unihex;  // codepoint -> hex rows
        private final Map<Integer, Glyph> uniCache = new HashMap<Integer, Glyph>();
        volatile int version;  // bumps when unifont finished loading

        void loadBitmaps(McAssets a) {
            String json = text("font/include/default.json");
            if (json == null) json = text("font/default.json");
            if (json == null) {
                loadLegacyAscii(a);
                return;
            }
            Object providers = path(Json.parse(json), "providers");
            if (!(providers instanceof List)) return;
            for (Object p : (List<?>) providers) {
                if (!(p instanceof Map)) continue;
                Map<?, ?> m = (Map<?, ?>) p;
                if (!"bitmap".equals(m.get("type"))) continue;
                String file = String.valueOf(m.get("file"));
                if (file.startsWith("minecraft:")) file = file.substring(10);
                BufferedImage img = a.texture(file.replace(".png", ""));
                Object chars = m.get("chars");
                if (img == null || !(chars instanceof List)) continue;
                List<?> rowsList = (List<?>) chars;
                int rows = rowsList.size();
                int cols = ((String) rowsList.get(0)).codePointCount(0, ((String) rowsList.get(0)).length());
                int cw = img.getWidth() / cols, ch = img.getHeight() / rows;
                float height = m.get("height") instanceof Number ? ((Number) m.get("height")).floatValue() : 8f;
                float ascent = m.get("ascent") instanceof Number ? ((Number) m.get("ascent")).floatValue() : 7f;
                float scale = height / ch;
                for (int r = 0; r < rows; r++) {
                    String row = (String) rowsList.get(r);
                    int c = 0;
                    for (int i = 0; i < row.length(); c++) {
                        int cp = row.codePointAt(i);
                        i += Character.charCount(cp);
                        if (cp == 0 || bitmap.containsKey(cp)) continue;
                        Glyph gl = new Glyph();
                        gl.rows = new int[ch];
                        gl.cellW = cw;
                        int maxX = -1;
                        for (int y = 0; y < ch; y++) {
                            for (int x = 0; x < cw && x < 31; x++) {
                                int argb = img.getRGB(c * cw + x, r * ch + y);
                                if ((argb >>> 24) != 0) {
                                    gl.rows[y] |= 1 << x;
                                    if (x > maxX) maxX = x;
                                }
                            }
                        }
                        gl.px = scale;
                        gl.left = 0;
                        gl.width = maxX + 1;
                        gl.advance = (int) (0.5f + (maxX + 1) * scale) + 1;
                        gl.top = 7 - ascent;
                        if (maxX >= 0 || cp == ' ') bitmap.put(cp, gl);
                    }
                }
            }
            Glyph space = new Glyph();
            space.rows = new int[0];
            space.advance = 4;
            bitmap.put((int) ' ', space);
        }

        /** Before 1.13 there is no font json: ascii.png is a 16x16 grid indexed by code point (32-126 used). */
        private void loadLegacyAscii(McAssets a) {
            BufferedImage img = a.texture("font/ascii");
            if (img != null) {
                int cw = img.getWidth() / 16, ch = img.getHeight() / 16;
                float scale = 8f / ch;
                for (int cp = 33; cp < 127; cp++) {
                    Glyph gl = new Glyph();
                    gl.rows = new int[ch];
                    gl.cellW = cw;
                    int maxX = -1;
                    for (int y = 0; y < ch; y++) {
                        for (int x = 0; x < cw && x < 31; x++) {
                            if ((img.getRGB((cp % 16) * cw + x, (cp / 16) * ch + y) >>> 24) != 0) {
                                gl.rows[y] |= 1 << x;
                                if (x > maxX) maxX = x;
                            }
                        }
                    }
                    if (maxX < 0) continue;
                    gl.px = scale;
                    gl.width = maxX + 1;
                    gl.advance = (int) (0.5f + (maxX + 1) * scale) + 1;
                    gl.top = 0;
                    bitmap.put(cp, gl);
                }
            }
            Glyph space = new Glyph();
            space.rows = new int[0];
            space.advance = 4;
            bitmap.put((int) ' ', space);
        }

        private byte[] glyphSizes;
        private boolean glyphSizesRead;
        private final Map<Integer, Glyph> pageCache = new HashMap<Integer, Glyph>();

        /**
         * 1.7 - 1.19 "legacy unicode" font: 16x16 glyph pages textures/font/unicode_page_XX.png, with each glyph's
         * first/last column in font/glyph_sizes.bin. This is what those versions show for Chinese.
         */
        private synchronized Glyph legacyUnicode(int cp) {
            if (cp > 0xFFFF) return null;
            if (pageCache.containsKey(cp)) return pageCache.get(cp);
            if (!glyphSizesRead) {
                glyphSizesRead = true;
                glyphSizes = bytes("font/glyph_sizes.bin");
            }
            Glyph g = null;
            int size = glyphSizes != null && cp < glyphSizes.length ? glyphSizes[cp] & 0xFF : 0;
            BufferedImage page = size == 0 ? null : McAssets.get().texture(String.format("font/unicode_page_%02x", cp >> 8));
            if (page != null) {
                int cell = page.getWidth() / 16, idx = cp & 0xFF;
                float k = cell / 16f;
                int start = (int) ((size >>> 4) * k), end = (int) (((size & 15) + 1) * k);
                if (cell <= 31 && end > start) {
                    g = new Glyph();
                    g.rows = new int[cell];
                    g.cellW = cell;
                    for (int y = 0; y < cell; y++) {
                        for (int x = start; x < end; x++) {
                            if ((page.getRGB((idx % 16) * cell + x, (idx / 16) * cell + y) >>> 24) != 0) g.rows[y] |= 1 << x;
                        }
                    }
                    g.px = 8f / cell;
                    g.left = start;
                    g.width = end - start;
                    g.advance = ((size & 15) + 1 - (size >>> 4)) / 2f + 1;  // FontRenderer.renderUnicodeChar
                    g.top = 0;
                }
            }
            pageCache.put(cp, g);
            return g;
        }

        private static byte[] bytes(String path) {
            InputStream in = open(path);
            if (in == null) return null;
            try {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) bo.write(b, 0, n);
                return bo.toByteArray();
            } catch (Exception e) {
                return null;
            } finally {
                try { in.close(); } catch (Exception ignored) {}
            }
        }

        /** Unifont from the launcher's assets folder (minecraft/font/unifont.zip). */
        void loadUnifont() {
            try {
                File zip = findUnifont();
                if (zip == null) return;
                Map<Integer, String> map = new HashMap<Integer, String>(80000);
                ZipFile z = new ZipFile(zip);
                try {
                    for (java.util.Enumeration<? extends ZipEntry> en = z.entries(); en.hasMoreElements(); ) {
                        ZipEntry e = en.nextElement();
                        if (!e.getName().endsWith(".hex")) continue;
                        BufferedReader r = new BufferedReader(new InputStreamReader(z.getInputStream(e), "US-ASCII"));
                        String line;
                        while ((line = r.readLine()) != null) {
                            int colon = line.indexOf(':');
                            if (colon <= 0) continue;
                            map.put(Integer.parseInt(line.substring(0, colon), 16), line.substring(colon + 1));
                        }
                    }
                } finally {
                    z.close();
                }
                unihex = map;
                version++;
            } catch (Exception ignored) {
            }
        }

        private static File findUnifont() throws Exception {
            List<File> roots = new ArrayList<File>();
            String[] cmd = System.getProperty("sun.java.command", "").split(" ");
            String index = null;
            for (int i = 0; i + 1 < cmd.length; i++) {
                if ("--assetsDir".equals(cmd[i])) roots.add(new File(cmd[i + 1]));
                if ("--assetIndex".equals(cmd[i])) index = cmd[i + 1];
            }
            // <launcher root>/libraries/... on the classpath -> <launcher root>/assets (Prism, vanilla, HMCL, PCL)
            for (String e : System.getProperty("java.class.path", "").split(File.pathSeparator)) {
                int k = e.replace('\\', '/').indexOf("/libraries/");
                if (k > 0) roots.add(new File(e.substring(0, k), "assets"));
            }
            String home = System.getProperty("user.home");
            roots.add(new File(System.getenv("APPDATA") == null ? home : System.getenv("APPDATA"), ".minecraft/assets"));
            roots.add(new File(home, "Library/Application Support/minecraft/assets"));
            for (File root : roots) {
                File idx = new File(root, "indexes");
                File[] files = idx.listFiles();
                if (files == null) continue;
                List<File> order = new ArrayList<File>();
                if (index != null) order.add(new File(idx, index + ".json"));
                java.util.Arrays.sort(files, new java.util.Comparator<File>() {
                    @Override
                    public int compare(File a, File b) {
                        return Long.compare(b.lastModified(), a.lastModified());
                    }
                });
                order.addAll(java.util.Arrays.asList(files));
                for (File f : order) {
                    if (!f.isFile()) continue;
                    String s = new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8");
                    int at = s.indexOf("\"minecraft/font/unifont.zip\"");
                    if (at < 0) continue;
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"hash\"\\s*:\\s*\"([0-9a-f]{40})\"").matcher(s);
                    if (!m.find(at)) continue;
                    String h = m.group(1);
                    File obj = new File(root, "objects/" + h.substring(0, 2) + "/" + h);
                    if (obj.isFile()) return obj;
                }
            }
            return null;
        }

        private Glyph unifont(int cp) {
            Glyph g = uniCache.get(cp);
            if (g != null || unihex == null) return g;
            String hex = unihex.get(cp);
            if (hex == null) return null;
            int w = hex.length() * 4 / 16;  // 16 rows: 32 hex chars = 8 px wide, 64 = 16 px wide
            if (w <= 0) return null;
            g = new Glyph();
            g.rows = new int[16];
            g.cellW = w;
            int min = w, max = -1, per = w / 4;
            for (int y = 0; y < 16; y++) {
                long bits = Long.parseLong(hex.substring(y * per, (y + 1) * per), 16);
                int row = 0;
                for (int x = 0; x < w; x++) {
                    if ((bits >> (w - 1 - x) & 1) != 0) {
                        row |= 1 << x;
                        min = Math.min(min, x);
                        max = Math.max(max, x);
                    }
                }
                g.rows[y] = row;
            }
            g.px = 0.5f;
            g.left = max < 0 ? 0 : min;
            g.width = max < 0 ? 0 : max - min + 1;
            g.advance = max < 0 ? 4 : (max - min + 1) / 2f + 1;
            g.top = -0.5f;
            uniCache.put(cp, g);
            return g;
        }

        private Glyph glyph(int cp) {
            Glyph g = bitmap.get(cp);
            if (g == null) g = legacyUnicode(cp);  // the game's own font before 1.20
            return g != null ? g : unifont(cp);
        }

        /** Width in gui px. */
        float width(String s) {
            float w = 0;
            for (int i = 0; i < s.length(); ) {
                int cp = s.codePointAt(i);
                i += Character.charCount(cp);
                Glyph g = glyph(cp);
                w += g != null ? g.advance : 8;
            }
            return w;
        }

        String ellipsize(String s, float max) {
            if (s == null) return "";
            if (width(s) <= max) return s;
            String e = "...";
            float ew = width(e);
            StringBuilder b = new StringBuilder();
            float w = 0;
            for (int i = 0; i < s.length(); ) {
                int cp = s.codePointAt(i);
                Glyph g = glyph(cp);
                float a = g != null ? g.advance : 8;
                if (w + a + ew > max) break;
                b.appendCodePoint(cp);
                w += a;
                i += Character.charCount(cp);
            }
            return b + e;
        }

        /**
         * Draws like Minecraft: x/y = line top-left in gui px, {@code size} = gui px per font pixel row (1 normal, 2 big),
         * {@code scale} = fb px per gui px. Shadow is the colour at 1/4 brightness offset by one font pixel.
         */
        void draw(Graphics2D g, String s, float x, float y, int rgb, boolean shadow, float size, int scale) {
            if (shadow) drawRaw(g, s, x + size, y + size, (rgb & 0xFCFCFC) >> 2, size, scale);
            drawRaw(g, s, x, y, rgb, size, scale);
        }

        private void drawRaw(Graphics2D g, String s, float x, float y, int rgb, float size, int scale) {
            g.setColor(new Color(rgb));
            for (int i = 0; i < s.length(); ) {
                int cp = s.codePointAt(i);
                i += Character.charCount(cp);
                Glyph gl = glyph(cp);
                if (gl == null) {
                    fallback(g, cp, x, y, rgb, size, scale);
                    x += 8 * size;
                    continue;
                }
                float p = gl.px * size * scale;  // fb px per glyph pixel
                float ox = x * scale - gl.left * p, oy = (y + gl.top * size) * scale;
                for (int r = 0; r < gl.rows.length; r++) {
                    int bits = gl.rows[r];
                    if (bits == 0) continue;
                    int y0 = Math.round(oy + r * p), y1 = Math.round(oy + (r + 1) * p);
                    for (int c = 0; c < gl.cellW; c++) {
                        if ((bits >> c & 1) == 0) continue;
                        int x0 = Math.round(ox + c * p), x1 = Math.round(ox + (c + 1) * p);
                        g.fillRect(x0, y0, Math.max(1, x1 - x0), Math.max(1, y1 - y0));
                    }
                }
                x += gl.advance * size;
            }
        }

        /** Unifont not available (yet): system font at the same size. */
        private static void fallback(Graphics2D g, int cp, float x, float y, int rgb, float size, int scale) {
            Font f = new Font("SansSerif", Font.PLAIN, Math.max(1, Math.round(8 * size * scale)));
            g.setFont(f);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_OFF);
            g.drawString(new String(Character.toChars(cp)), x * scale, (y + 7 * size) * scale);
        }
    }

    // ================================================================== tiny JSON reader (font/.mcmeta files)

    static final class Json {
        private final String s;
        private int i;

        private Json(String s) {
            this.s = s;
        }

        static Object parse(String s) {
            return new Json(s).value();
        }

        private void ws() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        }

        private Object value() {
            ws();
            char c = s.charAt(i);
            if (c == '{') {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                i++;
                ws();
                if (s.charAt(i) == '}') {
                    i++;
                    return m;
                }
                while (true) {
                    ws();
                    String k = string();
                    ws();
                    i++;  // ':'
                    m.put(k, value());
                    ws();
                    if (s.charAt(i++) == '}') return m;
                }
            }
            if (c == '[') {
                List<Object> l = new ArrayList<Object>();
                i++;
                ws();
                if (s.charAt(i) == ']') {
                    i++;
                    return l;
                }
                while (true) {
                    l.add(value());
                    ws();
                    if (s.charAt(i++) == ']') return l;
                }
            }
            if (c == '"') return string();
            int st = i;
            while (i < s.length() && ",}] \t\r\n".indexOf(s.charAt(i)) < 0) i++;
            String t = s.substring(st, i);
            if (t.equals("true")) return Boolean.TRUE;
            if (t.equals("false")) return Boolean.FALSE;
            if (t.equals("null")) return null;
            return Double.parseDouble(t);
        }

        private String string() {
            StringBuilder b = new StringBuilder();
            i++;  // opening quote
            while (true) {
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c != '\\') {
                    b.append(c);
                    continue;
                }
                char e = s.charAt(i++);
                switch (e) {
                    case 'u':
                        b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        i += 4;
                        break;
                    case 'n': b.append('\n'); break;
                    case 't': b.append('\t'); break;
                    case 'r': b.append('\r'); break;
                    case 'b': b.append('\b'); break;
                    case 'f': b.append('\f'); break;
                    default: b.append(e);
                }
            }
        }
    }
}
