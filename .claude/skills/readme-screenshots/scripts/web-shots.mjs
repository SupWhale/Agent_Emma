// 헤드리스 Edge로 웹 클라이언트를 열어 새 대화에서 요청을 차례로 보내고, 승인 창과 대화 전체를 캡처한다.
// 사용: node web-shots.mjs <프록시 주소> <출력 폴더> <요청1> [요청2 ...] [--dry]
// 결과: approval-<턴>-<번호>.png(승인 창마다), chat.png(대화 전체가 보이게 높이를 맞춤). --dry는 접속 전 화면만.
// 승인은 readme-demo/ 아래 파일 쓰기·수정만 하고, 그 밖의 도구·경로는 거절한다.
import fs from 'node:fs';
import path from 'node:path';
import { BROWSER, paConfig, requireDep } from './common.mjs';

const { chromium } = requireDep('playwright-core');

const args = process.argv.slice(2);
const dry = args.includes('--dry');
const [baseUrl, outDir, ...prompts] = args.filter((a) => a !== '--dry');
const out = (name) => path.join(outDir, name);
fs.mkdirSync(outDir, { recursive: true });

// 한국어 Windows의 기본 고정폭 글꼴(굴림체)은 \를 ₩로 그리므로, 캡처에서는 pre를 Consolas로 보여 준다
const CAPTURE_CSS = 'pre { font-family: Consolas, "Cascadia Mono", monospace; }';

const browser = await chromium.launch({ executablePath: BROWSER, headless: true });
const page = await (await browser.newContext({
  viewport: { width: 1200, height: 760 }, deviceScaleFactor: 2, locale: 'ko-KR', timezoneId: 'Asia/Seoul',
})).newPage();
const consoleErrors = [];
page.on('console', (m) => { if (m.type() === 'error') consoleErrors.push(m.text()); });
page.on('pageerror', (e) => consoleErrors.push(String(e)));

const state = () => page.evaluate(() => ({
  approval: document.getElementById('approval').open,
  status: document.getElementById('status').textContent,
  replies: document.querySelectorAll('.msg.assistant:not(.draft)').length,
  errors: document.querySelectorAll('.msg.error').length,
}));

async function runTurn(turn, prompt) {
  const before = await state();
  await page.fill('#input', prompt);
  await page.click('#send-btn');
  const seen = new Set();
  let approvals = 0;
  const deadline = Date.now() + 8 * 60_000;
  while (Date.now() < deadline) {
    const st = await state();
    if (st.status && !seen.has(st.status)) {
      seen.add(st.status);
      console.log(`  status: ${st.status}`);
    }
    if (st.approval) {
      approvals += 1;
      const tool = await page.textContent('#approval-tool');
      const argsText = await page.textContent('#approval-args');
      let target = '';
      try {
        target = String(JSON.parse(argsText).path || '');
      } catch {
        // 인자를 읽지 못하면 아래에서 거절한다
      }
      const ok = ['file_write', 'file_edit'].includes(tool) && /^readme-demo[\\/]/.test(target) && approvals <= 3;
      console.log(`  approval #${approvals}: ${tool} ${target} -> ${ok ? 'approve' : 'reject'}`);
      await page.waitForTimeout(400);
      await page.screenshot({ path: out(`approval-${turn}-${approvals}.png`) });
      await page.click(ok ? '#approve-btn' : '#reject-btn');
      await page.waitForTimeout(500);
      continue;
    }
    if (st.replies > before.replies || st.errors > before.errors) return;
    await page.waitForTimeout(500);
  }
  throw new Error(`turn ${turn}: 답이 오지 않음`);
}

try {
  await page.goto(baseUrl);
  await page.addStyleTag({ content: CAPTURE_CSS });
  await page.waitForSelector('#connect-btn');
  if (dry) {
    await page.screenshot({ path: out('dry.png') });
    console.log('dry: page loaded');
  } else {
    await page.fill('#token', paConfig().token);
    await page.click('#connect-btn');
    await page.waitForFunction(() => document.getElementById('conn-state').textContent === '연결됨', null, { timeout: 15000 });
    await page.waitForSelector('#new-chat-btn:not([disabled])');
    // 접속하자마자 실제 대화 목록이 보이므로, 새 대화를 시작해 목록이 닫힌 뒤에만 캡처한다
    await page.click('#new-chat-btn');
    await page.waitForFunction(() => /^대화 \d+/.test(document.getElementById('session-info').textContent), null, { timeout: 15000 });
    if (!(await page.isHidden('#chat-list-panel'))) throw new Error('대화 목록이 아직 보임');
    console.log('session:', await page.textContent('#session-info'));

    for (const [i, prompt] of prompts.entries()) {
      console.log(`turn ${i + 1}: ${prompt}`);
      await runTurn(i + 1, prompt);
    }

    await page.waitForTimeout(400);
    const extra = await page.evaluate(() => {
      const m = document.getElementById('messages');
      return m.scrollHeight - m.clientHeight;
    });
    if (extra > 0) await page.setViewportSize({ width: 1200, height: Math.min(760 + extra + 16, 1600) });
    await page.waitForTimeout(300);
    await page.screenshot({ path: out('chat.png') });
    const msgs = await page.$$eval('#messages .msg', (els) => els.map((e) => `[${e.className}] ${e.textContent}`));
    console.log('messages:\n' + msgs.join('\n'));
  }
} finally {
  if (consoleErrors.length) console.log('console errors:\n' + consoleErrors.join('\n'));
  await browser.close();
}
