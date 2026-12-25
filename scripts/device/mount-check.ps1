#Requires -Version 7
<#
.SYNOPSIS
  默认离线演练。仅在已安装专用应用的隔离设备上显式执行，详见 mount-probe/README.md。
#>
[CmdletBinding()]
param(
    [string]$Serial = '',
    [string]$TestPackage = 'me.gm.cleaner.test',
    [int]$UserId = -1,
    [ValidateSet('Seed', 'Verify', 'Write', 'Audit')][string]$Mode = 'Verify',
    [string]$RunId = '',
    [switch]$DryRun = $true,
    [switch]$AllowWrite
)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'lib/common.ps1')
. (Join-Path $PSScriptRoot 'mount-probe/result.ps1')
if ($TestPackage -cne 'me.gm.cleaner.test') { throw '只允许专用挂载测试包' }
if ($DryRun) {
    Write-Host "[DRY RUN] $TestPackage mode=$Mode 未执行 adb，未验证挂载"
    return
}
if ($Serial -notmatch '\A[A-Za-z0-9_.:\[\]-]+\z' -or $UserId -lt 0) {
    throw '必须显式指定测试设备 -Serial 与测试用户 -UserId'
}
if ($Mode -in 'Seed', 'Write' -and !$AllowWrite) { throw '建立标记或验证写入需 -AllowWrite' }
$Mode = [cultureinfo]::InvariantCulture.TextInfo.ToTitleCase($Mode.ToLowerInvariant())
if ($Mode -eq 'Seed') {
    if ($RunId) { throw 'Seed 自动生成全新的 RunId' }
    $RunId = [guid]::NewGuid().ToString('N')
}
if ($RunId -cnotmatch '\A[a-f0-9]{32}\z') { throw '请使用 Seed 输出的 -RunId' }
$dir = New-ArtifactDir -Serial $Serial -Tag "mount-$Mode-$RunId"
Write-Host "pkg=$TestPackage user=$UserId mode=$Mode RunId=$RunId log=$dir"
$command = "am instrument --user $UserId -w -r -e mode $Mode -e run $RunId $TestPackage/.Probe"
try {
    $output = Invoke-AdbShell -Serial $Serial -Command $command
} catch {
    Write-ProbeLog -Dir $dir -Name 'mount-check.txt' -Content $_.Exception.Message | Out-Null
    throw
}
Write-ProbeLog -Dir $dir -Name 'mount-check.txt' -Content $output | Out-Null
Assert-MountResult -OutputText $output -Mode $Mode -RunId $RunId -UserId $UserId
Write-Host "[PASS] $Mode 本阶段通过，RunId=$RunId" -ForegroundColor Green
