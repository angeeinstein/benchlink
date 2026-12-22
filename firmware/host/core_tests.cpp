// Unit tests for the portable helpers and the manifest. The protocol itself is tested end to end
// against the device test tool (test_firmware.py).
#include <cmath>
#include <cstdio>
#include <cstring>
#include <string>

#include "PosixPlatform.h"
#include "benchlink/Device.h"
#include "benchlink/Util.h"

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

int main() {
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
