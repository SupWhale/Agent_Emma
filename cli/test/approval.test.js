import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { Approver, buildPreview } from '../src/approval.js';
import { ToolRunner } from '../src/tools/index.js';
import { fakeUi } from './fakes.js';
import { tempDir } from './helpers.js';

test('P6 ask: y 승인, n 거절, 시간 초과 거절, 알 수 없는 답은 다시 질문', async () => {
  const ui = fakeUi(['y', 'n', null, 'what', 'y']);
  const ap = new Approver({ mode: 'ask', ui });
  assert.deepEqual(await ap.approve({ preview: ['x'] }), { approved: true, reason: 'user' });
  assert.deepEqual(await ap.approve({ preview: ['x'] }), { approved: false, reason: 'user' });
  assert.deepEqual(await ap.approve({ preview: ['x'] }), { approved: false, reason: 'timeout' });
  assert.deepEqual(await ap.approve({ preview: ['x'] }), { approved: true, reason: 'user' });
  assert.equal(ui.asked, 5);
});

test('P6 [a]는 승인 후 auto로 전환, auto는 묻지 않음', async () => {
  const ui = fakeUi(['a']);
  const ap = new Approver({ mode: 'ask', ui });
  assert.equal((await ap.approve({ preview: ['x'] })).approved, true);
  assert.equal(ap.mode, 'auto');
  assert.deepEqual(await ap.approve({ preview: ['y'] }), { approved: true, reason: 'auto' });
  assert.equal(ui.asked, 1);
  assert.ok(ui.log.some(([m, arg]) => m === 'note' && arg === '(자동 허가)'));
  ap.toggle();
  assert.equal(ap.mode, 'ask');
  assert.deepEqual(ui.log.filter(([m]) => m === 'modeChanged').map(([, mode]) => mode), ['auto', 'ask']);
});

test('P6 질문 중 Shift+Tab으로 auto가 되면 그 건은 승인', async () => {
  let ap;
  const ui = fakeUi([() => {
    ap.toggle();
    return '';
  }]);
  ap = new Approver({ mode: 'ask', ui });
  assert.equal((await ap.approve({ preview: ['x'] })).approved, true);
});

test('P6 단발 실행(비대화형) ask 모드는 묻지 않고 거절', async () => {
  const ui = fakeUi(['y']);
  const ap = new Approver({ mode: 'ask', interactive: false, ui });
  assert.deepEqual(await ap.approve({ preview: ['x'] }), { approved: false, reason: 'non_interactive' });
  assert.equal(ui.asked, 0);
  ap.setMode('auto');
  assert.deepEqual(await ap.approve({ preview: ['x'] }), { approved: true, reason: 'auto' });
});

test('미리보기: file_edit diff, 일치 실패는 승인 전에 EDIT_MATCH_ERROR', () => {
  const root = tempDir();
  fs.writeFileSync(path.join(root, 'a.txt'), 'one\ntwo\nthree\n');
  const runner = new ToolRunner({ root, shell: null });
  const lines = buildPreview('file_edit', { path: 'a.txt', old_str: 'two', new_str: 'TWO' }, runner);
  assert.deepEqual(lines, ['a.txt  (2번째 줄 부근)', '- two', '+ TWO']);
  assert.throws(() => buildPreview('file_edit', { path: 'a.txt', old_str: 'zzz', new_str: '' }, runner),
    (e) => e.code === 'EDIT_MATCH_ERROR');
  const write = buildPreview('file_write', { path: 'new.txt', content: 'a\nb' }, runner);
  assert.equal(write[0], 'new.txt  (새 파일, 2줄)');
  assert.equal(buildPreview('shell_exec', { command: 'npm test' }, runner)[0], '$ npm test');
});
