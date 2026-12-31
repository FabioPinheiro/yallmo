import { MAX_WASM_BYTES } from './blood-ui/wasm-contract.js';

const activeMounts = new WeakMap();
const STARTUP_TIMEOUT_MS = 8000;

function mount(container, wasm, onError, onQuit) {
  let stopped = false;
  let teardown;
  let startupTimer;
  let observer;
  let bytes;
  const stop = () => {
    if (stopped) return;
    stopped = true;
    clearTimeout(startupTimer);
    observer?.disconnect();
    window.removeEventListener('pagehide', stop);
    if (activeMounts.get(container) === stop) activeMounts.delete(container);
    bytes = null;
    teardown?.();
    teardown = null;
  };
  const fail = error => {
    if (stopped) return;
    stop();
    if (typeof onError === 'function') onError((error?.message || 'Blood UI could not start').slice(0, 512));
  };

  try {
    if (!(container instanceof HTMLElement) || !container.isConnected) {
      throw new Error('Blood UI requires an attached HTML container');
    }
    activeMounts.get(container)?.();
    activeMounts.set(container, stop);
    if (!(wasm instanceof Uint8Array) || wasm.byteLength < 8 || wasm.byteLength > MAX_WASM_BYTES) {
      throw new Error('Blood UI requires a Wasm artifact of at most 8 MiB');
    }
    bytes = new Uint8Array(wasm); // Own just the supplied view; never detach the caller's bytes.
    window.addEventListener('pagehide', stop, { once: true });
    observer = new MutationObserver(() => { if (!container.isConnected) stop(); });
    observer.observe(container.ownerDocument, { childList: true, subtree: true });
    startupTimer = setTimeout(() => fail(new Error('Blood UI startup timed out')), STARTUP_TIMEOUT_MS);
    import('./blood-ui/mount-surface.js').then(({ mountSurface }) => {
      if (stopped) return;
      if (!container.isConnected) { stop(); return; }
      teardown = mountSurface(container, bytes, () => clearTimeout(startupTimer), fail, () => {
        stop();
        onQuit?.();
      });
      bytes = null;
    }).catch(fail);
  } catch (error) {
    queueMicrotask(() => fail(error));
  }
  return { stop };
}

window.YallmoBloodUI = Object.freeze({ mount });
