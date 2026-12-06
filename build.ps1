# Builds EnderLink for Horizon:
#   out\enderlink.hmod              the native mod (Rust source; the Horizon launcher compiles it on the player's PC)
#   out\enderlink-horizon-setup.exe the installer: the EOS bridge, the EOS SDK DLL, the EOS credentials and the .hmod
#                                   embedded; it installs them and has the launcher build the mod
# Requirements: VS 2022 Build Tools (x64 C++), Rust (cargo), the EOS C SDK and eos.local.properties (docs/DEVELOPMENT.md).
# -Install: also install the bridge into %LOCALAPPDATA%\enderlink\horizon\<version> (for testing without setup.exe).
param(
    [string]$EosSdk = '',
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
$v3 = [regex]::Match((Get-Content -Raw "$root\mod\horizon-mod.toml"), '(?m)^version = "([^"]+)"').Groups[1].Value
$v4 = [regex]::Match((Get-Content -Raw "$root\setup\Cargo.toml"), '(?m)^version = "([^"]+)"').Groups[1].Value
if ($v1 -ne $v2 -or $v1 -ne $v3 -or $v1 -ne $v4) { throw "versions differ: version.h $v1, lib.rs $v2, horizon-mod.toml $v3, setup $v4" }
Write-Host "EnderLink for Horizon $v1 (EOS SDK: $EosSdk)"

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

# ---------- the mod package: `cargo horizon-mod build` packs the manifest, Cargo.toml, src/ and uses.json (what the
# mod uses of the game's mod API, scanned against the pinned SDK's surface.json). The launcher needs uses.json to
# build the mod on Horizon versions other than the pinned one; without it the mod works on that one version only.
# The pinned SDK must be in mod\.horizon\sdk (docs/DEVELOPMENT.md).
$sdkStamp = Join-Path $root 'mod\.horizon\sdk\build'
$pin = [regex]::Match((Get-Content -Raw "$root\mod\horizon-mod.toml"), '(?m)^horizon = "([0-9a-f]+)"').Groups[1].Value
if (-not (Test-Path $sdkStamp) -or (Get-Content -Raw $sdkStamp).Trim() -ne $pin) {
    throw "mod\.horizon\sdk is not the pinned SDK $pin (docs/DEVELOPMENT.md: Horizon SDK)"
}
if (-not (Get-Command cargo-horizon-mod -ErrorAction SilentlyContinue)) {
    throw 'cargo-horizon-mod missing: build it from the Horizon source (docs/DEVELOPMENT.md: Horizon SDK)'
}
$packed = Join-Path $root 'mod\target\horizon-mod\enderlink.hmod'
if (Test-Path $packed) { Remove-Item $packed }
Push-Location "$root\mod"
try { $note = cargo horizon-mod build 2>&1 | Out-String } finally { Pop-Location }
if ($LASTEXITCODE -ne 0 -or -not (Test-Path $packed)) { throw "cargo horizon-mod build failed:`n$note" }
if ($note -match 'no uses table') { throw "the package has no uses.json:`n$note" }
$hmod = Join-Path $outDir 'enderlink.hmod'
Copy-Item $packed $hmod -Force
Copy-Item $hmod "$tmp\payload\enderlink.hmod"

# ---------- setup.exe (embeds out\tmp\payload)
$env:ENDERLINK_PAYLOAD = "$tmp\payload"
cargo build --release --manifest-path "$root\setup\Cargo.toml" --target-dir "$tmp\setup-target"
if ($LASTEXITCODE -ne 0) { throw 'setup build failed' }
Copy-Item "$tmp\setup-target\release\enderlink-horizon-setup.exe" "$outDir\enderlink-horizon-setup.exe" -Force
Write-Host "built $outDir\enderlink-horizon-setup.exe and $hmod"

if ($Install) {
    $dir = Join-Path $env:LOCALAPPDATA "enderlink\horizon\$v1"
    New-Item -ItemType Directory -Force $dir | Out-Null
    Copy-Item "$tmp\payload\enderlink-bridge.exe", "$tmp\payload\EOSSDK-Win64-Shipping.dll", "$tmp\payload\eos.properties" $dir -Force
    Write-Host "installed the bridge into $dir"
}
