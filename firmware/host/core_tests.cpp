// Unit tests for the portable helpers and the manifest. The protocol itself is tested end to end
// against the device test tool (test_firmware.py).
#include <cmath>
#include <cstdio>
#include <cstring>
#include <string>

#include "PosixPlatform.h"
#include "benchlink/Device.h"
#include "benchlink/Pair.h"
#include "benchlink/Util.h"

#if defined(__GLIBC__) && !defined(__SANITIZE_ADDRESS__)
#include <malloc.h>
static size_t heapUsed() { struct mallinfo2 m = mallinfo2(); return m.uordblks + m.hblkhd; }
#define HEAP_CHECKS 1
#else
static size_t heapUsed() { return 0; }
#define HEAP_CHECKS 0
#endif
#include <sys/mman.h>

static int failures = 0, checks = 0;
#define CHECK(cond)                                                     \
  do {                                                                  \
    checks++;                                                           \
    if (!(cond)) failures++, fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond); \
  } while (0)

using namespace benchlink;

static std::string hex(const uint8_t* d, size_t n) {
  std::string s;
  char b[3];
  for (size_t i = 0; i < n; i++) snprintf(b, 3, "%02x", d[i]), s += b;
  return s;
}

static std::string sha1hex(const std::string& s) {
  uint8_t out[20];
  sha1((const uint8_t*)s.data(), s.size(), out);
  return hex(out, 20);
}

/** A board with external memory and a hub in the same process: what is not asked from bigAlloc counts
 *  as internal memory, measured at every write to the hub. */
class FakeBoard : public Platform, public Stream {
 public:
  std::string in, out;        // to the device, from the device (unmasked text frames)
  size_t base = 0, peak = 0;  // the normal heap: before, and the most while something was sent
  size_t big = 0, bigPeak = 0, bigLimit = SIZE_MAX;
  uint32_t now = 0;

