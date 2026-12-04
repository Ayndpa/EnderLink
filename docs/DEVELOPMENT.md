# 开发说明

玩家用法见 [README](../README.md)。这里记录构建方法和实现细节。

## 原理

在启动参数里加 `-javaagent:enderlink.jar`，或者（Fabric / Forge / NeoForge）把同一个 jar 放进 mods 文件夹，它会在加载时把自己作为 agent 启动（见下文“从 mods 文件夹启动”）。房主对局域网开放世界后，会在 EOS（Epic Online Services）上创建一个大厅，并生成一个 8 位房间号。朋友输入房间号后，这个世界会以**局域网世界**的形式出现在他的游戏里，数据走 EOS P2P：能打洞就直连，打不通就经 Epic 中继。

- 匿名登录（设备 ID），不需要 Steam 或 Epic 账号。
- 不改 Minecraft 的代码：只 hook Netty 的 3 个方法，所以原版 / Fabric / Forge 都适用。

```mermaid
flowchart LR
    subgraph 好友电脑
        FMC["好友的 Minecraft<br/>（看到一个局域网世界）"]
        FB["mc_eos_bridge<br/>本机监听端口"]
    end
    subgraph Epic["Epic Online Services"]
        LOBBY[("Lobby<br/>SHA-256(房间号) → 房主 ProductUserId")]
        P2P{{"P2P<br/>直连 / 中继"}}
    end
    subgraph 房主电脑
        HB["mc_eos_bridge"]
        HS["房主的集成服务器<br/>127.0.0.1:局域网端口"]
    end
    FMC -- TCP --> FB
    FB -. 用房间号查找 .-> LOBBY
    HB -. 开房时创建 .-> LOBBY
    FB <-->|隧道| P2P
    P2P <-->|隧道| HB
    HB -- TCP --> HS
```

| 部分 | 作用 |
|---|---|
| `java/agent` | 入口（Java 8 字节码）：释放文件、读取 jar 里的 `eos.properties`、安装转换器、启动原生层；`AutoJoin` 负责自动连接 |
| `java/hook` | `Hooks` 类，挂到 **bootstrap** 类路径上，任何类加载器里的 Netty 都能调用到 |
| `java/xform` | ASM 转换器，用独立的类加载器加载（自带 ASM，不会和游戏 / 模组加载器冲突） |
| `java/overlay` | Shift+F3 面板和通知 |
| `java/mod` | 模组入口：`FabricEntry`（`preLaunch`）、`ForgeEntry`（Forge 1.8+，新旧两代共用一个注解）、`NeoForgeEntry`、`LegacyForgeEntry`（1.7.10），都只调用 `SelfAttach`；`resources/` 下是各加载器的描述文件。`java/mod-stubs` 是加载器 API 的编译用替身，不打包 |
| `native/attach` | `enderlink_attach`：在进程内把 jar 作为 agent 启动，只给 `SelfAttach` 用 |
| `native/src` | 原生桥（`mc_eos_bridge`）：EOS 登录、大厅、P2P 隧道、局域网发现与广播。**数据传输全程不经过 Java**。按职责分文件：`core`（配置、日志、JNI 回调、共享状态）、`tunnel`（隧道和房主接入检查）、`worlds`（客户端按房间号找房间）、`host`（房主的局域网世界和大厅）、`login`（EOS 登录）、`pump`（主循环、面板命令和状态）、`jni`（导出给 Java 的函数），共享声明在 `bridge.h` |

## 构建

EOS SDK 和凭据都不在仓库里：

1. 从 <https://dev.epicgames.com/portal> 下载 EOS **C SDK**，解压后让目录结构是 `third_party/eos/SDK/Include/eos_sdk.h`。
2. 把 `eos.example.properties` 复制为 `eos.local.properties`（已被 git 忽略），填入产品的 product / sandbox / deployment / client id 和 secret。
   - 必须用 **Live** 沙盒和部署：Dev / Stage 只允许“玩家组”里的账号登录，匿名设备登录会被拒（`deployment_user_access_forbidden`）。
   - 客户端策略要允许 Lobbies（例如预设的 Peer2Peer 策略）。P2P 本身不需要额外权限。
3. 打包。仓库里不带构建脚本，jar 的结构如下：

