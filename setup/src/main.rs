//! enderlink-horizon-setup: installs EnderLink for Horizon.
//!
//! 1. The EOS bridge (`enderlink-bridge.exe`, the EOS SDK DLL, the EOS credentials) into
//!    `%LOCALAPPDATA%\enderlink\horizon\<version>`: a `.hmod` may not carry executables or DLLs.
//! 2. `enderlink.hmod` (the native mod's Rust source) into the chosen instance's `horizon-native-mods/`, turned on in
//!    `horizon-mods.txt`.
//! 3. `horizon-launcher native-build --instance <id> --trust-native-code`: the launcher compiles the mod with its own
//!    Rust against the instance's Horizon build. After that, Play in the launcher starts Horizon with EnderLink.
//!
//! The files come from `ENDERLINK_PAYLOAD` at build time (build.ps1).

use std::io::{BufRead, Write};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};

const VERSION: &str = env!("CARGO_PKG_VERSION");
const BRIDGE: &[u8] = include_bytes!(concat!(env!("ENDERLINK_PAYLOAD"), "/enderlink-bridge.exe"));
const EOS_DLL: &[u8] = include_bytes!(concat!(env!("ENDERLINK_PAYLOAD"), "/EOSSDK-Win64-Shipping.dll"));
const EOS_PROPS: &[u8] = include_bytes!(concat!(env!("ENDERLINK_PAYLOAD"), "/eos.properties"));
const HMOD: &[u8] = include_bytes!(concat!(env!("ENDERLINK_PAYLOAD"), "/enderlink.hmod"));

static mut ZH: bool = false;

fn zh() -> bool {
    unsafe { ZH }
}

/// Chinese or English text.
macro_rules! t {
    ($zh:expr, $en:expr) => {
        if zh() { $zh } else { $en }
    };
}

fn detect_lang() -> bool {
    if let Ok(l) = std::env::var("ENDERLINK_LANG") {
        return l.to_ascii_lowercase().starts_with("zh");
    }
    unsafe extern "system" {
        fn GetUserDefaultUILanguage() -> u16;
    }
    unsafe { GetUserDefaultUILanguage() & 0x3ff == 0x04 }
}

fn read_line() -> String {
    let mut s = String::new();
    let _ = std::io::stdin().lock().read_line(&mut s);
    s.trim().trim_matches('"').to_string()
}

fn pause_and_exit(code: i32) -> ! {
    print!("{}", t!("\n按回车键退出...", "\nPress Enter to exit..."));
    let _ = std::io::stdout().flush();
    read_line();
    std::process::exit(code)
}

fn fail(msg: &str) -> ! {
    println!("\n[!] {msg}");
    pause_and_exit(1)
}

fn bridge_dir() -> PathBuf {
    let base = std::env::var_os("LOCALAPPDATA").map(PathBuf::from).unwrap_or_else(std::env::temp_dir);
    base.join("enderlink").join("horizon").join(VERSION)
}

fn install_bridge() -> PathBuf {
    let dir = bridge_dir();
    if let Err(e) = std::fs::create_dir_all(&dir) {
        fail(&format!("{}: {e}", dir.display()));
    }
    for (name, bytes) in [("enderlink-bridge.exe", BRIDGE), ("EOSSDK-Win64-Shipping.dll", EOS_DLL), ("eos.properties", EOS_PROPS)] {
        let path = dir.join(name);
        if std::fs::read(&path).is_ok_and(|old| old == bytes) {
            continue;
        }
        if let Err(e) = std::fs::write(&path, bytes) {
            fail(&(format!(
                "{} {}: {e}",
                t!("写不进", "Couldn't write"),
                path.display()
            ) + t!("\n    请先关掉 Horizon 再运行安装程序。", "\n    Close Horizon first, then run setup again.")));
        }
    }
    dir
}

