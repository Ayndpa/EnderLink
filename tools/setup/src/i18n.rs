//! UI text. One `Strings` table per language; the compiler checks every table has every entry.
//!
//! Adding a language: add a variant to `Lang` (and to `Lang::ALL`), write a `const XX: Strings`, and map it in
//! `Lang::strings` / `Lang::from_code`. `{0}`, `{1}` in a template are arguments (see `fill`).

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Lang {
    En,
    ZhCn,
}

impl Lang {
    /// In the order shown in the language switch.
    pub const ALL: [Lang; 2] = [Lang::ZhCn, Lang::En];

    pub fn strings(self) -> &'static Strings {
        match self {
            Lang::En => &EN,
            Lang::ZhCn => &ZH_CN,
        }
    }

    /// From a locale code like "zh-Hans-CN", "zh_CN.UTF-8", "en-US"; None if there is no table for it.
    pub fn from_code(code: &str) -> Option<Lang> {
        let c = code.trim().to_ascii_lowercase().replace('-', "_");
        let base = c.split(['_', '.']).next().unwrap_or("");
        match base {
            "zh" => Some(Lang::ZhCn),
            "en" => Some(Lang::En),
            _ => None,
        }
    }

    /// ENDERLINK_LANG, else the system UI language, else English.
    pub fn detect() -> Lang {
        std::env::var("ENDERLINK_LANG")
            .ok()
            .and_then(|v| Lang::from_code(&v))
            .or_else(|| system_locale().and_then(|v| Lang::from_code(&v)))
            .unwrap_or(Lang::En)
    }
}

#[cfg(windows)]
fn system_locale() -> Option<String> {
    #[link(name = "kernel32")]
    unsafe extern "system" {
        fn GetUserDefaultUILanguage() -> u16;
        fn LCIDToLocaleName(locale: u32, name: *mut u16, cch: i32, flags: u32) -> i32;
    }
    let mut buf = [0u16; 85];
    // SAFETY: plain Win32 calls; the buffer length is passed along.
    let n = unsafe { LCIDToLocaleName(GetUserDefaultUILanguage() as u32, buf.as_mut_ptr(), buf.len() as i32, 0) };
    (n > 1).then(|| String::from_utf16_lossy(&buf[..n as usize - 1]))
}

#[cfg(target_os = "macos")]
fn system_locale() -> Option<String> {
    // GUI apps get no LANG; ask the user defaults ("(\n    \"zh-Hans-CN\",\n ...)")
    let out = std::process::Command::new("defaults").args(["read", "-g", "AppleLanguages"]).output().ok()?;
    let s = String::from_utf8_lossy(&out.stdout);
    let first = s.split('"').nth(1)?;
    Some(first.to_owned())
}

#[cfg(not(any(windows, target_os = "macos")))]
fn system_locale() -> Option<String> {
    ["LC_ALL", "LC_MESSAGES", "LANG"].iter().find_map(|k| std::env::var(k).ok().filter(|v| !v.is_empty()))
}

/// Replaces {0}, {1}, ... with args.
pub fn fill(template: &str, args: &[&str]) -> String {
    let mut s = template.to_owned();
    for (i, a) in args.iter().enumerate() {
        s = s.replace(&format!("{{{i}}}"), a);
    }
    s
}

pub struct Strings {
    /// Shown in the language switch, in its own language.
    pub name: &'static str,
    pub title: &'static str,
    pub subtitle: &'static str,
    pub err_open: &'static str,
    pub err_not_jar: &'static str,
    pub err_not_enderlink: &'static str,
    pub err_mkdir: &'static str,
    pub err_copy: &'static str,
    pub err_in_use: &'static str,
    pub err_replace: &'static str,
    pub done: &'static str,
    pub copied_to: &'static str,
    pub paste_here: &'static str,
    pub copy: &'static str,
    pub copied: &'static str,
    pub where_title: &'static str,
    /// (launcher, where its JVM arguments are)
    pub launchers: [(&'static str, &'static str); 4],
    pub then_start: &'static str,
    pub update_hint: &'static str,
    pub other_jar: &'static str,
    pub drop_to_update: &'static str,
    pub drop_release: &'static str,
    pub drop_here: &'static str,
    pub drop_hint: &'static str,
}

