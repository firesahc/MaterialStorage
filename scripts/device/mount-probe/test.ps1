#Requires -Version 7
param([string]$Sdk = $env:ANDROID_HOME, [int]$Api = 35)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/result.ps1"
function Assert-Rejected([scriptblock]$Action) {
    try { & $Action } catch { return }
    throw '反例未被拒绝'
}
$id = '0123456789abcdef0123456789abcdef'
$ok = @"
INSTRUMENTATION_RESULT: result=completed
INSTRUMENTATION_RESULT: uid=1012345
INSTRUMENTATION_RESULT: pid=1234
INSTRUMENTATION_RESULT: root=/storage/emulated/10/MCTest
INSTRUMENTATION_RESULT: mode=Verify
INSTRUMENTATION_RESULT: run=$id
INSTRUMENTATION_CODE: -1
"@
Assert-MountResult $ok Verify $id 10
foreach ($bad in @('', ($ok -replace 'completed','failed'), ($ok -replace 'CODE: -1','CODE: 0'),
        ($ok -replace '1012345','12345'), ($ok -replace 'emulated/10','emulated/0'),
        ($ok -replace $id,'missing'), ($ok -replace 'Verify','Write'), "$ok`n$ok")) {
    Assert-Rejected { Assert-MountResult $bad Verify $id 10 }
}
$scriptPath = "$PSScriptRoot/../mount-check.ps1"
& $scriptPath
Assert-Rejected { & $scriptPath -TestPackage 'example.other' }
Assert-Rejected { & $scriptPath -DryRun:$false -Serial mock -UserId 0 -Mode Seed }
Assert-Rejected { & $scriptPath -DryRun:$false -Serial mock -UserId 0 -Mode Write -RunId $id }
if (!$Sdk) {
    $line = Get-Content "$PSScriptRoot/../../../local.properties" | Where-Object { $_ -match '^sdk.dir=' }
    $Sdk = $line.Substring(8).Replace('\:', ':').Replace('\\', '\')
}
$out = New-Item -ItemType Directory -Force "$PSScriptRoot/build/tests"
& javac -encoding UTF-8 --release 8 -classpath "$Sdk/platforms/android-$Api/android.jar" -d $out.FullName "$PSScriptRoot/Probe.java" "$PSScriptRoot/MountCaseTest.java"
if ($LASTEXITCODE) { throw '夹具编译失败' }
& java -cp $out.FullName me.gm.cleaner.test.MountCaseTest $out.FullName
if ($LASTEXITCODE) { throw '夹具验证失败' }
Write-Host '[PASS] 挂载探针离线验证'
