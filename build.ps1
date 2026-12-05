# Builds EnderLink for Sunrise:
#   out\enderlink.smod              the native mod (Rust source; the Sunrise launcher compiles it on the player's PC)
#   out\enderlink-sunrise-setup.exe the installer: the EOS bridge, the EOS SDK DLL, the EOS credentials and the .smod
#                                   embedded; it installs them and has the launcher build the mod
# Requirements: VS 2022 Build Tools (x64 C++), Rust (cargo), the EOS C SDK, eos.local.properties and Sunrise's mod tool
# cargo-sunrise-mod of the pinned build (docs/DEVELOPMENT.md).
# -ModTool: the path of cargo-sunrise-mod.exe when it is not on PATH.
# -Install: also install the bridge into %LOCALAPPDATA%\enderlink\sunrise\<version> (for testing without setup.exe).
param(
    [string]$EosSdk = '',
    [string]$ModTool = '',
    [switch]$Install
)
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$outDir = Join-Path $root 'out'
$tmp = Join-Path $outDir 'tmp'
$creds = Join-Path $root 'eos.local.properties'

# ---------- inputs
if (-not $EosSdk) {
    $EosSdk = @($env:EOS_SDK, (Join-Path $root 'third_party\eos\SDK'), (Join-Path $root '..\Minecraft\third_party\eos\SDK')) |
        Where-Object { $_ -and (Test-Path (Join-Path $_ 'Include\eos_sdk.h')) } | Select-Object -First 1
}
if (-not $EosSdk) {
    throw 'EOS SDK missing: download the C SDK from https://dev.epicgames.com/portal and unzip it to third_party\eos\SDK (or pass -EosSdk)'
}
$EosSdk = (Resolve-Path $EosSdk).Path
if (-not (Test-Path $creds)) { throw "EOS credentials missing: create $creds (see eos.example.properties)" }
foreach ($k in 'product_id', 'sandbox_id', 'deployment_id', 'client_id', 'client_secret') {
    if (-not (Select-String -Path $creds -Pattern "^$k=\S+" -Quiet)) { throw "$creds has no $k" }
}

# ---------- versions must agree
$v1 = [regex]::Match((Get-Content -Raw "$root\native\src\version.h"), 'kVersion = "([^"]+)"').Groups[1].Value
$v2 = [regex]::Match((Get-Content -Raw "$root\mod\src\lib.rs"), 'pub const VERSION: &str = "([^"]+)"').Groups[1].Value
$v3 = [regex]::Match((Get-Content -Raw "$root\mod\sunrise-mod.toml"), '(?m)^version = "([^"]+)"').Groups[1].Value
$v4 = [regex]::Match((Get-Content -Raw "$root\setup\Cargo.toml"), '(?m)^version = "([^"]+)"').Groups[1].Value
if ($v1 -ne $v2 -or $v1 -ne $v3 -or $v1 -ne $v4) { throw "versions differ: version.h $v1, lib.rs $v2, sunrise-mod.toml $v3, setup $v4" }
Write-Host "EnderLink for Sunrise $v1 (EOS SDK: $EosSdk)"

if (Test-Path $tmp) { Remove-Item -Recurse -Force $tmp }
New-Item -ItemType Directory -Force $tmp, "$tmp\native", "$tmp\payload" | Out-Null

# ---------- native bridge
$vs = & "${env:ProgramFiles(x86)}\Microsoft Visual Studio\Installer\vswhere.exe" -latest -products * -property installationPath
$vcvars = Join-Path $vs 'VC\Auxiliary\Build\vcvars64.bat'
$cl = "cl /nologo /utf-8 /wd4819 /std:c++17 /O2 /MT /EHsc /W3 /D_CRT_SECURE_NO_WARNINGS " +
      "/I`"$EosSdk\Include`" `"$root\native\src\*.cpp`" /Fo`"$tmp\native\\`" /Fe`"$tmp\native\enderlink-bridge.exe`" " +
      "/link /LIBPATH:`"$EosSdk\Lib`""
cmd /c "call `"$vcvars`" >nul 2>nul && $cl"
if ($LASTEXITCODE -ne 0) { throw 'native build failed' }
Copy-Item "$tmp\native\enderlink-bridge.exe", "$EosSdk\Bin\EOSSDK-Win64-Shipping.dll" "$tmp\payload\"
# credentials ship with the bridge (game clients need them); out\ is git-ignored
Copy-Item $creds "$tmp\payload\eos.properties"

# ---------- the mod package: `cargo sunrise-mod build` compiles the mod against the pinned SDK (the check that it builds)
# and packs the manifest, Cargo.toml, Cargo.lock, src/ and uses.json, the list the launcher reads to rebuild the mod
# on later Sunrise builds it still fits
if (-not $ModTool) { $ModTool = (Get-Command cargo-sunrise-mod -ErrorAction SilentlyContinue).Source }
if (-not $ModTool) { throw 'cargo-sunrise-mod missing: install it (docs/DEVELOPMENT.md) or pass -ModTool' }
# the windows-gnu build calls MinGW's dlltool: use the WinLibs in the rustup toolchain when it is not on PATH
if (-not (Get-Command dlltool -ErrorAction SilentlyContinue)) {
    $mingw = Get-ChildItem "$env:USERPROFILE\.rustup\toolchains\*-x86_64-pc-windows-gnu\mingw64\bin\dlltool.exe" -ErrorAction SilentlyContinue |
        Select-Object -First 1
    if (-not $mingw) { throw 'dlltool missing: put WinLibs (MinGW-w64) in the gnu toolchain''s mingw64\ (docs/DEVELOPMENT.md)' }
    $env:PATH = "$($mingw.DirectoryName);$env:PATH"
}
Push-Location "$root\mod"
try {
    & $ModTool build
    if ($LASTEXITCODE -ne 0) { throw 'mod build failed (see the build log it names)' }
} finally { Pop-Location }
$smod = Join-Path $outDir 'enderlink.smod'
Copy-Item "$root\mod\target\sunrise-mod\enderlink.smod" $smod -Force
Copy-Item $smod "$tmp\payload\enderlink.smod"

# ---------- setup.exe (embeds out\tmp\payload)
$env:ENDERLINK_PAYLOAD = "$tmp\payload"
cargo build --release --manifest-path "$root\setup\Cargo.toml" --target-dir "$tmp\setup-target"
if ($LASTEXITCODE -ne 0) { throw 'setup build failed' }
Copy-Item "$tmp\setup-target\release\enderlink-sunrise-setup.exe" "$outDir\enderlink-sunrise-setup.exe" -Force
Write-Host "built $outDir\enderlink-sunrise-setup.exe and $smod"

if ($Install) {
    $dir = Join-Path $env:LOCALAPPDATA "enderlink\sunrise\$v1"
    New-Item -ItemType Directory -Force $dir | Out-Null
    Copy-Item "$tmp\payload\enderlink-bridge.exe", "$tmp\payload\EOSSDK-Win64-Shipping.dll", "$tmp\payload\eos.properties" $dir -Force
    Write-Host "installed the bridge into $dir"
}
