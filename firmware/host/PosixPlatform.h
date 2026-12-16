// The library on a PC (Linux, macOS): plain TCP over POSIX sockets, for tests against the device
// test tool (ws:// only; TLS is the ESP32 transport's job).
#pragma once

#include "benchlink/Platform.h"

namespace benchlink {

class PosixStream : public Stream {
 public:
  ~PosixStream() override { stop(); }
  bool connect(const std::string& host, uint16_t port, bool tls, uint32_t timeoutMs, std::string& err) override;
  bool connected() override { return fd_ >= 0; }
  bool write(const uint8_t* data, size_t len) override;
  int read(uint8_t* buf, size_t len) override;
  void stop() override;

 private:
  int fd_ = -1;
};

class PosixPlatform : public Platform {
 public:
  PosixPlatform();
  uint32_t millis() override;
  uint32_t random32() override;
  void sleepMs(uint32_t ms) override;
  Stream& stream() override { return stream_; }
  void log(LogLevel level, const char* msg) override;
  bool verbose = true;

 private:
  PosixStream stream_;
};

}  // namespace benchlink
