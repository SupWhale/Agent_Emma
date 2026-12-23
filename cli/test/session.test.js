import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { AllowList } from '../src/allowlist.js';
import { Approver } from '../src/approval.js';
import { resolveShell } from '../src/platform.js';
import { Session, rejectionMessage } from '../src/session.js';
import { LOCAL_TOOLS, ToolRunner } from '../src/tools/index.js';
import { FakeWebSocket, fakeUi } from './fakes.js';
import { tempDir } from './helpers.js';
import { isWindows } from '../src/platform.js';

async function setup({ answers = [], mode = 'ask', clientTools = LOCAL_TOOLS, live = false, features, allowList = null,
  interactive = true } = {}) {
  FakeWebSocket.instances = [];
  const root = tempDir();
  const ui = fakeUi(answers);
  const runner = new ToolRunner({ root, shell: resolveShell() });
  const session = new Session({
    url: 'ws://test/ws/agent?token=t', runner, ui,
    approver: new Approver({ mode, ui, allowList, interactive }),
    client: { version: '0.1.0', workspaceName: 'proj', os: 'darwin', shell: 'zsh', workspaceKey: '0123456789abcdef' },
    WebSocketImpl: FakeWebSocket,
    reconnect: { attempts: 1, delayMs: 10 },
    live,
  });
  await session.connect();
  const ws = FakeWebSocket.instances[0];
  const started = session.start(null);
  const startMsg = await ws.next('session.start');
  ws.push({ type: 'session.started', session_id: 's1', chat_id: 7, model: 'local', client_tools: clientTools,
    limits: { max_output_chars: 8000, approval_timeout_sec: 300 }, ...(features ? { features } : {}) });
  await started;
  return { root, ui, session, ws, startMsg };
}

/** 셸 명령 실행 요청을 보내고 tool.result를 기다린다. */
function shell(ws, id, command, extra = {}) {
  ws.push({ type: 'tool.execute', execution_id: id, tool_name: 'shell_exec', arguments: JSON.stringify({ command }),
    dangerous: true, timeout_sec: 15, ...extra });
  return ws.next('tool.result');
}

/** 이 셸에서 금지되는 명령 (실행되면 안 됨). */
const FORBIDDEN = isWindows ? 'Remove-Item -Recurse -Force C:\\' : 'rm -rf ~';

test('R5 금지 명령은 ask·auto 어느 쪽이든 묻지 않고 BLOCKED, 실행하지 않음', async () => {
  for (const mode of ['ask', 'auto']) {
    const { ws, ui } = await setup({ mode, answers: ['y'] });
    const res = await shell(ws, 'e1', FORBIDDEN);
    assert.equal(res.error.code, 'BLOCKED', mode);
    assert.match(res.error.message, /^절대 실행하지 않는 명령입니다: 루트·홈·시스템 폴더를 통째로 지우는 명령\. 실행하지 않았습니다\(변경 없음\)/);
    assert.equal(ui.asked, 0);
    assert.ok(!ui.log.some(([m]) => m === 'preview'));
  }
});

test('R7 위험 경고는 승인 미리보기에 ⚠ 줄로 보임', async () => {
  const { ws, ui } = await setup({ answers: ['n'] });
  const res = await shell(ws, 'e1', 'git push --force origin main');
  assert.equal(res.error.code, 'REJECTED');
  const preview = ui.log.find(([m]) => m === 'preview')[1];
  assert.equal(preview.at(-1), '⚠ git push --force: 원격 저장소의 기록을 덮어씁니다');
});

test('W1 서버가 tool.approval_state를 알리면 질문 전후로 asking true·false를 보내고, 아니면 보내지 않음', async () => {
  const echo = isWindows ? 'Write-Output hi' : 'echo hi';
  const on = await setup({ answers: ['y'], features: ['tool.approval_state'] });
  const res = await shell(on.ws, 'e1', echo);
  assert.ok(res.result);
  assert.deepEqual(on.ws.sent.filter((m) => m.type === 'tool.approval_state')
    .map(({ execution_id: id, asking }) => [id, asking]), [['e1', true], ['e1', false]]);

  const off = await setup({ answers: ['y'] });
  await shell(off.ws, 'e1', echo);
  assert.equal(off.ws.sent.some((m) => m.type === 'tool.approval_state'), false);

  // 자동 허가면 묻지 않으므로 보내지 않음
  const auto = await setup({ mode: 'auto', features: ['tool.approval_state'] });
  await shell(auto.ws, 'e1', echo);
  assert.equal(auto.ws.sent.some((m) => m.type === 'tool.approval_state'), false);
});

