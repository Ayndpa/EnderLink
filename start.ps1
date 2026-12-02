<#
.SYNOPSIS
    带 Steam 联机桥（mcsteam）启动 Prism Launcher 里的 Minecraft 实例。

.DESCRIPTION
    1. 需要时先构建 out\mcsteam-agent.jar
    2. 确保实例的 JVM 参数里有 -javaagent（只在 Prism 关闭时修改 instance.cfg，否则会被 Prism 覆盖）
    3. 确保 Steam 已启动并登录
    4. 通过 Prism 启动实例

    进入游戏后：
      房主 —— 打开世界 → Esc → 对局域网开放，好友就能看到并加入
      好友 —— 多人游戏列表的“局域网”里会出现 "[Steam] 房主名 - 世界名"，
              或者直接在 Steam 好友列表里点“加入游戏”

.EXAMPLE
    .\start.ps1
.EXAMPLE
    .\start.ps1 -World "新的世界"
.EXAMPLE
    .\start.ps1 -Instance "BattleArmory TACZ" -SendRateMB 8
#>
param(
    # Prism 实例 ID（实例文件夹名）
    [string]$Instance = '1.21.10',
    # 启动后直接进入的单人世界（存档文件夹名）
    [string]$World,
    # 启动后直接连接的服务器 host:port
    [string]$Server,
    # 每条连接的固定发送速率（MB/s）。0 = 使用默认值 4 MB/s。不要超过你的实际上行带宽
    [double]$SendRateMB = 0,
    # 允许非 Steam 好友加入你的世界
    [switch]$AllowNonFriends,
    # 关闭“从 Steam 好友列表加入”时的自动连接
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

function Step($msg) { Write-Host "==> $msg" -ForegroundColor Cyan }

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

# 去掉旧的 mcsteam agent 参数（包括带 =ip_listen 之类调试参数的），再加上当前的
$others = @($current -split '\s+' | Where-Object { $_ -and $_ -notmatch '^-javaagent:.*mcsteam-agent.*\.jar' })
$wanted = (@($others) + $jarArg) -join ' '

if ($current -ne $wanted -or -not $overrideOn) {
    if ($prismRunning) {
        throw "需要修改 $Instance 的 JVM 参数，但 Prism 正在运行（它会覆盖 instance.cfg）。请先完全退出 Prism 再运行本脚本。"
    }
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
} else {
    Step "实例 $Instance 已配置 mcsteam agent"
}

# ---------------------------------------------------------------- 3. Steam
function Get-SteamUser {
    try { (Get-ItemProperty 'HKCU:\Software\Valve\Steam\ActiveProcess' -ErrorAction Stop).ActiveUser } catch { 0 }
}
if (-not (Get-Process steam -ErrorAction SilentlyContinue) -or (Get-SteamUser) -eq 0) {
    if ($DryRun) {
        Write-Warning 'Steam 未运行或未登录（DryRun，不启动 Steam）'
    } else {
        Step '启动 Steam 并等待登录...'
        if (-not (Get-Process steam -ErrorAction SilentlyContinue)) { Start-Process 'steam://open/main' }
        $deadline = (Get-Date).AddMinutes(3)
        while ((Get-SteamUser) -eq 0) {
            if ((Get-Date) -gt $deadline) { throw 'Steam 3 分钟内没有登录，联机桥需要已登录的 Steam。' }
            Start-Sleep -Seconds 2
        }
        Start-Sleep -Seconds 5  # 让 Steam 客户端服务就绪
    }
}
if ((Get-SteamUser) -ne 0) { Step ("Steam 已登录（账号 ID {0}）" -f (Get-SteamUser)) }

# ---------------------------------------------------------------- 4. options -> env (Prism 把自己的环境变量传给游戏)
$opts = @{}
if ($SendRateMB -gt 0) { $opts['MCSTEAM_SEND_RATE'] = [string][int]($SendRateMB * 1MB) }
if ($AllowNonFriends) { $opts['MCSTEAM_ALLOW_NON_FRIENDS'] = '1' }
if ($NoAutoJoin) { $opts['MCSTEAM_AUTO_JOIN'] = '0' }
foreach ($k in $opts.Keys) { Set-Item "env:$k" $opts[$k] }
if ($opts.Count -and $prismRunning) {
    Write-Warning ("Prism 已在运行，这些选项不会生效：{0}。先退出 Prism 再运行本脚本。" -f ($opts.Keys -join ', '))
}

# ---------------------------------------------------------------- 5. launch
$launchArgs = @('--launch', $Instance)
if ($World) { $launchArgs += @('--world', $World) }
if ($Server) { $launchArgs += @('--server', $Server) }

if ($DryRun) {
    Step ("DryRun：将执行 `"$PrismExe`" " + ($launchArgs -join ' '))
    return
}
Step "启动 $Instance"
& $PrismExe @launchArgs

$logDir = Join-Path $env:LOCALAPPDATA 'mcsteam'
Write-Host ''
Write-Host '房主：进入世界后 Esc → 对局域网开放，Steam 好友即可加入。' -ForegroundColor Green
Write-Host '好友：多人游戏 → 局域网里会出现 [Steam] 世界；或在 Steam 好友列表点“加入游戏”。' -ForegroundColor Green
Write-Host "日志：游戏日志里的 [mcsteam] 行，以及 $logDir\<版本>\bridge.log"
