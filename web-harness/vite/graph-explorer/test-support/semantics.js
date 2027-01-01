const MAX_EXCHANGE_MESSAGES = 8;

export function analyzeMessages(loaded, sessions) {
  // Merged snapshots guarantee lower parent IDs and nonempty tool identity fields.
  const messages = Object.values(loaded).sort((a, b) => a.id - b.id);
  const tips = new Set(sessions.map(({ tip }) => tip));
  const childCounts = new Map();
  const toolPairs = new Map();
  for (const message of messages) {
    const { parent, role, callId } = message;
    childCounts.set(parent, (childCounts.get(parent) ?? 0) + 1);
    if (role !== 'call' && role !== 'result') continue;

    const pair = toolPairs.get(callId) ?? {};
    // Deliberately stricter than branch-local matching: duplicates anywhere invalidate the ID.
    pair[role] = pair[role] === undefined ? message : null;
    toolPairs.set(callId, pair);
  }

  const chains = [];
  const chainById = new Map();
  for (const message of messages) {
    const { id, parent, role } = message;
    let chain = role !== 'user' && childCounts.get(parent) === 1 ? chainById.get(parent) : undefined;
    if (!chain) {
      chain = [];
      chains.push(chain);
    }
    chain.push(message);
    chainById.set(id, chain);
  }

  const partners = new Map();
  for (const { call, result } of toolPairs.values()) {
    if (!call || !result || call.id >= result.id || call.tool !== result.tool || call.workspace !== result.workspace) continue;
    if (chainById.get(call.id) !== chainById.get(result.id)) continue;
    partners.set(call.id, result.id);
    partners.set(result.id, call.id);
  }

  const exchanges = [];
  for (const chain of chains) {
    let start = 0;
    for (let end = 1; end <= chain.length; end++) {
      if (end < chain.length && !tips.has(chain[end - 1].id)) continue;

      // Split from the terminal end so loading older ancestors need not move existing cuts.
      for (let chunkEnd = end; chunkEnd > start;) {
        const chunkStart = Math.max(start, chunkEnd - MAX_EXCHANGE_MESSAGES);
        const first = chain[chunkStart];
        const handle = chain[chunkEnd - 1].id;
        exchanges.push({
          handle,
          parent: first.parent,
          tip: tips.has(handle),
          title: first.role === 'user' ? (first.sectionTitle ?? first.title) : `Continuation: ${first.title}`,
          messages: chain.slice(chunkStart, chunkEnd),
        });
        chunkEnd = chunkStart;
      }
      start = end;
    }
  }
  exchanges.sort((a, b) => a.handle - b.handle);
  return { exchanges, partners };
}
