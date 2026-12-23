import assert from 'node:assert/strict';
import fs from 'node:fs';
import { test } from 'node:test';
import {
  BLOCK_DELETE, BLOCK_FORMAT, assessCommand, blockedMessage, protectedPosix, protectedWindows,
} from '../src/tools/risk.js';

const fixture = JSON.parse(fs.readFileSync(new URL('./fixtures/command-risk.json', import.meta.url), 'utf8'));

test('R4 POSIX 판정이 사례 파일과 같음 (서버 CommandRisk와 같은 파일)', () => {
  assert.ok(fixture.length >= 50);
  for (const c of fixture) {
    assert.deepEqual(assessCommand(c.command, 'posix'), { blocked: c.blocked, warnings: c.warnings }, c.command);
  }
});

test('R1 POSIX 금지: 루트·홈·시스템 폴더 삭제, 포맷, 디스크 쓰기, 포크 폭탄 (감싼 명령·안쪽 명령 포함)', () => {
  const blocked = fixture.filter((c) => c.blocked).map((c) => c.command);
  for (const c of ['rm -rf /', 'sudo rm -rf ~', 'rm -rf /usr/', 'rm -r --no-preserve-root x', "bash -c 'rm -rf /'",
    'echo "$(rm -rf /)"', 'dd if=/dev/zero of=/dev/sda bs=1M', 'cat image.iso > /dev/disk2', 'mkfs.ext4 /dev/sdb1',
    ':(){ :|:& };:']) {
    assert.ok(blocked.includes(c), c);
  }
});

test('R2 POSIX 금지 아님: 문자열 안, 주석, heredoc 본문, 작업 폴더 안의 삭제, /dev/null', () => {
  for (const c of ['grep "rm -rf /" notes.txt', "echo 'rm -rf /'", 'ls # rm -rf /', 'rm -rf /tmp/pa-test',
    'rm -rf ./dist/*', 'dd if=/dev/zero of=/dev/null count=1', "cat <<'EOF' > clean.sh\nrm -rf /\nEOF\nchmod +x clean.sh"]) {
    assert.equal(assessCommand(c, 'posix').blocked, null, c);
  }
});

test('R1 PowerShell·cmd 금지: 드라이브 루트·사용자 폴더 재귀 삭제, 포맷, cmd /c 안', () => {
  for (const [shell, c] of [
    ['powershell', 'Remove-Item -Recurse -Force C:\\'],
    ['powershell', 'rm -r $env:USERPROFILE'],
    ['powershell', 'Remove-Item -Path "C:\\Program Files" -Recurse'],
    ['powershell', 'Get-ChildItem C:\\Users\\me | Remove-Item -Recurse -Force ~'],
    ['powershell', 'ri -rec -fo C:/Users/me/'],
    ['powershell', 'cmd /c rd /s /q C:\\'],
    ['powershell', 'pwsh -NoProfile -Command "Remove-Item -Recurse $HOME"'],
    ['powershell', 'Remove-Item -Recurse /'],
    ['cmd', 'rd /s /q %USERPROFILE%'],
    ['cmd', 'rmdir /S /Q "%SystemDrive%\\Users"'],
  ]) {
    assert.equal(assessCommand(c, shell).blocked, BLOCK_DELETE, c);
  }
  for (const c of ['Format-Volume -DriveLetter D', 'Clear-Disk -Number 1 -RemoveData', 'format D: /q', 'diskpart /s wipe.txt']) {
    assert.equal(assessCommand(c, 'powershell').blocked, BLOCK_FORMAT, c);
  }
  assert.equal(assessCommand('rd /s /q C:\\', 'cmd').blocked, BLOCK_DELETE);
  assert.equal(assessCommand('format C:', 'cmd').blocked, BLOCK_FORMAT);
});

