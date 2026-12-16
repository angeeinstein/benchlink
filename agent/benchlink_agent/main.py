"""Command line entry point.

    benchlink-agent [-c agent.toml]                    run all configured devices
    benchlink-agent -c agent.toml check                validate config, print manifests
    benchlink-agent -c agent.toml local <device> <action> ['{"json": "args"}'] [--allow-mutating]
        run one driver action directly against the instrument, without the hub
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
        fh = logging.handlers.RotatingFileHandler(log_file, maxBytes=2_000_000, backupCount=3, encoding="utf-8")
        fh.setFormatter(fmt)
        root.addHandler(fh)
    logging.getLogger("websockets").setLevel(logging.WARNING)


async def run_agent(cfg: config.Config) -> None:
    drivers = [create_driver(d.driver, d.id, d.raw) for d in cfg.devices]
    for drv in drivers:
        drv.manifest()  # fail early on driver errors
        await drv.start()
    links = [DeviceLink(cfg, d, drv) for d, drv in zip(cfg.devices, drivers)]
    stop = asyncio.Event()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            loop.add_signal_handler(sig, stop.set)
        except (NotImplementedError, RuntimeError):  # Windows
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
        log.info("stopped")


async def run_local(cfg: config.Config, device_id: str, action: str, args: dict, allow_mutating: bool) -> int:
    dev = next((d for d in cfg.devices if d.id == device_id), None)
    if dev is None:
        print(f"unknown device '{device_id}'", file=sys.stderr)
        return 2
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
    for item in content:
        if item["type"] == "text":
            print(item["text"])
        elif item["type"] == "json":
            print(json.dumps(item["data"], indent=2))
        elif item["type"] == "image":
            import base64

            name = f"{device_id}_{action}.{item['mime_type'].split('/')[-1]}"
            with open(name, "wb") as f:
                f.write(base64.b64decode(item["data"]))
            print(f"image written to {name}")
    return 0


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(prog="benchlink-agent", description="benchlink device agent")
    p.add_argument("-c", "--config", default="agent.toml", help="path to agent.toml")
    p.add_argument("--log-level", help="override the log level (DEBUG, INFO, ...)")
    sub = p.add_subparsers(dest="cmd")
    sub.add_parser("run", help="run the agent (default)")
    sub.add_parser("check", help="validate the config and print the device manifests")
    lp = sub.add_parser("local", help="run one action directly against an instrument (no hub)")
    lp.add_argument("device")
    lp.add_argument("action")
    lp.add_argument("args", nargs="?", default="{}", help="JSON object with the action's arguments")
    lp.add_argument("--allow-mutating", action="store_true", help="allow actions that change the instrument")
    ns = p.parse_args(argv)

    try:
        cfg = config.load(ns.config)
    except config.ConfigError as exc:
        print(f"config error: {exc}", file=sys.stderr)
        return 2
    level = (ns.log_level or cfg.log_level).upper()

    if ns.cmd == "check":
        for d in cfg.devices:
            drv = create_driver(d.driver, d.id, d.raw)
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
