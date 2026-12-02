package mcsteam.overlay;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.util.ArrayList;
import java.util.List;

/**
 * Painter for the panel and notifications in Minecraft's own style, using the game's textures
 * (popup frame, buttons, tabs, text field, system toast, default-skin heads) and its bitmap font
 * (ascii.png + Unifont for CJK), all read from the installed game by {@link McAssets}.
 *
 * Layout is in Minecraft GUI pixels; one GUI pixel = {@code gs} framebuffer pixels (the game's GUI scale),
 * so the overlay is exactly as big as the game's own menus.
 */
final class Ui {
    // ---- Minecraft text colours (formatting codes)
    static final int WHITE = 0xFFFFFF, GRAY = 0xAAAAAA, DARK_GRAY = 0x555555, YELLOW = 0xFFFF55, GREEN = 0x55FF55,
            RED = 0xFF5555, AQUA = 0x55FFFF, TOAST_TITLE = 0xFFFF00, LABEL = 0xA0A0A0;

    static final float PANEL_W = 200;  // gui px (max)
    static final float MARGIN = 4;     // gui px
    static final int TAB_YOU = 0, TAB_ROOMS = 1, TAB_JOIN = 2;
    static final int ROW_H = 30;

    static final class Hit {
        final String id;
        final int x, y, w, h;

        Hit(String id, int x, int y, int w, int h) {
            this.id = id;
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
        }

        boolean contains(int px, int py) {
            return px >= x && py >= y && px < x + w && py < y + h;
        }
    }

    static final class World {
        String code, host, motd, source;
        boolean resolved;
    }

    static final class Player {
        String name, route;
    }

    /** Parsed bridge state ("key\tvalue" lines from the native bridge). */
    static final class State {
        String status = "connecting", error = "", name = "", nat = "?", code = "", motd = "";
        boolean hosting;
        final List<Player> players = new ArrayList<Player>();
        final List<World> worlds = new ArrayList<World>();

        static State parse(String s) {
            State st = new State();
            for (String line : s.split("\n")) {
                String[] f = line.split("\t", -1);
                if (f.length < 2) continue;
                String k = f[0], v = f[1];
                if (k.equals("status")) st.status = v;
                else if (k.equals("error")) st.error = v;
                else if (k.equals("name")) st.name = v;
                else if (k.equals("nat")) st.nat = v;
                else if (k.equals("hosting")) st.hosting = v.equals("1");
                else if (k.equals("code")) st.code = v;
                else if (k.equals("motd")) st.motd = v;
                else if (k.equals("player")) {
                    Player p = new Player();
                    p.name = v;
                    p.route = f.length > 2 ? f[2] : "";
                    st.players.add(p);
                } else if (k.equals("world") && f.length >= 6) {
                    World w = new World();
                    w.code = f[1];
                    w.host = f[2];
                    w.motd = f[3];
                    w.resolved = f[4].equals("1");
                    w.source = f[5];
                    st.worlds.add(w);
                }
            }
            return st;
        }
    }

    /** What the panel shows right now (owned by Overlay). */
    static final class View {
        int tab = TAB_YOU;
        String hover = "";
        String input = "";
        boolean focused, caret;
        float scroll;
    }

    private final int gs;           // fb px per gui px
    private final int guiW, guiH;
    private final McAssets mc = McAssets.get();
    private final McAssets.McFont font = mc.font;

    Ui(int guiScale, int fbW, int fbH) {
        gs = Math.max(1, guiScale);
        guiW = fbW / gs;
        guiH = fbH / gs;
    }

    int px(float guiPx) {
        return Math.round(guiPx * gs);
    }

    int fontVersion() {
        return font.version;
    }

    static int[] pixels(BufferedImage img) {
        return ((DataBufferInt) img.getRaster().getDataBuffer()).getData();
    }

