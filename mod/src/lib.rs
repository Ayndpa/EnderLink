//! EnderLink for Sunrise: play with friends by room code over Epic Online Services, no server needed.
//!
//! - Host: open the world to LAN (Esc → Open to LAN). The mod finds the LAN port (host.rs) and tells the bridge,
//!   which opens an EOS room and tunnels each friend into the LAN port.
//! - Guest: F9, enter the room code, Join. The bridge finds the room and announces it on the LAN discovery
//!   group, so it shows under Multiplayer → LAN worlds; joining it goes through the bridge's tunnel. Outside a
//!   world the mod also connects to it right away, through the game's own Direct Connection function
//!   (autojoin.rs).
//!
//! The EOS work happens in `enderlink-bridge.exe` (bridge.rs): a `.smod` may not carry executables or DLLs, so
//! setup.exe installs it. Apart from autojoin.rs and unverified.rs (game functions found by name, game.rs; off if
//! they are missing), only the mod API is used, so the mod keeps building and working on later Sunrise builds.

mod autojoin;
mod bridge;
mod game;
mod heads;
mod host;
mod lang;
mod panel;
mod toasts;
mod ui;
mod unverified;

use std::sync::{Arc, Mutex};

use mod_api::{
    self, ClientHost, ClientStoppingEvent, ClientTickPreEvent, Flow, Hooks, InputKeyEvent, RenderGuiPostEvent,
    KeyAction, ScreenCharTypedPreEvent, ScreenClosingEvent, ScreenKeyPressedPreEvent, ScreenMouseButtonPressedPreEvent,
    ScreenMouseButtonReleasedPreEvent, ScreenMouseDraggedPreEvent, ScreenMouseScrolledPreEvent, ScreenRenderPostEvent,
};

use bridge::{Bridge, Event, Phase};
use lang::Lang;
use panel::{Action, Panel};
use toasts::Toasts;

/// Must equal `kVersion` in native/src/version.h and the manifest's version.
pub const VERSION: &str = "0.2.1";
/// The mod id, which also names its screen.
const ID: &str = "enderlink";

struct Inner {
    bridge: Option<Bridge>,
    panel: Panel,
    /// The panel is shown (on the mod's screen in a world, as an overlay over other screens).
    open: bool,
    /// Ask the next client tick to close the mod's screen (input hooks only get a read-only host).
    close_screen: bool,
    toasts: Toasts,
    lang: Lang,
    ticks: u64,
    hosting: bool,
    /// Playing this window's own world: the panel shows a hint page instead of the join form.
    singleplayer: bool,
    identity: String,
    phase_seen: Phase,
    /// A found room's local port, to connect to on the next tick (autojoin.rs).
    autojoin: Option<u16>,
    /// Host option: unverified accounts may join the worlds started from now on (unverified.rs).
    unverified: bool,
    /// Whether the world open now lets unverified accounts in (the setting when it started), while one is open.
    world_unverified: Option<bool>,
}

pub struct EnderLink {
    inner: Mutex<Inner>,
    probe: Arc<host::LanProbe>,
}

impl Default for EnderLink {
    fn default() -> Self {
        // before any world starts: the setting is read when a world starts
        let unverified = unverified::load() && unverified::apply(true);
        EnderLink {
            inner: Mutex::new(Inner {
                bridge: None,
                panel: Panel::default(),
                open: false,
                close_screen: false,
                toasts: Toasts::default(),
                lang: system_lang(),
                ticks: 0,
                hosting: false,
                singleplayer: false,
                identity: String::new(),
                phase_seen: Phase::Starting,
                autojoin: None,
                unverified,
                world_unverified: None,
            }),
            probe: Arc::new(host::LanProbe::default()),
        }
    }
}

/// The game's language from options.txt in the game folder (the working directory), else the system's.
fn options_lang() -> Option<Lang> {
    let text = std::fs::read_to_string("options.txt").ok()?;
    let line = text.lines().find(|l| l.starts_with("lang:"))?;
    Some(Lang::from_code(line.trim_start_matches("lang:").trim()))
}

