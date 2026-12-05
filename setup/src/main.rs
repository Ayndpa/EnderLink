//! enderlink-sunrise-setup: installs EnderLink for Sunrise.
//!
//! 1. The EOS bridge (`enderlink-bridge.exe`, the EOS SDK DLL, the EOS credentials) into
//!    `%LOCALAPPDATA%\enderlink\sunrise\<version>`: a `.smod` may not carry executables or DLLs.
//! 2. `enderlink.smod` (the native mod's Rust source) into the chosen instance's `sunrise-native-mods/`, turned on in
//!    `sunrise-mods.txt`.
//! 3. `sunrise-launcher native-build --instance <id> --trust-native-code`: the launcher compiles the mod with its own
//!    Rust against the instance's Sunrise build. After that, Play in the launcher starts Sunrise with EnderLink.
//!
//! The files come from `ENDERLINK_PAYLOAD` at build time (build.ps1).

use std::io::{BufRead, Write};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};

const VERSION: &str = env!("CARGO_PKG_VERSION");
const BRIDGE: &[u8] = include_bytes!(concat!(env!("ENDERLINK_PAYLOAD"), "/enderlink-bridge.exe"));
const EOS_DLL: &[u8] = include_bytes!(concat!(env!("ENDERLINK_PAYLOAD"), "/EOSSDK-Win64-Shipping.dll"));
const EOS_PROPS: &[u8] = include_bytes!(concat!(env!("ENDERLINK_PAYLOAD"), "/eos.properties"));
const SMOD: &[u8] = include_bytes!(concat!(env!("ENDERLINK_PAYLOAD"), "/enderlink.smod"));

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
    base.join("enderlink").join("sunrise").join(VERSION)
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
            ) + t!("\n    请先关掉 Sunrise 再运行安装程序。", "\n    Close Sunrise first, then run setup again.")));
        }
    }
    dir
}

/// The launcher: `--launcher PATH`, `SUNRISE_LAUNCHER`, the running one, the folder its setup registered, the usual
/// install folders, or asked for.
fn find_launcher() -> PathBuf {
    let args: Vec<String> = std::env::args().collect();
    if let Some(i) = args.iter().position(|a| a == "--launcher") {
        if let Some(p) = args.get(i + 1) {
            return PathBuf::from(p);
        }
    }
    if let Some(p) = std::env::var_os("SUNRISE_LAUNCHER") {
        return PathBuf::from(p);
    }
    let running = Command::new("powershell")
        .args(["-NoProfile", "-Command", "(Get-Process sunrise-launcher -ErrorAction SilentlyContinue | Select-Object -First 1).Path"])
        .stderr(Stdio::null())
        .output();
    if let Ok(out) = running {
        let p = String::from_utf8_lossy(&out.stdout).trim().to_string();
        if !p.is_empty() && Path::new(&p).is_file() {
            return PathBuf::from(p);
        }
    }
    // sunrise-launcher-setup.exe records its folder (default %LOCALAPPDATA%\Programs\Sunrise Launcher) here
    let mut candidates = Vec::new();
    if let Some(dir) = registered_launcher_dir() {
        candidates.push(dir.join("sunrise-launcher.exe"));
    }
    for var in ["LOCALAPPDATA", "ProgramFiles", "ProgramFiles(x86)"] {
        if let Some(base) = std::env::var_os(var) {
            let base = PathBuf::from(base);
            candidates.push(base.join("Programs").join("Sunrise Launcher").join("sunrise-launcher.exe"));
            candidates.push(base.join("Sunrise Launcher").join("sunrise-launcher.exe"));
            candidates.push(base.join("sunrise-launcher").join("sunrise-launcher.exe"));
        }
    }
    if let Some(p) = candidates.into_iter().find(|p| p.is_file()) {
        return p;
    }
    loop {
        println!(
            "{}",
            t!(
                "没找到 Sunrise 启动器。请先打开 Sunrise 启动器再运行本程序，\n或者把 sunrise-launcher.exe 拖进这个窗口后按回车：",
                "Couldn't find the Sunrise launcher. Open it and run setup again,\nor drag sunrise-launcher.exe into this window and press Enter:"
            )
        );
        let p = PathBuf::from(read_line());
        if p.is_file() {
            return p;
        }
    }
}

/// `InstallDir` under `HKCU\Software\Sunrise\Launcher`, written by the launcher's own setup.
fn registered_launcher_dir() -> Option<PathBuf> {
    let out = Command::new("reg")
        .args(["query", r"HKCU\Software\Sunrise\Launcher", "/v", "InstallDir"])
        .stderr(Stdio::null())
        .output()
        .ok()?;
    let text = String::from_utf8_lossy(&out.stdout).to_string();
    let line = text.lines().find(|l| l.trim_start().starts_with("InstallDir"))?;
    let value = line.split("REG_SZ").nth(1)?.trim();
    (!value.is_empty()).then(|| PathBuf::from(value))
}

struct Instance {
    name: String,
    id: String,
    dir: PathBuf,
    selected: bool,
}

/// The launcher's instances (`instance list --json`: an array of objects with `id`, `name`, `home`, `selected`...).
fn instances(launcher: &Path) -> Vec<Instance> {
    let out = Command::new(launcher).args(["instance", "list", "--json"]).output();
    let Ok(out) = out else { return Vec::new() };
    parse_instances(&out.stdout)
}

