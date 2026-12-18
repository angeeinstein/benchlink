"""The single-file build puts the release's version into the agent (agent_version on the hub)."""

import importlib.util
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent
spec = importlib.util.spec_from_file_location("build_single_file", HERE / "tools" / "build_single_file.py")
build = importlib.util.module_from_spec(spec)
spec.loader.exec_module(build)


class StampVersionTest(unittest.TestCase):
    def test_sets_the_version_of_the_copy(self):
        with tempfile.TemporaryDirectory() as tmp:
            init = Path(tmp) / "__init__.py"
            init.write_text((HERE / "benchlink_agent" / "__init__.py").read_text())
            build.stamp_version(init, "0.1.163")
            ns: dict = {}
            exec(init.read_text(), ns)
            self.assertEqual(ns["AGENT_VERSION"], "benchlink-agent/0.1.163")

    def test_refuses_anything_but_a_version(self):
        with tempfile.TemporaryDirectory() as tmp:
            init = Path(tmp) / "__init__.py"
            init.write_text('__version__ = "0.1.0"\n')
            for bad in ("0.1", "latest", '0.1.1"; import os', "0.1.1\n"):
                with self.assertRaises(ValueError, msg=bad):
                    build.stamp_version(init, bad)
            self.assertEqual(init.read_text(), '__version__ = "0.1.0"\n')


if __name__ == "__main__":
    unittest.main()
