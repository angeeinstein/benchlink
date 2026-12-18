# benchlink device library: changes

Every version is tagged `firmware-v<version>` (and released) when it reaches `main`; other projects
pin it with that tag (see `../README.md`, "Use it from another repository"). Versions follow
semantic versioning; while it is 0.x a new minor version (0.2.0) may change the API, a patch
(0.1.1) never does.

## 0.1.0

- The first tagged version: connection (WebSocket over TLS), protocol v1, actions, deferred
  answers, chunks, telemetry, events, emergency stop, safe state; Arduino and ESP-IDF.