fn is_hotkey(key: &str, modifiers: u32) -> bool {
    key == "key.keyboard.f9" || (key == "key.keyboard.f3" && modifiers & 1 != 0)
}

/// Appends a line to `mod.log` beside the bridge's `bridge.log`.
pub fn log(line: &str) {
    use std::io::Write;
    let dir = bridge::install_dir();
    let _ = std::fs::create_dir_all(&dir);
    if let Ok(mut f) = std::fs::OpenOptions::new().create(true).append(true).open(dir.join("mod.log")) {
        let secs = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0);
        let _ = writeln!(f, "{secs} {line}");
    }
}

/// A panic in a hook takes the game down with no crash report; leave its message and place in mod.log.
fn install_panic_log() {
    let previous = std::panic::take_hook();
    std::panic::set_hook(Box::new(move |info| {
        log(&format!("panic: {info}"));
        previous(info);
    }));
}

fn system_lang() -> Lang {
    if let Some(l) = options_lang() {
        return l;
    }
    #[cfg(windows)]
    {
        unsafe extern "system" {
            fn GetUserDefaultUILanguage() -> u16;
        }
        if unsafe { GetUserDefaultUILanguage() } & 0x3ff == 0x04 {
            return Lang::Zh;
        }
    }
    Lang::En
}

impl Inner {
    fn send(&self, line: &str) {
        if let Some(b) = &self.bridge {
            b.send(line);
        }
    }

    fn toast(&mut self, title: String, body: String, kind: &str) {
        self.toasts.push(kind, String::new(), String::new(), title, body);
    }

    /// A button or Enter in a field: act on it. Clipboard writes work here (the game is handling an input).
    fn act(&mut self, host: &dyn ClientHost, action: Action) {
        let lang = self.lang;
        match action {
            Action::Join => {
                if !self.panel.joinable(self.hosting) {
                    return;
                }
                let code = self.panel.join_code();
                if code.len() != 8 {
                    self.toast(lang.t("toast.code.short", &[]), lang.t("toast.code.short.body", &[]), "error");
                    return;
                }
                let pw = self.panel.join_pw();
                self.send(&format!("join {code} {pw}").trim_end().to_string());
                let pretty = format!("{}-{}", &code[..4], &code[4..]);
                self.toast(lang.t("toast.joining", &[&pretty]), lang.t("toast.joining.body", &[]), "info");
            }
            Action::CopyCode => {
                let code = self.state().get("code").to_string();
                if host.set_clipboard_text(&code) {
                    self.toast(lang.t("toast.copied.code", &[&code]), lang.t("toast.copied.code.body", &[]), "info");
                }
            }
            Action::ClearPw => {
                self.panel.set_value("roompw", "");
                self.send("pw ");
            }
            Action::CopyInvite => {
                let st = self.state();
                let mut text = lang.t("invite.code", &[st.get("code")]);
                if !st.get("password").is_empty() {
                    text += &lang.t("invite.password", &[st.get("password")]);
                }
                if host.set_clipboard_text(&text) {
                    self.toast(lang.t("toast.copied.invite", &[]), lang.t("toast.copied.invite.body", &[]), "room");
                }
            }
            Action::SavePw => {
                let pw = self.panel.room_pw();
                if !pw.is_empty() && pw.len() < 4 {
                    self.toast(lang.t("toast.pw.short", &[]), lang.t("toast.pw.short.body", &[]), "error");
                } else {
                    self.send(&format!("pw {pw}"));
                }
            }
            Action::Lock(on) => self.send(if on { "lock 1" } else { "lock 0" }),
            Action::Unverified(on) => {
                if !unverified::apply(on) {
                    return;
                }
                unverified::save(on);
                self.unverified = on;
                let reopen = self.world_unverified.is_some_and(|w| w != on);
                self.panel.unverified = Some(on);
                self.panel.unverified_pending = reopen;
                let body = if reopen { lang.t("unverified.reopen", &[]) } else { lang.t(if on { "unverified.on.body" } else { "unverified.off.body" }, &[]) };
                self.toast(lang.t(if on { "unverified.on" } else { "unverified.off" }, &[]), body, "info");
            }
            Action::NewCode => self.send("newcode"),
            Action::Kick(p) => self.send(&format!("kick {p}")),
            Action::Ban(p) => self.send(&format!("ban {p}")),
            Action::Unban(p) => self.send(&format!("unban {p}")),
        }
    }

