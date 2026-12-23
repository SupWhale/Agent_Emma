import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
  MAX_AUTO_CONTINUE, MAX_AUTO_CONTINUE_TOTAL, QUESTION, asksUser, autoContinue, continueText,
} from '../src/autocontinue.js';
import { fakeUi } from './fakes.js';

const TIMEOUT = { type: 'error', code: 'REQUEST_TIMEOUT', message: '요청 처리 시간이 초과되었습니다' };
const LIMIT = { type: 'error', code: 'LOOP_LIMIT', message: '최대 반복 횟수를 초과했습니다' };
const REPLY = { type: 'reply', text: '끝' };
const ASK = { type: 'reply', text: '파일 세 개를 만들었습니다. 다음 단계로 진행할까요?' };
const ASK_AGAIN = { type: 'reply', text: '정해 주셔야 할 것이 있습니다. A와 B 중 어느 쪽으로 할까요?' };

/** 정해 둔 결과를 차례로 돌려주는 send. 보낸 글은 sent에 남는다. */
function fakeSend(results) {
  const sent = [];
  const send = async (text) => {
    sent.push(text);
    return results.shift();
  };
  return { send, sent };
}

test('P15 auto 모드: 시간 초과·단계 한도면 끊긴 이유를 담아 이어하기를 보내고 답이 오면 멈춤', async () => {
  const ui = fakeUi();
  const { send, sent } = fakeSend([LIMIT, REPLY]);
  const result = await autoContinue(TIMEOUT, { send, isAuto: () => true, ui });
  assert.deepEqual(result, REPLY);
  assert.deepEqual(sent, [continueText('REQUEST_TIMEOUT'), continueText('LOOP_LIMIT')]);
  assert.match(sent[0], /요청 처리 시간 제한으로 작업이/);
  assert.match(sent[1], /도구 사용 단계 한도로 작업이/);
  assert.equal(ui.log.filter(([m]) => m === 'error').length, 2);
  assert.match(ui.log.find(([m]) => m === 'note')[1], new RegExp(`이어서 진행합니다 \\(1/${MAX_AUTO_CONTINUE_TOTAL}`));
});

test('P15 auto 모드: 진척 없이 연속 한도까지만 이어 가고 마지막 오류를 돌려줌', async () => {
  const ui = fakeUi();
  const { send, sent } = fakeSend(Array(MAX_AUTO_CONTINUE + 1).fill(LIMIT));
  const result = await autoContinue(LIMIT, { send, isAuto: () => true, ui });
  assert.deepEqual(result, LIMIT);
  assert.equal(sent.length, MAX_AUTO_CONTINUE);
  assert.match(ui.log.at(-1)[1], new RegExp(`진척 없이 ${MAX_AUTO_CONTINUE}번 이어 가 자동 이어하기를 멈춥니다`));
});

test('P15 auto 모드: 진척이 있으면 연속 횟수를 다시 세고, 모두 MAX_AUTO_CONTINUE_TOTAL번에서 멈춤', async () => {
  const more = fakeSend([...Array(MAX_AUTO_CONTINUE + 2).fill(LIMIT), REPLY]);
  const done = await autoContinue(LIMIT, { send: more.send, isAuto: () => true, ui: fakeUi(), changed: () => true });
  assert.deepEqual(done, REPLY);
  assert.equal(more.sent.length, MAX_AUTO_CONTINUE + 3);

  const ui = fakeUi();
  const endless = fakeSend(Array(MAX_AUTO_CONTINUE_TOTAL + 5).fill(LIMIT));
  const last = await autoContinue(LIMIT, { send: endless.send, isAuto: () => true, ui, changed: () => true });
  assert.deepEqual(last, LIMIT);
  assert.equal(endless.sent.length, MAX_AUTO_CONTINUE_TOTAL);
  assert.match(ui.log.at(-1)[1], new RegExp(`${MAX_AUTO_CONTINUE_TOTAL}번 이어 가 자동 이어하기를 멈춥니다`));
});

test('P15 auto 모드: 묻는 답이면 보여 준 뒤 직접 정해 진행하라고 보내고, 진척 없이 또 물으면 멈춤', async () => {
  const shown = [];
  const showReply = async (r) => shown.push(r);

  const stuck = fakeSend([ASK_AGAIN, REPLY]);
  const result = await autoContinue(ASK, { send: stuck.send, isAuto: () => true, ui: fakeUi(), showReply });
  assert.deepEqual(result, ASK_AGAIN);   // 마지막 답은 부른 쪽이 보여 준다
  assert.deepEqual(stuck.sent, [continueText(QUESTION)]);
  assert.match(stuck.sent[0], /직접 정해서 남은 작업을 이어서 진행하세요/);
  assert.match(stuck.sent[0], /되돌리기 어려운 작업.*실행하지 말고/);
  assert.deepEqual(shown, [ASK]);

  // 그 사이 진척이 있었으면 새로 물은 것으로 보고 또 이어 감
  shown.length = 0;
  const moving = fakeSend([ASK_AGAIN, REPLY]);
  const done = await autoContinue(ASK, { send: moving.send, isAuto: () => true, ui: fakeUi(), showReply,
    changed: () => true });
  assert.deepEqual(done, REPLY);
  assert.equal(moving.sent.length, 2);
  assert.deepEqual(shown, [ASK, ASK_AGAIN]);
});

test('P15 ask 모드·다른 결과면 보내지 않고, 도중에 ask로 바꾸면 멈춤', async () => {
  for (const [first, isAuto] of [[TIMEOUT, () => false], [LIMIT, () => false], [ASK, () => false],
    [REPLY, () => true], [{ type: 'interrupted' }, () => true],
    [{ type: 'error', code: 'CANCELLED', message: '취소' }, () => true],
    [{ type: 'error', code: 'MODEL_OUTPUT_LIMIT', message: '출력 한도' }, () => true]]) {
    const { send, sent } = fakeSend([REPLY]);
    assert.deepEqual(await autoContinue(first, { send, isAuto, ui: fakeUi() }), first);
    assert.equal(sent.length, 0);
  }
  let mode = 'auto';
  const { send, sent } = fakeSend([TIMEOUT, REPLY]);
  const sendThenAsk = async (t) => {
    mode = 'ask';
    return send(t);
  };
  assert.deepEqual(await autoContinue(TIMEOUT, { send: sendThenAsk, isAuto: () => mode === 'auto', ui: fakeUi() }), TIMEOUT);
  assert.equal(sent.length, 1);
});

test('P15 묻는 답 판별: 코드 블록을 뺀 마지막 세 문장', () => {
  assert.equal(asksUser('다음 단계로 진행할까요? (예: 프론트엔드 UI 구현 시작)'), true);
  // chat 122: 묻고 나서 두 문장을 더 썼다
  assert.equal(asksUser('구체적으로 어떤 부분을 먼저 진행할까요? 만약 제가 판단하여 진행하기를 원하신다면, '
    + '테스트 환경 구축을 먼저 시도하겠습니다.\n\n진행할 작업이 명확하다면 말씀해 주세요.'), true);
  assert.equal(asksUser('Should I run the tests now?'), true);
  assert.equal(asksUser('작업을 마쳤습니다. 더 필요한 작업이 있으시면 말씀해 주세요!'), false);
  assert.equal(asksUser('수정했습니다.\n```js\n// 어느 쪽으로 할까요?\n```'), false);
  assert.equal(asksUser('왜 실패했을까요? 원인은 경로였습니다. 경로를 고쳤습니다. 테스트가 통과했습니다.'), false);
  assert.equal(asksUser(undefined), false);
});
