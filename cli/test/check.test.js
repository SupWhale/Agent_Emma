import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { checkTool, editWarnings, posixReadOnly, splitPosix } from '../src/tools/check.js';
import { unifiedDiff } from '../src/tools/diff.js';
import { isWindows, resolveShell } from '../src/platform.js';
import { ToolRunner } from '../src/tools/index.js';
import { rejectsWithCode, tempDir } from './helpers.js';

function runner(shell = resolveShell()) {
  const root = tempDir();
  return { root, r: new ToolRunner({ root, shell }) };
}

/** old_str 위치를 찾아 editWarnings 호출. */
const warn = (original, oldStr, newStr) => editWarnings({ original, first: original.indexOf(oldStr), oldStr, newStr });

test('diff: 바뀐 부분만 문맥 3줄과 함께, 새 파일은 /dev/null, 같으면 빈 문자열', () => {
  const before = 'a\nb\nc\nd\ne\nf\ng\nh\n';
  assert.equal(unifiedDiff(before, before.replace('e\n', 'E\n'), 'x.txt'),
    '--- a/x.txt\n+++ b/x.txt\n@@ -2,7 +2,7 @@\n b\n c\n d\n-e\n+E\n f\n g\n h\n');
  assert.equal(unifiedDiff(null, 'a\nb\n', 'n.txt'), '--- /dev/null\n+++ b/n.txt\n@@ -0,0 +1,2 @@\n+a\n+b\n');
  assert.equal(unifiedDiff(before, before, 'x.txt'), '');
  // 멀리 떨어진 두 변경은 두 덩어리
  const far = Array.from({ length: 20 }, (_, i) => `l${i}`).join('\n') + '\n';
  const changed = far.replace('l1\n', 'L1\n').replace('l18\n', 'L18\n');
  assert.equal((unifiedDiff(far, changed, 'f').match(/^@@/gm) ?? []).length, 2);
});

test('file_edit 경고: old_str 바로 뒤 줄을 new_str에 다시 넣으면 중복', () => {
  const py = 'def f():\n    a = 1\n    b = 2\n    return a + b\n\nprint(f())\n';
  const w = warn(py, '    a = 1\n    b = 2', '    a = 1\n    b = 3\n    return a + b');
  assert.equal(w.length, 1);
  assert.match(w[0], /new_str 끝 1줄이 old_str 바로 뒤의 기존 줄과 같아.*return a \+ b/);
  assert.deepEqual(warn(py, '    b = 2\n', '    b = 5\n'), []);
  // 앞쪽도 같은 규칙
  const imports = 'import os\nimport sys\nprint(sys.argv)\n';
  assert.match(warn(imports, 'print(sys.argv)\n', 'import sys\nprint(sys.argv[1:])\n')[0], /new_str 앞 1줄이 old_str 바로 앞/);
  // 짧은 줄 하나(예: "}")가 겹치는 것은 흔한 정상 수정이라 경고하지 않음
  assert.deepEqual(warn('if (a) {\n  x();\n}\n', '  x();', '  x(1);\n}'), []);
});

test('file_edit 경고: 다른 이름의 줄로 바뀌어 사라지는 줄 (끼워 넣기를 바꾸기로 처리, docs/feedback/10 4.3)', () => {
  // chat 139: "이 줄 바로 아래에 넣으라"를 loadFile 줄을 지우고 그 자리에 넣음
  const main = 'function createWindow() {\n  mainWindow.loadFile(INDEX);\n}\n';
  assert.deepEqual(warn(main, '  mainWindow.loadFile(INDEX);',
    "  if (process.env.EMMA_SMOKE) {\n    mainWindow.webContents.once('did-finish-load', () => console.log('SMOKE_OK'));\n  }"),
  ['old_str에 있던 줄 1개가 new_str에서 빠져 지워집니다: `mainWindow.loadFile(INDEX);`']);
  // chat 143: preload의 openFolder 자리에 새 항목들을 씀
  const preload = "contextBridge.exposeInMainWorld('emma', {\n  openFolder: () => ipcRenderer.invoke('open-folder'),\n});\n";
  assert.deepEqual(warn(preload, "  openFolder: () => ipcRenderer.invoke('open-folder'),",
    "  sendText: (text) => ipcRenderer.invoke('send', text),\n  onReply: (cb) => ipcRenderer.on('reply', cb),"),
  ["old_str에 있던 줄 1개가 new_str에서 빠져 지워집니다: `openFolder: () => ipcRenderer.invoke('open-folder'),`"]);
  // chat 143: open-folder 핸들러를 send 핸들러로 바꿈 → 이름이 같은 줄(ipcMain.handle, return)은 고친 줄로 보지만,
  // 대화 상자를 여는 줄은 사라짐
  const handlers = "ipcMain.handle('open-folder', async () => {\n  const r = await dialog.showOpenDialog(win);\n  return r.filePaths[0];\n});\n";
  assert.deepEqual(warn(handlers, handlers.slice(0, -1),
    "ipcMain.handle('send', async (_e, text) => {\n  return controller.send(text);\n});"),
  ['old_str에 있던 줄 1개가 new_str에서 빠져 지워집니다: `const r = await dialog.showOpenDialog(win);`']);

  // 한 줄을 한 줄로 바꾼 것은 흔한 정상 수정과 모양이 같아 알리지 않음 (같은 자리의 openFolder → sendText도 diff로만 보임)
  assert.deepEqual(warn(preload, "  openFolder: () => ipcRenderer.invoke('open-folder'),",
    "  sendText: (text) => ipcRenderer.invoke('send', text),"), []);
  assert.deepEqual(warn('a.txt\ntwo\n', 'two', 'three'), []);
  // 같은 이름의 줄로 고친 것, 옮긴 줄은 지워지는 줄이 아님
  assert.deepEqual(warn('let a = 1;\nlet b = 2;\n', 'let a = 1;\nlet b = 2;', 'let a = 10;\nlet b = 20;\nlet c = 30;'), []);
  assert.deepEqual(warn('a();\nb();\n', 'a();\nb();', 'b();\na();'), []);
});

