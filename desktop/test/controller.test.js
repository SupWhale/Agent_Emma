import assert from 'node:assert/strict';
import { test } from 'node:test';
import { CHAT_LIMIT, Controller, HISTORY_LIMIT, explainForApp } from '../app/controller.js';
import { FakeSession, tempDir } from './fakes.js';

function setup(deps = {}) {
  const events = [];
  const root = tempDir();
  const controller = new Controller({
    root,
    settings: { server: '127.0.0.1:8088', token: 'secret-token', shell: null },
    version: '0.1.7',
    emit: (e) => events.push(e),
    deps: { Session: FakeSession, ...deps },
  });
  return { controller, session: FakeSession.last, events, root };
}

const ofType = (events, type) => events.filter((e) => e.type === type);
const settle = () => new Promise((r) => setTimeout(r, 0));

test('폴더 열기: pa와 같은 cli 세션(앱 버전, 폴더 키, live)으로 연결해 새 대화를 시작', async () => {
  const { controller, session, events, root } = setup();
  const state = await controller.open();

  assert.deepEqual(session.calls.slice(0, 2), [['connect'], ['start', null]]);
  assert.equal(session.options.live, true);
  assert.equal(session.client.version, '0.1.7');
  assert.equal(session.client.workspaceName, root.split(/[\\/]/).pop());
  assert.match(session.client.workspaceKey, /^[0-9a-f]{16}$/);
  assert.match(session.url, /^ws:\/\/127\.0\.0\.1:8088\/ws\/agent\?token=secret-token$/);
  assert.deepEqual({ chatId: state.chatId, mode: state.mode, busy: state.busy }, { chatId: 41, mode: 'ask', busy: false });
  assert.deepEqual(ofType(events, 'chat')[0], { type: 'chat', reason: 'open', ...state });
});

test('연결하지 못하면 핸드셰이크로 원인을 알려 줌 (토큰 오류는 로그인 화면으로 안내)', async () => {
  const probes = [];
  const { controller, session } = setup({
    probe: async (url) => {
      probes.push(url);
      return { ok: false, reason: 'unauthorized', where: '127.0.0.1:8088' };
    },
  });
  session.connectError = new Error('서버에 연결할 수 없습니다 (주소·토큰·Tailscale 연결 확인)');
  await assert.rejects(controller.open(), /토큰이 맞지 않습니다\. 로그인 화면에 서버 \.env의 AGENT_ACCESS_TOKEN/);
  assert.equal(probes.length, 1);
  assert.equal(explainForApp({ ok: false, reason: 'timeout', where: 'x:8088' }),
    'x:8088에 연결할 수 없습니다. 이 PC에서 Tailscale이 켜져 있는지, 서버 주소가 맞는지 확인하세요');
});

test('보내기: 답과 실제 결과 줄, 오류, 중지, 연결 끊김을 이벤트로', async () => {
  const { controller, session, events } = setup();
  await controller.open();

  assert.deepEqual(await controller.send('  고쳐줘  '), { done: 'reply', text: '네' });
  assert.deepEqual(session.calls.find((c) => c[0] === 'send'), ['send', '고쳐줘']);
  assert.deepEqual(ofType(events, 'reply')[0], { type: 'reply', text: '네', facts: ['✎ 실제로 실행된 변경: calc.js(file_edit)'] });

  session.replies.push({ type: 'error', code: 'BUSY', message: '이전 요청을 처리 중입니다' },
    { type: 'error', code: 'CANCELLED', message: '요청이 취소되었습니다' }, { type: 'interrupted' });
  await controller.send('a');
  await controller.send('b');
  await controller.send('c');
  assert.deepEqual(ofType(events, 'error').map((e) => e.text), ['[BUSY] 이전 요청을 처리 중입니다']);
  assert.deepEqual(ofType(events, 'stopped').map((e) => e.text),
    ['중지했습니다', '서버 연결이 끊겨 요청이 중단되었습니다. 다시 보내세요']);
  assert.deepEqual(await controller.send('   '), { done: 'empty', text: '' });
});

