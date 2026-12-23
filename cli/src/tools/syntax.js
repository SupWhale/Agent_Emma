import { spawnSync } from 'node:child_process';
import path from 'node:path';
import { isWindows } from '../platform.js';

const PY_TIMEOUT_MS = 5000;
/** 표준 입력의 코드를 ast.parse. 구문 오류면 {"line","msg"}를 쓰고 종료 코드 3 (다른 실패와 구분). */
const PY_CHECK = [
  'import ast, json, sys',
  'try:',
  '    ast.parse(sys.stdin.buffer.read())',
  'except SyntaxError as e:',
  '    print(json.dumps({"line": e.lineno, "msg": e.msg}))',
  '    sys.exit(3)',
].join('\n');

/** 주석을 뺀 JSON과 주석이 있었는지. 문자열 안은 그대로. */
function stripComments(s) {
  let out = '';
  let had = false;
  for (let i = 0; i < s.length; i++) {
    const c = s[i];
    if (c === '"') {
      let j = i + 1;
      while (j < s.length && s[j] !== '"') j += s[j] === '\\' ? 2 : 1;
      out += s.slice(i, j + 1);
      i = j;
    } else if (c === '/' && s[i + 1] === '/') {
      while (i < s.length && s[i] !== '\n') i++;
      out += '\n';
      had = true;
    } else if (c === '/' && s[i + 1] === '*') {
      const end = s.indexOf('*/', i + 2);
      i = end < 0 ? s.length : end + 1;
      had = true;
    } else {
      out += c;
    }
  }
  return { text: out, had };
}

/** 주석·끝의 쉼표를 허용하는 JSONC로 보는 파일 (tsconfig·jsconfig, .vscode 설정, devcontainer). */
const JSONC_FILE = /(^|[\\/])(tsconfig|jsconfig)[^\\/]*\.json$|(^|[\\/])\.vscode[\\/]|devcontainer\.json$/i;

function jsonError(file, content) {
  const text = content.replace(/^﻿/, '');
  const stripped = stripComments(text);
  // 주석이 있거나 JSONC 파일이면 주석과 끝의 쉼표를 허용한다. 일반 JSON(package.json 등)은 그대로 검사
  const jsonc = stripped.had || JSONC_FILE.test(file);
  try {
    JSON.parse(jsonc ? stripped.text.replace(/,(\s*[}\]])/g, '$1') : text);
    return null;
  } catch (e) {
    return `JSON 구문 오류: ${e.message}`;
  }
}

let python;   // undefined: 아직 찾지 않음, null: 없음

function pythonCommand() {
  if (python === undefined) {
    python = null;
    for (const cmd of isWindows ? ['py', 'python', 'python3'] : ['python3', 'python']) {
      const r = spawnSync(cmd, ['-c', 'import ast'], { timeout: PY_TIMEOUT_MS, windowsHide: true, stdio: 'ignore' });
      if (r.status === 0) {
        python = cmd;
        break;
      }
    }
  }
  return python;
}

function pythonError(content) {
  const cmd = pythonCommand();
  if (!cmd) return null;
  const r = spawnSync(cmd, ['-c', PY_CHECK], { input: content, timeout: PY_TIMEOUT_MS, windowsHide: true, encoding: 'utf8' });
  if (r.status !== 3) return null;   // 통과, 또는 검사할 수 없음
  try {
    const { line, msg } = JSON.parse(r.stdout.trim().split('\n').pop());
    return `Python 구문 오류: ${msg}${line ? ` (${line}번째 줄)` : ''}`;
  } catch {
    return null;
  }
}

/** Python으로 검사할 수 있는지 (테스트용). */
export function hasPython() {
  return pythonCommand() !== null;
}

/**
 * 파일 내용의 구문 오류 문장 (docs/design/tool-results-design.md 4.3). 검사하지 않는 형식이거나 오류가 없으면 null.
 * .json은 주석이 있거나 JSONC 파일이면 주석·끝의 쉼표를 허용. .py는 Python이 있을 때만.
 */
export function syntaxError(file, content) {
  switch (path.extname(file).toLowerCase()) {
    case '.json': return jsonError(file, content);
    case '.py': return pythonError(content);
    default: return null;
  }
}
