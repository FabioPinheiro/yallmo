import { expect } from '@playwright/test';

// Real Mermaid, SVG selection and browser gestures; only authentication/RPC are synthetic.
export const id = letter => `sha256:${letter.repeat(64)}`;
export const flowchart = 'flowchart LR\n accTitle: Readiness flow\n accDescr: Prepare retries until ready, then go.\n A[Start] --> B{Ready?}\n B -->|Yes| C[Go]\n B -->|No| D[Prepare]\n D --> B';
const sequence = 'sequenceDiagram\n participant U as User\n participant A as Agent\n U->>A: Request\n A-->>U: Response';
export const fence = text => '```mermaid\n' + text + '\n```';
export const source = [
  '# Diagrams', fence(flowchart), fence(sequence), fence('not a valid diagram'),
  fence('flowchart LR\n A@{ img: "https://tracker.test/pixel" }'),
  '```mermaid\nflowchart LR\n X-->Y', // Still arriving: no closing fence.
].join('\n\n');
const messages = [
  { id: id('a'), role: 'user', content: 'Draw a small diagram' },
  { id: id('b'), parentId: id('a'), role: 'assistant', content: source },
].map(message => ({ agentId: 'assistant', timestamp: '2026-01-01T00:00:00Z', blobIds: [], ...message }));
const session = { id: 'mermaid-fixture', head: id('b'), agentIds: ['assistant'], messageCount: messages.length,
  info: { title: 'Mermaid fixture' }, revision: 1, meta: { revision: 0 } };

export async function setup(page, view) {
  const externalRequests = [];
  const stored = [...messages];
  const subscriptions = new Map();
  let currentSession = session;
  let send;
  page.on('request', request => {
    if (/^https?:/.test(request.url()) && new URL(request.url()).hostname !== '127.0.0.1') externalRequests.push(request.url());
  });
  await page.addInitScript(() => {
    window.diagramUrls = [];
    const create = URL.createObjectURL.bind(URL);
    URL.createObjectURL = blob => { const url = create(blob); window.diagramUrls.push(url); return url; };
  });
  await page.route('**/auth/session', route => route.fulfill({ json: { username: 'test' } }));
  await page.routeWebSocket('**/rpc', ws => {
    send = ws.send.bind(ws);
    ws.onMessage(raw => {
    const request = JSON.parse(String(raw));
    const reply = result => ws.send(JSON.stringify({ jsonrpc: '2.0', id: request.id, result }));
    switch (request.method) {
      case 'initialize': return reply({
        serverInstanceId: 'mermaid-test', identity: { id: 'test', role: 'operator', agentIds: ['web-user-test'] },
        methods: ['events.subscribe', 'events.unsubscribe', 'sessions.list', 'messages.read'],
        notifications: ['events.update'], maxBlobChunkBytes: 16384, configuredAgentIds: ['assistant'],
      });
      case 'sessions.list': return reply([currentSession]);
      case 'events.subscribe': {
        const subscriptionId = `sub-${request.id}`;
        subscriptions.set(subscriptionId, { scope: request.params.scope, nonce: request.params.nonce, sequence: 0 });
        return reply({
          subscriptionId, streamId: 'test', nonce: request.params.nonce, startSequence: 0,
          messages: request.params.scope.kind === 'inventory' ? [] : stored.map(({ content, ...header }) => header),
          sessions: [currentSession], pending: [], scope: request.params.scope,
        });
      }
      case 'events.unsubscribe': subscriptions.delete(request.params.subscriptionId); return reply({});
      case 'messages.read': {
        const { content, ...header } = stored.find(message => message.id === request.params.id);
        return reply({ header, offset: 0, text: content, total: content.length, eof: true });
      }
      default: throw new Error(`Unexpected RPC: ${request.method}`);
    }
    });
  });
  await page.setViewportSize({ width: 1200, height: 900 });
  await page.goto(`/#/${view}`);
  if (view === 'chat') {
    await page.locator('.conversation-list button').filter({ hasText: 'Mermaid fixture' }).click();
  } else {
    await page.getByRole('searchbox', { name: 'Search graph metadata (not message content)' }).fill(id('b'));
    await page.locator('.graph-search-results button').first().click();
  }
  const card = page.locator(view === 'chat' ? '.chat-main .message' : '.graph-message-sidebar .message').last();
  return {
    card, externalRequests,
    publish(message, confirmed = true) {
      if (confirmed) {
        stored.push(message);
        currentSession = { ...currentSession, head: message.id, messageCount: stored.length, revision: currentSession.revision + 1 };
      }
      const { content, ...header } = message;
      for (const [subscriptionId, subscription] of subscriptions) {
        if (subscription.scope.kind !== 'session') continue;
        send(JSON.stringify({ jsonrpc: '2.0', method: 'events.update', params: {
          subscriptionId, streamId: 'test', nonce: subscription.nonce, sequence: ++subscription.sequence,
          origin: { sessionId: session.id },
          change: { kind: confirmed ? 'confirmed' : 'pending', operationId: 'fixture-turn', messages: [header],
            ...(confirmed ? { sessions: [currentSession] } : {}) },
        } }));
      }
    }
  };
}

export async function openDiagram(page, card) {
  const preview = card.locator('figure iframe').first();
  await expect(preview).toHaveAttribute('data-ready', 'true');
  await preview.contentFrame().locator('text').filter({ hasText: /^Start$/ }).first().click();
  const viewer = page.getByRole('dialog', { name: 'Diagram fullscreen viewer' });
  await expect(viewer).toBeVisible();
  await expect(viewer.locator('iframe')).toHaveAttribute('data-ready', 'true');
  return viewer;
}