test('file_edit 경고: 지워지는 기존 줄(필드 누락), 들여쓰기만 바뀐 줄, 자리표시자', () => {
  const struct = 'Struct Data\n  int A\n  bool HasScale\n  float Scale\nEndStruct\n';
  assert.deepEqual(warn(struct, '  int A\n  bool HasScale\n  float Scale\n', '  int A\n  float Scale\n  int B\n'),
    ['old_str에 있던 줄 1개가 new_str에서 빠져 지워집니다: `bool HasScale`']);
  assert.deepEqual(warn('; comment\nint y\n', '; comment\nint y', '\t; comment\nint y = 0'),
    ['들여쓰기만 바뀐 줄 1개: `; comment`']);
  const papyrus = 'Function ApplyBody()\n  int x = 1\n  Foo(x)\nEndFunction\n';
  assert.deepEqual(warn(papyrus, '  int x = 1\n  Foo(x)\n', '  int x = 2\n  ; ... (rest of the function)\n'), [
    'old_str에 있던 줄 1개가 new_str에서 빠져 지워집니다: `Foo(x)`',
    '자리표시자로 보이는 줄이 있습니다(실제 코드가 지워질 수 있음): `; ... (rest of the function)`']);
  // 전개 연산자(...rest)는 자리표시자가 아님, 지우라고 한 전체 삭제(new_str 빈 문자열)는 경고하지 않음
  assert.deepEqual(warn('const a = {\n  b: 1,\n};\n', '  b: 1,', '  b: 1,\n  ...rest,'), []);
  assert.deepEqual(warn(struct, '  bool HasScale\n', ''), []);
});

test('tool.check file_edit: diff와 경고, 일치하지 않으면 실행 전 EDIT_MATCH_ERROR', async () => {
  const { root, r } = runner();
  fs.writeFileSync(path.join(root, 'a.py'), 'x = 1\ny = 2\n');
  const ok = await checkTool('file_edit', { path: 'a.py', old_str: 'y = 2', new_str: 'y = 3' }, r);
  assert.equal(ok.diff, '--- a/a.py\n+++ b/a.py\n@@ -1,2 +1,2 @@\n x = 1\n-y = 2\n+y = 3\n');
  assert.deepEqual(ok.warnings, []);
  await rejectsWithCode(assert, () => checkTool('file_edit', { path: 'a.py', old_str: '; ... (rest)', new_str: 'z' }, r),
    'EDIT_MATCH_ERROR');
  await rejectsWithCode(assert, () => checkTool('file_edit', { path: 'none.py', old_str: 'a', new_str: 'b' }, r),
    'FILE_NOT_FOUND');
  assert.equal(fs.readFileSync(path.join(root, 'a.py'), 'utf8'), 'x = 1\ny = 2\n');
});

test('tool.check file_write: 새 파일, 덮어쓰기 경고, 이어 쓰기 diff와 줄바꿈 경고', async () => {
  const { root, r } = runner();
  const created = await checkTool('file_write', { path: 'n.txt', content: 'a\n' }, r);
  assert.equal(created.diff, '--- /dev/null\n+++ b/n.txt\n@@ -0,0 +1,1 @@\n+a\n');
  assert.deepEqual(created.warnings, []);

  fs.writeFileSync(path.join(root, 'o.txt'), 'one\ntwo\n');
  // 읽지 않은 기존 파일 덮어쓰기는 승인 전에 NOT_READ
  await rejectsWithCode(assert, () => checkTool('file_write', { path: 'o.txt', content: 'three\n' }, r), 'NOT_READ');
  await r.run('file_read', { path: 'o.txt' });
  const over = await checkTool('file_write', { path: 'o.txt', content: 'three\n' }, r);
  assert.match(over.warnings[0], /통째로 덮어씁니다/);

  const appended = await checkTool('file_write', { path: 'o.txt', content: 'three\n', append: true }, r);
  assert.equal(appended.diff, '--- a/o.txt\n+++ b/o.txt\n@@ -1,2 +1,3 @@\n one\n two\n+three\n');
  assert.deepEqual(appended.warnings, []);
  fs.writeFileSync(path.join(root, 'p.txt'), 'no newline');
  assert.match((await checkTool('file_write', { path: 'p.txt', content: 'x', append: true }, r)).warnings[0],
    /줄바꿈으로 끝나지 않아/);
  await rejectsWithCode(assert, () => checkTool('file_write', { path: 'n.txt', content: 'a', append: 'yes' }, r),
    'INVALID_ARGUMENTS');
});

