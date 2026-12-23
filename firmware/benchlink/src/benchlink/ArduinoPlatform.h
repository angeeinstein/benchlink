// The library on an ESP32 with the Arduino core: millis(), esp_random() and a WiFiClient or
// WiFiClientSecure (TLS with certificate checks) as the stream to the hub.
#pragma once

#if defined(ARDUINO)

#include <Arduino.h>
#include <WiFiClient.h>
#include <WiFiClientSecure.h>

#include "Platform.h"

namespace benchlink {

class ArduinoStream : public Stream {
 public:
  bool connect(const std::string& host, uint16_t port, bool tls, uint32_t timeoutMs, std::string& err) override;
  bool connected() override { return current_ && current_->connected(); }
  bool write(const uint8_t* data, size_t len) override;
  int read(uint8_t* buf, size_t len) override;
  void stop() override;
  /** Trust only this CA (PEM) instead of the default roots / the core's CA bundle. */
  void rootCA(const char* pem) { rootCA_ = pem; }

 private:
  WiFiClient plain_;
  WiFiClientSecure secure_;
  Client* current_ = nullptr;
  const char* rootCA_ = nullptr;
};

class ArduinoPlatform : public Platform {
 public:
  uint32_t millis() override { return ::millis(); }
  uint32_t random32() override;
  void sleepMs(uint32_t ms) override { ::delay(ms); }
  Stream& stream() override { return stream_; }
  void log(LogLevel level, const char* msg) override;
  void* bigAlloc(size_t n) override;
  void* bigRealloc(void* p, size_t n) override;
  void logTo(Print* out) { log_ = out; }
  ArduinoStream& arduinoStream() { return stream_; }

 private:
  ArduinoStream stream_;
  Print* log_ = nullptr;
};

}  // namespace benchlink

#endif
