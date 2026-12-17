// Builds the dashboard app into ../public/app, which the Worker serves under /app (wrangler.jsonc:
// "assets", and "build" runs this before `wrangler dev` and `wrangler deploy`).
import { defineConfig, type Plugin } from "vite";
// The panel library (power supply controls, sliders, knobs, pictures, values) is shared with the
// classic pages: one source, worker/src/panels.ts, offered to the app as "virtual:panels".
import { PANELS_CSS, PANELS_JS } from "../src/panels";

const panels: Plugin = {
  name: "benchlink-panels",
  resolveId: (id) => (id === "virtual:panels" ? "\0virtual:panels" : undefined),
  load: (id) =>
    id === "\0virtual:panels"
      ? `${PANELS_JS}\nconst css = ${JSON.stringify(PANELS_CSS)};\nexport function injectPanelCss() { if (document.getElementById("blp-css")) return; const s = document.createElement("style"); s.id = "blp-css"; s.textContent = css; document.head.append(s); }\nexport default BLP;\n`
      : undefined,
};

export default defineConfig({
  base: "/app/",
  plugins: [panels],
  build: { outDir: "../public/app", emptyOutDir: true, target: "es2022", sourcemap: false },
  // Preact's JSX runtime, without a plugin
  oxc: { jsx: { runtime: "automatic", importSource: "preact" } },
  server: { proxy: { "/dashboard": "http://localhost:8787", "/login": "http://localhost:8787" } },
});
