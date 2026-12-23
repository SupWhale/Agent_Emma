import { spawn } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { toHttpBase } from './config.js';
import { configDir, isWindows } from './platform.js';

/**
 * 자동 업데이트 (docs/design/cli-auto-update-design.md).
 * 서버가 내보내는 묶음(/cli/pa.tgz)의 build가 이 설치와 다르면 npm으로 백그라운드 설치하고, 다음 실행부터 새 버전이 돈다.
 * 저장소 링크로 설치한 개발본(build.json 없음)은 건드리지 않는다.
 */

const BUILD_FILE = new URL('../build.json', import.meta.url);
const CHECK_TIMEOUT_MS = 3000;
/** 이보다 오래된 업데이트 기록은 npm이 살아 있어 보여도(pid 재사용) 끝난 것으로 본다. */
const IN_PROGRESS_MS = 10 * 60 * 1000;

/** 이 설치의 build. 서버 묶음으로 설치했을 때만 있고, 저장소 링크로 설치한 개발본이면 null. */
export function installedBuild(file = BUILD_FILE) {
  try {
    return JSON.parse(fs.readFileSync(file, 'utf8')).build || null;
  } catch {
    return null;
  }
}

export const shortBuild = (build) => build.slice(0, 7);

function isAlive(pid) {
  if (!pid) return false;
  try {
    process.kill(pid, 0);
    return true;
  } catch (e) {
    return e.code === 'EPERM';
  }
}

/**
 * 시작할 때 한 번. 지난 실행이 시작한 업데이트의 결과 안내(note)를 바로 돌려주고, 서버 버전 확인과 설치 시작은 done에서 한다.
 * done: 설치를 시작했으면 true. pa는 done을 기다리지 않는다.
 */
export function startAutoUpdate({
  server, installed = installedBuild(), env = process.env, fetchImpl = fetch, spawnImpl = spawn,
  now = Date.now(), alive = isAlive,
}) {
  if (!installed) return { note: null, done: Promise.resolve(false) };
  const dir = configDir(env);
  const stateFile = path.join(dir, 'update.json');
  const logFile = path.join(dir, 'update.log');
  const base = toHttpBase(server);
  const tarball = `${base}/cli/pa.tgz`;

  let note = null;
  // 읽을 수 없는 기록도 실패로 보고 지운다 (남겨 두면 wx에 막혀 다시는 업데이트하지 못함)
  const state = fs.existsSync(stateFile) ? readJson(stateFile) ?? {} : null;
  if (state) {
    if (state.build === installed) {
      note = `pa를 새 버전(${shortBuild(installed)})으로 업데이트했습니다`;
    } else if (alive(state.pid) && now - state.startedAt < IN_PROGRESS_MS) {
      return { note: null, done: Promise.resolve(false) };   // 아직 받는 중
    } else {
      note = `pa 자동 업데이트에 실패했습니다 (기록: ${logFile}). 직접 설치: npm install -g ${tarball}`;
    }
    fs.rmSync(stateFile, { force: true });
  }

  const done = (async () => {
    let build;
    try {
      const res = await fetchImpl(`${base}/cli/version.json`, { signal: AbortSignal.timeout(CHECK_TIMEOUT_MS) });
      if (!res.ok) return false;   // 자동 업데이트를 모르는 이전 서버 (404)
      build = (await res.json()).build;
    } catch {
      return false;
    }
    if (typeof build !== 'string' || !build || build === installed) return false;

    // 동시에 시작한 다른 pa와 겹치지 않게 기록 파일을 먼저 만든 쪽만 설치한다
    fs.mkdirSync(dir, { recursive: true });
    let fd;
    try {
      fd = fs.openSync(stateFile, 'wx');
    } catch {
      return false;
    }
    const log = fs.openSync(logFile, 'w');
    let pid = null;
    try {
      // npm.cmd는 셸 없이 실행할 수 없다 (Windows). 분리해 두면 pa가 끝나거나 Ctrl+C를 눌러도 설치는 계속된다
      const child = spawnImpl('npm', ['install', '-g', tarball], {
        detached: true, stdio: ['ignore', log, log], windowsHide: true, shell: isWindows,
      });
      child.on('error', () => {});   // npm이 없으면: 다음 실행에서 실패로 안내
      child.unref();
      pid = child.pid ?? null;
    } catch {
      // 실행하지 못함: 다음 실행에서 실패로 안내
    }
    fs.writeSync(fd, JSON.stringify({ build, pid, startedAt: now }));
    fs.closeSync(fd);
    fs.closeSync(log);
    return pid !== null;
  })().catch(() => false);   // 설정 폴더를 쓸 수 없는 등: 업데이트 없이 그대로 쓴다
  return { note, done };
}

function readJson(file) {
  try {
    return JSON.parse(fs.readFileSync(file, 'utf8'));
  } catch {
    return null;
  }
}
