import assert from 'node:assert/strict';
import { test } from 'node:test';
import { toHttpBase, toWebSocketUrl } from '../src/config.js';
import { PassThrough, Writable } from 'node:stream';
import { TerminalUi, factLines, sanitize, summarizeResult, summarizeToolErrors, useColor } from '../src/ui.js';

/** 터미널처럼 동작하는 입출력으로 만든 TerminalUi와 출력 기록. 색상은 기본으로 끈다. */
function ttyUi(env = { NO_COLOR: '' }) {
  const stdin = new PassThrough();
  stdin.isTTY = true;
  stdin.setRawMode = () => {};
  let written = '';
  const stdout = new Writable({ write(chunk, enc, cb) { written += chunk.toString(); cb(); } });
  stdout.isTTY = true;
  stdout.columns = 80;
  const ui = new TerminalUi({ stdin, stdout, env });
  return { ui, out: () => written, close: () => { ui.rl.close(); } };
}

test('P8 제어 문자(ESC 등) 제거, 줄바꿈·탭 유지', () => {
  assert.equal(sanitize('a\x1b[31mred\x1b[0m\tb\nc\x07\x9b'), 'a[31mred[0m\tb\nc');
});

test('P8 NO_COLOR·비 TTY에서 색상 끔', () => {
  assert.equal(useColor({ isTTY: true }, {}), true);
  assert.equal(useColor({ isTTY: true }, { NO_COLOR: '' }), false);
  assert.equal(useColor({ isTTY: false }, {}), false);
});

test('실행되지 않았거나 실패한 도구 요약', () => {
  assert.equal(summarizeToolErrors([
    { name: 'file_edit', error: 'REJECTED' }, { name: 'file_edit', error: 'REJECTED' },
    { name: 'ssh_exec', error: 'TIMEOUT' }]), 'file_edit(REJECTED) ×2, ssh_exec(TIMEOUT)');
  assert.equal(summarizeToolErrors([]), '');
});

test('실제 실행 결과 표시: 도구를 썼으면 변경 내역을 항상, 실패가 있으면 경고', () => {
  assert.deepEqual(factLines({ toolCount: 0 }), []);
  assert.deepEqual(factLines({ toolCount: 2, changes: [] }), ['✎ 실제로 실행된 변경: 없음']);
  assert.deepEqual(factLines({ toolCount: 3, changes: [{ name: 'file_edit', target: 'calc.py' }, { name: 'worker_file', target: '위임' }] }),
    ['✎ 실제로 실행된 변경: calc.py(file_edit), 위임(worker_file)']);
  const lines = factLines({ toolCount: 1, changes: [], toolErrors: [{ name: 'file_edit', error: 'REJECTED' }] });
  assert.equal(lines.length, 2);
  assert.match(lines[1], /^⚠ 실행되지 않았거나 실패한 작업: file_edit\(REJECTED\)/);
});

test('결과 요약과 서버 주소 변환', () => {
  assert.equal(summarizeResult('shell_exec', '{"exit_code":0,"stdout":"","stderr":""}'), 'exit 0');
  assert.equal(summarizeResult('shell_exec', '{"exit_code":1,"stdout":"","stderr":"","output_file":".pa/out/a.log","output_lines":9}'),
    'exit 1 · 전체 출력 .pa/out/a.log');
  assert.equal(summarizeResult('file_read', 'a\nb\n[전체 300줄 중 1~2줄입니다. 이어서 읽으려면 offset_line: 3]'), '1~2줄 (전체 300줄)');
  assert.equal(summarizeResult('file_read', 'a\nb'), '2줄');
  assert.equal(summarizeResult('file_edit', '{"replaced":1,"line":12,"matched":"whitespace","diff":"…"}'), '수정됨 (12번째 줄) · 공백 무시');
  assert.equal(summarizeResult('file_write', '{"written_bytes":3,"syntax_error":"JSON 구문 오류: x"}'), '3 bytes · 구문 오류');
  assert.equal(summarizeResult('file_search', '{"matches":[{},{}],"truncated":true}'), '2건 이상');
  assert.equal(toWebSocketUrl('100.1.2.3:8088', 'a b'), 'ws://100.1.2.3:8088/ws/agent?token=a+b');
  assert.equal(toWebSocketUrl('http://host:8088', 't'), 'ws://host:8088/ws/agent?token=t');
  assert.equal(toWebSocketUrl('wss://host/ws/agent', 't'), 'wss://host/ws/agent?token=t');
  // ws://에 포트가 없으면 서버 웹 포트 8088
  assert.equal(toWebSocketUrl('ws://100.1.2.3/ws/agent', 't'), 'ws://100.1.2.3:8088/ws/agent?token=t');
  assert.equal(toWebSocketUrl('100.1.2.3', 't'), 'ws://100.1.2.3:8088/ws/agent?token=t');
  assert.equal(toWebSocketUrl('myserver', 't'), 'ws://myserver:8088/ws/agent?token=t');
  assert.equal(toWebSocketUrl('ws://[fd7a::1]/ws/agent', 't'), 'ws://[fd7a::1]:8088/ws/agent?token=t');
  assert.equal(toWebSocketUrl('ws://[fd7a::1]:9000', 't'), 'ws://[fd7a::1]:9000/ws/agent?token=t');
  assert.throws(() => toWebSocketUrl('ftp://host', 't'));
});

