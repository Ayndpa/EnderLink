// mc_eos_bridge (.dll / .dylib) - Epic Online Services P2P <-> local TCP tunnel for Minecraft LAN worlds.
//
// Host  : detects its own "Open to LAN" world (Netty bind hook + LAN multicast), creates an EOS lobby
//         whose only searchable attribute is SHA-256(room code), and accepts P2P tunnels that present
//         the room code. Each tunnel is forwarded to 127.0.0.1:<lan port>; the loopback source port is
//         reported to Java so the server sees a per-player address instead of 127.0.0.1.
// Client: resolves room codes to the host's ProductUserId,
//         opens a local TCP listener per world and announces it as a LAN world (TTL 0, this PC only).
//
// Threading: the EOS SDK is not thread-safe, so EVERY EOS call happens on the pump thread.
//            TCP reader threads only queue bytes; the pump drains them into EOS_P2P_SendPacket.
//
// Wire format (EOS P2P socket "enderlink", reliable ordered, one channel per TCP connection):
//   channel 1..127  : client -> host,   channel | 0x80 : host -> client (same tunnel)
//   byte 0 = 'O' open (payload: room code \n player name \n room password) | 'D' data | 'C' close
//            'R' rejected / kicked by the host (payload: reason: code, banned, locked, needpw, badpw, kicked)

#include "platform.h"
#include "sha256.h"

#include <jni.h>

#include "eos_sdk.h"
#include "eos_logging.h"
#include "eos_connect.h"
#include "eos_p2p.h"
#include "eos_lobby.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <deque>
#include <fstream>
#include <map>
#include <memory>
#include <mutex>
#include <random>
#include <set>
#include <string>
#include <thread>
#include <vector>

// EOS_EResult is a scoped enum in C++
static constexpr EOS_EResult EOS_Success = EOS_EResult::EOS_Success;
static constexpr EOS_EResult EOS_InvalidUser = EOS_EResult::EOS_InvalidUser;
static constexpr EOS_EResult EOS_DuplicateNotAllowed = EOS_EResult::EOS_DuplicateNotAllowed;
static constexpr EOS_EResult EOS_AlreadyConfigured = EOS_EResult::EOS_AlreadyConfigured;

#ifdef _WIN32
#pragma comment(lib, "EOSSDK-Win64-Shipping.lib")
#pragma comment(lib, "imm32.lib")
#include <imm.h>
#include <direct.h>
static void MakeDir(const std::string &p) { _mkdir(p.c_str()); }
#else
#include <sys/stat.h>
static void MakeDir(const std::string &p) { mkdir(p.c_str(), 0755); }
#endif

// ---------------------------------------------------------------------------------------------
// config / logging / JNI plumbing
// ---------------------------------------------------------------------------------------------

static std::map<std::string, std::string> g_cfg;
static std::string Cfg(const char *key, const char *def = "") {
    auto it = g_cfg.find(key);
    return it == g_cfg.end() || it->second.empty() ? def : it->second;
}
static long long CfgInt(const char *key, long long def) {
    auto s = Cfg(key);
    return s.empty() ? def : ParseI64(s.c_str());
}

static JavaVM *g_vm;
static jclass g_bridgeCls;
static jmethodID g_midLog, g_midPeerMapped, g_midPeerUnmapped, g_midJoin, g_midState, g_midEvent;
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
        t_jni.env = env;
        return env;
    }
    JavaVMAttachArgs a{JNI_VERSION_1_8, (char *)"enderlink-native", nullptr};
    if (g_vm->AttachCurrentThreadAsDaemon((void **)&env, &a) != JNI_OK) return nullptr;
    t_jni.env = env;
    t_jni.attachedHere = true;
    return env;
}