test('POSIX 읽기 전용 판정: 허용 목록 명령의 파이프만, 쓰기·연결·치환은 아님', () => {
  for (const c of ['ls -la', 'grep -rn "a|b" src | head -20', 'git status', 'git log --oneline -5',
    'tail -n 5 log.txt | sort | wc -l', 'find . -name "*.js"']) {
    assert.equal(posixReadOnly(c), true, c);
  }
  for (const c of ['rm -rf build', 'git push', 'git diff --output=x', 'find . -delete', 'find . -exec rm {} ;',
    'cat a; rm b', 'echo $(rm x)', 'echo `rm x`', 'ls || rm x', 'ls && rm x', 'echo hi > f', 'sort -o out in',
    'rg --pre ./x foo', './build.sh', 'FOO=1 ls', 'cat "unclosed']) {
    assert.equal(posixReadOnly(c), false, c);
  }
  assert.deepEqual(splitPosix(`grep 'a b' "c|d" | wc -l`), [['grep', 'a b', 'c|d'], ['wc', '-l']]);
});

test('tool.check shell_exec (POSIX): 구문 오류는 SYNTAX_ERROR, 없는 명령은 경고, 읽기 전용 여부',
  { skip: isWindows && 'POSIX 셸 전용' }, async () => {
    const { r } = runner({ cmd: '/bin/sh', kind: 'posix', name: 'sh' });
    assert.deepEqual(await checkTool('shell_exec', { command: 'ls -la | head -3' }, r), { warnings: [], read_only: true });
    assert.deepEqual(await checkTool('shell_exec', { command: 'mkdir build' }, r), { warnings: [], read_only: false });
    await rejectsWithCode(assert, () => checkTool('shell_exec', { command: 'if then' }, r), 'SYNTAX_ERROR');
    const missing = await checkTool('shell_exec', { command: 'nosuchcmd-xyz --help' }, r);
    assert.match(missing.warnings[0], /찾을 수 없는 명령: nosuchcmd-xyz/);
  });

/** 이 PC에 있는 PowerShell 전부 (Windows면 PowerShell 7과 Windows PowerShell 5.1 둘 다 확인). */
const powershells = ['pwsh', 'powershell'].filter((c) => spawnSync(c, ['-NoProfile', '-Command', 'exit 0'],
  { stdio: 'ignore' }).status === 0);

for (const pwsh of powershells) test(`tool.check shell_exec (${pwsh}): 구문 오류·없는 cmdlet·읽기 전용 판정`, async () => {
  const { root, r } = runner({ cmd: pwsh, kind: 'powershell', name: pwsh });
  fs.mkdirSync(path.join(root, 'tools'));
  fs.writeFileSync(path.join(root, 'tools', 'deploy.ps1'), 'Write-Output ok');
  // 실패하면 판정 결과 전체(경고 포함)를 보여 준다
  const expectRo = async (command, expected) => {
    const result = await checkTool('shell_exec', { command }, r);
    assert.equal(result.read_only, expected, `${pwsh} ${command} → ${JSON.stringify(result)}`);
  };

  await rejectsWithCode(assert, () => checkTool('shell_exec', { command: 'foreach ($x in 1..3) { $x } | Select-Object -First 1' }, r),
    'SYNTAX_ERROR');
  const unknown = await checkTool('shell_exec', { command: 'Get-String -Path a.txt -Pattern x' }, r);
  assert.match(unknown.warnings[0], /찾을 수 없는 명령: Get-String/);
  assert.equal(unknown.read_only, false);

  await expectRo('Get-ChildItem -Recurse | Select-String -Pattern "FF017898" | Select-Object -First 5', true);
  await expectRo('(Get-FileHash a.txt).Hash; Test-Path b.txt; gci | % { $_.Name.ToUpper() }', true);
  await expectRo('git status; git log -3 --oneline', true);
  await expectRo('Remove-Item a.txt', false);
  await expectRo('Get-Content a.txt | Set-Content b.txt', false);
  await expectRo('Get-Content a.txt > b.txt', false);
  await expectRo('Get-ChildItem | ForEach-Object { $_.Delete() }', false);
  await expectRo('[IO.File]::WriteAllText("a.txt", "x")', false);
  await expectRo('${C:\\temp\\x.txt} = "x"', false);
  await expectRo('& $cmd', false);
  await expectRo('git push', false);
  const script = await checkTool('shell_exec', { command: 'tools\\deploy.ps1 -Status' }, r);
  assert.deepEqual(script, { warnings: [], read_only: false });
});

if (powershells.length === 0) test('tool.check shell_exec (PowerShell)', { skip: 'PowerShell 없음' }, () => {});
