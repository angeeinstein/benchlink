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
#endif