/// The launcher: `--launcher PATH`, `HORIZON_LAUNCHER`, the running one, the usual install folders, or asked for.
fn find_launcher() -> PathBuf {
    let args: Vec<String> = std::env::args().collect();
    if let Some(i) = args.iter().position(|a| a == "--launcher") {
        if let Some(p) = args.get(i + 1) {
            return PathBuf::from(p);
        }
    }
    if let Some(p) = std::env::var_os("HORIZON_LAUNCHER") {
        return PathBuf::from(p);
    }
    let running = Command::new("powershell")
        .args(["-NoProfile", "-Command", "(Get-Process horizon-launcher -ErrorAction SilentlyContinue | Select-Object -First 1).Path"])
        .stderr(Stdio::null())
        .output();
    if let Ok(out) = running {
        let p = String::from_utf8_lossy(&out.stdout).trim().to_string();
        if !p.is_empty() && Path::new(&p).is_file() {
            return PathBuf::from(p);
        }
    }
    let mut candidates = Vec::new();
    for var in ["LOCALAPPDATA", "ProgramFiles", "ProgramFiles(x86)"] {
        if let Some(base) = std::env::var_os(var) {
            let base = PathBuf::from(base);
            candidates.push(base.join("Programs").join("Horizon Launcher").join("horizon-launcher.exe"));
            candidates.push(base.join("Horizon Launcher").join("horizon-launcher.exe"));
            candidates.push(base.join("horizon-launcher").join("horizon-launcher.exe"));
        }
    }
    if let Some(p) = candidates.into_iter().find(|p| p.is_file()) {
        return p;
    }
    loop {
        println!(
            "{}",
            t!(
                "没找到 Horizon 启动器。请先打开 Horizon 启动器再运行本程序，\n或者把 horizon-launcher.exe 拖进这个窗口后按回车：",
                "Couldn't find the Horizon launcher. Open it and run setup again,\nor drag horizon-launcher.exe into this window and press Enter:"
            )
        );
        let p = PathBuf::from(read_line());
        if p.is_file() {
            return p;
        }
    }
}

struct Instance {
    name: String,
    id: String,
    dir: PathBuf,
    selected: bool,
}

/// The string value of `"key": "..."` in one JSON object of `instance list --json` (flat objects, no nesting).
fn json_str(obj: &str, key: &str) -> Option<String> {
    let at = obj.find(&format!("\"{key}\""))? + key.len() + 2;
    let rest = obj[at..].trim_start().strip_prefix(':')?.trim_start().strip_prefix('"')?;
    let mut out = String::new();
    let mut it = rest.chars();
    while let Some(c) = it.next() {
        match c {
            '"' => return Some(out),
            '\\' => match it.next()? {
                'n' => out.push('\n'),
                't' => out.push('\t'),
                'u' => {
                    let hex: String = it.by_ref().take(4).collect();
                    out.push(char::from_u32(u32::from_str_radix(&hex, 16).ok()?).unwrap_or('?'));
                }
                o => out.push(o),
            },
            c => out.push(c),
        }
    }
    None
}

/// The launcher's instances (`instance list --json`), Horizon ones only.
fn instances(launcher: &Path) -> Vec<Instance> {
    let out = Command::new(launcher).args(["instance", "list", "--json"]).output();
    let Ok(out) = out else { return Vec::new() };
    let text = String::from_utf8_lossy(&out.stdout).to_string();
    let mut list = Vec::new();
    for obj in text.split('{').skip(1) {
        let obj = obj.split('}').next().unwrap_or("");
        let (Some(id), Some(name), Some(home)) = (json_str(obj, "id"), json_str(obj, "name"), json_str(obj, "home")) else {
            continue;
        };
        if json_str(obj, "kind").as_deref() == Some("java") || json_str(obj, "java").is_some() {
            continue; // a Minecraft: Java Edition instance
        }
        let selected = obj.contains("\"selected\": true") || obj.contains("\"selected\":true");
        list.push(Instance { name, id, dir: PathBuf::from(home), selected });
    }
    list
}

