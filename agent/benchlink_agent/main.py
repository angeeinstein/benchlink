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
from pathlib import Path

from . import AGENT_VERSION, config
from .drivers import DRIVERS, ActionError, create_driver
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


def _value(text: str):
    """A --set value: a number, true/false or a JSON list as such, else the text."""
    try:
        v = json.loads(text)
    except json.JSONDecodeError:
        return text
    return v if isinstance(v, (bool, int, float, list)) else text


def cmd_pair(path: Path, link: str, name: str | None, label: str) -> int:
    """benchlink-agent pair <link>: this PC becomes a device in benchlink (DEVICE_MODEL.md section 1)."""
    from . import pairing

    try:
        hub, pair_url, token = pairing.parse_link(link)
        data = config.load_data(path) if path.exists() else None
        did, key, lbl = pairing.pair(pair_url, token, name or pairing.default_name(), label)
    except (pairing.PairingError, config.ConfigError) as exc:
        print(f"not paired: {exc}", file=sys.stderr)
        return 2
    new, kept, replaced = pairing.plan(data, hub, did, key, lbl)
    if replaced and path.exists():
        backup = path.with_name(path.name + ".bak")
        config.save_data(backup, data)  # keys inside: owner-only like the file itself
        print(f"{path} was for {replaced}; kept as {backup}")
    config.save_data(path, new)
    # the same benchlink: the instruments behind this PC move to its new identity
    for dev in kept:
        try:
            pairing.adopt_instrument(hub, key, config._resolve_key(dev, path.parent))
        except (pairing.PairingError, config.ConfigError) as exc:
            print(f"{dev.get('id')}: stays behind the old identity ({exc})", file=sys.stderr)
    print(f"paired: this PC is {did} in {pairing.base_url(hub)} ({path}). "
          f"Add its instruments with: benchlink-agent add <name> --driver <driver> --set host=<address>; then: benchlink-agent run")
    return 0


def cmd_add(path: Path, name: str, driver: str, sets: list[str], note: str) -> int:
    """benchlink-agent add <name> --driver <driver>: an instrument behind this PC, its own device in benchlink."""
    from . import pairing

    if driver not in DRIVERS or driver == pairing.COMPUTER:
        print(f"unknown driver '{driver}' (available: {', '.join(sorted(d for d in DRIVERS if d != pairing.COMPUTER))})", file=sys.stderr)
        return 2
    fields: dict = {}
    options: dict = {}
    for item in sets:
        k, sep, v = item.partition("=")
        if not sep or not k.strip():
            print(f"--set takes key=value (not {item!r})", file=sys.stderr)
            return 2
        k = k.strip()
        if k.startswith("options."):
            options[k[len("options."):]] = _value(v)
        elif k in ("id", "driver", "key", "key_env", "key_file", "description"):
            print(f"--set {k}: set by benchlink-agent add itself", file=sys.stderr)
            return 2
        else:
            fields[k] = _value(v)
    try:
        data = config.load_data(path)
        me = pairing.computer_of(data)
        if me is None:
            raise pairing.PairingError(f"{path}: this PC is not paired yet (benchlink-agent pair <link>)")
        hub = config.hub_url((data.get("hub") or {}).get("url"))
        gw_key = config._resolve_key(me, path.parent)
        did, key, _ = pairing.add_instrument(hub, gw_key, name, note)
    except (pairing.PairingError, config.ConfigError) as exc:
        print(f"not added: {exc}", file=sys.stderr)
        return 2
    dev = {"id": did, "driver": driver, "key": key, **fields}
    if note:
        dev["description"] = note
    if options:
        dev["options"] = options
    try:
        new = dict(data, device=list(data.get("device") or []) + [dev])
        validate(config.from_dict(new, path.parent))
        # the driver itself takes its settings (a port that is no number, ...): refused now, not at the next start
        create_driver(driver, did, dict(dev, host=dev.get("host") or "127.0.0.1") if dev.get("simulate") else dict(dev))
        config.save_data(path, new)
    except Exception as exc:
        # not in agent.toml: not in benchlink either
        try:
            pairing.remove_instrument(hub, gw_key, did)
        except pairing.PairingError:
            pass
        print(f"not added: {exc}", file=sys.stderr)
        return 2
    print(f"added: {did} is in benchlink, behind this PC ({path}); restart the agent to connect it")
    return 0


def cmd_remove(path: Path, device_id: str) -> int:
    """benchlink-agent remove <id>: an instrument behind this PC is deleted in benchlink and in agent.toml."""
    from . import pairing

    try:
        data = config.load_data(path)
        devices = list(data.get("device") or [])
        if not any(d.get("id") == device_id for d in devices):
            raise pairing.PairingError(f"no device '{device_id}' in {path}")
        me = pairing.computer_of(data)
        if me is not None and me.get("id") == device_id:
            raise pairing.PairingError("that is this PC itself: delete it in the dashboard (its instruments go with it)")
        deleted = me is not None and pairing.remove_instrument(config.hub_url((data.get("hub") or {}).get("url")), config._resolve_key(me, path.parent), device_id)
    except (pairing.PairingError, config.ConfigError) as exc:
        print(f"not removed: {exc}", file=sys.stderr)
        return 2
    config.save_data(path, dict(data, device=[d for d in devices if d.get("id") != device_id]))
    print(f"removed: {device_id}" + (" (deleted in benchlink)" if deleted else "; it was added in the dashboard: delete it there"))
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
    pp = sub.add_parser("pair", help="pair this PC with benchlink (a pairing link from the dashboard)", parents=[common])
    pp.add_argument("link", help="the pairing link: https://<benchlink>/device/connect/pair#...")
    pp.add_argument("-n", "--name", help="this PC's name in benchlink (default: the computer's name)")
    pp.add_argument("--label", default="", help="a note on it, shown in the dashboard")
    ap = sub.add_parser("add", help="add an instrument behind this PC (its own device in benchlink)", parents=[common])
    ap.add_argument("name", help="its name in benchlink (its id comes from it)")
    ap.add_argument("--driver", required=True, help="rigol_mho, scpi_raw, camera, ...")
    ap.add_argument("--set", action="append", default=[], metavar="KEY=VALUE", help="a setting, e.g. host=192.0.2.10 or options.channels=4")
    ap.add_argument("--note", default="", help="what it is, for AI agents")
    rp = sub.add_parser("remove", help="remove an instrument behind this PC (deleted in benchlink)", parents=[common])
    rp.add_argument("device")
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

    if ns.cmd == "pair":
        return cmd_pair(Path(ns.config or "agent.toml"), ns.link, ns.name, ns.label)
    if ns.cmd == "add":
        return cmd_add(Path(ns.config or "agent.toml"), ns.name, ns.driver, ns.set, ns.note)
    if ns.cmd == "remove":
        return cmd_remove(Path(ns.config or "agent.toml"), ns.device)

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
