# The library as an ESP-IDF component (idf.py, or PlatformIO with framework = espidf).
# Add this folder to your project, e.g. in the project's CMakeLists.txt before project():
#   list(APPEND EXTRA_COMPONENT_DIRS path/to/firmware/benchlink)
# ArduinoJson comes from the ESP Component Registry (idf_component.yml). Offline, without the
# component manager (IDF_COMPONENT_MANAGER=0): set BENCHLINK_ARDUINOJSON_DIR to a folder that
# contains ArduinoJson.h.
set(extra_includes "")
if(DEFINED ENV{BENCHLINK_ARDUINOJSON_DIR})
  list(APPEND extra_includes "$ENV{BENCHLINK_ARDUINOJSON_DIR}")
endif()
idf_component_register(
  SRCS "src/benchlink/Device.cpp"
       "src/benchlink/WebSocket.cpp"
       "src/benchlink/Util.cpp"
       "src/benchlink/Pair.cpp"
       "src/benchlink/IdfPlatform.cpp"
  INCLUDE_DIRS "src" ${extra_includes}
  REQUIRES esp-tls esp_timer
  PRIV_REQUIRES mbedtls esp_wifi esp_netif esp_event nvs_flash
)
