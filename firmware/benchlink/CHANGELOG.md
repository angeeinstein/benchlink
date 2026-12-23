# benchlink device library: changes

Every version is tagged `firmware-v<version>` (and released) when it reaches `main`; other projects
pin it with that tag (see `../README.md`, "Use it from another repository"). Versions follow
semantic versioning; while it is 0.x a new minor version (0.2.0) may change the API, a patch
(0.1.1) never does.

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
