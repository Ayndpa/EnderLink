<#
.SYNOPSIS
    带 EOS 联机桥（mcsteam，Epic Online Services 版）启动 Prism Launcher 里的 Minecraft 实例。

.DESCRIPTION
    1. 需要时先构建 out\mcsteam-agent.jar
    2. 确保实例的 JVM 参数里有 -javaagent（只在 Prism 关闭时修改 instance.cfg，否则会被 Prism 覆盖）
    3. 通过 Prism 启动实例

    进入游戏后：
      房主 —— 打开世界 → Esc → 对局域网开放，然后运行 .\start.ps1 -ShowCode 拿到 8 位房间码
      好友 —— 运行 .\start.ps1 -Join 房间码（游戏已开着也行）：世界出现在“多人游戏 → 局域网”里，
              不在世界里时会自动连上

.EXAMPLE
    .\start.ps1
.EXAMPLE
    .\start.ps1 -World "新的世界"
.EXAMPLE
    .\start.ps1 -Join K7Q2-9FMX
.EXAMPLE
    .\start.ps1 -Join K7Q2-9FMX -Password ABCD1234
.EXAMPLE
    .\start.ps1 -RoomPassword ABCD1234
.EXAMPLE
    .\start.ps1 -ShowCode
#>
param(
    # Prism 实例 ID（实例文件夹名）
    [string]$Instance = '1.21.10',
    # 启动后直接进入的单人世界（存档文件夹名）
    [string]$World,
    # 启动后直接连接的服务器 host:port
    [string]$Server,
    # 加入房间码（可多个，逗号分隔）。游戏已在运行时只发送加入请求，不再启动游戏
    [string]$Join,
    # 显示并复制自己当前的房间码，不启动游戏
    [switch]$ShowCode,
    # 加入时的房间密码（房主设了密码才需要）
    [string]$Password,
    # 固定自己的房间码（默认每次启动随机生成）
    [string]$RoomCode,
    # 自己开房时的房间密码（4-16 位字母或数字；也可以在游戏里 Shift+F3 设置）
    [string]$RoomPassword,
    # 收到加入请求时不自动连接，只把世界放进局域网列表
    [switch]$NoAutoJoin,
    # 启动前强制重新构建 agent
    [switch]$Build,
    # 只做检查和配置，不启动游戏
    [switch]$DryRun,
    [string]$PrismExe = "$env:LOCALAPPDATA\Programs\PrismLauncher\prismlauncher.exe",
    [string]$PrismData = "$env:APPDATA\PrismLauncher"
)

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$jar = Join-Path $root 'out\mcsteam-agent.jar'
$stateDir = Join-Path $env:LOCALAPPDATA 'mcsteam'   # room.txt / join.request, shared with the bridge

function Step($msg) { Write-Host "==> $msg" -ForegroundColor Cyan }

function Send-JoinRequest([string]$codes) {
    New-Item -ItemType Directory -Force $stateDir | Out-Null
    $list = @($codes -split '[,; ]+' | Where-Object { $_ })
    if ($Password) { $list = @($list | ForEach-Object { "$_ $Password" }) }  # one line per room: "CODE [PASSWORD]"
    [IO.File]::WriteAllText((Join-Path $stateDir 'join.request'), ($list -join "`n") + "`n")
}

# ---------------------------------------------------------------- 0. commands that need no launch
if ($ShowCode) {
    $room = Join-Path $stateDir 'room.txt'
    $info = if (Test-Path $room) { @(Get-Content -Encoding utf8 $room | Where-Object { $_ }) } else { @() }
    if ($info.Count -eq 0) {
        Write-Host '当前没有在开房：进入世界后 Esc → 对局域网开放，几秒后再运行一次。'
        return
    }
    Set-Clipboard -Value $info[0]
    Write-Host ("房间码：{0}（已复制到剪贴板）  世界：{1}" -f $info[0], ($info | Select-Object -Skip 1 -First 1)) -ForegroundColor Green
    return
}

$gameRunning = [bool](Get-CimInstance Win32_Process -Filter "Name='javaw.exe' OR Name='java.exe'" |
        Where-Object { $_.CommandLine -match 'mcsteam-agent' })
if ($Join -and $gameRunning -and -not $DryRun) {
    Send-JoinRequest $Join
    Write-Host "已发送加入请求：$Join。几秒内世界会出现在局域网列表；不在世界里时会自动连接。" -ForegroundColor Green
    return
}

# ---------------------------------------------------------------- 1. agent jar
if ($Build -or -not (Test-Path $jar)) {
    Step '构建 mcsteam-agent.jar'
    & (Join-Path $root 'build.ps1')
}
if (-not (Test-Path $jar)) { throw "找不到 $jar" }
$jarArg = '-javaagent:' + ((Resolve-Path $jar).Path -replace '\\', '/')
if ($jarArg -match '\s') { throw "agent 路径里不能有空格：$jarArg（把项目放到没有空格的目录）" }

