//! Texts of the panel and toasts: Simplified Chinese and English. The language follows the game's
//! (`zh_*` gives Chinese, anything else English).
//!
//! The bridge sends keys, not text: `@key\x1farg\x1farg` (an arg may itself be `@key`); see `Msg()` in
//! native/src/core.cpp. Add a language: add a column to `TABLE` and a branch in `Lang::from_code`.

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Lang {
    Zh,
    En,
}

impl Lang {
    pub fn from_code(code: &str) -> Lang {
        if code.to_ascii_lowercase().starts_with("zh") { Lang::Zh } else { Lang::En }
    }

    /// The text of `key` with `{0}`, `{1}`... replaced; the key itself when it has no text.
    pub fn t(self, key: &str, args: &[&str]) -> String {
        let text = TABLE
            .iter()
            .find(|row| row.0 == key)
            .map(|row| match self {
                Lang::Zh => row.1,
                Lang::En => row.2,
            })
            .unwrap_or(key);
        let mut out = text.to_string();
        for (i, a) in args.iter().enumerate() {
            out = out.replace(&format!("{{{i}}}"), a);
        }
        out
    }

    /// A bridge message: `@key\x1farg...` is translated (args starting with `@` too), anything else is shown as is.
    pub fn msg(self, s: &str) -> String {
        let Some(rest) = s.strip_prefix('@') else {
            return s.to_string();
        };
        let mut parts = rest.split('\x1f');
        let key = parts.next().unwrap_or("");
        if key.is_empty() {
            return String::new();
        }
        let args: Vec<String> = parts.map(|a| if a.starts_with('@') { self.msg(a) } else { a.to_string() }).collect();
        let refs: Vec<&str> = args.iter().map(String::as_str).collect();
        self.t(key, &refs)
    }
}

