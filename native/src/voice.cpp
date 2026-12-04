// mc_eos_bridge: Simple Voice Chat support - its UDP audio relayed over EOS P2P.
//
// The voice chat mod does not use the Minecraft connection for audio: the server opens its own UDP socket
// (an integrated server picks a random port) and tells every player that port; the player's client then
// sends UDP to <the address it connected to Minecraft with>:<that port>. For a friend that address is the
// local EnderLink listener, so:
//
//   host  : the VoicechatSocketImpl#open hook reports the port ("voiceport N" command), published as the
//           lobby attribute "vc". Datagrams from a peer with an accepted tunnel are sent to 127.0.0.1:N from
//           a per-peer loopback socket (the voice server tells players apart by source address).
//   client: while a tunnel to the host is open, listens on UDP <any>:N and relays what the local voice chat
//           client sends; replies go back to the last local sender.
//
// EOS channel 0 (client -> host) / 0x80 (host -> client), unreliable unordered: late audio is useless.
// The relay map is only touched on the pump thread; one reader thread per relay socket.

#include "bridge.h"

int g_voicePort = 0;

namespace {

const uint8_t kVoiceCh = 0;
const uint32_t kFragData = kPayload - 4;  // 'v' header: id u16, index u8, count u8
const size_t kVoiceQueueMax = 512;        // datagrams; voice is ~50/s, more means EOS is stuck
const double kVoiceGrace = 10.0;          // client: keep the socket across a quick reconnect

struct VoiceRelay {
    std::string peer;
    EOS_ProductUserId peerId = nullptr;
    bool hostSide = false;
    SOCKET sock = INVALID_SOCKET;  // owned (and closed) by the reader thread
    int port = 0;                  // client: the port we listen on; host: the voice server port
    std::mutex mx;
    std::deque<std::string> q;  // local datagrams waiting for the pump
    sockaddr_in game{};         // client: the local voice chat client (guarded by mx)
    bool haveGame = false;
    std::atomic<bool> closed{false};
    double lastTunnel = 0;
    uint16_t nextFragId = 0;
    std::map<uint16_t, std::vector<std::string>> frags;  // reassembly, pump thread
    std::deque<uint16_t> fragOrder;
    long long up = 0, down = 0;
};

typedef std::pair<std::string, bool> RelayKey;  // (peer, hostSide)
std::map<RelayKey, std::shared_ptr<VoiceRelay>> s_relays;
std::map<std::string, int> s_bindFailed;  // client: peer -> port we could not listen on (log once)
double s_nextMaintain = 0;

// A datagram from another machine must not be able to take over the return path.
bool IsThisMachine(const sockaddr_in &a) {
    if ((ntohl(a.sin_addr.s_addr) >> 24) == 127) return true;
    SOCKET s = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
    if (s == INVALID_SOCKET) return false;
    bool local = false;
    if (connect(s, (const sockaddr *)&a, sizeof a) == 0) {
        sockaddr_in self{};
        socklen_t sl = sizeof self;
        if (getsockname(s, (sockaddr *)&self, &sl) == 0) local = self.sin_addr.s_addr == a.sin_addr.s_addr;
    }
    closesocket(s);
    return local;
}

void VoiceReader(std::shared_ptr<VoiceRelay> r) {
    std::vector<char> buf(65536);
    while (!r->closed && g_running) {
        if (PollOne(r->sock, 250) <= 0) continue;
        sockaddr_in from{};
        socklen_t fl = sizeof from;
        int n = (int)recvfrom(r->sock, buf.data(), (int)buf.size(), 0, (sockaddr *)&from, &fl);
        if (n <= 0) continue;  // e.g. WSAECONNRESET: an ICMP "port unreachable" for an earlier send
        if (!r->hostSide) {
            if (from.sin_family != AF_INET) continue;
            bool same = r->haveGame && r->game.sin_addr.s_addr == from.sin_addr.s_addr &&
                        r->game.sin_port == from.sin_port;  // only this thread writes game
            if (!same) {
                if (!IsThisMachine(from)) continue;
                std::lock_guard<std::mutex> lk(r->mx);
                r->game = from;
                r->haveGame = true;
            }
        }
        std::lock_guard<std::mutex> lk(r->mx);
        if (r->q.size() >= kVoiceQueueMax) r->q.pop_front();
        r->q.emplace_back(buf.data(), (size_t)n);
    }
    closesocket(r->sock);
}

void CloseRelay(const std::shared_ptr<VoiceRelay> &r, const char *why) {
    if (r->closed.exchange(true)) return;
    Log("voice relay closed: %s %s (%s) up=%lld down=%lld", r->hostSide ? "player" : "host", r->peer.substr(0, 8).c_str(),
        why, r->up, r->down);
}

std::shared_ptr<VoiceRelay> StartRelay(const std::string &peer, bool hostSide, int port) {
    SOCKET s = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
    if (s == INVALID_SOCKET) return nullptr;
    sockaddr_in a{};
    a.sin_family = AF_INET;
    if (hostSide) {
        // per-player source port on loopback, "connected" to our own voice server
        a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        sockaddr_in dst = a;
        dst.sin_port = htons((unsigned short)port);
        if (bind(s, (sockaddr *)&a, sizeof a) != 0 || connect(s, (sockaddr *)&dst, sizeof dst) != 0) {
            Log("voice relay for %s: socket setup failed (%d)", peer.substr(0, 8).c_str(), NetError());
            closesocket(s);
            return nullptr;
        }
    } else {
        // the voice chat client sends to whatever address the game connected to (127.0.0.1 or a LAN IP)
        a.sin_addr.s_addr = htonl(INADDR_ANY);
        a.sin_port = htons((unsigned short)port);
        if (bind(s, (sockaddr *)&a, sizeof a) != 0) {
            if (s_bindFailed[peer] != port)
                Log("voice relay: UDP port %d is in use on this PC (%d), voice chat to this room will not work", port,
                    NetError());
            s_bindFailed[peer] = port;
            closesocket(s);
            return nullptr;
        }
    }
    auto r = std::make_shared<VoiceRelay>();
    r->peer = peer;
    r->peerId = EOS_ProductUserId_FromString(peer.c_str());
    r->hostSide = hostSide;
    r->sock = s;
    r->port = port;
    r->lastTunnel = Now();
    s_relays[{peer, hostSide}] = r;
    s_bindFailed.erase(peer);
    std::thread(VoiceReader, r).detach();
    Log("voice relay open: %s %s, UDP port %d", hostSide ? "player" : "host", peer.substr(0, 8).c_str(), port);
    return r;
}

// Has `peer` an open tunnel of this side? (host side: an admitted player; client: we are connected to it)
bool HasTunnel(const std::string &peer, bool hostSide) {
    std::lock_guard<std::mutex> lk(g_mx);
    for (auto it = g_tunnels.lower_bound({peer, 0}); it != g_tunnels.end() && it->first.first == peer; ++it)
        if (it->second->hostSide == hostSide && !it->second->closing) return true;
    return false;
}

void Deliver(const std::shared_ptr<VoiceRelay> &r, const char *data, size_t n) {
    if (r->hostSide) {
        send(r->sock, data, (int)n, MC_SEND_FLAGS);
    } else {
        sockaddr_in to;
        {
            std::lock_guard<std::mutex> lk(r->mx);
            if (!r->haveGame) return;  // the voice chat client always speaks first (authentication)
            to = r->game;
        }
        sendto(r->sock, data, (int)n, 0, (sockaddr *)&to, sizeof to);
    }
    r->down += (long long)n;
}

void SendDatagram(const std::shared_ptr<VoiceRelay> &r, const std::string &d) {
    uint8_t ch = r->hostSide ? (uint8_t)(kVoiceCh | 0x80) : kVoiceCh;
    const auto rel = EOS_EPacketReliability::EOS_PR_UnreliableUnordered;
    r->up += (long long)d.size();
    if (d.size() <= kPayload) {
        SendPacket(r->peerId, ch, 'V', d.data(), (uint32_t)d.size(), rel);
        return;
    }
    size_t count = (d.size() + kFragData - 1) / kFragData;
    if (count > 255) return;
    uint16_t id = r->nextFragId++;
    char pkt[EOS_P2P_MAX_PACKET_SIZE];
    for (size_t i = 0; i < count; i++) {
        size_t off = i * kFragData, len = std::min<size_t>(kFragData, d.size() - off);
        pkt[0] = (char)(id >> 8);
        pkt[1] = (char)(id & 0xff);
        pkt[2] = (char)i;
        pkt[3] = (char)count;
        memcpy(pkt + 4, d.data() + off, len);
        SendPacket(r->peerId, ch, 'v', pkt, (uint32_t)(len + 4), rel);
    }
}

}  // namespace

