[English](README.en.md) | **简体中文**

# EnderLink：和朋友联机玩 Minecraft Java 版

不用开服务器，不用注册账号；装了模组加载器的，把 jar 丢进 mods 文件夹就能用。房主在游戏里“对局域网开放”，把**房间号**发给朋友，朋友输入房间号就能进来。能直连就直连，连不上会自动走中继。

- 支持 1.7.10 到最新版，原版、Fabric、Forge 和各种整合包都能用。
- 支持 Windows 和 macOS。
- 不需要 Steam 或 Epic 账号。

用 Rust 重写的 [Sunrise](https://playsunrise.net) 请看本仓库的 [`sunrise` 分支](https://github.com/Ayndpa/EnderLink/tree/sunrise)，Horizon 版在 [`horizon` 分支](https://github.com/Ayndpa/EnderLink/tree/horizon)，泰拉瑞亚版在 [Ayndpa/EnderLink-Terraria](https://github.com/Ayndpa/EnderLink-Terraria)。

## 下载

| 文件 | 用途 |
|---|---|
| [`enderlink.jar`](https://github.com/Ayndpa/EnderLink/releases/latest/download/enderlink.jar) | 联机本体，房主和朋友用的是同一个文件。每次更新只需要换这个文件（[所有版本](https://github.com/Ayndpa/EnderLink/releases)） |
| [`enderlink-setup.exe`](https://github.com/Ayndpa/EnderLink/releases/download/setup-v0.1.0/enderlink-setup.exe) | Windows 安装助手，下载一次就行，以后更新 jar 也继续用它 |
| [`enderlink-setup-macos.zip`](https://github.com/Ayndpa/EnderLink/releases/download/setup-v0.1.0/enderlink-setup-macos.zip) | macOS 安装助手（解压出 `enderlink-setup.app`），同上 |

## 安装

### 装了 Fabric / Forge / NeoForge：直接放进 mods 文件夹

把 `enderlink.jar` 放进游戏实例的 `mods` 文件夹，启动游戏就行，不用改任何参数。1.7.10 到最新版的 Fabric（含 Quilt）、Forge、NeoForge 都适用。

- 房主和朋友各自装好 EnderLink 就行，装法可以不一样（一边放 mods、一边用 `-javaagent` 也能联机）；Forge 不会因为对方没把它当模组装而拒绝进入。服务器不需要装。
- 以后更新：关掉游戏，用新 jar 替换 mods 里的旧 jar。
- Java 21 及以上会在日志里打印一行 `WARNING: A Java agent has been loaded dynamically`，这是正常的，不影响使用。
- 原版（没有模组加载器）没有 mods 文件夹，请用下面的安装助手或手动安装。已经用 `-javaagent` 装过的，再放进 mods 也没关系，只会生效一份。

### 用安装助手（原版推荐）

1. 打开安装助手，把 `enderlink.jar` 拖进窗口。如果 jar 和安装助手放在同一个文件夹里，打开后会自动识别，不用拖。
2. 点 **复制参数**。
3. 粘贴到启动器的 **JVM 参数**里（安装助手里写了各个启动器的位置，下面的表格也有）。

安装助手会把 jar 复制到一个固定位置（Windows 是 `C:\Users\Public\enderlink`，macOS 是 `/Users/Shared/enderlink`），所以下载的 jar 之后可以删掉。以后更新，只要关掉游戏，把新 jar 再拖进去一次，启动器里的参数不用改。

**macOS 第一次打开时**会提示“无法验证开发者”。点“完成”，然后到 **系统设置 → 隐私与安全性**，在页面下方点 **仍要打开**。

### 手动安装

在启动器里给游戏实例加一条 **JVM 参数**（Java 参数）：

```
-javaagent:<enderlink.jar 的完整路径>
```

例如 `-javaagent:D:\Games\enderlink.jar`。路径里最好不要有空格和中文。

### 各启动器里填参数的位置

| 启动器 | 位置 |
|---|---|
| Prism / MultiMC | 编辑实例 → 设置 → Java → JVM 参数 |
| HMCL | 游戏设置 → 高级设置 → Java 虚拟机参数 |
| PCL | 版本设置 → 设置 → 高级启动选项 → 游戏 Java 虚拟机参数 |
| 官方启动器 | 安装 → 编辑 → 更多选项 → JVM 参数（加在最前面，用空格隔开） |

装好后进入游戏，按 **F9**（或 **Shift+F3**）就能打开联机面板。

## 开房（房主）

1. 进入你的世界，按 Esc → **对局域网开放** → 创建局域网世界。
2. 按 **F9**，在「房间」页能看到 8 位房间号。
3. 点 **复制邀请**，发给朋友。

想控制谁能进，可以：

- **设置房间密码**：在「房间」页填密码（4–16 位字母或数字）后保存。只影响之后加入的人。
- 在「管理」页：
  - **踢出**、**封禁**、**解封**玩家；
  - **锁定房间**：不再接受新玩家，已经在里面的人不受影响；
  - **更换房间号**：旧房间号立刻失效。

![房间](docs/room.png)
![管理](docs/manage.png)

## 加入（朋友）

1. 在主菜单或游戏里按 **F9**。
2. 填房间号；有密码就也填上。按 **Ctrl+V** 可以直接粘贴房主发来的邀请，两个框会一起填好。
3. 点 **加入**，找到房间后会自动连进去。

![加入](docs/join.png)

有人加入、离开，或者被拒绝时（比如密码错误、房间已锁定），右上角会弹出通知。

![通知](docs/toasts.png)

## 常见问题

**一直显示“正在连接 EOS”？**
刚启动时要先连上联机服务，网络慢的时候可能要等十几秒到一分钟。这时可以先把房间号填好并点加入，连上之后会自动进入。如果一直连不上，把日志文件发给房主或开发者：

- Windows：`%LOCALAPPDATA%\enderlink\<一串字符>\bridge.log`
- macOS：`~/Library/Application Support/enderlink/<一串字符>/bridge.log`

**提示“EnderLink 版本不一致”？**
房主和朋友的 EnderLink 协议对不上，通常是有人用的是旧版（版本号显示在 F9 面板最下面）。请大家都到 Releases 下载最新版。用 [Sunrise](https://playsunrise.net) 或 [Horizon](https://playhorizon.dev) 的朋友也能进 26.3 的房间，他们要用 `sunrise` / `horizon` 分支发布的对应版本。

**离线账号（非正版）能进吗？**
能。原版局域网世界只放行正版账号；EnderLink 默认打开了「管理」页的 **允许未验证账号**，离线或第三方登录的玩家也能进。这时正版玩家仍会用自己的 UUID 和皮肤（EnderLink 会向 Mojang 查询），存档里的背包、位置和正版验证时一样。只想让正版玩家进来，就把这个选项关掉。如果不想让陌生人进来，请设置房间密码，或在人到齐后锁定房间。

**输入房间号时打出来的是中文？**
不会。输入框获得焦点时会自动暂时关闭输入法，直接打字母就行。

**面板的样式为什么没有跟着我的资源包变？**
面板用的是你本机游戏自带的原版素材，不读取资源包。

**支持哪些版本？**
1.7.10 及以后的版本都可以，包括 26.x（OpenGL 和 Vulkan 都行）。目前在 1.7.10、1.12.2、1.21.10、26.3 和 26.4 快照上测试过。

**能用 Simple Voice Chat（简单语音聊天）吗？**
能。房主和朋友都装上语音模组即可，不需要改任何设置：EnderLink 会自动把语音也走同一条连接（能直连就直连，否则经中继）。房主和朋友都需要用 EnderLink 0.3.0 或更新的版本。

**会影响游戏或存档吗？**
不会修改游戏文件和存档。面板如果出错会自动关闭，游戏照常运行。

## 开发

构建方法和实现细节见 [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md)。

## 许可

[MIT](LICENSE)。本项目与 Mojang、Microsoft、Epic Games 无关。
