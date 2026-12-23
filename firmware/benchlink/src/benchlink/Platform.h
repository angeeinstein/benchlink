// What the library needs from the board: time, randomness and a byte stream to the hub.
// The protocol core uses only these interfaces, so it runs on an ESP32 and on a PC (tests).
#pragma once

#include <cstddef>
#include <cstdint>
#include <cstdlib>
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

  /** Memory for what can get big: JSON documents (the manifest, answers) and messages. On a board with
   *  external memory (PSRAM) it goes there, because internal memory is scarce. Like malloc, realloc
   *  and free: nullptr when there is not enough. */
  virtual void* bigAlloc(size_t n) { return malloc(n); }
  virtual void* bigRealloc(void* p, size_t n) { return realloc(p, n); }
  virtual void bigFree(void* p) { free(p); }
};

/** Bytes in the platform's big memory: received data and texts that can be large. */
class Bytes {
 public:
  explicit Bytes(Platform& p) : p_(p) {}
  ~Bytes() { p_.bigFree(d_); }
  Bytes(const Bytes&) = delete;
  Bytes& operator=(const Bytes&) = delete;
  char* data() { return d_; }
  const char* data() const { return d_; }
  size_t size() const { return n_; }
  /** Room for n bytes in all; false (nothing changed) without enough memory. */
  bool reserve(size_t n);
  bool append(const char* data, size_t n);
  /** Forget the first n bytes. */
  void drop(size_t n);
  /** Empty; a big block goes back, a small one is kept for the next message. */
  void clear();
  void swap(Bytes& o);

 private:
  Platform& p_;
  char* d_ = nullptr;
  size_t n_ = 0, cap_ = 0;
};

}  // namespace benchlink
