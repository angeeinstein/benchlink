#include "Device.h"

#include <cmath>
#include <cstdarg>
#include <cstdio>
#include <cstring>

namespace benchlink {

static const char* kPing = "{\"type\":\"ping\"}";
static const char* kPong = "{\"type\":\"pong\"}";
static const uint32_t kWelcomeTimeoutMs = 15000;
static const uint32_t kConnectTimeoutMs = 15000;
static const uint32_t kStableMs = 30000;
static const uint32_t kMaxDelayMs = 60000;
static const size_t kInlineBlob = 6 * 1024;  // larger images/texts are sent in chunks
static const size_t kMaxSamples = 120;
static const size_t kMaxEvents = 16;
static const char* kStop = "emergency_stop";

static bool due(uint32_t now, uint32_t at) { return (int32_t)(now - at) >= 0; }

static const char* accessName(Access a) {
  switch (a) {
    case Access::Explicit: return "explicit";
    case Access::Dashboard: return "dashboard";
    case Access::None: return "none";
    default: return "normal";
  }
}

static const char* levelName(Level l) {
  switch (l) {
    case Level::Warning: return "warning";
    case Level::Alarm: return "alarm";
    default: return "info";
  }
}

static bool validName(const std::string& n) {
  if (n.empty() || n.size() > 64 || n[0] < 'a' || n[0] > 'z') return false;
  for (char c : n)
    if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_')) return false;
  return true;
}

static bool validDeviceId(const std::string& n) {
  if (n.empty() || n.size() > 64) return false;
  for (size_t i = 0; i < n.size(); i++) {
    char c = n[i];
    bool ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || (i > 0 && (c == '_' || c == '-'));
    if (!ok) return false;
  }
  return true;
}

// -- Reply --------------------------------------------------------------------------------------

Reply& Reply::text(const std::string& t) {
  if (Slot* s = d_ ? d_->slotOf(*this) : nullptr) {
    JsonObject item = s->content.as<JsonArray>().add<JsonObject>();
    item["type"] = "text";
    item["text"] = t;
  }
  return *this;
}

JsonVariant Reply::jsonValue() {
  Slot* s = d_ ? d_->slotOf(*this) : nullptr;
  if (!s) return JsonVariant();
  JsonObject item = s->content.as<JsonArray>().add<JsonObject>();
  item["type"] = "json";
  return item["data"].to<JsonVariant>();
}

JsonObject Reply::json() { return jsonValue().to<JsonObject>(); }

Reply& Reply::image(const uint8_t* data, size_t len, const char* mime) {
  if (Slot* s = d_ ? d_->slotOf(*this) : nullptr) s->blob = data, s->blobLen = len, s->blobType = "image", s->blobMime = mime ? mime : "image/png", s->blobName.clear();
  return *this;
}

Reply& Reply::largeText(const char* data, size_t len) {
  if (Slot* s = d_ ? d_->slotOf(*this) : nullptr) s->blob = (const uint8_t*)data, s->blobLen = len, s->blobType = "text", s->blobMime.clear(), s->blobName.clear();
  return *this;
}

Reply& Reply::file(const char* name, const char* mime, const void* data, size_t len) {
  Slot* s = d_ ? d_->slotOf(*this) : nullptr;
  if (!s) return *this;
  std::string m = mime ? mime : "application/octet-stream";
  // a hub that does not know files yet: a text still arrives as a text
  if (!d_->filesOk_ && m.compare(0, 5, "text/") == 0) return largeText((const char*)data, len);
  s->blob = (const uint8_t*)data, s->blobLen = len, s->blobType = "file", s->blobMime = m, s->blobName = name ? name : "file";
  return *this;
}

void Reply::send() {
  if (Slot* s = d_ ? d_->slotOf(*this) : nullptr) d_->finish(*s, true, "");
}

void Reply::error(const std::string& message) {
  if (Slot* s = d_ ? d_->slotOf(*this) : nullptr) d_->finish(*s, false, message);
}

Reply& Reply::defer() {
  if (Slot* s = d_ ? d_->slotOf(*this) : nullptr) s->deferred = true;
  return *this;
}

bool Reply::active() const { return d_ && d_->slotOf(*this); }

std::string Reply::id() const {
  Slot* s = d_ ? d_->slotOf(*this) : nullptr;
  return s ? s->id : "";
}

std::string Reply::action() const {
  Slot* s = d_ ? d_->slotOf(*this) : nullptr;
  return s ? s->action : "";
}

By Reply::by() const {
  Slot* s = d_ ? d_->slotOf(*this) : nullptr;
  return s ? s->by : By();
}

// -- builders -----------------------------------------------------------------------------------

ActionSpec& ActionBuilder::spec() { return d_.actions_[i_]; }

ArgSpec& ActionBuilder::last() {
  static ArgSpec none;  // modifiers before any argument change nothing
  return spec().args.empty() ? none : spec().args.back();
}

ActionBuilder& ActionBuilder::mutating(bool m) { return spec().mutating = m, *this; }
ActionBuilder& ActionBuilder::access(Access a) { return spec().access = a, *this; }
ActionBuilder& ActionBuilder::accessMin(Access a) { return spec().accessMin = a, spec().hasAccessMin = true, *this; }
ActionBuilder& ActionBuilder::category(const char* c) { return spec().category = c ? c : "", *this; }
ActionBuilder& ActionBuilder::uses(const char* argument, const char* category) { return spec().uses.emplace_back(argument, category), *this; }
ActionBuilder& ActionBuilder::history(bool h) { return spec().history = h, *this; }
ActionBuilder& ActionBuilder::concurrent(bool c) { return spec().concurrent = c, *this; }
ActionBuilder& ActionBuilder::confirm(bool c) { return spec().confirm = c, *this; }
ActionBuilder& ActionBuilder::checkAction(const char* name) { return spec().checkAction = name ? name : "", *this; }
ActionBuilder& ActionBuilder::ui(const char* group, const char* widget) {
  spec().uiGroup = group ? group : "";
  spec().uiWidget = widget ? widget : "";
  return *this;
}
ActionBuilder& ActionBuilder::unit(const char* u) { return spec().uiUnit = u ? u : "", *this; }
ActionBuilder& ActionBuilder::label(const char* l) { return spec().uiLabel = l ? l : "", *this; }
ActionBuilder& ActionBuilder::order(double o) { return spec().uiOrder = o, spec().hasOrder = true, *this; }

static ArgSpec makeArg(const char* name, const char* type, const char* description) {
  ArgSpec a;
  a.name = name;
  a.type = type;
  if (description) a.description = description;
  return a;
}

ActionBuilder& ActionBuilder::number(const char* name, const char* description) {
  spec().args.push_back(makeArg(name, "number", description));
  return *this;
}

ActionBuilder& ActionBuilder::number(const char* name, double min, double max, const char* unit, const char* description) {
  ArgSpec a = makeArg(name, "number", description);
  a.min = min, a.max = max, a.hasMin = a.hasMax = true;
  if (unit) a.unit = unit;
  spec().args.push_back(a);
  return *this;
}

ActionBuilder& ActionBuilder::integer(const char* name, long min, long max, const char* unit, const char* description) {
  ArgSpec a = makeArg(name, "integer", description);
  a.min = (double)min, a.max = (double)max, a.hasMin = a.hasMax = true;
  if (unit) a.unit = unit;
  spec().args.push_back(a);
  return *this;
}

ActionBuilder& ActionBuilder::boolean(const char* name, const char* description) {
  spec().args.push_back(makeArg(name, "boolean", description));
  return *this;
}

ActionBuilder& ActionBuilder::string(const char* name, size_t maxLength, const char* description) {
  ArgSpec a = makeArg(name, "string", description);
  a.maxLength = maxLength;
  spec().args.push_back(a);
  return *this;
}

ActionBuilder& ActionBuilder::choice(const char* name, std::initializer_list<const char*> values, const char* description) {
  ArgSpec a = makeArg(name, "string", description);
  for (const char* v : values) a.choices.push_back(v);
  spec().args.push_back(a);
  return *this;
}

ActionBuilder& ActionBuilder::object(const char* name, const char* schemaJson) {
  ArgSpec a = makeArg(name, "object", nullptr);
  a.schema = schemaJson ? schemaJson : "{\"type\":\"object\"}";
  spec().args.push_back(std::move(a));
  return *this;
}

ActionBuilder& ActionBuilder::array(const char* name, const char* schemaJson) {
  ArgSpec a = makeArg(name, "array", nullptr);
  a.schema = schemaJson ? schemaJson : "{\"type\":\"array\"}";
  spec().args.push_back(std::move(a));
  return *this;
}

ActionBuilder& ActionBuilder::required() { return last().required = true, *this; }
ActionBuilder& ActionBuilder::widget(const char* w) { return last().widget = w ? w : "", *this; }
ActionBuilder& ActionBuilder::step(double s) { return last().step = s, *this; }
ActionBuilder& ActionBuilder::optionsFrom(const char* action, const char* items, const char* value, const char* label) {
  ArgSpec& a = last();
  a.optAction = action, a.optItems = items, a.optValue = value, a.optLabel = label;
  return *this;
}
ActionBuilder& ActionBuilder::channel(const char* c) { return last().channel = c ? c : "", *this; }
ActionBuilder& ActionBuilder::handler(Handler h) { return spec().handler = std::move(h), *this; }
ActionBuilder& ActionBuilder::onCancel(CancelHandler h) { return spec().onCancel = std::move(h), *this; }

TelemetryBuilder& TelemetryBuilder::every(uint32_t ms, std::function<double()> read) {
  ChannelSpec& c = d_.channels_[i_];
  c.periodMs = ms < 50 ? 50 : ms;
  c.read = std::move(read);
  return *this;
}

// -- configuration ------------------------------------------------------------------------------

Device::Device(Platform& p) : p_(p), mem_(p), ws_(p), samples_(&mem_) {
  for (Slot& s : slots_) s.content = JsonDocument(&mem_);
}

Device& Device::hub(const std::string& url) { return urlText_ = url, *this; }
Device& Device::device(const std::string& id, const std::string& key) { return id_ = id, key_ = key, *this; }
Device& Device::keyInHello(bool on) { return keyInHello_ = on, *this; }
Device& Device::describe(const std::string& kind, const std::string& description) { return kind_ = kind, description_ = description, *this; }
Device& Device::vendor(const std::string& v) { return vendor_ = v, *this; }
Device& Device::model(const std::string& m) { return model_ = m, *this; }
Device& Device::version(const std::string& v) { return version_ = v, *this; }
Device& Device::localUrl(const std::string& url) { return localUrl_ = url, *this; }
Device& Device::outputs(bool any) { return outputs_ = any, *this; }
Device& Device::trait(const std::string& t) { return traits_.push_back(t), *this; }
Device& Device::onEmergencyStop(std::function<void()> fn) { return estop_ = std::move(fn), estopReply_ = nullptr, *this; }
Device& Device::onEmergencyStop(StopHandler fn, uint32_t answerMs) {
  estopReply_ = std::move(fn);
  estop_ = nullptr;
  stopMs_ = answerMs < 500 ? 500 : answerMs > 8000 ? 8000 : answerMs;  // the hub waits 10 s
  return *this;
}
Device& Device::onConnectionLost(uint32_t ms, std::function<void()> fn) { return lostMs_ = ms, lost_ = std::move(fn), *this; }
Device& Device::onLog(std::function<void(LogLevel, const char*)> fn) { return log_ = std::move(fn), *this; }

ActionBuilder Device::action(const char* name, const char* description) {
  ActionSpec a;
  a.name = name;
  a.description = description ? description : "";
  actions_.push_back(std::move(a));
  return ActionBuilder(*this, actions_.size() - 1);
}

TelemetryBuilder Device::telemetry(const char* name, const char* unit, const char* label) {
  ChannelSpec c;
  c.name = name;
  if (unit) c.unit = unit;
  if (label) c.label = label;
  channels_.push_back(std::move(c));
  return TelemetryBuilder(*this, channels_.size() - 1);
}

void Device::logf(LogLevel l, const char* fmt, ...) {
  char buf[224];
  va_list ap;
  va_start(ap, fmt);
  vsnprintf(buf, sizeof buf, fmt, ap);
  va_end(ap);
  if (log_) log_(l, buf);
  else p_.log(l, buf);
}

bool Device::begin() {
  std::string err;
  bool ok = true;
  auto bad = [&](const char* what) {
    logf(LogLevel::Error, "benchlink: %s", what);
    ok = false;
  };
  if (!parseHubUrl(urlText_, url_, err)) bad(err.c_str());
  if (!validDeviceId(id_)) bad("device id must be 1-64 characters a-z, 0-9, _ and - (as in the dashboard)");
  if (key_.empty()) bad("device key is missing");
  if (!estop_ && !estopReply_) bad("onEmergencyStop(...) is required: it brings the device into its safe state");
  for (size_t i = 0; i < actions_.size(); i++) {
    const ActionSpec& a = actions_[i];
    if (a.name == kStop && a.handler) {
      bad("emergency_stop is built in: use onEmergencyStop(...)");
      continue;
    }
    if (a.name == kStop) continue;  // added by an earlier begin()
    if (!validName(a.name) || a.name == "scpi") logf(LogLevel::Error, "benchlink: invalid action name '%s' (a-z, 0-9, _; not scpi)", a.name.c_str()), ok = false;
    if (!a.handler) logf(LogLevel::Error, "benchlink: action '%s' has no handler", a.name.c_str()), ok = false;
    for (const ArgSpec& arg : a.args) {
      if (arg.schema.empty()) continue;
      JsonDocument d(&mem_);
      // a schema has about three levels for two of the argument
      DeserializationError err = deserializeJson(d, arg.schema, DeserializationOption::NestingLimit(nesting_ > 16 ? 2 * nesting_ : 32));
      if (err == DeserializationError::TooDeep)
        logf(LogLevel::Error, "benchlink: action '%s', argument '%s': the schema is nested too deeply; maxNesting() allows more", a.name.c_str(), arg.name.c_str()), ok = false;
      else if (err || arg.type != (d["type"] | ""))
        logf(LogLevel::Error, "benchlink: action '%s', argument '%s': the schema must be JSON with \"type\": \"%s\"", a.name.c_str(), arg.name.c_str(), arg.type.c_str()), ok = false;
    }
    if (a.hasAccessMin && a.accessMin >= a.access) logf(LogLevel::Warning, "benchlink: action '%s': accessMin is not looser than access, so it is ignored", a.name.c_str());
    for (size_t j = 0; j < i; j++)
      if (actions_[j].name == a.name) logf(LogLevel::Error, "benchlink: action '%s' is defined twice", a.name.c_str()), ok = false;
  }
  for (const ChannelSpec& c : channels_)
    if (!c.read) logf(LogLevel::Error, "benchlink: telemetry channel '%s' needs every(ms, read)", c.name.c_str()), ok = false;
  if (!ok) return false;
  bool hasStop = false;
  for (const ActionSpec& a : actions_) hasStop |= a.name == kStop;
  if (!hasStop) {
    ActionSpec stop;
    stop.name = kStop;
    stop.description = "Bring the device into its safe state at once (outputs off). Always allowed.";
    stop.mutating = true;
    actions_.push_back(std::move(stop));
  }
  JsonDocument m(&mem_);
  fillManifest(m.to<JsonObject>());
  size_t manifestBytes = measureJson(m);
  if (m.overflowed()) return logf(LogLevel::Error, "benchlink: not enough memory for the manifest"), false;
  m.clear();
  if (manifestBytes > 64 * 1024) {
    logf(LogLevel::Error, "benchlink: the manifest is %u bytes; the hub accepts at most 65536 (shorten descriptions)", (unsigned)manifestBytes);
    return false;
  }
  if (keyInHello_) url_.path += (url_.path.find('?') == std::string::npos ? "?device_id=" : "&device_id=") + id_;
  uint32_t now = p_.millis();
  state_ = State::Waiting;
  nextTryAt_ = now;
  offlineSince_ = now;
  attempt_ = 0;
  lastProblem_ = "connecting";
  return true;
}

void Device::end() {
  if (ws_.isOpen()) ws_.close(1000, "device stopped");
  dropAllSlots("device stopped");
  state_ = State::Stopped;
}

// -- manifest -----------------------------------------------------------------------------------

static void buildArg(JsonObject props, const ArgSpec& a) {
  if (!a.schema.empty()) {
    props[a.name] = serialized(a.schema);  // as given
    return;
  }
  JsonObject p = props[a.name].to<JsonObject>();
  p["type"] = a.type;
  if (!a.description.empty()) p["description"] = a.description;
  if (a.hasMin) p["minimum"] = a.min;
  if (a.hasMax) p["maximum"] = a.max;
  if (a.maxLength) p["maxLength"] = a.maxLength;
  if (!a.choices.empty()) {
    JsonArray e = p["enum"].to<JsonArray>();
    for (const std::string& c : a.choices) e.add(c);
  }
  if (!a.widget.empty() || !a.unit.empty() || a.step > 0 || !a.channel.empty() || !a.optAction.empty()) {
    JsonObject ui = p["ui"].to<JsonObject>();
    if (!a.widget.empty()) ui["widget"] = a.widget;
    if (!a.unit.empty()) ui["unit"] = a.unit;
    if (a.step > 0) ui["step"] = a.step;
    if (!a.channel.empty()) ui["channel"] = a.channel;
    if (!a.optAction.empty()) {
      JsonObject from = ui["options_from"].to<JsonObject>();
      from["action"] = a.optAction;
      from["items"] = a.optItems;
      from["value"] = a.optValue;
      from["label"] = a.optLabel;
    }
  }
}

void Device::fillManifest(JsonObject m) const {
  m["vendor"] = vendor_;
  m["model"] = model_;
  m["kind"] = kind_;
  m["description"] = description_;
  m["supports_scpi"] = false;
  if (!outputs_) m["outputs"] = false;
  if (!localUrl_.empty()) m["local_url"] = localUrl_;
  if (!traits_.empty()) {
    JsonArray t = m["traits"].to<JsonArray>();
    for (const std::string& s : traits_) t.add(s);
  }
  if (!channels_.empty()) {
    JsonArray t = m["telemetry"].to<JsonArray>();
    for (const ChannelSpec& c : channels_) {
      JsonObject o = t.add<JsonObject>();
      o["name"] = c.name;
      if (!c.unit.empty()) o["unit"] = c.unit;
      if (!c.label.empty()) o["label"] = c.label;
    }
  }
  JsonArray acts = m["actions"].to<JsonArray>();
  for (const ActionSpec& a : actions_) {
    JsonObject o = acts.add<JsonObject>();
    o["name"] = a.name;
    o["description"] = a.description;
    JsonObject schema = o["input_schema"].to<JsonObject>();
    schema["type"] = "object";
    JsonObject props = schema["properties"].to<JsonObject>();
    bool anyRequired = false;
    for (const ArgSpec& arg : a.args) buildArg(props, arg), anyRequired |= arg.required;
    if (anyRequired) {
      JsonArray req = schema["required"].to<JsonArray>();
      for (const ArgSpec& arg : a.args)
        if (arg.required) req.add(arg.name);
    }
    schema["additionalProperties"] = false;
    o["mutating"] = a.mutating;
    if (a.access != Access::Normal) o["access"] = accessName(a.access);
    if (a.hasAccessMin && a.accessMin < a.access) o["access_min"] = accessName(a.accessMin);
    if (a.confirm) o["confirm"] = true;
    if (a.history) o["history"] = true;
    if (a.concurrent) o["concurrent"] = true;
    if (!a.checkAction.empty()) o["check_action"] = a.checkAction;
    if (!a.category.empty()) o["category"] = a.category;
    for (const auto& u : a.uses) o["uses"][u.first] = u.second;
    if (!a.uiGroup.empty() || !a.uiWidget.empty() || !a.uiUnit.empty() || !a.uiLabel.empty() || a.hasOrder) {
      JsonObject ui = o["ui"].to<JsonObject>();
      if (!a.uiGroup.empty()) ui["group"] = a.uiGroup;
      if (!a.uiWidget.empty()) ui["widget"] = a.uiWidget;
      if (!a.uiUnit.empty()) ui["unit"] = a.uiUnit;
      if (!a.uiLabel.empty()) ui["label"] = a.uiLabel;
      if (a.hasOrder) ui["order"] = a.uiOrder;
    }
  }
}

std::string Device::manifestJson() const {
  JsonDocument doc(&mem_);
  fillManifest(doc.to<JsonObject>());
  std::string out;
  serializeJson(doc, out);
  return out;
}

// -- connection ---------------------------------------------------------------------------------

void Device::connect() {
  state_ = State::AwaitWelcome;
  std::string headers = "User-Agent: " + version_ + "\r\n";
  if (!keyInHello_) headers += "Authorization: Bearer " + key_ + "\r\n";
  logf(LogLevel::Info, "benchlink: connecting to %s:%u", url_.host.c_str(), (unsigned)url_.port);
  if (!ws_.open(url_, headers, kConnectTimeoutMs)) {
    int st = ws_.httpStatus();
    scheduleRetry(st == 401 || st == 403 ? 4401 : 0, ws_.error());
    return;
  }
  JsonDocument hello(&mem_);
  hello["type"] = "hello";
  hello["protocol"] = 1;
  hello["device_id"] = id_;
  hello["agent_version"] = version_;
  if (liveMinMs_ && !channels_.empty()) hello["features"].add("telemetry_live");
  if (keyInHello_) hello["key"] = key_;
  manifestDirty_ = false;  // this one is current
  fillManifest(hello["manifest"].to<JsonObject>());
  uint32_t now = p_.millis();
  openedAt_ = lastRx_ = now;
  if (hello.overflowed()) {
    ws_.close(1000, "");
    scheduleRetry(0, "not enough memory for hello");
    return;
  }
  if (!sendJson(hello)) {
    ws_.close(1000, "");
    scheduleRetry(0, "could not send hello");
  }
}

void Device::scheduleRetry(uint16_t code, const std::string& why) {
  uint32_t now = p_.millis();
  bool wasOnline = state_ == State::Online;
  if (wasOnline) {
    offlineSince_ = now;
    if (since(now, welcomedAt_) >= kStableMs) attempt_ = 0;
  }
  state_ = State::Waiting;  // before the cancel callbacks: an answer from them is not sent
  if (ws_.isOpen()) ws_.close(1000, "");
  dropAllSlots("connection lost");
  uint32_t delay;
  if (code == 4401 || code == 4403 || code == 4409) {
    delay = kMaxDelayMs;
  } else {
    uint32_t base = attempt_ >= 6 ? kMaxDelayMs : (1000u << attempt_);
    if (base > kMaxDelayMs) base = kMaxDelayMs;
    delay = base / 2 + (uint32_t)((uint64_t)(base / 2) * (p_.random32() % 1001) / 1000);
  }
  attempt_++;
  state_ = State::Waiting;
  nextTryAt_ = now + delay;
  retryDelay_ = delay;
  lastProblem_ = why;
  logf(LogLevel::Warning, "benchlink: offline (%s); retry in %.1f s", why.c_str(), delay / 1000.0);
}

void Device::onWsClosed(uint16_t code, const std::string& reason) {
  char why[96];
  if (code == 1006) snprintf(why, sizeof why, "connection lost");
  else snprintf(why, sizeof why, "closed by the hub: %u %s", (unsigned)code, reason.c_str());
  scheduleRetry(code, why);
}

void Device::checkSafeState() {
  if (state_ == State::Online || !lost_ || safeApplied_ || since(p_.millis(), offlineSince_) < lostMs_) return;
  safeApplied_ = true;
  safeReported_ = false;
  logf(LogLevel::Warning, "benchlink: hub unreachable for %u ms: safe state", (unsigned)lostMs_);
  lost_();
}

void Device::loop() {
  uint32_t now = p_.millis();
  if (state_ == State::Stopped) return;
  checkSafeState();
  if (state_ == State::Waiting && due(now, nextTryAt_)) {
    connect();  // may block for seconds (TLS): the deadline may have passed meanwhile
    checkSafeState();
  }
  runWaiting();
  if (state_ == State::AwaitWelcome || state_ == State::Online) {
    ws_.poll(*this);
    // a failed send closes the socket without a close frame: notice it here
    if ((state_ == State::AwaitWelcome || state_ == State::Online) && !ws_.isOpen()) scheduleRetry(1006, "connection lost while sending");
  }
  now = p_.millis();
  if (state_ == State::AwaitWelcome && since(now, openedAt_) > kWelcomeTimeoutMs) {
    ws_.close(1000, "no welcome");
    scheduleRetry(0, "no welcome from the hub");
  }
  if (state_ == State::Online) {
    if (since(now, lastRx_) > offlineAfterMs_) {
      ws_.close(1000, "no traffic");
      scheduleRetry(0, "no traffic from the hub");
    } else {
      if (since(now, lastPing_) >= pingIntervalMs_) {
        lastPing_ = now;
        ws_.sendText(kPing, strlen(kPing));
      }
      sampleTelemetry(now);
      flushTelemetry(now, live_);
      if (!events_.empty()) flushEvents();
      checkStops();
      if (manifestDirty_ && due(now, manifestDue_)) sendManifest(now);
    }
  }
  checkSafeState();
}

bool Device::range(const char* action, const char* argument, double min, double max) {
  for (ActionSpec& a : actions_) {
    if (a.name != action) continue;
    for (ArgSpec& arg : a.args) {
      if (arg.name != argument || (arg.type != "number" && arg.type != "integer")) continue;
      if (arg.hasMin && arg.hasMax && arg.min == min && arg.max == max) return true;
      arg.min = min, arg.max = max, arg.hasMin = arg.hasMax = true;
      manifestChanged();
      return true;
    }
  }
  return false;
}

void Device::sendManifest(uint32_t now) {
  manifestDue_ = now + 1000;
  if (!manifestOk_) {  // an older hub: it reads a manifest only when a device connects
    for (const Slot& s : slots_)
      if (s.used) return;
    ws_.close(1000, "the manifest changed");
    attempt_ = 0;
    scheduleRetry(1000, "the manifest changed");
    return;
  }
  JsonDocument doc(&mem_);
  doc["type"] = "manifest";
  fillManifest(doc["manifest"].to<JsonObject>());
  if (doc.overflowed()) {
    logf(LogLevel::Error, "benchlink: not enough memory to send the changed manifest; next try in 10 s");
    manifestDue_ = now + 10000;
    return;
  }
  manifestDirty_ = false;
  if (!sendJson(doc)) manifestDirty_ = true;
}

std::string Device::status() const {
  switch (state_) {
    case State::Stopped: return "stopped";
    case State::AwaitWelcome: return "connecting";
    case State::Online: return "online";
    default: {
      int32_t left = (int32_t)(nextTryAt_ - p_.millis());
      char buf[160];
      snprintf(buf, sizeof buf, "offline: %s; retry in %d s", lastProblem_.c_str(), left > 0 ? (int)((left + 999) / 1000) : 0);
      return buf;
    }
  }
}

double Device::unixTime() const {
  if (serverTime_ <= 0) return 0;
  return serverTime_ + since(p_.millis(), welcomedAt_) / 1000.0;
}

// -- messages -----------------------------------------------------------------------------------

namespace {
/** Writes a document into the frame as it is serialized: its text needs no memory of its own. */
class FrameWriter {
 public:
  explicit FrameWriter(WebSocket& ws) : ws_(ws) {}
  size_t write(uint8_t c) {
    buf_[n_++] = (char)c;
    if (n_ == sizeof buf_) flush();
    return 1;
  }
  size_t write(const uint8_t* s, size_t len) {
    for (size_t i = 0; i < len; i++) write(s[i]);
    return len;
  }
  bool flush() {
    if (n_ && ok_) ok_ = ws_.writePart(buf_, n_);
    n_ = 0;
    return ok_;
  }