| 内容 | 来源 |
|---|---|
| `enderlink/agent/*.class`（清单：`Premain-Class` 和 `Agent-Class` 都是 `enderlink.agent.Agent`，`Can-Retransform-Classes: true`，`Automatic-Module-Name: enderlink`） | `java/agent`，`javac --release 8` |
| `enderlink/mod/*.class` | `java/mod`，`--release 8`，classpath 是编译好的 `java/mod-stubs`；`Version.java` 由 `java/mod/Version.java.in` 生成（版本号取自 `native/src/version.h`） |
| `fabric.mod.json`、`mcmod.info`、`META-INF/mods.toml`、`META-INF/neoforge.mods.toml` | `java/mod/resources/`，把 `@VERSION@` 换成版本号，UTF-8 **不带 BOM** |
| `payload/hook.jar` | `java/hook`，`--release 8` |
| `payload/xform.jar` + `payload/asm.jar` | `java/xform`，依赖 ASM 9.10.1（要能读 Java 25 的类） |
| `payload/overlay.jar` | `java/overlay`，编译时需要 LWJGL 3（lwjgl、glfw、opengl、sdl）；再用 LWJGL 2.9 单独编译 `java/overlay-legacy`，放进同一个 jar（两个版本的类同名，不能一起编译） |
| `eos.properties` | 你的 `eos.local.properties` |
| `natives/windows-x64/` | `mc_eos_bridge.dll`（MSVC，`/utf-8 /std:c++17 /MT`，链接 `EOSSDK-Win64-Shipping.lib`）+ `EOSSDK-Win64-Shipping.dll` + `enderlink_attach.dll`（`native/attach/attach.cpp`，`/MT /LD`，只需要 JDK 的 `include`） |
| `natives/macos/` | `libmc_eos_bridge.dylib` + `libEOSSDK-Mac-Shipping.dylib` + `libenderlink_attach.dylib` |

macOS 的动态库要在 Mac 上用 clang 编译：`-dynamiclib -arch arm64 -arch x86_64 -std=c++17`，链接 `libEOSSDK-Mac-Shipping.dylib`，加 `-Wl,-rpath,@loader_path`，最后 `codesign --force -s -` 做本地签名。`libenderlink_attach.dylib` 同样编成通用二进制并签名，不链接 EOS。少了它 jar 在 macOS 上仍可用作 `-javaagent`，只是不能从 mods 文件夹启动。

**关于 client secret：** jar 里带着 EOS 的 client id 和 secret，游戏客户端要连 EOS 就必须带上它们（所有 EOS 游戏都是这样）。能做什么由 Epic 后台的客户端策略决定，所以客户端策略只开放需要的权限（Connect 匿名登录、Lobbies、P2P）。发布到 Releases 等于公开这对凭据；如果发现被滥用，可以在 Epic 后台换一个新的 client 再重新发布。

## 安装助手（`tools/setup`）

Rust + egui 写的小窗口程序：玩家把 jar 拖进去，它校验 jar（必须含 `enderlink/agent/Agent.class`），复制到固定位置（Windows `%PUBLIC%\enderlink`，macOS `/Users/Shared/enderlink`，都不含空格和中文），再给出 `-javaagent:` 参数。jar 和程序放在同一个文件夹里时会自动识别。

- Windows：`cargo build --release`，产物 `target/release/enderlink-setup.exe`（不弹控制台）。
- macOS：分别用 `aarch64-apple-darwin` 和 `x86_64-apple-darwin` 编译，`lipo -create` 合成通用二进制，放进 `enderlink-setup.app/Contents/MacOS/`，配上 `Info.plist`，最后 `codesign --force --deep -s -` 做本地签名，用 `ditto -c -k --keepParent` 打成 zip。

## 配置

可以写在 agent 参数里（`-javaagent:enderlink.jar=k=v,k=v`），也可以用环境变量 `ENDERLINK_<KEY>`。

