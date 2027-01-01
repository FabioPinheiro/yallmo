// A section is a complete synthetic group of 1–4 messages. `parent` names the
// group containing its first message's parent (-1 means a confirmed root).
// Handles, row indices and atlas groups are immutable within a fixture load.
const section = (handle, parent, messages, tip, recency, labelGroup = handle) =>
  Object.freeze({ handle, parent, messages, tip, recency, labelGroup });

export const LISBON_PAGES = Object.freeze([
  Object.freeze([section(4, 3, 4, true, 10), section(7, 6, 2, true, 9), section(10, 9, 2, true, 8)]),
  Object.freeze([section(3, 2, 3, false, 7), section(6, 5, 3, false, 6), section(9, 8, 3, false, 5)]),
  Object.freeze([section(2, 1, 3, false, 4), section(8, 2, 3, false, 3), section(5, 1, 3, false, 2)]),
  Object.freeze([section(1, 0, 3, false, 1), section(0, -1, 3, false, 0)]),
]);
export const FULL_LISBON = Object.freeze(LISBON_PAGES.flat());

// 256 sections / 1,024 messages. Two side histories start at older main-lane
// forks. Interleaved recency brings all three tips into the newest page.
export function createLongHistoryPages() {
  const records = Array.from({ length: 256 }, (_, handle) => {
    const branch = handle < 160 ? 0 : handle < 208 ? 1 : 2;
    const parent = handle === 160 ? 40 : handle === 208 ? 100 : handle - 1;
    const progress = branch === 0 ? handle - 112 : branch === 1 ? handle - 160 : handle - 208;
    const tip = handle === 159 || handle === 207 || handle === 255;
    return section(handle, parent, 4, tip, (progress + 112) * 3 + 2 - branch, 11 + branch);
  });
  records.sort((a, b) => b.recency - a.recency);
  return Array.from({ length: records.length / 16 }, (_, page) => records.slice(page * 16, (page + 1) * 16));
}