fn parse_instances(json: &[u8]) -> Vec<Instance> {
    let Ok(serde_json::Value::Array(all)) = serde_json::from_slice(json) else { return Vec::new() };
    all.iter()
        .filter_map(|o| {
            let s = |k: &str| o.get(k).and_then(|v| v.as_str()).map(String::from);
            Some(Instance {
                id: s("id")?,
                name: s("name")?,
                dir: PathBuf::from(s("home")?),
                selected: o.get("selected").and_then(|v| v.as_bool()).unwrap_or(false),
            })
        })
        .collect()
}

fn choose(list: &[Instance]) -> &Instance {
    if list.len() == 1 {
        return &list[0];
    }
    println!("{}", t!("要把 EnderLink 装进哪个 Sunrise 实例？", "Install EnderLink into which Sunrise instance?"));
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
    // native mods (Rust source) go in sunrise-native-mods/; sunrise-mods.txt turns them on
    let mods = inst.dir.join("sunrise-native-mods");
    if let Err(e) = std::fs::create_dir_all(&mods).and_then(|_| std::fs::write(mods.join("enderlink.smod"), SMOD)) {
        fail(&format!("{}: {e}", mods.display()));
    }
    let list = inst.dir.join("sunrise-mods.txt");
    let text = std::fs::read_to_string(&list).unwrap_or_default();
    let mut lines: Vec<String> = text.lines().filter(|l| !l.starts_with("mod.enderlink:")).map(String::from).collect();
    lines.push("mod.enderlink:true".into());
    if let Err(e) = std::fs::write(&list, lines.join("\n") + "\n") {
        fail(&format!("{}: {e}", list.display()));
    }
}

fn main() {
    unsafe { ZH = detect_lang() };
    println!("EnderLink for Sunrise {VERSION}");
    println!("{}\n", t!("和朋友用房间号联机玩 Sunrise（Minecraft 26.3 的 Rust 重写版）", "Play Sunrise (Minecraft 26.3 in Rust) with friends by room code"));

    let bridge = install_bridge();
    println!("[1/3] {} {}", t!("联机组件已安装到", "Network helper installed in"), bridge.display());

    let launcher = find_launcher();
    let list = instances(&launcher);
    if list.is_empty() {
        fail(t!(
            "启动器里没有 Sunrise 实例。请先在启动器里装好 Sunrise 并点一次“开始游戏”。",
            "The launcher has no Sunrise instance. Install Sunrise and press Play once first."
        ));
    }
    let inst = choose(&list);
    install_mod(inst);
    println!("[2/3] {} {}", t!("模组已放进实例", "Mod added to instance"), inst.name);

    println!(
        "\n{}",
        t!(
            "最后一步：Sunrise 启动器会在你的电脑上编译 EnderLink 模组（原生模组，第一次要下载约几百 MB 的编译工具）。\n原生模组不在沙盒里运行，和你自己运行的程序权限相同；EnderLink 的源代码就在 enderlink.smod 里，可以自行查看。\n请先关闭 Sunrise 游戏，然后按回车继续（关掉窗口则取消）：",
            "Last step: the Sunrise launcher compiles the EnderLink mod on this PC (a native mod; the first time it downloads a few hundred MB of build tools).\nNative mods are not sandboxed: they run with your rights. EnderLink's source is inside enderlink.smod.\nClose the game, then press Enter to continue (close this window to cancel):"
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
                    "完成！在启动器里选中这个实例，点“开始游戏”。进游戏后按 F9 打开联机面板。",
                    "Done! Pick this instance in the launcher and press Play. In game, F9 opens the panel."
                )
            );
            pause_and_exit(0);
        }
        _ => fail(t!(
            "启动器编译模组失败。上面有错误信息；也可以在启动器的“模组”页点“构建日志”查看。\n    如果提示“尚未安装任何版本”：先在启动器里选中这个实例、点一次“开始游戏”，再运行本程序。",
            "The launcher couldn't build the mod. See the messages above, or the build log on the launcher's Mods page.\n    If it says no version is installed: pick this instance in the launcher, press Play once, then run setup again."
        )),
    }
}

#[cfg(test)]
mod tests {
    /// The shape of `sunrise-launcher instance list --json` (src/cli/instance.rs in sunrise-launcher): keys sorted,
    /// `icon` an object or null.
    #[test]
    fn reads_the_launchers_instance_list() {
        let json = br#"[
          {"group":null,"home":"C:\\Users\\a\\AppData\\Roaming\\Sunrise","icon":null,"id":"default","kind":"default",
           "last_played_ms":null,"name":"Sunrise","played_secs":0,"selected":false,"version":null,"version_label":null},
          {"group":"Mods","home":"D:\\inst\\pack","icon":{"texture":"grass_block"},"id":"pack-1","kind":"own",
           "last_played_ms":1,"name":"Modded","played_secs":5,"selected":true,"version":"v1","version_label":"Nightly 11-19"}
        ]"#;
        let list = super::parse_instances(json);
        assert_eq!(list.len(), 2);
        assert_eq!((list[1].id.as_str(), list[1].name.as_str(), list[1].selected), ("pack-1", "Modded", true));
        assert_eq!(list[1].dir, std::path::PathBuf::from(r"D:\inst\pack"));
        assert!(!list[0].selected);
    }
}
