//! The panel's buttons and edit boxes, drawn and driven by the mod itself with vanilla's sprites and the SDK's
//! `EditBox` editing core (`TextEdit`). Sunrise's widgets are mounted into a screen and dispatched by the engine,
//! but the panel is an overlay over any screen (title, pause, the mod's own) that takes every input while it is
//! open, so it keeps its own: the engine never sees these.

use mod_api::client::widgets::{EditKey, TextEdit, char_len, is_allowed_chat_character};
use mod_api::{ClientHost, DrawContext};

/// GLFW modifier bits, as the input hooks give them.
pub const SHIFT: u32 = 1;
pub const CTRL: u32 = 2;

const TEXT: u32 = 0xFFE0_E0E0;
const HINT: u32 = 0xFF80_8080;
const LABEL: u32 = 0xFFFF_FFFF;
const LABEL_OFF: u32 = 0xFFA0_A0A0;
const SELECTION: u32 = 0xA030_60C0;
const CARET: u32 = 0xFFD0_D0D0;

pub fn over(r: [f32; 4], m: [f32; 2]) -> bool {
    m[0] >= r[0] && m[0] < r[0] + r[2] && m[1] >= r[1] && m[1] < r[1] + r[3]
}

fn millis() -> u128 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_millis()).unwrap_or(0)
}

/// A vanilla button: `widget/button`, highlighted while hovered, its label centred.
pub fn draw_button(draw: &mut dyn DrawContext, rect: [f32; 4], label: &str, mouse: [f32; 2], active: bool) {
    let sprite = match (active, over(rect, mouse)) {
        (false, _) => "widget/button_disabled",
        (true, true) => "widget/button_highlighted",
        (true, false) => "widget/button",
    };
    draw.gui_nine_slice(sprite, rect, 0xFFFF_FFFF);
    let tw = draw.text_width(label);
    let x = (rect[0] + (rect[2] - tw) / 2.0).floor().max(rect[0] + 2.0);
    let y = (rect[1] + (rect[3] - 8.0) / 2.0).floor();
    draw.text(label, [x, y], if active { LABEL } else { LABEL_OFF }, true);
}

/// One edit box: its text, cursor and selection, and where its characters were drawn last frame (for clicks).
pub struct Field {
    pub edit: TextEdit,
    /// x of each character boundary, in GUI pixels, from the last frame (`edges[i]` is before character `i`).
    edges: Vec<f32>,
    blink: u128,
}

impl Field {
    pub fn new(max: usize) -> Self {
        Field { edit: TextEdit::new(max), edges: Vec::new(), blink: millis() }
    }

    pub fn value(&self) -> &str {
        &self.edit.value
    }

    pub fn set_value(&mut self, v: &str) {
        self.edit.set_value(v);
    }

    fn touched(&mut self) {
        self.blink = millis();
    }

    /// `EditBox.renderWidget`: the sprite, the text (or the grey hint while empty), the selection and the caret.
    pub fn draw(&mut self, draw: &mut dyn DrawContext, rect: [f32; 4], hint: &str, focused: bool) {
        let sprite = if focused { "widget/text_field_highlighted" } else { "widget/text_field" };
        draw.gui_nine_slice(sprite, rect, 0xFFFF_FFFF);
        let x = rect[0] + 4.0;
        let y = (rect[1] + (rect[3] - 8.0) / 2.0).floor();
        let value = self.edit.value.clone();
        self.edges.clear();
        let mut prefix = String::new();
        self.edges.push(x);
        for c in value.chars() {
            prefix.push(c);
            self.edges.push(x + draw.text_width(&prefix));
        }
        if value.is_empty() && !focused {
            draw.text(hint, [x, y], HINT, true);
        }
        let (a, b) = self.edit.selected();
        if focused && a != b {
            let (xa, xb) = (self.edges[a.min(self.edges.len() - 1)], self.edges[b.min(self.edges.len() - 1)]);
            draw.fill([xa, y - 1.0, xb - xa, 10.0], SELECTION);
        }
        draw.text(&value, [x, y], TEXT, true);
        if focused && (millis() - self.blink) / 300 % 2 == 0 {
            let at = self.edges[self.edit.cursor.min(self.edges.len() - 1)];
            if self.edit.cursor >= char_len(&value) {
                draw.text("_", [at, y], TEXT, true);
            } else {
                draw.fill([at, y - 1.0, 1.0, 10.0], CARET);
            }
        }
    }

    /// The character boundary nearest to `x`.
    fn index_at(&self, x: f32) -> usize {
        if self.edges.is_empty() {
            return char_len(&self.edit.value);
        }
        let mut best = 0;
        for (i, e) in self.edges.iter().enumerate() {
            if (e - x).abs() < (self.edges[best] - x).abs() {
                best = i;
            }
        }
        best
    }

    pub fn click(&mut self, x: f32, shift: bool) {
        let i = self.index_at(x);
        self.edit.set_cursor(i, shift);
        self.touched();
    }

    pub fn drag(&mut self, x: f32) {
        let i = self.index_at(x);
        self.edit.set_cursor(i, true);
        self.touched();
    }

    pub fn char_typed(&mut self, c: char) {
        if is_allowed_chat_character(c) {
            self.edit.insert_text(&c.to_string());
            self.touched();
        }
    }

    /// `EditBox.keyPressed`: editing keys and the clipboard. True when the key was the field's.
    pub fn key(&mut self, host: &mut dyn ClientHost, key: &str, mods: u32) -> bool {
        let (ctrl, shift) = (mods & CTRL != 0, mods & SHIFT != 0);
        let edit_key = match key {
            "key.keyboard.backspace" => Some(EditKey::Backspace),
            "key.keyboard.delete" => Some(EditKey::Delete),
            "key.keyboard.left" => Some(EditKey::Left),
            "key.keyboard.right" => Some(EditKey::Right),
            "key.keyboard.home" => Some(EditKey::Home),
            "key.keyboard.end" => Some(EditKey::End),
            "key.keyboard.a" if ctrl => Some(EditKey::SelectAll),
            _ => None,
        };
        if let Some(k) = edit_key {
            self.edit.key(k, ctrl, shift);
            self.touched();
            return true;
        }
        if !ctrl {
            return false;
        }
        match key {
            "key.keyboard.c" => {
                let s = self.edit.selected_text();
                if !s.is_empty() {
                    host.set_clipboard_text(&s);
                }
                true
            }
            "key.keyboard.x" => {
                let s = self.edit.selected_text();
                if !s.is_empty() && host.set_clipboard_text(&s) {
                    self.edit.insert_text("");
                    self.touched();
                }
                true
            }
            "key.keyboard.v" => {
                if let Some(s) = host.clipboard_text() {
                    self.edit.insert_text(&s);
                    self.touched();
                }
                true
            }
            _ => false,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn typing_and_clicking_edit_the_field() {
        let mut f = Field::new(9);
        for c in "K7Q2-9FMX!".chars() {
            f.char_typed(c);
        }
        assert_eq!(f.value(), "K7Q2-9FMX", "cut to the maximum length");
        // characters 6 GUI pixels wide from x = 10, as the last frame drew them
        f.edges = (0..=9).map(|i| 10.0 + 6.0 * i as f32).collect();
        f.click(33.0, false); // nearest boundary: before character 4
        assert_eq!(f.edit.cursor, 4);
        f.drag(70.0);
        assert_eq!(f.edit.selected_text(), "-9FMX");
        f.char_typed('Z');
        assert_eq!(f.value(), "K7Q2Z");
    }
}
