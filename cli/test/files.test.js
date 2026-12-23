import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { ToolRunner } from '../src/tools/index.js';
import { MAX_READ_BYTES } from '../src/tools/files.js';
import { rejectsWithCode, tempDir } from './helpers.js';

function runner() {
  const root = tempDir();
  return { root, r: new ToolRunner({ root, shell: null, maxOutputChars: 8000 }) };
}

test('P2 file_edit: 0회·2회 일치는 EDIT_MATCH_ERROR, 1회는 치환', async () => {
  const { root, r } = runner();
  fs.writeFileSync(path.join(root, 'a.txt'), 'foo bar foo');
  await rejectsWithCode(assert, () => r.run('file_edit', { path: 'a.txt', old_str: 'zzz', new_str: 'x' }), 'EDIT_MATCH_ERROR');
  await rejectsWithCode(assert, () => r.run('file_edit', { path: 'a.txt', old_str: 'foo', new_str: 'x' }), 'EDIT_MATCH_ERROR');
  await rejectsWithCode(assert, () => r.run('file_edit', { path: 'a.txt', old_str: '', new_str: 'x' }), 'INVALID_ARGUMENTS');
  assert.equal(await r.run('file_edit', { path: 'a.txt', old_str: 'bar', new_str: 'baz' }), '{"replaced":1,"line":1}');
  assert.equal(fs.readFileSync(path.join(root, 'a.txt'), 'utf8'), 'foo baz foo');
});

test('P2·R2 file_read: 줄 범위와 안내 줄, 1MB가 넘어도 앞부분부터, 없는 파일', async () => {
  const { root, r } = runner();
  fs.writeFileSync(path.join(root, 'big.txt'), `${'x'.repeat(100)}\n`.repeat(Math.ceil(MAX_READ_BYTES / 101) + 10));
  fs.writeFileSync(path.join(root, 'lines.txt'), 'l1\nl2\nl3\nl4\nl5\n');
  const big = await r.run('file_read', { path: 'big.txt' });
  assert.ok(big.length <= 8000);
  assert.match(big, /\n\[전체 10392줄 중 1~77줄입니다\. 이어서 읽으려면 offset_line: 78\]$/);
  assert.equal(await r.run('file_read', { path: 'lines.txt', offset_line: 2, limit_lines: 2 }),
    'l2\nl3\n[전체 5줄 중 2~3줄입니다. 이어서 읽으려면 offset_line: 4]');
  assert.equal(await r.run('file_read', { path: 'lines.txt', offset_line: 4 }), 'l4\nl5\n[전체 5줄 중 4~5줄입니다(파일 끝)]');
  assert.equal(await r.run('file_read', { path: 'lines.txt', offset_line: 10 }),
    '[전체 5줄이라 offset_line 10에는 내용이 없습니다]');
  assert.equal(await r.run('file_read', { path: 'lines.txt' }), 'l1\nl2\nl3\nl4\nl5\n');
  assert.equal(await r.run('file_read', { path: 'lines.txt', offset_line: 1, limit_lines: 9 }), 'l1\nl2\nl3\nl4\nl5\n');
  await rejectsWithCode(assert, () => r.run('file_read', { path: 'lines.txt', offset_line: 0 }), 'INVALID_ARGUMENTS');
  await rejectsWithCode(assert, () => r.run('file_read', { path: 'none.txt' }), 'FILE_NOT_FOUND');
});

test('file_write·file_list 기본 동작', async () => {
  const { root, r } = runner();
  assert.equal(await r.run('file_write', { path: 'd/e/f.txt', content: '한글' }), '{"written_bytes":6}');
  await rejectsWithCode(assert, () => r.run('file_write', { path: '../x', content: 'x' }), 'PATH_NOT_ALLOWED');
  await rejectsWithCode(assert, () => r.run('file_write', { path: 'd', content: 'x' }), 'INVALID_ARGUMENTS');
  fs.writeFileSync(path.join(root, 'b.txt'), 'abc');
  const list = JSON.parse(await r.run('file_list', {}));
  assert.deepEqual(list, [{ name: 'b.txt', type: 'file', size: 3 }, { name: 'd', type: 'dir', size: 0 }]);
});

test('file_write append: 기존 파일 끝에 이어 쓰고, 없으면 새로 만들며, CRLF 파일은 CRLF로', async () => {
  const { root, r } = runner();
  assert.equal(await r.run('file_write', { path: 'big.txt', content: 'part1\n', append: true }),
    '{"written_bytes":6,"appended":true}');
  await r.run('file_write', { path: 'big.txt', content: 'part2\n', append: true });
  assert.equal(fs.readFileSync(path.join(root, 'big.txt'), 'utf8'), 'part1\npart2\n');
  fs.writeFileSync(path.join(root, 'win.txt'), 'a\r\n');
  await r.run('file_write', { path: 'win.txt', content: 'b\nc\n', append: true });
  assert.equal(fs.readFileSync(path.join(root, 'win.txt'), 'utf8'), 'a\r\nb\r\nc\r\n');
  await rejectsWithCode(assert, () => r.run('file_write', { path: 'x.txt', content: 'x', append: 1 }), 'INVALID_ARGUMENTS');
});

test('P10 CRLF 파일은 LF로 읽고, 수정·덮어쓰기 후에도 CRLF를 유지', async () => {
  const { root, r } = runner();
  const file = path.join(root, 'win.txt');
  fs.writeFileSync(file, 'line1\r\nline2\r\nline3\r\n');
  assert.equal(await r.run('file_read', { path: 'win.txt' }), 'line1\nline2\nline3\n');
  await r.run('file_edit', { path: 'win.txt', old_str: 'line1\nline2', new_str: 'first\nsecond' });
  assert.equal(fs.readFileSync(file, 'utf8'), 'first\r\nsecond\r\nline3\r\n');
  await r.run('file_write', { path: 'win.txt', content: 'a\nb\n' });
  assert.equal(fs.readFileSync(file, 'utf8'), 'a\r\nb\r\n');
  await r.run('file_write', { path: 'new.txt', content: 'a\nb\n' });
  assert.equal(fs.readFileSync(path.join(root, 'new.txt'), 'utf8'), 'a\nb\n');
});
