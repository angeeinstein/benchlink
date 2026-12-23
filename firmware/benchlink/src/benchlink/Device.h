// The benchlink device: connection to the hub, protocol v1, actions, telemetry, events and the
// safety rules (docs/PROTOCOL.md, docs/DEVICE_SDK.md). Portable C++: no Arduino or ESP-IDF calls.
#pragma once

#include <ArduinoJson.h>

#include <cstddef>
#include <cstdint>
#include <functional>
#include <initializer_list>
#include <list>
#include <string>
#include <utility>
#include <vector>

#include "Platform.h"
#include "Util.h"
#include "WebSocket.h"

namespace benchlink {

/** Who may run an action (PROTOCOL.md 3.1); enforced by the hub. */
constexpr const char* kLibraryVersion = "benchlink-esp32/0.11.0";

enum class Access { Normal, Explicit, Dashboard, None };
/** Event level (PROTOCOL.md 3.9). */
enum class Level { Info, Warning, Alarm };

class Device;
struct Slot;

/** The arguments of a request, already checked against the action's schema. */
class Args {
 public:
  explicit Args(JsonObjectConst o) : o_(o) {}
  bool has(const char* name) const { return !o_[name].isNull(); }
  double number(const char* name, double def = 0) const { return o_[name].is<double>() ? o_[name].as<double>() : def; }
  long integer(const char* name, long def = 0) const { return o_[name].is<double>() ? (long)o_[name].as<double>() : def; }  // 5.0 counts
  bool boolean(const char* name, bool def = false) const { return o_[name].is<bool>() ? o_[name].as<bool>() : def; }
  const char* string(const char* name, const char* def = "") const { return o_[name].is<const char*>() ? o_[name].as<const char*>() : def; }
  /** Structured arguments (ActionBuilder::object, array): their type is checked, their content is yours
   *  to check. Empty when the argument was not given: for (JsonObjectConst step : a.array("steps")) ...
   *  To keep one, write it as text (serializeJson): copying it into another JsonDocument takes several
   *  hundred bytes of the task's stack for every level of nesting. */
  JsonObjectConst object(const char* name) const { return o_[name].as<JsonObjectConst>(); }
  JsonArrayConst array(const char* name) const { return o_[name].as<JsonArrayConst>(); }
  JsonObjectConst raw() const { return o_; }

 private:
  JsonObjectConst o_;
};

/** Who sent a request (PROTOCOL.md 3.4), for the device's own log. Never decide anything on it: the hub
 *  has checked the access already. Fields are empty when the hub did not say. */
struct By {
  std::string source;  // "mcp" (an AI agent) or "dashboard" (a person there)
  std::string user;    // the login of the person
  std::string client;  // the AI agent's name, e.g. "Claude"
  /** For a log line: the AI agent's name, else the person's login, else the source ("" if nothing is known). */
  const std::string& name() const { return !client.empty() ? client : !user.empty() ? user : source; }
};

/**
 * The answer to one request. A handler fills it (text, json, image) and either returns (the
 * library sends it), calls error(), or calls defer() to finish it later from loop() with send()
 * or error(). Copies refer to the same answer; it becomes inactive once sent, cancelled by the
 * hub, ended by emergency_stop or dropped with the connection.
 */
class Reply {
 public:
  Reply() = default;
  Reply& text(const std::string& t);
  /** A json item; fill the returned object: r.json()["celsius"] = 21.5 */
  JsonObject json();
  /** A json item holding any value (array, number, ...); fill the returned variant. */
  JsonVariant jsonValue();
  /** An image (or other bytes, see mime). The data must stay valid until the reply is sent;
   *  large ones are sent in chunks without copying. One per reply. */
  Reply& image(const uint8_t* data, size_t len, const char* mime = "image/png");
  /** Large text sent in chunks without copying (e.g. a CSV buffer). Same rules as image(). */
  Reply& largeText(const char* data, size_t len);
  /** A file with its name, e.g. a recording: r.file("run 12.csv", "text/csv", data, len). The dashboard
   *  offers it as a download, an AI agent gets its size and first lines. Same rules as image(). */
  Reply& file(const char* name, const char* mime, const void* data, size_t len);
  void send();
  void error(const std::string& message);
  /** Keep the request open after the handler returns; finish it later with send()/error(). */
  Reply& defer();
  bool active() const;
  /** The request id, and the action it is for. */
  std::string id() const;
  std::string action() const;
  /** Who asked, also for an emergency stop: "Output on, by " + r.by().name(). Read it before the
   *  answer is sent: a Reply that is no longer active knows nothing. */
  By by() const;