| key | 默认值 | 说明 |
|---|---|---|
| `join` | – | 启动时就去查找的房间号（逗号分隔） |
| `room_code` | 随机 | 固定自己的房间号 |
| `room_password` | 无 | 开房时就设置的房间密码 |
| `auto_join` | 1 | 收到加入请求时自动连接 |
| `name` | MC 用户名 | 房间里显示的房主名 |
| `host_port` / `host_motd` | – | 固定分享某个 TCP 端口（例如本机的专用服务器） |
| `voice_port` | 自动 | 固定 Simple Voice Chat 的 UDP 端口（配合 `host_port` 分享专用服务器时用，一般是 24454）；不填则由 hook 自动获取 |
| `overlay` | 1 | 游戏内面板（Shift+F3）和通知 |
| `lang` | 跟随游戏 | 面板和通知的语言（`zh_cn`、`en_us`…）；不填则读游戏 `options.txt` 里的语言并实时跟随，读不到再用系统语言 |
| `debug_voice_listen` | 0 | **仅测试用**：朋友端的语音中转改在这个 UDP 端口监听（同一台电脑上房主已占用语音端口时用） |
| `debug_new_device` | 0 | **仅测试用**：删除并重建本机的设备 ID，让同一台电脑上的两个进程拿到不同的 EOS 身份 |

状态目录（`room.txt`、`join.request`）：Windows 为 `%LOCALAPPDATA%\enderlink`，macOS 为 `~/Library/Application Support/enderlink`。日志在其下的 `<版本>\bridge.log`。往 `join.request` 里写一行 `房间号 [密码]`，正在运行的游戏就会去加入。

## 多语言

目前有简体中文和英文，玩家看到的文字都不写死在代码里：

- **游戏内面板和通知**：`java/overlay/enderlink/overlay/lang/` 下每种语言一个文件（`EnUs.java`、`ZhCn.java`），键值对数组，`{0}`、`{1}` 是参数；`I18n` 负责选语言和查表。语言代码用 Minecraft 的（`zh_cn`、`en_us`），没有对应表时先找同语种（`zh_tw` → `zh_cn`），再退回 `en_us`；某个键缺翻译也退回 `en_us`。
- **原生层发出的通知**不带文字，只发键和参数（`Msg("player.joined", {name})` → `@player.joined\x1fSteve`），由 Java 端翻译；参数本身以 `@` 开头时也会被翻译（如 `@route.relay`）。玩家列表里的连接方式同理，原生层只发 `direct` / `relay` / `unknown`。
- **安装助手**：`tools/setup/src/i18n.rs`，每种语言一个 `Strings` 常量（漏字段编译不过）；默认跟随系统界面语言，`ENDERLINK_LANG` 可覆盖，右上角可以手动切换。

加一种语言：复制 `EnUs.java` 改名（如 `DeDe.java`），翻译后在 `I18n` 的 `static` 块里加一行 `register("de_de", DeDe.TABLE)`；安装助手在 `i18n.rs` 的 `Lang` 里加一个变体和一份 `Strings`。面板宽度只有 200 GUI 像素，按钮文字尽量短；长段落会自动换行。邀请文字粘贴时认得多种语言的“密码”（见 `Overlay.INVITE_PW`），新语言的写法不同的话也加进去。

## 房间与安全

- 大厅可搜索的属性**只有 `SHA-256(房间号)`**，列出所有大厅也只能看到哈希。
- 每条隧道建立时，客户端发送明文房间号、玩家名、房间密码和 Minecraft UUID，房主核对通过才接入，否则回复拒绝原因：房间号不对 / 需要密码 / 密码错误 / 已锁定 / 已封禁 / 已踢出。
- **版本检查**：`native/src/version.h` 里的 `kVersion` 是 EnderLink 版本号，每次发布都要改，并和 Release 的标签一致。房主把它写进大厅属性 `ver`，客户端发现不一致就不连接，也不会把这个世界放进局域网列表；客户端也会在打开隧道时带上版本号，房主遇到不一致（包括不带版本号的旧客户端）会以 `version` 为原因拒绝。
- 房间号 8 位，字符集去掉了 0/O/1/I/L。关闭局域网或退出游戏时大厅随之删除。
- 大厅里只公开“是否需要密码”，密码本身不在大厅里。
- 封禁按 EOS 设备身份（ProductUserId），本次游戏内有效。
- **正版验证**不由本工具决定：原版集成服务器验证失败时会按离线身份放行（`Failed to verify username but will let them in anyway!`），本工具没有修改登录流程。

## 实现细节

**传输**：EOS P2P 单个包最多 1170 字节。每条 TCP 连接占一个可靠有序的 channel（客户端→房主用 1..127，反方向加 `0x80`）。EOS SDK 不是线程安全的，所有 EOS 调用都在 pump 线程上；TCP 读线程只负责把数据放进队列，队列超过 8 MB 时阻塞，起到背压作用。EOS 登录失败时按 5、10、20、30 秒退避重试。

