"""Command line entry point.

    benchlink-agent [-c agent.toml]                    run all configured devices
    benchlink-agent -c agent.toml check                validate config, print manifests
    benchlink-agent -c agent.toml local <device> <action> ['{"json": "args"}'] [--allow-mutating]
        run one driver action directly against the instrument, without the hub
    benchlink-agent gui [-c agent.toml]                open the window (settings, start/stop, log)
    benchlink-agent cameras                            list the cameras on this computer (driver camera)
    benchlink-agent conform [--port 8799] [...]        test a device: a local hub that checks it
                                                       (options: benchlink-agent conform --help)
"""

from __future__ import annotations

import argparse
import asyncio
import json
import logging
import logging.handlers
import signal
import sys

from . import AGENT_VERSION, config
from .drivers import ActionError, create_driver
from .link import DeviceLink

log = logging.getLogger("benchlink")


def setup_logging(level: str, log_file: str | None) -> None:
    root = logging.getLogger()
    root.setLevel(getattr(logging, level, logging.INFO))
    fmt = logging.Formatter("%(asctime)s %(levelname)-7s %(name)s: %(message)s")
    h = logging.StreamHandler(sys.stdout)
    h.setFormatter(fmt)
    root.addHandler(h)
    if log_file:
        try:
            fh = logging.handlers.RotatingFileHandler(log_file, maxBytes=2_000_000, backupCount=3, encoding="utf-8")
        except OSError as exc:  # e.g. a service user that may not write the folder: the console log stays
            logging.getLogger("benchlink").warning("no log file (%s): %s", log_file, exc)
        else:
            fh.setFormatter(fmt)
            root.addHandler(fh)
    logging.getLogger("websockets").setLevel(logging.WARNING)


SIMULATED_DRIVERS = ("rigol_mho", "scpi_raw")


def validate(cfg: config.Config) -> config.Config:
    """The checks the drivers would otherwise fail on at start, with what to do about them."""
    from .drivers import DRIVERS

    for d in cfg.devices:
        if d.driver not in DRIVERS:
            raise config.ConfigError(f"device '{d.id}': unknown driver '{d.driver}' (known: {', '.join(sorted(DRIVERS))})")
        if d.driver in SIMULATED_DRIVERS and not d.raw.get("simulate") and not str(d.raw.get("host") or "").strip():
            raise config.ConfigError(f"device '{d.id}': no instrument address: set host = the instrument's IP address "
                                     "(in the agent window: Instrument IP address), or simulate = true for the built-in simulator")
    return cfg


async def start_simulators(cfg: config.Config) -> list:
    """Devices with `simulate = true` talk to a simulated Rigol MHO934 started here, in the agent
    itself (no second program): host and port are replaced by the simulator's address."""
    sims = []
    for d in cfg.devices:
        if not d.raw.get("simulate"):
            continue
        if d.driver not in SIMULATED_DRIVERS:
            raise config.ConfigError(f"device '{d.id}': simulate = true needs driver {' or '.join(SIMULATED_DRIVERS)}")
        from .sim.fake_rigol import FakeRigol

        sim = FakeRigol()
        port = await sim.start("127.0.0.1", 0)
        d.raw = dict(d.raw, host="127.0.0.1", port=port)
        sims.append(sim)
        log.info("%s: simulated Rigol MHO934 on 127.0.0.1:%d", d.id, port)
        if d.raw.get("remote_screen"):
            from .sim.fake_webcontrol import FakeWebControl

            web = FakeWebControl()
            web_port = await web.start("127.0.0.1", 0)
            d.raw = dict(d.raw, remote_screen_url=f"ws://127.0.0.1:{web_port}")
            sims.append(web)
            log.info("%s: simulated web control (remote screen) on 127.0.0.1:%d", d.id, web_port)
    return sims


async def run_agent(cfg: config.Config, stop: asyncio.Event | None = None, on_links=None) -> None:
    """Run all devices until `stop` is set (or SIGINT/SIGTERM when no event is given).
    on_links(links) is called once the DeviceLinks exist (the GUI shows their status)."""
    sims = await start_simulators(cfg)
    drivers = [create_driver(d.driver, d.id, d.raw) for d in cfg.devices]
    try:
        for drv in drivers:
            drv.manifest()  # fail early on driver errors
            await drv.start()
    except BaseException:
        await asyncio.gather(*(s.stop() for s in sims), return_exceptions=True)
        raise
    links = [DeviceLink(cfg, d, drv) for d, drv in zip(cfg.devices, drivers)]
    if on_links:
        on_links(links)
    if stop is None:
        stop = asyncio.Event()
        loop = asyncio.get_running_loop()
        for sig in (signal.SIGINT, signal.SIGTERM):
            try:
                loop.add_signal_handler(sig, stop.set)
            except (NotImplementedError, RuntimeError, ValueError):  # Windows, or not the main thread
                pass
    log.info("%s starting with %d device(s): %s", AGENT_VERSION, len(links), ", ".join(d.id for d in cfg.devices))
    tasks = [asyncio.ensure_future(link.run()) for link in links]
    try:
        await stop.wait()
    finally:
        log.info("shutting down")
        await asyncio.gather(*(link.stop() for link in links), return_exceptions=True)
        for t in tasks:
            t.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)
        # Close instrument sockets without sending anything.
        await asyncio.gather(*(drv.close() for drv in drivers), return_exceptions=True)
        await asyncio.gather(*(s.stop() for s in sims), return_exceptions=True)
        log.info("stopped")


