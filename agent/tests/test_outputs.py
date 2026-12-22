"""STOP only where there are outputs (docs/DEVICE_MODEL.md section 5): "outputs": false in the manifest."""
import unittest

from benchlink_agent.drivers import create_driver


def manifest(driver: str, options: dict | None = None) -> dict:
    return create_driver(driver, "d", {"options": options or {}}).manifest()


class OutputsTest(unittest.TestCase):
    def test_devices_that_switch_nothing_say_so(self):
        for name, opts in [("sim_sensors", {}), ("sim_microphone", {}), ("computer", {}), ("camera", {"backend": "sim"}), ("sim_phone", {})]:
            with self.subTest(name):
                self.assertIs(manifest(name, opts).get("outputs"), False)

    def test_devices_with_outputs_leave_it_out(self):
        self.assertNotIn("outputs", manifest("sim_psu"))
