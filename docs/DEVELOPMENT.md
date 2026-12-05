# 开发说明

玩家用法见 [README](../README.md)。这里记录构建方法和实现细节。原生桥由泰拉瑞亚版的 `enderlink-bridge.exe` 改来（行协议相同），游戏一侧是 Sunrise 的**原生模组**（Rust）。房间和 Java 版 / 泰拉瑞亚版 / Horizon 版互不相通（不同的 P2P socket `enderlink-s`、大厅 bucket `enderlink-sunrise:1` 和房间号哈希前缀 `enderlink-sunrise-room:`）。

本版由 Horizon 版移植而来（Horizon 停更后改名为 Sunrise，模组接口基本一致）：改动是包格式 `.hmod` → `.smod`、清单 `horizon-mod.toml` → `sunrise-mod.toml`（`[native] horizon` → `[native] sunrise`）、宏 `horizon_mod` → `sunrise_mod`、启动器 `sunrise-launcher.exe` 与实例里的 `sunrise-native-mods\` / `sunrise-mods.txt`，以及上面的 EOS 命名空间。

## 原理

```mermaid
flowchart LR
    subgraph 好友电脑
        FH["好友的 Sunrise<br/>多人游戏 → 局域网世界"]
        FB["enderlink-bridge.exe<br/>监听端口 + 局域网广播"]
    end
    subgraph Epic["Epic Online Services"]
        LOBBY[("Lobby<br/>SHA-256(房间号) → 房主 ProductUserId")]
        P2P{{"P2P<br/>直连 / 中继"}}
    end
    subgraph 房主电脑
        HB["enderlink-bridge.exe"]
        HS["Sunrise 集成服务器<br/>对局域网开放 0.0.0.0:端口"]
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
| `mod/`（Rust，原生模组 `enderlink`） | `lib.rs` 钩子；`bridge.rs` 启动原生桥并走行协议；`host.rs` 找本进程的局域网端口；`panel.rs` F9 面板；`ui.rs` 面板自己画的按钮和输入框；`toasts.rs` 通知；`lang.rs` 中英文 |
| `native/src`（C++） | 原生桥：EOS 登录、大厅、P2P 隧道、把找到的房间当作局域网世界广播 |
| `setup/`（Rust） | 安装程序：内嵌原生桥、EOS SDK DLL、凭据和 `enderlink.smod` |
| `tools/peer.py` | 测试用的“另一个玩家”（见下文） |

### 为什么原生桥是单独的进程

