import { available } from './voice-recorder.js';
export { available };

// User gesture owns context activation/permission. RPC admission acknowledgements return worklet credits.
export function start(env, moduleUrl, callbacks) {
  let live = true, stopping = false, context, stream, source, node, mute;
  let chain = Promise.resolve();
  let pending = 0;
  const timers = new Set();
  const later = (ms, action) => {
    const id = env.setTimeout(() => { timers.delete(id); if (live) action(); }, ms);
    timers.add(id); return id;
  };
  const tracks = () => {
    for (const track of stream?.getTracks() || []) {
      track.removeEventListener('ended', failed);
      try { track.stop(); } catch {}
    }
  };
  const cleanup = () => {
    tracks();
    for (const id of timers) env.clearTimeout(id);
    timers.clear();
    env.removeEventListener?.('pagehide', failed);
    env.document?.removeEventListener('freeze', failed);
    if (node) { node.port.onmessage = null; node.onprocessorerror = null; node.port.close(); }
    try { source?.disconnect(); node?.disconnect(); mute?.disconnect(); } catch {}
    if (context) {
      context.onstatechange = null;
      try { Promise.resolve(context.close()).catch(() => {}); } catch {}
    }
  };
  const cancel = () => { if (live) { live = false; cleanup(); } };
  const failed = () => { if (live) { cancel(); callbacks.onError('Live microphone or admission failed; no audio was replayed.'); } };
  const stop = () => {
    if (!live || stopping) return;
    stopping = true;
    // Stop the hardware now, not after network finalization or storage.
    tracks();
    if (node) { later(4500, failed); node.port.postMessage('stop'); }
    else cancel();
  };
  try {
    if (!available(env)) throw new Error('Unsupported capture');
    env.addEventListener?.('pagehide', failed);
    env.document?.addEventListener('freeze', failed);
    context = new env.AudioContext();
    const resumed = context.resume();
    const permission = env.navigator.mediaDevices.getUserMedia({ audio: true }).then(value => {
      if (!live) { for (const track of value.getTracks()) track.stop(); return; }
      stream = value;
      for (const track of value.getTracks()) track.addEventListener('ended', failed);
    });
    const setup = later(20000, failed);
    Promise.all([resumed, permission, context.audioWorklet.addModule(moduleUrl)]).then(() => {
      if (!live) return;
      if (!stream || context.state !== 'running' || stream.getTracks().some(track => track.readyState === 'ended')) { failed(); return; }
      source = context.createMediaStreamSource(stream);
      node = new env.AudioWorkletNode(context, 'streaming-capture', { numberOfInputs: 1, numberOfOutputs: 1,
        outputChannelCount: [1], channelCountMode: 'max' });
      mute = context.createGain(); mute.gain.value = 0;
      context.onstatechange = () => { if (live && !stopping && context.state !== 'running') failed(); };
      node.onprocessorerror = failed;
      node.port.onmessage = ({ data }) => {
        if (!live) return;
        if (data.type === 'started') {
          env.clearTimeout(setup); timers.delete(setup);
          later(30000, stop); callbacks.onStarted();
        } else if (data.type === 'chunk') {
          if (!(data.buffer instanceof ArrayBuffer) || data.buffer.byteLength < 2 ||
              data.buffer.byteLength > 3200 || data.buffer.byteLength % 2 || ++pending > 10) { failed(); return; }
          chain = chain.then(() => live ? callbacks.onChunk(new Uint8Array(data.buffer)) : undefined).then(() => {
            pending--; if (live) node.port.postMessage('ack');
          });
          chain.catch(failed);
        } else if (data.type === 'complete') {
          stopping = true;
          cleanup();
          // Completion follows every chunk's admission; cancellation never sends Finish.
          chain.then(() => { if (live) { live = false; callbacks.onComplete(); } }).catch(failed);
        } else failed();
      };
      source.connect(node); node.connect(mute); mute.connect(context.destination);
    }).catch(failed);
  } catch { failed(); }
  return { stop, cancel };
}
