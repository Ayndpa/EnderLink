// mc_eos_bridge: config, logging, JNI callbacks, shared state, small helpers.

#include "bridge.h"

#ifdef _WIN32
void MakeDir(const std::string &p) { _mkdir(p.c_str()); }
#else
void MakeDir(const std::string &p) { mkdir(p.c_str(), 0755); }
#endif

// ---------------------------------------------------------------------------------------------
// config / logging / JNI plumbing
// ---------------------------------------------------------------------------------------------

std::map<std::string, std::string> g_cfg;
std::string Cfg(const char *key, const char *def) {
    auto it = g_cfg.find(key);
    return it == g_cfg.end() || it->second.empty() ? def : it->second;
}
long long CfgInt(const char *key, long long def) {
    auto s = Cfg(key);
    return s.empty() ? def : ParseI64(s.c_str());
}

JavaVM *g_vm;
jclass g_bridgeCls;
jmethodID g_midLog, g_midPeerMapped, g_midPeerUnmapped, g_midJoin, g_midState, g_midEvent;
std::atomic<bool> g_jvmAlive{true};

struct JniThread {
    JNIEnv *env = nullptr;
    bool attachedHere = false;
    ~JniThread() {
        if (attachedHere && g_vm && g_jvmAlive) g_vm->DetachCurrentThread();
    }
};
static thread_local JniThread t_jni;

JNIEnv *Env() {
    if (!g_vm || !g_jvmAlive) return nullptr;
    if (t_jni.env) return t_jni.env;
    JNIEnv *env = nullptr;
    if (g_vm->GetEnv((void **)&env, JNI_VERSION_1_8) == JNI_OK) {
        t_jni.env = env;
        return env;
    }
    JavaVMAttachArgs a{JNI_VERSION_1_8, (char *)"enderlink-native", nullptr};
    if (g_vm->AttachCurrentThreadAsDaemon((void **)&env, &a) != JNI_OK) return nullptr;
    t_jni.env = env;
    t_jni.attachedHere = true;
    return env;
}

jstring JStr(JNIEnv *env, const std::string &s) {
    std::u16string w = Utf8To16(s);
    return env->NewString((const jchar *)w.data(), (jsize)w.size());
}

std::mutex g_logMx;
FILE *g_logFile;

void LogImpl(bool toJava, const char *fmt, va_list ap) {
    char buf[2048];
    vsnprintf(buf, sizeof buf, fmt, ap);
    {
        std::lock_guard<std::mutex> lk(g_logMx);
        if (g_logFile) {
            fprintf(g_logFile, "%s %s\n", Timestamp().c_str(), buf);
            fflush(g_logFile);
        }
    }
    if (toJava) {
        if (JNIEnv *env = Env()) {
            jstring js = JStr(env, buf);
            env->CallStaticVoidMethod(g_bridgeCls, g_midLog, js);
            if (env->ExceptionCheck()) env->ExceptionClear();
            env->DeleteLocalRef(js);
        }
    }
}
void Log(const char *fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    LogImpl(true, fmt, ap);
    va_end(ap);
}
void LogFile(const char *fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    LogImpl(false, fmt, ap);
    va_end(ap);
}

double Now() {
    using namespace std::chrono;
    return duration<double>(steady_clock::now().time_since_epoch()).count();
}

