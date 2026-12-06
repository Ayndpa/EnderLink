// enderlink-bridge: process entry. Talks to the game over stdin / stdout, one line per message.
//
// stdin  (game -> bridge):  "cfg key=value" lines, then "start", then commands (see RunCommand in pump.cpp).
//                           EOF (the game exited or crashed) stops the bridge: the lobby is destroyed and we exit.
// stdout (bridge -> game):  <type>\t<field>\t<field>..., with \\ \t \n escaped inside fields (see Emit in core.cpp)
//   V\t<version>                     once, right away
//   L\t<message>                     log line
//   S\t<state>                       panel state ("key\tvalue" lines), sent when it changes
//   E\t<kind>\t<title>\t<body>       toast (join / leave / found: kind is "<kind>;<uuid>", the player's Minecraft UUID or empty)
//   J\t<port>\t<title>\t<uuid>       a room the player asked to join was found: connect to 127.0.0.1:<port>
//                                    (uuid: the host's Minecraft UUID, may be empty)

#include "bridge.h"

#ifdef _WIN32
#include <fcntl.h>
#include <io.h>
#endif

static bool ReadLine(std::string &out) {
    out.clear();
    int c;
    while ((c = fgetc(stdin)) != EOF) {
        if (c == '\n') break;
        if (c != '\r') out.push_back((char)c);
    }
    return c != EOF || !out.empty();
}

int main() {
#ifdef _WIN32
    _setmode(_fileno(stdin), _O_BINARY);
    _setmode(_fileno(stdout), _O_BINARY);
#endif
    setvbuf(stdout, nullptr, _IOFBF, 1 << 16);
    Emit('V', {kVersion});
    std::string line;
    bool started = false;
    while (ReadLine(line)) {
        if (!started) {
            if (line.compare(0, 4, "cfg ") == 0) {
                size_t eq = line.find('=', 4);
                if (eq != std::string::npos) g_cfg[line.substr(4, eq - 4)] = line.substr(eq + 1);
            } else if (line == "start") {
                started = StartImpl();
                if (!started) return 1;
            }
            continue;
        }
        if (line == "quit") break;
        if (line.empty()) continue;
        std::lock_guard<std::mutex> lk(g_mx);
        g_commands.push_back(line);
    }
    // stdin closed: the game is gone
    g_running = false;
    if (g_pumpThread.joinable()) g_pumpThread.join();
    if (g_logFile) fclose(g_logFile);
    return 0;
}
