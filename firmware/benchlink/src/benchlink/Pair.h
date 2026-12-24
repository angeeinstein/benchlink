// Pairing (PROTOCOL.md section 2.1): a link or a code from the dashboard gives the device its id and
// key, so nobody types or copies a key and none is in the firmware.
#pragma once

#include <string>

#include "Platform.h"

namespace benchlink {

struct PairResult {
  enum class Status {
    Ok,
    BadInput,      // not a link or code, or the address is missing: nothing was sent
    Refused,       // wrong, used or expired: make a new one in the dashboard
    NotReachable,  // no connection to benchlink in time, nothing was sent: the same link works again
    Failed,        // no usable answer: the link may be used up
  };
  Status status = Status::BadInput;
  bool ok() const { return status == Status::Ok; }
  /** For the person who pairs, in one or two sentences; empty when it worked. */
  std::string error;

  std::string deviceId, label, hubUrl;
  /** Store it with deviceId and hubUrl (Device::hub, Device::device). It is in no log and in no error. */
  std::string key;
};

/**
 * Pair once: blocks until the answer is there, normally within a second or two. Connecting and the answer
 * may take timeoutMs each, and a slow name server or network some seconds more, so call it from a task that may wait, and with
 * a Platform of its own while a Device is connected, because it uses the platform's stream.
 *
 *   benchlink::IdfPlatform net;
 *   benchlink::PairResult r = benchlink::pair(net, whatWasPasted, "RD6024", "supply on the left bench", address);
 *
 * linkOrCode: the pairing link, or its code of 8 digits. A code needs address, e.g.
 * "benchlink.example.com"; a link has its own. name: what the device is called; its id is made from it.
 */
PairResult pair(Platform& p, const std::string& linkOrCode, const std::string& name, const std::string& label = "", const std::string& address = "",
                uint32_t timeoutMs = 15000);

}  // namespace benchlink