static jstring JStr(JNIEnv *env, const std::string &s) {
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
static void CallJoinRequested(int port, const std::string &title) {
    if (!CfgInt("auto_join", 1)) return;
    if (JNIEnv *env = Env()) {
        jstring t = JStr(env, title);
        env->CallStaticVoidMethod(g_bridgeCls, g_midJoin, (jint)port, t);
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(t);
    }
}

// In-game overlay: a toast (kind = room|join|leave|found|error|info)
static void CallEvent(const char *kind, const std::string &title, const std::string &body) {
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

static const char *kLanGroup = "224.0.2.60";
static const int kLanPort = 4445;
static const int kChunk = 64 * 1024;
static const uint32_t kPayload = EOS_P2P_MAX_PACKET_SIZE - 1;  // 1 byte header
static const size_t kTunnelQueueMax = 8u << 20;                // reader waits above this
static const uint64_t kEosOutMax = 4u << 20;                   // stop draining above this
static const char *kSocketName = "enderlink";
static const char *kBucket = "enderlink:1";

struct Tunnel {
    std::string peer;  // ProductUserId string
    EOS_ProductUserId peerId = nullptr;
    uint8_t ch = 0;  // 1..127 (the client->host channel)
    bool hostSide = false;
    SOCKET sock = INVALID_SOCKET;
    int mappedPort = 0;
    std::string desc, code, name, pass;  // name: the remote player's MC name (host side); pass: room password (client)
    std::mutex mx;
    std::condition_variable cv;
    std::deque<std::string> outQ;
    size_t outBytes = 0;
    std::atomic<bool> tcpEof{false}, closing{false}, openSent{false};
    std::atomic<long long> up{0}, down{0};
    // host side: the first client bytes (handshake + Login Start) tell us the real Minecraft name / UUID
    std::string sniff;
    bool sniffDone = false;
    ~Tunnel() {
        if (sock != INVALID_SOCKET) closesocket(sock);
    }
};
typedef std::pair<std::string, int> TunnelKey;  // (peer, ch | 0x80 if host side)

// Players can only play together on the same EnderLink version: the tunnel protocol and features change between
// releases. Bump this with every release (it is shown in the panel and must match the GitHub release tag).
static const char *kVersion = "0.1.0";

struct RemoteWorld;
static std::string WorldTitle(const RemoteWorld &w);

struct RemoteWorld {
    std::string code, source, motd, hostName, hostPuid, password, hostVersion;
    EOS_ProductUserId hostId = nullptr;
    bool needPw = false;
    SOCKET listenSock = INVALID_SOCKET;
    int port = 0;
    double added = 0, lastSeen = 0, nextSearch = 0;
    int misses = 0;
    bool searching = false, resolved = false, autoJoin = false;
    bool usable() const { return resolved && hostVersion == kVersion; }  // found and same EnderLink version
    std::atomic<bool> closed{false};
};

static std::atomic<bool> g_running{false};
static std::mutex g_mx;  // guards g_tunnels, g_worlds, g_boundPorts, host LAN fields
static std::map<TunnelKey, std::shared_ptr<Tunnel>> g_tunnels;
static std::map<std::string, std::shared_ptr<RemoteWorld>> g_worlds;  // by code
static std::set<int> g_boundPorts;
static int g_hostLanPort = 0;
static std::string g_hostMotd;
static double g_hostLastSeen = 0;

// pump-thread-only EOS state
static EOS_HPlatform g_plat;
static EOS_HConnect g_connect;
static EOS_HP2P g_p2p;
static EOS_HLobby g_lobby;
static EOS_ProductUserId g_self;
static std::string g_selfStr;
static EOS_P2P_SocketId g_sock;
static bool g_loggedIn, g_loginBusy;
static double g_nextLogin;
static double g_loginStart;  // when the first login attempt began (overlay shows the wait)
static int g_loginFails;
// a slow or flaky network should not leave people waiting 30 s per attempt: 5, 10, 20, 30, 30... seconds
static double NextLoginRetry() {
    g_loginFails++;
    return g_loginFails >= 3 ? 30.0 : 5.0 * (1 << (g_loginFails - 1));
}
static std::string g_name;
static std::string g_roomCode;
static std::string g_lobbyId;
static bool g_lobbyBusy, g_hosting;
static std::string g_lobbyMotd;
static std::string g_baseDir;
static std::string g_natType = "?";
static std::string g_loginError;
static std::map<std::string, std::string> g_routes;  // peer -> route (pump thread)
static std::string g_lastState;
// room management (pump thread)
static std::string g_roomPassword;                 // normalized A-Z0-9, empty = none
static bool g_locked;                              // no new players
static std::map<std::string, std::string> g_banned;  // puid -> name
static std::map<std::string, std::string> g_peerNames;  // puid -> last known name
static std::map<std::string, std::string> g_peerUuids;  // puid -> Minecraft UUID the client reported (for heads)
static std::string g_uuid;                              // our own Minecraft UUID (--uuid), may be empty
static std::set<std::string> g_announced;               // peers that got a "joined" toast (guarded by g_mx)

static std::string SafeUuid(const std::string &u) {
    if (u.size() < 32 || u.size() > 36) return "";
    for (char c : u)
        if (!isxdigit((unsigned char)c) && c != '-') return "";
    return u;
}
static std::string PeerUuid(const std::string &peer) {
    auto it = g_peerUuids.find(peer);
    return it == g_peerUuids.end() ? "" : it->second;
}
static std::map<std::string, double> g_rejectToast;  // reason -> last toast time (client side)
static std::string g_lastJoin;                     // last room code the player asked to join
// overlay commands are queued here (they arrive on the game's thread; EOS lives on the pump thread)
static std::deque<std::string> g_commands;  // guarded by g_mx

static SOCKET g_announceSock = INVALID_SOCKET;
static SOCKET g_lanListenSock = INVALID_SOCKET;
static std::thread g_pumpThread, g_lanThread;

// ---------------------------------------------------------------------------------------------
// helpers
// ---------------------------------------------------------------------------------------------

static std::string PuidStr(EOS_ProductUserId id) {
    char buf[EOS_PRODUCTUSERID_MAX_LENGTH + 1] = {0};
    int32_t len = sizeof buf;
    if (!id || EOS_ProductUserId_ToString(id, buf, &len) != EOS_Success) return "";
    return buf;
}
static std::string NormalizeCode(std::string s) {
    std::string out;
    for (char c : s) {
        if (c >= 'a' && c <= 'z') c = (char)(c - 32);
        if ((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) out.push_back(c);
    }
    return out;
}
static std::string PrettyCode(const std::string &c) { return c.size() == 8 ? c.substr(0, 4) + "-" + c.substr(4) : c; }
static std::string CodeHash(const std::string &code) { return Sha256Hex("enderlink-room:" + NormalizeCode(code)).substr(0, 32); }

static std::string NewRoomCode() {
    static const char *alpha = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";  // no 0/O/1/I/L
    std::random_device rd;
    std::string c;
    for (int i = 0; i < 8; i++) c.push_back(alpha[rd() % 31]);
    return c;
}

// Stable per player: fd45:4f53 ("EOS") + first 96 bits of the ProductUserId.
static std::string PeerAddressFor(const std::string &puid) {
    std::string h;
    for (char c : puid)
        if (isxdigit((unsigned char)c)) h.push_back((char)tolower(c));
    while (h.size() < 24) h.push_back('0');
    std::string a = "fd45:4f53";
    for (int i = 0; i < 6; i++) a += ":" + h.substr(i * 4, 4);
    return a;
}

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

static bool SendPacket(EOS_ProductUserId to, uint8_t channel, char type, const char *data, uint32_t len) {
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
    o.Reliability = EOS_EPacketReliability::EOS_PR_ReliableOrdered;
    o.bDisableAutoAcceptConnection = EOS_FALSE;
    EOS_EResult r = EOS_P2P_SendPacket(g_p2p, &o);
    if (r != EOS_Success) LogFile("SendPacket failed: %s", EOS_EResult_ToString(r));
    return r == EOS_Success;
}

static uint64_t EosOutQueued() {
    EOS_P2P_GetPacketQueueInfoOptions o{EOS_P2P_GETPACKETQUEUEINFO_API_LATEST};
    EOS_P2P_PacketQueueInfo q{};
    if (EOS_P2P_GetPacketQueueInfo(g_p2p, &o, &q) != EOS_Success) return 0;
    return q.OutgoingPacketQueueCurrentSizeBytes;
}

// ---------------------------------------------------------------------------------------------
// tunnels
// ---------------------------------------------------------------------------------------------

static TunnelKey KeyOf(const Tunnel &t) { return {t.peer, t.hostSide ? (t.ch | 0x80) : t.ch}; }

// Pump thread. Removes the tunnel and closes its TCP side. sendClose: tell the peer.
static void CloseTunnel(const std::shared_ptr<Tunnel> &t, const char *why, bool sendClose) {
    if (t->closing.exchange(true)) return;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        g_tunnels.erase(KeyOf(*t));
    }
    if (sendClose && g_loggedIn) SendPacket(t->peerId, t->hostSide ? (uint8_t)(t->ch | 0x80) : t->ch, 'C', nullptr, 0);
    if (t->sock != INVALID_SOCKET) shutdown(t->sock, SD_BOTH);
    if (t->mappedPort) CallPeerUnmapped(t->mappedPort);
    {
        std::lock_guard<std::mutex> lk(t->mx);
    }
    t->cv.notify_all();
    if (t->hostSide) {
        bool last = true;
        {
            std::lock_guard<std::mutex> lk(g_mx);
            for (auto &kv : g_tunnels)
                if (kv.second->hostSide && kv.first.first == t->peer) last = false;
        }
        bool announced = false;
        if (last) {
            std::lock_guard<std::mutex> lk(g_mx);
            announced = g_announced.erase(t->peer) > 0;
        }
        if (announced) {
            std::string who = g_peerNames.count(t->peer) ? g_peerNames[t->peer] : t->name;
            CallEvent(("leave;" + PeerUuid(t->peer)).c_str(), who + " 离开了", "");
        }
    }
    Log("tunnel closed: %s (%s) up=%lld down=%lld", t->desc.c_str(), why, (long long)t->up, (long long)t->down);
}

// TCP -> queue (any thread). The pump turns the queue into EOS packets.
static void ReaderThread(std::shared_ptr<Tunnel> t) {
    std::vector<char> buf(kChunk);
    while (!t->closing) {
        int n = (int)recv(t->sock, buf.data(), (int)buf.size(), 0);
        if (n <= 0) break;
        std::unique_lock<std::mutex> lk(t->mx);
        t->cv.wait(lk, [&] { return t->outBytes < kTunnelQueueMax || t->closing.load(); });
        t->outQ.emplace_back(buf.data(), (size_t)n);
        t->outBytes += (size_t)n;
        t->up += n;
    }
    t->tcpEof = true;  // pump sends 'C' after the queue is drained
}

// Pump thread: drain every tunnel's queue into EOS while EOS' own outgoing queue has room.
static void DrainTunnels() {
    std::vector<std::shared_ptr<Tunnel>> ts;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        for (auto &kv : g_tunnels) ts.push_back(kv.second);
    }
    for (auto &t : ts) {
        uint8_t channel = t->hostSide ? (uint8_t)(t->ch | 0x80) : t->ch;
        if (!t->hostSide && !t->openSent) {
            // room code, player name, room password, Minecraft UUID, EnderLink version
            std::string open = t->code + "\n" + g_name + "\n" + t->pass + "\n" + g_uuid + "\n" + kVersion;
            SendPacket(t->peerId, channel, 'O', open.data(), (uint32_t)open.size());
            t->openSent = true;
        }
        for (;;) {
            if (EosOutQueued() > kEosOutMax) break;
            std::string chunk;
            {
                std::lock_guard<std::mutex> lk(t->mx);
                if (t->outQ.empty()) break;
                chunk.swap(t->outQ.front());
                t->outQ.pop_front();
                t->outBytes -= chunk.size();
            }
            t->cv.notify_all();
            for (size_t off = 0; off < chunk.size(); off += kPayload) {
                uint32_t n = (uint32_t)std::min<size_t>(kPayload, chunk.size() - off);
                SendPacket(t->peerId, channel, 'D', chunk.data() + off, n);
            }
        }
        bool empty;
        {
            std::lock_guard<std::mutex> lk(t->mx);
            empty = t->outQ.empty();
        }
        if (t->tcpEof && empty) CloseTunnel(t, "tcp closed", true);
    }
}

static std::shared_ptr<Tunnel> FindTunnel(const TunnelKey &k) {
    std::lock_guard<std::mutex> lk(g_mx);
    auto it = g_tunnels.find(k);
    return it == g_tunnels.end() ? nullptr : it->second;
}

// Pump thread: a client opened a tunnel to our world.
static void Reject(EOS_ProductUserId to, uint8_t channel, const char *reason) {
    SendPacket(to, channel, 'R', reason, (uint32_t)strlen(reason));
}

static void OpenHostTunnel(EOS_ProductUserId from, const std::string &peer, uint8_t ch, const std::string &payload) {
    std::vector<std::string> f;
    for (size_t pos = 0;;) {
        size_t nl = payload.find('\n', pos);
        f.push_back(payload.substr(pos, nl == std::string::npos ? std::string::npos : nl - pos));
        if (nl == std::string::npos) break;
        pos = nl + 1;
    }
    std::string code = f[0];
    std::string name = f.size() > 1 ? f[1].substr(0, 32) : "";
    std::string pass = f.size() > 2 ? NormalizeCode(f[2]) : "";
    std::string uuid = f.size() > 3 ? SafeUuid(f[3]) : "";
    std::string version = f.size() > 4 ? f[4].substr(0, 16) : "";
    if (name.empty()) name = "Player " + peer.substr(0, 8);
    bool known = false;  // already has a tunnel open (e.g. the game's second connection): lock doesn't apply
    {
        std::lock_guard<std::mutex> lk(g_mx);
        for (auto &kv : g_tunnels)
            if (kv.second->hostSide && kv.first.first == peer) known = true;
    }
    const char *why = !g_hosting || NormalizeCode(code) != g_roomCode ? "code"
                      : version != kVersion                             ? "version"
                      : g_banned.count(peer)                          ? "banned"
                      : g_locked && !known                           ? "locked"
                      : !g_roomPassword.empty() && pass != g_roomPassword ? (pass.empty() ? "needpw" : "badpw")
                                                                       : nullptr;
    if (why) {
        Log("rejecting %s (%s): %s", name.c_str(), peer.substr(0, 8).c_str(), why);
        Reject(from, (uint8_t)(ch | 0x80), why);
        return;
    }
    g_peerNames[peer] = name;
    g_peerUuids[peer] = uuid;
    int lanPort;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        lanPort = g_hostLanPort;
    }
    auto t = std::make_shared<Tunnel>();
    t->peer = peer;
    t->peerId = EOS_ProductUserId_FromString(peer.c_str());
    t->ch = ch;
    t->hostSide = true;
    t->name = name;
    t->desc = name + " (" + peer.substr(0, 8) + "/" + std::to_string(ch) + ")";
    bool firstForPeer = true;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        for (auto &kv : g_tunnels)
            if (kv.second->hostSide && kv.first.first == peer) firstForPeer = false;
    }

    SOCKET s = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    sockaddr_in a{};
    a.sin_family = AF_INET;
    a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (s == INVALID_SOCKET || bind(s, (sockaddr *)&a, sizeof a) != 0) {
        if (s != INVALID_SOCKET) closesocket(s);
        SendPacket(from, (uint8_t)(ch | 0x80), 'C', nullptr, 0);
        return;
    }
    TuneTcp(s);
    socklen_t alen = sizeof a;
    getsockname(s, (sockaddr *)&a, &alen);
    t->sock = s;
    t->mappedPort = ntohs(a.sin_port);
    // register the address BEFORE connecting so the server's channelActive already sees it
    CallPeerMapped(t->mappedPort, PeerAddressFor(peer), t->desc);

    sockaddr_in dst{};
    dst.sin_family = AF_INET;
    dst.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    dst.sin_port = htons((unsigned short)lanPort);
    {
        std::lock_guard<std::mutex> lk(g_mx);
        g_tunnels[KeyOf(*t)] = t;
    }
    if (lanPort == 0 || connect(s, (sockaddr *)&dst, sizeof dst) != 0) {
        Log("host tunnel: connect to LAN port %d failed (%d)", lanPort, NetError());
        CloseTunnel(t, "lan connect failed", true);
        return;
    }
    std::thread(ReaderThread, t).detach();
    Log("player connected: %s -> LAN port %d", t->desc.c_str(), lanPort);
    (void)firstForPeer;  // the "joined" toast waits for the Login Start packet (see SniffLogin)
}

