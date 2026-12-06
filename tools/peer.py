"""A second EnderLink peer for testing on one PC, without a second game.

It runs its own enderlink-bridge.exe (a separate work folder and, with --new-device, a new EOS identity: see
debug_new_device in docs/DEVELOPMENT.md) and plays the other side:

  python tools/peer.py host            fake Minecraft server behind a room: prints the room code; a game that joins
                                       it gets the status reply and then a disconnect "EnderLink tunnel OK"
  python tools/peer.py join CODE [PW]  joins the game's room: status ping and Login Start through the tunnel

Usage: python -I tools/peer.py [--new-device] [--uuid=UUID] [--world=NAME] host|join ...   (the bridge comes from %LOCALAPPDATA%\\enderlink\\horizon\\<ver>)
"""
import json, os, shutil, socket, struct, subprocess, sys, threading, time

VERSION = "0.2.1"
# ENDERLINK_BRIDGE_DIR: a folder with enderlink-bridge.exe, the EOS SDK DLL and eos.properties (e.g. a fresh build)
SRC = os.environ.get("ENDERLINK_BRIDGE_DIR") or os.path.join(os.environ["LOCALAPPDATA"], "enderlink", "horizon", VERSION)
WORK = os.path.join(os.environ.get("TEMP", "."), "enderlink-peer")


def varint(v):
    out = b""
    while True:
        b = v & 0x7F
        v >>= 7
        out += bytes([b | (0x80 if v else 0)])
        if not v:
            return out


def mcstr(s):
    b = s.encode()
    return varint(len(b)) + b


def packet(pid, body):
    data = varint(pid) + body
    return varint(len(data)) + data


def read_varint(sock):
    v = 0
    for shift in range(0, 35, 7):
        c = sock.recv(1)
        if not c:
            raise EOFError
        v |= (c[0] & 0x7F) << shift
        if not c[0] & 0x80:
            return v
    raise ValueError


def read_packet(sock):
    n = read_varint(sock)
    data = b""
    while len(data) < n:
        chunk = sock.recv(n - len(data))
        if not chunk:
            raise EOFError
        data += chunk
    return data


class Bridge:
    def __init__(self, name, new_device):
        os.makedirs(WORK, exist_ok=True)
        for f in ("enderlink-bridge.exe", "EOSSDK-Win64-Shipping.dll", "eos.properties"):
            shutil.copy2(os.path.join(SRC, f), WORK)
        self.p = subprocess.Popen([os.path.join(WORK, "enderlink-bridge.exe")], cwd=WORK, stdin=subprocess.PIPE,
                                  stdout=subprocess.PIPE, creationflags=0x08000000)
        self.state = {}
        self.joined = None
        self.events = []
        cfg = [l.strip() for l in open(os.path.join(WORK, "eos.properties"), encoding="utf8") if "=" in l and not l.startswith("#")]
        cfg += [f"workdir={WORK}", f"name={name}"]
        if new_device:
            cfg.append("debug_new_device=1")
        for c in cfg:
            self.send("cfg " + c)
        self.send("start")
        threading.Thread(target=self.read, daemon=True).start()

    def send(self, line):
        self.p.stdin.write((line + "\n").encode())
        self.p.stdin.flush()

    def read(self):
        for raw in self.p.stdout:
            f = raw.decode("utf8", "replace").rstrip("\n").split("\t")
            f = [x.replace("\\n", "\n").replace("\\t", "\t").replace("\\\\", "\\") for x in f]
            if f[0] == "S":
                st = {}
                for line in f[1].splitlines():
                    k, _, v = line.partition("\t")
                    st[k] = v
                self.state = st
            elif f[0] == "E":
                print("  [toast]", f[1:], flush=True)
                self.events.append(f[1:])
            elif f[0] == "J":
                print("  [found] port", *f[1:], flush=True)
                self.joined = int(f[1])
            elif f[0] == "V":
                print("  bridge", f[1], flush=True)

    def wait(self, cond, secs, what):
        end = time.time() + secs
        while time.time() < end:
            if cond():
                return
            time.sleep(0.2)
        raise SystemExit(f"timed out waiting for {what}; state={self.state}")


