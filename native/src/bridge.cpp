// mc_steam_bridge (.dll / .dylib) - Steam (ISteamNetworkingSockets) <-> local TCP tunnel for Minecraft LAN worlds.
//
// Host side : detects its own "Open to LAN" world (Netty bind hook + LAN multicast), advertises it
//             through Steam rich presence, accepts friends over SDR/ICE and forwards each
//             connection to 127.0.0.1:<lan port>. Every forwarding socket's local port is reported
//             to Java so the Netty hook can show the server a per-player address instead of 127.0.0.1.
// Client side: finds friends hosting (rich presence), opens a local TCP listener per world and
//             announces it as a LAN world (224.0.2.60:4445, TTL 0 => this machine only).
//
// Data path never touches Java.

#include "platform.h"

#include <jni.h>

#include "steam/steam_api.h"
#include "steam/isteamnetworkingsockets.h"
#include "steam/isteamnetworkingutils.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <map>
#include <memory>
#include <mutex>
#include <set>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

// ---------------------------------------------------------------------------------------------
// config / logging / JNI plumbing
// ---------------------------------------------------------------------------------------------

static std::map<std::string, std::string> g_cfg;

static std::string Cfg(const char *key, const char *def = "") {
    auto it = g_cfg.find(key);
    return it == g_cfg.end() ? def : it->second;
}
static long long CfgInt(const char *key, long long def) {
    auto s = Cfg(key);
    return s.empty() ? def : ParseI64(s.c_str());
}

static JavaVM *g_vm;
static jclass g_bridgeCls;
static jmethodID g_midLog, g_midPeerMapped, g_midPeerUnmapped, g_midJoin;
static std::atomic<bool> g_jvmAlive{true};

struct JniThread {
    JNIEnv *env = nullptr;
    bool attachedHere = false;
    ~JniThread() {
        if (attachedHere && g_vm && g_jvmAlive) g_vm->DetachCurrentThread();
    }
};
static thread_local JniThread t_jni;

static JNIEnv *Env() {
    if (!g_vm || !g_jvmAlive) return nullptr;
    if (t_jni.env) return t_jni.env;
    JNIEnv *env = nullptr;
    if (g_vm->GetEnv((void **)&env, JNI_VERSION_1_8) == JNI_OK) {
        t_jni.env = env;  // JVM-owned thread, don't detach
        return env;
    }
    JavaVMAttachArgs a{JNI_VERSION_1_8, (char *)"mcsteam-native", nullptr};
    if (g_vm->AttachCurrentThreadAsDaemon((void **)&env, &a) != JNI_OK) return nullptr;
    t_jni.env = env;
    t_jni.attachedHere = true;
    return env;
}

static jstring JStr(JNIEnv *env, const std::string &s) {
    // NewStringUTF wants Modified UTF-8; go through UTF-16 so any real UTF-8 survives.
    std::u16string w = Utf8To16(s);
    return env->NewString((const jchar *)w.data(), (jsize)w.size());
}

static std::mutex g_logMx;
static FILE *g_logFile;

