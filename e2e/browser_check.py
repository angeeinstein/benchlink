"""Run e2e/browser_check.js with the fake GitHub from e2e.py (GitHub login mode)."""
import http.server
import os
import subprocess
import sys
import threading

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import e2e  # noqa: E402

gh = http.server.ThreadingHTTPServer(("127.0.0.1", 8790), e2e.FakeGitHub)
threading.Thread(target=gh.serve_forever, daemon=True).start()
sys.exit(subprocess.run(["node", os.path.join(os.path.dirname(os.path.abspath(__file__)), "browser_check.js")]).returncode)
