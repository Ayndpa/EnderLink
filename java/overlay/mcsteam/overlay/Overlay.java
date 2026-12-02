package mcsteam.overlay;

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.LongConsumer;

import org.lwjgl.glfw.GLFW;

import mcsteam.hook.Hooks;

/**
 * In-game overlay, Epic style: Shift+F3 opens a side panel (room code, players, join by code, rooms),
 * notifications pop in at the top right. Everything runs on the render thread:
 * {@link #accept(long)} right before glfwSwapBuffers, {@link #apply} from the wrapped GLFW input callbacks.
 */
public final class Overlay implements LongConsumer, BiFunction<String, Object[], Boolean> {
    private static final int KEY_F3 = GLFW.GLFW_KEY_F3, KEY_ESC = GLFW.GLFW_KEY_ESCAPE;
    private static final long TOAST_MS = 5000, ANIM_MS = 180;

    private final Gl gl = new Gl();
    private final Gl.Tex panelTex = new Gl.Tex(), dimTex = new Gl.Tex();

    private boolean open;
    private long animStart;
    private float animFrom;

    // window metrics (updated every frame)
    private long window;
    private int fbW = 1, fbH = 1, winW = 1, winH = 1;
    private float scale = 1;

    // panel content
    private Ui ui;
    private Ui.State state = new Ui.State();
    private int stateVersion = -1;
    private boolean dirty = true;
    private List<Ui.Hit> hits = new ArrayList<Ui.Hit>();
    private String hover = "";
    private String input = "";
    private boolean focused;
    private long caretPhase = -1;
    private float scroll;
    private long spinnerPhase = -1;

    // input bookkeeping
    private double mouseX, mouseY, fwdX, fwdY;
    private int savedCursorMode = -1;
    private boolean swallowF3;

    private static final class Toast {
        final BufferedImage img;
        final long born = System.currentTimeMillis();
        final Gl.Tex tex = new Gl.Tex();
        boolean uploaded;

        Toast(BufferedImage img) {
            this.img = img;
        }
    }

    private final List<Toast> toasts = new ArrayList<Toast>();

    public Overlay() {
    }

    // ================================================================== render (before swap)

    @Override
    public void accept(long win) {
        window = win;
        int[] a = new int[1], b = new int[1];
        GLFW.glfwGetFramebufferSize(win, a, b);
        int nfw = Math.max(1, a[0]), nfh = Math.max(1, b[0]);
        GLFW.glfwGetWindowSize(win, a, b);
        winW = Math.max(1, a[0]);
        winH = Math.max(1, b[0]);
        float ns = (nfw / (float) winW) * Math.max(1f, Math.min(1.5f, winH / 1000f));
        if (nfw != fbW || nfh != fbH || ns != scale || ui == null) {
            fbW = nfw;
            fbH = nfh;
            scale = ns;
            ui = new Ui(scale);
            dirty = true;
        }

        int v = Hooks.overlayStateVersion;
        if (v != stateVersion) {
            stateVersion = v;
            state = Ui.State.parse(Hooks.overlayState);
            dirty = true;
        }
        String ev;
        while ((ev = Hooks.overlayEvents.poll()) != null) {
            String[] f = ev.split("\t", -1);
            if (f.length >= 3) toast(f[0], f[1], f[2]);
        }

        long now = System.currentTimeMillis();
        for (Iterator<Toast> it = toasts.iterator(); it.hasNext(); ) {
            Toast t = it.next();
            if (now - t.born > TOAST_MS) {
                if (t.uploaded) gl.delete(t.tex);
                it.remove();
            }
        }
        float anim = anim(now);
        if (anim <= 0 && toasts.isEmpty()) return;  // nothing on screen: touch no GL state at all

        if (open) {
            long cp = focused ? now / 530 : -1;
            if (cp != caretPhase) {
                caretPhase = cp;
                dirty = true;
            }
            long sp = hasSearching() ? now / 300 : -1;
            if (sp != spinnerPhase) {
                spinnerPhase = sp;
                dirty = true;
            }
        }

        gl.begin(fbW, fbH);
        try {
            if (dimTex.id == 0) {
                BufferedImage d = Ui.dim();
                gl.upload(dimTex, Ui.pixels(d), 1, 1);
            }
            if (anim > 0) {
                if (dirty) {
                    List<Ui.Hit> h = new ArrayList<Ui.Hit>();
                    BufferedImage img = ui.panel(state, fbH, h, hover, input, focused, (caretPhase & 1) == 0, scroll);
                    gl.upload(panelTex, Ui.pixels(img), img.getWidth(), img.getHeight());
                    hits = h;
                    dirty = false;
                }
                gl.draw(dimTex, 0, 0, fbW, fbH, 0.45f * anim);
                gl.draw(panelTex, panelX(anim), 0, panelTex.w, panelTex.h, Math.min(1f, anim * 1.5f));
            }
            float y = 20 * scale;
            for (Toast t : toasts) {
                if (!t.uploaded) {
                    gl.upload(t.tex, Ui.pixels(t.img), t.img.getWidth(), t.img.getHeight());
                    t.uploaded = true;
                }
                long age = now - t.born;
                float in = ease(Math.min(1f, age / 260f));
                float out = age > TOAST_MS - 400 ? (TOAST_MS - age) / 400f : 1f;
                float right = open ? fbW - Ui.PANEL_W * scale * anim : fbW;  // stay left of the panel
                float x = right - t.tex.w - 10 * scale + (1 - in) * 60 * scale;
                gl.draw(t.tex, x, y, t.tex.w, t.tex.h, in * out);
                y += t.tex.h - 12 * scale;
            }
        } finally {
            gl.end();
        }
    }

