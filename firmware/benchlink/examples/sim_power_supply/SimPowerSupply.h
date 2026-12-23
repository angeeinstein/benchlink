// A simulated single-output lab power supply, like the Python agent's sim_psu driver: hard limits
// on every setpoint, a short-circuit protection that only a person can reset, access levels,
// events and telemetry. Plus a voltage ramp that answers later (a deferred reply).
//
// Used by sim_power_supply.ino on the ESP32 and by the PC build (firmware/host) for tests.
// A real supply keeps this structure and replaces the simulation with its hardware.
#pragma once

#include <cmath>
#include <cstdio>
#include <functional>
#include <string>
#include <vector>

#include "benchlink/Device.h"

class SimPowerSupply {
 public:
  static constexpr double kHwMaxV = 60, kHwMaxI = 24, kShortOhm = 0.5;
  static constexpr uint32_t kReadBackMs = 150;  // reading the output state back from the supply

  explicit SimPowerSupply(std::function<uint32_t()> clock) : clock_(std::move(clock)) {}

  void setup(benchlink::Device& bl) {
    bl_ = &bl;
    bl.describe("power_supply",
                "Simulated single-output lab power supply (0-60 V, 0-24 A) with hard limits, short-circuit protection and a "
                "simulated resistive load. Nothing real is connected.")
        .vendor("benchlink")
        .model("ESP32 simulated power supply");
    bl.trait("power_output/1").trait("telemetry/1").trait("limits/1");

    bl.action("get_status", "Output state: enabled, setpoints, measured voltage/current/power, CV/CC mode, protection state and limits.")
        .ui("Output", "readout")
        .order(0)
        .handler([this](benchlink::Args&, benchlink::Reply& r) { status(r.json()); });

    bl.action("set_output", "Set voltage and/or current setpoint and/or switch the output. Setpoints above the hard limits (get_limits) are refused; the limits themselves are changed only with set_limits.")
        .mutating()
        .ui("Output")
        .order(1)
        .number("voltage_v", 0, kHwMaxV, "V", "Voltage setpoint").widget("slider").step(0.01)
        .number("current_a", 0, kHwMaxI, "A", "Current limit setpoint").widget("slider").step(0.001)
        .boolean("enabled", "Output on/off").widget("toggle")
        .handler([this](benchlink::Args& a, benchlink::Reply& r) { setOutput(a, r); });

    bl.action("ramp_voltage", "Ramp the voltage setpoint linearly to a target, then answer. Ends early on emergency_stop.")
        .mutating()
        .ui("Output")
        .order(2)
        .number("target_v", 0, kHwMaxV, "V", "Target voltage").required()
        .number("seconds", 0.1, 60, "s", "Duration of the ramp").required()
        .handler([this](benchlink::Args& a, benchlink::Reply& r) { startRamp(a, r); })
        .onCancel([this](benchlink::Reply&) { ramping_ = false; });

    bl.action("run_profile", "Hold a list of voltages one after the other, then answer. The output must be on; ends early on emergency_stop.")
        .mutating()
        .ui("Output")
        .order(3)
        .array("steps", R"({"type":"array","minItems":1,"maxItems":20,"description":"Voltages and how long to hold each","items":{"type":"object","properties":{"voltage_v":{"type":"number","minimum":0,"maximum":60},"seconds":{"type":"number","minimum":0.1,"maximum":60}},"required":["voltage_v","seconds"],"additionalProperties":false}})").required()
        .handler([this](benchlink::Args& a, benchlink::Reply& r) { startProfile(a, r); })
        .onCancel([this](benchlink::Reply&) { steps_.clear(); });

    // a wait may take minutes: concurrent, so everything else still works meanwhile
    bl.action("wait_until_off", "Wait until the output is off (switched off, protection tripped), at most timeout_s; an emergency stop ends it with an error. Other actions keep working meanwhile. Give the call a timeout_ms longer than timeout_s.")
        .ui("Waiting")
        .concurrent()
        .number("timeout_s", 0.1, 280, "s", "Longest wait")
        .handler([this](benchlink::Args& a, benchlink::Reply& r) { waits_.push_back({r.defer(), clock_(), (uint32_t)(a.number("timeout_s", 20) * 1000)}); });

    // a list from the device, and an action with a check before it: the dashboard shows the names, and
    // asks with the text of check_preset
    bl.action("list_presets", "The stored presets: id, name, voltage and current limit.")
        .ui("Presets")
        .order(0)
        .handler([](benchlink::Args&, benchlink::Reply& r) {
          JsonArray list = r.json()["presets"].to<JsonArray>();
          for (const Preset& p : presets()) {
            JsonObject o = list.add<JsonObject>();
            o["id"] = p.id;
            o["name"] = p.name;
            o["voltage_v"] = p.v;
            o["current_a"] = p.i;
          }
        });

    bl.action("check_preset", "What recall_preset would set, or why it is refused. Changes nothing.")
        .ui("Presets")
        .order(1)
        .string("preset", 32, "Id of the preset, from list_presets").optionsFrom("list_presets", "presets").required()
        .handler([this](benchlink::Args& a, benchlink::Reply& r) {
          const Preset* p = preset(a, r);
          if (!p) return;
          char text[120];
          snprintf(text, sizeof text, "%s: sets %.2f V and at most %.2f A. The output is %s.", p->name, p->v, p->i,
                   enabled_ ? "ON and changes at once" : "off and stays off");
          r.text(text);
        });

    bl.action("recall_preset", "Take over the setpoints of a preset. The output stays as it is, on or off.")
        .mutating()
        .confirm()
        .checkAction("check_preset")
        .ui("Presets")
        .order(2)
        .string("preset", 32, "Id of the preset, from list_presets").optionsFrom("list_presets", "presets").required()
        .handler([this](benchlink::Args& a, benchlink::Reply& r) {
          if (!link_) return (void)r.error("the supply does not answer: nothing was changed");
          const Preset* p = preset(a, r);
          if (!p) return;
          vSet_ = p->v, iSet_ = p->i;
          status(r.json());
        });

    bl.action("get_limits", "Hard limits enforced by the supply on every setpoint, and the hardware maximum.")
        .ui("Limits")
        .order(0)
        .handler([this](benchlink::Args&, benchlink::Reply& r) {
          JsonObject d = r.json();
          d["v_max"] = vMax_;
          d["i_max"] = iMax_;
          d["hardware"]["v_max"] = kHwMaxV;
          d["hardware"]["i_max"] = kHwMaxI;
        });

    bl.action("set_limits", "Change the hard limits. Protected: only when the user explicitly asked for this exact change. Setpoints above new, lower limits are lowered to them.")
        .mutating()
        .access(benchlink::Access::Explicit)
        .confirm()
        .ui("Limits")
        .order(1)
        .number("v_max", 0.1, kHwMaxV, "V", "Voltage limit").widget("number").step(0.1)
        .number("i_max", 0.01, kHwMaxI, "A", "Current limit").widget("number").step(0.01)
        .handler([this](benchlink::Args& a, benchlink::Reply& r) { setLimits(a, r); });

    bl.action("reset_protection", "Clear a tripped protection (e.g. after a short circuit). The output stays off. Only a person in the dashboard may do this.")
        .mutating()
        .access(benchlink::Access::Dashboard)
        .confirm()
        .ui("Protection")
        .handler([this](benchlink::Args&, benchlink::Reply& r) {
          bool was = tripped_;
          tripped_ = false;
          // clears: the dashboard no longer shows the trip as the supply's alert
          bl_->event("protection_reset", ("protection reset" + by(r)).c_str(), benchlink::Level::Info, {"protection_tripped"});
          JsonObject d = r.json();
          d["reset"] = was ? "SCP" : nullptr;
          d["enabled"] = enabled_;
        });

    bl.action("calibrate", "Calibration of the output. Only on the supply itself (front panel); listed for information.")
        .mutating()
        .access(benchlink::Access::None)
        .ui("Protection")
        .handler([](benchlink::Args&, benchlink::Reply& r) { r.error("calibration is only available on the device itself"); });

    bl.action("set_load", "Simulation only: resistance of the simulated load. Below 0.5 ohm counts as a short circuit and trips the protection.")
        .mutating()
        .ui("Simulation")
        .unit("Ω")
        .number("ohms", 0.01, 100000, nullptr, "Load resistance").required()
        .handler([this](benchlink::Args& a, benchlink::Reply& r) {
          load_ = a.number("ohms");
          status(r.json());
        });

    bl.action("set_link", "Simulation only: whether the supply answers its controller. While it does not, its values are unknown and an emergency stop cannot be confirmed.")
        .mutating()
        .ui("Simulation")
        .boolean("answers", "The supply answers").required()
        .handler([this](benchlink::Args& a, benchlink::Reply& r) {
          link_ = a.boolean("answers");
          if (link_ && offPending_) switchOff();  // the "off" that could not be delivered
          status(r.json());
        });

    bl.telemetry("out1.v", "V", "Voltage").every(1000, [this] { return known(measure().v); });
    bl.telemetry("out1.i", "A", "Current").every(1000, [this] { return known(measure().i); });
    bl.telemetry("out1.p", "W", "Power").every(1000, [this] { Meas m = measure(); return known(m.v * m.i); });
    bl.telemetry("out1.on", nullptr, "Output on").every(1000, [this] { return known(enabled_ ? 1.0 : 0.0); });
    // optional: the setpoints, so a dashboard shows changes made by others without asking
    bl.telemetry("out1.v_set", "V", "Voltage setpoint").every(1000, [this] { return known(vSet_); });
    bl.telemetry("out1.i_set", "A", "Current limit").every(1000, [this] { return known(iSet_); });

    // optional: without it the dashboard guesses CV or CC from the numbers
    bl.telemetry("out1.cc", nullptr, "Constant current").every(1000, [this] { return known(measure().mode[1] == 'C' ? 1.0 : 0.0); });

    // A real supply is asked whether its output is off before the stop is answered. When it does not
    // answer, the library reports that by itself: nobody is told that the stop worked.
    bl.onEmergencyStop([this](benchlink::Reply& r) {
      safeState();
      bl_->event("stopped", ("emergency stop" + by(r)).c_str(), benchlink::Level::Warning);
      stop_ = r.defer();
      stopAt_ = clock_();
    });
    bl.onConnectionLost(5000, [this] { safeState(); });  // the hub cannot switch it off for us
  }

