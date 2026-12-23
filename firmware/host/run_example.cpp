// Runs an example of the library on a PC, as a device that connects to a hub (normally the device
// test tool: benchlink-agent conform). The examples' code is the same as on the ESP32.
//
//   run_example <sensor|sim_power_supply> <hub url> <device id> <key> [--key-in-hello] [--seconds N] [--quiet]
//   run_example pair <link or code> <name> [address]     pairs and prints the result as JSON
#include <csignal>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <string>

#include "PosixPlatform.h"
#include "benchlink/Pair.h"
#include "sensor/SensorExample.h"
#include "sim_power_supply/SimPowerSupply.h"

static volatile bool stop = false;

static int runPair(const char* linkOrCode, const char* name, const char* address) {
  benchlink::PosixPlatform platform;
  benchlink::PairResult r = benchlink::pair(platform, linkOrCode, name, "paired by run_example", address, 3000);
  static const char* const kNames[] = {"ok", "bad_input", "refused", "not_reachable", "failed"};
  JsonDocument d;
  d["status"] = kNames[(int)r.status];
  d["error"] = r.error;
  d["device_id"] = r.deviceId;
  d["label"] = r.label;
  d["hub_url"] = r.hubUrl;
  d["key"] = r.key;
  std::string out;
  serializeJson(d, out);
  puts(out.c_str());
  return r.ok() ? 0 : 1;
}

int main(int argc, char** argv) {
  if ((argc == 4 || argc == 5) && !strcmp(argv[1], "pair")) return runPair(argv[2], argv[3], argc == 5 ? argv[4] : "");
  if (argc < 5) {
    fprintf(stderr, "usage: %s <sensor|sim_power_supply> <hub url> <device id> <key> [--key-in-hello] [--seconds N] [--quiet]\n", argv[0]);
    return 2;
  }
  std::string example = argv[1];
  double seconds = 0;
  benchlink::PosixPlatform platform;
  benchlink::Device bl(platform);
  bl.hub(argv[2]).device(argv[3], argv[4]).version("benchlink-host/0.1.0");
  for (int i = 5; i < argc; i++) {
    if (!strcmp(argv[i], "--key-in-hello")) bl.keyInHello();
    else if (!strcmp(argv[i], "--seconds") && i + 1 < argc) seconds = atof(argv[++i]);
    else if (!strcmp(argv[i], "--quiet")) platform.verbose = false;
  }
  auto clock = [&platform] { return platform.millis(); };
  std::unique_ptr<SensorExample> sensor;
  std::unique_ptr<SimPowerSupply> psu;
  if (example == "sensor") sensor.reset(new SensorExample(clock)), sensor->setup(bl);
  else if (example == "sim_power_supply") psu.reset(new SimPowerSupply(clock)), psu->setup(bl);
  else return fprintf(stderr, "unknown example '%s'\n", example.c_str()), 2;
  if (!bl.begin()) return 2;
  signal(SIGINT, [](int) { stop = true; });
  signal(SIGTERM, [](int) { stop = true; });
  uint32_t t0 = platform.millis();
  while (!stop && (seconds <= 0 || platform.millis() - t0 < seconds * 1000)) {
    bl.loop();
    if (psu) psu->loop();
    platform.sleepMs(2);
  }
  bl.end();
  return 0;
}