    private boolean hasSearching() {
        for (Ui.World w : state.worlds) if (!w.resolved) return true;
        return false;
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
        return fbW - Ui.PANEL_W * scale * anim;
    }

    private void toast(String kind, String title, String body) {
        if (ui == null) return;
        toasts.add(new Toast(ui.toast(kind, title, body)));
        while (toasts.size() > 3) {
            Toast t = toasts.remove(0);
            if (t.uploaded) gl.delete(t.tex);
        }
    }

    // ================================================================== input (wrapped GLFW callbacks)

    @Override
    public Boolean apply(String kind, Object[] args) {
        long win = (Long) args[0];
        if (kind.equals("CursorPos")) {
            mouseX = (Double) args[1];
            mouseY = (Double) args[2];
            if (!open) {
                fwdX = mouseX;
                fwdY = mouseY;
                return false;
            }
            updateHover();
            return true;
        }
        if (kind.equals("Key")) return key(win, (Integer) args[1], (Integer) args[3], (Integer) args[4]);
        if (!open) return false;
        if (kind.equals("Char") || kind.equals("CharMods")) {  // Minecraft uses CharMods
            if (focused) typeChar((Integer) args[1]);
            return true;
        }
        if (kind.equals("MouseButton")) {
            if ((Integer) args[1] == GLFW.GLFW_MOUSE_BUTTON_LEFT && (Integer) args[2] == GLFW.GLFW_PRESS) click(win);
            return true;
        }
        if (kind.equals("Scroll")) {
            float max = Math.max(0, Ui.listHeight(state) - 120);
            scroll = Math.max(0, Math.min(max, scroll - (float) (double) (Double) args[2] * 40));
            dirty = true;
            return true;
        }
        return false;
    }

    private boolean key(long win, int key, int action, int mods) {
        boolean shift = (mods & GLFW.GLFW_MOD_SHIFT) != 0;
        if (key == KEY_F3 && (shift || swallowF3)) {
            if (action == GLFW.GLFW_PRESS && shift) {
                setOpen(win, !open);
                swallowF3 = true;
            }
            if (action == GLFW.GLFW_RELEASE) swallowF3 = false;
            return true;  // never let Minecraft see Shift+F3 (debug screen)
        }
        if (!open) return false;
        if (action == GLFW.GLFW_RELEASE) return true;
        boolean ctrl = (mods & (GLFW.GLFW_MOD_CONTROL | GLFW.GLFW_MOD_SUPER)) != 0;
        if (key == KEY_ESC) {
            if (focused) {
                focused = false;
                dirty = true;
            } else {
                setOpen(win, false);
            }
        } else if (focused && key == GLFW.GLFW_KEY_BACKSPACE && !input.isEmpty()) {
            input = input.substring(0, input.length() - 1);
            dirty = true;
        } else if (focused && (key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER)) {
            join(win, input);
        } else if (focused && ctrl && key == GLFW.GLFW_KEY_V) {
            String clip = GLFW.glfwGetClipboardString(win);
            if (clip != null) for (int i = 0; i < clip.length(); i++) typeChar(clip.charAt(i));
        } else if (ctrl && key == GLFW.GLFW_KEY_C && state.hosting) {
            copyCode(win);
        }
        return true;
    }

