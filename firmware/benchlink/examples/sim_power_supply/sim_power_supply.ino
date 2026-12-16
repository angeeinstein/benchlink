// benchlink example: a simulated lab power supply with hard limits, protection, access levels,
// events, telemetry and a ramp that answers later. The built-in LED shows the output state.
//
// Fill in WiFi and the device from the benchlink dashboard, flash, and it shows up online.
// Without the hub: run `benchlink-agent conform` on your computer, HUB_URL = ws://<computer>:8799.
#include <WiFi.h>
#include <Benchlink.h>

#include "SimPowerSupply.h"

const char* WIFI_SSID = "your-wifi";
const char* WIFI_PASSWORD = "your-password";
const char* HUB_URL = "wss://benchlink.example.com";
const char* DEVICE_ID = "psu-esp32";
const char* DEVICE_KEY = "paste the key from the dashboard";

#ifndef LED_BUILTIN
#define LED_BUILTIN 2
#endif

Benchlink bl;
SimPowerSupply psu([] { return (uint32_t)millis(); });

void setup() {
  Serial.begin(115200);
  pinMode(LED_BUILTIN, OUTPUT);
  WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
  while (WiFi.status() != WL_CONNECTED) delay(200);

  bl.logTo(Serial);
  bl.hub(HUB_URL).device(DEVICE_ID, DEVICE_KEY);
  psu.setup(bl);
  if (!bl.begin()) Serial.println("benchlink configuration is incomplete, see above");
}

void loop() {
  bl.loop();
  psu.loop();
  digitalWrite(LED_BUILTIN, psu.outputOn() ? HIGH : LOW);
}
