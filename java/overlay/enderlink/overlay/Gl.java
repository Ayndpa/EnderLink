package enderlink.overlay;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;

import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;
import org.lwjgl.opengl.GLCapabilities;

/**
 * Draws straight-alpha textured quads on the default framebuffer right before the swap,
 * and restores every piece of GL state it touches (Minecraft caches GL state on its side).
 * Works in core profile (1.17+) and compatibility profile (1.13 - 1.16).
 */
final class Gl {
    private int program, vao, vbo, uRect, uScreen, uAlpha, uTex;
    private boolean hasVao, hasSampler, hasFbo, ready;
    private int fbW, fbH;

    static final class Tex {
        int id, w, h;
    }

    void init() {
        GLCapabilities caps = GL.getCapabilities();
        hasVao = caps.OpenGL30 || caps.GL_ARB_vertex_array_object;
        hasSampler = caps.OpenGL33 || caps.GL_ARB_sampler_objects;
        hasFbo = caps.OpenGL30 || caps.GL_ARB_framebuffer_object;
        program = link(true);
        if (program == 0) program = link(false);
        if (program == 0) throw new IllegalStateException("overlay shader failed to compile");
        uRect = GL20.glGetUniformLocation(program, "u_rect");
        uScreen = GL20.glGetUniformLocation(program, "u_screen");
        uAlpha = GL20.glGetUniformLocation(program, "u_alpha");
        uTex = GL20.glGetUniformLocation(program, "u_tex");

        int prevVao = hasVao ? GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING) : 0;
        int prevBuf = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        if (hasVao) {
            vao = GL30.glGenVertexArrays();
            GL30.glBindVertexArray(vao);
        }
        vbo = GL15.glGenBuffers();
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
        FloatBuffer quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(new float[]{0, 0, 1, 0, 0, 1, 1, 1}).flip();
        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, quad, GL15.GL_STATIC_DRAW);
        if (hasVao) {
            GL20.glEnableVertexAttribArray(0);
            GL20.glVertexAttribPointer(0, 2, GL11.GL_FLOAT, false, 8, 0L);
            GL30.glBindVertexArray(prevVao);
        }
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, prevBuf);
        ready = true;
    }

    private static int link(boolean core) {
        String vs = core
                ? "#version 150\nin vec2 a_pos;\nuniform vec4 u_rect;\nuniform vec2 u_screen;\nout vec2 v_uv;\n"
                : "#version 120\nattribute vec2 a_pos;\nuniform vec4 u_rect;\nuniform vec2 u_screen;\nvarying vec2 v_uv;\n";
        vs += "void main() {\n"
                + "  vec2 p = u_rect.xy + a_pos * u_rect.zw;\n"
                + "  v_uv = a_pos;\n"
                + "  gl_Position = vec4(p.x / u_screen.x * 2.0 - 1.0, 1.0 - p.y / u_screen.y * 2.0, 0.0, 1.0);\n"
                + "}\n";
        String fs = core
                ? "#version 150\nin vec2 v_uv;\nuniform sampler2D u_tex;\nuniform float u_alpha;\nout vec4 o_color;\n"
                + "void main() { vec4 c = texture(u_tex, v_uv); o_color = vec4(c.rgb, c.a * u_alpha); }\n"
                : "#version 120\nvarying vec2 v_uv;\nuniform sampler2D u_tex;\nuniform float u_alpha;\n"
                + "void main() { vec4 c = texture2D(u_tex, v_uv); gl_FragColor = vec4(c.rgb, c.a * u_alpha); }\n";
        int v = compile(GL20.GL_VERTEX_SHADER, vs), f = compile(GL20.GL_FRAGMENT_SHADER, fs);
        if (v == 0 || f == 0) {
            if (v != 0) GL20.glDeleteShader(v);
            if (f != 0) GL20.glDeleteShader(f);
            return 0;
        }
        int p = GL20.glCreateProgram();
        GL20.glAttachShader(p, v);
        GL20.glAttachShader(p, f);
        GL20.glBindAttribLocation(p, 0, "a_pos");
        if (core) GL30.glBindFragDataLocation(p, 0, "o_color");
        GL20.glLinkProgram(p);
        GL20.glDeleteShader(v);
        GL20.glDeleteShader(f);
        if (GL20.glGetProgrami(p, GL20.GL_LINK_STATUS) == 0) {
            GL20.glDeleteProgram(p);
            return 0;
        }
        return p;
    }

    private static int compile(int type, String src) {
        int s = GL20.glCreateShader(type);
        GL20.glShaderSource(s, src);
        GL20.glCompileShader(s);
        if (GL20.glGetShaderi(s, GL20.GL_COMPILE_STATUS) == 0) {
            GL20.glDeleteShader(s);
            return 0;
        }
        return s;
    }

    /** Uploads straight-alpha ARGB pixels (BufferedImage TYPE_INT_ARGB). Must be inside begin()/end(). */
    void upload(Tex t, int[] argb, int w, int h) {
        if (t.id == 0) t.id = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, t.id);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, 0x812F /* CLAMP_TO_EDGE */);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, 0x812F);
        IntBuffer buf = ByteBuffer.allocateDirect(argb.length * 4).order(ByteOrder.nativeOrder()).asIntBuffer();
        buf.put(argb).flip();
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, w, h, 0, 0x80E1 /* BGRA */,
                0x8367 /* UNSIGNED_INT_8_8_8_8_REV */, buf);
        t.w = w;
        t.h = h;
    }

    void delete(Tex t) {
        if (t != null && t.id != 0) GL11.glDeleteTextures(t.id);
        if (t != null) t.id = 0;
    }

    // ------------------------------------------------------------------ saved state
    private int sProgram, sVao, sBuf, sActive, sTex, sSampler, sFbo, sPbo;
    private boolean sBlend, sDepth, sCull, sScissor, sStencil, sAttr0;
    private int sSrcRgb, sDstRgb, sSrcA, sDstA, sEqRgb, sEqA;
    private final int[] sViewport = new int[4];
    private final ByteBuffer sMask = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder());
    private int sAlign, sRowLen, sSkipPix, sSkipRows;

    void begin(int width, int height) {
        if (!ready) init();
        fbW = width;
        fbH = height;
        sProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        sVao = hasVao ? GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING) : 0;
        sBuf = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        sActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        sTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        sSampler = hasSampler ? GL11.glGetInteger(GL33.GL_SAMPLER_BINDING) : 0;
        sFbo = hasFbo ? GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING) : 0;
        sPbo = GL11.glGetInteger(0x88EF /* PIXEL_UNPACK_BUFFER_BINDING */);
        sBlend = GL11.glIsEnabled(GL11.GL_BLEND);
        sDepth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        sCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        sScissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        sStencil = GL11.glIsEnabled(GL11.GL_STENCIL_TEST);
        sSrcRgb = GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB);
        sDstRgb = GL11.glGetInteger(GL14.GL_BLEND_DST_RGB);
        sSrcA = GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA);
        sDstA = GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA);
        sEqRgb = GL11.glGetInteger(GL20.GL_BLEND_EQUATION_RGB);
        sEqA = GL11.glGetInteger(GL20.GL_BLEND_EQUATION_ALPHA);
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, sViewport);
        sMask.clear();
        GL11.glGetBooleanv(GL11.GL_COLOR_WRITEMASK, sMask);
        sAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
        sRowLen = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
        sSkipPix = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);
        sSkipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
        sAttr0 = !hasVao && GL20.glGetVertexAttribi(0, GL20.GL_VERTEX_ATTRIB_ARRAY_ENABLED) != 0;

        if (hasFbo) GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, 0);
        GL15.glBindBuffer(0x88EC /* PIXEL_UNPACK_BUFFER */, 0);
        if (hasSampler) GL33.glBindSampler(0, 0);
        GL11.glViewport(0, 0, fbW, fbH);
        GL11.glDisable(GL11.GL_DEPTH_TEST);
        GL11.glDisable(GL11.GL_CULL_FACE);
        GL11.glDisable(GL11.GL_SCISSOR_TEST);
        GL11.glDisable(GL11.GL_STENCIL_TEST);
        GL11.glEnable(GL11.GL_BLEND);
        GL14.glBlendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);
        GL14.glBlendEquation(GL14.GL_FUNC_ADD);
        GL11.glColorMask(true, true, true, true);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
        GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
        GL20.glUseProgram(program);
        GL20.glUniform2f(uScreen, fbW, fbH);
        GL20.glUniform1i(uTex, 0);
        if (hasVao) {
            GL30.glBindVertexArray(vao);
        } else {
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GL20.glEnableVertexAttribArray(0);
            GL20.glVertexAttribPointer(0, 2, GL11.GL_FLOAT, false, 8, 0L);
        }
    }

    void draw(Tex t, float x, float y, float w, float h, float alpha) {
        if (t == null || t.id == 0 || alpha <= 0.001f) return;
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, t.id);
        GL20.glUniform4f(uRect, x, y, w, h);
        GL20.glUniform1f(uAlpha, Math.min(1f, alpha));
        GL11.glDrawArrays(GL11.GL_TRIANGLE_STRIP, 0, 4);
    }

    void end() {
        if (!hasVao && !sAttr0) GL20.glDisableVertexAttribArray(0);
        if (hasVao) GL30.glBindVertexArray(sVao);
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, sBuf);
        GL20.glUseProgram(sProgram);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, sTex);
        if (hasSampler) GL33.glBindSampler(0, sSampler);
        GL13.glActiveTexture(sActive);
        GL15.glBindBuffer(0x88EC, sPbo);
        if (hasFbo) GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, sFbo);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, sAlign);
        GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, sRowLen);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, sSkipPix);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, sSkipRows);
        GL11.glColorMask(sMask.get(0) != 0, sMask.get(1) != 0, sMask.get(2) != 0, sMask.get(3) != 0);
        GL14.glBlendFuncSeparate(sSrcRgb, sDstRgb, sSrcA, sDstA);
        GL20.glBlendEquationSeparate(sEqRgb, sEqA);
        set(GL11.GL_BLEND, sBlend);
        set(GL11.GL_DEPTH_TEST, sDepth);
        set(GL11.GL_CULL_FACE, sCull);
        set(GL11.GL_SCISSOR_TEST, sScissor);
        set(GL11.GL_STENCIL_TEST, sStencil);
        GL11.glViewport(sViewport[0], sViewport[1], sViewport[2], sViewport[3]);
    }

    private static void set(int cap, boolean on) {
        if (on) GL11.glEnable(cap);
        else GL11.glDisable(cap);
    }
}
