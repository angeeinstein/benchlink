// Real-browser checks of the dashboard app (Chromium via Playwright), at desktop and phone size.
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
  // a content security policy that blocks something the page uses is an error too (a console message, no pageerror)
  page.on("console", (m) => { if (m.type() === "error" && /Content Security Policy/i.test(m.text())) errors.push("CSP: " + m.text()); });
  const results = [];
  const check = (name, ok, detail = "") => {
    results.push(ok);
    console.log(`[${ok ? "PASS" : "FAIL"}] ${name}${detail ? " - " + detail : ""}`);
  };

  await page.goto(`${HUB}/login`);
  await page.waitForURL(`${HUB}/app/devices`);
  check("browser: login opens the app", await page.locator(".top .brand").isVisible());
  check("browser: the sign-in page has the benchlink icon and the GitHub button", await (async () => {
    const p = await browser.newPage();
    await p.goto(`${HUB}/`);
    const ok = (await p.locator("img[src='/app/icon.svg']").count()) === 1 && (await p.locator("a", { hasText: "Sign in with GitHub" }).count()) === 1;
    await p.close();
    return ok;
  })());
  // the addresses of the earlier server-rendered pages lead into the app
  await page.goto(`${HUB}/activity?device=x`);
  check("browser: old page addresses lead into the app", page.url() === `${HUB}/app/activity?device=x`, page.url());
  // an app page opened without a session: the login leads back to it, not to the device list
  {
    const fresh = await browser.newContext();
    const fp = await fresh.newPage();
    fp.on("pageerror", (e) => errors.push("app (fresh session): " + e));
    await fp.goto(`${HUB}/app/activity?device=x&errors=1`);
    await fp.waitForURL(`${HUB}/app/activity?device=x&errors=1`, { timeout: 15000 }).catch(() => {});
    check("browser: a page opened without a session comes back after the login", fp.url() === `${HUB}/app/activity?device=x&errors=1`, fp.url());
    // the session ends while the page is open (12 h): one notice with a way back, not a bare error.
    // Only once the page has loaded: a 401 for its first request (who is signed in) would send it to
    // the login again, as it should, and round and round
    await fp.locator(".chips .chip", { hasText: "Errors only" }).waitFor({ timeout: 15000 });
    await fp.route("**/dashboard/api/**", (r) => r.fulfill({ status: 401, body: "" }));
    await fp.locator(".chips .chip", { hasText: "Errors only" }).click();
    let href = "";
    for (let i = 0; i < 30 && !href.startsWith("/login?next="); i++) { href = (await fp.locator("[data-signed-out] a").getAttribute("href").catch(() => "")) || ""; if (!href) await fp.waitForTimeout(200); }
    check("browser: an expired sign-in says so and offers to sign in again on this page", href === "/login?next=" + encodeURIComponent("/app/activity?device=x"), href);
    await fresh.close();
  }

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
    // this page gets no live values (its socket is held, nothing reaches the hub): the placeholder and
    // the polling that takes over without them
    await early.routeWebSocket(/\/live\?/, () => {});
    await early.goto(`${HUB}/app/devices/${psu}`);
    await early.locator("#tele").waitFor();
    check("browser: device page without telemetry yet shows the placeholder", (await early.textContent("#tele")).includes("No telemetry received yet"));
    home = await ctx.newPage();
    await home.goto(`${HUB}/app/devices`);
    await home.locator(`.card.dev[data-device="${psu}"]`).waitFor();
    check("browser: home card without telemetry yet has no live values", (await home.locator(`.card.dev[data-device="${psu}"] [data-ch]`).count()) === 0);
  }

  // checks with a live simulated power supply (started by browser_check.py)
  if (psu) {
    const cardV = home.locator(`.card.dev[data-device="${psu}"] [data-ch="out1.v"]`);
    const pageV = early.locator('#tele [data-ch="out1.v"]');
    // the two pages ask on their own, a moment apart: wait for both (the device page lists its channels
    // before the first sample, so its placeholder tells)
    let ok = false;
    for (let i = 0; i < 50 && !ok; i++) {
      await early.waitForTimeout(500);
      ok = (await cardV.count()) > 0 && (await pageV.count()) > 0 && !(await early.textContent("#tele")).includes("No telemetry received yet");
    }
    check("browser: live values appear on an open device page and home card when the first sample arrives", ok);
    await home.close(); await early.close();
    const api = async (action, args = {}) => page.evaluate(async ([id, action, args]) => {
      const { csrf } = await (await fetch("/dashboard/api/me")).json();
      const r = await fetch("/dashboard/api/call", { method: "POST", headers: { "Content-Type": "application/json", "X-CSRF-Token": csrf }, body: JSON.stringify({ device_id: id, action, args }) });
      return r.json();
    }, [psu, action, args]);
    const status = async () => (await api("get_status")).content[0].data.outputs[0];
    const until = async (fn, ms = 6000) => { for (let t = 0; t < ms; t += 200) { if (await fn()) return true; await page.waitForTimeout(200); } return false; };
    await page.goto(`${HUB}/app/devices/${psu}`);
    await api("set_output", { voltage_v: 5, enabled: true });
    const form = page.locator('form.act[data-action="set_output"]');
    await form.waitFor({ state: "attached" });
    const last = page.locator("#actions details.group").last();
    check("browser: actions for testing are at the end, folded", (await last.locator('form.act[data-action="set_link"]').count()) === 1 && (await last.locator("form.act").count()) === 1
      && (await last.getAttribute("open")) === null && (await last.locator("summary").textContent()).includes("Advanced"), await last.textContent());
    await page.locator("details.group", { has: form }).evaluate((d) => { d.open = true; }); // folded: the power panel covers it
    await form.locator('label[data-name="voltage_v"] input[type=number]').fill("7");
    await form.locator("button", { hasText: "Run" }).click();
    check("browser: changing only the voltage leaves the output on (switch field unchanged)", await until(async () => { const st = await status(); return st.enabled === true && st.v_set === 7; }), JSON.stringify(await status()));
    await form.locator('label[data-name="enabled"] select').selectOption("false");
    await form.locator("button", { hasText: "Run" }).click();
    check("browser: choosing 'no' for the switch field switches the output off", await until(async () => (await status()).enabled === false));

    // power panel (worker/src/panels.ts): changes apply directly, without Run and without a dialog
    let dialogs = 0;
    page.on("dialog", () => dialogs++);
    await page.goto(`${HUB}/app/devices/${psu}`);
    const panel = page.locator('.devpage [data-panel="power_output"]');
    await panel.waitFor();
    const sw = panel.locator(".sw");
    check("browser: the power panel is shown with the limit from the device", (await panel.count()) === 1 && await until(async () => (await panel.textContent()).includes("25.00 V (limit)")));
    check("browser: the Output group with set_output starts folded (also in Controls)", (await page.locator("details.group", { hasText: "also in Controls" }).getAttribute("open")) === null);
    await until(async () => (await sw.isEnabled()) && (await sw.getAttribute("aria-checked")) === "false", 15000);
    await sw.click();
    check("browser: the panel's switch turns the output on at once", await until(async () => (await status()).enabled === true) && (await sw.getAttribute("aria-checked")) === "true",
      JSON.stringify(await status()) + " aria-checked=" + (await sw.getAttribute("aria-checked")) + " " + (await panel.locator(".pmsg").textContent()));
    const vNum = panel.locator(".sp").first().locator(".sp-num");
    await vNum.fill("9");
    check("browser: a typed voltage waits for Enter (shown as pending)", (await panel.locator(".sp.pending").count()) === 1 && (await status()).v_set === 7);
    await vNum.press("Enter");
    check("browser: Enter sends the voltage", await until(async () => (await status()).v_set === 9) && (await panel.locator(".sp.pending").count()) === 0);
    await panel.locator(".sp").first().locator(".sp-step", { hasText: "+" }).click();
    await panel.locator(".sp").first().locator(".sp-step", { hasText: "+" }).click();
    check("browser: two clicks on + send 9.02 V once the clicks pause", await until(async () => (await status()).v_set === 9.02));
    // typing right after a + click: the pending + must not send the unfinished typed value
    await panel.locator(".sp").first().locator(".sp-step", { hasText: "+" }).click();
    await vNum.fill("1");
    await page.waitForTimeout(1200);
    check("browser: typing after + waits for Enter (the + timer does not send it)", (await status()).v_set === 9.02 && (await panel.locator(".sp.pending").count()) === 1, JSON.stringify(await status()));
    await vNum.press("Escape");
    // dragging the slider right after a + click: nothing is sent until the slider is released
    await panel.locator(".sp").first().locator(".sp-step", { hasText: "+" }).click();
    await panel.locator(".sp").first().locator(".sp-range").evaluate((r) => { r.value = "20"; r.dispatchEvent(new Event("input")); });
    await page.waitForTimeout(1200);
    check("browser: a held slider after + is not sent before release", (await status()).v_set === 9.02, JSON.stringify(await status()));
    await panel.locator(".sp").first().locator(".sp-range").evaluate((r) => r.dispatchEvent(new Event("change")));
    check("browser: ...and is sent on release", await until(async () => (await status()).v_set === 20));
    await vNum.fill("9.02"); await vNum.press("Enter");
    await until(async () => (await status()).v_set === 9.02);
    // changing a value back while the first change is still on its way: the second one follows it
    await page.route("**/dashboard/api/call", async (route) => { await new Promise((r) => setTimeout(r, 700)); await route.continue(); });
    await vNum.fill("10"); await vNum.press("Enter");
    await page.waitForTimeout(150);
    await vNum.fill("9.02"); await vNum.press("Enter");
    await page.waitForTimeout(2500);
    await page.unroute("**/dashboard/api/call");
    check("browser: a value set back while the first change is on its way is sent after it", (await status()).v_set === 9.02 && (await vNum.inputValue()) === "9.02" && (await panel.locator(".sp.pending").count()) === 0, JSON.stringify(await status()));
    // the first of two quick changes fails: the second one is still sent
    let failed = 0;
    await page.route("**/dashboard/api/call", async (route) => {
      if (!failed++) { await new Promise((r) => setTimeout(r, 700)); await route.fulfill({ contentType: "application/json", body: JSON.stringify({ ok: false, error: "test: refused", content: [], duration_ms: 1 }) }); }
      else await route.continue();
    });
    await vNum.fill("10"); await vNum.press("Enter");
    await page.waitForTimeout(150);
    await vNum.fill("3"); await vNum.press("Enter");
    await page.waitForTimeout(2500);
    await page.unroute("**/dashboard/api/call");
    check("browser: a change submitted while an earlier one fails is still sent", (await status()).v_set === 3 && (await vNum.inputValue()) === "3.00", JSON.stringify(await status()));
    await vNum.fill("9.02"); await vNum.press("Enter");
    await until(async () => (await status()).v_set === 9.02);
    // a single refused change: the field goes back to the device's value and the error is shown
    await page.route("**/dashboard/api/call", (route) => route.fulfill({ contentType: "application/json", body: JSON.stringify({ ok: false, error: "test: refused", content: [], duration_ms: 1 }) }));
    await vNum.fill("11"); await vNum.press("Enter");
    await page.waitForTimeout(600);
    await page.unroute("**/dashboard/api/call");
    check("browser: a refused change reverts the field and shows the error", (await vNum.inputValue()) === "9.02" && (await panel.locator(".pmsg").textContent()).includes("test: refused") && (await panel.locator(".sp.pending").count()) === 0);
    await panel.locator(".sp").nth(1).locator(".sp-range").evaluate((r) => { r.value = "2.5"; r.dispatchEvent(new Event("input")); r.dispatchEvent(new Event("change")); });
    check("browser: releasing the current slider sends it", await until(async () => (await status()).i_set === 2.5));
    await vNum.fill("80");
    await vNum.press("Enter");
    check("browser: a value above the limit is clamped to it", await until(async () => (await status()).v_set === 25));
    await panel.locator(".sp").first().locator(".sp-style").click();
    check("browser: the voltage can be shown as a knob", (await panel.locator(".sp.knobs .knob svg").isVisible()) && !(await panel.locator(".sp").first().locator(".sp-range").isVisible()));
    const meas = panel.locator(".ro b").first();
    check("browser: measured values follow the change", await until(async () => (await meas.textContent()).startsWith("25.0")));
    // a change by someone else (Claude) reaches the panel through telemetry, without a reload
    await page.waitForTimeout(7000); // the panel's own change holds telemetry back for 7 s
    await api("set_output", { voltage_v: 3.3 });
    check("browser: a change made elsewhere appears in the panel", await until(async () => (await vNum.inputValue()) === "3.30", 15000), await vNum.inputValue());
    check("browser: the panel never asked for a confirmation", dialogs === 0, String(dialogs));
    await sw.click();
    check("browser: the switch turns the output off", await until(async () => (await status()).enabled === false));
    // the supply no longer answers its controller: unknown is shown as unknown, not as the last state
    await api("set_output", { voltage_v: 3.3, enabled: true });
    await until(async () => (await sw.textContent()) === "ON", 15000);
    await api("set_link", { answers: false });
    const mode = panel.locator(".mode");
    check("browser: a supply that does not answer shows no ON/OFF, no mode and no setpoints",
      await until(async () => (await sw.textContent()) === "–" && (await mode.textContent()) === "–" && (await vNum.inputValue()) === "" && (await panel.textContent()).includes("values not known"), 8000) && !(await sw.isEnabled()),
      `${await sw.textContent()} ${await mode.textContent()} "${await vNum.inputValue()}"`);
    await page.locator(".devhead .stop").click();
    check("browser: a stop that the supply does not confirm is shown as failed", await until(async () => (await page.locator(".devhead").textContent()).includes("Stop FAILED"), 8000), await page.locator(".devhead").textContent());
    if (process.env.BENCHLINK_SCREENSHOTS) await page.screenshot({ path: `${process.env.BENCHLINK_SCREENSHOTS}/unknown.png` });
    await api("set_link", { answers: true });
    check("browser: ...and with the next real value everything is back", await until(async () => (await sw.textContent()) === "OFF" && (await mode.textContent()) === "OFF" && (await vNum.inputValue()) === "3.30", 8000), `${await sw.textContent()} "${await vNum.inputValue()}"`);
    check("browser: the device page shows no bench-only panels", (await page.locator('.devpage .panels [data-panel="picture"], .devpage .panels [data-panel="action"], .devpage .panels [data-panel="readouts"]').count()) === 0);
    // bench: build one in the app, use it, reload it (a tall window: the frame is dragged further down)
    await page.setViewportSize({ width: 1280, height: 1100 });
    await page.goto(`${HUB}/app/benches`);
    await page.fill('input[aria-label="Name of the new bench"]', "browser bench");
    await page.locator("button", { hasText: "Create" }).click();
    await page.waitForURL(/\/app\/benches\/[A-Za-z0-9_-]+\?edit=1$/);
    const bid = page.url().split("/app/benches/")[1].split("?")[0];
    await page.locator(".library").waitFor();
    check("browser: a new bench opens empty in edit mode, with the library open", (await page.locator(".bgrid.editing .bempty").count()) === 1 && (await page.locator(".library").isVisible()));
    const lib = (k) => page.locator(`.library [data-add="${k}"]`);
    check("browser: the library shows every element with a preview, slider and knob separately",
      (await lib(`${psu}|power_setpoint|out1:voltage_v|slider`).locator(".pv").count()) === 1 && (await lib(`${psu}|power_setpoint|out1:voltage_v|knob`).count()) === 1 &&
      (await lib(`${psu}|power_switch|out1`).count()) === 1 && (await lib(`${psu}|value|out1.v`).count()) === 1);
    await lib(`${psu}|power_output|power_output`).click();
    await lib(`${psu}|readouts|readouts`).click();
    await lib(`${psu}|action|get_limits`).click();
    const saved = async () => until(async () => (await page.locator(".benchhead [role=status]").textContent()) === "saved");
    check("browser: elements clicked in the library are added and saved", (await page.locator(".btile").count()) === 3 && await saved());
    const layoutAll = async () => page.evaluate(async (i) => (await (await fetch("/dashboard/api/benches/" + i)).json()).layout, bid);
    const layoutNow = async () => (await layoutAll()).tiles;
    // drag the readouts tile to the right of the power panel
    const ro = page.locator('.btile[data-panel-type="readouts"]');
    const head = ro.locator(".bth");
    const hb = await head.boundingBox(), gb = await page.locator(".bgrid").boundingBox();
    await page.mouse.move(hb.x + 40, hb.y + 10);
    await page.mouse.down();
    await page.mouse.move(hb.x + 40 + gb.width * 6 / 12, hb.y + 10 - 400, { steps: 8 });
    await page.mouse.up();
    await saved();
    let tl = await layoutNow();
    const rt = tl.find((t) => t.type === "readouts");
    const overlap = (a, b) => a.x < b.x + b.w && b.x < a.x + a.w && a.y < b.y + b.h && b.y < a.y + a.h;
    check("browser: dragging a tile moves it on the grid, without overlaps", rt.x >= 6 && rt.y === 1 && !tl.some((a) => tl.some((b) => a !== b && overlap(a, b))), JSON.stringify(tl));
    await ro.locator("button[title='Wider']").click();
    await saved();
    tl = await layoutNow();
    check("browser: the size buttons change a tile's width", tl.find((t) => t.type === "readouts").w === rt.w + 1, JSON.stringify(tl));
    // drag a knob from the library onto the right half of the bench
    const gb2 = await page.locator(".bgrid").boundingBox();
    await lib(`${psu}|power_setpoint|out1:current_a|knob`).dragTo(page.locator(".bgrid"), { targetPosition: { x: gb2.width * 0.8, y: 30 } });
    await saved();
    tl = await layoutNow();
    const kn = tl.find((t) => t.type === "power_setpoint");
    check("browser: a library element dragged onto the bench lands where it was dropped, as a knob", kn && kn.x >= 8 && kn.opts && kn.opts.style === "knob", JSON.stringify(kn));
    check("browser: a bench knob has no slider/knob switch", !(await page.locator('.btile[data-panel-type="power_setpoint"] .sp-style').isVisible()));
    // a frame around a value element: moving the frame moves the element
    await page.evaluate(() => { window.prompt = () => "Supply"; }); // the frame's label
    await page.locator("button", { hasText: "+ Frame" }).click();
    await lib(`${psu}|value|out1.v`).click();
    await saved();
    let la = await layoutAll();
    const f0 = la.frames[0], v0 = la.tiles.find((t) => t.type === "value");
    await page.locator(".bframe .fl").scrollIntoViewIfNeeded();
    const fb = await page.locator(".bframe .fl").boundingBox();
    await page.mouse.move(fb.x + 10, fb.y + fb.height / 2);
    await page.mouse.down();
    await page.mouse.move(fb.x + 10, fb.y + fb.height / 2 + 36 * 3, { steps: 6 });
    await page.mouse.up();
    await saved();
    la = await layoutAll();
    const f1 = la.frames[0], v1 = la.tiles.find((t) => t.type === "value");
    check("browser: a frame is saved with its label and takes the elements inside it along when moved",
      f0 && f0.label === "Supply" && v0 && f1.y === f0.y + 3 && v1.y - v0.y === f1.y - f0.y, JSON.stringify({ f0, f1, v0, v1 }));
    // a change made right before leaving is saved, and the bench opened again right away shows it
    await page.fill(".bname", "browser bench 2");
    await page.locator(".top nav a", { hasText: "Benches" }).click();
    await page.goBack();
    check("browser: a change made just before leaving the bench is kept when it is opened again at once",
      await until(async () => (await page.locator(".bname").count()) === 1 && (await page.locator(".bname").inputValue()) === "browser bench 2")
      && (await page.evaluate(async (i) => (await (await fetch("/dashboard/api/benches/" + i)).json()).bench.name, bid)) === "browser bench 2");
    // use it: the bench's power panel switches the supply
    await page.goto(`${HUB}/app/benches/${bid}`);
    const bp = page.locator('.btile [data-panel="power_output"]');
    await bp.waitFor();
    await until(async () => (await bp.locator(".sw").isEnabled()) && (await bp.locator(".sw").getAttribute("aria-checked")) === "false", 15000);
    await bp.locator(".sw").click();
    check("browser: the bench's power panel switches the output on", await until(async () => (await status()).enabled === true));
    // a slow action: the device poll must not re-enable its button while it runs
    await page.route("**/dashboard/api/call", async (route) => {
      if ((route.request().postData() || "").includes('"get_limits"')) await new Promise((r) => setTimeout(r, 3500));
      await route.continue().catch(() => {});
    });
    const actBtn = page.locator('.btile[data-panel-type="action"] .picbar button');
    await actBtn.click();
    await page.waitForTimeout(2800);
    check("browser: an action's button stays disabled while it runs, even across a device poll", await actBtn.isDisabled());
    await until(async () => !(await actBtn.isDisabled())); // the slow request has finished
    await page.unroute("**/dashboard/api/call");
    check("browser: a single-action panel runs its action and shows the result", await until(async () => (await page.locator('.btile[data-panel-type="action"] .actres').textContent()).includes("v_max")));
    check("browser: the live values panel shows the supply's channels", await until(async () => (await page.locator('.btile [data-panel="readouts"]').textContent()).includes("Voltage")));
    // tablet mode: the bench alone (no header and tabs), opened directly with ?tablet=1, and back
    await page.goto(`${HUB}/app/benches/${bid}?tablet=1`);
    await page.locator("[data-tablet-exit]").waitFor({ timeout: 10000 }).catch(() => {});
    check("browser: a bench opens in tablet mode: no header, no tabs, no Edit, the panels still work",
      (await page.locator("header.top").isHidden()) && (await page.locator("nav.tabs").isHidden()) && (await page.locator(".benchhead button", { hasText: "Edit" }).count()) === 0
      && await until(async () => (await page.locator('.btile [data-panel="readouts"]').textContent()).includes("Voltage")));
    await page.locator("[data-tablet-exit]").click();
    check("browser: Exit tablet mode brings the header back and drops ?tablet from the address",
      await until(async () => (await page.locator("header.top").isVisible()) && !page.url().includes("tablet")) && (await page.locator("[data-tablet]").count()) === 1);
    check("browser: the bench keeps its name, five elements and the frame after a reload", (await page.textContent(".benchhead h1")) === "browser bench 2" && (await page.locator(".btile").count()) === 5 && (await page.locator(".bframe").count()) === 1);
    // the knob element sets the current limit (keyboard on the knob: arrow up = one step, after a short pause)
    const knob = page.locator('.btile[data-panel-type="power_setpoint"] .knob svg');
    const before = (await status()).i_set;
    await knob.focus(); await knob.press("ArrowUp"); await knob.press("ArrowUp");
    // two steps of the device's declared step for current_a (0.001 A for the simulated supply)
    check("browser: the knob element changes the supply's current limit by two steps", await until(async () => Math.abs((await status()).i_set - (before + 0.002)) < 1e-9), before + " -> " + (await status()).i_set);
    // a refused setpoint shows its error on the element
    await page.route("**/dashboard/api/call", (route) => (route.request().postData() || "").includes('"set_output"')
      ? route.fulfill({ contentType: "application/json", body: JSON.stringify({ ok: false, error: "test: refused", content: [], duration_ms: 1 }) }) : route.continue());
    await knob.press("ArrowUp");
    check("browser: a standalone setpoint shows a refused change", await until(async () => (await page.locator('.btile[data-panel-type="power_setpoint"] .pmsg').textContent()).includes("test: refused")));
    await page.unroute("**/dashboard/api/call");
    // narrow screen: the elements stack in reading order, and edit mode can still be left
    await page.setViewportSize({ width: 760, height: 900 });
    await page.locator(".benchhead button", { hasText: "Edit" }).click();
    const doneVisible = await page.locator(".benchhead button", { hasText: "Done" }).isVisible();
    await page.locator(".benchhead button", { hasText: "Done" }).click();
    check("browser: on a narrow screen edit mode can be entered and left", doneVisible && (await page.locator(".bgrid.narrow").count()) === 1 && !(await page.locator(".bgrid.editing").count()));
    await page.setViewportSize({ width: 1280, height: 720 });
    await page.locator("button", { hasText: "STOP bench" }).click();
    check("browser: the bench's emergency stop stops its devices", await until(async () => (await page.textContent(".benchpage")).includes(psu + ": stopped")) && (await status()).enabled === false);
    page.once("dialog", (d) => d.accept());
    await page.locator("summary", { hasText: "Manage bench" }).click();
    await page.locator("button", { hasText: "Delete bench" }).click();
    check("browser: the bench can be deleted", await until(async () => page.url() === `${HUB}/app/benches`));

    // the new app (worker/app) at phone size: bottom navigation, device cards, the stop button
    const phone = await browser.newContext({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true });
    const ap = await phone.newPage();
    ap.on("pageerror", (e) => errors.push("app: " + e));
    await ap.goto(`${HUB}/login`); await ap.waitForURL(`${HUB}/app/devices`);
    await api("set_output", { voltage_v: 2, enabled: true });
    await ap.goto(`${HUB}/app/devices`);
    const card = ap.locator(`.card.dev[data-device="${psu}"]`);
    check("browser: the app shows the device cards and the bottom navigation on a phone", await until(async () => (await card.count()) === 1) && (await ap.locator(".tabs").isVisible()) && !(await ap.locator(".top nav").isVisible()));
    check("browser: the app's device card shows live values", await until(async () => (await card.locator('[data-ch="out1.v"]').count()) === 1));
    check("browser: an on/off channel is shown as ON or OFF, not 1 or 0", await until(async () => ["ON", "OFF"].includes(((await card.locator('[data-ch="out1.on"] b').textContent().catch(() => "")) || "").trim())));
    await card.locator("button.stop").tap();
    check("browser: the app's STOP on a card stops that device", await until(async () => (await status()).enabled === false) && await until(async () => (await card.textContent()).includes("Stopped")));
    // the app's device page: open it from the card, use the power panel and an action
    await card.locator("a.btn", { hasText: "Open" }).tap();
    await ap.waitForURL(`${HUB}/app/devices/${psu}`);
    const pp = ap.locator('.devpage [data-panel="power_output"]');
    check("browser: on a phone the device page is no wider than the screen", await ap.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth));
    check("browser: the app's device page shows the power panel and live values", await until(async () => (await pp.count()) === 1 && (await ap.locator('#tele [data-ch="out1.v"]').count()) === 1));
    // wait until the switch shows the stop above (the page may first show older values)
    await until(async () => (await pp.locator(".sw").isEnabled()) && (await pp.locator(".sw").getAttribute("aria-checked")) === "false", 15000);
    await pp.locator(".sw").tap();
    check("browser: the app's power panel switches the output on", await until(async () => (await status()).enabled === true));
    const vIn = pp.locator(".sp").first().locator(".sp-num");
    await vIn.fill("4.5"); await vIn.press("Enter");
    check("browser: the app's voltage setpoint is sent with Enter", await until(async () => (await status()).v_set === 4.5));
    const gl = ap.locator('form.act[data-action="get_limits"]');
    await gl.locator("button[type=submit]").tap();
    check("browser: an action run on the app's device page shows its result and lands in the history",
      await until(async () => (await ap.locator(".logentry", { hasText: "Get limits" }).textContent().catch(() => "")).includes("v_max")) && await until(async () => (await ap.locator(".histitem", { hasText: "Get limits" }).count()) > 0));
    const rd = ap.locator('form.act[data-action="get_status"]');
    if (await rd.count()) {
      const histN = async () => ap.locator(".histitem", { hasText: "Get status" }).count();
      const before = await histN();
      await rd.evaluate((n) => { n.closest("details").open = true; });
      await rd.locator("button[type=submit]").tap();
      check("browser: a readout action shows its answer in place and the history shows the new reading",
        await until(async () => (await rd.textContent()).includes("v_set")) && await until(async () => (await histN()) > before));
    } else check("browser: the device page offers the get_status readout", false);
    await ap.locator(".top .brand").tap();
    check("browser: the benchlink logo leads back to the devices", await until(async () => ap.url() === `${HUB}/app/devices`));
    // the device page's controls have left: their supply is no longer polled or asked for its state
    let afterLeave = 0;
    const leftUrls = [];
    const countLeft = (r) => { if (r.url().includes("/dashboard/api/devices?id=") || (r.url().includes("/dashboard/api/call") && (r.postData() || "").includes('"get_status"'))) { afterLeave++; leftUrls.push(r.url() + " " + (r.postData() || "")); } };
    await ap.waitForTimeout(2500); // one poll may still be under way when the page changes
    ap.on("request", countLeft);
    await ap.waitForTimeout(5000);
    ap.off("request", countLeft);
    check("browser: after leaving a device page its controls stop polling the device", afterLeave === 0, leftUrls.join(" ; "));
    // the device's actions change (here: set_output switched off for everyone) while the supply's
    // model is still cached: back on the device page, the controls follow the new access level
    const setAccess = (access) => ap.evaluate(async ([id, access]) => {
      const { csrf } = await (await fetch("/dashboard/api/me")).json();
      return (await fetch("/dashboard/api/device/" + id + "/access", { method: "POST", headers: { "Content-Type": "application/json", "X-CSRF-Token": csrf }, body: JSON.stringify({ action: "set_output", access }) })).json();
    }, [psu, access]);
    await card.locator("a.btn", { hasText: "Open" }).tap();
    const psw = ap.locator('.devpage [data-panel="power_output"] .sw');
    await until(async () => (await psw.count()) === 1 && await psw.isEnabled(), 15000);
    await setAccess("none");
    await ap.locator(".top .brand").tap();
    await ap.goBack();
    check("browser: the power controls follow a changed access level without a reload", await until(async () => (await psw.count()) === 1 && await psw.isDisabled(), 8000));
    await setAccess(null);
    check("browser: ...and are usable again when it is changed back", await until(async () => { await ap.locator(".top .brand").tap(); await ap.goBack(); return await until(async () => (await psw.count()) === 1 && await psw.isEnabled(), 6000); }, 20000));
    await ap.locator(".top .brand").tap();
    await ap.locator(".tabs a", { hasText: "Activity" }).tap();
    check("browser: the app's activity page lists the stop", await until(async () => (await ap.locator(".entry", { hasText: psu }).filter({ hasText: "Emergency stop" }).count()) > 0));
    // quick filters: who made the requests
    await ap.locator(".chips .chip", { hasText: "Dashboard" }).tap();
    const whoLines = async () => ap.locator(".log .entry > .mut").allTextContents();
    check("browser: the Dashboard filter shows only the dashboard's requests", await until(async () => ap.url().includes("source=dashboard") && (await whoLines()).length > 0 && (await whoLines()).every((t) => t.startsWith("Dashboard ("))));
    await ap.locator(".chips .chip", { hasText: "AI agents" }).tap();
    check("browser: the AI agents filter leaves out the dashboard's requests", await until(async () => ap.url().includes("source=claude") && (await ap.locator(".log .entry > .mut", { hasText: "Dashboard (" }).count()) === 0));
    const fits = async () => ap.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth);
    check("browser: on a phone the activity page is no wider than the screen (long error texts wrap)", await fits());
    // another filter whose answer fails: the rows of the earlier filter are not shown under it
    await ap.route("**/dashboard/api/activity**", (r) => r.abort());
    await ap.locator(".chips .chip", { hasText: "Errors only" }).tap();
    check("browser: after a filter change the earlier filter's rows are gone, also when loading fails", await until(async () => (await ap.locator(".log .entry").count()) === 0));
    await ap.unroute("**/dashboard/api/activity**");
    await ap.locator(".chips .chip", { hasText: "Errors only" }).tap();
    await ap.locator(".chips .chip", { hasText: "Everyone" }).tap();
    // no connection to benchlink: a notice, gone again once it answers
    await ap.route("**/dashboard/api/**", (r) => r.abort());
    await ap.locator(".tabs a", { hasText: "Devices" }).tap();
    check("browser: losing the connection shows a notice", await until(async () => await ap.locator(".offline").isVisible(), 10000));
    await ap.unroute("**/dashboard/api/**");
    check("browser: ...which goes away once benchlink answers again", await until(async () => (await ap.locator(".offline").count()) === 0, 12000));
    // the app opened while benchlink cannot be reached starts by itself once it answers
    const cold = await phone.newPage();
    cold.on("pageerror", (e) => errors.push("app (start offline): " + e));
    await cold.route("**/dashboard/api/**", (r) => r.abort());
    await cold.goto(`${HUB}/app/devices`);
    await until(async () => await cold.locator(".offline").isVisible(), 10000);
    await cold.unroute("**/dashboard/api/**");
    check("browser: an app started without a connection loads its page once benchlink answers", await until(async () => (await cold.locator(`.card.dev[data-device="${psu}"]`).count()) === 1 && (await cold.locator(".offline").count()) === 0, 15000));
    await cold.close();
    // managing devices in the app, on a phone: add one, its key and agent config, keys, read-only, delete
    ap.on("dialog", (d) => d.accept());
    await ap.locator(".tabs a", { hasText: "Devices" }).tap();
    // pairing (docs/DEVICE_MODEL.md): Add device offers a one-time link as a QR code and sees the device pair
    await ap.locator("button", { hasText: "+ Add device" }).tap();
    const pc = ap.locator("[data-pair]");
    check("browser: Add device offers pairing first, with a QR code of the link",
      await until(async () => (await pc.locator("[data-pair-link]").count()) === 1 && ((await pc.locator("[data-qr] path").getAttribute("d")) || "").length > 200));
    const plink = (await pc.locator("[data-pair-link]").getAttribute("data-pair-link")) || "";
    const pcode = pc.locator("[data-pair-code]");
    await pcode.locator("summary").tap();
    const digits = (await pcode.getAttribute("data-pair-code")) || "";
    check("browser: ...and a code of 8 digits with the address, for a device where nothing can be pasted",
      /^\d{8}$/.test(digits) && (await pcode.locator(".paircode").textContent()) === `${digits.slice(0, 4)} ${digits.slice(4)}` && (await pcode.textContent()).includes(new URL(HUB).host));
    if (process.env.BENCHLINK_SCREENSHOTS) await pc.screenshot({ path: `${process.env.BENCHLINK_SCREENSHOTS}/paircode.png` });
    const scope = pc.locator("[data-pair-scope]");
    await scope.locator("summary").tap();
    await scope.locator("button", { hasText: "Windows" }).tap();
    const win = await scope.locator("[data-pair-command]").textContent();
    await scope.locator("button", { hasText: "Linux" }).tap();
    const unix = await scope.locator("[data-pair-command]").textContent();
    check("browser: ...and the scope's command for Windows and for Linux, with the link in it",
      win.startsWith("powershell ") && win.endsWith(`'${plink}'"`) && unix.startsWith("sh -c ") && unix.endsWith(`"${plink}"`), win + unix);
    check("browser: ...which stays inside its card", await scope.locator("[data-pair-command]").evaluate((e) => e.scrollWidth <= e.clientWidth && e.getBoundingClientRect().right <= e.closest("[data-pair]").getBoundingClientRect().right));
    if (process.env.BENCHLINK_SCREENSHOTS) await pc.screenshot({ path: `${process.env.BENCHLINK_SCREENSHOTS}/pairscope.png` });
    const pid = "browser-pair-" + Date.now().toString(36);
    const pr = await ap.request.post(`${HUB}/device/connect/pair`, { data: { token: plink.split("#")[1] || "", name: pid } });
    check("browser: ...a device pairs with that link", pr.ok() && (await pr.json()).device_id === pid, plink);
    check("browser: ...the card shows it paired and the list has it",
      await until(async () => (await pc.locator(`[data-paired="${pid}"]`).count()) === 1 && (await ap.locator(`.card.dev[data-device="${pid}"]`).count()) === 1, 10000));
    await pc.locator("button", { hasText: "Done" }).tap();
    const meNow = await (await ap.request.get(`${HUB}/dashboard/api/me`)).json();
    await ap.request.post(`${HUB}/dashboard/api/device/${pid}/delete`, { headers: { "X-CSRF-Token": meNow.csrf, Origin: HUB }, data: {} });
    const nid = "browser-app-" + Date.now().toString(36);
    await ap.locator("button", { hasText: "+ Add device" }).tap();
    await ap.locator('[data-kind="key"]').tap();
    await ap.locator(".adddev input").first().fill(nid);
    await ap.locator(".adddev button.primary").tap();
    const nk = ap.locator(".newkey");
    check("browser: a device added in the app shows its new key once", await until(async () => (await nk.count()) === 1 && (await nk.textContent()).includes(nid)));
    const appKey = ((await nk.locator("[data-key]").textContent()) || "").trim();
    const lines = (await nk.locator("[data-firmware]").textContent()) || "";
    // only what an ESP32 or own firmware needs: no device type, no configuration file, no connect link
    check("browser: a key device gets the lines for its firmware (address, id, key), nothing else",
      appKey.length > 20 && /HUB_URL = "wss?:\/\/[^"]+";/.test(lines) && lines.includes(`DEVICE_ID = "${nid}";`) && lines.includes(`DEVICE_KEY = "${appKey}";`)
      && (await nk.locator("select").count()) === 0 && (await nk.locator("a[download]").count()) === 0 && (await nk.locator("[data-connect-link]").count()) === 0, lines.slice(0, 200));
    await nk.locator("button", { hasText: "Done" }).tap();
    const ncard = ap.locator(`.card.dev[data-device="${nid}"]`);
    check("browser: the new device has a card in the app", await until(async () => (await nk.count()) === 0 && (await ncard.count()) === 1));
    await ncard.locator("a.btn", { hasText: "Open" }).tap();
    await ap.waitForURL(`${HUB}/app/devices/${nid}`);
    await ap.locator(".jump a", { hasText: "Manage" }).tap();
    const mg = ap.locator("#manage");
    check("browser: the device page's jump bar leads to its Manage section", await until(async () => { const r = await mg.boundingBox(); return !!r && r.y >= 0 && r.y < 300; }));
    await mg.locator("button", { hasText: "New key" }).tap();
    check("browser: the app's device page creates another key and shows it", await until(async () => (await mg.locator(".newkey").count()) === 1 && (await mg.locator(".keyrow").count()) === 2));
    check("browser: a new key says that a phone, scope or PC pairs again instead", /pairs again instead/.test(await mg.locator(".newkey").textContent()));
    // the older connect links (a key in the link) are gone: devices pair instead
    const old = await ap.request.get(`${HUB}/connect`);
    check("browser: the old connect page is gone", old.status() === 404, String(old.status()));
    await mg.locator(".newkey button", { hasText: "Done" }).tap();
    await mg.locator(".keyrow.old button", { hasText: "Revoke" }).tap();
    check("browser: the older key can be revoked in the app", await until(async () => (await mg.locator(".keyrow").count()) === 1 && (await mg.textContent()).includes("Key revoked")));
    await mg.locator("[data-rename] input").fill("My supply");
    await mg.locator("[data-rename] button").tap();
    check("browser: a device can be renamed in the app; its id stays", await until(async () => { const t = await ap.locator("h1.devtitle").textContent(); return t.includes("My supply") && t.includes(nid); }));
    if (process.env.BENCHLINK_SCREENSHOTS) await mg.screenshot({ path: `${process.env.BENCHLINK_SCREENSHOTS}/rename.png` });
    await mg.locator("button[data-ro]").tap();
    check("browser: read-only can be switched in the app", await until(async () => (await ap.locator(".devhead .badge").first().textContent()) === "read-only" && (await mg.locator("button[data-ro]").textContent()) === "Allow writes"));
    await mg.locator("button", { hasText: "Delete device" }).tap();
    check("browser: a device can be deleted in the app", await until(async () => ap.url() === `${HUB}/app/devices`) && await until(async () => (await ap.locator(`.card.dev[data-device="${nid}"]`).count()) === 0));
    // a bench in the app, on a phone: create, add from the library, use it, delete it
    await ap.locator(".tabs a", { hasText: "Benches" }).tap();
    await ap.fill('input[aria-label="Name of the new bench"]', "app phone bench");
    await ap.locator("button", { hasText: "Create" }).tap();
    await ap.waitForURL(/\/app\/benches\/[A-Za-z0-9_-]+\?edit=1$/);
    check("browser: a bench created in the app opens in edit mode", (await ap.locator(".bname").inputValue()) === "app phone bench");
    await ap.locator("button", { hasText: "+ Add" }).tap();
    check("browser: on a phone the library opens as a sheet with previews", await until(async () => await ap.locator(".library").isVisible() && (await ap.locator(".library .lcard .pv").count()) > 3));
    await ap.locator(`.library [data-add="${psu}|power_switch|out1"]`).tap();
    await ap.locator("button", { hasText: "+ Add" }).tap();
    await ap.locator(`.library [data-add="${psu}|value|out1.v"]`).tap();
    const benchSaved = async () => until(async () => (await ap.locator(".benchhead [role=status]").textContent()) === "saved");
    check("browser: elements tapped in the library are added and saved", (await ap.locator(".btile").count()) === 2 && await benchSaved());
    // a slider and a knob for the same setpoint; removing the slider leaves the knob showing a knob
    await ap.locator("button", { hasText: "+ Add" }).tap();
    await ap.locator(`.library [data-add="${psu}|power_setpoint|out1:voltage_v|slider"]`).tap();
    await ap.locator("button", { hasText: "+ Add" }).tap();
    await ap.locator(`.library [data-add="${psu}|power_setpoint|out1:voltage_v|knob"]`).tap();
    await benchSaved();
    const spTiles = ap.locator('.btile[data-panel-type="power_setpoint"]');
    await spTiles.first().locator("button.rm").tap();
    check("browser: removing one of two elements leaves the other one's own control (knob stays a knob)",
      await until(async () => (await spTiles.count()) === 1 && (await spTiles.first().locator(".knob svg").count()) === 1 && !(await spTiles.first().locator(".sp-range").isVisible())) && await benchSaved());
    await spTiles.first().locator("button.rm").tap();
    await until(async () => (await spTiles.count()) === 0);
    await benchSaved();
    await ap.locator("button", { hasText: "Done" }).tap();
    await api("set_output", { voltage_v: 3, enabled: false });
    const bsw = ap.locator('.btile[data-panel-type="power_switch"] .sw');
    // wait until the switch shows the change made above (telemetry or the next status read)
    await until(async () => (await bsw.isEnabled()) && (await bsw.getAttribute("aria-checked")) === "false", 15000);
    await bsw.tap();
    check("browser: the switch element on the app's bench switches the supply", await until(async () => (await status()).enabled === true));
    check("browser: on a phone the bench is no wider than the screen", await ap.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth));
    check("browser: on a phone the bench is one column, small elements two per row",
      await ap.evaluate(() => { const [a, b] = [...document.querySelectorAll(".btile")].map((n) => n.getBoundingClientRect()); return Math.abs(a.top - b.top) < 2 && a.width < innerWidth / 2; }));
    await ap.locator("button", { hasText: "STOP bench" }).tap();
    check("browser: the app's bench stop stops its devices", await until(async () => (await status()).enabled === false && (await ap.textContent(".benchpage")).includes(psu + ": stopped")));
    await ap.locator("summary", { hasText: "Manage bench" }).tap();
    await ap.locator("button", { hasText: "Delete bench" }).tap();
    check("browser: the bench can be deleted in the app", await until(async () => ap.url() === `${HUB}/app/benches`));
    await phone.close();

    const devPage = await ctx.newPage();
    devPage.on("pageerror", (e) => errors.push(String(e)));
    devPage.on("dialog", (d) => d.accept());
    await devPage.goto(`${HUB}/app/devices/${psu}`);
    await page.goto(`${HUB}/app/devices`);
    await devPage.locator('.devpage [data-panel="power_output"]').waitFor();
    await page.locator(`.card.dev[data-device="${psu}"]`).waitFor();
    await api("set_output", { enabled: true });
    await api("set_load", { ohms: 0.1 }); // short circuit -> alarm
    const alert = page.locator(`.card.dev[data-device="${psu}"] [data-alert].alarm`);
    const devAlert = devPage.locator(".devhead .alert.alarm");
    let seen = false;
    for (let i = 0; i < 24 && !seen; i++) { await page.waitForTimeout(500); seen = (await alert.count()) > 0 && (await devAlert.count()) > 0; }
    check("browser: a new alarm appears on the open home page and device page without reload", seen);
    const devPanel = devPage.locator('[data-panel="power_output"]');
    let tripped = false;
    for (let i = 0; i < 20 && !tripped; i++) { await devPage.waitForTimeout(500); tripped = (await devPanel.textContent()).includes("protection tripped"); }
    check("browser: the power panel shows the tripped protection without reload", tripped && (await devPanel.locator("button", { hasText: "Reset protection" }).count()) === 1, (await devPanel.textContent()).slice(0, 200));
    await api("set_load", { ohms: 10 });
    await devPanel.locator("button", { hasText: "Reset protection" }).click(); // confirm: true -> dialog, accepted
    let cleared = false;
    for (let i = 0; i < 20 && !cleared; i++) { await devPage.waitForTimeout(300); cleared = !(await devPanel.textContent()).includes("protection tripped"); }
    check("browser: Reset protection in the panel clears it", cleared && (await api("get_status")).content[0].data.protection === null);
    check("browser: ...and the panel says what the device answered", await until(async () => (await devPanel.textContent()).includes("SCP protection reset"), 5000), (await devPanel.textContent()).slice(0, 300));
    // the alarm banner follows the state: protection_reset clears protection_tripped (home page and device page)
    check("browser: the reset clears the alarm banner on the device page and the home page",
      await until(async () => (await devAlert.count()) === 0 && (await alert.count()) === 0, 10000));
    // an instrument has one choice for AI agents; what the device itself keeps stricter is named
    const one = devPage.locator('[data-permissions] [data-category="*"]');
    check("browser: a power supply has one choice for AI agents, and says what the device keeps stricter",
      (await devPage.locator("[data-permissions] [data-category]").count()) === 1 && (await one.locator("select").inputValue()) === "normal" && /This device/.test(await one.textContent()) && /Set limits.*Ask first/i.test(await one.locator("[data-strict]").textContent()), await one.textContent());
    await one.locator("select").selectOption("explicit");
    check("browser: ...ask first says that reading stays free", await until(async () => (await one.textContent()).includes("Reading stays free"), 10000), await one.textContent());
    await one.locator("select").selectOption("normal");
    await until(async () => !(await one.textContent()).includes("Reading stays free"), 10000);
    // a reset with nothing tripped (e.g. after an agent restart) still reports, next to the action's button
    const resetForm = devPage.locator('form[data-action="reset_protection"]');
    await resetForm.locator("button[type=submit]").click(); // confirm dialog accepted
    check("browser: Reset protection in Actions shows the result next to its button", await until(async () => (await resetForm.textContent()).includes("nothing to reset"), 10000), (await resetForm.textContent()).slice(0, 300));
    // a warning (a refused setpoint) is shown, and a person can dismiss it; it stays in the activity
    await api("set_output", { voltage_v: 30 }); // above the hard limit (25 V): refused, a warning
    const warn = devPage.locator(".devhead .alert:not(.alarm)");
    check("browser: a warning shows in the banner", await until(async () => (await warn.count()) === 1 && (await warn.textContent()).includes("Setpoint refused"), 10000));
    await warn.locator("[data-dismiss]").click();
    check("browser: Dismiss hides it", await until(async () => (await warn.count()) === 0, 10000));
    check("browser: ...and it stays in the device's activity", (await devPage.locator("#recent").textContent()).includes("Setpoint refused"));
    await devPage.close();
  }
  // The optional parts of the power panel, a question with the device's own check, choices from the device
  const latch = process.env.BENCHLINK_LATCH_DEVICE;
  if (latch) {
    const until = async (fn, ms = 8000) => { for (let t = 0; t < ms; t += 200) { if (await fn()) return true; await page.waitForTimeout(200); } return false; };
    const call = (action, args = {}) => page.evaluate(async ([id, action, args]) => {
      const { csrf } = await (await fetch("/dashboard/api/me")).json();
      return (await fetch("/dashboard/api/call", { method: "POST", headers: { "Content-Type": "application/json", "X-CSRF-Token": csrf }, body: JSON.stringify({ device_id: id, action, args, history: false, confirmed: true }) })).json();
    }, [latch, action, args]);
    const state = async () => (await call("get_status")).content[0].data;
    await until(async () => (await (await ctx.request.get(`${HUB}/dashboard/api/devices?id=${latch}`)).json())[0]?.online, 20000);
    await page.goto(`${HUB}/app/devices/${latch}`);
    const panel = page.locator('.devpage [data-panel="power_output"]');
    await panel.waitFor();
    const own = page.locator("a[data-local-url]");
    check("browser: the device's own page is a link, with a note on where it works", (await own.getAttribute("href")) === "http://192.0.2.10:8080/ui" && (await own.getAttribute("rel")).includes("noopener") && (await page.locator(".ownpage").textContent()).includes("only in the same network"));
    if (process.env.BENCHLINK_SCREENSHOTS) await page.screenshot({ path: `${process.env.BENCHLINK_SCREENSHOTS}/own-page.png` });
    const volts = page.locator('form[data-action="set_output"] input[type="number"]').first();
    const wasMax = await volts.getAttribute("max");
    await call("set_limits", { v_max: 18 });
    check("browser: a changed range shows without a reload, and the device stays online", wasMax === "25" && await until(async () => (await volts.getAttribute("max")) === "18") && (await page.locator(".devtitle .dot.on").count()) === 1, `${wasMax} ${await volts.getAttribute("max")}`);
    await call("set_limits", { v_max: 25 });
    check("browser: OVP and OCP show next to the setpoints", await until(async () => (await panel.textContent()).includes("OVP 62.00 V · OCP 25.00 A")), await panel.textContent());
    check("browser: ...and nothing about a lock while there is none", (await panel.locator("[data-locked]").count()) === 0 && (await panel.locator("button", { hasText: "Release STOP" }).count()) === 0);
    // 10 ohm, 5 V, 0.499 A: nearly the current limit, so a guess from the numbers says CC; the device says CV
    await call("set_load", { ohms: 10 });
    await call("set_output", { voltage_v: 4.99, current_a: 0.5, enabled: true });
    check("browser: CV or CC is what the device says", await until(async () => (await panel.locator(".mode").textContent()) === "CV"), await panel.textContent());
    await call("set_output", { current_a: 0.2 });
    check("browser: ...and follows it", await until(async () => (await panel.locator(".mode").textContent()) === "CC"), await panel.textContent());
    await page.locator(".devhead button.stop").click();
    const release = panel.locator("button", { hasText: "Release STOP" });
    check("browser: after a STOP the panel says why the output is locked and offers Release STOP", await until(async () => (await release.count()) === 1 && (await panel.locator("[data-locked]").textContent()).includes("STOP is active")), await panel.textContent());
    if (process.env.BENCHLINK_SCREENSHOTS) await panel.screenshot({ path: `${process.env.BENCHLINK_SCREENSHOTS}/locked.png` });
    page.once("dialog", (d) => d.accept());
    await release.click();
    check("browser: ...which releases it; the output stays off", await until(async () => (await panel.locator("[data-locked]").count()) === 0 && (await release.count()) === 0) && (await state()).outputs[0].enabled === false, await panel.textContent());
    check("browser: ...and the panel says so", (await panel.textContent()).includes("STOP released"), await panel.textContent());
    // choices from the device: names in the list, the id is sent
    const form = page.locator('form[data-action="recall_preset"]');
    const list = form.locator('[data-name="preset"] select');
    check("browser: an argument with options_from offers the device's names", await until(async () => (await list.count()) === 1 && (await list.locator("option").allTextContents()).join("|") === "choose…|USB, 5 V|Car battery, 13.8 V|Motor, 48 V"), await form.textContent());
    let asked = "";
    const cancel = (d) => { asked = d.message(); d.dismiss(); };
    page.on("dialog", cancel);
    await list.selectOption({ label: "USB, 5 V" });
    await form.locator("button[type=submit]").click();
    check("browser: the question shows the device's own check", await until(async () => asked.includes("USB, 5 V: sets 5.00 V and at most 1.00 A. The output is off")), asked);
    check("browser: ...and No changes nothing", (await state()).outputs[0].v_set === 4.99);
    asked = "";
    await list.selectOption({ label: "Motor, 48 V" });
    await form.locator("button[type=submit]").click();
    check("browser: a check that refuses is shown, and nothing is asked or started", await until(async () => (await form.textContent()).includes("above the hard limits")) && asked === "" && (await state()).outputs[0].v_set === 4.99, asked + " " + await form.textContent());
    if (process.env.BENCHLINK_SCREENSHOTS) await form.screenshot({ path: `${process.env.BENCHLINK_SCREENSHOTS}/check.png` });
    page.off("dialog", cancel);
    page.once("dialog", (d) => d.accept());
    await list.selectOption({ label: "Car battery, 13.8 V" });
    await form.locator("button[type=submit]").click();
    check("browser: ...Yes runs it with the id", await until(async () => (await state()).outputs[0].v_set === 13.8));
    // the same action on a bench that stays open while the device's list changes (the answer is replaced here)
    let presets = null;
    const changed = async (route) => {
      if (!presets || route.request().postDataJSON()?.action !== "list_presets") return route.continue();
      await route.fulfill({ json: { ok: true, content: [{ type: "json", data: { presets } }] } });
    };
    await page.route("**/dashboard/api/call", changed);
    await page.goto(`${HUB}/app/benches`);
    await page.fill('input[aria-label="Name of the new bench"]', "preset bench");
    await page.locator("button", { hasText: "Create" }).click();
    await page.waitForURL(/\/app\/benches\/[A-Za-z0-9_-]+\?edit=1$/);
    const presetBench = page.url().split("?")[0];
    await page.locator(`.library [data-add='${latch}|action|recall_preset']`).click();
    await until(async () => (await page.locator(".benchhead [role=status]").textContent()) === "saved" && (await page.locator(".btile").count()) === 1);
    await page.goto(presetBench);
    const onBench = page.locator('.btile select[data-name="preset"]');
    const names = async () => (await onBench.locator("option").allTextContents()).join("|");
    check("browser: a bench offers the device's list too", await until(async () => (await onBench.count()) === 1 && (await names()) === "—|USB, 5 V|Car battery, 13.8 V|Motor, 48 V"), await page.locator(".btile").textContent());
    const again = async (want) => until(async () => { await onBench.blur(); await onBench.focus(); return (await names()) === want; }, 12000);
    presets = [{ id: "usb", name: "USB, 5 V" }, { id: "lamp", name: "Lamp, 12 V" }];
    check("browser: ...and reads it again when it is used: a new entry is there, deleted ones are gone", await again("—|USB, 5 V|Lamp, 12 V"), await names());
    check("browser: ...without choosing one by itself", (await onBench.inputValue()) === "", await onBench.inputValue());
    await onBench.selectOption({ label: "USB, 5 V" });
    presets.push({ id: "led", name: "LED, 3 V" });
    check("browser: ...and what was chosen stays chosen", await again("—|USB, 5 V|Lamp, 12 V|LED, 3 V") && (await onBench.inputValue()) === "usb", await onBench.inputValue());
    await onBench.selectOption("");
    presets = [];
    check("browser: ...also when none is left", await again("—"), await names());
    await page.unroute("**/dashboard/api/call", changed);
  }
  // Jobs: charge a battery, run a program, record (docs/traits/README.md)
  const jobs = process.env.BENCHLINK_JOBS_DEVICE;
  if (jobs) {
    const until = async (fn, ms = 10000) => { for (let t = 0; t < ms; t += 200) { if (await fn().catch(() => false)) return true; await page.waitForTimeout(200); } return false; };
    const shot = async (loc, name) => { if (process.env.BENCHLINK_SCREENSHOTS) await loc.screenshot({ path: `${process.env.BENCHLINK_SCREENSHOTS}/${name}.png` }); };
    await until(async () => (await (await ctx.request.get(`${HUB}/dashboard/api/devices?id=${jobs}`)).json())[0]?.online, 20000);
    await page.goto(`${HUB}/app/devices/${jobs}`);
    const panel = (type) => page.locator(`.devpage [data-panel="${type}"]`);
    const ch = panel("battery_charger"), sq = panel("sequencer"), rec = panel("recorder");
    await ch.waitFor();
    const battery = ch.locator('.jobform select[data-name="battery_id"]');
    check("browser: the charger offers the stored batteries by name", await until(async () => (await battery.locator("option").allTextContents()).join("|") === "—|Drone pack 1|Car battery|E-bike pack"), await ch.textContent());
    const start = ch.locator("button", { hasText: "Start charging" }), pmsg = ch.locator(".pmsg");
    await start.click();
    check("browser: ...without a battery it asks for one, and starts nothing", await until(async () => (await pmsg.textContent()).includes("Choose: Battery")) && await start.isVisible(), await ch.textContent());
    let asked = "", answer = false;
    const onAsk = (d) => { asked = d.message(); return answer ? d.accept() : d.dismiss(); };
    page.on("dialog", onAsk);
    await battery.selectOption({ label: "E-bike pack" });
    await start.click();
    check("browser: a charge that the check refuses is not offered", await until(async () => (await pmsg.textContent()).includes("above the hard limits")) && asked === "", asked + await pmsg.textContent());
    await battery.selectOption({ label: "Drone pack 1" });
    await ch.locator("button", { hasText: "Check" }).click();
    check("browser: Check says what would happen", await until(async () => (await pmsg.textContent()).includes("Ready: 4 cells of NMC, to 16.80 V at 2.50 A")), await pmsg.textContent());
    await shot(ch, "charger-ready");
    await start.click();
    check("browser: the question before a charge is the device's own sentence", await until(async () => asked.includes("4 cells of NMC, to 16.80 V at 2.50 A")), asked);
    check("browser: ...No starts nothing", await start.isVisible() && (await ch.getAttribute("data-panel")) === "battery_charger" && (await ch.getAttribute("data-active")) === "false");
    answer = true;
    await start.click();
    const stop = ch.locator("button", { hasText: "Stop charging" });
    check("browser: a running charge shows phase, progress and Stop instead of the form", await until(async () => await stop.isVisible() && !(await start.isVisible()) && await ch.locator(".jobbar").isVisible() && /Constant (current|voltage)/.test(await ch.locator(".badge").textContent())), await ch.textContent());
    check("browser: ...voltage, current and time left", await until(async () => /V\s*Voltage/.test(await ch.textContent()) && /about 0:0\dLeft/.test(await ch.textContent())), await ch.textContent());
    await shot(ch, "charger-running");
    check("browser: ...and the power panel says why its output is locked", await until(async () => (await panel("power_output").locator("[data-locked]").textContent()).includes("A charge controls the output"), 14000), await panel("power_output").textContent());
    check("browser: the end is shown without a reload", await until(async () => (await ch.locator(".badge").textContent()) === "Done" && (await ch.textContent()).includes("Charged Drone pack 1") && await start.isVisible(), 20000), await ch.textContent());
    await ch.locator("summary", { hasText: "Last charges" }).click();
    check("browser: ...and in the battery's last charges", await until(async () => (await ch.locator(".jobrow").count()) === 1 && (await ch.locator(".jobrow").textContent()).includes("Charged Drone pack 1")), await ch.textContent());
    await battery.selectOption({ label: "Car battery" });
    check("browser: ...which follow the chosen battery", await until(async () => (await ch.locator(".jobrow").count()) === 0 && (await ch.textContent()).includes("None yet.")), await ch.textContent());
    await battery.selectOption({ label: "—" });
    check("browser: ...and without one ask for it", await until(async () => (await ch.textContent()).includes("Choose a battery first.")), await ch.textContent());
    await battery.selectOption({ label: "Drone pack 1" });
    check("browser: ...and come back", await until(async () => (await ch.locator(".jobrow").count()) === 1), await ch.textContent());
    // a program
    const program = sq.locator('.jobform select[data-name="sequence_id"]');
    await until(async () => (await program.count()) === 1);
    await program.selectOption({ label: "Sweep 0 to 10 V" });
    asked = "";
    await sq.locator("button", { hasText: "Run" }).click();
    check("browser: a program asks with its own check", await until(async () => asked.includes("11 steps, at most 10.00 V")), asked);
    check("browser: ...shows its step while it runs", await until(async () => /\d+ of 11Step/.test(await sq.textContent()) && await sq.locator("button", { hasText: "Stop program" }).isVisible()), await sq.textContent());
    check("browser: ...and its results as a table and a curve", await until(async () => (await sq.locator("[data-results] tbody tr").count()) === 11 && (await sq.locator("[data-results] svg circle").count()) === 11, 20000), await sq.textContent());
    await shot(sq, "program-results");
    const [csv] = await Promise.all([page.waitForEvent("download"), sq.locator("button", { hasText: "Download CSV" }).click()]);
    check("browser: ...and as a CSV", csv.suggestedFilename() === "Sweep 0 to 10 V.csv" && (await (await import("node:fs/promises")).readFile(await csv.path(), "utf8")).startsWith("Step,Setpoint (V),Voltage (V),Current (A)\r\n1,0,"), csv.suggestedFilename());
    // a recording, downloaded under its name
    await rec.locator('input[data-name="name"]').fill("Bench test");
    await rec.locator("button", { hasText: "Start recording" }).click();
    check("browser: a running recording shows its name and Stop", await until(async () => await rec.locator("button", { hasText: "Stop recording" }).isVisible() && (await rec.textContent()).includes("Bench test")), await rec.textContent());
    await page.waitForTimeout(500);
    await rec.locator("button", { hasText: "Stop recording" }).click();
    const save = rec.locator('[data-download="r1"]');
    check("browser: ...and is listed when it ended", await until(async () => await save.isVisible()), await rec.textContent());
    await shot(rec, "recordings");
    const [file] = await Promise.all([page.waitForEvent("download"), save.click()]);
    const body = await (await import("node:fs/promises")).readFile(await file.path(), "utf8");
    check("browser: a recording downloads under its name", file.suggestedFilename() === "Bench test.csv" && body.startsWith("t_s,voltage_v,current_a\r\n0.0,"), file.suggestedFilename() + " " + body.slice(0, 60));
    // the same file from the generic action
    const form = page.locator('form[data-action="get_recording_csv"]');
    await form.evaluate((f) => { f.closest("details").open = true; });
    await form.locator("input").focus(); // the list was empty when the page opened: it is read again now
    check("browser: a list that was empty at first is offered once there is something", await until(async () => (await form.locator("select").count()) === 1), await form.textContent());
    await form.locator("select").selectOption({ label: "Bench test" });
    await form.locator("button[type=submit]").click();
    check("browser: an action's file result has a name, a size and Download", await until(async () => (await form.locator('[data-file="Bench test.csv"] button').count()) === 1), await form.textContent());
    page.off("dialog", onAsk);
  }
  // App update card: a stand-in for the Android app's dashboard-only app_update (e2e/update_standin.py)
  const upd = process.env.BENCHLINK_UPDATE_DEVICE;
  if (upd) {
    const wait = async (fn, ms = 10000) => { for (let t = 0; t < ms; t += 200) { if (await fn()) return true; await page.waitForTimeout(200); } return false; };
    await wait(async () => (await (await ctx.request.get(`${HUB}/dashboard/api/devices?id=${upd}`)).json())[0]?.online, 20000);
    await page.goto(`${HUB}/app/devices/${upd}`);
    const card = page.locator("[data-app-update]");
    check("browser: a device that can update its app shows the App update card", await wait(async () => await card.isVisible()));
    check("browser: ...and app_update is not among the generic actions", !(await page.locator("#actions").textContent().catch(() => "")).toLowerCase().includes("app update"));
    await card.getByRole("button", { name: "Check for update" }).click();
    const inst = card.getByRole("button", { name: "Install 0.1.160" });
    check("browser: Check for update shows the newer version and offers it", await wait(async () => await inst.isVisible()) && (await card.textContent()).includes("newest: 0.1.160"));
    let asked = "";
    page.once("dialog", (d) => { asked = d.message(); d.accept(); });
    await inst.click();
    check("browser: Install asks first and says the connection drops and comes back", await wait(async () => asked.includes("drops") && asked.includes("0.1.160")), asked);
    check("browser: ...then tells where to tap Install", await wait(async () => (await card.textContent()).includes("tap Install")), await card.textContent());
    // read-only: checking still works (app_update_check is not mutating), installing does not
    const ro = (on) => page.evaluate(async ([id, on]) => {
      const { csrf } = await (await fetch("/dashboard/api/me")).json();
      return (await fetch(`/dashboard/api/device/${id}/readonly`, { method: "POST", headers: { "Content-Type": "application/json", "X-CSRF-Token": csrf }, body: JSON.stringify({ read_only: on }) })).json();
    }, [upd, on]);
    await ro(true);
    await page.goto(`${HUB}/app/devices/${upd}`);
    await card.getByRole("button", { name: "Check for update" }).click();
    check("browser: a read-only device can still check for an update", await wait(async () => (await card.textContent()).includes("newest: 0.1.160")), await card.textContent());
    check("browser: ...but Install is disabled and says why", await inst.isDisabled() && (await card.textContent()).includes("read-only"));
    await ro(false);
  }
  // remote screen (PROTOCOL.md section 3.11): a simulated scope whose agent relays the stand-in web control
  const scr = process.env.BENCHLINK_SCREEN_DEVICE;
  if (scr) {
    const wait = async (fn, ms = 10000) => { for (let t = 0; t < ms; t += 200) { if (await fn()) return true; await page.waitForTimeout(200); } return false; };
    const japi = (path, body) => page.evaluate(async ([path, body]) => {
      const { csrf } = await (await fetch("/dashboard/api/me")).json();
      return (await fetch(path, { method: "POST", headers: { "Content-Type": "application/json", "X-CSRF-Token": csrf }, body: JSON.stringify(body) })).json();
    }, [path, body]);
    await wait(async () => (await (await ctx.request.get(`${HUB}/dashboard/api/devices?id=${scr}`)).json())[0]?.online, 20000);
    await page.setViewportSize({ width: 1280, height: 900 });
    await page.goto(`${HUB}/app/devices/${scr}`);
    const rsBtn = page.locator("[data-remote-screen]");
    check("browser: a device with a remote screen offers it on its page", await wait(async () => await rsBtn.isVisible()));
    await rsBtn.click();
    await page.waitForURL(`${HUB}/app/devices/${scr}/screen`);
    const pixel = async (p = page) => p.evaluate(() => { const c = document.querySelector(".rstage canvas"); if (!c) return [0, 0, 0]; const d = c.getContext("2d").getImageData(c.width / 2, c.height / 2, 1, 1).data; return [d[0], d[1], d[2]]; }).catch(() => [0, 0, 0]);
    const isRed = ([r, g, b]) => r > 180 && g < 80 && b < 80, isBlue = ([r, g, b]) => b > 180 && r < 80 && g < 80;
    check("browser: the remote screen shows the instrument's picture (H.264 decoded in the browser)", await wait(async () => isRed(await pixel()) || isBlue(await pixel())), JSON.stringify(await pixel()));
    check("browser: the remote screen shows its frame rate and data rate", await wait(async () => /[1-9]\d* fps/.test((await page.locator("[data-stats]").textContent().catch(() => "")) || "")));
    const before = isRed(await pixel()) ? "red" : "blue";
    const box = await page.locator(".rstage canvas").boundingBox();
    await page.mouse.click(box.x + box.width / 2, box.y + box.height / 2);
    check("browser: a tap on the remote screen reaches the instrument (its picture changes)", await wait(async () => (before === "red" ? isBlue : isRed)(await pixel())));
    // read-only: the screen can be watched, taps are refused
    await japi(`/dashboard/api/device/${scr}/readonly`, { read_only: true });
    await page.goto(`${HUB}/app/devices/${scr}/screen`);
    await wait(async () => isRed(await pixel()) || isBlue(await pixel()));
    const colour = isRed(await pixel()) ? "red" : "blue";
    check("browser: a read-only device's remote screen is marked watch only", await wait(async () => await page.locator(".rhead .badge", { hasText: "watch only" }).isVisible()));
    await page.mouse.click(box.x + box.width / 2, box.y + box.height / 2);
    check("browser: ...and a tap is refused, the instrument is not touched", await wait(async () => (await page.locator(".rscreen .notice").textContent().catch(() => "")).includes("read-only")) && (colour === "red" ? isRed : isBlue)(await pixel()));
    // every input event is checked, not only the start of a touch: a release without a press (the
    // stand-in web control switches colour on release) must not reach the instrument either
    const sent = await page.evaluate(async (id) => {
      const { csrf } = await (await fetch("/dashboard/api/me")).json();
      const w = new WebSocket(`${location.origin.replace("http", "ws")}/dashboard/api/device/${id}/screen?csrf=${encodeURIComponent(csrf)}`);
      w.binaryType = "arraybuffer";
      await new Promise((res, rej) => { w.onmessage = (e) => { if (typeof e.data === "string" && JSON.parse(e.data).type === "ready") res(); }; w.onerror = rej; });
      for (const event of ["move", "up", "up"]) w.send(JSON.stringify({ type: "input", event, x: 500, y: 300 }));
      await new Promise((r) => setTimeout(r, 1500));
      w.close();
      return true;
    }, scr).catch((e) => String(e));
    await page.goto(`${HUB}/app/devices/${scr}/screen`);
    await wait(async () => isRed(await pixel()) || isBlue(await pixel()));
    check("browser: ...and neither is a release or a move without a press", sent === true && (colour === "red" ? isRed : isBlue)(await pixel()), `${sent} expected ${colour} ${JSON.stringify(await pixel())}`);
    await japi(`/dashboard/api/device/${scr}/readonly`, { read_only: false });
    // a connection to the device's address that never authenticates must not end the session
    await page.evaluate((id) => new Promise((res) => {
      const w = new WebSocket(`${location.origin.replace("http", "ws")}/device/connect?device_id=${id}`);
      w.onopen = () => { w.close(); setTimeout(res, 300); }; w.onerror = () => res();
    }), scr);
    await page.waitForTimeout(1500);
    check("browser: an unauthenticated connection to the device's address does not end the remote screen",
      !(await page.locator(".rover").textContent().catch(() => "")).includes("disconnected") && (isRed(await pixel()) || isBlue(await pixel())), await page.locator(".rover").textContent().catch(() => ""));
    // one viewer at a time: a second one takes over
    const other = await ctx.newPage();
    await other.goto(`${HUB}/app/devices/${scr}/screen`);
    check("browser: a second viewer takes over the remote screen; the first is told", await wait(async () => (await page.locator(".rover").textContent().catch(() => "")).includes("opened somewhere else")) && await wait(async () => isRed(await pixel(other)) || isBlue(await pixel(other))));
    await other.close();
    const audit = (await (await ctx.request.get(`${HUB}/dashboard/api/activity?device=${scr}&limit=50`)).json()).audit.filter((a) => a.action === "remote_screen");
    check("browser: remote screen sessions are in the audit log (opened and closed)", audit.some((a) => a.args.includes('"open"')) && audit.some((a) => a.args.includes('"close"')), JSON.stringify(audit.slice(0, 3)));
    // a device without one: no button, and the screen address says so
    if (psu) {
      await page.goto(`${HUB}/app/devices/${psu}`);
      await page.locator(".devhead").waitFor();
      check("browser: a device without a remote screen offers none", (await page.locator("[data-remote-screen]").count()) === 0);
      await page.goto(`${HUB}/app/devices/${psu}/screen`);
      check("browser: ...and its screen address explains why", await wait(async () => (await page.locator(".rover").textContent().catch(() => "")).includes("offers no remote screen")));
    }
    // the hub's WebSocket needs the CSRF token
    const refused = await page.evaluate((id) => new Promise((res) => {
      const w = new WebSocket(`${location.origin.replace("http", "ws")}/dashboard/api/device/${id}/screen?csrf=wrong`);
      w.onopen = () => res(false); w.onerror = () => res(true);
    }), scr);
    check("browser: the remote screen refuses a connection without the CSRF token", refused);
  }
  // a spirit level for a device with tilt channels (simulated phone sensors, rocking around 3° / -1.5°)
  const lvl = process.env.BENCHLINK_LEVEL_DEVICE;
  if (lvl) {
    const wait = async (fn, ms = 15000) => { for (let t = 0; t < ms; t += 250) { if (await fn()) return true; await page.waitForTimeout(250); } return false; };
    // live values (PROTOCOL.md 3.12): the page opens one socket for the device and gets each sample
    const liveFrames = [];
    let liveSockets = 0;
    const onSocket = (ws) => {
      if (!ws.url().includes(`/dashboard/api/device/${lvl}/live`)) return;
      liveSockets++;
      ws.on("framereceived", (f) => liveFrames.push(Date.now()));
    };
    page.on("websocket", onSocket);
    await page.goto(`${HUB}/app/devices/${lvl}`);
    const panel = page.locator('[data-panel="level"]');
    const pitch = async () => parseFloat(((await panel.locator(".ro b").first().textContent().catch(() => "")) || "").replace(/[^0-9.+-]/g, ""));
    check("browser: a device with tilt channels shows a spirit level with live angles", await wait(async () => (await panel.count()) === 1 && Number.isFinite(await pitch())), await panel.textContent().catch(() => ""));
    check("browser: ...whose bubble sits off-centre on a tilted surface", await wait(async () => Math.abs(parseFloat((await panel.locator(".lv-bubble").getAttribute("cy")) || "0")) > 3));
    await panel.locator("button", { hasText: "Zero here" }).click();
    check("browser: Zero here takes the current position as 0°", await wait(async () => (await panel.locator(".pmsg").textContent()).includes("now 0°")) && await wait(async () => Math.abs(await pitch()) < 1.5, 20000), String(await pitch()));
    await panel.locator("button", { hasText: "True level" }).click();
    check("browser: True level shows the absolute tilt again", await wait(async () => Math.abs(await pitch()) > 0.9, 20000), String(await pitch()));
    await page.waitForTimeout(2500);
    const since = Date.now() - 2000; // the device went live when the page opened: 4 samples a second
    check("browser: the device page gets live values over one socket (several samples a second)",
      liveSockets === 1 && liveFrames.filter((t) => t > since).length >= 5, `${liveSockets} sockets, ${liveFrames.filter((t) => t > since).length} samples in 2 s`);
    page.off("websocket", onSocket);
  }
  // the microphone card (audio/1): a person records directly (DEVICE_MODEL.md section 4), then a player and what was heard
  const mic = process.env.BENCHLINK_MIC_DEVICE;
  if (mic) {
    await page.goto(`${HUB}/app/devices/${mic}`);
    const card = page.locator('[data-panel="microphone"]');
    await card.waitFor({ timeout: 15000 }).catch(() => {});
    let asked = "";
    const onAsked = (d) => { asked = d.message(); d.accept(); };
    page.on("dialog", onAsked);
    await card.locator("select").selectOption("2");
    await card.locator("button", { hasText: "Record" }).click();
    const player = card.locator("audio[data-audio]");
    await player.waitFor({ timeout: 15000 }).catch(() => {});
    const msg = (await card.locator(".pmsg").textContent().catch(() => "")) || "";
    check("browser: the microphone card records without asking (a person in the dashboard has everything) and plays it back",
      asked === "" && (await player.count()) === 1 && /^data:audio\/wav;base64,/.test((await player.getAttribute("src")) || ""), asked);
    page.off("dialog", onAsked);
    // the player can load the recording (the page's content security policy allows data: audio)
    const duration = await player.evaluate((a) => new Promise((res) => {
      if (a.readyState >= 1) return res(a.duration);
      a.addEventListener("loadedmetadata", () => res(a.duration), { once: true });
      a.addEventListener("error", () => res(-1), { once: true });
      a.load();
      setTimeout(() => res(-2), 5000);
    })).catch(() => -3);
    check("browser: ...and the player can load it (2 s of sound)", Math.abs(duration - 2) < 0.1, String(duration));
    check("browser: ...and says what it heard (level, loudest frequency, the beeps)", /dBFS/.test(msg) && /1000 Hz/.test(msg) && /4 tones/.test(msg), msg);
  }
  // a phone as one device (sim_phone, like the app's phone driver): what each feature offers, on one page
  const phoneDev = process.env.BENCHLINK_PHONE_DEVICE;
  if (phoneDev) {
    const wait = async (fn, ms = 15000) => { for (let t = 0; t < ms; t += 250) { if (await fn()) return true; await page.waitForTimeout(250); } return false; };
    await page.goto(`${HUB}/app/devices/${phoneDev}`);
    const take = page.locator("button", { hasText: "Take picture" });
    const lvl = page.locator('[data-panel="level"]');
    const micCard = page.locator('[data-panel="microphone"]');
    check("browser: a phone device shows its camera, its spirit level and its microphone on one page",
      await wait(async () => (await take.count()) === 1 && (await lvl.count()) === 1 && (await micCard.count()) === 1, 20000),
      `${await take.count()} cameras, ${await lvl.count()} levels, ${await micCard.count()} microphones`);
    // camera without a light, sensors and a microphone switch nothing: no STOP (DEVICE_MODEL.md section 5)
    check("browser: a phone that switches nothing has no STOP on its page", (await page.locator(".headbtns button.stop").count()) === 0);
    // a recording keeps a spectrogram image in the history: it is not the camera's picture
    await micCard.locator("button", { hasText: "Record" }).click();
    await micCard.locator("audio[data-audio]").waitFor({ timeout: 15000 }).catch(() => {});
    await page.reload();
    await take.waitFor({ timeout: 15000 }).catch(() => {});
    check("browser: a recording's spectrogram is not shown as the phone's camera picture",
      (await page.locator(".screen img").count()) === 0 && /No picture yet/.test((await page.locator(".screen").first().textContent()) || ""),
      (await page.locator(".screen").first().innerHTML().catch(() => "")).slice(0, 200));
    // permissions per category (Manage): one setting for the whole camera
    const perms = page.locator("[data-permissions]");
    const cams = perms.locator('[data-category="camera"] select');
    check("browser: Manage has one permission setting per category of the phone",
      await wait(async () => (await perms.locator("[data-category]").count()) === 3 && (await cams.inputValue()) === "normal"),
      await perms.textContent().catch(() => ""));
    check("browser: the choices are Free, Ask first and No, and there is no list of single actions any more",
      (await cams.locator("option").allTextContents()).join() === "Free,Ask first,No" && (await page.locator("[data-access]").count()) === 0, (await cams.locator("option").allTextContents()).join());
    const mode = page.locator(".picture .seg button[aria-pressed=true]");
    check("browser: by default AI agents take pictures freely (the device allows it)", await wait(async () => (await mode.textContent()) === "Free"));
    await cams.selectOption("explicit");
    check("browser: the camera set to ask first asks for the picture, and the setting shows",
      await wait(async () => (await cams.inputValue()) === "explicit" && (await mode.textContent()) === "Ask first"), await cams.inputValue());
    // the camera card's own switch is the same choice
    await page.locator(".picture .seg button", { hasText: "Free" }).click();
    check("browser: the camera card's switch sets the same choice: free again",
      await wait(async () => (await cams.inputValue()) === "normal" && (await mode.textContent()) === "Free"), await cams.inputValue());
    // ask first is for AI agents: a person's Record in the dashboard still asks nothing
    await perms.locator('[data-category="microphone"] select').selectOption("explicit");
    await wait(async () => (await perms.locator('[data-category="microphone"]').textContent()).includes("Only when you ask"));
    await page.reload();
    await micCard.waitFor({ timeout: 15000 }).catch(() => {});
    let asked = "";
    const onDialog = (dl) => { asked = dl.message(); dl.accept(); };
    page.on("dialog", onDialog);
    await micCard.locator("button", { hasText: "Record" }).click();
    await micCard.locator("audio[data-audio]").waitFor({ timeout: 15000 }).catch(() => {});
    check("browser: with the microphone set to ask first, a person still records without a question", asked === "" && (await micCard.locator("audio[data-audio]").count()) === 1, asked);
    page.off("dialog", onDialog);
    await perms.locator('[data-category="microphone"] select').selectOption("normal");
  }
  // a phone's session recordings (session/1): the Sessions card, with a download in pieces
  const rec = process.env.BENCHLINK_SESSION_DEVICE;
  if (rec) {
    const wait = async (fn, ms = 15000) => { for (let t = 0; t < ms; t += 200) { if (await fn().catch(() => false)) return true; await page.waitForTimeout(200); } return false; };
    await page.goto(`${HUB}/app/devices/${rec}`);
    const card = page.locator("[data-sessions]");
    const old = card.locator('[data-session="20261201-100000"]');
    check("browser: the Sessions card lists the phone's sessions with their length and size",
      await wait(async () => /engine at idle.*1:15.*1\.1 MB/.test(await old.textContent({ timeout: 1000 })), 20000), await card.textContent().catch(() => ""));
    check("browser: what the card offers is not repeated under Actions; reading ranges is",
      (await page.locator('#actions [data-action="session_sensors"]').count()) === 1 && (await page.locator('#actions [data-action^="session_"]').count()) === 1);
    await old.locator("summary").click();
    await wait(async () => (await old.locator("[data-file]").count()) === 2);
    check("browser: an opened session shows its files and marks", /0:12 throttle open/.test(await old.locator("[data-marks]").textContent({ timeout: 5000 }).catch(() => "")));
    const [dl] = await Promise.all([page.waitForEvent("download", { timeout: 30000 }).catch(() => null), old.locator('[data-file="audio.wav"] button').click()]);
    const got = dl ? fs.readFileSync(await dl.path()) : Buffer.alloc(0);
    const want = Buffer.alloc((1 << 20) + 5000);
    for (let i = 0; i < want.length; i++) want[i] = (i * 31 + (i >> 8)) & 255;
    check("browser: a file longer than one piece downloads whole, also when a piece fails once", got.equals(want) && dl.suggestedFilename() === "20261201-100000-audio.wav",
      `${got.length} bytes ${dl && dl.suggestedFilename()} ${await old.textContent()}`);
    await card.locator('input[name="audio"]').check();
    await card.locator('input[aria-label="Name of the session"]').fill("second run");
    // the signal of a Bluetooth device: looked for near the phone, then chosen by its name
    const signal = card.locator('select[aria-label="Signal strength of"]');
    await signal.selectOption({ label: "Look for Bluetooth devices…" });
    check("browser: a session can take the signal of a Bluetooth LE device near the phone", await wait(async () => /Thermo 1 \(-60 dBm\)/.test(await signal.textContent()) && !/HC-05/.test(await signal.textContent())), await card.textContent());
    await signal.selectOption("A4:C1:38:00:00:01");
    await card.locator("button", { hasText: "Start recording" }).click();
    const run = card.locator("[data-running]");
    check("browser: Start records with what is ticked", await wait(async () => /Recording.*second run.*sensors, sound, signal strength.*0 marks/.test(await run.textContent({ timeout: 1000 }))), await card.textContent());
    const first = await run.textContent().catch(() => "");
    check("browser: the running session's time goes on", await wait(async () => (await run.textContent({ timeout: 1000 })) !== first, 4000));
    await run.locator('input[aria-label="What happens now"]').fill("bump");
    await run.locator("button", { hasText: "Mark" }).click();
    check("browser: Mark notes the moment", await wait(async () => /1 mark(?!s)/.test(await run.textContent({ timeout: 1000 }))), await card.textContent());
    if (process.env.BENCHLINK_SCREENSHOTS) await card.screenshot({ path: `${process.env.BENCHLINK_SCREENSHOTS}/sessions.png` });
    await run.locator("button", { hasText: "Stop recording" }).click();
    check("browser: Stop ends it and it is in the list", await wait(async () => (await run.count()) === 0 && (await card.locator("[data-session]").count()) === 2), await card.textContent());
    // one that ends elsewhere (its time is up, the app, an AI agent): the card notices by itself
    await card.locator("button", { hasText: "Start recording" }).click();
    await run.waitFor({ timeout: 10000 }).catch(() => {});
    const ended = await page.evaluate(async (device_id) => {
      const { csrf } = await (await fetch("/dashboard/api/me")).json();
      return (await (await fetch("/dashboard/api/call", { method: "POST", headers: { "Content-Type": "application/json", "X-CSRF-Token": csrf }, body: JSON.stringify({ device_id, action: "session_stop", args: {} }) })).json()).ok;
    }, rec);
    check("browser: a session that ends elsewhere leaves the running state by itself", ended && (await run.count()) === 1 && await wait(async () => (await run.count()) === 0, 20000), await card.textContent());
    page.once("dialog", (d) => d.accept());
    await old.locator("button", { hasText: "Delete" }).click();
    check("browser: Delete asks and removes the session", await wait(async () => (await old.count()) === 0 && (await card.locator("[data-session]").count()) === 1), await card.textContent());

    // its camera by hand (camera/1): what is filled in goes along, and the picture says how it was exposed
    const cam = page.locator("#picture"), hand = cam.locator("[data-by-hand]");
    await cam.locator("button", { hasText: "Take picture" }).click();
    check("browser: a picture says how the camera exposed it", await wait(async () => /exposed 10 ms, ISO 400/.test(await cam.textContent())), await cam.textContent());
    await hand.locator("summary").click();
    await hand.locator('input[name="exposure_ms"]').fill("20");
    await hand.locator('input[name="focus_m"]').fill("15");
    await hand.locator('select[name="white_balance"]').selectOption("daylight");
    const [sent] = await Promise.all([page.waitForRequest((r) => r.url().endsWith("/dashboard/api/call") && /"capture"/.test(r.postData() ?? "")), cam.locator("button", { hasText: "Take picture" }).click()]);
    const asked = JSON.parse(sent.postData()).args, patience = JSON.parse(sent.postData()).timeout_ms;
    check("browser: the camera by hand: the wait allows for the exposure", patience === 35_060, String(patience));
    check("browser: the camera by hand: only what was set is sent, the focus in metres", asked.exposure_ms === 20 && asked.focus_m === 0.15 && asked.white_balance === "daylight" && !("iso" in asked)
      && await wait(async () => /exposed 20 ms/.test(await cam.textContent())), JSON.stringify(asked) + await cam.textContent());
    if (process.env.BENCHLINK_SCREENSHOTS) await cam.screenshot({ path: `${process.env.BENCHLINK_SCREENSHOTS}/byhand.png` });

    // its microphone in stereo (audio/1 with channels): only when ticked
    const micRow = page.locator('[data-panel="microphone"]');
    const record = async () => {
      const [q] = await Promise.all([page.waitForRequest((r) => r.url().endsWith("/dashboard/api/call") && /"record_audio"/.test(r.postData() ?? "")), micRow.locator("button", { hasText: "Record" }).click()]);
      await wait(async () => /dBFS/.test(await micRow.textContent()) && !(await micRow.locator("button", { hasText: "Record" }).isDisabled()));
      return JSON.parse(q.postData()).args.channels;
    };
    const mono = await record();
    await micRow.locator("[data-stereo]").check();
    const stereo = await record();
    check("browser: the microphone card records in stereo where the phone offers it, and says what it got", mono === undefined && stereo === 2 && /two different channels/.test(await micRow.textContent()), `${mono} ${stereo} ${await micRow.textContent()}`);
    if (process.env.BENCHLINK_SCREENSHOTS) await micRow.screenshot({ path: `${process.env.BENCHLINK_SCREENSHOTS}/stereo.png` });

    // the same phone's picture series (series/1): sheets, single pictures, the ZIP, a new one with an area
    const sc = page.locator("[data-series-card]");
    const done = sc.locator('[data-series="20261201-120000"]');
    check("browser: the Picture series card lists them, and its actions are not repeated", await wait(async () => /battery discharge.*45 pictures.*7:21/.test(await done.textContent({ timeout: 1000 })))
      && (await page.locator('#actions [data-action^="series_"]').count()) === 0, await sc.textContent());
    await done.locator("summary").click();
    const cells = done.locator("[data-sheet] button");
    check("browser: an opened series shows an overview from its first to its last picture", await wait(async () => (await cells.count()) === 20)
      && /^Picture 1,/.test(await cells.first().getAttribute("aria-label")) && /^Picture 45, 7:20/.test(await cells.last().getAttribute("aria-label")), await done.innerHTML().catch(() => ""));
    await done.locator('button[aria-label="Later pictures"]').click();
    await wait(async () => (await cells.count()) === 20 && /^Picture 2,/.test(await cells.nth(1).getAttribute("aria-label")));
    await done.locator('button[aria-label="Later pictures"]').click();
    check("browser: its pages show every picture", await wait(async () => /^Picture 21, 3:20/.test(await cells.first().getAttribute("aria-label"))) && /21–40 of 45/.test(await done.locator("[data-pages]").textContent()));
    await cells.nth(2).click();
    check("browser: a picture on the sheet opens at full size", await wait(async () => (await done.locator('[data-picture="23"] img').count()) === 1) && /after 3:40/.test(await done.locator("[data-picture]").textContent()));
    if (process.env.BENCHLINK_SCREENSHOTS) await sc.screenshot({ path: `${process.env.BENCHLINK_SCREENSHOTS}/series.png` });
    const [zipped] = await Promise.all([page.waitForEvent("download", { timeout: 30000 }).catch(() => null), done.locator("button", { hasText: "Download all" }).click()]);
    const list = zipped ? require("child_process").spawnSync("python3", ["-c", "import sys, zipfile; z = zipfile.ZipFile(sys.argv[1]); assert z.testzip() is None; print(*z.namelist(), z.read(z.namelist()[45])[1:4])", await zipped.path()], { encoding: "utf8" }) : {};
    check("browser: the ZIP has every picture under its time", !list.status && /^pictures\.csv 00001_0h00m00s\.png .*00045_0h07m20s\.png b'PNG'/.test(list.stdout ?? "") && zipped.suggestedFilename() === "20261201-120000.zip", `${list.stdout} ${list.stderr}`);
    await sc.locator('select[aria-label="When to take a picture"]').selectOption("change");
    await sc.locator("button", { hasText: "Choose the area" }).click();
    const aim = sc.locator("[data-aim]");
    await aim.waitFor({ timeout: 10000 }).catch(() => {});
    await aim.scrollIntoViewIfNeeded().catch(() => {});
    const box = await aim.boundingBox();
    if (box) {
      await page.mouse.move(box.x + box.width * 0.25, box.y + box.height * 0.5);
      await page.mouse.down();
      await page.mouse.move(box.x + box.width * 0.5, box.y + box.height * 0.6);
      await page.mouse.move(box.x + box.width * 0.75, box.y + box.height * 0.75);
      await page.mouse.up();
    }
    check("browser: a rectangle drawn on the picture is the area", /50 × 25 %/.test(await sc.locator("[data-crop]").textContent()), await sc.locator("[data-crop]").textContent());
    await sc.locator('input[aria-label="Name of the series"]').fill("display");
    await sc.locator("[data-by-hand] summary").click();
    await sc.locator('[data-by-hand] input[name="iso"]').fill("100");
    const [begun] = await Promise.all([page.waitForRequest((r) => r.url().endsWith("/dashboard/api/call") && /"series_start"/.test(r.postData() ?? "")), sc.locator('form:not([data-film]):not([data-long]) button[type="submit"]').click()]);
    check("browser: a series is taken by hand too", JSON.parse(begun.postData()).args.iso === 100, begun.postData());
    const taking = sc.locator("[data-running]");
    check("browser: Start takes pictures, and the new series is open", await wait(async () => /Taking pictures.*display.*when it changes.*1 picture/.test(await taking.textContent({ timeout: 1000 })))
      && await wait(async () => (await sc.locator('[data-series="20261201-130000"] [data-sheet] button').count()) === 1), await sc.textContent());
    await taking.locator("button", { hasText: "Stop" }).click();
    check("browser: Stop ends the series", await wait(async () => (await taking.count()) === 0 && (await sc.locator("[data-series]").count()) === 2), await sc.textContent());
    // a video clip: filmed at the rate chosen, its frames looked at with their times in ms, one file to download
    const film = sc.locator("[data-film]"), clip = sc.locator('[data-series="20261201-140000"]');
    await film.locator('select[aria-label="Frames per second"]').selectOption("240");
    await film.locator('input[aria-label="Name of the video"]').fill("relay");
    const [filmed] = await Promise.all([page.waitForRequest((r) => r.url().endsWith("/dashboard/api/call") && /"clip_record"/.test(r.postData() ?? "")), film.locator("button", { hasText: "Film" }).click()]);
    const clipArgs = JSON.parse(filmed.postData()).args;
    check("browser: a video clip is filmed and opens frame by frame", clipArgs.fps === 240 && clipArgs.seconds === 2 && await wait(async () => /relay.*0\.2 s at 240 fps/.test(await clip.textContent({ timeout: 1000 }))
      && /^Picture 45, 183\.3 ms/.test(await clip.locator("[data-sheet] button").last().getAttribute("aria-label", { timeout: 1000 }))), JSON.stringify(clipArgs) + await sc.textContent());
    if (process.env.BENCHLINK_SCREENSHOTS) await sc.screenshot({ path: `${process.env.BENCHLINK_SCREENSHOTS}/clip.png` });
    const [mp4] = await Promise.all([page.waitForEvent("download"), clip.locator("button", { hasText: "Download video" }).click()]);
    check("browser: the video downloads as one file", mp4.suggestedFilename() === "20261201-140000.mp4", mp4.suggestedFilename());
    // light collected for an hour: asked back first, shown while it runs
    const long = sc.locator("[data-long]");
    await long.locator('input[aria-label="Length of the long exposure"]').fill("1");
    await long.locator('select[aria-label="Unit of the length"]').selectOption("3600");
    await long.locator('select[aria-label="How the light is put together"]').selectOption("brightest");
    await long.locator('input[name="far"]').check();
    let askedBack = "";
    page.once("dialog", (d) => { askedBack = d.message(); d.accept(); });
    const [exposing] = await Promise.all([page.waitForRequest((r) => r.url().endsWith("/dashboard/api/call") && /"long_exposure"/.test(r.postData() ?? "")), long.locator("button", { hasText: "Expose" }).click()]);
    const longArgs = JSON.parse(exposing.postData()).args;
    check("browser: a long exposure is asked back first, then runs", /1:00:00/.test(askedBack) && longArgs.seconds === 3600 && longArgs.confirm_seconds === 3600 && longArgs.combine === "brightest" && longArgs.focus_m === 100
      && await wait(async () => /Long exposure.*1:30 of 1:00:00 of light/.test(await taking.textContent({ timeout: 1000 }))), askedBack + JSON.stringify(longArgs) + await sc.textContent());
    if (process.env.BENCHLINK_SCREENSHOTS) await sc.screenshot({ path: `${process.env.BENCHLINK_SCREENSHOTS}/long.png` });
    check("browser: its newest picture shows by itself", await wait(async () => (await sc.locator('[data-series="20261201-150000"] [data-picture="2"] img').count()) === 1));
    await taking.locator("button", { hasText: "Stop" }).click();
    await wait(async () => (await taking.count()) === 0);
  }
  // a relay box (sim_relay): switches, a slider, a knob and a chart on a bench, built from what the device declares
  const relay = process.env.BENCHLINK_RELAY_DEVICE;
  if (relay) {
    const wait = async (fn, ms = 15000) => { for (let t = 0; t < ms; t += 200) { if (await fn()) return true; await page.waitForTimeout(200); } return false; };
    const call = (action, args = {}) => page.evaluate(async ([device_id, action, args]) => {
      const { csrf } = await (await fetch("/dashboard/api/me")).json();
      return (await fetch("/dashboard/api/call", { method: "POST", headers: { "Content-Type": "application/json", "X-CSRF-Token": csrf }, body: JSON.stringify({ device_id, action, args }) })).json();
    }, [relay, action, args]);
    const state = async () => (await call("get_state")).content[0].data;
    await page.goto(`${HUB}/app/benches`);
    await wait(async () => (await call("get_state")).ok, 20000);
    await page.reload();
    await page.fill('input[aria-label="Name of the new bench"]', "relay bench");
    await page.locator("button", { hasText: "Create" }).click();
    await page.waitForURL(/\/app\/benches\/[A-Za-z0-9_-]+\?edit=1$/);
    const bench = page.url().split("?")[0];
    const lib = (k) => page.locator(`.library [data-add='${relay}|${k}']`);
    await lib("control|set_fan|percent|slider").waitFor();
    check("browser: the library offers a device's switches, sliders, knobs and charts, one relay each",
      (await lib('control|set_relay|on|"1"').count()) === 1 && (await lib('control|set_relay|on|"3"').count()) === 1 && (await lib("control|set_fan|percent|knob").count()) === 1
      && (await lib("control|set_buzzer|on").count()) === 1 && (await lib("chart|fan.rpm").count()) === 1);
    for (const k of ['control|set_relay|on|"2"', "control|set_fan|percent|slider", "control|set_fan|percent|knob", "control|set_buzzer|on", "control|set_dimmer|level|slider", "chart|fan.rpm"]) await lib(k).click();
    await wait(async () => (await page.locator(".benchhead [role=status]").textContent()) === "saved" && (await page.locator(".btile").count()) === 6);
    await page.goto(bench);
    const ctl = (k) => page.locator(`[data-control='${k}']`);
    const sw = ctl('set_relay|on|"2"').locator("[role=switch]");
    check("browser: a bench switch shows the device's state", await wait(async () => (await sw.getAttribute("aria-checked").catch(() => null)) === "false" && await sw.isEnabled()));
    await sw.click();
    check("browser: ...switches that relay and no other", await wait(async () => (await sw.getAttribute("aria-checked")) === "true") && JSON.stringify((await state()).relays) === '{"1":false,"2":true,"3":false}', JSON.stringify(await state()));
    await call("set_relay", { relay: "2", on: false }); // someone else, e.g. an AI agent
    check("browser: ...and follows a change made elsewhere", await wait(async () => (await sw.getAttribute("aria-checked")) === "false"));
    const slider = ctl("set_fan|percent").first(), knob = ctl("set_fan|percent").last();
    const num = slider.locator(".sp-num");
    await wait(async () => (await num.inputValue()) === "0");
    await num.fill("40"); await num.press("Enter");
    check("browser: a bench slider sets the value, and the knob of the same argument follows",
      await wait(async () => (await state()).fan_percent === 40 && (await knob.locator(".sp-num").inputValue()) === "40"), await knob.locator(".sp-num").inputValue());
    await num.fill("95"); await num.press("Enter");
    check("browser: a refused value shows the device's reason and goes back", await wait(async () => (await slider.textContent()).includes("limited to 90 %") && (await num.inputValue()) === "40"), await slider.textContent());
    await num.fill("5"); await num.press("Enter");
    check("browser: a value the device changed is shown as the device has it", await wait(async () => (await num.inputValue()) === "0" && !(await slider.textContent()).includes("limited")), await num.inputValue());
    // the device stops knowing its state (null in its telemetry): no old value stays, and it can still be set
    await num.fill("40"); await num.press("Enter");
    await wait(async () => (await state()).fan_percent === 40 && (await knob.locator(".sp-num").inputValue()) === "40");
    await call("set_sensor_fault", { on: true });
    const relayBtns = ctl('set_relay|on|"2"').locator("[aria-pressed]");
    check("browser: a value the device no longer knows is not shown or stepped from any more, and its switch becomes On and Off",
      await wait(async () => (await num.inputValue()) === "" && await slider.locator(".sp-step").last().isDisabled() && !(await sw.isVisible()) && await relayBtns.first().isVisible()), await num.inputValue());
    await relayBtns.first().click();
    check("browser: ...and still works", await wait(async () => (await state()).relays["2"] === true && (await relayBtns.first().getAttribute("aria-pressed")) === "true"));
    await call("set_sensor_fault", { on: false });
    check("browser: ...until the device knows again", await wait(async () => (await num.inputValue()) === "40" && await sw.isVisible() && (await sw.getAttribute("aria-checked")) === "true"), await num.inputValue());
    await call("set_relay", { relay: "2", on: false });
    const buzz = ctl("set_buzzer|on");
    check("browser: a state the device does not report gets an On and an Off button", (await buzz.locator("[aria-pressed]").allTextContents()).join() === "On,Off" && !(await buzz.locator("[role=switch]").isVisible()) && (await buzz.locator("[aria-pressed=true]").count()) === 0);
    await buzz.locator("[aria-pressed]", { hasText: "On" }).click();
    check("browser: ...and marks what was sent", await wait(async () => (await buzz.locator("[aria-pressed=true]").textContent().catch(() => "")) === "On") && (await state()).buzzer === true);
    // a value nobody knows: nothing to step from until one is set; steps count from the minimum
    const dim = ctl("set_dimmer|level"), dnum = dim.locator(".sp-num"), plus = dim.locator(".sp-step").last();
    check("browser: a slider without a known value shows none and cannot be stepped, and there is no knob for it",
      (await dnum.inputValue()) === "" && await plus.isDisabled() && (await dim.locator(".sp.unknown").count()) === 1 && (await state()).dimmer === 5);
    await dnum.fill("5"); await dnum.press("Enter");
    await wait(async () => await plus.isEnabled());
    await plus.click();
    check("browser: ...once set, it steps from there, on the device's grid (1, 3, 5, ...)", await wait(async () => (await state()).dimmer === 7 && (await dnum.inputValue()) === "7"), `${await dnum.inputValue()} ${(await dim.locator(".pmsg").textContent())}`);
    const chart = page.locator('[data-panel="chart"]');
    check("browser: a chart on the bench draws the channel", await wait(async () => (await chart.locator("polyline").count()) > 0) && (await chart.textContent()).includes("Fan speed [rpm]"));
    await chart.locator("select").selectOption("15");
    await page.reload();
    check("browser: the chart's time window is remembered", await wait(async () => (await chart.locator("select").inputValue().catch(() => "")) === "15"));
    if (process.env.BENCHLINK_SCREENSHOTS) await page.screenshot({ path: process.env.BENCHLINK_SCREENSHOTS + "/bench-controls.png", fullPage: true });
    // live (PROTOCOL.md 3.12): an open bench does not keep asking; it has one socket per device
    await page.waitForTimeout(2500);
    const asked = [];
    const onRequest = (r) => { if (/\/dashboard\/api\/(devices|device|telemetry)/.test(r.url())) asked.push(r.url().split("/api/")[1]); };
    page.on("request", onRequest);
    await call("set_relay", { relay: "2", on: true });
    const followed = await wait(async () => (await sw.getAttribute("aria-checked")) === "true", 3000);
    await page.waitForTimeout(6000);
    page.off("request", onRequest);
    check("browser: a bench stays current through its live socket, without polling", followed && asked.length <= 1, asked.join(" "));
    const readOnly = (on) => page.evaluate(async ([id, on]) => {
      const { csrf } = await (await fetch("/dashboard/api/me")).json();
      return (await fetch(`/dashboard/api/device/${id}/readonly`, { method: "POST", headers: { "Content-Type": "application/json", "X-CSRF-Token": csrf }, body: JSON.stringify({ read_only: on }) })).ok;
    }, [relay, on]);
    await readOnly(true);
    check("browser: read-only locks the controls of a bench", await wait(async () => await sw.isDisabled() && await num.isDisabled() && await buzz.locator("[aria-pressed]").first().isDisabled()));
    await readOnly(false);
    check("browser: ...and unlocks them again", await wait(async () => await sw.isEnabled() && await num.isEnabled()));
    page.once("dialog", (d) => d.accept());
    await page.locator("summary", { hasText: "Manage bench" }).click();
    await page.locator("button", { hasText: "Delete bench" }).click();
    await page.waitForURL(`${HUB}/app/benches`);
  }
  check("browser: no JavaScript errors", errors.length === 0, errors.join("; "));

  await browser.close();
  const failed = results.filter((r) => !r).length;
  console.log(`\n${results.length - failed}/${results.length} browser checks passed`);
  process.exit(failed ? 1 : 0);
})();