 private:
  WebSocket& ws_;
  char buf_[256];
  size_t n_ = 0;
  bool ok_ = true;
};
}  // namespace

bool Device::sendJson(const JsonDocument& doc) {
  if (!ws_.beginText(measureJson(doc))) return false;
  FrameWriter w(ws_);
  serializeJson(doc, w);
  return w.flush();
}

void Device::sendError(const char* code, const std::string& message) {
  JsonDocument e(&mem_);
  e["type"] = "error";
  e["code"] = code;
  e["message"] = message;
  sendJson(e);
}

/** A text at the start of a request, before its arguments (the hub sends type, id and action first), found
 *  without a JSON document: for when there is no memory for one. "" if it is not there. */
static std::string headText(const std::string& msg, const char* key) {
  const std::string quoted = std::string("\"") + key + "\"";
  const size_t end = msg.find("\"args\"");
  size_t at = msg.find(quoted);
  if (at == std::string::npos || at > end) return "";
  at = msg.find_first_not_of(" ", at + quoted.size());
  if (at == std::string::npos || msg[at] != ':') return "";
  at = msg.find_first_not_of(" ", at + 1);
  if (at == std::string::npos || msg[at] != '"') return "";
  const size_t to = msg.find('"', at + 1);
  const std::string text = to == std::string::npos ? "" : msg.substr(at + 1, to - at - 1);
  return text.find('\\') == std::string::npos ? text : "";
}

void Device::onWsText(const char* data, size_t len) {
  lastRx_ = p_.millis();
  JsonDocument doc(&mem_);
  // an argument is the third level: {"args": {"program": {...}}}
  DeserializationError err = deserializeJson(doc, data, len, DeserializationOption::NestingLimit(nesting_ + 2));
  if ((err == DeserializationError::TooDeep || err == DeserializationError::NoMemory) && state_ == State::Online) {
    // whoever asked gets an answer instead of waiting for none
    const std::string head(data, len < 400 ? len : 400), id = headText(head, "id"), action = headText(head, "action");
    if (headText(head, "type") == "request" && !id.empty() && id.size() <= 64) {
      const bool full = err == DeserializationError::NoMemory;
      doc.clear();  // the answer needs memory too
      ActionSpec* stop = action == kStop ? specOf(kStop) : nullptr;
      if (stop) return startAction(*stop, id, JsonObjectConst(), JsonVariantConst());  // it needs no arguments, so it runs all the same
      logf(LogLevel::Warning, full ? "benchlink: not enough memory for a request (%s)" : "benchlink: a request (%s) is nested deeper than maxNesting() allows", action.c_str());
      respondError(id, full ? "the device has not enough memory for this request"
                            : "the arguments are nested too deeply: this device takes " + std::to_string(nesting_) + " levels of objects and lists");
      return;
    }
  }
  if (err || !doc.is<JsonObject>() || !doc["type"].is<const char*>()) {
    if (state_ == State::Online) sendError("bad_message", err ? std::string("invalid JSON: ") + err.c_str() : "message must be an object with a string 'type'");
    return;
  }
  JsonObjectConst msg = doc.as<JsonObjectConst>();
  const char* type = msg["type"];
  if (!strcmp(type, "request") && state_ != State::AwaitWelcome) return handleRequest(doc);
  if (state_ == State::AwaitWelcome) {
    if (!strcmp(type, "welcome")) handleWelcome(msg);
    else if (!strcmp(type, "error")) logf(LogLevel::Error, "benchlink: hub refused hello: %s: %s", msg["code"] | "", msg["message"] | "");
    return;
  }
  if (!strcmp(type, "cancel")) handleCancel(msg);
  else if (!strcmp(type, "telemetry_live")) setLive(msg);
  else if (!strcmp(type, "ping")) ws_.sendText(kPong, strlen(kPong));
  else if (!strcmp(type, "pong") || !strcmp(type, "welcome")) return;
  else if (!strcmp(type, "error")) logf(LogLevel::Warning, "benchlink: hub error %s: %s", msg["code"] | "", msg["message"] | "");
  else sendError("unknown_type", std::string("unknown message type '") + type + "'");
}

static uint32_t secondsToMs(JsonVariantConst v, uint32_t def, uint32_t minMs) {
  if (!v.is<double>()) return def;
  double ms = v.as<double>() * 1000.0;
  if (!(ms >= minMs)) return minMs;
  return ms > 3600000.0 ? 3600000u : (uint32_t)ms;
}

void Device::handleWelcome(JsonObjectConst w) {
  checkSafeState();  // an outage longer than the deadline gets the safe state, even if it ends now
  uint32_t now = p_.millis();
  pingIntervalMs_ = secondsToMs(w["ping_interval_s"], 20000, 100);
  offlineAfterMs_ = secondsToMs(w["offline_after_s"], 60000, 1000);
  chunkBytes_ = w["chunk_bytes"].is<uint32_t>() && w["chunk_bytes"].as<uint32_t>() >= 1024 ? w["chunk_bytes"].as<uint32_t>() : 49152;
  maxFrameBytes_ = w["max_frame_bytes"].is<uint32_t>() && w["max_frame_bytes"].as<uint32_t>() >= 4096 ? w["max_frame_bytes"].as<uint32_t>() : 262144;
  telemetryOn_ = false;
  live_ = false;  // a new connection starts at the normal rate
  filesOk_ = manifestOk_ = false;
  manifestDue_ = now;
  for (JsonVariantConst f : w["features"].as<JsonArrayConst>()) {
    if (!f.is<const char*>()) continue;
    if (!strcmp(f.as<const char*>(), "telemetry")) telemetryOn_ = true;
    if (!strcmp(f.as<const char*>(), "files")) filesOk_ = true;
    if (!strcmp(f.as<const char*>(), "manifest")) manifestOk_ = true;
  }
  telemetryIntervalMs_ = secondsToMs(w["telemetry_interval_s"], 5000, 500);
  double t;
  serverTime_ = parseIsoTime(w["server_time"] | "", t) ? t : 0;
  welcomedAt_ = lastPing_ = lastTelemetrySend_ = now;
  state_ = State::Online;
  samples_.clear();
  samples_.to<JsonArray>();
  sampleCount_ = 0;
  for (ChannelSpec& c : channels_) c.nextDue = now;
  logf(LogLevel::Info, "benchlink: online as '%s'", id_.c_str());
  if (safeApplied_ && everOnline_ && !safeReported_) {
    uint32_t offline = since(now, offlineSince_);
    event("safe_state_entered", Level::Warning, [offline](JsonObject d) {
      d["message"] = "the hub was unreachable, so the device went into its safe state";
      d["offline_s"] = offline / 1000;
    });
  }
  safeApplied_ = false;
  safeReported_ = true;
  everOnline_ = true;
  flushEvents();
}

static bool sameChoice(const std::string& a, const char* b) { return equalsIgnoreCase(a, b); }

bool Device::validateArgs(const ActionSpec& a, JsonObjectConst args, std::string& err) const {
  for (JsonPairConst kv : args) {
    bool known = false;
    for (const ArgSpec& s : a.args) known |= s.name == kv.key().c_str();
    if (!known) return err = std::string("unknown argument '") + kv.key().c_str() + "'", false;
  }
  for (const ArgSpec& s : a.args) {
    JsonVariantConst v = args[s.name];
    if (v.isNull()) {
      if (s.required) return err = "missing required argument '" + s.name + "'", false;
      continue;
    }
    if (s.type == "number" || s.type == "integer") {
      if (!v.is<double>() || v.is<bool>()) return err = "argument '" + s.name + "' must be " + s.type, false;
      double x = v.as<double>();
      if (!std::isfinite(x)) return err = "argument '" + s.name + "' must be a finite number", false;
      if (s.type == "integer" && std::floor(x) != x) return err = "argument '" + s.name + "' must be an integer", false;
      char buf[48];
      if (s.hasMin && x < s.min) return snprintf(buf, sizeof buf, "%g", s.min), err = "argument '" + s.name + "' must be >= " + buf, false;
      if (s.hasMax && x > s.max) return snprintf(buf, sizeof buf, "%g", s.max), err = "argument '" + s.name + "' must be <= " + buf, false;
    } else if (s.type == "boolean") {
      if (!v.is<bool>()) return err = "argument '" + s.name + "' must be boolean", false;
    } else if (s.type == "object") {
      if (!v.is<JsonObjectConst>()) return err = "argument '" + s.name + "' must be an object", false;
    } else if (s.type == "array") {
      if (!v.is<JsonArrayConst>()) return err = "argument '" + s.name + "' must be an array (a list)", false;
    } else if (s.type == "string") {
      if (!v.is<const char*>()) return err = "argument '" + s.name + "' must be string", false;
      const char* str = v.as<const char*>();
      if (s.maxLength && utf16Length(str) > s.maxLength) return err = "argument '" + s.name + "' is too long", false;
      if (!s.choices.empty()) {
        bool ok = false;
        for (const std::string& c : s.choices) ok |= sameChoice(c, str);
        if (!ok) return err = "argument '" + s.name + "' must be one of the listed values", false;
      }
    }
  }
  return true;
}

int Device::allocSlot(const std::string& id, const std::string& action) {
  const bool stop = action == kStop;
  int open = 0, stops = 0;
  for (const Slot& s : slots_) open += s.used, stops += s.used && s.action == kStop;
  if (!stop && open >= kSlots - 1) return -1;  // the last one is for an emergency stop
  if (stop && (open == kSlots || stops >= 2)) {
    // pressed again and again while the device could not confirm it yet: the newest ones count, and
    // they do not take the room of other requests
    Slot* oldest = nullptr;
    for (Slot& s : slots_)
      if (s.used && s.action == kStop && !s.sending && (!oldest || (int32_t)(s.gen - oldest->gen) < 0)) oldest = &s;
    if (oldest) finish(*oldest, false, "not confirmed yet: a newer emergency_stop took its place");
  }
  for (int i = 0; i < kSlots; i++) {
    Slot& s = slots_[i];
    if (s.used) continue;
    s.used = true;
    s.deferred = false;
    s.sending = false;
    s.gen = ++gen_;
    s.since = p_.millis();
    s.id = id;
    s.action = action;
    s.content.clear();
    s.content.to<JsonArray>();
    s.blob = nullptr;
    s.blobLen = 0;
    return i;
  }
  return -1;
}

Slot* Device::slotOf(const Reply& r) {
  if (r.d_ != this || r.slot_ < 0 || r.slot_ >= kSlots) return nullptr;
  Slot& s = slots_[r.slot_];
  return s.used && !s.sending && s.gen == r.gen_ ? &s : nullptr;
}

void Device::freeSlot(Slot& s) {
  s.used = false;
  s.sending = false;
  s.by = By();
  s.content.clear();
  s.blob = nullptr;
  s.blobLen = 0;
}

void Device::respondError(const std::string& id, const std::string& message) {
  JsonDocument r(&mem_);
  r["type"] = "response";
  r["id"] = id;
  r["ok"] = false;
  r["error"] = message;
  r["content"].to<JsonArray>();
  sendJson(r);
}

ActionSpec* Device::specOf(const char* name) {
  for (ActionSpec& a : actions_)
    if (a.name == name) return &a;
  return nullptr;
}

void Device::handleRequest(JsonDocument& doc) {
  JsonObjectConst msg = doc.as<JsonObjectConst>();
  const char* id = msg["id"];
  const char* name = msg["action"];
  if (!id || !name || strlen(id) > 64) {
    sendError("bad_message", "request needs a string id (max 64) and action");
    return;
  }
  ActionSpec* spec = specOf(name);
  if (inTransfer_ && !(spec && spec->name == kStop)) {
    // its answer could be large too, and only one goes out at a time: it runs after this one
    if (waiting_.size() >= kSlots - 1) respondError(id, "busy sending a large answer; try again");
    else waiting_.push_back(std::move(doc));  // not copied: that takes much stack for nested arguments
    return;
  }
  if (!spec) {
    respondError(id, std::string("unknown action '") + name + "'");
    return;
  }
  JsonVariantConst rawArgs = msg["args"];
  if (spec->name != kStop && !rawArgs.isNull() && !rawArgs.is<JsonObjectConst>()) {
    respondError(id, "args must be an object");
    return;
  }
  JsonObjectConst args = rawArgs.as<JsonObjectConst>();
  std::string err;
  if (spec->name != kStop && !validateArgs(*spec, args, err)) {
    respondError(id, err);
    return;
  }
  startAction(*spec, id, args, msg["by"]);
}

void Device::startAction(ActionSpec& spec, const std::string& id, JsonObjectConst args, JsonVariantConst by) {
  int slot = allocSlot(id, spec.name);
  if (slot < 0 && spec.name == kStop) {  // cannot happen; but a stop must run whatever else is wrong
    Reply none;
    if (estop_) estop_();
    else estopReply_(none);
  }
  if (slot < 0) {
    respondError(id, "busy: too many requests are open");
    return;
  }
  uint32_t gen = slots_[slot].gen;
  slots_[slot].by.source = by["source"] | "";
  slots_[slot].by.user = by["user"] | "";
  slots_[slot].by.client = by["client"] | "";
  Reply r(this, slot, gen);
  Args a(args);
  if (spec.name == kStop) runEmergencyStop(r);
  else spec.handler(a, r);
  Slot& s = slots_[slot];
  if (s.used && s.gen == gen && !s.deferred) finish(s, true, "");
}

/** Requests that arrived while a large answer went out. */
void Device::runWaiting() {
  while (!waiting_.empty() && !inTransfer_ && state_ == State::Online) {
    JsonDocument next = std::move(waiting_.front());
    waiting_.pop_front();
    handleRequest(next);
  }
}

void Device::runEmergencyStop(Reply& r) {
  if (estop_) estop_();
  else estopReply_(r);
  int ended = 0;
  // what was asked before the stop must not run after it
  for (const JsonDocument& w : waiting_) respondError(w["id"] | "", "stopped by emergency_stop"), ended++;
  waiting_.clear();
  for (int i = 0; i < kSlots; i++) {
    Slot& s = slots_[i];
    if (!s.used || s.sending || i == r.slot_) continue;  // a reply being sent is already answered
    if (s.action == kStop) continue;                     // it waits for the same confirmation
    Reply other(this, i, s.gen);
    for (ActionSpec& a : actions_)
      if (a.name == s.action && a.onCancel) a.onCancel(other);
    if (s.used && s.gen == other.gen_) finish(s, false, "stopped by emergency_stop"), ended++;
  }
  logf(LogLevel::Warning, "benchlink: emergency stop");
  if (estop_) {
    r.text(ended ? "safe state applied; the running action was stopped" : "safe state applied");
    return;
  }
  Slot* s = slotOf(r);
  if (s && !s->deferred && !s->content.as<JsonArray>().size() && !s->blob)
    r.error("the device did not say whether it reached its safe state: check it");
}

/** An emergency stop without an answer: its caller must not wait, or think that it worked. */
void Device::checkStops() {
  uint32_t now = p_.millis();
  for (Slot& s : slots_) {
    if (!s.used || s.sending || s.action != kStop || since(now, s.since) < stopMs_) continue;
    char why[128];
    snprintf(why, sizeof why, "the device did not confirm its safe state within %.1f s: check it, and press STOP again", stopMs_ / 1000.0);
    logf(LogLevel::Error, "benchlink: emergency stop not confirmed");
    finish(s, false, why);
  }
}

void Device::handleCancel(JsonObjectConst msg) {
  const char* id = msg["id"];
  if (!id) return;
  for (auto w = waiting_.begin(); w != waiting_.end(); ++w) {
    if (strcmp((*w)["id"] | "", id)) continue;
    waiting_.erase(w);
    return;
  }
  for (int i = 0; i < kSlots; i++) {
    Slot& s = slots_[i];
    if (!s.used || s.id != id) continue;
    Reply r(this, i, s.gen);
    for (ActionSpec& a : actions_)
      if (a.name == s.action && a.onCancel) a.onCancel(r);
    if (s.used && s.gen == r.gen_) freeSlot(s);  // no answer: the hub has given up on it
    logf(LogLevel::Info, "benchlink: request %s cancelled by the hub", id);
  }
}

void Device::dropAllSlots(const char* why) {
  waiting_.clear();
  for (int i = 0; i < kSlots; i++) {
    Slot& s = slots_[i];
    if (!s.used) continue;
    Reply r(this, i, s.gen);
    for (ActionSpec& a : actions_)
      if (a.name == s.action && a.onCancel) a.onCancel(r);
    if (s.used && s.gen == r.gen_) freeSlot(s);
    logf(LogLevel::Info, "benchlink: request %s dropped: %s", s.id.c_str(), why);
  }
}

void Device::finish(Slot& s, bool ok, const std::string& error) {
  if (state_ != State::Online) {
    freeSlot(s);
    return;
  }
  if (ok && s.action == kStop) {
    // pressed twice, and the device answers the newer one: what it confirmed holds for the older too
    for (Slot& w : slots_)
      if (&w != &s && w.used && !w.sending && w.action == kStop && (int32_t)(w.gen - s.gen) < 0) {
        w.content = s.content;
        finish(w, true, "");
      }
  }
  JsonDocument r(&mem_);
  r["type"] = "response";
  r["id"] = s.id;
  r["ok"] = ok;
  if (!ok) r["error"] = error;
  r["content"] = s.content;
  JsonArray content = r["content"].as<JsonArray>();
  if (content.isNull()) content = r["content"].to<JsonArray>();
  size_t chunks = 0;
  bool noBase64 = false;
  if (ok && s.blob) {
    JsonObject item = content.add<JsonObject>();
    item["type"] = s.blobType;
    if (!s.blobMime.empty()) item["mime_type"] = s.blobMime;
    if (!s.blobName.empty()) item["name"] = s.blobName;
    if (s.blobLen <= kInlineBlob) {
      if (s.blobType != "text") {
        Bytes b64(p_);
        size_t len = base64Length(s.blobLen);
        noBase64 = !b64.reserve(len + 1);
        if (!noBase64) {
          base64EncodeTo(s.blob, s.blobLen, b64.data());
          item["data"] = JsonString(b64.data(), len);
        }
      } else {
        item["text"] = JsonString((const char*)s.blob, s.blobLen);
      }
    } else {
      item["chunked"] = true;
      chunks = (s.blobLen + chunkBytes_ - 1) / chunkBytes_;
      r["chunks"] = chunks;
    }
  }
  const bool noMemory = r.overflowed() || s.content.overflowed() || noBase64;
  if (noMemory || measureJson(r) + 1024 > maxFrameBytes_) {
    std::string id = s.id;
    r.clear();
    freeSlot(s);
    respondError(id, noMemory ? "not enough memory on the device for this answer" : "response too large: return less content");
    return;
  }
  sendJson(r);
  r.clear();
  if (!chunks) {
    freeSlot(s);
    return;
  }
  // The chunks: between them, messages that came in are handled, so an emergency_stop runs at once
  // (PROTOCOL.md 3.4) and a cancel ends the transfer. The data must stay valid until this returns.
  const int idx = (int)(&s - slots_);
  const uint32_t gen = s.gen;
  const uint8_t* blob = s.blob;
  const size_t blobLen = s.blobLen;
  const std::string id = s.id;
  s.sending = true;
  bool outer = !inTransfer_;
  inTransfer_ = true;
  for (size_t seq = 0; seq < chunks; seq++) {
    Slot& cur = slots_[idx];
    if (!ws_.isOpen() || state_ != State::Online || !cur.used || cur.gen != gen) break;  // closed or cancelled
    size_t off = seq * chunkBytes_;
    size_t part = blobLen - off < chunkBytes_ ? blobLen - off : chunkBytes_;
    JsonDocument h;
    h["type"] = "chunk";
    h["id"] = id;
    h["seq"] = seq;
    h["data_b64"] = "";
    std::string prefix;
    serializeJson(h, prefix);
    prefix.resize(prefix.size() - 2);  // ends with "data_b64":"
    ws_.beginText(prefix.size() + base64Length(part) + 2);
    ws_.writePart(prefix.data(), prefix.size());
    char b64[1024];
    for (size_t i = 0; i < part; i += 768) {
      size_t n = part - i < 768 ? part - i : 768;
      base64EncodeTo(blob + off + i, n, b64);
      ws_.writePart(b64, base64Length(n));
    }
    ws_.writePart("\"}", 2);
    if (seq + 1 < chunks) ws_.poll(*this);
  }
  if (outer) {
    inTransfer_ = false;
    // loop() did not run meanwhile, so a stop that came in between gets its full time from here
    for (Slot& w : slots_)
      if (w.used && w.action == kStop) w.since = p_.millis();
  }
  Slot& done = slots_[idx];
  if (done.used && done.gen == gen) freeSlot(done);
}

// -- telemetry and events -----------------------------------------------------------------------

/** The hub says that somebody watches the values (PROTOCOL.md section 3.12), again and again while they do. */
void Device::setLive(JsonObjectConst msg) {
  if (!telemetryOn_ || !liveMinMs_ || channels_.empty()) return;
  if (msg["on"] != true) return endLive();
  uint32_t now = p_.millis();
  uint32_t period = secondsToMs(msg["period_s"], 250, 100);
  if (period > 5000) period = 5000;
  if (period < liveMinMs_) period = liveMinMs_;
  liveSince_ = now;
  liveForMs_ = secondsToMs(msg["for_s"], 60000, 1000);
  if (live_ && period == livePeriodMs_) return;  // a renewal
  if (!live_) logf(LogLevel::Info, "benchlink: live values every %u ms", (unsigned)period);
  live_ = true;
  livePeriodMs_ = period;
  for (ChannelSpec& c : channels_) c.nextDue = now;  // together, so a page gets all values at once
}

void Device::endLive() {
  if (!live_) return;
  live_ = false;
  uint32_t now = p_.millis();
  for (ChannelSpec& c : channels_) c.nextDue = now + c.periodMs;
  logf(LogLevel::Info, "benchlink: live values off");
}

void Device::sampleTelemetry(uint32_t now) {
  if (!telemetryOn_ || channels_.empty()) return;
  if (live_ && since(now, liveSince_) >= liveForMs_) endLive();
  JsonDocument one(&mem_);
  JsonObject values = one.to<JsonObject>();
  bool any = false;
  for (ChannelSpec& c : channels_) {
    if (!due(now, c.nextDue)) continue;
    double v = c.read();
    if (std::isfinite(v)) values[c.name] = v;
    else values[c.name] = nullptr;
    any = true;
    uint32_t period = live_ && livePeriodMs_ < c.periodMs ? livePeriodMs_ : c.periodMs;
    c.nextDue += period;
    if (due(now, c.nextDue)) c.nextDue = now + period;  // fell behind: do not burst
  }
  if (!any) return;
  JsonArray arr = samples_.as<JsonArray>();
  if (sampleCount_ >= kMaxSamples) arr.remove(0), sampleCount_--;
  JsonObject s = arr.add<JsonObject>();
  // as text with milliseconds: ArduinoJson would round a double to whole seconds, or to minutes
  // when a float holds the value exactly (formatUnixTime in Util.h)
  if (serverTime_ > 0) s["t"] = serialized(formatUnixTime(unixTime()));
  s["values"] = values;
  sampleCount_++;
}

void Device::flushTelemetry(uint32_t now, bool force) {
  if (!sampleCount_ || (!force && since(now, lastTelemetrySend_) < telemetryIntervalMs_)) return;
  lastTelemetrySend_ = now;
  JsonDocument msg(&mem_);
  msg["type"] = "telemetry";
  JsonArray arr = samples_.as<JsonArray>();
  if (serverTime_ > 0) {
    msg["samples"] = arr;
    size_t dropped = fitTelemetryBatch(msg, maxFrameBytes_ - 1024);
    if (dropped) logf(LogLevel::Warning, "benchlink: %u telemetry samples dropped to fit the frame limit (sample less often)", (unsigned)dropped);
  } else {
    msg["values"] = arr[sampleCount_ - 1]["values"];  // no clock: only the newest, hub time
  }
  sendJson(msg);
  samples_.clear();
  samples_.to<JsonArray>();
  sampleCount_ = 0;
}

size_t fitTelemetryBatch(JsonDocument& msg, size_t maxBytes) {
  JsonArray samples = msg["samples"];
  size_t dropped = 0;
  while (samples.size() > 1 && measureJson(msg) > maxBytes) {
    size_t n = samples.size();
    size_t size = measureJson(msg);
    // drop the oldest: about as many as are over the limit, at least one
    size_t drop = (size_t)((double)n * (double)(size - maxBytes) / (double)size) + 1;
    if (drop >= n) drop = n - 1;
    for (size_t i = 0; i < drop; i++) samples.remove(0);
    dropped += drop;
  }
  return dropped;
}

void Device::event(const char* name, Level level, const std::function<void(JsonObject)>& fill, const std::vector<std::string>& clears) {
  JsonDocument e(&mem_);
  e["type"] = "event";
  e["name"] = name;
  e["level"] = levelName(level);
  for (const std::string& c : clears) e["clears"].add(c);
  JsonObject data = e["data"].to<JsonObject>();
  if (fill) fill(data);
  std::string out;
  serializeJson(e, out);
  if (events_.size() >= kMaxEvents) events_.erase(events_.begin());
  events_.push_back(std::move(out));
  if (state_ == State::Online) flushEvents();
}

void Device::event(const char* name, const char* message, Level level, const std::vector<std::string>& clears) {
  std::string m = message ? message : "";
  event(name, level, [&m](JsonObject d) { d["message"] = m; }, clears);
}

void Device::flushEvents() {
  while (!events_.empty() && state_ == State::Online && ws_.isOpen()) {
    if (!ws_.sendText(events_.front())) return;
    events_.erase(events_.begin());
  }
}

}  // namespace benchlink
