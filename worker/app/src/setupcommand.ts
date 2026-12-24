// The commands that pair a scope from a computer (android/scripts): each fetches the current setup script,
// which looks for the scope in the network and asks for the rest. android/scripts/test_setup.py runs them.
const RELEASE = "https://github.com/angeeinstein/benchlink/releases/download/android-latest";

export type Computer = "windows" | "unix";

export function setupCommand(computer: Computer, link: string): string {
  return computer === "windows"
    ? `powershell -ExecutionPolicy Bypass -Command "& ([scriptblock]::Create((irm ${RELEASE}/benchlink-android-setup.ps1))) '${link}'"`
    : `sh -c "$(curl -fsSL ${RELEASE}/benchlink-android-setup.sh || wget -qO- ${RELEASE}/benchlink-android-setup.sh)" setup "${link}"`;
}
