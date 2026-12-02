# mcsteam — Minecraft Java 整合包 EOS 联机桥（`eos` 分支）

> 这是 **Epic Online Services（EOS）版**。Steam 版在 `steam` 分支。

用法：在启动参数里加一个 `-javaagent:mcsteam-agent.jar`，房主对局域网开放的世界会得到一个 8 位**房间号**，房主还可以设置**房间密码**。好友输入房间号（和密码）后，这个世界会以**局域网世界**的形式出现在他的多人游戏列表里，数据走 EOS P2P：能打洞就直连，打不通就经 Epic 中继。

- 不需要 Steam，也不需要 Epic 账号：匿名登录（设备 ID），只靠房间码找房间。
- 不做 Epic 账号登录和好友：EOS SDK 没有删除好友的接口，加好友的接口也只在部分平台开放，游戏里没法完整管理好友。
- 不改 Minecraft 的任何代码：只 hook Netty 的 3 个方法，所以 1.7.10 到 1.21+、原版 / Fabric / Forge 都适用（目前只在 1.21.10 原版上测过）。

## 快速使用（Windows + Prism）

```powershell
.\start.ps1                    # 启动游戏（实例默认 1.21.10）
.\start.ps1 -ShowCode          # 房主：开了局域网后查看并复制房间号
.\start.ps1 -RoomPassword ABCD1234             # 房主：启动时就给房间设密码
.\start.ps1 -Join K7Q2-9FMX -Password ABCD1234 # 好友：加入（游戏已开着也行）
```

### 游戏内面板（Shift+F3）

游戏里按 **Shift+F3** 打开面板。面板是 **Minecraft 原版风格**：素材全部在运行时从你本机安装的游戏里读取，mcsteam 自己不带任何游戏素材。具体用到的有：

- 按钮、文本框、标签页的贴图（`textures/gui/sprites/widget/*`，按 `.mcmeta` 的九宫格参数拼接）；
- 系统通知和进度通知的底框；
- 默认皮肤的头像（alex、steve 等 9 个）；
- 位图字体：英文用 `ascii.png`，中文用启动器资源目录里的 Unifont（`unifont.zip`）。

配色用 MC 的格式代码颜色，文字带 MC 式阴影；输入框光标是闪烁的 `_`。面板内容取决于你有没有开房：

- **没开房**：只有「加入房间」：填房间号和房间密码（没有就留空），回车或点「加入」，找到房间后自动连上。Tab 在两个输入框之间切换；Ctrl+V 可以直接粘贴房主复制的邀请（「房间号 XXXX-XXXX 密码 YYYY」，两个框会一起填好）。
- **对局域网开放之后**：变成两页（Tab 切换）：
  - **房间**：房间号（复制房间号 / 复制邀请）、房间密码（设置、修改、清除）、是否锁定、在线人数。
  - **管理**：在线玩家及连接方式（直连 / 中继），可以**踢出**、**封禁**；**锁定房间**（不再接受新玩家，已在房间里的人不受影响）；**更换房间号**（旧号立刻失效）；封禁列表，可以**解封**。

开房、有人加入或离开、被拒绝（需要密码 / 密码错误 / 房间已锁定 / 被封禁 / 被踢出）、复制成功时，右上角会弹出 MC 样式的通知。

![房间](docs/room.png)
![管理](docs/manage.png)
![加入](docs/join.png)
![通知](docs/toasts.png)

**跟随游戏的界面尺寸**：整个面板按 MC 的 GUI 像素排版，1 个 GUI 像素 = GUI scale 个屏幕像素，所以面板和游戏自己的菜单一样大，而且像素是对齐的。26.x 直接读取游戏当前的 GUI scale；旧版本读取 `options.txt` 里的 `guiScale`，用 MC 自己的算法计算“自动”对应的值，文件变化时会重新读取。

**输入法**：房间号和房间密码都只用字母和数字（密码 4–16 位，不区分大小写）。输入框获得焦点时，会临时关掉系统输入法，失去焦点后恢复：26.x 是停止 SDL 文字输入，Windows 上的旧版本是用 `ImmAssociateContext` 把输入法从游戏窗口上解绑。字符直接从按键事件里取，所以开着中文输入法也不会被吞。

**资源包**：面板只读原版素材，不会跟随资源包。这是为了用同一套代码支持所有版本而做的取舍。

**各渲染后端**：

