package enderlink.overlay;

import java.awt.image.BufferedImage;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Minecraft 26.x ("renderpearl" GPU abstraction): draws through the game's own GUI pipeline, so it
 * works on every backend Minecraft can pick (OpenGL, Vulkan, D3D12 presentation) and is placed in GUI
 * coordinates, i.e. it follows the game's GUI scale.
 *
 * Called from the end of ToastManager#extractRenderState(GuiGraphicsExtractor) - the last GUI layer.
 * Everything is looked up by (unobfuscated) name, so a renamed method just disables the overlay.
 */
final class PearlRenderer implements Overlay.Renderer {
    static final class Tex {
        Object texture, view;
        int w, h;
    }

    private Object graphics, window;
    private Method innerBlit, fill, nextStratum, createTexture, createView, createEncoder, writeToTexture, close;
    private Method getDevice, getWidth, getHeight, getGuiScale, getHandle;
    private Object pipeline, sampler, format, minecraft;
    private int usage;
    private int guiScale = 1;

    private static Method method(Class<?> c, String name, int params) {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            for (Method m : k.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterTypes().length == params) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        for (Class<?> i : c.getInterfaces()) {
            Method m = method(i, name, params);
            if (m != null) return m;
        }
        throw new IllegalStateException("renderpearl: no " + c.getName() + "#" + name + "/" + params);
    }

    private static Object staticField(ClassLoader l, String cls, String name) throws Exception {
        Field f = Class.forName(cls, false, l).getField(name);
        return f.get(null);
    }

    private void init(Object g) throws Exception {
        ClassLoader l = g.getClass().getClassLoader();
        Class<?> gg = g.getClass();
        for (Method m : gg.getDeclaredMethods()) {  // innerBlit(RenderPipeline, GpuTextureView, GpuSampler, 4 int, 4 float, int)
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals("innerBlit") && p.length == 12 && p[1].getName().endsWith("GpuTextureView")) {
                m.setAccessible(true);
                innerBlit = m;
            }
        }
        if (innerBlit == null) throw new IllegalStateException("renderpearl: no innerBlit(GpuTextureView)");
        fill = gg.getMethod("fill", int.class, int.class, int.class, int.class, int.class);
        nextStratum = gg.getMethod("nextStratum");
        try {  // 26.4 snapshots moved it into renderer.pipeline
            pipeline = staticField(l, "net.minecraft.client.renderer.pipeline.RenderPipelines", "GUI_TEXTURED");
        } catch (Exception e) {  // 26.3 and earlier 26.x (Fabric's Knot wraps ClassNotFoundException in a RuntimeException)
            pipeline = staticField(l, "net.minecraft.client.renderer.RenderPipelines", "GUI_TEXTURED");
        }

        Class<?> rs = Class.forName("com.mojang.blaze3d.systems.RenderSystem", false, l);
        getDevice = rs.getMethod("getDevice");
        Object cache = rs.getMethod("getSamplerCache").invoke(null);
        Object linear = staticField(l, "com.mojang.renderpearl.api.textures.FilterMode", "LINEAR");
        sampler = method(cache.getClass(), "getClampToEdge", 1).invoke(cache, linear);
        format = staticField(l, "com.mojang.renderpearl.api.GpuFormat", "RGBA8_UNORM");
        Class<?> tex = Class.forName("com.mojang.renderpearl.api.textures.GpuTexture", false, l);
        usage = tex.getField("USAGE_COPY_DST").getInt(null) | tex.getField("USAGE_TEXTURE_BINDING").getInt(null);

        Class<?> dev = Class.forName("com.mojang.renderpearl.api.device.GpuDevice", false, l);
        createTexture = dev.getMethod("createTexture", String.class, int.class, format.getClass(), int.class, int.class,
                int.class, int.class);
        createView = dev.getMethod("createTextureView", tex);
        createEncoder = dev.getMethod("createCommandEncoder");
        Class<?> enc = Class.forName("com.mojang.renderpearl.api.commands.CommandEncoder", false, l);
        writeToTexture = enc.getMethod("writeToTexture", tex, ByteBuffer.class, int.class, int.class, int.class,
                int.class, int.class, int.class);
        close = Class.forName("com.mojang.renderpearl.util.UncheckedAutoCloseable", false, l).getMethod("close");

