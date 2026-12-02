package mcsteam.overlay;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Java2D painter for the overlay panel and toasts, styled after the Epic Games overlay. */
final class Ui {
    // ---- Epic-like palette
    static final Color BG = new Color(18, 18, 20, 246);
    static final Color HEADER = new Color(32, 32, 36, 255);
    static final Color CARD = new Color(32, 32, 36);
    static final Color CARD_HOVER = new Color(42, 42, 47);
    static final Color FIELD = new Color(24, 24, 27);
    static final Color BORDER = new Color(255, 255, 255, 22);
    static final Color TEXT = new Color(245, 245, 245);
    static final Color SUB = new Color(160, 160, 168);
    static final Color FAINT = new Color(110, 110, 118);
    static final Color BLUE = new Color(0, 120, 242);
    static final Color BLUE_HOVER = new Color(38, 145, 255);
    static final Color BTN2 = new Color(52, 52, 58);
    static final Color BTN2_HOVER = new Color(66, 66, 73);
    static final Color GREEN = new Color(38, 187, 74);
    static final Color AMBER = new Color(245, 166, 35);
    static final Color RED = new Color(229, 72, 77);

    static final int PANEL_W = 360;  // logical px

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

    /** Parsed bridge state. */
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

    // ---- fonts
    private static String family, mono;

    private static synchronized void pickFonts() {
        if (family != null) return;
        Set<String> have = new HashSet<String>(Arrays.asList(
                GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames()));
        family = first(have, "Microsoft YaHei UI", "Microsoft YaHei", "PingFang SC", "Hiragino Sans GB",
                "Noto Sans CJK SC", "Source Han Sans SC", "WenQuanYi Micro Hei", "SansSerif");
        mono = first(have, "Cascadia Mono", "Consolas", "SF Mono", "Menlo", "JetBrains Mono", "Monospaced");
    }

    private static String first(Set<String> have, String... names) {
        for (String n : names) if (have.contains(n)) return n;
        return names[names.length - 1];
    }

    private final float s;  // fb px per logical px

    Ui(float scale) {
        this.s = scale;
        pickFonts();
    }

    private Font font(int style, float size) {
        return new Font(family, style, Math.round(size * s));
    }

