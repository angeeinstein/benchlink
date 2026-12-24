#!/bin/sh
# Installs and configures the benchlink app on an Android instrument over ADB
# (docs/ANDROID_AGENT.md, "Setup without a touchscreen"). Linux and macOS.
#
#   ./benchlink-android-setup.sh [-s SERIAL|HOST:PORT] [-a benchlink-agent.apk] [-n NAME]
#                                [--remote-screen] [--arb-upload] PAIRING-LINK | benchlink-<id>.toml
#
#   -s   the instrument: an ADB serial, or HOST:PORT for ADB over the network (adb connect)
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

PKG=io.github.angeeinstein.benchlink
RECEIVER="$PKG/.app.ConfigReceiver"
RELEASE_URL=https://github.com/angeeinstein/benchlink/releases/download/android-latest
APK_URL=$RELEASE_URL/benchlink-agent.apk
SERIAL="" APK="" CMD="" CONFIG="" LINK="" NAME="" REMOTE_SCREEN="" ARB_UPLOAD=""

while [ $# -gt 0 ]; do
  case "$1" in
    -s) SERIAL="$2"; shift 2 ;;
    -a) APK="$2"; shift 2 ;;
    -n) NAME="$2"; shift 2 ;;
    --remote-screen) REMOTE_SCREEN=1; shift ;;
    --arb-upload) ARB_UPLOAD=1; shift ;;
    -h|--help) sed -n '2,23p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    status|start|stop|restart|uninstall) CMD="$1"; shift ;;
    *://*/device/connect/pair#*) LINK="$1"; shift ;;
    *) CONFIG="$1"; shift ;;
  esac
done

# a pairing link is checked before anything is installed
if [ -n "$LINK" ]; then
  TOKEN=${LINK#*#}
  PAIR_URL=${LINK%%#*}
  case "$TOKEN" in *[!A-Za-z0-9_-]*|"") TOKEN="" ;; esac
  [ ${#TOKEN} -eq 22 ] || { echo "The pairing link is incomplete: copy it again from the dashboard." >&2; exit 2; }
fi

# so is a configuration file (an empty one would never reach the app, which the update stops)
if [ -n "$CONFIG" ]; then
  [ -f "$CONFIG" ] || { echo "no such file: $CONFIG" >&2; exit 2; }
  [ -s "$CONFIG" ] || { echo "the configuration is empty: $CONFIG (nothing was changed)" >&2; exit 2; }
fi

command -v adb >/dev/null 2>&1 || { echo "adb not found: install Android platform-tools first" >&2; exit 2; }
case "$SERIAL" in *:*) echo "Connecting to $SERIAL ..."; adb connect "$SERIAL" || true ;; esac
ADB="adb"; [ -n "$SERIAL" ] && ADB="adb -s $SERIAL"
# not "adb wait-for-device": it waits forever when the instrument cannot be reached
i=0
until [ "$($ADB get-state 2>/dev/null | tr -d '\r')" = "device" ]; do
  i=$((i + 1))
  if [ "$i" -gt 30 ]; then
    echo "The instrument does not answer over ADB: check that ADB is switched on in its settings, that this" >&2
    echo "computer may use it (allow the prompt on its screen, if one appears), and the address (adb connect <ip>:5555)." >&2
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
  APK=$(mktemp "${TMPDIR:-/tmp}/benchlink-agent.XXXXXX.apk")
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

# The model as the scope answers *IDN? (maker,model,serial,firmware). Android's own ro.product.model can
# be that of the board inside (rk3399_rigol on an MHO934). Asked on the scope if it has nc, else from
# here through adb forward; nothing if neither works, or if something else answers at that port.
idn_model() {
  # nc would wait as long as the scope keeps the connection open, so it is ended after 2 s
  # shellcheck disable=SC2016 # for the shell that runs it, on the scope or here
  ask='{ echo "*IDN?"; sleep 2; } | $N 127.0.0.1 $P 2>/dev/null & p=$!; sleep 2; kill $p 2>/dev/null'
  field2() { tr -d '\r' | sed -n 's/^[^,]\{1,\},\([^,]\{1,\}\),[^,]*,[^,]*$/\1/p' | head -n 1 | tr -cd 'A-Za-z0-9 ._-' | sed 's/^ *//; s/ *$//'; }
  # shellcheck disable=SC2016 # $N and $P are for the shell on the scope
  model=$($ADB shell 'N=nc; P=5555; command -v nc >/dev/null || N="toybox nc"; '"$ask" 2>/dev/null </dev/null | field2)
  if [ -z "$model" ] && command -v nc >/dev/null 2>&1; then
    port=$($ADB forward tcp:0 tcp:5555 2>/dev/null | tr -cd '0-9')
    if [ -n "$port" ]; then
      model=$(N=nc P="$port" sh -c "$ask" 2>/dev/null </dev/null | field2)
      $ADB forward --remove "tcp:$port" >/dev/null 2>&1 || true
    fi
  fi
  printf '%s' "$model"
}

# A pairing link: this computer pairs the scope (benchlink creates it and its key) and writes its
# configuration: the app on the scope itself (rigol_mho at 127.0.0.1), with the switches given here.
if [ -n "$LINK" ]; then
  [ -n "$NAME" ] || NAME=$(idn_model)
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
  CONFIG=$(mktemp "${TMPDIR:-/tmp}/benchlink-config.XXXXXX")
  trap 'rm -f "$CONFIG"' EXIT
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
