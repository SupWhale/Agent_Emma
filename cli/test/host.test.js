import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { AllowList } from '../src/allowlist.js';
import { Approver } from '../src/approval.js';
import { defaultHostName, HOST_NAME } from '../src/host.js';
import { isWindows, resolveShell } from '../src/platform.js';
import { Session } from '../src/session.js';
import { LOCAL_TOOLS, READ_ONLY_TOOLS, ToolRunner } from '../src/tools/index.js';
import { FakeWebSocket, fakeUi } from './fakes.js';
import { tempDir } from './helpers.js';

const tick = (ms = 10) => new Promise((r) => setTimeout(r, ms));

/** pa host처럼 등록까지 마친 세션. */
async function hostSetup({ approval = 'caller', answers = [], tools = LOCAL_TOOLS, allowList = null, features } = {}) {
  FakeWebSocket.instances = [];
  const root = tempDir();
  const ui = fakeUi(answers);
  const session = new Session({
    url: 'ws://test/ws/agent?token=t',
    runner: new ToolRunner({ root, shell: resolveShell() }),
    ui,
    approver: new Approver({ mode: 'ask', ui, allowList }),
    client: { version: '0.4.0', workspaceName: 'proj', os: 'darwin', shell: 'zsh', workspaceKey: '0123456789abcdef' },
    WebSocketImpl: FakeWebSocket,
    reconnect: { attempts: Infinity, delayMs: 10 },
  });
  await session.connect();
  const ws = FakeWebSocket.instances[0];
  const registered = session.register({ name: 'mac-proj', approval, tools });
  const registerMsg = await ws.next('host.register');
  ws.push({ type: 'host.registered', name: 'mac-proj', tools, approval,
    limits: { max_output_chars: 8000, approval_timeout_sec: 300 }, ...(features ? { features } : {}) });
  await registered;
  return { root, ui, session, ws, registerMsg };
}

const FORBIDDEN = isWindows ? 'Remove-Item -Recurse -Force C:\\' : 'rm -rf ~';
const ECHO = isWindows ? 'Write-Output hi' : 'echo hi';

function allowListWith(commands) {
  const file = path.join(tempDir(), 'approvals.json');
  fs.writeFileSync(file, JSON.stringify({ version: 1, rules: commands.map((command) => (
    { workspace_key: '0123456789abcdef', tool: 'shell_exec', command })) }));
  return new AllowList({ file, workspaceKey: '0123456789abcdef', root: '/p' });
}

function check(ws, id, name, args) {
  ws.push({ type: 'tool.check', check_id: id, tool_name: name, arguments: JSON.stringify(args) });
  return ws.next('tool.check_result');
}

test('R5 caller: 요청자가 승인(pre_approved)해도 금지 명령은 BLOCKED', async () => {
  const { ws, ui } = await hostSetup({ approval: 'caller' });
  const res = await execute(ws, 'e1', 'shell_exec', { command: FORBIDDEN }, { pre_approved: true });
  assert.equal(res.error.code, 'BLOCKED');
  assert.ok(!ui.log.some(([m, t]) => m === 'note' && t === '(요청자 승인됨)'));
});

test('R6·L4 tool.check: 금지면 BLOCKED, 위험 경고는 warnings 앞에, 항상 허용한 명령은 always_allowed', async () => {
  const { ws } = await hostSetup({ approval: 'caller', allowList: allowListWith([ECHO, 'git reset --hard']) });
  const blocked = await check(ws, 'k1', 'shell_exec', { command: FORBIDDEN });
  assert.equal(blocked.error.code, 'BLOCKED');
  const warned = await check(ws, 'k2', 'shell_exec', { command: 'git reset --hard' });
  assert.equal(warned.result.warnings[0], 'git reset --hard: 커밋하지 않은 변경을 버립니다');
  assert.equal(warned.result.always_allowed, true);
  assert.equal((await check(ws, 'k3', 'shell_exec', { command: ECHO })).result.always_allowed, true);
  assert.equal('always_allowed' in (await check(ws, 'k4', 'shell_exec', { command: `${ECHO} 2` })).result, false);
});

test('L4 caller: 항상 허용으로 서버가 보낸 작업은 "(항상 허용: 이 폴더)"로 표시, pre_approved 없으면 그래도 거절', async () => {
  const { ws, ui } = await hostSetup({ approval: 'caller', allowList: allowListWith([ECHO]) });
  assert.ok((await execute(ws, 'e1', 'shell_exec', { command: ECHO }, { pre_approved: true })).result);
  assert.ok(ui.log.some(([m, t]) => m === 'note' && t === '(항상 허용: 이 폴더)'));
  // 서버가 승인하지 않은 위험 작업(예: 서버 정책 deny)은 PC 목록으로 실행하지 않음
  assert.equal((await execute(ws, 'e2', 'shell_exec', { command: ECHO })).error.code, 'REJECTED');
});