static void LogImpl(bool toJava, const char *fmt, va_list ap) {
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
static void Log(const char *fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    LogImpl(true, fmt, ap);
    va_end(ap);
}
static void LogFile(const char *fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    LogImpl(false, fmt, ap);
    va_end(ap);
}

static double Now() {
    using namespace std::chrono;
    return duration<double>(steady_clock::now().time_since_epoch()).count();
}

// ---------------------------------------------------------------------------------------------
// state
// ---------------------------------------------------------------------------------------------

static const char *kLanGroup = "224.0.2.60";
static const int kLanPort = 4445;
static const int kChunk = 64 * 1024;

struct Tunnel {
    HSteamNetConnection conn = k_HSteamNetConnection_Invalid;
    SOCKET sock = INVALID_SOCKET;
    bool hostSide = false;
    int mappedPort = 0;  // host side: our loopback source port registered with Java
    std::string desc;
    std::atomic<bool> closing{false};
    std::atomic<bool> connected{false};
    std::mutex mx;
    std::condition_variable cv;
    std::atomic<long long> bytesUp{0}, bytesDown{0};
    double lastStats = 0;
    ~Tunnel() {
        if (sock != INVALID_SOCKET) closesocket(sock);
    }
};

struct RemoteWorld {
    std::string key;     // "steam:<id64>" / "ip:<addr>"
    bool isIp = false;
    SteamNetworkingIdentity identity;
    SteamNetworkingIPAddr ip;
    std::string motd;
    SOCKET listenSock = INVALID_SOCKET;
    int port = 0;
    double lastSeen = 0;
    double expires = 0;  // 0 = refresh-driven, else absolute time
    std::atomic<bool> closed{false};
};

static std::atomic<bool> g_running{false};
static std::mutex g_mx;  // guards everything below
static std::unordered_map<HSteamNetConnection, std::shared_ptr<Tunnel>> g_tunnels;
static std::map<std::string, std::shared_ptr<RemoteWorld>> g_worlds;
static std::set<int> g_boundPorts;  // Netty server ports in this JVM
static int g_hostLanPort = 0;
static std::string g_hostMotd;
static double g_hostLastSeen = 0;

static ISteamNetworkingSockets *g_sns;
static HSteamListenSocket g_listenP2P = k_HSteamListenSocket_Invalid;
static HSteamListenSocket g_listenIP = k_HSteamListenSocket_Invalid;
static HSteamNetPollGroup g_poll = k_HSteamNetPollGroup_Invalid;
static uint64 g_selfId64;
static bool g_hosting;  // pump thread only
static std::string g_publishedMotd;  // pump thread only
static SOCKET g_announceSock = INVALID_SOCKET;
static SOCKET g_lanListenSock = INVALID_SOCKET;
static std::thread g_pumpThread, g_lanThread;

// ---------------------------------------------------------------------------------------------
// helpers
// ---------------------------------------------------------------------------------------------

static void TuneTcp(SOCKET s) {
    BOOL one = TRUE;
    setsockopt(s, IPPROTO_TCP, TCP_NODELAY, (const char *)&one, sizeof one);
    int buf = 4 * 1024 * 1024;
    setsockopt(s, SOL_SOCKET, SO_SNDBUF, (const char *)&buf, sizeof buf);
    setsockopt(s, SOL_SOCKET, SO_RCVBUF, (const char *)&buf, sizeof buf);
    NoSigPipe(s);
}

static bool SendAll(SOCKET s, const char *p, int n) {
    while (n > 0) {
        int w = (int)send(s, p, n, MC_SEND_FLAGS);
        if (w <= 0) return false;
        p += w;
        n -= w;
    }
    return true;
}

// What the host's Minecraft server will see as the player's address.
// Deterministic per Steam account (stable for bans / logs), reversible to the SteamID64:
//   fd53:7465:616d:0:<steamid64 as 4 hex groups>   ("fd" ULA + "Steam")
static std::string PeerAddressFor(const SteamNetConnectionInfo_t &info, HSteamNetConnection conn) {
    uint64 id = info.m_identityRemote.GetSteamID64();
    if (Cfg("peer_address", "steamid") == "real" && !info.m_addrRemote.IsIPv6AllZeros()) {
        char b[SteamNetworkingIPAddr::k_cchMaxString];
        info.m_addrRemote.ToString(b, sizeof b, false);
        return b;
    }
    char b[96];
    if (id) {
        snprintf(b, sizeof b, "fd53:7465:616d:0:%x:%x:%x:%x", (unsigned)(id >> 48) & 0xffff,
                 (unsigned)(id >> 32) & 0xffff, (unsigned)(id >> 16) & 0xffff, (unsigned)id & 0xffff);
    } else {
        snprintf(b, sizeof b, "fd53:7465:616d:ffff::%x", (unsigned)conn);
    }
    return b;
}

static std::string PeerName(const SteamNetworkingIdentity &id) {
    uint64 id64 = id.GetSteamID64();
    if (id64 && SteamFriends()) {
        const char *n = SteamFriends()->GetFriendPersonaName(CSteamID(id64));
        if (n && *n) return std::string(n) + " (" + std::to_string(id64) + ")";
    }
    char b[SteamNetworkingIdentity::k_cchMaxString];
    id.ToString(b, sizeof b);
    return b;
}

static void CallPeerMapped(int port, const std::string &ip, const std::string &desc) {
    if (JNIEnv *env = Env()) {
        jstring a = JStr(env, ip), d = JStr(env, desc);
        env->CallStaticVoidMethod(g_bridgeCls, g_midPeerMapped, (jint)port, a, d);
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(a);
        env->DeleteLocalRef(d);
    }
}
static void CallPeerUnmapped(int port) {
    if (JNIEnv *env = Env()) {
        env->CallStaticVoidMethod(g_bridgeCls, g_midPeerUnmapped, (jint)port);
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
}

// Ask the game to connect to a remote world's local port (Steam "Join game" / invite accepted).
static void CallJoinRequested(int port, const std::string &title) {
    if (!CfgInt("auto_join", 1)) return;
    if (JNIEnv *env = Env()) {
        jstring t = JStr(env, title);
        env->CallStaticVoidMethod(g_bridgeCls, g_midJoin, (jint)port, t);
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(t);
    }
}

// ---------------------------------------------------------------------------------------------
// tunnels
// ---------------------------------------------------------------------------------------------

// Tear down (idempotent). Called from any thread.
static void CloseTunnel(const std::shared_ptr<Tunnel> &t, const char *why, bool linger) {
    if (t->closing.exchange(true)) return;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        g_tunnels.erase(t->conn);
    }
    g_sns->CloseConnection(t->conn, 0, why, linger);
    if (t->sock != INVALID_SOCKET) shutdown(t->sock, SD_BOTH);  // unblocks reader thread
    if (t->mappedPort) CallPeerUnmapped(t->mappedPort);
    {
        std::lock_guard<std::mutex> lk(t->mx);
    }
    t->cv.notify_all();
    Log("tunnel closed: %s (%s) up=%lld down=%lld", t->desc.c_str(), why, (long long)t->bytesUp,
        (long long)t->bytesDown);
}

// TCP -> Steam. One thread per tunnel; blocking recv keeps latency minimal.
static void ReaderThread(std::shared_ptr<Tunnel> t) {
    {
        std::unique_lock<std::mutex> lk(t->mx);
        t->cv.wait(lk, [&] { return t->connected.load() || t->closing.load(); });
    }
    std::vector<char> buf(kChunk);
    while (!t->closing) {
        int n = recv(t->sock, buf.data(), (int)buf.size(), 0);
        if (n <= 0) break;
        for (;;) {
            EResult r = g_sns->SendMessageToConnection(t->conn, buf.data(), (uint32)n,
                                                       k_nSteamNetworkingSend_ReliableNoNagle, nullptr);
            if (r == k_EResultOK) break;
            if (r == k_EResultLimitExceeded && !t->closing) {
                SleepUs(500);  // Steam send buffer full: apply backpressure to TCP
                continue;
            }
            n = -1;
            break;
        }
        if (n < 0) break;
        t->bytesUp += n;
    }
    CloseTunnel(t, "tcp closed", true);
}

static void StartReader(const std::shared_ptr<Tunnel> &t) {
    std::thread(ReaderThread, t).detach();
}

static void WriteToTcp(const std::shared_ptr<Tunnel> &t, SteamNetworkingMessage_t *m) {
    if (t->closing) return;
    if (!SendAll(t->sock, (const char *)m->m_pData, (int)m->m_cbSize)) {
        CloseTunnel(t, "tcp write failed", false);
        return;
    }
    t->bytesDown += m->m_cbSize;
}

static std::shared_ptr<Tunnel> FindTunnel(HSteamNetConnection c) {
    std::lock_guard<std::mutex> lk(g_mx);
    auto it = g_tunnels.find(c);
    return it == g_tunnels.end() ? nullptr : it->second;
}

// Host side: a remote player is connected over Steam -> open 127.0.0.1:<lan port>.
static void OpenHostTunnel(HSteamNetConnection conn, const SteamNetConnectionInfo_t &info) {
    int lanPort;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        lanPort = g_hostLanPort;
    }
    auto t = std::make_shared<Tunnel>();
    t->conn = conn;
    t->hostSide = true;
    t->desc = PeerName(info.m_identityRemote);

    SOCKET s = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    sockaddr_in a{};
    a.sin_family = AF_INET;
    a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    a.sin_port = 0;
    if (s == INVALID_SOCKET || bind(s, (sockaddr *)&a, sizeof a) != 0) {
        Log("host tunnel: bind failed (%d)", NetError());
        if (s != INVALID_SOCKET) closesocket(s);
        g_sns->CloseConnection(conn, 0, "host bind failed", false);
        return;
    }
    TuneTcp(s);
    socklen_t alen = sizeof a;
    getsockname(s, (sockaddr *)&a, &alen);
    t->sock = s;
    t->mappedPort = ntohs(a.sin_port);

    // Register the address BEFORE connecting so the server's channelActive already sees it.
    CallPeerMapped(t->mappedPort, PeerAddressFor(info, conn), t->desc);

    sockaddr_in dst{};
    dst.sin_family = AF_INET;
    dst.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    dst.sin_port = htons((u_short)lanPort);
    if (lanPort == 0 || connect(s, (sockaddr *)&dst, sizeof dst) != 0) {
        Log("host tunnel: connect to LAN port %d failed (%d)", lanPort, NetError());
        {
            std::lock_guard<std::mutex> lk(g_mx);
            g_tunnels[conn] = t;
        }
        CloseTunnel(t, "lan connect failed", false);
        return;
    }
    {
        std::lock_guard<std::mutex> lk(g_mx);
        g_tunnels[conn] = t;
    }
    t->connected = true;
    StartReader(t);
    Log("player connected: %s -> LAN port %d", t->desc.c_str(), lanPort);
}

