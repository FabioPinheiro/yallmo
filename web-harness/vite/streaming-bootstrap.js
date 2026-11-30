import moduleUrl from './streaming-capture-worklet.js?worker&url';
import { available, start } from './streaming-recorder.js';
globalThis.yallmoLiveVoiceRecorder = {
  available: () => available(window),
  start: callbacks => start(window, moduleUrl, callbacks)
};
