# 开发说明

玩家用法见 [README](../README.md)。

## 原理

`enderlink.jar` 用 `-javaagent:` 启动，或放进 Fabric / Forge / NeoForge 的 mods 文件夹后自己 attach 成 agent。房主对局域网开放后在 EOS 上建大厅、生成 8 位房间号；朋友输入房间号，世界作为局域网世界出现在他的游戏里，数据走 EOS P2P（直连或中继）。匿名设备登录；不改 Minecraft 代码，只 hook Netty。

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
| `java/agent` | 入口（Java 8）：释放文件、读 `eos.properties`、装转换器、启动原生层；`AutoJoin` 自动连接 |
| `java/hook` | `Hooks`，挂在 bootstrap 类路径上，任何类加载器里的 Netty 都能调用 |
| `java/xform` | ASM 转换器，独立类加载器（自带 ASM） |
| `java/overlay` | 面板和通知 |
| `java/mod` | 各加载器入口，都只调用 `SelfAttach`；`java/mod-stubs` 是编译用替身，不打包 |
| `native/attach` | `enderlink_attach`：进程内把 jar 作为 agent 启动 |
| `native/src` | 原生桥 `mc_eos_bridge`：`core`、`tunnel`、`worlds`、`host`、`login`、`pump`、`jni`、`voice`，共享声明在 `bridge.h`。数据不经过 Java |

## 构建

1. EOS C SDK 解压成 `third_party/eos/SDK/Include/eos_sdk.h`。
2. `eos.example.properties` 复制为 `eos.local.properties` 并填好。必须用 **Live** 沙盒和部署（Dev / Stage 拒绝匿名设备登录）；客户端策略要允许 Lobbies。
3. 打包（没有构建脚本），jar 结构：

| 内容 | 来源 |
|---|---|
| `enderlink/agent/*.class`（清单：`Premain-Class` / `Agent-Class` 为 `enderlink.agent.Agent`，`Can-Retransform-Classes: true`，`Automatic-Module-Name: enderlink`） | `java/agent`，`javac --release 8` |
| `enderlink/mod/*.class` | `java/mod`，`--release 8`，classpath 是 `java/mod-stubs`；`Version.java` 由 `Version.java.in` 生成（版本号取自 `version.h`） |
| `fabric.mod.json`、`mcmod.info`、`META-INF/mods.toml`、`META-INF/neoforge.mods.toml` | `java/mod/resources/`，替换 `@VERSION@`，UTF-8 不带 BOM |
| `payload/hook.jar` | `java/hook`，`--release 8` |
| `payload/xform.jar` + `payload/asm.jar` | `java/xform`，ASM 9.10.1 |
| `payload/overlay.jar` | `java/overlay`（LWJGL 3）+ `java/overlay-legacy`（LWJGL 2.9，单独编译后放进同一个 jar） |
| `eos.properties` | `eos.local.properties` |
| `natives/windows-x64/` | `mc_eos_bridge.dll`（MSVC `/utf-8 /std:c++17 /MT`，链接 EOS）+ EOS DLL + `enderlink_attach.dll`（`/MT /LD`，只需 JDK `include`） |
| `natives/macos/` | 同上三个 dylib：clang `-dynamiclib -arch arm64 -arch x86_64 -std=c++17`，`-Wl,-rpath,@loader_path`，`codesign --force -s -` |

jar 里的 EOS client secret 是公开的（所有 EOS 游戏都这样），权限靠客户端策略限制；被滥用就换一个 client 重新发布。

**安装助手**（`tools/setup`，Rust + egui）：校验 jar、复制到 `%PUBLIC%\enderlink` 或 `/Users/Shared/enderlink`、给出 `-javaagent:` 参数。Windows `cargo build --release`；macOS 两个架构分别编译后 `lipo` 合并，装进 `.app`，`codesign --force --deep -s -`，`ditto -c -k --keepParent` 打 zip。

## 配置

agent 参数（`-javaagent:enderlink.jar=k=v,k=v`）或环境变量 `ENDERLINK_<KEY>`：

