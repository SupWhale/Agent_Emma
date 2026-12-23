import fs from 'node:fs';
import path from 'node:path';
import { isWindows } from '../platform.js';
import { ToolError, invalid } from './errors.js';
import { optionalBoolean, optionalPositiveInt, optionalString, requiredString } from './args.js';
import { unifiedDiff } from './diff.js';
import { insertEdit, matchEdit } from './editmatch.js';
import { readWindow } from './readwindow.js';
import { syntaxError } from './syntax.js';

export const MAX_READ_BYTES = 1024 * 1024;
/** file_edit 결과에 넣는 diff의 최대 길이 (공백을 무시하고 맞췄을 때). */
export const RESULT_DIFF_CHARS = 2000;

export const NOT_READ_MESSAGE = '기존 파일을 덮어쓰기 전에 file_read로 파일 전체를 읽어야 합니다'
  + '(이 세션에서 읽지 않았거나, 일부만 읽었거나, 읽은 뒤 파일이 바뀌었습니다). '
  + '일부만 바꾸려면 file_edit를 쓰세요. 실행하지 않았습니다(변경 없음)';

const toLf = (s) => s.replace(/\r\n/g, '\n');
const toCrlf = (s) => toLf(s).replace(/\n/g, '\r\n');

function statOrNull(p) {
  try {
    return fs.statSync(p);
  } catch {
    return null;
  }
}

/**
 * 이 세션(pa 프로세스)에서 엠마가 내용을 아는 파일: file_read로 전체를 읽었거나 엠마가 쓰거나 고친 파일.
 * 그 뒤 수정 시각·크기가 바뀌면 모르는 것으로 본다 (docs/design/tool-results-design.md 4.2).
 */
export class ReadTracker {
  #stamps = new Map();

  #key(abs) {
    return isWindows ? abs.toLowerCase() : abs;
  }

  #stamp(abs) {
    const st = statOrNull(abs);
    return st ? `${st.mtimeMs}:${st.size}` : null;
  }

  record(abs) {
    const s = this.#stamp(abs);
    if (s) this.#stamps.set(this.#key(abs), s);
  }

  isCurrent(abs) {
    const s = this.#stamp(abs);
    return s !== null && this.#stamps.get(this.#key(abs)) === s;
  }
}

function readText(abs, notFoundMessage = '파일이 없습니다') {
  const st = statOrNull(abs);
  if (!st) throw new ToolError('FILE_NOT_FOUND', notFoundMessage);
  if (st.isDirectory()) throw invalid('디렉터리입니다. file_list를 사용하세요');
  if (st.size > MAX_READ_BYTES) {
    throw new ToolError('FILE_TOO_LARGE', `파일 크기(${st.size} bytes)가 최대 ${MAX_READ_BYTES} bytes를 넘습니다`);
  }
  return fs.readFileSync(abs).toString('utf8');
}

/** file_list: 디렉터리 항목 1단계. */
export function fileList(paths, args) {
  const dir = paths.resolve(optionalString(args, 'path', '.'));
  const st = statOrNull(dir);
  if (!st) throw new ToolError('FILE_NOT_FOUND', '경로가 없습니다');
  if (!st.isDirectory()) throw invalid('디렉터리가 아닙니다');
  const entries = fs.readdirSync(dir).sort().map((name) => {
    const s = statOrNull(path.join(dir, name));
    const isDir = !!s && s.isDirectory();
    return { name, type: isDir ? 'dir' : 'file', size: isDir || !s ? 0 : s.size };
  });
  return JSON.stringify(entries);
}

/**
 * file_read: UTF-8로 읽고 CRLF는 LF로 바꿔 반환. 줄 범위 지정 가능.
 * 결과 한도(budget 글자) 안에서 줄 단위로 담고, 일부만 담았으면 끝에 전체 줄 수와 다음 위치를 붙인다.
 * 파일 전체를 돌려줬으면 reads에 기록한다 (덮어쓰기 확인).
 */
export function fileRead(paths, args, { budget, reads } = {}) {
  const abs = paths.resolve(requiredString(args, 'path'));
  const offset = optionalPositiveInt(args, 'offset_line');
  const limit = optionalPositiveInt(args, 'limit_lines');
  const st = statOrNull(abs);
  if (!st) throw new ToolError('FILE_NOT_FOUND', '파일이 없습니다');
  if (st.isDirectory()) throw invalid('디렉터리입니다. file_list를 사용하세요');
  const { text, full } = readWindow(abs, { offset: offset ?? 1, limit: limit ?? Infinity, budget: budget ?? Infinity });
  if (full) reads?.record(abs);
  return text;
}

/**
 * file_write 계획: 승인 미리보기와 실행이 같은 판단을 쓰도록 분리. append면 기존 파일 끝에 이어 쓴다.
 * reads가 있으면 기존 파일 덮어쓰기는 이 세션에서 전체를 읽은 뒤에만 (NOT_READ).
 * after: 쓴 뒤의 파일 내용(LF)
 */
