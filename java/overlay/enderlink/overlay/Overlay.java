package enderlink.overlay;

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.LongConsumer;

import org.lwjgl.glfw.GLFW;

import enderlink.hook.Hooks;

/**
 * In-game overlay in the style of the Epic social overlay: F9 (or Shift+F3) opens a floating panel
 * (you / rooms / join by code), notifications slide in at the top right.
 *
 * Two backends, picked by what the game actually uses:
 * <ul>
 *   <li>Minecraft 1.7 - 1.12: LWJGL 2 ({@code Legacy}, compiled separately against LWJGL 2);</li>
 *   <li>Minecraft 26.x: SDL3 input + "renderpearl" GPU API (OpenGL, Vulkan or D3D12) - drawn through the
 *       game's own GUI ({@link PearlRenderer}), input from the SDL_PollEvent hook ({@link SdlInput});</li>
 *   <li>Minecraft 1.13 - 1.21.x: GLFW input callbacks + raw OpenGL before glfwSwapBuffers ({@link Gl}).</li>
 * </ul>
 * The UI follows Minecraft's GUI scale. All calls arrive on the game's render/main thread.
 */
public final class Overlay implements LongConsumer, BiFunction<String, Object[], Boolean> {
    static final int K_OTHER = 0, K_F3 = 1, K_ESC = 2, K_BACKSPACE = 3, K_ENTER = 4, K_V = 5, K_C = 6, K_TAB = 7, K_F9 = 8;
    private static final long TOAST_MS = 5000, ANIM_MS = 200;

    /** Draws images on screen; coordinates in framebuffer px. */
    interface Renderer {
        Object upload(Object old, BufferedImage img) throws Exception;

        void free(Object tex);

        void draw(Object tex, float x, float y, float w, float h, float alpha) throws Exception;

        void dim(float alpha) throws Exception;
    }

    /** A per-version input/render backend loaded by name (keeps its LWJGL version out of this class). */
    interface Backend {
        Boolean handle(String kind) throws Exception;
    }

    /** Window-system operations the panel needs. */
    interface Platform {
        void cursorFree(boolean free);

        String clipboard();

        void clipboard(String s);

        void textInput(boolean on);
    }

    // ---- shared state
    private boolean open;
    private long animStart;
    private float animFrom;
    private int fbW = 1, fbH = 1, guiScale = 2;
    private Ui ui;
    private Ui.State state = new Ui.State();
    private boolean singleplayer;  // in a singleplayer world: the join view becomes a hint page
    private boolean inServer;      // on a server this game does not own: a hint page too
    private long nextSpCheck;
    private int stateVersion = -1, fontVersion, skinVersion;
    private final Ui.View view = new Ui.View();
    private boolean dirty = true;
    private List<Ui.Hit> hits = new ArrayList<Ui.Hit>();
    private float mouseX, mouseY;
    private Object panelTex;
    private int panelW, panelH;
    private long caretPhase = -1, dotsPhase = -1;
    private Platform platform;
    private final List<Object> freeLater = new ArrayList<Object>();

    private static final class Toast {
        BufferedImage img;
        final long born = System.currentTimeMillis();
        final String kind, who, title, body;
        Object tex;

        Toast(String kind, String who, String title, String body, BufferedImage img) {
            this.kind = kind;
            this.who = who;
            this.title = title;
            this.body = body;
            this.img = img;
        }
    }

    private final List<Toast> toasts = new ArrayList<Toast>();

    // ---- backends
    private boolean pearlMode;
    private PearlRenderer pearl;
    private SdlInput sdl;
    private final Gl gl = new Gl();
    private Renderer glRenderer;
    private Backend legacy;  // Minecraft 1.7 - 1.12 (LWJGL 2), see Legacy.java
    private GuiScale optionsScale;
    private long glfwWindow;
    private Platform glfwPlatform;
    private int winW = 1, winH = 1;
    private double fwdX, fwdY;
    private int savedCursorMode = -1;
    private boolean swallowF3;

    public Overlay() {
    }

    // ================================================================== entry points

