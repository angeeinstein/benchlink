# With BENCHLINK_QEMU_CA set (run_qemu.sh --tls), the app connects with wss:// and trusts that CA.
set(embed "")
if(DEFINED ENV{BENCHLINK_QEMU_CA})
  set(embed EMBED_TXTFILES "$ENV{BENCHLINK_QEMU_CA}")
endif()
idf_component_register(
  SRCS "main.cpp"
  PRIV_INCLUDE_DIRS "../../../benchlink/examples/sim_power_supply"
  PRIV_REQUIRES benchlink protocol_examples_common nvs_flash esp_netif esp_event
  ${embed}
)
if(DEFINED ENV{BENCHLINK_QEMU_CA})
  target_compile_definitions(${COMPONENT_LIB} PRIVATE BENCHLINK_QEMU_TLS=1)
endif()
