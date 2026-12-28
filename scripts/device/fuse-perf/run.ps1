#Requires -Version 7
param(
    [string]$Serial, [int]$UserId = -1,
    [ValidateSet('Install','Start','Check','Seed','Same','Stat','Missing','Attr','Read',
                 'Create','Rename','Directory','Write','Clean','Uninstall')]
    [string]$Action = 'Check',
    [ValidatePattern('\A[a-zA-Z0-9_-]{1,40}\z')][string]$Label = 'probe',
    [ValidateRange(1,10000)][int]$Count = 1000, [ValidateRange(1,8)][int]$Depth = 2,
    [ValidateSet(1,4,8,16)][int]$Threads = 1, [ValidateRange(0,60000)][int]$DelayMs = 0,
    [ValidateRange(1,1800)][int]$TimeoutSec = 300,
    [ValidateRange(0,4194304)][int]$ExpectedPid = 0,
    [ValidateSet('Any','Direct','Fuse')][string]$ExpectMount = 'Any',
    [switch]$Execute, [switch]$AllowWrite, [switch]$Replace
)
$ErrorActionPreference = 'Stop'
$package = 'dev.mcperfprobe.batch01'
if ($Count -lt $Threads) { throw 'Count 不得小于 Threads' }
if (!$Execute) {
    Write-Output "[DRY RUN] $package user=$UserId action=$Action count=$Count depth=$Depth threads=$Threads 未调用 adb"
    return
}
if ($Serial -notmatch '\A[A-Za-z0-9_.:\[\]-]+\z' -or $UserId -lt 0) { throw '需指定 Serial 和 UserId' }
if (!$AllowWrite -and $Action -in 'Install','Seed','Create','Rename','Directory','Write','Clean','Uninstall') {
    throw "$Action 需要 -AllowWrite"
}
. "$PSScriptRoot/mount-view.ps1"
function Invoke-ProbeAdb {
    $result = & adb -s $Serial @args
    if ($LASTEXITCODE -ne 0) { throw "adb 退出码 $LASTEXITCODE $result" }
    return ($result -join "`n").Trim()
}
if ((Invoke-ProbeAdb get-state) -ne 'device') { throw '设备离线或未授权' }
if ($Action -eq 'Install') {
    $options = @('install','--no-incremental','--user',$UserId,'-t')
    if ($Replace) { $options += '-r' }
    Invoke-ProbeAdb @options "$PSScriptRoot/../../../build/fuse-perf/probe.apk"
    return
}
if ($Action -eq 'Uninstall') {
    Invoke-ProbeAdb uninstall --user $UserId $package
    return
}
if ((Invoke-ProbeAdb shell am get-current-user) -ne "$UserId") { throw '请先切换到目标用户并解锁' }
if ($Action -eq 'Start') {
    Invoke-ProbeAdb shell am start -W --user $UserId -n "$package/.Probe"
}
$listing = Invoke-ProbeAdb shell pm list packages -U --user $UserId $package
if ($listing -notmatch "(?m)^package:$([regex]::Escape($package)) uid:(\d+)$") { throw '未找到测试用户的探针 UID' }
$probeUid = $Matches[1]
function Get-ProbeState {
    $candidates = (Invoke-ProbeAdb shell pidof $package) -split '\s+'
    $found = @()
    foreach ($candidate in $candidates) {
        if ($candidate -notmatch '^\d+$') { throw '探针 PID 无效，请先执行 Start' }
        $proc = "/proc/$candidate"
        $raw = Invoke-ProbeAdb shell "su -c 'cat $proc/stat; grep ^Uid: $proc/status; cat $proc/mountinfo; cat $proc/stat'"
        $lines = $raw -split "`n"
        if ($lines.Count -lt 4 -or $lines[1] -notmatch "^Uid:\s+$probeUid\s") { continue }
        $ticks = ($lines[0] -split '\s+')[21]
        if (!$ticks -or $ticks -ne ($lines[-1] -split '\s+')[21]) { throw '采样时 PID 身份发生变化' }
        $views = foreach ($base in "/storage/emulated/$UserId", "/mnt/user/$UserId/emulated/$UserId") {
            $view = Get-FuseMountView $lines[2..($lines.Count-2)] "$base/Android/data/$package/cache"
            $kind = switch -Regex ($view.Type) {
                '^fuse(blk|\..+)?$' { 'Fuse' }
                '^(ext4|f2fs)$' { 'Direct' }
                default { 'Unknown' }
            }
            Write-Output "$base=$kind,$($view.Type),$($view.Id),$($view.Target),$($view.Root)"
            if ($ExpectMount -ne 'Any' -and $kind -ne $ExpectMount) { throw "挂载不符，期望 $ExpectMount，$base 实际 $kind $view" }
        }
        $found += [pscustomobject]@{ Pid = $candidate; Key = "$candidate/$probeUid/$ticks"; Views = $views -join ' ' }
    }
    if ($found.Count -ne 1 -or ($ExpectedPid -and $found[0].Pid -ne $ExpectedPid)) { throw "测试进程不唯一或 PID 不符 $candidates" }
    return $found[0]
}
$before = Get-ProbeState
Write-Output "before pid/uid/start=$($before.Key) $($before.Views)"
$id = "$Label-$([guid]::NewGuid().ToString('N').Substring(0,12))"
$op = if ($Action -eq 'Start') { 'check' } else { $Action.ToLowerInvariant() }
Invoke-ProbeAdb shell am broadcast --user $UserId -a "$package.RUN" -p $package --es action $op --es label $id --ei count $Count --ei depth $Depth --ei threads $Threads --ei delayMs $DelayMs
$timer = [Diagnostics.Stopwatch]::StartNew()
do {
    Start-Sleep -Milliseconds 400
    $log = Invoke-ProbeAdb shell "logcat -d --pid=$($before.Pid) -s MCPerfProbe:I"
    $events = @($log -split "`n" | Where-Object { $_.Contains("MCPerfProbe: $id ") })
    if ($events -match " $id fail ") { throw ($events -join "`n") }
    if ($events -match " $id done$") { break }
    if ($timer.Elapsed.TotalSeconds -gt $TimeoutSec) { throw "等待 $id 超时，请检查进程和日志，禁止直接重试写入" }
} while ($true)
$events
if ($op -ne 'check' -and !($events -match " $id files=$Count ok=$Count ")) { throw '样本日志不完整' }
$after = Get-ProbeState
Write-Output "after pid/uid/start=$($after.Key) $($after.Views)"
if ($before.Key -ne $after.Key -or $before.Views -ne $after.Views) { throw '探针进程或可见挂载变化，丢弃本轮' }
