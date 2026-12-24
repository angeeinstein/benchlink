#include "Pair.h"

#include <ArduinoJson.h>

#include <cctype>
#include <cstdlib>
#include <cstring>

#include "Device.h"
#include "Util.h"

namespace benchlink {

namespace {

const size_t kMaxAnswer = 8192;
const char* const kPath = "/device/connect/pair";

std::string trimmed(const std::string& s) {
  size_t a = 0, b = s.size();
  while (a < b && isspace((unsigned char)s[a])) a++;
  while (b > a && isspace((unsigned char)s[b - 1])) b--;
  return s.substr(a, b - a);
}

std::string percentDecoded(const std::string& s) {
  std::string out;
  for (size_t i = 0; i < s.size(); i++) {
    if (s[i] == '%' && i + 2 < s.size() && isxdigit((unsigned char)s[i + 1]) && isxdigit((unsigned char)s[i + 2])) {
      out += (char)strtol(s.substr(i + 1, 2).c_str(), nullptr, 16);
      i += 2;
    } else {
      out += s[i];
    }
  }
  return out;
}

/** A value from "a=1&b=2". */
std::string queryValue(const std::string& query, const std::string& name) {
  size_t at = 0;
  while (at < query.size()) {
    size_t end = query.find('&', at);
    if (end == std::string::npos) end = query.size();
    if (query.compare(at, name.size() + 1, name + "=") == 0) return percentDecoded(query.substr(at + name.size() + 1, end - at - name.size() - 1));
    at = end + 1;
  }
  return "";
}

/** The 8 digits of a code as it is shown or typed ("1234 5678"), or "". */
std::string codeOf(const std::string& s) {
  std::string d;
  for (char c : s) {
    if (c == ' ' || c == '-') continue;
    if (!isdigit((unsigned char)c)) return "";
    d += c;
  }
  return d.size() == 8 ? d : "";
}

bool isSecret(const std::string& s) {
  if (s.size() != 22) return false;
  for (char c : s)
    if (!isalnum((unsigned char)c) && c != '-' && c != '_') return false;
  return true;
}

bool startsWith(const std::string& s, const char* what) { return s.compare(0, strlen(what), what) == 0; }

/** benchlink's address in any form (host, https://, wss://, with or without a path) as host and port. */
bool parseAddress(std::string a, Url& out) {
  a = trimmed(a);
  size_t scheme = a.find("://");
  if (scheme == std::string::npos) a = "wss://" + a;
  else if (startsWith(a, "https://")) a = "wss://" + a.substr(8);
  else if (startsWith(a, "http://")) a = "ws://" + a.substr(7);
  std::string rest = a.substr(a.find("://") + 3);
  a = a.substr(0, a.find("://") + 3) + rest.substr(0, rest.find_first_of("/?#"));
  for (char c : a)
    if ((unsigned char)c <= ' ' || c == '@') return false;
  std::string err;
  return parseHubUrl(a, out, err);
}

/** The body of a complete HTTP answer: 1 complete, 0 more to come, -1 broken. */
int bodyOf(const std::string& raw, bool closed, int& status, std::string& body) {
  size_t end = raw.find("\r\n\r\n");
  if (end == std::string::npos) return closed ? -1 : 0;
  if (!startsWith(raw, "HTTP/1.") || raw.size() < 12) return -1;
  status = atoi(raw.c_str() + 9);
  std::string head = raw.substr(0, end + 2);
  for (char& c : head) c = (char)tolower((unsigned char)c);
  size_t pos = end + 4;
  size_t te = head.find("\r\ntransfer-encoding:");
  if (te != std::string::npos && head.substr(te + 2, head.find("\r\n", te + 2) - te - 2).find("chunked") != std::string::npos) {
    body.clear();
    for (;;) {
      size_t eol = raw.find("\r\n", pos);
      if (eol == std::string::npos) return closed ? -1 : 0;
      char* stop = nullptr;
      unsigned long n = strtoul(raw.c_str() + pos, &stop, 16);
      if (stop == raw.c_str() + pos || n > kMaxAnswer) return -1;
      if (n == 0) return 1;
      if (raw.size() < eol + 2 + n + 2) return closed ? -1 : 0;
      body.append(raw, eol + 2, n);
      pos = eol + 2 + n + 2;
    }
  }
  size_t cl = head.find("\r\ncontent-length:");
  if (cl != std::string::npos) {
    unsigned long n = strtoul(head.c_str() + cl + 17, nullptr, 10);
    if (n > kMaxAnswer) return -1;
    if (raw.size() < pos + n) return closed ? -1 : 0;
    body = raw.substr(pos, n);
    return 1;
  }
  body = raw.substr(pos);
  return closed ? 1 : 0;  // until the connection closes
}

PairResult failed(PairResult::Status s, const std::string& why) {
  PairResult r;
  r.status = s;
  r.error = why;
  return r;
}

}  // namespace

PairResult pair(Platform& p, const std::string& linkOrCode, const std::string& name, const std::string& label, const std::string& address, uint32_t timeoutMs) {
  using S = PairResult::Status;
  std::string in = trimmed(linkOrCode), token = codeOf(in), host = address;
  if (token.empty()) {
    size_t hash = in.find('#');
    if (startsWith(in, "benchlink://pair?")) {
      std::string query = in.substr(17, hash == std::string::npos ? std::string::npos : hash - 17);
      token = queryValue(query, "t");
      host = queryValue(query, "hub");
    } else if ((startsWith(in, "https://") || startsWith(in, "http://")) && hash != std::string::npos) {
      token = in.substr(hash + 1);
      host = in.substr(0, hash);
    }
    if (!isSecret(token)) return failed(S::BadInput, "This is not a pairing link or a code of 8 digits. Copy it again from the benchlink dashboard (Devices, + Add device).");
  } else if (trimmed(host).empty()) {
    return failed(S::BadInput, "A code also needs the address of benchlink, for example benchlink.example.com.");
  }
  Url url;
  if (!parseAddress(host, url)) return failed(S::BadInput, "This is not a usable address of benchlink.");

  JsonDocument q;
  q["token"] = token;
  q["name"] = name;
  if (!label.empty()) q["label"] = label;
  std::string body;
  serializeJson(q, body);
  std::string hostHeader = url.host.find(':') != std::string::npos ? "[" + url.host + "]" : url.host;
  if (url.port != (url.tls ? 443 : 80)) hostHeader += ":" + std::to_string(url.port);
  std::string req = std::string("POST ") + kPath + " HTTP/1.1\r\nHost: " + hostHeader + "\r\nUser-Agent: " + kLibraryVersion +
                    "\r\nContent-Type: application/json\r\nAccept: application/json\r\nConnection: close\r\nContent-Length: " + std::to_string(body.size()) +
                    "\r\n\r\n" + body;

  Stream& s = p.stream();
  uint32_t t0 = p.millis();
  std::string err;
  if (!s.connect(url.host, url.port, url.tls, timeoutMs, err)) {
    s.stop();
    return failed(S::NotReachable, "Benchlink is not reachable at " + url.host + (err.empty() ? "" : " (" + err + ")") + ". Check the address and the network, then try again: the link or code still works.");
  }
  // esp_tls does not bound the name lookup, for example: with no time left nothing is sent, because the
  // hub would use up the link for an answer that nobody waits for
  if (since(p.millis(), t0) >= timeoutMs) {
    s.stop();
    return failed(S::NotReachable, "Connecting to " + url.host + " took too long. Check the network, then try again: the link or code still works.");
  }
  std::string raw, answer;
  int status = 0, got = 0;
  if (s.write((const uint8_t*)req.data(), req.size())) {
    t0 = p.millis();  // the answer gets its full time, however long connecting took
    uint8_t buf[512];
    while (!got && since(p.millis(), t0) < timeoutMs && raw.size() <= kMaxAnswer + 4096) {
      int n = s.read(buf, sizeof buf);
      if (n > 0) raw.append((const char*)buf, (size_t)n);
      if (n) got = bodyOf(raw, n < 0, status, answer);
      else p.sleepMs(5);
    }
  }
  s.stop();
  static const char* const kUnsure = " The link or code may be used up: make a new one. If the device is already in the dashboard's list, delete it there.";
  if (got <= 0) return failed(S::Failed, std::string("Benchlink did not answer completely.") + kUnsure);

  JsonDocument a;
  bool json = !deserializeJson(a, answer);
  if (status != 200) {
    std::string why = json ? std::string(a["error"] | "") : "";
    if (why.empty()) why = url.host + " answered with HTTP " + std::to_string(status) + ": is this the address of benchlink, and may devices reach it?";
    return failed(status == 410 ? S::Refused : S::Failed, why);
  }
  PairResult r;
  r.deviceId = a["device_id"] | "";
  r.key = a["key"] | "";
  r.label = a["label"] | "";
  r.hubUrl = a["hub_url"] | "";
  if (!json || r.deviceId.empty() || r.key.empty()) return failed(S::Failed, std::string("Benchlink answered without a key.") + kUnsure);
  Url check;
  if (!parseHubUrl(r.hubUrl, check, err) || (url.tls && !check.tls)) r.hubUrl = (url.tls ? "wss://" : "ws://") + hostHeader;
  r.status = S::Ok;
  return r;
}

}  // namespace benchlink