**语音（Simple Voice Chat）**：语音不走 Minecraft 连接，而是服务端单独开一个 UDP 端口（集成服务器上是随机端口），玩家的客户端往“连 MC 用的那个地址 + 这个端口”发 UDP。所以：房主侧 hook `de.maxhenkel.voicechat.plugins.impl.VoicechatSocketImpl#open`，拿到端口后写进大厅属性 `vc`；朋友侧在连着房主时监听 UDP `0.0.0.0:<vc>`（只收本机发来的包），转发到 EOS channel 0；房主侧只接受已通过检查、隧道还开着的玩家，每个玩家用一个独立的回环 UDP 源端口发给语音服务器（语音服务器按源地址区分玩家）。回包走 channel `0x80`。语音包用 **不可靠无序** 传输，超过 1169 字节的包分片（`v`：id u16、序号、总数）。代码在 `native/src/voice.cpp`。朋友电脑上这个 UDP 端口被占用时（例如同一台电脑上开两个游戏测试），语音不可用，日志里会写明。

**房主看到的玩家地址**：每条隧道连向房主服务器之前先绑定本地源端口，把 `源端口 → 玩家地址` 登记到 `Hooks.PEERS`；`AbstractChannel#remoteAddress()` 的 hook 把回环地址换成 `fd45:4f53:<ProductUserId 前 96 位>`。同一个 EOS 用户每次都相同，可以用来封禁和查日志。

**识别自己开的局域网世界**：`NioServerSocketChannel` / `KQueueServerSocketChannel`（较新版本在 macOS 上用 KQueue）/ `EpollServerSocketChannel` 的 `doBind` hook 记录本 JVM 绑定过的端口；游戏的局域网广播 `[AD]端口[/AD]` 必须命中其中之一。广播内容在进程内从 `DatagramSocket#send` hook 拿到，不依赖组播回环（macOS 没有“本地网络”权限、或有 VPN / TUN 时本机收不到自己的组播）；组播监听保留作后备。

**从 mods 文件夹启动**：同一个 jar 同时带着 Fabric / Forge / NeoForge 的描述文件。加载器调用入口类后，`SelfAttach` 会依次：
1. 检查 `enderlink.agent.started` 系统属性，已经用 `-javaagent` 启动过就不再启动；
2. 判断是不是专用服务器（启动参数里没有 `--assetsDir` / `--accessToken`，也找不到 `net/minecraft/client/main/Main.class`），是就跳过，设置了 `ENDERLINK_HOST_PORT` 时例外；
3. 找到自己的 jar（code source；Forge 1.17+ 是 `union:` URL；Forge 1.13–1.16 的 `modjar://` 解析不出路径，就去 `--gameDir`/`mods` 和 `./mods` 里找带 `enderlink/mod/SelfAttach.class` 的 jar）；
4. 释放 `enderlink_attach` 并加载。它调用 JDK 自带 `instrument` 库的 `Agent_OnAttach`，参数是 jar 路径。attach API（`VirtualMachine.loadAgent`）在目标 JVM 里执行的也是这一步，只是这里不需要外部进程，也不需要 Minecraft 自带运行时里没有的 `jdk.attach` 模块。之后 `Agent.agentmain` 在系统类加载器里运行，后面的流程和 `-javaagent` 完全一样。

   这个库刻意不放进 `mc_eos_bridge`：桥的 JNI 绑定在系统类加载器里的 `enderlink.agent.Bridge` 上，如果先从模组的类加载器加载一次，agent 再加载时会失败。路径含非 ASCII 字符且第一次失败时，会把 jar 复制到 `%PUBLIC%\enderlink\mods` 或 `/Users/Shared/enderlink/mods` 再试一次。

这时游戏已经加载了 LWJGL，有时还加载了 Netty，所以 agent 启动后会对已加载的目标类调用 `retransformClasses`（`-javaagent` 时也会这样做，通常只涉及 `java.net.DatagramSocket`）。重转换不能新增方法，所以 `Keyboard/Mouse.next()` 和 `SDL_PollEvent` 在重转换时不再改名包一层，而是把每个 `IRETURN` 改成“有事件且被面板吃掉 → 跳回方法开头再取下一个”。游戏在此之前已经注册的 GLFW 输入回调，会在下一帧 `glfwSwapBuffers` 时取出来，再经打过补丁的 `glfwSet*Callback` 重新注册，从而被包装上（已经经过补丁的种类会跳过，不会包两层）。Java 21+ 会打印“动态加载了 agent”的警告；如果将来的 JDK 默认禁止动态加载，这条路会失败，到时只能用 `-javaagent`，游戏本身不受影响。

