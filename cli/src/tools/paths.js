import fs from 'node:fs';
import path from 'node:path';
import { isWindows } from '../platform.js';
import { ToolError, invalid } from './errors.js';

/**
 * 작업 루트 안으로 경로를 제한한다. 서버 WorkspacePathResolver와 같은 규칙:
 * 절대 경로·.. 탈출·루트 밖을 가리키는 심볼릭 링크(정션 포함)는 PATH_NOT_ALLOWED.
 */
export function createPathResolver(root) {
  const rootAbs = path.resolve(root);
  const rootReal = fs.realpathSync.native(rootAbs);
  const cmp = (p) => (isWindows ? p.toLowerCase() : p);

  function inside(child, parent) {
    const rel = path.relative(cmp(parent), cmp(child));
    return rel === '' || (rel !== '..' && !rel.startsWith('..' + path.sep) && !path.isAbsolute(rel));
  }

  function notAllowed(p) {
    return new ToolError('PATH_NOT_ALLOWED', `작업 디렉터리 밖의 경로입니다: ${p}`);
  }

  function isAbsoluteLike(p) {
    return path.isAbsolute(p) || /^[a-zA-Z]:/.test(p) || p.startsWith('/') || p.startsWith('\\');
  }

  function existsNoFollow(p) {
    try {
      fs.lstatSync(p);
      return true;
    } catch {
      return false;
    }
  }

  /** 상대 경로 → 루트 안의 절대 경로. 빈 문자열과 "."은 루트. */
  function resolve(p) {
    if (p === undefined || p === null) throw invalid('path가 필요합니다');
    if (typeof p !== 'string') throw invalid('path는 문자열이어야 합니다');
    if (p.includes('\0')) throw invalid('잘못된 경로입니다');
    if (p === '' || p === '.') return rootAbs;
    if (isAbsoluteLike(p)) throw notAllowed(p);
    const target = path.resolve(rootAbs, p);
    if (!inside(target, rootAbs)) throw notAllowed(p);

    let existing = target;
    while (!existsNoFollow(existing)) {
      const parent = path.dirname(existing);
      if (parent === existing) throw notAllowed(p);
      existing = parent;
    }
    let real;
    try {
      real = fs.realpathSync.native(existing);
    } catch {
      throw notAllowed(p);   // 대상이 없는 심볼릭 링크 등
    }
    if (!inside(real, rootReal)) throw notAllowed(p);
    return target;
  }

  /** 절대 경로 → 결과용 상대 경로 ('/' 구분자). */
  function relative(abs) {
    const rel = path.relative(rootAbs, abs);
    return rel === '' ? '.' : rel.split(path.sep).join('/');
  }

  return { root: rootAbs, resolve, relative };
}