# ---------------------------------------------------------------- 2. instance config
if (-not (Test-Path $PrismExe)) { throw "找不到 Prism Launcher：$PrismExe（用 -PrismExe 指定）" }
$instRoot = Join-Path $PrismData 'instances'
$prismCfg = Join-Path $PrismData 'prismlauncher.cfg'
if (Test-Path $prismCfg) {
    $line = Select-String -Path $prismCfg -Pattern '^InstanceDir=(.+)$' | Select-Object -First 1
    if ($line) {
        $dir = $line.Matches[0].Groups[1].Value.Trim('"')
        $instRoot = if ([IO.Path]::IsPathRooted($dir)) { $dir } else { Join-Path $PrismData $dir }
    }
}
$cfgPath = Join-Path $instRoot "$Instance\instance.cfg"
if (-not (Test-Path $cfgPath)) { throw "找不到实例 '$Instance'（$cfgPath）" }

$prismRunning = [bool](Get-Process prismlauncher -ErrorAction SilentlyContinue)
$lines = [System.Collections.Generic.List[string]](Get-Content -Encoding utf8 $cfgPath)
$jvmIdx = $lines.FindIndex([Predicate[string]] { param($l) $l -like 'JvmArgs=*' })
$current = if ($jvmIdx -ge 0) { $lines[$jvmIdx].Substring(8).Trim('"') } else { '' }
$overrideOn = $lines -contains 'OverrideJavaArgs=true'

# 去掉旧的 mcsteam agent 参数（包括带调试参数的），再加上当前的
$others = @($current -split '\s+' | Where-Object { $_ -and $_ -notmatch '^-javaagent:.*mcsteam-agent.*\.jar' })
$wanted = (@($others) + $jarArg) -join ' '

if ($current -ne $wanted -or -not $overrideOn) {
    if ($prismRunning) {
        throw "需要修改 $Instance 的 JVM 参数，但 Prism 正在运行（它会覆盖 instance.cfg）。请先完全退出 Prism 再运行本脚本。"
    }
    if ($DryRun) {
        Step "DryRun：将写入 JVM 参数：$wanted"
    } else {
        Step "写入 JVM 参数：$wanted"
        Copy-Item $cfgPath "$cfgPath.bak" -Force
        if ($jvmIdx -ge 0) { $lines[$jvmIdx] = "JvmArgs=$wanted" }
        else { $lines.Insert($lines.IndexOf('[General]') + 1, "JvmArgs=$wanted") }
        if (-not $overrideOn) {
            $o = $lines.FindIndex([Predicate[string]] { param($l) $l -like 'OverrideJavaArgs=*' })
            if ($o -ge 0) { $lines[$o] = 'OverrideJavaArgs=true' }
            else { $lines.Insert($lines.IndexOf('[General]') + 1, 'OverrideJavaArgs=true') }
        }
        [IO.File]::WriteAllLines($cfgPath, $lines, (New-Object Text.UTF8Encoding $false))
    }
} else {
    Step "实例 $Instance 已配置 mcsteam agent"
}

# ---------------------------------------------------------------- 3. options -> env (Prism passes its env to the game)
$opts = @{}
if ($RoomCode) { $opts['MCSTEAM_ROOM_CODE'] = $RoomCode }
if ($RoomPassword) { $opts['MCSTEAM_ROOM_PASSWORD'] = $RoomPassword }
if ($NoAutoJoin) { $opts['MCSTEAM_AUTO_JOIN'] = '0' }
foreach ($k in $opts.Keys) { Set-Item "env:$k" $opts[$k] }
if ($opts.Count -and $prismRunning) {
    Write-Warning ("Prism 已在运行，这些选项不会生效：{0}。先退出 Prism 再运行本脚本。" -f ($opts.Keys -join ', '))
}

# ---------------------------------------------------------------- 4. launch
$launchArgs = @('--launch', $Instance)
if ($World) { $launchArgs += @('--world', $World) }
if ($Server) { $launchArgs += @('--server', $Server) }

if ($DryRun) {
    Step ("DryRun：将执行 `"$PrismExe`" " + ($launchArgs -join ' '))
    if ($Join) { Step "DryRun：将发送加入请求 $Join" }
    return
}
# the bridge picks this up once the game is running and auto-connects from the title screen
if ($Join) { Send-JoinRequest $Join }
Step "启动 $Instance"
& $PrismExe @launchArgs

Write-Host ''
Write-Host '房主：进入世界后 Esc → 对局域网开放，再运行 .\start.ps1 -ShowCode 拿到房间码发给好友。' -ForegroundColor Green
Write-Host '好友：.\start.ps1 -Join 房间码；世界会出现在“多人游戏 → 局域网”里。' -ForegroundColor Green
Write-Host "日志：游戏日志里的 [mcsteam] 行，以及 $stateDir\<版本>\bridge.log"
