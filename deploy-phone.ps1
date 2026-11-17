#requires -Version 5.1
<#
.SYNOPSIS
    Build, sign and deploy Mileposts Mod to the connected Android phone.

.DESCRIPTION
    One command for the iteration loop: build -> zipalign -> sign -> install -> grant
    location -> launch. Installs alongside the Play version (package
    uk.co.rg21.mileposts.mod), so the original app is never touched.

.EXAMPLE
    .\deploy-phone.cmd
    Build and push the current source to the phone.

.EXAMPLE
    .\deploy-phone.cmd -SkipBuild
    Re-push the existing APK (no rebuild).

.EXAMPLE
    .\deploy-phone.cmd -Screenshot
    Deploy, then save build\phone-last.png.
#>
[CmdletBinding()]
param(
    [switch]$SkipBuild,
    [switch]$Screenshot,
    [string]$Serial = "",
    [string]$Package = "uk.co.rg21.mileposts.mod"
)

$ErrorActionPreference = "Continue"   # adb writes warnings to stderr

$sdk = $env:ANDROID_HOME
if (-not $sdk -or -not (Test-Path (Join-Path $sdk "platform-tools\adb.exe"))) {
    # No usable ANDROID_HOME: look where the SDK usually lands rather than assuming one
    # machine's layout. The first candidate with adb in it wins.
    $sdk = $null
    foreach ($candidate in @(
            "$env:LOCALAPPDATA\Android\Sdk",
            "C:\Program Files (x86)\Android\android-sdk",
            "C:\Program Files\Android\android-sdk",
            "C:\Android\Sdk",
            "D:\Android\Sdk")) {
        if ($candidate -and (Test-Path (Join-Path $candidate "platform-tools\adb.exe"))) {
            $sdk = $candidate
            break
        }
    }
    if (-not $sdk) {
        throw ("Android SDK not found. Set ANDROID_HOME to the SDK folder " +
               "(one containing platform-tools\adb.exe).")
    }
    Write-Host "Using Android SDK at $sdk"
}
$adb      = Join-Path $sdk "platform-tools\adb.exe"
$bt       = Join-Path $sdk "build-tools\35.0.0"
$gradle   = Join-Path (Split-Path -Parent $PSScriptRoot) "tools\gradle-8.13\bin\gradle.bat"
$ks       = Join-Path (Split-Path -Parent $PSScriptRoot) "build\mileposts-debug.keystore"
$dist     = Join-Path (Split-Path -Parent $PSScriptRoot) "dist"
$apk      = Join-Path $dist "MilepostsMod-1.0.0.apk"

if (-not $env:JAVA_HOME -or -not (Test-Path (Join-Path $env:JAVA_HOME "bin\javac.exe"))) {
    # Same idea as the SDK above: find a JDK rather than hard-coding one machine's path.
    $found = $null
    foreach ($candidate in @(
            "C:\Program Files\Java\jdk-21",
            "C:\Program Files\Eclipse Adoptium\jdk-21*",
            "$env:LOCALAPPDATA\Programs\temurin-21",
            "C:\Program Files\Android\Android Studio\jbr")) {
        $hit = Get-Item $candidate -ErrorAction SilentlyContinue |
               Where-Object { Test-Path (Join-Path $_.FullName "bin\javac.exe") } |
               Select-Object -First 1
        if ($hit) { $found = $hit.FullName; break }
    }
    if (-not $found) {
        throw "No JDK found. Set JAVA_HOME to a JDK 17+ folder (one containing bin\javac.exe)."
    }
    $env:JAVA_HOME = $found
}
$env:ANDROID_HOME = $sdk

if (-not $Serial) {
    $out = & $adb devices
    foreach ($line in $out) {
        if ($line -match '^(\S+)\s+device$' -and $line -notmatch '^List') { $Serial = $matches[1]; break }
    }
}
if (-not $Serial) { throw "No device/emulator attached. Plug the phone in with USB debugging on." }
Write-Host "Target: $Serial" -ForegroundColor Cyan

if (-not $SkipBuild) {
    Write-Host "Building release ..." -ForegroundColor Cyan
    Push-Location $PSScriptRoot
    try {
        & $gradle assembleRelease --no-daemon --console=plain 2>&1 |
            Select-String -Pattern 'error:|BUILD ' | ForEach-Object { $_.Line }
    } finally { Pop-Location }
}

# -SkipBuild means "do not rebuild", not "install whatever was signed last time". It used to
# skip the signing too, so it re-installed the previous build and a fix could look broken
# when it had never been on the device. Always sign the current APK.
$unsigned = Join-Path $PSScriptRoot "app\build\outputs\apk\release\app-release-unsigned.apk"
if (-not (Test-Path $unsigned)) { throw "No release APK produced." }
New-Item -ItemType Directory -Force $dist | Out-Null
$aligned = Join-Path $dist "_aligned.apk"
& "$bt\zipalign.exe" -f -p 4 $unsigned $aligned
& "$bt\apksigner.bat" sign --ks $ks --ks-pass pass:mileposts --key-pass pass:mileposts --out $apk $aligned
Remove-Item $aligned -Force -ErrorAction SilentlyContinue

$sizeMb = [math]::Round((Get-Item $apk).Length / 1MB, 2)
$builtAt = (Get-Item $unsigned).LastWriteTime.ToString("HH:mm:ss")
Write-Host "Installing $sizeMb MB, built $builtAt" -ForegroundColor Cyan
& $adb -s $Serial install -r $apk | Select-Object -Last 1

foreach ($p in @("android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION")) {
    & $adb -s $Serial shell pm grant $Package $p 2>$null | Out-Null
}

& $adb -s $Serial shell input keyevent KEYCODE_WAKEUP 2>$null | Out-Null
& $adb -s $Serial shell am force-stop $Package | Out-Null
& $adb -s $Serial shell am start -n "$Package/.MainActivity" | Select-Object -Last 1
Start-Sleep -Seconds 4

if ($Screenshot) {
    $png = Join-Path (Split-Path -Parent $PSScriptRoot) "build\phone-last.png"
    & $adb -s $Serial shell screencap -p /sdcard/phone-last.png | Out-Null
    & $adb -s $Serial pull /sdcard/phone-last.png $png | Select-Object -Last 1
    Write-Host "Screenshot: $png" -ForegroundColor Green
}

Write-Host "Deployed. Open 'Mileposts Mod' on the phone (it installs next to the Play version)." -ForegroundColor Green
