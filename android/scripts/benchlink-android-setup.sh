#!/bin/sh
# Installs and configures the benchlink app on an Android instrument over ADB
# (docs/ANDROID_AGENT.md, "Setup without a touchscreen"). Linux and macOS.
#
#   ./benchlink-android-setup.sh [-s SERIAL|HOST:PORT] [-a benchlink-agent.apk] [benchlink-<id>.toml]
#
#   -s   the instrument: an ADB serial, or HOST:PORT for ADB over the network (adb connect)
#   -a   the APK; default: download the latest release from GitHub
#   benchlink-<id>.toml   the device file from the dashboard (Devices > the device > new key >
#                Download agent config, type "Rigol MHO900, benchlink app on the scope itself");
#                without it, the app is installed or updated and keeps its settings
#
# Other commands:  ./benchlink-android-setup.sh [-s ...] status|start|stop|uninstall
set -eu

PKG=io.github.angeeinstein.benchlink
RECEIVER="$PKG/.app.ConfigReceiver"
APK_URL=https://github.com/angeeinstein/benchlink/releases/download/android-latest/benchlink-agent.apk
SERIAL="" APK="" CMD="" CONFIG=""

while [ $# -gt 0 ]; do
  case "$1" in
    -s) SERIAL="$2"; shift 2 ;;
    -a) APK="$2"; shift 2 ;;
    -h|--help) sed -n '2,13p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    status|start|stop|restart|uninstall) CMD="$1"; shift ;;
    *) CONFIG="$1"; shift ;;
  esac
done

command -v adb >/dev/null 2>&1 || { echo "adb not found: install Android platform-tools first" >&2; exit 2; }
case "$SERIAL" in *:*) adb connect "$SERIAL" >/dev/null ;; esac
ADB="adb"; [ -n "$SERIAL" ] && ADB="adb -s $SERIAL"
$ADB wait-for-device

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
$ADB install -r "$APK"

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
