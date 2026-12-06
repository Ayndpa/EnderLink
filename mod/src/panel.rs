//! The F9 panel, laid out like the Minecraft Java version's (java/overlay/.../Ui.java there): a 200 GUI-pixel
//! column docked on the right, a dark menu background with a bevel, the game's own tab, button and edit box
//! sprites (drawn by `ui.rs`), and a footer with the EOS status.
//!
//! - Hosting: tabs "Room" (big room code, copy buttons, password) and "Manage" (players, lock, unverified
//!   accounts, new code, bans).
//! - Not hosting: "Join a room" (code, password, Join).
//!
//! In a world it lives on the mod's own screen; over the title screens and the pause menu it is an overlay that
//! takes every input while it is open. Each frame the layout is computed from the bridge's state; the three edit
//! boxes live across frames, keeping what was typed and the focus.

use mod_api::{ClientHost, DrawContext};

use crate::bridge::{Phase, State};
use crate::heads::draw_head;
use crate::lang::Lang;
use crate::ui::{self, Field, SHIFT, over};

const PANEL_W: f32 = 200.0;
const MARGIN: f32 = 4.0;
// Minecraft's text colours (formatting codes)
pub const WHITE: u32 = 0xFFFF_FFFF;
pub const GRAY: u32 = 0xFFAA_AAAA;
pub const DARK_GRAY: u32 = 0xFF55_5555;
pub const YELLOW: u32 = 0xFFFF_FF55;
pub const GREEN: u32 = 0xFF55_FF55;
pub const RED: u32 = 0xFFFF_5555;
const LABEL: u32 = 0xFFA0_A0A0;

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Action {
    Join,
    CopyCode,
    CopyInvite,
    SavePw,
    ClearPw,
    Lock(bool),
    Unverified(bool),
    NewCode,
    Kick(String),
    Ban(String),
    Unban(String),
}

