import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { buildPreview } from '../src/approval.js';
import { isWindows, resolveShell } from '../src/platform.js';
import { checkTool } from '../src/tools/check.js';
import { insertEdit, matchEdit } from '../src/tools/editmatch.js';
import { ToolRunner } from '../src/tools/index.js';
import { KEEP_FILES, OUT_DIR, OutputSpill } from '../src/tools/outputs.js';
import { readWindow } from '../src/tools/readwindow.js';
import { hasPython } from '../src/tools/syntax.js';
import { rejectsWithCode, tempDir } from './helpers.js';

const fixture = (name) => JSON.parse(fs.readFileSync(new URL(`./fixtures/${name}`, import.meta.url), 'utf8'));

function runner(maxOutputChars = 8000) {
  const root = tempDir();
  return { root, r: new ToolRunner({ root, shell: resolveShell(), maxOutputChars }) };
}

test('E1 공백 허용 맞추기가 사례 파일과 같음 (서버 EditMatch와 같은 파일)', () => {
  const cases = fixture('edit-match.json');
  assert.ok(cases.length >= 14);
  for (const c of cases) {
    if (c.error) {
      assert.throws(() => matchEdit(c.text, c.old_str, c.new_str), (e) => e.code === c.error && e.message === c.message, c.name);
    } else {
      const m = matchEdit(c.text, c.old_str, c.new_str);
      assert.deepEqual({ updated: m.updated, line: m.line, mode: m.mode }, { updated: c.updated, line: c.line, mode: c.mode }, c.name);
    }
  }
});

test('E3 끼워 넣기가 사례 파일과 같음 (서버 EditMatch.insert와 같은 파일)', () => {
  const cases = fixture('edit-insert.json');
  assert.ok(cases.length >= 15);
  for (const c of cases) {
    const after = c.insert_after !== undefined;
    const call = () => insertEdit(c.text, after ? c.insert_after : c.insert_before, c.new_str, after);
    if (c.error) {
      assert.throws(call, (e) => e.code === c.error && e.message === c.message, c.name);
    } else {
      const m = call();
      assert.deepEqual({ updated: m.updated, line: m.line, mode: m.mode, warning: m.warning },
        { updated: c.updated, line: c.line, mode: c.mode, warning: c.warning ?? null }, c.name);
    }
  }
});