`.smod` 里不允许有任何可执行文件（EXE / DLL，按文件头检查），而 EOS SDK 是 DLL。所以安装程序把原生桥、`EOSSDK-Win64-Shipping.dll` 和 `eos.properties` 放进 `%LOCALAPPDATA%\enderlink\sunrise\<版本>\`，模组运行时启动它，经 stdin / stdout 交换控制消息（协议见 `mod/src/bridge.rs` 和 `native/src/main.cpp`，与泰拉瑞亚版相同）。游戏数据走 `游戏 ⇄ TCP ⇄ 原生桥 ⇄ EOS P2P`，不经过模组。

原生桥放在 `KILL_ON_JOB_CLOSE` 的 Job 里，游戏崩溃也会一起退出；正常退出时（`client_stopping`）关闭 stdin，原生桥先删掉大厅再退出。

### 只用模组接口

模组没有 `[native.*]` 表（mixin）也没有内部 API，所以 Sunrise 每次更新后启动器都能检查并重新编译它，不需要跟着 Sunrise 的每个 Nightly 发版。代价是：

- **房主端口**：接口只告诉我们这个窗口是否拥有集成世界（`ClientServer::integrated_local`），不告诉是否对局域网开放、端口是多少。集成服务器在本进程里监听 `0.0.0.0:<端口>`，所以 `host.rs` 每秒用 `GetExtendedTcpTable` 列出本进程监听 `0.0.0.0` 的端口，对新端口发一次 Minecraft 状态请求，回答 JSON 的就是局域网端口（控制端口只监听 127.0.0.1；“和朋友一起玩”的直连端口说的是别的握手）。状态回复里 `players.sample` 的第一个名字就是房主自己，用作房间里显示的名字（`PlayerRef::name` 只在服务端可用）。
- **加入**：接口里没有“连接服务器”。原生桥找到房间后，像 Java 版一样把它当作局域网世界广播到 `224.0.2.60:4445`（`[MOTD][EnderLink] 房主 - 世界[/MOTD][AD]端口[/AD]`），玩家在“多人游戏”的局域网世界里点进去。Sunrise 连接的是**广播的源地址**（本机局域网 IP），而 Windows 收不到发往回环网卡的组播，所以原生桥监听 `0.0.0.0`，但只接受来自本机的连接（`IsFromThisMachine`）。Sunrise 按 Latin-1 解读广播，所以 MOTD 里不能用 `§` 颜色码。
- **面板**：模组自己的界面只能在世界里打开（`mod_screen_open` 是 `WorldOnly`）。所以面板在世界里画在模组自己的界面上，在主菜单、暂停菜单等界面上则在 `screen_render_post` 里画成覆盖层，并在 `screen_*_pre` 钩子里拦下所有输入。布局照搬 Java 版的 `Ui.java`：右侧 200 GUI 像素的深色面板，开房时是“房间 / 管理”页签（原版 `widget/tab*` 贴图），否则是“加入房间”；在自己的单人世界里（`ClientServer::integrated_local`、还没对局域网开放）不显示加入表单，改为提示页：要么对局域网开放来开房，要么先退出到标题画面再加入（同 Java 版 v0.4.1）；房间号用 2 倍字号（`text_scaled`）；底部是 EOS 状态和“版本 · NAT · F9 关闭”。
  按钮和输入框是 `ui.rs` 自己画、自己处理输入的：Sunrise 的控件（`client::widgets::Button` / `TextField`）要挂到某个界面上、由引擎分发输入，而面板是盖在任意界面上的覆盖层、打开时拦下所有输入，引擎的控件收不到。按钮用原版 `widget/button*` 贴图，输入框用 `widget/text_field*` 贴图和 SDK 的 `TextEdit`（原版 `EditBox` 的编辑逻辑：光标、选区、Ctrl+A/C/X/V、按词移动），Tab 切换输入框，回车提交。贴图用 GUI 图集里的短名（`widget/tab`），不带 `gui/sprites/`。
- **快捷键**：`input_key` 只能监听、不能取消，而 F3 的调试快捷键在模组之前处理，所以在世界里 Shift+F3 会顺带切换调试界面。默认用 F9（Sunrise 没用），Shift+F3 作为别名保留。模组自己的键位（`register_key_mapping`）只在没有界面时计数，主菜单上用不了，所以没用它。
- **通知**：接口里没有“弹 toast”，通知自己画，和 Java 版一样用原版贴图：房间事件用 `toast/system`，玩家加入 / 离开 / 找到房间用 `toast/advancement` 加头像（远程玩家没有 UUID 和皮肤，按名字从 9 个默认皮肤里选一个，用 `draw_gui` 里的 `blit` 画皮肤贴图的脸和帽子两层）；面板打开时排在面板左边。接口里已经没有“所有界面之后”的钩子，所以有界面时在 `screen_render_post` 里画（面板之后），没有界面时在 `render_gui_post` 里画（HUD 之后）。用 `Instant` 计时：`host.millis()` 在这个钩子里不走。

- **语言**：面板和通知跟随游戏语言（`zh_*` 中文，其余英文），每秒检查一次：读 `translate("language.code")`（原版语言文件里的语言代码，主菜单上也能读到），读不到时用 `client_session().client_language()`（只在世界里有值），启动时先用 `options.txt` 或系统语言。所以在主菜单或世界里改语言，F9 面板都会跟着变。

### 不要在持锁时调用游戏

`mod_screen_open` / `mod_screen_close` 会在同一线程上同步触发本模组的其他钩子（`screen_closing` 等）。如果调用时还拿着模组自己的 `Mutex`，游戏会直接卡死（“未响应”，不崩溃、没有崩溃报告）。`lib.rs` 里先放锁再调用这两个函数。

## 构建

需要：VS 2022 Build Tools（C++ x64）、Rust（`cargo`）、PowerShell 7（`pwsh`）、EOS C SDK、EOS 凭据，以及 Sunrise 的模组工具 `cargo-sunrise-mod`（按 Sunrise 文档 `docs/modding/src/start/install-tool.md` 从 `sdk-<提交>` 发布里下载并验签，用和 `[native] sunrise` 同一个构建的）。

`cargo sunrise-mod build` 用 `sdk.json` 指定的 Rust（`x86_64-pc-windows-gnu`）编译，需要 MinGW 的 `dlltool` 和 `libgcc_s_seh-1.dll`：工具在 rustup 工具链目录下的 `mingw64\` 里找。装过 Sunrise（或 Horizon）启动器并编译过原生模组的电脑上，可以把启动器下载的 WinLibs 链接过去：

```powershell
New-Item -ItemType Junction -Path "$env:USERPROFILE\.rustup\toolchains\<rust 版本>-x86_64-pc-windows-gnu\mingw64" -Target "<启动器数据目录>\rust\<rust 版本>-x86_64-pc-windows-gnu\mingw64"
```

工具下载 SDK 时不走系统代理；网络不通时用 curl 把 `sdk-<提交>` 里的 `sdk.json`、`SHA256SUMS*`、`surface.json`、`api-source`、`build-data` 和 Windows 的 `runtime` / `api` / `engine` 切片下到 `<目录>\sdk-<提交>\`，再设 `SUNRISE_SDK_BASE=<目录>`（工具照样验签）。

1. EOS SDK 解压到 `third_party/eos/SDK`（或 `-EosSdk`；默认也会找 `../Minecraft/third_party/eos/SDK`）。
2. 把 `eos.example.properties` 复制为 `eos.local.properties`（已被 git 忽略）并填好。可以和其他两个版本用同一个 EOS 产品。
3. `pwsh .\build.ps1`（工具不在 PATH 上时加 `-ModTool <cargo-sunrise-mod.exe>`），产物：
   - `out\enderlink.smod`：`cargo sunrise-mod build` 打的模组源码包（`sunrise-mod.toml`、`Cargo.toml`、`Cargo.lock`、`src/`、`uses.json`），玩家电脑上由启动器编译。`uses.json` 列出模组用到的接口，启动器据此判断能否在更新的 Sunrise 构建上直接重新编译；
   - `out\enderlink-sunrise-setup.exe`：安装程序（约 20 MB，大部分是 EOS DLL）。
   - 加 `-Install` 会顺便把原生桥装进 `%LOCALAPPDATA%\enderlink\sunrise\<版本>\`。

**版本号**：`native/src/version.h` 的 `kVersion`、`mod/src/lib.rs` 的 `VERSION`、`mod/sunrise-mod.toml` 和 `setup/Cargo.toml` 的 `version` 必须一致（`build.ps1` 会检查），每次发布都要改。

**改模组源码时**：在 `mod/` 下跑一次 `cargo sunrise-mod check`，它把固定构建的 SDK 取到 `mod/.sunrise/sdk/`（已被 git 忽略），之后 `cargo check` / `cargo test` 就能用。启动器编译时用它自己的 SDK，不读这个目录。`sunrise-mod.toml` 的 `[native] sunrise` 是编写时对应的 Sunrise 提交（现在是 Dev 2026-12-02 · 814d486），用 `cargo sunrise-mod pin [<构建>]` 换到别的构建（不写就是当前 Nightly），它会列出接口上哪些地方变了。

**两个包**：模组现在按 Dev 2026-12-02 · 814d486 的接口写（那一版改了客户端界面接口：去掉了 `gui_render_post`、`GuiDraw` / `gui_paint` 和模组自管的 `Widgets`，`screen_*_pre` 输入钩子拿到的 host 变成可写），在 Nightly 2026-11-19 上编译不过，`uses.json` 也不符。所以 `out\` 里的是 Dev 版；按 Nightly 接口写的上一版留在 `out\nightly-9425651\`（同样的功能，用模组自管的 `Widgets`）。等包含这些改动的 Nightly 发布后，用 `cargo sunrise-mod pin` 换过去、重新构建，就只剩一个包。

安装程序做的事：写入原生桥 → 用 `sunrise-launcher instance list --json` 选实例 → `enderlink.smod` 放进实例的 `sunrise-native-mods\`，`sunrise-mods.txt` 加 `mod.enderlink:true` → `sunrise-launcher native-build --instance <id> --trust-native-code`。找启动器的顺序：`--launcher 路径`、`SUNRISE_LAUNCHER`、正在运行的启动器、启动器安装时写的注册表 `HKCU\Software\Sunrise\Launcher` → `InstallDir`、常见安装目录（默认 `%LOCALAPPDATA%\Programs\Sunrise Launcher`）、让用户拖进来。实例列表用 `serde_json` 解析（`icon` 是嵌套对象）。

## 配置

环境变量 `ENDERLINK_<KEY>`（模组转给原生桥），和泰拉瑞亚版相同：`room_code`、`room_password`、`join`、`auto_join`、`host_port` / `host_motd`、`debug_new_device`。往 `%LOCALAPPDATA%\enderlink\sunrise\join.request` 写一行 `房间号 [密码]`，正在运行的游戏就会去查找这个房间。

日志：`%LOCALAPPDATA%\enderlink\sunrise\<版本>\bridge.log`（原生桥）和 `mod.log`（模组里的 panic）。

## 测试方法（一台电脑）

`tools/peer.py` 跑第二个原生桥（单独的工作目录，`--new-device` 换一个 EOS 身份），扮演另一个玩家：

```powershell
# 测房主：游戏里对局域网开放，记下房间号，然后
python -I tools\peer.py --new-device join XXXX-XXXX     # 经隧道发状态请求和 Login Start
# 测加入：先开游戏（等它登录 EOS），再
python -I tools\peer.py --new-device host                # 打印房间号；背后是一个假的 Minecraft 服务器
```

注意先开游戏再跑 `--new-device`：它会重建本机的 EOS 设备 ID，之后启动的原生桥都会拿到同一个新身份，自己加不了自己的房间。

用 `sunrise-launcher play --instance <测试实例> --arg --control` 启动游戏，就可以用 `sunrise-ctl`（`lan open`、`screenshot`、`click-button`…）驱动；`sunrise-ctl key` 只在世界里有效，发不了 F9。

## 已测（2026-12-05，Sunrise Dev 2026-12-02 · 814d486，启动器 1.4.1，Windows 11）

在游戏里实测（`sunrise-launcher play --arg --control`，用 `sunrise-ctl` 截图和点击，F9 和打字用 Win32 按键模拟发给窗口）：

- 安装程序：装原生桥、选实例、放模组、启动器编译（第一次约 70 秒，之后约 10 秒）。从没开过游戏的新实例会编译失败（“尚未安装任何版本”），安装程序会提示先点一次“开始游戏”。
- 主菜单：左上角提示；F9 打开面板；自己画的输入框（聚焦边框、光标、灰色提示）、按钮、打字；EOS 已连接、NAT 显示。
- 加入：用 `peer.py host` 的假房间，点“加入” → “正在查找”“已找到”通知（系统 / 进度贴图、头像都正常）→ 局域网世界列表里出现 `[EnderLink] Tester - FakeWorld` → 点进去经隧道（EOS P2P 直连）连上，显示假服务器的断开消息。
- 单人世界里的面板显示提示页（不能加入，说明怎么开房 / 怎么退出去加入）。
- 主菜单上把游戏语言从中文切到英文，左上角提示和面板随即切换。
- 房主：对局域网开放后自动开房并通知；世界里的面板（房间 / 管理页签、按钮、密码框）；锁定房间（按钮变“开”、通知）；`peer.py join` 拿到房主世界的状态回复和登录回复；锁定时访客被拒绝。
- 通知排在原版 toast 下面（新版里自己画的通知在原版 toast 之前画，用 `visible_toasts()` 避开）。
- `cargo test` 5 个单元测试通过；Nightly 2026-11-19 · 9425651 的包（`out\nightly-9425651\`）能构建、检查通过，但没进游戏测。

未测：两台电脑 / 中继路线、两个真实玩家在世界里一起玩、密码的拒绝路径、Ctrl+C/X/V 和拖选（单元测试覆盖了编辑逻辑）、Nightly 版在游戏里的表现。

## TODO

- Sunrise 的模组接口支持“连接服务器”后，找到房间直接进入
- 和 Java 版 26.x 的房间互通（协议相同，需要统一 socket / bucket / 版本号）
- macOS / Linux
