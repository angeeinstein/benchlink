#!/bin/sh
# Installs and configures the benchlink app on an Android instrument over ADB
# (docs/ANDROID_AGENT.md, "Setup without a touchscreen"). Linux and macOS.
#
#   ./benchlink-android-setup.sh [PAIRING-LINK]
#        looks for the scope in this computer's network and asks for what is missing
#   ./benchlink-android-setup.sh -s SERIAL|HOST[:PORT] [-a benchlink-agent.apk] [-n NAME]
#                                [--remote-screen] [--arb-upload] PAIRING-LINK | benchlink-<id>.toml
#        asks nothing
#
#   -s   the instrument: an ADB serial, or its address for ADB over the network (port 55555 if none is given)
#   -a   the APK; default: download the latest release from GitHub
#   PAIRING-LINK   https://<benchlink>/device/connect/pair#... from the dashboard (Devices >
#                + Add device > Phone, tablet, scope or PC > Copy link), in quotes: this computer pairs
#                the scope with it and hands the result to the app (docs/DEVICE_MODEL.md)
#   -n   the scope's name in benchlink with a pairing link (default: its model as the scope
#        itself answers *IDN?, e.g. MHO934)
#   --remote-screen   with a pairing link: its screen in the dashboard (docs/SETUP.md section 10)
#   --arb-upload      with a pairing link: upload_arb may write new waveform files (docs/ANDROID_AGENT.md)
#   benchlink-<id>.toml   instead of a link: a whole configuration file (for development)
#   without either, the app is installed or updated and keeps its settings
#
# Other commands:  ./benchlink-android-setup.sh [-s ...] status|start|stop|restart|uninstall
set -eu
# in one function, so that a download that breaks off does nothing at all
main() {

PKG=io.github.angeeinstein.benchlink
RECEIVER="$PKG/.app.ConfigReceiver"
RELEASE_URL=https://github.com/angeeinstein/benchlink/releases/download/android-latest
APK_URL=$RELEASE_URL/benchlink-agent.apk
ADB_ZIP_URL=https://dl.google.com/android/repository/platform-tools-latest
ADB_HOME=${XDG_DATA_HOME:-${HOME:-/tmp}/.local/share}/benchlink
SCPI_PORT=5555  # of a Rigol scope
ADB_PORT=55555  # of the same scope, once ADB is switched on there
SERIAL="" APK="" CMD="" CONFIG="" LINK="" NAME="" REMOTE_SCREEN="" ARB_UPLOAD=""

while [ $# -gt 0 ]; do
  case "$1" in
    -s) SERIAL="$2"; shift 2 ;;
    -a) APK="$2"; shift 2 ;;
    -n) NAME="$2"; shift 2 ;;
    --remote-screen) REMOTE_SCREEN=1; shift ;;
    --arb-upload) ARB_UPLOAD=1; shift ;;
    -h|--help) sed -n '2,/^set -eu/p' "$0" | sed '$d; s/^# \{0,1\}//'; exit 0 ;;
    status|start|stop|restart|uninstall) CMD="$1"; shift ;;
    *://*/device/connect/pair#*) LINK="$1"; shift ;;
    *) CONFIG="$1"; shift ;;
  esac
done

TMP=$(mktemp -d "${TMPDIR:-/tmp}/benchlink-setup.XXXXXX")
trap 'rm -rf "$TMP"' EXIT
trap 'exit 130' INT # some shells skip the line above when a signal ends them
trap 'exit 143' TERM HUP

ASK=""
if [ -t 0 ] && [ -z "$SERIAL" ] && [ -z "$CMD" ]; then ASK=1; fi

question() { # its answer is in ANSWER
  printf '%s ' "$1" >&2
  read -r ANSWER || { echo >&2; exit 1; }
}
yes_no() { # question, default y or n
  if [ "$2" = y ]; then keys="[Y/n]"; else keys="[y/N]"; fi
  while :; do
    question "$1 $keys"
    case "${ANSWER:-$2}" in y|Y|yes|Yes|j|J|ja|Ja) return 0 ;; n|N|no|No|nein|Nein) return 1 ;; esac
  done
}

