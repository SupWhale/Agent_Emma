import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { isWindows, resolveShell, shellEnv, windowsPowerShellEnv } from '../src/platform.js';
import { ToolRunner } from '../src/tools/index.js';
import { rejectsWithCode, tempDir } from './helpers.js';

function runner(maxOutputChars = 8000) {
  const root = tempDir();
  return { root, r: new ToolRunner({ root, shell: resolveShell(), maxOutputChars }) };
}

const sleepCmd = isWindows ? 'Start-Sleep -Seconds 30' : 'sleep 30';

test('shell_exec: 루트에서 실행하고 exit_code·stdout·stderr 반환', async () => {
  const { root, r } = runner();
  fs.writeFileSync(path.join(root, 'marker.txt'), 'x');
  const cmd = isWindows ? "Get-ChildItem -Name; [Console]::Error.Write('err'); exit 3" : 'ls; echo err 1>&2; exit 3';
  const res = JSON.parse(await r.run('shell_exec', { command: cmd }, { timeoutMs: 20000 }));
  assert.equal(res.exit_code, 3);
  assert.match(res.stdout, /marker\.txt/);
  assert.match(res.stderr, /err/);
});

test('P4 타임아웃이면 TIMEOUT이고 하위 프로세스까지 종료', async () => {
  const { root, r } = runner();
  const pidFile = path.join(root, 'child.pid');
  const cmd = isWindows
    ? `$p = Start-Process powershell -ArgumentList '-NoProfile','-Command','Start-Sleep 30' -PassThru -WindowStyle Hidden; $p.Id | Out-File -Encoding ascii child.pid; Start-Sleep 30`
    : `sleep 30 & echo $! > child.pid; wait`;
  const start = Date.now();
  await rejectsWithCode(assert, () => r.run('shell_exec', { command: cmd }, { timeoutMs: isWindows ? 4000 : 1000 }), 'TIMEOUT');
  assert.ok(Date.now() - start < 10000);
  await new Promise((res) => setTimeout(res, isWindows ? 1500 : 500));
  const pid = Number(fs.readFileSync(pidFile, 'utf8').trim());
  assert.ok(pid > 0);
  assert.throws(() => process.kill(pid, 0), 'grandchild process should be gone');
});

test('P4 취소 신호면 CANCELLED', async () => {
  const { r } = runner();
  const ac = new AbortController();
  setTimeout(() => ac.abort(), 300);
  await rejectsWithCode(assert, () => r.run('shell_exec', { command: sleepCmd }, { signal: ac.signal, timeoutMs: 20000 }), 'CANCELLED');
});

test('P4 출력 자르기와 PA_TOKEN 제거', async () => {
  const { r } = runner(400);
  process.env.PA_TOKEN = 'secret-token';
  try {
    const cmd = isWindows
      ? "'x' * 500; \"token=[$env:PA_TOKEN]\""
      : 'printf "%0.sx" $(seq 1 500); echo; echo "token=[$PA_TOKEN]"';
    const raw = await r.run('shell_exec', { command: cmd }, { timeoutMs: 20000 });
    assert.ok(raw.length <= 400, `result length ${raw.length}`);
    const res = JSON.parse(raw);
    assert.match(res.stdout, /\[truncated/);
    const env = JSON.parse(await new ToolRunner({ root: tempDir(), shell: resolveShell(), maxOutputChars: 8000 })
      .run('shell_exec', { command: isWindows ? '"token=[$env:PA_TOKEN]"' : 'echo "token=[$PA_TOKEN]"' }, { timeoutMs: 20000 }));
    assert.match(env.stdout, /token=\[\]/);
  } finally {
    delete process.env.PA_TOKEN;
  }
});

test('P10 PowerShell 한글 출력은 UTF-8로 받음', { skip: !isWindows && 'Windows 전용' }, async () => {
  const { r } = runner();
  const res = JSON.parse(await r.run('shell_exec', { command: "Write-Output '한글 출력'" }, { timeoutMs: 20000 }));
  assert.match(res.stdout, /한글 출력/);
});

test('Windows PowerShell 5.1에는 PowerShell 7 전용 모듈 폴더를 뺀 PSModulePath를 넘김', () => {
  const env = { PSModulePath: [
    'C:\\Users\\me\\Documents\\PowerShell\\Modules',
    'C:\\Program Files\\PowerShell\\Modules',
    'c:\\program files\\powershell\\7\\Modules',
    'C:\\Program Files\\PowerShell\\7-preview\\Modules\\',
    'C:\\Users\\me\\Documents\\WindowsPowerShell\\Modules',
    'C:\\Program Files\\WindowsPowerShell\\Modules',
    'C:\\WINDOWS\\system32\\WindowsPowerShell\\v1.0\\Modules',
    'C:\\Tools\\Modules',
  ].join(';'), OTHER: 'x' };
  assert.deepEqual(windowsPowerShellEnv(env).PSModulePath.split(';'), [
    'C:\\Users\\me\\Documents\\WindowsPowerShell\\Modules',
    'C:\\Program Files\\WindowsPowerShell\\Modules',
    'C:\\WINDOWS\\system32\\WindowsPowerShell\\v1.0\\Modules',
    'C:\\Tools\\Modules',
  ]);
  assert.equal(windowsPowerShellEnv(env).OTHER, 'x');
  // pwsh와 다른 셸에는 그대로
  assert.equal(shellEnv({ kind: 'powershell', name: 'pwsh' }, env), env);
  assert.equal(shellEnv({ kind: 'posix', name: 'zsh' }, env), env);
  assert.notEqual(shellEnv({ kind: 'powershell', name: 'powershell' }, env), env);
  assert.deepEqual(windowsPowerShellEnv({ PATH: 'x' }), { PATH: 'x' });
});
