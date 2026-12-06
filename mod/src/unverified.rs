//! Host option "unverified accounts may join" (offline and third-party logins), on by default as in the Java
//! version.
//!
//! Like vanilla's `IntegratedServer.initServer`, the game's LAN server authenticates its guests with Mojang when
//! the host is signed in: the world gets `sunrise_sim::lan::OnlineMode::lan(signed_in, …)` when it starts, and
//! that returns `None` (offline mode: a guest logs in with the offline profile of its name, as on a world whose
//! host plays without an account) when `signed_in` is false. An offline client cannot answer the encryption
//! request of online mode and is disconnected. The mod API has no setting for this, so this module finds that
//! function by its exported name (game.rs) and, while the option is on, makes it take its own not-signed-in
//! branch: its first instruction testing the flag, `test cl, cl`, becomes `xor ecx, ecx` (one byte). Off puts the
//! byte back. The host keeps its account's profile either way: it logs in through memory as that profile.
//!
//! The function runs when a world starts, so a change applies to the next world opened. If the function or its
//! code shape is not found (renamed or rewritten by a Sunrise update), the option is off and the panel says it is
//! not supported.

use std::ffi::c_void;
use std::path::PathBuf;
use std::sync::OnceLock;
use std::sync::atomic::{AtomicBool, Ordering};

use crate::game;

/// `sunrise_sim::lan::OnlineMode::lan`
const LAN: (&str, &str) = ("11sunrise_sim3lan", "10OnlineMode3lan");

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
                Ok(p) => crate::log(&format!("unverified: found OnlineMode::lan's sign-in test at {:#x}", p.at)),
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

/// `%LOCALAPPDATA%\enderlink\sunrise\allow_unverified`, shared by all versions.
fn setting_file() -> PathBuf {
    let dir = crate::bridge::install_dir();
    dir.parent().map(|p| p.to_path_buf()).unwrap_or(dir).join("allow_unverified")
}

// ---------------------------------------------------------------------------------------------- locating

/// `OnlineMode::lan` begins by testing its `signed_in` flag: `test cl, cl; je <not signed in>`, where the branch
/// drops its other argument and returns `None` (`xor eax, eax`).
unsafe fn locate() -> Result<Patch, String> {
    let f = game::find(LAN)? as usize;
    let code = unsafe { std::slice::from_raw_parts(f as *const u8, 48) };
    let i = (0..code.len() - 8)
        .find(|&i| code[i..i + 4] == [0x84, 0xc9, 0x0f, 0x84])
        .ok_or("no sign-in test in OnlineMode::lan")?;
    let rel = i32::from_le_bytes([code[i + 4], code[i + 5], code[i + 6], code[i + 7]]);
    let branch = (f + i + 8).wrapping_add_signed(rel as isize);
    let tail = unsafe { std::slice::from_raw_parts(branch as *const u8, 32) };
    let none = tail.windows(2).position(|w| w == [0x31, 0xc0]).ok_or("OnlineMode::lan's branch does not return None")?;
    if !tail[none..].contains(&0xc3) {
        return Err("OnlineMode::lan's branch does not return".into());
    }
    Ok(Patch { at: f + i, off: vec![0x84], on: vec![0x31] })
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