# a pairing link is checked before anything is installed
check_link() {
  TOKEN=${LINK#*#}
  PAIR_URL=${LINK%%#*}
  case "$TOKEN" in *[!A-Za-z0-9_-]*|"") TOKEN="" ;; esac
  case "$LINK" in http://*/device/connect/pair#*|https://*/device/connect/pair#*) ;; *) TOKEN="" ;; esac
  [ ${#TOKEN} -eq 22 ]
}
if [ -n "$LINK" ]; then
  check_link || { echo "The pairing link is incomplete: copy it again from the dashboard." >&2; exit 2; }
elif [ -n "$ASK" ] && [ -z "$CONFIG" ]; then
  echo "Pairing link from the benchlink dashboard (Devices > + Add device > Phone, tablet, scope or PC > Copy link)." >&2
  while :; do
    question "Paste it here, or press Enter to only install or update the app:"
    LINK=$(printf '%s' "$ANSWER" | tr -d "\"' ")
    if [ -z "$LINK" ] || check_link; then break; fi
    echo "That is not a whole pairing link: copy it again." >&2
  done
fi

# so is a configuration file (an empty one would never reach the app, which the update stops)
if [ -n "$CONFIG" ]; then
  [ -f "$CONFIG" ] || { echo "no such file: $CONFIG" >&2; exit 2; }
  [ -s "$CONFIG" ] || { echo "the configuration is empty: $CONFIG (nothing was changed)" >&2; exit 2; }
fi

# adb: on PATH, fetched by this script before, or in the Android SDK
for d in "$ADB_HOME" "${HOME:-/tmp}/Library/Android/sdk" "${HOME:-/tmp}/Android/Sdk"; do
  if ! command -v adb >/dev/null 2>&1 && [ -x "$d/platform-tools/adb" ]; then PATH="$d/platform-tools:$PATH"; fi
done
fetch_adb() {
  case "$(uname -s) $(uname -m)" in
    Darwin*) zip=$ADB_ZIP_URL-darwin.zip ;;
    "Linux x86_64") zip=$ADB_ZIP_URL-linux.zip ;;
    *) return 0 ;; # Google has none for it (e.g. a Raspberry Pi)
  esac
  command -v unzip >/dev/null 2>&1 || return 0
  echo "This needs adb, Google's tool for Android devices (platform-tools), and it was not found here." >&2
  echo "Its terms: https://developer.android.com/studio/terms" >&2
  yes_no "Download it from Google now (about 8 MB, to $ADB_HOME)?" y || return 0
  mkdir -p "$ADB_HOME"
  if command -v curl >/dev/null 2>&1; then curl -fL -o "$ADB_HOME/adb.zip" "$zip" || true; else wget -O "$ADB_HOME/adb.zip" "$zip" || true; fi
  unzip -qo "$ADB_HOME/adb.zip" -d "$ADB_HOME" || true
  rm -f "$ADB_HOME/adb.zip"
  PATH="$ADB_HOME/platform-tools:$PATH"
}
if ! command -v adb >/dev/null 2>&1 && [ -n "$ASK" ]; then fetch_adb; fi
command -v adb >/dev/null 2>&1 || { echo "adb not found: install Android platform-tools first (e.g. the package adb, or android-platform-tools with Homebrew)" >&2; exit 2; }

# Maker and model, as "RIGOL TECHNOLOGIES|MHO934", from an answer to *IDN? (maker,model,serial,firmware)
idn_of() { LC_ALL=C tr -d '\r' | LC_ALL=C sed -n 's/^\([^,|]\{1,\}\),\([^,|]\{1,\}\),[^,]*,[^,]*$/\1|\2/p' | head -n 1 | LC_ALL=C tr -cd 'A-Za-z0-9 ._|-'; }

