// EnderLink setup helper (安装助手): drop enderlink.jar in, get the -javaagent argument for the launcher.
#![cfg_attr(windows, windows_subsystem = "windows")]

mod i18n;

use eframe::egui;
use i18n::{Lang, Strings, fill};
use std::path::{Path, PathBuf};
use std::sync::Arc;

const JAR_NAME: &str = "enderlink.jar";

fn main() -> eframe::Result {
    let lang = Lang::detect();
    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_title(lang.strings().title)
            .with_inner_size([560.0, 560.0])
            .with_min_inner_size([460.0, 480.0])
            .with_drag_and_drop(true),
        ..Default::default()
    };
    eframe::run_native(
        "enderlink-setup",
        options,
        Box::new(|cc| {
            install_cjk_font(&cc.egui_ctx);
            Ok(Box::new(App::new(lang)))
        }),
    )
}

// ------------------------------------------------------------------------------------------ fonts

/// egui's built-in fonts have no CJK glyphs: use the system's Chinese font as a fallback.
fn install_cjk_font(ctx: &egui::Context) {
    let candidates: &[&str] = if cfg!(windows) {
        &[r"C:\Windows\Fonts\msyh.ttc", r"C:\Windows\Fonts\msyh.ttf", r"C:\Windows\Fonts\simhei.ttf", r"C:\Windows\Fonts\simsun.ttc"]
    } else if cfg!(target_os = "macos") {
        &[
            "/System/Library/Fonts/Hiragino Sans GB.ttc",
            "/System/Library/Fonts/STHeiti Medium.ttc",
            "/System/Library/Fonts/PingFang.ttc",
            "/System/Library/Fonts/Supplemental/Songti.ttc",
            "/System/Library/Fonts/Supplemental/Arial Unicode.ttf",
        ]
    } else {
        &[
            "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc",
            "/usr/share/fonts/noto-cjk/NotoSansCJK-Regular.ttc",
            "/usr/share/fonts/wenquanyi/wqy-microhei/wqy-microhei.ttc",
        ]
    };
    let Some(bytes) = candidates.iter().find_map(|p| std::fs::read(p).ok()) else { return };
    let mut fonts = egui::FontDefinitions::default();
    fonts.font_data.insert("cjk".to_owned(), Arc::new(egui::FontData::from_owned(bytes)));
    for family in [egui::FontFamily::Proportional, egui::FontFamily::Monospace] {
        fonts.families.entry(family).or_default().push("cjk".to_owned());
    }
    ctx.set_fonts(fonts);
}

// ------------------------------------------------------------------------------------------ install

/// A fixed place with no spaces or non-ASCII characters, so the argument works in every launcher
/// and stays the same when the jar is updated.
fn install_dir() -> PathBuf {
    if cfg!(windows) {
        let public = std::env::var("PUBLIC").unwrap_or_else(|_| r"C:\Users\Public".to_owned());
        let p = PathBuf::from(public).join("enderlink");
        if safe_path(&p) { p } else { PathBuf::from(r"C:\enderlink") }
    } else if cfg!(target_os = "macos") {
        PathBuf::from("/Users/Shared/enderlink")
    } else {
        let home = std::env::var("HOME").unwrap_or_else(|_| "/tmp".to_owned());
        PathBuf::from(home).join(".local/share/enderlink")
    }
}

fn safe_path(p: &Path) -> bool {
    p.to_str().is_some_and(|s| s.is_ascii() && !s.contains(' '))
}

/// Why an install failed; turned into text when shown, so switching the language re-translates it.
enum Fail {
    Open(String),
    NotJar,
    NotEnderLink,
    Mkdir(PathBuf, String),
    Copy(String),
    InUse,
    Replace(String),
}

impl Fail {
    fn text(&self, t: &Strings) -> String {
        match self {
            Fail::Open(e) => fill(t.err_open, &[e]),
            Fail::NotJar => t.err_not_jar.to_owned(),
            Fail::NotEnderLink => t.err_not_enderlink.to_owned(),
            Fail::Mkdir(d, e) => fill(t.err_mkdir, &[&d.display().to_string(), e]),
            Fail::Copy(e) => fill(t.err_copy, &[e]),
            Fail::InUse => t.err_in_use.to_owned(),
            Fail::Replace(e) => fill(t.err_replace, &[e]),
        }
    }
}

