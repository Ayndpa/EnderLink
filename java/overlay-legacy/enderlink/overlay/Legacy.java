package enderlink.overlay;

import java.awt.image.BufferedImage;
import java.nio.IntBuffer;

import org.lwjgl.BufferUtils;
import org.lwjgl.Sys;
import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.Display;
import org.lwjgl.opengl.EXTFramebufferObject;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GLContext;

import enderlink.hook.Hooks;

/**
 * Minecraft 1.7 - 1.12 backend (LWJGL 2). Compiled on its own against LWJGL 2 (the rest of the overlay is
 * compiled against LWJGL 3, whose classes share package names) and loaded by name from {@link Overlay}.
 *
 * <ul>
 *   <li>Rendering: entry of {@code Display.update(boolean)}, i.e. right before the frame is swapped, with the
 *       fixed-function pipeline these versions use. All GL state we touch is pushed and restored, so the game's
 *       own state cache (GlStateManager) stays valid.</li>
 *   <li>Input: {@code Keyboard.next()} / {@code Mouse.next()} hand each event to us first. Presses go to the panel
 *       while it is open; releases always reach the game (no stuck sneak / walk / attack).</li>
 * </ul>
 */
final class Legacy implements Overlay.Backend, Overlay.Platform, Overlay.Renderer {
    private final Overlay o;
    private GuiScale scale;
    private int fbW = 1, fbH = 1;
    private boolean regrab;

    private static final class Tex {
        int id;
    }

    public Legacy(Overlay o) {
        this.o = o;
        if (McAssets.gameLoader == null) McAssets.gameLoader = Display.class.getClassLoader();
    }

    @Override
    public Boolean handle(String kind) throws Exception {
        if (kind.equals("L2Frame")) {
            frame();
            return false;
        }
        if (kind.equals("L2Key")) return key();
        if (kind.equals("L2Mouse")) return mouse();
        return false;
    }

    // ================================================================== frame

    private void frame() throws Exception {
        if (!Display.isCreated()) return;
        fbW = Math.max(1, Display.getWidth());
        fbH = Math.max(1, Display.getHeight());
        if (scale == null) scale = new GuiScale();
        o.metrics(fbW, fbH, scale.scale(fbW, fbH));
        if (!o.prepare()) return;
        begin();
        try {
            o.draw(this);
        } finally {
            end();
        }
    }

    private int savedTex, savedActive, savedProgram, savedFbo;
    private boolean hasShaders, hasFbo, hasExtFbo;

    private void begin() {
        ContextCapabilities caps = GLContext.getCapabilities();
        hasShaders = caps.OpenGL20;
        hasFbo = caps.OpenGL30;
        hasExtFbo = !hasFbo && caps.GL_EXT_framebuffer_object;
        savedActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        savedTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        if (hasShaders) {
            savedProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
            GL20.glUseProgram(0);
        }
        if (hasFbo) {
            savedFbo = GL11.glGetInteger(GL30.GL_FRAMEBUFFER_BINDING);
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
        } else if (hasExtFbo) {
            savedFbo = GL11.glGetInteger(EXTFramebufferObject.GL_FRAMEBUFFER_BINDING_EXT);
            EXTFramebufferObject.glBindFramebufferEXT(EXTFramebufferObject.GL_FRAMEBUFFER_EXT, 0);
        }
        GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
        GL11.glPushClientAttrib(0xFFFFFFFF);  // GL_CLIENT_ALL_ATTRIB_BITS (not defined in LWJGL 2)
        GL11.glMatrixMode(GL11.GL_TEXTURE);
        GL11.glPushMatrix();
        GL11.glLoadIdentity();
        GL11.glMatrixMode(GL11.GL_PROJECTION);
        GL11.glPushMatrix();
        GL11.glLoadIdentity();
        GL11.glOrtho(0, fbW, fbH, 0, -1, 1);
        GL11.glMatrixMode(GL11.GL_MODELVIEW);
        GL11.glPushMatrix();
        GL11.glLoadIdentity();
        GL11.glViewport(0, 0, fbW, fbH);
        // the lightmap lives on texture unit 1; keep it out of our quads
        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        GL11.glDisable(GL11.GL_TEXTURE_2D);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        for (int cap : new int[]{GL11.GL_DEPTH_TEST, GL11.GL_CULL_FACE, GL11.GL_LIGHTING, GL11.GL_ALPHA_TEST, GL11.GL_FOG,
                GL11.GL_SCISSOR_TEST, GL11.GL_STENCIL_TEST, GL11.GL_COLOR_LOGIC_OP, GL11.GL_TEXTURE_GEN_S,
                GL11.GL_TEXTURE_GEN_T, GL11.GL_COLOR_MATERIAL}) {
            GL11.glDisable(cap);
        }
        GL11.glEnable(GL11.GL_TEXTURE_2D);
        GL11.glEnable(GL11.GL_BLEND);
        GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
        GL11.glColorMask(true, true, true, true);
        GL11.glDepthMask(false);
        GL11.glPolygonMode(GL11.GL_FRONT_AND_BACK, GL11.GL_FILL);
        GL11.glTexEnvi(GL11.GL_TEXTURE_ENV, GL11.GL_TEXTURE_ENV_MODE, GL11.GL_MODULATE);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
        GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
    }

