import test from 'node:test';
import assert from 'node:assert/strict';
import { DiagramFailure, failureReason, reportDiagramFailure } from './mermaid-failure.js';

test('failure logging accepts only fixed reason codes, never raw errors/stacks/source', () => {
  const calls = [];
  const window = { console: { warn: (...args) => calls.push(args) } };
  reportDiagramFailure(window, Error('private labels'), 'renderer-failed');
  reportDiagramFailure(window, { reason: 'private labels' }, 'runtime-load-failed');
  reportDiagramFailure(window, new DiagramFailure('display-timeout'), 'renderer-failed');
  reportDiagramFailure(window, null, 'private labels');
  assert.deepEqual(calls, [
    ['[Mermaid] renderer-failed'], ['[Mermaid] runtime-load-failed'],
    ['[Mermaid] display-timeout'], ['[Mermaid] renderer-failed'],
  ]);
  assert.throws(() => new DiagramFailure('private labels'), /Unknown diagram failure reason/);
  assert.equal(failureReason(Error('private labels'), 'svg-rejected'), 'svg-rejected');
});
