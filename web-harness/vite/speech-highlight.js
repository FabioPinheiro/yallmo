// SpeechText strips Markdown and SpeechSegments uses UTF-16 offsets, as do DOM ranges.
// Ignore layout whitespace, but retain the original text nodes (including inline links).
function locateSentences(host, sentences) {
  const walker = document.createTreeWalker(host, NodeFilter.SHOW_TEXT);
  const runs = [];
  let text = "";
  for (let node = walker.nextNode(); node; node = walker.nextNode()) {
    // These are announced, not read. Never match later prose inside code or a table.
    if (node.parentElement.closest("pre code, table, .mermaid-diagram, .mermaid-diagram-error")) continue;
    for (const match of node.data.matchAll(/\S+/g)) {
      runs.push({ node, offset: match.index, start: text.length });
      text += match[0];
    }
  }

  // Walk forwards once so identical sentences have distinct positions, even on replay/skip.
  let cursor = 0;
  let run = 0;
  function point(index) {
    while (run + 1 < runs.length && runs[run + 1].start <= index) run++;
    const { node, offset, start } = runs[run];
    return { node, offset: offset + index - start };
  }
  return sentences.map(sentence => {
    let spoken = sentence.replace(/\s+/g, "");
    let start = text.indexOf(spoken, cursor);
    // SpeechText may add a period before a block announcement.
    if (start < 0 && spoken.endsWith(".") && spoken.length > 1 && text.startsWith(spoken.slice(0, -1), cursor)) {
      spoken = spoken.slice(0, -1);
      start = cursor;
    }
    if (start < 0 || !spoken) return null;
    cursor = start + spoken.length;
    return { first: point(start), last: point(cursor - 1) };
  });
}

// Own only this card's registration. A late unmount must not clear a newer read.
export function speechHighlight(host, sentences) {
  if (!globalThis.CSS?.highlights || !globalThis.Highlight) return () => {};
  const name = "spoken-sentence";
  const highlight = new Highlight();
  let locations;
  return index => {
    if (CSS.highlights.get(name) === highlight) CSS.highlights.delete(name);
    highlight.clear();
    if (index < 0) return;
    locations ??= locateSentences(host, sentences);
    const location = locations[index];
    if (!location) return;
    const { first, last } = location;
    const range = new Range();
    range.setStart(first.node, first.offset);
    range.setEnd(last.node, last.offset + 1);
    highlight.add(range);
    CSS.highlights.set(name, highlight);
  };
}