def fake_server():
    """Answers status pings and turns every login away with a message."""
    srv = socket.socket()
    srv.bind(("127.0.0.1", 0))
    srv.listen()

    def serve(c):
        try:
            hs = read_packet(c)
            nxt = hs[-1]
            if nxt == 1:
                read_packet(c)
                status = {"version": {"name": "26.3", "protocol": 775}, "players": {"max": 8, "online": 0},
                          "description": {"text": "EnderLink fake server"}}
                c.sendall(packet(0, mcstr(json.dumps(status))))
                ping = read_packet(c)
                c.sendall(varint(len(ping)) + ping)
            else:
                login = read_packet(c)
                name = login[2:2 + login[1]].decode()
                print("  fake server: login from", name, flush=True)
                c.sendall(packet(0, mcstr(json.dumps({"text": "EnderLink tunnel OK, " + name}))))
                time.sleep(1)
        except Exception as e:
            print("  fake server:", e, flush=True)
        finally:
            c.close()

    def loop():
        while True:
            c, _ = srv.accept()
            threading.Thread(target=serve, args=(c,), daemon=True).start()

    threading.Thread(target=loop, daemon=True).start()
    return srv.getsockname()[1]


def main():
    args = sys.argv[1:]
    new_device = "--new-device" in args
    opt = {a[2:].split("=", 1)[0]: a.split("=", 1)[1] for a in args if a.startswith("--") and "=" in a}
    args = [a for a in args if not a.startswith("--")]
    uuid = opt.get("uuid", "")  # the player's Minecraft UUID: the host's "hid", the Login Start's
    b = Bridge("Tester", new_device)
    if uuid:
        b.send(f"identity Tester {uuid}")
    b.wait(lambda: b.state.get("status") == "online", 90, "EOS login")
    print("online, NAT", b.state.get("nat"), flush=True)
    if args[0] == "host":
        port = fake_server()
        secs = float(args[1]) if len(args) > 1 else 300
        end = time.time() + secs
        shown = None
        while time.time() < end:
            b.send(f"host {port} {opt.get('world', 'FakeWorld')}")
            if b.state.get("code") != shown and b.state.get("code"):
                shown = b.state["code"]
                print("ROOM CODE", shown, flush=True)
            if b.state.get("player"):
                print("  players:", b.state.get("player"), flush=True)
            time.sleep(1)
    else:
        code = args[1]
        pw = args[2] if len(args) > 2 else ""
        b.send(f"join {code} {pw}".strip())
        b.wait(lambda: b.joined, 60, "the room")
        s = socket.create_connection(("127.0.0.1", b.joined), timeout=20)
        s.sendall(packet(0, varint(775) + mcstr("127.0.0.1") + struct.pack(">H", b.joined) + varint(1)) + packet(0, b""))
        print("status through the tunnel:", read_packet(s)[:200], flush=True)
        b.wait(lambda: b.state.get("connected", "").count("\t") >= 4 and b.state["connected"].split("\t")[3], 15, "the connected state with a route")
        print("connected (code, host, world, route, host UUID):", b.state["connected"].split("\t"), flush=True)
        s.close()
        s = socket.create_connection(("127.0.0.1", b.joined), timeout=20)
        s.sendall(packet(0, varint(775) + mcstr("127.0.0.1") + struct.pack(">H", b.joined) + varint(2)))
        s.sendall(packet(0, mcstr("Tester") + (bytes.fromhex(uuid.replace("-", "")) if uuid else bytes(16))))
        reply = read_packet(s)
        print("login reply packet id", reply[0], "len", len(reply), flush=True)
        time.sleep(4)
        s.close()
        time.sleep(3)
    b.p.stdin.close()
    b.p.wait(10)


if __name__ == "__main__":
    main()