    /// Left of the panel while it is open, as in the Java version; otherwise in the top-right corner, below the
    /// game's own toasts (they draw after this, so they would cover ours).
    fn draw_toasts(&mut self, host: &dyn ClientHost, draw: &mut dyn mod_api::DrawContext) {
        let (right, top) = if self.open && self.panel.left() > 0.0 {
            (self.panel.left() - 4.0, 4.0)
        } else {
            let below = host.visible_toasts().iter().map(|t| t[1] + t[3]).fold(0.0f32, f32::max);
            (draw.size()[0] - 4.0, (below + 2.0).max(4.0))
        };
        self.toasts.draw(draw, right, top);
    }

    fn close(&mut self, host: &dyn ClientHost) {
        self.open = false;
        if host.mod_screen() == Some(ID) {
            self.close_screen = true;
        }
    }

    fn state(&self) -> bridge::State {
        match &self.bridge {
            Some(b) => b.state.lock().unwrap().clone(),
            None => bridge::State::default(),
        }
    }

    /// Bridge events become toasts.
    fn drain_events(&mut self) {
        let Some(b) = &self.bridge else { return };
        let (events, phase) = {
            let mut s = b.state.lock().unwrap();
            (std::mem::take(&mut s.events), s.phase.clone())
        };
        let lang = self.lang;
        for e in events {
            match e {
                Event::Toast { kind, title, body } => {
                    // the player a join / leave toast is about: the title message's first argument
                    let who = title.split('').nth(1).unwrap_or("").to_string();
                    // "join;<uuid>": the player's Minecraft UUID, for the head
                    let (kind, uuid) = kind.split_once(';').unwrap_or((&kind, ""));
                    self.toasts.push(kind, who, uuid.to_string(), lang.msg(&title), lang.msg(&body));
                }
                Event::Found { port, title, uuid } => {
                    let who = title.split(" - ").next().unwrap_or("").to_string();
                    self.toasts.push("found", who, uuid, lang.t("toast.found", &[&title]), lang.t("toast.found.body", &[]));
                    if port != 0 {
                        self.autojoin = Some(port);
                    }
                }
            }
        }
        if phase != self.phase_seen {
            if phase == Phase::Dead && self.phase_seen == Phase::Running {
                self.toast(lang.t("toast.bridge.dead", &[]), lang.t("toast.bridge.dead.body", &[]), "error");
            }
            self.phase_seen = phase;
        }
    }

    /// Once a second: is this window's world open to LAN? Tell the bridge (it closes the room 6 s after the last
    /// report).
    fn update_host(&mut self, host: &dyn ClientHost, probe: &Arc<host::LanProbe>) {
        let server = host.client_session().client_server();
        let own = server.as_ref().filter(|s| s.integrated_local);
        self.singleplayer = own.is_some();
        self.panel.singleplayer = self.singleplayer;
        self.panel.in_server = server.as_ref().is_some_and(|s| !s.integrated_local);
        // the world's mode was fixed when it started (unverified.rs)
        self.world_unverified = own.as_ref().map(|_| self.world_unverified.unwrap_or_else(unverified::active));
        self.panel.unverified = unverified::supported().then_some(self.unverified);
        self.panel.unverified_pending = self.world_unverified.is_some_and(|w| w != self.unverified);
        let Some(own) = own else {
            probe.clear();
            if self.hosting {
                self.send("unhost");
                self.hosting = false;
            }
            return;
        };
        probe.refresh();
        match probe.port() {
            Some(port) => {
                let world = own.name.clone().unwrap_or_else(|| "Sunrise".into());
                self.send(&format!("host {port} {world}"));
                self.hosting = true;
            }
            None if self.hosting => {
                self.send("unhost");
                self.hosting = false;
            }
            None => {}
        }
    }
}

