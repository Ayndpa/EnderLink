//! Notifications in the top-right corner, as the Minecraft Java version draws them: vanilla's system toast (dark
//! blue, yellow title) for room events, and the advancement toast with the player's face for players joining and
//! leaving and rooms found. Drawn over everything, the title screen included; left of the panel while it is open.

use std::time::Instant;

use mod_api::{DrawContext, GuiDraw, Text};

use crate::heads::draw_head;
use crate::panel::{GRAY, RED, WHITE, YELLOW};

const LIFE_MS: u64 = 5000;
const SLIDE_MS: u64 = 250;
const MAX: usize = 3;
/// System toast title colour.
const TOAST_TITLE: u32 = 0xFFFF_FF00;

struct Toast {
    kind: String,
    who: String,
    /// `who`'s Minecraft UUID, may be empty
    uuid: String,
    title: String,
    body: String,
    born: Option<Instant>,
}

#[derive(Default)]
pub struct Toasts {
    list: Vec<Toast>,
}

fn ellipsize(draw: &dyn DrawContext, s: &str, w: f32) -> String {
    if draw.text_width(s) <= w {
        return s.to_string();
    }
    let mut out = String::new();
    for c in s.chars() {
        let next = format!("{out}{c}...");
        if draw.text_width(&next) > w {
            break;
        }
        out.push(c);
    }
    out + "..."
}

impl Toasts {
    /// `who` / `uuid`: the player a join / leave / found toast is about (its head is drawn); the UUID may be empty.
    pub fn push(&mut self, kind: &str, who: String, uuid: String, title: String, body: String) {
        if title.is_empty() && body.is_empty() {
            return;
        }
        self.list.push(Toast { kind: kind.to_string(), who, uuid, title, body, born: None });
        while self.list.len() > MAX {
            self.list.remove(0);
        }
    }

    /// `right`: the right edge to line them up against (the panel's left edge while it is open).
    pub fn draw(&mut self, draw: &mut dyn DrawContext, right: f32) {
        let now = Instant::now();
        let ms = |b: Instant| now.duration_since(b).as_millis() as u64;
        self.list.retain(|t| t.born.is_none_or(|b| ms(b) < LIFE_MS));
        let [sw, _] = draw.size();
        let mut y = 4.0;
        for t in &mut self.list {
            let age = ms(*t.born.get_or_insert(now));
            // slides in and out from the right, like vanilla's toasts
            let shown = if age < SLIDE_MS {
                age as f32 / SLIDE_MS as f32
            } else if age > LIFE_MS - SLIDE_MS {
                (LIFE_MS - age) as f32 / SLIDE_MS as f32
            } else {
                1.0
            };
            let person = matches!(t.kind.as_str(), "join" | "leave" | "found");
            let two = !t.body.is_empty();
            let text_x = if person { 30.0 } else { 18.0 };
            let widest = draw.text_width(&t.title).max(if two { draw.text_width(&t.body) } else { 0.0 });
            let w = (text_x + 6.0 + widest).ceil().clamp(160.0, (sw / 2.0).max(160.0));
            let h = if two { 32.0 } else { 26.0 };
            let x = (right - w + (1.0 - shown) * (w + 4.0)).floor();
            let sprite = if person { "gui/sprites/toast/advancement" } else { "gui/sprites/toast/system" };
            draw.gui_nine_slice(sprite, [x, y, w, h], 0xFFFF_FFFF);
            if person {
                draw_head(draw, &t.who, &t.uuid, [x + 8.0, y + ((h - 16.0) / 2.0).floor()], 16.0);
            }
            let title_color = match t.kind.as_str() {
                "error" => RED,
                "leave" => GRAY,
                _ if person => YELLOW,
                _ => TOAST_TITLE,
            };
            let room = w - text_x - 6.0;
            let title = ellipsize(draw, &t.title, room);
            let body = ellipsize(draw, &t.body, room);
            let _ = draw.gui_paint(&[
                GuiDraw::Text { text: Text::literal(title), x: (x + text_x) as i32, y: (y + if two { 7.0 } else { 9.0 }) as i32, color: title_color, shadow: false },
                GuiDraw::Text { text: Text::literal(body), x: (x + text_x) as i32, y: (y + 18.0) as i32, color: WHITE, shadow: false },
            ]);
            y += h + 2.0;
        }
    }
}
