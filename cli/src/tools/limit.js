/**
 * 긴 도구 출력 자르기. 빌드 오류·완료 표시처럼 끝에 나오는 줄이 남도록 앞 1/3과 뒤 2/3를 남기고 가운데를 뺀다.
 * 서버(TextLimit.java)와 같은 규칙.
 */

/** 셸 결과 JSON에서 출력 문자열을 뺀 부분의 여유 (키 이름, 종료 코드, 따옴표). */
const RESULT_OVERHEAD = 120;

/** 가운데에 넣는 잘림 표시. */
export function marker(omitted) {
  return `\n...[truncated ${omitted} chars]\n`;
}

/** maxChars 이하면 그대로, 넘으면 앞 1/3 + 잘림 표시 + 뒤 2/3. */
export function headTail(text, maxChars) {
  if (text.length <= maxChars) return text;
  let head = Math.floor(maxChars / 3);
  let tail = maxChars - head;
  // 서로게이트 쌍을 가르지 않는다
  if (head > 0 && isHighSurrogate(text.charCodeAt(head - 1))) head -= 1;
  if (tail > 0 && isLowSurrogate(text.charCodeAt(text.length - tail))) tail -= 1;
  return text.slice(0, head) + marker(text.length - head - tail) + text.slice(text.length - tail);
}

const isHighSurrogate = (c) => c >= 0xd800 && c <= 0xdbff;
const isLowSurrogate = (c) => c >= 0xdc00 && c <= 0xdfff;

/** UTF-8에서 글자의 첫 바이트(이어지는 바이트가 아닌 것) 수. */
function countChars(buf) {
  let n = 0;
  for (const b of buf) if ((b & 0xc0) !== 0x80) n += 1;
  return n;
}

/**
 * 명령 출력을 앞부분과 끝부분만 보관하는 버퍼. 메모리를 제한하려고 바이트 단위로 보관하고(글자당 최대 4바이트),
 * 가운데에서 버린 바이트는 UTF-8 글자 수로 센다.
 */
export class OutputBuffer {
  /** @param {number} capacityChars 보여 줄 수 있는 최대 글자 수 */
  constructor(capacityChars) {
    const headChars = Math.max(1, Math.floor(capacityChars / 3));
    this.headBytes = headChars * 4;
    this.tailBytes = Math.max(1, capacityChars - headChars) * 4;
    this.head = [];
    this.headSize = 0;
    this.tail = [];
    this.tailSize = 0;
    this.droppedChars = 0;
    this.dropped = false;
  }

  push(chunk) {
    let rest = chunk;
    if (this.headSize < this.headBytes) {
      const keep = Math.min(rest.length, this.headBytes - this.headSize);
      this.head.push(rest.subarray(0, keep));
      this.headSize += keep;
      rest = rest.subarray(keep);
    }
    if (rest.length === 0) return;
    this.tail.push(rest);
    this.tailSize += rest.length;
    while (this.tailSize > this.tailBytes) {
      const over = this.tailSize - this.tailBytes;
      const first = this.tail[0];
      const cut = Math.min(over, first.length);
      this.droppedChars += countChars(first.subarray(0, cut));
      this.dropped = true;
      if (cut === first.length) this.tail.shift();
      else this.tail[0] = first.subarray(cut);
      this.tailSize -= cut;
    }
  }

  /** 자르지 않았을 때의 글자 수 (가운데에서 버린 글자 포함). */
  length() {
    if (!this.dropped) return this.#contiguous().length;
    return this.#headText().length + this.#tailText().length + this.droppedChars;
  }

  /** 최대 limitChars(잘림 표시 제외)로 앞 1/3과 뒤 2/3를 남긴 출력. */
  text(limitChars) {
    if (!this.dropped) return headTail(this.#contiguous(), limitChars);
    const h = this.#headText();
    const t = this.#tailText();
    const headChars = Math.floor(limitChars / 3);
    const tailChars = limitChars - headChars;
    const hh = h.length > headChars ? h.slice(0, headChars) : h;
    const tt = t.length > tailChars ? t.slice(t.length - tailChars) : t;
    return hh + marker(h.length - hh.length + this.droppedChars + t.length - tt.length) + tt;
  }

  #contiguous() {
    return Buffer.concat([...this.head, ...this.tail]).toString('utf8');
  }

  #headText() {
    return Buffer.concat(this.head).toString('utf8');
  }

  /** 가운데를 버린 뒤의 끝부분 (첫 글자가 잘렸으면 그 바이트는 뺌). */
  #tailText() {
    const buf = Buffer.concat(this.tail);
    let skip = 0;
    while (skip < buf.length && (buf[skip] & 0xc0) === 0x80) skip += 1;
    return buf.subarray(skip).toString('utf8');
  }
}

/** 셸 결과가 잘리는지 (출력 가운데를 이미 버렸거나, 전체를 담으면 maxChars를 넘음). */
export function wasCut(exitCode, out, err, maxChars) {
  if (out.dropped || err.dropped) return true;
  return JSON.stringify({ exit_code: exitCode, stdout: out.text(Infinity), stderr: err.text(Infinity) }).length > maxChars;
}

/**
 * stdout·stderr를 나눠 담은 셸 결과 JSON이 maxChars 안에 들도록 각 출력의 길이를 정한다. 짧은 쪽이 남긴 자리는 긴 쪽이 쓴다.
 * JSON 이스케이프(줄바꿈, 역슬래시)로 길어지면 넘친 만큼 줄여 다시 만든다. 결과가 잘려 JSON이 깨지지 않게 하기 위함.
 * extra: 출력 뒤에 붙일 필드 (output_file·output_lines)
 */
export function shellResultJson(exitCode, out, err, maxChars, extra = {}) {
  const render = (o, e) => JSON.stringify({ exit_code: exitCode, stdout: out.text(o), stderr: err.text(e), ...extra });
  const budget = Math.max(2, maxChars - RESULT_OVERHEAD);
  const outLength = out.length();
  let e = Math.min(err.length(), Math.max(Math.floor(budget / 2), budget - Math.min(outLength, budget)));
  let o = budget - e;
  let json = render(o, e);
  for (let i = 0; i < 10 && json.length > maxChars && (o > 1 || e > 1); i += 1) {
    const over = json.length - maxChars + 16;
    if (o >= e) o = Math.max(1, o - over);
    else e = Math.max(1, e - over);
    json = render(o, e);
  }
  return json;
}
