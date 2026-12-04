package enderlink.xform;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Loaded in a private class loader together with ASM, so our ASM copy never
 * clashes with the one shipped by the game / mod loader.
 *
 * Patches only Netty classes (never Minecraft classes), which is why it works on
 * every Minecraft version and every mod loader without mappings.
 */
public final class NettyTransformer implements ClassFileTransformer {
    static final String HOOKS = "enderlink/hook/Hooks";
    static final String ABSTRACT_CHANNEL = "io/netty/channel/AbstractChannel";
    static final String NIO_SERVER = "io/netty/channel/socket/nio/NioServerSocketChannel";
    /** Native transports: Minecraft 1.21.x+ / 26.x uses KQueue on macOS (and Epoll on Linux) instead of NIO. */
    static final String KQUEUE_SERVER = "io/netty/channel/kqueue/KQueueServerSocketChannel";
    static final String EPOLL_SERVER = "io/netty/channel/epoll/EpollServerSocketChannel";
    static final String BOOTSTRAP = "io/netty/bootstrap/Bootstrap";
    static final String GLFW = "org/lwjgl/glfw/GLFW";
    static final String SDL_EVENTS = "org/lwjgl/sdl/SDLEvents";
    static final String SDL_EVENT = "org/lwjgl/sdl/SDL_Event";
    static final String TOAST_MANAGER = "net/minecraft/client/gui/components/toasts/ToastManager";
    static final String DATAGRAM_SOCKET = "java/net/DatagramSocket";

    /** Simple Voice Chat 2.x (all loaders): the server's UDP socket. Not a Minecraft class, never obfuscated. */
    static final String VOICECHAT_SOCKET = "de/maxhenkel/voicechat/plugins/impl/VoicechatSocketImpl";