static bool ReadVarInt(const std::string &b, size_t &i, int &out) {
    out = 0;
    for (int shift = 0; shift < 35; shift += 7) {
        if (i >= b.size()) return false;
        uint8_t c = (uint8_t)b[i++];
        out |= (c & 0x7F) << shift;
        if (!(c & 0x80)) return true;
    }
    return false;
}

static void AnnounceJoin(const std::shared_ptr<Tunnel> &t) {
    bool first;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        first = g_announced.insert(t->peer).second;
    }
    if (first)
        CallEvent(("join;" + PeerUuid(t->peer)).c_str(), t->name + " 加入了你的世界",
                  g_routes.count(t->peer) ? "连接方式：" + g_routes[t->peer] : "");
}

// Host side, client->server bytes: Handshake then Login Start (both sent before compression and encryption).
// The name in Login Start is the one the server uses, whatever launcher or bridge version the player has.
static void SniffLogin(const std::shared_ptr<Tunnel> &t, const char *data, size_t n) {
    if (t->sniffDone) return;
    t->sniff.append(data, n);
    const std::string &b = t->sniff;
    size_t i = 0;
    int len, id, proto, slen, next;
    auto incomplete = [&] {
        if (b.size() > 4096) {  // not the modern protocol: give up and keep the bridge-reported name
            t->sniffDone = true;
            t->sniff.clear();
            AnnounceJoin(t);
        }
    };
    if (!ReadVarInt(b, i, len)) return incomplete();
    size_t end1 = i + len;
    if (b.size() < end1) return incomplete();
    if (!ReadVarInt(b, i, id) || id != 0 || !ReadVarInt(b, i, proto) || !ReadVarInt(b, i, slen) || i + slen + 2 > end1) {
        t->sniffDone = true;  // legacy ping or something else
        t->sniff.clear();
        return;
    }
    i += slen + 2;  // server address + port
    if (!ReadVarInt(b, i, next)) return incomplete();
    if (next != 2 && next != 3) {  // status ping (server list): not a player
        t->sniffDone = true;
        t->sniff.clear();
        return;
    }
    i = end1;
    if (!ReadVarInt(b, i, len)) return incomplete();
    size_t end2 = i + len;
    if (b.size() < end2) return incomplete();
    t->sniffDone = true;
    std::string name, uuid;
    if (ReadVarInt(b, i, id) && id == 0 && ReadVarInt(b, i, slen) && slen > 0 && slen <= 16 && i + slen <= end2) {
        name = b.substr(i, slen);
        i += slen;
        if (proto >= 761 && i + 16 <= end2) {  // 1.19.3+: name + UUID
            static const char *hex = "0123456789abcdef";
            for (int k = 0; k < 16; k++) {
                uint8_t c = (uint8_t)b[i + k];
                uuid += hex[c >> 4];
                uuid += hex[c & 15];
            }
        }
    }
    t->sniff.clear();
    bool ok = !name.empty();
    for (char c : name)
        if (!isalnum((unsigned char)c) && c != '_') ok = false;
    if (ok) {
        if (name != t->name) Log("player %s logs in as %s", t->name.c_str(), name.c_str());
        t->name = name;
        g_peerNames[t->peer] = name;
        if (!uuid.empty()) g_peerUuids[t->peer] = uuid;
    }
    AnnounceJoin(t);
}

