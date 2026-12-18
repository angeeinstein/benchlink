"""A stand-in for the benchlink app's dashboard-only action app_update (the Android app is tested on
the emulator, e2e/android_check.py): fixed versions, so the browser check can use the App update card.

    python e2e/update_standin.py <agent.toml>    (driver = "app_update_standin")
"""
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "agent"))

from benchlink_agent import protocol  # noqa: E402
from benchlink_agent.drivers import DRIVERS  # noqa: E402
from benchlink_agent.drivers.base import Driver, action  # noqa: E402
from benchlink_agent.main import main  # noqa: E402


class AppUpdateStandIn(Driver):
    vendor = "benchlink"
    model = "App update stand-in"
    kind = "other"

    @action("emergency_stop", "Nothing to stop.", mutating=True)
    async def emergency_stop(self):
        return protocol.text("nothing to stop")

    def _info(self) -> dict:
        return {"installed": {"version_code": 154, "version_name": "0.1.154"}, "latest": {"version_code": 160, "version_name": "0.1.160"}, "newer": True}

    @action("app_update_check", "Compare the app's versions (stand-in).", access="dashboard", ui={"group": "App"})
    async def app_update_check(self):
        return protocol.json_content(self._info())

    @action("app_update", "Update the benchlink app (stand-in).", mutating=True, access="dashboard", ui={"group": "App"})
    async def app_update(self):
        info = self._info()
        info.update(status="waiting for Install to be tapped on the instrument",
                    note="Android's installer is open on the instrument's screen: tap Install there or in the remote screen.")
        return protocol.json_content(info)

DRIVERS["app_update_standin"] = AppUpdateStandIn
sys.argv = [sys.argv[0], "-c", sys.argv[1]]
sys.exit(main())
