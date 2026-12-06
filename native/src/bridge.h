// Shared declarations of mc_eos_bridge, split by area into core / tunnel / worlds / host / login / pump / jni.cpp.
//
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
// Wire format (EOS P2P socket "enderlink", reliable ordered, one channel per TCP connection), shared with the
// Sunrise (sunrise branch) and Horizon (horizon branch) builds: see kProtocol in version.h.
//   channel 1..127  : client -> host,   channel | 0x80 : host -> client (same tunnel)
//   byte 0 = 'O' open (payload: room code \n player name \n room password \n MC UUID \n version \n protocol)
//            | 'D' data | 'C' close
//            'R' rejected / kicked by the host (payload: reason: code, banned, locked, needpw, badpw, kicked)
//   channel 0 / 0x80 (unreliable unordered): Simple Voice Chat UDP datagrams, client -> host / host -> client
//            'V' one whole datagram | 'v' fragment (payload: id u16, index u8, count u8, data)

#pragma once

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
#else
#include <sys/stat.h>
#endif


#include "version.h"

// ---------------------------------------------------------------- constants
static const char *const kLanGroup = "224.0.2.60";
// NeoForge listens (and announces) on this group instead when the machine has IPv6 (DualStackUtils)
static const char *const kLanGroup6 = "FF75:230::60";
static const int kLanPort = 4445;
static const int kChunk = 64 * 1024;
static const uint32_t kPayload = EOS_P2P_MAX_PACKET_SIZE - 1;  // 1 byte header
static const size_t kTunnelQueueMax = 8u << 20;                // reader waits above this
static const uint64_t kEosOutMax = 4u << 20;                   // stop draining above this
static const char *const kSocketName = "enderlink";
static const char *const kBucket = "enderlink:1";

// ---------------------------------------------------------------- types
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
struct RemoteWorld {
    std::string code, source, motd, hostName, hostPuid, password, hostVersion, hostProtocol, hostUuid;
    EOS_ProductUserId hostId = nullptr;
    bool needPw = false;
    int voicePort = 0;  // the host's Simple Voice Chat UDP port (lobby attribute "vc"), 0 = none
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
extern JavaVM *g_vm;
extern jclass g_bridgeCls;
extern jmethodID g_midLog, g_midPeerMapped, g_midPeerUnmapped, g_midJoin, g_midState, g_midEvent;
extern std::atomic<bool> g_jvmAlive;
extern std::mutex g_logMx;
extern FILE *g_logFile;
extern std::atomic<bool> g_running;
extern std::atomic<bool> g_pumpExited;  // PumpThread returned (nativeStop waits for it, bounded)
extern std::mutex g_mx;
extern std::map<TunnelKey, std::shared_ptr<Tunnel>> g_tunnels;
extern std::map<std::string, std::shared_ptr<RemoteWorld>> g_worlds;
extern std::set<int> g_boundPorts;
extern int g_hostLanPort;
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
extern std::map<std::string, std::string> g_peerUuids;
extern std::string g_uuid;
extern std::set<std::string> g_announced;
extern std::map<std::string, double> g_rejectToast;
extern std::string g_lastJoin;
extern std::deque<std::string> g_commands;
extern SOCKET g_announceSock;
extern SOCKET g_announceSock6;
extern SOCKET g_lanListenSock;
extern std::thread g_pumpThread, g_lanThread;

// ---------------------------------------------------------------- functions
void MakeDir(const std::string &p);
std::string Cfg(const char *key, const char *def = "");
long long CfgInt(const char *key, long long def);
JNIEnv *Env();
jstring JStr(JNIEnv *env, const std::string &s);
void LogImpl(bool toJava, const char *fmt, va_list ap);
void Log(const char *fmt, ...);
void LogFile(const char *fmt, ...);
double Now();
void CallPeerMapped(int port, const std::string &ip, const std::string &desc);
void CallPeerUnmapped(int port);
void CallJoinRequested(int port, const std::string &title);
void CallEvent(const char *kind, const std::string &title, const std::string &body);
// Toast text is translated on the Java side: "@key" + ""-separated args (an arg may itself be "@key").
// An empty key gives "". Keys live in java/overlay/enderlink/overlay/lang/*.java.
std::string Msg(const char *key, std::initializer_list<std::string> args = {});
double NextLoginRetry();
std::string SafeUuid(const std::string &u);
std::string PeerUuid(const std::string &peer);
std::string PuidStr(EOS_ProductUserId id);
std::string NormalizeCode(std::string s);
std::string PrettyCode(const std::string &c);
std::string CodeHash(const std::string &code);
std::string NewRoomCode();
std::string PeerAddressFor(const std::string &puid);
void TuneTcp(SOCKET s);
bool SendAll(SOCKET s, const char *p, int n);
bool SendPacket(EOS_ProductUserId to, uint8_t channel, char type, const char *data, uint32_t len,
                EOS_EPacketReliability rel = EOS_EPacketReliability::EOS_PR_ReliableOrdered);
uint64_t EosOutQueued();
TunnelKey KeyOf(const Tunnel &t);
void CloseTunnel(const std::shared_ptr<Tunnel> &t, const char *why, bool sendClose);
void ReaderThread(std::shared_ptr<Tunnel> t);
void DrainTunnels();
std::shared_ptr<Tunnel> FindTunnel(const TunnelKey &k);
void Reject(EOS_ProductUserId to, uint8_t channel, const char *reason);
void OpenHostTunnel(EOS_ProductUserId from, const std::string &peer, uint8_t ch, const std::string &payload);
bool ReadVarInt(const std::string &b, size_t &i, int &out);
void AnnounceJoin(const std::shared_ptr<Tunnel> &t);
void SniffLogin(const std::shared_ptr<Tunnel> &t, const char *data, size_t n);
void ReceivePackets();
std::string WorldTitle(const RemoteWorld &w);
bool IsFromThisMachine(SOCKET accepted);
void AcceptThread(std::shared_ptr<RemoteWorld> w);
void AddCode(const std::string &rawCode, const std::string &source, bool autoJoin,
                    const std::string &password = "");
void RemoveWorld(const std::string &code);
std::string LobbyAttr(EOS_HLobbyDetails d, const char *key);
void EOS_CALL OnSearchDone(const EOS_LobbySearch_FindCallbackInfo *info);
void StartSearch(const std::shared_ptr<RemoteWorld> &w);
void RefreshWorlds();
void AnnounceWorlds();
void PollJoinRequests();
void LanListenThread();
void HandleLanAnnounce(const std::string &s);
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
// voice.cpp: Simple Voice Chat UDP relay
extern int g_voicePort;  // our own voice chat server's UDP port (pump thread), 0 = none
void SetVoicePort(int port);
void ReceiveVoice(EOS_ProductUserId from, const std::string &peer, uint8_t channel, char type, const char *data,
                  uint32_t n);
void PumpVoice();
void CloseAllVoice();
void PumpThread();
bool StartImpl();
