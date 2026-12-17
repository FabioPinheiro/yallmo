// Diagnostics are a fixed vocabulary, never raw exception messages or diagram
// source: Mermaid parse errors can contain private labels and source excerpts.
const reasons = new Set([
  'unsupported-source', 'runtime-load-failed', 'runtime-invalid', 'renderer-failed',
  'render-timeout', 'render-setup-failed', 'render-load-failed', 'render-protocol-failed',
  'svg-rejected', 'display-setup-failed', 'display-load-failed', 'display-timeout',
  'display-protocol-failed', 'cancelled',
]);

export class DiagramFailure extends Error {
  constructor(reason) {
    if (!reasons.has(reason)) throw new TypeError('Unknown diagram failure reason');
    super(reason);
    this.name = 'DiagramFailure';
    this.reason = reason;
  }
}

export function failureReason(error, fallback) {
  return error instanceof DiagramFailure && reasons.has(error.reason) ? error.reason : fallback;
}

export function reportDiagramFailure(window, error, fallback) {
  const reason = failureReason(error, fallback);
  // Log only a known code; never pass the error object, stack or custom messages.
  window.console.warn(`[Mermaid] ${reasons.has(reason) ? reason : 'renderer-failed'}`);
}
