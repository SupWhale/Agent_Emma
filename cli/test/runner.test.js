import assert from 'node:assert/strict';
import { test } from 'node:test';
import { ToolRunner, parseArgs, truncate } from '../src/tools/index.js';
import { rejectsWithCode, tempDir } from './helpers.js';

test('P5 지원하지 않는 도구는 UNKNOWN_TOOL', async () => {
  const r = new ToolRunner({ root: tempDir(), shell: null });
  await rejectsWithCode(assert, () => r.run('ssh_exec', {}), 'UNKNOWN_TOOL');
});

test('P5 인자 파싱', () => {
  assert.deepEqual(parseArgs(''), {});
  assert.deepEqual(parseArgs('{"a":1}'), { a: 1 });
  assert.throws(() => parseArgs('{bad'), (e) => e.code === 'INVALID_ARGUMENTS');
  assert.throws(() => parseArgs('[1]'), (e) => e.code === 'INVALID_ARGUMENTS');
});

test('P5 결과 자르기와 예상 못한 예외는 FAILED', async () => {
  assert.equal(truncate('abcdef', 3), 'a\n...[truncated 3 chars]\nef');
  const r = new ToolRunner({ root: tempDir(), shell: null, maxOutputChars: 6 });
  const listed = await r.run('file_write', { path: 'a.txt', content: 'x' });
  assert.equal(listed, '{"\n...[truncated 13 chars]\n":1}');
  await rejectsWithCode(assert, () => r.run('file_list', { path: 123 }), 'INVALID_ARGUMENTS');
  const broken = new ToolRunner({ root: tempDir(), shell: { cmd: 'x', kind: 'posix' } });
  broken.paths = null;   // 내부 오류 유도
  await rejectsWithCode(assert, () => broken.run('file_list', {}), 'FAILED');
});
