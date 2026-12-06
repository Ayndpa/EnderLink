//! Joining a found room directly. The mod API has no "connect to server", but the game's host library exports its
//! own functions by name (Rust symbols), so this finds them at runtime and calls the one Direct Connection uses:
//!
//! - `ClientGame::connect_server(&mut self, address: &str, name: &str) -> Result<()>`: what the title screen's
//!   Direct Connection runs (`title_action` → `connect_server_with_options`), here with `127.0.0.1:<port>`, the
//!   bridge's listener for that room;
//! - `ClientGame::client_own_profile_name(&self) -> String`: the player name `title_action` passes as `name`.
//!
//! The `&mut ClientGame` is the `&mut dyn ClientHost` the client tick hook gets: the game hands itself to the mods
//! (`native_client_tick_pre` is `lea rdx, [ClientGame as ClientHost vtable]; jmp dispatch_client_tick_pre`). The
//! vtable is read from that function and compared with the hook's host before anything is called, so a host that
//! is not the client game is never mistaken for one.
//!
//! Symbols are matched by name, not address, and the host library and this mod are built by the same launcher
//! toolchain, so the Rust calling convention matches. Anything missing (renamed after a Sunrise update, a
//! different code shape) turns this off and the room stays in the LAN world list as before.

use std::ffi::c_void;
use std::sync::OnceLock;

use mod_api::ClientHost;

use crate::game;

/// Symbol tails (v0 mangling: `<len><ident>` path segments), each matching exactly one export.
const TICK_PRE: (&str, &str) = ("23sunrise_client_gameplay", "10ClientGame22native_client_tick_pre");
const CONNECT: (&str, &str) = ("13remote_client10connection", "10ClientGame14connect_server");
const OWN_NAME: (&str, &str) = ("23sunrise_client_gameplay", "10ClientGame23client_own_profile_name");

type ConnectFn = unsafe extern "Rust" fn(*mut c_void, &str, &str) -> Result<(), Box<dyn std::error::Error>>;
type NameFn = unsafe extern "Rust" fn(*const c_void) -> String;

struct Game {
    /// `ClientGame`'s `ClientHost` vtable
    vtable: usize,
    connect: ConnectFn,
    own_name: NameFn,
}

static GAME: OnceLock<Option<Game>> = OnceLock::new();

fn game() -> Option<&'static Game> {
    GAME.get_or_init(|| {
        let g = unsafe { locate() };
        match &g {
            Ok(_) => crate::log("autojoin: found the game's connect functions"),
            Err(e) => crate::log(&format!("autojoin: off ({e}), found rooms stay in the LAN list")),
        }
        g.ok()
    })
    .as_ref()
}

/// Connects to `127.0.0.1:<port>` the way Direct Connection does. Call from a client hook, outside a world and
/// without holding the mod's lock (connecting opens screens, which runs the mod's other hooks). False if this game
/// has no usable connect function or `host` is not the client game.
pub fn join(host: &mut dyn ClientHost, port: u16) -> bool {
    let Some(g) = game() else { return false };
    // SAFETY: a `&mut dyn Trait` is (data, vtable)
    let (data, vtable) = unsafe { std::mem::transmute::<&mut dyn ClientHost, (*mut c_void, usize)>(host) };
    if vtable != g.vtable {
        crate::log(&format!("autojoin: the hook's host is not the client game ({vtable:#x}, expected {:#x})", g.vtable));
        return false;
    }
    let address = format!("127.0.0.1:{port}");
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| unsafe { connect(g, data, &address) })).unwrap_or(false)
}

unsafe fn connect(g: &Game, game_ptr: *mut c_void, address: &str) -> bool {
    // the host's String and error belong to the host's allocator: read them, never drop them here
    let name = std::mem::ManuallyDrop::new(unsafe { (g.own_name)(game_ptr) });
    crate::log(&format!("autojoin: connecting to {address} as {}", name.as_str()));
    match unsafe { (g.connect)(game_ptr, address, name.as_str()) } {
        Ok(()) => true,
        Err(e) => {
            crate::log(&format!("autojoin: the game refused to connect: {e}"));
            std::mem::forget(e);
            false
        }
    }
}

// ---------------------------------------------------------------------------------------------- locating

unsafe fn locate() -> Result<Game, String> {
    let find = game::find;
    let tick_pre = find(TICK_PRE)?;
    let connect = find(CONNECT)?;
    let own_name = find(OWN_NAME)?;
    let vtable = unsafe { host_vtable(tick_pre) }.ok_or("unexpected native_client_tick_pre")?;
    Ok(Game {
        vtable,
        connect: unsafe { std::mem::transmute::<*mut u8, ConnectFn>(connect) },
        own_name: unsafe { std::mem::transmute::<*mut u8, NameFn>(own_name) },
    })
}

/// The vtable `native_client_tick_pre` hands to the hook dispatcher: `lea rdx, [rip+d32]` right before
/// `jmp dispatch_client_tick_pre` (Horizon first checks a replacement slot, so look a little further than byte 0).
unsafe fn host_vtable(f: *const u8) -> Option<usize> {
    let code = unsafe { std::slice::from_raw_parts(f, 40) };
    (0..code.len() - 12).find_map(|i| {
        let c = &code[i..];
        (c[..3] == [0x48, 0x8d, 0x15] && c[7] == 0xe9).then(|| {
            let d32 = i32::from_le_bytes([c[3], c[4], c[5], c[6]]);
            (f as usize + i + 7).wrapping_add_signed(d32 as isize)
        })
    })
}
