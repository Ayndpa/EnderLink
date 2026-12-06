// Shared declarations of enderlink-bridge, split by area into core / tunnel / worlds / host / login / pump / main.cpp.
//
// enderlink-bridge.exe - Epic Online Services P2P <-> local TCP tunnel for Horizon (Minecraft 26.3 in Rust) worlds.
//
// It is a separate process: a Horizon .hmod may not carry executables or DLLs, and the EOS SDK is a DLL. The native
// mod (mod/src, Rust) starts it and talks to it over stdin / stdout (main.cpp); setup.exe installs it.
//
// Host  : the mod reports the world's Open to LAN port ("host <port> <world>"); we create an EOS lobby whose only
//         searchable attribute is SHA-256(room code) and accept P2P tunnels that present the room code. Each tunnel
//         is forwarded to 127.0.0.1:<port> from a per-player loopback address 127.x.y.z, so the host's log and
//         IP bans tell players apart.
// Client: resolves room codes to the host's ProductUserId and opens a local TCP listener (127.0.0.1) per room;
//         the game joins it as a LAN world (the mod announces it on the LAN discovery group).
//
// Threading: the EOS SDK is not thread-safe, so EVERY EOS call happens on the pump thread.
//            TCP reader threads only queue bytes; the pump drains them into EOS_P2P_SendPacket.
//
// Wire format (EOS P2P socket "enderlink", reliable ordered, one channel per TCP connection), shared with the
// Minecraft Java edition (main branch) and Sunrise (sunrise branch) builds: see kProtocol in version.h.
//   channel 1..127  : client -> host,   channel | 0x80 : host -> client (same tunnel)
//   byte 0 = 'O' open (payload: room code \n player name \n room password \n (MC UUID, empty) \n version \n protocol) | 'D' data
//            'C' close | 'R' rejected / kicked by the host (payload: code, banned, locked, needpw, badpw, kicked, version)

#pragma once

#include "platform.h"
#include "sha256.h"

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
#include <direct.h>
#else
#include <sys/stat.h>
#endif

#include "version.h"

// ---------------------------------------------------------------- constants
static const int kChunk = 64 * 1024;
static const uint32_t kPayload = EOS_P2P_MAX_PACKET_SIZE - 1;  // 1 byte header
static const size_t kTunnelQueueMax = 8u << 20;                // reader waits above this
static const uint64_t kEosOutMax = 4u << 20;                   // stop draining above this
// shared with the Minecraft Java edition and Sunrise builds; Terraria has its own socket, bucket and code hash
static const char *const kSocketName = "enderlink";
static const char *const kBucket = "enderlink:1";
// vanilla LAN discovery: found rooms are announced here so they show in Multiplayer > LAN worlds
static const char *const kLanGroup = "224.0.2.60";
static const int kLanPort = 4445;

// ---------------------------------------------------------------- types
struct Tunnel {
    std::string peer;  // ProductUserId string
    EOS_ProductUserId peerId = nullptr;
    uint8_t ch = 0;  // 1..127 (the client->host channel)
    bool hostSide = false;
    SOCKET sock = INVALID_SOCKET;
    std::string desc, code, name, pass;  // name: the remote player's name (host side); pass: room password (client)
    std::mutex mx;
    std::condition_variable cv;
    std::deque<std::string> outQ;
    size_t outBytes = 0;
    std::atomic<bool> tcpEof{false}, closing{false}, openSent{false};
    std::atomic<long long> up{0}, down{0};
    // host side: the client's first packets carry the player name (Handshake, then Login Start)
    std::string sniff;
    bool sniffDone = false;
    ~Tunnel() {
        if (sock != INVALID_SOCKET) closesocket(sock);
    }
};

typedef std::pair<std::string, int> TunnelKey;  // (peer, ch | 0x80 if host side)
struct RemoteWorld {
    std::string code, source, motd, hostName, hostPuid, password, hostVersion, hostProtocol, hostUuid;
    EOS_ProductUserId hostId = nullptr;
    bool needPw = false;
    SOCKET listenSock = INVALID_SOCKET;
    int port = 0;
    double added = 0, lastSeen = 0, nextSearch = 0;
    int misses = 0;
    bool searching = false, resolved = false, autoJoin = false;
    bool usable() const { return resolved && Compatible(hostVersion, hostProtocol); }  // found and compatible
    std::atomic<bool> closed{false};
};

