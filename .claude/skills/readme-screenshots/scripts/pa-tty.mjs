// pa를 파이프 위에서 터미널처럼 돌리는 캡처용 래퍼.
// pa는 stdin·stdout이 TTY일 때만 색과 입력 줄 편집을 쓰므로, 둘을 TTY로 표시하고 화면 크기를 정한 뒤 pa를 불러온다.
// 사용: node pa-tty.mjs <cli/bin/pa.js> [pa 인자...]   환경 변수 PA_COLS(기본 100)·PA_ROWS(기본 40)
import { pathToFileURL } from 'node:url';

const [paPath, ...paArgs] = process.argv.slice(2);
const cols = Number(process.env.PA_COLS || 100);
const rows = Number(process.env.PA_ROWS || 40);
for (const stream of [process.stdin, process.stdout]) {
  Object.defineProperty(stream, 'isTTY', { value: true, configurable: true });
}
Object.assign(process.stdout, {
  columns: cols, rows, getWindowSize: () => [cols, rows], hasColors: () => true, getColorDepth: () => 8,
});
process.stdin.setRawMode = () => process.stdin;
process.argv = [process.argv[0], paPath, ...paArgs];
await import(pathToFileURL(paPath).href);