static void ReceivePackets() {
    for (int i = 0; i < 4096; i++) {
        EOS_P2P_GetNextReceivedPacketSizeOptions so{};
        so.ApiVersion = EOS_P2P_GETNEXTRECEIVEDPACKETSIZE_API_LATEST;
        so.LocalUserId = g_self;
        uint32_t size = 0;
        if (EOS_P2P_GetNextReceivedPacketSize(g_p2p, &so, &size) != EOS_Success) return;
        char buf[EOS_P2P_MAX_PACKET_SIZE];
        EOS_P2P_ReceivePacketOptions ro{};
        ro.ApiVersion = EOS_P2P_RECEIVEPACKET_API_LATEST;
        ro.LocalUserId = g_self;
        ro.MaxDataSizeBytes = sizeof buf;
        EOS_ProductUserId from = nullptr;
        EOS_P2P_SocketId sid{};
        uint8_t channel = 0;
        uint32_t n = 0;
        if (EOS_P2P_ReceivePacket(g_p2p, &ro, &from, &sid, &channel, buf, &n) != EOS_Success || n == 0) return;
        std::string peer = PuidStr(from);
        char type = buf[0];
        // channel < 0x80: sent by a client to us (host side); >= 0x80: host -> our client tunnel
        TunnelKey key = channel & 0x80 ? TunnelKey{peer, channel & 0x7f} : TunnelKey{peer, channel | 0x80};
        auto t = FindTunnel(key);
        if (type == 'O') {
            if (!(channel & 0x80) && !t) OpenHostTunnel(from, peer, channel, std::string(buf + 1, n - 1));
        } else if (type == 'D') {
            if (!t || t->closing) continue;
            if (t->hostSide && !t->sniffDone) SniffLogin(t, buf + 1, n - 1);
            if (!SendAll(t->sock, buf + 1, (int)n - 1)) {
                CloseTunnel(t, "tcp write failed", true);
                continue;
            }
            t->down += n - 1;
        } else if (type == 'C') {
            if (t) CloseTunnel(t, "closed by peer", false);
        } else if (type == 'R') {
            std::string why(buf + 1, n - 1);
            if (t) CloseTunnel(t, ("rejected: " + why).c_str(), false);
            double now = Now();
            if (now - g_rejectToast[why] > 4) {  // the game retries; one toast is enough
                g_rejectToast[why] = now;
                const char *title = why == "needpw"   ? "\u8fd9\u4e2a\u623f\u95f4\u9700\u8981\u5bc6\u7801"
                                    : why == "badpw"  ? "\u623f\u95f4\u5bc6\u7801\u9519\u8bef"
                                    : why == "locked" ? "\u623f\u95f4\u5df2\u9501\u5b9a"
                                    : why == "banned" ? "\u4f60\u5df2\u88ab\u623f\u4e3b\u5c01\u7981"
                                    : why == "version" ? "EnderLink 版本不一致"
                                    : why == "kicked" ? "\u4f60\u88ab\u623f\u4e3b\u8e22\u51fa\u4e86"
                                                      : "\u623f\u95f4\u53f7\u65e0\u6548\u6216\u623f\u95f4\u5df2\u5173\u95ed";
                const char *body = why == "needpw" || why == "badpw" ? "\u5728\u52a0\u5165\u9875\u586b\u5199\u623f\u95f4\u5bc6\u7801\u540e\u91cd\u8bd5"
                                   : why == "version" ? "请和房主使用同一版本的 EnderLink"
                                   : why == "locked"                 ? "\u623f\u4e3b\u6682\u65f6\u4e0d\u63a5\u53d7\u65b0\u73a9\u5bb6"
                                                                     : "";
                CallEvent("error", title, body);
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// client side: worlds by room code, announced as LAN worlds
// ---------------------------------------------------------------------------------------------

// The vanilla LAN title is already "<host> - <world>": don't put the host name in front a second time.
static std::string WorldTitle(const RemoteWorld &w) {
    if (w.motd.compare(0, w.hostName.size() + 3, w.hostName + " - ") == 0) return w.motd;
    return w.hostName + " - " + w.motd;
}

static bool IsFromThisMachine(SOCKET accepted) {
    sockaddr_storage peer{}, self{};
    socklen_t pl = sizeof peer, sl = sizeof self;
    getpeername(accepted, (sockaddr *)&peer, &pl);
    getsockname(accepted, (sockaddr *)&self, &sl);
    if (peer.ss_family != AF_INET) return false;
    auto *pa = (sockaddr_in *)&peer;
    auto *sa = (sockaddr_in *)&self;
    if ((ntohl(pa->sin_addr.s_addr) >> 24) == 127) return true;
    return pa->sin_addr.s_addr == sa->sin_addr.s_addr;
}

static void AcceptThread(std::shared_ptr<RemoteWorld> w) {
    while (!w->closed && g_running) {
        if (PollOne(w->listenSock, 250) <= 0) continue;
        SOCKET c = accept(w->listenSock, nullptr, nullptr);
        if (c == INVALID_SOCKET) continue;
        if (!IsFromThisMachine(c)) {
            closesocket(c);
            continue;
        }
        auto t = std::make_shared<Tunnel>();
        t->sock = c;
        TuneTcp(c);
        {
            std::lock_guard<std::mutex> lk(g_mx);
            if (!w->usable()) continue;  // t dtor closes the socket
            t->peer = w->hostPuid;
            t->peerId = w->hostId;
            t->code = w->code;
            t->pass = w->password;
            t->desc = "to " + w->hostName + " (" + PrettyCode(w->code) + ")";
            int ch = 0;
            for (int c2 = 1; c2 < 128 && !ch; c2++)
                if (!g_tunnels.count({t->peer, c2})) ch = c2;
            if (!ch) {
                Log("too many connections to %s", w->hostName.c_str());
                continue;
            }
            t->ch = (uint8_t)ch;
            g_tunnels[KeyOf(*t)] = t;  // pump sends 'O' on its next pass
        }
        std::thread(ReaderThread, t).detach();
        Log("local client -> %s", t->desc.c_str());
    }
    closesocket(w->listenSock);
}

static void AddCode(const std::string &rawCode, const std::string &source, bool autoJoin,
                    const std::string &password = "") {
    std::string code = NormalizeCode(rawCode);
    if (code.size() < 4) return;
    std::lock_guard<std::mutex> lk(g_mx);
    if (autoJoin) g_lastJoin = code;
    auto it = g_worlds.find(code);
    if (it != g_worlds.end()) {
        if (autoJoin) it->second->password = NormalizeCode(password);
        it->second->autoJoin = it->second->autoJoin || autoJoin;
        if (autoJoin && it->second->usable()) {
            auto w = it->second;
            std::thread([w] { CallJoinRequested(w->port, WorldTitle(*w)); }).detach();
            w->autoJoin = false;
        }
        return;
    }
    auto w = std::make_shared<RemoteWorld>();
    w->code = code;
    w->source = source;
    w->password = NormalizeCode(password);
    w->autoJoin = autoJoin;
    w->added = w->lastSeen = Now();
    SOCKET s = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    sockaddr_in a{};
    a.sin_family = AF_INET;
    a.sin_addr.s_addr = htonl(INADDR_ANY);  // LAN entries use the sender interface address
    if (s == INVALID_SOCKET || bind(s, (sockaddr *)&a, sizeof a) != 0 || listen(s, 16) != 0) {
        if (s != INVALID_SOCKET) closesocket(s);
        return;
    }
    socklen_t alen = sizeof a;
    getsockname(s, (sockaddr *)&a, &alen);
    w->listenSock = s;
    w->port = ntohs(a.sin_port);
    g_worlds[code] = w;
    std::thread(AcceptThread, w).detach();
    Log("looking up room %s (%s)", PrettyCode(code).c_str(), source.c_str());
}

static void RemoveWorld(const std::string &code) {
    std::shared_ptr<RemoteWorld> w;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        auto it = g_worlds.find(code);
        if (it == g_worlds.end()) return;
        w = it->second;
        g_worlds.erase(it);
    }
    w->closed = true;
    Log("room %s is gone", PrettyCode(code).c_str());
}

struct SearchCtx {
    std::string code;
    EOS_HLobbySearch search;
};

static std::string LobbyAttr(EOS_HLobbyDetails d, const char *key) {
    EOS_LobbyDetails_CopyAttributeByKeyOptions o{};
    o.ApiVersion = EOS_LOBBYDETAILS_COPYATTRIBUTEBYKEY_API_LATEST;
    o.AttrKey = key;
    EOS_Lobby_Attribute *a = nullptr;
    std::string v;
    if (EOS_LobbyDetails_CopyAttributeByKey(d, &o, &a) == EOS_Success && a) {
        if (a->Data && a->Data->ValueType == EOS_EAttributeType::EOS_AT_STRING && a->Data->Value.AsUtf8)
            v = a->Data->Value.AsUtf8;
        EOS_Lobby_Attribute_Release(a);
    }
    return v;
}

static void EOS_CALL OnSearchDone(const EOS_LobbySearch_FindCallbackInfo *info) {
    SearchCtx *ctx = (SearchCtx *)info->ClientData;
    std::shared_ptr<RemoteWorld> w;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        auto it = g_worlds.find(ctx->code);
        if (it != g_worlds.end()) w = it->second;
    }
    bool found = false;
    if (w && info->ResultCode == EOS_Success) {
        EOS_LobbySearch_GetSearchResultCountOptions co{EOS_LOBBYSEARCH_GETSEARCHRESULTCOUNT_API_LATEST};
        if (EOS_LobbySearch_GetSearchResultCount(ctx->search, &co) > 0) {
            EOS_LobbySearch_CopySearchResultByIndexOptions ro{};
            ro.ApiVersion = EOS_LOBBYSEARCH_COPYSEARCHRESULTBYINDEX_API_LATEST;
            ro.LobbyIndex = 0;
            EOS_HLobbyDetails d = nullptr;
            if (EOS_LobbySearch_CopySearchResultByIndex(ctx->search, &ro, &d) == EOS_Success && d) {
                EOS_LobbyDetails_GetLobbyOwnerOptions oo{EOS_LOBBYDETAILS_GETLOBBYOWNER_API_LATEST};
                EOS_ProductUserId owner = EOS_LobbyDetails_GetLobbyOwner(d, &oo);
                std::string ownerStr = PuidStr(owner);
                if (!ownerStr.empty() && ownerStr != g_selfStr) {
                    found = true;
                    std::string motd = LobbyAttr(d, "motd"), host = LobbyAttr(d, "host"),
                                hid = SafeUuid(LobbyAttr(d, "hid"));
                    bool needPw = LobbyAttr(d, "pw") == "1";
                    std::string ver = LobbyAttr(d, "ver").substr(0, 16);  // empty = host older than 0.1.0
                    bool join = false;
                    {
                        std::lock_guard<std::mutex> lk(g_mx);
                        if (!w->resolved && ver != kVersion) {
                            Log("found room %s from %s, but it runs EnderLink %s (we run %s)", PrettyCode(w->code).c_str(),
                                host.c_str(), ver.empty() ? "<0.1.0" : ver.c_str(), kVersion);
                            std::string body = "房主 " + (ver.empty() ? std::string("旧版") : "v" + ver) +
                                               "，你 v" + kVersion + "。请使用同一版本";
                            std::thread([body] { CallEvent("error", "EnderLink 版本不一致", body); }).detach();
                        } else if (!w->resolved) {
                            Log("found room %s: %s - %s", PrettyCode(w->code).c_str(), host.c_str(), motd.c_str());
                            std::string title = host + " 的房间";
                            std::string body = motd + " · " + PrettyCode(w->code);
                            std::string kind = "found;" + hid;
                            std::thread([kind, title, body] { CallEvent(kind.c_str(), title, body); }).detach();
                        }
                        w->hostVersion = ver;
                        w->hostPuid = ownerStr;
                        w->hostId = EOS_ProductUserId_FromString(ownerStr.c_str());
                        w->motd = motd.empty() ? "Minecraft" : motd;
                        w->hostName = host.empty() ? "?" : host;
                        w->resolved = true;
                        w->misses = 0;
                        w->lastSeen = Now();
                        w->needPw = needPw;
                        join = w->autoJoin && w->usable();
                        w->autoJoin = false;
                        if (join && needPw && w->password.empty()) {
                            join = false;  // don't start a connection that will be refused
                            std::thread([] {
                                CallEvent("error", "\u8fd9\u4e2a\u623f\u95f4\u9700\u8981\u5bc6\u7801",
                                          "\u5728\u52a0\u5165\u9875\u586b\u5199\u623f\u95f4\u5bc6\u7801\u540e\u91cd\u8bd5");
                            }).detach();
                        }
                    }
                    if (join) CallJoinRequested(w->port, WorldTitle(*w));
                }
                EOS_LobbyDetails_Release(d);
            }
        }
    }
    if (w) {
        bool drop = false;
        {
            std::lock_guard<std::mutex> lk(g_mx);
            w->searching = false;
            if (!found) {
                w->misses++;
                if (w->misses == 1 && !w->resolved) Log("room %s not found (yet)", PrettyCode(w->code).c_str());
                // keep unresolved typed codes for 2 minutes, drop known worlds after 3 misses
                drop = w->resolved ? w->misses >= 3 : Now() - w->added > 120;
            }
        }
        if (drop) RemoveWorld(ctx->code);
    }
    EOS_LobbySearch_Release(ctx->search);
    delete ctx;
}

static void StartSearch(const std::shared_ptr<RemoteWorld> &w) {
    EOS_Lobby_CreateLobbySearchOptions o{};
    o.ApiVersion = EOS_LOBBY_CREATELOBBYSEARCH_API_LATEST;
    o.MaxResults = 1;
    EOS_HLobbySearch s = nullptr;
    if (EOS_Lobby_CreateLobbySearch(g_lobby, &o, &s) != EOS_Success) return;
    std::string hash = CodeHash(w->code);
    EOS_Lobby_AttributeData ad{};
    ad.ApiVersion = EOS_LOBBY_ATTRIBUTEDATA_API_LATEST;
    ad.Key = "mch";
    ad.Value.AsUtf8 = hash.c_str();
    ad.ValueType = EOS_EAttributeType::EOS_AT_STRING;
    EOS_LobbySearch_SetParameterOptions po{};
    po.ApiVersion = EOS_LOBBYSEARCH_SETPARAMETER_API_LATEST;
    po.Parameter = &ad;
    po.ComparisonOp = EOS_EComparisonOp::EOS_CO_EQUAL;
    EOS_LobbySearch_SetParameter(s, &po);
    EOS_LobbySearch_FindOptions fo{};
    fo.ApiVersion = EOS_LOBBYSEARCH_FIND_API_LATEST;
    fo.LocalUserId = g_self;
    w->searching = true;
    EOS_LobbySearch_Find(s, &fo, new SearchCtx{w->code, s}, OnSearchDone);
}

static void RefreshWorlds() {
    std::vector<std::shared_ptr<RemoteWorld>> due;
    double now = Now();
    {
        std::lock_guard<std::mutex> lk(g_mx);
        for (auto &kv : g_worlds) {
            auto &w = kv.second;
            if (!w->searching && now >= w->nextSearch) {
                w->nextSearch = now + (w->resolved ? 5.0 : 3.0);
                due.push_back(w);
            }
        }
    }
    for (auto &w : due) StartSearch(w);
}

static void AnnounceWorlds() {
    std::vector<std::pair<std::string, int>> list;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        for (auto &kv : g_worlds)
            if (kv.second->usable()) list.push_back({WorldTitle(*kv.second), kv.second->port});
    }
    sockaddr_in dst{};
    dst.sin_family = AF_INET;
    inet_pton(AF_INET, kLanGroup, &dst.sin_addr);
    dst.sin_port = htons(kLanPort);
    for (auto &e : list) {
        std::string pkt = "[MOTD]\xC2\xA7" "d[EOS]\xC2\xA7r " + e.first + "[/MOTD][AD]" + std::to_string(e.second) + "[/AD]";
        sendto(g_announceSock, pkt.data(), (int)pkt.size(), 0, (sockaddr *)&dst, sizeof dst);
    }
}

// any tool can drop "CODE [PASSWORD]" lines here while the game runs.
static void PollJoinRequests() {
    std::string path = g_baseDir + "/join.request";
    std::ifstream f(path);
    if (!f) return;
    std::string line;
    std::vector<std::string> codes;
    bool othersOnly = false;
    std::vector<std::string> passwords;
    while (std::getline(f, line)) {
        size_t sp = line.find_first_of(" \t");
        std::string c = NormalizeCode(line.substr(0, sp));
        if (c.empty()) continue;
        codes.push_back(c);
        passwords.push_back(sp == std::string::npos ? "" : line.substr(sp + 1));
        if (!(g_hosting && c == g_roomCode)) othersOnly = true;
    }
    f.close();
    // a request for the room we host is meant for another game on this PC: leave the file to it
    if (!othersOnly) return;
    remove(path.c_str());
    for (size_t k = 0; k < codes.size(); k++) AddCode(codes[k], "join request", true, passwords[k]);
}

// ---------------------------------------------------------------------------------------------
// host side: LAN world detection, lobby, presence
// ---------------------------------------------------------------------------------------------

static void LanListenThread() {
    char buf[1500];
    while (g_running) {
        int n = (int)recvfrom(g_lanListenSock, buf, sizeof buf - 1, 0, nullptr, nullptr);  // 1s timeout
        if (n <= 0) continue;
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

static void WriteRoomFile(const std::string &content) {
    std::ofstream f(g_baseDir + "/room.txt", std::ios::trunc);
    f << content;
}

static void UpdateLobbyAttributes(const std::string &motd) {
    EOS_Lobby_UpdateLobbyModificationOptions mo{};
    mo.ApiVersion = EOS_LOBBY_UPDATELOBBYMODIFICATION_API_LATEST;
    mo.LocalUserId = g_self;
    mo.LobbyId = g_lobbyId.c_str();
    EOS_HLobbyModification m = nullptr;
    if (EOS_Lobby_UpdateLobbyModification(g_lobby, &mo, &m) != EOS_Success) return;
    std::string hash = CodeHash(g_roomCode);
    auto add = [&](const char *k, const std::string &v) {
        EOS_Lobby_AttributeData ad{};
        ad.ApiVersion = EOS_LOBBY_ATTRIBUTEDATA_API_LATEST;
        ad.Key = k;
        ad.Value.AsUtf8 = v.c_str();
        ad.ValueType = EOS_EAttributeType::EOS_AT_STRING;
        EOS_LobbyModification_AddAttributeOptions ao{};
        ao.ApiVersion = EOS_LOBBYMODIFICATION_ADDATTRIBUTE_API_LATEST;
        ao.Attribute = &ad;
        ao.Visibility = EOS_ELobbyAttributeVisibility::EOS_LAT_PUBLIC;
        EOS_LobbyModification_AddAttribute(m, &ao);
    };
    add("mch", hash);
    add("motd", motd.substr(0, 120));
    add("host", g_name.substr(0, 32));
    if (!g_uuid.empty()) add("hid", g_uuid);
    add("ver", kVersion);
    add("pw", g_roomPassword.empty() ? "0" : "1");  // only whether one is needed, never the password
    EOS_Lobby_UpdateLobbyOptions uo{};
    uo.ApiVersion = EOS_LOBBY_UPDATELOBBY_API_LATEST;
    uo.LobbyModificationHandle = m;
    EOS_Lobby_UpdateLobby(g_lobby, &uo, nullptr, [](const EOS_Lobby_UpdateLobbyCallbackInfo *i) {
        if (i->ResultCode != EOS_Success) Log("lobby update failed: %s", EOS_EResult_ToString(i->ResultCode));
    });
    EOS_LobbyModification_Release(m);
    g_lobbyMotd = motd;
}

static void EOS_CALL OnLobbyCreated(const EOS_Lobby_CreateLobbyCallbackInfo *i) {
    g_lobbyBusy = false;
    if (i->ResultCode != EOS_Success) {
        Log("create lobby failed: %s", EOS_EResult_ToString(i->ResultCode));
        CallEvent("error", "创建房间失败", EOS_EResult_ToString(i->ResultCode));
        return;
    }
    g_lobbyId = i->LobbyId;
    std::string motd;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        motd = g_hostMotd;
    }
    UpdateLobbyAttributes(motd);
    g_hosting = true;
    Log("================================================================");
    Log(" hosting \"%s\" - ROOM CODE: %s", motd.c_str(), PrettyCode(g_roomCode).c_str());
    Log("================================================================");
    WriteRoomFile(PrettyCode(g_roomCode) + "\n" + motd + "\n");
    CallEvent("room", "房间已创建  " + PrettyCode(g_roomCode),
              "把房间号发给好友 · Shift+F3 打开面板");
}

static void DestroyLobby() {
    if (g_lobbyId.empty()) return;
    EOS_Lobby_DestroyLobbyOptions o{};
    o.ApiVersion = EOS_LOBBY_DESTROYLOBBY_API_LATEST;
    o.LocalUserId = g_self;
    o.LobbyId = g_lobbyId.c_str();
    EOS_Lobby_DestroyLobby(g_lobby, &o, nullptr, [](const EOS_Lobby_DestroyLobbyCallbackInfo *) {});
    g_lobbyId.clear();
    g_hosting = false;
    WriteRoomFile("");
}

static void UpdateHosting() {
    int port;
    std::string motd;
    double last;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        if (int fixed = (int)CfgInt("host_port", 0)) {
            g_hostLanPort = fixed;
            g_hostMotd = Cfg("host_motd", "Dedicated server");
            g_hostLastSeen = Now();
        }
        port = g_hostLanPort;
        motd = g_hostMotd;
        last = g_hostLastSeen;
    }
    bool active = port != 0 && Now() - last < 6.0;
    if (active && g_lobbyId.empty() && !g_lobbyBusy) {
        EOS_Lobby_CreateLobbyOptions o{};
        o.ApiVersion = EOS_LOBBY_CREATELOBBY_API_LATEST;
        o.LocalUserId = g_self;
        o.MaxLobbyMembers = 2;
        o.PermissionLevel = EOS_ELobbyPermissionLevel::EOS_LPL_PUBLICADVERTISED;
        o.bPresenceEnabled = EOS_FALSE;
        o.bAllowInvites = EOS_FALSE;
        o.BucketId = kBucket;
        o.bDisableHostMigration = EOS_TRUE;
        o.bEnableRTCRoom = EOS_FALSE;
        o.bEnableJoinById = EOS_FALSE;
        g_lobbyBusy = true;
        EOS_Lobby_CreateLobby(g_lobby, &o, nullptr, OnLobbyCreated);
    } else if (active && !g_lobbyId.empty() && motd != g_lobbyMotd) {
        UpdateLobbyAttributes(motd);
    } else if (!active && !g_lobbyId.empty()) {
        DestroyLobby();
        Log("LAN world closed, room %s closed", PrettyCode(g_roomCode).c_str());
    }
}

// ---------------------------------------------------------------------------------------------
// login: anonymous EOS Connect device id -> ProductUserId (needed for P2P + lobbies)
// ---------------------------------------------------------------------------------------------

static void StartConnectLogin();

static void EOS_CALL OnPeerRequest(const EOS_P2P_OnIncomingConnectionRequestInfo *i) {
    // the room code is checked per tunnel ('O' packet); accept the transport so the check can happen
    if (!g_hosting) return;
    EOS_P2P_AcceptConnectionOptions o{};
    o.ApiVersion = EOS_P2P_ACCEPTCONNECTION_API_LATEST;
    o.LocalUserId = g_self;
    o.RemoteUserId = i->RemoteUserId;
    o.SocketId = &g_sock;
    EOS_P2P_AcceptConnection(g_p2p, &o);
}

static void EOS_CALL OnPeerEstablished(const EOS_P2P_OnPeerConnectionEstablishedInfo *i) {
    const char *route = i->NetworkType == EOS_ENetworkConnectionType::EOS_NCT_DirectConnection   ? "DIRECT"
                        : i->NetworkType == EOS_ENetworkConnectionType::EOS_NCT_RelayedConnection ? "RELAYED"
                                                                                                  : "NONE";
    g_routes[PuidStr(i->RemoteUserId)] = route[0] == 'D' ? "直连" : route[0] == 'R' ? "中继" : "未知";
    Log("p2p connected: %s route=%s%s", PuidStr(i->RemoteUserId).substr(0, 8).c_str(), route,
        i->ConnectionType == EOS_EConnectionEstablishedType::EOS_CET_Reconnection ? " (reconnect)" : "");
}

static void EOS_CALL OnPeerClosed(const EOS_P2P_OnRemoteConnectionClosedInfo *i) {
    std::string peer = PuidStr(i->RemoteUserId);
    std::vector<std::shared_ptr<Tunnel>> dead;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        for (auto &kv : g_tunnels)
            if (kv.first.first == peer) dead.push_back(kv.second);
    }
    for (auto &t : dead) CloseTunnel(t, "p2p connection closed", false);
    if (!dead.empty()) Log("p2p closed: %s reason=%d", peer.substr(0, 8).c_str(), (int)i->Reason);
}