static bool AllowIncoming(const SteamNetConnectionInfo_t &info) {
    if (!g_hosting) return false;
    if (info.m_hListenSocket == g_listenIP) return true;  // explicit debug listener
    uint64 id = info.m_identityRemote.GetSteamID64();
    if (!id) return false;
    if (id == g_selfId64) return true;  // same account on another machine/instance
    if (CfgInt("allow_non_friends", 0)) return true;
    return SteamFriends()->GetFriendRelationship(CSteamID(id)) == k_EFriendRelationshipFriend;
}

static void LogRoute(HSteamNetConnection c, const char *prefix) {
    SteamNetConnectionInfo_t info;
    SteamNetConnectionRealTimeStatus_t st;
    if (!g_sns->GetConnectionInfo(c, &info)) return;
    if (g_sns->GetConnectionRealTimeStatus(c, &st, 0, nullptr) != k_EResultOK) return;
    const char *route = (info.m_nFlags & k_nSteamNetworkConnectionInfoFlags_Relayed) ? "RELAYED" : "DIRECT";
    char relay[8] = "";
    if (info.m_idPOPRelay) {
        SteamNetworkingPOPID p = info.m_idPOPRelay;
        snprintf(relay, sizeof relay, "%c%c%c", (char)((p >> 16) & 0xff), (char)((p >> 8) & 0xff), (char)(p & 0xff));
    }
    Log("%s %s route=%s%s%s ping=%dms quality=%.0f%% rate=%dKB/s out=%.0fKB/s in=%.0fKB/s pending=%dKB", prefix,
        info.m_szConnectionDescription, route, relay[0] ? " via " : "", relay, st.m_nPing,
        st.m_flConnectionQualityLocal * 100.f, st.m_nSendRateBytesPerSecond / 1024, st.m_flOutBytesPerSec / 1024.f,
        st.m_flInBytesPerSec / 1024.f, st.m_cbPendingReliable / 1024);
}

