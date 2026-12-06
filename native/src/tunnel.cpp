// mc_eos_bridge: P2P tunnels <-> local TCP, host-side admission checks, Login Start sniffing.

#include "bridge.h"

// ---------------------------------------------------------------------------------------------
// tunnels
// ---------------------------------------------------------------------------------------------

TunnelKey KeyOf(const Tunnel &t) { return {t.peer, t.hostSide ? (t.ch | 0x80) : t.ch}; }

// Pump thread. Removes the tunnel and closes its TCP side. sendClose: tell the peer.
void CloseTunnel(const std::shared_ptr<Tunnel> &t, const char *why, bool sendClose) {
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
            CallEvent(("leave;" + PeerUuid(t->peer)).c_str(), Msg("player.left", {who}), "");
        }
    }
    Log("tunnel closed: %s (%s) up=%lld down=%lld", t->desc.c_str(), why, (long long)t->up, (long long)t->down);
}

// TCP -> queue (any thread). The pump turns the queue into EOS packets.
void ReaderThread(std::shared_ptr<Tunnel> t) {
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
void DrainTunnels() {
    std::vector<std::shared_ptr<Tunnel>> ts;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        for (auto &kv : g_tunnels) ts.push_back(kv.second);
    }
    for (auto &t : ts) {
        uint8_t channel = t->hostSide ? (uint8_t)(t->ch | 0x80) : t->ch;
        if (!t->hostSide && !t->openSent) {
            // room code, player name, room password, Minecraft UUID, EnderLink version
            std::string open = t->code + "\n" + g_name + "\n" + t->pass + "\n" + g_uuid + "\n" + kVersion + "\n" + kProtocol;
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

std::shared_ptr<Tunnel> FindTunnel(const TunnelKey &k) {
    std::lock_guard<std::mutex> lk(g_mx);
    auto it = g_tunnels.find(k);
    return it == g_tunnels.end() ? nullptr : it->second;
}

// Pump thread: a client opened a tunnel to our world.
void Reject(EOS_ProductUserId to, uint8_t channel, const char *reason) {
    SendPacket(to, channel, 'R', reason, (uint32_t)strlen(reason));
}

void OpenHostTunnel(EOS_ProductUserId from, const std::string &peer, uint8_t ch, const std::string &payload) {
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
    std::string protocol = f.size() > 5 ? f[5].substr(0, 8) : "";  // empty = client without a protocol
    if (name.empty()) name = "Player " + peer.substr(0, 8);
    bool known = false;  // already has a tunnel open (e.g. the game's second connection): lock doesn't apply
    {
        std::lock_guard<std::mutex> lk(g_mx);
        for (auto &kv : g_tunnels)
            if (kv.second->hostSide && kv.first.first == peer) known = true;
    }
    const char *why = !g_hosting || NormalizeCode(code) != g_roomCode ? "code"
                      : !Compatible(version, protocol)                  ? "version"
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

bool ReadVarInt(const std::string &b, size_t &i, int &out) {
    out = 0;
    for (int shift = 0; shift < 35; shift += 7) {
        if (i >= b.size()) return false;
        uint8_t c = (uint8_t)b[i++];
        out |= (c & 0x7F) << shift;
        if (!(c & 0x80)) return true;
    }
    return false;
}

void AnnounceJoin(const std::shared_ptr<Tunnel> &t) {
    bool first;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        first = g_announced.insert(t->peer).second;
    }
    if (first)
        CallEvent(("join;" + PeerUuid(t->peer)).c_str(), Msg("player.joined", {t->name}),
                  g_routes.count(t->peer) ? Msg("player.joined.route", {"@route." + g_routes[t->peer]}) : "");
}

// Host side, client->server bytes: Handshake then Login Start (both sent before compression and encryption).
// The name in Login Start is the one the server uses, whatever launcher or bridge version the player has.
void SniffLogin(const std::shared_ptr<Tunnel> &t, const char *data, size_t n) {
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
        // every login, before the server reads it: the agent's ProfileFix starts looking the account up
        CallEvent(("login;" + uuid).c_str(), name, "");
    }
    AnnounceJoin(t);
}

void ReceivePackets() {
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
        if ((channel & 0x7f) == 0) {  // Simple Voice Chat datagrams (voice.cpp)
            ReceiveVoice(from, peer, channel, type, buf + 1, n - 1);
            continue;
        }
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
                // needpw | badpw | locked | banned | version | kicked | anything else = no such room
                static const char *known[] = {"needpw", "badpw", "locked", "banned", "version", "kicked"};
                std::string k = "notfound";
                for (const char *x : known)
                    if (why == x) k = x;
                std::string title = Msg(("reject." + k).c_str());
                std::string body = k == "needpw" || k == "badpw" ? Msg("reject.password.body")
                                   : k == "version" || k == "locked" ? Msg(("reject." + k + ".body").c_str())
                                                                     : "";
                CallEvent("error", title, body);
            }
        }
    }
}
