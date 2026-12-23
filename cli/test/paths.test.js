import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { isWindows } from '../src/platform.js';
import { createPathResolver } from '../src/tools/paths.js';
import { tempDir } from './helpers.js';

function code(fn) {
  try {
    fn();
    return null;
  } catch (e) {
    return e.code;
  }
}

test('P1 상위 경로·절대 경로는 PATH_NOT_ALLOWED', () => {
  const root = tempDir();
  const r = createPathResolver(root);
  for (const bad of ['../x', 'a/../../x', '..', '/etc/passwd', '\\x']) {
    assert.equal(code(() => r.resolve(bad)), 'PATH_NOT_ALLOWED', bad);
  }
  assert.equal(code(() => r.resolve(null)), 'INVALID_ARGUMENTS');
  assert.equal(r.resolve(''), root);
  assert.equal(r.resolve('.'), root);
  assert.equal(r.resolve('a/b/../c.txt'), path.join(root, 'a', 'c.txt'));
  assert.equal(r.relative(path.join(root, 'a', 'c.txt')), 'a/c.txt');
});

test('P1 루트 밖을 가리키는 심볼릭 링크와 대상 없는 링크는 PATH_NOT_ALLOWED', { skip: isWindows && 'Windows는 P9에서 정션으로 확인' }, () => {
  const base = tempDir();
  const root = path.join(base, 'ws');
  const outside = path.join(base, 'outside');
  fs.mkdirSync(root);
  fs.mkdirSync(outside);
  fs.writeFileSync(path.join(outside, 'secret.txt'), 'secret');
  fs.symlinkSync(outside, path.join(root, 'link'));
  fs.symlinkSync(path.join(base, 'nowhere', 'x'), path.join(root, 'dangling'));
  fs.mkdirSync(path.join(root, 'inner'));
  fs.symlinkSync(path.join(root, 'inner'), path.join(root, 'inside-link'));
  const r = createPathResolver(root);
  for (const bad of ['link', 'link/secret.txt', 'link/new.txt', 'dangling']) {
    assert.equal(code(() => r.resolve(bad)), 'PATH_NOT_ALLOWED', bad);
  }
  assert.ok(r.resolve('inside-link/file.txt'));
});

test('P9 Windows 드라이브·UNC 경로 거부, 대소문자 무시, 정션 탈출 차단', { skip: !isWindows && 'Windows 전용' }, () => {
  const base = tempDir();
  const root = path.join(base, 'ws');
  const outside = path.join(base, 'outside');
  fs.mkdirSync(root);
  fs.mkdirSync(outside);
  fs.symlinkSync(outside, path.join(root, 'junction'), 'junction');
  const r = createPathResolver(root);
  for (const bad of ['C:\\Windows', 'C:/Windows', 'C:foo', '\\\\server\\share', '\\\\?\\C:\\x', 'junction\\a.txt', '..\\x']) {
    assert.equal(code(() => r.resolve(bad)), 'PATH_NOT_ALLOWED', bad);
  }
  const upper = createPathResolver(root.toUpperCase());
  assert.ok(upper.resolve('a.txt'));
  assert.equal(r.relative(path.join(root, 'a', 'b.txt')), 'a/b.txt');
  assert.equal(r.resolve('a/b.txt'), path.join(root, 'a', 'b.txt'));
});