# The same from the instrument $ADB is connected to. Android's own ro.product.model can be that of the
# board inside (rk3399_rigol on an MHO934). Asked on the scope if it has nc, else from here through adb
# forward; nothing if neither works, or if something else answers at that port.
adb_idn() {
  # nc would wait as long as the scope keeps the connection open, so it is ended after 2 s
  # shellcheck disable=SC2016 # for the shell that runs it, on the scope or here
  ask='{ echo "*IDN?"; sleep 2; } | $N 127.0.0.1 $P 2>/dev/null & p=$!; sleep 2; kill $p 2>/dev/null'
  # shellcheck disable=SC2016 # $N is for the shell on the scope
  idn=$($ADB shell "P=$SCPI_PORT; "'N=nc; command -v nc >/dev/null || N="toybox nc"; '"$ask" 2>/dev/null </dev/null | idn_of)
  if [ -z "$idn" ] && command -v nc >/dev/null 2>&1; then
    port=$($ADB forward tcp:0 tcp:"$SCPI_PORT" 2>/dev/null | tr -cd '0-9')
    if [ -n "$port" ]; then
      idn=$(N=nc P="$port" sh -c "$ask" 2>/dev/null </dev/null | idn_of)
      $ADB forward --remove "tcp:$port" >/dev/null 2>&1 || true
    fi
  fi
  printf '%s' "$idn"
}

# This computer's own addresses, each with the last number of its network mask; no VPNs or containers
own_addresses() {
  if command -v ip >/dev/null 2>&1; then
    ip -4 -o addr show up 2>/dev/null | awk '$2 !~ /^(lo|tun|tap|wg|ppp|docker|br-|veth|virbr|tailscale|zt|nordlynx|cscotun|gpd|ipsec)|vpn/ && $5 != "peer" {
      type = 1; getline type < ("/sys/class/net/" $2 "/type"); if (type != 1) next # not Ethernet or Wi-Fi
      split($4, a, "/"); print a[1], (a[2] >= 24 ? 256 - 2 ^ (32 - a[2]) : 0) }'
  elif command -v ifconfig >/dev/null 2>&1; then
    ifconfig 2>/dev/null | awk '/^[a-z]/ { dev = $1 }
      $1 == "inet" && $3 == "netmask" && dev !~ /^(lo|utun|tun|tap|ppp|bridge|vmenet)/ {
        h = tolower(substr($4, 9, 2)); d = "0123456789abcdef"
        print $2, 16 * (index(d, substr(h, 1, 1)) - 1) + index(d, substr(h, 2, 1)) - 1 }'
  fi
}
# The other addresses in those networks: private ones only, at most 254 of each
neighbours() {
  own_addresses | awk '{ split($1, a, "."); size = 256 - $2; from = int(a[4] / size) * size
    if (a[1] == 10 || (a[1] == 192 && a[2] == 168) || (a[1] == 172 && a[2] >= 16 && a[2] <= 31))
      for (i = from + 1; i < from + size - 1; i++) if (i != a[4]) print a[1] "." a[2] "." a[3] "." i }' | sort -u
}

# The Rigol scopes at the USB port and in the network, one a line: SERIAL|MODEL|where|ADB (y or n).
# ADB is only asked whether it listens.
find_scopes() {
  adb devices | sed -n 's/^\([^[:space:]]*\)[[:space:]]*device[[:space:]]*$/\1/p' | while read -r s; do
    case "$s" in *:*) continue ;; esac # over the network: found below, or typed in
    idn=$(ADB="adb -s $s"; adb_idn)
    case "$idn" in RIGOL*) echo "$s|${idn#*|}|at the USB port|y" ;; esac
  done
  command -v nc >/dev/null 2>&1 || { echo "Without the program nc (netcat) the network cannot be searched: install it, or type the address." >&2; return 0; }
  addresses=$(neighbours)
  [ -n "$addresses" ] || return 0
  echo "Looking for scopes in this computer's network ($(printf '%s\n' "$addresses" | sed 's/[0-9]*$/x/' | sort -u | tr '\n' ' ' | sed 's/ $//')) ..." >&2
  dir=$TMP/search
  mkdir "$dir"
  (
    pids=""
    for h in $addresses; do
      { echo "*IDN?"; sleep 3; } | nc -w 3 "$h" "$SCPI_PORT" > "$dir/$h" &
      pids="$pids $!"
    done
    sleep 4
    # shellcheck disable=SC2086 # several
    kill $pids
    wait
  ) >/dev/null 2>&1 </dev/null || true
  for h in $addresses; do
    [ -s "$dir/$h" ] || continue
    idn=$(idn_of < "$dir/$h")
    case "$idn" in RIGOL*) ;; *) continue ;; esac
    if nc -z -w 3 "$h" "$ADB_PORT" >/dev/null 2>&1 </dev/null; then on=y; else on=n; fi
    echo "$h:$ADB_PORT|${idn#*|}|at $h|$on"
  done
}

