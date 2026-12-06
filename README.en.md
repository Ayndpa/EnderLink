**English** | [简体中文](README.md)

# EnderLink: play Minecraft Java Edition with friends

No server to run and no account to sign up for. If you use a mod loader, just drop the jar into your mods folder. The host opens their world to LAN and sends friends a **room code**; friends type it in and they're in. Players connect directly when possible and go through a relay automatically when not.

- Works on 1.7.10 through the latest version: vanilla, Fabric, Forge and modpacks.
- Windows and macOS.
- No Steam or Epic account needed.

For [Sunrise](https://playsunrise.net) (the Rust rewrite), see the [`sunrise` branch](https://github.com/Ayndpa/EnderLink/tree/sunrise) of this repository and Horizon on the [`horizon` branch](https://github.com/Ayndpa/EnderLink/tree/horizon). The Terraria version is at [Ayndpa/EnderLink-Terraria](https://github.com/Ayndpa/EnderLink-Terraria).

## Download

| File | What it's for |
|---|---|
| [`enderlink.jar`](https://github.com/Ayndpa/EnderLink/releases/latest/download/enderlink.jar) | EnderLink itself. Host and friends use the same file, and updating only ever means replacing it ([all versions](https://github.com/Ayndpa/EnderLink/releases)) |
| [`enderlink-setup.exe`](https://github.com/Ayndpa/EnderLink/releases/download/setup-v0.1.0/enderlink-setup.exe) | Windows setup helper. Download it once and keep using it for later jar updates |
| [`enderlink-setup-macos.zip`](https://github.com/Ayndpa/EnderLink/releases/download/setup-v0.1.0/enderlink-setup-macos.zip) | macOS setup helper (unzips to `enderlink-setup.app`), same as above |

## Install

### Fabric / Forge / NeoForge: drop it into the mods folder

Put `enderlink.jar` into your instance's `mods` folder and start the game; no launch options to change. This works with Fabric (including Quilt), Forge and NeoForge from 1.7.10 to the latest version.

- The host and each friend just need EnderLink installed, and they may install it differently (one in mods, another with `-javaagent` works fine). Forge won't refuse someone because the other side didn't install it as a mod. Servers don't need it.
- To update: close the game and replace the old jar in mods with the new one.
- On Java 21 and later the log shows `WARNING: A Java agent has been loaded dynamically`. That's expected and harmless.
- Vanilla (no mod loader) has no mods folder: use the setup helper or the manual install below. If you already installed it with `-javaagent`, also putting it in mods is fine; only one copy runs.

### With the setup helper (recommended for vanilla)

1. Open the setup helper and drag `enderlink.jar` into the window. If the jar is in the same folder as the helper, it is picked up automatically.
2. Click **Copy**.
3. Paste it into your launcher's **JVM arguments** (the helper shows where each launcher keeps them, and so does the table below).

The helper copies the jar to a fixed place (`C:\Users\Public\enderlink` on Windows, `/Users/Shared/enderlink` on macOS), so you can delete the downloaded jar afterwards. To update, close the game and drag the new jar in again; the launcher arguments stay the same.

**On macOS, the first time** you open it you'll be told the developer cannot be verified. Click "Done", then go to **System Settings → Privacy & Security** and click **Open Anyway** near the bottom.

### Manual install

Add a **JVM argument** (Java argument) to your game instance in the launcher:

```
-javaagent:<full path to enderlink.jar>
```

For example `-javaagent:D:\Games\enderlink.jar`. Best avoid spaces and non-ASCII characters in the path.

### Where launchers keep JVM arguments

| Launcher | Location |
|---|---|
| Prism / MultiMC | Edit Instance → Settings → Java → JVM arguments |
| HMCL | Game Settings → Advanced Settings → JVM Arguments |
| PCL | Version Settings → Settings → Advanced Launch Options → Game JVM Arguments |
| Official launcher | Installations → Edit → More Options → JVM Arguments (add it at the front, separated by a space) |

Once installed, press **F9** (or **Shift+F3**) in game to open the EnderLink panel.

## Hosting

1. Enter your world, press Esc → **Open to LAN** → Start LAN World.
2. Press **F9**: the **Room** tab shows your 8-character room code.
3. Click **Copy Invite** and send it to your friends.

To control who can join:

- **Room password**: enter one on the **Room** tab (4–16 letters or digits) and click **Save**. It only applies to players who join afterwards.
- On the **Manage** tab:
  - **Kick**, **Ban** and **Unban** players;
  - **Lock Room**: no new players can join; those already in are unaffected;
  - **New Room Code**: the old code stops working immediately.

![Room](docs/room.png)
![Manage](docs/manage.png)

(Screenshots show the Chinese UI; the panel follows your game language.)

## Joining

1. Press **F9** in the main menu or in game.
2. Enter the room code, and the password if there is one. **Ctrl+V** pastes the host's invite and fills in both fields.
3. Click **Join**. You connect automatically once the room is found.

![Join](docs/join.png)

Notifications pop up in the top right when someone joins, leaves or is turned away (for example a wrong password or a locked room).

![Notifications](docs/toasts.png)

## FAQ

**Stuck on "Connecting to EOS..."?**
EnderLink first has to connect to the online service, which can take from a few seconds to a minute on a slow network. You can enter the room code and click Join in the meantime; you'll connect as soon as it's ready. If it never connects, send the log file to the host or the developer:

- Windows: `%LOCALAPPDATA%\enderlink\<some characters>\bridge.log`
- macOS: `~/Library/Application Support/enderlink/<some characters>/bridge.log`

**"Version mismatch"?**
The host's and a friend's EnderLink don't speak the same protocol, usually because someone is on an old release (the version is shown at the bottom of the F9 panel). Everyone should download the latest release. Friends playing [Sunrise](https://playsunrise.net) or [Horizon](https://playhorizon.dev) can join 26.3 rooms too, with the matching EnderLink from the `sunrise` / `horizon` branch.

**Can offline (non-premium) accounts join?**
Yes. Vanilla LAN worlds only let in premium accounts; EnderLink turns on **Unverified Accounts** (Manage tab) by default, so offline and third-party logins can join too. Premium players still play with their own UUID and skin (EnderLink looks them up with Mojang), so their inventory and position in the save are the same as in a verified world. Turn the option off to let in premium accounts only. To keep strangers out, set a room password or lock the room once everyone is in.

**Does my input method get in the way of typing the room code?**
No. The system input method (IME) is turned off while the code field has focus, so you can type letters directly.

**Why doesn't the panel follow my resource pack?**
The panel uses the vanilla assets of your installed game and doesn't read resource packs.

**Which versions are supported?**
1.7.10 and later, including 26.x (OpenGL and Vulkan). Tested on 1.7.10, 1.12.2, 1.21.10, 26.3 and the 26.4 snapshots.

**Does Simple Voice Chat work?**
Yes. The host and friends just install the voice chat mod; nothing to configure. EnderLink carries voice over the same connection (direct when possible, otherwise relayed). Everyone needs EnderLink 0.3.0 or later.

**Will it affect my game or saves?**
It doesn't modify game files or saves. If the panel runs into an error it closes itself and the game carries on.

## Development

Building and implementation details: [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md) (Chinese).

## License

[MIT](LICENSE). Not affiliated with Mojang, Microsoft or Epic Games.
