#include "Util.h"

#include "Platform.h"

#include <cctype>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <utility>

namespace benchlink {

bool Bytes::reserve(size_t n) {
  if (n <= cap_) return true;
  size_t cap = cap_ + cap_ / 2;  // a message comes in small pieces: do not copy it for every one
  if (cap < n) cap = n;
  if (cap < 512) cap = 512;
  char* d = (char*)p_.bigRealloc(d_, cap);
  if (!d && cap > n) d = (char*)p_.bigRealloc(d_, cap = n);
  if (!d) return false;
  d_ = d;
  cap_ = cap;
  return true;
}

bool Bytes::append(const char* data, size_t n) {
  if (!n) return true;
  if (!reserve(n_ + n)) return false;
  memcpy(d_ + n_, data, n);
  n_ += n;
  return true;
}

void Bytes::drop(size_t n) {
  if (n >= n_) return clear();
  memmove(d_, d_ + n, n_ - n);
  n_ -= n;
}

void Bytes::clear() {
  n_ = 0;
  if (cap_ <= 1024) return;
  p_.bigFree(d_);
  d_ = nullptr;
  cap_ = 0;
}

void Bytes::swap(Bytes& o) {
  std::swap(d_, o.d_);
  std::swap(n_, o.n_);
  std::swap(cap_, o.cap_);
}

static const char kB64[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

size_t base64Length(size_t rawLen) { return (rawLen + 2) / 3 * 4; }

void base64EncodeTo(const uint8_t* d, size_t len, char* out) {
  size_t i = 0;
  for (; i + 2 < len; i += 3) {
    uint32_t v = (uint32_t)d[i] << 16 | (uint32_t)d[i + 1] << 8 | d[i + 2];
    *out++ = kB64[v >> 18 & 63];
    *out++ = kB64[v >> 12 & 63];
    *out++ = kB64[v >> 6 & 63];
    *out++ = kB64[v & 63];
  }
  if (i < len) {
    uint32_t v = (uint32_t)d[i] << 16 | (i + 1 < len ? (uint32_t)d[i + 1] << 8 : 0);
    *out++ = kB64[v >> 18 & 63];
    *out++ = kB64[v >> 12 & 63];
    *out++ = i + 1 < len ? kB64[v >> 6 & 63] : '=';
    *out++ = '=';
  }
}

std::string base64Encode(const uint8_t* data, size_t len) {
  std::string s(base64Length(len), '\0');
  base64EncodeTo(data, len, &s[0]);
  return s;
}

// SHA-1 (FIPS 180-4). Only used for Sec-WebSocket-Accept.
static uint32_t rol(uint32_t x, int n) { return x << n | x >> (32 - n); }

static void sha1Block(uint32_t h[5], const uint8_t* p) {
  uint32_t w[80];
  for (int i = 0; i < 16; i++) w[i] = (uint32_t)p[4 * i] << 24 | (uint32_t)p[4 * i + 1] << 16 | (uint32_t)p[4 * i + 2] << 8 | p[4 * i + 3];
  for (int i = 16; i < 80; i++) w[i] = rol(w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16], 1);
  uint32_t a = h[0], b = h[1], c = h[2], d = h[3], e = h[4];
  for (int i = 0; i < 80; i++) {
    uint32_t f, k;
    if (i < 20) f = (b & c) | (~b & d), k = 0x5A827999;
    else if (i < 40) f = b ^ c ^ d, k = 0x6ED9EBA1;
    else if (i < 60) f = (b & c) | (b & d) | (c & d), k = 0x8F1BBCDC;
    else f = b ^ c ^ d, k = 0xCA62C1D6;
    uint32_t t = rol(a, 5) + f + e + k + w[i];
    e = d, d = c, c = rol(b, 30), b = a, a = t;
  }
  h[0] += a, h[1] += b, h[2] += c, h[3] += d, h[4] += e;
}

void sha1(const uint8_t* data, size_t len, uint8_t out[20]) {
  uint32_t h[5] = {0x67452301, 0xEFCDAB89, 0x98BADCFE, 0x10325476, 0xC3D2E1F0};
  size_t i = 0;
  for (; i + 64 <= len; i += 64) sha1Block(h, data + i);
  uint8_t tail[128] = {0};
  size_t rest = len - i;
  memcpy(tail, data + i, rest);
  tail[rest] = 0x80;
  size_t total = rest + 1 + 8 <= 64 ? 64 : 128;
  uint64_t bits = (uint64_t)len * 8;
  for (int j = 0; j < 8; j++) tail[total - 1 - j] = (uint8_t)(bits >> (8 * j));
  sha1Block(h, tail);
  if (total == 128) sha1Block(h, tail + 64);
  for (int j = 0; j < 5; j++) {
    out[4 * j] = h[j] >> 24, out[4 * j + 1] = h[j] >> 16, out[4 * j + 2] = h[j] >> 8, out[4 * j + 3] = h[j];
  }
}

bool parseHubUrl(const std::string& url, Url& out, std::string& err) {
  std::string rest;
  if (url.rfind("wss://", 0) == 0) out.tls = true, rest = url.substr(6);
  else if (url.rfind("ws://", 0) == 0) out.tls = false, rest = url.substr(5);
  else return err = "hub URL must start with wss:// (or ws:// for local tests)", false;
  size_t slash = rest.find_first_of("/?");
  std::string hostport = rest.substr(0, slash);
  std::string path = slash == std::string::npos ? "" : rest.substr(slash);
  if (!path.empty() && path[0] == '?') path = "/" + path;
  std::string portText;
  if (!hostport.empty() && hostport[0] == '[') {  // IPv6 literal: [::1]:8799
    size_t close = hostport.find(']');
    if (close == std::string::npos) return err = "invalid IPv6 address in hub URL", false;
    out.host = hostport.substr(1, close - 1);
    if (close + 1 < hostport.size()) {
      if (hostport[close + 1] != ':') return err = "invalid hub URL", false;
      portText = hostport.substr(close + 2);
    }
  } else {
    size_t colon = hostport.rfind(':');
    out.host = hostport.substr(0, colon);
    if (colon != std::string::npos) portText = hostport.substr(colon + 1);
  }
  if (!portText.empty()) {
    char* end = nullptr;
    long p = strtol(portText.c_str(), &end, 10);
    if (*end || p <= 0 || p > 65535) return err = "invalid port in hub URL", false;
    out.port = (uint16_t)p;
  } else {
    out.port = out.tls ? 443 : 80;
  }
  if (out.host.empty()) return err = "hub URL has no host", false;
  std::string query;
  size_t q = path.find('?');
  if (q != std::string::npos) query = path.substr(q), path = path.substr(0, q);
  while (!path.empty() && path.back() == '/') path.pop_back();
  const std::string suffix = "/device/connect";
  if (path.size() < suffix.size() || path.compare(path.size() - suffix.size(), suffix.size(), suffix) != 0) path += suffix;
  out.path = path + query;
  return true;
}

static long daysFromCivil(long y, unsigned m, unsigned d) {  // H. Hinnant's algorithm
  y -= m <= 2;
  const long era = (y >= 0 ? y : y - 399) / 400;
  const unsigned yoe = (unsigned)(y - era * 400);
  const unsigned doy = (153 * (m + (m > 2 ? -3 : 9)) + 2) / 5 + d - 1;
  const unsigned doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
  return era * 146097 + (long)doe - 719468;
}

bool parseIsoTime(const char* s, double& unixSeconds) {
  if (!s) return false;
  int y, mo, d, h, mi;
  double sec;
  char tz[8] = {0};
  if (sscanf(s, "%4d-%2d-%2dT%2d:%2d:%lf%7s", &y, &mo, &d, &h, &mi, &sec, tz) < 6) return false;
  if (mo < 1 || mo > 12 || d < 1 || d > 31 || h > 23 || mi > 59 || sec < 0 || sec >= 61) return false;
  if (tz[0] && strcmp(tz, "Z") != 0) return false;  // the hub always sends UTC
  unixSeconds = (double)daysFromCivil(y, (unsigned)mo, (unsigned)d) * 86400.0 + h * 3600.0 + mi * 60.0 + sec;
  return true;
}

std::string formatUnixTime(double unixSeconds) {
  char buf[32];
  snprintf(buf, sizeof buf, "%.3f", unixSeconds);
  return buf;
}

bool equalsIgnoreCase(const std::string& a, const std::string& b) {
  if (a.size() != b.size()) return false;
  for (size_t i = 0; i < a.size(); i++)
    if (tolower((unsigned char)a[i]) != tolower((unsigned char)b[i])) return false;
  return true;
}

size_t utf16Length(const char* s) {
  size_t n = 0;
  for (const unsigned char* p = (const unsigned char*)s; *p; p++) {
    if ((*p & 0xC0) == 0x80) continue;  // continuation byte
    n += *p >= 0xF0 ? 2 : 1;            // 4-byte sequences are surrogate pairs in UTF-16
  }
  return n;
}

}  // namespace benchlink
