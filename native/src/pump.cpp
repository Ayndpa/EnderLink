// mc_eos_bridge: EOS init, overlay commands, state for the overlay, the pump thread, start.

#include "bridge.h"

// ---------------------------------------------------------------------------------------------
// pump
// ---------------------------------------------------------------------------------------------

bool InitEos() {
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
void KickPeer(const std::string &peer, const char *why) {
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

void RunCommand(const std::string &cmd) {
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
    } else if (verb == "voiceport") {
        int port = atoi(arg.c_str());
        if (port > 0 && port < 65536) SetVoicePort(port);
    } else if (verb == "join") {
        size_t s2 = arg.find(' ');
        AddCode(arg.substr(0, s2), "overlay", true, s2 == std::string::npos ? "" : arg.substr(s2 + 1));
    } else if (verb == "pw") {
        g_roomPassword = NormalizeCode(arg).substr(0, 16);
        if (!g_lobbyId.empty()) UpdateLobbyAttributes(g_lobbyMotd);
        Log("room password %s", g_roomPassword.empty() ? "cleared" : "set");
        if (g_roomPassword.empty()) CallEvent("info", Msg("pw.cleared"), Msg("pw.cleared.body"));
        else CallEvent("info", Msg("pw.set"), Msg("pw.set.body", {g_roomPassword}));
    } else if (verb == "lock") {
        g_locked = arg == "1";
        Log("room %s", g_locked ? "locked" : "unlocked");
        CallEvent("info", Msg(g_locked ? "lock.on" : "lock.off"), Msg(g_locked ? "lock.on.body" : "lock.off.body"));
    } else if (verb == "newcode") {
        g_roomCode = NewRoomCode();
        if (!g_lobbyId.empty()) UpdateLobbyAttributes(g_lobbyMotd);
        if (g_hosting) WriteRoomFile(PrettyCode(g_roomCode) + "\n" + g_lobbyMotd + "\n");
        Log("new room code %s", PrettyCode(g_roomCode).c_str());
        CallEvent("room", Msg("code.changed", {PrettyCode(g_roomCode)}), Msg("code.changed.body"));
    } else if (verb == "kick" || verb == "ban") {
        std::string name = g_peerNames.count(arg) ? g_peerNames[arg] : arg.substr(0, 8);
        if (verb == "ban") g_banned[arg] = name;
        KickPeer(arg, verb == "ban" ? "banned" : "kicked");
        Log("%s %s (%s)", verb.c_str(), name.c_str(), arg.substr(0, 8).c_str());
        CallEvent("info", Msg(verb == "ban" ? "player.banned" : "player.kicked", {name}),
                  Msg(verb == "ban" ? "player.banned.body" : "player.kicked.body"));
    } else if (verb == "unban") {
        std::string name = g_banned.count(arg) ? g_banned[arg] : arg.substr(0, 8);
        g_banned.erase(arg);
        CallEvent("info", Msg("player.unbanned", {name}), "");
    }
}

void RunQueuedCommands() {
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

void PushState() {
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
    std::string connected;  // the room this game is playing in (a client tunnel is open)
    {
        std::lock_guard<std::mutex> lk(g_mx);
        motd = g_hostMotd;
        for (auto &kv : g_tunnels)
            if (kv.second->hostSide) {
                auto pn = g_peerNames.find(kv.first.first);  // the name from the Login Start packet wins
                players[kv.first.first] = pn != g_peerNames.end() ? pn->second : kv.second->name;
            }
        for (auto &kv : g_tunnels) {
            if (kv.second->hostSide || !connected.empty()) continue;
            auto w = g_worlds.find(kv.second->code);
            if (w == g_worlds.end()) continue;
            auto r = g_routes.find(kv.second->peer);
            connected = PrettyCode(w->first) + "\t" + w->second->hostName + "\t" + w->second->motd + "\t" +
                        (r != g_routes.end() ? r->second : "") + "\t" + w->second->hostUuid;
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
    if (!connected.empty()) line("connected", connected);
    if (s == g_lastState) return;
    g_lastState = s;
    if (JNIEnv *env = Env()) {
        jstring js = JStr(env, s);
        env->CallStaticVoidMethod(g_bridgeCls, g_midState, js);
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(js);
    }
}

void PumpThread() {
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
    if (CfgInt("voice_port", 0) > 0) SetVoicePort(0);  // fixed port, e.g. a dedicated server's (host_port)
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
        PumpVoice();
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
    CloseAllVoice();
    DestroyLobby();
    for (int i = 0; i < 20; i++) {
        EOS_Platform_Tick(g_plat);
        SleepUs(10000);
    }
    EOS_Platform_Release(g_plat);
    EOS_Shutdown();
    TimerResolutionEnd();
}

bool StartImpl() {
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

    g_announceSock6 = socket(AF_INET6, SOCK_DGRAM, IPPROTO_UDP);  // none without IPv6: then IPv4 only
    if (g_announceSock6 != INVALID_SOCKET) {
        int hops = 0;  // like the IPv4 TTL 0: only this machine
        setsockopt(g_announceSock6, IPPROTO_IPV6, IPV6_MULTICAST_HOPS, (const char *)&hops, sizeof hops);
        unsigned int loop6 = 1;
        setsockopt(g_announceSock6, IPPROTO_IPV6, IPV6_MULTICAST_LOOP, (const char *)&loop6, sizeof loop6);
    }

    g_running = true;
    g_pumpExited = false;
    g_pumpThread = std::thread([] {
        PumpThread();
        g_pumpExited = true;
    });
    g_lanThread = std::thread(LanListenThread);
    return true;
}
