// The agent configuration file the dashboard offers for a new device key: built in the browser
// (nothing is sent anywhere), a complete agent.toml with the hub address and this one device. The
// device type decides the driver lines; a phone also gets the features it should offer.
export interface NewKeyInfo { device_id: string; key: string; label?: string; hub_url: string; type?: DeviceType; existing?: boolean }

export const TYPES = [
  ["rigol_mho", "Rigol MHO900 oscilloscope, through a PC (benchlink agent)"],
  ["rigol_mho_app", "Rigol MHO900 oscilloscope, benchlink app on the scope itself"],
  ["scpi_raw", "Other SCPI instrument, through a PC"],
  ["phone_app", "Android phone with the benchlink app (camera, sensors, microphone)"],
  ["camera", "Camera on a PC (webcam, Raspberry Pi camera)"],
  ["serial_app", "Serial instrument on a phone's USB port (USB serial adapter, benchlink app)"],
  ["usbtmc_app", "USBTMC instrument on a phone's USB port (SCPI over USB: Rigol, Siglent, Keysight; benchlink app)"],
  ["rigol_sim", "Simulated Rigol scope (for testing, no instrument)"],
  ["sim_psu", "Simulated power supply (for testing)"],
  ["sim_sensors", "Simulated phone sensors (for testing)"],
  ["sim_microphone", "Simulated microphone (for testing)"],
  ["sim_phone", "Simulated phone: camera, sensors, microphone (for testing)"],
] as const;
export const TESTING = new Set(["rigol_sim", "sim_psu", "sim_sensors", "sim_microphone", "sim_phone"]);
export type DeviceType = (typeof TYPES)[number][0];


const q = (s: string) => '"' + s.replace(/\\/g, "\\\\").replace(/"/g, '\\"').replace(/\n/g, "\\n").replace(/\r/g, "\\r").replace(/\t/g, "\\t") + '"';

export function guessType(id: string): DeviceType {
  return /usbtmc|tmc/.test(id) ? "usbtmc_app"
    : /serial|uart|usb/.test(id) ? "serial_app"
    : /sim/.test(id) && /mic|audio|sound/.test(id) ? "sim_microphone"
    : /sim/.test(id) && /sensor|level|tilt/.test(id) ? "sim_sensors"
    : /phone|android|level|sensor|tilt|mic|audio|sound/.test(id) ? "phone_app"
    : /cam/.test(id) ? "camera" : /psu|supply/.test(id) ? "sim_psu" : /sim/.test(id) ? "rigol_sim" : "rigol_mho";
}

export const onPhone = (t: DeviceType) => t === "phone_app" || t === "serial_app" || t === "usbtmc_app";

export function agentConfig(k: NewKeyInfo, t: DeviceType, today = new Date().toISOString().slice(0, 10)): string {
  const app = t === "rigol_mho_app" || onPhone(t);
  const L = [
    "# benchlink agent config for device " + q(k.device_id) + ", downloaded " + today,
    app
      ? (onPhone(t)
        ? "# For the benchlink app on the phone: open it there with Import configuration, or use the setup script (android/README.md)."
        : "# For the benchlink app on the scope: hand it over with the setup script (android/README.md).")
      : "# Import it in the benchlink agent window (Import device file...), or use it as agent.toml.",
    "# It contains the device key: keep it private and delete it after importing.",
    "",
    "[hub]",
    "url = " + q(k.hub_url),
    "",
    "[[device]]",
    "id = " + q(k.device_id),
    "driver = " + q(t === "rigol_sim" || t === "rigol_mho_app" ? "rigol_mho" : t === "phone_app" ? "phone" : t === "serial_app" ? "serial" : t === "usbtmc_app" ? "usbtmc" : t),
    "key = " + q(k.key),
  ];
  if (k.label) L.push("description = " + q(k.label));
  if (t === "rigol_mho_app") L.push('host = "127.0.0.1"   # the scope itself: the app runs on it', "port = 5555", "# remote_screen = true   # the scope's screen in the dashboard (docs/SETUP.md section 10)");
  if (t === "rigol_mho" || t === "scpi_raw") L.push('host = ""            # the instrument IP address: fill in here or in the agent window', "port = 5555");
  if (t === "rigol_sim") L.push("simulate = true      # built-in simulated scope, no instrument needed");
  if (t === "sim_psu") L.push("", "[device.options]", "v_limit = 25", "i_limit = 5");
  if (t === "serial_app") L.push("", "[device.options]", "baud = 9600           # data_bits = 8, parity = \"none\", stop_bits = 1", 'usb = ""              # which adapter, \"VID:PID\" (e.g. \"10c4:ea60\"); empty: the first one found', "scpi = true           # false for a device that is not SCPI (read_lines, send_line, query_line)", "# emergency_stop_commands = [\"OUTP OFF\"]");
  if (t === "usbtmc_app") L.push("", "[device.options]", 'usb = ""              # which instrument, \"VID:PID\" (e.g. \"1ab1:0515\"); empty: the first USBTMC instrument found', "# emergency_stop_commands = [\":OUTP OFF\"]");
  if (t === "phone_app") L.push("# What this phone shares (camera, sensors, microphone, position): switched on in the app (This phone).");
  if (t === "camera") L.push("", "[device.options]", 'backend = "auto"      # webcam via ffmpeg, Raspberry Pi camera via rpicam, or "sim"', 'device = ""           # which camera: see  benchlink-agent cameras', "width = 1280", "height = 720");
  return L.join("\n") + "\n";
}

/**
 * The connect link for a phone or a USB instrument at a phone: the hub's /connect page with the
 * device's address, id and key after '#' (never sent to the server), the same for the app directly
 * (benchlink://connect?…) and as an Android intent (opens the app, else downloads it).
 */
export function connectLinks(k: NewKeyInfo, t: DeviceType, origin: string, apkUrl: string): { page: string; app: string; intent: string } | null {
  if (!onPhone(t)) return null;
  const q = new URLSearchParams({ hub: k.hub_url, id: k.device_id, key: k.key, type: t === "serial_app" ? "serial" : t === "usbtmc_app" ? "usbtmc" : "phone" }).toString();
  return {
    page: origin.replace(/\/+$/, "") + "/connect#" + q,
    app: "benchlink://connect?" + q,
    intent: "intent://connect?" + q + "#Intent;scheme=benchlink;package=io.github.angeeinstein.benchlink;S.browser_fallback_url=" + encodeURIComponent(apkUrl) + ";end",
  };
}
