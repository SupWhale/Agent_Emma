/**
 * 승인 미리보기용 줄 단위 통합 diff.
 * 앞뒤 공통 줄을 먼저 덜어 내고 가운데만 LCS로 비교한다. 가운데가 너무 크면 가운데 전체를 지우고 넣은 것으로 본다.
 * 서버(TextDiff.java)와 같은 규칙이다.
 */

const MAX_CELLS = 2_000_000;
export const CONTEXT_LINES = 3;

/** 줄 목록. 끝의 줄바꿈 하나는 줄로 세지 않는다. */
export function splitLines(text) {
  if (text === '') return [];
  const lines = text.split('\n');
  if (lines[lines.length - 1] === '') lines.pop();
  return lines;
}

/** 두 줄 목록의 편집 순서: [{op: ' '|'-'|'+', line}] */
export function diffLines(a, b) {
  let start = 0;
  while (start < a.length && start < b.length && a[start] === b[start]) start++;
  let endA = a.length;
  let endB = b.length;
  while (endA > start && endB > start && a[endA - 1] === b[endB - 1]) {
    endA--;
    endB--;
  }
  const ops = a.slice(0, start).map((line) => ({ op: ' ', line }));
  ops.push(...middle(a.slice(start, endA), b.slice(start, endB)));
  ops.push(...a.slice(endA).map((line) => ({ op: ' ', line })));
  return ops;
}

function middle(a, b) {
  const n = a.length;
  const m = b.length;
  if (n === 0 || m === 0 || n * m > MAX_CELLS) {
    return [...a.map((line) => ({ op: '-', line })), ...b.map((line) => ({ op: '+', line }))];
  }
  // lcs[i][j]: a[i..], b[j..]의 최장 공통 부분열 길이
  const w = m + 1;
  const lcs = new Uint32Array((n + 1) * w);
  for (let i = n - 1; i >= 0; i--) {
    for (let j = m - 1; j >= 0; j--) {
      lcs[i * w + j] = a[i] === b[j] ? lcs[(i + 1) * w + j + 1] + 1
        : Math.max(lcs[(i + 1) * w + j], lcs[i * w + j + 1]);
    }
  }
  const ops = [];
  let i = 0;
  let j = 0;
  while (i < n && j < m) {
    if (a[i] === b[j]) {
      ops.push({ op: ' ', line: a[i] });
      i++;
      j++;
    } else if (lcs[(i + 1) * w + j] >= lcs[i * w + j + 1]) {
      ops.push({ op: '-', line: a[i++] });
    } else {
      ops.push({ op: '+', line: b[j++] });
    }
  }
  while (i < n) ops.push({ op: '-', line: a[i++] });
  while (j < m) ops.push({ op: '+', line: b[j++] });
  return ops;
}

/**
 * 통합 diff 문자열. 바뀐 것이 없으면 ''.
 * oldText가 null이면 새 파일(--- /dev/null)로 본다.
 */
export function unifiedDiff(oldText, newText, path, context = CONTEXT_LINES) {
  const ops = diffLines(splitLines(oldText ?? ''), splitLines(newText));
  const changed = [];
  ops.forEach((o, k) => {
    if (o.op !== ' ') changed.push(k);
  });
  const eolChanged = oldText !== null && oldText !== '' && newText !== ''
    && oldText.endsWith('\n') !== newText.endsWith('\n');
  if (changed.length === 0 && !eolChanged) return '';

  const out = [oldText === null ? '--- /dev/null' : `--- a/${path}`, `+++ b/${path}`];
  // 바뀐 줄 사이가 context*2 이하면 한 덩어리로 묶는다
  const groups = [];
  for (const k of changed) {
    const last = groups[groups.length - 1];
    if (last && k - last.end <= context * 2 + 1) last.end = k;
    else groups.push({ start: k, end: k });
  }
  // 각 위치의 이전·새 줄 번호 (1부터)
  const oldNo = [];
  const newNo = [];
  let o = 1;
  let n = 1;
  for (const op of ops) {
    oldNo.push(o);
    newNo.push(n);
    if (op.op !== '+') o++;
    if (op.op !== '-') n++;
  }
  for (const g of groups) {
    const from = Math.max(0, g.start - context);
    const to = Math.min(ops.length - 1, g.end + context);
    const slice = ops.slice(from, to + 1);
    const oldCount = slice.filter((x) => x.op !== '+').length;
    const newCount = slice.filter((x) => x.op !== '-').length;
    const oldStart = oldCount === 0 ? oldNo[from] - 1 : oldNo[from];
    const newStart = newCount === 0 ? newNo[from] - 1 : newNo[from];
    out.push(`@@ -${oldStart},${oldCount} +${newStart},${newCount} @@`);
    for (const x of slice) out.push(`${x.op}${x.line}`);
  }
  if (eolChanged) {
    out.push(newText.endsWith('\n') ? '\\ 파일 끝에 줄바꿈이 추가됩니다' : '\\ 파일 끝의 줄바꿈이 없어집니다');
  }
  return `${out.join('\n')}\n`;
}
