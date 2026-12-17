import { DiagramFailure } from "./mermaid-failure.js";

// Build-owned script text and its exact CSP hash; diagram content never supplies
// either. srcdoc inherits the app CSP, which authorizes these two build hashes.
export function sandboxDocument(script, body = "", styles = "") {
  if (!script || typeof script.source !== 'string' || /<\/script/i.test(script.source) || !/^sha256-[A-Za-z0-9+/]{43}=$/.test(script.hash)) {
    throw new DiagramFailure('runtime-invalid');
  }
  return `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src '${script.hash}'; style-src 'unsafe-inline'; img-src 'none'; font-src 'none'; connect-src 'none'; frame-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'"><meta name="referrer" content="no-referrer"><title>Diagram</title></head><body>${body}<style>${styles}</style><script>${script.source}</script></body></html>`;
}