#[derive(Clone, PartialEq)]
enum Kind {
    Button(String, Action),
    Field(&'static str, usize),
}

#[derive(Clone, PartialEq)]
struct Spec {
    rect: [f32; 4],
    kind: Kind,
}

/// Something drawn this frame besides the widgets.
enum Item {
    Text(String, [f32; 2], u32),
    Centered(String, f32, f32, u32),
    Big(String, [f32; 2], u32),
    /// (name, Minecraft UUID or empty, at, size)
    Head(String, String, [f32; 2], f32),
    /// A separator line `[x, y, width]`, like vanilla's header / footer separators.
    Line([f32; 3]),
}

/// The edit boxes, by name.
const FIELDS: [&str; 3] = ["code", "pw", "roompw"];

pub struct Panel {
    fields: Vec<(&'static str, Field)>,
    focus: Option<&'static str>,
    /// The field a left button press started in, extended by dragging.
    dragging: Option<&'static str>,
    specs: Vec<Spec>,
    items: Vec<Item>,
    rect: [f32; 4],
    /// The two tabs while hosting, and which one is shown.
    tabs: Vec<[f32; 4]>,
    pub tab: usize,
    /// Playing this window's own world (not open to LAN yet): joining is not possible here, so the join page
    /// becomes a hint page, as in the Java version.
    pub singleplayer: bool,
    /// Connected to a server this window does not own: a room joined through EnderLink (the bridge reports it as
    /// `connected`) or any other multiplayer server. Joining is not possible here either.
    pub in_server: bool,
    /// Host option "unverified accounts may join" (unverified.rs); None when this game does not support it.
    pub unverified: Option<bool>,
    /// The world open now was started with the other setting: a change applies once it is opened again.
    pub unverified_pending: bool,
    hints: Vec<(&'static str, String)>,
    room_pw_seen: String,
}

impl Default for Panel {
    fn default() -> Self {
        Panel {
            fields: FIELDS.iter().map(|&n| (n, Field::new(field_max(n)))).collect(),
            focus: None,
            dragging: None,
            specs: Vec::new(),
            items: Vec::new(),
            rect: [0.0; 4],
            tabs: Vec::new(),
            tab: 0,
            singleplayer: false,
            in_server: false,
            unverified: Some(true),
            unverified_pending: false,
            hints: Vec::new(),
            room_pw_seen: String::new(),
        }
    }
}

/// Splits `text` into lines no wider than `width`, by characters (works for CJK and spaces alike).
fn wrap(draw: &dyn DrawContext, text: &str, width: f32) -> Vec<String> {
    let mut lines = Vec::new();
    let mut cur = String::new();
    for c in text.chars() {
        let mut next = cur.clone();
        next.push(c);
        if !cur.is_empty() && draw.text_width(&next) > width {
            // break English at the last space when the word being cut is ASCII; CJK breaks anywhere
            let cut = cur
                .rfind(' ')
                .filter(|&i| i > 0 && c.is_ascii_alphanumeric() && cur[i + 1..].chars().all(|ch| ch.is_ascii_graphic()));
            match cut {
                Some(i) => {
                    lines.push(cur[..i].to_string());
                    cur = cur[i + 1..].to_string();
                    cur.push(c);
                }
                None => {
                    lines.push(std::mem::take(&mut cur));
                    if c != ' ' {
                        cur.push(c);
                    }
                }
            }
        } else {
            cur = next;
        }
    }
    if !cur.is_empty() {
        lines.push(cur);
    }
    lines
}

/// Text at twice the size (the room code).
fn draw_big(draw: &mut dyn DrawContext, text: &str, at: [f32; 2], color: u32) {
    draw.text_scaled(text, at, 2.0, color, true);
}

pub fn normalize_code(s: &str) -> String {
    s.chars().filter(|c| c.is_ascii_alphanumeric()).map(|c| c.to_ascii_uppercase()).collect()
}

/// Reads "XXXX-XXXX" and an optional password ("密码 / password / pw") out of an invite.
pub fn parse_invite(text: &str) -> Option<(String, String)> {
    let up = text.to_uppercase();
    let chars: Vec<char> = up.chars().collect();
    let alnum = |c: char| c.is_ascii_alphanumeric();
    let mut code = None;
    let mut end = 0;
    let mut i = 0;
    while i + 8 <= chars.len() {
        if i > 0 && alnum(chars[i - 1]) {
            i += 1;
            continue;
        }
        let a: String = chars[i..(i + 4).min(chars.len())].iter().collect();
        let dash = chars.get(i + 4) == Some(&'-');
        let start_b = if dash { i + 5 } else { i + 4 };
        if start_b + 4 <= chars.len() && a.chars().all(alnum) {
            let b: String = chars[start_b..start_b + 4].iter().collect();
            let after_ok = chars.get(start_b + 4).is_none_or(|&c| !alnum(c));
            if b.chars().all(alnum) && after_ok && (dash || a.chars().chain(b.chars()).any(|c| c.is_ascii_digit())) {
                code = Some(format!("{a}{b}"));
                end = start_b + 4;
                break;
            }
        }
        i += 1;
    }
    let code = code?;
    let rest: String = chars[end..].iter().collect();
    let mut pw = String::new();
    for marker in ["密码", "PASSWORD", "PW"] {
        if let Some(p) = rest.find(marker) {
            pw = rest[p + marker.len()..]
                .trim_start_matches([' ', ':', '：'])
                .chars()
                .take_while(|c| c.is_ascii_alphanumeric())
                .collect();
            break;
        }
    }
    Some((code, pw))
}

fn field_max(name: &str) -> usize {
    match name {
        "code" => 9,
        _ => 16,
    }
}

fn millis() -> u128 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_millis()).unwrap_or(0)
}

impl Panel {
    fn field(&self, name: &str) -> &Field {
        &self.fields.iter().find(|f| f.0 == name).expect("a known field").1
    }

    fn field_mut(&mut self, name: &str) -> &mut Field {
        &mut self.fields.iter_mut().find(|f| f.0 == name).expect("a known field").1
    }

    fn value(&self, name: &str) -> String {
        self.field(name).value().to_string()
    }

    pub fn set_value(&mut self, name: &'static str, v: &str) {
        self.field_mut(name).set_value(v);
    }

    pub fn join_code(&self) -> String {
        normalize_code(&self.value("code"))
    }
    pub fn join_pw(&self) -> String {
        normalize_code(&self.value("pw"))
    }
    pub fn room_pw(&self) -> String {
        normalize_code(&self.value("roompw"))
    }

    /// The panel's left edge (toasts line up left of it).
    pub fn left(&self) -> f32 {
        self.rect[0]
    }