/// Checks that the file really is the EnderLink agent (not some other jar).
fn check_jar(path: &Path) -> Result<(), Fail> {
    let file = std::fs::File::open(path).map_err(|e| Fail::Open(e.to_string()))?;
    let mut zip = zip::ZipArchive::new(file).map_err(|_| Fail::NotJar)?;
    if zip.by_name("enderlink/agent/Agent.class").is_err() {
        return Err(Fail::NotEnderLink);
    }
    Ok(())
}

fn install(src: &Path) -> Result<PathBuf, Fail> {
    check_jar(src)?;
    let dir = install_dir();
    std::fs::create_dir_all(&dir).map_err(|e| Fail::Mkdir(dir.clone(), e.to_string()))?;
    let dst = dir.join(JAR_NAME);
    let same = match (std::fs::canonicalize(src), std::fs::canonicalize(&dst)) {
        (Ok(a), Ok(b)) => a == b,
        _ => false,
    };
    if !same {
        // copy next to the target first, then swap, so a failed copy never leaves a broken jar behind
        let tmp = dir.join("enderlink.jar.new");
        std::fs::copy(src, &tmp).map_err(|e| Fail::Copy(e.to_string()))?;
        if let Err(e) = std::fs::rename(&tmp, &dst) {
            let _ = std::fs::remove_file(&tmp);
            // Windows: 5 = access denied, 32 = sharing violation (the running game holds the jar open)
            return Err(if cfg!(windows) && matches!(e.raw_os_error(), Some(5) | Some(32)) {
                Fail::InUse
            } else {
                Fail::Replace(e.to_string())
            });
        }
    }
    Ok(dst)
}

/// enderlink*.jar sitting next to this program (or next to the .app on macOS).
fn jar_next_to_me() -> Option<PathBuf> {
    let exe = std::env::current_exe().ok()?;
    let mut dirs = vec![exe.parent()?.to_path_buf()];
    if let Some(app) = exe.ancestors().find(|p| p.extension().is_some_and(|e| e == "app")) {
        dirs.push(app.parent()?.to_path_buf());
    }
    for d in dirs {
        let Ok(rd) = std::fs::read_dir(&d) else { continue };
        for e in rd.flatten() {
            let name = e.file_name().to_string_lossy().to_lowercase();
            if name.starts_with("enderlink") && name.ends_with(".jar") {
                return Some(e.path());
            }
        }
    }
    None
}

// ------------------------------------------------------------------------------------------ ui

enum State {
    Waiting,
    Done { jar: PathBuf, arg: String },
    Failed(Fail),
}

struct App {
    state: State,
    copied_at: Option<f64>,
    lang: Lang,
}

impl App {
    fn new(lang: Lang) -> Self {
        let state = match jar_next_to_me() {
            Some(j) => Self::result(install(&j)),
            None => State::Waiting,
        };
        App { state, copied_at: None, lang }
    }

    fn result(r: Result<PathBuf, Fail>) -> State {
        match r {
            Ok(jar) => State::Done { arg: format!("-javaagent:{}", jar.display()), jar },
            Err(e) => State::Failed(e),
        }
    }
}

const ACCENT: egui::Color32 = egui::Color32::from_rgb(92, 182, 72);