with_port() { # a name or address without a port, unless it is the serial of something adb knows
  case "$SERIAL" in *:*) return 0 ;; esac
  adb devices | cut -f1 | grep -qxF -e "$SERIAL" || SERIAL="$SERIAL:$ADB_PORT"
}
ask_address() {
  while :; do
    question "The scope's address, e.g. 192.0.2.10 (Enter: stop):"
    case "$ANSWER" in "") exit 1 ;; *[!A-Za-z0-9._:-]*) ;; *) SERIAL=$ANSWER; with_port; return 0 ;; esac
  done
}
choose_scope() { # its serial is in SERIAL
  if adb devices | grep -q '^[^:]*[[:space:]]unauthorized'; then
    question "An instrument at the USB port has not allowed this computer yet: allow it on its screen, then press Enter."
  fi
  all=$(find_scopes)
  printf '%s\n' "$all" | sed -n "s/^[^|]*|\([DM]HO[^|]*\)|\([^|]*\)|n\$/RIGOL \1 \2: its ADB is switched off. Switch it on in the scope's settings and start this again./p" >&2
  found=$(printf '%s\n' "$all" | grep '|y$' || true)
  if [ -z "$found" ]; then
    echo "No scope found that the app can be installed on. Is it on, in the same network, and its ADB switched on?" >&2
    ask_address; return 0
  fi
  count=$(printf '%s\n' "$found" | wc -l | tr -d ' ')
  echo "Found:" >&2
  printf '%s\n' "$found" | awk -F'|' '{ print "  " NR ") RIGOL " $2 " " $3 ($2 ~ /^MHO9/ ? "" : " (benchlink was not tried on this model)") }' >&2
  if [ "$count" -eq 1 ]; then
    case "$found" in *"|MHO9"*) d=y ;; *) d=n ;; esac
    if yes_no "Use this one?" "$d"; then SERIAL=${found%%|*}; else ask_address; fi
    return 0
  fi
  while :; do
    question "Which one (1-$count, or an address)?"
    case "$ANSWER" in
      ""|[!0-9]|[!0-9]?|[!0-9]??) ;; # not an address: a stray y, no or yes
      *[!0-9]*) case "$ANSWER" in *[!A-Za-z0-9._:-]*) ;; *) SERIAL=$ANSWER; with_port; return 0 ;; esac ;;
      *) SERIAL=$(printf '%s\n' "$found" | sed -n "${ANSWER}p" 2>/dev/null | cut -d'|' -f1); [ -z "$SERIAL" ] || return 0 ;;
    esac
  done
}

if [ -n "$ASK" ]; then
  choose_scope
  if [ -n "$LINK" ]; then
    if [ -z "$REMOTE_SCREEN" ] && yes_no "Show and operate the scope's screen in the dashboard?" n; then REMOTE_SCREEN=1; fi
    if [ -z "$ARB_UPLOAD" ] && yes_no "Let benchlink store new waveforms for the generator on the scope?" n; then ARB_UPLOAD=1; fi
  fi