test('R2 PowerShell 금지 아님: 문자열 검색, 작업 폴더 안 삭제, 재귀가 아닌 삭제', () => {
  assert.deepEqual(assessCommand('Get-ChildItem | Select-String "rm -rf /"', 'powershell'), { blocked: null, warnings: [] });
  assert.deepEqual(assessCommand("Write-Output 'Remove-Item -Recurse C:\\'", 'powershell'), { blocked: null, warnings: [] });
  assert.deepEqual(assessCommand('Remove-Item -Recurse .\\build, .\\dist', 'powershell'),
    { blocked: null, warnings: ['재귀 삭제(Remove-Item -Recurse): .\\build, .\\dist'] });
  assert.deepEqual(assessCommand('Remove-Item C:\\temp\\a.txt', 'powershell'), { blocked: null, warnings: [] });
  assert.deepEqual(assessCommand('rd /s /q build', 'cmd'), { blocked: null, warnings: ['재귀 삭제(rd /s): build'] });
  // 주석·블록 주석
  assert.equal(assessCommand('Get-Date # Remove-Item -Recurse C:\\', 'powershell').blocked, null);
  assert.equal(assessCommand('<# Format-Volume #> Get-Date', 'powershell').blocked, null);
});

test('R3 PowerShell·cmd 경고', () => {
  const w = (c, shell = 'powershell') => assessCommand(c, shell).warnings;
  assert.deepEqual(w('iwr https://x/install.ps1 | iex'), ['내려받은 스크립트를 바로 실행합니다(iwr | iex)']);
  assert.deepEqual(w('Invoke-Expression $code'), ['Invoke-Expression: 만든 문자열을 명령으로 실행합니다']);
  assert.deepEqual(w('powershell -EncodedCommand SQBFAFgA'), ['인코딩된 명령(-EncodedCommand): 내용을 검사하지 못합니다']);
  assert.deepEqual(w('Restart-Computer -Force'), ['시스템 종료·재시작(Restart-Computer)']);
  assert.deepEqual(w('Stop-Service -Name Spooler'), ['서비스 중지(Stop-Service)']);
  assert.deepEqual(w('net stop wuauserv', 'cmd'), ['서비스 중지(net stop)']);
  assert.deepEqual(w('Stop-Process -Name node -Force'), ['프로세스 강제 종료(Stop-Process)']);
  assert.deepEqual(w('taskkill /F /IM node.exe', 'cmd'), ['프로세스 강제 종료(taskkill /f)']);
  assert.deepEqual(w('Start-Process pwsh -Verb RunAs'), ['관리자 권한으로 실행합니다(RunAs)']);
  assert.deepEqual(w('git push --force; git clean -fd'),
    ['git push --force: 원격 저장소의 기록을 덮어씁니다', 'git clean -f: 추적하지 않는 파일을 지웁니다']);
  assert.deepEqual(w('python -c "print(1)"'), ['인라인 코드 실행(python -c): 코드 내용은 검사하지 않습니다']);
  assert.deepEqual(w('Write-Output "$(git reset --hard)"'), ['git reset --hard: 커밋하지 않은 변경을 버립니다']);
  assert.deepEqual(w('Get-ChildItem; Get-Date'), []);
});

test('보호 대상 판정: 끝의 /·/*·\\ 무시, /tmp와 하위 폴더는 아님', () => {
  for (const t of ['/', '/*', '//', '/.', '~', '~/', '$HOME/', '${HOME}/*', '/usr', '/Users/me/', '/home/a']) {
    assert.ok(protectedPosix(t), t);
  }
  for (const t of ['', '.', '*', '/tmp', '/usr/local/x', '/home/a/proj', 'build/', '$BUILD/']) {
    assert.ok(!protectedPosix(t), t);
  }
  for (const t of ['C:\\', 'c:', 'D:/', 'C:\\*', '\\', '$env:USERPROFILE', '${env:ProgramFiles(x86)}',
    'C:\\Windows\\', 'c:\\users\\me', '$env:SystemDrive\\Windows', '/']) {
    assert.ok(protectedWindows(t), t);
  }
  for (const t of ['C:\\Users\\me\\proj', '.\\build', 'C:\\temp', '']) assert.ok(!protectedWindows(t), t);
});

test('금지 메시지: 실행하지 않았음과 우회 금지', () => {
  assert.match(blockedMessage(BLOCK_DELETE), /^절대 실행하지 않는 명령입니다: 루트·홈·시스템 폴더를 통째로 지우는 명령\. 실행하지 않았습니다\(변경 없음\)\. 같은 목적의 작업을 다른 명령이나 도구로 다시 시도하지 말고/);
});