test('E3 file_edit 끼워 넣기: 기존 줄은 그대로, 결과 inserted·line, CRLF 유지, 승인 화면과 미리 확인', async () => {
  const { root, r } = runner();
  const file = path.join(root, 'main.js');
  fs.writeFileSync(file, 'function createWindow() {\r\n  win.loadFile(INDEX);\r\n}\r\n');
  const args = { path: 'main.js', insert_after: 'win.loadFile(INDEX);', new_str: '  if (SMOKE) {\n    log("SMOKE_OK");\n  }' };

  const preview = buildPreview('file_edit', args, r);
  assert.deepEqual(preview, ['main.js  (3번째 줄에 넣음)', '+   if (SMOKE) {', '+     log("SMOKE_OK");', '+   }']);
  const check = await checkTool('file_edit', args, r);
  assert.deepEqual(check.warnings, []);
  assert.match(check.diff, /^ {3}win\.loadFile\(INDEX\);\n\+ {2}if \(SMOKE\) \{\n/m);

  assert.deepEqual(JSON.parse(await r.run('file_edit', args)), { inserted: 3, line: 3 });
  assert.equal(fs.readFileSync(file, 'utf8'),
    'function createWindow() {\r\n  win.loadFile(INDEX);\r\n  if (SMOKE) {\r\n    log("SMOKE_OK");\r\n  }\r\n}\r\n');
});

test('E3 file_edit 끼워 넣기: 기준 줄을 new_str에 다시 쓰면 중복 경고, 인자 규칙', async () => {
  const { root, r } = runner();
  fs.writeFileSync(path.join(root, 'p.cjs'), 'expose({\n  openFolder: () => invoke(\'open-folder\'),\n});\n');
  const repeat = await checkTool('file_edit', { path: 'p.cjs', insert_after: "openFolder: () => invoke('open-folder'),",
    new_str: "  openFolder: () => invoke('open-folder'),\n  sendText: (t) => invoke('send', t)," }, r);
  assert.deepEqual(repeat.warnings,
    ["new_str 앞 1줄이 넣는 자리 바로 앞의 기존 줄과 같아, 적용하면 중복됩니다: `openFolder: () => invoke('open-folder'),`"]);

  const call = (args) => planEditThrows(r, { path: 'p.cjs', new_str: 'x', ...args });
  assert.equal(call({ insert_after: 'expose', insert_before: '});' }), 'insert_after와 insert_before는 함께 쓸 수 없습니다. 하나만 주세요');
  assert.match(call({ insert_after: 'expose', old_str: 'expose' }), /^old_str과 insert_after·insert_before는 함께 쓸 수 없습니다/);
  assert.equal(call({ old_str: '' }), 'old_str은 비어 있을 수 없습니다');
  // 빈 문자열 인자는 주지 않은 것으로 봄 (모든 항목을 채워 보내는 모델)
  assert.deepEqual(JSON.parse(await r.run('file_edit', { path: 'p.cjs', old_str: '', insert_after: '', insert_before: '});',
    new_str: '  // end' })), { inserted: 1, line: 3 });
  assert.deepEqual(JSON.parse(await r.run('file_edit', { path: 'p.cjs', old_str: '// end', new_str: '// 끝',
    insert_after: '', insert_before: '' })), { replaced: 1, line: 3 });
});

/** file_edit 인자 오류(INVALID_ARGUMENTS)의 메시지. */
function planEditThrows(r, args) {
  try {
    buildPreview('file_edit', args, r);
  } catch (e) {
    assert.equal(e.code, 'INVALID_ARGUMENTS');
    return e.message;
  }
  throw new Error('INVALID_ARGUMENTS가 나지 않았습니다');
}

test('R1 이어 읽기가 사례 파일과 같음 (서버 FileWindow와 같은 파일)', () => {
  const dir = tempDir();
  for (const c of fixture('file-read.json')) {
    const file = path.join(dir, 'f.txt');
    fs.writeFileSync(file, c.content);
    assert.deepEqual(readWindow(file, { offset: c.offset ?? 1, limit: c.limit ?? Infinity, budget: c.budget }),
      { text: c.text, full: c.full }, c.name);
  }
});

test('R1 100MB를 넘으면 줄 수를 "이상"으로', () => {
  const file = path.join(tempDir(), 'f.txt');
  fs.writeFileSync(file, 'a\nb\nc\nd\n');
  assert.equal(readWindow(file, { offset: 1, limit: 1, budget: 100, maxScanBytes: 4 }).text, 'a\n[전체 2줄 이상 중 1~1줄입니다. 이어서 읽으려면 offset_line: 2]');
});

test('E2 file_edit 결과: 줄 번호, 공백을 무시했으면 matched·diff, 미리보기 경고', async () => {
  const { root, r } = runner();
  fs.writeFileSync(path.join(root, 'a.py'), 'if x:\n\ty = 1\n\tz = 2\n');
  const check = await checkTool('file_edit', { path: 'a.py', old_str: '    y = 1', new_str: '    y = 10' }, r);
  assert.equal(check.warnings[0], 'old_str과 정확히 같은 곳이 없어 공백·들여쓰기 차이를 무시하고 2번째 줄에 맞췄습니다. diff를 확인하세요');
  assert.match(check.diff, /-\ty = 1\n\+\ty = 10/);
  const preview = buildPreview('file_edit', { path: 'a.py', old_str: '    y = 1', new_str: '    y = 10' }, r);
  assert.deepEqual(preview.slice(1, 3), ['- \ty = 1', '+ \ty = 10']);
  assert.match(preview.at(-1), /^⚠ old_str과 정확히 같은 곳이 없어/);

  const res = JSON.parse(await r.run('file_edit', { path: 'a.py', old_str: '    y = 1', new_str: '    y = 10' }));
  assert.equal(res.replaced, 1);
  assert.equal(res.line, 2);
  assert.equal(res.matched, 'whitespace');
  assert.match(res.diff, /^--- a\/a\.py\n\+\+\+ b\/a\.py\n@@ /);
  assert.equal(fs.readFileSync(path.join(root, 'a.py'), 'utf8'), 'if x:\n\ty = 10\n\tz = 2\n');
  assert.deepEqual(JSON.parse(await r.run('file_edit', { path: 'a.py', old_str: '\tz = 2', new_str: '\tz = 3' })),
    { replaced: 1, line: 3 });
});

test('N1 읽기 확인: 읽지 않은·일부만 읽은·읽은 뒤 바뀐 파일 덮어쓰기는 NOT_READ, 전체를 읽었거나 엠마가 쓴 파일은 통과', async () => {
  const { root, r } = runner();
  const file = path.join(root, 'a.txt');
  fs.writeFileSync(file, 'one\ntwo\nthree\n');
  const write = (content, extra = {}) => r.run('file_write', { path: 'a.txt', content, ...extra });

  await rejectsWithCode(assert, () => write('x\n'), 'NOT_READ');
  assert.throws(() => buildPreview('file_write', { path: 'a.txt', content: 'x' }, r), (e) => e.code === 'NOT_READ');
  await r.run('file_read', { path: 'a.txt', offset_line: 2 });
  await rejectsWithCode(assert, () => write('x\n'), 'NOT_READ');           // 일부만 읽음
  await r.run('file_read', { path: 'a.txt' });
  assert.equal(await write('x\n'), '{"written_bytes":2}');
  assert.equal(await write('y\n'), '{"written_bytes":2}');                 // 엠마가 쓴 뒤
  await new Promise((res) => setTimeout(res, 20));
  fs.writeFileSync(file, 'changed by user\n');
  await rejectsWithCode(assert, () => write('z\n'), 'NOT_READ');           // 읽은 뒤 바뀜
  assert.ok(JSON.parse(await write('more\n', { append: true })).appended); // 이어 쓰기는 확인하지 않음
  assert.equal(await r.run('file_write', { path: 'new.txt', content: 'n' }), '{"written_bytes":1}');

  fs.writeFileSync(path.join(root, 'b.txt'), 'b1\n');
  await r.run('file_edit', { path: 'b.txt', old_str: 'b1', new_str: 'b2' });
  assert.equal(await r.run('file_write', { path: 'b.txt', content: 'b3\n' }), '{"written_bytes":3}');   // 엠마가 고친 뒤
});

test('Y1 구문 검사: JSON은 쓰기 전 경고와 결과의 syntax_error, 주석 있는 JSON은 통과, Python은 있을 때만', async (t) => {
  const { root, r } = runner();
  const bad = await checkTool('file_write', { path: 'c.json', content: '{"a": 1,,}' }, r);
  assert.match(bad.warnings.at(-1), /^쓰면 JSON 구문 오류: /);
  const res = JSON.parse(await r.run('file_write', { path: 'c.json', content: '{"a": 1,,}' }));
  assert.match(res.syntax_error, /^JSON 구문 오류: /);
  assert.equal(fs.readFileSync(path.join(root, 'c.json'), 'utf8'), '{"a": 1,,}');   // 되돌리지 않음
  const jsonc = JSON.parse(await r.run('file_write', { path: 'tsconfig.json', content: '{\n  "a": [1, 2,],\n}\n' }));
  assert.equal(jsonc.syntax_error, undefined);
  const commented = JSON.parse(await r.run('file_write', { path: 'cfg.json', content: '{\n  // 주석\n  "a": 1,\n}\n' }));
  assert.equal(commented.syntax_error, undefined);
  assert.equal(JSON.parse(await r.run('file_write', { path: 'n.txt', content: '{' })).syntax_error, undefined);

  fs.writeFileSync(path.join(root, 'd.json'), '{"a": 1}\n');
  const edited = JSON.parse(await r.run('file_edit', { path: 'd.json', old_str: '"a": 1', new_str: '"a": 1,' }));
  assert.match(edited.syntax_error, /^JSON 구문 오류: /);

  if (!hasPython()) {
    t.diagnostic('Python이 없어 .py 검사는 건너뜀');
    return;
  }
  const py = JSON.parse(await r.run('file_write', { path: 'e.py', content: 'def f(:\n    pass\n' }));
  assert.match(py.syntax_error, /^Python 구문 오류: .+ \(1번째 줄\)$/);
  assert.equal(JSON.parse(await r.run('file_write', { path: 'g.py', content: 'x = 1\n' })).syntax_error, undefined);
  assert.equal(fs.existsSync(path.join(root, '__pycache__')), false);
});

const printLines = (n) => (isWindows
  ? `1..${n} | ForEach-Object { "line $_ of output" }`
  : `i=1; while [ $i -le ${n} ]; do echo "line $i of output"; i=$((i+1)); done`);

test('O1 잘린 셸 출력은 .pa/out/에 전체를 저장하고 output_file·output_lines, 결과는 한도 안', async () => {
  const { root, r } = runner(600);
  const res = JSON.parse(await r.run('shell_exec', { command: printLines(300) }, { timeoutMs: 20000 }));
  assert.match(res.output_file, /^\.pa\/out\/\d{8}-\d{6}-[0-9a-f]{4}\.log$/);
  assert.equal(res.output_lines, 300);
  assert.match(res.stdout, /\[truncated \d+ chars\]/);
  const saved = fs.readFileSync(path.join(root, res.output_file), 'utf8').replace(/\r\n/g, '\n');
  assert.equal(saved.split('\n')[299], 'line 300 of output');
  assert.equal(fs.readFileSync(path.join(root, '.pa', '.gitignore'), 'utf8'), '*\n');
  // 엠마는 file_read로 그 파일의 필요한 줄만 읽는다
  assert.equal(await r.run('file_read', { path: res.output_file, offset_line: 150, limit_lines: 1 }),
    'line 150 of output\n[전체 300줄 중 150~150줄입니다. 이어서 읽으려면 offset_line: 151]');
});

test('O2 잘리지 않으면 저장하지 않고, 시간 초과면 저장하지 않음', async () => {
  const { root, r } = runner(8000);
  const res = JSON.parse(await r.run('shell_exec', { command: printLines(3) }, { timeoutMs: 20000 }));
  assert.equal(res.output_file, undefined);
  assert.equal(fs.existsSync(path.join(root, OUT_DIR)), false);
  const slow = isWindows ? `${printLines(2000)}; Start-Sleep 30` : `${printLines(2000)}; sleep 30`;
  await rejectsWithCode(assert, () => r.run('shell_exec', { command: slow }, { timeoutMs: isWindows ? 6000 : 2000 }), 'TIMEOUT');
  assert.deepEqual(fs.existsSync(path.join(root, OUT_DIR)) ? fs.readdirSync(path.join(root, OUT_DIR)) : [], []);
});

test('O3 보관: 7일 지난 파일과 최근 50개 밖은 지우고, 저장 한도를 넘으면 끝에 표시', () => {
  const root = tempDir();
  const dir = path.join(root, OUT_DIR);
  fs.mkdirSync(dir, { recursive: true });
  const now = Date.now();
  for (let i = 0; i < 55; i++) {
    const p = path.join(dir, `old-${String(i).padStart(2, '0')}.log`);
    fs.writeFileSync(p, 'x');
    const t = (now - (i < 5 ? 8 * 24 * 3600 * 1000 : i * 1000)) / 1000;
    fs.utimesSync(p, t, t);
  }
  fs.writeFileSync(path.join(dir, 'keep.txt'), 'not a log');
  const spill = new OutputSpill(root, { maxBytes: 10, memoryBytes: 4 });
  spill.push(Buffer.from('0123456789abcdef\n'));
  const saved = spill.finish(true);
  const logs = fs.readdirSync(dir).filter((n) => n.endsWith('.log'));
  assert.equal(logs.length, KEEP_FILES);
  assert.ok(logs.includes(path.basename(saved.file)));
  assert.ok(!logs.some((n) => ['old-00.log', 'old-04.log', 'old-54.log'].includes(n)));
  assert.ok(fs.existsSync(path.join(dir, 'keep.txt')));
  assert.equal(fs.readFileSync(path.join(root, saved.file), 'utf8'), '0123456789\n[출력이 20MB를 넘어 이후는 저장하지 않았습니다]\n');
  assert.equal(saved.lines, 2);
});

test('O4 file_search는 .pa를 보지 않음', async () => {
  const { root, r } = runner();
  fs.mkdirSync(path.join(root, OUT_DIR), { recursive: true });
  fs.writeFileSync(path.join(root, OUT_DIR, 'x.log'), 'needle\n');
  fs.writeFileSync(path.join(root, 'a.txt'), 'needle\n');
  const found = JSON.parse(await r.run('file_search', { pattern: 'needle' }));
  assert.deepEqual(found.matches.map((m) => m.path), ['a.txt']);
});