pub const ZH_CN: Strings = Strings {
    name: "中文",
    title: "EnderLink 安装助手",
    subtitle: "帮你生成启动器里要填的 Java 参数。",
    err_open: "打不开这个文件：{0}",
    err_not_jar: "这不是一个 jar 文件。",
    err_not_enderlink: "这个 jar 不是 EnderLink。请拖入从 Releases 下载的 enderlink.jar。",
    err_mkdir: "无法创建文件夹 {0}：{1}",
    err_copy: "复制失败：{0}",
    err_in_use: "旧的 jar 正在被游戏使用。请先关闭 Minecraft，再拖一次。",
    err_replace: "替换旧文件失败：{0}",
    done: "安装完成",
    copied_to: "jar 已复制到：{0}",
    paste_here: "把下面这行填到启动器的「JVM 参数」里：",
    copy: "复制参数",
    copied: "已复制",
    where_title: "填在哪里",
    launchers: [
        ("Prism / MultiMC", "编辑实例 → 设置 → Java → JVM 参数"),
        ("HMCL", "游戏设置 → 高级设置 → Java 虚拟机参数"),
        ("PCL", "版本设置 → 设置 → 高级启动选项 → 游戏 Java 虚拟机参数"),
        ("官方启动器", "安装 → 编辑 → 更多选项 → JVM 参数（加在最前面，用空格隔开）"),
    ],
    then_start: "填好后启动游戏，按 F9（或 Shift+F3）打开联机面板。",
    update_hint: "以后更新：关掉游戏，把新的 jar 再拖进来就行，参数不用改。",
    other_jar: "换一个 jar",
    drop_to_update: "松开鼠标，更新到这个 jar",
    drop_release: "松开鼠标",
    drop_here: "把 enderlink.jar 拖到这里",
    drop_hint: "从 GitHub Releases 下载的那个 jar 文件",
};

pub const EN: Strings = Strings {
    name: "English",
    title: "EnderLink Setup",
    subtitle: "Makes the Java argument to paste into your launcher.",
    err_open: "Can't open this file: {0}",
    err_not_jar: "This isn't a jar file.",
    err_not_enderlink: "This jar isn't EnderLink. Drop in the enderlink.jar from Releases.",
    err_mkdir: "Can't create the folder {0}: {1}",
    err_copy: "Copy failed: {0}",
    err_in_use: "The old jar is in use by the game. Close Minecraft and drop it in again.",
    err_replace: "Couldn't replace the old file: {0}",
    done: "Installed",
    copied_to: "Jar copied to: {0}",
    paste_here: "Paste this line into your launcher's \"JVM arguments\":",
    copy: "Copy",
    copied: "Copied",
    where_title: "Where to put it",
    launchers: [
        ("Prism / MultiMC", "Edit Instance → Settings → Java → JVM arguments"),
        ("HMCL", "Game Settings → Advanced Settings → JVM Arguments"),
        ("PCL", "Version Settings → Settings → Advanced → JVM arguments"),
        ("Official Launcher", "Installations → Edit → More Options → JVM Arguments (at the start, separated by a space)"),
    ],
    then_start: "Then start the game and press F9 (or Shift+F3) for the multiplayer panel.",
    update_hint: "To update later: close the game and drop the new jar in here. The argument stays the same.",
    other_jar: "Use another jar",
    drop_to_update: "Release to update to this jar",
    drop_release: "Release",
    drop_here: "Drop enderlink.jar here",
    drop_hint: "The jar file downloaded from GitHub Releases",
};