 private:
  friend class Device;
  Reply(Device* d, int slot, uint32_t gen) : d_(d), slot_(slot), gen_(gen) {}
  Device* d_ = nullptr;
  int slot_ = -1;
  uint32_t gen_ = 0;
};

using Handler = std::function<void(Args&, Reply&)>;
using CancelHandler = std::function<void(Reply&)>;
/** An emergency stop that says itself what happened (Device::onEmergencyStop). */
using StopHandler = std::function<void(Reply&)>;

struct ArgSpec {
  std::string name, type, description, unit, widget, channel;
  std::string optAction, optItems, optValue, optLabel;  // optionsFrom()
  std::string schema;  // object and array: the JSON schema as given
  double min = 0, max = 0, step = 0;
  bool hasMin = false, hasMax = false, required = false;
  size_t maxLength = 0;
  std::vector<std::string> choices;
};

struct ActionSpec {
  std::string name, description;
  bool mutating = false;
  Access access = Access::Normal, accessMin = Access::None;
  bool confirm = false, history = false, hasAccessMin = false, concurrent = false;
  std::string category, checkAction;
  std::vector<std::pair<std::string, std::string>> uses;
  std::string uiGroup, uiWidget, uiUnit, uiLabel;
  double uiOrder = 0;
  bool hasOrder = false;
  std::vector<ArgSpec> args;
  Handler handler;
  CancelHandler onCancel;
};

/** Builds an action: bl.action("set_heater", "...").mutating().number("percent", 0, 100, "%").required().handler(...) */
class ActionBuilder {
 public:
  ActionBuilder(Device& d, size_t index) : d_(d), i_(index) {}
  ActionBuilder& mutating(bool m = true);
  ActionBuilder& access(Access a);
  /** The loosest level the owner may choose for it in the dashboard, looser than access(). Without it
   *  the owner can only make the action stricter. */
  ActionBuilder& accessMin(Access a);
  /** What it uses, e.g. "camera": the owner sets the access of AI agents per category. */
  ActionBuilder& category(const char* c);
  /** With this argument it uses another category as well: .uses("audio", "microphone"). */
  ActionBuilder& uses(const char* argument, const char* category);
  /** Keep its results in the measurement history although it is mutating (a measurement that also
   *  switches something). Actions that are not mutating are kept anyway. */
  ActionBuilder& history(bool h = true);
  /** It may run beside another action: for one that waits long (until a program or a charge has ended)
   *  with Reply::defer(). The hub sends it at once instead of after the running action, at most two at
   *  a time, so a wait holds up nobody. Handlers still run one after the other in loop(). */
  ActionBuilder& concurrent(bool c = true);
  /** The dashboard asks before running it. */
  ActionBuilder& confirm(bool c = true);
  /** The dashboard first runs this action, which only reads, with the same arguments: its text is in the
   *  question ("4 cells, to 16.80 V at 2.50 A"), and when it answers with an error nothing is started. */
  ActionBuilder& checkAction(const char* name);
  /** Dashboard hints: section, widget ("readout": show the result inside the action), unit, label, order. */
  ActionBuilder& ui(const char* group, const char* widget = nullptr);
  ActionBuilder& unit(const char* u);
  ActionBuilder& label(const char* l);
  ActionBuilder& order(double o);