test('작업 중 입력은 끼워 넣기, 서버가 지원하지 않으면 보내지 않음. 중지는 진행 중일 때만', async () => {
  const { controller, session, events } = setup();
  await controller.open();
  session.replies.push('hold');
  const sending = controller.send('오래 걸리는 일');
  assert.equal(controller.busy, true);

  assert.deepEqual(await controller.send('테스트도 돌려'), { steered: true });
  assert.ok(events.some((e) => e.type === 'note' && e.text === '↪ 진행 중인 작업에 전달: 테스트도 돌려'));
  session.features = [];
  assert.deepEqual(await controller.send('하나 더'), { steered: false });

  await assert.rejects(controller.newChat(), /작업 중에는 대화를 바꿀 수 없습니다/);
  assert.equal(controller.cancel(), true);
  assert.deepEqual(await sending, { done: 'error', text: '요청이 취소되었습니다' });
  assert.equal(controller.cancel(), false);
  assert.deepEqual(session.calls.filter((c) => c[0] === 'cancel'), [['cancel']]);
});

test('새 대화·이어가기(앞의 메시지 50개)·다시 연결, 없는 대화면 원래 대화로 계속', async () => {
  const { controller, session, events } = setup();
  await controller.open();

  await controller.newChat();
  assert.deepEqual(session.calls.find((c) => c[0] === 'reopen'), ['reopen', null]);
  assert.equal(ofType(events, 'chat').at(-1).reason, 'new');

  await controller.resume(37);
  assert.deepEqual(session.calls.slice(-2), [['reopen', 37], ['history', HISTORY_LIMIT]]);
  assert.equal(ofType(events, 'chat').at(-1).reason, 'resume');
  assert.deepEqual(ofType(events, 'history')[0].messages,
    [{ role: 'user', text: '안녕' }, { role: 'assistant', text: '**네**' }]);

  await controller.reconnect();
  assert.deepEqual(session.calls.at(-1), ['reopen', 37]);
  assert.deepEqual(events.at(-1), { type: 'connection', connected: true });

  session.reopenError = Object.assign(new Error('대화를 찾을 수 없습니다'), { code: 'CHAT_NOT_FOUND', restoredChatId: 37 });
  await assert.rejects(controller.resume(999), /대화를 찾을 수 없습니다 \(chat 37에서 계속합니다\)/);
  await assert.rejects(controller.resume('abc'), /대화 번호가 올바르지 않습니다/);
});

test('대화 목록: 이 폴더(폴더 키)·모든 폴더·찾기, 조회는 차례로', async () => {
  const { controller, session, events } = setup();
  await controller.open();

  const [mine, all, found] = await Promise.all([controller.refreshChats(), controller.refreshChats({ all: true }),
    controller.refreshChats({ query: ' 실패 ' })]);
  const lists = session.calls.filter((c) => c[0] === 'listChats').map((c) => c[1]);
  assert.deepEqual(lists, [{ workspaceKey: controller.key, limit: CHAT_LIMIT }, { limit: CHAT_LIMIT },
    { limit: CHAT_LIMIT, query: '실패' }]);
  assert.deepEqual(ofType(events, 'chats').map((e) => e.scope), ['folder', 'all', 'search']);
  assert.deepEqual(mine[0], { chatId: 41, title: '테스트 실패 원인', when: '방금', type: 'cli', workspace: 'proj', running: false });
  assert.equal(all.length, 1);
  assert.equal(found.length, 1);
});

test('승인 답·모드·창 닫기는 Approver와 BridgeUi로', async () => {
  const { controller, session, events } = setup();
  await controller.open();

  assert.equal(controller.setMode('auto'), 'auto');
  assert.deepEqual(events.at(-1), { type: 'mode', mode: 'auto' });
  controller.setMode('ask');

  const asking = session.ui.ask('승인할까요? [y] 승인 / [n] 거절 / [a] 지금부터 자동 허가 › ', 60_000);
  const card = ofType(events, 'approval')[0];
  assert.equal(controller.answer(card.id, 'y'), true);
  assert.equal(await asking, 'y');

  const left = session.ui.ask('승인할까요? [y] 승인 / [n] 거절 / [a] 지금부터 자동 허가 › ', 60_000);
  controller.close();
  assert.equal(await left, null);
  assert.deepEqual(session.calls.at(-1), ['close']);
  await settle();
});