fi
case "$SERIAL" in *.*) with_port ;; esac
case "$SERIAL" in *:*) echo "Connecting to $SERIAL ..."; adb connect "$SERIAL" || true ;; esac
ADB="adb"; [ -n "$SERIAL" ] && ADB="adb -s $SERIAL"
# not "adb wait-for-device": it waits forever when the instrument cannot be reached
i=0
until [ "$($ADB get-state 2>/dev/null | tr -d '\r')" = "device" ]; do
  i=$((i + 1))
  if [ "$i" -gt 30 ]; then
    echo "The instrument does not answer over ADB: check that ADB is switched on in its settings, that this" >&2
    echo "computer may use it (allow the prompt on its screen, if one appears), and the address." >&2
    exit 3
  fi
  sleep 1
done

# A broadcast only the ADB shell may send (the receiver requires android.permission.DUMP).
# -f 0x20 (FLAG_INCLUDE_STOPPED_PACKAGES): reaches the app even before it was ever started.
broadcast() {
  out=$($ADB shell am broadcast -f 0x20 -n "$RECEIVER" "$@" | tr -d '\r')
  # "Broadcast completed: result=-1, data="ok: ..."" ; -1 is OK
  printf '%s\n' "$out" | sed -n 's/^Broadcast completed: result=\(-\{0,1\}[0-9]*\), data="\(.*\)/\2/p' | sed 's/"$//'
  printf '%s\n' "$out" | grep -q 'result=-1' 
}

case "$CMD" in
  status|start|stop|restart)
    $ADB shell am broadcast -f 0x20 -n "$RECEIVER" --es command "$CMD" | tr -d '\r' | sed -n '/^Broadcast completed/,$p' | sed 's/^Broadcast completed: result=-\{0,1\}[0-9]*, data="//; s/"$//'
    exit 0 ;;
  uninstall)
    $ADB uninstall "$PKG"; exit $? ;;
esac

echo "Android $($ADB shell getprop ro.build.version.release | tr -d '\r') (API $($ADB shell getprop ro.build.version.sdk | tr -d '\r'))"

# Is this script the one of the current release? An old copy would go on without a word. Only a hint:
# nothing is said if it cannot be found out.
outdated() {
  [ -f "$0" ] || return 1 # started straight from the release, without a file
  url=$RELEASE_URL/benchlink-android-setup.sh
  if command -v curl >/dev/null 2>&1; then current=$(curl -fsSL -m 15 "$url" 2>/dev/null | tr -d '\r')
  else current=$(wget -q -T 15 -O - "$url" 2>/dev/null | tr -d '\r'); fi
  case "$current" in *ConfigReceiver*) [ "$current" != "$(tr -d '\r' < "$0")" ] ;; *) return 1 ;; esac
}

if [ -z "$APK" ]; then
  if outdated; then
    echo "Note: this setup script is not the current one: $0" >&2
    echo "It goes on, but replace it before the next time:" >&2
    echo "https://github.com/angeeinstein/benchlink/releases/tag/android-latest" >&2
  fi
  APK=$TMP/benchlink-agent.apk
  echo "Downloading $APK_URL"
  if command -v curl >/dev/null 2>&1; then curl -fL -o "$APK" "$APK_URL"; else wget -O "$APK" "$APK_URL"; fi
fi
echo "Installing $APK"
# "adb install" can hang (seen on emulators): bounded where "timeout" exists, and tried once more
if command -v timeout >/dev/null 2>&1; then
  # adb with the instrument's serial, as separate quoted arguments for timeout
  if [ -n "$SERIAL" ]; then set -- -s "$SERIAL"; else set --; fi
  if ! timeout 120 adb "$@" install -r "$APK"; then
    echo "The install did not finish (or failed); trying once more..." >&2
    sleep 3
    timeout 120 adb "$@" install -r "$APK"
  fi
else
  $ADB install -r "$APK"
fi

# Android 12+ lets an app start its service from the background (this script's hand-over, the
# watchdog, a restart) only when battery optimization is off for it: as the owner would switch it off
# in Android's settings (Apps, benchlink, Battery, Unrestricted). Older Android needs nothing.
API=$($ADB shell getprop ro.build.version.sdk | tr -d '\r')
if [ "${API:-0}" -ge 31 ] 2>/dev/null; then
  echo "Android 12+: battery optimization off for benchlink (so it can run in the background)"
  $ADB shell dumpsys deviceidle whitelist +"$PKG" >/dev/null || echo "  could not: switch it off in Android's settings (Apps, benchlink, Battery)" >&2
