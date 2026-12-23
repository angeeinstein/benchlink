#if defined(ARDUINO)

#include "ArduinoPlatform.h"

#include "EspMemory.h"
#include "default_roots.h"

#if defined(ESP32)
#include <esp_random.h>
#endif

namespace benchlink {

#if defined(ESP32)
void* ArduinoPlatform::bigAlloc(size_t n) { return espBigAlloc(n); }
void* ArduinoPlatform::bigRealloc(void* p, size_t n) { return espBigRealloc(p, n); }
#else
void* ArduinoPlatform::bigAlloc(size_t n) { return malloc(n); }
void* ArduinoPlatform::bigRealloc(void* p, size_t n) { return realloc(p, n); }
#endif

bool ArduinoStream::connect(const std::string& host, uint16_t port, bool tls, uint32_t timeoutMs, std::string& err) {
  stop();
  if (tls) {
    if (rootCA_) {
      secure_.setCACert(rootCA_);
    } else {
#if defined(ESP_ARDUINO_VERSION_VAL) && ESP_ARDUINO_VERSION >= ESP_ARDUINO_VERSION_VAL(3, 3, 12)
      secure_.useBuiltinCACertBundle();  // the Mozilla CA list built into the core
#else
      secure_.setCACert(kDefaultRootCAs);
#endif
    }
    secure_.setHandshakeTimeout((timeoutMs + 999) / 1000);
    current_ = &secure_;
  } else {
    current_ = &plain_;
  }
  // the overload with a timeout is not part of Arduino's Client interface
  int ok = tls ? secure_.connect(host.c_str(), port, (int32_t)timeoutMs) : plain_.connect(host.c_str(), port, (int32_t)timeoutMs);
  if (!ok) {
    current_ = nullptr;
    err = std::string(tls ? "TLS connection to " : "connection to ") + host + " failed";
    return false;
  }
  return true;
}

bool ArduinoStream::write(const uint8_t* data, size_t len) {
  if (!current_) return false;
  uint32_t t0 = ::millis();
  while (len) {
    size_t n = current_->write(data, len);
    if (n == 0) {
      if (!current_->connected() || ::millis() - t0 > 10000) return false;
      ::delay(1);
      continue;
    }
    data += n, len -= n;
  }
  return true;
}

int ArduinoStream::read(uint8_t* buf, size_t len) {
  if (!current_) return -1;
  int avail = current_->available();
  if (avail <= 0) return current_->connected() ? 0 : -1;
  int n = current_->read(buf, len < (size_t)avail ? len : (size_t)avail);
  return n < 0 ? 0 : n;
}

void ArduinoStream::stop() {
  if (current_) current_->stop();
  current_ = nullptr;
}

uint32_t ArduinoPlatform::random32() {
#if defined(ESP32)
  return esp_random();
#else
  return (uint32_t)random(0x7FFFFFFF) ^ ((uint32_t)random(0xFFFF) << 16);
#endif
}

void ArduinoPlatform::log(LogLevel level, const char* msg) {
  if (!log_ || level == LogLevel::Debug) return;
  log_->println(msg);
}

}  // namespace benchlink

#endif
