//! Which port this game's world is open to LAN on.
//!
//! The mod API says whether the window owns its integrated world (`ClientServer::integrated_local`) but not
//! whether it is open to LAN, nor on which port. The LAN server listens on `0.0.0.0:<port>` in this process, so we
//! list this process's listening TCP ports and ask each one for a Minecraft status reply; the one that answers is
//! the LAN port. (The control socket listens on 127.0.0.1 and Play with Friends' direct port speaks its own
//! handshake, so neither answers.) Runs on a background thread; the game thread only reads the result.

use std::collections::HashMap;
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpStream};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

#[derive(Default)]
pub struct LanProbe {
    /// The LAN port found by the last probe.
    port: Mutex<Option<u16>>,
    /// port -> whether it answered a status ping (a port keeps its answer while it stays open).
    known: Mutex<HashMap<u16, bool>>,
    busy: AtomicBool,
    /// The first player in the LAN server's status reply: the host.
    /// (name, UUID or empty) of the host, from the first player in its status reply
    host_identity: Mutex<Option<(String, String)>>,
}

impl LanProbe {
    pub fn port(&self) -> Option<u16> {
        *self.port.lock().unwrap()
    }

    pub fn host_identity(&self) -> Option<(String, String)> {
        self.host_identity.lock().unwrap().clone()
    }

    pub fn clear(&self) {
        *self.port.lock().unwrap() = None;
    }

    /// Starts a probe in the background unless one is running.
    pub fn refresh(self: &Arc<Self>) {
        if self.busy.swap(true, Ordering::AcqRel) {
            return;
        }
        let me = self.clone();
        let spawned = std::thread::Builder::new().name("enderlink-lan-probe".into()).spawn(move || {
            let found = me.probe();
            *me.port.lock().unwrap() = found;
            me.busy.store(false, Ordering::Release);
        });
        if spawned.is_err() {
            self.busy.store(false, Ordering::Release);
        }
    }

    fn probe(&self) -> Option<u16> {
        let ports = own_wildcard_listeners();
        let mut known = self.known.lock().unwrap();
        known.retain(|p, _| ports.contains(p));
        let todo: Vec<u16> = ports.iter().copied().filter(|p| !known.contains_key(p)).collect();
        drop(known);
        for p in todo {
            let status = status_ping(p);
            if let Some(who) = status.as_deref().and_then(first_sample) {
                *self.host_identity.lock().unwrap() = Some(who);
            }
            self.known.lock().unwrap().insert(p, status.is_some());
        }
        let known = self.known.lock().unwrap();
        ports.into_iter().find(|p| known.get(p) == Some(&true))
    }
}

fn write_varint(out: &mut Vec<u8>, mut v: u32) {
    loop {
        let b = (v & 0x7f) as u8;
        v >>= 7;
        if v == 0 {
            out.push(b);
            return;
        }
        out.push(b | 0x80);
    }
}

fn read_varint(r: &mut impl Read) -> Option<u32> {
    let mut v = 0u32;
    for shift in (0..35).step_by(7) {
        let mut b = [0u8];
        r.read_exact(&mut b).ok()?;
        v |= ((b[0] & 0x7f) as u32) << shift;
        if b[0] & 0x80 == 0 {
            return Some(v);
        }
    }
    None
}

/// `"sample":[{"id":"…","name":"Steve"}…` → (Steve, its id).
fn first_sample(json: &str) -> Option<(String, String)> {
    let rest = &json[json.find("\"sample\"")?..];
    let first = &rest[rest.find('{')?..];
    let first = &first[..first.find('}')?];
    let field = |key: &str| -> Option<String> {
        let v = &first[first.find(&format!("\"{key}\""))? + key.len() + 2..];
        let v = &v[v.find('"')? + 1..];
        Some(v.chars().take_while(|&c| c != '"').collect())
    };
    let name = field("name").filter(|n| !n.is_empty() && n.len() <= 16)?;
    let id = field("id").filter(|id| crate::heads::parse_uuid(id).is_some()).unwrap_or_default();
    Some((name, id))
}

