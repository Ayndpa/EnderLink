//! Players' faces in the toasts and the panel. Horizon's mod interface can draw a skin texture but not fetch a
//! player's own skin, so a face is the default skin the game gives that UUID (`DefaultPlayerSkin.get`), which is what
//! the game itself shows for a player without a skin of their own. The bridge passes the UUIDs along: the Login Start
//! packet's on the host, the host's lobby attribute `hid` on the friends' side. Without one, the offline-mode UUID of
//! the name is used, which is the UUID (and so the default skin) a server gives a player it cannot verify; the
//! Minecraft Java edition build does the same.

use mod_api::client::hud_layout::Blend;
use mod_api::{DrawContext, GuiDraw};

/// "0123abcd-…" or 32 hex digits → the UUID; None for anything else (and for the nil UUID).
pub fn parse_uuid(s: &str) -> Option<u128> {
    let hex: String = s.chars().filter(|&c| c != '-').collect();
    if hex.len() != 32 {
        return None;
    }
    u128::from_str_radix(&hex, 16).ok().filter(|&u| u != 0)
}

/// Java's `UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(UTF_8))`.
pub fn offline_uuid(name: &str) -> u128 {
    let mut d = md5(format!("OfflinePlayer:{name}").as_bytes());
    d[6] = (d[6] & 0x0f) | 0x30; // version 3
    d[8] = (d[8] & 0x3f) | 0x80; // IETF variant
    u128::from_be_bytes(d)
}

/// `DefaultPlayerSkin.get(uuid)`: one of the 18 default skins (9 slim, then 9 wide) by Java's `UUID.hashCode`.
pub fn default_skin(uuid: u128) -> String {
    const SKINS: [&str; 9] = ["alex", "ari", "efe", "kai", "makena", "noor", "steve", "sunny", "zuri"];
    let hilo = ((uuid >> 64) as u64) ^ (uuid as u64);
    let hash = ((hilo >> 32) as i32) ^ (hilo as i32);
    let i = hash.rem_euclid(18) as usize;
    format!("entity/player/{}/{}", if i < 9 { "slim" } else { "wide" }, SKINS[i % 9])
}

/// A player's face with its hat layer, `size` GUI pixels square. `uuid`: the player's Minecraft UUID, may be empty.
pub fn draw_head(draw: &mut dyn DrawContext, name: &str, uuid: &str, at: [f32; 2], size: f32) {
    let tex = default_skin(parse_uuid(uuid).unwrap_or_else(|| offline_uuid(name)));
    let blit = |u: f32| GuiDraw::Blit {
        texture: tex.clone().into(),
        blend: Blend::Textured,
        x: at[0] as i32,
        y: at[1] as i32,
        w: size as i32,
        h: size as i32,
        uv: [u, 8.0],
        src: [8, 8],
        tex: [64, 64],
        color: 0xFFFF_FFFF,
    };
    let _ = draw.gui_paint(&[blit(8.0), blit(40.0)]);
}

fn md5(input: &[u8]) -> [u8; 16] {
    const S: [u32; 64] = [
        7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14,
        20, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6,
        10, 15, 21,
    ];
    let k: Vec<u32> = (0..64).map(|i| ((i as f64 + 1.0).sin().abs() * 4294967296.0) as u32).collect();
    let mut msg = input.to_vec();
    let bits = (input.len() as u64).wrapping_mul(8);
    msg.push(0x80);
    while msg.len() % 64 != 56 {
        msg.push(0);
    }
    msg.extend_from_slice(&bits.to_le_bytes());
    let (mut a0, mut b0, mut c0, mut d0) = (0x67452301u32, 0xefcdab89u32, 0x98badcfeu32, 0x10325476u32);
    for chunk in msg.chunks(64) {
        let m: Vec<u32> = chunk.chunks(4).map(|w| u32::from_le_bytes([w[0], w[1], w[2], w[3]])).collect();
        let (mut a, mut b, mut c, mut d) = (a0, b0, c0, d0);
        for i in 0..64 {
            let (f, g) = match i / 16 {
                0 => ((b & c) | (!b & d), i),
                1 => ((d & b) | (!d & c), (5 * i + 1) % 16),
                2 => (b ^ c ^ d, (3 * i + 5) % 16),
                _ => (c ^ (b | !d), (7 * i) % 16),
            };
            let f = f.wrapping_add(a).wrapping_add(k[i]).wrapping_add(m[g]);
            a = d;
            d = c;
            c = b;
            b = b.wrapping_add(f.rotate_left(S[i]));
        }
        a0 = a0.wrapping_add(a);
        b0 = b0.wrapping_add(b);
        c0 = c0.wrapping_add(c);
        d0 = d0.wrapping_add(d);
    }
    let mut out = [0u8; 16];
    for (i, v) in [a0, b0, c0, d0].iter().enumerate() {
        out[i * 4..i * 4 + 4].copy_from_slice(&v.to_le_bytes());
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn md5_matches_the_reference() {
        let hex = |d: [u8; 16]| d.iter().map(|b| format!("{b:02x}")).collect::<String>();
        assert_eq!(hex(md5(b"")), "d41d8cd98f00b204e9800998ecf8427e");
        assert_eq!(hex(md5(b"The quick brown fox jumps over the lazy dog")), "9e107d9d372bb6826bd81d3542a419d6");
    }

    #[test]
    fn offline_uuids_are_what_java_computes() {
        // UUID.nameUUIDFromBytes("OfflinePlayer:Notch".getBytes(UTF_8))
        assert_eq!(offline_uuid("Notch"), 0xb50ad385_829d_3141_a216_7e7d7539ba7f);
    }

    #[test]
    fn default_skins_are_what_java_picks() {
        // DEFAULT_SKINS[Math.floorMod(uuid.hashCode(), 18)], computed with Java
        assert_eq!(default_skin(0x069a79f4_44e9_4726_a5be_fca90e38aaf5), "entity/player/slim/alex");
        assert_eq!(default_skin(0x853c80ef_3c37_49fd_aa49_938b674adae6), "entity/player/slim/ari");
        assert_eq!(default_skin(offline_uuid("Notch")), "entity/player/slim/makena");
        assert_eq!(default_skin(offline_uuid("Ayndpa")), "entity/player/slim/ari");
    }

    #[test]
    fn uuids_parse_with_or_without_dashes() {
        assert_eq!(parse_uuid("069a79f4-44e9-4726-a5be-fca90e38aaf5"), Some(0x069a79f444e94726a5befca90e38aaf5));
        assert_eq!(parse_uuid("069a79f444e94726a5befca90e38aaf5"), Some(0x069a79f444e94726a5befca90e38aaf5));
        assert_eq!(parse_uuid(""), None);
        assert_eq!(parse_uuid("00000000000000000000000000000000"), None);
    }
}