void CallPeerMapped(int port, const std::string &ip, const std::string &desc) {
    if (JNIEnv *env = Env()) {
        jstring a = JStr(env, ip), d = JStr(env, desc);
        env->CallStaticVoidMethod(g_bridgeCls, g_midPeerMapped, (jint)port, a, d);
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(a);
        env->DeleteLocalRef(d);
    }
}
void CallPeerUnmapped(int port) {
    if (JNIEnv *env = Env()) {
        env->CallStaticVoidMethod(g_bridgeCls, g_midPeerUnmapped, (jint)port);
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
}
void CallJoinRequested(int port, const std::string &title) {
    if (!CfgInt("auto_join", 1)) return;
    if (JNIEnv *env = Env()) {
        jstring t = JStr(env, title);
        env->CallStaticVoidMethod(g_bridgeCls, g_midJoin, (jint)port, t);
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(t);
    }
}

std::string Msg(const char *key, std::initializer_list<std::string> args) {
    std::string s = std::string("@") + key;
    for (const std::string &a : args) s += '' + a;
    return s;
}

// In-game overlay: a toast (kind = room|join|leave|found|error|info); title/body come from Msg()
void CallEvent(const char *kind, const std::string &title, const std::string &body) {
    if (JNIEnv *env = Env()) {
        jstring k = JStr(env, kind), t = JStr(env, title), b = JStr(env, body);
        env->CallStaticVoidMethod(g_bridgeCls, g_midEvent, k, t, b);
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(k);
        env->DeleteLocalRef(t);
        env->DeleteLocalRef(b);
    }
}

// ---------------------------------------------------------------------------------------------
// state
// ---------------------------------------------------------------------------------------------






std::atomic<bool> g_running{false};
std::atomic<bool> g_pumpExited{true};
std::mutex g_mx;  // guards g_tunnels, g_worlds, g_boundPorts, host LAN fields
std::map<TunnelKey, std::shared_ptr<Tunnel>> g_tunnels;
std::map<std::string, std::shared_ptr<RemoteWorld>> g_worlds;  // by code
std::set<int> g_boundPorts;
int g_hostLanPort = 0;
std::string g_hostMotd;
double g_hostLastSeen = 0;

// pump-thread-only EOS state
EOS_HPlatform g_plat;
EOS_HConnect g_connect;
EOS_HP2P g_p2p;
EOS_HLobby g_lobby;
EOS_ProductUserId g_self;
std::string g_selfStr;
EOS_P2P_SocketId g_sock;
bool g_loggedIn, g_loginBusy;
double g_nextLogin;
double g_loginStart;  // when the first login attempt began (overlay shows the wait)
int g_loginFails;
// a slow or flaky network should not leave people waiting 30 s per attempt: 5, 10, 20, 30, 30... seconds
double NextLoginRetry() {
    g_loginFails++;
    return g_loginFails >= 3 ? 30.0 : 5.0 * (1 << (g_loginFails - 1));
}
std::string g_name;
std::string g_roomCode;
std::string g_lobbyId;
bool g_lobbyBusy, g_hosting;
std::string g_lobbyMotd;
std::string g_baseDir;
std::string g_natType = "?";
std::string g_loginError;
std::map<std::string, std::string> g_routes;  // peer -> route (pump thread)
std::string g_lastState;
// room management (pump thread)
std::string g_roomPassword;                 // normalized A-Z0-9, empty = none
bool g_locked;                              // no new players
std::map<std::string, std::string> g_banned;  // puid -> name
std::map<std::string, std::string> g_peerNames;  // puid -> last known name
std::map<std::string, std::string> g_peerUuids;  // puid -> Minecraft UUID the client reported (for heads)
std::string g_uuid;                              // our own Minecraft UUID (--uuid), may be empty
std::set<std::string> g_announced;               // peers that got a "joined" toast (guarded by g_mx)

std::string SafeUuid(const std::string &u) {
    if (u.size() < 32 || u.size() > 36) return "";
    for (char c : u)
        if (!isxdigit((unsigned char)c) && c != '-') return "";
    return u;
}
std::string PeerUuid(const std::string &peer) {
    auto it = g_peerUuids.find(peer);
    return it == g_peerUuids.end() ? "" : it->second;
}
std::map<std::string, double> g_rejectToast;  // reason -> last toast time (client side)
std::string g_lastJoin;                     // last room code the player asked to join
// overlay commands are queued here (they arrive on the game's thread; EOS lives on the pump thread)
std::deque<std::string> g_commands;  // guarded by g_mx

SOCKET g_announceSock = INVALID_SOCKET;
SOCKET g_announceSock6 = INVALID_SOCKET;
SOCKET g_lanListenSock = INVALID_SOCKET;
std::thread g_pumpThread, g_lanThread;

// ---------------------------------------------------------------------------------------------
// helpers
// ---------------------------------------------------------------------------------------------

std::string PuidStr(EOS_ProductUserId id) {
    char buf[EOS_PRODUCTUSERID_MAX_LENGTH + 1] = {0};
    int32_t len = sizeof buf;
    if (!id || EOS_ProductUserId_ToString(id, buf, &len) != EOS_Success) return "";
    return buf;
}
std::string NormalizeCode(std::string s) {
    std::string out;
    for (char c : s) {
        if (c >= 'a' && c <= 'z') c = (char)(c - 32);
        if ((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) out.push_back(c);
    }
    return out;
}
std::string PrettyCode(const std::string &c) { return c.size() == 8 ? c.substr(0, 4) + "-" + c.substr(4) : c; }
std::string CodeHash(const std::string &code) { return Sha256Hex("enderlink-room:" + NormalizeCode(code)).substr(0, 32); }

std::string NewRoomCode() {
    static const char *alpha = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";  // no 0/O/1/I/L
    std::random_device rd;
    std::string c;
    for (int i = 0; i < 8; i++) c.push_back(alpha[rd() % 31]);
    return c;
}

// Stable per player: fd45:4f53 ("EOS") + first 96 bits of the ProductUserId.
std::string PeerAddressFor(const std::string &puid) {
    std::string h;
    for (char c : puid)
        if (isxdigit((unsigned char)c)) h.push_back((char)tolower(c));
    while (h.size() < 24) h.push_back('0');
    std::string a = "fd45:4f53";
    for (int i = 0; i < 6; i++) a += ":" + h.substr(i * 4, 4);
    return a;
}

void TuneTcp(SOCKET s) {
    BOOL one = TRUE;
    setsockopt(s, IPPROTO_TCP, TCP_NODELAY, (const char *)&one, sizeof one);
    int buf = 4 * 1024 * 1024;
    setsockopt(s, SOL_SOCKET, SO_SNDBUF, (const char *)&buf, sizeof buf);
    setsockopt(s, SOL_SOCKET, SO_RCVBUF, (const char *)&buf, sizeof buf);
    NoSigPipe(s);
}

bool SendAll(SOCKET s, const char *p, int n) {
    while (n > 0) {
        int w = (int)send(s, p, n, MC_SEND_FLAGS);
        if (w <= 0) return false;
        p += w;
        n -= w;
    }
    return true;
}

bool SendPacket(EOS_ProductUserId to, uint8_t channel, char type, const char *data, uint32_t len,
                EOS_EPacketReliability rel) {
    char buf[EOS_P2P_MAX_PACKET_SIZE];
    buf[0] = type;
    if (len) memcpy(buf + 1, data, len);
    EOS_P2P_SendPacketOptions o{};
    o.ApiVersion = EOS_P2P_SENDPACKET_API_LATEST;
    o.LocalUserId = g_self;
    o.RemoteUserId = to;
    o.SocketId = &g_sock;
    o.Channel = channel;
    o.DataLengthBytes = len + 1;
    o.Data = buf;
    o.bAllowDelayedDelivery = EOS_TRUE;  // queue until the connection is up
    o.Reliability = rel;
    o.bDisableAutoAcceptConnection = EOS_FALSE;
    EOS_EResult r = EOS_P2P_SendPacket(g_p2p, &o);
    if (r != EOS_Success) LogFile("SendPacket failed: %s", EOS_EResult_ToString(r));
    return r == EOS_Success;
}

uint64_t EosOutQueued() {
    EOS_P2P_GetPacketQueueInfoOptions o{EOS_P2P_GETPACKETQUEUEINFO_API_LATEST};
    EOS_P2P_PacketQueueInfo q{};
    if (EOS_P2P_GetPacketQueueInfo(g_p2p, &o, &q) != EOS_Success) return 0;
    return q.OutgoingPacketQueueCurrentSizeBytes;
}
