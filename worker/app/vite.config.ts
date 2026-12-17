// Builds the dashboard app into ../public/app, which the Worker serves under /app (wrangler.jsonc:
// "assets", and "build" runs this before `wrangler dev` and `wrangler deploy`).
import { defineConfig } from "vite";

export default defineConfig({
  base: "/app/",
  build: { outDir: "../public/app", emptyOutDir: true, target: "es2022", sourcemap: false },
  // Preact's JSX runtime, without a plugin
  oxc: { jsx: { runtime: "automatic", importSource: "preact" } },
  server: { proxy: { "/dashboard": "http://localhost:8787", "/login": "http://localhost:8787" } },
});
