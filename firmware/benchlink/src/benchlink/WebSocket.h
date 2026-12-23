// A small WebSocket client (RFC 6455) over a Stream: text frames, ping/pong, close codes.
// Written for the hub protocol: JSON text frames, no extensions, no binary frames.
#pragma once

#include <cstddef>
#include <cstdint>
#include <string>

#include "Platform.h"
#include "Util.h"

namespace benchlink {

class WebSocket {
 public:
  class Listener {
   public:
    virtual ~Listener() = default;
    virtual void onWsText(const char* data, size_t len) = 0;
    /** The connection ended: close code from the hub, 1006 if it was lost without one. */
    virtual void onWsClosed(uint16_t code, const std::string& reason) = 0;
  };

  explicit WebSocket(Platform& p) : p_(p), rx_(p), message_(p) {}

  /** Largest message accepted from the hub (the protocol allows 64 KiB); larger closes with 1009. */
  void setMaxMessage(size_t n) { maxMessage_ = n; }

  /** Connect and upgrade (blocking, at most timeoutMs). extraHeaders: lines ending in \r\n.
   *  On failure: false, error() says why, httpStatus() is set if the server answered. */
  bool open(const Url& url, const std::string& extraHeaders, uint32_t timeoutMs);
  bool isOpen() const { return open_; }

  /** Read what is waiting and call the listener; call often. */
  void poll(Listener& l);

  bool sendText(const std::string& s) { return sendText(s.data(), s.size()); }
  bool sendText(const char* data, size_t len);

  /** One text frame in parts (for large payloads without a buffer): begin, write parts whose
   *  lengths add up to totalLen, done. */
  bool beginText(size_t totalLen);
  bool writePart(const char* data, size_t len);

  /** Send a close frame and drop the connection (no listener call). */
  void close(uint16_t code, const char* reason = "");

  int httpStatus() const { return httpStatus_; }
  const std::string& error() const { return error_; }

 private:
  bool writeHeader(uint8_t opcode, size_t len);
  bool writeMasked(const uint8_t* data, size_t len);
  bool sendControl(uint8_t opcode, const uint8_t* data, size_t len);
  void fail(Listener& l, uint16_t code, const std::string& reason);
  bool parseFrames(Listener& l);

  Platform& p_;
  bool open_ = false;
  int httpStatus_ = 0;
  std::string error_;
  size_t maxMessage_ = 64 * 1024 + 1024;
  Bytes rx_;       // received, not yet parsed bytes
  Bytes message_;  // text message being assembled from fragments
  bool inMessage_ = false;
  uint8_t mask_[4] = {0};
  size_t maskPos_ = 0;
  size_t partLeft_ = 0;
};

}  // namespace benchlink
