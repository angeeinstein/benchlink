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
  ["rigol_sim", "Simulated Rigol scope (for testing, no instrument)"],
  ["sim_psu", "Simulated power supply (for testing)"],
  ["sim_sensors", "Simulated phone sensors (for testing)"],
  ["sim_microphone", "Simulated microphone (for testing)"],
  ["sim_phone", "Simulated phone: camera, sensors, microphone (for testing)"],
] as const;
export const TESTING = new Set(["rigol_sim", "sim_psu", "sim_sensors", "sim_microphone", "sim_phone"]);
export type DeviceType = (typeof TYPES)[number][0];

/** What a phone device offers (driver "phone" of the app): each feature, and the position as an extra of the sensors. */
export const PHONE_FEATURES = [
  ["camera", "Camera (pictures, light)"],
  ["sensors", "Sensors (level, motion, light, pressure, battery)"],
  ["microphone", "Microphone (recordings, sound level)"],
] as const;
export type PhoneFeature = (typeof PHONE_FEATURES)[number][0];
export interface PhoneChoice { features: PhoneFeature[]; location: boolean }
export const ALL_PHONE: PhoneChoice = { features: PHONE_FEATURES.map(([f]) => f), location: false };

const q = (s: string) => '"' + s.replace(/\\/g, "\\\\").replace(/"/g, '\\"').replace(/\n/g, "\\n").replace(/\r/g, "\\r").replace(/\t/g, "\\t") + '"';

export function guessType(id: string): DeviceType {
  return /serial|uart|usb/.test(id) ? "serial_app"
    : /sim/.test(id) && /mic|audio|sound/.test(id) ? "sim_microphone"
    : /sim/.test(id) && /sensor|level|tilt/.test(id) ? "sim_sensors"
    : /phone|android|level|sensor|tilt|mic|audio|sound/.test(id) ? "phone_app"
    : /cam/.test(id) ? "camera" : /psu|supply/.test(id) ? "sim_psu" : /sim/.test(id) ? "rigol_sim" : "rigol_mho";
}

export const onPhone = (t: DeviceType) => t === "phone_app" || t === "serial_app";

export function agentConfig(k: NewKeyInfo, t: DeviceType, today = new Date().toISOString().slice(0, 10), phone: PhoneChoice = ALL_PHONE): string {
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
    "driver = " + q(t === "rigol_sim" || t === "rigol_mho_app" ? "rigol_mho" : t === "phone_app" ? "phone" : t === "serial_app" ? "serial" : t),
    "key = " + q(k.key),
  ];
  if (k.label) L.push("description = " + q(k.label));
  if (t === "rigol_mho_app") L.push('host = "127.0.0.1"   # the scope itself: the app runs on it', "port = 5555", "# remote_screen = true   # the scope's screen in the dashboard (docs/SETUP.md section 10)");
  if (t === "rigol_mho" || t === "scpi_raw") L.push('host = ""            # the instrument IP address: fill in here or in the agent window', "port = 5555");
  if (t === "rigol_sim") L.push("simulate = true      # built-in simulated scope, no instrument needed");
  if (t === "sim_psu") L.push("", "[device.options]", "v_limit = 25", "i_limit = 5");
  if (t === "serial_app") L.push("", "[device.options]", "baud = 9600           # data_bits = 8, parity = \"none\", stop_bits = 1", 'usb = ""              # which adapter, \"VID:PID\" (e.g. \"10c4:ea60\"); empty: the first one found', "scpi = true           # false for a device that is not SCPI (read_lines, send_line, query_line)", "# emergency_stop_commands = [\"OUTP OFF\"]");
  if (t === "phone_app") {
    const has = (f: PhoneFeature) => phone.features.includes(f);
    L.push("", "[device.options]", "features = [" + phone.features.map(q).join(", ") + "]   # what this phone offers: camera, sensors, microphone");
    if (has("camera")) L.push("", "[device.options.camera]", 'device = "back"       # back, front, back2, ...: or choose it in the app (Camera section)', "width = 1280", "height = 720");
    if (has("sensors")) L.push("", "[device.options.sensors]", `location = ${phone.location}${phone.location ? "       " : "      "}# true: Claude may ask for the phone's position (GPS), like a picture`);
    if (has("microphone")) L.push("", "[device.options.microphone]", "sample_rate = 16000   # recordings: 8000, 16000, 22050, 44100 or 48000", "level = false         # true: the sound level as live values (listens a moment per sample)");
  }
  if (t === "camera") L.push("", "[device.options]", 'backend = "auto"      # webcam via ffmpeg, Raspberry Pi camera via rpicam, or "sim"', 'device = ""           # which camera: see  benchlink-agent cameras', "width = 1280", "height = 720");
  return L.join("\n") + "\n";
}
