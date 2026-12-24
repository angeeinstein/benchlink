<#
Installs and configures the benchlink app on an Android instrument over ADB
(docs/ANDROID_AGENT.md, "Setup without a touchscreen"). Windows PowerShell 5.1 or PowerShell 7.

  benchlink-android-setup.cmd [-Serial SERIAL|HOST:PORT] [-Apk benchlink-agent.apk] [-AdbPath adb.exe]
                              [-Name NAME] [-RemoteScreen] [-ArbUpload] "PAIRING-LINK" | benchlink-<id>.toml

  (the .cmd starts this script without changing the PowerShell execution policy; or run
   powershell -ExecutionPolicy Bypass -File benchlink-android-setup.ps1 ...)

  -Serial      the instrument: an ADB serial, or HOST:PORT for ADB over the network (adb connect)
  -AdbPath     adb.exe, if it is not on PATH or in a usual place (platform-tools in Downloads,
               C:\platform-tools, the Android SDK, winget or scoop)
  -Apk         the APK; default: download the latest release from GitHub
  PAIRING-LINK https://<benchlink>/device/connect/pair#... from the dashboard (Devices > + Add device >
               Phone, tablet, scope or PC > Copy link), in quotes: this computer pairs the scope with it and
               hands the result to the app (docs/DEVICE_MODEL.md)
  -Name        the scope's name in benchlink with a pairing link (default: its model as the scope itself
               answers *IDN?, e.g. MHO934)
  -RemoteScreen  with a pairing link: its screen in the dashboard (docs/SETUP.md section 10)
  -ArbUpload     with a pairing link: upload_arb may write new waveform files (docs/ANDROID_AGENT.md)
  benchlink-<id>.toml   instead of a link: a whole configuration file (for development)
  without either, the app is installed or updated and keeps its settings

