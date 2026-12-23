"""Driver registry. Add new drivers here."""

from .base import ActionError, Driver, action
from .camera import CameraDriver
from .rigol_mho import RigolMhoDriver
from .scpi_raw import ScpiRawDriver
from .sim_charger import SimChargerDriver
from .sim_psu import SimPsuDriver
from .sim_microphone import SimMicrophoneDriver
from .sim_phone import SimPhoneDriver
from .sim_relay import SimRelayDriver
from .sim_sensors import SimSensorsDriver
from .computer import ComputerDriver

DRIVERS: dict[str, type[Driver]] = {
    "scpi_raw": ScpiRawDriver,
    "rigol_mho": RigolMhoDriver,
    "sim_psu": SimPsuDriver,
    "sim_charger": SimChargerDriver,
    "camera": CameraDriver,
    "sim_sensors": SimSensorsDriver,
    "sim_microphone": SimMicrophoneDriver,
    "sim_phone": SimPhoneDriver,
    "sim_relay": SimRelayDriver,
    "computer": ComputerDriver,
}


def create_driver(name: str, device_id: str, config: dict) -> Driver:
    try:
        cls = DRIVERS[name]
    except KeyError:
        raise ValueError(f"unknown driver '{name}' (available: {', '.join(sorted(DRIVERS))})") from None
    return cls(device_id, config)


__all__ = ["ActionError", "Driver", "action", "DRIVERS", "create_driver"]
