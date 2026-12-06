# EnderLink：和朋友联机玩 Sunrise

[Sunrise](https://playsunrise.net) 是用 Rust 重写的 Minecraft Java 版 26.3。EnderLink 让你不开服务器、不做端口映射，用一个**房间号**就能和朋友联机：房主在游戏里“对局域网开放”，把房间号发给朋友，朋友输入房间号，房间就会出现在他的“多人游戏 → 局域网世界”里。能直连就直连，连不上会自动走中继（Epic Online Services）。

- 只用 Sunrise 的公开模组接口（原生模组），Sunrise 更新后启动器会自动重新编译，不用等 EnderLink 更新。
- 不改游戏文件和存档，不需要 Epic 账号。
- 目前只支持 Windows。

本分支是 [Ayndpa/EnderLink](https://github.com/Ayndpa/EnderLink) 仓库的 Sunrise 版：Minecraft Java 版在 [`main` 分支](https://github.com/Ayndpa/EnderLink)，Horizon 版在 [`horizon` 分支](https://github.com/Ayndpa/EnderLink/tree/horizon)（Sunrise 由 Horizon 改名而来），泰拉瑞亚版在 [Ayndpa/EnderLink-Terraria](https://github.com/Ayndpa/EnderLink-Terraria)。下载见 [Releases](https://github.com/Ayndpa/EnderLink/releases?q=sunrise)（标签 `sunrise-v…`）。房间和 Minecraft Java 版、Horizon 版互通：Java 版或 Horizon 玩家开的 26.3 世界，Sunrise 玩家输房间号就能进，反过来也一样（双方的 EnderLink 都要是支持互通的新版本）。泰拉瑞亚版的房间不通。

## 安装

1. 先在 Sunrise 启动器里装好 Sunrise，至少点一次“开始游戏”。注意游戏版本：Sunrise 在 Dev 2026-12-02 改了模组的界面接口，EnderLink 有两个安装程序，一个给 Dev 2026-12-02 及之后的版本，一个给 Nightly 2026-11-19，要和实例用的版本对上（启动器的“版本”页能看到）。
2. 下载并运行 `enderlink-sunrise-setup.exe`（启动器开着也没关系）。
3. 有多个实例时选一个；然后按提示关掉游戏、按回车。启动器会在你电脑上编译 EnderLink 模组：**第一次要下载几百 MB 的编译工具**，之后几秒钟就好。
4. 在启动器里选这个实例，点“开始游戏”。主菜单左上角显示 `EnderLink v… · F9` 就说明装好了。

> EnderLink 是**原生模组**：它和你运行的其他程序一样，不在沙盒里。源代码就在实例的 `sunrise-native-mods\enderlink.smod` 里（一个 zip），可以自己看。

更新：下载新版安装程序再运行一次。卸载：删掉实例里的 `sunrise-native-mods\enderlink.smod`，去掉 `sunrise-mods.txt` 里的 `mod.enderlink:true`，在启动器的“模组”页重新构建。

## 开房（房主）

1. 进入你的世界，Esc → **对局域网开放** → 创建局域网世界。
2. 右上角弹出“房间已创建 XXXX-XXXX”。按 **F9** 打开面板，点 **复制邀请** 发给朋友。

在面板里还可以设置房间密码（4–16 位字母或数字）、锁定房间、更换房间号，以及踢出 / 封禁 / 解封玩家。关掉局域网或退出世界，房间就关了。

## 加入（朋友）

1. 在主菜单（或任何界面）按 **F9**。
2. 填房间号，有密码就填密码（按 **Ctrl+V** 可以直接粘贴房主发来的邀请），点 **加入**。
3. 右上角弹出“已找到 …”后，进 **多人游戏**，房间会出现在下面的 **局域网世界** 里，名字以 `[EnderLink]` 开头，点它进入。

有人加入、离开或被拒绝（密码错误、房间已锁定等）时，右上角会弹出通知。

## 常见问题

**为什么是 F9，不是 Shift+F3？**
Sunrise 先处理 F3 的调试快捷键，模组拦不住，在世界里按 Shift+F3 会顺带打开调试界面。所以默认用 F9；Shift+F3 也能用。

**为什么不能直接自动进入，还要去局域网世界里点？**
Sunrise 的模组接口目前不提供“连接服务器”。要做到自动进入只能改游戏代码，那样每次 Sunrise 更新 EnderLink 都要跟着更新。

**弹出“Windows 防火墙已阻止此应用的部分功能”？**
加入房间时 `enderlink-bridge.exe` 会监听一个本机端口，让局域网列表能连上它。点“取消”也能正常联机：它只接受来自本机的连接。

**一直显示“正在连接 EOS”？**
网络慢的时候要等十几秒到一分钟。如果一直连不上，把 `%LOCALAPPDATA%\enderlink\sunrise\<版本>\bridge.log` 发给开发者。

**提示“EnderLink 版本不一致”？**
房主和朋友的 EnderLink 协议对不上，通常是有人用的是旧版。大家都更新到最新版就行（版本号显示在面板最下面）。和 Java 版、Horizon 版之间也是这样。

**中文世界名在局域网世界里变成了“房主 - 房间号”？**
游戏按 Latin-1 读局域网广播，中文会变成乱码，所以世界名里有中文时，列表里显示 `[EnderLink] 房主 - 房间号`。完整的世界名在“已找到”通知和面板里能看到。

**离线账号（非正版）能进吗？**
和原版局域网一样：房主用正版账号时，世界是正版验证模式，朋友也要用正版账号。

## 开发

构建方法和实现细节见 [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md)。

## 许可

[MIT](LICENSE)。本项目与 Mojang、Microsoft、Sunrise 项目、Epic Games 无关。
