// mc_eos_bridge: host side: our own LAN world, the EOS lobby.

#include "bridge.h"

// ---------------------------------------------------------------------------------------------
// host side: LAN world detection, lobby, presence
// ---------------------------------------------------------------------------------------------

// "[MOTD]motd[/MOTD][AD]port[/AD]": the game's "Open to LAN" announcement, from the multicast socket or
// in-process from the DatagramSocket#send hook (multicast loopback is unreliable on macOS: Local Network
// permission, VPN / TUN routes).
void HandleLanAnnounce(const std::string &s) {
    auto m0 = s.find("[MOTD]"), m1 = s.find("[/MOTD]");
    auto a0 = s.find("[AD]"), a1 = s.find("[/AD]");
    if (m0 == std::string::npos || m1 == std::string::npos || a0 == std::string::npos || a1 == std::string::npos ||
        m1 < m0 || a1 < a0)
        return;
    int port = atoi(s.substr(a0 + 4, a1 - a0 - 4).c_str());
    std::lock_guard<std::mutex> lk(g_mx);
    if (!g_boundPorts.count(port)) return;  // not a world of THIS game instance
    if (g_hostLanPort != port) Log("own LAN world seen on port %d", port);
    g_hostLanPort = port;
    g_hostMotd = s.substr(m0 + 6, m1 - m0 - 6);
    g_hostLastSeen = Now();
}

void LanListenThread() {
    char buf[1500];
    while (g_running) {
        int n = (int)recvfrom(g_lanListenSock, buf, sizeof buf - 1, 0, nullptr, nullptr);  // 1s timeout
        if (n <= 0) continue;
        HandleLanAnnounce(std::string(buf, n));
    }
}

void WriteRoomFile(const std::string &content) {
    std::ofstream f(g_baseDir + "/room.txt", std::ios::trunc);
    f << content;
}

void UpdateLobbyAttributes(const std::string &motd) {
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
    add("pv", kProtocol);  // wire protocol (version.h)
    add("pw", g_roomPassword.empty() ? "0" : "1");  // only whether one is needed, never the password
    add("vc", std::to_string(g_voicePort));         // Simple Voice Chat UDP port, 0 = none (voice.cpp)
    EOS_Lobby_UpdateLobbyOptions uo{};
    uo.ApiVersion = EOS_LOBBY_UPDATELOBBY_API_LATEST;
    uo.LobbyModificationHandle = m;
    EOS_Lobby_UpdateLobby(g_lobby, &uo, nullptr, [](const EOS_Lobby_UpdateLobbyCallbackInfo *i) {
        if (i->ResultCode != EOS_Success) Log("lobby update failed: %s", EOS_EResult_ToString(i->ResultCode));
    });
    EOS_LobbyModification_Release(m);
    g_lobbyMotd = motd;
}

void EOS_CALL OnLobbyCreated(const EOS_Lobby_CreateLobbyCallbackInfo *i) {
    g_lobbyBusy = false;
    if (i->ResultCode != EOS_Success) {
        Log("create lobby failed: %s", EOS_EResult_ToString(i->ResultCode));
        CallEvent("error", Msg("room.create_failed"), EOS_EResult_ToString(i->ResultCode));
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
    CallEvent("room", Msg("room.created", {PrettyCode(g_roomCode)}), Msg("room.created.body"));
}

void DestroyLobby() {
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

void UpdateHosting() {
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