// Pump thread ("voiceport N" from the VoicechatSocketImpl hook, or the voice_port config).
void SetVoicePort(int port) {
    if (int fixed = (int)CfgInt("voice_port", 0)) port = fixed;
    if (port == g_voicePort) return;
    Log("voice chat server on UDP port %d", port);
    g_voicePort = port;
    for (auto &kv : s_relays)
        if (kv.first.second) CloseRelay(kv.second, "voice server moved");
    if (!g_lobbyId.empty()) UpdateLobbyAttributes(g_lobbyMotd);
}

// Pump thread: a 'V' / 'v' packet arrived on channel 0 (from a player) or 0x80 (from the host we joined).
void ReceiveVoice(EOS_ProductUserId, const std::string &peer, uint8_t channel, char type, const char *data,
                  uint32_t n) {
    bool hostSide = !(channel & 0x80);
    std::shared_ptr<VoiceRelay> r;
    auto it = s_relays.find({peer, hostSide});
    if (it != s_relays.end() && !it->second->closed) r = it->second;
    if (hostSide) {
        // only admitted players may reach our voice server; kicked / banned players lose voice at once
        if (!g_hosting || g_voicePort <= 0 || !HasTunnel(peer, true)) return;
        if (!r) r = StartRelay(peer, true, g_voicePort);
    }
    if (!r) return;
    if (type == 'V') {
        Deliver(r, data, n);
        return;
    }
    if (type != 'v' || n < 4) return;
    uint16_t id = (uint16_t)(((uint8_t)data[0] << 8) | (uint8_t)data[1]);
    uint8_t idx = (uint8_t)data[2], count = (uint8_t)data[3];
    if (count == 0 || idx >= count) return;
    auto &parts = r->frags[id];
    if (parts.empty()) {
        parts.resize(count);
        r->fragOrder.push_back(id);
        while (r->fragOrder.size() > 8) {  // lost fragments: forget the oldest partial datagrams
            r->frags.erase(r->fragOrder.front());
            r->fragOrder.pop_front();
        }
    }
    if (parts.size() != count) return;
    parts[idx].assign(data + 4, n - 4);
    for (auto &p : parts)
        if (p.empty()) return;
    std::string whole;
    for (auto &p : parts) whole += p;
    r->frags.erase(id);
    r->fragOrder.erase(std::remove(r->fragOrder.begin(), r->fragOrder.end(), id), r->fragOrder.end());
    Deliver(r, whole.data(), whole.size());
}

