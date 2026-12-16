// What the library needs from the board: time, randomness and a byte stream to the hub.
// The protocol core uses only these interfaces, so it runs on an ESP32 and on a PC (tests).
#pragma once

#include <cstddef>
#include <cstdint>
#include <string>

namespace benchlink {

/** A TCP or TLS connection to the hub. */
class Stream {
 public:
  virtual ~Stream() = default;
  /** Connect (blocking, at most timeoutMs). On failure returns false and sets err. */
  virtual bool connect(const std::string& host, uint16_t port, bool tls, uint32_t timeoutMs, std::string& err) = 0;
  virtual bool connected() = 0;
  /** Write all bytes; false on error. */
  virtual bool write(const uint8_t* data, size_t len) = 0;
  /** Non-blocking read: bytes read (0 if nothing is waiting), or -1 if the connection is gone. */
  virtual int read(uint8_t* buf, size_t len) = 0;
  virtual void stop() = 0;
};

enum class LogLevel { Debug, Info, Warning, Error };

class Platform {
 public:
  virtual ~Platform() = default;
  /** Milliseconds since start; wraps around after 49 days (the library handles that). */
  virtual uint32_t millis() = 0;
  virtual uint32_t random32() = 0;
  /** Wait a little, letting the system run (WiFi stack, watchdog). */
  virtual void sleepMs(uint32_t ms) = 0;
  virtual Stream& stream() = 0;
  virtual void log(LogLevel level, const char* msg) { (void)level, (void)msg; }
};

}  // namespace benchlink
