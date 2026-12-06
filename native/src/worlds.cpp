// enderlink-bridge: client side: rooms by code, each with a local TCP listener the game connects to.

#include "bridge.h"

// The vanilla LAN title (Java edition hosts) is already "<host> - <world>": don't put the host name in front twice.
std::string WorldTitle(const RemoteWorld &w) {
    if (w.motd.compare(0, w.hostName.size() + 3, w.hostName + " - ") == 0) return w.motd;
    return w.hostName + " - " + w.motd;
}

bool IsFromThisMachine(SOCKET accepted) {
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
            std::thread([w] { CallJoinRequested(w->port, WorldTitle(*w), w->hostUuid); }).detach();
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
    a.sin_addr.s_addr = htonl(INADDR_ANY);  // the LAN list connects to the announcement's sender address;
    // AcceptThread still takes only connections from this PC (IsFromThisMachine)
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
                                hid = SafeUuid(LobbyAttr(d, "hid"));  // the host's Minecraft UUID, for its head
                    bool needPw = LobbyAttr(d, "pw") == "1";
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
                        w->hostUuid = hid;
                        w->hostPuid = ownerStr;
                        w->hostId = EOS_ProductUserId_FromString(ownerStr.c_str());
                        w->motd = motd.empty() ? "Sunrise" : motd;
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
                                CallEvent("error", Msg("reject.needpw"), Msg("reject.password.body"));
                            }).detach();
                        }
                    }
                    if (join) CallJoinRequested(w->port, WorldTitle(*w), w->hostUuid);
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

// Rooms found by code show in the game's Multiplayer screen as LAN worlds. The game connects to the
// announcement's sender address (this PC's LAN address) and the room's port; the listener takes only local peers.
// UTF-8 -> Latin-1, one byte per character; *lossless is false when a character is past U+00FF (or the text is not
// UTF-8): it is written as '?'.
std::string ToLatin1(const std::string &utf8, bool *lossless) {
    std::string out;
    *lossless = true;
    for (size_t i = 0; i < utf8.size();) {
        unsigned char c = (unsigned char)utf8[i];
        int n = c < 0x80 ? 1 : (c >> 5) == 6 ? 2 : (c >> 4) == 14 ? 3 : (c >> 3) == 30 ? 4 : 0;
        uint32_t cp = n == 1 ? c : n == 2 ? (c & 0x1f) : n == 3 ? (c & 0x0f) : (c & 0x07);
        bool ok = n > 0 && i + n <= utf8.size();
        for (int k = 1; ok && k < n; k++) {
            unsigned char d = (unsigned char)utf8[i + k];
            if ((d & 0xc0) != 0x80) ok = false;
            cp = (cp << 6) | (d & 0x3f);
        }
        if (ok && cp <= 0xff) {
            out.push_back((char)cp);
        } else {
            out.push_back('?');
            *lossless = false;
        }
        i += ok ? n : 1;
    }
    return out;
}

// The text of a room's entry in Multiplayer > LAN worlds. Sunrise reads LAN announcements as Latin-1, so a world name
// with characters past U+00FF (Chinese, say) can't be shown there: the entry then reads "<host> - <room code>" (player
// names are ASCII). The toasts and the F9 panel, which the mod draws, show the real name.
std::string LanTitle(const RemoteWorld &w) {
    bool ok;
    std::string t = ToLatin1(WorldTitle(w), &ok);
    return ok ? t : ToLatin1(w.hostName + " - " + PrettyCode(w.code), &ok);
}

void AnnounceWorlds() {
    if (g_announceSock == INVALID_SOCKET) return;
    std::vector<std::pair<std::string, int>> list;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        for (auto &kv : g_worlds)
            if (kv.second->usable()) list.push_back({LanTitle(*kv.second), kv.second->port});
    }
    sockaddr_in dst{};
    dst.sin_family = AF_INET;
    inet_pton(AF_INET, kLanGroup, &dst.sin_addr);
    dst.sin_port = htons(kLanPort);
    for (auto &e : list) {
        // plain Latin-1 text (LanTitle): a UTF-8 colour code would show as "Â"
        std::string pkt = "[MOTD][EnderLink] " + e.first + "[/MOTD][AD]" + std::to_string(e.second) + "[/AD]";
        sendto(g_announceSock, pkt.data(), (int)pkt.size(), 0, (sockaddr *)&dst, sizeof dst);
    }
}
