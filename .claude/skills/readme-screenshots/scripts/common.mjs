// 캡처 스크립트가 함께 쓰는 것: pa 설정 읽기, 도구 불러오기, 브라우저 경로.
import fs from 'node:fs';
import { createRequire } from 'node:module';
import os from 'node:os';
import path from 'node:path';

/** pa login이 저장한 설정 { server, token }. 토큰은 화면이나 로그에 내지 않는다. */
export function paConfig() {
  const dir = process.platform === 'win32'
    ? path.join(process.env.APPDATA || path.join(os.homedir(), 'AppData', 'Roaming'), 'personal-agent')
    : path.join(process.env.XDG_CONFIG_HOME || path.join(os.homedir(), '.config'), 'personal-agent');
  return JSON.parse(fs.readFileSync(path.join(dir, 'config.json'), 'utf8'));
}

/** SHOTS_DEPS 폴더(playwright-core·@xterm/xterm을 설치한 곳)의 node_modules. */
export function depsDir() {
  const deps = process.env.SHOTS_DEPS;
  if (!deps) throw new Error('SHOTS_DEPS에 playwright-core·@xterm/xterm을 설치한 폴더를 주세요 (SKILL.md의 준비)');
  return path.join(deps, 'node_modules');
}

export const requireDep = (name) => createRequire(path.join(depsDir(), 'index.js'))(name);

/** 캡처에 쓰는 브라우저 (기본: Microsoft Edge). */
export const BROWSER = process.env.SHOTS_BROWSER || 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe';