// ---------------------------------------------------------------------------------------------
// Steam callbacks (dispatched on the pump thread by SteamAPI_RunCallbacks)
// ---------------------------------------------------------------------------------------------

static std::shared_ptr<RemoteWorld> UpsertWorld(const std::string &key);

class Callbacks {
public:
    STEAM_CALLBACK(Callbacks, OnConnStatus, SteamNetConnectionStatusChangedCallback_t);
    STEAM_CALLBACK(Callbacks, OnJoinRequested, GameRichPresenceJoinRequested_t);
};

void Callbacks::OnConnStatus(SteamNetConnectionStatusChangedCallback_t *p) {
    const SteamNetConnectionInfo_t &info = p->m_info;
    HSteamNetConnection c = p->m_hConn;
    switch (info.m_eState) {
    case k_ESteamNetworkingConnectionState_Connecting:
        if (info.m_hListenSocket != k_HSteamListenSocket_Invalid) {
            if (!AllowIncoming(info)) {
                Log("rejecting %s", PeerName(info.m_identityRemote).c_str());
                g_sns->CloseConnection(c, 0, "not allowed / not hosting", false);
                return;
            }
            if (g_sns->AcceptConnection(c) != k_EResultOK) {
                g_sns->CloseConnection(c, 0, "accept failed", false);
                return;
            }
            g_sns->SetConnectionPollGroup(c, g_poll);
        }
        break;
    case k_ESteamNetworkingConnectionState_Connected: {
        if (info.m_hListenSocket != k_HSteamListenSocket_Invalid) {
            OpenHostTunnel(c, info);
        } else if (auto t = FindTunnel(c)) {
            {
                std::lock_guard<std::mutex> lk(t->mx);
                t->connected = true;
            }
            t->cv.notify_all();
        }
        LogRoute(c, "connected:");
        break;
    }
    case k_ESteamNetworkingConnectionState_ClosedByPeer:
    case k_ESteamNetworkingConnectionState_ProblemDetectedLocally: {
        auto t = FindTunnel(c);
        if (t) {
            // flush anything still queued for this connection before closing TCP
            SteamNetworkingMessage_t *msgs[64];
            int n;
            while ((n = g_sns->ReceiveMessagesOnConnection(c, msgs, 64)) > 0) {
                for (int i = 0; i < n; i++) {
                    WriteToTcp(t, msgs[i]);
                    msgs[i]->Release();
                }
            }
            CloseTunnel(t, info.m_szEndDebug, false);
        } else {
            g_sns->CloseConnection(c, 0, nullptr, false);
        }
        Log("steam connection ended: %s reason=%d %s", info.m_szConnectionDescription, info.m_eEndReason,
            info.m_szEndDebug);
        break;
    }
    default:
        break;
    }
}

void Callbacks::OnJoinRequested(GameRichPresenceJoinRequested_t *p) {
    // "+mcsteam_join <steamid64>" from an invite / "Join game"
    const char *s = strstr(p->m_rgchConnect, "+mcsteam_join");
    uint64 id = s ? ParseU64(s + 13) : p->m_steamIDFriend.ConvertToUint64();
    std::string host = SteamFriends()->GetFriendPersonaName(CSteamID(id));
    Log("join requested: %s (%llu)", host.c_str(), (unsigned long long)id);
    auto w = UpsertWorld("steam:" + std::to_string(id));
    if (!w) return;
    std::string title;
    int port;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        w->identity.SetSteamID64(id);
        if (w->motd.empty()) {
            // friend scan has not seen the world yet (e.g. rich presence still syncing): keep it a while
            w->motd = host + " (Steam)";
            w->lastSeen = Now();
            w->expires = Now() + 120;
        }
        title = w->motd;
        port = w->port;
    }
    CallJoinRequested(port, title);
}

static Callbacks *g_callbacks;

// ---------------------------------------------------------------------------------------------
// client side: local listeners announced as LAN worlds
// ---------------------------------------------------------------------------------------------

static bool IsFromThisMachine(SOCKET accepted) {
    sockaddr_storage peer{}, self{};
    socklen_t pl = sizeof peer, sl = sizeof self;
    getpeername(accepted, (sockaddr *)&peer, &pl);
    getsockname(accepted, (sockaddr *)&self, &sl);
    if (peer.ss_family != AF_INET) return false;
    auto *pa = (sockaddr_in *)&peer;
    auto *sa = (sockaddr_in *)&self;
    if ((ntohl(pa->sin_addr.s_addr) >> 24) == 127) return true;
    return pa->sin_addr.s_addr == sa->sin_addr.s_addr;  // came in through our own interface address
}

