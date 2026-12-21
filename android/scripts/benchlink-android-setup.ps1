<#
Installs and configures the benchlink app on an Android instrument over ADB
(docs/ANDROID_AGENT.md, "Setup without a touchscreen"). Windows PowerShell 5.1 or PowerShell 7.

  benchlink-android-setup.cmd [-Serial SERIAL|HOST:PORT] [-Apk benchlink-agent.apk] [-AdbPath adb.exe] [benchlink-<id>.toml]

  (the .cmd starts this script without changing the PowerShell execution policy; or run
   powershell -ExecutionPolicy Bypass -File benchlink-android-setup.ps1 ...)

  -Serial      the instrument: an ADB serial, or HOST:PORT for ADB over the network (adb connect)
  -AdbPath     adb.exe, if it is not on PATH or in a usual place (platform-tools in Downloads,
               C:\platform-tools, the Android SDK, winget or scoop)
  -Apk         the APK; default: download the latest release from GitHub
  benchlink-<id>.toml   the device file from the dashboard (Devices > + Add device, or the device >
               Manage > New key; type "Rigol MHO900 oscilloscope, benchlink app on the scope itself",
               then Download configuration file);
               without it, the app is installed or updated and keeps its settings

Other commands:  .\benchlink-android-setup.ps1 [-Serial ...] -Command status|start|stop|restart|uninstall
#>
param(
    [string]$Serial = "",
    [string]$Apk = "",
    [string]$AdbPath = "",
    [ValidateSet("", "status", "start", "stop", "restart", "uninstall")][string]$Command = "",
    [Parameter(Position = 0)][string]$Config = ""
)
$ErrorActionPreference = "Stop"
$Pkg = "io.github.angeeinstein.benchlink"
$Receiver = "$Pkg/.app.ConfigReceiver"
$ApkUrl = "https://github.com/angeeinstein/benchlink/releases/download/android-latest/benchlink-agent.apk"

# adb: -AdbPath, PATH, or where platform-tools usually end up on Windows
function Find-Adb {
    if ($AdbPath) {
        if (Test-Path $AdbPath -PathType Leaf) { return (Resolve-Path $AdbPath).Path }
        $inDir = Join-Path $AdbPath "adb.exe"
        if (Test-Path $inDir) { return (Resolve-Path $inDir).Path }
        Write-Error "-AdbPath: no adb at $AdbPath"
    }
    $cmd = Get-Command adb -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($cmd) { return $cmd.Source }
    $candidates = @(
        "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
        "$env:USERPROFILE\Downloads\platform-tools\adb.exe",
        "$env:USERPROFILE\Downloads\platform-tools-latest-windows\platform-tools\adb.exe",
        "$env:USERPROFILE\platform-tools\adb.exe",
        "C:\platform-tools\adb.exe",
        "C:\Android\platform-tools\adb.exe",
        "$env:LOCALAPPDATA\Microsoft\WinGet\Links\adb.exe",
        "$env:USERPROFILE\scoop\shims\adb.exe",
        "$PSScriptRoot\platform-tools\adb.exe",
        "$PSScriptRoot\adb.exe"
    )
    foreach ($c in $candidates) { if ($c -and (Test-Path $c)) { return $c } }
    $found = Get-ChildItem "$env:USERPROFILE\Downloads" -Filter adb.exe -Recurse -Depth 3 -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($found) { return $found.FullName }
    Write-Host "adb (Android platform-tools) was not found." -ForegroundColor Red
    Write-Host "Download platform-tools for Windows from https://developer.android.com/tools/releases/platform-tools,"
    Write-Host "unzip it (e.g. to C:\platform-tools) and run this again, or pass -AdbPath <folder or adb.exe>."
    exit 2
}
$AdbExe = Find-Adb
"Using adb: $AdbExe"
if ($Serial -like "*:*") { "Connecting to $Serial ..."; & $AdbExe connect $Serial }
$AdbArgs = @(); if ($Serial) { $AdbArgs = @("-s", $Serial) }
# not named "adb": PowerShell would call this function instead of the adb program (names ignore case)
function Invoke-Adb { & $AdbExe @AdbArgs @args; if ($LASTEXITCODE -ne 0) { throw "adb $args failed" } }
# not "adb wait-for-device": it waits forever when the instrument cannot be reached
$ready = $false
for ($i = 0; $i -lt 30 -and -not $ready; $i++) {
    $state = (& $AdbExe @AdbArgs get-state 2>$null) -join ""
    if ($state.Trim() -eq "device") { $ready = $true } else { Start-Sleep -Seconds 1 }
}
if (-not $ready) {
    Write-Host "The instrument does not answer over ADB: check that ADB is switched on in its settings, that this" -ForegroundColor Red
    Write-Host "computer may use it (allow the prompt on its screen, if one appears), and the address (adb connect <ip>:5555)." -ForegroundColor Red
    exit 3
}

# A broadcast only the ADB shell may send (the receiver requires android.permission.DUMP).
# -f 0x20 (FLAG_INCLUDE_STOPPED_PACKAGES): reaches the app even before it was ever started.
function Send-Broadcast([string[]]$Extra) {
    $out = (Invoke-Adb shell am broadcast -f 0x20 -n $Receiver @Extra) -join "`n"
    $ok = $out -match "result=-1"
    $text = ($out -replace '(?s)^.*?Broadcast completed: result=-?\d+, data="', '') -replace '"\s*$', ''
    return @{ Ok = $ok; Text = $text }
}

switch ($Command) {
    { $_ -in "status", "start", "stop", "restart" } { (Send-Broadcast @("--es", "command", $Command)).Text; exit 0 }
    "uninstall" { Invoke-Adb uninstall $Pkg; exit 0 }
}

$release = (Invoke-Adb shell getprop ro.build.version.release).Trim()
$sdk = (Invoke-Adb shell getprop ro.build.version.sdk).Trim()
"Android $release (API $sdk)"

if (-not $Apk) {
    $Apk = Join-Path $env:TEMP "benchlink-agent.apk"
    "Downloading $ApkUrl"
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    Invoke-WebRequest -Uri $ApkUrl -OutFile $Apk -UseBasicParsing
}
"Installing $Apk"
Invoke-Adb install -r $Apk

# Android 12+ lets an app start its service from the background (this script's hand-over, the
# watchdog, a restart) only when battery optimization is off for it: as the owner would switch it off
# in Android's settings (Apps, benchlink, Battery, Unrestricted). Older Android needs nothing.
if ([int]$sdk -ge 31) {
    "Android 12+: battery optimization off for benchlink (so it can run in the background)"
    try { Invoke-Adb shell dumpsys deviceidle whitelist "+$Pkg" | Out-Null }
    catch { Write-Warning "could not: switch it off in Android's settings (Apps, benchlink, Battery)" }
}

if ($Config) {
    if (-not (Test-Path $Config)) { Write-Error "no such file: $Config" }
    $b64 = [Convert]::ToBase64String([IO.File]::ReadAllBytes((Resolve-Path $Config)))
    "Handing over $Config"
    $r = Send-Broadcast @("--es", "config", $b64)
    $r.Text
    if (-not $r.Ok) { Write-Error "The app did not accept the configuration (see above)." }
} else {
    Send-Broadcast @("--es", "command", "start") | Out-Null
}

"Waiting for the connection..."
Start-Sleep -Seconds 8
(Send-Broadcast @("--es", "command", "status")).Text
""
"Done. The device card in the dashboard shows it online once it is connected."
