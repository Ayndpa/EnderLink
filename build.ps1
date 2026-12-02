# Builds out\mcsteam-agent.jar (Java 8 agent + embedded EOS native bridge + EOS credentials).
# Requirements: JDK 9+ (for --release 8), VS 2022 Build Tools (x64), EOS C SDK in third_party\eos\SDK,
#               eos.local.properties (product/sandbox/deployment/client id + secret) in the repo root.
param([string]$OutJar = '')
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$out = Join-Path $root 'out'
$tmp = Join-Path $out 'tmp'
$sdk = Join-Path $root 'third_party\eos\SDK'
$creds = Join-Path $root 'eos.local.properties'
# ASM >= 9.9 is needed to read Minecraft 26.x classes (Java 25, class version 69)
$asmJar = Join-Path $env:APPDATA 'PrismLauncher\libraries\org\ow2\asm\asm\9.10.1\asm-9.10.1.jar'
if ($env:ASM_JAR) { $asmJar = $env:ASM_JAR }
# the overlay compiles against LWJGL 3 (at runtime it uses whatever LWJGL 3.x the game ships)
$lwjglDir = if ($env:LWJGL_DIR) { $env:LWJGL_DIR } else { Join-Path $env:APPDATA 'PrismLauncher\libraries\org\lwjgl' }
# (GLFW + OpenGL for Minecraft <= 1.21.x, SDL3 for 26.x; only APIs present in every LWJGL 3 release are used)
$lwjglCp = @('lwjgl:3.4.3', 'lwjgl-glfw:3.3.3', 'lwjgl-opengl:3.4.3', 'lwjgl-sdl:3.4.3') | ForEach-Object {
    $n, $v = $_ -split ':'; Join-Path $lwjglDir "$n\$v\$n-$v.jar" }

if (-not (Test-Path "$sdk\Include\eos_sdk.h")) {
    throw "EOS SDK missing: download the C SDK (EOS-SDK-*.zip) from https://dev.epicgames.com/portal and unzip it so that $sdk\Include exists"
}
if (-not (Test-Path $creds)) {
    throw "EOS credentials missing: create $creds (see eos.example.properties)"
}
foreach ($k in 'product_id', 'sandbox_id', 'deployment_id', 'client_id', 'client_secret') {
    if (-not (Select-String -Path $creds -Pattern "^$k=\S+" -Quiet)) { throw "$creds has no $k" }
}
if (-not (Test-Path $asmJar)) { throw "ASM jar not found at $asmJar (set ASM_JAR)" }
foreach ($j in $lwjglCp) { if (-not (Test-Path $j)) { throw "LWJGL jar not found: $j (set LWJGL_DIR)" } }
if (Test-Path $tmp) { Remove-Item -Recurse -Force $tmp }
New-Item -ItemType Directory -Force $tmp, "$tmp\hook", "$tmp\xform", "$tmp\overlay", "$tmp\agent", "$tmp\agent\payload", "$tmp\agent\natives", "$tmp\native" | Out-Null

$javac = (Get-Command javac).Source
$javaHome = Split-Path (Split-Path $javac)
$jar = Join-Path $javaHome 'bin\jar.exe'

# ---------- native ----------
$vcvars = & "${env:ProgramFiles(x86)}\Microsoft Visual Studio\Installer\vswhere.exe" -latest -products * -property installationPath
$vcvars = Join-Path $vcvars 'VC\Auxiliary\Build\vcvars64.bat'
$cl = "cl /nologo /utf-8 /wd4819 /std:c++17 /O2 /MT /EHsc /W3 /LD /D_CRT_SECURE_NO_WARNINGS " +
      "/I`"$sdk\Include`" /I`"$javaHome\include`" /I`"$javaHome\include\win32`" " +
      "`"$root\native\src\bridge_eos.cpp`" /Fo`"$tmp\native\bridge_eos.obj`" /Fe`"$tmp\native\mc_eos_bridge.dll`" " +
      "/link /LIBPATH:`"$sdk\Lib`""
cmd /c "call `"$vcvars`" >nul && $cl"
if ($LASTEXITCODE -ne 0) { throw 'native build failed' }

# ---------- java ----------
& $javac --release 8 -nowarn -d "$tmp\hook" (Get-ChildItem -Recurse "$root\java\hook" -Filter *.java).FullName
if ($LASTEXITCODE -ne 0) { throw 'hook build failed' }
& $javac --release 8 -nowarn -cp $asmJar -d "$tmp\xform" (Get-ChildItem -Recurse "$root\java\xform" -Filter *.java).FullName
if ($LASTEXITCODE -ne 0) { throw 'xform build failed' }
& $javac --release 8 -nowarn -encoding UTF-8 -cp ((@("$tmp\hook") + $lwjglCp) -join ';') -d "$tmp\overlay" (Get-ChildItem -Recurse "$root\java\overlay" -Filter *.java).FullName
if ($LASTEXITCODE -ne 0) { throw 'overlay build failed' }
& $javac --release 8 -nowarn -cp "$tmp\hook" -d "$tmp\agent" (Get-ChildItem -Recurse "$root\java\agent" -Filter *.java).FullName
if ($LASTEXITCODE -ne 0) { throw 'agent build failed' }

& $jar --create --file "$tmp\agent\payload\hook.jar" -C "$tmp\hook" .
& $jar --create --file "$tmp\agent\payload\xform.jar" -C "$tmp\xform" .
& $jar --create --file "$tmp\agent\payload\overlay.jar" -C "$tmp\overlay" .
Copy-Item $asmJar "$tmp\agent\payload\asm.jar"
# credentials ship inside the jar (game clients need them); the jar is in out\ which git ignores
Copy-Item $creds "$tmp\agent\eos.properties"
New-Item -ItemType Directory -Force "$tmp\agent\natives\windows-x64" | Out-Null
Copy-Item "$tmp\native\mc_eos_bridge.dll" "$tmp\agent\natives\windows-x64\"
Copy-Item "$sdk\Bin\EOSSDK-Win64-Shipping.dll" "$tmp\agent\natives\windows-x64\"
# macOS natives are built on a Mac (native/build-mac.sh) and dropped into out\mac
if (Test-Path "$out\mac\libmc_eos_bridge.dylib") {
    New-Item -ItemType Directory -Force "$tmp\agent\natives\macos" | Out-Null
    Copy-Item "$out\mac\libmc_eos_bridge.dylib", "$sdk\Bin\libEOSSDK-Mac-Shipping.dylib" "$tmp\agent\natives\macos\"
} else {
    Write-Warning 'out\mac\libmc_eos_bridge.dylib missing: jar will be Windows-only'
}

@"
Premain-Class: mcsteam.agent.Agent
Agent-Class: mcsteam.agent.Agent
Can-Retransform-Classes: false
"@ | Set-Content -Encoding ascii "$tmp\MANIFEST.MF"

$final = if ($OutJar) { $OutJar } else { Join-Path $out 'mcsteam-agent.jar' }
& $jar --create --file $final --manifest "$tmp\MANIFEST.MF" -C "$tmp\agent" .
if ($LASTEXITCODE -ne 0) { throw 'jar failed' }
Write-Host "built $final"