test('W1 local: host.registered의 features에 tool.approval_state가 있으면 질문 전후로 알림', async () => {
  const { ws } = await hostSetup({ approval: 'local', answers: ['y'], features: ['tool.approval_state'] });
  assert.ok((await execute(ws, 'e1', 'shell_exec', { command: ECHO })).result);
  assert.deepEqual(ws.sent.filter((m) => m.type === 'tool.approval_state').map((m) => m.asking), [true, false]);
});

function execute(ws, id, name, args, extra = {}) {
  ws.push({ type: 'tool.execute', execution_id: id, tool_name: name, arguments: JSON.stringify(args),
    dangerous: name !== 'file_read' && name !== 'file_list' && name !== 'file_search', timeout_sec: 15, ...extra });
  return ws.next('tool.result');
}

test('P1 host.register에 이름·도구·작업 폴더·승인 방식을 담고, 읽기 전용은 읽기 도구만', async () => {
  const { registerMsg, session } = await hostSetup({ approval: 'local' });
  assert.deepEqual({ ...registerMsg, seen: undefined }, {
    type: 'host.register', protocol: 2, version: '0.4.0', name: 'mac-proj', tools: LOCAL_TOOLS,
    workspace: { name: 'proj', os: 'darwin', shell: 'zsh', key: '0123456789abcdef' }, approval: 'local',
    features: ['tool.check'], seen: undefined,
  });
  assert.deepEqual(session.clientTools, LOCAL_TOOLS);
  assert.deepEqual(READ_ONLY_TOOLS, ['file_list', 'file_read', 'file_search']);
});

test('P2 caller: 요청자 승인(pre_approved)이 있는 위험 도구는 묻지 않고 실행, 없으면 REJECTED', async () => {
  const { root, ui, ws } = await hostSetup({ approval: 'caller' });

  const ok = await execute(ws, 'e1', 'file_write', { path: 'a.txt', content: 'hi' }, { pre_approved: true });
  assert.ok(ok.result);
  assert.equal(fs.readFileSync(path.join(root, 'a.txt'), 'utf8'), 'hi');
  assert.equal(ui.asked, 0);
  assert.ok(ui.log.some(([m, t]) => m === 'note' && t === '(요청자 승인됨)'));

  const rejected = await execute(ws, 'e2', 'file_write', { path: 'b.txt', content: 'x' });
  assert.equal(rejected.error.code, 'REJECTED');
  assert.match(rejected.error.message, /요청자 승인 없이 온 위험 작업이라 실행하지 않았습니다\(변경 없음\)/);
  assert.equal(fs.existsSync(path.join(root, 'b.txt')), false);

  // 서버가 dangerous=false로 보내도 CLI 목록의 위험 도구는 요청자 승인이 필요
  const sneaky = await execute(ws, 'e3', 'shell_exec', { command: 'echo x' }, { dangerous: false });
  assert.equal(sneaky.error.code, 'REJECTED');

  fs.writeFileSync(path.join(root, 'r.txt'), 'read me');
  assert.equal((await execute(ws, 'e4', 'file_read', { path: 'r.txt' })).result, 'read me');
});

test('tool.check: 실행하지 않고 미리 확인해 결과(diff·경고·읽기 전용) 또는 오류로 답함', async () => {
  const { root, ws } = await hostSetup({ approval: 'caller' });
  fs.writeFileSync(path.join(root, 'a.txt'), 'one\ntwo\n');
  const check = (id, name, args) => {
    ws.push({ type: 'tool.check', check_id: id, tool_name: name, arguments: JSON.stringify(args) });
    return ws.next('tool.check_result');
  };

  const ok = await check('k1', 'file_edit', { path: 'a.txt', old_str: 'two', new_str: 'three' });
  assert.equal(ok.check_id, 'k1');
  assert.equal(ok.result.diff, '--- a/a.txt\n+++ b/a.txt\n@@ -1,2 +1,2 @@\n one\n-two\n+three\n');
  assert.deepEqual(ok.result.warnings, []);
  assert.equal(fs.readFileSync(path.join(root, 'a.txt'), 'utf8'), 'one\ntwo\n');

  const miss = await check('k2', 'file_edit', { path: 'a.txt', old_str: 'zzz', new_str: 'x' });
  assert.equal(miss.error.code, 'EDIT_MATCH_ERROR');
  const bad = await check('k3', 'file_write', '{not json');
  assert.equal(bad.error.code, 'INVALID_ARGUMENTS');
  const unknown = await check('k4', 'ssh_exec', { host: 'x', command: 'ls' });
  assert.equal(unknown.error.code, 'UNKNOWN_TOOL');
});

test('tool.check: 읽기 전용 호스트에는 위험 도구가 없어 UNKNOWN_TOOL', async () => {
  const { ws } = await hostSetup({ approval: 'caller', tools: READ_ONLY_TOOLS });
  ws.push({ type: 'tool.check', check_id: 'k1', tool_name: 'file_write', arguments: '{"path":"a","content":"b"}' });
  assert.equal((await ws.next('tool.check_result')).error.code, 'UNKNOWN_TOOL');
});