test('L1 [w]면 항상 허용 목록에 넣고 실행, 같은 명령은 다음부터 묻지 않음', async () => {
  const echo = isWindows ? 'Write-Output hi' : 'echo hi';
  const dir = tempDir();
  const list = new AllowList({ file: path.join(dir, 'approvals.json'), workspaceKey: '0123456789abcdef', root: '/p' });
  const { ws, ui } = await setup({ answers: ['w'], allowList: list, features: ['tool.approval_state'] });
  assert.ok((await shell(ws, 'e1', echo)).result);
  assert.match(ui.log.find(([m]) => m === 'ask')[1], /\[w\] 이 폴더에서 이 명령 항상 승인/);
  assert.deepEqual(list.list().map((r) => r.command), [echo]);

  assert.ok((await shell(ws, 'e2', ` ${echo} `)).result);
  assert.equal(ui.asked, 1);
  assert.ok(ui.log.some(([m, t]) => m === 'note' && t === '(항상 허용: 이 폴더)'));
  // 묻지 않았으므로 승인 상태도 보내지 않음
  assert.equal(ws.sent.filter((m) => m.type === 'tool.approval_state' && m.execution_id === 'e2').length, 0);

  // 파일 도구 질문에는 [w]가 없음
  const { ws: ws2, ui: ui2 } = await setup({ answers: ['n'], allowList: list });
  ws2.push({ type: 'tool.execute', execution_id: 'e1', tool_name: 'file_write',
    arguments: '{"path":"x.txt","content":"x"}', dangerous: true, timeout_sec: 15 });
  await ws2.next('tool.result');
  assert.doesNotMatch(ui2.log.find(([m]) => m === 'ask')[1], /\[w\]/);
});

test('L2 비대화형(pa -p)에서도 항상 허용한 명령은 실행, 금지 명령은 목록에 있어도 BLOCKED', async () => {
  const echo = isWindows ? 'Write-Output hi' : 'echo hi';
  const dir = tempDir();
  const file = path.join(dir, 'approvals.json');
  fs.writeFileSync(file, JSON.stringify({ version: 1, rules: [
    { workspace_key: '0123456789abcdef', tool: 'shell_exec', command: echo },
    { workspace_key: '0123456789abcdef', tool: 'shell_exec', command: FORBIDDEN },
  ] }));
  const list = new AllowList({ file, workspaceKey: '0123456789abcdef', root: '/p' });
  const { ws } = await setup({ interactive: false, allowList: list });
  assert.ok((await shell(ws, 'e1', echo)).result);
  assert.equal((await shell(ws, 'e2', 'echo other')).error.code, 'REJECTED');
  assert.equal((await shell(ws, 'e3', FORBIDDEN)).error.code, 'BLOCKED');
});

test('chat.list·chat.history 요청과 응답, 오류는 거부로 전달', async () => {
  const { session, ws } = await setup();
  const listed = session.listChats({ clientType: 'cli', workspaceKey: 'abc', limit: 5 });
  const req = await ws.next('chat.list');
  assert.deepEqual({ t: req.client_type, k: req.workspace_key, l: req.limit }, { t: 'cli', k: 'abc', l: 5 });
  ws.push({ type: 'chat.list.result', items: [{ chat_id: 3 }], has_more: true });
  assert.deepEqual(await listed, { items: [{ chat_id: 3 }], hasMore: true });

  const history = session.history(6);
  assert.equal((await ws.next('chat.history')).limit, 6);
  ws.push({ type: 'chat.history.result', chat_id: 7, messages: [{ role: 'user', text: 'q' }] });
  assert.deepEqual(await history, [{ role: 'user', text: 'q' }]);

  const failed = session.listChats({});
  await ws.next('chat.list');
  ws.push({ type: 'error', code: 'INVALID_MESSAGE', message: '알 수 없는 type입니다: chat.list' });
  await assert.rejects(failed, (e) => e.code === 'INVALID_MESSAGE' && e.message.includes('최신 버전으로 배포'));

  // 다른 이유의 INVALID_MESSAGE는 서버 문구 그대로
  const invalid = session.listChats({ clientType: 'x' });
  await ws.next('chat.list');
  ws.push({ type: 'error', code: 'INVALID_MESSAGE', message: 'client_type은 web, cli, mcp 중 하나여야 합니다' });
  await assert.rejects(invalid, (e) => e.message.startsWith('client_type은'));
});

