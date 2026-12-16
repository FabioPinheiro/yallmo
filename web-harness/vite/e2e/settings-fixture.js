import { expect } from '@playwright/test';
import { mockVisualViewport } from './mobile-viewport.js';

// Synthetic RPC and capture only: no microphone, real session or transcription provider is used.
export async function setup(page, { width = 390, height = 640, live = true, multipleTranscribers = false, supported = true, batch = false } = {}) {
  const requests = [];
  await page.setViewportSize({ width, height });
  await mockVisualViewport(page);
  await page.route('**/streaming-bootstrap.js', route => route.fulfill({ contentType: 'text/javascript', body: `
    globalThis.yallmoLiveVoiceRecorder = {
      available: () => ${supported},
      start: callbacks => {
        window.captureStarts = (window.captureStarts ?? 0) + 1;
        queueMicrotask(() => callbacks.onStarted());
        return {
          stop: () => { window.captureStops = (window.captureStops ?? 0) + 1; queueMicrotask(() => callbacks.onComplete()); },
          cancel: () => { window.captureCancels = (window.captureCancels ?? 0) + 1; }
        };
      }
    };
  ` }));
  if (batch) await page.route('**/voice-bootstrap.js', route => route.fulfill({ contentType: 'text/javascript', body: `
    globalThis.yallmoVoiceRecorder = {
      available: () => true,
      start: callbacks => {
        window.batchStarts = (window.batchStarts ?? 0) + 1;
        queueMicrotask(() => callbacks.onStarted());
        return {
          stop: () => {},
          cancel: () => { window.batchCancels = (window.batchCancels ?? 0) + 1; }
        };
      }
    };
  ` }));
  await page.route('**/auth/session', route => route.fulfill({ json: { username: 'test' } }));
  await page.routeWebSocket('**/rpc', ws => {
    let nonce, sequence = 0;
    const recordingId = '00000000-0000-4000-8000-000000000001';
    const segmentId = '00000000-0000-4000-8000-000000000002';
    const update = value => ws.send(JSON.stringify({ jsonrpc: '2.0', method: 'audio.update', params: {
      recordingId, nonce, sequence: ++sequence, update: value,
    } }));
    ws.onMessage(raw => {
      const request = JSON.parse(String(raw));
      requests.push(request);
      const reply = result => ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id, result }));
      switch (request.method) {
        case 'initialize': return reply({
          serverInstanceId: 'mobile-toolbar-test',
          identity: { id: 'test', role: 'operator', agentIds: ['user-test', 'web-user-test'] },
          methods: ['turn.submit', 'events.subscribe', 'events.unsubscribe', 'sessions.list',
            ...(batch ? ['blobs.upload', 'agents.invoke'] : []),
            ...(live ? ['audio.start', 'audio.append', 'audio.finish', 'audio.cancel'] : [])],
          notifications: ['events.update', 'audio.update'], maxBlobChunkBytes: 16384,
          configuredAgentIds: ['assistant', 'alternate', ...(batch ? ['Transcriber-Gemma4'] : [])],
          streamingTranscribers: live ? [
            { agentId: 'transcriber', language: 'en', persistAudio: false },
            ...(multipleTranscribers ? [{ agentId: 'other-transcriber', language: 'pt-PT', persistAudio: false }] : []),
          ] : [],
        });
        case 'events.subscribe': return reply({
          subscriptionId: `sub-${request.id}`, streamId: 'test', nonce: request.params.nonce,
          startSequence: 0, messages: [], sessions: [], pending: [], scope: request.params.scope,
        });
        case 'sessions.list': return reply([]);
        case 'events.unsubscribe': return reply({});
        case 'audio.start':
          nonce = request.params.nonce;
          sequence = 0;
          reply({ recordingId });
          update({ Started: { model: 'synthetic' } });
          return;
        case 'audio.finish':
          reply({});
          update({ TextFinal: { segmentId, text: 'synthetic live transcript' } });
          update({ Completed: { transcript: 'synthetic live transcript', storage: { NotRequested: {} } } });
          return;
        case 'audio.cancel': return reply({});
        default: throw new Error(`Unexpected RPC: ${request.method}`);
      }
    });
  });
  await page.goto('/#/chat');
  await expect(page.locator('#configured-agent option')).toHaveCount(batch ? 4 : 3);
  if (live) await expect(page.locator('#live-dictation')).toBeVisible();
  await page.evaluate(() => {
    window.originalAgentPicker = document.querySelector('#configured-agent');
    window.originalLiveToggle = document.querySelector('#live-dictation');
  });
  return requests;
}

