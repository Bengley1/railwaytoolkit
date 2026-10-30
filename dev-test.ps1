#requires -Version 5.1
<#
.SYNOPSIS
    One-command dev loop for the Mileposts Mod app on a local emulator.

.DESCRIPTION
    Boots the AVD if needed, builds, installs, grants location permissions,
    launches the app, injects a GPS fix and (optionally) screenshots the result.
    No phone required.

.EXAMPLE
    .\dev-test.ps1
    Build, install and drop a fix at Atherstone (LEC2) on the running emulator.

.EXAMPLE
    .\dev-test.ps1 -SkipBuild -Screenshot
    Re-run the current APK and capture build\last-run.png.

.EXAMPLE
    .\dev-test.ps1 -Simulate
    Walk the fix north along LEC2 at ~18 mph so chainage/speed change live.

.EXAMPLE
    .\dev-test.ps1 -Lat 51.5074 -Lon -0.1278
    Put the fix in central London (nearest line will be whatever is closest).
#>
[CmdletBinding()]
param(
    [switch]$SkipBuild,
    [switch]$Headless,
    [switch]$Simulate,
    [switch]$Screenshot,
    [double]$Lat = 52.5737,
    [double]$Lon = -1.5446,
    [string]$Avd = "mp",
    [int]$BootTimeoutSec = 300
)

$ErrorActionPreference = "Continue"  # adb writes warnings to stderr; we check results explicitly

$sdk      = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "C:\Users\benji\AppData\Local\Android\Sdk" }
$adb      = Join-Path $sdk "platform-tools\adb.exe"
$emulator = Join-Path $sdk "emulator\emulator.exe"
$gradle   = Join-Path (Split-Path -Parent $PSScriptRoot) "tools\gradle-8.13\bin\gradle.bat"
$apk      = Join-Path $PSScriptRoot "app\build\outputs\apk\debug\app-debug.apk"
$pkg      = "uk.co.rg21.mileposts.mod"

$env:JAVA_HOME = if ($env:JAVA_HOME) { $env:JAVA_HOME } else { "C:\Users\benji\AppData\Local\Programs\temurin-21" }
$env:ANDROID_HOME = $sdk

function Get-EmulatorSerial {
    $out = & $adb devices
    foreach ($line in $out) {
        if ($line -match '^(emulator-\d+)\s+device') { return $matches[1] }
    }
    return $null
}

function Wait-Boot([string]$serial, [int]$timeoutSec) {
    $deadline = (Get-Date).AddSeconds($timeoutSec)
    while ((Get-Date) -lt $deadline) {
        $state = (& $adb -s $serial shell getprop sys.boot_completed 2>$null) -join ""
        if ($state -match '1') { return $true }
        Start-Sleep -Seconds 3
    }
    return $false
}

# ---------------------------------------------------------------- emulator
$serial = Get-EmulatorSerial
if (-not $serial) {
    Write-Host "Starting emulator '$Avd' ..." -ForegroundColor Cyan
    $emuArgs = @("-avd", $Avd, "-gpu", "auto", "-no-boot-anim")
    if ($Headless) { $emuArgs += @("-no-window", "-no-audio") }
    Start-Process -FilePath $emulator -ArgumentList $emuArgs | Out-Null

    $deadline = (Get-Date).AddSeconds($BootTimeoutSec)
    while ((Get-Date) -lt $deadline -and -not $serial) {
        Start-Sleep -Seconds 3
        $serial = Get-EmulatorSerial
    }
    if (-not $serial) { throw "Emulator did not appear within $BootTimeoutSec s." }
    Write-Host "Emulator $serial up; waiting for boot ..." -ForegroundColor Cyan
    if (-not (Wait-Boot $serial $BootTimeoutSec)) { throw "Emulator did not finish booting." }
} else {
    Write-Host "Using running emulator $serial" -ForegroundColor Cyan
    if (-not (Wait-Boot $serial 30)) { throw "Emulator $serial is not booted." }
}

# ------------------------------------------------------------------- build
if (-not $SkipBuild) {
    Write-Host "Building ..." -ForegroundColor Cyan
    Push-Location $PSScriptRoot
    try {
        & $gradle assembleDebug --no-daemon --console=plain 2>&1 |
            Select-String -Pattern 'error:|BUILD ' | ForEach-Object { $_.Line }
    } finally {
        Pop-Location
    }
    if (-not (Test-Path $apk)) { throw "Build produced no APK at $apk" }
}

# ----------------------------------------------------------------- install
Write-Host "Installing ..." -ForegroundColor Cyan
& $adb -s $serial install -r $apk | Select-Object -Last 1

foreach ($p in @("android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION")) {
    & $adb -s $serial shell pm grant $pkg $p 2>$null | Out-Null
}

& $adb -s $serial shell am force-stop $pkg | Out-Null
& $adb -s $serial shell am start -n "$pkg/.MainActivity" | Select-Object -Last 1

# First launch after install has to extract the dataset; wait for a resolved readout.
$ready = $false
for ($i = 0; $i -lt 20; $i++) {
    Start-Sleep -Seconds 2
    & $adb -s $serial shell uiautomator dump /sdcard/ready.xml 2>$null | Out-Null
    $ui = (& $adb -s $serial shell cat /sdcard/ready.xml 2>$null) -join ""
    if ($ui -match 'Loading') { continue }
    if ($ui -match '[A-Z]{2,5}\s+\d+m\d+') { $ready = $true; break }
    if ($ui -match 'No matching line|Invalid location') { $ready = $true; break }
}
if (-not $ready) { Write-Host "App did not settle; continuing anyway." -ForegroundColor Yellow }

# ------------------------------------------------------------------- fix
Write-Host ("Injecting fix {0}, {1} ..." -f $Lat, $Lon) -ForegroundColor Cyan
& $adb -s $serial emu geo fix $Lon $Lat | Out-Null
Start-Sleep -Seconds 2

if ($Simulate) {
    Write-Host "Simulating movement north along the line (30 s) ..." -ForegroundColor Cyan
    $steps = 30
    $dLat = 0.006 / $steps
    for ($i = 1; $i -le $steps; $i++) {
        $la = $Lat + ($dLat * $i)
        & $adb -s $serial emu geo fix $Lon $la 0 0 8 | Out-Null
        Start-Sleep -Milliseconds 1000
    }
}

# -------------------------------------------------------------- screenshot
if ($Screenshot) {
    $png = Join-Path (Split-Path -Parent $PSScriptRoot) "build\last-run.png"
    New-Item -ItemType Directory -Force (Split-Path -Parent $png) | Out-Null
    & $adb -s $serial shell screencap -p /sdcard/last-run.png | Out-Null
    & $adb -s $serial pull /sdcard/last-run.png $png | Select-Object -Last 1
    Write-Host "Screenshot: $png" -ForegroundColor Green
}

Write-Host "Done. App is running on $serial." -ForegroundColor Green



