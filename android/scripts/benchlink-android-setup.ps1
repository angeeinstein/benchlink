<#
Installs and configures the benchlink app on an Android instrument over ADB
(docs/ANDROID_AGENT.md, "Setup without a touchscreen"). Windows PowerShell 5.1 or PowerShell 7.

  .\benchlink-android-setup.ps1 [-Serial SERIAL|HOST:PORT] [-Apk benchlink-agent.apk] [agent.toml]

  -Serial      the instrument: an ADB serial, or HOST:PORT for ADB over the network (adb connect)
  -Apk         the APK; default: download the latest release from GitHub
  agent.toml   the device file from the dashboard (Devices > the device > Download agent config);
               without it, the app is installed or updated and keeps its settings

Other commands:  .\benchlink-android-setup.ps1 [-Serial ...] -Command status|start|stop|restart|uninstall
#>
param(
    [string]$Serial = "",
    [string]$Apk = "",
    [ValidateSet("", "status", "start", "stop", "restart", "uninstall")][string]$Command = "",
    [Parameter(Position = 0)][string]$Config = ""
)
$ErrorActionPreference = "Stop"
$Pkg = "io.github.angeeinstein.benchlink"
$Receiver = "$Pkg/.app.ConfigReceiver"
$ApkUrl = "https://github.com/angeeinstein/benchlink/releases/download/android-latest/benchlink-agent.apk"

if (-not (Get-Command adb -ErrorAction SilentlyContinue)) { Write-Error "adb not found: install Android platform-tools first" }
if ($Serial -like "*:*") { adb connect $Serial | Out-Null }
$AdbArgs = @(); if ($Serial) { $AdbArgs = @("-s", $Serial) }
# not named "adb": PowerShell would call this function instead of the adb program (names ignore case)
function Invoke-Adb { & adb @AdbArgs @args; if ($LASTEXITCODE -ne 0) { throw "adb $args failed" } }
Invoke-Adb wait-for-device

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
