package enderlink.overlay.lang;

/**
 * English, and the reference table: every key the overlay and the native bridge use is here, and any key missing
 * from another language falls back to this one. {0}, {1}, ... are arguments.
 *
 * <p>To add a language, copy this file (class name after the Minecraft code, e.g. {@code DeDe} for {@code de_de}),
 * translate the values and register it in {@code I18n}. Keep the panel's 200-px width in mind for short labels.
 */
public final class EnUs {
    private EnUs() {
    }

    public static final String[] TABLE = {
            // ---- panel: common
            "tab.room", "Room",
            "tab.manage", "Manage",
            "status.online", "Connected to EOS",
            "status.error", "EOS {0}, retrying",
            "status.connecting", "Connecting to EOS...",
            "status.connecting.secs", "Connecting to EOS... {0}s",
            "footer.close", "F9: Hide",
            "version.old", "pre-0.1.0",
            "route.direct", "Direct",
            "route.relay", "Relay",
            "route.unknown", "Unknown",

            // ---- panel: join
            "join.title", "Join a Room",
            "join.code", "Room code",
            "join.code.hint", "e.g. K7Q2-9FMX",
            "join.pass", "Password (leave empty if none)",
            "join.pass.hint", "None",
            "join.button", "Join",
            "join.version", "Version mismatch: host {0}, you {1}",
            "join.version.hint", "Use the same EnderLink version as the host.",
            "join.searching", "Looking for {0}",
            "join.needpw", "{0}'s room needs a password",
            "join.found", "Found {0}'s room",
            "join.help", "Once the host opens their world to LAN, they send you the room code and password. "
                    + "You connect automatically when the room is found; Ctrl+V pastes the host's invite.",
            "join.slow", "Slow network, still connecting to EOS.",
            "join.wait", "Connecting to EOS, one moment...",
            "join.wait.hint", "You can fill this in and press Join now.",
            "join.inworld", "You are still in a world",
            "join.inworld.body", "Save and quit to the title screen, then join",

            // ---- panel: inside a singleplayer world
            "sp.title", "Singleplayer World",
            "sp.body", "You are playing a singleplayer world, so you can't join someone else's room right now.",
            "sp.host", "Let friends join this world",
            "sp.host.body", "Press Esc > Open to LAN > Start LAN World. EnderLink creates a room code; open this panel to copy it for your friends.",
            "sp.join", "Join a friend's room",
            "sp.join.body", "Press Esc > Save and Quit to Title first, then open this panel and enter the room code.",

            // ---- panel: in someone else's world (a room joined through EnderLink, or any multiplayer server)
            "remote.title", "In Someone Else's World",
            "remote.host", "{0}'s room",
            "remote.route", "Connection",
            "remote.leave", "To join another room, press Esc > Disconnect first, then open this panel.",
            "server.title", "Multiplayer Server",
            "server.body", "You are on a multiplayer server, so you can't join a room right now.",
            "server.join.body", "Press Esc > Disconnect first, then open this panel and enter the room code.",

            // ---- panel: room
            "room.code", "Room code",
            "room.copy", "Copy Code",
            "room.invite", "Copy Invite",
            "room.pw", "Room password",
            "room.pw.hint", "None (anyone with the code can join)",
            "room.pw.save", "Save",
            "room.pw.clear", "Clear",
            "room.pw.rules", "4-16 letters or digits. Only applies to players who join after this.",
            "room.online", "{0} online",
            "room.locked", "● Locked",
            "room.open", "● Open",

            // ---- panel: manage
            "manage.players", "Players ({0})",
            "manage.players.none", "Nobody has joined yet.",
            "manage.kick", "Kick",
            "manage.ban", "Ban",
            "manage.settings", "Room Settings",
            "manage.lock", "Lock Room: {0}",
            "manage.unverified", "Unverified Accounts: {0}",
            "manage.unverified.na", "Not Supported",
            "manage.unverified.hint", "Offline and third-party logins can join too; premium players keep their UUID and skin. Names are not checked with Mojang and can be impersonated.",
            "option.on", "ON",
            "option.off", "OFF",
            "manage.newcode", "New Room Code",
            "manage.banned", "Banned ({0})",
            "manage.banned.none", "No banned players.",
            "manage.unban", "Unban",

            // ---- invite text (clipboard); pasting understands any language's "password" word
            "invite.code", "Room code {0}",
            "invite.password", " password {0}",

            // ---- toasts: panel actions
            "toast.copied.code", "Copied room code  {0}",
            "toast.copied.code.body", "Friends paste it on the Join page",
            "toast.copied.invite", "Copied invite",
            "toast.pw.short", "Password too short",
            "toast.pw.short.body", "At least 4 letters or digits",
            "toast.code.short", "Incomplete room code",
            "toast.code.short.body", "Room codes are 8 letters and digits",
            "toast.joining", "Joining {0}",
            "toast.joining.online", "Connects as soon as the room is found",
            "toast.joining.offline", "Searches and connects once EOS is up",

            // ---- toasts: from the native bridge
            "room.create_failed", "Couldn't create the room",
            "room.created", "Room created  {0}",
            "room.created.body", "Share it with friends · F9: panel",
            "room.of", "{0}'s room",
            "code.changed", "Room code changed  {0}",
            "code.changed.body", "The old code no longer works",
            "player.joined", "{0} joined your world",
            "player.joined.route", "Connection: {0}",
            "player.left", "{0} left",
            "player.kicked", "Kicked {0}",
            "player.kicked.body", "They can rejoin unless banned",
            "player.banned", "Banned {0}",
            "player.banned.body", "Unban on the Manage tab",
            "player.unbanned", "Unbanned {0}",
            "pw.set", "Room password set",
            "pw.set.body", "New players need {0}",
            "pw.cleared", "Room password cleared",
            "pw.cleared.body", "Anyone with the room code can join",
            "lock.on", "Room locked",
            "lock.on.body", "No new players; those inside can stay",
            "lock.off", "Room unlocked",
            "lock.off.body", "Players can join again",
            "unverified.on", "Unverified accounts allowed",
            "unverified.on.body", "Offline and third-party logins can join",
            "unverified.off", "Verified accounts only",
            "unverified.off.body", "Joining players must be verified by Mojang",
            "version.mismatch", "EnderLink version mismatch",
            "version.mismatch.toast", "Host {0}, you {1}",
            "reject.needpw", "This room needs a password",
            "reject.badpw", "Wrong room password",
            "reject.password.body", "Enter the password and join again",
            "reject.locked", "Room is locked",
            "reject.locked.body", "The host isn't accepting new players",
            "reject.banned", "You were banned by the host",
            "reject.kicked", "You were kicked by the host",
            "reject.version", "EnderLink version mismatch",
            "reject.version.body", "Use the same EnderLink version as the host",
            "reject.notfound", "Invalid room code or the room has closed",
    };
}