static void OnLoggedIn(EOS_ProductUserId id) {
    bool first = !g_self;
    g_self = id;
    g_selfStr = PuidStr(id);
    g_loggedIn = true;
    g_loginBusy = false;
    g_loginFails = 0;
    Log("eos ok: %s (%s), %s", g_name.c_str(), g_selfStr.substr(0, 8).c_str(),
        "anonymous (room codes)");
    if (!first) return;

    EOS_P2P_SetRelayControlOptions rc{EOS_P2P_SETRELAYCONTROL_API_LATEST, EOS_ERelayControl::EOS_RC_AllowRelays};
    EOS_P2P_SetRelayControl(g_p2p, &rc);
    EOS_P2P_SetPacketQueueSizeOptions qs{};
    qs.ApiVersion = EOS_P2P_SETPACKETQUEUESIZE_API_LATEST;
    qs.IncomingPacketQueueMaxSizeBytes = 64u << 20;
    qs.OutgoingPacketQueueMaxSizeBytes = 64u << 20;
    EOS_P2P_SetPacketQueueSize(g_p2p, &qs);

    EOS_P2P_AddNotifyPeerConnectionRequestOptions ro{};
    ro.ApiVersion = EOS_P2P_ADDNOTIFYPEERCONNECTIONREQUEST_API_LATEST;
    ro.LocalUserId = g_self;
    ro.SocketId = &g_sock;
    EOS_P2P_AddNotifyPeerConnectionRequest(g_p2p, &ro, nullptr, OnPeerRequest);
    EOS_P2P_AddNotifyPeerConnectionEstablishedOptions eo{};
    eo.ApiVersion = EOS_P2P_ADDNOTIFYPEERCONNECTIONESTABLISHED_API_LATEST;
    eo.LocalUserId = g_self;
    eo.SocketId = &g_sock;
    EOS_P2P_AddNotifyPeerConnectionEstablished(g_p2p, &eo, nullptr, OnPeerEstablished);
    EOS_P2P_AddNotifyPeerConnectionClosedOptions co{};
    co.ApiVersion = EOS_P2P_ADDNOTIFYPEERCONNECTIONCLOSED_API_LATEST;
    co.LocalUserId = g_self;
    co.SocketId = &g_sock;
    EOS_P2P_AddNotifyPeerConnectionClosed(g_p2p, &co, nullptr, OnPeerClosed);

    EOS_P2P_QueryNATTypeOptions no{EOS_P2P_QUERYNATTYPE_API_LATEST};
    EOS_P2P_QueryNATType(g_p2p, &no, nullptr, [](const EOS_P2P_OnQueryNATTypeCompleteInfo *i) {
        static const char *names[] = {"Unknown", "Open", "Moderate", "Strict"};
        int t = (int)i->NATType;
        Log("NAT type: %s", t >= 0 && t < 4 ? names[t] : "?");
        g_natType = t >= 0 && t < 4 ? names[t] : "?";
    });
}