#[mod_api::sunrise_mod]
impl Hooks for EnderLink {
    fn client_tick_pre(&self, host: &mut dyn ClientHost, _: &mut ClientTickPreEvent) {
        // Never call into the game while holding `inner`: opening or closing a screen runs other hooks of this mod
        // (screen_closing...) on this same thread, which would wait for the lock forever.
        let close = std::mem::take(&mut self.inner.lock().unwrap().close_screen);
        if close {
            host.mod_screen_close(ID);
        }
        // a found room: connect outside a world (in one, it waits in the LAN list); outside the lock, see above
        let port = self.inner.lock().unwrap().autojoin.take();
        if let Some(port) = port.filter(|_| !host.playing()) {
            if autojoin::join(host, port) {
                let open = std::mem::take(&mut self.inner.lock().unwrap().open);
                if open {
                    host.mod_screen_close(ID);
                }
            }
        }
        let mut me = self.inner.lock().unwrap();
        if me.bridge.is_none() {
            install_panic_log();
            me.bridge = Some(Bridge::start("Player"));
        }
        me.ticks += 1;
        // the panel belongs to a screen: playing with no screen means it was left behind
        if me.open && host.playing() && host.mod_screen() != Some(ID) {
            me.open = false;
        }
        me.drain_events();
        if me.ticks % 20 == 0 {
            // the game's language, on the title screens too (`client_language()` is None outside a world): the
            // vanilla language files name their own code under `language.code`
            let code = host.translate("language.code").or_else(|| host.client_session().client_language().map(|c| c.to_string()));
            if let Some(code) = code.filter(|c| !c.is_empty() && c != "language.code") {
                me.lang = Lang::from_code(&code);
            }
            // the host's own name and UUID, from its LAN status reply (the player handle's are server-side)
            if let Some((name, uuid)) = self.probe.host_identity() {
                let identity = format!("{name} {uuid}");
                if identity != me.identity {
                    me.send(&format!("identity {identity}"));
                    me.identity = identity;
                }
            }
            me.update_host(&*host, &self.probe);
        }
    }

    fn client_stopping(&self, _: &mut dyn ClientHost, _: &mut ClientStoppingEvent) {
        if let Some(b) = &self.inner.lock().unwrap().bridge {
            b.stop();
        }
    }

    /// F9 (or Shift+F3, as in the other EnderLink versions) shows or hides the panel, in a world, on the title
    /// screens and over the pause menu. In a world Shift+F3 also toggles F3's debug screen (the debug keys run before
    /// mods hear a key), so F9 is the one the texts name.
    fn input_key(&self, host: &mut dyn ClientHost, event: &mut InputKeyEvent<'_>) {
        if event.action != KeyAction::Press || !is_hotkey(event.key, event.modifiers) {
            return;
        }
        let was_open = {
            let mut me = self.inner.lock().unwrap();
            let was = me.open;
            me.open = false;
            was
        };
        if was_open {
            if host.mod_screen() == Some(ID) {
                host.mod_screen_close(ID); // runs screen_closing: the lock must be free
            }
            return;
        }
        if host.playing() {
            if !host.mod_screen_open(ID) {
                return;
            }
        } else if host.observed_screen_id().is_none() {
            return; // a loading screen or a prompt: nothing to draw over
        }
        let mut me = self.inner.lock().unwrap();
        me.open = true;
        me.panel.focus_code();
    }

    fn screen_render_post(&self, host: &dyn ClientHost, event: &mut ScreenRenderPostEvent<'_>) {
        let mut me = self.inner.lock().unwrap();
        if me.open {
            let st = me.state();
            let lang = me.lang;
            let mouse = event.screen.mouse;
            let me = &mut *me;
            me.panel.draw(&mut *event.draw, host, &st, lang, mouse, VERSION);
        } else if event.screen.id == "title" {
            let hint = me.lang.t("hint.title", &[VERSION]);
            event.draw.text(&hint, [4.0, 4.0], 0xFFB0_B0B0, true);
        }
        me.draw_toasts(host, &mut *event.draw);
    }

