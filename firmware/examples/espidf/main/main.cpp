// benchlink example for ESP-IDF: a simulated lab power supply with hard limits, protection, access
// levels, events, telemetry and a ramp that answers later. The LED on LED_GPIO shows the output.
//
// Fill in WiFi and the device from the benchlink dashboard, build and flash. Without the hub: run
// `benchlink-agent conform` on your computer and use ws://<computer>:8799 as HUB_URL
// (docs/ESP32_FIRST_TEST.md).
#include <Benchlink.h>

#include "SimPowerSupply.h"
#include "driver/gpio.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"

static const char* WIFI_SSID = "your-wifi";
static const char* WIFI_PASSWORD = "your-password";
static const char* HUB_URL = "wss://benchlink.example.com";
static const char* DEVICE_ID = "psu-esp32";
static const char* DEVICE_KEY = "paste the key from the dashboard";
static const gpio_num_t LED_GPIO = GPIO_NUM_2;

static Benchlink bl;
static SimPowerSupply psu([] { return benchlink::millis32(); });

// The library runs in its own task: loop() never blocks except while connecting (TLS).
static void benchlinkTask(void*) {
  for (;;) {
    bl.loop();
    psu.loop();
    gpio_set_level(LED_GPIO, psu.outputOn() ? 1 : 0);
    vTaskDelay(1);
  }
}

extern "C" void app_main() {
  gpio_reset_pin(LED_GPIO);
  gpio_set_direction(LED_GPIO, GPIO_MODE_OUTPUT);
  gpio_set_level(LED_GPIO, 0);

  // Waits up to 30 s for an IP address; WiFi reconnects by itself later, the library too.
  benchlink::wifiConnect(WIFI_SSID, WIFI_PASSWORD);

  bl.hub(HUB_URL).device(DEVICE_ID, DEVICE_KEY);
  psu.setup(bl);
  if (!bl.begin()) {
    ESP_LOGE("app", "benchlink configuration is incomplete, see above");
    return;
  }
  xTaskCreate(benchlinkTask, "benchlink", 8192, nullptr, 5, nullptr);  // TLS needs the stack
}
