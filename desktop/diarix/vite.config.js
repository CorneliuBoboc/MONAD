import { defineConfig } from "vite";

export default defineConfig({
  clearScreen: false,
  build: {
    target: "esnext",
  },
  server: {
    strictPort: true,
    port: 1420,
  },
});
