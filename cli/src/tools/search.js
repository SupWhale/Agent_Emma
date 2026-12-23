import fs from 'node:fs';
import path from 'node:path';
import { setImmediate as yieldLoop } from 'node:timers/promises';
import { isWindows } from '../platform.js';
import { ToolError, invalid } from './errors.js';
import { optionalPositiveInt, optionalString, requiredString } from './args.js';

/** 검색하지 않는 폴더. .pa: pa가 저장한 셸 출력(.pa/out) */
export const EXCLUDED_DIRS = new Set([
  '.git', 'node_modules', 'build', 'dist', 'target', '.gradle', '.idea', '.venv', '__pycache__', '.pa',
]);
const MAX_FILE_BYTES = 2 * 1024 * 1024;
const MAX_LINE_CHARS = 200;

/** 파일 이름용 단순 와일드카드(*, ?) → 정규식. */
export function globToRegExp(glob) {
  const body = glob.split('').map((c) => {
    if (c === '*') return '.*';
    if (c === '?') return '.';
    return c.replace(/[.+^${}()|[\]\\]/g, '\\$&');
  }).join('');
  return new RegExp(`^${body}$`, isWindows ? 'i' : '');
}

/** file_search: 정규식 내용 검색. 심볼릭 링크는 따라가지 않는다(루트 밖 탈출·순환 방지). */
export async function fileSearch(paths, args, { signal } = {}) {
  const patternText = requiredString(args, 'pattern');
  let pattern;
  try {
    pattern = new RegExp(patternText);
  } catch (e) {
    throw invalid(`정규식 오류: ${e.message}`);
  }
  const start = paths.resolve(optionalString(args, 'path', '.'));
  const glob = optionalString(args, 'glob', undefined);
  const nameFilter = glob ? globToRegExp(glob) : null;
  const max = Math.min(optionalPositiveInt(args, 'max_results') ?? 100, 500);

  let st;
  try {
    st = fs.statSync(start);
  } catch {
    throw new ToolError('FILE_NOT_FOUND', '경로가 없습니다');
  }

  const matches = [];
  let truncated = false;
  let visited = 0;
  const stack = st.isDirectory() ? [start] : [];
  const files = st.isDirectory() ? [] : [start];

  const searchFile = (abs) => {
    let fst;
    try {
      fst = fs.lstatSync(abs);
    } catch {
      return;
    }
    if (!fst.isFile() || fst.size > MAX_FILE_BYTES) return;
    const buf = fs.readFileSync(abs);
    if (buf.subarray(0, 8192).includes(0)) return;   // 바이너리
    const lines = buf.toString('utf8').split('\n');
    for (let i = 0; i < lines.length; i++) {
      const text = lines[i].endsWith('\r') ? lines[i].slice(0, -1) : lines[i];
      if (pattern.test(text)) {
        if (matches.length >= max) {
          truncated = true;
          return;
        }
        matches.push({ path: paths.relative(abs), line: i + 1, text: text.slice(0, MAX_LINE_CHARS) });
      }
    }
  };

  for (const f of files) searchFile(f);
  while (stack.length > 0 && !truncated) {
    if (signal?.aborted) throw new ToolError('CANCELLED', '검색이 중단되었습니다');
    const dir = stack.pop();
    let entries;
    try {
      entries = fs.readdirSync(dir, { withFileTypes: true }).sort((a, b) => a.name.localeCompare(b.name));
    } catch {
      continue;
    }
    for (const e of entries) {
      if (truncated) break;
      const abs = path.join(dir, e.name);
      if (e.isSymbolicLink()) continue;
      if (e.isDirectory()) {
        if (!EXCLUDED_DIRS.has(e.name)) stack.push(abs);
      } else if (e.isFile() && (!nameFilter || nameFilter.test(e.name))) {
        searchFile(abs);
        if (++visited % 200 === 0) await yieldLoop();   // 취소 신호를 받을 수 있게 양보
      }
    }
  }
  return JSON.stringify({ matches, truncated });
}
