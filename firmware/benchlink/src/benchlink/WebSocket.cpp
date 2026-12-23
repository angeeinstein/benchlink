#include "WebSocket.h"

#include <cctype>
#include <cstdlib>
#include <cstring>

namespace benchlink {

static const char* kGuid = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

static std::string headerValue(const std::string& head, const char* name) {
  // case-insensitive search for "\r\n<name>:"
  std::string lower(head.size(), '\0');
  for (size_t i = 0; i < head.size(); i++) lower[i] = (char)tolower((unsigned char)head[i]);
  std::string key = std::string("\r\n") + name + ":";
  for (auto& c : key) c = (char)tolower((unsigned char)c);
  size_t at = lower.find(key);
  if (at == std::string::npos) return "";
  size_t start = at + key.size();
  size_t end = head.find("\r\n", start);
  std::string v = head.substr(start, end == std::string::npos ? std::string::npos : end - start);
  while (!v.empty() && (v.front() == ' ' || v.front() == '\t')) v.erase(0, 1);
  while (!v.empty() && (v.back() == ' ' || v.back() == '\t')) v.pop_back();
  return v;
}

bool WebSocket::open(const Url& url, const std::string& extraHeaders, uint32_t timeoutMs) {
  open_ = false;
  httpStatus_ = 0;
  error_.clear();
  rx_.clear();
  message_.clear();
  inMessage_ = false;
  partLeft_ = 0;
  Stream& s = p_.stream();
  uint32_t t0 = p_.millis();
  if (!s.connect(url.host, url.port, url.tls, timeoutMs, error_)) {
    if (error_.empty()) error_ = "cannot connect to " + url.host;
    return false;
  }
  uint8_t nonce[16];
  for (int i = 0; i < 16; i += 4) {
    uint32_t r = p_.random32();
    memcpy(nonce + i, &r, 4);
  }
  std::string key = base64Encode(nonce, sizeof nonce);
  bool defaultPort = url.port == (url.tls ? 443 : 80);
  std::string hostHeader = url.host.find(':') != std::string::npos ? "[" + url.host + "]" : url.host;  // IPv6
  std::string req = "GET " + url.path + " HTTP/1.1\r\nHost: " + hostHeader + (defaultPort ? "" : ":" + std::to_string(url.port)) +
                    "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: " + key +
                    "\r\nSec-WebSocket-Version: 13\r\n" + extraHeaders + "\r\n";
  if (!s.write((const uint8_t*)req.data(), req.size())) {
    s.stop();
    error_ = "write failed during the handshake";
    return false;
  }
  // response header
  std::string head;
  uint8_t buf[256];
  while (head.find("\r\n\r\n") == std::string::npos) {
    if (since(p_.millis(), t0) > timeoutMs) {
      s.stop();
      error_ = "no handshake answer in time";
      return false;
    }
    int n = s.read(buf, sizeof buf);
    if (n < 0) {
      s.stop();
      error_ = "connection closed during the handshake";
      return false;
    }
    if (n == 0) {
      p_.sleepMs(2);
      continue;
    }
    head.append((const char*)buf, (size_t)n);
    if (head.size() > 8192) {
      s.stop();
      error_ = "handshake answer too long";
      return false;
    }
  }
  size_t end = head.find("\r\n\r\n");
  rx_.clear();
  rx_.append(head.data() + end + 4, head.size() - end - 4);  // frames that came with the header
  head.resize(end + 2);
  if (head.rfind("HTTP/1.1 ", 0) != 0 || head.size() < 12) {
    s.stop();
    error_ = "not an HTTP answer";
    return false;
  }
  httpStatus_ = atoi(head.c_str() + 9);
  if (httpStatus_ != 101) {
    s.stop();
    error_ = "hub answered HTTP " + std::to_string(httpStatus_);
    return false;
  }
  std::string accept = key + kGuid;
  uint8_t digest[20];
  sha1((const uint8_t*)accept.data(), accept.size(), digest);
  if (headerValue(head, "Sec-WebSocket-Accept") != base64Encode(digest, 20) || !equalsIgnoreCase(headerValue(head, "Upgrade"), "websocket")) {
    s.stop();
    error_ = "invalid WebSocket handshake answer";
    return false;
  }
  open_ = true;
  return true;
}

bool WebSocket::writeHeader(uint8_t opcode, size_t len) {
  uint8_t h[14];
  size_t n = 0;
  h[n++] = 0x80 | opcode;  // FIN
  if (len < 126) {
    h[n++] = 0x80 | (uint8_t)len;
  } else if (len <= 0xFFFF) {
    h[n++] = 0x80 | 126;
    h[n++] = (uint8_t)(len >> 8), h[n++] = (uint8_t)len;
  } else {
    h[n++] = 0x80 | 127;
    for (int i = 7; i >= 0; i--) h[n++] = (uint8_t)((uint64_t)len >> (8 * i));
  }
  uint32_t m = p_.random32();
  memcpy(mask_, &m, 4);
  memcpy(h + n, mask_, 4);
  n += 4;
  maskPos_ = 0;
  return p_.stream().write(h, n);
}

bool WebSocket::writeMasked(const uint8_t* data, size_t len) {
  uint8_t buf[256];
  while (len) {
    size_t n = len < sizeof buf ? len : sizeof buf;
    for (size_t i = 0; i < n; i++) buf[i] = data[i] ^ mask_[maskPos_++ & 3];
    if (!p_.stream().write(buf, n)) return false;
    data += n, len -= n;
  }
  return true;
}

bool WebSocket::sendText(const char* data, size_t len) {
  if (!open_ || partLeft_) return false;
  if (!writeHeader(0x1, len) || !writeMasked((const uint8_t*)data, len)) {
    open_ = false;
    return false;
  }
  return true;
}

bool WebSocket::beginText(size_t totalLen) {
  if (!open_ || partLeft_) return false;
  if (!writeHeader(0x1, totalLen)) return open_ = false;
  partLeft_ = totalLen;
  return true;
}

bool WebSocket::writePart(const char* data, size_t len) {
  if (!open_ || len > partLeft_) return open_ = false;
  if (!writeMasked((const uint8_t*)data, len)) return open_ = false;
  partLeft_ -= len;
  return true;
}

bool WebSocket::sendControl(uint8_t opcode, const uint8_t* data, size_t len) {
  if (partLeft_) return false;  // never inside a data frame
  return writeHeader(opcode, len) && writeMasked(data, len);
}

void WebSocket::close(uint16_t code, const char* reason) {
  if (open_ && !partLeft_) {
    uint8_t b[125];
    b[0] = (uint8_t)(code >> 8), b[1] = (uint8_t)code;
    size_t n = reason ? strnlen(reason, 120) : 0;
    memcpy(b + 2, reason, n);
    sendControl(0x8, b, n + 2);
  }
  open_ = false;
  partLeft_ = 0;
  p_.stream().stop();
}

void WebSocket::fail(Listener& l, uint16_t code, const std::string& reason) {
  close(code, reason.c_str());
  l.onWsClosed(code, reason);
}

void WebSocket::poll(Listener& l) {
  if (!open_) return;
  uint8_t buf[512];
  size_t got = 0;
  while (got < 32 * 1024) {
    int n = p_.stream().read(buf, sizeof buf);
    if (n < 0) {
      open_ = false;
      p_.stream().stop();
      if (!parseFrames(l)) return;  // deliver what arrived before the drop
      l.onWsClosed(1006, "connection lost");
      return;
    }
    if (n == 0) break;
    if (!rx_.append((const char*)buf, (size_t)n)) {
      fail(l, 1009, "not enough memory for the message");
      return;
    }
    got += (size_t)n;
  }
  parseFrames(l);
}

// Returns false once the connection is closed (the listener has been told).
bool WebSocket::parseFrames(Listener& l) {
  while (rx_.size() >= 2) {
    const uint8_t* d = (const uint8_t*)rx_.data();
    bool fin = d[0] & 0x80;
    uint8_t op = d[0] & 0x0F;
    bool masked = d[1] & 0x80;
    uint64_t len = d[1] & 0x7F;
    size_t pos = 2;
    if (len == 126) {
      if (rx_.size() < 4) return true;
      len = (uint64_t)d[2] << 8 | d[3];
      pos = 4;
    } else if (len == 127) {
      if (rx_.size() < 10) return true;
      len = 0;
      for (int i = 0; i < 8; i++) len = len << 8 | d[2 + i];
      pos = 10;
    }
    if (len > maxMessage_) {
      fail(l, 1009, "message too big");
      return false;
    }
    size_t maskAt = pos;
    if (masked) pos += 4;
    if (rx_.size() < pos + len) return true;  // wait for the rest
    char* body = rx_.data() + pos;
    if (masked)
      for (size_t i = 0; i < (size_t)len; i++) body[i] ^= rx_.data()[maskAt + (i & 3)];
    std::string payload;  // of a control frame: at most 125 bytes
    if (op >= 0x8) payload.assign(body, len < 125 ? (size_t)len : 125);
    if (op == 0x1 || op == 0x0) {
      if (op == 0x1) message_.clear(), inMessage_ = true;
      else if (!inMessage_) {
        fail(l, 1002, "continuation without a message");
        return false;
      }
      if (message_.size() + (size_t)len > maxMessage_) {
        fail(l, 1009, "message too big");
        return false;
      }
      if (!message_.append(body, (size_t)len)) {
        fail(l, 1009, "not enough memory for the message");
        return false;
      }
    }
    rx_.drop(pos + (size_t)len);

    if (op == 0x8) {  // close
      uint16_t code = payload.size() >= 2 ? (uint16_t)((uint8_t)payload[0] << 8 | (uint8_t)payload[1]) : 1005;
      std::string reason = payload.size() > 2 ? payload.substr(2) : "";
      if (open_) {
        uint8_t echo[2] = {(uint8_t)(code >> 8), (uint8_t)code};
        sendControl(0x8, echo, code == 1005 ? 0 : 2);
      }
      open_ = false;
      p_.stream().stop();
      l.onWsClosed(code, reason);
      return false;
    }
    if (op == 0x9) {  // ping -> pong
      if (open_) sendControl(0xA, (const uint8_t*)payload.data(), payload.size());
      continue;
    }
    if (op == 0xA) continue;  // pong
    if (op == 0x2) {
      fail(l, 1003, "binary frames are not used");
      return false;
    }
    if (op == 0x1 || op == 0x0) {
      if (fin) {
        inMessage_ = false;
        Bytes m(p_);  // of its own: handling it may read the next message (a large answer in chunks)
        m.swap(message_);
        l.onWsText(m.data(), m.size());
        if (!open_) return false;  // the listener closed it
      }
      continue;
    }
    fail(l, 1002, "unknown opcode");
    return false;
  }
  return true;
}

}  // namespace benchlink