test('chat.notice는 지금 대화 것만 ui로 넘기고 기다리는 답을 끝내지 않음', async () => {
  const { session, ws, ui } = await setup();
  const reply = session.send('테스트 돌려줘');
  await ws.next('chat.send');
  ws.push({ type: 'chat.notice', chat_id: 7, text: '⏹ 백그라운드 명령 p1 끝남' });
  ws.push({ type: 'chat.notice', chat_id: 9, text: '다른 대화' });
  ws.push({ type: 'chat.reply', chat_id: 7, text: '끝났습니다' });
  assert.equal((await reply).text, '끝났습니다');
  assert.deepEqual(ui.log.filter((l) => l[0] === 'notice').map((l) => l[1]), ['⏹ 백그라운드 명령 p1 끝남']);
});

test('P7 session.start에 cli 정보와 로컬 도구를 선언', async () => {
  const { startMsg, session } = await setup();
  assert.equal(startMsg.client.type, 'cli');
  assert.equal(startMsg.client.protocol, 2);
  assert.deepEqual(startMsg.client.tools, LOCAL_TOOLS);
  assert.deepEqual(startMsg.client.workspace, { name: 'proj', os: 'darwin', shell: 'zsh', key: '0123456789abcdef' });
  assert.equal(session.chatId, 7);
});

test('실시간 답변: live면 chat.delta를 선언하고 조각을 ui.draft로 넘김, 아니면 선언하지 않음', async () => {
  const off = await setup();
  assert.equal(off.startMsg.client.features, undefined);

  const { startMsg, session, ws, ui } = await setup({ live: true });
  assert.deepEqual(startMsg.client.features, ['chat.delta']);
  const reply = session.send('안녕');
  await ws.next('chat.send');
  ws.push({ type: 'agent.status', state: 'THINKING', detail: '답변 작성 중 · 2자' });
  ws.push({ type: 'chat.delta', draft_id: 1, text: '안녕' });
  ws.push({ type: 'chat.delta', draft_id: 1, text: '하세요' });
  ws.push({ type: 'chat.reply', chat_id: 7, text: '안녕하세요' });
  assert.equal((await reply).text, '안녕하세요');
  assert.deepEqual(ui.log.filter((l) => l[0] === 'draft' || l[0] === 'status'), [
    ['status', 'THINKING', '답변 작성 중 · 2자'], ['draft', 1, '안녕'], ['draft', 1, '하세요']]);

  // 요청이 없을 때 온 조각은 무시
  ws.push({ type: 'chat.delta', draft_id: 2, text: '늦은 조각' });
  assert.equal(ui.log.filter((l) => l[0] === 'draft').length, 2);
});

test('P7 tool.execute → 로컬 실행 → tool.result, 이후 chat.reply', async () => {
  const { root, session, ws } = await setup();
  fs.writeFileSync(path.join(root, 'a.txt'), 'hello');
  const reply = session.send('읽어줘');
  await ws.next('chat.send');
  ws.push({ type: 'tool.execute', execution_id: 'e1', tool_name: 'file_read', arguments: '{"path":"a.txt"}',
    dangerous: false, timeout_sec: 15 });
  const res = await ws.next('tool.result');
  assert.deepEqual({ id: res.execution_id, result: res.result }, { id: 'e1', result: 'hello' });
  ws.push({ type: 'chat.reply', chat_id: 7, text: '끝' });
  assert.deepEqual(await reply, { type: 'reply', text: '끝', toolCount: 0, changes: [], toolErrors: [] });
});

