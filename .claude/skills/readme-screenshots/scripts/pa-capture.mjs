// 데모 폴더에서 pa를 터미널처럼 돌려 요청 1건을 처리하고, 그동안 화면에 쓰인 출력(ANSI)을 그대로 기록한다.
// 사용: node pa-capture.mjs <데모 폴더> <cli/bin/pa.js> <출력 파일> <요청>
// 결과: <출력 파일>(입력 프롬프트 ›가 다시 나온 순간까지), .txt(이스케이프를 뺀 전체, 확인용)
// 승인 질문에는 npm test·node --test 명령과 cart.js 쓰기·수정만 y로 답하고, 그 밖에는 n으로 답한다.
// [w](항상 허용)는 폴더의 허용 목록에 저장되고 [a](자동 허가)는 그 뒤를 묻지 않고 실행하므로 쓰지 않는다.
import { spawn } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { StringDecoder } from 'node:string_decoder';

const [demoDir, paPath, outFile, request] = process.argv.slice(2);
const ALLOW_COMMAND = /^(npm(\.cmd)?( run)? test|node --test)(\s|$)/;
const ALLOW_FILE = /^(\.[\\/])?cart\.js$/;

const child = spawn(process.execPath, [path.join(import.meta.dirname, 'pa-tty.mjs'), path.resolve(paPath)], {
  cwd: demoDir, stdio: ['pipe', 'pipe', 'inherit'],
});
const chunks = [];
const decoder = new StringDecoder('utf8');
let screen = '';            // 이스케이프를 뺀 출력 (상태 판단용)
let lastOutputAt = Date.now();
child.stdout.on('data', (d) => {
  chunks.push(d);
  screen += decoder.write(d).replace(/\x1b\[[0-9;?]*[ -/]*[@-~]/g, '');
  lastOutputAt = Date.now();
});

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const atPrompt = () => /(^|[\r\n])› $/.test(screen);

// 글자와 Enter를 따로 보낸다: 같은 묶음 안의 줄바꿈은 붙여넣기(↵)로 처리되기 때문
async function type(text) {
  child.stdin.write(text);
  await sleep(300);
  child.stdin.write('\r');
  await sleep(300);
}

async function until(pred, timeoutMs, what) {
  const end = Date.now() + timeoutMs;
  for (;;) {
    if (child.exitCode !== null) throw new Error(`pa가 끝났습니다 (${what})`);
    if (pred()) return;
    if (Date.now() > end) throw new Error(`시간 초과: ${what}`);
    await sleep(200);
  }
}

try {
  await until(atPrompt, 30_000, '첫 입력 프롬프트');
  await type(request);
  const sentAt = screen.length;
  let asked = 0;
  const end = Date.now() + 8 * 60_000;
  for (;;) {
    if (child.exitCode !== null) throw new Error('pa가 끝났습니다 (답을 기다리는 중)');
    if (Date.now() > end) throw new Error('시간 초과: 답');
    const tail = screen.slice(sentAt);
    const questions = tail.split('승인할까요?').length - 1;
    if (questions > asked) {
      asked = questions;
      // 승인 질문 바로 앞의 도구 줄: "● shell_exec    npm test", "● file_edit     cart.js"
      const toolLine = tail.slice(0, tail.lastIndexOf('승인할까요?')).split(/[\r\n]/).filter((l) => l.startsWith('● ')).pop() ?? '';
      const [, tool = '', target = ''] = /^● (\S+)\s+(.*)$/.exec(toolLine) ?? [];
      const ok = !target.includes('(서버)')
        && ((tool === 'shell_exec' && ALLOW_COMMAND.test(target.trim()))
          || (['file_edit', 'file_write'].includes(tool) && ALLOW_FILE.test(target.trim())));
      console.log(`approval #${asked}: ${tool} ${target.trim()} -> ${ok ? 'y' : 'n'}`);
      await sleep(600);
      await type(ok ? 'y' : 'n');
      continue;
    }
    // 답을 쓰고 다시 입력 프롬프트가 나온 뒤 출력이 잠잠하면 끝
    if (screen.length > sentAt + 40 && atPrompt() && Date.now() - lastOutputAt > 1500) break;
    await sleep(200);
  }
  fs.writeFileSync(outFile, Buffer.concat(chunks));
  console.log(`recorded ${fs.statSync(outFile).size} bytes -> ${outFile}`);
} finally {
  child.stdin.end();
  const exited = await Promise.race([new Promise((r) => child.once('exit', () => r(true))), sleep(10_000).then(() => false)]);
  if (!exited && child.exitCode === null) child.kill();
  fs.writeFileSync(`${outFile}.txt`, screen);
}
