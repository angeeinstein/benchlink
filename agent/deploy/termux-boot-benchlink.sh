#!/data/data/com.termux/files/usr/bin/sh
# Superseded by the benchlink Android app on the scope (android/README.md); kept for reference.
# Start benchlink-agent at boot inside Termux (needs the Termux:Boot app).
# Copy to ~/.termux/boot/benchlink.sh and chmod +x. The agent then talks to the scope's own SCPI
# port at 127.0.0.1:5555 (set host = "127.0.0.1" in agent.toml).
termux-wake-lock
cd "$HOME/benchlink/agent" || exit 1
exec python -m benchlink_agent -c agent.toml >> "$HOME/benchlink-agent.out" 2>&1