  uint32_t millis() override { return now += 1; }
  uint32_t random32() override { return 0; }  // the frames' mask: what the device sends stays readable
  void sleepMs(uint32_t) override {}
  Stream& stream() override { return *this; }
  void* bigAlloc(size_t n) override {
    if (big + n > bigLimit) return nullptr;
    size_t* p = (size_t*)mmap(nullptr, n + 16, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    big += n;
    if (big > bigPeak) bigPeak = big;
    return p[0] = n, p[1] = n + 16, p + 2;
  }
  void* bigRealloc(void* old, size_t n) override {
    if (old && n <= ((size_t*)old)[-2]) return big -= ((size_t*)old)[-2] - n, ((size_t*)old)[-2] = n, old;  // smaller: never fails
    void* p = bigAlloc(n);
    if (!p || !old) return p;
    size_t had = ((size_t*)old)[-2];
    memcpy(p, old, had < n ? had : n);
    bigFree(old);
    return p;
  }
  void bigFree(void* p) override {
    if (!p) return;
    size_t* b = (size_t*)p - 2;
    big -= *b;
    munmap(b, b[1]);
  }

  bool connect(const std::string&, uint16_t, bool, uint32_t, std::string&) override { return true; }
  bool connected() override { return true; }
  bool write(const uint8_t* data, size_t len) override {
    if (measuring) {
      size_t h = heapUsed();
      if (h > base && h - base > peak) peak = h - base;
      sent += len;
      if (keep.size() < 200) keep.append((const char*)data, len < 200 ? len : 200);
      return true;
    }
    out.append((const char*)data, len);
    size_t at = out.find("Sec-WebSocket-Key: ");
    if (at != std::string::npos && out.find("\r\n\r\n") != std::string::npos) {
      std::string k = out.substr(at + 19, 24) + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
      uint8_t d[20];
      sha1((const uint8_t*)k.data(), k.size(), d);
      in = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + base64Encode(d, 20) + "\r\n\r\n";
      std::string().swap(out);
      measure();  // what follows is the hello
    }
    return true;
  }
  int read(uint8_t* buf, size_t len) override {
    size_t n = in.size() < len ? in.size() : len;
    memcpy(buf, in.data(), n);
    in.erase(0, n);
    return (int)n;
  }
  void stop() override {}
  void hubSays(const std::string& text) {
    in += '\x81';
    if (text.size() < 126) in += (char)text.size();
    else in += '\x7e', in += (char)(text.size() >> 8), in += (char)text.size();
    in += text;
  }
  void measure() { keep.reserve(512), keep.clear(), peak = 0, sent = 0, base = heapUsed(), measuring = true; }
  bool measuring = false;
  size_t sent = 0;
  std::string keep;  // the start of what was sent while measuring
};

static void bigMemoryTests() {
  static const char* kWelcome = "{\"type\":\"welcome\",\"protocol\":1,\"device_id\":\"dev1\"}";
  FakeBoard b;
  Device bl(b);
  bl.hub("ws://hub").device("dev1", "key").onEmergencyStop([] {}).onLog([](LogLevel, const char*) {});
  std::string text(450, 'x');
  for (int i = 0; i < 45; i++) bl.action(("act_" + std::to_string(i)).c_str(), text.c_str()).number("a", 0, 1, "V", "one").string("b").handler([](Args&, Reply&) {});
  bl.action("list", "x").handler([](Args&, Reply& r) {
    JsonArray a = r.json()["values"].to<JsonArray>();
    for (int i = 0; i < 8000; i++) a.add(i);
  });
  bl.action("echo", "x").array("list", "{\"type\":\"array\"}").handler([](Args& a, Reply& r) { r.json()["n"] = a.array("list").size(); });
  CHECK(bl.begin());
  bl.loop();  // connects and sends hello
  CHECK(b.sent > 25000 && b.keep.find("\"hello\"") != std::string::npos);
  CHECK(b.bigPeak > 25000);
  if (HEAP_CHECKS) CHECK(b.peak < 2048);
  size_t helloPeak = b.peak;
  b.hubSays(kWelcome);
  bl.loop();
  CHECK(bl.online());

  b.measure();
  b.hubSays("{\"type\":\"request\",\"id\":\"r1\",\"action\":\"list\",\"args\":{}}");
  bl.loop();
  CHECK(b.sent > 38000 && b.keep.find("\"ok\":true") != std::string::npos);
  if (HEAP_CHECKS) CHECK(b.peak < 2048);
  printf("internal memory: %u bytes for a hello, %u for a large answer (%u in big memory)\n", (unsigned)helloPeak, (unsigned)b.peak, (unsigned)b.bigPeak);

  // a large request, in many reads
  std::string list = "[0";
  for (int i = 0; i < 9000; i++) list += ",7";
  b.hubSays("{\"type\":\"request\",\"id\":\"r2\",\"action\":\"echo\",\"args\":{\"list\":" + list + "]}}");
  b.measure();
  bl.loop();
  CHECK(b.keep.find("\"n\":9001") != std::string::npos);

  // not enough memory: an error, never a cut answer
  b.bigLimit = b.big + 20000;
  b.hubSays("{\"type\":\"request\",\"id\":\"r3\",\"action\":\"list\",\"args\":{}}");
  b.measure();
  bl.loop();
  CHECK(b.keep.find("not enough memory") != std::string::npos && bl.online());
  b.bigLimit = SIZE_MAX;
  size_t before = b.big;
  for (int i = 0; i < 20; i++) b.hubSays("{\"type\":\"request\",\"id\":\"r4\",\"action\":\"list\",\"args\":{}}"), bl.loop();
  CHECK(b.big <= before + 4096);  // everything is given back
}

/** A request as the hub sends it; its argument has this many levels of lists. */
static std::string nested(const char* id, const char* action, int levels) {
  return std::string("{\"type\":\"request\",\"id\":\"") + id + "\",\"action\":\"" + action + "\",\"args\":{\"list\":" + std::string(levels, '[') + "7" + std::string(levels, ']') + "}}";
}

static void nestingTests() {
  FakeBoard b;
  Device bl(b);
  int stops = 0, ran = 0;
  bl.hub("ws://hub").device("dev1", "key").onEmergencyStop([&] { stops++; }).onLog([](LogLevel, const char*) {});
  bl.action("deep", "x").array("list", "{\"type\":\"array\"}").handler([&](Args& a, Reply& r) {
    int n = 0;
    for (JsonVariantConst v = a.array("list"); v.is<JsonArrayConst>(); v = v[0]) n++;
    ran++;
    r.json()["levels"] = n;
  });
  // the answer goes out in chunks; meanwhile the hub asks for something else
  static uint8_t blob[8000];
  std::string meanwhile;
  bl.action("large", "x").handler([&](Args&, Reply& r) { r.file("a.bin", "application/octet-stream", blob, sizeof blob), b.hubSays(meanwhile); });
  CHECK(bl.begin());
  bl.loop();
  b.hubSays("{\"type\":\"welcome\",\"protocol\":1,\"device_id\":\"dev1\",\"features\":[\"files\"],\"chunk_bytes\":1024}");
  bl.loop();
  CHECK(bl.online());
  auto ask = [&](const std::string& request) {
    b.measuring = false, b.out.clear();
    b.hubSays(request);
    for (int i = 0; i < 3; i++) bl.loop();
    return b.out;
  };
  auto has = [](const std::string& s, const char* what) { return s.find(what) != std::string::npos; };

  CHECK(has(ask(nested("r1", "deep", 12)), "\"levels\":12"));
  std::string no = ask(nested("r2", "deep", 13));
  CHECK(has(no, "\"id\":\"r2\"") && has(no, "\"ok\":false") && has(no, "takes 12 levels") && ran == 1);
  CHECK(has(ask(nested("r3", "emergency_stop", 40)), "\"ok\":true") && stops == 1);  // whatever its arguments are
  bl.maxNesting(30);
  CHECK(has(ask(nested("r4", "deep", 30)), "\"levels\":30"));

  // a request that waits for a large answer keeps its arguments, and is not copied for it
  meanwhile = nested("r5", "deep", 30);
  std::string both = ask("{\"type\":\"request\",\"id\":\"big\",\"action\":\"large\",\"args\":{}}");
  size_t last = both.rfind("\"chunk\""), answer = both.find("\"id\":\"r5\"");
  CHECK(last != std::string::npos && answer != std::string::npos && answer > last && has(both, "\"levels\":30"));

  std::string list = "[0";
  for (int i = 0; i < 9000; i++) list += ",7";
  const std::string longList = "{\"type\":\"request\",\"id\":\"r6\",\"action\":\"deep\",\"args\":{\"list\":" + list + "]}}";
  auto peak = [&](const std::string& request) { return b.bigPeak = 0, ask(request), b.bigPeak - b.big; };
  size_t direct = peak(longList);
  meanwhile = longList;
  CHECK(peak("{\"type\":\"request\",\"id\":\"big\",\"action\":\"large\",\"args\":{}}") < direct * 3 / 2 && ran == 5);  // one document, not two

  // too little memory for the request: said at once
  b.bigLimit = b.big + 60000;  // room for its text, not for what is read from it
  std::string full = ask(longList);
  CHECK(has(full, "\"id\":\"r6\"") && has(full, "enough memory") && bl.online());
  std::string stop = ask("{\"type\":\"request\",\"id\":\"r7\",\"action\":\"emergency_stop\",\"args\":{\"list\":" + list + "]}}");
  CHECK(has(stop, "\"id\":\"r7\"") && has(stop, "safe state applied") && stops == 2);
  // however little memory there is, a stop that arrives runs
  const std::string plain = "{\"type\":\"request\",\"id\":\"r8\",\"action\":\"emergency_stop\",\"args\":{}}";
  int missed = 0;
  for (size_t left = 200; left < 6000; left += 50) {
    int before = stops;
    b.bigLimit = b.big + left;
    ask(plain);
    missed += stops != before + 1;
  }
  CHECK(missed == 0 && bl.online());
  b.bigLimit = SIZE_MAX;
  CHECK(has(ask(plain), "safe state applied"));
}

/** benchlink over HTTP on a slow network. */
class SlowHub : public Platform, public Stream {
 public:
  uint32_t now = 0, connectMs = 0, answerMs = 0, sentAt = 0;
  std::string out, in;
  uint32_t millis() override { return now; }
  uint32_t random32() override { return 0; }
  void sleepMs(uint32_t ms) override { now += ms; }
  Stream& stream() override { return *this; }
  bool connect(const std::string&, uint16_t, bool, uint32_t, std::string&) override { return now += connectMs, true; }
  bool connected() override { return true; }
  bool write(const uint8_t* d, size_t n) override {
    out.append((const char*)d, n), sentAt = now;
    std::string body = "{\"device_id\":\"psu\",\"key\":\"secret\",\"label\":\"PSU\",\"hub_url\":\"wss://hub.example.com\"}";
    in = "HTTP/1.1 200 OK\r\nContent-Length: " + std::to_string(body.size()) + "\r\n\r\n" + body;
    return true;
  }
  int read(uint8_t* buf, size_t len) override {
    if (out.empty() || now - sentAt < answerMs) return 0;
    size_t n = in.size() < len ? in.size() : len;
    memcpy(buf, in.data(), n);
    in.erase(0, n);
    return (int)n;
  }
  void stop() override {}
};

static void pairTests() {
  using S = PairResult::Status;
  auto with = [](SlowHub& h) { return pair(h, "12345678", "PSU", "", "hub.example.com"); };
  SlowHub fast;
  PairResult r = with(fast);
  CHECK(r.ok() && r.key == "secret" && r.deviceId == "psu");
  SlowHub late;  // connected only when the time was over: the link must not be used up
  late.connectMs = 15100;
  r = with(late);
  CHECK(r.status == S::NotReachable && late.out.empty() && r.error.find("still works") != std::string::npos);
  SlowHub slow;  // the answer has its own time
  slow.connectMs = 14000, slow.answerMs = 14000;
  CHECK(with(slow).ok());
  SlowHub silent;
  silent.answerMs = 100000;
  r = with(silent);
  CHECK(r.status == S::Failed && !silent.out.empty() && silent.now < 16000);
}

int main() {
  nestingTests();
  pairTests();
  bigMemoryTests();
  // base64
  CHECK(base64Encode((const uint8_t*)"", 0) == "");
  CHECK(base64Encode((const uint8_t*)"f", 1) == "Zg==");
  CHECK(base64Encode((const uint8_t*)"fo", 2) == "Zm8=");
  CHECK(base64Encode((const uint8_t*)"foo", 3) == "Zm9v");
  CHECK(base64Encode((const uint8_t*)"foobar", 6) == "Zm9vYmFy");
  CHECK(base64Length(0) == 0 && base64Length(1) == 4 && base64Length(3) == 4 && base64Length(4) == 8);

  // SHA-1 (FIPS 180 test vectors) and the RFC 6455 handshake example
  CHECK(sha1hex("abc") == "a9993e364706816aba3e25717850c26c9cd0d89d");
  CHECK(sha1hex("") == "da39a3ee5e6b4b0d3255bfef95601890afd80709");
  CHECK(sha1hex("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq") == "84983e441c3bd26ebaae4aa1f95129e5e54670f1");
  CHECK(sha1hex(std::string(1000, 'a')) == "291e9a6c66994949b57ba5e650361e98fc36b1ba");
  std::string k = std::string("dGhlIHNhbXBsZSBub25jZQ==") + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
  uint8_t d[20];
  sha1((const uint8_t*)k.data(), k.size(), d);
  CHECK(base64Encode(d, 20) == "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=");

  // URLs
  Url u;
  std::string err;
  CHECK(parseHubUrl("wss://benchlink.example.com", u, err) && u.tls && u.host == "benchlink.example.com" && u.port == 443 && u.path == "/device/connect");
  CHECK(parseHubUrl("ws://192.168.1.5:8799/", u, err) && !u.tls && u.host == "192.168.1.5" && u.port == 8799 && u.path == "/device/connect");
  CHECK(parseHubUrl("wss://h.example/device/connect?x=1", u, err) && u.path == "/device/connect?x=1");
  CHECK(parseHubUrl("ws://h:1/sub/device/connect", u, err) && u.path == "/sub/device/connect");
  CHECK(parseHubUrl("ws://[::1]:8799", u, err) && u.host == "::1" && u.port == 8799 && u.path == "/device/connect");
  CHECK(parseHubUrl("wss://[2001:db8::1]/x", u, err) && u.host == "2001:db8::1" && u.port == 443 && u.path == "/x/device/connect");
  CHECK(!parseHubUrl("ws://[::1", u, err));
  CHECK(!parseHubUrl("ws://h:80x", u, err));
  CHECK(!parseHubUrl("http://h", u, err));
  CHECK(!parseHubUrl("ws://h:99999", u, err));
  CHECK(!parseHubUrl("wss://", u, err));

  // time
  double t = 0;
  CHECK(parseIsoTime("2026-12-15T10:00:00.000Z", t) && std::fabs(t - 1797328800.0) < 1e-6);
  CHECK(parseIsoTime("1970-01-01T00:00:00Z", t) && t == 0);
  CHECK(parseIsoTime("2000-02-29T12:30:15.5Z", t) && std::fabs(t - 951827415.5) < 1e-6);
  CHECK(!parseIsoTime("yesterday", t));
  CHECK(!parseIsoTime("2026-12-15T10:00:00+01:00", t));
  // timestamps keep their milliseconds, also for values a float holds exactly (1797521024 = 128 * n)
  CHECK(formatUnixTime(1797521024.0) == "1797521024.000");
  CHECK(formatUnixTime(1797521220.5734) == "1797521220.573");
  {
    JsonDocument d;
    d["t"] = serialized(formatUnixTime(1797521024.0));
    std::string out;
    serializeJson(d, out);
    CHECK(out == "{\"t\":1797521024.000}");
    JsonDocument back;
    CHECK(!deserializeJson(back, out) && std::fabs(back["t"].as<double>() - 1797521024.0) < 1e-6);
  }

  // string length as the hub counts it (UTF-16 units)
  CHECK(utf16Length("") == 0 && utf16Length("abc") == 3);
  CHECK(utf16Length("\xd0\x9f\xd1\x80\xd0\xb8") == 3);  // "При": 6 bytes, 3 characters
  CHECK(utf16Length("\xe2\x82\xac") == 1);                 // euro sign
  CHECK(utf16Length("\xf0\x9f\x94\x8c") == 2);            // an emoji is a surrogate pair

  // wrap-around of millis()
  CHECK(since(5, 0xFFFFFFFBu) == 10);

  // configuration checks and the manifest
  PosixPlatform p;
  p.verbose = false;
  {
    Device bl(p);
    bl.hub("ws://127.0.0.1:1").device("ok-id", "key");
    CHECK(!bl.begin());  // no emergency stop handler
  }
  {
    Device bl(p);
    bl.hub("ws://127.0.0.1:1").device("Bad ID", "key").onEmergencyStop([] {});
    CHECK(!bl.begin());
  }
  {
    Device bl(p);
    bl.hub("ws://127.0.0.1:1").device("dev1", "key").onEmergencyStop([] {});
    bl.action("Bad-Name", "x").handler([](Args&, Reply&) {});
    CHECK(!bl.begin());
  }
  {
    Device bl(p);
    bl.hub("ws://127.0.0.1:1").device("dev1", "key").onEmergencyStop([] {});
    bl.describe("power_supply", "test").vendor("v").model("m").trait("power_output/1");
    bl.action("set", "Set it").mutating().access(Access::Explicit).confirm().ui("Output").order(2)
        .number("volts", 0, 30, "V", "Voltage").required().widget("slider").step(0.1).channel("out1.v_set")
        .choice("mode", {"CV", "CC"})
        .handler([](Args&, Reply&) {});
    bl.localUrl("http://192.0.2.10");
    bl.telemetry("out1.v", "V", "Voltage").every(1000, [] { return 1.0; });
    CHECK(bl.begin());
    CHECK(bl.begin());  // twice is harmless: emergency_stop is not added again
    JsonDocument m;
    CHECK(!deserializeJson(m, bl.manifestJson()));
    JsonArray acts = m["actions"];
    CHECK(acts.size() == 2);
    CHECK(std::string(acts[1]["name"] | "") == "emergency_stop" && acts[1]["mutating"] == true);
    JsonObject set = acts[0];
    CHECK(std::string(set["access"] | "") == "explicit" && set["confirm"] == true && set["mutating"] == true);
    CHECK(std::string(set["ui"]["group"] | "") == "Output" && set["ui"]["order"] == 2);
    JsonObject schema = set["input_schema"];
    CHECK(schema["additionalProperties"] == false && std::string(schema["required"][0] | "") == "volts");
    CHECK(schema["properties"]["volts"]["maximum"] == 30 && std::string(schema["properties"]["volts"]["ui"]["widget"] | "") == "slider");
    CHECK(std::string(schema["properties"]["volts"]["ui"]["channel"] | "") == "out1.v_set");
    CHECK(std::string(schema["properties"]["mode"]["enum"][1] | "") == "CC");
    CHECK(std::string(m["traits"][0] | "") == "power_output/1" && std::string(m["telemetry"][0]["unit"] | "") == "V");
    CHECK(bl.status() == "offline: connecting; retry in 0 s");
    CHECK(std::string(m["local_url"] | "") == "http://192.0.2.10");
    CHECK(bl.range("set", "volts", 0, 12) && !bl.range("set", "mode", 0, 1) && !bl.range("set", "nothing", 0, 1) && !bl.range("nothing", "volts", 0, 1));
    CHECK(!deserializeJson(m, bl.manifestJson()) && m["actions"][0]["input_schema"]["properties"]["volts"]["maximum"] == 12);
  }

  {
    Device bl(p);
    bl.hub("ws://127.0.0.1:1").device("dev1", "key").onEmergencyStop([] {});
    const char* steps = R"({"type":"array","maxItems":50,"items":{"type":"object","properties":{"v":{"type":"number"}}},"x-own":[1,2]})";
    bl.outputs(false);
    bl.action("run", "x").array("steps", steps).required().object("options", R"({"type":"object"})").handler([](Args&, Reply&) {});
    bl.action("capture", "x").access(Access::Explicit).accessMin(Access::Normal).category("camera").uses("audio", "microphone").history().handler([](Args&, Reply&) {});
    bl.action("start", "x").mutating().checkAction("plain").string("battery").optionsFrom("list", "batteries").handler([](Args&, Reply&) {});
    bl.action("plain", "x").accessMin(Access::Dashboard).handler([](Args&, Reply&) {});  // not looser: left out
    CHECK(bl.begin());
    std::string text = bl.manifestJson();
    CHECK(text.find(std::string("\"steps\":") + steps) != std::string::npos);  // byte for byte as given
    JsonDocument m;
    CHECK(!deserializeJson(m, text, DeserializationOption::NestingLimit(20)));
    CHECK(m["outputs"] == false && std::string(m["actions"][0]["input_schema"]["required"][0] | "") == "steps");
    JsonObject c = m["actions"][1];
    CHECK(std::string(c["access_min"] | "") == "normal" && std::string(c["category"] | "") == "camera" && c["history"] == true && std::string(c["uses"]["audio"] | "") == "microphone");
    CHECK(m["actions"][3]["access_min"].isNull() && m["actions"][3]["history"].isNull() && m["actions"][3]["category"].isNull() && m["actions"][3]["check_action"].isNull());
    JsonObject from = m["actions"][2]["input_schema"]["properties"]["battery"]["ui"]["options_from"];
    CHECK(std::string(m["actions"][2]["check_action"] | "") == "plain" && std::string(from["action"] | "") == "list" && std::string(from["items"] | "") == "batteries" &&
          std::string(from["value"] | "") == "id" && std::string(from["label"] | "") == "name");
  }
  for (const char* bad : {"not json", "{\"type\":\"object\"}", "[]"}) {
    Device bl(p);
    bl.hub("ws://127.0.0.1:1").device("dev1", "key").onEmergencyStop([] {});
    bl.action("run", "x").array("steps", bad).handler([](Args&, Reply&) {});
    CHECK(!bl.begin());  // a schema that is no JSON, or not of a list
  }
  {
    Device bl(p);
    bl.hub("ws://127.0.0.1:1").device("dev1", "key").onEmergencyStop([] {});
    std::string text(1000, 'x');  // 70 actions with 1000-character descriptions
    for (int i = 0; i < 70; i++) bl.action(("act_" + std::to_string(i)).c_str(), text.c_str()).handler([](Args&, Reply&) {});
    CHECK(!bl.begin());  // manifest above the hub's 64 KiB
  }
  {
    JsonDocument d;
    deserializeJson(d, "{\"a\": 5.0, \"b\": 7, \"c\": true, \"s\": \"x\"}");
    Args a(d.as<JsonObjectConst>());
    CHECK(a.integer("a") == 5 && a.integer("b") == 7 && a.number("b") == 7.0 && a.integer("missing", -1) == -1);
    CHECK(a.boolean("c") && !a.boolean("s") && std::string(a.string("s")) == "x" && a.has("a") && !a.has("zz"));
  }

  {
    // 120 samples of 32 channels with 64-character names do not fit one 256 KiB frame
    JsonDocument msg;
    msg["type"] = "telemetry";
    JsonArray samples = msg["samples"].to<JsonArray>();
    for (int i = 0; i < 120; i++) {
      JsonObject smp = samples.add<JsonObject>();
      smp["t"] = 1765862400.0 + i;
      JsonObject v = smp["values"].to<JsonObject>();
      for (int c = 0; c < 32; c++) v[std::string(62, 'a' + c % 26) + std::to_string(c % 10) + "x"] = 1;
    }
    size_t limit = 262144 - 1024;
    CHECK(measureJson(msg) > limit);
    size_t dropped = fitTelemetryBatch(msg, limit);
    CHECK(dropped > 0 && measureJson(msg) <= limit);
    CHECK(msg["samples"].size() == 120 - dropped);
    CHECK(msg["samples"][msg["samples"].size() - 1]["t"] == 1765862400.0 + 119);  // the newest stay
    JsonDocument small;
    small["samples"].to<JsonArray>().add<JsonObject>()["t"] = 1;
    CHECK(fitTelemetryBatch(small, 10) == 0 && small["samples"].size() == 1);  // never below one
  }

  printf("%d checks, %d failed\n", checks, failures);
  return failures ? 1 : 0;
}
