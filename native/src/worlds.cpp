// mc_eos_bridge: client side: rooms by code, announced to the game as LAN worlds.

#include "bridge.h"

// ---------------------------------------------------------------------------------------------
// client side: worlds by room code, announced as LAN worlds
// ---------------------------------------------------------------------------------------------

// The vanilla LAN title is already "<host> - <world>": don't put the host name in front a second time.
std::string WorldTitle(const RemoteWorld &w) {
    if (w.motd.compare(0, w.hostName.size() + 3, w.hostName + " - ") == 0) return w.motd;
    return w.hostName + " - " + w.motd;
}

bool IsFromThisMachine(SOCKET accepted) {
    sockaddr_storage peer{}, self{};
    socklen_t pl = sizeof peer, sl = sizeof self;
    getpeername(accepted, (sockaddr *)&peer, &pl);
    getsockname(accepted, (sockaddr *)&self, &sl);
    if (peer.ss_family == AF_INET6 && self.ss_family == AF_INET6) {  // dual-stack listen socket
        const in6_addr &p6 = ((sockaddr_in6 *)&peer)->sin6_addr;
        const in6_addr &s6 = ((sockaddr_in6 *)&self)->sin6_addr;
        static const unsigned char mapped[12] = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff};
        if (memcmp(p6.s6_addr, mapped, 12) == 0) {  // IPv4 client on the dual-stack socket
            if (p6.s6_addr[12] == 127) return true;
            return memcmp(p6.s6_addr, s6.s6_addr, 16) == 0;
        }
        static const in6_addr loop6 = IN6ADDR_LOOPBACK_INIT;
        if (memcmp(&p6, &loop6, sizeof p6) == 0) return true;
        return memcmp(&p6, &s6, sizeof p6) == 0;  // the game connecting to our own (link-local) address
    }
    if (peer.ss_family != AF_INET) return false;
    auto *pa = (sockaddr_in *)&peer;
    auto *sa = (sockaddr_in *)&self;
    if ((ntohl(pa->sin_addr.s_addr) >> 24) == 127) return true;
    return pa->sin_addr.s_addr == sa->sin_addr.s_addr;
}

// Listens on every address, IPv4 and IPv6 (NeoForge connects to the IPv6 source of the announcement).
// Falls back to IPv4 only where there is no IPv6. Returns INVALID_SOCKET on failure, else the port in *port.
static SOCKET ListenAny(int *port) {
    SOCKET s = socket(AF_INET6, SOCK_STREAM, IPPROTO_TCP);
    if (s != INVALID_SOCKET) {
        int off = 0;
        setsockopt(s, IPPROTO_IPV6, IPV6_V6ONLY, (const char *)&off, sizeof off);
        sockaddr_in6 a{};
        a.sin6_family = AF_INET6;
        a.sin6_addr = in6addr_any;
        socklen_t alen = sizeof a;
        if (bind(s, (sockaddr *)&a, sizeof a) == 0 && listen(s, 16) == 0 &&
            getsockname(s, (sockaddr *)&a, &alen) == 0) {
            *port = ntohs(a.sin6_port);
            return s;
        }
        closesocket(s);
    }
    s = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (s == INVALID_SOCKET) return s;
    sockaddr_in a{};
    a.sin_family = AF_INET;
    a.sin_addr.s_addr = htonl(INADDR_ANY);  // LAN entries use the sender interface address
    socklen_t alen = sizeof a;
    if (bind(s, (sockaddr *)&a, sizeof a) != 0 || listen(s, 16) != 0 || getsockname(s, (sockaddr *)&a, &alen) != 0) {
        closesocket(s);
        return INVALID_SOCKET;
    }
    *port = ntohs(a.sin_port);
    return s;
}