    private void typeChar(int cp) {
        char c = Character.toUpperCase((char) cp);
        boolean ok = (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
        String raw = input.replace("-", "");
        if (!ok || raw.length() >= 8) return;
        raw += c;
        input = raw.length() > 4 ? raw.substring(0, 4) + "-" + raw.substring(4) : raw;
        dirty = true;
    }

    private void click(long win) {
        String id = hitAt();
        if (id == null) {
            // outside the panel closes it; inside on empty space just drops focus
            if (fbX() < panelX(1f)) setOpen(win, false);
            else if (focused) {
                focused = false;
                dirty = true;
            }
            return;
        }
        if (id.equals("close")) {
            setOpen(win, false);
        } else if (id.equals("copy")) {
            copyCode(win);
        } else if (id.equals("field")) {
            focused = true;
            dirty = true;
        } else if (id.equals("join")) {
            join(win, input);
        } else if (id.startsWith("join:")) {
            join(win, id.substring(5));
        } else if (focused) {
            focused = false;
            dirty = true;
        }
    }

    private void copyCode(long win) {
        GLFW.glfwSetClipboardString(win, state.code);
        toast("info", "已复制房间码  " + state.code, "发给好友，对方在面板里输入即可加入");
    }

    private void join(long win, String code) {
        String raw = code.replace("-", "").trim();
        if (raw.length() < 4) {
            toast("error", "房间码不完整", "房间码是 8 位字母和数字");
            return;
        }
        Hooks.command("join " + raw);
        toast("info", "正在加入 " + code, "找到房间后会自动连接");
        input = "";
        focused = false;
        setOpen(win, false);  // give input back so the game can open its connect screen
    }

    private float fbX() {
        return (float) (mouseX * fbW / winW);
    }

    private float fbY() {
        return (float) (mouseY * fbH / winH);
    }

    private String hitAt() {
        int x = Math.round(fbX() - panelX(1f)), y = Math.round(fbY());
        for (Ui.Hit h : hits) if (h.contains(x, y)) return h.id;
        return null;
    }

    private void updateHover() {
        String h = hitAt();
        if (h == null) h = "";
        if (!h.equals(hover)) {
            hover = h;
            dirty = true;
        }
    }

    private void setOpen(long win, boolean o) {
        if (o == open) return;
        long now = System.currentTimeMillis();
        animFrom = anim(now);
        animStart = now;
        open = o;
        dirty = true;
        if (o) {
            savedCursorMode = GLFW.glfwGetInputMode(win, GLFW.GLFW_CURSOR);
            if (savedCursorMode != GLFW.GLFW_CURSOR_NORMAL) {
                GLFW.glfwSetInputMode(win, GLFW.GLFW_CURSOR, GLFW.GLFW_CURSOR_NORMAL);
                GLFW.glfwSetCursorPos(win, winW * 0.75, winH * 0.5);
            }
            double[] x = new double[1], y = new double[1];
            GLFW.glfwGetCursorPos(win, x, y);
            mouseX = x[0];
            mouseY = y[0];
            updateHover();
        } else {
            focused = false;
            hover = "";
            if (savedCursorMode >= 0 && savedCursorMode != GLFW.GLFW_CURSOR_NORMAL) {
                GLFW.glfwSetInputMode(win, GLFW.GLFW_CURSOR, savedCursorMode);
                GLFW.glfwSetCursorPos(win, fwdX, fwdY);  // no camera jump when the game gets the mouse back
            }
            savedCursorMode = -1;
        }
    }
}