static void AcceptThread(std::shared_ptr<RemoteWorld> w) {
    // close() from another thread does not reliably wake accept() on macOS -> poll + flag
    while (!w->closed && g_running) {
        if (PollOne(w->listenSock, 250) <= 0) continue;
        SOCKET c = accept(w->listenSock, nullptr, nullptr);
        if (c == INVALID_SOCKET) continue;
        if (!IsFromThisMachine(c)) {
            closesocket(c);
            continue;
        }
        TuneTcp(c);
        auto t = std::make_shared<Tunnel>();
        t->sock = c;
        t->desc = "to " + w->motd;
        {
            // hold g_mx across Connect* so the status callback always finds the tunnel
            std::lock_guard<std::mutex> lk(g_mx);
            if (w->isIp) {
                SteamNetworkingConfigValue_t opt;
                opt.SetInt32(k_ESteamNetworkingConfig_IP_AllowWithoutAuth, 1);
                t->conn = g_sns->ConnectByIPAddress(w->ip, 1, &opt);
            } else {
                t->conn = g_sns->ConnectP2P(w->identity, 0, 0, nullptr);
            }
            if (t->conn == k_HSteamNetConnection_Invalid) {
                Log("connect to %s failed", w->key.c_str());
                continue;  // t dtor closes socket
            }
            g_sns->SetConnectionPollGroup(t->conn, g_poll);
            g_tunnels[t->conn] = t;
        }
        Log("local client -> %s, opening steam connection", w->key.c_str());
        StartReader(t);
    }
    closesocket(w->listenSock);
}

static std::shared_ptr<RemoteWorld> UpsertWorld(const std::string &key) {
    std::lock_guard<std::mutex> lk(g_mx);
    auto it = g_worlds.find(key);
    if (it != g_worlds.end()) return it->second;

    auto w = std::make_shared<RemoteWorld>();
    w->key = key;
    SOCKET s = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    sockaddr_in a{};
    a.sin_family = AF_INET;
    a.sin_addr.s_addr = htonl(INADDR_ANY);  // LAN entries use the sender interface address
    if (s == INVALID_SOCKET || bind(s, (sockaddr *)&a, sizeof a) != 0 || listen(s, 16) != 0) {
        if (s != INVALID_SOCKET) closesocket(s);
        Log("cannot open local listener for %s", key.c_str());
        return nullptr;
    }
    socklen_t alen = sizeof a;
    getsockname(s, (sockaddr *)&a, &alen);
    w->listenSock = s;
    w->port = ntohs(a.sin_port);
    g_worlds[key] = w;
    std::thread(AcceptThread, w).detach();
    LogFile("world %s listening on local port %d", key.c_str(), w->port);
    return w;
}

static void RemoveWorld(const std::string &key) {
    std::shared_ptr<RemoteWorld> w;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        auto it = g_worlds.find(key);
        if (it == g_worlds.end()) return;
        w = it->second;
        g_worlds.erase(it);
    }
    w->closed = true;  // AcceptThread exits and closes the listener; open tunnels keep running
    Log("world gone: %s", w->motd.c_str());
}

static void AnnounceWorlds() {
    std::vector<std::pair<std::string, int>> list;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        for (auto &kv : g_worlds) list.push_back({kv.second->motd, kv.second->port});
    }
    sockaddr_in dst{};
    dst.sin_family = AF_INET;
    inet_pton(AF_INET, kLanGroup, &dst.sin_addr);
    dst.sin_port = htons(kLanPort);
    for (auto &e : list) {
        std::string pkt = "[MOTD]\xC2\xA7" "b[Steam]\xC2\xA7r " + e.first + "[/MOTD][AD]" + std::to_string(e.second) + "[/AD]";
        sendto(g_announceSock, pkt.data(), (int)pkt.size(), 0, (sockaddr *)&dst, sizeof dst);
    }
}

static void ScanFriends() {
    ISteamFriends *f = SteamFriends();
    AppId_t app = SteamUtils()->GetAppID();
    static std::set<uint64> requested;
    int n = f->GetFriendCount(k_EFriendFlagImmediate);
    double now = Now();
    for (int i = 0; i < n; i++) {
        CSteamID id = f->GetFriendByIndex(i, k_EFriendFlagImmediate);
        FriendGameInfo_t gi;
        if (!f->GetFriendGamePlayed(id, &gi) || gi.m_gameID.AppID() != app) continue;
        if (requested.insert(id.ConvertToUint64()).second) f->RequestFriendRichPresence(id);
        const char *h = f->GetFriendRichPresence(id, "mcsteam_host");
        if (!h || strcmp(h, "1") != 0) continue;
        std::string motd = f->GetFriendRichPresence(id, "mcsteam_motd");
        std::string name = f->GetFriendPersonaName(id);
        auto w = UpsertWorld("steam:" + std::to_string(id.ConvertToUint64()));
        if (!w) continue;
        std::lock_guard<std::mutex> lk(g_mx);
        if (w->motd.empty()) Log("friend %s is hosting \"%s\"", name.c_str(), motd.c_str());
        w->identity.SetSteamID64(id.ConvertToUint64());
        w->motd = name + " - " + motd;
        w->lastSeen = now;
        if (w->expires < 1e17) w->expires = 0;  // now refresh-driven (debug worlds keep theirs)
    }
    // expire
    std::vector<std::string> dead;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        for (auto &kv : g_worlds) {
            auto &w = kv.second;
            if (w->expires > 0 ? now > w->expires : now - w->lastSeen > 10) dead.push_back(kv.first);
        }
    }
    for (auto &k : dead) RemoveWorld(k);
}