// ---------------------------------------------------------------- shared state (defined in the .cpp files)
extern std::map<std::string, std::string> g_cfg;
extern std::mutex g_logMx;
extern FILE *g_logFile;
extern std::atomic<bool> g_running;
extern std::mutex g_mx;
extern std::map<TunnelKey, std::shared_ptr<Tunnel>> g_tunnels;
extern std::map<std::string, std::shared_ptr<RemoteWorld>> g_worlds;
extern int g_hostPort;
extern std::string g_hostMotd;
extern double g_hostLastSeen;
extern EOS_HPlatform g_plat;
extern EOS_HConnect g_connect;
extern EOS_HP2P g_p2p;
extern EOS_HLobby g_lobby;
extern EOS_ProductUserId g_self;
extern std::string g_selfStr;
extern EOS_P2P_SocketId g_sock;
extern bool g_loggedIn, g_loginBusy;
extern double g_nextLogin;
extern double g_loginStart;
extern int g_loginFails;
extern std::string g_name;
extern std::string g_roomCode;
extern std::string g_lobbyId;
extern bool g_lobbyBusy, g_hosting;
extern std::string g_lobbyMotd;
extern std::string g_baseDir;
extern std::string g_natType;
extern std::string g_loginError;
extern std::map<std::string, std::string> g_routes;
extern std::string g_lastState;
extern std::string g_roomPassword;
extern bool g_locked;
extern std::map<std::string, std::string> g_banned;
extern std::map<std::string, std::string> g_peerNames;
extern std::map<std::string, std::string> g_peerUuids;  // puid -> Minecraft UUID (Login Start or the client's O packet)
extern std::string g_uuid;                              // our own Minecraft UUID ("identity NAME UUID"), may be empty
std::string SafeUuid(const std::string &u);
std::string PeerUuid(const std::string &peer);
extern std::set<std::string> g_announced;
extern std::map<std::string, double> g_rejectToast;
extern std::string g_lastJoin;
extern std::deque<std::string> g_commands;
extern std::thread g_pumpThread;
extern SOCKET g_announceSock;

// ---------------------------------------------------------------- functions
void MakeDir(const std::string &p);
std::string Cfg(const char *key, const char *def = "");
long long CfgInt(const char *key, long long def);
void LogImpl(bool toGame, const char *fmt, va_list ap);
void Log(const char *fmt, ...);
void LogFile(const char *fmt, ...);
double Now();
// Output to the game (main.cpp): one line per message, fields separated by \t, \ \t \n escaped inside fields.
void Emit(char type, std::initializer_list<std::string> fields);
void CallJoinRequested(int port, const std::string &title, const std::string &hostUuid);
void CallEvent(const char *kind, const std::string &title, const std::string &body);
// Toast text is translated on the game side: "@key" + "\x1f"-separated args (an arg may itself be "@key").
// An empty key gives "". Keys live in the mod's lang.rs.
std::string Msg(const char *key, std::initializer_list<std::string> args = {});
double NextLoginRetry();
std::string PuidStr(EOS_ProductUserId id);
std::string NormalizeCode(std::string s);
std::string PrettyCode(const std::string &c);
std::string CodeHash(const std::string &code);
std::string NewRoomCode();
uint32_t PeerLoopbackFor(const std::string &puid);
void TuneTcp(SOCKET s);
bool SendAll(SOCKET s, const char *p, int n);
bool SendPacket(EOS_ProductUserId to, uint8_t channel, char type, const char *data, uint32_t len);
uint64_t EosOutQueued();
TunnelKey KeyOf(const Tunnel &t);
void CloseTunnel(const std::shared_ptr<Tunnel> &t, const char *why, bool sendClose);
void ReaderThread(std::shared_ptr<Tunnel> t);
void DrainTunnels();
std::shared_ptr<Tunnel> FindTunnel(const TunnelKey &k);
void Reject(EOS_ProductUserId to, uint8_t channel, const char *reason);
void OpenHostTunnel(EOS_ProductUserId from, const std::string &peer, uint8_t ch, const std::string &payload);
void AnnounceJoin(const std::shared_ptr<Tunnel> &t);
bool ReadVarInt(const std::string &b, size_t &i, int &out);
void SniffLogin(const std::shared_ptr<Tunnel> &t, const char *data, size_t n);
void ReceivePackets();
std::string WorldTitle(const RemoteWorld &w);
void AcceptThread(std::shared_ptr<RemoteWorld> w);
void AddCode(const std::string &rawCode, const std::string &source, bool autoJoin, const std::string &password = "");
void RemoveWorld(const std::string &code);
std::string LobbyAttr(EOS_HLobbyDetails d, const char *key);
void EOS_CALL OnSearchDone(const EOS_LobbySearch_FindCallbackInfo *info);
void StartSearch(const std::shared_ptr<RemoteWorld> &w);
void RefreshWorlds();
void AnnounceWorlds();
void PollJoinRequests();
void WriteRoomFile(const std::string &content);
void UpdateLobbyAttributes(const std::string &motd);
void EOS_CALL OnLobbyCreated(const EOS_Lobby_CreateLobbyCallbackInfo *i);
void DestroyLobby();
void UpdateHosting();
void EOS_CALL OnPeerRequest(const EOS_P2P_OnIncomingConnectionRequestInfo *i);
void EOS_CALL OnPeerEstablished(const EOS_P2P_OnPeerConnectionEstablishedInfo *i);
void EOS_CALL OnPeerClosed(const EOS_P2P_OnRemoteConnectionClosedInfo *i);
void OnLoggedIn(EOS_ProductUserId id);
void EOS_CALL OnUserCreated(const EOS_Connect_CreateUserCallbackInfo *i);
void EOS_CALL OnConnectLogin(const EOS_Connect_LoginCallbackInfo *i);
void StartConnectLogin();
void EOS_CALL OnDeviceIdCreated(const EOS_Connect_CreateDeviceIdCallbackInfo *i);
void StartDeviceLogin();
void StartLogin();
void EOS_CALL OnAuthExpiring(const EOS_Connect_AuthExpirationCallbackInfo *);
void EOS_CALL OnEosLog(const EOS_LogMessage *m);
bool InitEos();
void KickPeer(const std::string &peer, const char *why);
void RunCommand(const std::string &cmd);
void RunQueuedCommands();
void PushState();
void PumpThread();
bool StartImpl();
