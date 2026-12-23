#if !defined(ARDUINO) && defined(ESP_PLATFORM)

#include "IdfPlatform.h"

#include <errno.h>
#include <fcntl.h>
#include <string.h>

#include "EspMemory.h"
#include "default_roots.h"
#include "esp_crt_bundle.h"
#include "esp_event.h"
#include "esp_log.h"
#include "esp_netif.h"
#include "esp_random.h"
#include "esp_timer.h"
#include "esp_tls.h"
#include "esp_wifi.h"
#include "freertos/FreeRTOS.h"
#include "freertos/event_groups.h"
#include "freertos/task.h"
#include "nvs_flash.h"
#include "sdkconfig.h"

namespace benchlink {

static const char* TAG = "benchlink";

void* IdfPlatform::bigAlloc(size_t n) { return espBigAlloc(n); }
void* IdfPlatform::bigRealloc(void* p, size_t n) { return espBigRealloc(p, n); }

bool IdfStream::connect(const std::string& host, uint16_t port, bool tls, uint32_t timeoutMs, std::string& err) {
  stop();
  esp_tls_t* t = esp_tls_init();
  if (!t) return err = "out of memory", false;
  esp_tls_cfg_t cfg = {};
  cfg.timeout_ms = (int)timeoutMs;
  if (!tls) {
    cfg.is_plain_tcp = true;
  } else if (rootCA_) {
    cfg.cacert_buf = (const unsigned char*)rootCA_;
    cfg.cacert_bytes = strlen(rootCA_) + 1;
  } else {
#if defined(CONFIG_MBEDTLS_CERTIFICATE_BUNDLE) && CONFIG_MBEDTLS_CERTIFICATE_BUNDLE
    cfg.crt_bundle_attach = esp_crt_bundle_attach;  // the Mozilla CA list built into ESP-IDF
#else
    cfg.cacert_buf = (const unsigned char*)kDefaultRootCAs;
    cfg.cacert_bytes = sizeof(kDefaultRootCAs);
#endif
  }
  if (esp_tls_conn_new_sync(host.c_str(), (int)host.size(), port, &cfg, t) != 1) {
    esp_tls_conn_destroy(t);
    err = std::string(tls ? "TLS connection to " : "connection to ") + host + " failed";
    return false;
  }
  // non-blocking from now on: read() must return at once when nothing is waiting
  int fd = -1;
  if (esp_tls_get_conn_sockfd(t, &fd) == ESP_OK && fd >= 0) fcntl(fd, F_SETFL, fcntl(fd, F_GETFL, 0) | O_NONBLOCK);
  tls_ = t;
  plain_ = !tls;
  return true;
}

static bool wouldBlock(ssize_t n, bool plain) {
  if (n == ESP_TLS_ERR_SSL_WANT_READ || n == ESP_TLS_ERR_SSL_WANT_WRITE) return true;
  return plain && n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK);
}

bool IdfStream::write(const uint8_t* data, size_t len) {
  if (!tls_) return false;
  int64_t deadline = esp_timer_get_time() + 10 * 1000 * 1000;
  while (len) {
    ssize_t n = esp_tls_conn_write(tls_, data, len);
    if (n > 0) {
      data += n, len -= (size_t)n;
    } else if (wouldBlock(n, plain_) && esp_timer_get_time() < deadline) {
      vTaskDelay(1);
    } else {
      return false;
    }
  }
  return true;
}

int IdfStream::read(uint8_t* buf, size_t len) {
  if (!tls_) return -1;
  ssize_t n = esp_tls_conn_read(tls_, buf, len);
  if (n > 0) return (int)n;
  if (n == 0) return -1;  // closed by the hub
  return wouldBlock(n, plain_) ? 0 : -1;
}

void IdfStream::stop() {
  if (tls_) esp_tls_conn_destroy(tls_);
  tls_ = nullptr;
}

uint32_t millis32() { return (uint32_t)(esp_timer_get_time() / 1000); }
uint32_t IdfPlatform::millis() { return millis32(); }
uint32_t IdfPlatform::random32() { return esp_random(); }

