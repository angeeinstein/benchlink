# GPIO is its own component from ESP-IDF 5.3 on; before that it is part of "driver"
if(IDF_VERSION_MAJOR GREATER 5 OR IDF_VERSION_MINOR GREATER_EQUAL 3)
  set(gpio esp_driver_gpio)
else()
  set(gpio driver)
endif()
idf_component_register(
  SRCS "main.cpp"
  # SimPowerSupply.h is shared with the Arduino example
  PRIV_INCLUDE_DIRS "../../../benchlink/examples/sim_power_supply"
  PRIV_REQUIRES benchlink ${gpio}
)
