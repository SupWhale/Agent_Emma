import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { workspaceKey } from '../src/platform.js';
import { findContinueChat, formatChatTable, formatHistory, pickChat, relativeTime } from '../src/resume.js';
import { fakeUi } from './fakes.js';
import { tempDir } from './helpers.js';

const NOW = new Date('2026-10-13T15:00:00+09:00');

test('P11 마지막 활동 시각 표기', () => {
  assert.equal(relativeTime('2026-10-13T14:59:40+09:00', NOW), '방금');
  assert.equal(relativeTime('2026-10-13T14:57:00+09:00', NOW), '3분 전');
  assert.equal(relativeTime('2026-10-13T09:00:00+09:00', NOW), '6시간 전');
  assert.match(relativeTime('2026-10-12T21:14:00+09:00', NOW), /^어제 \d\d:\d\d$/);
  assert.equal(relativeTime('2026-10-01T10:00:00+09:00', NOW).length, 5);   // MM/DD
  assert.equal(relativeTime('nope', NOW), '');
});

test('P11 대화 목록 표: 번호·시각·유형·제목, 긴 제목 자르기, 진행 중 표시, 제어 문자 제거', () => {
  const lines = formatChatTable([
    { chat_id: 42, title: 'README 고쳐줘', client_type: 'cli', workspace_name: 'my-project',
      updated_at: '2026-10-13T14:57:00+09:00', running: false },
    { chat_id: 7, title: `\u001b[31m${'긴 제목'.repeat(20)}`, client_type: 'web', workspace_name: null,
      updated_at: '2026-10-13T14:59:50+09:00', running: true },
  ], { now: NOW });
  assert.match(lines[0], /chat 42\s+3분 전\s+cli\s+README 고쳐줘 \(my-project\)$/);
  assert.match(lines[1], /chat 7 .*web .*…· 진행 중$|chat 7 .*web .*… · 진행 중$/);
  assert.ok(!lines[1].includes('\u001b'));
  const numbered = formatChatTable([{ chat_id: 1, title: 't', client_type: 'cli', updated_at: NOW.toISOString() }],
    { numbered: true, now: NOW });
  assert.match(numbered[0], /^\s+\[1\]/);
});

test('P12 이 폴더의 최근 cli 대화를 찾음 (없으면 null)', async () => {
  const calls = [];
  const session = { listChats: async (q) => { calls.push(q); return { items: q.workspaceKey === 'k1' ? [{ chat_id: 9 }] : [] }; } };
  assert.equal(await findContinueChat(session, 'k1'), 9);
  assert.equal(await findContinueChat(session, 'k2'), null);
  assert.deepEqual(calls[0], { clientType: 'cli', workspaceKey: 'k1', limit: 1 });
});

test('P13 목록에서 고르기: 번호 → chat_id, 잘못된 번호는 다시 질문, Enter는 새 대화', async () => {
  const items = [{ chat_id: 42, title: 'a', client_type: 'cli', updated_at: NOW.toISOString() },
    { chat_id: 7, title: 'b', client_type: 'web', updated_at: NOW.toISOString() }];
  assert.equal(await pickChat(fakeUi(['9', 'x', '2']), items, NOW), 7);
  assert.equal(await pickChat(fakeUi(['']), items, NOW), null);
  assert.equal(await pickChat(fakeUi([null]), items, NOW), null);
  const ui = fakeUi([]);
  assert.equal(await pickChat(ui, [], NOW), null);
  assert.ok(ui.log.some(([m, t]) => m === 'print' && /이어갈 대화가 없습니다/.test(t)));
});

test('P14 이전 대화 표시: 질문은 ›, 500자 자르기, 제어 문자 제거', () => {
  const lines = formatHistory([
    { role: 'user', text: '질문\n여러 줄' },
    { role: 'assistant', text: `\u001b[2J${'가'.repeat(600)}` },
  ]);
  assert.equal(lines[0], '  › 질문 여러 줄');
  assert.ok(lines[1].endsWith('…'));
  assert.equal(lines[1].length, 2 + 500 + 1);
  assert.ok(!lines[1].includes('\u001b'));
});

test('작업 폴더 키: 같은 폴더는 같고, 다른 폴더·호스트는 다른 16자리 16진수', () => {
  const a = tempDir();
  const b = tempDir();
  fs.mkdirSync(path.join(a, 'sub'));
  assert.match(workspaceKey(a), /^[0-9a-f]{16}$/);
  assert.equal(workspaceKey(a), workspaceKey(path.join(a, 'sub', '..')));
  assert.notEqual(workspaceKey(a), workspaceKey(b));
  assert.notEqual(workspaceKey(a, 'host-1'), workspaceKey(a, 'host-2'));
});
