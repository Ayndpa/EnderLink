//! The EOS bridge: `enderlink-bridge.exe`, a separate process (a `.smod` may carry no executables or DLLs, so
//! setup.exe installs it with the EOS SDK beside it). One line per message over stdin / stdout:
//!
//! - to the bridge: `cfg key=value`..., `start`, then `identity NAME UUID`, `host PORT WORLD`, `unhost`, `join CODE [PW]`,
//!   `pw PW`, `lock 0|1`, `newcode`, `kick|ban|unban PUID`.
//! - from the bridge: `V version`, `L log`, `S state` (`key\tvalue` lines), `E kind title body` (join / leave / found:
//!   kind `join;UUID`), `J port title UUID`;
//!   fields separated by `\t`, with `\\ \t \n` escaped inside them.
//!
//! The process sits in a kill-on-close job object, so it never outlives the game; closing its stdin makes it
//! delete the room and exit.

use std::collections::BTreeMap;
use std::io::{BufRead, BufReader, Write};
use std::path::PathBuf;
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::{Arc, Mutex};

use crate::VERSION;

/// What the bridge last told us.
#[derive(Default, Clone)]
pub struct State {
    pub phase: Phase,
    /// `S` lines: one value per key, except the repeated ones below.
    pub kv: BTreeMap<String, String>,
    /// (name, route, puid, Minecraft UUID or empty)
    pub players: Vec<(String, String, String, String)>,
    /// (puid, name, Minecraft UUID or empty)
    pub banned: Vec<(String, String, String)>,
    /// Toasts and join notices not yet taken by the game thread.
    pub events: Vec<Event>,
}

#[derive(Default, Clone, PartialEq, Eq, Debug)]
pub enum Phase {
    #[default]
    Starting,
    Running,
    Missing,
    Dead,
    WrongVersion(String),
}

#[derive(Clone, Debug)]
pub enum Event {
    Toast { kind: String, title: String, body: String },
    /// A room the player asked to join was found and is announced as a LAN world; the game can also connect to
    /// 127.0.0.1:`port`.
    Found { port: u16, title: String, uuid: String },
}

impl State {
    pub fn get(&self, key: &str) -> &str {
        self.kv.get(key).map(String::as_str).unwrap_or("")
    }
}

pub struct Bridge {
    pub state: Arc<Mutex<State>>,
    stdin: Mutex<Option<ChildStdin>>,
    _child: Mutex<Option<Child>>,
    pub _dir: PathBuf,
}

/// Where setup.exe installs this version's bridge: `%LOCALAPPDATA%\enderlink\sunrise\<version>`.
pub fn install_dir() -> PathBuf {
    let base = std::env::var_os("LOCALAPPDATA").map(PathBuf::from).unwrap_or_else(std::env::temp_dir);
    base.join("enderlink").join("sunrise").join(VERSION)
}

fn unescape(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut it = s.chars();
    while let Some(c) = it.next() {
        if c != '\\' {
            out.push(c);
            continue;
        }
        match it.next() {
            Some('n') => out.push('\n'),
            Some('t') => out.push('\t'),
            Some(o) => out.push(o),
            None => {}
        }
    }
    out
}

fn sanitize(s: &str) -> String {
    s.chars().map(|c| if c == '\n' || c == '\r' || c == '\t' { ' ' } else { c }).collect()
}

impl Bridge {
    /// Starts the bridge (or records why it couldn't); never fails.
    pub fn start(name: &str) -> Bridge {
        let dir = install_dir();
        let state = Arc::new(Mutex::new(State::default()));
        let exe = dir.join("enderlink-bridge.exe");
        let mut bridge = Bridge { state: state.clone(), stdin: Mutex::new(None), _child: Mutex::new(None), _dir: dir.clone() };
        if !exe.is_file() {
            state.lock().unwrap().phase = Phase::Missing;
            return bridge;
        }
        let mut cmd = Command::new(&exe);
        cmd.current_dir(&dir).stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::null());
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
        }
        let mut child = match cmd.spawn() {
            Ok(c) => c,
            Err(_) => {
                state.lock().unwrap().phase = Phase::Dead;
                return bridge;
            }
        };
        #[cfg(windows)]
        win::kill_with_game(&child);
        let mut stdin = child.stdin.take();
        let stdout = child.stdout.take();
        if let Some(w) = stdin.as_mut() {
            let mut cfg = String::new();
            // eos.properties beside the bridge, then ENDERLINK_<KEY> environment variables
            if let Ok(text) = std::fs::read_to_string(dir.join("eos.properties")) {
                for line in text.lines() {
                    let line = line.trim();
                    if line.starts_with('#') || !line.contains('=') {
                        continue;
                    }
                    cfg += &format!("cfg {line}\n");
                }
            }
            for (k, v) in std::env::vars() {
                if let Some(key) = k.strip_prefix("ENDERLINK_") {
                    cfg += &format!("cfg {}={}\n", key.to_ascii_lowercase(), sanitize(&v));
                }
            }
            cfg += &format!("cfg workdir={}\n", dir.display());
            cfg += &format!("cfg name={}\n", sanitize(name));
            cfg += "start\n";
            let _ = w.write_all(cfg.as_bytes());
            let _ = w.flush();
        }
        if let Some(out) = stdout {
            let st = state.clone();
            std::thread::Builder::new()
                .name("enderlink-bridge-out".into())
                .spawn(move || read_loop(out, st))
                .ok();
        }
        bridge.stdin = Mutex::new(stdin);
        bridge._child = Mutex::new(Some(child));
        bridge
    }

    /// Sends one command line (ignored when the bridge isn't running).
    pub fn send(&self, line: &str) {
        let mut g = self.stdin.lock().unwrap();
        if let Some(w) = g.as_mut() {
            if w.write_all(format!("{}\n", sanitize(line)).as_bytes()).and_then(|_| w.flush()).is_err() {
                *g = None;
            }
        }
    }

    /// The game is closing: the bridge deletes the room and exits when its stdin closes.
    pub fn stop(&self) {
        self.stdin.lock().unwrap().take();
    }
}

