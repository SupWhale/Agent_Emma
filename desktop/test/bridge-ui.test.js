import assert from 'node:assert/strict';
import { test } from 'node:test';
import { BridgeUi } from '../app/bridge-ui.js';

function setup() {
  const events = [];
  let flashed = 0;
  const ui = new BridgeUi({ emit: (e) => events.push(e), onApproval: () => { flashed++; } });
  return { ui, events, flashed: () => flashed };
}

// cli/src/approval.js의 질문 글 ([w]는 셸 명령이고 항상 허용 목록이 있을 때만)
const ASK = '승인할까요? [y] 승인 / [n] 거절 / [a] 지금부터 자동 허가 › ';
const ASK_KEEP = '승인할까요? [y] 승인 / [n] 거절 / [w] 이 폴더에서 이 명령 항상 승인 / [a] 지금부터 자동 허가 › ';

test('ui 메서드마다 화면 이벤트, 도구 줄은 요약과 펼칠 내용, 제어 문자는 뺌', () => {
  const { ui, events } = setup();
  ui.status('TOOL_RUNNING', 'shell_exec');
  ui.draft('d1', '안\x1b[31m녕');
  ui.toolStart('shell_exec', { command: 'npm test' });
  ui.toolDone('shell_exec', { command: 'npm test' }, '{"exit_code":1,"stdout":"","stderr":"x"}');
  ui.toolFailed('file_edit', { code: 'EDIT_MATCH_ERROR', message: 'old_str과 일치하는 부분이 없습니다' });
  ui.activity('ssh_exec', '{"host":"home","command":"uptime"}');
  ui.preview(['src/a.js  (2번째 줄 부근)', '- a', '+ b']);
  ui.modeChanged('auto');
  ui.note('(자동 허가)');
  ui.notice('끝났습니다');
  ui.processExited({ process_id: 'p1', exit_code: 0, elapsed_sec: 72, command: 'npm run build' });
  ui.error('[BUSY] 처리 중');
  ui.disconnected();

  assert.deepEqual(events.map((e) => e.type), ['status', 'draft', 'tool', 'tool', 'tool', 'tool', 'preview', 'mode', 'note',
    'note', 'note', 'error', 'connection']);
  assert.deepEqual(events[0], { type: 'status', state: 'TOOL_RUNNING', detail: 'shell_exec' });
  assert.equal(events[1].text, '안[31m녕');
  assert.deepEqual([events[2].phase, events[2].summary], ['start', 'npm test']);
  assert.match(events[2].detail, /"command": "npm test"/);
  assert.deepEqual([events[3].phase, events[3].summary], ['done', 'exit 1']);
  assert.deepEqual([events[4].phase, events[4].summary], ['failed', 'EDIT_MATCH_ERROR old_str과 일치하는 부분이 없습니다']);
  assert.deepEqual([events[5].phase, events[5].summary], ['server', 'home']);
  assert.deepEqual(events[6].lines, ['src/a.js  (2번째 줄 부근)', '- a', '+ b']);
  assert.equal(events[9].text, '끝났습니다');
  assert.equal(events[10].text, '⏹ 백그라운드 p1 끝남 · exit 0 · 1분 12초 · npm run build');
  assert.equal(events[10].ok, true);
  assert.deepEqual(events[12], { type: 'connection', connected: false });
});

test('ask: 카드를 띄우고 답을 기다림, [w]가 있을 때만 canKeep, 잘못된 답·끝난 카드는 무시', async () => {
  const { ui, events, flashed } = setup();
  const asking = ui.ask(ASK_KEEP, 60_000);
  const card = events.find((e) => e.type === 'approval');
  assert.equal(card.canKeep, true);
  assert.equal(card.timeoutMs, 60_000);
  assert.equal(flashed(), 1);
  assert.equal(ui.asking, true);
  assert.equal(ui.answer(card.id, 'x'), false);
  assert.equal(ui.answer(card.id, 'w'), true);
  assert.equal(await asking, 'w');
  assert.deepEqual(events.at(-1), { type: 'approval-done', id: card.id, result: 'w' });
  assert.equal(ui.answer(card.id, 'y'), false);
  assert.equal(ui.asking, false);

  const plain = ui.ask(ASK, 60_000);
  assert.equal(events.at(-1).canKeep, false);
  ui.answer(events.at(-1).id, 'n');
  assert.equal(await plain, 'n');
});

test('ask: 시간이 지나면 null, signal이 끊기면 null로 카드를 닫음, 창을 닫으면 모두 닫음', async () => {
  const { ui, events } = setup();
  assert.equal(await ui.ask(ASK, 20), null);
  assert.equal(events.at(-1).result, 'timeout');

  const ac = new AbortController();
  const asking = ui.ask(ASK, 60_000, ac.signal);
  ac.abort();
  assert.equal(await asking, null);
  assert.equal(events.at(-1).result, 'cancelled');

  const aborted = new AbortController();
  aborted.abort();
  assert.equal(await ui.ask(ASK, 60_000, aborted.signal), null);

  const a = ui.ask(ASK, 60_000);
  const b = ui.ask(ASK, 60_000);
  ui.cancelAll();
  assert.deepEqual(await Promise.all([a, b]), [null, null]);
  assert.equal(ui.asking, false);
});
