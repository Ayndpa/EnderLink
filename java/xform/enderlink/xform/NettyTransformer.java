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
public final class NettyTransformer implements ClassFileTransformer, java.util.function.Predicate<String> {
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
    /** authlib: never obfuscated or relocated. */
    static final String GAME_PROFILE = "com/mojang/authlib/GameProfile";
    static final String PROPERTY_MAP = "com/mojang/authlib/properties/PropertyMap";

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

    /**
     * Retransform-safe form of the "poll until the overlay does not consume the event" rewrite: a class that is
     * already loaded (EnderLink installed from the mods folder) cannot gain methods, so instead of renaming the
     * original method, every {@code IRETURN} of it becomes
     * {@code if (result && hook(..)) goto start; return result;}. {@code pushHookArgs} pushes the hook's
     * arguments onto {@code out[0]}; the hook returns true when the overlay took the event.
     */
    static MethodVisitor loopWhileConsumed(MethodVisitor mv, final Runnable pushHookArgs, final String hook,
                                           final String hookDesc, final MethodVisitor[] out) {
        out[0] = mv;
        return new MethodVisitor(Opcodes.ASM9, mv) {
            private final org.objectweb.asm.Label start = new org.objectweb.asm.Label();

            @Override
            public void visitCode() {
                super.visitCode();
                super.visitLabel(start);
            }

            @Override
            public void visitInsn(int op) {
                if (op == Opcodes.IRETURN) {
                    org.objectweb.asm.Label ret = new org.objectweb.asm.Label();
                    super.visitInsn(Opcodes.DUP);
                    super.visitJumpInsn(Opcodes.IFEQ, ret);  // no event: return false
                    pushHookArgs.run();
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, hook, hookDesc, false);
                    super.visitJumpInsn(Opcodes.IFEQ, ret);  // not consumed: hand it to the game
                    super.visitInsn(Opcodes.POP);
                    super.visitJumpInsn(Opcodes.GOTO, start);  // consumed by the overlay: poll the next one
                    super.visitLabel(ret);
                }
                super.visitInsn(op);
            }
        };
    }

    /**
     * com.mojang.authlib.GameProfile (not obfuscated, same name in every version): lets the host's profile fix
     * (Hooks.profileFixer) swap an offline id for the player's own and add their skin. authlib 7+ (a record):
     * GameProfile(UUID, String, PropertyMap) starts with {@code id = Hooks.profileId(id, name);
     * properties = Hooks.profileProps(properties, id, name);}. Older authlib (mutable properties):
     * GameProfile(UUID, String) starts with the id line and calls {@code Hooks.profileBuilt(this)} before it returns.
     */
    private static byte[] patchGameProfile(byte[] bytes) {
        final String ctor2 = "(Ljava/util/UUID;Ljava/lang/String;)V";
        final String ctor3 = "(Ljava/util/UUID;Ljava/lang/String;L" + PROPERTY_MAP + ";)V";
        try {
            ClassReader cr = new ClassReader(bytes);
            final boolean[] record = {false};
            cr.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String mName, String d, String sig, String[] ex) {
                    if ("<init>".equals(mName) && ctor3.equals(d)) record[0] = true;
                    return null;
                }
            }, ClassReader.SKIP_CODE);
            ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
            final boolean[] found = {false};
            cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
                @Override
                public MethodVisitor visitMethod(int access, String mName, String d, String sig, String[] ex) {
                    MethodVisitor mv = super.visitMethod(access, mName, d, sig, ex);
                    if (!"<init>".equals(mName) || !(record[0] ? ctor3 : ctor2).equals(d)) return mv;
                    found[0] = true;
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            // arguments may be read and replaced before super(): only `this` is uninitialized
                            super.visitVarInsn(Opcodes.ALOAD, 1);
                            super.visitVarInsn(Opcodes.ALOAD, 2);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "profileId",
                                    "(Ljava/util/UUID;Ljava/lang/String;)Ljava/util/UUID;", false);
                            super.visitVarInsn(Opcodes.ASTORE, 1);
                            if (!record[0]) return;
                            super.visitVarInsn(Opcodes.ALOAD, 3);
                            super.visitVarInsn(Opcodes.ALOAD, 1);
                            super.visitVarInsn(Opcodes.ALOAD, 2);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "profileProps",
                                    "(Ljava/lang/Object;Ljava/util/UUID;Ljava/lang/String;)Ljava/lang/Object;", false);
                            super.visitTypeInsn(Opcodes.CHECKCAST, PROPERTY_MAP);
                            super.visitVarInsn(Opcodes.ASTORE, 3);
                        }

                        @Override
                        public void visitInsn(int op) {
                            if (op == Opcodes.RETURN && !record[0]) {
                                super.visitVarInsn(Opcodes.ALOAD, 0);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOKS, "profileBuilt", "(Ljava/lang/Object;)V", false);
                            }
                            super.visitInsn(op);
                        }
                    };
                }
            }, 0);
            if (!found[0]) return null;
            System.out.println("[EnderLink] patched com.mojang.authlib.GameProfile (" + (record[0] ? "record" : "class") + ")");
            return cw.toByteArray();
        } catch (Throwable t) {
            System.err.println("[EnderLink] failed to patch com.mojang.authlib.GameProfile: " + t);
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
    private static byte[] patchSdlEvents(byte[] bytes, final boolean retransform) {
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
                        if (retransform) {
                            final MethodVisitor[] out = new MethodVisitor[1];
                            return loopWhileConsumed(super.visitMethod(access, mName, d, sig, ex), new Runnable() {
                                @Override
                                public void run() {
                                    out[0].visitVarInsn(Opcodes.ALOAD, 0);
                                }
                            }, "sdlEvent", "(Ljava/lang/Object;)Z", out);
                        }
                        return super.visitMethod(access, "SDL_PollEvent$enderlink", d, sig, ex);
                    }
                    return super.visitMethod(access, mName, d, sig, ex);
                }

                @Override
                public void visitEnd() {
                    if (found[0] && !retransform) {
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
    private static byte[] patchLwjgl2Input(byte[] bytes, final String cls, final String kind, final boolean retransform) {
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
                        if (retransform) {
                            final MethodVisitor[] out = new MethodVisitor[1];
                            return loopWhileConsumed(super.visitMethod(access, mName, d, sig, ex), new Runnable() {
                                @Override
                                public void run() {
                                    out[0].visitLdcInsn(org.objectweb.asm.Type.getObjectType(cls));
                                    out[0].visitLdcInsn(kind);
                                }
                            }, "legacyInput", "(Ljava/lang/Class;Ljava/lang/String;)Z", out);
                        }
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
                    if (found[0] && !retransform) {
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

    /**
     * True for the classes this transformer patches (binary name, e.g. "org.lwjgl.glfw.GLFW"). The agent
     * retransforms the ones that were already loaded when it started.
     */
    @Override
    public boolean test(String className) {
        String n = className.replace('.', '/');
        return n.equals(GLFW) || n.equals(LWJGL2_DISPLAY) || n.equals(LWJGL2_KEYBOARD) || n.equals(LWJGL2_MOUSE)
                || n.equals(SDL_EVENTS) || n.equals(TOAST_MANAGER) || n.equals(DATAGRAM_SOCKET) || n.equals(GAME_PROFILE)
                || n.equals(VOICECHAT_SOCKET) || n.endsWith(ABSTRACT_CHANNEL) || n.endsWith(NIO_SERVER)
                || n.endsWith(KQUEUE_SERVER) || n.endsWith(EPOLL_SERVER) || n.endsWith(BOOTSTRAP);
    }

    @Override
    public byte[] transform(ClassLoader loader, String name, Class<?> redefined,
                            ProtectionDomain pd, byte[] bytes) {
        if (name == null) return null;
        // redefined != null: retransforming a class that was loaded before the agent started (mods-folder
        // install, see enderlink.mod.SelfAttach); the patch may then only change method bodies
        final boolean retransform = redefined != null;
        if (name.equals(GLFW)) return patchGlfw(bytes);
        if (name.equals(LWJGL2_DISPLAY)) return patchLwjgl2Display(bytes);
        if (name.equals(LWJGL2_KEYBOARD)) return patchLwjgl2Input(bytes, LWJGL2_KEYBOARD, "L2Key", retransform);
        if (name.equals(LWJGL2_MOUSE)) return patchLwjgl2Input(bytes, LWJGL2_MOUSE, "L2Mouse", retransform);
        if (name.equals(SDL_EVENTS)) return patchSdlEvents(bytes, retransform);
        if (name.equals(TOAST_MANAGER)) return patchToastManager(bytes);
        if (name.equals(DATAGRAM_SOCKET)) return patchDatagramSocket(bytes);
        if (name.equals(GAME_PROFILE)) return patchGameProfile(bytes);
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
