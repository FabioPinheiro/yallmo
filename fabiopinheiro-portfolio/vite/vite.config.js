import { fileURLToPath, URL } from "node:url";
import { defineConfig } from "vite";
import { backendGuardPlugin, backendProxy } from "./backend-proxy.js";

// sbt compiles Scala; Vite consumes the linked output, never invoking sbt itself.
export default defineConfig(({ command }) => ({
  plugins: [backendGuardPlugin()],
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
    // Browser stays same-origin. The fixed upstream remains the user-selected HTTPS domain.
    proxy: {
      "/auth": backendProxy(),
      "/rpc": backendProxy(true),
    },
  },
}));
