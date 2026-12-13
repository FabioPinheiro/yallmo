import { Agent } from "node:https";

// Node 24.5+ honors the sandbox/operator's HTTPS_PROXY and NO_PROXY settings.
// This uses the normal egress policy; it cannot grant access to blocked domains.
const upstreamAgent = new Agent({proxyEnv: process.env, keepAlive: true});

// Local preview only. Never accept an upstream target from a browser request.
export const backendOrigin = "https://yallmo.fabiopinheiro.com";

export function allowedOrigin(request, requireOrigin = request.method !== "GET") {
  const { host, origin, "sec-fetch-site": site } = request.headers;
  if (typeof host !== "string" || !/^[a-zA-Z0-9.\-\[\]:]+$/.test(host)) return false;
  if (site !== undefined && !["same-origin", "same-site", "none"].includes(site)) return false;
  if (origin === undefined) return !requireOrigin;
  if (typeof origin !== "string") return false;
  try {
    const parsed = new URL(origin);
    // Reject opaque origins, userinfo, paths and other non-Origin header values.
    return parsed.origin !== "null" && parsed.origin === origin &&
      [new URL(`http://${host}`).origin, new URL(`https://${host}`).origin].includes(parsed.origin);
  } catch {
    return false;
  }
}

function forbidden(response) {
  response.writeHead(403, {
    "Content-Type": "text/plain",
    "Cache-Control": "no-store",
    Vary: "Origin, Sec-Fetch-Site",
  });
  response.end("Forbidden origin");
}

export function backendRequestGuard(request, response, next) {
  const path = (request.url ?? "").split("?")[0];
  if (!(path.startsWith("/auth/") || path === "/auth" || path === "/rpc")) return next();
  if (!allowedOrigin(request)) return forbidden(response);
  next();
}

export function backendGuardPlugin() {
  return {
    name: "portfolio-backend-origin-guard",
    apply: "serve",
    configureServer(server) {
      // Runs before Vite's HTTP proxy, so cross-origin mutations never reach upstream.
      server.middlewares.use(backendRequestGuard);
      server.httpServer?.once("close", () => upstreamAgent.destroy());
    },
  };
}

export function backendProxy(websocket = false) {
  return {
    target: backendOrigin,
    changeOrigin: true,
    secure: true,
    agent: upstreamAgent,
    ws: websocket,
    // Do not set a socket idle timeout on the persistent RPC connection.
    ...(websocket ? {} : { proxyTimeout: 15000 }),
    // Headers must be set before ClientRequest construction (including proxy-env agents).
    // Vite calls bypass before proxy.web/proxy.ws, so only admitted requests use them.
    headers: {Origin: backendOrigin},
    rewriteWsOrigin: false,
    bypass(request, response) {
      if (allowedOrigin(request, response === undefined || request.method !== "GET")) return;
      if (response) forbidden(response);
      else request.socket.end("HTTP/1.1 403 Forbidden\r\nConnection: close\r\nContent-Length: 0\r\n\r\n");
      // A string makes Vite stop proxying; the rejection response is already complete.
      return request.url;
    },
  };
}