    pub fn contains(&self, at: [f32; 2]) -> bool {
        over(self.rect, at)
    }

    /// A left click on a tab switches to it; true when it hit one.
    pub fn click_tab(&mut self, at: [f32; 2]) -> bool {
        match self.tabs.iter().position(|r| over(*r, at)) {
            Some(i) => {
                self.tab = i;
                true
            }
            None => false,
        }
    }

    /// Lays out and draws the panel.
    pub fn draw(&mut self, draw: &mut dyn DrawContext, host: &dyn ClientHost, st: &State, lang: Lang, mouse: [f32; 2], version: &str) {
        let [sw, sh] = draw.size();
        self.layout(&*draw, st, lang, sw, sh, version);
        let [x, y, w, h] = self.rect;
        // dark translucent menu with a slot-style bevel, as the Java version
        draw.fill([x, y, w, h], 0xF010_1010);
        draw.fill([x, y, w, 1.0], 0xFF00_0000);
        draw.fill([x, y + h - 1.0, w, 1.0], 0xFF00_0000);
        draw.fill([x, y, 1.0, h], 0xFF00_0000);
        draw.fill([x + w - 1.0, y, 1.0, h], 0xFF00_0000);
        draw.fill([x + 1.0, y + 1.0, w - 2.0, 1.0], 0xFF5A_5A5A);
        draw.fill([x + 1.0, y + h - 2.0, w - 2.0, 1.0], 0xFF2A_2A2A);
        draw.fill([x + 1.0, y + 1.0, 1.0, h - 2.0], 0xFF5A_5A5A);
        draw.fill([x + w - 2.0, y + 1.0, 1.0, h - 2.0], 0xFF2A_2A2A);
        // tabs: vanilla's create-world tabs
        let names = [lang.t("tab.room", &[]), lang.t("tab.manage", &[])];
        for (i, r) in self.tabs.iter().enumerate() {
            let sel = i == self.tab;
            let sprite = match (sel, over(*r, mouse)) {
                (true, true) => "widget/tab_selected_highlighted",
                (true, false) => "widget/tab_selected",
                (false, true) => "widget/tab_highlighted",
                (false, false) => "widget/tab",
            };
            draw.gui_nine_slice(sprite, *r, 0xFFFF_FFFF);
            let tw = draw.text_width(&names[i]);
            draw.text(&names[i], [r[0] + (r[2] - tw) / 2.0, r[1] + (r[3] - 8.0) / 2.0 + 1.0], if sel { WHITE } else { GRAY }, true);
        }
        for item in &self.items {
            match item {
                Item::Text(t, at, c) => draw.text(t, *at, *c, true),
                Item::Centered(t, cx, y, c) => {
                    let tw = draw.text_width(t);
                    draw.text(t, [cx - tw / 2.0, *y], *c, true);
                }
                Item::Big(t, at, c) => draw_big(draw, t, *at, *c),
                Item::Head(name, uuid, at, size) => draw_head(draw, name, uuid, *at, *size),
                Item::Line([lx, ly, lw]) => {
                    draw.fill([*lx, *ly, *lw, 1.0], 0xFF00_0000);
                    draw.fill([*lx, *ly + 1.0, *lw, 1.0], 0xFF4A_4A4A);
                }
            }
        }
        let _ = host;
        for spec in &self.specs {
            match &spec.kind {
                Kind::Button(label, _) => ui::draw_button(draw, spec.rect, label, mouse, true),
                Kind::Field(name, _) => {
                    let hint = self.hints.iter().find(|h| h.0 == *name).map(|h| h.1.clone()).unwrap_or_default();
                    let focused = self.focus == Some(*name);
                    let f = &mut self.fields.iter_mut().find(|f| f.0 == *name).expect("a known field").1;
                    f.draw(draw, spec.rect, &hint, focused);
                }
            }
        }
    }