| 版本 | 窗口 / 输入 | 渲染 | 面板的画法 |
|---|---|---|---|
| 26.x | SDL3 | renderpearl：OpenGL / **Vulkan** / D3D12 呈现 | 在 `ToastManager.extractRenderState` 结束时（GUI 的最上层），用游戏自己的 GPU API 创建纹理，再通过 `GuiGraphicsExtractor` 的 blit 画出来，所以**哪个后端都能显示**，坐标也天然就是 GUI 坐标。输入：给 `SDLEvents.SDL_PollEvent` 包一层，面板打开时由面板消费事件 |
| 1.13 – 1.21.x | GLFW | OpenGL | hook `glfwSwapBuffers`，在每帧呈现前用自己的着色器画纹理，并完整保存和恢复改动过的 GL 状态；输入：用动态代理包装 `glfwSet{Key,Char,CharMods,MouseButton,CursorPos,Scroll}Callback` |
| ≤ 1.12 | LWJGL 2 | OpenGL | 暂无面板，联机功能不受影响 |

UI 都用 Java2D 离屏绘制（最近邻缩放，保持像素风格），只在内容变化时重绘。26.x 的类名不混淆，renderpearl 的接口都通过反射按名字查找，所以某个快照改了接口时只会让面板失效，游戏照常运行。面板任何一步出错都会自动关闭面板，不影响游戏。用 `overlay=0` 可以完全禁用面板。

其他启动器 / macOS：在 JVM 参数里加 `-javaagent:/路径/mcsteam-agent.jar` 即可。加入时用环境变量 `MCSTEAM_JOIN=房间码`，或者把房间码写进 `<状态目录>/join.request`。

## 架构

```
好友MC ─TCP─> 本机监听端口 ──┐                         ┌──> 127.0.0.1:<LAN端口> 房主集成服务器
  (以局域网世界形式出现)      └─ mc_eos_bridge ═══ EOS P2P（直连 / 中继）═══ mc_eos_bridge
                                 └──── EOS Lobby：SHA-256(房间码) → 房主 ProductUserId ────┘
```

| 部分 | 作用 |
|---|---|
| `java/agent` | 入口（Java 8 字节码）：释放文件、读取 jar 里的 `eos.properties`、安装转换器、启动原生层；`AutoJoin` 负责自动连接 |
| `java/hook` | `Hooks` 类，挂到 **bootstrap** 类路径上，任何类加载器里的 Netty 都能调用到 |
| `java/xform` | ASM 转换器，用独立的类加载器加载（自带 ASM，不会和游戏 / 模组加载器冲突） |
| `native/src/bridge_eos.cpp` | 负责 EOS 登录、大厅、P2P 隧道、局域网发现与广播。**数据传输全程不经过 Java** |

### 房间码与安全

- 房主创建一个公开大厅，可搜索的属性**只有 `SHA-256(房间码)`**。所以就算有人能列出所有大厅，看到的也只是哈希。
- 客户端用房间码的哈希搜索到大厅，拿到房主的 ProductUserId。建立每条隧道时，客户端都要发送**明文房间码**，房主核对通过才接入，否则直接拒绝。
- 房间码 8 位，字符集去掉了 0/O/1/I/L，每次启动随机生成（可用 `room_code` 固定）。关闭局域网或退出游戏时大厅随之删除。
- 房间密码可选（字母和数字，4–16 位，不区分大小写）。大厅属性里只公开“是否需要密码”，密码本身随隧道请求发给房主核对，不会出现在大厅里。改密码只影响之后加入的人。
- 房主可以锁定房间、踢出或封禁玩家（按 EOS 设备身份封禁，本次游戏内有效）、更换房间号。被拒绝的一方会收到原因：房间号不对 / 需要密码 / 密码错误 / 房间已锁定 / 已被封禁 / 已被踢出。

### 传输细节

- EOS P2P 单个包最多 1170 字节：每条 TCP 连接占一个可靠有序的 channel（客户端→房主用 1..127，反方向在此基础上加 `0x80`），TCP 数据流被拆成多个包发送。
- EOS SDK 不是线程安全的，所以**所有 EOS 调用都在 pump 线程上**。TCP 读线程只负责把数据放进队列，并在队列超过 8 MB 时阻塞，起到背压作用。

### 房主为什么不再只看到 127.0.0.1

- 每条隧道连向房主服务器之前，先绑定本地源端口，把 `源端口 → 玩家地址` 登记到 `Hooks.PEERS`。
- 注入到 `io.netty.channel.AbstractChannel#remoteAddress()` 的代码会把回环地址换成登记的玩家地址。
- 玩家地址格式是 `fd45:4f53:<ProductUserId 前 96 位>`：同一个 EOS 用户每次都相同，可以用来封禁和查日志。
  例：`fd45:4f53:0002:1a74:4620:4362:abdc:81ef`

### 房主端如何识别“自己开的”局域网世界

`NioServerSocketChannel#doBind` hook 记录本 JVM 实际绑定过的端口，局域网组播 `[AD]端口[/AD]` 必须命中其中之一才算数。

### 自动连接（AutoJoin）

