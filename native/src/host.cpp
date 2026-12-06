// enderlink-bridge: host side: the world opened to LAN, the EOS lobby.
//
// The mod sends "host <port> <world name>" about once a second while the player's world is open to LAN
// (or "unhost" when it no longer is). The room closes a few seconds after the last report.

#include "bridge.h"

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
    if (!g_uuid.empty()) add("hid", g_uuid);  // the host's head on the friends' "found" toast
    add("ver", kVersion);
    add("pv", kProtocol);  // wire protocol (version.h)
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
            g_hostPort = fixed;
            g_hostMotd = Cfg("host_motd", "Dedicated server");
            g_hostLastSeen = Now();
        }
        port = g_hostPort;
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
        Log("world closed, room %s closed", PrettyCode(g_roomCode).c_str());
    }
}