    fn layout(&mut self, draw: &dyn DrawContext, st: &State, lang: Lang, sw: f32, sh: f32, version: &str) {
        let t = |k: &str, a: &[&str]| lang.t(k, a);
        let w = PANEL_W.min((sw / 2.0 - MARGIN * 2.0).max(150.0)).floor();
        let h = (sh - MARGIN * 2.0).max(120.0).floor();
        let x0 = (sw - w - MARGIN).floor();
        let y0 = MARGIN;
        let l = x0 + 8.0; // content left
        let cw = w - 16.0; // content width
        let half = ((w - 20.0) / 2.0).floor();
        let mut items = Vec::new();
        let mut specs = Vec::new();
        let mut tabs = Vec::new();
        let para = |items: &mut Vec<Item>, y: &mut f32, s: &str, c: u32| {
            for line in wrap(draw, s, cw) {
                items.push(Item::Text(line, [l, *y], c));
                *y += 11.0;
            }
        };
        let hosting = st.get("hosting") == "1";
        // "connected": code, host, world, route, host UUID of the room this game is playing in
        let remote: Option<Vec<String>> = (self.in_server && !st.get("connected").is_empty())
            .then(|| st.get("connected").split('\t').map(str::to_string).collect());
        let mut y;
        if hosting {
            let tw = ((w - 12.0) / 2.0).floor();
            for i in 0..2 {
                tabs.push([x0 + 6.0 + i as f32 * tw, y0 + 6.0, tw, 20.0]);
            }
            items.push(Item::Line([x0 + 6.0, y0 + 26.0, w - 12.0]));
            y = y0 + 34.0;
        } else {
            self.tab = 0;
            let title = if remote.is_some() {
                "remote.title"
            } else if self.in_server {
                "server.title"
            } else if self.singleplayer {
                "sp.title"
            } else {
                "join.title"
            };
            items.push(Item::Centered(t(title, &[]), x0 + w / 2.0, y0 + 10.0, WHITE));
            items.push(Item::Line([x0 + 6.0, y0 + 24.0, w - 12.0]));
            y = y0 + 32.0;
        }

        if let (false, Some(f)) = (hosting, &remote) {
            // ---- in a room joined through EnderLink: whose, which world, how we are connected
            let g = |i: usize| f.get(i).map(String::as_str).unwrap_or("");
            items.push(Item::Head(g(1).to_string(), g(4).to_string(), [l, y + 1.0], 16.0));
            items.push(Item::Text(t("remote.host", &[g(1)]), [l + 20.0, y], WHITE));
            items.push(Item::Text(g(2).to_string(), [l + 20.0, y + 10.0], GRAY));
            y += 26.0;
            let route = if g(3).is_empty() { "unknown" } else { g(3) };
            let rows = [
                (t("room.code", &[]), g(0).to_string(), YELLOW),
                (t("remote.route", &[]), t(&format!("route.{route}"), &[]), if route == "direct" { GREEN } else { YELLOW }),
            ];
            for (label, value, color) in rows {
                items.push(Item::Text(label, [l, y], LABEL));
                let vw = draw.text_width(&value);
                items.push(Item::Text(value, [x0 + w - 8.0 - vw, y], color));
                y += 13.0;
            }
            y += 8.0;
            para(&mut items, &mut y, &t("remote.leave", &[]), GRAY);
        } else if !hosting && self.in_server {
            // ---- on another multiplayer server
            para(&mut items, &mut y, &t("server.body", &[]), WHITE);
            y += 8.0;
            items.push(Item::Text(t("sp.join", &[]), [l, y], YELLOW));
            y += 12.0;
            para(&mut items, &mut y, &t("server.join.body", &[]), GRAY);
        } else if !hosting && self.singleplayer {
            // ---- in a singleplayer world: how to host it, or how to join instead
            para(&mut items, &mut y, &t("sp.body", &[]), WHITE);
            y += 8.0;
            items.push(Item::Text(t("sp.host", &[]), [l, y], YELLOW));
            y += 12.0;
            para(&mut items, &mut y, &t("sp.host.body", &[]), GRAY);
            y += 8.0;
            items.push(Item::Text(t("sp.join", &[]), [l, y], YELLOW));
            y += 12.0;
            para(&mut items, &mut y, &t("sp.join.body", &[]), GRAY);
        } else if !hosting {
            // ---- join by room code
            items.push(Item::Text(t("join.code", &[]), [l, y], LABEL));
            specs.push(Spec { rect: [l, y + 11.0, cw, 20.0], kind: Kind::Field("code", field_max("code")) });
            y += 36.0;
            items.push(Item::Text(t("join.pass", &[]), [l, y], LABEL));
            specs.push(Spec { rect: [l, y + 11.0, cw, 20.0], kind: Kind::Field("pw", field_max("pw")) });
            y += 38.0;
            specs.push(Spec { rect: [l, y, cw, 20.0], kind: Kind::Button(t("join.button", &[]), Action::Join) });
            y += 30.0;
            let joining = st.get("joining");
            if !joining.is_empty() {
                let f: Vec<&str> = joining.split('\t').collect();
                let g = |i: usize| f.get(i).copied().unwrap_or("");
                match g(1) {
                    "searching" => {
                        let dots = ["O o o", "o O o", "o o O", "o O o"][(millis() / 300 % 4) as usize];
                        para(&mut items, &mut y, &format!("{}  {dots}", t("join.searching", &[g(0)])), GRAY);
                    }
                    "version" => {
                        para(&mut items, &mut y, &t("join.version", &[&format!("v{}", g(4)), &format!("v{version}")]), RED);
                        para(&mut items, &mut y, &t("join.version.hint", &[]), GRAY);
                    }
                    _ if g(2) == "1" && self.join_pw().is_empty() => para(&mut items, &mut y, &t("join.needpw", &[g(3)]), YELLOW),
                    _ => para(&mut items, &mut y, &t("join.found", &[g(3)]), GREEN),
                }
                y += 5.0;
            }
            para(&mut items, &mut y, &t("join.help", &[]), GRAY);
            y += 6.0;
            if st.phase == Phase::Running && st.get("status") != "online" {
                para(&mut items, &mut y, &t("join.wait", &[]), YELLOW);
            }
        } else if self.tab == 0 {
            // ---- room: big code, copy, password
            items.push(Item::Text(t("room.code", &[]), [l, y], LABEL));
            let code = st.get("code").to_string();
            let big = draw.text_width(&code) * 2.0;
            items.push(Item::Big(code, [x0 + ((w - big) / 2.0).floor(), y + 12.0], YELLOW));
            y += 34.0;
            specs.push(Spec { rect: [l, y, half, 20.0], kind: Kind::Button(t("room.copy", &[]), Action::CopyCode) });
            specs.push(Spec { rect: [l + half + 4.0, y, cw - half - 4.0, 20.0], kind: Kind::Button(t("room.invite", &[]), Action::CopyInvite) });
            y += 30.0;
            items.push(Item::Text(t("room.pw", &[]), [l, y], LABEL));
            let pw = st.get("password").to_string();
            if pw != self.room_pw_seen {
                self.room_pw_seen = pw.clone();
                self.set_value("roompw", &pw);
            }
            specs.push(Spec { rect: [l, y + 11.0, cw, 20.0], kind: Kind::Field("roompw", field_max("roompw")) });
            y += 36.0;
            specs.push(Spec { rect: [l, y, half, 20.0], kind: Kind::Button(t("room.pw.save", &[]), Action::SavePw) });
            specs.push(Spec { rect: [l + half + 4.0, y, cw - half - 4.0, 20.0], kind: Kind::Button(t("room.pw.clear", &[]), Action::ClearPw) });
            y += 30.0;
            para(&mut items, &mut y, &t("room.pw.rules", &[]), GRAY);
            y += 4.0;
            let locked = st.get("locked") == "1";
            let count = t("room.online", &[&st.players.len().to_string()]);
            let cw2 = draw.text_width(&count);
            items.push(Item::Text(t(if locked { "room.locked" } else { "room.open" }, &[]), [l, y], if locked { RED } else { GREEN }));
            items.push(Item::Text(count, [x0 + w - 8.0 - cw2, y], GRAY));
        } else {
            // ---- manage: players, lock, new code, bans
            items.push(Item::Text(t("manage.players", &[&st.players.len().to_string()]), [l, y], WHITE));
            y += 13.0;
            if st.players.is_empty() {
                items.push(Item::Text(t("manage.players.none", &[]), [l, y + 2.0], GRAY));
                y += 16.0;
            }
            let kick = t("manage.kick", &[]);
            let ban = t("manage.ban", &[]);
            let (kw, bw) = (draw.text_width(&kick) + 10.0, draw.text_width(&ban) + 10.0);
            for (name, route, puid, uuid) in st.players.iter().take(6) {
                items.push(Item::Head(name.clone(), uuid.clone(), [l, y + 2.0], 12.0));
                let bx = x0 + w - 8.0 - bw;
                let kx = bx - 3.0 - kw;
                items.push(Item::Text(name.clone(), [l + 16.0, y + 4.0], WHITE));
                if !route.is_empty() {
                    let rt = t(&format!("route.{route}"), &[]);
                    let rw = draw.text_width(&rt);
                    items.push(Item::Text(rt, [kx - 4.0 - rw, y + 4.0], if route == "direct" { GREEN } else { YELLOW }));
                }
                specs.push(Spec { rect: [kx, y, kw, 16.0], kind: Kind::Button(kick.clone(), Action::Kick(puid.clone())) });
                specs.push(Spec { rect: [bx, y, bw, 16.0], kind: Kind::Button(ban.clone(), Action::Ban(puid.clone())) });
                y += 19.0;
            }
            y += 6.0;
            items.push(Item::Text(t("manage.settings", &[]), [l, y], WHITE));
            y += 12.0;
            let locked = st.get("locked") == "1";
            let onoff = t(if locked { "option.on" } else { "option.off" }, &[]);
            specs.push(Spec { rect: [l, y, cw, 20.0], kind: Kind::Button(t("manage.lock", &[&onoff]), Action::Lock(!locked)) });
            y += 23.0;
            let value = match self.unverified {
                None => t("manage.unverified.na", &[]),
                Some(on) => t(if on { "option.on" } else { "option.off" }, &[]),
            };
            let toggle = Action::Unverified(!self.unverified.unwrap_or(true));
            specs.push(Spec { rect: [l, y, cw, 20.0], kind: Kind::Button(t("manage.unverified", &[&value]), toggle) });
            y += 22.0;
            if self.unverified.is_some() {
                para(&mut items, &mut y, &t("manage.unverified.hint", &[]), GRAY);
                if self.unverified_pending {
                    para(&mut items, &mut y, &t("manage.unverified.pending", &[]), YELLOW);
                }
                y += 3.0;
            }
            specs.push(Spec { rect: [l, y, cw, 20.0], kind: Kind::Button(t("manage.newcode", &[]), Action::NewCode) });
            y += 30.0;
            items.push(Item::Text(t("manage.banned", &[&st.banned.len().to_string()]), [l, y], WHITE));
            y += 13.0;
            if st.banned.is_empty() {
                items.push(Item::Text(t("manage.banned.none", &[]), [l, y + 2.0], GRAY));
            }
            let un = t("manage.unban", &[]);
            let uw = draw.text_width(&un) + 10.0;
            for (puid, name, uuid) in st.banned.iter().take(5) {
                items.push(Item::Head(name.clone(), uuid.clone(), [l, y + 2.0], 12.0));
                items.push(Item::Text(name.clone(), [l + 16.0, y + 4.0], GRAY));
                specs.push(Spec { rect: [x0 + w - 8.0 - uw, y, uw, 16.0], kind: Kind::Button(un.clone(), Action::Unban(puid.clone())) });
                y += 19.0;
            }
        }

        // ---- footer: separator, EOS status, version · NAT · how to close
        let footer = y0 + h - 28.0;
        items.push(Item::Line([x0 + 6.0, footer, w - 12.0]));
        let (s1, c1) = match &st.phase {
            Phase::Starting => (t("status.starting", &[]), YELLOW),
            Phase::Missing => (t("status.missing", &[]), RED),
            Phase::Dead => (t("status.dead", &[]), RED),
            Phase::WrongVersion(v) => (t("status.version", &[v, version]), RED),
            Phase::Running => match st.get("status") {
                "online" => (t("status.online", &[]), GREEN),
                "error" => (t("status.error", &[st.get("error")]), RED),
                _ if st.get("waited").parse::<u32>().unwrap_or(0) >= 3 => (t("status.connecting.secs", &[st.get("waited")]), YELLOW),
                _ => (t("status.connecting", &[]), YELLOW),
            },
        };
        items.push(Item::Centered(s1, x0 + w / 2.0, footer + 6.0, c1));
        let nat = match st.get("nat") {
            "" => "?",
            n => n,
        };
        items.push(Item::Centered(format!("v{version} · NAT {nat} · {}", t("footer.close", &[])), x0 + w / 2.0, footer + 16.0, DARK_GRAY));

        self.rect = [x0, y0, w, h];
        self.items = items;
        self.tabs = tabs;
        self.hints = vec![("code", t("join.code.hint", &[])), ("pw", t("join.pass.hint", &[])), ("roompw", t("room.pw.hint", &[]))];
        // a field that is no longer shown loses the focus
        if let Some(f) = self.focus {
            if !specs.iter().any(|s| matches!(s.kind, Kind::Field(n, _) if n == f)) {
                self.focus = None;
            }
        }
        self.specs = specs;
    }

