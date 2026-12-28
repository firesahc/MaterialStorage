#Requires -Version 7
param([string]$Sdk = $env:ANDROID_HOME, [string]$BuildTools = '36.0.0', [int]$Api = 35)
$ErrorActionPreference = 'Stop'
if (!$Sdk) {
    $line = Get-Content "$PSScriptRoot/../../../local.properties" | Where-Object { $_ -match '^sdk.dir=' }
    $Sdk = $line.Substring(8).Replace('\:', ':').Replace('\\', '\')
}
$tools = Join-Path $Sdk "build-tools/$BuildTools"
$platform = Join-Path $Sdk "platforms/android-$Api/android.jar"
$jdk = $env:JAVA_HOME
if (!$jdk) {
    $prop = java -XshowSettings:properties -version 2>&1 | Select-String 'java.home = '
    $jdk = ($prop.ToString() -split ' = ')[1].Trim()
}
$out = New-Item -ItemType Directory -Force "$PSScriptRoot/../../../build/fuse-perf"
$work = New-Item -ItemType Directory "$($out.FullName)/$([guid]::NewGuid())"
$key = "$HOME/.android/debug.keystore"
function Invoke-FuseTool([string]$Exe) {
    & $Exe @args
    if ($LASTEXITCODE -ne 0) { throw "$Exe 退出码 $LASTEXITCODE" }
}
Push-Location $work.FullName
try {
    Invoke-FuseTool "$tools/aapt2.exe" link -I $platform --manifest "$PSScriptRoot/AndroidManifest.xml" -o base.apk
    Invoke-FuseTool "$jdk/bin/javac.exe" -encoding UTF-8 --release 8 -classpath $platform -d classes "$PSScriptRoot/Probe.java"
    Invoke-FuseTool "$jdk/bin/jar.exe" cf probe.jar -C classes .
    Invoke-FuseTool "$tools/d8.bat" --min-api 30 --lib $platform probe.jar
    Invoke-FuseTool "$jdk/bin/jar.exe" uf base.apk classes.dex
    Invoke-FuseTool "$tools/zipalign.exe" -f 4 base.apk aligned.apk
    if (!(Test-Path -LiteralPath $key)) {
        $key = "$($out.FullName)/probe.jks"
        if (!(Test-Path -LiteralPath $key)) {
            Invoke-FuseTool "$jdk/bin/keytool.exe" -genkeypair -keystore $key -alias androiddebugkey -storepass android -keypass android -keyalg RSA -dname CN=FuseProbe -validity 3650
        }
    }
    Invoke-FuseTool "$tools/apksigner.bat" sign --ks $key --ks-key-alias androiddebugkey --ks-pass pass:android --out probe.apk aligned.apk
    Invoke-FuseTool "$tools/apksigner.bat" verify --print-certs probe.apk
    Copy-Item -LiteralPath probe.apk -Destination "$($out.FullName)/probe.apk"
    Write-Host "APK $($out.FullName)/probe.apk"
} finally {
    Pop-Location
}
