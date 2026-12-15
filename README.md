# benchlink

Remote MCP hub for lab instruments: a Cloudflare Worker that claude.ai connects to (OAuth), and
small agents/devices that connect to it over an outbound WebSocket (per-device keys).
First device: Rigol MHO934 oscilloscope via SCPI. Planned: ESP32-controlled DPS5020 power supply.

Status: specification only. See [BRIEF.md](BRIEF.md).
