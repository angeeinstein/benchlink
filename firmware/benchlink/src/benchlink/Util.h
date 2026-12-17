// Small portable helpers: base64, SHA-1 (for the WebSocket handshake), URLs, time.
#pragma once

#include <cstddef>
#include <cstdint>
#include <string>

namespace benchlink {

size_t base64Length(size_t rawLen);
std::string base64Encode(const uint8_t* data, size_t len);
/** Encodes into out (base64Length(len) bytes, no terminator). */
void base64EncodeTo(const uint8_t* data, size_t len, char* out);

void sha1(const uint8_t* data, size_t len, uint8_t out[20]);

struct Url {
  bool tls = false;
  std::string host;
  uint16_t port = 0;
  std::string path = "/";  // with the query, if any
};

/** ws:// or wss:// URL. The hub path /device/connect is added when missing. */
bool parseHubUrl(const std::string& url, Url& out, std::string& err);

/** "2026-12-15T10:00:00.000Z" -> Unix seconds; returns false if it cannot be read. */
bool parseIsoTime(const char* s, double& unixSeconds);
/** Unix seconds as JSON number text with milliseconds, e.g. "1797521024.125". ArduinoJson writes
 *  a double with 10 significant digits (whole seconds at today's dates) and one that a float holds
 *  exactly with only 7 (up to minutes off), so timestamps are sent as this text instead. */
std::string formatUnixTime(double unixSeconds);

/** Elapsed ms between two millis() readings, correct across the 49-day wrap-around. */
inline uint32_t since(uint32_t now, uint32_t then) { return now - then; }

bool equalsIgnoreCase(const std::string& a, const std::string& b);

/** Length of a UTF-8 string as JavaScript counts it (UTF-16 units), like the hub's maxLength. */
size_t utf16Length(const char* utf8);

}  // namespace benchlink