test('HTTP 주소: ws→http, 포트 생략 시 8088, 경로·쿼리 제거', () => {
  assert.equal(toHttpBase('100.64.0.1'), 'http://100.64.0.1:8088');
  assert.equal(toHttpBase('100.64.0.1:9000'), 'http://100.64.0.1:9000');
  assert.equal(toHttpBase('ws://host:8088/ws/agent'), 'http://host:8088');
  assert.equal(toHttpBase('wss://agent.example.com'), 'https://agent.example.com');
  assert.equal(toHttpBase('https://agent.example.com:8443/x'), 'https://agent.example.com:8443');
  assert.throws(() => toHttpBase('ftp://x'), /지원하지 않는/);
});

test('실시간 답변: 조각을 이어 쓰고, 최종 답변이 같으면 다시 쓰지 않음', () => {
  const { ui, out, close } = ttyUi();
  ui.status('THINKING', '답변 작성 중 · 2자');
  ui.draft(1, '안녕');
  ui.status('THINKING', '답변 작성 중 · 5자');   // 답변을 쓰는 중에는 스피너를 그리지 않음
  ui.draft(1, '하세요');
  const before = out();
  ui.reply('안녕하세요');
  close();
  assert.equal(before.slice(before.lastIndexOf('안녕')), '안녕하세요');
  assert.equal(out().split('안녕하세요').length - 1, 1);
  assert.ok(!before.includes('5자'));
});

test('실시간 답변: 최종 답변이 다르면 새 줄에 쓰고, 다른 출력 전에는 임시 답변 줄을 끝냄', () => {
  const { ui, out, close } = ttyUi();
  ui.draft(1, '파일을 볼게요');
  ui.toolStart('file_read', { path: 'a.txt' });
  ui.draft(2, '수정했');
  ui.reply('수정하지 못했습니다');
  close();
  assert.match(out(), /파일을 볼게요\n/);
  assert.match(out(), /수정했\n수정하지 못했습니다\n/);
});

test('실시간 답변: 상태 줄에 detail을 붙여 표시', () => {
  const { ui, close } = ttyUi();
  ui.status('THINKING', 'file_write 준비 중 · 8,200자');
  assert.equal(ui.statusText, '생각 중: file_write 준비 중 · 8,200자');
  ui.status('TOOL_RUNNING');
  assert.equal(ui.statusText, '도구 실행 중');
  ui.stopStatus();
  close();
});

test('머리말·작업 호스트 시작 화면: 색을 켜면 ESC로 칠하고, 폴더 이름의 제어 문자만 지움', () => {
  const { ui, out, close } = ttyUi({});
  ui.header({ workspace: 'cart\x1b[31m-demo', chatId: 185, mode: 'ask' });
  ui.hostBanner({ name: 'pc-cart', root: '/work/cart', approval: 'local', tools: ['file_read'] });
  close();
  assert.match(out(), /\x1b\[1mpersonal-agent · cart\[31m-demo · chat 185\x1b\[0m {2}\x1b\[32m승인: 매번 물어보기\x1b\[0m\n/);
  assert.match(out(), /\x1b\[2mEnter 전송 · Shift\+Tab 승인 모드 전환 · Ctrl\+C 취소 · \/help\x1b\[0m\n/);
  assert.match(out(), /\x1b\[1m엠마 작업 호스트 · pc-cart · \/work\/cart\x1b\[0m\n/);
});

test('요청 없이 온 알림: 본문', () => {
  const { ui, out, close } = ttyUi();
  ui.notice('⏹ 백그라운드 명령 p1 끝남 (exit 0, 45초): npm test\nok');
  close();
  assert.match(out(), /⏹ 백그라운드 명령 p1 끝남 \(exit 0, 45초\): npm test\nok\n/);
});

test('P1 입력을 기다리지 않을 때 들어온 줄은 작업 중 처리기에 먼저 넘기고, 처리하지 않으면 다음 입력으로 쌓음', async () => {
  const stdin = new PassThrough();
  const stdout = new Writable({ write(chunk, enc, cb) { cb(); } });
  const ui = new TerminalUi({ stdin, stdout, env: { NO_COLOR: '' } });
  const handled = [];
  ui.onBusyLine((line) => {
    if (line.startsWith('/')) return false;
    handled.push(line);
    return true;
  });
  stdin.write('짧게 해줘\n/help\n');
  await new Promise((r) => setImmediate(r));
  assert.deepEqual(handled, ['짧게 해줘']);
  assert.equal(await ui.prompt('› '), '/help');
  // 입력을 기다리는 중이면 처리기를 거치지 않는다
  const next = ui.prompt('› ');
  stdin.write('보통 입력\n');
  assert.equal(await next, '보통 입력');
  assert.deepEqual(handled, ['짧게 해줘']);
  ui.rl.close();
});