    fn shown_fields(&self) -> Vec<&'static str> {
        self.specs.iter().filter_map(|s| if let Kind::Field(n, _) = s.kind { Some(n) } else { None }).collect()
    }

    /// Enter in a field: Save for the room password, Join for the others.
    fn submit(name: &str) -> Action {
        if name == "roompw" { Action::SavePw } else { Action::Join }
    }

    /// A key while the panel is open: Tab moves the focus, Enter submits, the rest goes to the focused field.
    pub fn key_pressed(&mut self, host: &mut dyn ClientHost, key: &str, mods: u32) -> Option<Action> {
        let shown = self.shown_fields();
        match key {
            "key.keyboard.tab" if !shown.is_empty() => {
                let at = self.focus.and_then(|f| shown.iter().position(|&n| n == f));
                let next = match (at, mods & SHIFT != 0) {
                    (None, false) => 0,
                    (None, true) => shown.len() - 1,
                    (Some(i), false) => (i + 1) % shown.len(),
                    (Some(i), true) => (i + shown.len() - 1) % shown.len(),
                };
                self.focus = Some(shown[next]);
                self.field_mut(shown[next]).edit.select_all();
                None
            }
            "key.keyboard.enter" | "key.keyboard.keypad.enter" => self.focus.map(Self::submit),
            _ => {
                if let Some(f) = self.focus {
                    self.field_mut(f).key(host, key, mods);
                }
                None
            }
        }
    }

