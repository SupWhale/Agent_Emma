// 답 표시용 간단한 마크다운 (docs/design/desktop-app-design.md 4.3).
// parse(text)는 블록 목록을 돌려주는 순수 함수(Node 테스트), render(blocks, document, handlers)는 DOM 노드를 만든다.
// 글은 모두 textContent·createTextNode로만 넣고 innerHTML은 쓰지 않는다. 링크는 http(s)만 만들고 나머지는 글로 남긴다.
// 지원: ``` 코드 블록, 인라인 코드, # ~ ### 제목, -·*·1. 목록(2단계), **굵게**, > 인용, ---, [글](http(s)://…).
// 표와 그 밖의 문법은 고정폭 원문으로 보여 준다. 닫히지 않은 코드 블록은 끝까지 코드로 본다(만들어지는 중인 답).
(function () {
  'use strict';

  const FENCE = /^\s{0,3}```\s*([^`\s]*)\s*$/;
  const HEADING = /^\s{0,3}(#{1,3})\s+(.*?)\s*#*\s*$/;
  const RULE = /^\s{0,3}([-*_])(?:\s*\1){2,}\s*$/;
  const QUOTE = /^\s{0,3}>\s?(.*)$/;
  const ITEM = /^(\s*)([-*+]|\d{1,9}[.)])\s+(.*)$/;
  const TABLE_RULE = /^\s*\|?\s*:?-{3,}:?\s*(\|\s*:?-{3,}:?\s*)*\|?\s*$/;
  const LINK = /^\[([^\]\n]+)\]\(([^)\s]+)\)/;

  /** 인라인: [{type:'text'|'code'|'bold'|'link', …}] */
  function parseInline(text, depth = 0) {
    const out = [];
    let buf = '';
    const flush = () => {
      if (buf) out.push({ type: 'text', text: buf });
      buf = '';
    };
    for (let i = 0; i < text.length;) {
      const ch = text[i];
      if (ch === '`') {
        const close = text.indexOf('`', i + 1);
        if (close > i + 1) {
          flush();
          out.push({ type: 'code', text: text.slice(i + 1, close) });
          i = close + 1;
          continue;
        }
      } else if (ch === '*' && text[i + 1] === '*' && depth < 2) {
        const close = text.indexOf('**', i + 2);
        if (close > i + 2) {
          flush();
          out.push({ type: 'bold', children: parseInline(text.slice(i + 2, close), depth + 1) });
          i = close + 2;
          continue;
        }
      } else if (ch === '[') {
        const m = LINK.exec(text.slice(i));
        if (m && /^https?:\/\//i.test(m[2])) {
          flush();
          out.push({ type: 'link', text: m[1], href: m[2] });
          i += m[0].length;
          continue;
        }
      }
      buf += ch;
      i++;
    }
    flush();
    return out;
  }

  const isBlank = (line) => line.trim() === '';
  const isTableStart = (lines, i) => lines[i].includes('|') && i + 1 < lines.length && TABLE_RULE.test(lines[i + 1]);

  /** 다른 블록이 시작되는 줄인지 (문단을 끊는 줄). */
  function startsBlock(lines, i) {
    const line = lines[i];
    return FENCE.test(line) || HEADING.test(line) || RULE.test(line) || QUOTE.test(line) || ITEM.test(line)
      || isTableStart(lines, i);
  }

  /** 목록: 들여쓰기 2칸 이상이면 한 단계 아래 (2단계까지). */
  function parseList(lines, start) {
    const first = ITEM.exec(lines[start]);
    const list = { type: 'list', ordered: /\d/.test(first[2]), start: /\d/.test(first[2]) ? parseInt(first[2], 10) : 1, items: [] };
    let i = start;
    while (i < lines.length) {
      const m = ITEM.exec(lines[i]);
      if (m) {
        const nested = m[1].replace(/\t/g, '  ').length >= 2;
        const item = { inlines: parseInline(m[3]), children: null };
        if (nested && list.items.length) {
          const parent = list.items[list.items.length - 1];
          if (!parent.children) parent.children = { type: 'list', ordered: /\d/.test(m[2]), start: 1, items: [] };
          parent.children.items.push(item);
        } else {
          list.items.push(item);
        }
        i++;
      } else if (!isBlank(lines[i]) && /^\s+\S/.test(lines[i]) && list.items.length) {
        // 들여 쓴 이어지는 줄은 앞 항목의 글
        const parent = list.items[list.items.length - 1];
        const target = parent.children ? parent.children.items[parent.children.items.length - 1] : parent;
        target.inlines.push({ type: 'text', text: '\n' }, ...parseInline(lines[i].trim()));
        i++;
      } else {
        break;
      }
    }
    return { block: list, next: i };
  }

  /** 블록 목록: code(lang, text), heading(level, inlines), para(inlines), list, quote(blocks), rule, raw(text) */
  function parse(text) {
    const lines = String(text ?? '').replace(/\r\n?/g, '\n').split('\n');
    const blocks = [];
    let i = 0;
    while (i < lines.length) {
      const line = lines[i];
      if (isBlank(line)) {
        i++;
        continue;
      }
      const fence = FENCE.exec(line);
      if (fence) {
        const body = [];
        i++;
        while (i < lines.length && !/^\s{0,3}```\s*$/.test(lines[i])) body.push(lines[i++]);
        const closed = i < lines.length;
        if (closed) i++;
        blocks.push({ type: 'code', lang: fence[1], text: body.join('\n'), closed });
        continue;
      }
      const heading = HEADING.exec(line);
      if (heading) {
        blocks.push({ type: 'heading', level: heading[1].length, inlines: parseInline(heading[2]) });
        i++;
        continue;
      }
      if (RULE.test(line)) {
        blocks.push({ type: 'rule' });
        i++;
        continue;
      }
      if (QUOTE.test(line)) {
        const body = [];
        while (i < lines.length && QUOTE.test(lines[i])) body.push(QUOTE.exec(lines[i++])[1]);
        blocks.push({ type: 'quote', blocks: parse(body.join('\n')) });
        continue;
      }
      if (ITEM.test(line)) {
        const { block, next } = parseList(lines, i);
        blocks.push(block);
        i = next;
        continue;
      }
      if (isTableStart(lines, i)) {
        const body = [];
        while (i < lines.length && lines[i].includes('|')) body.push(lines[i++]);
        blocks.push({ type: 'raw', text: body.join('\n') });
        continue;
      }
      const body = [line];
      i++;
      while (i < lines.length && !isBlank(lines[i]) && !startsBlock(lines, i)) body.push(lines[i++]);
      blocks.push({ type: 'para', inlines: parseInline(body.join('\n')) });
    }
    return blocks;
  }

  /** 인라인 → DOM. 줄바꿈은 <br>. */
  function renderInline(inlines, doc, handlers, parent) {
    for (const t of inlines) {
      if (t.type === 'code') {
        const code = doc.createElement('code');
        code.textContent = t.text;
        parent.appendChild(code);
      } else if (t.type === 'bold') {
        const strong = doc.createElement('strong');
        renderInline(t.children, doc, handlers, strong);
        parent.appendChild(strong);
      } else if (t.type === 'link') {
        const a = doc.createElement('a');
        a.textContent = t.text;
        a.href = t.href;
        a.title = t.href;
        a.addEventListener('click', (e) => {
          e.preventDefault();
          handlers.onLink?.(t.href);
        });
        parent.appendChild(a);
      } else {
        const parts = t.text.split('\n');
        parts.forEach((part, k) => {
          if (k > 0) parent.appendChild(doc.createElement('br'));
          if (part) parent.appendChild(doc.createTextNode(part));
        });
      }
    }
  }

  function renderList(list, doc, handlers) {
    const el = doc.createElement(list.ordered ? 'ol' : 'ul');
    if (list.ordered && list.start !== 1) el.setAttribute('start', String(list.start));
    for (const item of list.items) {
      const li = doc.createElement('li');
      renderInline(item.inlines, doc, handlers, li);
      if (item.children) li.appendChild(renderList(item.children, doc, handlers));
      el.appendChild(li);
    }
    return el;
  }

  /** 블록 → DocumentFragment. handlers: { onLink(href), onCopy(text) } */
  function render(blocks, doc, handlers = {}) {
    const frag = doc.createDocumentFragment();
    for (const b of blocks) {
      if (b.type === 'code') {
        const box = doc.createElement('div');
        box.className = 'md-code';
        const head = doc.createElement('div');
        head.className = 'md-code-head';
        const lang = doc.createElement('span');
        lang.textContent = b.lang || '';
        const copy = doc.createElement('button');
        copy.type = 'button';
        copy.textContent = '복사';
        copy.addEventListener('click', () => handlers.onCopy?.(b.text));
        head.append(lang, copy);
        const pre = doc.createElement('pre');
        const code = doc.createElement('code');
        code.textContent = b.text;
        pre.appendChild(code);
        box.append(head, pre);
        frag.appendChild(box);
      } else if (b.type === 'heading') {
        const h = doc.createElement(`h${b.level + 2}`);   // 말풍선 안이라 h3~h5
        h.className = 'md-h';
        renderInline(b.inlines, doc, handlers, h);
        frag.appendChild(h);
      } else if (b.type === 'para') {
        const p = doc.createElement('p');
        renderInline(b.inlines, doc, handlers, p);
        frag.appendChild(p);
      } else if (b.type === 'list') {
        frag.appendChild(renderList(b, doc, handlers));
      } else if (b.type === 'quote') {
        const q = doc.createElement('blockquote');
        q.appendChild(render(b.blocks, doc, handlers));
        frag.appendChild(q);
      } else if (b.type === 'rule') {
        frag.appendChild(doc.createElement('hr'));
      } else if (b.type === 'raw') {
        const pre = doc.createElement('pre');
        pre.className = 'md-raw';
        pre.textContent = b.text;
        frag.appendChild(pre);
      }
    }
    return frag;
  }

  globalThis.EmmaMarkdown = { parse, parseInline, render };
})();
