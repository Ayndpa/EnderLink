// enderlink_attach: starts enderlink.jar as a Java agent inside the running JVM.
//
// Used when EnderLink is installed by dropping the jar into the mods folder (Fabric / Forge / NeoForge) instead
// of adding -javaagent. The mod entry point (enderlink.mod.SelfAttach) loads this library and passes the path of
// the JDK's own instrument library; we call its Agent_OnAttach in-process, which is exactly what the JDK runs
// when an agent is attached through the attach API (jcmd JVMTI.agent_load / VirtualMachine.loadAgent), minus the
// external process and the jdk.attach module, which Minecraft's bundled runtimes do not ship. Agent_OnAttach then
// appends the jar to the system class path and calls enderlink.agent.Agent#agentmain with an Instrumentation.
//
// Deliberately independent of mc_eos_bridge: that library binds to enderlink.agent.Bridge in the system class
// loader once the agent runs; loading it here, from the mod's class loader, would make that second load fail.

#include <jni.h>

#include <string>

#ifdef _WIN32
#include <windows.h>
#else
#include <dlfcn.h>
#endif

typedef jint(JNICALL *AgentOnAttachFn)(JavaVM *vm, char *options, void *reserved);

// Returns Agent_OnAttach's result (0 = agent started), or a negative code:
//   -100 bad arguments, -101 instrument library not loadable, -102 Agent_OnAttach not exported, -103 no JavaVM
extern "C" JNIEXPORT jint JNICALL Java_enderlink_mod_SelfAttach_attach0(JNIEnv *env, jclass, jstring jlib,
                                                                         jbyteArray joptions) {
    if (!jlib || !joptions) return -100;
    void *fn = nullptr;
#ifdef _WIN32
    const jchar *wlib = env->GetStringChars(jlib, nullptr);
    if (!wlib) return -100;
    std::wstring lib((const wchar_t *)wlib, (size_t)env->GetStringLength(jlib));
    env->ReleaseStringChars(jlib, wlib);
    // altered search path: instrument.dll's own dependencies (jli.dll on Java 9+) come from its directory
    HMODULE h = LoadLibraryExW(lib.c_str(), nullptr, LOAD_WITH_ALTERED_SEARCH_PATH);
    if (!h) return -101;
    fn = (void *)GetProcAddress(h, "Agent_OnAttach");
    if (!fn) fn = (void *)GetProcAddress(h, "Agent_OnAttach_instrument");  // statically linked JDKs
#else
    const char *ulib = env->GetStringUTFChars(jlib, nullptr);
    if (!ulib) return -100;
    void *h = dlopen(ulib, RTLD_NOW | RTLD_LOCAL);
    env->ReleaseStringUTFChars(jlib, ulib);
    if (!h) return -101;
    fn = dlsym(h, "Agent_OnAttach");
    if (!fn) fn = dlsym(h, "Agent_OnAttach_instrument");
#endif
    if (!fn) return -102;

    JavaVM *vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK || !vm) return -103;

    // "<jar path>[=<agent args>]", UTF-8 (the attach mechanism passes the same encoding)
    jsize n = env->GetArrayLength(joptions);
    std::string options((size_t)n, '\0');
    env->GetByteArrayRegion(joptions, 0, n, (jbyte *)&options[0]);
    return ((AgentOnAttachFn)fn)(vm, &options[0], nullptr);
}
