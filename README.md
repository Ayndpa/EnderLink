# mcsteam — Minecraft Java 整合包 Steam 联机桥

用法：在启动参数里加一个 `-javaagent:mcsteam-agent.jar`，对局域网开放的世界就会通过 Steam（SDR 中继 / ICE 直连）分享给 Steam 好友。好友那边会把这个世界当成**局域网世界**显示在多人游戏列表里。

不改 Minecraft 的任何代码：只 hook Netty 的两个方法，所以 1.7.10 到 1.21+、原版 / Fabric / Forge 都适用（目前只在 1.21.10 原版上测过）。

## 架构

```
好友MC ─TCP─> 本机监听端口 ──┐                     ┌──> 127.0.0.1:<LAN端口> 房主集成服务器
  (以局域网世界形式出现)      └─ mc_steam_bridge.dll ═══ Steam SDR / ICE ═══ mc_steam_bridge.dll
```

| 部分 | 作用 |
|---|---|
| `java/agent` | 入口（Java 8 字节码）：释放文件、安装转换器、启动原生层 |
| `java/hook` | `Hooks` 类，挂到 **bootstrap** 类路径上，任何类加载器里的 Netty 都能调用到 |
| `java/xform` | ASM 转换器，用独立的类加载器加载（自带 ASM，不会和游戏 / 模组加载器冲突） |
| `native/src/bridge.cpp` | 负责 Steam、隧道、局域网发现与广播。**数据传输全程不经过 Java** |

### 房主为什么不再只看到 127.0.0.1

- 每条隧道连向房主服务器时，先绑定一个本地源端口，把 `源端口 → 玩家地址` 登记到 `Hooks.PEERS`，**然后才发起连接**。
- 注入到 `io.netty.channel.AbstractChannel#remoteAddress()` 的代码会把这些回环地址换成登记的玩家地址，所以 MC 在 `channelActive` 时拿到的就已经是真实玩家的地址。
- 默认地址格式是 `fd53:7465:616d:0:<SteamID64 的 4 组十六进制>`：同一个 Steam 账号每次都相同，可以用来封禁、查日志，也能反推出 SteamID。
  例：`TunnelProbe (/[fd53:7465:616d:0:110:1:1a26:c01f]:65352) lost connection`
- `peer_address=real`：拿得到真实 IP 时用真实 IP（只有直连时才拿得到）。

### 房主端如何识别“自己开的”局域网世界

`NioServerSocketChannel#doBind` hook 记录本 JVM 实际绑定过的端口，局域网组播 `[AD]端口[/AD]` 必须命中其中之一才算数。这样就不会误把同一局域网里别人的世界，或我们自己广播的好友世界，当成自己的。

### 从 Steam 好友列表直接加入

房主开始分享后，会在 Steam 状态里写入 `connect=+mcsteam_join <SteamID>`，所以好友列表 / 邀请里会出现“加入游戏”。

1. 好友点“加入游戏”或接受邀请后，原生层收到 `GameRichPresenceJoinRequested_t`，为这个世界开一个本地端口，再通知 Java 层 `AutoJoin`。
2. `AutoJoin` **不依赖任何映射表**：先在已加载的类里找 MC 主类（静态单例 + 任务执行器），再从主类出发沿着类引用找到含有 `connect.connecting` 字符串的类，按方法签名确认它就是“连接中”界面，然后在渲染线程上调用它：
   - 1.17+：`startConnecting(Screen, Minecraft, ServerAddress, ServerData, …)`
   - 1.16 及更早：`new ConnectScreen(Screen, Minecraft, host, port)`，再调用 `setScreen`
3. **如果玩家正在某个世界里**（通过 hook `Bootstrap.connect` 发现有活动的连接），就不会强行把人拉走，只在局域网列表里显示这个世界。
4. 只要有一步对不上，就退回到“世界出现在局域网列表里”，不会比没有这个功能更差。

