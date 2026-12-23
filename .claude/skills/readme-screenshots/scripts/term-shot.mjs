// pa-capture.mjs로 기록한 터미널 출력(ANSI)을 xterm.js로 그려 PNG로 캡처한다.
// 사용: node term-shot.mjs <기록 파일> <출력 PNG> [열 수=100]
// 줄 수는 마지막으로 글자가 있는 줄(또는 커서 줄)까지로 맞춘다. 색은 VS Code 기본 터미널 색.
import fs from 'node:fs';
import path from 'node:path';
import { BROWSER, depsDir, requireDep } from './common.mjs';

const { chromium } = requireDep('playwright-core');
const xtermDir = path.join(depsDir(), '@xterm', 'xterm');

const [ansiFile, outPng, colsArg] = process.argv.slice(2);
const cols = Number(colsArg || 100);
const data = fs.readFileSync(ansiFile).toString('base64');

const THEME = {
  background: '#1e1e1e', foreground: '#cccccc', cursor: '#cccccc', cursorAccent: '#1e1e1e',
  black: '#000000', red: '#cd3131', green: '#0dbc79', yellow: '#e5e510',
  blue: '#2472c8', magenta: '#bc3fbc', cyan: '#11a8cd', white: '#e5e5e5',
  brightBlack: '#666666', brightRed: '#f14c4c', brightGreen: '#23d18b', brightYellow: '#f5f543',
  brightBlue: '#3b8eea', brightMagenta: '#d670d6', brightCyan: '#29b8db', brightWhite: '#e5e5e5',
};

const html = `<!doctype html><html><head><meta charset="utf-8"><style>
${fs.readFileSync(path.join(xtermDir, 'css', 'xterm.css'), 'utf8')}
body { margin: 0; background: transparent; }
#frame { display: inline-block; margin: 20px; padding: 16px 18px; background: ${THEME.background}; border-radius: 10px; }
</style></head><body><div id="frame"><div id="term"></div></div>
<script>${fs.readFileSync(path.join(xtermDir, 'lib', 'xterm.js'), 'utf8')}</script></body></html>`;

const browser = await chromium.launch({ executablePath: BROWSER, headless: true });
try {
  const page = await (await browser.newContext({ deviceScaleFactor: 2, viewport: { width: 1400, height: 900 } })).newPage();
  await page.setContent(html);
  const rows = await page.evaluate(async ({ data, cols, theme }) => {
    const Term = window.Terminal ?? window.xterm?.Terminal;
    const term = new Term({
      cols, rows: 400, scrollback: 0, convertEol: true, theme,
      fontFamily: '"Cascadia Mono", Consolas, monospace', fontSize: 14, lineHeight: 1.2,
      cursorStyle: 'block', cursorInactiveStyle: 'block',
    });
    term.open(document.getElementById('term'));
    const bytes = Uint8Array.from(atob(data), (c) => c.charCodeAt(0));
    await new Promise((resolve) => term.write(bytes, resolve));
    const buf = term.buffer.active;
    let last = buf.baseY + buf.cursorY;
    for (let y = buf.length - 1; y > last; y--) {
      if (buf.getLine(y)?.translateToString(true).trim()) {
        last = y;
        break;
      }
    }
    term.resize(cols, last + 1);
    return last + 1;
  }, { data, cols, theme: THEME });
  await page.waitForTimeout(300);
  const box = await page.locator('#frame').boundingBox();
  await page.setViewportSize({ width: Math.ceil(box.width + 40), height: Math.ceil(box.height + 40) });
  // 둥근 모서리 밖은 투명하게 (GitHub 어두운 테마에서도 깔끔하게)
  await page.locator('#frame').screenshot({ path: outPng, omitBackground: true });
  console.log(`${cols}x${rows} -> ${outPng}`);
} finally {
  await browser.close();
}
