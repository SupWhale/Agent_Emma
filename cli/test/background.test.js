import assert from 'node:assert/strict';
import { test } from 'node:test';
import { isWindows, resolveShell } from '../src/platform.js';
import { MAX_RUNNING } from '../src/tools/processes.js';
import { ToolRunner } from '../src/tools/index.js';
import { rejectsWithCode, tempDir } from './helpers.js';

/** 백그라운드 명령 (docs/design/background-schedule-design.md 2장, B1~B3). */
function runner() {
  return new ToolRunner({ root: tempDir(), shell: resolveShell() });
}

/** start를 찍고 sec초 뒤 done을 찍는 명령. */
const slow = (sec) => (isWindows ? `Write-Output start; Start-Sleep ${sec}; Write-Output done`
  : `echo start; sleep ${sec}; echo done`);
const sleepCmd = isWindows ? 'Start-Sleep 30' : 'sleep 30';

test('B1 yield_sec 안에 끝나면 지금과 같은 결과, 넘으면 process_id를 받고 명령은 계속 돎', async () => {
  const r = runner();
  const quick = JSON.parse(await r.run('shell_exec', { command: 'echo hi', yield_sec: 5 }, { timeoutMs: 20000 }));
  assert.equal(quick.exit_code, 0);
  assert.equal(quick.process_id, undefined);

  const started = JSON.parse(await r.run('shell_exec', { command: slow(2), yield_sec: 1 }, { timeoutMs: 20000 }));
  assert.equal(started.running, true);
  assert.equal(started.process_id, 'p1');
  assert.match(started.output_tail, /start/);

  const done = JSON.parse(await r.run('process', { action: 'poll', process_id: 'p1', wait_sec: 15 }));
  assert.equal(done.exit_code, 0);
  assert.equal(done.process_id, 'p1');
  assert.match(done.stdout, /done/);

  await rejectsWithCode(assert, () => r.run('shell_exec', { command: 'echo x', yield_sec: 121 }), 'INVALID_ARGUMENTS');
  await rejectsWithCode(assert, () => r.run('process', { action: 'poll', process_id: 'p9' }), 'NOT_FOUND');
  await rejectsWithCode(assert, () => r.run('process', { action: 'stop', process_id: 'p1' }), 'INVALID_ARGUMENTS');
});

test('B2 poll은 wait_sec만 기다려 실행 중이면 그대로, log·list·kill, 동시에 4개 넘으면 BUSY', async () => {
  const r = runner();
  for (let i = 0; i < MAX_RUNNING; i++) {
    await r.run('shell_exec', { command: sleepCmd, yield_sec: 1 }, { timeoutMs: 60000 });
  }
  await rejectsWithCode(assert, () => r.run('shell_exec', { command: sleepCmd, yield_sec: 1 }, { timeoutMs: 60000 }), 'BUSY');

  const still = JSON.parse(await r.run('process', { action: 'poll', process_id: 'p2', wait_sec: 0 }));
  assert.equal(still.running, true);
  const log = JSON.parse(await r.run('process', { action: 'log', process_id: 'p2', tail_lines: 5 }));
  assert.equal(log.running, true);

  assert.deepEqual(JSON.parse(await r.run('process', { action: 'kill', process_id: 'p2' })), { process_id: 'p2', killed: true });
  await rejectsWithCode(assert, () => r.run('process', { action: 'poll', process_id: 'p2' }), 'CANCELLED');
  assert.deepEqual(JSON.parse(await r.run('process', { action: 'kill', process_id: 'p2' })), { process_id: 'p2', killed: false });
  const list = JSON.parse(await r.run('process', { action: 'list' }));
  assert.deepEqual(list.processes.map((p) => [p.process_id, p.running]),
    [['p4', true], ['p3', true], ['p2', false], ['p1', true]]);
  assert.equal(list.processes[2].error, 'CANCELLED');

  // 한 자리가 비었으니 다시 넣을 수 있다
  await r.run('shell_exec', { command: sleepCmd, yield_sec: 1 }, { timeoutMs: 60000 });
  r.processes.closeAll();
});

test('B3 끝나면 onExit에 결과와 시작한 대화, closeAll로 끝낸 것은 알리지 않음', async () => {
  const r = runner();
  const exits = [];
  r.processes.onExit = (info) => exits.push(info);
  await r.run('shell_exec', { command: slow(2), yield_sec: 1 }, { timeoutMs: 20000, chatId: 12 });
  await r.run('process', { action: 'poll', process_id: 'p1', wait_sec: 15 });
  await new Promise((res) => setImmediate(res));
  assert.equal(exits.length, 1);
  assert.equal(exits[0].process_id, 'p1');
  assert.equal(exits[0].chat_id, 12);
  assert.equal(exits[0].exit_code, 0);
  assert.equal(exits[0].error, null);
  assert.match(exits[0].output_tail, /done/);

  await r.run('shell_exec', { command: sleepCmd, yield_sec: 1 }, { timeoutMs: 60000 });
  r.processes.closeAll();
  await r.processes.items.get('p2').run.ended;
  await new Promise((res) => setImmediate(res));
  assert.equal(exits.length, 1);
});