/// Handshake (next state: status) + status request; the status JSON when one comes back.
fn status_ping(port: u16) -> Option<String> {
    let addr = SocketAddr::from(([127, 0, 0, 1], port));
    let mut s = TcpStream::connect_timeout(&addr, Duration::from_millis(500)).ok()?;
    let _ = s.set_read_timeout(Some(Duration::from_millis(1500)));
    let _ = s.set_write_timeout(Some(Duration::from_millis(500)));
    let mut body = Vec::new();
    write_varint(&mut body, 0); // packet id: handshake
    write_varint(&mut body, 775); // protocol (status answers any)
    write_varint(&mut body, 9);
    body.extend_from_slice(b"127.0.0.1");
    body.extend_from_slice(&port.to_be_bytes());
    write_varint(&mut body, 1); // next state: status
    let mut pkt = Vec::new();
    write_varint(&mut pkt, body.len() as u32);
    pkt.extend_from_slice(&body);
    pkt.extend_from_slice(&[1, 0]); // status request
    s.write_all(&pkt).ok()?;
    let len = read_varint(&mut s)?;
    if !(3..1 << 21).contains(&len) {
        return None;
    }
    let id = read_varint(&mut s)?;
    let slen = read_varint(&mut s)?;
    if id != 0 || !(2..1 << 21).contains(&slen) {
        return None;
    }
    let mut json = vec![0u8; slen as usize];
    s.read_exact(&mut json).ok()?;
    let json = String::from_utf8(json).ok()?;
    json.starts_with('{').then_some(json)
}

/// This process's TCP ports listening on 0.0.0.0.
#[cfg(windows)]
fn own_wildcard_listeners() -> Vec<u16> {
    use std::ffi::c_void;
    unsafe extern "system" {
        fn LoadLibraryA(name: *const u8) -> *mut c_void;
        fn GetProcAddress(module: *mut c_void, name: *const u8) -> *mut c_void;
    }
    type GetExtendedTcpTable = unsafe extern "system" fn(*mut c_void, *mut u32, i32, u32, i32, u32) -> u32;
    let pid = std::process::id();
    let mut ports = Vec::new();
    unsafe {
        let lib = LoadLibraryA(b"iphlpapi.dll\0".as_ptr());
        if lib.is_null() {
            return ports;
        }
        let f = GetProcAddress(lib, b"GetExtendedTcpTable\0".as_ptr());
        if f.is_null() {
            return ports;
        }
        let f: GetExtendedTcpTable = std::mem::transmute(f);
        let mut size = 0u32;
        // AF_INET = 2, TCP_TABLE_OWNER_PID_LISTENER = 3
        f(std::ptr::null_mut(), &mut size, 0, 2, 3, 0);
        if size == 0 {
            return ports;
        }
        let mut buf = vec![0u32; (size as usize).div_ceil(4) + 16];
        size = (buf.len() * 4) as u32;
        if f(buf.as_mut_ptr() as *mut c_void, &mut size, 0, 2, 3, 0) != 0 {
            return ports;
        }
        // MIB_TCPTABLE_OWNER_PID: count, then rows of (state, local addr, local port, remote addr, remote port, pid)
        let n = buf[0] as usize;
        for i in 0..n {
            let Some(row) = buf.get(1 + i * 6..1 + i * 6 + 6) else { break };
            if row[5] == pid && row[1] == 0 {
                let port = u16::from_be((row[2] & 0xffff) as u16);
                if !ports.contains(&port) {
                    ports.push(port);
                }
            }
        }
    }
    ports
}

#[cfg(not(windows))]
fn own_wildcard_listeners() -> Vec<u16> {
    Vec::new()
}

#[cfg(test)]
mod tests {
    #[test]
    fn the_host_is_the_first_sample() {
        let j = r#"{"description":"Ayndpa - EnderTest","players":{"max":8,"online":1,"sample":[{"id":"69ee","name":"Ayndpa"}]}}"#;
        assert_eq!(super::first_sample(j), Some(("Ayndpa".into(), String::new())));
        let j = r#"{"players":{"online":1,"sample":[{"id":"069a79f4-44e9-4726-a5be-fca90e38aaf5","name":"Notch"}]}}"#;
        assert_eq!(super::first_sample(j), Some(("Notch".into(), "069a79f4-44e9-4726-a5be-fca90e38aaf5".into())));
    }
}
