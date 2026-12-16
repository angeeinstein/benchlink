#!/usr/bin/env bash
# Build the ESP-IDF test app and run it in QEMU (ESP32) against the device test tool.
# Needs ESP-IDF 5.x in the environment (IDF_PATH, idf.py, qemu-system-xtensa) and openssl.
#   firmware/host/qemu/run_qemu.sh [--tls] [conform options...]      e.g. --tls --quick
# --tls: a throwaway test CA and a certificate for 10.0.2.2; the app trusts the CA (rootCA) and
# connects with wss://, so the ESP-IDF TLS path is tested too.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
cd "$here"
build=build
tls_args=()
if [[ "${1:-}" == "--tls" ]]; then
  shift
  build=build-tls
  t="$here/build-certs"
  mkdir -p "$t"
  openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -days 2 -subj "/CN=benchlink test CA" \
    -addext basicConstraints=critical,CA:TRUE -addext keyUsage=critical,keyCertSign,cRLSign \
    -keyout "$t/ca.key" -out "$t/qemu_ca.pem" 2>/dev/null
  openssl req -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -subj "/CN=10.0.2.2" \
    -keyout "$t/server.key" -out "$t/server.csr" 2>/dev/null
  printf "subjectAltName=IP:10.0.2.2\nbasicConstraints=CA:FALSE\nextendedKeyUsage=serverAuth\n" >"$t/ext.cnf"
  openssl x509 -req -in "$t/server.csr" -CA "$t/qemu_ca.pem" -CAkey "$t/ca.key" -CAcreateserial -days 2 \
    -extfile "$t/ext.cnf" -out "$t/server.pem" 2>/dev/null
  export BENCHLINK_QEMU_CA="$t/qemu_ca.pem"
  tls_args=(--tls-cert "$t/server.pem" --tls-key "$t/server.key")
else
  unset BENCHLINK_QEMU_CA
fi
idf.py -B "$build" set-target esp32 >/dev/null
idf.py -B "$build" reconfigure >/dev/null
idf.py -B "$build" build >/dev/null
# one 4 MB flash image (esptool 5 syntax, else the older one)
(cd "$build" && { python -m esptool --chip esp32 merge-bin --pad-to-size 4MB -o flash.bin @flash_args ||
  python -m esptool --chip esp32 merge_bin --fill-flash-size 4MB -o flash.bin @flash_args; } >/dev/null)
log="$here/$build/qemu.log"
qemu-system-xtensa -nographic -machine esp32 -m 4M \
  -drive file="$build/flash.bin",if=mtd,format=raw \
  -nic user,model=open_eth >"$log" 2>&1 &
qemu=$!
trap 'kill $qemu 2>/dev/null || true' EXIT
cd "$root/agent"
set +e
python -m benchlink_agent.conform --device-id psu-qemu --wait 120 --ping-interval 2 --telemetry-interval 1 ${tls_args[@]+"${tls_args[@]}"} "$@"
rc=$?
echo "--- QEMU log (last lines) ---"
tail -n 25 "$log"
exit $rc
