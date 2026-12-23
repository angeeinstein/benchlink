// Big blocks on an ESP32: in external memory (PSRAM) where the board has some, else as malloc.
#pragma once

#if defined(ESP_PLATFORM) || defined(ESP32)

#include <esp_heap_caps.h>

#include <cstdlib>

namespace benchlink {

inline bool hasPsram() {
  static const bool has = heap_caps_get_total_size(MALLOC_CAP_SPIRAM) > 0;
  return has;
}

inline void* espBigAlloc(size_t n) {
  void* p = hasPsram() ? heap_caps_malloc(n, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT) : nullptr;
  return p ? p : malloc(n);
}

inline void* espBigRealloc(void* old, size_t n) {
  void* p = hasPsram() ? heap_caps_realloc(old, n, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT) : nullptr;
  return p ? p : realloc(old, n);
}

}  // namespace benchlink

#endif
