// enderlink-bridge: anonymous EOS Connect login, P2P connection notifications.

#include "bridge.h"

// ---------------------------------------------------------------------------------------------
// login: anonymous EOS Connect device id -> ProductUserId (needed for P2P + lobbies)
// ---------------------------------------------------------------------------------------------


void EOS_CALL OnPeerRequest(const EOS_P2P_OnIncomingConnectionRequestInfo *i) {
    // the room code is checked per tunnel ('O' packet); accept the transport so the check can happen
    if (!g_hosting) return;
    EOS_P2P_AcceptConnectionOptions o{};
    o.ApiVersion = EOS_P2P_ACCEPTCONNECTION_API_LATEST;
    o.LocalUserId = g_self;
    o.RemoteUserId = i->RemoteUserId;
    o.SocketId = &g_sock;
    EOS_P2P_AcceptConnection(g_p2p, &o);
}

void EOS_CALL OnPeerEstablished(const EOS_P2P_OnPeerConnectionEstablishedInfo *i) {
    const char *route = i->NetworkType == EOS_ENetworkConnectionType::EOS_NCT_DirectConnection   ? "DIRECT"
                        : i->NetworkType == EOS_ENetworkConnectionType::EOS_NCT_RelayedConnection ? "RELAYED"
                                                                                                  : "NONE";
    g_routes[PuidStr(i->RemoteUserId)] = route[0] == 'D' ? "direct" : route[0] == 'R' ? "relay" : "unknown";  // overlay translates
    Log("p2p connected: %s route=%s%s", PuidStr(i->RemoteUserId).substr(0, 8).c_str(), route,
        i->ConnectionType == EOS_EConnectionEstablishedType::EOS_CET_Reconnection ? " (reconnect)" : "");
}

void EOS_CALL OnPeerClosed(const EOS_P2P_OnRemoteConnectionClosedInfo *i) {
    std::string peer = PuidStr(i->RemoteUserId);
    std::vector<std::shared_ptr<Tunnel>> dead;
    {
        std::lock_guard<std::mutex> lk(g_mx);
        for (auto &kv : g_tunnels)
            if (kv.first.first == peer) dead.push_back(kv.second);
    }
    for (auto &t : dead) CloseTunnel(t, "p2p connection closed", false);
    if (!dead.empty()) Log("p2p closed: %s reason=%d", peer.substr(0, 8).c_str(), (int)i->Reason);
}

void OnLoggedIn(EOS_ProductUserId id) {
    bool first = !g_self;
    g_self = id;
    g_selfStr = PuidStr(id);
    g_loggedIn = true;
    g_loginBusy = false;
    g_loginFails = 0;
    Log("eos ok: %s (%s), %s", g_name.c_str(), g_selfStr.substr(0, 8).c_str(),
        "anonymous (room codes)");
    if (!first) return;

    EOS_P2P_SetRelayControlOptions rc{EOS_P2P_SETRELAYCONTROL_API_LATEST, EOS_ERelayControl::EOS_RC_AllowRelays};
    EOS_P2P_SetRelayControl(g_p2p, &rc);
    EOS_P2P_SetPacketQueueSizeOptions qs{};
    qs.ApiVersion = EOS_P2P_SETPACKETQUEUESIZE_API_LATEST;
    qs.IncomingPacketQueueMaxSizeBytes = 64u << 20;
    qs.OutgoingPacketQueueMaxSizeBytes = 64u << 20;
    EOS_P2P_SetPacketQueueSize(g_p2p, &qs);

    EOS_P2P_AddNotifyPeerConnectionRequestOptions ro{};
    ro.ApiVersion = EOS_P2P_ADDNOTIFYPEERCONNECTIONREQUEST_API_LATEST;
    ro.LocalUserId = g_self;
    ro.SocketId = &g_sock;
    EOS_P2P_AddNotifyPeerConnectionRequest(g_p2p, &ro, nullptr, OnPeerRequest);
    EOS_P2P_AddNotifyPeerConnectionEstablishedOptions eo{};
    eo.ApiVersion = EOS_P2P_ADDNOTIFYPEERCONNECTIONESTABLISHED_API_LATEST;
    eo.LocalUserId = g_self;
    eo.SocketId = &g_sock;
    EOS_P2P_AddNotifyPeerConnectionEstablished(g_p2p, &eo, nullptr, OnPeerEstablished);
    EOS_P2P_AddNotifyPeerConnectionClosedOptions co{};
    co.ApiVersion = EOS_P2P_ADDNOTIFYPEERCONNECTIONCLOSED_API_LATEST;
    co.LocalUserId = g_self;
    co.SocketId = &g_sock;
    EOS_P2P_AddNotifyPeerConnectionClosed(g_p2p, &co, nullptr, OnPeerClosed);

    EOS_P2P_QueryNATTypeOptions no{EOS_P2P_QUERYNATTYPE_API_LATEST};
    EOS_P2P_QueryNATType(g_p2p, &no, nullptr, [](const EOS_P2P_OnQueryNATTypeCompleteInfo *i) {
        static const char *names[] = {"Unknown", "Open", "Moderate", "Strict"};
        int t = (int)i->NATType;
        Log("NAT type: %s", t >= 0 && t < 4 ? names[t] : "?");
        g_natType = t >= 0 && t < 4 ? names[t] : "?";
    });
}