Other commands:  .\benchlink-android-setup.ps1 [-Serial ...] -Command status|start|stop|restart|uninstall
#>
param(
    [string]$Serial = "",
    [string]$Apk = "",
    [string]$AdbPath = "",
    [ValidateSet("", "status", "start", "stop", "restart", "uninstall")][string]$Command = "",
    [string]$Name = "",
    [switch]$RemoteScreen,
    [switch]$ArbUpload,
    [Parameter(Position = 0)][string]$Config = ""
)
$ErrorActionPreference = "Stop"
$Pkg = "io.github.angeeinstein.benchlink"
$Receiver = "$Pkg/.app.ConfigReceiver"
$ReleaseUrl = "https://github.com/angeeinstein/benchlink/releases/download/android-latest"
$ApkUrl = "$ReleaseUrl/benchlink-agent.apk"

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
# a pairing link is checked before anything is installed
if ($Config -match '/device/connect/pair' -and $Config -notmatch '^https?://[^#]+/device/connect/pair#[A-Za-z0-9_-]{22}$') {
    Write-Host "The pairing link is incomplete: copy it again from the dashboard (in quotes)." -ForegroundColor Red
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

# Is this script the one of the current release? An old copy (e.g. because the browser saved the new one as
# "... (1).ps1") would go on without a word. Only a hint: nothing is said if it cannot be found out.
function Test-Outdated {
    $file = Join-Path $env:TEMP ("benchlink-setup-" + [Guid]::NewGuid().ToString("N") + ".txt")
    try {
        Invoke-WebRequest -Uri "$ReleaseUrl/benchlink-android-setup.ps1" -OutFile $file -UseBasicParsing -TimeoutSec 15
        $current = [IO.File]::ReadAllText($file) -replace "`r", ""
        return ($current -match "ConfigReceiver") -and ($current -cne ([IO.File]::ReadAllText($PSCommandPath) -replace "`r", ""))
    } catch { return $false } finally { Remove-Item $file -Force -ErrorAction SilentlyContinue }
}

if (-not $Apk) {
    $Apk = Join-Path $env:TEMP "benchlink-agent.apk"
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    if (Test-Outdated) {
        Write-Host "Note: this setup script is not the current one: $PSCommandPath" -ForegroundColor Yellow
        Write-Host "It goes on, but replace it before the next time, together with the .cmd file:" -ForegroundColor Yellow
        Write-Host "https://github.com/angeeinstein/benchlink/releases/tag/android-latest" -ForegroundColor Yellow
    }
    "Downloading $ApkUrl"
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

# The model as the scope answers *IDN? (maker,model,serial,firmware). Android's own ro.product.model can
# be that of the board inside (rk3399_rigol on an MHO934). Asked from here through adb forward; ""
# if that does not work, or if something else answers at that port.
function Get-IdnModel {
    $port = 0; $tcp = $null
    try {
        $port = [int]((Invoke-Adb forward tcp:0 tcp:5555) -join "").Trim()
        $tcp = New-Object Net.Sockets.TcpClient
        $tcp.Connect("127.0.0.1", $port)
        $stream = $tcp.GetStream()
        $stream.ReadTimeout = 3000
        $q = [Text.Encoding]::ASCII.GetBytes("*IDN?`n")
        $stream.Write($q, 0, $q.Length)
        $line = (New-Object IO.StreamReader($stream, [Text.Encoding]::ASCII)).ReadLine()
        if ($line -match '^[^,]+,([^,]+),[^,]*,[^,]*$') { return $Matches[1].Trim() }
    } catch { } finally {
        if ($tcp) { $tcp.Close() }
        if ($port) { try { Invoke-Adb forward --remove "tcp:$port" | Out-Null } catch { } }
    }
    return ""
}

# A pairing link: this computer pairs the scope (benchlink creates it and its key) and writes its
# configuration: the app on the scope itself (rigol_mho at 127.0.0.1), with the switches given here.
$PairedConfig = $null
if ($Config -match '^https?://[^#]+/device/connect/pair#([A-Za-z0-9_-]{22})$') {
    $token = $Matches[1]
    $pairUrl = $Config.Split("#")[0]
    if (-not $Name) { $Name = Get-IdnModel }
    if (-not $Name) {
        $Name = (Invoke-Adb shell getprop ro.product.model).Trim()
        if (-not $Name) { $Name = "scope" }
        Write-Host "Note: the scope did not say which model it is, so it is named `"$Name`" after its Android." -ForegroundColor Yellow
        Write-Host "Another name: in the dashboard under Manage device (or pair with -Name)." -ForegroundColor Yellow
    }
    "Pairing with $($pairUrl -replace '/device/connect/pair$', '') as `"$Name`""
    $body = @{ token = $token; name = $Name; label = "" } | ConvertTo-Json -Compress
    try {
        $r = Invoke-RestMethod -Method Post -Uri $pairUrl -ContentType "application/json" -Body $body -UseBasicParsing
    } catch {
        $why = $_.ErrorDetails.Message
        try { $why = ($why | ConvertFrom-Json).error } catch { }
        if (-not $why) { $why = $_.Exception.Message }
        Write-Host "Not paired: $why" -ForegroundColor Red
        exit 1
    }
    if (-not $r.ok -or $r.device_id -notmatch '^[a-z0-9][a-z0-9_-]{0,63}$' -or $r.key -notmatch '^[A-Za-z0-9_.-]{16,200}$' -or $r.hub_url -notmatch '^wss?://') {
        Write-Host "Not paired: benchlink's answer has no device id and key" -ForegroundColor Red
        exit 1
    }
    "Paired: the scope is $($r.device_id) in benchlink"
    $lines = @("# benchlink app on the scope itself, paired by benchlink-android-setup.ps1", "[hub]", "url = `"$($r.hub_url)`"", "",
        "[[device]]", "id = `"$($r.device_id)`"", "driver = `"rigol_mho`"", "key = `"$($r.key)`"", "host = `"127.0.0.1`"", "port = 5555")
    if ($RemoteScreen) { $lines += "remote_screen = true" }
    if ($ArbUpload) { $lines += "arb_upload = true" }
    $PairedConfig = Join-Path $env:TEMP ("benchlink-config-" + [Guid]::NewGuid().ToString("N") + ".toml")
    [IO.File]::WriteAllText($PairedConfig, ($lines -join "`n") + "`n")
    $Config = $PairedConfig
}

if ($Config) {
    if (-not (Test-Path $Config)) { Write-Error "no such file: $Config" }
    $b64 = [Convert]::ToBase64String([IO.File]::ReadAllBytes((Resolve-Path $Config)))
    "Handing over $Config"
    if ($PairedConfig) { Remove-Item $PairedConfig -Force -ErrorAction SilentlyContinue }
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