void AcceptThread(std::shared_ptr<RemoteWorld> w) {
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

void AddCode(const std::string &rawCode, const std::string &source, bool autoJoin,
                    const std::string &password) {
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
    int port = 0;
    SOCKET s = ListenAny(&port);
    if (s == INVALID_SOCKET) return;
    w->listenSock = s;
    w->port = port;
    g_worlds[code] = w;
    std::thread(AcceptThread, w).detach();
    Log("looking up room %s (%s)", PrettyCode(code).c_str(), source.c_str());
}

void RemoveWorld(const std::string &code) {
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

std::string LobbyAttr(EOS_HLobbyDetails d, const char *key) {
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

void EOS_CALL OnSearchDone(const EOS_LobbySearch_FindCallbackInfo *info) {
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
                    int voicePort = atoi(LobbyAttr(d, "vc").c_str());
                    std::string ver = LobbyAttr(d, "ver").substr(0, 16);  // empty = host older than 0.1.0
                    std::string pv = LobbyAttr(d, "pv").substr(0, 8);    // empty = host without a protocol
                    bool join = false;
                    {
                        std::lock_guard<std::mutex> lk(g_mx);
                        if (!w->resolved && !Compatible(ver, pv)) {
                            Log("found room %s from %s, but it runs EnderLink %s (we run %s)", PrettyCode(w->code).c_str(),
                                host.c_str(), ver.empty() ? "<0.1.0" : ver.c_str(), kVersion);
                            std::string body = Msg("version.mismatch.toast",
                                                   {ver.empty() ? std::string("@version.old") : "v" + ver,
                                                    std::string("v") + kVersion});
                            std::thread([body] { CallEvent("error", Msg("version.mismatch"), body); }).detach();
                        } else if (!w->resolved) {
                            Log("found room %s: %s - %s", PrettyCode(w->code).c_str(), host.c_str(), motd.c_str());
                            std::string title = Msg("room.of", {host});
                            std::string body = motd + " · " + PrettyCode(w->code);
                            std::string kind = "found;" + hid;
                            std::thread([kind, title, body] { CallEvent(kind.c_str(), title, body); }).detach();
                        }
                        w->hostVersion = ver;
                        w->hostProtocol = pv;
                        w->hostPuid = ownerStr;
                        w->hostId = EOS_ProductUserId_FromString(ownerStr.c_str());
                        w->motd = motd.empty() ? "Minecraft" : motd;
                        w->hostName = host.empty() ? "?" : host;
                        w->hostUuid = hid;
                        w->resolved = true;
                        w->misses = 0;
                        w->lastSeen = Now();
                        w->needPw = needPw;
                        w->voicePort = voicePort > 0 && voicePort < 65536 ? voicePort : 0;
                        join = w->autoJoin && w->usable();
                        w->autoJoin = false;
                        if (join && needPw && w->password.empty()) {
                            join = false;  // don't start a connection that will be refused
                            std::thread([] {
                                CallEvent("error", Msg("reject.needpw"), Msg("reject.password.body"));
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

void StartSearch(const std::shared_ptr<RemoteWorld> &w) {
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

void RefreshWorlds() {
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

void AnnounceWorlds() {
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
    sockaddr_in6 dst6{};
    dst6.sin6_family = AF_INET6;
    inet_pton(AF_INET6, kLanGroup6, &dst6.sin6_addr);
    dst6.sin6_port = htons(kLanPort);
    for (auto &e : list) {
        std::string pkt = "[MOTD]\xC2\xA7" "d[EOS]\xC2\xA7r " + e.first + "[/MOTD][AD]" + std::to_string(e.second) + "[/AD]";
        sendto(g_announceSock, pkt.data(), (int)pkt.size(), 0, (sockaddr *)&dst, sizeof dst);
        // NeoForge on IPv6 only listens here, and connects to the packet's IPv6 source: the listen socket is dual-stack
        if (g_announceSock6 != INVALID_SOCKET)
            sendto(g_announceSock6, pkt.data(), (int)pkt.size(), 0, (sockaddr *)&dst6, sizeof dst6);
    }
}

// any tool can drop "CODE [PASSWORD]" lines here while the game runs.
void PollJoinRequests() {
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
