package enderlink.overlay.lang;

/** 简体中文。键的含义见 {@link EnUs}；{0}、{1} 是参数。 */
public final class ZhCn {
    private ZhCn() {
    }

    public static final String[] TABLE = {
            // ---- 面板：通用
            "tab.room", "房间",
            "tab.manage", "管理",
            "status.online", "EOS 已连接",
            "status.error", "EOS {0}，正在重试",
            "status.connecting", "正在连接 EOS...",
            "status.connecting.secs", "正在连接 EOS... {0} 秒",
            "footer.close", "Shift+F3 关闭",
            "version.old", "旧版",
            "route.direct", "直连",
            "route.relay", "中继",
            "route.unknown", "未知",

            // ---- 面板：加入
            "join.title", "加入房间",
            "join.code", "房间号",
            "join.code.hint", "例如 K7Q2-9FMX",
            "join.pass", "房间密码（没有就留空）",
            "join.pass.hint", "无",
            "join.button", "加入",
            "join.version", "版本不一致：房主 {0}，你 {1}",
            "join.version.hint", "请和房主使用同一版本的 EnderLink。",
            "join.searching", "正在查找 {0}",
            "join.needpw", "{0} 的房间需要密码",
            "join.found", "已找到 {0} 的房间",
            "join.help", "房主对局域网开放后，把房间号和密码发给你。找到房间后会自动连接；Ctrl+V 可以直接粘贴房主复制的邀请信息。",
            "join.slow", "网络较慢，还在连接 EOS。",
            "join.wait", "正在连接 EOS，稍等...",
            "join.wait.hint", "可以先填好点加入，连上后自动进入。",
            "join.inworld", "你还在世界里",
            "join.inworld.body", "先保存并退出到标题画面，再加入房间",

            // ---- 面板：在单人世界里
            "sp.title", "单人世界",
            "sp.body", "你正在玩单人世界，现在不能加入别人的房间。",
            "sp.host", "让朋友加入这个世界",
            "sp.host.body", "按 Esc → 对局域网开放 → 创建局域网世界。EnderLink 会自动生成房间号，打开这个面板就能复制发给朋友。",
            "sp.join", "加入朋友的房间",
            "sp.join.body", "先按 Esc → 保存并退出到标题画面，再打开这个面板输入房间号。",

            // ---- 面板：房间
            "room.code", "房间号",
            "room.copy", "复制房间号",
            "room.invite", "复制邀请",
            "room.pw", "房间密码",
            "room.pw.hint", "未设置（知道房间号就能进）",
            "room.pw.save", "保存密码",
            "room.pw.clear", "清除密码",
            "room.pw.rules", "密码用字母和数字，4-16 位，只对新加入的玩家生效。",
            "room.online", "在线 {0} 人",
            "room.locked", "● 已锁定",
            "room.open", "● 开放中",

            // ---- 面板：管理
            "manage.players", "在线玩家 ({0})",
            "manage.players.none", "还没有人加入。",
            "manage.kick", "踢出",
            "manage.ban", "封禁",
            "manage.settings", "房间设置",
            "manage.lock", "锁定房间: {0}",
            "option.on", "开",
            "option.off", "关",
            "manage.newcode", "更换房间号",
            "manage.banned", "封禁列表 ({0})",
            "manage.banned.none", "没有被封禁的玩家。",
            "manage.unban", "解封",

            // ---- 邀请文字（剪贴板）；粘贴时也认得“密码”
            "invite.code", "房间号 {0}",
            "invite.password", " 密码 {0}",

            // ---- 提示：面板操作
            "toast.copied.code", "已复制房间号  {0}",
            "toast.copied.code.body", "发给好友，对方在加入页粘贴即可",
            "toast.copied.invite", "已复制邀请",
            "toast.pw.short", "密码太短",
            "toast.pw.short.body", "至少 4 位字母或数字",
            "toast.code.short", "房间号不完整",
            "toast.code.short.body", "房间号是 8 位字母和数字",
            "toast.joining", "正在加入 {0}",
            "toast.joining.online", "找到房间后会自动连接",
            "toast.joining.offline", "连上 EOS 后会自动查找并连接",

            // ---- 提示：来自原生桥
            "room.create_failed", "创建房间失败",
            "room.created", "房间已创建  {0}",
            "room.created.body", "把房间号发给好友 · Shift+F3 打开面板",
            "room.of", "{0} 的房间",
            "code.changed", "房间号已更换  {0}",
            "code.changed.body", "旧的房间号不能再用了",
            "player.joined", "{0} 加入了你的世界",
            "player.joined.route", "连接方式：{0}",
            "player.left", "{0} 离开了",
            "player.kicked", "已踢出 {0}",
            "player.kicked.body", "对方还能再加入，封禁才能拦住",
            "player.banned", "已封禁 {0}",
            "player.banned.body", "在管理页可以解封",
            "player.unbanned", "已解封 {0}",
            "pw.set", "已设置房间密码",
            "pw.set.body", "新玩家需要输入密码 {0}",
            "pw.cleared", "已清除房间密码",
            "pw.cleared.body", "知道房间号的人都能加入",
            "lock.on", "房间已锁定",
            "lock.on.body", "不再接受新玩家，已在房间里的不受影响",
            "lock.off", "房间已解锁",
            "lock.off.body", "又可以加入了",
            "version.mismatch", "EnderLink 版本不一致",
            "version.mismatch.toast", "房主 {0}，你 {1}",
            "reject.needpw", "这个房间需要密码",
            "reject.badpw", "房间密码错误",
            "reject.password.body", "在加入页填写房间密码后重试",
            "reject.locked", "房间已锁定",
            "reject.locked.body", "房主暂时不接受新玩家",
            "reject.banned", "你已被房主封禁",
            "reject.kicked", "你被房主踢出了",
            "reject.version", "EnderLink 版本不一致",
            "reject.version.body", "请和房主使用同一版本的 EnderLink",
            "reject.notfound", "房间号无效或房间已关闭",
    };
}
