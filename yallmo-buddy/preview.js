(() => {
  'use strict';
  // The standalone preview has no bundler; older browsers load commands from the CDN.
  if (!('commandForElement' in HTMLButtonElement.prototype)) {
    import('https://esm.run/invokers-polyfill');
  }
  const $ = id => document.getElementById(id);
  const samples = [
    { title: 'Project note', text: 'Let’s keep the first version simple. Hold Fn to record, release it to stop, and the words appear right where I’m working.', time: 'Sample · 10:42', language: 'EN', duration: '12.4s' },
    { title: 'Portuguese note', text: 'Podemos testar a ligação ao motor local e confirmar que o texto aparece no sítio certo.', time: 'Sample · 10:35', language: 'PT-PT', duration: '8.1s' },
    { title: 'A quick reminder', text: 'Remember to start the sherpa container before testing the connection.', time: 'Sample · 10:20', language: 'EN', duration: '5.3s' }
  ];
  let entries = [], selected = null, socket = null;
  const log = value => { $('diagnostics').textContent = `${new Date().toLocaleTimeString()}  ${value}\n` + ($('diagnostics').textContent === 'No checks yet.' ? '' : $('diagnostics').textContent); };
  const status = (label, kind = '') => { $('connection-status').textContent = label; $('connection-dot').className = `dot ${kind}`; };
  function show(index) {
    selected = index;
    $('workspace').classList.toggle('selected', index === null);
    const entry = index === null ? null : entries[index];
    $('transcript').textContent = entry?.text || 'Your words will appear here as you speak.';
    $('transcript').classList.toggle('empty', !entry);
    $('card-title').textContent = entry ? 'Sample transcript · not a recording' : '◉  Ready when you are';
    $('card-meta').textContent = entry ? `${entry.language} · ${entry.duration}` : '30 SECOND LIMIT';
    $('copy').hidden = !entry;
    render();
  }
  function render() {
    const list = $('history'); list.replaceChildren(); $('count').textContent = entries.length;
    const query = $('search').value.toLowerCase();
    entries.forEach((entry, index) => {
      if (!entry.text.toLowerCase().includes(query)) return;
      const button = document.createElement('button'); button.className = `history-item${selected === index ? ' active' : ''}`;
      button.setAttribute('aria-label', entry.title); button.setAttribute('aria-pressed', String(selected === index));
      const text = document.createElement('p'); text.textContent = entry.text;
      const meta = document.createElement('small');
      const date = document.createElement('span'); date.textContent = entry.time;
      const language = document.createElement('span'); language.textContent = entry.language;
      meta.append(date, language); button.append(text, meta); button.onclick = () => show(index); list.append(button);
    });
    if (!list.childElementCount) { const empty = document.createElement('p'); empty.className = 'history-empty'; empty.textContent = entries.length ? 'No matching sample transcripts.' : 'No transcripts yet. Load sample history below to explore the layout.'; list.append(empty); }
  }
  function endpoint() {
    const url = new URL($('endpoint').value.trim());
    if (!['ws:', 'wss:'].includes(url.protocol) || url.pathname !== '/stream' || url.search || url.hash || url.username || url.password
      || (url.protocol === 'ws:' && !['localhost', '127.0.0.1', '[::1]'].includes(url.hostname))) throw Error('invalid');
    return url.href;
  }
  $('workspace').onclick = () => show(null);
  $('search').oninput = render;
  $('samples').onclick = () => { entries = samples; $('notice').textContent = 'Sample history loaded for layout testing. These are not real recordings.'; show(0); };
  $('copy').onclick = async () => { try { await navigator.clipboard.writeText(entries[selected].text); $('notice').textContent = 'Sample text copied.'; } catch { $('notice').textContent = 'Clipboard access is unavailable in this browser context.'; } };
  $('save').onclick = event => { try { $('endpoint-label').textContent = endpoint(); status('Not checked'); } catch { event.preventDefault(); $('notice').textContent = 'Use a loopback ws:// or encrypted wss:// URL ending in /stream, without credentials or query parameters.'; $('endpoint').setCustomValidity('Invalid engine endpoint'); $('endpoint').reportValidity(); } };
  $('endpoint').oninput = () => $('endpoint').setCustomValidity('');
  $('test').onclick = () => {
    let url;
    try { url = endpoint(); } catch { $('notice').textContent = 'Set a valid engine endpoint in Connection settings.'; return; }
    const selectedLanguage = $('language').value;
    $('test').disabled = true; $('language').disabled = true; $('settings-button').disabled = true; status('Checking…'); log('WebSocket probe started; no microphone');
    let finished = false, ready = false;
    const finish = (label, kind, notice) => {
      if (finished) return; finished = true; clearTimeout(timer); socket?.close(); socket = null;
      $('test').disabled = false; $('language').disabled = false; $('settings-button').disabled = false; status(label, kind); $('notice').textContent = notice; log(label);
    };
    const timer = setTimeout(() => finish('Timed out', 'failed', 'The engine did not finish the probe. Check the container and endpoint.'), 12000);
    try {
      socket = new WebSocket(url);
      socket.onopen = () => socket.send(JSON.stringify({ type: 'start', version: 1, config: { language: selectedLanguage, format: 'pcm16le-mono-16000' } }));
      socket.onmessage = ({ data }) => {
        try {
          if (typeof data !== 'string' || data.length > 65536) throw Error('protocol');
          const message = JSON.parse(data);
          if (message.type === 'error') {
            const code = ['Busy', 'Authentication', 'InvalidConfig', 'Timeout', 'Limit', 'Inference'].includes(message.code) ? message.code : 'Rejected';
            finish(code, 'failed', code === 'Authentication' ? 'Use the native app for a bearer-authenticated engine. Browser WebSockets cannot set its Authorization header.' : `Engine rejected the probe: ${code}.`);
          } else if (message.type === 'ready' && !ready) {
            if (message.version !== 1 || message.format !== 'pcm16le-mono-16000' || message.language !== selectedLanguage) throw Error('protocol');
            ready = true; socket.send(JSON.stringify({ type: 'finish' }));
          } else if (message.type === 'completed' && ready) finish('Protocol verified', 'ready', 'Real WebSocket Ready and Completed received. No audio was captured, saved or typed.');
          else if (!ready || !['partial', 'final'].includes(message.type)) throw Error('protocol');
        } catch { finish('Protocol error', 'failed', 'The endpoint did not speak the expected sherpa streaming protocol.'); }
      };
      socket.onerror = () => finish('Cannot connect', 'failed', 'Start the sherpa container and check its port. Browser local-network permissions may also block this preview.');
      socket.onclose = () => finish('Disconnected', 'failed', 'The connection closed without explicit completion.');
    } catch { finish('Cannot connect', 'failed', 'The browser could not open this endpoint. The native app uses its own WebSocket connection.'); }
  };
  window.addEventListener('beforeunload', () => socket?.close());
  render();
})();