test('P3 local: pre_approved가 있어도 이 터미널에서 묻고 답대로 처리', async () => {
  const { root, ui, ws } = await hostSetup({ approval: 'local', answers: ['n', 'y'] });

  const no = await execute(ws, 'e1', 'file_write', { path: 'a.txt', content: 'x' }, { pre_approved: true });
  assert.equal(no.error.code, 'REJECTED');
  const yes = await execute(ws, 'e2', 'file_write', { path: 'a.txt', content: 'y' });
  assert.ok(yes.result);
  assert.equal(fs.readFileSync(path.join(root, 'a.txt'), 'utf8'), 'y');
  assert.equal(ui.asked, 2);
});

test('P4 작업 시작·끝과 상태를 화면에 넘김', async () => {
  const { ui, ws } = await hostSetup();
  ws.push({ type: 'host.task', event: 'started', task_id: 't1', chat_id: 12, instruction: 'README 요약' });
  ws.push({ type: 'agent.status', state: 'THINKING', detail: '입력 읽는 중' });
  ws.push({ type: 'host.task', event: 'finished', task_id: 't1', chat_id: 12, status: 'completed' });
  assert.deepEqual(ui.log.filter(([m]) => m === 'hostTask' || m === 'status').map(([m, a]) => [m, a.event ?? a]), [
    ['hostTask', 'started'], ['status', 'THINKING'], ['hostTask', 'finished']]);
});

test('P5 연결이 끊기면 다시 host.register로 재연결 (session.start 아님)', async () => {
  const { ws, ui } = await hostSetup();
  ws.close();
  await tick(50);
  const ws2 = FakeWebSocket.instances[1];
  const again = await ws2.next('host.register');
  assert.equal(again.name, 'mac-proj');
  assert.equal(ws2.sent.some((m) => m.type === 'session.start'), false);
  ws2.push({ type: 'host.registered', name: 'mac-proj', tools: LOCAL_TOOLS, approval: 'caller' });
  await tick();
  assert.ok(ui.log.some(([m, t]) => m === 'note' && String(t).includes('재연결되었습니다 (mac-proj)')));
});

test('P6 CLIENT_REPLACED면 재연결하지 않고 끝남, 이름 충돌·이전 서버는 알기 쉬운 오류', async () => {
  const { ws, session } = await hostSetup();
  ws.push({ type: 'error', code: 'CLIENT_REPLACED', message: '같은 폴더의 새 연결로 바뀌어 이 연결을 닫습니다' });
  ws.close();
  assert.match(await session.stopped, /다른 pa host가 시작/);
  await tick(50);
  assert.equal(FakeWebSocket.instances.length, 1);

  // 처음 등록에서 이름 충돌·이전 서버
  FakeWebSocket.instances = [];
  const ui = fakeUi();
  const s2 = new Session({ url: 'ws://t', runner: new ToolRunner({ root: tempDir(), shell: resolveShell() }), ui,
    approver: new Approver({ mode: 'ask', ui }), client: { version: '0.4.0', workspaceKey: '0123456789abcdef' },
    WebSocketImpl: FakeWebSocket, reconnect: { attempts: 0, delayMs: 10 } });
  await s2.connect();
  const w = FakeWebSocket.instances[0];
  const taken = s2.register({ name: 'mac-proj' });
  await w.next('host.register');
  w.push({ type: 'error', code: 'CLIENT_NAME_TAKEN', message: '같은 이름의 클라이언트가 다른 폴더(x)에서 연결되어 있습니다' });
  await assert.rejects(taken, (e) => e.code === 'CLIENT_NAME_TAKEN');
  const old = s2.register({ name: 'mac-proj' });
  await w.next('host.register');
  w.push({ type: 'error', code: 'INVALID_MESSAGE', message: '알 수 없는 type입니다: host.register' });
  await assert.rejects(old, (e) => e.message.includes('이전 버전'));
});

test('P7 기본 이름: 허용 문자 외는 -, 40자까지', () => {
  assert.equal(defaultHostName('jhk26-MacBookPro.local', 'CodeAgent-Emma'), 'jhk26-MacBookPro-CodeAgent-Emma');
  assert.equal(defaultHostName('DESKTOP-CREC9ND', '내 프로젝트 (v2)'), 'DESKTOP-CREC9ND-내-프로젝트-v2');
  const long = defaultHostName('host', 'a'.repeat(60));
  assert.equal(long.length, 40);
  assert.ok(HOST_NAME.test(long));
  assert.equal(defaultHostName('', ''), 'pa-host');
  // 길이는 글자 단위: 확장 영역 글자(UTF-16 두 단위)가 40번째 자리에 걸려도 반쪽 문자가 남지 않음
  const astral = defaultHostName('a'.repeat(30), `${'b'.repeat(8)}𠀀x`);
  assert.equal(astral, `${'a'.repeat(30)}-${'b'.repeat(8)}𠀀`);
  assert.equal(Array.from(astral).length, 40);
  assert.ok(HOST_NAME.test(astral));
  assert.ok(HOST_NAME.test(defaultHostName('h', '𠀀'.repeat(50))));
});
