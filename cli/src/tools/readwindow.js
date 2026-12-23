import fs from 'node:fs';

/** 안내 줄 자리 (도구 결과 한도에서 뺀다). */
export const NOTE_RESERVE = 200;
/** 줄 수를 세는 최대 바이트. 넘으면 "이상"으로 쓴다. */
export const MAX_SCAN_BYTES = 100 * 1024 * 1024;
const CHUNK = 64 * 1024;

/** 서로게이트 쌍을 가르지 않고 앞 n글자. */
function headChars(s, n) {
  if (s.length <= n) return s;
  let k = n;
  const c = s.charCodeAt(k - 1);
  if (k > 0 && c >= 0xd800 && c <= 0xdbff) k -= 1;
  return s.slice(0, k);
}

/**
 * 파일을 줄 단위로 읽어 한도(budget 글자) 안에서 보여 줄 부분 (docs/design/tool-results-design.md 5장).
 * 서버 tool/file/FileWindow.java와 같은 규칙이며, 두 쪽 결과는 test/fixtures/file-read.json으로 맞춘다.
 * CRLF는 LF로. 결과: { text, full } — full이면 파일 전체(안내 줄 없음).
 */
export function readWindow(abs, { offset = 1, limit = Infinity, budget, maxScanBytes = MAX_SCAN_BYTES }) {
  const from = offset;
  const until = from + limit;            // 이 줄 번호부터는 담지 않음
  const kept = [];                       // 담은 줄
  let used = 0;
  let stopped = false;
  let cutChars = 0;                      // 첫 줄을 잘랐으면 담은 글자 수
  let lineNo = 0;                        // 끝난 줄 수
  let current = [];                      // 지금 줄의 바이트 (담을 줄일 때만)
  let currentBytes = 0;
  let currentHasBytes = false;
  let scanned = 0;
  let exact = true;
  let endsWithNewline = false;
  const keepBytes = budget * 4 + 4;

  const wanted = () => {
    const n = lineNo + 1;
    return n >= from && n < until && !stopped;
  };
  const endLine = () => {
    lineNo += 1;
    if (lineNo >= from && lineNo < until && !stopped) {
      const text = Buffer.concat(current).toString('utf8').replace(/\r$/, '');
      const needed = text.length + (kept.length > 0 ? 1 : 0);
      if (used + needed <= budget) {
        kept.push(text);
        used += needed;
      } else if (kept.length === 0) {
        const head = headChars(text, budget);
        kept.push(head);
        cutChars = head.length;
        stopped = true;
      } else {
        stopped = true;
      }
    }
    current = [];
    currentBytes = 0;
    currentHasBytes = false;
  };
  const take = (buf) => {
    currentHasBytes = currentHasBytes || buf.length > 0;
    if (!wanted() || currentBytes >= keepBytes) return;
    const part = buf.subarray(0, Math.min(buf.length, keepBytes - currentBytes));
    current.push(Buffer.from(part));
    currentBytes += part.length;
  };

  const fd = fs.openSync(abs, 'r');
  try {
    const buf = Buffer.alloc(CHUNK);
    for (;;) {
      let n = fs.readSync(fd, buf, 0, CHUNK, null);
      if (n === 0) break;
      if (scanned + n > maxScanBytes) {
        n = maxScanBytes - scanned;   // 한도까지만 세고 멈춘다
        exact = false;
      }
      scanned += n;
      let start = 0;
      for (let i = 0; i < n; i++) {
        if (buf[i] === 0x0a) {
          take(buf.subarray(start, i));
          endLine();
          start = i + 1;
        }
      }
      take(buf.subarray(start, n));
      if (n > 0) endsWithNewline = buf[n - 1] === 0x0a;
      if (!exact) break;
    }
  } finally {
    fs.closeSync(fd);
  }
  if (exact && currentHasBytes) {
    endLine();
    endsWithNewline = false;
  }
  const total = lineNo;
  const totalText = exact ? `전체 ${total}줄` : `전체 ${total}줄 이상`;

  if (from === 1 && cutChars === 0 && exact && kept.length === total) {
    return { text: kept.join('\n') + (endsWithNewline ? '\n' : ''), full: true };
  }
  if (kept.length === 0) {
    return { text: `[${totalText}이라 offset_line ${from}에는 내용이 없습니다]`, full: false };
  }
  const body = kept.join('\n');
  if (cutChars > 0) {
    const head = `${body}\n[${totalText} 중 ${from}번째 줄의 앞 ${cutChars}자입니다(줄이 너무 깁니다`;
    return { text: from < total || !exact ? `${head}). 다음 줄은 offset_line: ${from + 1}]` : `${head}, 파일 끝)]`,
      full: false };
  }
  const lastLine = from + kept.length - 1;
  const note = exact && lastLine >= total
    ? `[${totalText} 중 ${from}~${lastLine}줄입니다(파일 끝)]`
    : `[${totalText} 중 ${from}~${lastLine}줄입니다. 이어서 읽으려면 offset_line: ${lastLine + 1}]`;
  return { text: `${body}\n${note}`, full: false };
}
