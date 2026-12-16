# The ESP-IDF build of the library in QEMU (ESP32, emulated Ethernet), against the device test tool
# on the host: real Xtensa code and the ESP-IDF stream (esp-tls), without a board. See run_qemu.sh.
cmake_minimum_required(VERSION 3.16)
list(APPEND EXTRA_COMPONENT_DIRS
  "${CMAKE_CURRENT_LIST_DIR}/../../benchlink"
  "$ENV{IDF_PATH}/examples/common_components/protocol_examples_common")
include($ENV{IDF_PATH}/tools/cmake/project.cmake)
project(benchlink_qemu)