impl eframe::App for App {
    fn ui(&mut self, ui: &mut egui::Ui, _frame: &mut eframe::Frame) {
        let ctx = ui.ctx().clone();
        let (dropped, hovering) = ctx.input(|i| {
            (i.raw.dropped_files.iter().map(|f| f.path().to_path_buf()).collect::<Vec<_>>(), !i.raw.hovered_files.is_empty())
        });
        if let Some(p) = dropped.into_iter().find(|p| !p.as_os_str().is_empty()) {
            self.state = Self::result(install(&p));
            self.copied_at = None;
        }

        let frame = egui::Frame::central_panel(ui.style()).inner_margin(24.0);
        egui::CentralPanel::default().frame(frame).show(ui, |ui| {
            ui.spacing_mut().item_spacing.y = 10.0;
            ui.horizontal(|ui| {
                ui.label(egui::RichText::new(self.lang.strings().title).size(24.0).strong());
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    // language switch, right-aligned (laid out right to left, so iterate Lang::ALL backwards)
                    for l in Lang::ALL.iter().rev() {
                        if ui.selectable_label(self.lang == *l, l.strings().name).clicked() && self.lang != *l {
                            self.lang = *l;
                            ctx.send_viewport_cmd(egui::ViewportCommand::Title(l.strings().title.to_owned()));
                        }
                    }
                });
            });
            let t = self.lang.strings();
            ui.label(t.subtitle);
            ui.add_space(8.0);

            let mut reset = false;
            match &self.state {
                State::Waiting | State::Failed(_) => {
                    if let State::Failed(msg) = &self.state {
                        ui.colored_label(egui::Color32::from_rgb(235, 90, 80), msg.text(t));
                    }
                    drop_zone(ui, hovering, t);
                }
                State::Done { jar, arg } => {
                    ui.colored_label(ACCENT, egui::RichText::new(t.done).size(16.0).strong());
                    ui.label(fill(t.copied_to, &[&jar.display().to_string()]));
                    ui.add_space(6.0);
                    ui.label(egui::RichText::new(t.paste_here).strong());
                    egui::Frame::new()
                        .fill(ui.visuals().extreme_bg_color)
                        .stroke(ui.visuals().widgets.noninteractive.bg_stroke)
                        .corner_radius(6.0)
                        .inner_margin(10.0)
                        .show(ui, |ui| {
                            ui.add(egui::Label::new(egui::RichText::new(arg.as_str()).monospace().size(14.0).color(ui.visuals().strong_text_color())).wrap());
                        });
                    let now = ctx.input(|i| i.time);
                    let copied = self.copied_at.is_some_and(|t| now - t < 2.0);
                    let text = if copied { t.copied } else { t.copy };
                    let btn = egui::Button::new(egui::RichText::new(text).size(16.0).color(egui::Color32::WHITE))
                        .fill(ACCENT)
                        .min_size(egui::vec2(140.0, 34.0));
                    if ui.add(btn).clicked() {
                        ctx.copy_text(arg.clone());
                        self.copied_at = Some(now);
                    }
                    if copied {
                        ctx.request_repaint_after(std::time::Duration::from_millis(300));
                    }

                    ui.add_space(8.0);
                    ui.label(egui::RichText::new(t.where_title).strong());
                    egui::Grid::new("launchers").num_columns(2).spacing([16.0, 6.0]).striped(true).show(ui, |ui| {
                        for (name, place) in t.launchers {
                            ui.label(egui::RichText::new(name).strong());
                            ui.label(place);
                            ui.end_row();
                        }
                    });
                    ui.add_space(6.0);
                    ui.label(t.then_start);
                    ui.label(egui::RichText::new(t.update_hint).weak());
                    if ui.link(t.other_jar).clicked() {
                        reset = true;
                    }
                    if hovering {
                        ui.label(egui::RichText::new(t.drop_to_update).color(ACCENT));
                    }
                }
            }
            if reset {
                self.state = State::Waiting;
            }
        });
    }
}

fn drop_zone(ui: &mut egui::Ui, hovering: bool, t: &Strings) {
    let size = egui::vec2(ui.available_width(), 220.0);
    let (rect, _) = ui.allocate_exact_size(size, egui::Sense::hover());
    let painter = ui.painter();
    let (fill, stroke) = if hovering {
        (egui::Color32::from_rgba_unmultiplied(92, 182, 72, 40), ACCENT)
    } else {
        (ui.visuals().extreme_bg_color, ui.visuals().weak_text_color())
    };
    painter.rect_filled(rect, 10.0, fill);
    // dashed border
    let r = rect.shrink(1.0);
    let corners = [r.left_top(), r.right_top(), r.right_bottom(), r.left_bottom(), r.left_top()];
    for w in corners.windows(2) {
        painter.extend(egui::Shape::dashed_line(&[w[0], w[1]], egui::Stroke::new(2.0, stroke), 8.0, 6.0));
    }
    painter.text(
        rect.center() - egui::vec2(0.0, 18.0),
        egui::Align2::CENTER_CENTER,
        if hovering { t.drop_release } else { t.drop_here },
        egui::FontId::proportional(20.0),
        ui.visuals().strong_text_color(),
    );
    painter.text(
        rect.center() + egui::vec2(0.0, 18.0),
        egui::Align2::CENTER_CENTER,
        t.drop_hint,
        egui::FontId::proportional(14.0),
        ui.visuals().weak_text_color(),
    );
}