void IdfPlatform::sleepMs(uint32_t ms) {
  TickType_t ticks = pdMS_TO_TICKS(ms);
  vTaskDelay(ticks ? ticks : 1);
}

void IdfPlatform::log(LogLevel level, const char* msg) {
  if (!strncmp(msg, "benchlink: ", 11)) msg += 11;  // the tag says it already
  switch (level) {
    case LogLevel::Debug: ESP_LOGD(TAG, "%s", msg); break;
    case LogLevel::Info: ESP_LOGI(TAG, "%s", msg); break;
    case LogLevel::Warning: ESP_LOGW(TAG, "%s", msg); break;
    default: ESP_LOGE(TAG, "%s", msg); break;
  }
}

// -- WiFi helper --------------------------------------------------------------------------------

static EventGroupHandle_t wifiEvents;
static const EventBits_t GOT_IP = BIT0;

static void onWifiEvent(void*, esp_event_base_t base, int32_t id, void*) {
  if (base == WIFI_EVENT && id == WIFI_EVENT_STA_START) {
    esp_wifi_connect();
  } else if (base == WIFI_EVENT && id == WIFI_EVENT_STA_DISCONNECTED) {
    xEventGroupClearBits(wifiEvents, GOT_IP);
    esp_wifi_connect();  // keep trying; the library reconnects to the hub once WiFi is back
  } else if (base == IP_EVENT && id == IP_EVENT_STA_GOT_IP) {
    xEventGroupSetBits(wifiEvents, GOT_IP);
  }
}

bool wifiConnect(const char* ssid, const char* password, uint32_t timeoutMs) {
  if (!wifiEvents) {
    esp_err_t e = nvs_flash_init();
    if (e == ESP_ERR_NVS_NO_FREE_PAGES || e == ESP_ERR_NVS_NEW_VERSION_FOUND) {
      ESP_ERROR_CHECK(nvs_flash_erase());
      e = nvs_flash_init();
    }
    ESP_ERROR_CHECK(e);
    ESP_ERROR_CHECK(esp_netif_init());
    e = esp_event_loop_create_default();
    if (e != ESP_OK && e != ESP_ERR_INVALID_STATE) ESP_ERROR_CHECK(e);  // already created: fine
    esp_netif_create_default_wifi_sta();
    wifi_init_config_t init = WIFI_INIT_CONFIG_DEFAULT();
    ESP_ERROR_CHECK(esp_wifi_init(&init));
    wifiEvents = xEventGroupCreate();
    ESP_ERROR_CHECK(esp_event_handler_register(WIFI_EVENT, ESP_EVENT_ANY_ID, &onWifiEvent, nullptr));
    ESP_ERROR_CHECK(esp_event_handler_register(IP_EVENT, IP_EVENT_STA_GOT_IP, &onWifiEvent, nullptr));
    wifi_config_t cfg = {};
    // fixed-size fields: a 32-byte SSID or a 64-character hex key fills them without a NUL
    memcpy(cfg.sta.ssid, ssid, strnlen(ssid, sizeof(cfg.sta.ssid)));
    memcpy(cfg.sta.password, password, strnlen(password, sizeof(cfg.sta.password)));
    ESP_ERROR_CHECK(esp_wifi_set_mode(WIFI_MODE_STA));
    ESP_ERROR_CHECK(esp_wifi_set_config(WIFI_IF_STA, &cfg));
    ESP_ERROR_CHECK(esp_wifi_start());
    ESP_LOGI(TAG, "connecting to WiFi '%s'", ssid);
  }
  EventBits_t bits = xEventGroupWaitBits(wifiEvents, GOT_IP, pdFALSE, pdTRUE, pdMS_TO_TICKS(timeoutMs));
  if (!(bits & GOT_IP)) {
    ESP_LOGW(TAG, "no WiFi connection after %u ms", (unsigned)timeoutMs);
    return false;
  }
  esp_netif_ip_info_t ip;
  if (esp_netif_get_ip_info(esp_netif_get_handle_from_ifkey("WIFI_STA_DEF"), &ip) == ESP_OK) ESP_LOGI(TAG, "WiFi connected: " IPSTR, IP2STR(&ip.ip));
  return true;
}

}  // namespace benchlink

#endif