// ---------------------------------------------------------------------------------------------
// host side: detect our own LAN world
// ---------------------------------------------------------------------------------------------

static void LanListenThread() {
    char buf[1500];
    while (g_running) {
        int n = (int)recvfrom(g_lanListenSock, buf, sizeof buf - 1, 0, nullptr, nullptr);  // 1s timeout
        if (n <= 0) {
            if (!g_running) break;
            continue;
        }
        buf[n] = 0;
        std::string s(buf, n);
        auto m0 = s.find("[MOTD]"), m1 = s.find("[/MOTD]");
        auto a0 = s.find("[AD]"), a1 = s.find("[/AD]");
        if (m0 == std::string::npos || m1 == std::string::npos || a0 == std::string::npos || a1 == std::string::npos)
            continue;
        int port = atoi(s.substr(a0 + 4, a1 - a0 - 4).c_str());
        std::lock_guard<std::mutex> lk(g_mx);
        if (!g_boundPorts.count(port)) continue;  // not a world of THIS game instance
        g_hostLanPort = port;
        g_hostMotd = s.substr(m0 + 6, m1 - m0 - 6);
        g_hostLastSeen = Now();
    }
}

static void UpdateHosting() {
    int port;
    std::string motd;
    double last;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        if (int fixed = (int)CfgInt("host_port", 0)) {  // e.g. a local dedicated server
            g_hostLanPort = fixed;
            g_hostMotd = Cfg("host_motd", "Dedicated server");
            g_hostLastSeen = Now();
        }
        port = g_hostLanPort;
        motd = g_hostMotd;
        last = g_hostLastSeen;
    }
    bool active = port != 0 && Now() - last < 6.0;
    ISteamFriends *f = SteamFriends();
    if (active && (!g_hosting || motd != g_publishedMotd)) {
        f->SetRichPresence("mcsteam_host", "1");
        f->SetRichPresence("mcsteam_motd", motd.substr(0, 200).c_str());
        f->SetRichPresence("status", ("Minecraft: " + motd).substr(0, 200).c_str());
        f->SetRichPresence("connect", ("+mcsteam_join " + std::to_string(g_selfId64)).c_str());
        if (!g_hosting) Log("hosting LAN world \"%s\" (port %d) to Steam friends", motd.c_str(), port);
        g_hosting = true;
        g_publishedMotd = motd;
    } else if (!active && g_hosting) {
        f->ClearRichPresence();
        g_hosting = false;
        g_publishedMotd.clear();
        Log("LAN world closed, stopped hosting");
    }
}

// ---------------------------------------------------------------------------------------------
// pump
// ---------------------------------------------------------------------------------------------

static void PumpThread() {
    TimerResolutionBegin();
    double nextAnnounce = 0, nextScan = 0, nextHost = 0, nextStats = Now() + 10, lastActivity = 0;
    long long dbgJoin = CfgInt("debug_autojoin", 0);  // seconds after start: simulate a Steam join request
    double dbgJoinAt = dbgJoin > 0 ? Now() + (double)dbgJoin : 0;
    SteamNetworkingMessage_t *msgs[256];
    while (g_running) {
        SteamAPI_RunCallbacks();
        int n = g_sns->ReceiveMessagesOnPollGroup(g_poll, msgs, 256);
        for (int i = 0; i < n; i++) {
            if (auto t = FindTunnel(msgs[i]->m_conn)) WriteToTcp(t, msgs[i]);
            msgs[i]->Release();
        }
        double now = Now();
        if (now >= nextHost) {
            UpdateHosting();
            nextHost = now + 0.5;
        }
        if (now >= nextScan) {
            ScanFriends();
            nextScan = now + 2.0;
        }
        if (now >= nextAnnounce) {
            AnnounceWorlds();
            nextAnnounce = now + 1.5;
        }
        if (dbgJoinAt > 0 && now >= dbgJoinAt) {
            dbgJoinAt = 0;
            std::string title;
            int port = 0;
            {
                std::lock_guard<std::mutex> lk(g_mx);
                if (!g_worlds.empty()) {
                    title = g_worlds.begin()->second->motd;
                    port = g_worlds.begin()->second->port;
                }
            }
            Log("debug: simulating Steam join request for \"%s\"", title.c_str());
            if (port) CallJoinRequested(port, title);
        }
        if (now >= nextStats) {
            std::vector<HSteamNetConnection> cs;
            {
                std::lock_guard<std::mutex> lk(g_mx);
                for (auto &kv : g_tunnels) cs.push_back(kv.first);
            }
            for (auto c : cs) LogRoute(c, "stats:");
            nextStats = now + 30;
        }
        if (n > 0) {
            lastActivity = now;
        } else {
            // tight polling while traffic flows, relaxed when idle
            bool busy = now - lastActivity < 0.2;
            {
                std::lock_guard<std::mutex> lk(g_mx);
                busy = busy && !g_tunnels.empty();
            }
            SleepUs(busy ? 200 : 500);
        }
    }
    TimerResolutionEnd();
}