fn read_loop(out: std::process::ChildStdout, st: Arc<Mutex<State>>) {
    let reader = BufReader::new(out);
    for line in reader.lines() {
        let Ok(line) = line else { break };
        let mut fields = line.split('\t').map(unescape);
        let kind = fields.next().unwrap_or_default();
        let fields: Vec<String> = fields.collect();
        let mut s = st.lock().unwrap();
        match kind.as_str() {
            "V" => {
                let v = fields.first().cloned().unwrap_or_default();
                s.phase = if v == VERSION { Phase::Running } else { Phase::WrongVersion(v) };
            }
            "S" => {
                let text = fields.first().cloned().unwrap_or_default();
                s.kv.clear();
                s.players.clear();
                s.banned.clear();
                for l in text.lines() {
                    let mut p = l.splitn(2, '\t');
                    let k = p.next().unwrap_or("");
                    let v = p.next().unwrap_or("").to_string();
                    match k {
                        "player" => {
                            let f: Vec<&str> = v.split('\t').collect();
                            s.players.push((
                                f.first().unwrap_or(&"").to_string(),
                                f.get(1).unwrap_or(&"").to_string(),
                                f.get(2).unwrap_or(&"").to_string(),
                                f.get(3).unwrap_or(&"").to_string(),
                            ));
                        }
                        "banned" => {
                            let f: Vec<&str> = v.split('\t').collect();
                            s.banned.push((
                                f.first().unwrap_or(&"").to_string(),
                                f.get(1).unwrap_or(&"").to_string(),
                                f.get(2).unwrap_or(&"").to_string(),
                            ));
                        }
                        "world" => {} // rooms looked up by code: shown through "joining"
                        _ => {
                            s.kv.insert(k.to_string(), v);
                        }
                    }
                }
            }
            "E" => {
                let g = |i: usize| fields.get(i).cloned().unwrap_or_default();
                s.events.push(Event::Toast { kind: g(0), title: g(1), body: g(2) });
            }
            "J" => {
                let port = fields.first().and_then(|p| p.parse().ok()).unwrap_or(0);
                let title = fields.get(1).cloned().unwrap_or_default();
                let uuid = fields.get(2).cloned().unwrap_or_default();
                s.events.push(Event::Found { port, title, uuid });
            }
            _ => {} // L: the bridge writes its own bridge.log
        }
    }
    let mut s = st.lock().unwrap();
    if !matches!(s.phase, Phase::WrongVersion(_)) {
        s.phase = Phase::Dead;
    }
}

#[cfg(windows)]
mod win {
    use std::ffi::c_void;
    use std::os::windows::io::AsRawHandle;

    unsafe extern "system" {
        fn CreateJobObjectW(attrs: *mut c_void, name: *const u16) -> *mut c_void;
        fn SetInformationJobObject(job: *mut c_void, class: i32, info: *mut c_void, len: u32) -> i32;
        fn AssignProcessToJobObject(job: *mut c_void, process: *mut c_void) -> i32;
    }

    /// Puts the bridge in a job that kills it when the game's last handle to the job closes (the game exits or
    /// crashes). The job handle is deliberately leaked: it lives as long as the game.
    pub fn kill_with_game(child: &std::process::Child) {
        // JOBOBJECT_EXTENDED_LIMIT_INFORMATION (144 bytes on x64); LimitFlags at offset 16
        let mut info = [0u64; 18];
        info[2] = 0x2000; // JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
        unsafe {
            let job = CreateJobObjectW(std::ptr::null_mut(), std::ptr::null());
            if job.is_null() {
                return;
            }
            SetInformationJobObject(job, 9, info.as_mut_ptr() as *mut c_void, 144);
            AssignProcessToJobObject(job, child.as_raw_handle() as *mut c_void);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn unescape_round_trips_the_bridge_escapes() {
        assert_eq!(unescape("a\\tb\\nc\\\\d"), "a\tb\nc\\d");
    }
}