| key | 默认值 | 说明 |
|---|---|---|
| `join` | – | 启动时查找的房间号（逗号分隔） |
| `room_code` | 随机 | 固定房间号 |
| `room_password` | 无 | 开房时的密码 |
| `auto_join` | 1 | 找到房间后自动连接 |
| `name` | MC 用户名 | 显示的房主名 |
| `host_port` / `host_motd` | – | 固定分享某个 TCP 端口（如专用服务器） |
| `voice_port` | 自动 | Simple Voice Chat 的 UDP 端口（配合 `host_port`，一般 24454） |
| `overlay` | 1 | 面板和通知 |
| `lang` | 跟随游戏 | 面板和通知的语言 |
| `debug_voice_listen` | 0 | 测试用：朋友端语音改在这个 UDP 端口监听 |
| `debug_new_device` | 0 | 测试用：重建设备 ID，同一台电脑上拿不同 EOS 身份 |

状态目录 `%LOCALAPPDATA%\enderlink` 或 `~/Library/Application Support/enderlink`（`room.txt`、`join.request`、`<版本>\bridge.log`）。往 `join.request` 写 `房间号 [密码]` 会让游戏去加入。

## 多语言

- 面板和通知：`java/overlay/enderlink/overlay/lang/` 每种语言一个表，`I18n` 选语言（缺的退回同语种，再退回 `en_us`）。
- 原生层只发键和参数（`@player.joined\x1fSteve`），由 Java 翻译；以 `@` 开头的参数也翻译。
- 安装助手：`tools/setup/src/i18n.rs`。

加一种语言：复制 `EnUs.java` 翻译，在 `I18n` 里 `register`；安装助手在 `Lang` 加变体和 `Strings`；`Overlay.INVITE_PW` 加上新语言里“密码”的写法。面板只有 200 GUI 像素宽，按钮文字要短。

## 房间与安全

- 大厅可搜索的属性只有 `SHA-256(房间号)`；密码不在大厅里，只公开“是否需要密码”。
- 每条隧道先发 `O` 包：房间号、玩家名、密码、Minecraft UUID、版本、协议版本。房主核对后接入，否则回复原因（房间号 / 需要密码 / 密码错误 / 已锁定 / 已封禁 / 已踢出 / 版本）。
- **版本号**：`version.h` 的 `kVersion` 每次发布都改，和 Release 标签一致（大厅属性 `ver`）。
- **协议版本**：能否互通看 `kProtocol`（大厅属性 `pv`、`O` 包第 6 段），相同就能连，Java、Sunrise（`sunrise` 分支）、Horizon（`horizon` 分支）通用；对方没有协议版本时退回 `kVersion` 相同。改了大厅属性或隧道包导致旧版接不上时，三个分支同时把 `kProtocol` 加一。游戏版本由游戏握手检查。Sunrise / Horizon 不支持语音。
- 房间号 8 位，去掉 0/O/1/I/L。封禁按 ProductUserId，本次游戏内有效。
- **正版验证**：房主默认允许未验证账号（`allow_unverified`，面板可切换），`ServerAuth` 把集成服务器的 online-mode 字段改成 false（反射 + 读字节码找字段，不靠映射表），关房或关选项时恢复。
- **正版资料修复**（`ProfileFix`）：online-mode 关掉后服务器给所有人离线资料（`OfflinePlayer:名字`），正版玩家会丢皮肤、UUID 也变了。原生层每次嗅到 Login Start 就发 `login;UUID` 事件（标题是名字），Java 立刻去 Mojang 查：1.19.3+ 客户端自报的 UUID 不是离线 UUID、且 sessionserver 上这个 UUID 的名字就是登录名；更早的版本按名字查 `api.mojang.com`；房主自己的名字或 UUID 不修。`com.mojang.authlib.GameProfile`（各版本都不混淆）的构造函数开头调 `Hooks.profileId` 换成正版 UUID，再补上带签名的 `textures`：authlib 7+ 是 record，改 `(UUID, String, PropertyMap)` 的 PropertyMap 参数（复制一份，不动 `PropertyMap.EMPTY`）；更早的在 `(UUID, String)` 返回前往可变的 properties 里加。构造函数最多等 3 秒，超时这次用离线资料，结果留给下次登录。

