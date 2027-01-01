import { DELTA_CAPACITY, SECTION_CAPACITY } from '../engine.js';

// Benchmark/test input only. Each block contains a trunk and a three-section
// side branch whose fork is older than either child. Handles are dense in
// arrival order, and all four messages in a section share one layout record.
export function createSyntheticHistory(messages) {
  const sections = messages / 4;
  if (!Number.isInteger(sections) || sections < 1 || sections > SECTION_CAPACITY) {
    throw new RangeError('Synthetic history requires 4 to 100,000 messages in sections of four');
  }
  const pages = [];
  for (let handle = 0; handle < sections; handle++) {
    if (handle % DELTA_CAPACITY === 0) pages.push([]);
    const offset = handle % 16;
    const parent = handle + (offset === 11 ? 4 : 1);
    pages.at(-1).push({
      handle, parent: parent < sections ? parent : -1, messages: 4,
      tip: offset === 12 || handle === 0, recency: sections - handle, labelGroup: 11 + handle % 3,
    });
  }
  return pages;
}