void EOS_CALL OnUserCreated(const EOS_Connect_CreateUserCallbackInfo *i) {
    if (i->ResultCode == EOS_Success) {
        OnLoggedIn(i->LocalUserId);
    } else {
        Log("EOS create user failed: %s", EOS_EResult_ToString(i->ResultCode));
        g_loginError = EOS_EResult_ToString(i->ResultCode);
        g_loginBusy = false;
        g_nextLogin = Now() + NextLoginRetry();
    }
}

void EOS_CALL OnConnectLogin(const EOS_Connect_LoginCallbackInfo *i) {
    if (i->ResultCode == EOS_Success) {
        OnLoggedIn(i->LocalUserId);
    } else if (i->ResultCode == EOS_InvalidUser && i->ContinuanceToken) {
        EOS_Connect_CreateUserOptions o{};
        o.ApiVersion = EOS_CONNECT_CREATEUSER_API_LATEST;
        o.ContinuanceToken = i->ContinuanceToken;
        EOS_Connect_CreateUser(g_connect, &o, nullptr, OnUserCreated);
    } else {
        Log("EOS login failed: %s (retrying in 30s)", EOS_EResult_ToString(i->ResultCode));
        g_loginError = EOS_EResult_ToString(i->ResultCode);
        g_loginBusy = false;
        g_nextLogin = Now() + NextLoginRetry();
    }
}

void StartConnectLogin() {
    g_loginBusy = true;
    EOS_Connect_Credentials cr{};
    cr.ApiVersion = EOS_CONNECT_CREDENTIALS_API_LATEST;
    EOS_Connect_UserLoginInfo ui{};
    ui.ApiVersion = EOS_CONNECT_USERLOGININFO_API_LATEST;
    std::string display = g_name.substr(0, 32);
    ui.DisplayName = display.c_str();
    EOS_Connect_LoginOptions o{};
    o.ApiVersion = EOS_CONNECT_LOGIN_API_LATEST;
    o.Credentials = &cr;
    cr.Type = EOS_EExternalCredentialType::EOS_ECT_DEVICEID_ACCESS_TOKEN;
    cr.Token = nullptr;
    o.UserLoginInfo = &ui;  // required for device id logins
    EOS_Connect_Login(g_connect, &o, nullptr, OnConnectLogin);
}


void EOS_CALL OnDeviceIdCreated(const EOS_Connect_CreateDeviceIdCallbackInfo *i) {
    if (i->ResultCode != EOS_Success && i->ResultCode != EOS_DuplicateNotAllowed) {
        Log("EOS device id failed: %s (retrying in 30s)", EOS_EResult_ToString(i->ResultCode));
        g_loginError = EOS_EResult_ToString(i->ResultCode);
        g_loginBusy = false;
        g_nextLogin = Now() + NextLoginRetry();
        return;
    }
    StartConnectLogin();
}

void StartDeviceLogin() {
    g_loginBusy = true;
    EOS_Connect_CreateDeviceIdOptions o{};
    o.ApiVersion = EOS_CONNECT_CREATEDEVICEID_API_LATEST;
    o.DeviceModel = "enderlink";
    EOS_Connect_CreateDeviceId(g_connect, &o, nullptr, OnDeviceIdCreated);
}

void StartLogin() {
    if (CfgInt("debug_new_device", 0) && !g_self) {
        // test only: a fresh device identity so two processes on one PC get different ProductUserIds
        g_loginBusy = true;
        EOS_Connect_DeleteDeviceIdOptions o{EOS_CONNECT_DELETEDEVICEID_API_LATEST};
        EOS_Connect_DeleteDeviceId(g_connect, &o, nullptr,
                                   [](const EOS_Connect_DeleteDeviceIdCallbackInfo *) { StartDeviceLogin(); });
    } else {
        StartDeviceLogin();
    }
}

void EOS_CALL OnAuthExpiring(const EOS_Connect_AuthExpirationCallbackInfo *) {
    LogFile("EOS auth expiring, refreshing");
    if (!g_loginBusy) StartConnectLogin();
}

void EOS_CALL OnEosLog(const EOS_LogMessage *m) {
    LogFile("[eos] %s: %s", m->Category, m->Message);
}