  /** Call from loop(): runs the ramp and the protection. */
  void loop() {
    measure();  // trips the protection on a short circuit
    // what was read back decides, not that the "off" was sent
    if (stop_.active() && link_ && !enabled_ && clock_() - stopAt_ >= kReadBackMs) stop_.text("output off, confirmed"), stop_.send();
    runProfile();
    runWaits();
    if (!ramping_) return;
    if (!ramp_.active()) {  // cancelled by the hub or the connection dropped: stop where it is
      ramping_ = false;
      return;
    }
    double f = (clock_() - rampStart_) / rampMs_;
    if (f >= 1) {
      vSet_ = rampTarget_;
      ramping_ = false;
      ramp_.json()["v_set"] = vSet_;
      ramp_.send();
      return;
    }
    vSet_ = rampFrom_ + (rampTarget_ - rampFrom_) * f;
  }

  bool outputOn() const { return enabled_; }

 private:
  struct Preset {
    const char *id, *name;
    double v, i;
  };
  static const std::vector<Preset>& presets() {  // the last one is above the default limits on purpose
    static const std::vector<Preset> list = {{"p1", "USB, 5 V", 5, 1}, {"p2", "Car battery, 13.8 V", 13.8, 3}, {"p3", "Motor, 48 V", 48, 4}};
    return list;
  }

