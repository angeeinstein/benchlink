# The benchlink device library built for a PC: unit tests and the examples as devices that talk to
# the device test tool (benchlink-agent conform). No ESP32 needed.
#
#   cmake -S firmware/host -B build/firmware && cmake --build build/firmware -j
#   build/firmware/core_tests
#   build/firmware/run_example sim_power_supply ws://127.0.0.1:8799 psu-esp32 <any key>
cmake_minimum_required(VERSION 3.16)
project(benchlink_host CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
if(NOT CMAKE_BUILD_TYPE)
  set(CMAKE_BUILD_TYPE RelWithDebInfo)
endif()
add_compile_options(-Wall -Wextra -Wno-unused-parameter)

# ArduinoJson 7: a single header, the same version the Arduino library manager installs
set(ARDUINOJSON_VERSION 7.4.3)
set(AJ_DIR ${CMAKE_BINARY_DIR}/arduinojson)
set(AJ_FILE ${AJ_DIR}/ArduinoJson.h)
if(NOT EXISTS ${AJ_FILE})
  file(DOWNLOAD https://github.com/bblanchon/ArduinoJson/releases/download/v${ARDUINOJSON_VERSION}/ArduinoJson-v${ARDUINOJSON_VERSION}.h ${AJ_FILE}
       STATUS st TLS_VERIFY ON)
  list(GET st 0 code)
  if(NOT code EQUAL 0)
    file(REMOVE ${AJ_FILE})
    message(FATAL_ERROR "could not download ArduinoJson ${ARDUINOJSON_VERSION}: ${st}")
  endif()
endif()

set(LIB ${CMAKE_CURRENT_SOURCE_DIR}/../benchlink/src)
add_library(benchlink STATIC
  ${LIB}/benchlink/Device.cpp
  ${LIB}/benchlink/WebSocket.cpp
  ${LIB}/benchlink/Util.cpp
  ${LIB}/benchlink/Pair.cpp
  PosixPlatform.cpp)
target_include_directories(benchlink PUBLIC ${LIB} ${AJ_DIR} ${CMAKE_CURRENT_SOURCE_DIR})

add_executable(run_example run_example.cpp)
target_include_directories(run_example PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/../benchlink/examples)
target_link_libraries(run_example benchlink)

add_executable(core_tests core_tests.cpp)
target_link_libraries(core_tests benchlink)
