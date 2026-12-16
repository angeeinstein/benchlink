// The simulated power supply on ESP-IDF in QEMU: Ethernet (open_eth) instead of WiFi, the test tool
// on the host as the hub (QEMU's user network reaches the host as 10.0.2.2).
#include <Benchlink.h>

#include "SimPowerSupply.h"
#include "esp_event.h"
#include "esp_netif.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "nvs_flash.h"
#include "protocol_examples_common.h"

#ifdef BENCHLINK_QEMU_TLS
extern const char qemu_ca_pem[] asm("_binary_qemu_ca_pem_start");  // the test CA (run_qemu.sh --tls)
#endif

static Benchlink bl;
static SimPowerSupply psu([] { return benchlink::millis32(); });

static void benchlinkTask(void*) {
  for (;;) {
    bl.loop();
    psu.loop();
    vTaskDelay(1);
  }
}

extern "C" void app_main() {
  ESP_ERROR_CHECK(nvs_flash_init());
  ESP_ERROR_CHECK(esp_netif_init());
  ESP_ERROR_CHECK(esp_event_loop_create_default());
  ESP_ERROR_CHECK(example_connect());
#ifdef BENCHLINK_QEMU_TLS
  bl.rootCA(qemu_ca_pem).hub("wss://10.0.2.2:8799");
#else
  bl.hub("ws://10.0.2.2:8799");
#endif
  bl.device("psu-qemu", "qemu-test-key");
  psu.setup(bl);
  if (!bl.begin()) return;
  xTaskCreate(benchlinkTask, "benchlink", 8192, nullptr, 5, nullptr);
}
