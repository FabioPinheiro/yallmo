import { BoundedResampler, MAX_SAMPLES } from './audio-core.js';

// Same stateful anti-aliased DSP as batch capture, but only one 100 ms chunk plus filter history is retained.
class StreamingCapture extends AudioWorkletProcessor {
  constructor() {
    super();
    this.closed = false;
    this.started = false;
    this.pending = 0;
    this.chunk = new ArrayBuffer(3200);
    this.view = new DataView(this.chunk);
    this.count = 0;
    this.resampler = new BoundedResampler(sampleRate, MAX_SAMPLES, value => {
      this.view.setInt16(this.count++ * 2, value, true);
      if (this.count === 1600) this.emit();
    });
    this.port.onmessage = ({ data }) => {
      if (data === 'ack') this.pending--;
      if (data === 'stop') this.finish();
      if (data === 'cancel') this.closed = true;
    };
  }
  emit() {
    if (!this.count) return;
    if (++this.pending > 10) throw new Error('Audio consumer stalled');
    const buffer = this.chunk.slice(0, this.count * 2);
    this.port.postMessage({ type: 'chunk', buffer }, [buffer]);
    this.count = 0;
  }
  finish() {
    if (this.closed) return;
    try {
      this.resampler.finish();
      this.emit();
      this.closed = true;
      this.port.postMessage({ type: 'complete' });
    } catch { this.fail(); }
  }
  fail() { this.closed = true; this.port.postMessage({ type: 'error' }); }
  process(inputs, outputs) {
    for (const output of outputs) for (const channel of output) channel.fill(0);
    if (this.closed) return false;
    try {
      const channels = inputs[0];
      if (channels?.length && channels[0].length) {
        this.resampler.push(channels);
        if (!this.started) { this.started = true; this.port.postMessage({ type: 'started' }); }
        if (this.resampler.finished) this.finish();
      }
    } catch { this.fail(); }
    return !this.closed;
  }
}
registerProcessor('streaming-capture', StreamingCapture);