fn choose(list: &[Instance]) -> &Instance {
    if list.len() == 1 {
        return &list[0];
    }
    println!("{}", t!("要把 EnderLink 装进哪个 Horizon 实例？", "Install EnderLink into which Horizon instance?"));
    for (i, inst) in list.iter().enumerate() {
        println!("  {}. {}{}", i + 1, inst.name, if inst.selected { t!("（当前选中）", " (selected)") } else { "" });
    }
    let default = list.iter().position(|i| i.selected).unwrap_or(0);
    loop {
        print!("{} [{}]: ", t!("输入序号，直接回车选默认", "Number, or Enter for the default"), default + 1);
        let _ = std::io::stdout().flush();
        let s = read_line();
        if s.is_empty() {
            return &list[default];
        }
        if let Ok(n) = s.parse::<usize>() {
            if (1..=list.len()).contains(&n) {
                return &list[n - 1];
            }
        }
    }
}

fn install_mod(inst: &Instance) {
    // native mods (Rust source) go in horizon-native-mods/; horizon-mods.txt turns them on
    let mods = inst.dir.join("horizon-native-mods");
    if let Err(e) = std::fs::create_dir_all(&mods).and_then(|_| std::fs::write(mods.join("enderlink.hmod"), HMOD)) {
        fail(&format!("{}: {e}", mods.display()));
    }
    let list = inst.dir.join("horizon-mods.txt");
    let text = std::fs::read_to_string(&list).unwrap_or_default();
    let mut lines: Vec<String> = text.lines().filter(|l| !l.starts_with("mod.enderlink:")).map(String::from).collect();
    lines.push("mod.enderlink:true".into());
    if let Err(e) = std::fs::write(&list, lines.join("\n") + "\n") {
        fail(&format!("{}: {e}", list.display()));
    }
}

fn main() {
    unsafe { ZH = detect_lang() };
    println!("EnderLink for Horizon {VERSION}");
    println!("{}\n", t!("和朋友用房间号联机玩 Horizon（Minecraft 26.3 的 Rust 重写版）", "Play Horizon (Minecraft 26.3 in Rust) with friends by room code"));

    let bridge = install_bridge();
    println!("[1/3] {} {}", t!("联机组件已安装到", "Network helper installed in"), bridge.display());

    let launcher = find_launcher();
    let list = instances(&launcher);
    if list.is_empty() {
        fail(t!(
            "启动器里没有 Horizon 实例。请先在启动器里装好 Horizon 并点一次“开始游戏”。",
            "The launcher has no Horizon instance. Install Horizon and press Play once first."
        ));
    }
    let inst = choose(&list);
    install_mod(inst);
    println!("[2/3] {} {}", t!("模组已放进实例", "Mod added to instance"), inst.name);

    println!(
        "\n{}",
        t!(
            "最后一步：Horizon 启动器会在你的电脑上编译 EnderLink 模组（原生模组，第一次要下载约几百 MB 的编译工具）。\n原生模组不在沙盒里运行，和你自己运行的程序权限相同；EnderLink 的源代码就在 enderlink.hmod 里，可以自行查看。\n请先关闭 Horizon 游戏，然后按回车继续（关掉窗口则取消）：",
            "Last step: the Horizon launcher compiles the EnderLink mod on this PC (a native mod; the first time it downloads a few hundred MB of build tools).\nNative mods are not sandboxed: they run with your rights. EnderLink's source is inside enderlink.hmod.\nClose the game, then press Enter to continue (close this window to cancel):"
        )
    );
    read_line();
    let status = Command::new(&launcher)
        .args(["native-build", "--instance", &inst.id, "--trust-native-code"])
        .status();
    match status {
        Ok(s) if s.success() => {
            println!(
                "\n[3/3] {}",
                t!(
                    "完成！在启动器里选中这个实例，点“开始游戏”。进游戏后按 Shift+F3 打开联机面板。",
                    "Done! Pick this instance in the launcher and press Play. In game, Shift+F3 opens the panel."
                )
            );
            pause_and_exit(0);
        }
        _ => fail(t!(
            "启动器编译模组失败。上面有错误信息；也可以在启动器的“模组”页点“构建日志”查看。",
            "The launcher couldn't build the mod. See the messages above, or the build log on the launcher's Mods page."
        )),
    }
}