    private int px(float v) {
        return Math.round(v * s);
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

    private void rr(Graphics2D g, float x, float y, float w, float h, float r, Color c) {
        g.setColor(c);
        g.fill(new RoundRectangle2D.Float(px(x), px(y), px(w), px(h), px(r * 2), px(r * 2)));
    }

    private void text(Graphics2D g, String t, float x, float baseline, Font f, Color c, float maxW) {
        g.setFont(f);
        g.setColor(c);
        g.drawString(ellipsize(g.getFontMetrics(), t, px(maxW)), px(x), px(baseline));
    }

    private static String ellipsize(FontMetrics fm, String t, int maxW) {
        if (t == null) return "";
        if (fm.stringWidth(t) <= maxW) return t;
        String e = "…";
        int n = t.length();
        while (n > 0 && fm.stringWidth(t.substring(0, n) + e) > maxW) n--;
        return t.substring(0, n) + e;
    }

    private void avatar(Graphics2D g, float x, float y, float d, String name, Color base) {
        g.setPaint(new GradientPaint(px(x), px(y), base.brighter(), px(x + d), px(y + d), base));
        g.fill(new Ellipse2D.Float(px(x), px(y), px(d), px(d)));
        String ch = name == null || name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase();
        Font f = font(Font.BOLD, d * 0.45f);
        g.setFont(f);
        g.setColor(Color.WHITE);
        FontMetrics fm = g.getFontMetrics();
        g.drawString(ch, px(x + d / 2) - fm.stringWidth(ch) / 2, px(y + d / 2) + (fm.getAscent() - fm.getDescent()) / 2);
    }

    private void button(Graphics2D g, List<Hit> hits, String id, String label, float x, float y, float w, float h,
                        boolean primary, String hover) {
        boolean hv = id.equals(hover);
        rr(g, x, y, w, h, 6, primary ? (hv ? BLUE_HOVER : BLUE) : (hv ? BTN2_HOVER : BTN2));
        Font f = font(Font.BOLD, 13);
        g.setFont(f);
        g.setColor(Color.WHITE);
        FontMetrics fm = g.getFontMetrics();
        g.drawString(label, px(x + w / 2) - fm.stringWidth(label) / 2, px(y + h / 2) + (fm.getAscent() - fm.getDescent()) / 2);
        hits.add(new Hit(id, px(x), px(y), px(w), px(h)));
    }

    private float sectionTitle(Graphics2D g, String t, float y) {
        text(g, t, 20, y + 14, font(Font.BOLD, 11), FAINT, PANEL_W - 40);
        return y + 24;
    }

    private static Color avatarColor(String name) {
        Color[] cs = {new Color(0, 120, 242), new Color(124, 77, 255), new Color(0, 166, 140), new Color(229, 115, 0),
                new Color(214, 51, 132), new Color(46, 125, 50)};
        return cs[Math.abs((name == null ? 0 : name.hashCode()) % cs.length)];
    }

    /**
     * Paints the side panel. Returns its image; hit regions (in image px) go to {@code hits}.
     *
     * @param input  room code being typed
     * @param caret  whether to draw the caret (blink phase)
     */
    BufferedImage panel(State st, int heightPx, List<Hit> hits, String hover, String input, boolean focused,
                        boolean caret, float scroll) {
        int w = px(PANEL_W);
        BufferedImage img = new BufferedImage(w, heightPx, BufferedImage.TYPE_INT_ARGB_PRE);
        Graphics2D g = g2(img);
        float H = heightPx / s;
        g.setColor(BG);
        g.fillRect(0, 0, w, heightPx);
        g.setColor(BORDER);
        g.fillRect(0, 0, Math.max(1, px(1)), heightPx);

        // ---- header
        g.setColor(HEADER);
        g.fillRect(0, 0, w, px(72));
        avatar(g, 20, 16, 40, st.name, BLUE);
        text(g, st.name.isEmpty() ? "Minecraft" : st.name, 72, 36, font(Font.BOLD, 15), TEXT, 200);
        Color dot = st.status.equals("online") ? GREEN : st.status.equals("error") ? RED : AMBER;
        g.setColor(dot);
        g.fill(new Ellipse2D.Float(px(72), px(46), px(8), px(8)));
        String sub = st.status.equals("online") ? (st.mode.equals("epic") ? "在线 · Epic 账号"
                : "在线 · 房间码模式")
                : st.status.equals("error") ? "连接失败" : "正在连接 Epic Online Services…";
        text(g, sub, 86, 54, font(Font.PLAIN, 12), SUB, 200);
        boolean closeHover = "close".equals(hover);
        if (closeHover) rr(g, PANEL_W - 48, 20, 32, 32, 6, BTN2);
        g.setColor(closeHover ? TEXT : SUB);
        g.setStroke(new BasicStroke(px(2), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.drawLine(px(PANEL_W - 38), px(30), px(PANEL_W - 26), px(42));
        g.drawLine(px(PANEL_W - 26), px(30), px(PANEL_W - 38), px(42));
        hits.add(new Hit("close", px(PANEL_W - 48), px(20), px(32), px(32)));

        float y = 88;
        if (st.status.equals("error")) {
            rr(g, 20, y, PANEL_W - 40, 52, 10, new Color(229, 72, 77, 40));
            text(g, "EOS 登录失败", 34, y + 22, font(Font.BOLD, 13), TEXT, PANEL_W - 70);
            text(g, st.error, 34, y + 40, font(Font.PLAIN, 12), SUB, PANEL_W - 70);
            y += 64;
        }

        // ---- my room
        y = sectionTitle(g, "我的房间", y);
        if (st.hosting) {
            float ch = 112 + Math.max(1, st.players.size()) * 34;
            rr(g, 20, y, PANEL_W - 40, ch, 10, CARD);
            text(g, "房间码", 36, y + 26, font(Font.PLAIN, 12), SUB, 100);
            g.setFont(new Font(mono, Font.BOLD, px(28)));
            g.setColor(TEXT);
            g.drawString(st.code, px(36), px(y + 62));
            button(g, hits, "copy", "复制", PANEL_W - 112, y + 34, 76, 32, true, hover);
            text(g, st.motd, 36, y + 90, font(Font.PLAIN, 12), SUB, PANEL_W - 72);
            float py = y + 104;
            g.setColor(BORDER);
            g.fillRect(px(36), px(py - 4), px(PANEL_W - 72), Math.max(1, px(1)));
            if (st.players.isEmpty()) {
                text(g, "等待好友加入…", 36, py + 22, font(Font.PLAIN, 12), FAINT, PANEL_W - 72);
            }
            for (Player p : st.players) {
                avatar(g, 36, py + 6, 24, p.name, avatarColor(p.name));
                text(g, p.name, 70, py + 23, font(Font.PLAIN, 13), TEXT, 170);
                if (p.route != null && !p.route.isEmpty()) pill(g, p.route, PANEL_W - 36, py + 9);
                py += 34;
            }
            y += ch + 16;
        } else {
            rr(g, 20, y, PANEL_W - 40, 72, 10, CARD);
            text(g, "还没有开房", 36, y + 28, font(Font.BOLD, 14), TEXT, PANEL_W - 72);
            text(g, "进入世界后 Esc → 对局域网开放，会自动创建房间",
                    36, y + 52, font(Font.PLAIN, 12), SUB, PANEL_W - 72);
            y += 88;
        }

        // ---- join by code
        y = sectionTitle(g, "加入房间", y);
        float fw = PANEL_W - 40 - 84;
        rr(g, 20, y, fw, 40, 6, focused ? BLUE : (("field".equals(hover)) ? BTN2_HOVER : BORDER));
        rr(g, 21, y + 1, fw - 2, 38, 5, FIELD);
        hits.add(new Hit("field", px(20), px(y), px(fw), px(40)));
        if (input.isEmpty() && !focused) {
            text(g, "输入房间码，例如 K7Q2-9FMX", 34, y + 26, font(Font.PLAIN, 13), FAINT, fw - 28);
        } else {
            g.setFont(new Font(mono, Font.BOLD, px(15)));
            g.setColor(TEXT);
            g.drawString(input, px(34), px(y + 26));
            if (focused && caret) {
                int cx = px(34) + g.getFontMetrics().stringWidth(input) + px(1);
                g.fillRect(cx, px(y + 11), Math.max(1, px(1.5f)), px(18));
            }
        }
        button(g, hits, "join", "加入", PANEL_W - 96, y, 76, 40, true, hover);
        y += 56;

        // ---- rooms list
        y = sectionTitle(g, "可加入的房间" + (st.worlds.isEmpty() ? "" : "  " + st.worlds.size()), y);
        float footer = 44;
        float listTop = y, listBottom = H - footer - 8;
        g.setClip(0, px(listTop), w, Math.max(0, px(listBottom - listTop)));
        float ly = listTop - scroll;
        if (st.worlds.isEmpty()) {
            text(g, "暂无。好友发来房间码后在上面输入；",
                    20, ly + 16, font(Font.PLAIN, 12), FAINT, PANEL_W - 40);
            text(g, "登录 Epic 账号时，好友的房间会自动出现在这里。",
                    20, ly + 36, font(Font.PLAIN, 12), FAINT, PANEL_W - 40);
        }
        for (World wd : st.worlds) {
            String id = "join:" + wd.code;
            boolean hv = ("row:" + wd.code).equals(hover) || id.equals(hover);
            rr(g, 20, ly, PANEL_W - 40, 64, 10, hv ? CARD_HOVER : CARD);
            if (ly + 64 > listTop && ly < listBottom) hits.add(new Hit("row:" + wd.code, px(20), px(ly), px(PANEL_W - 40), px(64)));
            String host = wd.resolved ? wd.host : wd.code;
            avatar(g, 32, ly + 14, 36, host, avatarColor(host));
            text(g, wd.resolved ? wd.host : "房间 " + wd.code, 80, ly + 28, font(Font.BOLD, 13), TEXT, 170);
            String line2 = wd.resolved ? wd.motd + " · " + wd.code : "正在查找…";
            text(g, line2, 80, ly + 47, font(Font.PLAIN, 12), SUB, 170);
            if (wd.resolved) {
                if (ly + 64 > listTop && ly < listBottom) button(g, hits, id, "加入", PANEL_W - 100, ly + 16, 68, 32, false, hover);
            } else {
                spinnerDots(g, PANEL_W - 70, ly + 32);
            }
            ly += 72;
        }
        g.setClip(null);

        // ---- footer
        g.setColor(BORDER);
        g.fillRect(0, px(H - footer), w, Math.max(1, px(1)));
        g.setFont(font(Font.BOLD, 10));
        String brand = "EPIC ONLINE SERVICES";
        int bw = g.getFontMetrics().stringWidth(brand);
        g.setColor(FAINT);
        g.drawString(brand, w - px(20) - bw, px(H - footer + 27));
        float leftMax = (w - px(20) - bw - px(32)) / s;  // never run into the brand
        text(g, "NAT " + st.nat + " · Shift+F3 关闭", 20, H - footer + 27, font(Font.PLAIN, 11), FAINT, leftMax);
        g.dispose();
        return img;
    }

    /** Height of the rooms list content (logical px), for scroll clamping. */
    static float listHeight(State st) {
        return st.worlds.size() * 72;
    }

    private void pill(Graphics2D g, String t, float right, float y) {
        Font f = font(Font.BOLD, 11);
        g.setFont(f);
        int tw = g.getFontMetrics().stringWidth(t);
        float wl = tw / s + 16;
        Color c = t.equals("直连") ? GREEN : AMBER;
        rr(g, right - wl, y, wl, 20, 10, new Color(c.getRed(), c.getGreen(), c.getBlue(), 48));
        g.setColor(c);
        g.drawString(t, px(right - wl + 8), px(y + 14));
    }

    private void spinnerDots(Graphics2D g, float x, float y) {
        long t = System.currentTimeMillis() / 300;
        for (int i = 0; i < 3; i++) {
            g.setColor(i == t % 3 ? TEXT : FAINT);
            g.fill(new Ellipse2D.Float(px(x + i * 10), px(y - 3), px(6), px(6)));
        }
    }

    /** Epic-style notification card. */
    BufferedImage toast(String kind, String title, String body) {
        int w = px(340), h = px(body == null || body.isEmpty() ? 60 : 74);
        int pad = px(10);  // room for the shadow
        BufferedImage img = new BufferedImage(w + pad * 2, h + pad * 2, BufferedImage.TYPE_INT_ARGB_PRE);
        Graphics2D g = g2(img);
        for (int i = 0; i < 6; i++) {  // soft shadow
            g.setColor(new Color(0, 0, 0, 18));
            g.fill(new RoundRectangle2D.Float(pad - i, pad - i + px(2), w + i * 2, h + i * 2, px(16) + i * 2, px(16) + i * 2));
        }
        g.translate(pad, pad);
        g.setColor(CARD);
        g.fill(new RoundRectangle2D.Float(0, 0, w, h, px(16), px(16)));
        g.setColor(BORDER);
        g.draw(new RoundRectangle2D.Float(0, 0, w - 1, h - 1, px(16), px(16)));
        Color c = kind.equals("join") || kind.equals("room") ? GREEN : kind.equals("error") ? RED
                : kind.equals("leave") ? FAINT : BLUE;
        if (kind.equals("room")) c = BLUE;
        float cy = h / s / 2;
        g.setColor(new Color(c.getRed(), c.getGreen(), c.getBlue(), 56));
        g.fill(new Ellipse2D.Float(px(14), px(cy - 18), px(36), px(36)));
        g.setColor(c);
        g.setStroke(new BasicStroke(px(2.2f), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        float ix = 32, iy = cy;
        if (kind.equals("join")) {  // plus
            g.drawLine(px(ix - 6), px(iy), px(ix + 6), px(iy));
            g.drawLine(px(ix), px(iy - 6), px(ix), px(iy + 6));
        } else if (kind.equals("leave")) {  // minus
            g.drawLine(px(ix - 6), px(iy), px(ix + 6), px(iy));
        } else if (kind.equals("error")) {  // !
            g.drawLine(px(ix), px(iy - 7), px(ix), px(iy + 2));
            g.fill(new Ellipse2D.Float(px(ix - 1.4f), px(iy + 5), px(2.8f), px(2.8f)));
        } else if (kind.equals("room")) {  // house
            g.drawLine(px(ix - 7), px(iy), px(ix), px(iy - 7));
            g.drawLine(px(ix), px(iy - 7), px(ix + 7), px(iy));
            g.drawRect(px(ix - 5), px(iy), px(10), px(7));
        } else {  // found / info: check
            g.drawLine(px(ix - 6), px(iy), px(ix - 2), px(iy + 4));
            g.drawLine(px(ix - 2), px(iy + 4), px(ix + 6), px(iy - 5));
        }
        boolean two = body != null && !body.isEmpty();
        text(g, title, 62, two ? cy - 3 : cy + 5, font(Font.BOLD, 14), TEXT, 340 - 76);
        if (two) text(g, body, 62, cy + 17, font(Font.PLAIN, 12), SUB, 340 - 76);
        g.dispose();
        return img;
    }

    /** 1x1 black pixel used to dim the game behind the open panel. */
    static BufferedImage dim() {
        BufferedImage img = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB_PRE);
        img.setRGB(0, 0, 0xFF000000);
        return img;
    }
}
