package mcsteam.overlay;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.geom.Arc2D;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Java2D painter for the panel and the notifications, modelled on the Epic Games social overlay:
 * floating near-black panel with large radius, tab bar with a light pill for the selected tab,
 * bold titles, pill inputs, sky-blue primary buttons with dark text, flat rows, pastel avatars.
 *
 * All sizes are logical px (designed for a 1080p screen at Minecraft GUI scale 3); {@code s}
 * converts to framebuffer px. Images are straight (non-premultiplied) ARGB.
 */
final class Ui {
    // ---- Epic overlay palette
    static final Color PANEL = new Color(18, 18, 22, 250);
    static final Color PANEL_EDGE = new Color(255, 255, 255, 16);
    static final Color TABBAR = new Color(33, 33, 38);
    static final Color TAB_SEL = new Color(201, 201, 205);
    static final Color TAB_HOVER = new Color(48, 48, 54);
    static final Color SURFACE = new Color(28, 28, 33);
    static final Color SURFACE_HOVER = new Color(37, 37, 43);
    static final Color LINE = new Color(255, 255, 255, 26);
    static final Color TEXT = new Color(244, 244, 246);
    static final Color HEAD = new Color(210, 210, 214);
    static final Color SUB = new Color(152, 152, 160);
    static final Color FAINT = new Color(112, 112, 120);
    static final Color ICON = new Color(200, 200, 204);
    static final Color DARK = new Color(16, 16, 20);
    static final Color SKY = new Color(38, 187, 255);
    static final Color SKY_HOVER = new Color(96, 206, 255);
    static final Color BTN2 = new Color(36, 36, 42);
    static final Color BTN2_HOVER = new Color(50, 50, 57);
    static final Color ONLINE = new Color(91, 227, 106);
    static final Color AWAY = new Color(250, 190, 70);
    static final Color ERROR = new Color(255, 104, 104);
    static final Color YOU_BG = new Color(20, 58, 82);

    static final float PANEL_W = 380, MARGIN = 12;
    static final int TAB_YOU = 0, TAB_ROOMS = 1, TAB_JOIN = 2;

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
        String status = "connecting", error = "", name = "", mode = "anonymous", nat = "?", code = "", motd = "";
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
                else if (k.equals("mode")) st.mode = v;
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

    // ---- fonts
    private static String sans, mono;

    private static synchronized void pickFonts() {
        if (sans != null) return;
        Set<String> have = new HashSet<String>(Arrays.asList(
                GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames()));
        sans = first(have, "Microsoft YaHei UI", "Microsoft YaHei", "PingFang SC", "Hiragino Sans GB",
                "Noto Sans CJK SC", "Source Han Sans SC", "WenQuanYi Micro Hei", "SansSerif");
        mono = first(have, "Cascadia Mono", "Consolas", "SF Mono", "Menlo", "JetBrains Mono", "Monospaced");
    }

    private static String first(Set<String> have, String... names) {
        for (String n : names) if (have.contains(n)) return n;
        return names[names.length - 1];
    }

    final float s;      // fb px per logical px
    private final int align;  // image sizes are multiples of this (Minecraft GUI scale) to stay pixel-exact

    Ui(float scale, int align) {
        this.s = scale;
        this.align = Math.max(1, align);
        pickFonts();
    }

    private Font font(int style, float size) {
        return new Font(sans, style, Math.max(1, Math.round(size * s)));
    }

    private Font monoFont(float size) {
        return new Font(mono, Font.BOLD, Math.max(1, Math.round(size * s)));
    }

    int px(float v) {
        return Math.round(v * s);
    }

    int alignUp(int v) {
        return (v + align - 1) / align * align;
    }

    private static Graphics2D g2(BufferedImage img) {
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        return g;
    }

    static int[] pixels(BufferedImage img) {
        return ((DataBufferInt) img.getRaster().getDataBuffer()).getData();
    }

    // ---- primitives
    private RoundRectangle2D rr(float x, float y, float w, float h, float r) {
        return new RoundRectangle2D.Float(px(x), px(y), px(w), px(h), px(r * 2), px(r * 2));
    }

    private void fill(Graphics2D g, Shape sh, Color c) {
        g.setColor(c);
        g.fill(sh);
    }

