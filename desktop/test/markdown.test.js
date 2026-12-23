import assert from 'node:assert/strict';
import fs from 'node:fs';
import { test } from 'node:test';
import vm from 'node:vm';

// 렌더러의 일반 스크립트를 그대로 읽어 EmmaMarkdown을 꺼낸다 (브라우저와 같은 코드)
const context = {};
vm.runInNewContext(fs.readFileSync(new URL('../app/renderer/markdown.js', import.meta.url), 'utf8'), context);
const { parse, parseInline, render } = context.EmmaMarkdown;
const plain = (v) => JSON.parse(JSON.stringify(v));

test('블록: 코드(언어), 제목, 문단, 인용, 구분선', () => {
  const blocks = plain(parse('# 제목\n\n본문 첫 줄\n둘째 줄\n\n```js\nconst a = 1;\n```\n\n> 인용\n\n---'));
  assert.deepEqual(blocks.map((b) => b.type), ['heading', 'para', 'code', 'quote', 'rule']);
  assert.deepEqual(blocks[0], { type: 'heading', level: 1, inlines: [{ type: 'text', text: '제목' }] });
  assert.deepEqual(blocks[1].inlines, [{ type: 'text', text: '본문 첫 줄\n둘째 줄' }]);
  assert.deepEqual(blocks[2], { type: 'code', lang: 'js', text: 'const a = 1;', closed: true });
  assert.deepEqual(blocks[3].blocks, [{ type: 'para', inlines: [{ type: 'text', text: '인용' }] }]);
  // ####부터는 제목이 아님
  assert.equal(parse('#### 넷')[0].type, 'para');
});

test('닫히지 않은 코드 블록은 끝까지 코드 (만들어지는 중인 답)', () => {
  const blocks = plain(parse('설명\n```python\ndef f():\n    return 1'));
  assert.deepEqual(blocks[1], { type: 'code', lang: 'python', text: 'def f():\n    return 1', closed: false });
});

test('목록: 순서 있는·없는, 들여쓰기 2단계, 이어지는 줄', () => {
  const [list] = plain(parse('- 하나\n  - 하나의 하나\n- 둘\n  이어지는 줄\n'));
  assert.equal(list.ordered, false);
  assert.equal(list.items.length, 2);
  assert.deepEqual(list.items[0].children.items[0].inlines, [{ type: 'text', text: '하나의 하나' }]);
  assert.deepEqual(list.items[1].inlines, [{ type: 'text', text: '둘' }, { type: 'text', text: '\n' },
    { type: 'text', text: '이어지는 줄' }]);
  const [ordered] = plain(parse('3. 셋\n4. 넷'));
  assert.deepEqual([ordered.ordered, ordered.start, ordered.items.length], [true, 3, 2]);
});

test('인라인: 코드, 굵게, http(s) 링크만, 그 밖의 링크와 HTML은 글', () => {
  assert.deepEqual(plain(parseInline('`npm test`를 **꼭** 실행 [문서](https://example.com/a)')), [
    { type: 'code', text: 'npm test' }, { type: 'text', text: '를 ' },
    { type: 'bold', children: [{ type: 'text', text: '꼭' }] }, { type: 'text', text: ' 실행 ' },
    { type: 'link', text: '문서', href: 'https://example.com/a' }]);
  assert.deepEqual(plain(parseInline('[누르기](javascript:alert(1))')), [{ type: 'text', text: '[누르기](javascript:alert(1))' }]);
  assert.deepEqual(plain(parseInline('<img src=x onerror=alert(1)>')), [{ type: 'text', text: '<img src=x onerror=alert(1)>' }]);
  assert.deepEqual(plain(parseInline('짝이 없는 ` 와 **')), [{ type: 'text', text: '짝이 없는 ` 와 **' }]);
});

test('표는 고정폭 원문', () => {
  const blocks = plain(parse('| a | b |\n|---|---|\n| 1 | 2 |\n\n끝'));
  assert.deepEqual(blocks[0], { type: 'raw', text: '| a | b |\n|---|---|\n| 1 | 2 |' });
  assert.equal(blocks[1].type, 'para');
});

/** render를 시험할 만큼의 가짜 DOM (innerHTML 없이 노드만 만드는지 본다). */
function fakeDocument() {
  class Node {
    constructor(tag) {
      this.tag = tag;
      this.children = [];
      this.attrs = {};
      this.listeners = {};
      this.textContent = '';
    }
    appendChild(c) {
      this.children.push(c);
      return c;
    }
    append(...cs) {
      cs.forEach((c) => this.appendChild(c));
    }
    setAttribute(k, v) {
      this.attrs[k] = v;
    }
    addEventListener(type, fn) {
      this.listeners[type] = fn;
    }
    set innerHTML(_v) {
      throw new Error('innerHTML을 쓰면 안 됩니다');
    }
  }
  return {
    createElement: (tag) => new Node(tag),
    createTextNode: (text) => ({ tag: '#text', text }),
    createDocumentFragment: () => new Node('#fragment'),
  };
}

test('render: 노드로만 만들고, 링크·복사는 넘겨받은 함수로', () => {
  const opened = [];
  const copied = [];
  const doc = fakeDocument();
  const frag = render(parse('[문서](https://example.com)\n\n```sh\nnpm test\n```'), doc,
    { onLink: (h) => opened.push(h), onCopy: (t) => copied.push(t) });
  const [p, code] = frag.children;
  const a = p.children[0];
  assert.equal(a.tag, 'a');
  a.listeners.click({ preventDefault() {} });
  assert.deepEqual(opened, ['https://example.com']);
  const [head, pre] = code.children;
  assert.equal(pre.children[0].textContent, 'npm test');
  head.children[1].listeners.click();
  assert.deepEqual(copied, ['npm test']);
});