  ActionBuilder& number(const char* name, const char* description = nullptr);
  ActionBuilder& number(const char* name, double min, double max, const char* unit = nullptr, const char* description = nullptr);
  ActionBuilder& integer(const char* name, long min, long max, const char* unit = nullptr, const char* description = nullptr);
  ActionBuilder& boolean(const char* name, const char* description = nullptr);
  ActionBuilder& string(const char* name, size_t maxLength = 256, const char* description = nullptr);
  ActionBuilder& choice(const char* name, std::initializer_list<const char*> values, const char* description = nullptr);
  /** A structured argument with its JSON schema, which reaches AI agents and the dashboard as it is:
   *  .array("steps", R"({"type":"array","maxItems":50,"items":{"type":"object",...}})"). The library
   *  checks that it is an object or a list; its content is the handler's to check. How deep it may be
   *  nested: Device::maxNesting(). */
  ActionBuilder& object(const char* name, const char* schemaJson);
  ActionBuilder& array(const char* name, const char* schemaJson);
  /** Modifiers for the argument added last (object and array: only required()). */
  ActionBuilder& required();
  ActionBuilder& widget(const char* w);  // "slider" (numbers with min and max), "toggle", "number"
  ActionBuilder& step(double s);
  /** The telemetry channel with the argument's current value, so a control on a bench shows it; "{relay}"
   *  in the name stands for the action's argument "relay" ("relay{relay}.on"). */
  ActionBuilder& channel(const char* c);
  /** Text and numbers: the dashboard offers a list instead of a field. It calls `action`, which only reads
   *  and needs no arguments, and takes the entries from the list `items` in its JSON answer:
   *  .string("battery").optionsFrom("list_batteries", "batteries") shows "name" and sends "id". */
  ActionBuilder& optionsFrom(const char* action, const char* items, const char* value = "id", const char* label = "name");

  ActionBuilder& handler(Handler h);
  /** Called when the hub cancels a deferred request of this action (timeout). */
  ActionBuilder& onCancel(CancelHandler h);

 private:
  ActionSpec& spec();
  ArgSpec& last();
  Device& d_;
  size_t i_;
};

struct ChannelSpec {
  std::string name, unit, label;
  uint32_t periodMs = 1000;
  std::function<double()> read;
  uint32_t nextDue = 0;
};

class TelemetryBuilder {
 public:
  TelemetryBuilder(Device& d, size_t index) : d_(d), i_(index) {}
  /** Sample every ms milliseconds with read(); NaN is sent as null. */
  TelemetryBuilder& every(uint32_t ms, std::function<double()> read);

 private:
  Device& d_;
  size_t i_;
};

/** ArduinoJson's memory: the platform's, so big documents go into PSRAM where there is some. */
class JsonMemory : public ArduinoJson::Allocator {
 public:
  explicit JsonMemory(Platform& p) : p_(p) {}
  void* allocate(size_t n) override { return p_.bigAlloc(n); }
  void deallocate(void* p) override { p_.bigFree(p); }
  void* reallocate(void* p, size_t n) override { return p_.bigRealloc(p, n); }

 private:
  Platform& p_;
};

struct Slot {
  bool used = false;
  bool deferred = false;
  bool sending = false;  // answered, chunks still going out: no longer the handler's
  uint32_t gen = 0;
  uint32_t since = 0;  // when it came in; for an emergency stop: its answer is due from here
  std::string id, action;
  By by;
  JsonDocument content;
  const uint8_t* blob = nullptr;
  size_t blobLen = 0;
  std::string blobType, blobMime, blobName;
};

/** Drops the oldest samples of a {"type":"telemetry","samples":[...]} message until it fits
 *  maxBytes (keeps at least one); returns how many were dropped. */
size_t fitTelemetryBatch(JsonDocument& msg, size_t maxBytes);

class Device : private WebSocket::Listener {
 public:
  enum class State { Stopped, Waiting, AwaitWelcome, Online };

  explicit Device(Platform& p);