  /** The preset that was asked for, or null after an error answer. */
  const Preset* preset(benchlink::Args& a, benchlink::Reply& r) {
    std::string id = a.string("preset");
    for (const Preset& p : presets()) {
      if (id != p.id) continue;
      if (p.v <= vMax_ && p.i <= iMax_) return &p;
      char msg[160];
      snprintf(msg, sizeof msg, "%s: %g V, %g A is above the hard limits of %g V, %g A", p.name, p.v, p.i, vMax_, iMax_);
      return r.error(msg), nullptr;
    }
    return r.error("there is no such preset (see list_presets)"), nullptr;
  }

  struct Meas {
    double v, i;
    const char* mode;
  };

  /** For the event list: ", by Claude", or nothing when the hub did not say. */
  static std::string by(const benchlink::Reply& r) {
    std::string who = r.by().name();
    return who.empty() ? "" : ", by " + who;
  }

  void safeState() {
    ramping_ = false;  // the library ends the ramp's request (emergency stop, connection lost)
    steps_.clear();
    if (link_) switchOff();
    else offPending_ = true;
  }

  void switchOff() {
    enabled_ = false;
    offPending_ = false;
  }

  /** Not known while the supply does not answer: NaN goes out as null, never as 0. */
  double known(double v) const { return link_ ? v : NAN; }

  /** Stop a running ramp and answer its request, so the hub's queue goes on. */
  void stopRamp(const char* why) {
    ramping_ = false;
    if (ramp_.active()) ramp_.error(why);
  }

