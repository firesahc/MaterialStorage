#Requires -Version 7
param([string]$Sdk = $env:ANDROID_HOME, [string]$BuildTools = '36.0.0', [int]$Api = 35,
      [ValidateSet('media-probe', 'mount-probe')][string]$Probe = 'media-probe')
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
$source = Join-Path (Split-Path $PSScriptRoot -Parent) $Probe
$out = New-Item -ItemType Directory -Force "$source/build"
$work = New-Item -ItemType Directory "$($out.FullName)/$([guid]::NewGuid())"
$key = "$($out.FullName)/probe.jks"
function Invoke-ProbeTool([string]$Exe) {
    & $Exe @args
    if ($LASTEXITCODE -ne 0) { throw "$Exe 退出码 $LASTEXITCODE" }
}
Push-Location $work.FullName
try {
    Invoke-ProbeTool "$tools/aapt2.exe" link -I $platform --manifest "$source/AndroidManifest.xml" -o base.apk
    Invoke-ProbeTool "$jdk/bin/javac.exe" -encoding UTF-8 --release 8 -classpath $platform -d classes "$source/Probe.java"
    Invoke-ProbeTool "$jdk/bin/jar.exe" cf probe.jar -C classes .
    Invoke-ProbeTool "$tools/d8.bat" --min-api 30 --lib $platform probe.jar
    Invoke-ProbeTool "$jdk/bin/jar.exe" uf base.apk classes.dex
    Invoke-ProbeTool "$tools/zipalign.exe" -f 4 base.apk aligned.apk
    if (!(Test-Path -LiteralPath $key)) {
        Invoke-ProbeTool "$jdk/bin/keytool.exe" -genkeypair -keystore $key -alias probe -storepass android -keypass android -keyalg RSA -dname CN=MediaProbe -validity 3650
    }
    Invoke-ProbeTool "$tools/apksigner.bat" sign --ks $key --ks-pass pass:android --out probe.apk aligned.apk
    Invoke-ProbeTool "$tools/apksigner.bat" verify --verbose probe.apk
    Copy-Item -LiteralPath probe.apk -Destination "$($out.FullName)/probe.apk"
    Write-Host "APK $($out.FullName)/probe.apk"
} finally {
    Pop-Location
}
