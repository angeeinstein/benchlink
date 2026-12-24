<#
Installs and configures the benchlink app on an Android instrument over ADB
(docs/ANDROID_AGENT.md, "Setup without a touchscreen"). Windows PowerShell 5.1 or PowerShell 7.

  benchlink-android-setup.cmd            (double-click it, or with "PAIRING-LINK")
      looks for the scope in this computer's network and asks for what is missing
  benchlink-android-setup.cmd -Serial SERIAL|HOST[:PORT] [-Apk benchlink-agent.apk] [-AdbPath adb.exe]
                              [-Name NAME] [-RemoteScreen] [-ArbUpload] "PAIRING-LINK" | benchlink-<id>.toml
      asks nothing

  (the .cmd starts this script without changing the PowerShell execution policy; or run
   powershell -ExecutionPolicy Bypass -File benchlink-android-setup.ps1 ...)

  -Serial      the instrument: an ADB serial, or its address for ADB over the network (port 55555 if none is given)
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
# in one block, so that a download that breaks off does nothing at all
. {
$ErrorActionPreference = "Stop"
$Pkg = "io.github.angeeinstein.benchlink"
$Receiver = "$Pkg/.app.ConfigReceiver"
$ReleaseUrl = "https://github.com/angeeinstein/benchlink/releases/download/android-latest"
$ApkUrl = "$ReleaseUrl/benchlink-agent.apk"
$AdbZipUrl = "https://dl.google.com/android/repository/platform-tools-latest-windows.zip"
$ScpiPort = 5555    # of a Rigol scope
$AdbPort = 55555    # of the same scope, once ADB is switched on there
$LinkPattern = '^https?://[^#]+/device/connect/pair#[A-Za-z0-9_-]{22}$'
$ProgressPreference = "SilentlyContinue"  # its bar makes downloads many times slower in PowerShell 5.1

$Interactive = $false
try { $Interactive = [Environment]::UserInteractive -and -not [Console]::IsInputRedirected } catch { }
$Ask = $Interactive -and -not $Serial -and -not $Command

function Read-Answer([string]$Question) {
    Write-Host "$Question " -NoNewline
    $answer = [Console]::In.ReadLine()
    if ($null -eq $answer) { exit 1 }
    return $answer.Trim()
}
function Read-YesNo([string]$Question, [bool]$Default) {
    if ($Default) { $keys = "[Y/n]" } else { $keys = "[y/N]" }
    while ($true) {
        $answer = Read-Answer "$Question $keys"
        if (-not $answer) { return $Default }
        if ($answer -match '^(y|yes|j|ja)$') { return $true }
        if ($answer -match '^(n|no|nein)$') { return $false }
    }
}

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
        "$env:LOCALAPPDATA\benchlink\platform-tools\adb.exe",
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
    if ($Ask) {
        Write-Host "This needs adb, Google's tool for Android devices (platform-tools), and it was not found here."
        Write-Host "Its terms: https://developer.android.com/studio/terms"
        if (Read-YesNo "Download it from Google now (about 8 MB, to $env:LOCALAPPDATA\benchlink)?" $true) {
            $zip = Join-Path $env:TEMP ("platform-tools-" + [Guid]::NewGuid().ToString("N") + ".zip")
            try {
                [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
                Invoke-WebRequest -Uri $AdbZipUrl -OutFile $zip -UseBasicParsing
                $own = Join-Path $env:LOCALAPPDATA "benchlink"
                if (Test-Path "$own\platform-tools") { Remove-Item "$own\platform-tools" -Recurse -Force }  # left by an attempt that broke off
                # not Expand-Archive: Windows PowerShell started from PowerShell 7 may load the module of that one
                Add-Type -AssemblyName System.IO.Compression.FileSystem
                [IO.Compression.ZipFile]::ExtractToDirectory($zip, $own)
                return (Resolve-Path "$own\platform-tools\adb.exe").Path
            } catch {
                Write-Host "That did not work: $($_.Exception.Message)" -ForegroundColor Red
            } finally { Remove-Item $zip -Force -ErrorAction SilentlyContinue }
        }
    }
    Write-Host "adb (Android platform-tools) was not found." -ForegroundColor Red
    Write-Host "Download platform-tools for Windows from https://developer.android.com/tools/releases/platform-tools,"
    Write-Host "unzip it (e.g. to C:\platform-tools) and run this again, or pass -AdbPath <folder or adb.exe>."
    exit 2
}
# a pairing link is checked before anything is installed
if ($Config -match '/device/connect/pair' -and $Config -notmatch $LinkPattern) {
    Write-Host "The pairing link is incomplete: copy it again from the dashboard (in quotes)." -ForegroundColor Red
    exit 2
}
if ($Ask -and -not $Config) {
    Write-Host "Pairing link from the benchlink dashboard (Devices > + Add device > Phone, tablet, scope or PC > Copy link)."
    while ($true) {
        $Config = (Read-Answer "Paste it here, or press Enter to only install or update the app:").Trim('"', "'", " ")
        if (-not $Config -or $Config -match $LinkPattern) { break }
        Write-Host "That is not a whole pairing link: copy it again." -ForegroundColor Yellow
    }
}
$AdbExe = Find-Adb
"Using adb: $AdbExe"
$AdbArgs = @()
# not named "adb": PowerShell would call this function instead of the adb program (names ignore case)
function Invoke-Adb { & $AdbExe @AdbArgs @args; if ($LASTEXITCODE -ne 0) { throw "adb $args failed" } }

# Who answers *IDN? there (maker,model,serial,firmware)? $null if nobody does, or something else.
function Read-Idn([string]$Address, [int]$Port) {
    $tcp = New-Object Net.Sockets.TcpClient
    try {
        $tcp.Connect($Address, $Port)
        $stream = $tcp.GetStream()
        $stream.ReadTimeout = 3000
        $q = [Text.Encoding]::ASCII.GetBytes("*IDN?`n")
        $stream.Write($q, 0, $q.Length)
        $line = (New-Object IO.StreamReader($stream, [Text.Encoding]::ASCII)).ReadLine()
        if ($line -match '^([^,]+),([^,]+),[^,]*,[^,]*$') { return @{ Maker = $Matches[1].Trim(); Model = ($Matches[2] -replace '[^A-Za-z0-9 ._-]', '').Trim() } }
    } catch { } finally { $tcp.Close() }
    return $null
}

# The same for the instrument adb is connected to, through adb forward. Android's own ro.product.model can
# be that of the board inside (rk3399_rigol on an MHO934).
function Read-AdbIdn([string]$Of) {
    if ($Of) { $AdbArgs = @("-s", $Of) }  # what Invoke-Adb sees from here
    $port = 0
    try {
        $port = [int]((Invoke-Adb forward tcp:0 "tcp:$ScpiPort") -join "").Trim()
        return Read-Idn "127.0.0.1" $port
    } catch { } finally {
        if ($port) { try { Invoke-Adb forward --remove "tcp:$port" | Out-Null } catch { } }
    }
    return $null
}

# The other addresses in this computer's own networks: private ones only, at most 254 of each, no VPNs.
function Get-Neighbours {
    foreach ($nic in [Net.NetworkInformation.NetworkInterface]::GetAllNetworkInterfaces()) {
        if ("$($nic.OperationalStatus)" -ne "Up" -or "$($nic.NetworkInterfaceType)" -in "Loopback", "Tunnel", "Ppp") { continue }
        if ("$($nic.Name) $($nic.Description)" -match 'VPN|WireGuard|Tailscale|ZeroTier|\bTAP\b|AnyConnect|Cisco Secure|PANGP|GlobalProtect|Fortinet|Juniper|Pulse Secure|NordLynx|Wintun|Tunnel|Default Switch|\(WSL') { continue }
        foreach ($u in $nic.GetIPProperties().UnicastAddresses) {
            if ("$($u.Address)" -notmatch '^(10\.|192\.168\.|172\.(1[6-9]|2[0-9]|3[01])\.)') { continue }
            $own = $u.Address.GetAddressBytes(); $mask = $u.IPv4Mask.GetAddressBytes()[3]
            foreach ($i in 1..254) {
                $host_ = $i -band (255 - $mask)  # 0 is the network itself, all ones its broadcast address
                if ($i -ne $own[3] -and ($i -band $mask) -eq ($own[3] -band $mask) -and $host_ -ne 0 -and $host_ -ne (255 - $mask)) { "$($own[0]).$($own[1]).$($own[2]).$i" }
            }
        }
    }
}

# Those of the addresses where something listens at this port.
function Get-Listening([string[]]$Addresses, [int]$Port, [int]$WaitMs) {
    $tries = @(foreach ($a in $Addresses) {
        $c = New-Object Net.Sockets.TcpClient
        New-Object PSObject -Property @{ Address = $a; Client = $c; Task = $c.ConnectAsync([Net.IPAddress]::Parse($a), $Port) }
    })
    if (-not $tries) { return }
    # throws when one is refused, which most are
    try { [void][Threading.Tasks.Task]::WaitAll([Threading.Tasks.Task[]]@($tries | ForEach-Object { $_.Task }), $WaitMs) } catch { }
    foreach ($t in $tries) { if ("$($t.Task.Status)" -eq "RanToCompletion") { $t.Address }; $t.Client.Close() }
}

# The scopes the app can go on: at the USB port, and in the network. ADB is only asked whether it listens.
function Find-Scopes {
    $addresses = @(Get-Neighbours | Select-Object -Unique)
    $nets = @($addresses | ForEach-Object { $_ -replace '\.\d+$', '.x' } | Select-Object -Unique)
    if ($nets) { Write-Host "Looking for scopes in this computer's network ($($nets -join ', ')) ..." }
    $network = @(foreach ($a in @(Get-Listening $addresses $ScpiPort 2500)) {
        $idn = Read-Idn $a $ScpiPort
        if (-not $idn -or $idn.Maker -notmatch 'RIGOL') { continue }
        $adb = [bool]@(Get-Listening @($a) $AdbPort 2500)
        New-Object PSObject -Property @{ Serial = "${a}:$AdbPort"; Model = $idn.Model; Where = "at $a"; Adb = $adb }
    })
    foreach ($line in @(& $AdbExe devices)) {
        if ($line -notmatch '^(\S+)\s+device$') { continue }
        $s = $Matches[1]
        if ($s -match ':\d+$') { continue }  # over the network: found above, or typed in
        $idn = Read-AdbIdn $s
        if ($idn -and $idn.Maker -match 'RIGOL') { New-Object PSObject -Property @{ Serial = $s; Model = $idn.Model; Where = "at the USB port"; Adb = $true } }
    }
    $network
}

# A name or address without a port gets ADB's, unless it is the serial of something adb knows.
function Add-Port([string]$To) {
    if ($To -like "*:*" -or @(& $AdbExe devices | ForEach-Object { ($_ -split "\t")[0] }) -contains $To) { return $To }
    return "${To}:$AdbPort"
}

function Read-Address {
    while ($true) {
        $answer = Read-Answer "The scope's address, e.g. 192.0.2.10 (Enter: stop):"
        if (-not $answer) { exit 1 }
        if ($answer -match '^[A-Za-z0-9._-]+(:\d+)?$') { return Add-Port $answer }
    }
}

function Select-Scope {
    if (@(& $AdbExe devices) -match '^[^:]+\sunauthorized') {
        [void](Read-Answer "An instrument at the USB port has not allowed this computer yet: allow it on its screen, then press Enter.")
    }
    $all = @(Find-Scopes)
    foreach ($s in @($all | Where-Object { -not $_.Adb -and $_.Model -match '^[DM]HO' })) {
        Write-Host "RIGOL $($s.Model) $($s.Where): its ADB is switched off. Switch it on in the scope's settings and start this again." -ForegroundColor Yellow
    }
    $found = @($all | Where-Object { $_.Adb })
    if (-not $found) {
        Write-Host "No scope found that the app can be installed on. Is it on, in the same network, and its ADB switched on?"
        return Read-Address
    }
    Write-Host "Found:"
    for ($i = 0; $i -lt $found.Count; $i++) {
        $note = ""; if ($found[$i].Model -notmatch '^MHO9') { $note = " (benchlink was not tried on this model)" }
        Write-Host "  $($i + 1)) RIGOL $($found[$i].Model) $($found[$i].Where)$note"
    }
    if ($found.Count -eq 1) {
        if (Read-YesNo "Use this one?" ($found[0].Model -match '^MHO9')) { return $found[0].Serial }
        return Read-Address
    }
    while ($true) {
        $answer = Read-Answer "Which one (1-$($found.Count), or an address)?"
        if ($answer -match '^\d{1,3}$') { if ([int]$answer -ge 1 -and [int]$answer -le $found.Count) { return $found[[int]$answer - 1].Serial } }
        elseif ($answer -match '^[A-Za-z0-9._-]{4,}(:\d+)?$') { return Add-Port $answer }
    }
}

if ($Ask) {
    $Serial = Select-Scope
    if ($Config -match $LinkPattern) {
        if (-not $RemoteScreen) { $RemoteScreen = Read-YesNo "Show and operate the scope's screen in the dashboard?" $false }
        if (-not $ArbUpload) { $ArbUpload = Read-YesNo "Let benchlink store new waveforms for the generator on the scope?" $false }
    }
}
if ($Serial -like "*.*") { $Serial = Add-Port $Serial }
if ($Serial -like "*:*") { "Connecting to $Serial ..."; & $AdbExe connect $Serial }
if ($Serial) { $AdbArgs = @("-s", $Serial) }
# not "adb wait-for-device": it waits forever when the instrument cannot be reached
$ready = $false
for ($i = 0; $i -lt 30 -and -not $ready; $i++) {
    $state = ""  # Windows PowerShell 5.1 throws when adb writes an error here
    try { $state = (& $AdbExe @AdbArgs get-state 2>$null) -join "" } catch { }
    if ($state.Trim() -eq "device") { $ready = $true } else { Start-Sleep -Seconds 1 }
}
if (-not $ready) {
    Write-Host "The instrument does not answer over ADB: check that ADB is switched on in its settings, that this" -ForegroundColor Red
    Write-Host "computer may use it (allow the prompt on its screen, if one appears), and the address." -ForegroundColor Red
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

# joined: some versions of adb end a line with one \r too many, which makes it two
$release = ((Invoke-Adb shell getprop ro.build.version.release) -join "").Trim()
$sdk = ((Invoke-Adb shell getprop ro.build.version.sdk) -join "").Trim()
"Android $release (API $sdk)"

# Is this script the one of the current release? An old copy (e.g. because the browser saved the new one as
# "... (1).ps1") would go on without a word. Only a hint: nothing is said if it cannot be found out.
function Test-Outdated {
    if (-not $PSCommandPath) { return $false }  # started straight from the release, without a file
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

# A pairing link: this computer pairs the scope (benchlink creates it and its key) and writes its
# configuration: the app on the scope itself (rigol_mho at 127.0.0.1), with the switches given here.
$PairedConfig = $null
if ($Config -match '^https?://[^#]+/device/connect/pair#([A-Za-z0-9_-]{22})$') {
    $token = $Matches[1]
    $pairUrl = $Config.Split("#")[0]
    if (-not $Name) { $idn = Read-AdbIdn; if ($idn) { $Name = $idn.Model } }
    if (-not $Name) {
        $Name = ((Invoke-Adb shell getprop ro.product.model) -join "").Trim()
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
}
