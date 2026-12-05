// Notes in Markdown: shown as formatted text, and written in an editor that
// formats as you type, like Notion. The note is kept as Markdown, so KOReader,
// the exports and any other tool read it as it is.
//
//   Markdown.toHtml(md)            safe HTML of a note (headings, lists, to-dos,
//                                  quotes, code, links, bold, italics…)
//   Markdown.render(el, md)        shows a note in `el`
//   Markdown.fromDom(node)         the Markdown of formatted HTML (the editor's)
//   Markdown.editor(host, opts)    the editor: { value(), set(md), focus(), element }
//
// In the editor, "# " makes a heading, "- " a list, "1. " a numbered list,
// "[] " a to-do, "> " a quote, "```" code and "---" a line; **bold**, *italics*,
// ~~struck~~ and `code` are formatted when closed. "/" opens a menu of blocks,
// and selecting text shows a small bar to format it. Ctrl+Enter saves.
//
// Also used by the Android app's note editor (android/…/assets/editor), so it
// must not depend on the panel's other scripts.
(function () {
  const tr = (s) => (typeof window.t === 'function' ? window.t(s) : s);
  const ZWSP = /\u200B/g;

  // ------------------------------------------------------------------ Markdown → HTML

  const escapeHtml = (s) => s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');

  function safeUrl(url) {
    const u = url.trim();
    if (/^(https?:|mailto:)/i.test(u)) return u;
    if (/^www\./i.test(u)) return 'https://' + u;
    return null;
  }

  // Inline formatting of one line or paragraph (already split into lines)
  function inline(text) {
    const keep = [];
    const stash = (html) => '\u0001' + (keep.push(html) - 1) + '\u0002';
    let s = text
      // Escaped characters stay as they are
      .replace(/\\([!-/:-@[-`{-~])/g, (_, c) => stash(escapeHtml(c)))
      .replace(/`([^`\n]+)`/g, (_, code) => stash('<code>' + escapeHtml(code) + '</code>'));
    s = escapeHtml(s);
    s = s.replace(/\[([^\]\n]+)\]\(([^)\s]+)\)/g, (all, label, url) => {
      const href = safeUrl(url.replace(/&amp;/g, '&'));
      return href ? stash('<a href="' + escapeHtml(href) + '" target="_blank" rel="noopener noreferrer">') + label + stash('</a>') : all;
    });
    s = s.replace(/\*\*(?=\S)([^\n]*?\S)\*\*(?!\*)/g, '<strong>$1</strong>')
      .replace(/__(?=\S)([^\n]*?\S)__/g, '<strong>$1</strong>')
      .replace(/~~(?=\S)([^\n]*?\S)~~/g, '<s>$1</s>')
      .replace(/(^|[^*\w])\*(?=[^\s*])([^*\n]*?[^\s*])\*(?![*\w])/g, '$1<em>$2</em>')
      .replace(/(^|[^_\w])_(?=[^\s_])([^_\n]*?[^\s_])_(?![_\w])/g, '$1<em>$2</em>');
    // eslint-disable-next-line no-control-regex
    return s.replace(/\u0001(\d+)\u0002/g, (_, i) => keep[Number(i)]);
  }

  const LIST = /^(\s*)([-*+]|\d{1,9}[.)])\s+(.*)$/;
  const indentOf = (line) => line.match(/^\s*/)[0].replace(/\t/g, '    ').length;

  function isBlockStart(line) {
    return /^\s{0,3}(#{1,6}\s|>|```|([-*_])(\s*\2){2,}\s*$)/.test(line) || LIST.test(line);
  }

  // A list from line `i`; returns [html, next line]
  function list(lines, i) {
    const base = indentOf(lines[i]);
    const ordered = /\d/.test(LIST.exec(lines[i])[2]);
    const start = ordered ? parseInt(LIST.exec(lines[i])[2], 10) : 1;
    let tasks = false;
    const items = [];
    while (i < lines.length) {
      const line = lines[i];
      const m = LIST.exec(line);
      if (!m || indentOf(line) !== base || /\d/.test(m[2]) !== ordered) break;
      let text = m[3];
      let task = null;
      const tm = /^\[([ xX])\]\s+(.*)$/.exec(text) || /^\[([ xX])\]$/.exec(text);
      if (tm) { task = tm[1] !== ' '; text = tm[2] || ''; tasks = true; }
      i++;
      // Lines that go on the item, and lists inside it
      let inner = '';
      while (i < lines.length && lines[i].trim() && indentOf(lines[i]) > base) {
        if (LIST.test(lines[i])) {
          const [html, next] = list(lines, i);
          inner += html;
          i = next;
        } else {
          text += '\n' + lines[i].trim();
          i++;
        }
      }
      const body = inline(text).replace(/\n/g, '<br>');
      items.push(task === null
        ? '<li>' + body + inner + '</li>'
        : '<li class="md-task" data-checked="' + task + '">' + body + inner + '</li>');
      // A blank line between items of the same list does not end it
      // (to-dos and other items are kept apart, as the editor writes them)
      const next = i + 1 < lines.length && !lines[i].trim() ? LIST.exec(lines[i + 1]) : null;
      if (next && indentOf(lines[i + 1]) === base && /^\[[ xX]\]/.test(next[3]) === (task !== null)) i++;
    }
    const tag = ordered ? 'ol' : 'ul';
    const attrs = (ordered && start !== 1 ? ' start="' + start + '"' : '') + (tasks ? ' class="md-tasks"' : '');
    return ['<' + tag + attrs + '>' + items.join('') + '</' + tag + '>', i];
  }

  function toHtml(md) {
    const lines = String(md || '').replace(/\r\n?/g, '\n').split('\n');
    const out = [];
    let i = 0;
    while (i < lines.length) {
      const line = lines[i];
      if (!line.trim()) { i++; continue; }
      const fence = /^\s{0,3}```\s*([\w+-]*)\s*$/.exec(line);
      if (fence) {
        const code = [];
        i++;
        while (i < lines.length && !/^\s{0,3}```\s*$/.test(lines[i])) code.push(lines[i++]);
        i++;
        out.push('<pre><code>' + escapeHtml(code.join('\n')) + '</code></pre>');
        continue;
      }
      const h = /^\s{0,3}(#{1,6})\s+(.*?)\s*#*\s*$/.exec(line);
      if (h) {
        const level = Math.min(h[1].length, 3);
        out.push('<h' + level + '>' + inline(h[2]) + '</h' + level + '>');
        i++;
        continue;
      }
      if (/^\s{0,3}([-*_])(\s*\1){2,}\s*$/.test(line)) {
        out.push('<hr>');
        i++;
        continue;
      }
      if (/^\s{0,3}>/.test(line)) {
        const inner = [];
        while (i < lines.length && /^\s{0,3}>/.test(lines[i])) inner.push(lines[i++].replace(/^\s{0,3}>\s?/, ''));
        out.push('<blockquote>' + toHtml(inner.join('\n')) + '</blockquote>');
        continue;
      }
      if (LIST.test(line)) {
        const [html, next] = list(lines, i);
        out.push(html);
        i = next;
        continue;
      }
      const para = [line.trim()];
      i++;
      while (i < lines.length && lines[i].trim() && !isBlockStart(lines[i])) para.push(lines[i++].trim());
      // Each line break stays, as notes written as plain text expect
      out.push('<p>' + para.map(inline).join('<br>') + '</p>');
    }
    return out.join('');
  }

  // ------------------------------------------------------------------ HTML → Markdown

  const BLOCKS = new Set(['P', 'DIV', 'H1', 'H2', 'H3', 'H4', 'H5', 'H6', 'UL', 'OL', 'LI', 'BLOCKQUOTE', 'PRE', 'HR']);
  const isBlock = (n) => n.nodeType === 1 && BLOCKS.has(n.nodeName.toUpperCase());

  function escapeText(s) {
    return s.replace(/([\\*`[\]])/g, '\\$1').replace(/~~/g, '\\~\\~')
      .replace(/(^|[\s(])_|_(?=$|[\s.,;:!?)])/g, (m) => m.replace('_', '\\_'));
  }

  // Inline Markdown of a node's children; `br` gives `brk`
  function inlineOf(node, brk) {
    let out = '';
    node.childNodes.forEach((n) => {
      if (n.nodeType === 3) { out += escapeText(n.data.replace(ZWSP, '').replace(/\n/g, ' ')); return; }
      if (n.nodeType !== 1) return;
      const tag = n.nodeName.toUpperCase();
      if (tag === 'BR') { out += brk; return; }
      if (tag === 'UL' || tag === 'OL') return; // lists inside a list item, written by `listOf`
      const inner = inlineOf(n, brk);
      const wrap = (mark) => {
        // Spaces go outside the marks, or the Markdown would not read as formatted
        const m = /^(\s*)([\s\S]*?)(\s*)$/.exec(inner);
        return m[2] ? m[1] + mark + m[2] + mark + m[3] : inner;
      };
      if (tag === 'STRONG' || tag === 'B') out += wrap('**');
      else if (tag === 'EM' || tag === 'I') out += wrap('*');
      else if (tag === 'S' || tag === 'DEL' || tag === 'STRIKE') out += wrap('~~');
      else if (tag === 'CODE') {
        const text = (n.textContent || '').replace(ZWSP, '');
        out += text ? '`' + text.replace(/`/g, '') + '`' : '';
      } else if (tag === 'A') {
        const href = n.getAttribute('href') || '';
        out += href && safeUrl(href) ? '[' + inner + '](' + href.replace(/[()\s]/g, encodeURIComponent) + ')' : inner;
      } else if (tag === 'SPAN' && /font-weight:\s*(bold|[6-9]00)/.test(n.getAttribute('style') || '')) out += wrap('**');
      else if (tag === 'SPAN' && /font-style:\s*italic/.test(n.getAttribute('style') || '')) out += wrap('*');
      else out += inner;
    });
    return out;
  }

  // A line of a paragraph must not start as a block would
  const guardLine = (line) => line.replace(/^(\s*)(#{1,6}\s|>|[-+]\s|\d+[.)]\s|(?:-\s*){3,}$)/, '$1\\$2');

  function listOf(node, depth, out) {
    const ordered = node.nodeName.toUpperCase() === 'OL';
    let n = parseInt(node.getAttribute && node.getAttribute('start'), 10) || 1;
    const pad = '   '.repeat(depth);
    node.childNodes.forEach((li) => {
      if (li.nodeType !== 1) return;
      const tag = li.nodeName.toUpperCase();
      if (tag === 'UL' || tag === 'OL') { listOf(li, depth + 1, out); return; }
      if (tag !== 'LI') return;
      let mark = ordered ? n++ + '.' : '-';
      const cls = (li.getAttribute && li.getAttribute('class')) || '';
      if (/\bmd-task\b/.test(cls)) mark += li.getAttribute('data-checked') === 'true' ? ' [x]' : ' [ ]';
      // Paragraphs inside an item (pasted or made by the browser) are joined
      let text = '';
      li.childNodes.forEach((c) => {
        if (c.nodeType === 1 && /^(P|DIV)$/i.test(c.nodeName)) text += (text ? ' ' : '') + inlineOf(c, ' ');
      });
      text = (inlineOf(li, ' ') + (text ? ' ' + text : '')).trim();
      out.push(pad + mark + ' ' + text);
      li.childNodes.forEach((c) => {
        if (c.nodeType === 1 && /^(UL|OL)$/i.test(c.nodeName)) listOf(c, depth + 1, out);
      });
    });
  }

  function blocksOf(node) {
    const out = [];
    let run = null; // inline nodes outside any block, as one paragraph
    const flush = () => {
      if (!run) return;
      const md = run.map((n) => inlineOf({ childNodes: [n] }, '\n')).join('').trim();
      if (md) out.push(md.split('\n').map(guardLine).join('\n'));
      run = null;
    };
    node.childNodes.forEach((n) => {
      if (!isBlock(n)) {
        if (n.nodeType === 3 || n.nodeType === 1) (run = run || []).push(n);
        return;
      }
      flush();
      const tag = n.nodeName.toUpperCase();
      if (/^H[1-6]$/.test(tag)) {
        const text = inlineOf(n, ' ').trim();
        if (text) out.push('#'.repeat(Math.min(Number(tag[1]), 3)) + ' ' + text);
      } else if (tag === 'HR') out.push('---');
      else if (tag === 'PRE') out.push('```\n' + (n.textContent || '').replace(ZWSP, '').replace(/\n$/, '') + '\n```');
      else if (tag === 'BLOCKQUOTE') {
        const inner = blocksOf(n).join('\n\n');
        if (inner) out.push(inner.split('\n').map((l) => (l ? '> ' + l : '>')).join('\n'));
      } else if (tag === 'UL' || tag === 'OL') {
        const lines = [];
        listOf(n, 0, lines);
        if (lines.length) out.push(lines.join('\n'));
      } else if (tag === 'LI') {
        const lines = [];
        listOf({ nodeName: 'UL', childNodes: [n], getAttribute: () => null }, 0, lines);
        out.push(lines.join('\n'));
      } else if (n.childNodes && Array.from(n.childNodes).some(isBlock)) {
        out.push(...blocksOf(n));
      } else {
        const md = inlineOf(n, '\n').replace(/[ \t]+$/gm, '').trim();
        if (md) out.push(md.split('\n').map(guardLine).join('\n'));
      }
    });
    flush();
    return out;
  }

  const fromDom = (node) => blocksOf(node).join('\n\n').trim();

  // ------------------------------------------------------------------ styles

  const CSS = `
.md-body{line-height:1.55;overflow-wrap:anywhere}
.md-body>:first-child{margin-top:0}
.md-body>:last-child{margin-bottom:0}
.md-body p{margin:0 0 .5em}
.md-body h1,.md-body h2,.md-body h3{margin:.8em 0 .3em;line-height:1.25;font-weight:700}
.md-body h1{font-size:1.35em}
.md-body h2{font-size:1.18em}
.md-body h3{font-size:1.05em}
.md-body ul,.md-body ol{margin:0 0 .5em;padding-left:1.5em}
.md-body ul{list-style:disc}
.md-body ol{list-style:decimal}
.md-body ul ul{list-style:circle}
.md-body li{margin:.1em 0;padding:0}
.md-body ul ul,.md-body ol ol,.md-body ul ol,.md-body ol ul{margin:0}
.md-body ul.md-tasks{padding-left:.25em;list-style:none}
.md-body li.md-task{position:relative;padding-left:1.6em;list-style:none}
.md-body li.md-task::before{content:"";position:absolute;left:0;top:.28em;width:1em;height:1em;box-sizing:border-box;border:1.5px solid var(--muted,#777);border-radius:3px}
.md-body li.md-task[data-checked="true"]{color:var(--muted,#777);text-decoration:line-through}
.md-body li.md-task[data-checked="true"]::before{background:var(--fg,#111);border-color:var(--fg,#111)}
.md-body li.md-task[data-checked="true"]::after{content:"";position:absolute;left:.33em;top:.38em;width:.28em;height:.55em;border:solid var(--pane,#fff);border-width:0 2px 2px 0;transform:rotate(45deg)}
.md-body blockquote{margin:0 0 .5em;padding-left:.8em;border-left:3px solid var(--line-strong,#ccc);color:var(--muted,#666)}
.md-body code{padding:.1em .3em;border-radius:4px;background:var(--soft,#f1f1f1);font-family:var(--mono,monospace);font-size:.9em}
.md-body pre{margin:0 0 .5em;padding:.6em .8em;border-radius:6px;background:var(--soft,#f1f1f1);font-family:var(--mono,monospace);font-size:.88em;white-space:pre-wrap}
.md-body pre code{padding:0;background:none}
.md-body hr{margin:.8em 0;border:0;border-top:1px solid var(--line-strong,#ccc)}
.md-body a{color:inherit;text-decoration:underline;text-underline-offset:2px}
.md-editor{position:relative}
.md-editable{min-height:6em;max-height:50vh;overflow-y:auto;padding:.5em .75em;border:1px solid var(--line-strong,#ccc);border-radius:var(--r-md,8px);background:var(--pane,#fff);color:var(--fg,#111);outline:none;cursor:text}
.md-editable:focus{border-color:var(--fg,#111)}
.md-editable li.md-task::before{cursor:pointer}
.md-editable.is-empty::before{content:attr(data-placeholder);position:absolute;color:var(--muted,#888);pointer-events:none}
.md-editable p:only-child:empty::after{content:""}
.md-menu,.md-bubble{position:fixed;inset:auto;margin:0;z-index:1000;border:1px solid var(--line-strong,#ccc);border-radius:8px;background:var(--pane,#fff);color:var(--fg,#111);box-shadow:0 6px 24px rgba(0,0,0,.18);font-size:14px}
.md-menu{min-width:200px;max-height:280px;overflow-y:auto;padding:4px}
.md-menu button{display:flex;align-items:center;gap:10px;width:100%;padding:6px 8px;border:0;border-radius:6px;background:none;color:inherit;font:inherit;text-align:left;cursor:pointer}
.md-menu button[aria-selected="true"],.md-menu button:hover{background:var(--soft,#f1f1f1)}
.md-menu .md-key{width:22px;text-align:center;font-weight:700;color:var(--muted,#777);font-family:var(--mono,monospace);font-size:12px}
.md-bubble{display:flex;gap:2px;padding:3px}
.md-bubble button{min-width:30px;height:30px;padding:0 6px;border:0;border-radius:6px;background:none;color:inherit;font:inherit;cursor:pointer}
.md-bubble button:hover,.md-bubble button[aria-pressed="true"]{background:var(--soft,#f1f1f1)}
.md-bubble input{width:200px;height:30px;padding:0 8px;border:0;background:none;color:inherit;font:inherit;outline:none}
`;
  function addStyles() {
    if (typeof document === 'undefined' || document.getElementById('md-styles')) return;
    const style = document.createElement('style');
    style.id = 'md-styles';
    style.textContent = CSS;
    document.head.append(style);
  }

  function render(el, md) {
    addStyles();
    el.classList.add('md-body');
    el.innerHTML = toHtml(md);
    return el;
  }

  // ------------------------------------------------------------------ editor

  const BLOCK_TYPES = [
    { type: 'p', key: 'T', label: 'Text', words: 'text paragraph texto parrafo' },
    { type: 'h1', key: 'H1', label: 'Heading 1', words: 'heading title h1 titulo encabezado' },
    { type: 'h2', key: 'H2', label: 'Heading 2', words: 'heading subtitle h2 titulo encabezado' },
    { type: 'h3', key: 'H3', label: 'Heading 3', words: 'heading h3 titulo encabezado' },
    { type: 'ul', key: '•', label: 'Bulleted list', words: 'bulleted list lista puntos viñetas' },
    { type: 'ol', key: '1.', label: 'Numbered list', words: 'numbered list lista numerada' },
    { type: 'task', key: '☐', label: 'To-do list', words: 'todo task check lista tareas casillas' },
    { type: 'quote', key: '❝', label: 'Quote', words: 'quote cita' },
    { type: 'code', key: '<>', label: 'Code', words: 'code codigo' },
    { type: 'hr', key: '—', label: 'Divider', words: 'divider line separador linea' },
  ];

  function editor(host, opts = {}) {
    addStyles();
    const doc = host.ownerDocument;
    const win = doc.defaultView;
    host.classList.add('md-editor');
    const area = doc.createElement('div');
    area.className = 'md-body md-editable';
    area.contentEditable = 'true';
    area.spellcheck = true;
    area.setAttribute('role', 'textbox');
    area.setAttribute('aria-multiline', 'true');
    if (opts.label) area.setAttribute('aria-label', opts.label);
    area.dataset.placeholder = opts.placeholder || '';
    host.replaceChildren(area);

    const changed = () => {
      area.classList.toggle('is-empty', !area.textContent.replace(ZWSP, '').trim() && !area.querySelector('hr, li'));
      if (opts.onChange) opts.onChange(fromDom(area));
    };
    function set(md) {
      area.innerHTML = toHtml(md) || '<p><br></p>';
      changed();
    }
    set(opts.value || '');

    // -------------------------------------------------- where the caret is

    const selection = () => win.getSelection();
    function caretRange() {
      const s = selection();
      if (!s || !s.rangeCount) return null;
      const r = s.getRangeAt(0);
      return area.contains(r.startContainer) ? r : null;
    }
    // The block the caret is in: a paragraph, heading, list item or code block
    function blockAt(node) {
      let n = node;
      while (n && n !== area) {
        if (n.nodeType === 1 && /^(P|DIV|H[1-6]|LI|PRE)$/.test(n.nodeName)) return n;
        n = n.parentNode;
      }
      return null;
    }
    function currentBlock() {
      const r = caretRange();
      if (!r) return null;
      let b = blockAt(r.startContainer);
      if (!b) {
        // Text typed straight into the editor: put it in a paragraph
        const child = r.startContainer === area ? area.childNodes[r.startOffset] || null : r.startContainer;
        if (child && child.parentNode === area && !isBlock(child)) {
          const p = doc.createElement('p');
          area.insertBefore(p, child);
          p.append(child);
          placeCaret(p, r.startContainer === child ? r.startOffset : 0, child);
          b = p;
        }
      }
      return b;
    }
    // Text of the block from its start to the caret
    function textBefore(block) {
      const r = caretRange();
      if (!r || !block) return '';
      const before = doc.createRange();
      before.selectNodeContents(block);
      before.setEnd(r.startContainer, r.startOffset);
      return before.toString().replace(ZWSP, '');
    }
    function placeCaret(node, offset, inside) {
      const r = doc.createRange();
      if (inside && inside.nodeType === 3) r.setStart(inside, Math.min(offset, inside.length));
      else if (node.nodeType === 3) r.setStart(node, Math.min(offset, node.length));
      else r.setStart(node, Math.min(offset, node.childNodes.length));
      r.collapse(true);
      const s = selection();
      s.removeAllRanges();
      s.addRange(r);
    }
    function caretToEnd(node) {
      const r = doc.createRange();
      r.selectNodeContents(node);
      r.collapse(false);
      const s = selection();
      s.removeAllRanges();
      s.addRange(r);
    }
    // Removes `count` characters before the caret, within the block
    function deleteBefore(block, count) {
      const r = caretRange();
      if (!r) return;
      const from = doc.createRange();
      from.selectNodeContents(block);
      from.setEnd(r.startContainer, r.startOffset);
      const text = from.toString();
      // Walk back from the caret over `count` characters
      const walker = doc.createTreeWalker(block, 4);
      let seen = 0;
      const target = text.length - count;
      let start = null;
      for (let t = walker.nextNode(); t; t = walker.nextNode()) {
        if (seen + t.length >= target) { start = { node: t, offset: target - seen }; break; }
        seen += t.length;
      }
      if (!start) return;
      const cut = doc.createRange();
      cut.setStart(start.node, start.offset);
      cut.setEnd(r.startContainer, r.startOffset);
      cut.deleteContents();
      placeCaret(start.node, start.offset);
    }
    const ensureContent = (el) => { if (!el.textContent && !el.querySelector('br, ul, ol')) el.append(doc.createElement('br')); return el; };
    const moveChildren = (from, to) => { Array.from(from.childNodes).forEach((c) => { if (!(c.nodeType === 1 && /^(UL|OL)$/.test(c.nodeName))) to.append(c); }); };

    // Takes a list item out of its list, splitting the list; returns the new paragraph
    function unlist(li) {
      const listEl = li.parentNode;
      const p = doc.createElement('p');
      moveChildren(li, p);
      const nested = Array.from(li.children).filter((c) => /^(UL|OL)$/.test(c.nodeName));
      const after = Array.from(listEl.childNodes).slice(Array.from(listEl.childNodes).indexOf(li) + 1);
      li.remove();
      let tail = null;
      if (after.length) {
        tail = listEl.cloneNode(false);
        if (tail.removeAttribute) tail.removeAttribute('start');
        after.forEach((c) => tail.append(c));
      }
      const parentLi = listEl.parentNode && listEl.parentNode.nodeName === 'LI' ? listEl.parentNode : null;
      if (parentLi) {
        // A nested item goes up a level instead
        const up = doc.createElement('li');
        moveChildren(p, up);
        nested.forEach((n) => up.append(n));
        if (tail) up.append(tail);
        parentLi.after(up);
        if (!listEl.children.length) listEl.remove();
        return ensureContent(up);
      }
      listEl.after(p);
      nested.forEach((n) => p.after(n));
      if (tail) (nested.length ? nested[nested.length - 1] : p).after(tail);
      if (!listEl.children.length) listEl.remove();
      return ensureContent(p);
    }
    // Takes a block out of a quote, splitting the quote
    function unquote(block) {
      const quote = block.parentNode;
      const after = Array.from(quote.childNodes).slice(Array.from(quote.childNodes).indexOf(block) + 1);
      quote.after(block);
      if (after.length) {
        const tail = doc.createElement('blockquote');
        after.forEach((c) => tail.append(c));
        block.after(tail);
      }
      if (!quote.childNodes.length) quote.remove();
      return block;
    }
    function joinLists(listEl) {
      const prev = listEl.previousElementSibling;
      if (prev && prev.nodeName === listEl.nodeName && prev.classList.contains('md-tasks') === listEl.classList.contains('md-tasks')) {
        Array.from(listEl.childNodes).forEach((c) => prev.append(c));
        listEl.remove();
        listEl = prev;
      }
      const next = listEl.nextElementSibling;
      if (next && next.nodeName === listEl.nodeName && next.classList.contains('md-tasks') === listEl.classList.contains('md-tasks')) {
        Array.from(next.childNodes).forEach((c) => listEl.append(c));
        next.remove();
      }
      return listEl;
    }

    // Turns the block with the caret into another kind
    function setBlock(type, block = currentBlock()) {
      if (!block) return;
      let b = block;
      if (b.nodeName === 'LI') {
        const listEl = b.parentNode;
        const wanted = type === 'ol' ? 'OL' : 'UL';
        if (type === 'ul' || type === 'ol' || type === 'task') {
          const task = type === 'task';
          // Another kind of list: the whole list changes, as in Notion
          if (listEl.nodeName !== wanted || listEl.classList.contains('md-tasks') !== task) {
            const fresh = doc.createElement(wanted.toLowerCase());
            if (task) fresh.className = 'md-tasks';
            Array.from(listEl.childNodes).forEach((c) => {
              if (c.nodeType === 1 && c.nodeName === 'LI') {
                c.classList.toggle('md-task', task);
                if (task && !c.dataset.checked) c.dataset.checked = 'false';
                if (!task) delete c.dataset.checked;
              }
              fresh.append(c);
            });
            listEl.replaceWith(fresh);
          }
          caretToEnd(b);
          return;
        }
        b = unlist(b);
        if (b.nodeName === 'LI') { caretToEnd(b); return; }
      }
      if (b.parentNode && b.parentNode.nodeName === 'BLOCKQUOTE' && type !== 'quote') b = unquote(b);
      const text = () => (b.textContent || '').replace(ZWSP, '');
      let target;
      if (type === 'hr') {
        const hr = doc.createElement('hr');
        if (text().trim()) {
          b.after(hr);
          target = doc.createElement('p');
          hr.after(ensureContent(target));
        } else {
          b.before(hr);
          target = doc.createElement('p');
          b.replaceWith(ensureContent(target));
        }
      } else if (type === 'code') {
        target = doc.createElement('pre');
        target.textContent = text() || '\n';
        b.replaceWith(target);
      } else if (type === 'quote') {
        if (b.parentNode.nodeName === 'BLOCKQUOTE') { caretToEnd(b); return; }
        const p = doc.createElement('p');
        moveChildren(b, p);
        const quote = doc.createElement('blockquote');
        quote.append(ensureContent(p));
        b.replaceWith(quote);
        const prev = quote.previousElementSibling;
        if (prev && prev.nodeName === 'BLOCKQUOTE') { Array.from(quote.childNodes).forEach((c) => prev.append(c)); quote.remove(); }
        target = p;
      } else if (type === 'ul' || type === 'ol' || type === 'task') {
        const listEl = doc.createElement(type === 'ol' ? 'ol' : 'ul');
        const li = doc.createElement('li');
        if (type === 'task') { listEl.className = 'md-tasks'; li.className = 'md-task'; li.dataset.checked = 'false'; }
        if (b.nodeName === 'PRE') li.textContent = text(); else moveChildren(b, li);
        listEl.append(ensureContent(li));
        b.replaceWith(listEl);
        joinLists(listEl);
        target = li;
      } else {
        target = doc.createElement(type === 'p' ? 'p' : type);
        if (b.nodeName === 'PRE') target.textContent = text(); else moveChildren(b, target);
        b.replaceWith(ensureContent(target));
      }
      caretToEnd(target);
    }

    // -------------------------------------------------- formatting as you type

    const SHORTCUTS = [
      [/^#$/, 'h1'], [/^##$/, 'h2'], [/^###$/, 'h3'], [/^[-*+]$/, 'ul'], [/^1[.)]$/, 'ol'],
      [/^\[ ?\]$/, 'task'], [/^\[[xX]\]$/, 'task-done'], [/^>$/, 'quote'],
    ];
    const INLINE = [
      [/\*\*([^*\s](?:[^*]*[^*\s])?)\*\*$/, 'strong'],
      [/~~([^~\s](?:[^~]*[^~\s])?)~~$/, 's'],
      [/`([^`]+)`$/, 'code'],
      [/(?:^|[^*\w])\*([^*\s](?:[^*]*[^*\s])?)\*$/, 'em'],
      [/(?:^|[^_\w])_([^_\s](?:[^_]*[^_\s])?)_$/, 'em'],
    ];

    function blockShortcut(block, typed) {
      if (!block || block.nodeName === 'PRE') return false;
      const before = textBefore(block);
      if (typed === ' ') {
        const marker = before.slice(0, -1);
        if (before.slice(-1) !== ' ' && before.slice(-1) !== '\u00a0') return false;
        const hit = SHORTCUTS.find(([re]) => re.test(marker));
        if (!hit) return false;
        if (block.nodeName === 'LI' && /^(h1|h2|h3|quote)$/.test(hit[1])) return false;
        deleteBefore(block, before.length);
        if (hit[1] === 'task-done') {
          setBlock('task');
          const li = currentBlock();
          if (li && li.nodeName === 'LI') li.dataset.checked = 'true';
        } else setBlock(hit[1]);
        return true;
      }
      if (typed === '`' && before === '```' && block.nodeName !== 'LI') {
        deleteBefore(block, 3);
        setBlock('code');
        return true;
      }
      if (typed === '-' && /^(-{3}|—-)$/.test(before) && block.nodeName !== 'LI') {
        deleteBefore(block, before.length);
        setBlock('hr');
        return true;
      }
      return false;
    }

    function inlineShortcut() {
      const r = caretRange();
      if (!r || !r.collapsed || r.startContainer.nodeType !== 3) return false;
      const node = r.startContainer;
      if (node.parentNode.closest && node.parentNode.closest('code, pre')) return false;
      const before = node.data.slice(0, r.startOffset);
      for (const [re, tag] of INLINE) {
        const m = re.exec(before);
        if (!m) continue;
        const whole = m[0].slice(m[0].indexOf(m[0].match(/[*_~`]/)[0]));
        const start = r.startOffset - whole.length;
        const range = doc.createRange();
        range.setStart(node, start);
        range.setEnd(node, r.startOffset);
        range.deleteContents();
        const el = doc.createElement(tag);
        el.textContent = m[1];
        range.insertNode(el);
        // The caret goes after it, out of the formatting
        const after = doc.createTextNode('\u200B');
        el.after(after);
        placeCaret(after, 1);
        return true;
      }
      return false;
    }

    // -------------------------------------------------- the "/" menu

    let menu = null;
    // Shown over everything, a modal dialog too: in the top layer where the browser can
    function float(el) {
      if (typeof el.showPopover === 'function') {
        el.popover = 'manual';
        doc.body.append(el);
        el.showPopover();
      } else {
        (host.closest('dialog') || doc.body).append(el);
      }
    }
    function closeMenu() {
      if (menu) { menu.el.remove(); menu = null; }
    }
    function openMenu(block) {
      closeMenu();
      const el = doc.createElement('div');
      el.className = 'md-menu';
      el.setAttribute('role', 'listbox');
      el.setAttribute('aria-label', tr('Blocks'));
      float(el);
      menu = { el, block, start: textBefore(block).length - 1, items: [], index: 0 };
      paintMenu('');
      positionAtCaret(el);
    }
    function positionAtCaret(el) {
      const r = caretRange();
      if (!r) return;
      let rect = r.getBoundingClientRect();
      if (!rect || (!rect.top && !rect.left)) rect = (blockAt(r.startContainer) || area).getBoundingClientRect();
      const h = el.offsetHeight;
      const w = el.offsetWidth;
      const below = rect.bottom + 6 + h < win.innerHeight;
      el.style.top = Math.max(4, below ? rect.bottom + 6 : rect.top - h - 6) + 'px';
      el.style.left = Math.max(4, Math.min(rect.left, win.innerWidth - w - 4)) + 'px';
    }
    function paintMenu(query) {
      const q = query.toLowerCase().normalize('NFD').replace(/[\u0300-\u036f]/g, '');
      menu.items = BLOCK_TYPES.filter((b) => !q || (tr(b.label) + ' ' + b.label + ' ' + b.words).toLowerCase()
        .normalize('NFD').replace(/[\u0300-\u036f]/g, '').includes(q));
      if (!menu.items.length) { closeMenu(); return; }
      menu.index = Math.min(menu.index, menu.items.length - 1);
      menu.el.replaceChildren(...menu.items.map((b, i) => {
        const btn = doc.createElement('button');
        btn.type = 'button';
        btn.setAttribute('role', 'option');
        btn.setAttribute('aria-selected', i === menu.index);
        const key = doc.createElement('span');
        key.className = 'md-key';
        key.textContent = b.key;
        btn.append(key, doc.createTextNode(tr(b.label)));
        btn.addEventListener('mousedown', (e) => { e.preventDefault(); choose(i); });
        return btn;
      }));
      const current = menu.el.children[menu.index];
      if (current && current.scrollIntoView) current.scrollIntoView({ block: 'nearest' });
    }
    function menuQuery() {
      if (!menu) return null;
      const before = textBefore(menu.block);
      if (currentBlock() !== menu.block || before.length <= menu.start || before[menu.start] !== '/') return null;
      return before.slice(menu.start + 1);
    }
    function choose(i) {
      if (!menu) return;
      const item = menu.items[i];
      const query = menuQuery();
      const block = menu.block;
      closeMenu();
      if (!item || query === null) return;
      deleteBefore(block, query.length + 1);
      setBlock(item.type, block);
      changed();
    }

    // -------------------------------------------------- the bar over selected text

    const bubble = doc.createElement('div');
    bubble.className = 'md-bubble';
    bubble.setAttribute('role', 'toolbar');
    bubble.setAttribute('aria-label', tr('Format'));
    bubble.hidden = true;
    let floated = false;
    let savedRange = null;
    const FORMATS = [
      ['bold', '<b>B</b>', 'Bold'], ['italic', '<i>I</i>', 'Italics'], ['strikeThrough', '<s>S</s>', 'Strikethrough'],
      ['code', '<code>&lt;/&gt;</code>', 'Code'], ['link', '🔗', 'Link'],
    ];
    function paintBubble() {
      bubble.replaceChildren(...FORMATS.map(([cmd, html, label]) => {
        const b = doc.createElement('button');
        b.type = 'button';
        b.innerHTML = html;
        b.title = tr(label);
        b.setAttribute('aria-label', tr(label));
        b.addEventListener('mousedown', (e) => e.preventDefault());
        b.addEventListener('click', () => format(cmd));
        return b;
      }));
    }
    function hideBubble() {
      bubble.hidden = true;
      if (floated) {
        if (typeof bubble.hidePopover === 'function' && bubble.popover) { try { bubble.hidePopover(); } catch { } }
        bubble.remove();
        floated = false;
      }
    }
    function showBubble() {
      const r = caretRange();
      if (!r || r.collapsed || !area.contains(r.commonAncestorContainer) || (r.commonAncestorContainer.parentNode && r.commonAncestorContainer.parentNode.closest && r.commonAncestorContainer.parentNode.closest('pre'))) {
        if (!bubble.contains(doc.activeElement)) hideBubble();
        return;
      }
      if (bubble.hidden || !bubble.querySelector('button')) paintBubble();
      bubble.hidden = false;
      if (!floated) { float(bubble); floated = true; }
      const rect = r.getBoundingClientRect();
      bubble.style.top = Math.max(4, rect.top - bubble.offsetHeight - 8) + 'px';
      bubble.style.left = Math.max(4, Math.min(rect.left + rect.width / 2 - bubble.offsetWidth / 2, win.innerWidth - bubble.offsetWidth - 4)) + 'px';
    }
    function format(cmd) {
      if (cmd === 'link') {
        savedRange = caretRange() && caretRange().cloneRange();
        const input = doc.createElement('input');
        input.type = 'url';
        input.placeholder = 'https://…';
        input.setAttribute('aria-label', tr('Link'));
        bubble.replaceChildren(input);
        input.focus();
        input.addEventListener('keydown', (e) => {
          if (e.key === 'Enter') {
            e.preventDefault();
            e.stopPropagation();
            const url = safeUrl(input.value || '');
            area.focus();
            const s = selection();
            s.removeAllRanges();
            if (savedRange) s.addRange(savedRange);
            if (url) doc.execCommand('createLink', false, url);
            hideBubble();
            changed();
          } else if (e.key === 'Escape') {
            e.preventDefault();
            e.stopPropagation();
            area.focus();
            hideBubble();
          }
        });
        input.addEventListener('blur', () => setTimeout(hideBubble, 150));
        return;
      }
      if (cmd === 'code') {
        const r = caretRange();
        if (!r || r.collapsed) return;
        const inCode = r.commonAncestorContainer.parentNode && r.commonAncestorContainer.parentNode.closest && r.commonAncestorContainer.parentNode.closest('code');
        if (inCode) {
          inCode.replaceWith(doc.createTextNode(inCode.textContent));
        } else {
          const code = doc.createElement('code');
          code.textContent = r.toString();
          r.deleteContents();
          r.insertNode(code);
          const s = selection();
          s.removeAllRanges();
          const sel = doc.createRange();
          sel.selectNodeContents(code);
          s.addRange(sel);
        }
        changed();
        return;
      }
      doc.execCommand(cmd, false, null);
      changed();
      showBubble();
    }

    // -------------------------------------------------- events

    area.addEventListener('focus', () => {
      try { doc.execCommand('defaultParagraphSeparator', false, 'p'); } catch { }
    });
    area.addEventListener('beforeinput', (e) => {
      // In code, Enter is a new line
      if (e.inputType === 'insertParagraph') {
        const block = currentBlock();
        if (block && block.nodeName === 'PRE') {
          e.preventDefault();
          const text = block.textContent;
          const before = textBefore(block);
          if (before.length === text.length && /\n\n$/.test(text.replace(/\n$/, '\n'))) {
            // Enter on an empty last line leaves the code block
            block.textContent = text.replace(/\n+$/, '');
            const p = ensureContent(doc.createElement('p'));
            block.after(p);
            caretToEnd(p);
          } else {
            doc.execCommand('insertText', false, '\n');
          }
          changed();
        }
      }
    });
    area.addEventListener('input', (e) => {
      const block = currentBlock();
      if (e.inputType === 'insertText' && e.data) {
        const typed = e.data.slice(-1);
        if (typed === '/' && block && /(^|\s)\/$/.test(textBefore(block)) && block.nodeName !== 'PRE') openMenu(block);
        else if (menu) {
          const q = menuQuery();
          if (q === null || /\s\s$/.test(q) || q.length > 24) closeMenu(); else paintMenu(q);
        }
        if (!menu) blockShortcut(block, typed === '\u00a0' ? ' ' : typed) || ('*_~`'.includes(typed) && inlineShortcut());
      } else if (menu) {
        const q = menuQuery();
        if (q === null) closeMenu(); else paintMenu(q);
      }
      if (e.inputType === 'insertParagraph' && block && block.nodeName === 'LI') {
        // A new item after a to-do is a to-do too, not done yet
        const prev = block.previousElementSibling;
        const task = Boolean(prev && prev.classList.contains('md-task'));
        block.classList.toggle('md-task', task);
        if (task) block.dataset.checked = 'false'; else delete block.dataset.checked;
      }
      if (e.inputType === 'insertParagraph' && block && /^H[1-6]$/.test(block.nodeName) && !block.textContent && block.previousElementSibling && /^H[1-6]$/.test(block.previousElementSibling.nodeName)) {
        // Enter at the end of a heading goes on with text
        setBlock('p', block);
      }
      changed();
    });
    area.addEventListener('keydown', (e) => {
      if (menu) {
        if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
          e.preventDefault();
          menu.index = (menu.index + (e.key === 'ArrowDown' ? 1 : -1) + menu.items.length) % menu.items.length;
          paintMenu(menuQuery() || '');
          return;
        }
        if (e.key === 'Enter' || e.key === 'Tab') { e.preventDefault(); choose(menu.index); return; }
        if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); closeMenu(); return; }
      }
      if (e.key === 'Enter' && (e.ctrlKey || e.metaKey)) {
        e.preventDefault();
        if (opts.onSubmit) opts.onSubmit(fromDom(area));
        return;
      }
      if (e.key === 'Escape' && !bubble.hidden) { e.stopPropagation(); hideBubble(); return; }
      const block = currentBlock();
      if (!block) return;
      const r = caretRange();
      const atStart = r && r.collapsed && textBefore(block) === '';
      if (e.key === 'Backspace' && atStart) {
        // At the start of a heading, quote, list item or code: back to text, as in Notion
        const quoted = block.parentNode && block.parentNode.nodeName === 'BLOCKQUOTE';
        if (block.nodeName !== 'P' || quoted) {
          e.preventDefault();
          setBlock('p', block);
          const now = currentBlock();
          if (now) placeCaret(now, 0);
          changed();
          return;
        }
      }
      if (e.key === 'Enter' && !e.shiftKey && block.parentNode && block.parentNode.nodeName === 'BLOCKQUOTE' && !block.textContent.replace(ZWSP, '').trim()) {
        // Enter on an empty line of a quote leaves it
        e.preventDefault();
        setBlock('p', block);
        changed();
        return;
      }
      if (e.key === 'Tab' && block.nodeName === 'LI') {
        e.preventDefault();
        doc.execCommand(e.shiftKey ? 'outdent' : 'indent', false, null);
        changed();
        return;
      }
      if ((e.ctrlKey || e.metaKey) && !e.altKey) {
        const k = e.key.toLowerCase();
        if (k === 'e') { e.preventDefault(); format('code'); }
        if (k === 'k') { e.preventDefault(); if (caretRange() && !caretRange().collapsed) { showBubble(); format('link'); } }
        if (e.shiftKey && (k === 'x' || k === 's')) { e.preventDefault(); format('strikeThrough'); }
      }
    });
    // To-dos are ticked by clicking their box
    area.addEventListener('mousedown', (e) => {
      const li = e.target.closest && e.target.closest('li.md-task');
      if (!li || !area.contains(li)) return;
      const box = li.getBoundingClientRect();
      const em = parseFloat(win.getComputedStyle(li).fontSize) || 16;
      if (e.clientX - box.left > em * 1.3) return;
      e.preventDefault();
      li.dataset.checked = li.dataset.checked === 'true' ? 'false' : 'true';
      changed();
    });
    area.addEventListener('paste', (e) => {
      const text = e.clipboardData && e.clipboardData.getData('text/plain');
      if (text == null) return;
      e.preventDefault();
      // Several lines, or Markdown: pasted formatted; else as plain text
      if (/\n/.test(text.trim()) || /(\*\*|__|~~|`|\[[^\]]+\]\()/.test(text) || isBlockStart(text)) {
        doc.execCommand('insertHTML', false, toHtml(text));
      } else {
        doc.execCommand('insertText', false, text);
      }
      changed();
    });
    area.addEventListener('blur', () => setTimeout(() => {
      if (doc.activeElement !== area) closeMenu();
    }, 150));
    const onSelection = () => {
      if (doc.activeElement === area) showBubble();
      else if (!bubble.contains(doc.activeElement)) hideBubble();
    };
    doc.addEventListener('selectionchange', onSelection);
    const onScroll = () => { closeMenu(); hideBubble(); };
    area.addEventListener('scroll', onScroll);

    return {
      element: area,
      value: () => fromDom(area),
      set,
      // For buttons outside the editor (the Android app's bar): the block with the caret
      // becomes `type` (as in the "/" menu), or the selected text gets a format
      block(type) {
        if (!caretRange()) caretToEnd(area.lastElementChild || area);
        const b = currentBlock();
        // The same kind again makes it text, as a toggle
        const same = b && ((type === 'quote' && b.parentNode.nodeName === 'BLOCKQUOTE')
          || (type === 'task' && b.classList && b.classList.contains('md-task'))
          || (type === 'ul' && b.nodeName === 'LI' && b.parentNode.nodeName === 'UL' && !b.classList.contains('md-task'))
          || (type === 'ol' && b.nodeName === 'LI' && b.parentNode.nodeName === 'OL')
          || b.nodeName === type.toUpperCase());
        setBlock(same ? 'p' : type, b || undefined);
        area.focus();
        changed();
      },
      format(cmd) {
        area.focus();
        if (cmd === 'code' || cmd === 'link') format(cmd); else { doc.execCommand(cmd, false, null); changed(); }
      },
      focus(atEnd = true) {
        area.focus();
        if (atEnd && area.lastChild) caretToEnd(area.lastElementChild || area);
      },
      destroy() {
        closeMenu();
        bubble.remove();
        doc.removeEventListener('selectionchange', onSelection);
      },
    };
  }

  // Plain text of a note, for searching and short previews
  function plain(md) {
    return String(md || '')
      .replace(/^\s{0,3}(#{1,6}|>|[-*+]\s+\[[ xX]\]|[-*+]|\d+[.)])\s+/gm, '')
      .replace(/^\s*```.*$/gm, '')
      .replace(/^\s*([-*_])(\s*\1){2,}\s*$/gm, '')
      .replace(/\[([^\]]+)\]\([^)]+\)/g, '$1')
      .replace(/(\*\*|__|~~|`)/g, '')
      .replace(/(^|\W)[*_](\S)/g, '$1$2')
      .replace(/(\S)[*_](?=\W|$)/g, '$1')
      .replace(/\\([!-/:-@[-`{-~])/g, '$1')
      .replace(/\n{2,}/g, '\n')
      .trim();
  }

  window.Markdown = { toHtml, fromDom, render, editor, plain };
})();
