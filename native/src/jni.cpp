// mc_eos_bridge: JNI exports (enderlink.agent.Bridge).

#include "bridge.h"

// ---------------------------------------------------------------------------------------------
// JNI
// ---------------------------------------------------------------------------------------------

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    g_vm = vm;
    JNIEnv *env;
    if (vm->GetEnv((void **)&env, JNI_VERSION_1_8) != JNI_OK) return JNI_ERR;
    jclass c = env->FindClass("enderlink/agent/Bridge");
    if (!c) return JNI_ERR;
    g_bridgeCls = (jclass)env->NewGlobalRef(c);
    g_midLog = env->GetStaticMethodID(c, "log", "(Ljava/lang/String;)V");
    g_midPeerMapped = env->GetStaticMethodID(c, "peerMapped", "(ILjava/lang/String;Ljava/lang/String;)V");
    g_midPeerUnmapped = env->GetStaticMethodID(c, "peerUnmapped", "(I)V");
    g_midJoin = env->GetStaticMethodID(c, "joinRequested", "(ILjava/lang/String;)V");
    g_midState = env->GetStaticMethodID(c, "state", "(Ljava/lang/String;)V");
    g_midEvent = env->GetStaticMethodID(c, "event", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V");
    if (!g_midLog || !g_midPeerMapped || !g_midPeerUnmapped || !g_midJoin || !g_midState || !g_midEvent)
        return JNI_ERR;
    return JNI_VERSION_1_8;
}

JNIEXPORT jboolean JNICALL Java_enderlink_agent_Bridge_nativeStart(JNIEnv *env, jclass, jstring jcfg) {
    const char *c = env->GetStringUTFChars(jcfg, nullptr);
    std::string all(c);
    env->ReleaseStringUTFChars(jcfg, c);
    size_t pos = 0;
    while (pos < all.size()) {
        size_t nl = all.find('\n', pos);
        if (nl == std::string::npos) nl = all.size();
        std::string line = all.substr(pos, nl - pos);
        if (!line.empty() && line.back() == '\r') line.pop_back();
        size_t eq = line.find('=');
        if (eq != std::string::npos && line[0] != '#') g_cfg[line.substr(0, eq)] = line.substr(eq + 1);
        pos = nl + 1;
    }
    return StartImpl() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_enderlink_agent_Bridge_nativeServerBound(JNIEnv *, jclass, jint port) {
    std::lock_guard<std::mutex> lk(g_mx);
    g_boundPorts.insert((int)port);
}

JNIEXPORT void JNICALL Java_enderlink_agent_Bridge_nativeLanAnnounce(JNIEnv *env, jclass, jstring jpkt) {
    if (!jpkt) return;
    const char *p = env->GetStringUTFChars(jpkt, nullptr);
    if (!p) return;
    std::string s(p);
    env->ReleaseStringUTFChars(jpkt, p);
    HandleLanAnnounce(s);
}

// Commands from the in-game overlay: "join <code>"
JNIEXPORT void JNICALL Java_enderlink_agent_Bridge_nativeCommand(JNIEnv *env, jclass, jstring jcmd) {
    const char *c = env->GetStringUTFChars(jcmd, nullptr);
    std::string cmd(c);
    env->ReleaseStringUTFChars(jcmd, c);
    if (cmd.compare(0, 4, "ime ") != 0) {
        std::lock_guard<std::mutex> lk(g_mx);
        g_commands.push_back(cmd);
        return;
    }
#ifdef _WIN32
    // "ime <hwnd> <0|1>": detach / re-attach the system IME while the room-code field has focus
    // (room codes are A-Z / 0-9; a Chinese IME would swallow the letters). Called on the window's thread.
    if (cmd.compare(0, 4, "ime ") == 0) {
        static std::map<HWND, HIMC> saved;
        unsigned long long h = 0;
        int on = 1;
        if (sscanf(cmd.c_str() + 4, "%llu %d", &h, &on) == 2 && h) {
            HWND hwnd = (HWND)(uintptr_t)h;
            if (!on && !saved.count(hwnd)) saved[hwnd] = ImmAssociateContext(hwnd, nullptr);
            if (on && saved.count(hwnd)) {
                ImmAssociateContext(hwnd, saved[hwnd]);
                saved.erase(hwnd);
            }
        }
    }
#endif
}

JNIEXPORT void JNICALL Java_enderlink_agent_Bridge_nativeStop(JNIEnv *, jclass) {
    g_jvmAlive = false;
    if (!g_running.exchange(false)) return;
    // Bounded wait: an EOS call can block for good (e.g. macOS waiting on a keychain prompt in
    // EOS_Connect_CreateDeviceId), and an unbounded join would keep the game from ever exiting.
    for (int i = 0; i < 300 && !g_pumpExited; i++) SleepUs(10000);
    if (!g_pumpExited) {
        Log("shutdown: EOS thread did not stop within 3s, leaving it to process exit");
        if (g_pumpThread.joinable()) g_pumpThread.detach();
        if (g_lanThread.joinable()) g_lanThread.detach();  // never close a socket a live thread may still use
        return;
    }
    if (g_pumpThread.joinable()) g_pumpThread.join();
    if (g_lanThread.joinable()) g_lanThread.join();  // recv timeout is 1s
    if (g_lanListenSock != INVALID_SOCKET) closesocket(g_lanListenSock);
    if (g_announceSock6 != INVALID_SOCKET) closesocket(g_announceSock6);
}

}  // extern "C"
