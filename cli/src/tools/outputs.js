import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';

/** 잘린 셸 출력을 저장하는 폴더 (작업 폴더 기준). */
export const OUT_DIR = '.pa/out';
export const MAX_SAVED_BYTES = 20 * 1024 * 1024;
export const KEEP_FILES = 50;
export const KEEP_MS = 7 * 24 * 60 * 60 * 1000;
const MEMORY_BYTES = 64 * 1024;
const CAPPED_NOTE = '[출력이 20MB를 넘어 이후는 저장하지 않았습니다]\n';

const pad = (n) => String(n).padStart(2, '0');

function stampOf(d) {
  return `${d.getFullYear()}${pad(d.getMonth() + 1)}${pad(d.getDate())}-${pad(d.getHours())}${pad(d.getMinutes())}${pad(d.getSeconds())}`;
}

/**
 * 셸 출력 전체를 받아 두었다가 결과가 잘렸으면 파일로 남긴다 (docs/design/tool-results-design.md 3장).
 * 64KB까지는 메모리에, 넘으면 파일에 쓴다. 저장에 실패해도 명령은 실패로 보지 않는다(결과에 output_file이 없을 뿐).
 */
export class OutputSpill {
  constructor(root, { now = () => new Date(), maxBytes = MAX_SAVED_BYTES, memoryBytes = MEMORY_BYTES } = {}) {
    this.root = root;
    this.now = now;
    this.maxBytes = maxBytes;
    this.memoryBytes = memoryBytes;
    this.chunks = [];
    this.saved = 0;
    this.capped = false;
    this.newlines = 0;
    this.lastByte = null;
    this.fd = null;
    this.file = null;
    this.failed = false;
  }

  push(chunk) {
    if (this.failed) return;
    let data = chunk;
    if (this.saved + data.length > this.maxBytes) {
      data = data.subarray(0, Math.max(0, this.maxBytes - this.saved));
      this.capped = true;
    }
    if (data.length === 0) return;
    for (const b of data) if (b === 0x0a) this.newlines += 1;
    this.lastByte = data[data.length - 1];
    this.saved += data.length;
    if (this.fd === null) {
      this.chunks.push(Buffer.from(data));
      if (this.saved > this.memoryBytes) this.#open();
    } else {
      this.#write(data);
    }
  }

  #open() {
    try {
      const dir = path.join(this.root, OUT_DIR);
      fs.mkdirSync(dir, { recursive: true });
      const ignore = path.join(this.root, '.pa', '.gitignore');
      if (!fs.existsSync(ignore)) fs.writeFileSync(ignore, '*\n');
      const name = `${stampOf(this.now())}-${crypto.randomBytes(2).toString('hex')}.log`;
      this.file = path.join(dir, name);
      this.fd = fs.openSync(this.file, 'wx');
      for (const c of this.chunks) fs.writeSync(this.fd, c);
      this.chunks = [];
    } catch {
      this.#fail();
    }
  }

  #write(data) {
    try {
      fs.writeSync(this.fd, data);
    } catch {
      this.#fail();
    }
  }

  #fail() {
    this.failed = true;
    this.discard();
  }

  /** 결과가 잘렸으면(keep) 파일로 남기고 { file: 작업 폴더 기준 경로, lines }, 아니면 지우고 null. */
  finish(keep) {
    if (!keep || this.failed || this.saved === 0) {
      this.discard();
      return null;
    }
    if (this.fd === null) this.#open();
    if (this.failed) return null;
    let lines = this.newlines + (this.lastByte !== 0x0a ? 1 : 0);
    if (this.capped) {
      this.#write(Buffer.from((this.lastByte === 0x0a ? '' : '\n') + CAPPED_NOTE));
      lines += 1;
    }
    if (this.failed) return null;
    try {
      fs.closeSync(this.fd);
    } catch {
      // 닫기 실패는 무시 (내용은 이미 씀)
    }
    this.fd = null;
    this.#prune();
    return { file: `${OUT_DIR}/${path.basename(this.file)}`, lines };
  }

  /** 저장하지 않는다 (잘리지 않음, 시간 초과·취소). */
  discard() {
    this.chunks = [];
    if (this.fd !== null) {
      try {
        fs.closeSync(this.fd);
      } catch {
        // 무시
      }
      this.fd = null;
    }
    if (this.file) {
      fs.rmSync(this.file, { force: true });
      this.file = null;
    }
  }

  /** 7일 지난 파일을 지우고 최근 KEEP_FILES개만 남긴다. */
  #prune() {
    const dir = path.join(this.root, OUT_DIR);
    try {
      const now = this.now().getTime();
      const files = fs.readdirSync(dir).filter((n) => n.endsWith('.log')).map((n) => {
        const p = path.join(dir, n);
        return { p, t: fs.statSync(p).mtimeMs };
      }).sort((a, b) => b.t - a.t);
      files.forEach((f, i) => {
        if (i >= KEEP_FILES || now - f.t > KEEP_MS) fs.rmSync(f.p, { force: true });
      });
    } catch {
      // 정리 실패는 무시
    }
  }
}