限制：
- 好友的 MC 必须**已经在运行**。如果没运行，Steam 会去启动 AppID 480（Spacewar），而不是 Minecraft。要解决只能用自己的 AppID，再配一个启动器。
- 可用 `auto_join=0` 关闭这个功能；`debug_autojoin=<秒>` 会在启动后指定秒数模拟一次加入请求，用于测试。

## 构建

Steamworks SDK 不在仓库里（Valve 的许可不允许公开分发 SDK 源文件）。从 <https://partner.steamgames.com> 下载 `steamworks_sdk_165.zip`，解压后让目录结构是 `third_party/steamworks/sdk/public/steam/steam_api.h`。`third_party/` 和 `out/` 都已被 `.gitignore` 忽略。

```powershell
.\build.ps1                       # -> out\mcsteam-agent.jar
.\build.ps1 -OutJar out\x.jar     # 旧 jar 被正在运行的游戏占用时用
```

需要：JDK 9+、VS 2022 Build Tools（x64）、`third_party\steamworks` 里的 Steamworks SDK 1.65，以及 ASM 9.x（默认从 Prism 的 libraries 目录读取，可用 `ASM_JAR` 环境变量指定）。

macOS 原生库必须在 Mac 上编译（产物同时支持 arm64 和 x86_64，需要 Xcode 命令行工具）。在 Mac 上运行 `sh native/build-mac.sh`，再把 `out/mac/*.dylib` 拷回 Windows 的 `out\mac\`，然后运行 `build.ps1`。这样打出来的 jar 同时包含 Windows 和 macOS 的原生库，运行时按系统自动选择。缺少 dylib 时，打出来的 jar 只支持 Windows。

## 配置

可以写在 agent 参数里（`-javaagent:mcsteam-agent.jar=k=v,k=v`），也可以用环境变量 `MCSTEAM_<KEY>`。

| key | 默认值 | 说明 |
|---|---|---|
| `appid` | 480 | Steam AppID（480 = Spacewar 测试 ID，正式发布需自己的 AppID） |
| `send_rate` | 4194304 | 固定发送速率（字节/秒）。SDK 默认只有 256 KB/s，而且**目前没有带宽估计**：设得比实际上行高会丢包重传 |
| `peer_address` | steamid | `steamid` / `real` |
| `allow_non_friends` | 0 | 允许非好友连接 |
| `host_port` | – | 固定分享某个 TCP 端口（例如本机的专用服务器） |
| `host_motd` | Dedicated server | 配合 `host_port` 使用 |
| `ip_listen` / `ip_connect` | – | **仅调试用**：直接 UDP 连接、不鉴权。不要在正式游玩时开启 |
| `p2p_connect` | – | 调试用：直接连某个 SteamID64 |

日志：Windows 在 `%LOCALAPPDATA%\mcsteam\<版本>\bridge.log`，macOS 在 `~/Library/Application Support/mcsteam/<版本>/bridge.log`。原生层的路由 / ping 统计也会出现在 MC 日志里（每 30 秒一次）。

## 已测（单机，1.21.10 原版，2026-12-02）

- 状态查询、ping、正版登录都能经隧道到达集成服务器；服务器日志显示的是 `fd53:…` 映射地址。
- 延迟：隧道额外增加约 1 ms 往返（修复 Win11 下 `Sleep(1)` 实际为 15.6 ms 的问题之后）。
- 吞吐：始终跑满 `send_rate`（4 MB/s 时 3.9 MB/s；32 MB/s 时 31 MB/s ≈ 260 Mbps），没有其他瓶颈。
- 局域网广播（TTL 0）能被本机收到，经广播出的接口地址可以连通。

**还没测**：两个真实 Steam 账号之间的 P2P / ICE 打洞，以及两个 MC 客户端完整进服。需要有一位好友配合。

## TODO

- 隧道层加 LZ4/zstd 流压缩（局域网世界的压缩阈值可能是关闭的，需先验证）
- 自适应 send_rate（按丢包率 / 延迟调整）
- macOS 版目前只验证了编译通过和 JNI 符号导出，还没有在 Mac 上实际运行过
- 支持 Linux（epoll channel、.so）