static void EOS_CALL OnUserCreated(const EOS_Connect_CreateUserCallbackInfo *i) {
    if (i->ResultCode == EOS_Success) {
        OnLoggedIn(i->LocalUserId);
    } else {
        Log("EOS create user failed: %s", EOS_EResult_ToString(i->ResultCode));
        g_loginError = EOS_EResult_ToString(i->ResultCode);
        g_loginBusy = false;
        g_nextLogin = Now() + NextLoginRetry();
    }
}

static void EOS_CALL OnConnectLogin(const EOS_Connect_LoginCallbackInfo *i) {
    if (i->ResultCode == EOS_Success) {
        OnLoggedIn(i->LocalUserId);
    } else if (i->ResultCode == EOS_InvalidUser && i->ContinuanceToken) {
        EOS_Connect_CreateUserOptions o{};
        o.ApiVersion = EOS_CONNECT_CREATEUSER_API_LATEST;
        o.ContinuanceToken = i->ContinuanceToken;
        EOS_Connect_CreateUser(g_connect, &o, nullptr, OnUserCreated);
    } else {
        Log("EOS login failed: %s (retrying in 30s)", EOS_EResult_ToString(i->ResultCode));
        g_loginError = EOS_EResult_ToString(i->ResultCode);
        g_loginBusy = false;
        g_nextLogin = Now() + NextLoginRetry();
    }
}