test('P15 요청마다 진척(파일 쓰기·수정, 셸 명령 실행)을 기록하고 새 요청에서 다시 false', async () => {
  const { session, ws } = await setup({ mode: 'auto' });
  const first = session.send('만들어줘');
  await ws.next('chat.send');
  assert.equal(session.changedInRequest, false);
  ws.push({ type: 'tool.execute', execution_id: 'e1', tool_name: 'file_read', arguments: '{"path":"none.txt"}',
    dangerous: false, timeout_sec: 15 });
  await ws.next('tool.result');
  assert.equal(session.changedInRequest, false);
  ws.push({ type: 'tool.execute', execution_id: 'e2', tool_name: 'file_write',
    arguments: '{"path":"a.txt","content":"x"}', dangerous: true, timeout_sec: 15 });
  await ws.next('tool.result');
  assert.equal(session.changedInRequest, true);
  ws.push({ type: 'chat.reply', chat_id: 7, text: '끝' });
  await first;

  const second = session.send('다음');
  await ws.next('chat.send');
  assert.equal(session.changedInRequest, false);
  ws.push({ type: 'chat.reply', chat_id: 7, text: '끝' });
  await second;
});

test('P7 위험 도구는 로컬 승인, 거절이면 REJECTED이고 실행하지 않음', async () => {
  const { root, ws } = await setup({ answers: ['n'] });
  ws.push({ type: 'tool.execute', execution_id: 'e1', tool_name: 'file_write',
    arguments: '{"path":"x.txt","content":"x"}', dangerous: true, timeout_sec: 15 });
  const res = await ws.next('tool.result');
  assert.equal(res.error.code, 'REJECTED');
  // 모델이 실행된 것으로 오해하지 않도록 실행하지 않았음과 재시도 금지를 명시
  assert.match(res.error.message, /사용자가 승인하지 않아 실행하지 않았습니다\(변경 없음\)/);
  assert.match(res.error.message, /다시 시도하지 말고/);
  assert.equal(fs.existsSync(path.join(root, 'x.txt')), false);
});

test('거절 사유별 문구: 비대화형·시간 초과', () => {
  assert.match(rejectionMessage('non_interactive'), /비대화형 실행\(pa -p\)이라 .*실행하지 않았습니다\(변경 없음\)/);
  assert.match(rejectionMessage('timeout'), /승인 대기 시간이 지나 실행하지 않았습니다/);
});

test('chat.reply의 실제 실행 결과(tool_count·changes·tool_errors)를 결과에 담음', async () => {
  const { session, ws } = await setup();
  const reply = session.send('x');
  await ws.next('chat.send');
  ws.push({ type: 'chat.reply', chat_id: 7, text: '수정했습니다', tool_count: 3,
    changes: [{ name: 'shell_exec', target: 'npm test' }],
    tool_errors: [{ name: 'file_edit', error: 'REJECTED' }] });
  assert.deepEqual(await reply, { type: 'reply', text: '수정했습니다', toolCount: 3,
    changes: [{ name: 'shell_exec', target: 'npm test' }],
    toolErrors: [{ name: 'file_edit', error: 'REJECTED' }] });
});

test('P7 서버가 dangerous=false로 보내도 CLI 목록의 위험 도구는 승인', async () => {
  const { root, ws, ui } = await setup({ answers: ['y'] });
  ws.push({ type: 'tool.execute', execution_id: 'e1', tool_name: 'file_write',
    arguments: '{"path":"x.txt","content":"x"}', dangerous: false, timeout_sec: 15 });
  const res = await ws.next('tool.result');
  assert.equal(res.result, '{"written_bytes":1}');
  assert.equal(ui.asked, 1);
  assert.equal(fs.readFileSync(path.join(root, 'x.txt'), 'utf8'), 'x');
});

