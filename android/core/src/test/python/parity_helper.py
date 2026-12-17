"""Helper for RigolParityTest: the Python side of the comparison between the Kotlin and the Python
Rigol driver, each against a fresh simulated scope (same seed, so the same noise).

    parity_helper.py python <steps-json> [config]  run the Python driver: steps [[action, args], ...];
                                                   print {"results": [...], "commands": [...]}
    parity_helper.py serve                         start a simulated scope, print its port; on a line
                                                   "dump" on stdin print {"commands"} and exit
"""
import asyncio
import json
import sys

from benchlink_agent.drivers import ActionError, create_driver
from benchlink_agent.sim.fake_rigol import FakeRigol


async def run_python(steps: list, extra: dict | None = None) -> None:
    sim = FakeRigol()
    port = await sim.start("127.0.0.1", 0)
    drv = create_driver("rigol_mho", "scope", {"host": "127.0.0.1", "port": port, "options": {}, **(extra or {})})
    results = []
    try:
        for action, args in steps:
            try:
                results.append({"content": await drv.handle(action, args)})
            except ActionError as exc:
                results.append({"error": str(exc)})
    finally:
        await drv.close()
        await sim.stop()
    print(json.dumps({"results": results, "commands": sim.commands, "manifest": drv.manifest()}))


async def serve() -> None:
    sim = FakeRigol()
    port = await sim.start("127.0.0.1", 0)
    print(port, flush=True)
    loop = asyncio.get_running_loop()
    while True:
        line = await loop.run_in_executor(None, sys.stdin.readline)
        if not line or line.strip() == "dump":
            break
    await sim.stop()
    print(json.dumps({"commands": sim.commands}), flush=True)


if __name__ == "__main__":
    if sys.argv[1] == "python":
        asyncio.run(run_python(json.loads(sys.argv[2]), json.loads(sys.argv[3]) if len(sys.argv) > 3 else None))
    else:
        asyncio.run(serve())