    private void end() {
        GL11.glMatrixMode(GL11.GL_MODELVIEW);
        GL11.glPopMatrix();
        GL11.glMatrixMode(GL11.GL_PROJECTION);
        GL11.glPopMatrix();
        GL11.glMatrixMode(GL11.GL_TEXTURE);
        GL11.glPopMatrix();
        GL11.glPopClientAttrib();
        GL11.glPopAttrib();  // also restores the matrix mode, enables, blend, colour, viewport
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, savedTex);
        if (hasShaders) GL20.glUseProgram(savedProgram);
        if (hasFbo) GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, savedFbo);
        else if (hasExtFbo) EXTFramebufferObject.glBindFramebufferEXT(EXTFramebufferObject.GL_FRAMEBUFFER_EXT, savedFbo);
        GL13.glActiveTexture(savedActive);
    }

    // ================================================================== Renderer

    @Override
    public Object upload(Object old, BufferedImage img) {
        Tex t = old instanceof Tex ? (Tex) old : new Tex();
        if (t.id == 0) t.id = GL11.glGenTextures();
        int w = img.getWidth(), h = img.getHeight();
        int[] px = Ui.pixels(img);
        IntBuffer buf = BufferUtils.createIntBuffer(w * h);
        buf.put(px, 0, w * h).flip();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, t.id);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        // int ARGB in memory (little endian) = BGRA bytes
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, w, h, 0, GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, buf);
        return t;
    }

    @Override
    public void free(Object tex) {
        if (tex instanceof Tex && ((Tex) tex).id != 0) {
            GL11.glDeleteTextures(((Tex) tex).id);
            ((Tex) tex).id = 0;
        }
    }

    @Override
    public void draw(Object tex, float x, float y, float w, float h, float alpha) {
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, ((Tex) tex).id);
        GL11.glColor4f(1f, 1f, 1f, alpha);
        GL11.glBegin(GL11.GL_QUADS);
        GL11.glTexCoord2f(0, 0);
        GL11.glVertex2f(x, y);
        GL11.glTexCoord2f(0, 1);
        GL11.glVertex2f(x, y + h);
        GL11.glTexCoord2f(1, 1);
        GL11.glVertex2f(x + w, y + h);
        GL11.glTexCoord2f(1, 0);
        GL11.glVertex2f(x + w, y);
        GL11.glEnd();
    }

    @Override
    public void dim(float alpha) {
        GL11.glDisable(GL11.GL_TEXTURE_2D);
        GL11.glColor4f(0f, 0f, 0f, alpha);
        GL11.glBegin(GL11.GL_QUADS);
        GL11.glVertex2f(0, 0);
        GL11.glVertex2f(0, fbH);
        GL11.glVertex2f(fbW, fbH);
        GL11.glVertex2f(fbW, 0);
        GL11.glEnd();
        GL11.glEnable(GL11.GL_TEXTURE_2D);
    }

    // ================================================================== input

    private boolean key() {
        int k = Keyboard.getEventKey();
        boolean down = Keyboard.getEventKeyState();
        boolean shift = Keyboard.isKeyDown(Keyboard.KEY_LSHIFT) || Keyboard.isKeyDown(Keyboard.KEY_RSHIFT);
        boolean ctrl = Keyboard.isKeyDown(Keyboard.KEY_LCONTROL) || Keyboard.isKeyDown(Keyboard.KEY_RCONTROL)
                || Keyboard.isKeyDown(Keyboard.KEY_LMETA) || Keyboard.isKeyDown(Keyboard.KEY_RMETA);
        // room codes are A-Z / 0-9: take them from the key itself, not the typed character an IME may swallow
        if (o.isOpen() && down && !ctrl) {
            String n = Keyboard.getKeyName(k);
            if (n != null && n.length() == 1 && Character.isLetterOrDigit(n.charAt(0))) {
                o.text(n.toUpperCase());
                return true;
            }
        }
        int kk = k == Keyboard.KEY_F3 ? Overlay.K_F3 : k == Keyboard.KEY_F9 ? Overlay.K_F9
                : k == Keyboard.KEY_ESCAPE ? Overlay.K_ESC
                : k == Keyboard.KEY_BACK ? Overlay.K_BACKSPACE
                : k == Keyboard.KEY_RETURN || k == Keyboard.KEY_NUMPADENTER ? Overlay.K_ENTER
                : k == Keyboard.KEY_V ? Overlay.K_V : k == Keyboard.KEY_C ? Overlay.K_C
                : k == Keyboard.KEY_TAB ? Overlay.K_TAB : Overlay.K_OTHER;
        return o.key(this, kk, down, Keyboard.isRepeatEvent(), shift, ctrl);
    }

    private boolean mouse() {
        // LWJGL 2: origin bottom-left, in framebuffer pixels
        o.mouseMove(this, Mouse.getEventX(), fbH - 1 - Mouse.getEventY());
        if (!o.isOpen()) return false;
        int button = Mouse.getEventButton();
        boolean pressed = Mouse.getEventButtonState();
        if (button == 0 && pressed) o.click(this);
        int wheel = Mouse.getEventDWheel();
        if (wheel != 0) o.scroll(wheel / 120f);
        return !(button >= 0 && !pressed);  // releases go through to the game
    }

    // ================================================================== Platform

    @Override
    public void cursorFree(boolean free) {
        if (free) {
            regrab = Mouse.isGrabbed();
            if (regrab) {
                Mouse.setGrabbed(false);
                Mouse.setCursorPosition(fbW * 3 / 4, fbH / 2);
            }
            o.mouseMove(this, Mouse.getX(), fbH - 1 - Mouse.getY());  // before capturing: getX/getY get hidden then
            Hooks.legacyMouseCaptured = true;
        } else {
            Hooks.legacyMouseCaptured = false;
            if (regrab) {
                Mouse.setGrabbed(true);
                Mouse.getDX();  // drop the movement made over the panel
                Mouse.getDY();
            }
            regrab = false;
        }
    }

    @Override
    public String clipboard() {
        try {
            Object s = java.awt.Toolkit.getDefaultToolkit().getSystemClipboard()
                    .getData(java.awt.datatransfer.DataFlavor.stringFlavor);
            if (s instanceof String) return (String) s;
        } catch (Throwable ignored) {
        }
        try {
            return Sys.getClipboard();
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public void clipboard(String s) {
        try {
            java.awt.datatransfer.StringSelection sel = new java.awt.datatransfer.StringSelection(s);
            java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().setContents(sel, sel);
        } catch (Throwable ignored) {
        }
    }

    /** Windows: detach the IME from the game window while a field has focus (same as the GLFW backend). */
    @Override
    public void textInput(boolean on) {
        if (!System.getProperty("os.name", "").toLowerCase().contains("win")) return;
        try {
            java.lang.reflect.Field f = Display.class.getDeclaredField("display_impl");
            f.setAccessible(true);
            Object impl = f.get(null);
            java.lang.reflect.Method m = impl.getClass().getDeclaredMethod("getHwnd");
            m.setAccessible(true);
            long hwnd = ((Number) m.invoke(impl)).longValue();
            if (hwnd != 0) Hooks.command("ime " + hwnd + " " + (on ? 0 : 1));
        } catch (Throwable ignored) {
        }
    }
}
