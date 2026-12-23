// build/icon.png (256×256)를 만든다: 둥근 사각형에 흰 글자 E (desktop-app-design.md 4.5의 1단계 글자 아이콘).
// electron-builder가 이 PNG로 Windows 아이콘(.ico)을 만든다. 바꿀 때만 node scripts/make-icon.mjs로 다시 만든다.
import fs from 'node:fs';
import zlib from 'node:zlib';

const SIZE = 256;
const RADIUS = 52;
const BACK = [59, 91, 219];   // #3b5bdb
const BARS = [[80, 64, 112, 192], [80, 64, 180, 94], [80, 113, 166, 143], [80, 162, 180, 192]];   // [x1, y1, x2, y2)

function inRounded(x, y) {
  const cx = Math.min(Math.max(x, RADIUS), SIZE - 1 - RADIUS);
  const cy = Math.min(Math.max(y, RADIUS), SIZE - 1 - RADIUS);
  return (x - cx) ** 2 + (y - cy) ** 2 <= RADIUS ** 2;
}

const rows = [];
for (let y = 0; y < SIZE; y++) {
  const row = Buffer.alloc(1 + SIZE * 4);   // 줄마다 필터 0
  for (let x = 0; x < SIZE; x++) {
    let px = [0, 0, 0, 0];
    if (inRounded(x, y)) {
      const letter = BARS.some(([x1, y1, x2, y2]) => x >= x1 && x < x2 && y >= y1 && y < y2);
      px = letter ? [255, 255, 255, 255] : [...BACK, 255];
    }
    Buffer.from(px).copy(row, 1 + x * 4);
  }
  rows.push(row);
}

function chunk(type, data) {
  const len = Buffer.alloc(4);
  len.writeUInt32BE(data.length);
  const body = Buffer.concat([Buffer.from(type), data]);
  const crc = Buffer.alloc(4);
  crc.writeUInt32BE(zlib.crc32(body));
  return Buffer.concat([len, body, crc]);
}

const header = Buffer.alloc(13);
header.writeUInt32BE(SIZE, 0);
header.writeUInt32BE(SIZE, 4);
header.set([8, 6, 0, 0, 0], 8);   // 8비트 RGBA
const png = Buffer.concat([Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]), chunk('IHDR', header),
  chunk('IDAT', zlib.deflateSync(Buffer.concat(rows))), chunk('IEND', Buffer.alloc(0))]);
fs.mkdirSync(new URL('../build/', import.meta.url), { recursive: true });
fs.writeFileSync(new URL('../build/icon.png', import.meta.url), png);
