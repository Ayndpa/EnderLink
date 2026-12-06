# 开发说明

玩家用法见 [README](../README.md)。原生桥 `enderlink-bridge.exe` 来自泰拉瑞亚版（行协议相同），游戏一侧是 Horizon 的原生模组（Rust）。房间和 Java 版（`main` 分支）、Sunrise 版（`sunrise` 分支）互通，见下文“版本号”。

## 原理

```mermaid
flowchart LR
    subgraph 好友电脑
        FH["好友的 Horizon<br/>多人游戏 → 局域网世界"]
        FB["enderlink-bridge.exe<br/>监听端口 + 局域网广播"]
    end
    subgraph Epic["Epic Online Services"]
        LOBBY[("Lobby<br/>SHA-256(房间号) → 房主 ProductUserId")]
        P2P{{"P2P<br/>直连 / 中继"}}
    end
    subgraph 房主电脑
        HB["enderlink-bridge.exe"]
        HS["Horizon 集成服务器<br/>对局域网开放 0.0.0.0:端口"]
    end
    FH -- TCP --> FB
    FB -. 用房间号查找 .-> LOBBY
    HB -. 开房时创建 .-> LOBBY
    FB <-->|隧道| P2P
    P2P <-->|隧道| HB
    HB -- "TCP（源地址 127.x.y.z）" --> HS
```

| 部分 | 作用 |
|---|---|
| `mod/`（原生模组 `enderlink`） | `lib.rs` 钩子；`bridge.rs` 原生桥和行协议；`host.rs` 找局域网端口；`panel.rs` F9 面板；`toasts.rs` 通知；`heads.rs` 头像；`lang.rs` 中英文 |
| `native/src`（C++） | 原生桥：EOS 登录、大厅、P2P 隧道、局域网广播 |
| `setup/` | 安装程序，内嵌原生桥、EOS DLL、凭据和 `enderlink.hmod` |
| `tools/peer.py` | 测试用的“另一个玩家” |

`.hmod` 里不能有 EXE / DLL，所以原生桥是单独的进程，装在 `%LOCALAPPDATA%\enderlink\horizon\<版本>\`，经 stdin / stdout 和模组通信（协议见 `bridge.rs` 和 `main.cpp`）。游戏数据不经过模组。原生桥在 `KILL_ON_JOB_CLOSE` 的 Job 里，游戏崩溃也会退出。

### 只用模组接口

模组不用 mixin 和内部 API，Horizon 更新后启动器能直接重新编译。因此：

- **房主端口**：接口不给局域网端口。`host.rs` 每秒用 `GetExtendedTcpTable` 列出本进程监听 `0.0.0.0` 的端口，回答 Minecraft 状态请求的就是。状态回复 `players.sample` 第一项是房主自己的名字和 UUID，经 `identity 名字 UUID` 发给原生桥。
- **加入**：接口没有“连接服务器”。原生桥把找到的房间广播到 `224.0.2.60:4445`，玩家在局域网世界里点进去。游戏连的是广播的源地址（本机局域网 IP），所以原生桥监听 `0.0.0.0`、只接受本机连接。游戏按 Latin-1 读广播：不能用 `§`；世界名有 Latin-1 以外的字时改发 `房主 - 房间号`（`worlds.cpp` 的 `LanTitle`）。
- **面板**：`mod_screen_open` 只能在世界里用，所以世界外的面板是 `screen_render_post` 里的覆盖层，输入在 `screen_*_pre` 里拦下。按钮和输入框用 `mod_api::client::widgets`，贴图写完整路径（`gui/sprites/widget/tab`）。在世界里不能加入，加入页换成提示页：`client_server()` 是本窗口的集成服务器就是单人世界，否则是别人的服务器；原生桥报 `connected`（房间号、房主、世界名、直连 / 中继、房主 UUID）时显示这个房间的信息。
- **快捷键**：`input_key` 不能取消，F3 组合键先被游戏处理，所以默认 F9。`register_key_mapping` 在主菜单上不生效，没用它。
- **通知**：在 `gui_render_post` 里自己画，用原版 `toast/system` / `toast/advancement`。计时用 `Instant`（这里 `host.millis()` 不走）。
- **头像**：UUID 来自 Login Start 包（协议 ≥ 761）、`O` 包第 4 段和大厅属性 `hid`。接口没有 `player_face`，客户端也查不到皮肤，所以 `heads.rs` 按原版 `DefaultPlayerSkin`（`floorMod(uuid.hashCode(), 18)`）画默认皮肤；没有 UUID 时用离线 UUID（`OfflinePlayer:名字` 的 MD5）。
- **语言**：每秒读 `translate("language.code")`，读不到再用 `client_language()`。

- **允许未验证账号**：房主已登录时，集成服务器和原版一样做正版验证（`OnlineMode::lan` 在世界启动时生成密钥），离线 / 第三方登录的玩家进不来。接口没有这个设置，`unverified.rs` 按导出名找到 `OnlineMode::lan`，核对代码形状后改几个字节，让它走“房主未登录”的分支（返回 `None`，离线模式）；房主自己仍以账号的档案经内存登录。只在世界启动时读取，所以改了开关要重新打开世界。找不到函数时面板显示“此版本不支持”。正版访客此时是离线 UUID、没有皮肤。

**不要持锁调用游戏**：`mod_screen_open` / `mod_screen_close` 会同步触发本模组的其他钩子，拿着模组的 `Mutex` 调用会让游戏卡死（无崩溃报告）。

## 构建

需要：VS 2022 Build Tools（C++ x64）、Rust、PowerShell 7、EOS C SDK 和凭据。

1. EOS SDK 放到 `third_party/eos/SDK`（或 `-EosSdk`，也会找 `../Minecraft/third_party/eos/SDK`）。
2. `eos.example.properties` 复制为 `eos.local.properties` 并填好（三个版本可共用一个 EOS 产品）。
3. 准备 Horizon SDK 和 `cargo-horizon-mod`（见下）。
4. `pwsh .\build.ps1`（可加 `-Install`），产物 `out\enderlink.hmod` 和 `out\enderlink-horizon-setup.exe`。

### Horizon SDK

`horizon-mod.toml` 的 `[native] horizon` 是模组固定的 Horizon 提交。`.hmod` 由 `cargo horizon-mod build` 打包，包里的 `uses.json` 记录模组用到的模组 API；启动器靠它在别的 Horizon 版本上构建本模组，没有它就只能用在固定的那一版（启动器报 “made by an older tool and doesn't say what it uses”）。

GitHub 上已没有 Horizon 仓库，文件从启动器用的镜像 `https://dl.playhorizon.dev` 取：镜像目录在启动器数据目录的 `mirror-catalog\catalog-*.json`，每个文件是 `objects/<sha256>`，下载后核对 sha256。

