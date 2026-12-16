// benchlink device library: connect your own firmware to a benchlink hub.
// See docs/DEVICE_SDK.md in https://github.com/angeeinstein/benchlink
#pragma once

#include "benchlink/Device.h"

#if defined(ARDUINO)
#include "benchlink/ArduinoPlatform.h"

namespace benchlink {
struct ArduinoPlatformHolder {
  ArduinoPlatform arduinoPlatform;
};
}  // namespace benchlink

/** The device on an ESP32: `Benchlink bl;` then bl.hub(...).device(...), actions, begin(), loop(). */
class Benchlink : private benchlink::ArduinoPlatformHolder, public benchlink::Device {
 public:
  Benchlink() : benchlink::Device(arduinoPlatform) {}
  /** Log lines (connection state, errors) to Serial or another Print. */
  Benchlink& logTo(Print& out) {
    arduinoPlatform.logTo(&out);
    return *this;
  }
  /** Trust only this CA certificate (PEM) for wss://, e.g. for a hub with a private CA. */
  Benchlink& rootCA(const char* pem) {
    arduinoPlatform.arduinoStream().rootCA(pem);
    return *this;
  }
};

#elif defined(ESP_PLATFORM)  // ESP-IDF: idf.py, or PlatformIO with framework = espidf
#include "benchlink/IdfPlatform.h"

namespace benchlink {
struct IdfPlatformHolder {
  IdfPlatform idfPlatform;
};
}  // namespace benchlink

/** The device on ESP-IDF: `Benchlink bl;` then bl.hub(...).device(...), actions, begin(), and
 *  bl.loop() from a task (log lines go to ESP_LOG with the tag "benchlink"). */
class Benchlink : private benchlink::IdfPlatformHolder, public benchlink::Device {
 public:
  Benchlink() : benchlink::Device(idfPlatform) {}
  /** Trust only this CA certificate (PEM) for wss://, e.g. for a hub with a private CA. */
  Benchlink& rootCA(const char* pem) {
    idfPlatform.idfStream().rootCA(pem);
    return *this;
  }
};
#endif
