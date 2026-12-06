package enderlink.overlay;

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
    static final int TAB_ROOM = 0, TAB_MANAGE = 1;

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


    static final class Player {
        String name, route, puid, uuid;
    }

    /** Parsed bridge state ("key\tvalue" lines from the native bridge). */
    static final class State {
        String status = "connecting", error = "", name = "", nat = "?", code = "", motd = "", password = "";
        boolean hosting, locked;
        int waited;  // seconds spent waiting for the EOS login
        final List<Player> players = new ArrayList<Player>();
        final List<String[]> banned = new ArrayList<String[]>();  // {puid, name}
        String joinCode, joinHost;  // the room we are trying to join (client side)
        String version = "", joinHostVersion = "";
        boolean joinBadVersion;  // found, but the host runs another EnderLink version
        boolean joinFound, joinNeedsPw;
        boolean singleplayer;  // set by Overlay (not from the bridge): playing a singleplayer world, can't join
        boolean inServer;      // set by Overlay: playing on a server this game does not own, can't join either
        String[] connected;    // the room this game plays in: code, host, world, route, host UUID (null: none)
        // set by Overlay from Hooks: host option "unverified accounts may join", and whether this game supports it
        boolean unverified = true, unverifiedSupported = true;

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
                else if (k.equals("password")) st.password = v;
                else if (k.equals("version")) st.version = v;
                else if (k.equals("waited")) {
                    try {
                        st.waited = Integer.parseInt(v);
                    } catch (NumberFormatException ignored) {
                    }
                }
                else if (k.equals("locked")) st.locked = v.equals("1");
                else if (k.equals("player")) {
                    Player p = new Player();
                    p.name = v;
                    p.route = f.length > 2 ? f[2] : "";
                    p.puid = f.length > 3 ? f[3] : "";
                    p.uuid = f.length > 4 ? f[4] : "";
                    st.players.add(p);
                } else if (k.equals("banned") && f.length >= 3) {
                    st.banned.add(new String[]{f[1], f[2], f.length > 3 ? f[3] : ""});
                } else if (k.equals("connected") && f.length >= 4) {
                    st.connected = new String[]{f[1], f[2], f[3], f.length > 4 ? f[4] : "", f.length > 5 ? f[5] : ""};
                } else if (k.equals("joining") && f.length >= 5) {
                    st.joinCode = f[1];
                    st.joinFound = f[2].equals("found");
                    st.joinBadVersion = f[2].equals("version");
                    st.joinHostVersion = f.length > 5 ? f[5] : "";
                    st.joinNeedsPw = f[3].equals("1");
                    st.joinHost = f[4];
                }
            }
            return st;
        }
    }

    static final int F_NONE = 0, F_CODE = 1, F_PASS = 2, F_HOSTPW = 3;

    /** What the panel shows right now (owned by Overlay). */
    static final class View {
        int tab = TAB_ROOM;         // only while hosting
        String hover = "";
        int focus = F_NONE;
        String code = "", pass = "", hostPw = "";
        boolean caret;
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

    /** Word-wrapped text (breaks at spaces, or anywhere for CJK); 11 gui px per line. @return the height used */
    private int paragraph(Graphics2D g, String s, float x, float y, int rgb, float maxW) {
        List<String> lines = wrap(s, maxW);
        for (int i = 0; i < lines.size(); i++) text(g, lines.get(i), x, y + i * 11, rgb, maxW);
        return lines.size() * 11;
    }

    private List<String> wrap(String s, float maxW) {
        List<String> out = new ArrayList<String>();
        for (String para : s.split("\n", -1)) {
            int start = 0;
            while (start < para.length()) {
                int end = start, lastSpace = -1;
                while (end < para.length() && font.width(para.substring(start, end + 1)) <= maxW) {
                    if (para.charAt(end) == ' ') lastSpace = end;
                    end++;
                }
                if (end < para.length()) {
                    if (lastSpace > start) end = lastSpace;           // break at the last space that fits
                    else if (end == start) end = start + 1;            // a single glyph wider than the line
                    // keep CJK closing punctuation with the text before it
                    while (end < para.length() && end > start + 1 && "，。；：、）".indexOf(para.charAt(end)) >= 0) end--;
                }
                out.add(para.substring(start, end).trim());
                start = end;
                while (start < para.length() && para.charAt(start) == ' ') start++;
            }
        }
        return out;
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

    /** Vanilla text field: text_field sprite (highlighted when focused/hovered), light grey text, blinking "_". */
    private void field(Graphics2D g, List<Hit> hits, String id, String value, String placeholder, boolean focused,
                       boolean caret, int x, int y, int w, String hover) {
        boolean hv = id.equals(hover);
        String sprite = focused || hv ? "gui/sprites/widget/text_field_highlighted" : "gui/sprites/widget/text_field";
        if (!mc.nineSlice(g, sprite, 1, x, y, w, 20, gs)) {
            fill(g, x, y, w, 20, focused ? 0xFFFFFFFF : 0xFFA0A0A0);
            fill(g, x + 1, y + 1, w - 2, 18, 0xFF000000);
        }
        hits.add(new Hit(id, x * gs, y * gs, w * gs, 20 * gs));
        if (value.isEmpty() && !focused) text(g, placeholder, x + 4, y + 6, DARK_GRAY, w - 8);
        else text(g, value + (focused && caret ? "_" : ""), x + 4, y + 6, 0xE0E0E0, w - 8);
    }

    /** Small button used inside rows. */
    private void smallButton(Graphics2D g, List<Hit> hits, String id, String label, int x, int y, String hover) {
        int w = (int) font.width(label) + 10;
        button(g, hits, id, label, x, y, w, 16, hover);
    }

    private int smallButtonWidth(String label) {
        return (int) font.width(label) + 10;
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

        int y;
        if (st.hosting) {
            // ---- host: room / manage tabs (create-world style) + header separator
            String[] names = {I18n.tr("tab.room"), I18n.tr("tab.manage")};
            int tx = 6, tw = (W - 12) / 2, th = 20, ty = 6;
            for (int i = 0; i < 2; i++) tab(g, hits, i, names[i], tx + i * tw, ty, tw, th, v.tab == i, v.hover);
            if (!mc.tile(g, "gui/header_separator", 6, ty + th, W - 12, 2, gs)) fill(g, 6, ty + th, W - 12, 1, 0xFF555555);
            y = ty + th + 8;
        } else {
            String title = remote(st) ? "remote.title" : st.inServer ? "server.title" : st.singleplayer ? "sp.title" : "join.title";
            textCentered(g, I18n.tr(title), W / 2f, 10, WHITE, W - 12);
            if (!mc.tile(g, "gui/header_separator", 6, 24, W - 12, 2, gs)) fill(g, 6, 24, W - 12, 1, 0xFF555555);
            y = 32;
        }
        int bottom = H - 30;
        g.setClip(0, y * gs - gs * 2, img.getWidth(), Math.max(0, (bottom - y + 2) * gs));
        if (!st.hosting && remote(st)) remoteView(g, st, y, W);
        else if (!st.hosting && st.inServer) serverView(g, y, W);
        else if (!st.hosting && st.singleplayer) singleplayerView(g, y, W);
        else if (!st.hosting) joinView(g, st, v, hits, y, W);
        else if (v.tab == TAB_ROOM) roomTab(g, st, v, hits, y, W);
        else manageTab(g, st, v, hits, y, W);
        g.setClip(null);

        // ---- footer
        if (!mc.tile(g, "gui/footer_separator", 6, H - 28, W - 12, 2, gs)) fill(g, 6, H - 28, W - 12, 1, 0xFF555555);
        int sc = st.status.equals("online") ? GREEN : st.status.equals("error") ? RED : YELLOW;
        String s1 = st.status.equals("online") ? I18n.tr("status.online")
                : st.status.equals("error") ? I18n.tr("status.error", st.error)
                : st.waited >= 3 ? I18n.tr("status.connecting.secs", st.waited) : I18n.tr("status.connecting");
        textCentered(g, s1, W / 2f, H - 22, sc, W - 12);
        String ver = st.version.isEmpty() ? "" : "v" + st.version + " · ";
        textCentered(g, ver + "NAT " + st.nat + " · " + I18n.tr("footer.close"), W / 2f, H - 12, DARK_GRAY, W - 12);
        g.dispose();
        return img;
    }

    /** Playing in a room joined through EnderLink (the bridge has a tunnel open to its host). */
    private static boolean remote(State st) {
        return st.inServer && st.connected != null;
    }

    /** In a room joined through EnderLink: whose room, which world, the room code and how we are connected. */
    private void remoteView(Graphics2D g, State st, int y, int W) {
        String[] c = st.connected;
        mc.head(g, c[1], c[4], 8, y + 1, 16, gs);
        text(g, I18n.tr("remote.host", c[1]), 28, y, WHITE, W - 36);
        text(g, c[2], 28, y + 10, GRAY, W - 36);
        y += 26;
        String route = c[3].isEmpty() ? "unknown" : c[3];
        String[][] rows = {{I18n.tr("room.code"), c[0]}, {I18n.tr("remote.route"), I18n.tr("route." + route)}};
        int[] colors = {YELLOW, route.equals("direct") ? GREEN : YELLOW};
        for (int i = 0; i < rows.length; i++) {
            text(g, rows[i][0], 8, y, LABEL, W - 16);
            float vw = font.width(rows[i][1]);
            text(g, rows[i][1], W - 8 - vw, y, colors[i], W - 16);
            y += 13;
        }
        y += 8;
        paragraph(g, I18n.tr("remote.leave"), 8, y, GRAY, W - 16);
    }

    /** On another multiplayer server: joining a room needs a disconnect first. */
    private void serverView(Graphics2D g, int y, int W) {
        y += paragraph(g, I18n.tr("server.body"), 8, y, WHITE, W - 16) + 8;
        text(g, I18n.tr("sp.join"), 8, y, YELLOW, W - 16);
        y += 12;
        paragraph(g, I18n.tr("server.join.body"), 8, y, GRAY, W - 16);
    }

    /** In a singleplayer world: joining is not possible here, explain how to host it or how to join instead. */
    private void singleplayerView(Graphics2D g, int y, int W) {
        y += paragraph(g, I18n.tr("sp.body"), 8, y, WHITE, W - 16) + 8;
        text(g, I18n.tr("sp.host"), 8, y, YELLOW, W - 16);
        y += 12;
        y += paragraph(g, I18n.tr("sp.host.body"), 8, y, GRAY, W - 16) + 8;
        text(g, I18n.tr("sp.join"), 8, y, YELLOW, W - 16);
        y += 12;
        paragraph(g, I18n.tr("sp.join.body"), 8, y, GRAY, W - 16);
    }

    /** Not hosting: join by room code + optional password. */
    private void joinView(Graphics2D g, State st, View v, List<Hit> hits, int y, int W) {
        text(g, I18n.tr("join.code"), 8, y, LABEL, W - 16);
        field(g, hits, "code", v.code, I18n.tr("join.code.hint"), v.focus == F_CODE, v.caret, 8, y + 11, W - 16, v.hover);
        y += 36;
        text(g, I18n.tr("join.pass"), 8, y, LABEL, W - 16);
        field(g, hits, "pass", v.pass, I18n.tr("join.pass.hint"), v.focus == F_PASS, v.caret, 8, y + 11, W - 16, v.hover);
        y += 38;
        button(g, hits, "join", I18n.tr("join.button"), 8, y, W - 16, 20, v.hover);
        y += 30;

        if (st.joinCode != null) {  // progress of the last join request
            if (st.joinBadVersion) {
                String hv = st.joinHostVersion.isEmpty() ? I18n.tr("version.old") : "v" + st.joinHostVersion;
                y += paragraph(g, I18n.tr("join.version", hv, "v" + st.version), 8, y, RED, W - 16);
                y += paragraph(g, I18n.tr("join.version.hint"), 8, y, GRAY, W - 16) - 11;
            } else if (!st.joinFound) {
                long t = System.currentTimeMillis() / 300 % 4;
                String dots = t == 0 ? "O o o" : t == 1 ? "o O o" : t == 2 ? "o o O" : "o O o";
                text(g, I18n.tr("join.searching", st.joinCode) + "  " + dots, 8, y, GRAY, W - 16);
            } else if (st.joinNeedsPw && v.pass.isEmpty()) {
                text(g, I18n.tr("join.needpw", st.joinHost), 8, y, YELLOW, W - 16);
            } else {
                text(g, I18n.tr("join.found", st.joinHost), 8, y, GREEN, W - 16);
            }
            y += 16;
        }
        y += paragraph(g, I18n.tr("join.help"), 8, y, GRAY, W - 16) + 6;
        if (!st.status.equals("online")) {
            text(g, I18n.tr(st.waited >= 10 ? "join.slow" : "join.wait"), 8, y, YELLOW, W - 16);
            paragraph(g, I18n.tr("join.wait.hint"), 8, y + 11, GRAY, W - 16);
        }
    }

    /** Hosting: room number + password. */
    private void roomTab(Graphics2D g, State st, View v, List<Hit> hits, int y, int W) {
        text(g, I18n.tr("room.code"), 8, y, LABEL, W - 16);
        float cw = font.width(st.code) * 2;
        font.draw(g, st.code, (W - cw) / 2f, y + 12, YELLOW, true, 2, gs);
        y += 34;
        int half = (W - 20) / 2;
        button(g, hits, "copy", I18n.tr("room.copy"), 8, y, half, 20, v.hover);
        button(g, hits, "invite", I18n.tr("room.invite"), 12 + half, y, W - 20 - half, 20, v.hover);
        y += 30;

        text(g, I18n.tr("room.pw"), 8, y, LABEL, W - 16);
        boolean editing = v.focus == F_HOSTPW;
        String shown = editing ? v.hostPw : st.password;
        field(g, hits, "hostpw", shown, I18n.tr("room.pw.hint"), editing, v.caret, 8, y + 11, W - 16, v.hover);
        y += 36;
        button(g, hits, "pwsave", I18n.tr("room.pw.save"), 8, y, half, 20, v.hover);
        button(g, hits, "pwclear", I18n.tr("room.pw.clear"), 12 + half, y, W - 20 - half, 20, v.hover);
        y += 30;
        y += paragraph(g, I18n.tr("room.pw.rules"), 8, y, GRAY, W - 16) + 4;
        String count = I18n.tr("room.online", st.players.size());
        float cw2 = font.width(count);
        text(g, I18n.tr(st.locked ? "room.locked" : "room.open"), 8, y, st.locked ? RED : GREEN, W - 24 - cw2);
        text(g, count, W - 8 - cw2, y, GRAY, 60);
    }

    /** Hosting: players (kick / ban), lock, new room number, ban list. */
    private void manageTab(Graphics2D g, State st, View v, List<Hit> hits, int y, int W) {
        text(g, I18n.tr("manage.players", st.players.size()), 8, y, WHITE, W - 16);
        y += 13;
        if (st.players.isEmpty()) {
            text(g, I18n.tr("manage.players.none"), 8, y + 2, GRAY, W - 16);
            y += 16;
        }
        for (Ui.Player p : st.players) {
            mc.head(g, p.name, p.uuid, 8, y + 2, 12, gs);
            String kick = I18n.tr("manage.kick"), ban = I18n.tr("manage.ban");
            int bw = smallButtonWidth(ban), kw = smallButtonWidth(kick);
            int bx = W - 8 - bw, kx = bx - 3 - kw;
            boolean direct = "direct".equals(p.route);  // native sends direct | relay | unknown
            String route = p.route == null || p.route.isEmpty() ? "" : I18n.tr("route." + p.route);
            text(g, p.name, 24, y + 4, WHITE, kx - 28 - font.width(route));
            if (!route.isEmpty()) text(g, route, kx - 4 - font.width(route), y + 4, direct ? GREEN : YELLOW, 44);
            smallButton(g, hits, "kick:" + p.puid, kick, kx, y, v.hover);
            smallButton(g, hits, "ban:" + p.puid, ban, bx, y, v.hover);
            y += 19;
        }
        y += 6;
        text(g, I18n.tr("manage.settings"), 8, y, WHITE, W - 16);
        y += 12;
        // vanilla "Option: Value" toggle button
        button(g, hits, "lock", I18n.tr("manage.lock", I18n.tr(st.locked ? "option.on" : "option.off")), 8, y, W - 16, 20, v.hover);
        y += 23;
        String unverified = I18n.tr("manage.unverified", I18n.tr(!st.unverifiedSupported ? "manage.unverified.na"
                : st.unverified ? "option.on" : "option.off"));
        button(g, hits, "unverified", unverified, 8, y, W - 16, 20, v.hover);
        y += 22;
        y += paragraph(g, I18n.tr("manage.unverified.hint"), 8, y, GRAY, W - 16) + 3;
        button(g, hits, "newcode", I18n.tr("manage.newcode"), 8, y, W - 16, 20, v.hover);
        y += 30;
        text(g, I18n.tr("manage.banned", st.banned.size()), 8, y, WHITE, W - 16);
        y += 13;
        if (st.banned.isEmpty()) text(g, I18n.tr("manage.banned.none"), 8, y + 2, GRAY, W - 16);
        for (String[] b : st.banned) {
            mc.head(g, b[1], b[2], 8, y + 2, 12, gs);
            String un = I18n.tr("manage.unban");
            int uw = smallButtonWidth(un);
            text(g, b[1], 24, y + 4, GRAY, W - 40 - uw);
            smallButton(g, hits, "unban:" + b[0], un, W - 8 - uw, y, v.hover);
            y += 19;
        }
    }

    // ================================================================== notifications

    /** Minecraft system toast (the dark-blue one with the yellow title); player events get a head instead of "!". */
    int skinVersion() {
        return mc.skinVersion;
    }

    /** kind may carry the player's UUID for the head: "join;UUID"; who = that player's name. */
    BufferedImage toast(String kind, String who, String title, String body) {
        String uuid = "";
        int semi = kind.indexOf(';');
        if (semi >= 0) {
            uuid = kind.substring(semi + 1);
            kind = kind.substring(0, semi);
        }
        boolean two = body != null && !body.isEmpty();
        boolean person = kind.equals("join") || kind.equals("leave") || kind.equals("found");
        int textX = person ? 30 : 18;
        int w = (int) Math.ceil(Math.max(160, textX + 6 + Math.max(font.width(title), two ? font.width(body) : 0)));
        w = Math.min(w, Math.max(160, guiW / 2));
        int h = two ? 32 : 26;
        BufferedImage img = new BufferedImage(w * gs, h * gs, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = g2(img);
        String sprite = person ? "gui/sprites/toast/advancement" : "gui/sprites/toast/system";
        if (!mc.nineSlice(g, sprite, 4, 0, 0, w, h, gs)) {
            fill(g, 0, 0, w, h, 0xF0101030);
            fill(g, 0, 0, w, 1, 0xFF404080);
        }
        if (person) mc.head(g, who, uuid, 8, (h - 16) / 2, 16, gs);
        int titleColor = kind.equals("error") ? RED : person ? (kind.equals("leave") ? GRAY : YELLOW) : TOAST_TITLE;
        font.draw(g, font.ellipsize(title, w - textX - 6), textX, two ? 7 : 9, titleColor, false, 1, gs);
        if (two) font.draw(g, font.ellipsize(body, w - textX - 6), textX, 18, WHITE, false, 1, gs);
        g.dispose();
        return img;
    }
}
