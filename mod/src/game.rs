//! The game's own functions, found by their exported names in the host library. Horizon exports its Rust
//! functions (v0 mangling: `<len><ident>` path segments), so a function is matched by a tail of its symbol and a
//! piece of its path, never by an address: a Horizon update that keeps the function keeps it working, and one that
//! renames or removes it turns the feature using it off.

use std::ffi::c_void;
use std::sync::OnceLock;

const HOST_DLL: &str = "horizon_mod_host.dll";

/// Named exports of the host library: (name, address).
fn exports() -> Result<&'static [(&'static [u8], *mut u8)], String> {
    struct Exports(Result<Vec<(&'static [u8], *mut u8)>, String>);
    // SAFETY: addresses and names in the host library, loaded as long as the game runs
    unsafe impl Send for Exports {}
    unsafe impl Sync for Exports {}
    static EXPORTS: OnceLock<Exports> = OnceLock::new();
    let e = EXPORTS.get_or_init(|| {
        let wide: Vec<u16> = HOST_DLL.encode_utf16().chain([0]).collect();
        let base = unsafe { GetModuleHandleW(wide.as_ptr()) } as *const u8;
        Exports(if base.is_null() {
            Err(format!("{HOST_DLL} not loaded"))
        } else {
            unsafe { read_exports(base) }.ok_or_else(|| format!("{HOST_DLL} has no export table"))
        })
    });
    e.0.as_deref().map_err(Clone::clone)
}

/// The one Rust export whose symbol ends with `tail` and contains `part`.
pub fn find((part, tail): (&str, &str)) -> Result<*mut u8, String> {
    let mut hits = exports()?
        .iter()
        .filter(|(n, _)| n.starts_with(b"_R") && n.ends_with(tail.as_bytes()) && contains(n, part));
    match (hits.next(), hits.next()) {
        (Some((_, addr)), None) => Ok(*addr),
        (None, _) => Err(format!("no export *{tail}")),
        _ => Err(format!("several exports *{tail}")),
    }
}

fn contains(hay: &[u8], needle: &str) -> bool {
    hay.windows(needle.len()).any(|w| w == needle.as_bytes())
}

unsafe fn read_exports(base: *const u8) -> Option<Vec<(&'static [u8], *mut u8)>> {
    unsafe {
        let rd16 = |o: usize| (base.add(o) as *const u16).read_unaligned() as usize;
        let rd32 = |o: usize| (base.add(o) as *const u32).read_unaligned() as usize;
        if rd16(0) != 0x5a4d {
            return None;
        }
        let pe = rd32(0x3c);
        if rd32(pe) != 0x4550 || rd16(pe + 24) != 0x20b {
            return None; // not PE32+
        }
        let dir = rd32(pe + 24 + 112); // data directory 0: exports
        if dir == 0 {
            return None;
        }
        let (count, functions, names, ordinals) = (rd32(dir + 24), rd32(dir + 28), rd32(dir + 32), rd32(dir + 36));
        let mut out = Vec::with_capacity(count);
        for i in 0..count {
            let name = base.add(rd32(names + 4 * i));
            let len = (0..).take_while(|&k| *name.add(k) != 0).count();
            let func = rd32(functions + 4 * rd16(ordinals + 2 * i));
            out.push((std::slice::from_raw_parts(name, len), base.add(func) as *mut u8));
        }
        Some(out)
    }
}

#[link(name = "kernel32")]
unsafe extern "system" {
    fn GetModuleHandleW(name: *const u16) -> *mut c_void;
}