fi

# A pairing link: this computer pairs the scope (benchlink creates it and its key) and writes its
# configuration: the app on the scope itself (rigol_mho at 127.0.0.1), with the switches given here.
if [ -n "$LINK" ]; then
  [ -n "$NAME" ] || { NAME=$(adb_idn); NAME=$(printf '%s' "${NAME#*|}" | sed 's/^ *//; s/ *$//'); }
  BY_ANDROID=""
  [ -n "$NAME" ] || { NAME=$($ADB shell getprop ro.product.model | tr -d '\r'); BY_ANDROID=1; }
  NAME=$(printf '%s' "${NAME:-scope}" | tr -cd 'A-Za-z0-9 ._-' | cut -c1-60)
  if [ -n "$BY_ANDROID" ]; then
    echo "Note: the scope did not say which model it is, so it is named \"$NAME\" after its Android." >&2
    echo "Another name: in the dashboard under Manage device (or pair with -n)." >&2
  fi
  echo "Pairing with ${PAIR_URL%/device/connect/pair} as \"$NAME\""
  BODY=$(printf '{"token":"%s","name":"%s","label":""}' "$TOKEN" "$NAME")
  if command -v curl >/dev/null 2>&1; then
    RESP=$(curl -sS -X POST -H 'Content-Type: application/json' --data "$BODY" "$PAIR_URL" || true)
  else
    RESP=$(wget -qO- --header='Content-Type: application/json' --post-data="$BODY" --content-on-error "$PAIR_URL" || true)
  fi
  ID=$(printf '%s' "$RESP" | sed -n 's/.*"device_id":"\([a-z0-9_-]*\)".*/\1/p')
  KEY=$(printf '%s' "$RESP" | sed -n 's/.*"key":"\([A-Za-z0-9_.-]*\)".*/\1/p')
  HUB=$(printf '%s' "$RESP" | sed -n 's/.*"hub_url":"\(wss*:\/\/[^"]*\)".*/\1/p')
  if [ -z "$ID" ] || [ -z "$KEY" ] || [ -z "$HUB" ]; then
    WHY=$(printf '%s' "$RESP" | sed -n 's/.*"error":"\([^"]*\)".*/\1/p')
    echo "Not paired: ${WHY:-no answer from benchlink ($PAIR_URL)}" >&2
    exit 1
  fi
  echo "Paired: the scope is $ID in benchlink"
  CONFIG=$TMP/config.toml
  : > "$CONFIG"
  chmod 600 "$CONFIG"
  {
    printf '# benchlink app on the scope itself, paired by benchlink-android-setup.sh\n[hub]\nurl = "%s"\n\n' "$HUB"
    printf '[[device]]\nid = "%s"\ndriver = "rigol_mho"\nkey = "%s"\nhost = "127.0.0.1"\nport = 5555\n' "$ID" "$KEY"
    [ -n "$REMOTE_SCREEN" ] && printf 'remote_screen = true\n'
    [ -n "$ARB_UPLOAD" ] && printf 'arb_upload = true\n'
    true
  } > "$CONFIG"
fi

if [ -n "$CONFIG" ]; then
  B64=$(base64 < "$CONFIG" | tr -d '\n\r')
  echo "Handing over $CONFIG"
  if ! broadcast --es config "$B64"; then echo "The app did not accept the configuration (see above)." >&2; exit 1; fi
else
  broadcast --es command start >/dev/null 2>&1 || true
fi

echo "Waiting for the connection..."
sleep 8
$ADB shell am broadcast -f 0x20 -n "$RECEIVER" --es command status | tr -d '\r' | sed -n '/^Broadcast completed/,$p' | sed 's/^Broadcast completed: result=-\{0,1\}[0-9]*, data="//; s/"$//'
echo
echo "Done. The device card in the dashboard shows it online once it is connected."
}
main "$@"
