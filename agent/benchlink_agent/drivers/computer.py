"""The PC itself (docs/DEVICE_MODEL.md section 2): the device the agent pairs as, and the gateway for
the instruments it reaches (a scope on the network, a webcam). It only tells benchlink that the agent
runs and on which computer; the instruments are devices of their own.

agent.toml (written by `benchlink-agent pair <link>`):

    [[device]]
    id = "lab-pc"
    driver = "computer"
    key = "..."
"""

from __future__ import annotations

import platform
import socket
import sys

from .. import __version__
from .base import Driver, action


class ComputerDriver(Driver):
    #: the computer itself switches nothing: each instrument behind it has its own STOP
    outputs = False
    vendor = "benchlink"
    kind = "computer"
    description = ("The computer the benchlink agent runs on: the gateway for the instruments it reaches "
                   "(each of them is a device of its own in benchlink).")

    def __init__(self, device_id: str, config: dict):
        super().__init__(device_id, config)
        self.model = f"{platform.system() or 'PC'} {platform.release()}".strip()

    @action("get_info", "The computer the agent runs on: its name, operating system and the agent's version.")
    async def get_info(self):
        return {
            "host": socket.gethostname(),
            "system": platform.system(),
            "release": platform.release(),
            "machine": platform.machine(),
            "python": sys.version.split()[0],
            "agent_version": __version__,
        }

    @action("emergency_stop", "Nothing to switch off on the computer itself: each instrument behind it has its own STOP.", mutating=True)
    async def emergency_stop(self):
        return "nothing to switch off on the computer itself; each instrument behind it has its own STOP"
