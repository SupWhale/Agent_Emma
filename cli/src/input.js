import { Transform } from 'node:stream';
import { StringDecoder } from 'node:string_decoder';

const SHIFT_TAB = '\x1b[Z';

/** 붙여넣은 여러 줄의 줄바꿈 표시. 보낼 때 \n으로 되돌린다 (toMessage). */
export const PASTE_NEWLINE = '↵';

/** 줄바꿈 뒤에 이만큼 안에 입력이 이어지면 붙여넣기로 본다. 사람이 Enter 뒤에 이렇게 빨리 칠 수는 없다. */
export const NEWLINE_HOLD_MS = 30;

/** 입력 한 줄 → 보낼 메시지: 붙여넣기 줄바꿈을 되돌리고 앞뒤 공백을 지운다. */
export function toMessage(line) {
  return String(line ?? '').replaceAll(PASTE_NEWLINE, '\n').trim();
}

/**
 * 터미널 입력 필터 (readline 앞단).
 * - Shift+Tab(ESC [ Z)은 onShiftTab으로 넘기고 지운다.
 * - 붙여넣기: 줄바꿈 바로 뒤에 입력이 이어지면(같은 묶음이거나 holdMs 안) 그 줄바꿈은 ↵로 바꿔 한 줄로 묶는다.
 *   여러 줄을 붙여넣었으면 끝의 줄바꿈도 ↵로 바꿔, 사용자가 Enter를 눌러야 한 번에 보내진다.
 *   그렇지 않으면 줄바꿈(Enter)을 holdMs 동안 보류했다가 그대로 넘긴다.
 * - 여러 묶음에 걸친 UTF-8 글자가 깨지지 않게 이어서 해석한다.
 */
export class InputFilter extends Transform {
  constructor({ onShiftTab = () => {}, holdMs = NEWLINE_HOLD_MS, now = Date.now,
    setTimer = setTimeout, clearTimer = clearTimeout } = {}) {
    super();
    this.decoder = new StringDecoder('utf8');
    this.onShiftTab = onShiftTab;
    this.holdMs = holdMs;
    this.now = now;
    this.setTimer = setTimer;
    this.clearTimer = clearTimer;
    this.held = null;       // 보류 중인 줄바꿈 ('\r' 또는 '\n')
    this.timer = null;
    this.pasting = false;   // 이번 연속 입력에 붙여넣기 줄바꿈이 있었는지
    this.lastAt = -Infinity;
  }

  _transform(chunk, encoding, callback) {
    let s = this.decoder.write(chunk);
    const n = s.split(SHIFT_TAB).length - 1;
    for (let i = 0; i < n; i++) this.onShiftTab();
    if (n) s = s.replaceAll(SHIFT_TAB, '');
    const at = this.now();
    if (at - this.lastAt > this.holdMs) this.pasting = false;   // 잠시 멈춘 뒤의 입력은 새 연속 입력
    this.lastAt = at;
    const out = this.#process(s);
    if (out) this.push(out);
    callback();
  }

  _flush(callback) {
    this.#release();
    callback();
  }

  #process(s) {
    let out = '';
    if (this.held !== null && s) {
      // \r\n이 두 묶음에 나뉘어 온 경우는 줄바꿈 하나
      if (this.held === '\r' && s.startsWith('\n')) {
        s = s.slice(1);
        if (!s) return '';
      }
      // 보류한 줄바꿈 바로 뒤에 입력이 이어짐: 붙여넣기
      this.clearTimer(this.timer);
      this.timer = null;
      this.held = null;
      this.pasting = true;
      out += PASTE_NEWLINE;
    }
    const parts = s.split(/\r\n|\r|\n/);
    for (let i = 0; i < parts.length; i++) {
      out += parts[i];
      if (i === parts.length - 1) break;
      const trailing = i === parts.length - 2 && parts[parts.length - 1] === '';
      if (trailing) {
        // \r로 끝나면 다음 묶음의 \n과 짝일 수 있다 (\r\n)
        this.#hold(s.endsWith('\r') ? '\r' : '\n');
      } else {
        this.pasting = true;
        out += PASTE_NEWLINE;
      }
    }
    return out;
  }

  #hold(newline) {
    this.held = newline;
    this.timer = this.setTimer(() => {
      this.timer = null;
      this.#release();
    }, this.holdMs);
  }

  /** 보류한 줄바꿈을 넘긴다: 여러 줄 붙여넣기의 끝이면 ↵(보내지 않음), 아니면 Enter. */
  #release() {
    if (this.held === null) return;
    this.held = null;
    this.push(this.pasting ? PASTE_NEWLINE : '\r');
  }
}
