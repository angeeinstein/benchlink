// Real-browser checks of the dashboard forms (Chromium via Playwright).
// Needs the local Worker (wrangler dev) and the fake GitHub from e2e.py (started by browser_check.py).
const { chromium } = require("playwright");
const HUB = process.env.BENCHLINK_HUB || "http://localhost:8787";

(async () => {
  const browser = await chromium.launch();
  const page = await browser.newPage();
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

  const id = "browser-" + Date.now().toString(36);
  await page.fill("input[type=text][name=device_id]", id);
  await page.click("text=Add device and create key");
  await page.waitForLoadState();
  const body = await page.textContent("body");
  check("browser: add device form is accepted", !body.includes("cross-origin request refused") && (await page.isVisible(".key")), body.slice(0, 120).replace(/\s+/g, " "));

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
  check("browser: no JavaScript errors", errors.length === 0, errors.join("; "));

  await browser.close();
  const failed = results.filter((r) => !r).length;
  console.log(`\n${results.length - failed}/${results.length} browser checks passed`);
  process.exit(failed ? 1 : 0);
})();
