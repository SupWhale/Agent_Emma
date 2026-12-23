import assert from 'node:assert/strict';
import { test } from 'node:test';
import { OutputBuffer, headTail, shellResultJson } from '../src/tools/limit.js';

test('headTail: 짧으면 그대로, 길면 앞 1/3과 뒤 2/3', () => {
  assert.equal(headTail('abc', 3), 'abc');
  assert.equal(headTail('0123456789', 6), '01\n...[truncated 4 chars]\n6789');
});

test('OutputBuffer: 가운데를 버려도 끝 줄이 남고 버린 글자 수를 셈', () => {
  const buf = new OutputBuffer(30);
  for (let i = 0; i < 100; i += 1) buf.push(Buffer.from(`line ${String(i).padStart(3, '0')}\n`));
  buf.push(Buffer.from('DEPLOY_DONE ok\n'));
  assert.equal(buf.length(), 100 * 9 + 15);
  const text = buf.text(30);
  assert.ok(text.startsWith('line 000\nl'), text);
  assert.ok(text.endsWith('DEPLOY_DONE ok\n'), text);
  const omitted = Number(/truncated (\d+) chars/.exec(text)[1]);
  assert.equal(omitted, buf.length() - 30);
  assert.equal(text.replace(/\n\.\.\.\[truncated \d+ chars\]\n/, '').length, 30);
});

test('OutputBuffer: 한글(3바이트)도 글자 단위로 자름', () => {
  const buf = new OutputBuffer(9);
  buf.push(Buffer.from('가나다라마바사아자차카타파하'.repeat(3)));
  const text = buf.text(9);
  assert.ok(text.startsWith('가나다\n...[truncated'), text);
  assert.ok(text.endsWith('자차카타파하'), text);
  assert.ok(!text.includes('\ufffd'), text);
});

test('shellResultJson: 이스케이프로 길어져도 JSON이 한도 안에 들고, 짧은 stderr가 남긴 자리는 stdout이 씀', () => {
  const out = new OutputBuffer(400);
  out.push(Buffer.from('C:\\a\\b\n'.repeat(200)));
  out.push(Buffer.from('BUILD FAILED: error at end\n'));
  const err = new OutputBuffer(400);
  err.push(Buffer.from('warn\n'));
  const json = shellResultJson(1, out, err, 400);
  assert.ok(json.length <= 400, `length ${json.length}`);
  const r = JSON.parse(json);
  assert.equal(r.exit_code, 1);
  assert.equal(r.stderr, 'warn\n');
  assert.match(r.stdout, /BUILD FAILED: error at end\n$/);
  assert.match(r.stdout, /\[truncated \d+ chars\]/);
});