export function planWrite(paths, args, reads) {
  const abs = paths.resolve(requiredString(args, 'path'));
  const content = requiredString(args, 'content');
  const append = optionalBoolean(args, 'append', false);
  if (abs === paths.root) throw invalid('디렉터리에는 쓸 수 없습니다');
  const st = statOrNull(abs);
  if (st && st.isDirectory()) throw invalid('디렉터리에는 쓸 수 없습니다');
  if (st && !append && reads && !reads.isCurrent(abs)) throw new ToolError('NOT_READ', NOT_READ_MESSAGE);
  const previous = st ? toLf(readText(abs)) : null;
  const crlf = st ? fs.readFileSync(abs).toString('utf8').includes('\r\n') : false;
  const lf = toLf(content);
  const after = append ? (previous ?? '') + lf : lf;
  return { abs, rel: paths.relative(abs), previous, content: lf, crlf, append, after,
    known: !st || Boolean(reads?.isCurrent(abs)) };
}

/** 결과 JSON에 구문 오류를 붙인다. */
function withSyntax(result, rel, content) {
  const error = syntaxError(rel, content);
  return JSON.stringify(error ? { ...result, syntax_error: error } : result);
}

/** file_write: 기존 파일이 CRLF면 CRLF, 신규는 LF로 쓴다. 쓴 파일은 reads에 기록(내용을 아는 경우). */
export function fileWrite(paths, args, { reads } = {}) {
  const plan = planWrite(paths, args, reads);
  const data = plan.crlf ? toCrlf(plan.content) : plan.content;
  fs.mkdirSync(path.dirname(plan.abs), { recursive: true });
  const bytes = Buffer.byteLength(data, 'utf8');
  if (plan.append) {
    fs.appendFileSync(plan.abs, data, 'utf8');
    if (plan.known) reads?.record(plan.abs);
    return withSyntax({ written_bytes: bytes, appended: true }, plan.rel, plan.after);
  }
  fs.writeFileSync(plan.abs, data, 'utf8');
  reads?.record(plan.abs);
  return withSyntax({ written_bytes: bytes }, plan.rel, plan.after);
}

/**
 * file_edit 계획: LF로 정규화한 내용에서 old_str을 맞춘다 (정확히 1회, 없으면 공백 무시, editmatch.js).
 * old_str 대신 insert_after·insert_before가 있으면 기준 줄 다음·앞에 new_str을 줄 단위로 넣는다(insert: 'after'|'before').
 * 빈 문자열 인자는 주지 않은 것으로 본다(서버 FileEditTool과 같은 규칙).
 * oldStr·newStr·first는 실제로 바뀌는 부분(끼워 넣기면 oldStr은 ''), mode는 exact 또는 whitespace.
 */
export function planEdit(paths, args) {
  const abs = paths.resolve(requiredString(args, 'path'));
  const after = toLf(optionalString(args, 'insert_after', ''));
  const before = toLf(optionalString(args, 'insert_before', ''));
  const insert = after !== '' ? 'after' : before !== '' ? 'before' : null;
  if (after !== '' && before !== '') throw invalid('insert_after와 insert_before는 함께 쓸 수 없습니다. 하나만 주세요');
  const oldStr = toLf(insert ? optionalString(args, 'old_str', '') : requiredString(args, 'old_str'));
  if (insert && oldStr !== '') {
    throw invalid('old_str과 insert_after·insert_before는 함께 쓸 수 없습니다. '
      + '바꿀 때는 old_str, 줄을 넣기만 할 때는 insert_after나 insert_before 하나만 주세요');
  }
  const newStr = toLf(requiredString(args, 'new_str'));
  if (!insert && oldStr === '') throw invalid('old_str은 비어 있을 수 없습니다');
  const st = statOrNull(abs);
  if (!st || !st.isFile()) throw new ToolError('FILE_NOT_FOUND', '파일이 없습니다');
  const raw = readText(abs);
  const crlf = raw.includes('\r\n');
  const text = toLf(raw);
  const m = insert ? insertEdit(text, insert === 'after' ? after : before, newStr, insert === 'after')
    : matchEdit(text, oldStr, newStr);
  return { abs, rel: paths.relative(abs), oldStr: m.oldStr, newStr: m.newStr, original: text, first: m.first,
    updated: m.updated, crlf, line: m.line, mode: m.mode, warning: m.warning, insert };
}

/** 공백을 무시하고 맞췄을 때의 미리보기 경고 (끼워 넣기면 기준 문자열을 맞춘 것). */
export function whitespaceWarning(plan) {
  return plan.warning ?? null;
}

/**
 * file_edit: 원래 파일의 줄바꿈(CRLF/LF)을 유지해 저장. 결과: 적용한 줄 번호, 공백을 무시했으면 matched·diff, 구문 오류.
 * 끼워 넣기면 replaced 대신 inserted(넣은 줄 수).
 */
export function fileEdit(paths, args, { reads } = {}) {
  const plan = planEdit(paths, args);
  fs.writeFileSync(plan.abs, plan.crlf ? toCrlf(plan.updated) : plan.updated, 'utf8');
  reads?.record(plan.abs);
  // 넣은 글은 줄마다 줄바꿈이 하나씩이다 (줄바꿈 없이 끝나는 파일 끝이면 앞에 하나)
  const result = plan.insert ? { inserted: (plan.newStr.match(/\n/g) ?? []).length, line: plan.line }
    : { replaced: 1, line: plan.line };
  if (plan.mode === 'whitespace') {
    const diff = unifiedDiff(plan.original, plan.updated, plan.rel);
    Object.assign(result, { matched: 'whitespace',
      diff: diff.length <= RESULT_DIFF_CHARS ? diff : `${diff.slice(0, RESULT_DIFF_CHARS)}\n...` });
  }
  return withSyntax(result, plan.rel, plan.updated);
}
