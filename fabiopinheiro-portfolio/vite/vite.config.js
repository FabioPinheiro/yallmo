import { fileURLToPath, URL } from "node:url";
import { defineConfig } from "vite";

// sbt compiles Scala; Vite consumes the linked output, never invoking sbt itself.
export default defineConfig(({ command }) => ({
  cacheDir: fileURLToPath(new URL("../target/vite/cache", import.meta.url)),
  resolve: {
    alias: {
      "@website-app": fileURLToPath(
        new URL(`../target/scalajs-${command === "serve" ? "dev" : "prod"}/main.js`, import.meta.url),
      ),
    },
  },
  build: {
    outDir: fileURLToPath(new URL("./dist", import.meta.url)),
    emptyOutDir: true,
  },
  server: {
    // host: "127.0.0.1",
    host: true, // Listens on all addresses, including the Docker network
    port: 5173,
    strictPort: true,
    fs: { allow: [fileURLToPath(new URL("..", import.meta.url))] },
    // Preserve browser Host/Origin so Yallmo's same-origin checks still apply.
    proxy: {
      "/auth": { target: "http://127.0.0.1:8080", changeOrigin: false },
      "/rpc": {
        target: "ws://127.0.0.1:8080",
        ws: true,
        changeOrigin: false,
        rewriteWsOrigin: false,
      },
    },
  },
}));