test('P7 선언·채택되지 않은 도구, 잘못된 인자', async () => {
  const { ws } = await setup({ clientTools: ['file_read'] });
  ws.push({ type: 'tool.execute', execution_id: 'e1', tool_name: 'shell_exec', arguments: '{"command":"ls"}',
    dangerous: true, timeout_sec: 15 });
  assert.equal((await ws.next('tool.result')).error.code, 'UNKNOWN_TOOL');
  ws.push({ type: 'tool.execute', execution_id: 'e2', tool_name: 'file_read', arguments: '{bad', timeout_sec: 15 });
  assert.equal((await ws.next('tool.result')).error.code, 'INVALID_ARGUMENTS');
});

test('P7 tool.cancel이면 실행 중인 명령을 중단하고 CANCELLED', async () => {
  const { ws } = await setup({ mode: 'auto' });
  ws.push({ type: 'tool.execute', execution_id: 'e1', tool_name: 'shell_exec',
    arguments: JSON.stringify({ command: isWindows ? 'Start-Sleep 30' : 'sleep 30' }), dangerous: true, timeout_sec: 60 });
  await new Promise((r) => setTimeout(r, 300));
  ws.push({ type: 'tool.cancel', execution_id: 'e1' });
  assert.equal((await ws.next('tool.result')).error.code, 'CANCELLED');
});

test('P7 승인 대기 중 Ctrl+C(cancel)면 chat.cancel 전송, 질문 중단', async () => {
  const { session, ws } = await setup({
    answers: [(signal) => new Promise((resolve) => signal.addEventListener('abort', () => resolve(null)))],
  });
  const reply = session.send('써줘');
  await ws.next('chat.send');
  ws.push({ type: 'tool.execute', execution_id: 'e1', tool_name: 'file_write',
    arguments: '{"path":"x.txt","content":"x"}', dangerous: true, timeout_sec: 60 });
  await new Promise((r) => setTimeout(r, 50));
  session.cancel();
  await ws.next('chat.cancel');
  assert.equal((await ws.next('tool.result')).error.code, 'CANCELLED');
  ws.push({ type: 'error', code: 'CANCELLED', message: '요청이 취소되었습니다' });
  assert.equal((await reply).code, 'CANCELLED');
});

test('P7 서버 도구 승인 요청(ssh_exec)에 approval.response로 응답', async () => {
  const { ws } = await setup({ answers: ['y'] });
  ws.push({ type: 'tool.approval_request', approval_id: 'a1', tool_name: 'ssh_exec',
    arguments: '{"host":"home-server","command":"df -h"}', timeout_sec: 60 });
  const res = await ws.next('approval.response');
  assert.deepEqual({ id: res.approval_id, ok: res.approved }, { id: 'a1', ok: true });
});

test('P7 요청 중 연결이 끊기면 interrupted 후 같은 chat_id로 재연결', async () => {
  const { session, ws, ui } = await setup();
  const reply = session.send('x');
  await ws.next('chat.send');
  ws.close();
  assert.deepEqual(await reply, { type: 'interrupted' });
  await new Promise((r) => setTimeout(r, 50));
  const ws2 = FakeWebSocket.instances[1];
  const start = await ws2.next('session.start');
  assert.equal(start.chat_id, 7);
  ws2.push({ type: 'session.started', session_id: 's2', chat_id: 7, model: 'local', client_tools: LOCAL_TOOLS });
  await new Promise((r) => setTimeout(r, 10));
  assert.ok(ui.log.some(([m, t]) => m === 'note' && String(t).includes('재연결되었습니다')));
});