  void stopProfile(const char* why) {
    if (steps_.empty()) return;
    steps_.clear();
    if (profile_.active()) profile_.error(why);
  }

  Meas measure() {
    if (enabled_ && load_ < kShortOhm && vSet_ > 0) {
      enabled_ = false;
      tripped_ = true;
      stopRamp("protection tripped (SCP) during the ramp: output switched off");
      bl_->event("protection_tripped", benchlink::Level::Alarm, [](JsonObject d) {
        d["protection"] = "SCP";
        d["message"] = "short circuit on out1: output switched off; reset it in the dashboard";
      });
    }
    if (!enabled_) return {0, 0, "OFF"};
    double iLoad = vSet_ / load_;
    if (iLoad > iSet_) return {iSet_ * load_, iSet_, "CC"};
    return {vSet_, iLoad, "CV"};
  }

  void status(JsonObject d) {
    Meas m = measure();
    // optional, for the panel: why the output cannot simply be changed now
    if (!link_) d["locked"] = "The supply does not answer.";
    else if (tripped_) d["locked"] = "Reset the protection, then switch the output on.";
    else d["locked"] = nullptr;
    if (!link_) {
      JsonObject o = d["outputs"].to<JsonArray>().add<JsonObject>();
      o["id"] = "out1";
      for (const char* k : {"enabled", "v_set", "i_set", "v_meas", "i_meas", "p_meas", "mode"}) o[k] = nullptr;
      d["message"] = "the supply does not answer: its values are unknown";
      return;
    }
    JsonObject o = d["outputs"].to<JsonArray>().add<JsonObject>();
    o["id"] = "out1";
    o["enabled"] = enabled_;
    o["v_set"] = vSet_;
    o["i_set"] = iSet_;
    o["v_meas"] = m.v;
    o["i_meas"] = m.i;
    o["p_meas"] = m.v * m.i;
    o["mode"] = m.mode;
    if (tripped_) d["protection"] = "SCP";
    else d["protection"] = nullptr;
    d["limits"]["v_max"] = vMax_;
    d["limits"]["i_max"] = iMax_;
    d["load_ohm"] = load_;
  }

  bool refuse(benchlink::Reply& r, const char* what, double value, const char* unit, double limit) {
    char msg[160];
    snprintf(msg, sizeof msg, "%s %g %s is above the hard limit of %g %s; the limit can only be changed with set_limits", what, value, unit, limit, unit);
    bl_->event("setpoint_refused", msg, benchlink::Level::Warning);
    r.error(msg);
    return false;
  }

  void setOutput(benchlink::Args& a, benchlink::Reply& r) {
    if (!link_) return r.error("the supply does not answer: nothing was changed");
    if (!a.has("voltage_v") && !a.has("current_a") && !a.has("enabled")) return r.error("give voltage_v, current_a and/or enabled");
    if (a.has("voltage_v") && a.number("voltage_v") > vMax_) return (void)refuse(r, "voltage", a.number("voltage_v"), "V", vMax_);
    if (a.has("current_a") && a.number("current_a") > iMax_) return (void)refuse(r, "current", a.number("current_a"), "A", iMax_);
    if (a.boolean("enabled") && stop_.active()) return r.error("an emergency stop is not confirmed yet: nothing was changed");
    if (a.boolean("enabled") && tripped_) return r.error("protection tripped (SCP): a person must reset it in the dashboard (reset_protection) first");
    if (a.has("voltage_v")) {
      if (ramping_) stopRamp("replaced by a new voltage setpoint (set_output)");
      stopProfile("replaced by a new voltage setpoint (set_output)");
      vSet_ = a.number("voltage_v");
    }
    if (a.has("current_a")) iSet_ = a.number("current_a");
    if (a.has("enabled")) enabled_ = a.boolean("enabled");
    status(r.json());
  }

  void startRamp(benchlink::Args& a, benchlink::Reply& r) {
    if (!link_) return r.error("the supply does not answer: nothing was changed");
    double target = a.number("target_v");
    if (target > vMax_) return (void)refuse(r, "voltage", target, "V", vMax_);
    if (ramping_ && ramp_.active()) ramp_.error("replaced by a new ramp");
    stopProfile("replaced by a ramp");
    rampFrom_ = vSet_;
    rampTarget_ = target;
    rampStart_ = clock_();
    rampMs_ = a.number("seconds") * 1000.0;
    ramping_ = true;
    ramp_ = r.defer();  // answered from loop() when the ramp is done
  }

