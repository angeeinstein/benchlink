// Real-browser checks of the dashboard forms (Chromium via Playwright).
// Needs the local Worker (wrangler dev) and the fake GitHub from e2e.py (started by browser_check.py).
const { chromium } = require("playwright");
const fs = require("fs");
const HUB = process.env.BENCHLINK_HUB || "http://localhost:8787";

(async () => {
  const browser = await chromium.launch();
  const ctx = await browser.newContext(); // one context: the extra pages share the login
  const page = await ctx.newPage();
  const errors = [];
  page.on("pageerror", (e) => errors.push(String(e)));
  const results = [];
  const check = (name, ok, detail = "") => {
    results.push(ok);
    console.log(`[${ok ? "PASS" : "FAIL"}] ${name}${detail ? " - " + detail : ""}`);
  };

  await page.goto(`${HUB}/login`);
  await page.waitForURL(`${HUB}/`);
  check("browser: login", await page.isVisible("text=Add device and create key"));

  // Pages opened right after the simulated supply connected, before its first telemetry message
  // (the agent sends the first batch telemetry_interval_s = 5 s after connecting).
  const psu = process.env.BENCHLINK_PSU_DEVICE;
  let early = null, home = null;
  if (psu) {
    let online = false;
    for (let i = 0; i < 80 && !online; i++) {
      const devs = await (await ctx.request.get(`${HUB}/dashboard/api/devices`)).json();
      online = devs.some((d) => d.id === psu && d.online);
      if (!online) await page.waitForTimeout(250);
    }
    check("browser: simulated power supply is online", online);
    early = await ctx.newPage();
    early.on("pageerror", (e) => errors.push(String(e)));
    await early.goto(`${HUB}/devices/${psu}`);
    check("browser: device page without telemetry yet shows the placeholder", (await early.textContent("#tele")).includes("No telemetry received yet"));
    home = await ctx.newPage();
    await home.goto(`${HUB}/`);
    check("browser: home card without telemetry yet has no live values", (await home.locator(`.card[data-device="${psu}"] [data-ch]`).count()) === 0);
  }

  const id = "browser-" + Date.now().toString(36);
  await page.fill("input[type=text][name=device_id]", id);
  await page.click("text=Add device and create key");
  await page.waitForLoadState();
  const body = await page.textContent("body");
  check("browser: add device form is accepted", !body.includes("cross-origin request refused") && (await page.isVisible(".key")), body.slice(0, 120).replace(/\s+/g, " "));

  // agent config download next to the new key (built in the page, for "Import device file…")
  const cfgBox = page.locator(".agentcfg");
  await cfgBox.locator("select").selectOption("sim_psu");
  const [dl] = await Promise.all([page.waitForEvent("download"), cfgBox.locator("a", { hasText: "Download agent config" }).click()]);
  const dlPath = process.env.BENCHLINK_DOWNLOAD_PATH || "/tmp/benchlink-download.toml";
  await dl.saveAs(dlPath);
  const cfgText = fs.readFileSync(dlPath, "utf8");
  const keyText = (await page.textContent(".key")).trim();
  check("browser: agent config download has hub, device, driver and key",
    dl.suggestedFilename() === `benchlink-${id}.toml` && cfgText.includes("[hub]") && cfgText.includes(`id = "${id}"`) &&
    cfgText.includes('driver = "sim_psu"') && cfgText.includes(`key = "${keyText}"`) && cfgText.includes("v_limit = 25"), cfgText.slice(0, 200));

  page.on("dialog", (d) => d.accept());
  await page.goto(`${HUB}/`);
  const card = page.locator(`.card[data-device="${id}"]`);
  check("browser: home shows a card for the device", (await card.count()) === 1 && (await card.textContent()).includes("offline"));
  await card.locator("a", { hasText: "Open" }).click();
  await page.waitForURL(`${HUB}/devices/${id}`);
  await page.click("text=Manage device");
  await page.locator("button", { hasText: "Make read-only" }).click();
  await page.waitForLoadState();
  let text = await page.textContent("body");
  check("browser: read-only toggle form is accepted and stays on the device page", text.includes(`${id} is now read-only`) && text.includes("Measurement history"));

  await page.locator("button", { hasText: "New key" }).click();
  await page.waitForLoadState();
  text = await page.textContent("body");
  check("browser: new key from the device page, older key marked", (await page.isVisible(".key")) && text.includes("older key"));

  await page.goto(`${HUB}/activity?device=${id}`);
  check("browser: activity page", (await page.textContent("body")).includes("Requests (audit log)"));

  await page.goto(`${HUB}/devices/${id}`);
  await page.click("text=Manage device");
  await page.locator("button", { hasText: "Delete device" }).click();
  await page.waitForLoadState();
  check("browser: delete form is accepted", (await page.textContent("body")).includes(`Device ${id} and its keys were deleted`));
  // checks with a live simulated power supply (started by browser_check.py)
  if (psu) {
    const cardV = home.locator(`.card[data-device="${psu}"] [data-ch="out1.v"]`);
    const pageV = early.locator('#tele [data-ch="out1.v"] b');
    let ok = false;
    for (let i = 0; i < 50 && !ok; i++) { await early.waitForTimeout(500); ok = (await cardV.count()) > 0 && (await pageV.count()) > 0; }
    check("browser: live values appear on an open device page and home card when the first sample arrives", ok && !(await early.textContent("#tele")).includes("No telemetry received yet"));
    await home.close(); await early.close();
    const api = async (action, args = {}) => page.evaluate(async ([id, action, args]) => {
      const csrf = document.querySelector('input[name="csrf"]').value;
      const r = await fetch("/dashboard/api/call", { method: "POST", headers: { "Content-Type": "application/json", "X-CSRF-Token": csrf }, body: JSON.stringify({ device_id: id, action, args }) });
      return r.json();
    }, [psu, action, args]);
    await page.goto(`${HUB}/devices/${psu}`);
    await api("set_output", { voltage_v: 5, enabled: true });
    const form = page.locator('form[data-action="set_output"]');
    await form.locator('input[type=number][data-name="voltage_v"]').fill("7");
    await form.locator("button", { hasText: "Run" }).click();
    await page.waitForTimeout(800);
    const st = (await api("get_status")).content[0].data.outputs[0];
    check("browser: changing only the voltage leaves the output on (toggle unchanged)", st.enabled === true && st.v_set === 7, JSON.stringify(st));
    const toggle = form.locator('input[type=checkbox][data-name="enabled"]');
    await toggle.click(); // unchanged -> on
    await toggle.click(); // on -> off
    await form.locator("button", { hasText: "Run" }).click();
    await page.waitForTimeout(800);
    check("browser: clicking the toggle switches the output", (await api("get_status")).content[0].data.outputs[0].enabled === false);

    const devPage = await ctx.newPage();
    devPage.on("pageerror", (e) => errors.push(String(e)));
    await devPage.goto(`${HUB}/devices/${psu}`);
    await page.goto(`${HUB}/`);
    await api("set_output", { enabled: true });
    await api("set_load", { ohms: 0.1 }); // short circuit -> alarm
    const alert = page.locator(`.card[data-device="${psu}"] [data-alert] .alert.alarm`);
    const devAlert = devPage.locator("#devAlert .alert.alarm");
    let seen = false;
    for (let i = 0; i < 24 && !seen; i++) { await page.waitForTimeout(500); seen = (await alert.count()) > 0 && (await devAlert.count()) > 0; }
    check("browser: a new alarm appears on the open home page and device page without reload", seen);
    await devPage.close();
  }
  check("browser: no JavaScript errors", errors.length === 0, errors.join("; "));

  await browser.close();
  const failed = results.filter((r) => !r).length;
  console.log(`\n${results.length - failed}/${results.length} browser checks passed`);
  process.exit(failed ? 1 : 0);
})();