test('/resume 시작 실패(없는 대화)면 원래 대화로 다시 연결하고 오류에 restoredChatId', async () => {
  const { session, ws } = await setup();
  const switching = session.reopen(999);
  const ws2 = FakeWebSocket.instances[1];
  assert.equal((await ws2.next('session.start')).chat_id, 999);
  ws2.push({ type: 'error', code: 'CHAT_NOT_FOUND', message: '대화를 찾을 수 없습니다' });
  await new Promise((r) => setTimeout(r, 10));
  const ws3 = FakeWebSocket.instances[2];
  assert.equal((await ws3.next('session.start')).chat_id, 7);
  ws3.push({ type: 'session.started', session_id: 's3', chat_id: 7, model: 'local', client_tools: LOCAL_TOOLS });
  await assert.rejects(switching, (e) => e.code === 'CHAT_NOT_FOUND' && e.restoredChatId === 7);
  assert.equal(session.chatId, 7);
  assert.deepEqual([ws.readyState, ws2.readyState, ws3.readyState], [3, 3, 1]);
  // 원래 대화에서 그대로 이어서 보낼 수 있음
  const reply = session.send('계속');
  await ws3.next('chat.send');
  ws3.push({ type: 'chat.reply', text: '네' });
  assert.equal((await reply).text, '네');
});

test('연결이 없을 때(재연결 중) 보내면 기다리지 않고 DISCONNECTED', async () => {
  const { session, ws } = await setup();
  ws.close();
  await new Promise((r) => setTimeout(r, 0));
  assert.equal((await session.send('x')).code, 'DISCONNECTED');
  await new Promise((r) => setTimeout(r, 30));
  const ws2 = FakeWebSocket.instances[1];
  await ws2.next('session.start');
  ws2.push({ type: 'session.started', session_id: 's2', chat_id: 7, model: 'local', client_tools: LOCAL_TOOLS });
  await new Promise((r) => setTimeout(r, 10));
  assert.equal(session.busy, false);
});

test('P1 요청 중에는 서버가 지원할 때만 chat.steer로 보내고, 끼워 넣지 못했다는 오류는 기다리는 답을 끝내지 않음', async () => {
  const off = await setup();
  const offReply = off.session.send('요청');
  await off.ws.next('chat.send');
  assert.equal(off.session.steer('더 짧게'), false);
  off.ws.push({ type: 'chat.reply', chat_id: 7, text: '끝' });
  await offReply;

  const { session, ws, ui } = await setup({ features: ['chat.steer'] });
  assert.equal(session.steer('요청 전'), false);   // 진행 중인 요청이 없음
  const reply = session.send('설명해줘');
  await ws.next('chat.send');
  assert.equal(session.steer('짧게 해줘'), true);
  assert.equal((await ws.next('chat.steer')).text, '짧게 해줘');
  ws.push({ type: 'error', code: 'STEER_NOT_APPLIED', message: '끼워 넣은 메시지를 반영하지 못했습니다. 다시 보내세요: x' });
  ws.push({ type: 'chat.reply', chat_id: 7, text: '짧은 답' });
  assert.equal((await reply).text, '짧은 답');
  assert.deepEqual(ui.log.filter((l) => l[0] === 'error').map((l) => l[1]),
    ['[STEER_NOT_APPLIED] 끼워 넣은 메시지를 반영하지 못했습니다. 다시 보내세요: x']);
  assert.equal(ws.sent.filter((m) => m.type === 'chat.steer').length, 1);
});

test('B3 백그라운드 명령이 끝나면 화면에 한 줄, 서버가 process.exited를 알렸을 때만 시작한 대화로 보냄', async () => {
  const cmd = isWindows ? 'Start-Sleep 2; Write-Output built' : 'sleep 2; echo built';
  for (const features of [['process.exited'], []]) {
    const { ws, ui, session } = await setup({ mode: 'auto', features });
    const started = JSON.parse((await shell(ws, 'e1', cmd, { arguments: JSON.stringify({ command: cmd, yield_sec: 1 }) })).result);
    assert.equal(started.running, true);
    await new Promise((r) => setTimeout(r, 3000));
    const exited = ui.log.filter((l) => l[0] === 'processExited');
    assert.equal(exited.length, 1);
    assert.equal(exited[0][1].exit_code, 0);
    const sent = ws.sent.filter((m) => m.type === 'process.exited');
    if (features.length) {
      assert.equal(sent.length, 1);
      assert.equal(sent[0].chat_id, 7);
      assert.equal(sent[0].process_id, 'p1');
      assert.match(sent[0].output_tail, /built/);
    } else {
      assert.equal(sent.length, 0);
    }
    session.close();
  }
});
