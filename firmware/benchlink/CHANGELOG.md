# benchlink device library: changes

Every version is tagged `firmware-v<version>` (and released) when it reaches `main`; other projects
pin it with that tag (see `../README.md`, "Use it from another repository"). Versions follow
semantic versioning; while it is 0.x a new minor version (0.2.0) may change the API, a patch
(0.1.1) never does.

## 0.11.0

- `pair()` no longer uses up a link or code when connecting takes too long: nothing is sent then, the result is
  `NotReachable`, and the same link works again. The answer has its full time from when the request was sent.
- A request that waits for a large answer is no longer copied: with deeply nested arguments that could take
  more stack than the task has.
- **Changed:** an argument may have 12 levels of objects and lists instead of about 30. Firmware that takes
  deeper ones, such as programs with loops in loops, sets its own limit: `bl.maxNesting(20)`.
- A request that is nested too deeply, or that there is no memory to read, is answered with an error at once;
  before, whoever asked waited until the time was over. An emergency stop runs even then.

## 0.10.0

- `bl.range(action, argument, min, max)`: a new range for a number argument at run time, e.g. after a limit
  changed. It holds at once, and the hub gets the changed manifest on the open connection: the device is
  not shown offline for it. `bl.manifestChanged()` does the same after `localUrl()`, `describe()` or
  `model()`. An older hub gets a new connection instead.
- `bl.localUrl("http://192.0.2.10")`: the device's own page as a link in the dashboard.

## 0.9.0

- `r.file(name, mime, data, len)`: a result that is a file, e.g. a recording as CSV. The dashboard offers it
  as a download, an AI agent gets its size and first lines. A hub that does not know files gets a text as before.

## 0.8.0

- `.checkAction("check_charge")`: before the action, the dashboard runs that one with the same arguments
  and shows its text in the question; when it answers with an error, nothing is started.
- `.optionsFrom("list_batteries", "batteries")` on an argument: the dashboard offers a list from the device.
- The simulated supply has presets (both of the above), and sends `locked` and `out1.cc`.

## 0.7.0

- `benchlink::pair(platform, linkOrCode, name, label, address)` (`benchlink/Pair.h`): the device gets its
  id and key with a link or a code of 8 digits from the dashboard, instead of a key in the firmware.
- Live values: while a dashboard page watches, channels are read every 250 ms and sent at once, then the
  normal rate again. `liveValues(ms)` sets the fastest rate, 0 switches it off.

## 0.6.0

- `.concurrent()`: an action that waits long no longer holds up the others. The hub sends it at once,
  at most two at a time; an emergency stop always gets through.
- A request that arrives while a large answer is being sent runs after it, instead of being refused.

## 0.5.0

(0.4.0 was not released.)

- Large manifests and answers use next to no internal memory on a board with external memory (PSRAM):
  JSON documents and messages go there, and a message is sent while it is written, without a copy of
  its text. Boards without PSRAM use the normal heap as before, only less of it. Firmware with a
  platform of its own can override `bigAlloc`, `bigRealloc` and `bigFree`.
- Too little memory for an answer is an error to the caller instead of a cut answer.
- Structured arguments: `.object(name, schemaJson)` and `.array(name, schemaJson)`; the schema reaches
  AI agents and the dashboard as it is, and a handler reads them with `a.object(name)`, `a.array(name)`.
- `r.by()`: who asked (source, user, client), for the device's own log.
- Manifest fields: `.category()`, `.accessMin()`, `.uses()`, `.history()` for an action, `outputs(false)`
  for a device that switches nothing.
- `event(..., clears)`: names of earlier events that this one resolves.

## 0.3.0

- An emergency stop can say what really happened: `onEmergencyStop([](Reply& r) { ... })` answers with
  `text()` once the safe state is confirmed, or with `error()`, also later (`defer()`). No answer
  within 2 s (or the time you give) becomes an error by itself. The form without `Reply` works as before.
- One of the four open requests is kept free for an emergency stop, so at most three others can be
  open; an emergency stop is never refused because of its arguments.

## 0.2.0

- `.channel("relay1.on")` after an argument: the telemetry channel with its current value, so the
  switch, slider or knob a bench builds from the action shows the device's state. Nothing else
  changes: firmware written for 0.1.0 builds as before.

## 0.1.0

- The first tagged version: connection (WebSocket over TLS), protocol v1, actions, deferred
  answers, chunks, telemetry, events, emergency stop, safe state; Arduino and ESP-IDF.
