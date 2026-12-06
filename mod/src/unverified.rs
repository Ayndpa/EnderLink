//! Host option "unverified accounts may join" (offline and third-party logins), on by default as in the Java
//! version.
//!
//! Like vanilla's `IntegratedServer.initServer`, the game's LAN server authenticates its guests with Mojang when
//! the host is signed in: the world gets `horizon_client::lan::OnlineMode::lan()` when it starts, which is `None`
//! (offline mode: a guest logs in with the offline profile of its name, as on a world whose host plays without an
//! account) when there is no signed-in account. An offline client cannot answer the encryption request of online
//! mode and is disconnected. The mod API has no setting for this, so this module finds that function by its
//! exported name (game.rs) and, while the option is on, makes it return `None` right away: its first bytes become
//! `xor eax, eax; ret` (it takes no arguments, and `Option<Arc<_>>` comes back in `rax`). Off puts the bytes back.
//! The host keeps its account's profile either way: it logs in through memory as that profile.
//!
//! The function runs when a world starts, so a change applies to the next world opened. If the function or its
//! code shape is not found (renamed or rewritten by a Horizon update), the option is off and the panel says it is
//! not supported.

use std::ffi::c_void;
use std::path::PathBuf;
use std::sync::OnceLock;
use std::sync::atomic::{AtomicBool, Ordering};

use crate::game;

/// `horizon_client::lan::OnlineMode::lan`
const LAN: (&str, &str) = ("3lan", "10OnlineMode3lan");

struct Patch {
    at: usize,
    off: Vec<u8>,
    on: Vec<u8>,
}

static PATCH: OnceLock<Option<Patch>> = OnceLock::new();
/// Whether the patch is in the game's code now.
static APPLIED: AtomicBool = AtomicBool::new(false);

fn patch() -> Option<&'static Patch> {
    PATCH
        .get_or_init(|| {
            let p = unsafe { locate() };
            match &p {
                Ok(p) => crate::log(&format!("unverified: found OnlineMode::lan at {:#x}", p.at)),
                Err(e) => crate::log(&format!("unverified: not supported ({e})")),
            }
            p.ok()
        })
        .as_ref()
}

/// The game can let unverified accounts in.
pub fn supported() -> bool {
    patch().is_some()
}

/// Whether worlds started from now on let unverified accounts in.
pub fn active() -> bool {
    APPLIED.load(Ordering::Relaxed)
}

/// Lets unverified accounts into the worlds started from now on, or not. False if not supported.
pub fn apply(on: bool) -> bool {
    let Some(p) = patch() else { return false };
    if active() != on {
        unsafe { write(p.at, if on { &p.on } else { &p.off }) };
        APPLIED.store(on, Ordering::Relaxed);
        crate::log(if on { "unverified: on, new worlds accept offline accounts" } else { "unverified: off" });
    }
    true
}

/// The saved setting: `ENDERLINK_ALLOW_UNVERIFIED`, else the panel's last choice, else on.
pub fn load() -> bool {
    let value = std::env::var("ENDERLINK_ALLOW_UNVERIFIED").ok().or_else(|| std::fs::read_to_string(setting_file()).ok());
    value.is_none_or(|v| v.trim() != "0")
}

pub fn save(on: bool) {
    let file = setting_file();
    if let Some(dir) = file.parent() {
        let _ = std::fs::create_dir_all(dir);
    }
    let _ = std::fs::write(file, if on { "1" } else { "0" });
}

/// `%LOCALAPPDATA%\enderlink\horizon\allow_unverified`, shared by all versions.
fn setting_file() -> PathBuf {
    let dir = crate::bridge::install_dir();
    dir.parent().map(|p| p.to_path_buf()).unwrap_or(dir).join("allow_unverified")
}

// ---------------------------------------------------------------------------------------------- locating

/// `OnlineMode::lan` begins by asking for the signed-in account: `call auth::current; test rax, rax` within its
/// first bytes. Nothing else checks that it takes no arguments, so this shape is what identifies it.
unsafe fn locate() -> Result<Patch, String> {
    let f = game::find(LAN)? as usize;
    let code = unsafe { std::slice::from_raw_parts(f as *const u8, 24) };
    if !(0..12).any(|i| code[i] == 0xe8 && code[i + 5..i + 8] == [0x48, 0x85, 0xc0]) {
        return Err("OnlineMode::lan does not start by asking for the account".into());
    }
    Ok(Patch { at: f, off: code[..3].to_vec(), on: vec![0x31, 0xc0, 0xc3] })
}

unsafe fn write(at: usize, bytes: &[u8]) {
    const PAGE_EXECUTE_READWRITE: u32 = 0x40;
    unsafe {
        let mut old = 0u32;
        if VirtualProtect(at as *mut c_void, bytes.len(), PAGE_EXECUTE_READWRITE, &mut old) == 0 {
            crate::log("unverified: VirtualProtect failed");
            return;
        }
        std::ptr::copy_nonoverlapping(bytes.as_ptr(), at as *mut u8, bytes.len());
        VirtualProtect(at as *mut c_void, bytes.len(), old, &mut old);
        FlushInstructionCache(GetCurrentProcess(), at as *const c_void, bytes.len());
    }
}

#[link(name = "kernel32")]
unsafe extern "system" {
    fn VirtualProtect(address: *mut c_void, size: usize, protect: u32, old: *mut u32) -> i32;
    fn FlushInstructionCache(process: *mut c_void, address: *const c_void, size: usize) -> i32;
    fn GetCurrentProcess() -> *mut c_void;
}