  // the library has checked that steps is a list; what is in it is checked here
  void startProfile(benchlink::Args& a, benchlink::Reply& r) {
    if (!link_) return r.error("the supply does not answer: nothing was changed");
    if (!enabled_) return r.error("the output is off: switch it on with set_output first");
    std::vector<Step> steps;
    for (JsonVariantConst s : a.array("steps")) {
      if (!s["voltage_v"].is<double>() || !s["seconds"].is<double>()) return r.error("every step needs voltage_v and seconds");
      Step step{s["voltage_v"].as<double>(), s["seconds"].as<double>()};
      if (step.v > vMax_) return (void)refuse(r, "voltage", step.v, "V", vMax_);
      if (step.v < 0 || step.s < 0.1 || step.s > 60) return r.error("a step is 0 V or more, for 0.1 to 60 s");
      steps.push_back(step);
    }
    if (steps.empty() || steps.size() > 20) return r.error("give 1 to 20 steps");
    if (!steps_.empty() && profile_.active()) profile_.error("replaced by a new profile");
    if (ramping_) stopRamp("replaced by a profile");
    steps_ = steps;
    profileCount_ = steps.size();
    vSet_ = steps_[0].v;
    stepStart_ = clock_();
    profile_ = r.defer();
  }

  void runWaits() {
    for (size_t i = 0; i < waits_.size();) {
      Wait& w = waits_[i];
      bool off = link_ && !enabled_;
      if (w.reply.active() && !off && clock_() - w.start < w.ms) {
        i++;
        continue;
      }
      if (w.reply.active()) {  // else ended by the hub or an emergency stop
        JsonObject d = w.reply.json();
        d["off"] = off;
        d["protection"] = tripped_ ? "SCP" : nullptr;
        w.reply.send();
      }
      waits_.erase(waits_.begin() + i);
    }
  }

  void runProfile() {
    if (steps_.empty()) return;
    if (!enabled_) {  // tripped or switched off
      steps_.clear();
      if (profile_.active()) profile_.error("the output was switched off during the profile");
      return;
    }
    if (clock_() - stepStart_ < steps_[0].s * 1000) return;
    steps_.erase(steps_.begin());
    stepStart_ = clock_();
    if (!steps_.empty()) {
      vSet_ = steps_[0].v;
      return;
    }
    profile_.json()["steps_done"] = profileCount_;
    profile_.send();
  }

  void setLimits(benchlink::Args& a, benchlink::Reply& r) {
    if (!a.has("v_max") && !a.has("i_max")) return r.error("give v_max and/or i_max");
    double oldV = vMax_, oldI = iMax_;
    if (a.has("v_max")) vMax_ = a.number("v_max");
    if (a.has("i_max")) iMax_ = a.number("i_max");
    JsonObject d = r.json();
    JsonObject lowered = d["setpoints_lowered"].to<JsonObject>();
    if (vSet_ > vMax_) vSet_ = vMax_, lowered["v_set"] = vMax_;
    if (iSet_ > iMax_) iSet_ = iMax_, lowered["i_set"] = iMax_;
    d["v_max"] = vMax_;
    d["i_max"] = iMax_;
    bl_->range("ramp_voltage", "target_v", 0, vMax_);  // the hub learns of it without a new connection
    bl_->event("limits_changed", benchlink::Level::Warning, [&](JsonObject e) {
      e["old"]["v_max"] = oldV;
      e["old"]["i_max"] = oldI;
      e["new"]["v_max"] = vMax_;
      e["new"]["i_max"] = iMax_;
    });
  }

  std::function<uint32_t()> clock_;
  benchlink::Device* bl_ = nullptr;
  double vMax_ = 25, iMax_ = 5, vSet_ = 0, iSet_ = 1, load_ = 10;
  bool enabled_ = false, tripped_ = false;
  bool link_ = true, offPending_ = false;  // simulated: the supply answers; an "off" waits for it
  benchlink::Reply stop_;
  uint32_t stopAt_ = 0;
  bool ramping_ = false;
  double rampFrom_ = 0, rampTarget_ = 0, rampMs_ = 1;
  uint32_t rampStart_ = 0;
  struct Step {
    double v, s;
  };
  struct Wait {
    benchlink::Reply reply;
    uint32_t start, ms;
  };
  std::vector<Wait> waits_;
  std::vector<Step> steps_;  // still to do, the first one is held now
  size_t profileCount_ = 0;
  uint32_t stepStart_ = 0;
  benchlink::Reply profile_;
  benchlink::Reply ramp_;
};