- **SDK**：在目录里找发布 `sdk-<提交>`，取 `sdk.json`、`surface.json`、`api-source.tar.xz`。`api-source.tar.xz` 解压到 `mod/.horizon/sdk/api`，`sdk.json` 和 `surface.json` 放进 `mod/.horizon/sdk/`，再写一个只含提交号（无换行）的 `mod/.horizon/sdk/build`。镜像不发签名，所以手动放好；`cargo horizon-mod` 看到 `build` 和固定的提交一致就直接用。
- **cargo-horizon-mod**：取对应 Nightly 发布的 `horizon-source.tar.gz`，解压后 `cargo build --release --locked -p cargo-horizon-mod`，把 `target\release\cargo-horizon-mod.exe` 放进 `%USERPROFILE%\.cargo\bin`。

换固定的 Horizon 提交时，`[native] horizon` 和 `mod/.horizon/sdk` 一起换。之后 `cargo check` / `cargo test` 也用这份 SDK。

**版本号**：`version.h` 的 `kVersion`、`lib.rs` 的 `VERSION`、`horizon-mod.toml` 和 `setup/Cargo.toml` 必须一致（`build.ps1` 检查），每次发布都改。能否互通看 `kProtocol`：房主写进大厅属性 `pv`，客户端放在 `O` 包第 6 段，相同就能连；对方没有协议版本时退回到 `kVersion` 相同。改了大厅属性或隧道包导致旧版接不上时，`main`、`sunrise`、`horizon` 三个分支同时把 `kProtocol` 加一。游戏版本由游戏握手检查。

安装程序：用 `horizon-launcher instance list --json` 选实例，把 `.hmod` 放进 `horizon-native-mods\`，`horizon-mods.txt` 加 `mod.enderlink:true`，再 `horizon-launcher native-build --instance <id> --trust-native-code`。

## 配置

环境变量 `ENDERLINK_<KEY>`：`room_code`、`room_password`、`join`、`auto_join`、`host_port` / `host_motd`、`debug_new_device`、`allow_unverified`（`0` 关掉“允许未验证账号”，否则用面板上次的选择，存在 `%LOCALAPPDATA%\enderlink\horizon\allow_unverified`，默认开）。往 `%LOCALAPPDATA%\enderlink\horizon\join.request` 写 `房间号 [密码]` 会让游戏去查找。日志在 `<版本>\bridge.log` 和 `mod.log`。

## 测试（一台电脑）

```powershell
python -I tools\peer.py --new-device join XXXX-XXXX   # 测房主：经隧道发状态请求和 Login Start
python -I tools\peer.py --new-device host             # 测加入：开一个假服务器的房间
```

选项：`--uuid=UUID`、`--world=名字`；`$env:ENDERLINK_BRIDGE_DIR` 换用别的原生桥（比如测和 Java、Sunrise 互通）。先开游戏再跑 `--new-device`，否则两边是同一个 EOS 身份。`horizon-launcher play --instance <实例> --arg --control` 启动后可用 `horizon-ctl` 驱动（`key` 只在世界里有效，发不了 F9）。

## TODO

- 接口支持“连接服务器”后，找到房间直接进入
- macOS / Linux