async def run_local(cfg: config.Config, device_id: str, action: str, args: dict, allow_mutating: bool) -> int:
    dev = next((d for d in cfg.devices if d.id == device_id), None)
    if dev is None:
        print(f"unknown device '{device_id}'", file=sys.stderr)
        return 2
    sims = await start_simulators(cfg)
    drv = create_driver(dev.driver, dev.id, dev.raw)
    specs = drv.action_specs()
    spec = specs.get(action)
    if spec is None:
        print(f"unknown action '{action}'. Available: {', '.join(sorted(specs))}", file=sys.stderr)
        return 2
    if action == "scpi":
        from .scpi import is_query

        mutating = not is_query(str(args.get("command", "")))
    else:
        mutating = spec.mutating
    if mutating and not allow_mutating:
        print(f"'{action}' can change the instrument state; add --allow-mutating to run it.", file=sys.stderr)
        return 3
    try:
        content = await drv.handle(action, args)
    except ActionError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1
    finally:
        await drv.close()
        for s in sims:
            await s.stop()
    for item in content:
        if item["type"] == "text":
            print(item["text"])
        elif item["type"] == "json":
            print(json.dumps(item["data"], indent=2))
        elif item["type"] in ("image", "audio"):
            import base64

            name = f"{device_id}_{action}.{item['mime_type'].split('/')[-1]}"
            with open(name, "wb") as f:
                f.write(base64.b64decode(item["data"]))
            print(f"image written to {name}")
    return 0


def main(argv: list[str] | None = None) -> int:
    args = sys.argv[1:] if argv is None else argv
    if args[:1] == ["cameras"]:  # no agent.toml needed
        from .drivers.camera import list_cameras

        print("\n".join(list_cameras()))
        return 0
    if args[:1] == ["conform"]:  # its own options, no agent.toml
        from .conform import main as conform_main

        return conform_main(args[1:])
    p = argparse.ArgumentParser(prog="benchlink-agent", description="benchlink device agent")
    p.add_argument("-c", "--config", default=None, help="path to agent.toml (default: agent.toml; for gui: the last one used)")
    p.add_argument("--log-level", help="override the log level (DEBUG, INFO, ...)")
    sub = p.add_subparsers(dest="cmd")
    # -c also after the subcommand (benchlink-agent gui -c my.toml); SUPPRESS keeps the value
    # given before it when it is not repeated
    common = argparse.ArgumentParser(add_help=False)
    common.add_argument("-c", "--config", default=argparse.SUPPRESS, help="path to agent.toml")
    sub.add_parser("run", help="run the agent (default)", parents=[common])
    gp = sub.add_parser("gui", help="open the agent window (settings, start/stop, log)", parents=[common])
    gp.add_argument("--autostart", action="store_true", default=None, help="start the agent when the window opens")
    gp.add_argument("--selftest", type=float, metavar="SECONDS", help=argparse.SUPPRESS)
    gp.add_argument("--expect-connected", action="store_true", help=argparse.SUPPRESS)
    sub.add_parser("cameras", help="list the cameras on this computer, for the camera driver")
    sub.add_parser("conform", help="test a device: a local hub that checks the protocol (see conform --help)")
    sub.add_parser("check", help="validate the config and print the device manifests", parents=[common])
    lp = sub.add_parser("local", help="run one action directly against an instrument (no hub)", parents=[common])
    lp.add_argument("device")
    lp.add_argument("action")
    lp.add_argument("args", nargs="?", default="{}", help="JSON object with the action's arguments")
    lp.add_argument("--allow-mutating", action="store_true", help="allow actions that change the instrument")
    ns = p.parse_args(argv)

    if ns.cmd == "gui":
        try:
            from .gui import run_gui
        except ImportError as exc:  # Python without Tk
            print(f"the window needs Tkinter, which this Python lacks ({exc}). On Debian/Ubuntu: sudo apt install python3-tk; "
                  "or use the command line instead (python benchlink-agent.pyzw run -c agent.toml).", file=sys.stderr)
            return 2
        return run_gui(ns.config, autostart=ns.autostart, selftest_s=ns.selftest, expect_connected=ns.expect_connected)

    try:
        cfg = validate(config.load(ns.config or "agent.toml"))
    except config.ConfigError as exc:
        print(f"config error: {exc}", file=sys.stderr)
        return 2
    level = (ns.log_level or cfg.log_level).upper()

    if ns.cmd == "check":
        for d in cfg.devices:
            # a simulated scope gets its address only when the simulator starts
            raw = dict(d.raw, host=d.raw.get("host") or "127.0.0.1") if d.raw.get("simulate") else d.raw
            drv = create_driver(d.driver, d.id, raw)
            print(f"# {d.id} ({d.driver})")
            print(json.dumps(drv.manifest(), indent=2))
        print(f"hub: {cfg.hub_url}")
        return 0
    if ns.cmd == "local":
        setup_logging(level if ns.log_level else "WARNING", None)
        try:
            args = json.loads(ns.args)
        except json.JSONDecodeError as exc:
            print(f"args must be a JSON object: {exc}", file=sys.stderr)
            return 2
        return asyncio.run(run_local(cfg, ns.device, ns.action, args, ns.allow_mutating))

    setup_logging(level, cfg.log_file)
    try:
        asyncio.run(run_agent(cfg))
    except KeyboardInterrupt:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
