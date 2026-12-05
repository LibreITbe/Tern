import { defineConfig } from "vite";
import { svelte } from "@sveltejs/vite-plugin-svelte";

// Tauri expects a fixed port and must see Rust-side errors in the terminal.
export default defineConfig({
  plugins: [svelte()],
  clearScreen: false,
  server: {
    port: 5173,
    strictPort: true,
    watch: { ignored: ["**/src-tauri/**"] },
  },
  // Scan both pages for dependencies at start: found only when the PDF viewer first
  // opened, pdf.js was re-bundled under a new version tag and the viewer's import of the
  // old one got "504 Outdated Optimize Dep" (an empty viewer window in dev builds).
  optimizeDeps: { entries: ["index.html", "pdf.html"] },
  envPrefix: ["VITE_", "TAURI_ENV_"],
  build: {
    target: process.env.TAURI_ENV_PLATFORM === "windows" ? "chrome105" : "safari13",
    minify: !process.env.TAURI_ENV_DEBUG,
    sourcemap: !!process.env.TAURI_ENV_DEBUG,
    // The app, and the PDF viewer page (its own window, no commands; pdf.rs).
    rollupOptions: { input: { main: "index.html", pdf: "pdf.html" } },
  },
});