## 实现细节

- **传输**：P2P 包最多 1170 字节。每条 TCP 连接一个可靠有序 channel（客户端→房主 1..127，反向加 `0x80`）。EOS 调用都在 pump 线程上；读线程的队列超过 8 MB 时阻塞（背压）。
- **语音**：房主 hook `VoicechatSocketImpl#open` 拿端口，写进大厅属性 `vc`；朋友监听 UDP `0.0.0.0:<vc>`（只收本机）转到 channel 0，回包走 `0x80`，不可靠传输，超过 1169 字节分片。房主给每个玩家一个回环源端口（`voice.cpp`）。
- **玩家地址**：隧道连房主服务器前登记 `源端口 → 玩家`，`AbstractChannel#remoteAddress()` 的 hook 返回 `fd45:4f53:<ProductUserId 前 96 位>`。
- **识别自己的局域网世界**：hook NIO / KQueue / Epoll 的 `doBind` 记下本 JVM 的端口；局域网广播从 `DatagramSocket#send` hook 拿（不依赖组播回环），组播监听作后备。
- **从 mods 文件夹启动**（`SelfAttach`）：已用 `-javaagent` 启动或是专用服务器（除非设了 `ENDERLINK_HOST_PORT`）就跳过；找到自己的 jar（Forge 1.13–1.16 去 `mods` 目录找）；加载 `enderlink_attach` 调 `Agent_OnAttach`。这个库不能并进 `mc_eos_bridge`（JNI 会绑到错的类加载器）。路径含非 ASCII 字符时复制到 `%PUBLIC%\enderlink\mods` 再试。之后对已加载的类 `retransformClasses`：不能加方法，所以输入的拦截改成在 `IRETURN` 处跳回开头；已注册的 GLFW 回调在下一帧重新包装。
- 模组声明为客户端专用（Forge `acceptableRemoteVersions="*"`，1.13+ `displayTest="IGNORE_ALL_VERSION"`）。
- **自动连接**：沿类引用找到含 `connect.connecting` 的界面类，1.17+ 调 `startConnecting`，旧版 `new ConnectScreen` + `setScreen`。玩家在世界里时不连接。
- **面板**：Java2D 离屏绘制，素材运行时从游戏 jar 读（旧版本从 `widgets.png` / `toasts.png` 裁，1.20 前中文用 `unicode_page_XX.png`）。头像：正版 UUID 从 Mojang 取皮肤，其他按 `DefaultPlayerSkin` 的算法。输入框获得焦点时关闭输入法。快捷键 F9（和 Sunrise / Horizon 一样）或 Shift+F3，这两个键都不交给游戏。在世界里不能加入，加入页换成提示页：单人世界（`LocalChannel`）、多人服务器（其他连接已连上 3 秒以上，服务器列表的 ping 很快就断）、经 EnderLink 进的房间（原生层的 `connected` 行：房间号、房主、世界名、直连 / 中继、房主 UUID）。

| 版本 | 窗口 / 输入 | 面板的画法 |
|---|---|---|
| 26.x | SDL3，renderpearl | `ToastManager.extractRenderState` 末尾用游戏的 GPU API 建纹理再 blit；包装 `SDL_PollEvent` |
| 1.13 – 1.21.x | GLFW，OpenGL | hook `glfwSwapBuffers` 画并恢复 GL 状态；动态代理包装 GLFW 回调 |
| 1.7 – 1.12 | LWJGL 2 | hook `Display.update(boolean)` 用固定管线画；`Keyboard/Mouse.next()` 先交给面板，面板打开时屏蔽鼠标移动 |

## TODO

- 隧道层流压缩（LZ4 / zstd）
- 支持 Linux
