import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { AllowList, approvalsCommand } from '../src/allowlist.js';
import { Approver } from '../src/approval.js';
import { fakeUi } from './fakes.js';
import { tempDir } from './helpers.js';

const KEY = '0123456789abcdef';
const OTHER = 'fedcba9876543210';

function lists() {
  const file = path.join(tempDir(), 'sub', 'approvals.json');
  const now = () => new Date('2026-11-18T03:00:00.000Z');
  return {
    file,
    mine: new AllowList({ file, workspaceKey: KEY, root: '/work/proj', now }),
    other: new AllowList({ file, workspaceKey: OTHER, root: '/work/other', now }),
  };
}

test('L1 저장: 폴더·도구·명령 글자 그대로(앞뒤 공백 무시), 중복은 넣지 않음, 권한 600', () => {
  const { file, mine, other } = lists();
  assert.equal(mine.has('shell_exec', 'npm test'), false);
  assert.deepEqual(mine.add('shell_exec', '  npm test '), { added: true });
  assert.deepEqual(mine.add('shell_exec', 'npm test'), { added: false });
  assert.equal(mine.has('shell_exec', 'npm test'), true);
  assert.equal(mine.has('shell_exec', 'npm  test'), false);
  assert.equal(mine.has('file_write', 'npm test'), false);
  assert.equal(other.has('shell_exec', 'npm test'), false);
  assert.deepEqual(JSON.parse(fs.readFileSync(file, 'utf8')), { version: 1, rules: [
    { workspace_key: KEY, root: '/work/proj', tool: 'shell_exec', command: 'npm test', added_at: '2026-11-18T03:00:00.000Z' },
  ] });
  if (process.platform !== 'win32') assert.equal(fs.statSync(file).mode & 0o777, 0o600);
  assert.throws(() => mine.add('shell_exec', '  '), /빈 명령/);
});

test('L3 파일이 깨져 있으면 빈 목록으로 보고 덮어쓰지 않음, [w]는 이번만 승인', async () => {
  const { file, mine } = lists();
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, '{not json');
  assert.equal(mine.has('shell_exec', 'npm test'), false);
  assert.throws(() => mine.add('shell_exec', 'npm test'), /목록 파일을 읽을 수 없어/);

  const ui = fakeUi(['w']);
  const ap = new Approver({ mode: 'ask', ui, allowList: mine });
  assert.deepEqual(await ap.approve({ preview: ['$ npm test'], allow: { tool: 'shell_exec', command: 'npm test' } }),
    { approved: true, reason: 'user' });
  assert.ok(ui.log.some(([m, t]) => m === 'note' && t.startsWith('항상 허용 목록에 저장하지 못해 이번만 승인합니다')));
  assert.equal(fs.readFileSync(file, 'utf8'), '{not json');
});

test('L1 승인: 목록에 있으면 묻지 않음(always), [w]는 allow가 있을 때만, onAsk는 물을 때만 앞뒤로', async () => {
  const { mine } = lists();
  const asks = [];
  const ui = fakeUi(['w', 'w', 'n']);
  const ap = new Approver({ mode: 'ask', ui, allowList: mine });
  const allow = { tool: 'shell_exec', command: 'make build' };
  const onAsk = (a) => asks.push(a);

  assert.deepEqual(await ap.approve({ preview: ['x'], allow, onAsk }), { approved: true, reason: 'user' });
  assert.deepEqual(await ap.approve({ preview: ['x'], allow, onAsk }), { approved: true, reason: 'always' });
  assert.deepEqual(asks, [true, false]);
  assert.equal(ui.asked, 1);
  // allow가 없으면 w는 알 수 없는 답 → 다시 질문, n으로 거절
  assert.deepEqual(await ap.approve({ preview: ['x'], onAsk }), { approved: false, reason: 'user' });
  assert.equal(ui.asked, 3);
  assert.deepEqual(asks, [true, false, true, false]);
  assert.doesNotMatch(ui.log.filter(([m]) => m === 'ask').at(-1)[1], /\[w\]/);
});

test('L5 pa approvals: 목록·추가(금지 거절, 경고 표시)·삭제·모든 폴더', () => {
  const { mine, other } = lists();
  const run = (opts, list = mine) => {
    const lines = [];
    const code = approvalsCommand({ action: null, arg: null, all: false, ...opts },
      { allowList: list, shellKind: 'posix', out: (l) => lines.push(l) });
    return { code, lines };
  };
  assert.match(run({}).lines[0], /이 폴더에서 항상 허용한 명령이 없습니다/);
  assert.deepEqual(run({ action: 'add', arg: 'rm -rf /' }), { code: 1,
    lines: ['넣지 않았습니다: 실행하지 않는 명령입니다(루트·홈·시스템 폴더를 통째로 지우는 명령)'] });
  assert.deepEqual(run({ action: 'add', arg: 'rm -rf dist && npm run build' }), { code: 0, lines: [
    '이 폴더의 항상 허용 목록에 넣었습니다: rm -rf dist && npm run build', '  ⚠ 재귀 삭제(rm -r): dist'] });
  assert.deepEqual(run({ action: 'add', arg: 'npm test' }).code, 0);
  assert.deepEqual(run({ action: 'add', arg: 'npm test' }).lines, ['이미 목록에 있습니다: npm test']);
  run({ action: 'add', arg: 'cargo build' }, other);

  assert.deepEqual(run({}).lines, ['  1. rm -rf dist && npm run build  (2026-11-18)', '  2. npm test  (2026-11-18)',
    '\n빼기: pa approvals remove <번호>']);
  assert.deepEqual(run({ action: 'remove', arg: '1' }), { code: 0, lines: ['뺐습니다: rm -rf dist && npm run build'] });
  assert.deepEqual(run({ action: 'remove', arg: '5' }).code, 1);
  assert.deepEqual(run({ action: 'remove', arg: 'x' }).code, 1);
  assert.deepEqual(run({ all: true }).lines, ['/work/proj', '  - npm test  (2026-11-18)', '/work/other',
    '  - cargo build  (2026-11-18)']);
});
