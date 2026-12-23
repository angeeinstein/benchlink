// A temperature and humidity sensor with simulated values: read-only actions and telemetry.
// Used by sensor.ino on the ESP32 and by the PC build (firmware/host) for tests.
#pragma once

#include <cmath>
#include <cstdio>
#include <string>
#include <functional>

#include "benchlink/Device.h"

class SensorExample {
 public:
  explicit SensorExample(std::function<uint32_t()> clock) : clock_(std::move(clock)) {}

  // Replace these with real sensor readings.
  double temperature() const { return temperatureAt(clock_()); }
  double humidity() const { return humidityAt(clock_()); }

  void setup(benchlink::Device& bl) {
    bl.describe("sensor", "Temperature and humidity sensor (simulated values)").vendor("benchlink").model("sensor example").outputs(false);  // it switches nothing: no STOP button
    bl.trait("telemetry/1");

    bl.action("read", "Current temperature (°C) and relative humidity (%).")
        .ui("Measurements", "readout")
        .handler([this](benchlink::Args&, benchlink::Reply& r) {
          JsonObject d = r.json();
          d["temperature_c"] = std::round(temperature() * 100) / 100;
          d["humidity_pct"] = std::round(humidity() * 10) / 10;
        });

    bl.action("get_log", "The last 10 minutes as CSV (time_s,temperature_c,humidity_pct), one line per second.")
        .ui("Measurements")
        .handler([this](benchlink::Args&, benchlink::Reply& r) {
          // A large answer: the library sends it in chunks, without copying the buffer.
          log_.clear();
          log_ += "time_s,temperature_c,humidity_pct\n";
          char line[48];
          uint32_t now = clock_();
          for (int i = 600; i > 0; i--) {
            uint32_t t = now > (uint32_t)i * 1000 ? now - (uint32_t)i * 1000 : 0;
            snprintf(line, sizeof line, "%d,%.2f,%.1f\n", -i, temperatureAt(t), humidityAt(t));
            log_ += line;
          }
          r.file("sensor log.csv", "text/csv", log_.data(), log_.size());
        });

    bl.action("get_info", "Firmware and sensor details.").handler([](benchlink::Args&, benchlink::Reply& r) {
      r.text("benchlink sensor example; simulated sensor, no hardware attached");
    });

    bl.telemetry("temp", "°C", "Temperature").every(1000, [this] { return temperature(); });
    bl.telemetry("rh", "%", "Humidity").every(2000, [this] { return humidity(); });

    // Nothing to switch off on a sensor, but every device must offer an emergency stop.
    bl.onEmergencyStop([] {});
  }

 private:
  static double temperatureAt(uint32_t ms) { return 21.5 + 1.5 * std::sin(ms / 60000.0 * 6.2832); }
  static double humidityAt(uint32_t ms) { return 45.0 + 5.0 * std::cos(ms / 90000.0 * 6.2832); }

  std::function<uint32_t()> clock_;
  std::string log_;  // the get_log answer; must stay valid until it is sent
};