static void StartConnectLogin() {
    g_loginBusy = true;
    EOS_Connect_Credentials cr{};
    cr.ApiVersion = EOS_CONNECT_CREDENTIALS_API_LATEST;
    EOS_Connect_UserLoginInfo ui{};
    ui.ApiVersion = EOS_CONNECT_USERLOGININFO_API_LATEST;
    std::string display = g_name.substr(0, 32);
    ui.DisplayName = display.c_str();
    EOS_Connect_LoginOptions o{};
    o.ApiVersion = EOS_CONNECT_LOGIN_API_LATEST;
    o.Credentials = &cr;
    cr.Type = EOS_EExternalCredentialType::EOS_ECT_DEVICEID_ACCESS_TOKEN;
    cr.Token = nullptr;
    o.UserLoginInfo = &ui;  // required for device id logins
    EOS_Connect_Login(g_connect, &o, nullptr, OnConnectLogin);
}

static void StartDeviceLogin();

static void EOS_CALL OnDeviceIdCreated(const EOS_Connect_CreateDeviceIdCallbackInfo *i) {
    if (i->ResultCode != EOS_Success && i->ResultCode != EOS_DuplicateNotAllowed) {
        Log("EOS device id failed: %s (retrying in 30s)", EOS_EResult_ToString(i->ResultCode));
        g_loginError = EOS_EResult_ToString(i->ResultCode);
        g_loginBusy = false;
        g_nextLogin = Now() + NextLoginRetry();
        return;
    }
    StartConnectLogin();
}

static void StartDeviceLogin() {
    g_loginBusy = true;
    EOS_Connect_CreateDeviceIdOptions o{};
    o.ApiVersion = EOS_CONNECT_CREATEDEVICEID_API_LATEST;
    o.DeviceModel = "enderlink";
    EOS_Connect_CreateDeviceId(g_connect, &o, nullptr, OnDeviceIdCreated);
}

static void StartLogin() {
    if (CfgInt("debug_new_device", 0) && !g_self) {
        // test only: a fresh device identity so two processes on one PC get different ProductUserIds
        g_loginBusy = true;
        EOS_Connect_DeleteDeviceIdOptions o{EOS_CONNECT_DELETEDEVICEID_API_LATEST};
        EOS_Connect_DeleteDeviceId(g_connect, &o, nullptr,
                                   [](const EOS_Connect_DeleteDeviceIdCallbackInfo *) { StartDeviceLogin(); });
    } else {
        StartDeviceLogin();
    }
}

static void EOS_CALL OnAuthExpiring(const EOS_Connect_AuthExpirationCallbackInfo *) {
    LogFile("EOS auth expiring, refreshing");
    if (!g_loginBusy) StartConnectLogin();
}

static void EOS_CALL OnEosLog(const EOS_LogMessage *m) {
    LogFile("[eos] %s: %s", m->Category, m->Message);
}

// ---------------------------------------------------------------------------------------------
// pump
// ---------------------------------------------------------------------------------------------

static bool InitEos() {
    EOS_InitializeOptions io{};
    io.ApiVersion = EOS_INITIALIZE_API_LATEST;
    io.ProductName = "enderlink";
    io.ProductVersion = "1.0";
    EOS_EResult r = EOS_Initialize(&io);
    if (r != EOS_Success && r != EOS_AlreadyConfigured) {
        Log("EOS_Initialize failed: %s", EOS_EResult_ToString(r));
        g_loginError = std::string("init ") + EOS_EResult_ToString(r);
        return false;
    }
    EOS_Logging_SetCallback(OnEosLog);
    EOS_Logging_SetLogLevel(EOS_ELogCategory::EOS_LC_ALL_CATEGORIES, EOS_ELogLevel::EOS_LOG_Warning);

    std::string cache = Cfg("workdir", ".") + "/eos-cache";
    MakeDir(cache);
    std::string pid = Cfg("product_id"), sid = Cfg("sandbox_id"), did = Cfg("deployment_id"), cid = Cfg("client_id"),
                csec = Cfg("client_secret");
    if (pid.empty() || sid.empty() || did.empty() || cid.empty() || csec.empty()) {
        Log("EOS credentials missing (eos.properties in the jar or ENDERLINK_* env)");
        g_loginError = "jar has no EOS credentials";
        return false;
    }
    EOS_Platform_Options po{};
    po.ApiVersion = EOS_PLATFORM_OPTIONS_API_LATEST;
    po.ProductId = pid.c_str();
    po.SandboxId = sid.c_str();
    po.DeploymentId = did.c_str();
    po.ClientCredentials.ClientId = cid.c_str();
    po.ClientCredentials.ClientSecret = csec.c_str();
    po.bIsServer = EOS_FALSE;
    po.CacheDirectory = cache.c_str();
    // never let the Epic overlay inject into Minecraft's renderer (we draw our own)
    po.Flags = EOS_PF_DISABLE_OVERLAY;
    g_plat = EOS_Platform_Create(&po);
    if (!g_plat) {
        Log("EOS_Platform_Create failed (check credentials)");
        g_loginError = "platform create failed";
        return false;
    }
    g_connect = EOS_Platform_GetConnectInterface(g_plat);
    g_p2p = EOS_Platform_GetP2PInterface(g_plat);
    g_lobby = EOS_Platform_GetLobbyInterface(g_plat);
    g_sock.ApiVersion = EOS_P2P_SOCKETID_API_LATEST;
    strncpy(g_sock.SocketName, kSocketName, sizeof g_sock.SocketName - 1);
    EOS_Connect_AddNotifyAuthExpirationOptions ao{EOS_CONNECT_ADDNOTIFYAUTHEXPIRATION_API_LATEST};
    EOS_Connect_AddNotifyAuthExpiration(g_connect, &ao, nullptr, OnAuthExpiring);
    return true;
}

// Snapshot for the in-game overlay as "key\tvalue" lines; pushed to Java only when it changes.
static void KickPeer(const std::string &peer, const char *why) {
    std::vector<std::shared_ptr<Tunnel>> ts;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        for (auto &kv : g_tunnels)
            if (kv.second->hostSide && kv.first.first == peer) ts.push_back(kv.second);
    }
    for (auto &t : ts) {
        Reject(t->peerId, (uint8_t)(t->ch | 0x80), why);
        CloseTunnel(t, why, false);
    }
}

static void RunCommand(const std::string &cmd) {
    size_t sp = cmd.find(' ');
    std::string verb = cmd.substr(0, sp), arg = sp == std::string::npos ? "" : cmd.substr(sp + 1);
    if (verb == "identity") {
        // "identity NAME UUID": the signed-in profile, read from the game (launchers may hide --username/--uuid)
        size_t s2 = arg.find(' ');
        std::string n = arg.substr(0, s2), u = s2 == std::string::npos ? "" : SafeUuid(arg.substr(s2 + 1));
        bool ok = !n.empty() && n.size() <= 16;
        for (char c : n)
            if (!isalnum((unsigned char)c) && c != '_') ok = false;
        if (ok && (n != g_name || u != g_uuid)) {
            g_name = n;
            if (!u.empty()) g_uuid = u;
            Log("identity from game: %s", g_name.c_str());
            if (!g_lobbyId.empty()) UpdateLobbyAttributes(g_lobbyMotd);
        }
    } else if (verb == "join") {
        size_t s2 = arg.find(' ');
        AddCode(arg.substr(0, s2), "overlay", true, s2 == std::string::npos ? "" : arg.substr(s2 + 1));
    } else if (verb == "pw") {
        g_roomPassword = NormalizeCode(arg).substr(0, 16);
        if (!g_lobbyId.empty()) UpdateLobbyAttributes(g_lobbyMotd);
        Log("room password %s", g_roomPassword.empty() ? "cleared" : "set");
        CallEvent("info", g_roomPassword.empty() ? "\u5df2\u6e05\u9664\u623f\u95f4\u5bc6\u7801" : "\u5df2\u8bbe\u7f6e\u623f\u95f4\u5bc6\u7801",
                  g_roomPassword.empty() ? "\u77e5\u9053\u623f\u95f4\u53f7\u7684\u4eba\u90fd\u80fd\u52a0\u5165" : "\u65b0\u73a9\u5bb6\u9700\u8981\u8f93\u5165\u5bc6\u7801 " + g_roomPassword);
    } else if (verb == "lock") {
        g_locked = arg == "1";
        Log("room %s", g_locked ? "locked" : "unlocked");
        CallEvent("info", g_locked ? "\u623f\u95f4\u5df2\u9501\u5b9a" : "\u623f\u95f4\u5df2\u89e3\u9501",
                  g_locked ? "\u4e0d\u518d\u63a5\u53d7\u65b0\u73a9\u5bb6\uff0c\u5df2\u5728\u623f\u95f4\u91cc\u7684\u4e0d\u53d7\u5f71\u54cd" : "\u53c8\u53ef\u4ee5\u52a0\u5165\u4e86");
    } else if (verb == "newcode") {
        g_roomCode = NewRoomCode();
        if (!g_lobbyId.empty()) UpdateLobbyAttributes(g_lobbyMotd);
        if (g_hosting) WriteRoomFile(PrettyCode(g_roomCode) + "\n" + g_lobbyMotd + "\n");
        Log("new room code %s", PrettyCode(g_roomCode).c_str());
        CallEvent("room", "\u623f\u95f4\u53f7\u5df2\u66f4\u6362  " + PrettyCode(g_roomCode), "\u65e7\u7684\u623f\u95f4\u53f7\u4e0d\u80fd\u518d\u7528\u4e86");
    } else if (verb == "kick" || verb == "ban") {
        std::string name = g_peerNames.count(arg) ? g_peerNames[arg] : arg.substr(0, 8);
        if (verb == "ban") g_banned[arg] = name;
        KickPeer(arg, verb == "ban" ? "banned" : "kicked");
        Log("%s %s (%s)", verb.c_str(), name.c_str(), arg.substr(0, 8).c_str());
        CallEvent("info", (verb == "ban" ? "\u5df2\u5c01\u7981 " : "\u5df2\u8e22\u51fa ") + name,
                  verb == "ban" ? "\u5728\u7ba1\u7406\u9875\u53ef\u4ee5\u89e3\u5c01" : "\u5bf9\u65b9\u8fd8\u80fd\u91cd\u65b0\u52a0\u5165\uff0c\u4e0d\u60f3\u8ba9\u4ed6\u56de\u6765\u5c31\u5c01\u7981");
    } else if (verb == "unban") {
        std::string name = g_banned.count(arg) ? g_banned[arg] : arg.substr(0, 8);
        g_banned.erase(arg);
        CallEvent("info", "\u5df2\u89e3\u5c01 " + name, "");
    }
}

