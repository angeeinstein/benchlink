"""What the agent tells a person: hub address checks and the reasons shown when something is wrong."""
import socket
import unittest

from benchlink_agent import config, main
from benchlink_agent.link import KEY_REJECTED, connect_failure, hello_refused


class HubUrlTest(unittest.TestCase):
    def test_dashboard_address_works_too(self):
        self.assertEqual(config.hub_url("https://bench.example"), "wss://bench.example/device/connect")
        self.assertEqual(config.hub_url(" http://127.0.0.1:8787/ "), "ws://127.0.0.1:8787/device/connect")
        self.assertEqual(config.hub_url("wss://bench.example/device/connect"), "wss://bench.example/device/connect")

    def test_missing_host_is_refused_with_an_example(self):
        for bad in (None, "", "wss://", "https:///x", "bench.example", "ftp://bench.example"):
            with self.assertRaises(config.ConfigError) as cm:
                config.hub_url(bad)
            self.assertIn("wss://benchlink.example.com", str(cm.exception))


class ValidateTest(unittest.TestCase):
    def cfg(self, dev: dict) -> config.Config:
        return config.from_dict({"hub": {"url": "wss://h"}, "device": [dict({"id": "d1", "key": "k"}, **dev)]})

    def test_empty_host_says_what_to_set(self):
        with self.assertRaises(config.ConfigError) as cm:
            main.validate(self.cfg({"driver": "rigol_mho", "host": ""}))
        self.assertIn("IP address", str(cm.exception))
        main.validate(self.cfg({"driver": "rigol_mho", "simulate": True}))
        main.validate(self.cfg({"driver": "rigol_mho", "host": "192.0.2.10"}))

    def test_unknown_driver_lists_the_known_ones(self):
        with self.assertRaises(config.ConfigError) as cm:
            main.validate(self.cfg({"driver": "nope"}))
        self.assertIn("sim_psu", str(cm.exception))


class ReasonTest(unittest.TestCase):
    def test_refusals_say_what_to_do(self):
        self.assertIn("does not match the key", hello_refused("unauthorized", "device_id does not match the key or URL", "device1"))
        self.assertEqual(hello_refused("unauthorized", "unknown or revoked key", "x"), KEY_REJECTED)
        self.assertEqual(hello_refused("busy", "too many", "x"), "hub refused the device: too many")

    def test_unknown_hub_host(self):
        text = connect_failure(socket.gaierror(11001, "getaddrinfo failed"), "wss://nowhere.invalid/device/connect")
        self.assertIn("cannot find the hub 'nowhere.invalid'", text)


if __name__ == "__main__":
    unittest.main()