    /// The toasts over the HUD when no screen is open (with a screen, `screen_render_post` draws them over it:
    /// there is no hook after screens any more).
    fn render_gui_post(&self, host: &dyn ClientHost, event: &mut RenderGuiPostEvent<'_>) {
        if host.observed_screen_id().is_some() || host.mod_screen().is_some() {
            return;
        }
        self.inner.lock().unwrap().draw_toasts(host, &mut *event.draw);
    }

    fn screen_closing(&self, host: &dyn ClientHost, _: &mut ScreenClosingEvent<'_>) {
        let mut me = self.inner.lock().unwrap();
        if me.open && host.mod_screen() == Some(ID) {
            me.open = false;
        }
    }

    // ---- input while the panel is open: the panel takes all of it

    fn screen_key_pressed_pre(&self, host: &mut dyn ClientHost, event: &mut ScreenKeyPressedPreEvent<'_>) -> Flow {
        let mut me = self.inner.lock().unwrap();
        if !me.open {
            return Flow::Continue;
        }
        let (key, mods) = (event.key, event.modifiers);
        if is_hotkey(key, mods) {
            return Flow::Cancel; // input_key toggles
        }
        if key == "key.keyboard.escape" {
            me.close(&*host);
            return Flow::Cancel;
        }
        if key == "key.keyboard.v" && mods & ui::CTRL != 0 && me.panel.joinable(me.hosting) {
            if let Some((code, pw)) = host.clipboard_text().as_deref().and_then(panel::parse_invite) {
                me.panel.set_value("code", &format!("{}-{}", &code[..4], &code[4..]));
                me.panel.set_value("pw", &pw);
                return Flow::Cancel;
            }
        }
        if let Some(a) = me.panel.key_pressed(host, key, mods) {
            me.act(&*host, a);
        }
        Flow::Cancel
    }

    fn screen_char_typed_pre(&self, _: &mut dyn ClientHost, event: &mut ScreenCharTypedPreEvent<'_>) -> Flow {
        let mut me = self.inner.lock().unwrap();
        if !me.open {
            return Flow::Continue;
        }
        me.panel.char_typed(event.c);
        Flow::Cancel
    }

    fn screen_mouse_button_pressed_pre(&self, host: &mut dyn ClientHost, event: &mut ScreenMouseButtonPressedPreEvent<'_>) -> Flow {
        let mut me = self.inner.lock().unwrap();
        if !me.open {
            return Flow::Continue;
        }
        let (at, button, mods) = (event.screen.mouse, event.button, event.modifiers);
        if button == 0 && me.panel.click_tab(at) {
            return Flow::Cancel;
        }
        if !me.panel.contains(at) && button == 0 {
            me.close(&*host); // a click outside closes it, as with vanilla popups
            return Flow::Cancel;
        }
        if let Some(a) = me.panel.mouse_pressed(at, button, mods) {
            me.act(&*host, a);
        }
        Flow::Cancel
    }

    fn screen_mouse_button_released_pre(&self, _: &mut dyn ClientHost, event: &mut ScreenMouseButtonReleasedPreEvent<'_>) -> Flow {
        let mut me = self.inner.lock().unwrap();
        if !me.open {
            return Flow::Continue;
        }
        me.panel.mouse_released(event.button);
        Flow::Cancel
    }

    fn screen_mouse_dragged_pre(&self, _: &mut dyn ClientHost, event: &mut ScreenMouseDraggedPreEvent<'_>) -> Flow {
        let mut me = self.inner.lock().unwrap();
        if !me.open {
            return Flow::Continue;
        }
        me.panel.mouse_dragged(event.screen.mouse, event.button);
        Flow::Cancel
    }

    fn screen_mouse_scrolled_pre(&self, _: &mut dyn ClientHost, _: &mut ScreenMouseScrolledPreEvent<'_>) -> Flow {
        if self.inner.lock().unwrap().open { Flow::Cancel } else { Flow::Continue }
    }
}
