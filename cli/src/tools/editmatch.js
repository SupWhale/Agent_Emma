import { ToolError, invalid } from './errors.js';

/** 메시지에 쓰는 인자 이름과 조사. */
const OLD_STR = { subject: 'old_str이', with: 'old_str과' };
const INSERT_AFTER = { subject: 'insert_after가', with: 'insert_after와' };
const INSERT_BEFORE = { subject: 'insert_before가', with: 'insert_before와' };

/**
 * file_edit의 old_str 맞추기 (docs/design/tool-results-design.md 4.1). 서버 tool/file/EditMatch.java와 같은 규칙이며,
 * 두 쪽 결과는 test/fixtures/edit-match.json으로 맞춘다. text·oldStr·newStr은 LF로 정규화된 문자열.
 * 결과: { first, oldStr, newStr, updated, mode: exact|whitespace, line, warning }
 * oldStr·newStr은 실제로 바뀌는 부분(공백을 무시했으면 파일의 그 줄들과 들여쓰기를 맞춘 새 줄들).
 * warning: 공백을 무시하고 맞췄을 때의 미리보기 경고 (아니면 null)
 */
export function matchEdit(text, oldStr, newStr) {
  return find(text, oldStr, newStr, OLD_STR);
}

function find(text, oldStr, newStr, field) {
  const first = text.indexOf(oldStr);
  if (first >= 0) {
    if (text.indexOf(oldStr, first + oldStr.length) >= 0) {
      throw new ToolError('EDIT_MATCH_ERROR', `${field.subject} 2회 이상 일치합니다. 더 긴 문자열로 지정하세요`);
    }
    return { first, oldStr, newStr, updated: text.slice(0, first) + newStr + text.slice(first + oldStr.length),
      mode: 'exact', line: lineOf(text, first), warning: null };
  }
  const fuzzy = matchWhitespace(text, oldStr, newStr, field);
  if (fuzzy) return fuzzy;
  throw new ToolError('EDIT_MATCH_ERROR', `${field.with} 일치하는 부분이 없습니다`);
}

/**
 * 끼워 넣기 (insert_after·insert_before, docs/feedback/10_엠마_피드백_데스크톱앱.md 5.1-1). 서버 EditMatch.insert와 같은 규칙이며
 * test/fixtures/edit-insert.json으로 맞춘다. anchor를 old_str과 같은 규칙(정확히 1곳, 없으면 공백 무시)으로 찾고,
 * after면 anchor가 끝나는 줄 다음에, 아니면 anchor가 시작하는 줄 앞에 content를 줄 단위로 넣는다. 기존 줄은 바꾸지 않는다.
 * content의 앞뒤 줄바꿈 하나씩은 무시한다. 결과는 matchEdit과 같은 모양이고 oldStr은 '', newStr은 실제로 넣는 글, line은 넣은 첫 줄.
 */
export function insertEdit(text, anchor, content, after) {
  const field = after ? INSERT_AFTER : INSERT_BEFORE;
  if (anchor.trim() === '') {
    throw invalid(`${after ? 'insert_after' : 'insert_before'}에는 기준이 될 줄의 내용을 주세요(비어 있거나 공백뿐입니다)`);
  }
  const lines = core(content);
  if (lines === '') throw invalid('넣을 줄(new_str)이 비어 있습니다');
  const at = find(text, anchor, anchor, field);
  // 줄 위치는 기준 문자열 앞뒤의 줄바꿈을 빼고 정한다
  let start = at.first;
  let end = start + at.oldStr.length;
  while (start < end && text[start] === '\n') start++;
  while (end > start && text[end - 1] === '\n') end--;
  let pos;
  if (after) {
    const nl = text.indexOf('\n', end);
    pos = nl < 0 ? text.length : nl + 1;
  } else {
    pos = start === 0 ? 0 : text.lastIndexOf('\n', start - 1) + 1;
  }
  const unterminatedEnd = pos === text.length && text !== '' && !text.endsWith('\n');
  const inserted = unterminatedEnd ? `\n${lines}` : `${lines}\n`;
  return { first: pos, oldStr: '', newStr: inserted, updated: text.slice(0, pos) + inserted + text.slice(pos),
    mode: at.mode, line: lineOf(text, pos) + (unterminatedEnd ? 1 : 0), warning: at.warning };
}

