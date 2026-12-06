// enderlink-bridge: config, logging, output to the game, shared state, small helpers.

#include "bridge.h"

#ifdef _WIN32
void MakeDir(const std::string &p) { _mkdir(p.c_str()); }
#else
void MakeDir(const std::string &p) { mkdir(p.c_str(), 0755); }
#endif

// ---------------------------------------------------------------------------------------------
// config / logging / output to the game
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

static std::mutex g_outMx;
static std::string Escape(const std::string &s) {
    std::string o;
    o.reserve(s.size());
    for (char c : s) {
        if (c == '\\') o += "\\\\";
        else if (c == '\n') o += "\\n";
        else if (c == '\t') o += "\\t";
        else if (c == '\r') continue;
        else o.push_back(c);
    }
    return o;
}
void Emit(char type, std::initializer_list<std::string> fields) {
    std::string line(1, type);
    for (const std::string &f : fields) line += "\t" + Escape(f);
    line += "\n";
    std::lock_guard<std::mutex> lk(g_outMx);
    fwrite(line.data(), 1, line.size(), stdout);
    fflush(stdout);
}

std::mutex g_logMx;
FILE *g_logFile;

void LogImpl(bool toGame, const char *fmt, va_list ap) {
    char buf[2048];
    vsnprintf(buf, sizeof buf, fmt, ap);
    {
        std::lock_guard<std::mutex> lk(g_logMx);
        if (g_logFile) {
            fprintf(g_logFile, "%s %s\n", Timestamp().c_str(), buf);
            fflush(g_logFile);
        }
    }
    if (toGame) Emit('L', {buf});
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

// a room was found after the player asked to join it: the game connects to 127.0.0.1:<port>
void CallJoinRequested(int port, const std::string &title, const std::string &hostUuid) {
    if (!CfgInt("auto_join", 1)) return;
    Emit('J', {std::to_string(port), title, hostUuid});
}

std::string Msg(const char *key, std::initializer_list<std::string> args) {
    std::string s = std::string("@") + key;
    for (const std::string &a : args) s += '\x1f' + a;
    return s;
}

// In-game toast (kind = room|join|leave|found|error|info); title/body come from Msg()
void CallEvent(const char *kind, const std::string &title, const std::string &body) { Emit('E', {kind, title, body}); }

// ---------------------------------------------------------------------------------------------
// state
// ---------------------------------------------------------------------------------------------

std::atomic<bool> g_running{false};
std::mutex g_mx;  // guards g_tunnels, g_worlds, host fields
std::map<TunnelKey, std::shared_ptr<Tunnel>> g_tunnels;
std::map<std::string, std::shared_ptr<RemoteWorld>> g_worlds;  // by code
int g_hostPort = 0;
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
std::map<std::string, std::string> g_peerUuids;  // puid -> Minecraft UUID, for the player's head
std::string g_uuid;
// 32 hex digits, dashes allowed (as the Java edition build checks them); anything else is dropped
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
std::set<std::string> g_announced;               // peers that got a "joined" toast (guarded by g_mx)

std::map<std::string, double> g_rejectToast;  // reason -> last toast time (client side)
std::string g_lastJoin;                     // last room code the player asked to join
// overlay commands are queued here (they arrive on the game's thread; EOS lives on the pump thread)
std::deque<std::string> g_commands;  // guarded by g_mx

std::thread g_pumpThread;
SOCKET g_announceSock = INVALID_SOCKET;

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
std::string CodeHash(const std::string &code) {
    return Sha256Hex("enderlink-room:" + NormalizeCode(code)).substr(0, 32);
}

std::string NewRoomCode() {
    static const char *alpha = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";  // no 0/O/1/I/L
    std::random_device rd;
    std::string c;
    for (int i = 0; i < 8; i++) c.push_back(alpha[rd() % 31]);
    return c;
}

// Stable per player: 127.<64..191>.x.y from the ProductUserId: different per player so the host's log and IP bans
// tell players apart.
uint32_t PeerLoopbackFor(const std::string &puid) {
    std::string h = Sha256Hex("enderlink-peer:" + puid);
    uint32_t v = (uint32_t)strtoul(h.substr(0, 8).c_str(), nullptr, 16);
    uint32_t b1 = 64 + ((v >> 16) & 0x7f), b2 = (v >> 8) & 0xff, b3 = 1 + (v & 0xff) % 254;
    return (127u << 24) | (b1 << 16) | (b2 << 8) | b3;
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

bool SendPacket(EOS_ProductUserId to, uint8_t channel, char type, const char *data, uint32_t len) {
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

uint64_t EosOutQueued() {
    EOS_P2P_GetPacketQueueInfoOptions o{EOS_P2P_GETPACKETQUEUEINFO_API_LATEST};
    EOS_P2P_PacketQueueInfo q{};
    if (EOS_P2P_GetPacketQueueInfo(g_p2p, &o, &q) != EOS_Success) return 0;
    return q.OutgoingPacketQueueCurrentSizeBytes;
}