static void SteamDebugOut(ESteamNetworkingSocketsDebugOutputType, const char *msg) {
    LogFile("[sns] %s", msg);
}

static bool StartImpl() {
    std::string dir = Cfg("workdir", ".");
    g_logFile = fopen((dir + "/bridge.log").c_str(), "a");

    PlatformInit();

    std::string appid = Cfg("appid", "480");
    SetEnv("SteamAppId", appid.c_str());
    SetEnv("SteamGameId", appid.c_str());
    SteamErrMsg err{};
    if (SteamAPI_InitEx(&err) != k_ESteamAPIInitResult_OK) {
        Log("SteamAPI_InitEx failed: %s", err);
        return false;
    }
    g_selfId64 = SteamUser()->GetSteamID().ConvertToUint64();
    Log("steam ok: %s (%llu), appid %u", SteamFriends()->GetPersonaName(), (unsigned long long)g_selfId64,
        SteamUtils()->GetAppID());

    ISteamNetworkingUtils *u = SteamNetworkingUtils();
    u->SetDebugOutputFunction(k_ESteamNetworkingSocketsDebugOutputType_Msg, SteamDebugOut);
    // --- performance tuning (global defaults inherited by every connection) ---
    int rate = (int)CfgInt("send_rate", 4 * 1024 * 1024);  // bytes/s; SDK default is only 256 KB/s
    u->SetGlobalConfigValueInt32(k_ESteamNetworkingConfig_SendRateMin, rate);
    u->SetGlobalConfigValueInt32(k_ESteamNetworkingConfig_SendRateMax, rate);
    u->SetGlobalConfigValueInt32(k_ESteamNetworkingConfig_SendBufferSize, 16 * 1024 * 1024);
    u->SetGlobalConfigValueInt32(k_ESteamNetworkingConfig_RecvBufferSize, 32 * 1024 * 1024);
    u->SetGlobalConfigValueInt32(k_ESteamNetworkingConfig_RecvBufferMessages, 1 << 20);
    u->SetGlobalConfigValueInt32(k_ESteamNetworkingConfig_NagleTime, 0);
    u->SetGlobalConfigValueInt32(k_ESteamNetworkingConfig_P2P_Transport_ICE_Enable,
                                 k_nSteamNetworkingConfig_P2P_Transport_ICE_Enable_All);
    u->InitRelayNetworkAccess();
    Log("send rate %d KB/s", rate / 1024);

    g_sns = SteamNetworkingSockets();
    g_poll = g_sns->CreatePollGroup();
    g_callbacks = new Callbacks();
    g_listenP2P = g_sns->CreateListenSocketP2P(0, 0, nullptr);

    if (int ipPort = (int)CfgInt("ip_listen", 0)) {  // debug / LAN test without P2P signaling
        SteamNetworkingIPAddr a;
        a.Clear();
        a.m_port = (uint16)ipPort;
        SteamNetworkingConfigValue_t opt;
        opt.SetInt32(k_ESteamNetworkingConfig_IP_AllowWithoutAuth, 1);
        g_listenIP = g_sns->CreateListenSocketIP(a, 1, &opt);
        Log("debug: also listening on UDP %d", ipPort);
    }

    // LAN world detection socket (shares 4445 with Minecraft's own LAN scanner)
    g_lanListenSock = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
    BOOL one = TRUE;
    setsockopt(g_lanListenSock, SOL_SOCKET, SO_REUSEADDR, (const char *)&one, sizeof one);
#ifdef SO_REUSEPORT
    setsockopt(g_lanListenSock, SOL_SOCKET, SO_REUSEPORT, (const char *)&one, sizeof one);  // BSD/macOS
#endif
    SetRecvTimeout(g_lanListenSock, 1000);
    sockaddr_in la{};
    la.sin_family = AF_INET;
    la.sin_port = htons(kLanPort);
    la.sin_addr.s_addr = htonl(INADDR_ANY);
    if (bind(g_lanListenSock, (sockaddr *)&la, sizeof la) != 0) Log("LAN listen bind failed (%d)", NetError());
    ip_mreq mreq{};
    inet_pton(AF_INET, kLanGroup, &mreq.imr_multiaddr);
    mreq.imr_interface.s_addr = htonl(INADDR_ANY);
    if (setsockopt(g_lanListenSock, IPPROTO_IP, IP_ADD_MEMBERSHIP, (const char *)&mreq, sizeof mreq) != 0)
        Log("LAN multicast join failed (%d)", NetError());

    // announcer: TTL 0 + loopback => only Minecraft on this PC sees our fake LAN worlds
    g_announceSock = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
    mc_ttl_t ttl = 0;
    setsockopt(g_announceSock, IPPROTO_IP, IP_MULTICAST_TTL, (const char *)&ttl, sizeof ttl);
    mc_loop_t loop = 1;
    setsockopt(g_announceSock, IPPROTO_IP, IP_MULTICAST_LOOP, (const char *)&loop, sizeof loop);

    // debug worlds
    std::string ipc = Cfg("ip_connect");
    if (!ipc.empty()) {
        auto w = UpsertWorld("ip:" + ipc);
        if (w) {
            std::lock_guard<std::mutex> lk(g_mx);
            w->isIp = true;
            w->ip.ParseString(ipc.c_str());
            w->motd = "IP test " + ipc;
            w->lastSeen = Now();
            w->expires = 1e18;
        }
    }
    std::string p2p = Cfg("p2p_connect");
    if (!p2p.empty()) {
        auto w = UpsertWorld("steam:" + p2p);
        if (w) {
            std::lock_guard<std::mutex> lk(g_mx);
            w->identity.SetSteamID64(ParseU64(p2p.c_str()));
            w->motd = "P2P test " + p2p;
            w->lastSeen = Now();
            w->expires = 1e18;
        }
    }

    g_running = true;
    g_pumpThread = std::thread(PumpThread);
    g_lanThread = std::thread(LanListenThread);
    return true;
}

