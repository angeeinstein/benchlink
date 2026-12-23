// The library on ESP-IDF (idf.py, or PlatformIO with framework = espidf): esp_timer, esp_random
// and esp-tls (TLS with certificate checks, or plain TCP for ws://) as the stream to the hub.
#pragma once

#if !defined(ARDUINO) && defined(ESP_PLATFORM)

#include "Platform.h"

struct esp_tls;

namespace benchlink {

class IdfStream : public Stream {
 public:
  ~IdfStream() override { stop(); }
  bool connect(const std::string& host, uint16_t port, bool tls, uint32_t timeoutMs, std::string& err) override;
  bool connected() override { return tls_ != nullptr; }
  bool write(const uint8_t* data, size_t len) override;
  int read(uint8_t* buf, size_t len) override;
  void stop() override;
  /** Trust only this CA (PEM) instead of the CA bundle / the built-in roots. */
  void rootCA(const char* pem) { rootCA_ = pem; }

 private:
  esp_tls* tls_ = nullptr;
  bool plain_ = false;
  const char* rootCA_ = nullptr;
};

class IdfPlatform : public Platform {
 public:
  uint32_t millis() override;
  uint32_t random32() override;
  void sleepMs(uint32_t ms) override;
  Stream& stream() override { return stream_; }
  void log(LogLevel level, const char* msg) override;
  void* bigAlloc(size_t n) override;
  void* bigRealloc(void* p, size_t n) override;
  IdfStream& idfStream() { return stream_; }

 private:
  IdfStream stream_;
};

/** Milliseconds since boot (for examples and application code). */
uint32_t millis32();

/**
 * Connect to WiFi as a station and wait for an IP address (at most timeoutMs). Initializes NVS,
 * the network interface and the default event loop if needed, and reconnects by itself when the
 * connection drops later. For applications without their own WiFi code; returns false on timeout.
 */
bool wifiConnect(const char* ssid, const char* password, uint32_t timeoutMs = 30000);

}  // namespace benchlink

#endif
