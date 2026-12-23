import fs from 'node:fs';
import path from 'node:path';
import { configDir, isWindows } from './platform.js';

export function configPath(env = process.env) {
  return path.join(configDir(env), 'config.json');
}

/** 설정 파일 읽기. 없으면 빈 객체. */
export function readConfig(env = process.env) {
  try {
    return JSON.parse(fs.readFileSync(configPath(env), 'utf8'));
  } catch {
    return {};
  }
}

/** 설정 파일 쓰기. POSIX는 권한 600. */
export function writeConfig(config, env = process.env) {
  const file = configPath(env);
  fs.mkdirSync(path.dirname(file), { recursive: true, mode: 0o700 });
  fs.writeFileSync(file, JSON.stringify(config, null, 2) + '\n', { mode: 0o600 });
  if (!isWindows) fs.chmodSync(file, 0o600);
  return file;
}

/** 우선순위: 명령행 > 환경 변수(PA_SERVER, PA_TOKEN) > 설정 파일. */
export function resolveSettings(options, env = process.env) {
  const file = readConfig(env);
  return {
    server: options.server || env.PA_SERVER || file.server,
    token: env.PA_TOKEN || file.token,
    shell: options.shell || file.shell || null,
  };
}

/** 서버의 웹 포트 (docker-compose의 8088). */
export const DEFAULT_PORT = 8088;

/**
 * 서버 주소 → WebSocket URL. http(s)는 ws(s)로 바꾸고, 경로가 없으면 /ws/agent.
 * ws:// 주소에 포트가 없으면 이 프로젝트의 웹 포트(8088)를 쓴다 (80번에는 아무것도 열려 있지 않음).
 */
export function toWebSocketUrl(server, token) {
  let s = server.trim();
  if (!/^[a-z][a-z0-9+.-]*:\/\//i.test(s)) s = `ws://${s}`;
  s = s.replace(/^http(s?):\/\//i, 'ws$1://');
  const url = new URL(s);
  if (url.protocol !== 'ws:' && url.protocol !== 'wss:') throw new Error(`지원하지 않는 주소 형식입니다: ${server}`);
  const authority = s.replace(/^[a-z]+:\/\//i, '').split(/[/?#]/)[0].replace(/^\[.*\]/, '');
  if (url.protocol === 'ws:' && !/:\d+$/.test(authority)) url.port = String(DEFAULT_PORT);
  if (url.pathname === '/' || url.pathname === '') url.pathname = '/ws/agent';
  url.searchParams.set('token', token);
  return url.toString();
}

/**
 * 서버 주소 → HTTP 기준 주소 (경로·토큰 없음). toWebSocketUrl과 같은 규칙: ws(s)는 http(s),
 * http 주소에 포트가 없으면 이 프로젝트의 웹 포트(8088).
 */
export function toHttpBase(server) {
  let s = server.trim();
  if (!/^[a-z][a-z0-9+.-]*:\/\//i.test(s)) s = `http://${s}`;
  s = s.replace(/^ws(s?):\/\//i, 'http$1://');
  const url = new URL(s);
  if (url.protocol !== 'http:' && url.protocol !== 'https:') throw new Error(`지원하지 않는 주소 형식입니다: ${server}`);
  const authority = s.replace(/^[a-z]+:\/\//i, '').split(/[/?#]/)[0].replace(/^\[.*\]/, '');
  if (url.protocol === 'http:' && !/:\d+$/.test(authority)) url.port = String(DEFAULT_PORT);
  return `${url.protocol}//${url.host}`;
}

/** 화면 표시용 주소 (토큰 제거). */
export function displayUrl(wsUrl) {
  const u = new URL(wsUrl);
  u.searchParams.delete('token');
  return u.toString();
}