    pub fn char_typed(&mut self, c: char) {
        if let Some(f) = self.focus {
            self.field_mut(f).char_typed(c);
        }
    }

    /// A press inside the panel: a button acts, a field takes the focus and the cursor.
    pub fn mouse_pressed(&mut self, at: [f32; 2], button: i32, mods: u32) -> Option<Action> {
        if button != 0 {
            return None;
        }
        let hit = self.specs.iter().find(|s| over(s.rect, at)).map(|s| s.kind.clone());
        match hit {
            Some(Kind::Button(_, action)) => Some(action),
            Some(Kind::Field(name, _)) => {
                self.focus = Some(name);
                self.dragging = Some(name);
                self.field_mut(name).click(at[0], mods & SHIFT != 0);
                None
            }
            None => {
                self.focus = None;
                None
            }
        }
    }

    pub fn mouse_dragged(&mut self, at: [f32; 2], button: i32) {
        if button == 0 {
            if let Some(name) = self.dragging {
                self.field_mut(name).drag(at[0]);
            }
        }
    }

    pub fn mouse_released(&mut self, button: i32) {
        if button == 0 {
            self.dragging = None;
        }
    }

    /// The join form is shown and usable: not hosting and not inside a world.
    pub fn joinable(&self, hosting: bool) -> bool {
        !hosting && !self.singleplayer && !self.in_server
    }

    /// Opening the panel puts the caret in the room code field (when the join page shows).
    pub fn focus_code(&mut self) {
        self.focus = Some("code");
        self.field_mut("code").edit.move_cursor_to_end(false);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn invites_parse_in_both_languages() {
        assert_eq!(parse_invite("Sunrise EnderLink 房间号 K7Q2-9FMX 密码 abcd"), Some(("K7Q29FMX".into(), "ABCD".into())));
        assert_eq!(parse_invite("Sunrise EnderLink room K7Q2-9FMX password: Secret1"), Some(("K7Q29FMX".into(), "SECRET1".into())));
        assert_eq!(parse_invite("k7q29fmx"), Some(("K7Q29FMX".into(), String::new())));
        assert_eq!(parse_invite("no code here"), None);
    }
}
