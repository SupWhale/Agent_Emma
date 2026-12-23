import assert from 'node:assert/strict';
import { PassThrough, Writable } from 'node:stream';
import { test } from 'node:test';
import { InputFilter, PASTE_NEWLINE, toMessage } from '../src/input.js';
import { TerminalUi } from '../src/ui.js';

/** 시간과 타이머를 손으로 움직이는 필터. feed(text, ms): ms만큼 지난 뒤 입력. */
function harness() {
  let now = 0;
  const timers = [];
  const out = [];
  let toggles = 0;
  const f = new InputFilter({
    onShiftTab: () => { toggles++; },
    now: () => now,
    setTimer: (fn, ms) => { const t = { at: now + ms, fn }; timers.push(t); return t; },
    clearTimer: (t) => { const i = timers.indexOf(t); if (i >= 0) timers.splice(i, 1); },
  });
  f.on('data', (d) => out.push(d.toString()));
  const advance = (ms) => {
    now += ms;
    for (const t of timers.filter((x) => x.at <= now)) {
      timers.splice(timers.indexOf(t), 1);
      t.fn();
    }
  };
  return {
    feed(data, afterMs = 0) {
      advance(afterMs);
      f.write(typeof data === 'string' ? Buffer.from(data) : data);
    },
    advance,
    text: () => out.join(''),
    toggles: () => toggles,
  };
}

test('붙여넣은 여러 줄은 ↵로 묶고, 끝의 줄바꿈도 보내지 않음 (사용자가 Enter를 눌러야 보냄)', () => {
  const h = harness();
  h.feed('엠마 이 폴더 모드들 중\n## 4. 피격 감지 위험\n1. 발사체 4종\n');
  h.advance(100);
  assert.equal(h.text(), `엠마 이 폴더 모드들 중${PASTE_NEWLINE}## 4. 피격 감지 위험${PASTE_NEWLINE}1. 발사체 4종${PASTE_NEWLINE}`);
  assert.equal(h.text().includes('\r'), false);
  // 잠시 뒤 사용자가 Enter
  h.feed('\r', 2000);
  h.advance(100);
  assert.ok(h.text().endsWith('\r'));
});

test('Windows처럼 한 줄씩 나뉘어 와도(CRLF, 몇 ms 간격) 한 줄로 묶음', () => {
  const h = harness();
  h.feed('첫 줄\r\n');
  h.feed('둘째 줄\r\n', 3);
  h.feed('셋째 줄', 3);
  h.advance(100);
  assert.equal(h.text(), `첫 줄${PASTE_NEWLINE}둘째 줄${PASTE_NEWLINE}셋째 줄`);
});

test('직접 친 Enter는 잠깐 보류했다가 그대로 넘김, \\r\\n이 나뉘어 와도 Enter 하나', () => {
  const h = harness();
  h.feed('안녕\r');
  assert.equal(h.text(), '안녕');
  h.advance(100);
  assert.equal(h.text(), '안녕\r');

  const h2 = harness();
  h2.feed('y\r');
  h2.feed('\n', 1);
  h2.advance(100);
  assert.equal(h2.text(), 'y\r');
});

test('여러 줄 붙여넣기 뒤 잠시 쉬고 친 Enter는 보냄 (붙여넣기 상태가 남지 않음)', () => {
  const h = harness();
  h.feed('a\nb');
  h.feed('\r', 1000);
  h.advance(100);
  assert.equal(h.text(), `a${PASTE_NEWLINE}b\r`);
});

test('묶음 경계에서 잘린 UTF-8 글자도 깨지지 않음, Shift+Tab은 가로챔', () => {
  const h = harness();
  const bytes = Buffer.from('변경 스크립트');
  h.feed(bytes.subarray(0, 2));   // '변'(3바이트)의 중간에서 자름
  h.feed(bytes.subarray(2));
  h.feed('\x1b[Z');
  assert.equal(h.text(), '변경 스크립트');
  assert.equal(h.toggles(), 1);
});

test('보낼 때 ↵를 줄바꿈으로 되돌림', () => {
  assert.equal(toMessage(` 첫 줄${PASTE_NEWLINE}둘째 줄${PASTE_NEWLINE} `), '첫 줄\n둘째 줄');
  assert.equal(toMessage('  한 줄  '), '한 줄');
});

test('터미널 화면: 여러 줄을 붙여넣으면 한 번의 입력(한 메시지)이 됨', async () => {
  const stdin = new PassThrough();
  stdin.isTTY = true;
  stdin.setRawMode = () => {};
  const stdout = new Writable({ write(c, e, cb) { cb(); } });
  stdout.isTTY = true;
  stdout.columns = 80;
  const ui = new TerminalUi({ stdin, stdout, env: { NO_COLOR: '' } });
  const line = ui.prompt('› ');
  stdin.write('첫 줄\r\n둘째 줄\r\n셋째 줄\r\n');
  await new Promise((r) => setTimeout(r, 80));
  assert.equal(ui.lines.length, 0);   // 붙여넣기만으로는 보내지지 않음
  stdin.write('\r');
  assert.equal(toMessage(await line), '첫 줄\n둘째 줄\n셋째 줄');
  ui.rl.close();
});