    private Graphics2D g2(BufferedImage img) {
        Graphics2D g = img.createGraphics();
        // pixel art: never smooth anything
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_OFF);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_SPEED);
        return g;
    }

    // ---- primitives in gui px
    private void fill(Graphics2D g, int x, int y, int w, int h, int argb) {
        g.setColor(new Color(argb, true));
        g.fillRect(x * gs, y * gs, w * gs, h * gs);
    }

    private void text(Graphics2D g, String s, float x, float y, int rgb, float maxW) {
        font.draw(g, font.ellipsize(s, maxW), x, y, rgb, true, 1, gs);
    }

    private void textCentered(Graphics2D g, String s, float cx, float y, int rgb, float maxW) {
        String e = font.ellipsize(s, maxW);
        font.draw(g, e, cx - font.width(e) / 2f, y, rgb, true, 1, gs);
    }

    /** Vanilla button: widget/button sprite (highlighted on hover), white label with shadow. */
    private void button(Graphics2D g, List<Hit> hits, String id, String label, int x, int y, int w, int h, String hover) {
        boolean hv = id.equals(hover);
        if (!mc.nineSlice(g, hv ? "gui/sprites/widget/button_highlighted" : "gui/sprites/widget/button", 3, x, y, w, h, gs)) {
            fill(g, x, y, w, h, hv ? 0xFF8B8B8B : 0xFF6F6F6F);  // pre-1.20.2: plain stone-grey button
            fill(g, x, y, w, 1, 0xFFAAAAAA);
            fill(g, x, y + h - 1, w, 1, 0xFF000000);
        }
        textCentered(g, label, x + w / 2f, y + (h - 8) / 2f, WHITE, w - 8);
        hits.add(new Hit(id, x * gs, y * gs, w * gs, h * gs));
    }

    private void tab(Graphics2D g, List<Hit> hits, int i, String label, int x, int y, int w, int h, boolean sel, String hover) {
        boolean hv = ("tab" + i).equals(hover);
        String sprite = "gui/sprites/widget/" + (sel ? (hv ? "tab_selected_highlighted" : "tab_selected") : (hv ? "tab_highlighted" : "tab"));
        if (!mc.nineSlice(g, sprite, 2, x, y, w, h, gs)) fill(g, x, y, w, h, sel ? 0xFF555555 : 0xFF2B2B2B);
        textCentered(g, label, x + w / 2f, y + (h - 8) / 2f + 1, sel ? WHITE : GRAY, w - 6);
        hits.add(new Hit("tab" + i, x * gs, y * gs, w * gs, h * gs));
    }

    // ================================================================== panel

    int panelWidth() {
        return (int) Math.min(PANEL_W, Math.max(150, guiW / 2 - MARGIN * 2));
    }

    BufferedImage panel(State st, View v, int fbH, List<Hit> hits) {
        int W = panelWidth(), H = Math.max(120, guiH - (int) MARGIN * 2);
        BufferedImage img = new BufferedImage(W * gs, H * gs, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = g2(img);
        // dark translucent menu like the in-game options screens, with a slot-style bevel border
        fill(g, 0, 0, W, H, 0xF0101010);
        mc.tile(g, "gui/inworld_menu_list_background", 2, 2, W - 4, H - 4, gs);
        fill(g, 0, 0, W, 1, 0xFF000000);
        fill(g, 0, H - 1, W, 1, 0xFF000000);
        fill(g, 0, 0, 1, H, 0xFF000000);
        fill(g, W - 1, 0, 1, H, 0xFF000000);
        fill(g, 1, 1, W - 2, 1, 0xFF5A5A5A);
        fill(g, 1, H - 2, W - 2, 1, 0xFF2A2A2A);
        fill(g, 1, 1, 1, H - 2, 0xFF5A5A5A);
        fill(g, W - 2, 1, 1, H - 2, 0xFF2A2A2A);

        // ---- tabs (create-world style) + header separator
        String[] names = {"你", "房间", "加入"};
        int tx = 6, tw = (W - 12) / 3, th = 20, ty = 6;
        for (int i = 0; i < 3; i++) tab(g, hits, i, names[i], tx + i * tw, ty, tw, th, v.tab == i, v.hover);
        if (!mc.tile(g, "gui/header_separator", 6, ty + th, W - 12, 2, gs)) fill(g, 6, ty + th, W - 12, 1, 0xFF555555);

        int y = ty + th + 8, bottom = H - 30;
        g.setClip(0, y * gs - gs * 2, img.getWidth(), Math.max(0, (bottom - y + 2) * gs));
        if (v.tab == TAB_YOU) youTab(g, st, v, hits, y, W);
        else if (v.tab == TAB_ROOMS) roomsTab(g, st, v, hits, y, W, bottom);
        else joinTab(g, st, v, hits, y, W);
        g.setClip(null);

        // ---- footer
        if (!mc.tile(g, "gui/footer_separator", 6, H - 28, W - 12, 2, gs)) fill(g, 6, H - 28, W - 12, 1, 0xFF555555);
        int sc = st.status.equals("online") ? GREEN : st.status.equals("error") ? RED : YELLOW;
        String s1 = st.status.equals("online") ? "EOS 已连接" : st.status.equals("error") ? "EOS " + st.error
                : "正在连接 EOS...";
        textCentered(g, s1, W / 2f, H - 22, sc, W - 12);
        textCentered(g, "NAT " + st.nat + " · Shift+F3 关闭", W / 2f, H - 12, DARK_GRAY, W - 12);
        g.dispose();
        return img;
    }

    private void youTab(Graphics2D g, State st, View v, List<Hit> hits, int y, int W) {
        String name = st.name.isEmpty() ? "Player" : st.name;
        mc.head(g, name, 8, y, 24, gs);
        text(g, name, 38, y + 3, WHITE, W - 46);
        boolean on = st.status.equals("online");
        text(g, on ? "● 在线" : st.status.equals("error") ? "● 连接失败" : "● 连接中...",
                38, y + 14, on ? GREEN : st.status.equals("error") ? RED : YELLOW, W - 46);
        y += 34;

        if (!st.hosting) {
            text(g, "还没有开房", 8, y, WHITE, W - 16);
            text(g, "进入世界后按 Esc →", 8, y + 14, GRAY, W - 16);
            text(g, "「对局域网开放」就会自动", 8, y + 25, GRAY, W - 16);
            text(g, "创建房间并生成房间码。", 8, y + 36, GRAY, W - 16);
            return;
        }
        text(g, "房间码", 8, y, LABEL, W - 16);
        // the code, double size like a title
        String code = st.code;
        float cw = font.width(code) * 2;
        font.draw(g, code, (W - cw) / 2f, y + 12, YELLOW, true, 2, gs);
        y += 34;
        button(g, hits, "copy", "复制房间码", 8, y, W - 16, 20, v.hover);
        y += 30;

        String head = "你的世界 - " + (st.motd.isEmpty() ? "Minecraft" : st.motd);
        String count = (st.players.size() + 1) + " 人";
        text(g, head, 8, y, GRAY, W - 24 - font.width(count));
        text(g, count, W - 8 - font.width(count), y, GRAY, 40);
        y += 12;
        y = playerRow(g, name, "房主", AQUA, y, W);
        for (Player p : st.players) {
            boolean direct = "直连".equals(p.route);
            y = playerRow(g, p.name, p.route == null || p.route.isEmpty() ? "已连接" : p.route, direct ? GREEN : YELLOW, y, W);
        }
    }

    private int playerRow(Graphics2D g, String name, String tag, int tagColor, int y, int W) {
        mc.head(g, name, 8, y + 2, 12, gs);
        float tw = font.width(tag);
        text(g, name, 24, y + 4, WHITE, W - 40 - tw);
        text(g, tag, W - 8 - tw, y + 4, tagColor, 60);
        return y + 16;
    }

    private void roomsTab(Graphics2D g, State st, View v, List<Hit> hits, int y, int W, int bottom) {
        text(g, "可加入的房间 (" + st.worlds.size() + ")", 8, y, WHITE, W - 16);
        y += 14;
        if (st.worlds.isEmpty()) {
            text(g, "还没有房间。", 8, y + 4, GRAY, W - 16);
            text(g, "在「加入」页输入房主给你的", 8, y + 18, GRAY, W - 16);
            text(g, "房间码。", 8, y + 29, GRAY, W - 16);
            return;
        }
        int top = y;
        float ly = y - v.scroll;
        for (World w : st.worlds) {
            int ry = Math.round(ly);
            String row = "row:" + w.code, join = "join:" + w.code;
            boolean hv = row.equals(v.hover) || join.equals(v.hover);
            boolean visible = ry + ROW_H > top && ry < bottom;
            if (hv) {  // server-list style selection outline
                fill(g, 6, ry, W - 12, ROW_H - 2, 0xFF808080);
                fill(g, 7, ry + 1, W - 14, ROW_H - 4, 0xFF000000);
            }
            if (visible) hits.add(new Hit(row, 6 * gs, ry * gs, (W - 12) * gs, (ROW_H - 2) * gs));
            String host = w.resolved ? w.host : w.code;
            mc.head(g, host, 9, ry + 3, 22, gs);
            int bw = 34;
            text(g, w.resolved ? w.host : "房间 " + w.code, 35, ry + 4, WHITE, W - 46 - bw);
            if (w.resolved) {
                text(g, w.motd + " · " + w.code, 35, ry + 15, GRAY, W - 46 - bw);
                if (visible) button(g, hits, join, "加入", W - 8 - bw, ry + 4, bw, 20, v.hover);
            } else {
                // the LAN scanner's "O o o"
                long t = System.currentTimeMillis() / 300 % 4;
                String dots = t == 0 ? "O o o" : t == 1 ? "o O o" : t == 2 ? "o o O" : "o O o";
                text(g, "正在查找 " + dots, 35, ry + 15, DARK_GRAY, W - 46);
            }
            ly += ROW_H;
        }
    }

    private void joinTab(Graphics2D g, State st, View v, List<Hit> hits, int y, int W) {
        text(g, "房间码", 8, y, LABEL, W - 16);
        y += 11;
        int fw = W - 16;
        boolean hv = "field".equals(v.hover);
        String sprite = v.focused || hv ? "gui/sprites/widget/text_field_highlighted" : "gui/sprites/widget/text_field";
        if (!mc.nineSlice(g, sprite, 1, 8, y, fw, 20, gs)) {
            fill(g, 8, y, fw, 20, v.focused ? 0xFFFFFFFF : 0xFFA0A0A0);
            fill(g, 9, y + 1, fw - 2, 18, 0xFF000000);
        }
        hits.add(new Hit("field", 8 * gs, y * gs, fw * gs, 20 * gs));
        if (v.input.isEmpty() && !v.focused) {
            text(g, "例如 K7Q2-9FMX", 12, y + 6, DARK_GRAY, fw - 8);
        } else {
            // vanilla text field: light grey text, blinking "_" caret at the end
            text(g, v.input + (v.focused && v.caret ? "_" : ""), 12, y + 6, 0xE0E0E0, fw - 8);
        }
        y += 26;
        button(g, hits, "join", "加入", 8, y, W - 16, 20, v.hover);
        y += 30;
        text(g, "房间码是 8 位字母和数字。", 8, y, GRAY, W - 16);
        text(g, "找到房间后会自动连接，", 8, y + 11, GRAY, W - 16);
        text(g, "也可以用 Ctrl+V 粘贴。", 8, y + 22, GRAY, W - 16);
        if (!st.status.equals("online")) text(g, "正在连接 EOS，稍等...", 8, y + 38, YELLOW, W - 16);
    }

    /** Height of the rooms list content (gui px), for scroll clamping. */
    static float listHeight(State st) {
        return st.worlds.size() * ROW_H;
    }

    // ================================================================== notifications

    /** Minecraft system toast (the dark-blue one with the yellow title); player events get a head instead of "!". */
    BufferedImage toast(String kind, String title, String body) {
        boolean two = body != null && !body.isEmpty();
        boolean person = kind.equals("join") || kind.equals("leave") || kind.equals("found");
        int textX = person ? 30 : 18;
        int w = (int) Math.max(160, textX + 6 + Math.max(font.width(title), two ? font.width(body) : 0));
        w = Math.min(w, Math.max(160, guiW / 2));
        int h = two ? 32 : 26;
        BufferedImage img = new BufferedImage(w * gs, h * gs, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = g2(img);
        String sprite = person ? "gui/sprites/toast/advancement" : "gui/sprites/toast/system";
        if (!mc.nineSlice(g, sprite, 4, 0, 0, w, h, gs)) {
            fill(g, 0, 0, w, h, 0xF0101030);
            fill(g, 0, 0, w, 1, 0xFF404080);
        }
        if (person) {
            String who = title.split(" ")[0];
            mc.head(g, who, 8, (h - 16) / 2, 16, gs);
        }
        int titleColor = kind.equals("error") ? RED : person ? (kind.equals("leave") ? GRAY : YELLOW) : TOAST_TITLE;
        font.draw(g, font.ellipsize(title, w - textX - 6), textX, two ? 7 : 9, titleColor, false, 1, gs);
        if (two) font.draw(g, font.ellipsize(body, w - textX - 6), textX, 18, WHITE, false, 1, gs);
        g.dispose();
        return img;
    }
}