`start.ps1 -Join`、`join.request` 文件，或者解析到的房间带有加入请求时，`AutoJoin` 会让正在运行的游戏直接连接。它**不依赖任何映射表**：找到 MC 主类后，沿着类引用找到含有 `connect.connecting` 的界面类，然后在渲染线程上调用它：1.17+ 调用 `startConnecting(...)`，旧版本则 `new ConnectScreen(...)` 再调用 `setScreen`。玩家正在某个世界里时（由 `Bootstrap.connect` hook 判断），不会强行把人拉走，只把世界放进局域网列表。

## 构建

EOS SDK 和凭据都不在仓库里：

1. 从 <https://dev.epicgames.com/portal> 下载 EOS **C SDK**，解压后让目录结构是 `third_party/eos/SDK/Include/eos_sdk.h`。
2. 把 `eos.example.properties` 复制为 `eos.local.properties`（已被 git 忽略），填入产品的 product / sandbox / deployment / client id 和 secret。
   - 必须用 **Live** 沙盒和部署：Dev / Stage 只允许“玩家组”里的账号登录，匿名设备登录会被拒（`deployment_user_access_forbidden`）。
   - 客户端策略要允许 Lobbies（例如预设的 Peer2Peer 策略）。P2P 本身不需要额外权限。
3. 构建：

```powershell
.\build.ps1                       # -> out\mcsteam-agent.jar（凭据会打包进 jar）
.\build.ps1 -OutJar out\x.jar     # 旧 jar 被正在运行的游戏占用时用
```

**注意：jar 里包含 client secret。** 游戏客户端要连 EOS 就必须带上它（EOS 的设计如此，权限由客户端策略限制）。所以可以把 jar 发给朋友，但不要公开上传。

macOS：在 Mac 上运行 `sh native/build-mac.sh`（产物同时支持 arm64 和 x86_64），把 `out/mac/libmc_eos_bridge.dylib` 拷回 Windows 的 `out\mac\`，再运行 `build.ps1`，打出的 jar 就同时支持 Windows 和 macOS。

## 配置

可以写在 agent 参数里（`-javaagent:mcsteam-agent.jar=k=v,k=v`），也可以用环境变量 `MCSTEAM_<KEY>`。

| key | 默认值 | 说明 |
|---|---|---|
| `join` | – | 启动时就去查找的房间码（逗号分隔），只放进局域网列表 |
| `room_code` | 随机 | 固定自己的房间码 |
| `room_password` | 无 | 开房时就设置的房间密码（`start.ps1 -RoomPassword`） |
| `auto_join` | 1 | 收到加入请求时自动连接 |
| `name` | MC 用户名 | 房间里显示的房主名 |
| `host_port` / `host_motd` | – | 固定分享某个 TCP 端口（例如本机的专用服务器） |
| `overlay` | 1 | 游戏内面板（Shift+F3）和通知 |
| `debug_new_device` | 0 | **仅测试用**：删除并重建本机的设备 ID，让同一台电脑上的两个进程拿到不同的 EOS 身份 |

状态目录（`room.txt`、`join.request`）：Windows 为 `%LOCALAPPDATA%\mcsteam`，macOS 为 `~/Library/Application Support/mcsteam`。日志在其下的 `<版本>\bridge.log`。

## 已测（单机，1.21.10 原版，2026-12-02）

- 匿名登录（Live 沙盒）→ 创建大厅 → 另一个 EOS 身份用房间码找到大厅 → P2P **直连**建立。
- 吞吐：20 MB 用时 0.86 s，约 23 MB/s（195 Mbps）。
- 真实的 1.21.10 客户端：通过 `join.request` 解析到房间，MC 登录握手（协议 773）经 EOS 隧道到达房主侧服务器。房主看到的地址是 `fd45:4f53:…`。
- 真实游戏里“对局域网开放”后会自动开房，并生成房间码。
- 游戏内面板（1.21.10，Windows）：Shift+F3 开关、悬停高亮、输入和 Ctrl+V 粘贴房间码、按回车加入后自动连上房主、复制房间码、房主端的玩家列表（显示直连标记）、各类通知。
- 游戏内面板（26.4-snapshot-5，Windows，AMD RX 9070 XT）：**Vulkan** 和 **OpenGL** 两个后端都能显示面板和通知；SDL 输入、切换标签、粘贴房间码、回车加入后自动连接都正常；界面尺寸改为 2 时面板随之缩小；背景变暗正常。

**还没测**：跨网络（不同 NAT）的打洞 / 中继；两台电脑之间完整进服；macOS 实机运行。

## TODO

- 隧道层加 LZ4/zstd 流压缩
- LWJGL 2（1.12 及更早）的面板：hook `Display.update`
- 支持 Linux（epoll channel、.so）