  // -- configuration (before begin) ------------------------------------------------------------
  Device& hub(const std::string& url);
  Device& device(const std::string& id, const std::string& key);
  /** Send the key in hello instead of the Authorization header (PROTOCOL.md 2). */
  Device& keyInHello(bool on = true);
  Device& describe(const std::string& kind, const std::string& description);
  Device& vendor(const std::string& v);
  Device& model(const std::string& m);
  Device& version(const std::string& agentVersion);
  /** The device's own page in its network, e.g. "http://192.0.2.10": the dashboard shows it as a link
   *  ("Open its own page"). Only http and https. May change later: call manifestChanged() then. */
  Device& localUrl(const std::string& url);
  /** A shared convention the device follows, e.g. "power_output/1" (docs/traits). */
  Device& trait(const std::string& t);
  /** false: the device switches nothing (a sensor), so the dashboard shows no STOP button for it.
   *  onEmergencyStop is still required, and STOP ALL still sends it. */
  Device& outputs(bool any);
  /** While a dashboard page watches, the hub asks for faster samples (normally every 250 ms) and every
   *  channel is read that often. fastestMs: never read more often than this, for values that take
   *  long to read; 0: always keep the normal rate. */
  Device& liveValues(uint32_t fastestMs) { return liveMinMs_ = fastestMs, *this; }
  /** How many levels of objects and lists an argument may have (1-100, normally 12); a request with more is
   *  refused with an error. A list of steps, each with a list of steps, has 4. Reading a request takes
   *  about 100 bytes of stack for each level, a handler that copies an argument several hundred, and so
   *  does an answer that is nested as deeply: send stored text with r.json()["program"] = serialized(text). */
  Device& maxNesting(uint8_t levels) { return nesting_ = levels < 1 ? 1 : levels > 100 ? 100 : levels, *this; }
  ActionBuilder action(const char* name, const char* description);
  TelemetryBuilder telemetry(const char* name, const char* unit = nullptr, const char* label = nullptr);
  /** Required: bring the hardware into its safe state (outputs off). Runs at once, also while a
   *  deferred request is open (that request is ended). The library answers "safe state applied",
   *  so use this form only where the outputs are off for sure when fn returns. */
  Device& onEmergencyStop(std::function<void()> fn);
  /** The same for a device that has to check it, e.g. a supply on a serial line: answer with text() or
   *  json() once the safe state is confirmed, or with error(); defer() to do that later from loop().
   *  No answer at all, or none within answerMs (500-8000), becomes an error: nobody is told that a
   *  stop worked when that is not known. Other open requests are ended as with the first form. */
  Device& onEmergencyStop(StopHandler fn, uint32_t answerMs = 2000);
  /** Safe state after the hub has been unreachable for ms (also after boot until connected). */
  Device& onConnectionLost(uint32_t ms, std::function<void()> fn);
  Device& onLog(std::function<void(LogLevel, const char*)> fn);

  /** Check the configuration and start connecting. False (and a log line) if it is incomplete. */
  bool begin();
  /** Call from loop(): never blocks except while connecting (TLS handshake). */
  void loop();
  /** Disconnect and stop reconnecting. */
  void end();

  // -- at run time -----------------------------------------------------------------------------
  /** Unsolicited event; data may be filled in the callback. Queued while offline (last 16). clears: the
   *  names of earlier events that this one resolves, so the dashboard no longer shows them as the
   *  device's alert: event("protection_reset", "reset", Level::Info, {"protection_tripped"}). */
  void event(const char* name, Level level, const std::function<void(JsonObject)>& fill = nullptr, const std::vector<std::string>& clears = {});
  void event(const char* name, const char* message, Level level = Level::Info, const std::vector<std::string>& clears = {});

  /** A new range for a number argument, e.g. after another supply was connected or a limit changed:
   *  range("set_output", "voltage_v", 0, 25). It holds at once, and the hub learns of it (manifestChanged()).
   *  False if there is no such argument. */
  bool range(const char* action, const char* argument, double min, double max);
  /** What the device told the hub about itself has changed (range(), localUrl(), describe(), model()): it is
   *  sent again, at most once a second, without a new connection. A hub that cannot do that
   *  gets a new connection instead, once no request is open. */
  void manifestChanged() { manifestDirty_ = true; }

  State state() const { return state_; }
  bool online() const { return state_ == State::Online; }
  /** Text for a display or serial console, e.g. "online", "offline: hub answered HTTP 401; retry in 60 s". */
  std::string status() const;
  /** The manifest sent in hello (for tests and the serial console). */
  std::string manifestJson() const;
  /** Unix time from the hub's clock (0 until the first welcome). */
  double unixTime() const;

