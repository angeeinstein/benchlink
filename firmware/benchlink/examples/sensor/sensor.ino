// benchlink example: a sensor with read-only actions and telemetry (simulated values).
//
// Fill in WiFi and the device from the benchlink dashboard (Devices -> New device), flash, and
// the device shows up online. Test it without the hub: run `benchlink-agent conform` on your
// computer and use ws://<computer>:8799 as HUB_URL.
#include <WiFi.h>
#include <Benchlink.h>

#include "SensorExample.h"

const char* WIFI_SSID = "your-wifi";
const char* WIFI_PASSWORD = "your-password";
const char* HUB_URL = "wss://benchlink.example.com";
const char* DEVICE_ID = "sensor1";
const char* DEVICE_KEY = "paste the key from the dashboard";

Benchlink bl;
SensorExample sensor([] { return (uint32_t)millis(); });

void setup() {
  Serial.begin(115200);
  WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
  while (WiFi.status() != WL_CONNECTED) delay(200);
  Serial.printf("WiFi connected: %s\n", WiFi.localIP().toString().c_str());

  bl.logTo(Serial);
  bl.hub(HUB_URL).device(DEVICE_ID, DEVICE_KEY);
  sensor.setup(bl);
  if (!bl.begin()) Serial.println("benchlink configuration is incomplete, see above");
}

void loop() { bl.loop(); }