function lineOf(text, index) {
  let n = 1;
  for (let i = 0; i < index; i++) if (text.charCodeAt(i) === 10) n++;
  return n;
}

/** 앞뒤 줄바꿈 하나씩을 뺀 문자열. */
function core(s) {
  let t = s;
  if (t.startsWith('\n')) t = t.slice(1);
  if (t.endsWith('\n')) t = t.slice(0, -1);
  return t;
}

const indentOf = (line) => /^[ \t]*/.exec(line)[0];
const blank = (line) => line.trim() === '';

/** 파일의 i번째 줄부터 old 줄들과 공백만 다르게 맞으면 들여쓰기 변환 { A(파일), B(old_str) }, 아니면 null. */
function alignAt(fileLines, i, oldLines) {
  let base = -1;
  for (let k = 0; k < oldLines.length; k++) {
    const o = oldLines[k];
    const f = fileLines[i + k];
    if (blank(o)) {
      if (!blank(f)) return null;
      continue;
    }
    if (f.trim() !== o.trim()) return null;
    if (base < 0 || indentOf(o).length < indentOf(oldLines[base]).length) base = k;
  }
  if (base < 0) return null;
  const B = indentOf(oldLines[base]);
  const A = indentOf(fileLines[i + base]);
  for (let k = 0; k < oldLines.length; k++) {
    if (blank(oldLines[k])) continue;
    const oi = indentOf(oldLines[k]);
    if (!oi.startsWith(B) || indentOf(fileLines[i + k]) !== A + oi.slice(B.length)) return null;
  }
  return { A, B };
}

/** 줄 끝 공백·일정한 들여쓰기 차이만 다른 곳이 정확히 1곳이면 그곳에 적용. 없으면 null. */
function matchWhitespace(text, oldStr, newStr, field) {
  const oldLines = core(oldStr).split('\n');
  if (oldLines.every(blank)) return null;
  const fileLines = text.split('\n');
  const starts = [];
  let pos = 0;
  for (const l of fileLines) {
    starts.push(pos);
    pos += l.length + 1;
  }
  const found = [];
  for (let i = 0; i + oldLines.length <= fileLines.length; i++) {
    const indent = alignAt(fileLines, i, oldLines);
    if (indent) found.push({ i, ...indent });
  }
  if (found.length === 0) return null;
  if (found.length > 1) {
    throw new ToolError('EDIT_MATCH_ERROR',
      `${field.with} 정확히 같은 곳은 없고, 공백을 무시하면 2곳 이상과 맞습니다. 더 긴 문자열로 지정하세요`);
  }
  const { i, A, B } = found[0];
  const last = i + oldLines.length - 1;
  const blockStart = starts[i];
  const blockEnd = starts[last] + fileLines[last].length;
  const warning = `${field.with} 정확히 같은 곳이 없어 공백·들여쓰기 차이를 무시하고 ${i + 1}번째 줄에 맞췄습니다. diff를 확인하세요`;
  const newCore = core(newStr);
  if (newCore === '') {
    // 그 줄들을 줄바꿈까지 지운다 (파일 끝 줄이면 앞의 줄바꿈을)
    let start = blockStart;
    let end = blockEnd;
    if (end < text.length) end += 1;
    else if (start > 0) start -= 1;
    return { first: start, oldStr: text.slice(start, end), newStr: '', updated: text.slice(0, start) + text.slice(end),
      mode: 'whitespace', line: i + 1, warning };
  }
  const lines = [];
  for (const l of newCore.split('\n')) {
    if (blank(l)) {
      lines.push('');
    } else if (l.startsWith(B)) {
      lines.push(A + l.slice(B.length));
    } else {
      throw new ToolError('EDIT_MATCH_ERROR', `${field.with} 정확히 같은 곳이 없고, 공백을 무시해 맞춘 곳에 new_str의 들여쓰기를 `
        + '맞출 수 없습니다. 파일의 들여쓰기를 그대로 복사해 다시 지정하세요');
    }
  }
  const replacement = lines.join('\n');
  return { first: blockStart, oldStr: text.slice(blockStart, blockEnd), newStr: replacement,
    updated: text.slice(0, blockStart) + replacement + text.slice(blockEnd), mode: 'whitespace', line: i + 1, warning };
}