// Pump thread: open / close relays as tunnels come and go, and send queued local datagrams.
void PumpVoice() {
    double now = Now();
    if (now >= s_nextMaintain) {
        s_nextMaintain = now + 0.5;
        // client: a relay per room we are connected to whose host runs a voice chat server
        std::vector<std::pair<std::string, int>> wanted;
        {
            std::lock_guard<std::mutex> lk(g_mx);
            for (auto &kv : g_worlds) {
                auto &w = kv.second;
                if (w->usable() && w->voicePort > 0 && !w->hostPuid.empty()) wanted.push_back({w->hostPuid, w->voicePort});
            }
        }
        // test only: listen on another port, so a host and a client on one PC can exercise the relay
        int listenOverride = (int)CfgInt("debug_voice_listen", 0);
        for (auto &wv : wanted) {
            if (listenOverride > 0 && listenOverride < 65536) wv.second = listenOverride;
            if (!HasTunnel(wv.first, false)) continue;
            auto it = s_relays.find({wv.first, false});
            if (it != s_relays.end() && it->second->port != wv.second) CloseRelay(it->second, "host voice port changed");
            if (it == s_relays.end() || it->second->closed) {
                if (s_bindFailed.count(wv.first) && s_bindFailed[wv.first] == wv.second) continue;
                StartRelay(wv.first, false, wv.second);
            }
        }
        for (auto &kv : s_relays) {
            auto &r = kv.second;
            if (r->closed) continue;
            if (HasTunnel(r->peer, r->hostSide)) r->lastTunnel = now;
            else if (now - r->lastTunnel > (r->hostSide ? 2.0 : kVoiceGrace)) CloseRelay(r, "no connection");
            if (r->hostSide && (!g_hosting || r->port != g_voicePort)) CloseRelay(r, "not hosting");
        }
        for (auto it = s_relays.begin(); it != s_relays.end();)
            it = it->second->closed ? s_relays.erase(it) : std::next(it);
    }
    for (auto &kv : s_relays) {
        auto &r = kv.second;
        if (r->closed) continue;
        for (;;) {
            std::string d;
            {
                std::lock_guard<std::mutex> lk(r->mx);
                if (r->q.empty()) break;
                d.swap(r->q.front());
                r->q.pop_front();
            }
            SendDatagram(r, d);
        }
    }
}

void CloseAllVoice() {
    for (auto &kv : s_relays) CloseRelay(kv.second, "shutdown");
    s_relays.clear();
}