    private void text(Graphics2D g, String t, float x, float baseline, Font f, Color c, float maxW) {
        g.setFont(f);
        g.setColor(c);
        g.drawString(ellipsize(g.getFontMetrics(), t, px(maxW)), px(x), px(baseline));
    }

    private void textCentered(Graphics2D g, String t, float cx, float baseline, Font f, Color c, float maxW) {
        g.setFont(f);
        g.setColor(c);
        String e = ellipsize(g.getFontMetrics(), t, px(maxW));
        g.drawString(e, px(cx) - g.getFontMetrics().stringWidth(e) / 2, px(baseline));
    }

    private float textWidth(Graphics2D g, String t, Font f) {
        g.setFont(f);
        return g.getFontMetrics().stringWidth(t) / s;
    }

    private static String ellipsize(FontMetrics fm, String t, int maxW) {
        if (t == null) return "";
        if (fm.stringWidth(t) <= maxW) return t;
        String e = "…";
        int n = t.length();
        while (n > 0 && fm.stringWidth(t.substring(0, n) + e) > maxW) n--;
        return t.substring(0, n) + e;
    }

    private void stroke(Graphics2D g, Color c, float w) {
        g.setColor(c);
        g.setStroke(new BasicStroke(Math.max(1f, w * s), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
    }

    /** Pastel gradient avatar with a dark initial, optional presence dot with a ring (Epic style). */
    private void avatar(Graphics2D g, float x, float y, float d, String name, Color dot, Color ring) {
        Color[] grad = pastel(name);
        g.setPaint(new GradientPaint(px(x), px(y), grad[0], px(x + d), px(y + d), grad[1]));
        g.fill(new Ellipse2D.Float(px(x), px(y), px(d), px(d)));
        String ch = name == null || name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase();
        g.setFont(font(Font.PLAIN, d * 0.44f));
        g.setColor(DARK);
        FontMetrics fm = g.getFontMetrics();
        g.drawString(ch, px(x + d / 2) - fm.stringWidth(ch) / 2, px(y + d / 2) + (fm.getAscent() - fm.getDescent()) / 2);
        if (dot != null) {
            float r = Math.max(8, d * 0.3f), ring2 = Math.max(2.5f, d * 0.07f);
            float cx = x + d - r * 0.55f, cy = y + d - r * 0.55f;
            fill(g, new Ellipse2D.Float(px(cx - r / 2 - ring2), px(cy - r / 2 - ring2), px(r + ring2 * 2), px(r + ring2 * 2)), ring);
            fill(g, new Ellipse2D.Float(px(cx - r / 2), px(cy - r / 2), px(r), px(r)), dot);
        }
    }

    private static Color[] pastel(String name) {
        Color[][] p = {
                {new Color(196, 244, 236), new Color(54, 193, 176)},
                {new Color(255, 230, 160), new Color(255, 154, 77)},
                {new Color(228, 206, 255), new Color(155, 107, 255)},
                {new Color(255, 206, 228), new Color(240, 96, 158)},
                {new Color(205, 232, 255), new Color(63, 162, 255)},
                {new Color(220, 247, 186), new Color(108, 203, 78)},
        };
        return p[Math.abs((name == null ? 0 : name.hashCode()) % p.length)];
    }

    private void primaryButton(Graphics2D g, List<Hit> hits, String id, String label, float x, float y, float w,
                               float h, String hover) {
        fill(g, rr(x, y, w, h, 10), id.equals(hover) ? SKY_HOVER : SKY);
        textCentered(g, label, x + w / 2, y + h / 2 + 5.5f, font(Font.PLAIN, 15), DARK, w - 16);
        hits.add(new Hit(id, px(x), px(y), px(w), px(h)));
    }

    private void chipButton(Graphics2D g, List<Hit> hits, String id, String label, float x, float y, float w, float h,
                            String hover, boolean live) {
        fill(g, rr(x, y, w, h, 8), id.equals(hover) ? BTN2_HOVER : BTN2);
        g.setColor(LINE);
        g.setStroke(new BasicStroke(Math.max(1f, s)));
        g.draw(rr(x, y, w, h, 8));
        textCentered(g, label, x + w / 2, y + h / 2 + 5, font(Font.PLAIN, 13), live ? TEXT : SUB, w - 10);
        hits.add(new Hit(id, px(x), px(y), px(w), px(h)));
    }

    // ---- icons (outline, Epic-like)
    private void iconPeople(Graphics2D g, float cx, float cy, Color c) {
        stroke(g, c, 1.7f);
        g.draw(new Ellipse2D.Float(px(cx - 7), px(cy - 9), px(8), px(8)));
        g.draw(new Arc2D.Float(px(cx - 11), px(cy + 1), px(16), px(16), 0, 180, Arc2D.OPEN));
        g.draw(new Ellipse2D.Float(px(cx + 3.5f), px(cy - 6), px(6), px(6)));
        g.draw(new Arc2D.Float(px(cx + 4), px(cy + 3), px(10), px(12), 15, 165, Arc2D.OPEN));
    }

    private void iconAddPerson(Graphics2D g, float cx, float cy, Color c) {
        stroke(g, c, 1.7f);
        g.draw(new Ellipse2D.Float(px(cx - 6), px(cy - 10), px(9), px(9)));
        g.draw(new Arc2D.Float(px(cx - 10), px(cy + 1), px(17), px(16), 0, 180, Arc2D.OPEN));
        g.fill(new Ellipse2D.Float(px(cx + 3), px(cy + 2), px(10), px(10)));
        g.setColor(c == ICON ? TABBAR : TAB_SEL);
        g.setStroke(new BasicStroke(Math.max(1f, 1.6f * s), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.draw(new Line2D.Float(px(cx + 8), px(cy + 4.2f), px(cx + 8), px(cy + 9.8f)));
        g.draw(new Line2D.Float(px(cx + 5.2f), px(cy + 7), px(cx + 10.8f), px(cy + 7)));
    }

    private void iconSearch(Graphics2D g, float cx, float cy, Color c) {
        stroke(g, c, 1.8f);
        g.draw(new Ellipse2D.Float(px(cx - 7), px(cy - 7), px(11), px(11)));
        g.draw(new Line2D.Float(px(cx + 2.5f), px(cy + 2.5f), px(cx + 7), px(cy + 7)));
    }

    private void iconHouse(Graphics2D g, float cx, float cy, Color c) {
        stroke(g, c, 2f);
        Path2D p = new Path2D.Float();
        p.moveTo(px(cx - 9), px(cy - 1));
        p.lineTo(px(cx), px(cy - 9));
        p.lineTo(px(cx + 9), px(cy - 1));
        g.draw(p);
        g.draw(new RoundRectangle2D.Float(px(cx - 6), px(cy - 3), px(12), px(11), px(2), px(2)));
    }

    private void iconCheck(Graphics2D g, float cx, float cy, Color c) {
        stroke(g, c, 2.2f);
        Path2D p = new Path2D.Float();
        p.moveTo(px(cx - 7), px(cy));
        p.lineTo(px(cx - 2), px(cy + 5));
        p.lineTo(px(cx + 7), px(cy - 5));
        g.draw(p);
    }

    private void iconBang(Graphics2D g, float cx, float cy, Color c) {
        stroke(g, c, 2.4f);
        g.draw(new Line2D.Float(px(cx), px(cy - 7), px(cx), px(cy + 2)));
        g.fill(new Ellipse2D.Float(px(cx - 1.6f), px(cy + 5), px(3.2f), px(3.2f)));
    }

    private void chevron(Graphics2D g, float cx, float cy, Color c) {
        stroke(g, c, 1.6f);
        Path2D p = new Path2D.Float();
        p.moveTo(px(cx - 3), px(cy - 6));
        p.lineTo(px(cx + 3), px(cy));
        p.lineTo(px(cx - 3), px(cy + 6));
        g.draw(p);
    }

    // ================================================================== panel

    /** Height of the logical panel for a framebuffer of {@code fbH} px. */
    float panelHeight(int fbH) {
        return fbH / s - MARGIN * 2;
    }

    /** Paints the floating panel. Hit regions are in image px. */
    BufferedImage panel(State st, View v, int fbH, List<Hit> hits) {
        float W = PANEL_W, H = panelHeight(fbH);
        BufferedImage img = new BufferedImage(alignUp(px(W)), alignUp(px(H)), BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = g2(img);
        fill(g, rr(0, 0, W, H, 22), PANEL);
        g.setColor(PANEL_EDGE);
        g.setStroke(new BasicStroke(Math.max(1f, s)));
        g.draw(rr(0.5f, 0.5f, W - 1, H - 1, 22));

        // ---- tab bar
        float tx = 12, ty = 12, tw = W - 24, th = 54, cell = tw / 3;
        fill(g, rr(tx, ty, tw, th, 17), TABBAR);
        for (int i = 0; i < 3; i++) {
            float x = tx + i * cell;
            boolean sel = v.tab == i, hv = ("tab" + i).equals(v.hover);
            if (sel) fill(g, rr(x + 6, ty + 6, cell - 12, th - 12, 12), TAB_SEL);
            else if (hv) fill(g, rr(x + 6, ty + 6, cell - 12, th - 12, 12), TAB_HOVER);
            float cx = x + cell / 2, cy = ty + th / 2;
            Color ic = sel ? DARK : ICON;
            if (i == TAB_YOU) avatar(g, cx - 14, cy - 14, 28, st.name, statusColor(st), sel ? TAB_SEL : TABBAR);
            else if (i == TAB_ROOMS) iconPeople(g, cx, cy, ic);
            else iconAddPerson(g, cx, cy, ic);
            hits.add(new Hit("tab" + i, px(x), px(ty), px(cell), px(th)));
        }

        float y = ty + th + 22, footer = 54, bottom = H - footer;
        g.setClip(0, px(y - 8), img.getWidth(), Math.max(0, px(bottom - y + 8)));
        if (v.tab == TAB_YOU) youTab(g, st, v, hits, y, W);
        else if (v.tab == TAB_ROOMS) roomsTab(g, st, v, hits, y, W, bottom);
        else joinTab(g, st, v, hits, y, W);
        g.setClip(null);

        // ---- footer, like Epic's "Connected | 2s"
        String l1 = st.status.equals("online") ? "Epic Online Services · 已连接"
                : st.status.equals("error") ? "Epic Online Services · " + st.error
                : "Epic Online Services · 正在连接…";
        textCentered(g, l1, W / 2, H - 32, font(Font.PLAIN, 12), FAINT, W - 40);
        textCentered(g, "NAT " + st.nat + "  |  Shift+F3 关闭", W / 2, H - 14, font(Font.PLAIN, 12), FAINT, W - 40);
        g.dispose();
        return img;
    }

    private static Color statusColor(State st) {
        return st.status.equals("online") ? ONLINE : st.status.equals("error") ? ERROR : AWAY;
    }

    private void youTab(Graphics2D g, State st, View v, List<Hit> hits, float y, float W) {
        String name = st.name.isEmpty() ? "Minecraft" : st.name;
        avatar(g, W / 2 - 38, y, 76, name, statusColor(st), PANEL);
        textCentered(g, name, W / 2, y + 112, font(Font.BOLD, 24), TEXT, W - 48);
        String status = st.status.equals("online") ? (st.mode.equals("epic") ? "在线 · Epic 账号" : "在线")
                : st.status.equals("error") ? "连接失败" : "正在连接…";
        textCentered(g, status, W / 2, y + 138, font(Font.PLAIN, 15), SUB, W - 48);
        y += 166;

        if (!st.hosting) {
            fill(g, rr(24, y, W - 48, 92, 14), SURFACE);
            iconHouse(g, 54, y + 46, SUB);
            text(g, "还没有开房", 80, y + 38, font(Font.BOLD, 15), TEXT, W - 120);
            text(g, "进入世界后 Esc → 对局域网开放", 80, y + 60, font(Font.PLAIN, 13), SUB, W - 120);
            text(g, "就会自动创建房间", 80, y + 78, font(Font.PLAIN, 13), SUB, W - 120);
            return;
        }

        // room code box + primary button
        fill(g, rr(24, y, W - 48, 92, 14), SURFACE);
        text(g, "房间码", 40, y + 26, font(Font.PLAIN, 13), SUB, 120);
        Font mf = monoFont(30);
        g.setFont(mf);
        g.setColor(TEXT);
        String code = st.code;
        g.drawString(code, px(W / 2) - g.getFontMetrics().stringWidth(code) / 2, px(y + 72));
        y += 104;
        primaryButton(g, hits, "copy", "复制房间码", 24, y, W - 48, 44, v.hover);
        y += 82;

        // "Your party - Playing ..." style section
        String head = "你的世界 - " + (st.motd.isEmpty() ? "Minecraft" : st.motd);
        text(g, head, 24, y, font(Font.BOLD, 14), HEAD, W - 120);
        String count = (st.players.size() + 1) + "";
        float cw = textWidth(g, count, font(Font.BOLD, 14));
        text(g, count, W - 24 - cw, y, font(Font.BOLD, 14), HEAD, 60);
        iconPeople(g, W - 24 - cw - 16, y - 5, HEAD);
        y += 14;
        y = personRow(g, name, "房主 · 正在游玩", true, ONLINE, y, W);
        for (Player p : st.players) {
            String route = p.route == null || p.route.isEmpty() ? "" : " · " + p.route;
            y = personRow(g, p.name, "已连接" + route, false, ONLINE, y, W);
        }
    }

    private float personRow(Graphics2D g, String name, String status, boolean you, Color dot, float y, float W) {
        avatar(g, 24, y + 10, 40, name, dot, PANEL);
        text(g, name, 76, y + 30, font(Font.BOLD, 15), TEXT, W - 170);
        if (you) {
            float nw = Math.min(textWidth(g, name, font(Font.BOLD, 15)), W - 170);
            fill(g, rr(76 + nw + 8, y + 15, 28, 20, 6), YOU_BG);
            textCentered(g, "你", 76 + nw + 22, y + 30, font(Font.BOLD, 12), SKY, 28);
        }
        text(g, status, 76, y + 50, font(Font.PLAIN, 13), SUB, W - 110);
        return y + 62;
    }

    private void roomsTab(Graphics2D g, State st, View v, List<Hit> hits, float y, float W, float bottom) {
        text(g, "房间", 24, y + 22, font(Font.BOLD, 24), TEXT, W - 48);
        y += 48;
        text(g, "可加入的房间", 24, y + 14, font(Font.BOLD, 14), HEAD, W - 120);
        String count = String.valueOf(st.worlds.size());
        float cw = textWidth(g, count, font(Font.BOLD, 14));
        text(g, count, W - 24 - cw, y + 14, font(Font.BOLD, 14), HEAD, 60);
        iconPeople(g, W - 24 - cw - 16, y + 9, HEAD);
        y += 26;
        if (st.worlds.isEmpty()) {
            text(g, "还没有房间。", 24, y + 28, font(Font.PLAIN, 14), SUB, W - 48);
            text(g, "在「加入」页输入好友发来的房间码；", 24, y + 52, font(Font.PLAIN, 13), FAINT, W - 48);
            text(g, "登录 Epic 账号后，好友的房间会自动出现。", 24, y + 72, font(Font.PLAIN, 13), FAINT, W - 48);
            return;
        }
        float ly = y - v.scroll;
        for (World w : st.worlds) {
            String row = "row:" + w.code, join = "join:" + w.code;
            boolean hv = row.equals(v.hover) || join.equals(v.hover);
            if (hv) fill(g, rr(12, ly + 4, W - 24, 60, 12), SURFACE_HOVER);
            boolean visible = ly + 64 > y && ly < bottom;
            if (visible) hits.add(new Hit(row, px(12), px(ly + 4), px(W - 24), px(60)));
            String host = w.resolved ? w.host : w.code;
            avatar(g, 24, ly + 14, 40, host, w.resolved ? ONLINE : null, hv ? SURFACE_HOVER : PANEL);
            text(g, w.resolved ? w.host : "房间 " + w.code, 76, ly + 34, font(Font.BOLD, 15), TEXT, W - 180);
            text(g, w.resolved ? w.motd + " · " + w.code : "正在查找…", 76, ly + 54, font(Font.PLAIN, 13), SUB, W - 180);
            if (w.resolved) {
                if (visible) chipButton(g, hits, join, "加入", W - 92, ly + 20, 68, 32, v.hover, true);
            } else {
                dots(g, W - 60, ly + 36);
            }
            ly += 66;
        }
    }

    private void joinTab(Graphics2D g, State st, View v, List<Hit> hits, float y, float W) {
        text(g, "加入房间", 24, y + 22, font(Font.BOLD, 24), TEXT, W - 48);
        y += 46;
        // pill input, white ring when focused (Epic search field)
        float h = 48;
        fill(g, rr(24, y, W - 48, h, h / 2), SURFACE);
        g.setColor(v.focused ? TEXT : ("field".equals(v.hover) ? new Color(255, 255, 255, 60) : LINE));
        g.setStroke(new BasicStroke(Math.max(1f, (v.focused ? 2f : 1f) * s)));
        g.draw(rr(24, y, W - 48, h, h / 2));
        iconSearch(g, 50, y + h / 2, SUB);
        hits.add(new Hit("field", px(24), px(y), px(W - 48), px(h)));
        if (v.input.isEmpty() && !v.focused) {
            text(g, "输入房间码…", 70, y + 30, font(Font.PLAIN, 15), SUB, W - 110);
        } else {
            g.setFont(monoFont(16));
            g.setColor(TEXT);
            g.drawString(v.input, px(70), px(y + 30));
            if (v.focused && v.caret) {
                int cx = px(70) + g.getFontMetrics().stringWidth(v.input) + px(1.5f);
                g.fillRect(cx, px(y + 14), Math.max(1, px(1.5f)), px(20));
            }
        }
        y += h + 14;
        primaryButton(g, hits, "join", "加入", 24, y, W - 48, 44, v.hover);
        y += 72;
        text(g, "房间码是 8 位字母和数字，例如 K7Q2-9FMX。", 24, y, font(Font.PLAIN, 13), SUB, W - 48);
        text(g, "找到房间后会自动连接；也可以 Ctrl+V 粘贴。", 24, y + 22, font(Font.PLAIN, 13), SUB, W - 48);
        if (!st.status.equals("online")) {
            text(g, "正在连接 Epic Online Services，稍等…", 24, y + 52, font(Font.PLAIN, 13), AWAY, W - 48);
        }
    }

    private void dots(Graphics2D g, float x, float y) {
        long t = System.currentTimeMillis() / 300;
        for (int i = 0; i < 3; i++) {
            g.setColor(i == t % 3 ? TEXT : FAINT);
            g.fill(new Ellipse2D.Float(px(x + i * 10), px(y - 3), px(6), px(6)));
        }
    }

    /** Height of the rooms list content (logical px), for scroll clamping. */
    static float listHeight(State st) {
        return st.worlds.size() * 66;
    }

    // ================================================================== notifications

    BufferedImage toast(String kind, String title, String body) {
        boolean two = body != null && !body.isEmpty();
        float W = 340, H = two ? 76 : 60;
        BufferedImage img = new BufferedImage(alignUp(px(W)), alignUp(px(H)), BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = g2(img);
        fill(g, rr(0, 0, W, H, 16), PANEL);
        g.setColor(PANEL_EDGE);
        g.setStroke(new BasicStroke(Math.max(1f, s)));
        g.draw(rr(0.5f, 0.5f, W - 1, H - 1, 16));
        float d = 40, ax = 14, ay = (H - d) / 2;
        if (kind.equals("join") || kind.equals("leave") || kind.equals("found")) {
            String who = title.split(" ")[0];
            avatar(g, ax, ay, d, who, kind.equals("leave") ? FAINT : ONLINE, PANEL);
        } else {
            Color[] grad = kind.equals("error") ? new Color[]{new Color(255, 214, 214), ERROR}
                    : new Color[]{new Color(205, 232, 255), SKY};
            g.setPaint(new GradientPaint(px(ax), px(ay), grad[0], px(ax + d), px(ay + d), grad[1]));
            g.fill(new Ellipse2D.Float(px(ax), px(ay), px(d), px(d)));
            float cx = ax + d / 2, cy = ay + d / 2;
            if (kind.equals("room")) iconHouse(g, cx, cy + 1, DARK);
            else if (kind.equals("error")) iconBang(g, cx, cy, DARK);
            else iconCheck(g, cx, cy, DARK);
        }
        text(g, title, 66, two ? H / 2 - 4 : H / 2 + 5, font(Font.BOLD, 14), TEXT, W - 84);
        if (two) text(g, body, 66, H / 2 + 16, font(Font.PLAIN, 13), SUB, W - 84);
        g.dispose();
        return img;
    }
}