static void RunQueuedCommands() {
    for (;;) {
        std::string c;
        {
            std::lock_guard<std::mutex> lk(g_mx);
            if (g_commands.empty()) return;
            c = g_commands.front();
            g_commands.pop_front();
        }
        RunCommand(c);
    }
}

static void PushState() {
    std::string s;
    auto line = [&](const std::string &k, const std::string &v) { s += k + "\t" + v + "\n"; };
    line("status", g_loggedIn ? "online" : g_loginError.empty() ? "connecting" : "error");
    line("version", kVersion);
    if (!g_loggedIn && g_loginStart > 0) line("waited", std::to_string((int)(Now() - g_loginStart)));
    if (!g_loginError.empty() && !g_loggedIn) line("error", g_loginError);
    line("name", g_name);
    line("nat", g_natType);
    line("hosting", g_hosting ? "1" : "0");
    std::string motd;
    std::map<std::string, std::string> players;  // peer -> name
    std::vector<std::string> worlds;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        motd = g_hostMotd;
        for (auto &kv : g_tunnels)
            if (kv.second->hostSide) {
                auto pn = g_peerNames.find(kv.first.first);  // the name from the Login Start packet wins
                players[kv.first.first] = pn != g_peerNames.end() ? pn->second : kv.second->name;
            }
        for (auto &kv : g_worlds) {
            auto &w = kv.second;
            worlds.push_back(PrettyCode(w->code) + "\t" + w->hostName + "\t" + w->motd + "\t" +
                             (w->resolved ? "1" : "0") + "\t" + w->source);
        }
    }
    if (g_hosting) {
        line("code", PrettyCode(g_roomCode));
        line("motd", motd);
        line("password", g_roomPassword);
        line("locked", g_locked ? "1" : "0");
    }
    for (auto &p : players)
        line("player", p.second + "\t" + (g_routes.count(p.first) ? g_routes[p.first] : "") + "\t" + p.first + "\t" +
                           PeerUuid(p.first));
    for (auto &b : g_banned) line("banned", b.first + "\t" + b.second + "\t" + PeerUuid(b.first));
    {
        std::lock_guard<std::mutex> lk(g_mx);
        auto it = g_worlds.find(g_lastJoin);
        if (it != g_worlds.end())
            line("joining", PrettyCode(it->first) + "\t" +
                                (!it->second->resolved ? "searching" : it->second->usable() ? "found" : "version") + "\t" +
                                (it->second->needPw ? "1" : "0") + "\t" + it->second->hostName + "\t" +
                                it->second->hostVersion);
    }
    for (auto &w : worlds) line("world", w);
    if (s == g_lastState) return;
    g_lastState = s;
    if (JNIEnv *env = Env()) {
        jstring js = JStr(env, s);
        env->CallStaticVoidMethod(g_bridgeCls, g_midState, js);
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(js);
    }
}

static void PumpThread() {
    TimerResolutionBegin();
    if (!InitEos()) {
        // show the failure in the overlay instead of "connecting" forever
        if (g_loginError.empty()) g_loginError = "init failed (see bridge.log)";
        PushState();
        TimerResolutionEnd();
        return;
    }
    double nextAnnounce = 0, nextHost = 0, nextJoinPoll = 0, lastActivity = 0;
    std::string fixedCode = NormalizeCode(Cfg("room_code"));
    g_roomCode = fixedCode.size() >= 4 ? fixedCode : NewRoomCode();
    g_roomPassword = NormalizeCode(Cfg("room_password")).substr(0, 16);
    for (auto &c : std::vector<std::string>{Cfg("join")}) {
        size_t pos = 0;
        while (pos <= c.size()) {
            size_t e = c.find_first_of(",; ", pos);
            if (e == std::string::npos) e = c.size();
            if (e > pos) AddCode(c.substr(pos, e - pos), "config", false);
            pos = e + 1;
        }
    }
    while (g_running) {
        EOS_Platform_Tick(g_plat);
        double now = Now();
        if (!g_loggedIn) {
            if (g_loginStart == 0) g_loginStart = now;
            if (!g_loginBusy && now >= g_nextLogin) StartLogin();
            if (now >= nextJoinPoll) {
                PushState();
                nextJoinPoll = now + 0.5;
            }
            SleepUs(5000);
            continue;
        }
        uint64_t before = EosOutQueued();
        ReceivePackets();
        DrainTunnels();
        if (now >= nextHost) {
            UpdateHosting();
            RefreshWorlds();
            nextHost = now + 1.0;
        }
        RunQueuedCommands();
        if (now >= nextJoinPoll) {
            PollJoinRequests();
            PushState();
            nextJoinPoll = now + 0.5;
        }
        if (now >= nextAnnounce) {
            AnnounceWorlds();
            nextAnnounce = now + 1.5;
        }
        bool busy;
        {
            std::lock_guard<std::mutex> lk(g_mx);
            busy = !g_tunnels.empty();
        }
        if (busy && (before || EosOutQueued())) lastActivity = now;
        SleepUs(busy && now - lastActivity < 0.5 ? 200 : busy ? 1000 : 5000);
    }
    // shutdown: drop the lobby so friends stop seeing it, then release EOS
    DestroyLobby();
    for (int i = 0; i < 20; i++) {
        EOS_Platform_Tick(g_plat);
        SleepUs(10000);
    }
    EOS_Platform_Release(g_plat);
    EOS_Shutdown();
    TimerResolutionEnd();
}

static bool StartImpl() {
    std::string dir = Cfg("workdir", ".");
    g_baseDir = dir.substr(0, dir.find_last_of("/\\"));  // shared across versions: room.txt, join.request
    g_logFile = fopen((dir + "/bridge.log").c_str(), "a");
    PlatformInit();
    g_name = Cfg("name", "Player");
    g_uuid = SafeUuid(Cfg("uuid"));

    g_lanListenSock = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
    BOOL one = TRUE;
    setsockopt(g_lanListenSock, SOL_SOCKET, SO_REUSEADDR, (const char *)&one, sizeof one);
#ifdef SO_REUSEPORT
    setsockopt(g_lanListenSock, SOL_SOCKET, SO_REUSEPORT, (const char *)&one, sizeof one);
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

    g_announceSock = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
    mc_ttl_t ttl = 0;
    setsockopt(g_announceSock, IPPROTO_IP, IP_MULTICAST_TTL, (const char *)&ttl, sizeof ttl);
    mc_loop_t loop = 1;
    setsockopt(g_announceSock, IPPROTO_IP, IP_MULTICAST_LOOP, (const char *)&loop, sizeof loop);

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
    if (g_pumpThread.joinable()) g_pumpThread.join();
    if (g_lanThread.joinable()) g_lanThread.join();
    if (g_lanListenSock != INVALID_SOCKET) closesocket(g_lanListenSock);
}

}  // extern "C"