 private:
  friend class Reply;
  friend class ActionBuilder;
  friend class TelemetryBuilder;

  void onWsText(const char* data, size_t len) override;
  void onWsClosed(uint16_t code, const std::string& reason) override;

  void connect();
  void scheduleRetry(uint16_t closeCode, const std::string& why);
  void handleWelcome(JsonObjectConst msg);
  void handleRequest(JsonDocument& doc);
  ActionSpec* specOf(const char* name);
  void startAction(ActionSpec& spec, const std::string& id, JsonObjectConst args, JsonVariantConst by);
  void handleCancel(JsonObjectConst msg);
  void runEmergencyStop(Reply& r);
  void checkStops();
  bool validateArgs(const ActionSpec& a, JsonObjectConst args, std::string& err) const;
  int allocSlot(const std::string& id, const std::string& action);
  void fillManifest(JsonObject m) const;
  void runWaiting();
  void setLive(JsonObjectConst msg);
  void endLive();
  Slot* slotOf(const Reply& r);
  void finish(Slot& s, bool ok, const std::string& error);
  void freeSlot(Slot& s);
  void dropAllSlots(const char* why);
  bool sendJson(const JsonDocument& doc);
  void respondError(const std::string& id, const std::string& message);
  void sendError(const char* code, const std::string& message);
  void checkSafeState();
  void sampleTelemetry(uint32_t now);
  void flushTelemetry(uint32_t now, bool force);
  void flushEvents();
  void sendManifest(uint32_t now);
  void logf(LogLevel l, const char* fmt, ...);

  Platform& p_;
  mutable JsonMemory mem_;  // before every document that uses it
  WebSocket ws_;
  Url url_;
  std::string urlText_, id_, key_, kind_ = "generic", description_, vendor_, model_, version_ = kLibraryVersion, localUrl_;
  bool keyInHello_ = false, outputs_ = true;
  std::vector<std::string> traits_;
  std::vector<ActionSpec> actions_;
  std::vector<ChannelSpec> channels_;
  std::function<void()> estop_, lost_;
  StopHandler estopReply_;
  uint32_t lostMs_ = 0, stopMs_ = 2000;
  std::function<void(LogLevel, const char*)> log_;

  State state_ = State::Stopped;
  std::string lastProblem_;
  uint32_t attempt_ = 0, nextTryAt_ = 0, retryDelay_ = 0;
  uint32_t openedAt_ = 0, welcomedAt_ = 0, lastRx_ = 0, lastPing_ = 0;
  uint32_t offlineSince_ = 0;
  bool everOnline_ = false, safeApplied_ = false, safeReported_ = true;
  // from welcome
  uint32_t pingIntervalMs_ = 20000, offlineAfterMs_ = 60000, chunkBytes_ = 49152, maxFrameBytes_ = 262144;
  bool telemetryOn_ = false;
  bool live_ = false;  // a dashboard page watches: sample every livePeriodMs_, send each sample at once
  uint32_t liveMinMs_ = 100, livePeriodMs_ = 250, liveSince_ = 0, liveForMs_ = 0;
  uint32_t telemetryIntervalMs_ = 5000, lastTelemetrySend_ = 0;
  double serverTime_ = 0;  // Unix seconds at welcomedAt_

  static const int kSlots = 4;
  Slot slots_[kSlots];
  uint32_t gen_ = 0;
  JsonDocument samples_;  // pending telemetry samples [{t, values}]
  size_t sampleCount_ = 0;
  std::vector<std::string> events_;  // serialized, waiting to be sent
  bool filesOk_ = false;             // the hub knows results that are files
  bool manifestOk_ = false;          // the hub takes a new manifest on the open connection
  bool manifestDirty_ = false;
  uint32_t manifestDue_ = 0;         // not again before this time
  bool inTransfer_ = false;          // sending the chunks of a large answer
  std::list<JsonDocument> waiting_;  // requests that came in meanwhile, handled after it; a list never copies them
  uint8_t nesting_ = 12;
};

}  // namespace benchlink