        Class<?> mc = Class.forName("net.minecraft.client.Minecraft", false, l);
        minecraft = mc.getMethod("getInstance").invoke(null);
        window = mc.getMethod("getWindow").invoke(minecraft);
        getWidth = window.getClass().getMethod("getWidth");
        getHeight = window.getClass().getMethod("getHeight");
        getGuiScale = window.getClass().getMethod("getGuiScale");
        getHandle = window.getClass().getMethod("handle");
    }

    /** Binds this frame's GuiGraphicsExtractor. */
    void begin(Object g) throws Exception {
        if (innerBlit == null) init(g);
        graphics = g;
        nextStratum.invoke(g);  // above everything Minecraft drew this frame (screens, toasts, tooltips)
        guiScale = Math.max(1, ((Number) getGuiScale.invoke(window)).intValue());
    }

    int fbWidth() throws Exception {
        return ((Number) getWidth.invoke(window)).intValue();
    }

    int fbHeight() throws Exception {
        return ((Number) getHeight.invoke(window)).intValue();
    }

    int guiScale() {
        return guiScale;
    }

    long sdlWindow() throws Exception {
        return ((Number) getHandle.invoke(window)).longValue();
    }

    @Override
    public Object upload(Object old, BufferedImage img) throws Exception {
        int w = img.getWidth(), h = img.getHeight();
        Tex t = old instanceof Tex ? (Tex) old : null;
        if (t == null || t.w != w || t.h != h) {
            if (t != null) free(t);
            Object device = getDevice.invoke(null);
            t = new Tex();
            t.texture = createTexture.invoke(device, "enderlink overlay", usage, format, w, h, 1, 1);
            t.view = createView.invoke(device, t.texture);
            t.w = w;
            t.h = h;
        }
        int[] argb = Ui.pixels(img);
        ByteBuffer buf = ByteBuffer.allocateDirect(argb.length * 4).order(ByteOrder.nativeOrder());
        for (int p : argb) {  // ARGB int -> RGBA bytes
            buf.put((byte) (p >> 16)).put((byte) (p >> 8)).put((byte) p).put((byte) (p >>> 24));
        }
        buf.flip();
        Object encoder = createEncoder.invoke(getDevice.invoke(null));
        writeToTexture.invoke(encoder, t.texture, buf, 0, 0, 0, 0, w, h);
        return t;
    }

    @Override
    public void free(Object tex) {
        if (!(tex instanceof Tex)) return;
        Tex t = (Tex) tex;
        try {
            if (t.view != null) close.invoke(t.view);
            if (t.texture != null) close.invoke(t.texture);
        } catch (Exception ignored) {
        }
        t.view = t.texture = null;
    }

    /** x, y, w, h in framebuffer px; snapped to the GUI grid (images are sized in multiples of the GUI scale). */
    @Override
    public void draw(Object tex, float x, float y, float w, float h, float alpha) throws Exception {
        Tex t = (Tex) tex;
        if (t == null || t.view == null || alpha <= 0.004f) return;
        int g = guiScale;
        int x0 = Math.round(x / g), y0 = Math.round(y / g);
        int x1 = x0 + Math.round(w / g), y1 = y0 + Math.round(h / g);
        int a = Math.max(0, Math.min(255, Math.round(alpha * 255)));
        innerBlit.invoke(graphics, pipeline, t.view, sampler, x0, y0, x1, y1, 0f, 1f, 0f, 1f, (a << 24) | 0xFFFFFF);
    }

    @Override
    public void dim(float alpha) throws Exception {
        int a = Math.max(0, Math.min(255, Math.round(alpha * 255)));
        if (a == 0) return;
        int w = (fbWidth() + guiScale - 1) / guiScale, h = (fbHeight() + guiScale - 1) / guiScale;
        fill.invoke(graphics, 0, 0, w, h, a << 24);
    }
}
