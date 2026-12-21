#!/bin/sh
# Installs and configures the benchlink app on an Android instrument over ADB
# (docs/ANDROID_AGENT.md, "Setup without a touchscreen"). Linux and macOS.
#
#   ./benchlink-android-setup.sh [-s SERIAL|HOST:PORT] [-a benchlink-agent.apk] [benchlink-<id>.toml]
#
#   -s   the instrument: an ADB serial, or HOST:PORT for ADB over the network (adb connect)
#   -a   the APK; default: download the latest release from GitHub
#   benchlink-<id>.toml   the device file from the dashboard (Devices > + Add device, or the device >
#                Manage > New key; type "Rigol MHO900 oscilloscope, benchlink app on the scope itself",
#                then Download configuration file);
#                without it, the app is installed or updated and keeps its settings
#
# Other commands:  ./benchlink-android-setup.sh [-s ...] status|start|stop|restart|uninstall
set -eu

PKG=io.github.angeeinstein.benchlink
RECEIVER="$PKG/.app.ConfigReceiver"
APK_URL=https://github.com/angeeinstein/benchlink/releases/download/android-latest/benchlink-agent.apk
SERIAL="" APK="" CMD="" CONFIG=""

while [ $# -gt 0 ]; do
  case "$1" in
    -s) SERIAL="$2"; shift 2 ;;
    -a) APK="$2"; shift 2 ;;
    -h|--help) sed -n '2,14p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    status|start|stop|restart|uninstall) CMD="$1"; shift ;;
    *) CONFIG="$1"; shift ;;
  esac
done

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

if [ -z "$APK" ]; then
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

if [ -n "$CONFIG" ]; then
  [ -f "$CONFIG" ] || { echo "no such file: $CONFIG" >&2; exit 2; }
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
