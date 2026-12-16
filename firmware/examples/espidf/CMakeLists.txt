# benchlink example for ESP-IDF: the simulated power supply.
# Builds with idf.py (idf.py set-target esp32 && idf.py build flash monitor)
# and with PlatformIO (pio run -e esp32 -t upload -t monitor), see platformio.ini.
cmake_minimum_required(VERSION 3.16)
# the library, as an ESP-IDF component; in your own project use its path (or copy it to components/)
list(APPEND EXTRA_COMPONENT_DIRS "${CMAKE_CURRENT_LIST_DIR}/../../benchlink")
include($ENV{IDF_PATH}/tools/cmake/project.cmake)
project(benchlink_sim_power_supply)