// ---------------------------------------------------------------------------------------------
// JNI
// ---------------------------------------------------------------------------------------------

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    g_vm = vm;
    JNIEnv *env;
    if (vm->GetEnv((void **)&env, JNI_VERSION_1_8) != JNI_OK) return JNI_ERR;
    jclass c = env->FindClass("mcsteam/agent/Bridge");
    if (!c) return JNI_ERR;
    g_bridgeCls = (jclass)env->NewGlobalRef(c);
    g_midLog = env->GetStaticMethodID(c, "log", "(Ljava/lang/String;)V");
    g_midPeerMapped = env->GetStaticMethodID(c, "peerMapped", "(ILjava/lang/String;Ljava/lang/String;)V");
    g_midPeerUnmapped = env->GetStaticMethodID(c, "peerUnmapped", "(I)V");
    g_midJoin = env->GetStaticMethodID(c, "joinRequested", "(ILjava/lang/String;)V");
    if (!g_midLog || !g_midPeerMapped || !g_midPeerUnmapped || !g_midJoin) return JNI_ERR;
    return JNI_VERSION_1_8;
}

JNIEXPORT jboolean JNICALL Java_mcsteam_agent_Bridge_nativeStart(JNIEnv *env, jclass, jstring jcfg) {
    const char *c = env->GetStringUTFChars(jcfg, nullptr);
    std::string all(c);
    env->ReleaseStringUTFChars(jcfg, c);
    size_t pos = 0;
    while (pos < all.size()) {
        size_t nl = all.find('\n', pos);
        if (nl == std::string::npos) nl = all.size();
        std::string line = all.substr(pos, nl - pos);
        size_t eq = line.find('=');
        if (eq != std::string::npos) g_cfg[line.substr(0, eq)] = line.substr(eq + 1);
        pos = nl + 1;
    }
    return StartImpl() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_mcsteam_agent_Bridge_nativeServerBound(JNIEnv *, jclass, jint port) {
    std::lock_guard<std::mutex> lk(g_mx);
    g_boundPorts.insert((int)port);
}

JNIEXPORT void JNICALL Java_mcsteam_agent_Bridge_nativeStop(JNIEnv *, jclass) {
    // JVM is shutting down: no more Java callbacks from here on.
    g_jvmAlive = false;
    if (!g_running.exchange(false)) return;
    if (g_pumpThread.joinable()) g_pumpThread.join();
    if (g_lanThread.joinable()) g_lanThread.join();  // exits within its 1s recv timeout
    if (g_lanListenSock != INVALID_SOCKET) closesocket(g_lanListenSock);
    std::vector<HSteamNetConnection> cs;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        for (auto &kv : g_tunnels) cs.push_back(kv.first);
    }
    for (auto c : cs) g_sns->CloseConnection(c, 0, "shutdown", true);
    if (SteamFriends()) SteamFriends()->ClearRichPresence();
    SleepUs(150000);  // let linger flush + rich presence clear go out
    if (g_listenP2P != k_HSteamListenSocket_Invalid) g_sns->CloseListenSocket(g_listenP2P);
    if (g_listenIP != k_HSteamListenSocket_Invalid) g_sns->CloseListenSocket(g_listenIP);
    if (g_poll != k_HSteamNetPollGroup_Invalid) g_sns->DestroyPollGroup(g_poll);
    SteamAPI_Shutdown();
}

}  // extern "C"
