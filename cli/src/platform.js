import { spawn, spawnSync } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

export const isWindows = process.platform === 'win32';

/**
 * 작업 디렉터리 식별 키: SHA-256(호스트명 + '\0' + 실제 경로)의 16진수 앞 16자.
 * 같은 이름의 다른 폴더를 구분하면서 경로 자체는 서버에 보내지 않는다.
 */
export function workspaceKey(root, hostname = os.hostname()) {
  const real = fs.realpathSync.native(root);
  return crypto.createHash('sha256').update(`${hostname}\0${real}`).digest('hex').slice(0, 16);
}

/** 설정 디렉터리. Windows: %APPDATA%\personal-agent, 그 외: $XDG_CONFIG_HOME 또는 ~/.config/personal-agent */
export function configDir(env = process.env) {
  if (isWindows) {
    return path.join(env.APPDATA || path.join(os.homedir(), 'AppData', 'Roaming'), 'personal-agent');
  }
  return path.join(env.XDG_CONFIG_HOME || path.join(os.homedir(), '.config'), 'personal-agent');
}

function commandExists(cmd) {
  const r = spawnSync(isWindows ? 'where' : 'which', [cmd], { stdio: 'ignore', windowsHide: true });
  return r.status === 0;
}

/**
 * shell_exec에 사용할 셸.
 * kind: posix(-c), powershell(-Command), cmd(/c)
 */
export function resolveShell(override, env = process.env) {
  const cmd = override || (isWindows ? (commandExists('pwsh') ? 'pwsh' : 'powershell.exe') : env.SHELL || '/bin/sh');
  return { cmd, kind: shellKind(cmd), name: path.basename(cmd).replace(/\.exe$/i, '') };
}

export function shellKind(cmd) {
  const base = path.basename(cmd).toLowerCase().replace(/\.exe$/, '');
  if (base === 'pwsh' || base === 'powershell') return 'powershell';
  if (base === 'cmd') return 'cmd';
  return 'posix';
}

/** 셸 실행 인자. PowerShell은 출력 인코딩을 UTF-8로 맞춘다. */
export function shellArgs(shell, command) {
  switch (shell.kind) {
    case 'powershell':
      return ['-NoLogo', '-NoProfile', '-NonInteractive', '-Command',
        `[Console]::OutputEncoding=[Text.Encoding]::UTF8; ${command}`];
    case 'cmd':
      return ['/d', '/s', '/c', command];
    default:
      return ['-c', command];
  }
}

/** PowerShell 7 전용 모듈 폴더: $PSHOME\Modules, Program Files\PowerShell\Modules, Documents\PowerShell\Modules. */
const PS7_MODULE_DIR = /(^|[\\/])PowerShell[\\/](\d[^\\/]*[\\/])?Modules[\\/]?$/i;

/**
 * Windows PowerShell 5.1에 넘길 환경. PowerShell 7 안에서 시작한 pa(또는 CI)는 PSModulePath에 7의 모듈 폴더가 들어 있어
 * 5.1이 Get-FileHash 같은 모듈 명령을 찾지 못한다. pwsh가 powershell.exe를 직접 띄울 때처럼 7 전용 폴더를 뺀다.
 */
export function windowsPowerShellEnv(env) {
  const key = Object.keys(env).find((k) => k.toLowerCase() === 'psmodulepath');
  if (!key || typeof env[key] !== 'string') return env;
  return { ...env, [key]: env[key].split(';').filter((p) => p && !PS7_MODULE_DIR.test(p)).join(';') };
}

/** 셸에 넘길 환경 (Windows PowerShell 5.1이면 PSModulePath 정리). */
export function shellEnv(shell, env) {
  return shell.kind === 'powershell' && shell.name.toLowerCase() === 'powershell' ? windowsPowerShellEnv(env) : env;
}

/** 셸 명령 실행 (프로세스 그룹/트리 단위로 종료할 수 있게 시작). */
export function spawnShell(shell, command, { cwd, env }) {
  return spawn(shell.cmd, shellArgs(shell, command), {
    cwd,
    env: shellEnv(shell, env),
    detached: !isWindows,           // POSIX: 새 프로세스 그룹 → 그룹 전체에 시그널
    windowsHide: true,
    stdio: ['ignore', 'pipe', 'pipe'],
  });
}

/** 자식 프로세스와 그 하위 프로세스 전체 종료. */
export function killTree(child) {
  if (child.exitCode !== null || child.signalCode !== null || !child.pid) return;
  if (isWindows) {
    spawnSync('taskkill', ['/PID', String(child.pid), '/T', '/F'], { stdio: 'ignore', windowsHide: true });
    return;
  }
  const signalGroup = (sig) => {
    try {
      process.kill(-child.pid, sig);
    } catch {
      // 이미 종료됨
    }
  };
  signalGroup('SIGTERM');
  const timer = setTimeout(() => signalGroup('SIGKILL'), 2000);
  timer.unref();
  child.once('close', () => clearTimeout(timer));
}