    /** Before glfwSwapBuffers (Minecraft 1.13 - 1.21.x, OpenGL). */
    @Override
    public void accept(long window) {
        if (pearlMode) return;
        glfwWindow = window;
        int[] a = new int[1], b = new int[1];
        GLFW.glfwGetFramebufferSize(window, a, b);
        int w = Math.max(1, a[0]), h = Math.max(1, b[0]);
        GLFW.glfwGetWindowSize(window, a, b);
        winW = Math.max(1, a[0]);
        winH = Math.max(1, b[0]);
        // the live value from the game's Window object; options.txt only changes when the settings screen closes
        int gs = 0;
        java.util.function.ToIntBiFunction<Long, Integer> probe = Hooks.guiScaleProbe;
        if (probe != null) {
            try {
                gs = probe.applyAsInt(window, w);
            } catch (Throwable ignored) {
            }
        }
        if (gs <= 0) {
            if (optionsScale == null) optionsScale = new GuiScale();
            gs = optionsScale.scale(w, h);
        }
        metrics(w, h, gs);
        if (!prepare()) return;
        if (glRenderer == null) glRenderer = new GlRenderer();
        gl.begin(fbW, fbH);
        try {
            draw(glRenderer);
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            gl.end();
        }
    }

    @Override
    public Boolean apply(String kind, Object[] args) {
        try {
            if (kind.equals("Gui")) {
                pearlFrame(args[0]);
                return false;
            }
            if (kind.equals("SDL")) {
                if (sdl == null) sdl = new SdlInput(this);
                if (pearl != null) sdl.setWindow(pearl.sdlWindow());
                return sdl.handle(args[0]);
            }
            if (kind.startsWith("L2")) {  // LWJGL 2: frame / keyboard / mouse
                if (legacy == null) {
                    legacy = (Backend) Class.forName("enderlink.overlay.Legacy", true, Overlay.class.getClassLoader())
                            .getConstructor(Overlay.class).newInstance(this);
                }
                return legacy.handle(kind);
            }
            return glfwEvent(kind, args);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** End of the GUI extract pass (Minecraft 26.x, any graphics backend). */
    private void pearlFrame(Object graphics) throws Exception {
        pearlMode = true;
        if (pearl == null) {
            pearl = new PearlRenderer();
            McAssets.gameLoader = graphics.getClass().getClassLoader();  // textures/font come from the game jar
        }
        pearl.begin(graphics);
        metrics(pearl.fbWidth(), pearl.fbHeight(), pearl.guiScale());
        if (!prepare()) return;
        draw(pearl);
    }

    // ================================================================== frame

    void metrics(int w, int h, int gs) {
        if (w != fbW || h != fbH || gs != guiScale || ui == null) {
            fbW = w;
            fbH = h;
            guiScale = gs;
            ui = new Ui(gs, w, h);  // one GUI pixel = gs framebuffer pixels, exactly like the game
            dirty = true;
            for (Toast t : toasts) {  // re-render at the new scale is not worth it; just drop them
                if (t.tex != null) freeLater.add(t.tex);
            }
            toasts.clear();
        }
    }

    /** Updates state; returns whether anything is on screen. */
    boolean prepare() {
        if (I18n.refresh()) dirty = true;  // language changed in the game's options (or first frame)
        if (ui != null && ui.fontVersion() != fontVersion) {  // Unifont (CJK) finished loading
            fontVersion = ui.fontVersion();
            dirty = true;
        }
        if (ui != null && ui.skinVersion() != skinVersion) {  // a player's real skin finished downloading
            skinVersion = ui.skinVersion();
            dirty = true;
            for (Toast t : toasts) {
                if (t.kind.indexOf(';') < 0) continue;
                t.img = ui.toast(t.kind, t.who, t.title, t.body);
                if (t.tex != null) freeLater.add(t.tex);
                t.tex = null;
            }
        }
        int v = Hooks.overlayStateVersion;
        if (v != stateVersion) {
            stateVersion = v;
            boolean wasHosting = state.hosting;
            state = Ui.State.parse(Hooks.overlayState);
            state.singleplayer = singleplayer;
            state.inServer = inServer;
            state.unverified = Hooks.allowUnverified;
            state.unverifiedSupported = Hooks.unverifiedSupported;
            if (state.hosting != wasHosting) {  // LAN opened / closed: room view <-> join view
                view.tab = Ui.TAB_ROOM;
                focus(Ui.F_NONE);
            }
            dirty = true;
        }
        long t0 = System.currentTimeMillis();
        if (t0 >= nextSpCheck) {  // reflection over a few channels: twice a second is plenty
            nextSpCheck = t0 + 500;
            if (state.unverified != Hooks.allowUnverified || state.unverifiedSupported != Hooks.unverifiedSupported) {
                state.unverified = Hooks.allowUnverified;
                state.unverifiedSupported = Hooks.unverifiedSupported;
                dirty = true;
            }
            boolean sp = Hooks.inSingleplayer(), mp = !sp && Hooks.inMultiplayer();
            if (sp != singleplayer || mp != inServer) {
                singleplayer = sp;
                inServer = mp;
                state.singleplayer = sp;
                state.inServer = mp;
                if (!state.hosting && !joinable()) focus(Ui.F_NONE);
                else if (open && joinable()) focus(view.code.length() < 9 ? Ui.F_CODE : Ui.F_PASS);
                dirty = true;
            }
        }
        String ev;
        while ((ev = Hooks.overlayEvents.poll()) != null) {
            String[] f = ev.split("\t", -1);
            if (f.length >= 3) toast(f[0], I18n.firstArg(f[1]), I18n.text(f[1]), I18n.text(f[2]));
        }
        long now = System.currentTimeMillis();
        for (Iterator<Toast> it = toasts.iterator(); it.hasNext(); ) {
            Toast t = it.next();
            if (now - t.born > TOAST_MS) {
                if (t.tex != null) freeLater.add(t.tex);
                it.remove();
            }
        }
        if (open) {
            long cp = view.focus != Ui.F_NONE ? now / 530 : -1;
            if (cp != caretPhase) {
                caretPhase = cp;
                view.caret = (cp & 1) == 0;
                dirty = true;
            }
            long dp = !state.hosting && state.joinCode != null && !state.joinFound ? now / 300 : -1;
            if (dp != dotsPhase) {
                dotsPhase = dp;
                dirty = true;
            }
        }
        return anim(now) > 0 || !toasts.isEmpty() || !freeLater.isEmpty();
    }

    void draw(Renderer r) throws Exception {
        // textures dropped last frame may still have been in use by that frame's GPU work: free one frame late
        for (Object t : freeLater) r.free(t);
        freeLater.clear();
        long now = System.currentTimeMillis();
        float anim = anim(now);
        if (anim > 0) {
            if (dirty || panelTex == null) {
                List<Ui.Hit> h = new ArrayList<Ui.Hit>();
                BufferedImage img = ui.panel(state, view, fbH, h);
                panelTex = r.upload(panelTex, img);
                panelW = img.getWidth();
                panelH = img.getHeight();
                hits = h;
                dirty = false;
            }
            r.dim(0.55f * anim);
            r.draw(panelTex, panelX(anim), panelY(), panelW, panelH, Math.min(1f, anim * 1.4f));
        }
        float y = ui.px(Ui.MARGIN);
        float right = fbW - ui.px(Ui.MARGIN) - (open ? (panelW + ui.px(Ui.MARGIN)) * anim : 0);
        for (Toast t : toasts) {
            if (t.tex == null) t.tex = r.upload(null, t.img);
            long age = now - t.born;
            float in = ease(Math.min(1f, age / 260f));
            float out = age > TOAST_MS - 400 ? (TOAST_MS - age) / 400f : 1f;
            float x = right - t.img.getWidth() + (1 - in) * t.img.getWidth();  // slides in like vanilla toasts
            r.draw(t.tex, x, y, t.img.getWidth(), t.img.getHeight(), in * out);
            y += t.img.getHeight();
        }
    }


    private float anim(long now) {
        float t = Math.min(1f, (now - animStart) / (float) ANIM_MS);
        float target = open ? 1f : 0f;
        return animFrom + (target - animFrom) * ease(t);
    }

    private static float ease(float t) {
        float u = 1 - t;
        return 1 - u * u * u;
    }

    private float panelX(float anim) {
        return fbW - ui.px(Ui.MARGIN) - panelW + (1 - anim) * ui.px(16);
    }

    private float panelY() {
        return ui.px(Ui.MARGIN);
    }

    private void toast(String kind, String title, String body) {
        toast(kind, "", title, body);
    }

    private void toast(String kind, String who, String title, String body) {
        if (ui == null) return;
        toasts.add(new Toast(kind, who, title, body, ui.toast(kind, who, title, body)));
        while (toasts.size() > 3) {
            Toast t = toasts.remove(0);
            if (t.tex != null) freeLater.add(t.tex);
        }
    }

    // ================================================================== input (backend-neutral)

    boolean isOpen() {
        return open;
    }

    /** @return true = consumed */
    boolean key(Platform p, int k, boolean down, boolean repeat, boolean shift, boolean ctrl) {
        platform = p;
        if (k == K_F9) {  // F9 (as in the Sunrise / Horizon versions) or Shift+F3 shows or hides the panel
            if (down && !repeat) setOpen(!open);
            return true;
        }
        if (k == K_F3 && (shift || swallowF3)) {
            if (down && !repeat && shift) {
                setOpen(!open);
                swallowF3 = true;
            }
            if (!down) swallowF3 = false;
            return true;  // never let Minecraft see Shift+F3 (debug screen)
        }
        if (!open) return false;
        // releases always reach the game: Shift (sneak) is held while opening with Shift+F3, and any key or button
        // the game saw go down must also see it go up, or the player keeps sneaking / walking / attacking
        if (!down) return false;
        if (k == K_ESC) {
            if (view.focus != Ui.F_NONE) focus(Ui.F_NONE);
            else setOpen(false);
        } else if (k == K_TAB && !repeat) {
            if (!state.hosting) {
                if (!joinable()) return true;
                focus(view.focus == Ui.F_CODE ? Ui.F_PASS : Ui.F_CODE);  // join view: code <-> password
            } else {
                view.tab = view.tab == Ui.TAB_ROOM ? Ui.TAB_MANAGE : Ui.TAB_ROOM;
                focus(Ui.F_NONE);
            }
        } else if (k == K_BACKSPACE && view.focus != Ui.F_NONE) {
            String v = field();
            if (!v.isEmpty()) setField(v.replace("-", "").substring(0, v.replace("-", "").length() - 1));
        } else if (k == K_ENTER && view.focus != Ui.F_NONE) {
            if (view.focus == Ui.F_HOSTPW) savePassword(view.hostPw);
            else if (view.focus == Ui.F_CODE && view.pass.isEmpty() && state.joinNeedsPw) focus(Ui.F_PASS);
            else join();
        } else if (ctrl && k == K_V && view.focus != Ui.F_NONE) {
            paste(p.clipboard());
        } else if (ctrl && k == K_C && state.hosting && view.focus == Ui.F_NONE) {
            copyCode();
        }
        return true;
    }

    private String field() {
        return view.focus == Ui.F_CODE ? view.code : view.focus == Ui.F_PASS ? view.pass : view.focus == Ui.F_HOSTPW ? view.hostPw : "";
    }

    /** raw = A-Z0-9 only; the room code is shown as XXXX-XXXX. */
    private void setField(String raw) {
        if (view.focus == Ui.F_CODE) {
            raw = raw.length() > 8 ? raw.substring(0, 8) : raw;
            view.code = raw.length() > 4 ? raw.substring(0, 4) + "-" + raw.substring(4) : raw;
        } else if (view.focus == Ui.F_PASS) {
            view.pass = raw.length() > 16 ? raw.substring(0, 16) : raw;
        } else if (view.focus == Ui.F_HOSTPW) {
            view.hostPw = raw.length() > 16 ? raw.substring(0, 16) : raw;
        }
        dirty = true;
    }

    private static String alnum(String s) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = Character.toUpperCase(s.charAt(i));
            if ((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) b.append(c);
        }
        return b.toString();
    }

    void text(String s) {
        if (view.focus == Ui.F_NONE || s == null) return;
        setField(field().replace("-", "") + alnum(s));
    }

    /** The word before the password in an invite, in any language (the invite may come from a host in another). */
    private static final java.util.regex.Pattern INVITE_PW =
            java.util.regex.Pattern.compile("(?i)(?<![A-Za-z0-9])(?:密码|密碼|password|passwort|mot de passe|contraseña|пароль|パスワード|pw)[:：\\s]*([A-Za-z0-9]{1,16})");

    /** Ctrl+V: an invite ("房间号 XXXX-XXXX 密码 YYYY") fills both fields; anything else goes into the focused one. */
    private void paste(String clip) {
        if (clip == null) return;
        java.util.regex.Matcher code = java.util.regex.Pattern.compile("([A-Za-z0-9]{4})-([A-Za-z0-9]{4})").matcher(clip);
        java.util.regex.Matcher pw = INVITE_PW.matcher(clip);
        if (!state.hosting && !joinable()) return;
        if (!state.hosting && code.find()) {
            int f = view.focus;
            view.focus = Ui.F_CODE;
            setField(alnum(code.group(1) + code.group(2)));
            if (pw.find()) {
                view.focus = Ui.F_PASS;
                setField(alnum(pw.group(1)));
            }
            view.focus = f;
            return;
        }
        text(clip);
    }

    /** Framebuffer px. @return true = consumed */
    boolean mouseMove(Platform p, float x, float y) {
        platform = p;
        mouseX = x;
        mouseY = y;
        if (!open) return false;
        String h = hitAt();
        if (h == null) h = "";
        if (!h.equals(view.hover)) {
            view.hover = h;
            dirty = true;
        }
        return true;
    }

    void scroll(float dy) {
        // the panel fits without scrolling
    }

    void click(Platform p) {
        platform = p;
        if (ui == null) return;  // nothing drawn yet
        dirty = true;
        String id = hitAt();
        if (id == null) {
            boolean inside = mouseX >= panelX(1f) && mouseY >= panelY() && mouseY < panelY() + panelH;
            if (!inside) setOpen(false);  // click outside the panel closes it
            else focus(Ui.F_NONE);
            return;
        }
        if (id.startsWith("tab")) {
            view.tab = id.charAt(3) - '0';
            focus(Ui.F_NONE);
        } else if (id.equals("code")) {
            focus(Ui.F_CODE);
        } else if (id.equals("pass")) {
            focus(Ui.F_PASS);
        } else if (id.equals("hostpw")) {
            if (view.focus != Ui.F_HOSTPW) view.hostPw = state.password;
            focus(Ui.F_HOSTPW);
        } else if (id.equals("join")) {
            join();
        } else if (id.equals("copy")) {
            copyCode();
        } else if (id.equals("invite")) {
            copyInvite();
        } else if (id.equals("pwsave")) {
            savePassword(view.focus == Ui.F_HOSTPW ? view.hostPw : state.password);
        } else if (id.equals("pwclear")) {
            savePassword("");
        } else if (id.equals("lock")) {
            Hooks.command("lock " + (state.locked ? "0" : "1"));
        } else if (id.equals("unverified")) {
            if (!Hooks.unverifiedSupported) return;
            boolean on = !Hooks.allowUnverified;
            Hooks.allowUnverified = on;
            state.unverified = on;
            dirty = true;
            toast("info", I18n.tr(on ? "unverified.on" : "unverified.off"),
                    I18n.tr(on ? "unverified.on.body" : "unverified.off.body"));
        } else if (id.equals("newcode")) {
            Hooks.command("newcode");
        } else if (id.startsWith("kick:")) {
            Hooks.command("kick " + id.substring(5));
        } else if (id.startsWith("ban:")) {
            Hooks.command("ban " + id.substring(4));
        } else if (id.startsWith("unban:")) {
            Hooks.command("unban " + id.substring(6));
        } else {
            focus(Ui.F_NONE);
        }
    }

    private void focus(int f) {
        if (view.focus != f) {
            boolean was = view.focus != Ui.F_NONE, now = f != Ui.F_NONE;
            view.focus = f;
            dirty = true;
            if (platform != null && was != now) platform.textInput(now);
        }
    }

    private String hitAt() {
        if (ui == null) return null;
        int x = Math.round(mouseX - panelX(1f)), y = Math.round(mouseY - panelY());
        for (Ui.Hit h : hits) if (h.contains(x, y)) return h.id;
        return null;
    }

    private void copyCode() {
        if (platform != null) platform.clipboard(state.code);
        toast("info", I18n.tr("toast.copied.code", state.code), I18n.tr("toast.copied.code.body"));
    }

    private void copyInvite() {
        String s = I18n.tr("invite.code", state.code) + (state.password.isEmpty() ? "" : I18n.tr("invite.password", state.password));
        if (platform != null) platform.clipboard(s);
        toast("info", I18n.tr("toast.copied.invite"), s);
    }

    private void savePassword(String pw) {
        String raw = alnum(pw);
        if (!raw.isEmpty() && raw.length() < 4) {
            toast("error", I18n.tr("toast.pw.short"), I18n.tr("toast.pw.short.body"));
            return;
        }
        Hooks.command(raw.isEmpty() ? "pw" : "pw " + raw);
        view.hostPw = "";
        focus(Ui.F_NONE);
    }

    /** The join form is usable: not hosting and not inside a world. */
    private boolean joinable() {
        return !state.hosting && !singleplayer && !inServer;
    }

    private void join() {
        if (!joinable()) return;
        String raw = alnum(view.code);
        if (raw.length() < 8) {
            toast("error", I18n.tr("toast.code.short"), I18n.tr("toast.code.short.body"));
            focus(Ui.F_CODE);
            return;
        }
        String pw = alnum(view.pass);
        Hooks.command("join " + raw + (pw.isEmpty() ? "" : " " + pw));
        toast("info", I18n.tr("toast.joining", view.code),
                I18n.tr(state.status.equals("online") ? "toast.joining.online" : "toast.joining.offline"));
        setOpen(false);  // give input back so the game can show its connecting screen
    }

    private void setOpen(boolean o) {
        if (o == open) return;
        long now = System.currentTimeMillis();
        animFrom = anim(now);
        animStart = now;
        open = o;
        dirty = true;
        if (!o) {
            focus(Ui.F_NONE);
            view.hover = "";
        }
        if (platform != null) platform.cursorFree(o);
        if (o && joinable()) focus(view.code.length() < 9 ? Ui.F_CODE : Ui.F_PASS);  // join view: start typing at once
    }

    // ================================================================== GLFW backend (Minecraft 1.13 - 1.21.x)

    private final class GlRenderer implements Renderer {
        private Gl.Tex dim;

        @Override
        public Object upload(Object old, BufferedImage img) {
            Gl.Tex t = old instanceof Gl.Tex ? (Gl.Tex) old : new Gl.Tex();
            gl.upload(t, Ui.pixels(img), img.getWidth(), img.getHeight());
            return t;
        }

        @Override
        public void free(Object tex) {
            if (tex instanceof Gl.Tex) gl.delete((Gl.Tex) tex);
        }

        @Override
        public void draw(Object tex, float x, float y, float w, float h, float alpha) {
            gl.draw((Gl.Tex) tex, x, y, w, h, alpha);
        }

        @Override
        public void dim(float alpha) {
            if (dim == null) {
                dim = new Gl.Tex();
                gl.upload(dim, new int[]{0xFF000000}, 1, 1);
            }
            gl.draw(dim, 0, 0, fbW, fbH, alpha);
        }
    }

    private Platform glfw(final long win) {
        if (glfwPlatform == null || glfwWindow != win) {
            glfwWindow = win;
            glfwPlatform = new Platform() {
                @Override
                public void cursorFree(boolean free) {
                    if (free) {
                        savedCursorMode = GLFW.glfwGetInputMode(win, GLFW.GLFW_CURSOR);
                        if (savedCursorMode != GLFW.GLFW_CURSOR_NORMAL) {
                            GLFW.glfwSetInputMode(win, GLFW.GLFW_CURSOR, GLFW.GLFW_CURSOR_NORMAL);
                            GLFW.glfwSetCursorPos(win, winW * 0.75, winH * 0.5);
                        }
                        double[] x = new double[1], y = new double[1];
                        GLFW.glfwGetCursorPos(win, x, y);
                        mouseMove(this, (float) (x[0] * fbW / winW), (float) (y[0] * fbH / winH));
                    } else {
                        if (savedCursorMode >= 0 && savedCursorMode != GLFW.GLFW_CURSOR_NORMAL) {
                            GLFW.glfwSetInputMode(win, GLFW.GLFW_CURSOR, savedCursorMode);
                            GLFW.glfwSetCursorPos(win, fwdX, fwdY);  // no camera jump when the game gets the mouse back
                        }
                        savedCursorMode = -1;
                    }
                }

                @Override
                public String clipboard() {
                    return GLFW.glfwGetClipboardString(win);
                }

                @Override
                public void clipboard(String s) {
                    GLFW.glfwSetClipboardString(win, s);
                }

                /**
                 * Windows: detach the system IME from the game window while our field has focus (room codes are
                 * A-Z / 0-9; a Chinese IME would swallow the letters). Done natively with ImmAssociateContext.
                 */
                @Override
                public void textInput(boolean on) {
                    if (!System.getProperty("os.name", "").toLowerCase().contains("win")) return;
                    try {
                        long hwnd = org.lwjgl.glfw.GLFWNativeWin32.glfwGetWin32Window(win);
                        if (hwnd != 0) Hooks.command("ime " + hwnd + " " + (on ? 0 : 1));
                    } catch (Throwable ignored) {
                    }
                }
            };
        }
        return glfwPlatform;
    }

    private Boolean glfwEvent(String kind, Object[] args) {
        if (pearlMode) return false;
        long win = (Long) args[0];
        Platform p = glfw(win);
        if (kind.equals("CursorPos")) {
            double x = (Double) args[1], y = (Double) args[2];
            if (!open) {
                fwdX = x;
                fwdY = y;
            }
            return mouseMove(p, (float) (x * fbW / winW), (float) (y * fbH / winH));
        }
        if (kind.equals("Key")) {
            int key = (Integer) args[1], action = (Integer) args[3], mods = (Integer) args[4];
            // room codes are A-Z / 0-9: type from key events (GLFW_KEY_A..Z / 0..9 are their ASCII codes), not
            // from WM_CHAR, which the system IME and focus changes can swallow
            boolean ctrlDown = (mods & (GLFW.GLFW_MOD_CONTROL | GLFW.GLFW_MOD_SUPER)) != 0;
            if (open && action != GLFW.GLFW_RELEASE && !ctrlDown
                    && ((key >= GLFW.GLFW_KEY_A && key <= GLFW.GLFW_KEY_Z) || (key >= GLFW.GLFW_KEY_0 && key <= GLFW.GLFW_KEY_9))) {
                text(String.valueOf((char) key));
                return true;
            }
            int k = key == GLFW.GLFW_KEY_F3 ? K_F3 : key == GLFW.GLFW_KEY_F9 ? K_F9
                    : key == GLFW.GLFW_KEY_ESCAPE ? K_ESC
                    : key == GLFW.GLFW_KEY_BACKSPACE ? K_BACKSPACE
                    : key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER ? K_ENTER
                    : key == GLFW.GLFW_KEY_V ? K_V : key == GLFW.GLFW_KEY_C ? K_C : key == GLFW.GLFW_KEY_TAB ? K_TAB : K_OTHER;
            return key(p, k, action != GLFW.GLFW_RELEASE, action == GLFW.GLFW_REPEAT,
                    (mods & GLFW.GLFW_MOD_SHIFT) != 0, (mods & (GLFW.GLFW_MOD_CONTROL | GLFW.GLFW_MOD_SUPER)) != 0);
        }
        if (!open) return false;
        if (kind.equals("Char") || kind.equals("CharMods")) {  // typed from key events instead; just keep them from the game
            return true;
        }
        if (kind.equals("MouseButton")) {
            boolean press = (Integer) args[2] == GLFW.GLFW_PRESS;
            if ((Integer) args[1] == GLFW.GLFW_MOUSE_BUTTON_LEFT && press) click(p);
            return press;  // releases go through (see key())
        }
        if (kind.equals("Scroll")) {
            scroll((float) (double) (Double) args[2]);
            return true;
        }
        return false;
    }
}
