const ROLES = ['user', 'assistant', 'call', 'result'];
const HEADER_FIELDS = ['id', 'parent', 'role', 'timestamp'];
const TOOL_FIELDS = ['callId', 'tool', 'workspace'];
const EMPTY_LOADED_MESSAGES = Object.freeze(Object.create(null));

function validatedMessage(data) {
  const message = { ...data };
  const { id, parent, role, timestamp } = message;
  if (!Number.isSafeInteger(id) || id < 0) throw new RangeError('Invalid message id');
  // Every parent must be older, even when it is not loaded. This rules out cycles.
  if (!Number.isSafeInteger(parent) || parent < -1 || parent >= id) {
    throw new RangeError(`Invalid parent for message ${id}: expected -1 or an id below ${id}`);
  }
  if (!ROLES.includes(role)) throw new TypeError(`Invalid role for message ${id}`);
  if (!Number.isSafeInteger(timestamp) || timestamp < 0) throw new RangeError(`Invalid timestamp for message ${id}`);

  const textFields = ['title', 'preview'];
  if (role === 'call' || role === 'result') textFields.push(...TOOL_FIELDS);
  if (Object.hasOwn(message, 'responseId')) textFields.push('responseId');
  if (role === 'user' && Object.hasOwn(message, 'sectionTitle')) textFields.push('sectionTitle');
  for (const field of textFields) {
    if (typeof message[field] !== 'string' || !message[field].trim()) {
      throw new TypeError(`Invalid ${field} for message ${id}`);
    }
  }
  for (const field of Reflect.ownKeys(message)) {
    if (!HEADER_FIELDS.includes(field) && !textFields.includes(field)) {
      throw new TypeError(`Unexpected ${String(field)} for message ${id}`);
    }
  }
  return Object.freeze(message);
}

// Pass a prior returned snapshot as `loaded`. Known parent IDs need not be loaded yet.
export function mergeLoadedMessages(messages, loaded = EMPTY_LOADED_MESSAGES) {
  let next = loaded;
  for (const data of messages) {
    const message = validatedMessage(data);
    const existing = next[message.id];
    if (existing) {
      const fields = Object.keys(message);
      if (fields.length !== Object.keys(existing).length || fields.some((field) => message[field] !== existing[field])) {
        throw new Error(`Conflicting duplicate message ${message.id}`);
      }
    } else {
      if (next === loaded) next = Object.assign(Object.create(null), loaded);
      next[message.id] = message;
    }
  }
  return next === loaded ? loaded : Object.freeze(next);
}

// A child-to-parent edge may point at an unloaded message; a confirmed root has no edge.
export function parentRelationOf(message) {
  return message.parent === -1 ? null : Object.freeze({ type: 'parent', from: message.id, to: message.parent });
}

const startedAt = Date.UTC(2026, 2, 6, 9, 15);
const message = (id, parent, role, title, preview, details = {}) =>
  Object.freeze({ id, parent, role, title, preview, timestamp: startedAt + id * 12_000, ...details });
const tools = (callId, tool, responseId) => ({ callId, tool, workspace: 'web-client', ...(responseId ? { responseId } : {}) });

export const BUILD_PAGES = Object.freeze([
  Object.freeze([
    message(24, 23, 'assistant', 'The clean build passes', 'All packages built from a clean checkout. The fix is limited to the UI config.'),
    message(23, 22, 'result', 'All workspace packages built', 'The clean checkout finished pnpm build with exit code 0.', tools('clean-build', 'shell')),
    message(22, 21, 'call', 'Run the clean build', 'Install from the lockfile in a temporary checkout, then run pnpm build.', tools('clean-build', 'shell')),
    message(21, 12, 'user', 'Run a clean build', 'Verify the full build from a clean checkout before I merge.', { sectionTitle: 'Clean build' }),
    message(20, 15, 'assistant', 'Keep the generator unchanged', 'Moving the output would affect two consumers; the package config fix is smaller.'),
    message(19, 18, 'assistant', 'Add a UI build check after generation', 'The current typecheck skips the build config. Add the UI build step before bundling.'),
    message(18, 17, 'result', 'CI skips the UI build config', 'The quick check uses the base tsconfig; only the bundle job runs the UI build.', tools('ci-workflow', 'read_file')),
  ]),
  Object.freeze([
    message(17, 16, 'call', 'Read the CI workflow', 'Check the order of code generation, typechecking, and bundling.', tools('ci-workflow', 'read_file')),
    message(16, 12, 'user', 'Catch this earlier in CI', 'Would the config failure show up in the quick checks?', { sectionTitle: 'CI coverage' }),
    message(15, 14, 'result', 'Two packages share the generated routes', 'The generator writes to a shared directory used by the UI and the docs site.', tools('route-generator', 'read_file')),
    message(14, 13, 'call', 'Inspect the route generator', 'Read the generator entry point and find its consumers.', tools('route-generator', 'read_file')),
    message(13, 6, 'user', 'Check the generator instead', 'Could the generator put the routes where TypeScript already looks?', { sectionTitle: 'Generator option' }),
  ]),
  Object.freeze([
    message(12, 11, 'assistant', 'The UI package builds again', 'The build config now includes generated routes; the generator and lockfile are unchanged.'),
    message(11, 10, 'result', 'UI build passes', 'The UI build completed without TS6307.', tools('verify-ui', 'shell')),
    message(10, 9, 'call', 'Verify the UI build', 'Run pnpm --filter ui build with the amended config.', tools('verify-ui', 'shell')),
    message(9, 8, 'result', 'UI config updated', 'Added generated/routes.ts to the UI build config’s include list.', tools('include-routes', 'apply_patch')),
    message(8, 7, 'call', 'Patch the UI build config', 'Add the generated route file to tsconfig.build.json.', tools('include-routes', 'apply_patch')),
    message(7, 6, 'user', 'Patch the config', 'Keep generated output in place and fix the UI package only.', { sectionTitle: 'Config fix' }),
  ]),
  Object.freeze([
    message(6, 5, 'assistant', 'The build config omits generated routes', 'The UI imports generated/routes.ts, but its composite project does not include that file.'),
    message(5, 4, 'result', 'Only source files are included', 'The UI build config includes src/**/*.ts but leaves out the generated directory.', tools('ui-config', 'read_file')),
    message(4, 3, 'result', 'Build fails in the UI package', 'TS6307 names generated/routes.ts as a file missing from the project.', tools('reproduce', 'shell')),
    message(3, 2, 'call', 'Inspect the UI config', 'Read the UI build config and its include list.', tools('ui-config', 'read_file', 'diagnosis')),
    message(2, 1, 'call', 'Reproduce the failure', 'Run pnpm build from the workspace root.', tools('reproduce', 'shell', 'diagnosis')),
    message(1, 0, 'assistant', 'Check the failing package', 'I’ll reproduce the error and inspect the build config.', { responseId: 'diagnosis' }),
    message(0, -1, 'user', 'Fix the build', 'CI started failing at pnpm build after the TypeScript upgrade.', { sectionTitle: 'Build diagnosis' }),
  ]),
]);

export const BUILD_SESSIONS = Object.freeze([
  Object.freeze({ id: 'build-fix', title: 'Build fix', tip: 24 }),
  Object.freeze({ id: 'generator-option', title: 'Generator option', tip: 20 }),
  Object.freeze({ id: 'ci-check', title: 'CI coverage', tip: 19 }),
]);