/// key, 简体中文, English
const TABLE: &[(&str, &str, &str)] = &[
    // ---- panel (wording follows the Minecraft Java version)
    ("tab.room", "房间", "Room"),
    ("tab.manage", "管理", "Manage"),
    ("hint.title", "EnderLink v{0} · F9 联机", "EnderLink v{0} · F9"),
    ("status.online", "EOS 已连接", "Connected to EOS"),
    ("status.error", "EOS {0}，正在重试", "EOS {0}, retrying"),
    ("status.connecting", "正在连接 EOS...", "Connecting to EOS..."),
    ("status.connecting.secs", "正在连接 EOS... {0} 秒", "Connecting to EOS... {0}s"),
    ("status.starting", "正在启动联机组件...", "Starting the network helper..."),
    ("status.missing", "没找到联机组件，请重新运行安装程序", "Network helper missing: run setup again"),
    ("status.dead", "联机组件已退出（查看 bridge.log）", "Network helper stopped (see bridge.log)"),
    ("status.version", "联机组件版本不对：{0}（应为 {1}）", "Wrong helper version: {0} (expected {1})"),
    ("footer.close", "F9 关闭", "F9: Hide"),
    ("route.direct", "直连", "Direct"),
    ("route.relay", "中继", "Relay"),
    ("route.unknown", "未知", "Unknown"),
    ("join.title", "加入房间", "Join a Room"),
    // ---- panel: inside a singleplayer world (as in the Java version)
    ("sp.title", "单人世界", "Singleplayer World"),
    ("sp.body", "你正在玩单人世界，现在不能加入别人的房间。", "You are playing a singleplayer world, so you can't join someone else's room right now."),
    ("sp.host", "让朋友加入这个世界", "Let friends join this world"),
    ("sp.host.body", "按 Esc → 对局域网开放 → 创建局域网世界。EnderLink 会自动生成房间号，打开这个面板就能复制发给朋友。", "Press Esc > Open to LAN > Start LAN World. EnderLink creates a room code; open this panel to copy it for your friends."),
    ("sp.join", "加入朋友的房间", "Join a friend's room"),
    ("sp.join.body", "先按 Esc → 保存并退出到标题画面，再打开这个面板输入房间号。", "Press Esc > Save and Quit to Title first, then open this panel and enter the room code."),
    // ---- panel: in someone else's world (a room joined through EnderLink, or any multiplayer server)
    ("remote.title", "在别人的世界里", "In Someone Else's World"),
    ("remote.host", "{0} 的房间", "{0}'s room"),
    ("remote.route", "连接方式", "Connection"),
    ("remote.leave", "要加入别的房间，先按 Esc → 断开连接，再打开这个面板。", "To join another room, press Esc > Disconnect first, then open this panel."),
    ("server.title", "多人服务器", "Multiplayer Server"),
    ("server.body", "你正在多人服务器上，现在不能加入房间。", "You are on a multiplayer server, so you can't join a room right now."),
    ("server.join.body", "先按 Esc → 断开连接，再打开这个面板输入房间号。", "Press Esc > Disconnect first, then open this panel and enter the room code."),
    ("join.code", "房间号", "Room code"),
    ("join.code.hint", "例如 K7Q2-9FMX", "e.g. K7Q2-9FMX"),
    ("join.pass", "房间密码（没有就留空）", "Password (leave empty if none)"),
    ("join.pass.hint", "无", "None"),
    ("join.button", "加入", "Join"),
    ("join.version", "版本不一致：房主 {0}，你 {1}", "Version mismatch: host {0}, you {1}"),
    ("join.version.hint", "请和房主使用同一版本的 EnderLink。", "Use the same EnderLink version as the host."),
    ("join.searching", "正在查找 {0}", "Looking for {0}"),
    ("join.needpw", "{0} 的房间需要密码", "{0}'s room needs a password"),
    ("join.found", "已找到 {0} 的房间", "Found {0}'s room"),
    ("join.help", "房主对局域网开放后，把房间号和密码发给你。找到房间后，到 多人游戏 → 局域网世界 里点它进入；Ctrl+V 可以直接粘贴房主复制的邀请信息。",
     "Once the host opens their world to LAN, they send you the room code and password. When the room is found, click it under Multiplayer → LAN worlds. Ctrl+V pastes the host's invite."),
    ("join.wait", "正在连接 EOS，稍等...", "Connecting to EOS, one moment..."),
    ("room.code", "房间号", "Room code"),
    ("room.copy", "复制房间号", "Copy Code"),
    ("room.invite", "复制邀请", "Copy Invite"),
    ("room.pw", "房间密码", "Room password"),
    ("room.pw.hint", "未设置（知道房间号就能进）", "None: anyone with the code joins"),
    ("room.pw.save", "保存密码", "Save"),
    ("room.pw.clear", "清除密码", "Clear"),
    ("room.pw.rules", "密码用字母和数字，4-16 位，只对新加入的玩家生效。", "4-16 letters or digits. Only applies to players who join after this."),
    ("room.online", "在线 {0} 人", "{0} online"),
    ("room.locked", "● 已锁定", "● Locked"),
    ("room.open", "● 开放中", "● Open"),
    ("manage.players", "在线玩家 ({0})", "Players ({0})"),
    ("manage.players.none", "还没有人加入。", "Nobody has joined yet."),
    ("manage.kick", "踢出", "Kick"),
    ("manage.ban", "封禁", "Ban"),
    ("manage.settings", "房间设置", "Room Settings"),
    ("manage.lock", "锁定房间: {0}", "Lock Room: {0}"),
    ("option.on", "开", "ON"),
    ("option.off", "关", "OFF"),
    ("manage.unverified", "允许未验证账号: {0}", "Unverified Accounts: {0}"),
    ("manage.unverified.na", "此版本不支持", "Not Supported"),
    ("manage.unverified.hint", "离线或第三方登录的玩家也能进入（用离线 UUID，没有皮肤）。玩家名不经 Mojang 验证，可能被冒充。", "Offline and third-party logins can join too (with offline UUIDs, no skins). Names are not checked with Mojang and can be impersonated."),
    ("manage.unverified.pending", "重新打开世界后生效。", "Takes effect when the world is opened again."),
    ("manage.newcode", "更换房间号", "New Room Code"),
    ("manage.banned", "封禁列表 ({0})", "Banned ({0})"),
    ("manage.banned.none", "没有被封禁的玩家。", "Nobody is banned."),
    ("manage.unban", "解封", "Unban"),
    // ---- invite text (clipboard); pasting also recognises "密码" / "password"
    ("invite.code", "Horizon EnderLink 房间号 {0}", "Horizon EnderLink room {0}"),
    ("invite.password", " 密码 {0}", " password {0}"),
    // ---- toasts from the panel
    ("toast.copied.code", "已复制房间号  {0}", "Copied room code  {0}"),
    ("toast.copied.code.body", "发给好友，对方按 F9 在加入页填写", "Friends enter it with F9"),
    ("toast.copied.invite", "已复制邀请", "Copied the invite"),
    ("toast.copied.invite.body", "发给好友，对方按 F9 粘贴即可", "Friends paste it with F9"),
    ("toast.pw.short", "密码太短", "Password too short"),
    ("toast.pw.short.body", "至少 4 位字母或数字", "At least 4 letters or digits"),
    ("toast.code.short", "房间号不完整", "Incomplete room code"),
    ("toast.code.short.body", "房间号是 8 位字母和数字", "Room codes are 8 letters and digits"),
    ("toast.joining", "正在查找 {0}", "Looking for {0}"),
    ("toast.joining.body", "找到后会出现在 多人游戏 → 局域网世界", "It then shows under Multiplayer → LAN worlds"),
    ("toast.found", "已找到 {0}", "Found {0}"),
    ("toast.found.body", "多人游戏 → 局域网世界 里点它进入", "Multiplayer → LAN worlds: click it to join"),
    ("toast.bridge.dead", "EnderLink 联机组件已退出", "The EnderLink network helper stopped"),
    ("toast.bridge.dead.body", "重启游戏；还不行请把 bridge.log 发给开发者", "Restart the game; if it persists, send bridge.log"),
    // ---- toasts from the bridge
    ("room.create_failed", "创建房间失败", "Couldn't open the room"),
    ("room.created", "房间已创建  {0}", "Room open  {0}"),
    ("room.created.body", "把房间号发给好友 · F9 打开面板", "Send friends the code · F9 for the panel"),
    ("room.of", "{0} 的房间", "{0}'s room"),
    ("code.changed", "房间号已更换  {0}", "New room code  {0}"),
    ("code.changed.body", "旧的房间号不能再用了", "The old code no longer works"),
    ("player.joined", "{0} 加入了你的世界", "{0} joined your world"),
    ("player.joined.route", "连接方式：{0}", "Connection: {0}"),
    ("player.left", "{0} 离开了", "{0} left"),
    ("player.kicked", "已踢出 {0}", "Kicked {0}"),
    ("player.kicked.body", "对方还能再加入，封禁才能拦住", "They can rejoin; ban to keep them out"),
    ("player.banned", "已封禁 {0}", "Banned {0}"),
    ("player.banned.body", "在管理页可以解封", "Unban them in the panel"),
    ("player.unbanned", "已解封 {0}", "Unbanned {0}"),
    ("pw.set", "已设置房间密码", "Room password set"),
    ("pw.set.body", "新玩家需要输入密码 {0}", "New players need the password {0}"),
    ("pw.cleared", "已清除房间密码", "Room password cleared"),
    ("pw.cleared.body", "知道房间号的人都能加入", "Anyone with the code can join"),
    ("unverified.on", "已允许未验证账号", "Unverified accounts allowed"),
    ("unverified.on.body", "离线或第三方登录的玩家也能加入", "Offline and third-party logins can join"),
    ("unverified.off", "只允许已验证账号", "Verified accounts only"),
    ("unverified.off.body", "加入的玩家需要通过 Mojang 验证", "Joining players must be verified by Mojang"),
    ("unverified.reopen", "重新打开世界后生效", "Applies once the world is opened again"),
    ("lock.on", "房间已锁定", "Room locked"),
    ("lock.on.body", "不再接受新玩家，已在房间里的不受影响", "No new players; those inside stay"),
    ("lock.off", "房间已解锁", "Room unlocked"),
    ("lock.off.body", "又可以加入了", "Players can join again"),
    ("version.mismatch", "EnderLink 版本不一致", "EnderLink version mismatch"),
    ("version.mismatch.toast", "房主 {0}，你 {1}", "Host {0}, you {1}"),
    ("reject.needpw", "这个房间需要密码", "This room needs a password"),
    ("reject.badpw", "房间密码错误", "Wrong room password"),
    ("reject.password.body", "在 EnderLink 面板里填写房间密码后重试", "Enter the password in the EnderLink panel and retry"),
    ("reject.locked", "房间已锁定", "The room is locked"),
    ("reject.locked.body", "房主暂时不接受新玩家", "The host isn't taking new players"),
    ("reject.banned", "你已被房主封禁", "The host banned you"),
    ("reject.kicked", "你被房主踢出了", "The host kicked you"),
    ("reject.version", "EnderLink 版本不一致", "EnderLink version mismatch"),
    ("reject.version.body", "请和房主使用同一版本的 EnderLink", "Use the same EnderLink version as the host"),
    ("reject.code", "房间号无效或房间已关闭", "Wrong code or the room closed"),
    ("reject.notfound", "房间号无效或房间已关闭", "Wrong code or the room closed"),
];

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn messages_translate_nested_keys() {
        let s = "@player.joined.route\x1f@route.relay";
        assert_eq!(Lang::Zh.msg(s), "连接方式：中继");
        assert_eq!(Lang::En.msg("@room.created\x1fABCD-EFGH"), "Room open  ABCD-EFGH");
        assert_eq!(Lang::En.msg("plain"), "plain");
        assert_eq!(Lang::En.msg(""), "");
    }
}