    /** VoicechatSocketImpl#open(port, bindAddress) ends with {@code Hooks.voiceServerBound(this.getLocalPort())}. */
    private static byte[] patchVoicechatSocket(byte[] bytes, final String cls) {
        try {
            ClassReader cr = new ClassReader(bytes);
            ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
            final boolean[] found = {false};
            cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
                @Override
                public MethodVisitor visitMethod(int access, String mName, String d, String sig, String[] ex) {
                    MethodVisitor mv = super.visitMethod(access, mName, d, sig, ex);
                    if (!"open".equals(mName) || !"(ILjava/lang/String;)V".equals(d)) return mv;
                    found[0] = true;
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitInsn(int op) {
                            if (op == Opcodes.RETURN) {
                                super.visitVarInsn(Opcodes.ALOAD, 0);
                                super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, cls, "getLocalPort", "()I", false);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "voiceServerBound", "(I)V", false);
                            }
                            super.visitInsn(op);
                        }
                    };
                }
            }, 0);
            if (!found[0]) return null;
            System.out.println("[EnderLink] patched Simple Voice Chat socket (voice relay)");
            return cw.toByteArray();
        } catch (Throwable t) {
            System.err.println("[EnderLink] failed to patch Simple Voice Chat socket: " + t);
            return null;
        }
    }

    /** DatagramSocket#send(p) starts with {@code Hooks.datagramSend(p)}: see the host's own LAN announcement. */
    private static byte[] patchDatagramSocket(byte[] bytes) {
        try {
            ClassReader cr = new ClassReader(bytes);
            ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
            final boolean[] found = {false};
            cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
                @Override
                public MethodVisitor visitMethod(int access, String mName, String d, String sig, String[] ex) {
                    MethodVisitor mv = super.visitMethod(access, mName, d, sig, ex);
                    if (!"send".equals(mName) || !"(Ljava/net/DatagramPacket;)V".equals(d)) return mv;
                    found[0] = true;
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            super.visitVarInsn(Opcodes.ALOAD, 1);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "datagramSend",
                                    "(Ljava/net/DatagramPacket;)V", false);
                        }
                    };
                }
            }, 0);
            if (!found[0]) return null;
            System.out.println("[EnderLink] patched java.net.DatagramSocket (LAN announce)");
            return cw.toByteArray();
        } catch (Throwable t) {
            System.err.println("[EnderLink] failed to patch java.net.DatagramSocket: " + t);
            return null;
        }
    }

    /**
     * Minecraft 26.x (SDL3 windowing): SDL_PollEvent(e) becomes
     * {@code while (SDL_PollEvent$enderlink(e)) { if (!Hooks.sdlEvent(e)) return true; } return false;}
     * so the overlay can consume input events before the game sees them.
     */
    private static byte[] patchSdlEvents(byte[] bytes) {
        try {
            ClassReader cr = new ClassReader(bytes);
            ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES) {
                @Override
                protected String getCommonSuperClass(String a, String b) {
                    return "java/lang/Object";  // only one object type is ever merged here
                }
            };
            final String desc = "(L" + SDL_EVENT + ";)Z";
            final boolean[] found = {false};
            cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
                @Override
                public MethodVisitor visitMethod(int access, String mName, String d, String sig, String[] ex) {
                    if ("SDL_PollEvent".equals(mName) && desc.equals(d) && (access & Opcodes.ACC_STATIC) != 0) {
                        found[0] = true;
                        return super.visitMethod(access, "SDL_PollEvent$enderlink", d, sig, ex);
                    }
                    return super.visitMethod(access, mName, d, sig, ex);
                }

                @Override
                public void visitEnd() {
                    if (found[0]) {
                        MethodVisitor mv = super.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "SDL_PollEvent", desc, null, null);
                        mv.visitCode();
                        org.objectweb.asm.Label loop = new org.objectweb.asm.Label(), none = new org.objectweb.asm.Label();
                        mv.visitLabel(loop);
                        mv.visitVarInsn(Opcodes.ALOAD, 0);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, SDL_EVENTS, "SDL_PollEvent$enderlink", desc, false);
                        mv.visitJumpInsn(Opcodes.IFEQ, none);
                        mv.visitVarInsn(Opcodes.ALOAD, 0);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "sdlEvent", "(Ljava/lang/Object;)Z", false);
                        mv.visitJumpInsn(Opcodes.IFNE, loop);  // consumed by the overlay: fetch the next one
                        mv.visitInsn(Opcodes.ICONST_1);
                        mv.visitInsn(Opcodes.IRETURN);
                        mv.visitLabel(none);
                        mv.visitInsn(Opcodes.ICONST_0);
                        mv.visitInsn(Opcodes.IRETURN);
                        mv.visitMaxs(0, 0);
                        mv.visitEnd();
                    }
                    super.visitEnd();
                }
            }, 0);
            if (!found[0]) return null;
            System.out.println("[EnderLink] patched org.lwjgl.sdl.SDLEvents (overlay input)");
            return cw.toByteArray();
        } catch (Throwable t) {
            System.err.println("[EnderLink] failed to patch SDLEvents: " + t);
            return null;
        }
    }

    /** Minecraft 26.x: hand the frame's GuiGraphicsExtractor to the overlay after the toasts (topmost GUI layer). */
    private static byte[] patchToastManager(byte[] bytes) {
        try {
            ClassReader cr = new ClassReader(bytes);
            ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
            final boolean[] found = {false};
            cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
                @Override
                public MethodVisitor visitMethod(int access, String mName, String d, String sig, String[] ex) {
                    MethodVisitor mv = super.visitMethod(access, mName, d, sig, ex);
                    if (!"extractRenderState".equals(mName) || !d.endsWith(")V")
                            || !d.startsWith("(Lnet/minecraft/client/gui/GuiGraphics")
                            || org.objectweb.asm.Type.getArgumentTypes(d).length != 1) return mv;
                    found[0] = true;
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitInsn(int op) {
                            if (op == Opcodes.RETURN) {
                                super.visitVarInsn(Opcodes.ALOAD, 1);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "guiExtract", "(Ljava/lang/Object;)V", false);
                            }
                            super.visitInsn(op);
                        }
                    };
                }
            }, 0);
            if (!found[0]) return null;
            System.out.println("[EnderLink] patched ToastManager (overlay rendering via the game's GUI)");
            return cw.toByteArray();
        } catch (Throwable t) {
            System.err.println("[EnderLink] failed to patch ToastManager: " + t);
            return null;
        }
    }
    /** GLFW callback setters we wrap, by the callback kind used in the interface name GLFW<kind>CallbackI. */
    static final String[] CALLBACKS = {"Key", "Char", "CharMods", "MouseButton", "CursorPos", "Scroll"};

    /**
     * LWJGL 3 (Minecraft 1.13+): overlay rendering right before the frame is presented, and input
     * callbacks wrapped so the overlay can take keyboard/mouse while it is open. LWJGL is never obfuscated.
     */
    private static byte[] patchGlfw(byte[] bytes) {
        try {
            ClassReader cr = new ClassReader(bytes);
            ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
            final int[] patched = {0};
            cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
                @Override
                public MethodVisitor visitMethod(int access, String mName, String desc, String sig, String[] ex) {
                    MethodVisitor mv = super.visitMethod(access, mName, desc, sig, ex);
                    if ((access & Opcodes.ACC_STATIC) == 0) return mv;
                    if ("glfwSwapBuffers".equals(mName) && "(J)V".equals(desc)) {
                        patched[0]++;
                        return new MethodVisitor(Opcodes.ASM9, mv) {
                            @Override
                            public void visitCode() {
                                super.visitCode();
                                super.visitLdcInsn(org.objectweb.asm.Type.getObjectType(GLFW));
                                super.visitVarInsn(Opcodes.LLOAD, 0);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "beforeSwap", "(Ljava/lang/Class;J)V", false);
                            }
                        };
                    }
                    for (final String kind : CALLBACKS) {
                        final String iface = "org/lwjgl/glfw/GLFW" + kind + "CallbackI";
                        if (("glfwSet" + kind + "Callback").equals(mName) && desc.startsWith("(JL" + iface + ";)")) {
                            patched[0]++;
                            return new MethodVisitor(Opcodes.ASM9, mv) {
                                @Override
                                public void visitCode() {
                                    super.visitCode();
                                    super.visitVarInsn(Opcodes.ALOAD, 2);  // slots 0-1: long window
                                    super.visitLdcInsn(kind);
                                    super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "wrapCallback",
                                            "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;", false);
                                    super.visitTypeInsn(Opcodes.CHECKCAST, iface);
                                    super.visitVarInsn(Opcodes.ASTORE, 2);
                                }
                            };
                        }
                    }
                    return mv;
                }
            }, 0);
            if (patched[0] == 0) return null;
            System.out.println("[EnderLink] patched org.lwjgl.glfw.GLFW (" + patched[0] + " methods, overlay)");
            return cw.toByteArray();
        } catch (Throwable t) {
            System.err.println("[EnderLink] failed to patch GLFW: " + t);
            return null;
        }
    }

    static final String LWJGL2_DISPLAY = "org/lwjgl/opengl/Display";
    static final String LWJGL2_KEYBOARD = "org/lwjgl/input/Keyboard";
    static final String LWJGL2_MOUSE = "org/lwjgl/input/Mouse";

    /** LWJGL 2 (Minecraft 1.7 - 1.12): overlay rendering at entry of Display.update(boolean), before the swap. */
    private static byte[] patchLwjgl2Display(byte[] bytes) {
        try {
            ClassReader cr = new ClassReader(bytes);
            ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
            final boolean[] found = {false};
            cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
                @Override
                public MethodVisitor visitMethod(int access, String mName, String d, String sig, String[] ex) {
                    MethodVisitor mv = super.visitMethod(access, mName, d, sig, ex);
                    if (!"update".equals(mName) || !"(Z)V".equals(d) || (access & Opcodes.ACC_STATIC) == 0) return mv;
                    found[0] = true;
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            super.visitLdcInsn(org.objectweb.asm.Type.getObjectType(LWJGL2_DISPLAY));
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "legacyFrame", "(Ljava/lang/Class;)V", false);
                        }
                    };
                }
            }, 0);
            if (!found[0]) return null;
            System.out.println("[EnderLink] patched org.lwjgl.opengl.Display (overlay, LWJGL 2)");
            return cw.toByteArray();
        } catch (Throwable t) {
            System.err.println("[EnderLink] failed to patch Display: " + t);
            return null;
        }
    }

    /**
     * LWJGL 2 input: next() becomes {@code while (next$enderlink()) { if (!Hooks.legacyInput(cls, kind)) return true; }
     * return false;} so the overlay sees every event first; on Mouse, getDX/getDY/getDWheel return 0 while the
     * overlay owns the mouse (the game reads them directly to turn the camera).
     */
    private static byte[] patchLwjgl2Input(byte[] bytes, final String cls, final String kind) {
        try {
            ClassReader cr = new ClassReader(bytes);
            ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES) {
                @Override
                protected String getCommonSuperClass(String a, String b) {
                    return "java/lang/Object";
                }
            };
            final boolean mouse = cls.equals(LWJGL2_MOUSE);
            final boolean[] found = {false};
            cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
                @Override
                public MethodVisitor visitMethod(int access, String mName, String d, String sig, String[] ex) {
                    boolean isStatic = (access & Opcodes.ACC_STATIC) != 0;
                    if (isStatic && "next".equals(mName) && "()Z".equals(d)) {
                        found[0] = true;
                        return super.visitMethod(access, "next$enderlink", d, sig, ex);
                    }
                    MethodVisitor mv = super.visitMethod(access, mName, d, sig, ex);
                    final boolean delta = "getDX".equals(mName) || "getDY".equals(mName) || "getDWheel".equals(mName);
                    final boolean pos = "getX".equals(mName) || "getY".equals(mName);
                    if (mouse && isStatic && "()I".equals(d) && (delta || pos)) {
                        return new MethodVisitor(Opcodes.ASM9, mv) {
                            @Override
                            public void visitInsn(int op) {
                                if (op == Opcodes.IRETURN) {
                                    super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, delta ? "legacyDelta" : "legacyPos", "(I)I", false);
                                }
                                super.visitInsn(op);
                            }
                        };
                    }
                    return mv;
                }

                @Override
                public void visitEnd() {
                    if (found[0]) {
                        MethodVisitor mv = super.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "next", "()Z", null, null);
                        mv.visitCode();
                        org.objectweb.asm.Label loop = new org.objectweb.asm.Label(), none = new org.objectweb.asm.Label();
                        mv.visitLabel(loop);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, cls, "next$enderlink", "()Z", false);
                        mv.visitJumpInsn(Opcodes.IFEQ, none);
                        mv.visitLdcInsn(org.objectweb.asm.Type.getObjectType(cls));
                        mv.visitLdcInsn(kind);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "legacyInput", "(Ljava/lang/Class;Ljava/lang/String;)Z", false);
                        mv.visitJumpInsn(Opcodes.IFNE, loop);  // consumed by the overlay: fetch the next one
                        mv.visitInsn(Opcodes.ICONST_1);
                        mv.visitInsn(Opcodes.IRETURN);
                        mv.visitLabel(none);
                        mv.visitInsn(Opcodes.ICONST_0);
                        mv.visitInsn(Opcodes.IRETURN);
                        mv.visitMaxs(0, 0);
                        mv.visitEnd();
                    }
                    super.visitEnd();
                }
            }, 0);
            if (!found[0]) return null;
            System.out.println("[EnderLink] patched " + cls.replace('/', '.') + " (overlay input, LWJGL 2)");
            return cw.toByteArray();
        } catch (Throwable t) {
            System.err.println("[EnderLink] failed to patch " + cls + ": " + t);
            return null;
        }
    }

    @Override
    public byte[] transform(ClassLoader loader, String name, Class<?> redefined,
                            ProtectionDomain pd, byte[] bytes) {
        if (name == null) return null;
        if (name.equals(GLFW)) return patchGlfw(bytes);
        if (name.equals(LWJGL2_DISPLAY)) return patchLwjgl2Display(bytes);
        if (name.equals(LWJGL2_KEYBOARD)) return patchLwjgl2Input(bytes, LWJGL2_KEYBOARD, "L2Key");
        if (name.equals(LWJGL2_MOUSE)) return patchLwjgl2Input(bytes, LWJGL2_MOUSE, "L2Mouse");
        if (name.equals(SDL_EVENTS)) return patchSdlEvents(bytes);
        if (name.equals(TOAST_MANAGER)) return patchToastManager(bytes);
        if (name.equals(DATAGRAM_SOCKET)) return patchDatagramSocket(bytes);
        if (name.equals(VOICECHAT_SOCKET)) return patchVoicechatSocket(bytes, name);
        // Some mod loaders relocate Netty; match by suffix.
        final boolean abstractChannel = name.endsWith(ABSTRACT_CHANNEL);
        final String serverCls = name.endsWith(NIO_SERVER) ? NIO_SERVER : name.endsWith(KQUEUE_SERVER) ? KQUEUE_SERVER
                : name.endsWith(EPOLL_SERVER) ? EPOLL_SERVER : null;
        final boolean nioServer = serverCls != null;
        final boolean bootstrap = name.endsWith(BOOTSTRAP);
        if (!abstractChannel && !nioServer && !bootstrap) return null;
        final String prefix = name.substring(0, name.length()
                - (abstractChannel ? ABSTRACT_CHANNEL : nioServer ? serverCls : BOOTSTRAP).length());
        try {
            ClassReader cr = new ClassReader(bytes);
            ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
            final boolean[] patched = {false};
            cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
                @Override
                public MethodVisitor visitMethod(int access, String mName, String desc, String sig, String[] ex) {
                    MethodVisitor mv = super.visitMethod(access, mName, desc, sig, ex);
                    if (abstractChannel && "remoteAddress".equals(mName) && "()Ljava/net/SocketAddress;".equals(desc)) {
                        patched[0] = true;
                        return new MethodVisitor(Opcodes.ASM9, mv) {
                            @Override
                            public void visitInsn(int op) {
                                if (op == Opcodes.ARETURN) {
                                    super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "remoteAddress",
                                            "(Ljava/net/SocketAddress;)Ljava/net/SocketAddress;", false);
                                }
                                super.visitInsn(op);
                            }
                        };
                    }
                    if (nioServer && "doBind".equals(mName) && "(Ljava/net/SocketAddress;)V".equals(desc)) {
                        patched[0] = true;
                        return new MethodVisitor(Opcodes.ASM9, mv) {
                            @Override
                            public void visitInsn(int op) {
                                if (op == Opcodes.RETURN) {
                                    super.visitVarInsn(Opcodes.ALOAD, 0);
                                    super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, prefix + ABSTRACT_CHANNEL,
                                            "localAddress", "()Ljava/net/SocketAddress;", false);
                                    super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "serverBound",
                                            "(Ljava/net/SocketAddress;)V", false);
                                }
                                super.visitInsn(op);
                            }
                        };
                    }
                    if (bootstrap && "connect".equals(mName)
                            && desc.equals("(Ljava/net/SocketAddress;)L" + prefix + "io/netty/channel/ChannelFuture;")) {
                        patched[0] = true;
                        return new MethodVisitor(Opcodes.ASM9, mv) {
                            @Override
                            public void visitInsn(int op) {
                                if (op == Opcodes.ARETURN) {
                                    super.visitInsn(Opcodes.DUP);
                                    super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "clientConnect",
                                            "(Ljava/lang/Object;)V", false);
                                }
                                super.visitInsn(op);
                            }
                        };
                    }
                    return mv;
                }
            }, 0);
            if (!patched[0]) return null;
            System.out.println("[EnderLink] patched " + name.replace('/', '.'));
            return cw.toByteArray();
        } catch (Throwable t) {
            System.err.println("[EnderLink] failed to patch " + name + ": " + t);
            return null;
        }
    }
}