模组声明为客户端专用，其他玩家不需要安装：Forge 1.8–1.12 用 `acceptableRemoteVersions="*"` 和 `clientSideOnly`，1.7.10 用 `acceptableRemoteVersions="*"`，1.13+ 不注册网络通道，并设置 `displayTest="IGNORE_ALL_VERSION"`。

**自动连接（AutoJoin）**：不依赖映射表。找到 MC 主类后，沿着类引用找到含有 `connect.connecting` 的界面类，在渲染线程上调用它：1.17+ 调用 `startConnecting(...)`，旧版本 `new ConnectScreen(...)` 再 `setScreen`。玩家正在某个世界里时不会强行把人拉走。

**面板**：Java2D 离屏绘制，素材在运行时从本机游戏 jar 里读取（按钮 / 文本框九宫格、通知底框、默认皮肤、`ascii.png` 和启动器资源里的 Unifont）。1.20.2 之前没有单独的界面贴图，就从 `widgets.png` / `toasts.png` 里裁出对应部分；1.20 之前的中文用游戏自带的 `unicode_page_XX.png` + `glyph_sizes.bin`，1.13 之前没有字体 json，英文直接读 `ascii.png`。按 GUI 像素排版，跟随游戏的 GUI scale。头像和游戏一致：正版 UUID 从 Mojang 取真实皮肤，其他按离线 UUID 走 `DefaultPlayerSkin` 的同一算法。输入框获得焦点时临时关闭输入法（26.x 停止 SDL 文字输入；Windows 旧版本用 `ImmAssociateContext`）。

| 版本 | 窗口 / 输入 | 面板的画法 |
|---|---|---|
| 26.x | SDL3，renderpearl（OpenGL / Vulkan / D3D12） | 在 `ToastManager.extractRenderState` 结束时用游戏自己的 GPU API 建纹理，经 `GuiGraphicsExtractor` blit；输入包装 `SDLEvents.SDL_PollEvent` |
| 1.13 – 1.21.x | GLFW，OpenGL | hook `glfwSwapBuffers`，呈现前自己画并恢复 GL 状态；输入用动态代理包装 GLFW 回调 |
| 1.7 – 1.12 | LWJGL 2，OpenGL 固定管线 | hook `Display.update(boolean)`，交换前用固定管线画（`glPushAttrib` 保存、结束后恢复）；输入：`Keyboard.next()` / `Mouse.next()` 改成先交给面板，`Mouse.getDX/getDY/getX/getY` 在面板打开时屏蔽，免得视角转动、背后的按钮被悬停 |

## 已测（2026-12-02）

- 单机两个 EOS 身份：匿名登录 → 建大厅 → 用房间号找到 → P2P 直连，约 23 MB/s。
- 1.21.10 原版：对局域网开放后自动开房；面板、加入、密码、踢出 / 封禁 / 解封、锁定、更换房间号、各类通知。
- 26.4-snapshot-5：Vulkan 和 OpenGL 下面板和通知正常，跟随 GUI scale。
- 1.12.2 / 1.7.10（LWJGL 2，Java 21）：自动加入房间、对局域网开放后开房、房主看到 `fd45:` 玩家地址；面板、输入、通知、打开面板时视角不动，关闭后不会一直潜行。
- 两台电脑：另一台电脑上的真实玩家经 EOS 进入房主的 1.21.10 世界。
- macOS 26.7 / arm64（2026-12-03，模拟各版本“对局域网开放”的 Netty + 局域网广播，非完整游戏）：Java 25 + Netty 4.2.16 KQueue（26.x）、Java 8 + Netty 4.1.9 / 4.0.10 NIO（1.12.2 / 1.7.10）都能识别自己的世界并建房；组播发送全部失败（无“本地网络”权限）时也能识别；EOS 卡在钥匙串授权框时退出不再挂住；Java 8 二次启动从约 110 s 降到约 3 s。x86_64（Intel / Rosetta）只做了静态检查，没实际运行。

## TODO

- 隧道层加 LZ4/zstd 流压缩
- 支持 Linux
- 可选“仅限正版玩家”
