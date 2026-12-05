// Where the EPUB reader (static/reader/steady.js) takes the reader after a panel opens or
// closes, the window changes size or a bookmark is opened. A chapter laid out in columns, one
// per page, as a browser does it: the space after the last word of a page stays at the end of
// that page's last line. A page that starts at that space, or after a picture, must still be
// found on its own page and not on the one before or after.
// Run: node tests/web/steady_test.js
const fs = require('fs');
const path = require('path');
const assert = require('assert');
const source = fs.readFileSync(path.join(__dirname, '../../static/reader/steady.js'), 'utf8');

// Pages 100px wide, 5 lines of 10 characters each (10px a character)
const PAGE = 100;
const PER_LINE = 10;
const LINES = 5;

function makeDoc(parts) {
  const all = [];
  const body = { nodeType: 1, childNodes: [], tag: 'body' };
  all.push(body);
  for (const part of parts) {
    const node = part === 'img'
      ? { nodeType: 1, childNodes: [], tag: 'img', textContent: '' }
      : { nodeType: 3, data: part, get textContent() { return this.data; }, get length() { return this.data.length; } };
    node.parentNode = body;
    body.childNodes.push(node);
    all.push(node);
  }
  Object.defineProperty(body, 'textContent', { get: () => body.childNodes.map((n) => n.textContent).join('') });

  // Lays the text out: each character a slot; a picture takes a whole line of its own
  const boxes = new Map();
  let slot = 0;
  const at = (s) => {
    const line = Math.floor(s / PER_LINE);
    return { left: Math.floor(line / LINES) * PAGE + (s % PER_LINE) * 10, top: (line % LINES) * 20 };
  };
  for (const node of body.childNodes) {
    if (node.nodeType === 1) {
      if (slot % PER_LINE) slot += PER_LINE - (slot % PER_LINE);
      const p = at(slot);
      boxes.set(node, [{ ...p, right: p.left + PAGE, width: PAGE }]);
      slot += PER_LINE;
      continue;
    }
    const chars = [];
    for (const ch of node.data) {
      const p = at(slot);
      if (ch === ' ' && slot % PER_LINE === PER_LINE - 1) {
        // A space that ends a line: no width, at the end of this line and the start of the next
        const next = at(slot + 1);
        chars.push([{ ...p, right: p.left, width: 0 }, { ...next, right: next.left, width: 0 }]);
      } else {
        chars.push([{ ...p, right: p.left + 10, width: 10 }]);
      }
      slot++;
    }
    boxes.set(node, chars);
  }
  for (const node of body.childNodes) {
    if (node.nodeType === 1) node.getClientRects = () => boxes.get(node);
  }

  const doc = {
    body,
    createRange() {
      return {
        setStart(n, o) { this.startContainer = n; this.startOffset = o; },
        setEnd(n, o) { this.endContainer = n; this.endOffset = o; },
        collapse() { this.endContainer = this.startContainer; this.endOffset = this.startOffset; },
        selectNodeContents(n) { this.setStart(n, 0); this.setEnd(n, n.nodeType === 3 ? n.length : n.childNodes.length); },
        getClientRects() {
          const n = this.startContainer;
          if (n.nodeType !== 3) return boxes.get(n) || [];
          return boxes.get(n).slice(this.startOffset, this.endOffset).flat();
        },
      };
    },
    createTreeWalker(root, show) {
      const list = all.filter((n) => n !== root && ((show & 1 && n.nodeType === 1) || (show & 4 && n.nodeType === 3)));
      let index = -1;
      return {
        set currentNode(n) { index = all.indexOf(n); },
        nextNode() {
          const next = list.find((n) => all.indexOf(n) > index);
          if (!next) return null;
          index = all.indexOf(next);
          return next;
        },
      };
    },
  };
  return doc;
}

function load(ePub) {
  const window = {};
  new Function('window', 'ePub', source)(window, ePub);
  return window.ReaderSteady;
}

// "aaaa bbbb " fills a line; 5 lines fill a page. The 50th character, a space, ends page 0
const words = 'aaaa bbbb '.repeat(5) + 'cccc dddd '.repeat(5) + 'eeee ffff '.repeat(5);
const doc = makeDoc([words]);
const text = doc.body.childNodes[0];
const range = (node, offset) => {
  const r = doc.createRange();
  r.setStart(node, offset);
  r.collapse(true);
  return r;
};
const steady = load(undefined);

// A page that starts at the space ending the page before is on its own page
assert.strictEqual(text.data[49], ' ');
assert.strictEqual(steady.placeOf(doc, range(text, 49)).left, PAGE, 'the space at the end of page 0 belongs to page 1');
assert.strictEqual(steady.placeOf(doc, range(text, 50)).left, PAGE);
assert.strictEqual(steady.placeOf(doc, range(text, 0)).left, 0);
// From the element that holds the text
assert.strictEqual(steady.placeOf(doc, range(doc.body, 0)).left, 0);

// The first word of each page
for (const [page, offset] of [[0, 0], [1, 50], [2, 100]]) {
  const first = steady.firstOnPage(doc, page * PAGE, (page + 1) * PAGE);
  assert.ok(first && first.startContainer === text, 'page ' + page + ' has text');
  assert.strictEqual(first.startOffset, offset, 'first character of page ' + page);
}
assert.strictEqual(steady.firstOnPage(doc, 3 * PAGE, 4 * PAGE), null, 'nothing after the last page');

// Two pages side by side: the first word of the left one
const spread = steady.firstOnPage(doc, PAGE, 3 * PAGE);
assert.strictEqual(spread.startOffset, 50);

// A page that starts with a picture: the picture, not the words after it
const pictured = makeDoc(['aaaa bbbb '.repeat(5), 'img', 'cccc dddd '.repeat(5)]);
const img = pictured.body.childNodes[1];
assert.strictEqual(steady.firstOnPage(pictured, PAGE, 2 * PAGE), img);
assert.strictEqual(steady.placeOf(pictured, range(pictured.body, 1)).left, PAGE);

// epub.js asks where a CFI is to show its page: the CFI of the space ending page 0 is on page 1;
// anything else is still answered by epub.js
const ranges = { 'epubcfi(/6/2!/4/2/1:49)': () => range(text, 49) };
class Contents {
  constructor(document) { this.document = document; }
  locationOf() { return { left: -1, top: -1 }; }
}
const ePub = { Contents, CFI: function (cfi) { this.toRange = () => (ranges[cfi] ? ranges[cfi]() : null); } };
load(ePub);
const contents = new Contents(doc);
assert.deepStrictEqual(contents.locationOf('epubcfi(/6/2!/4/2/1:49)'), { left: PAGE, top: 0 });
assert.deepStrictEqual(contents.locationOf('epubcfi(/6/2!/4/8)'), { left: -1, top: -1 });
assert.deepStrictEqual(contents.locationOf('chapter.xhtml#note'), { left: -1, top: -1 });
// Loading it twice does not wrap it twice
load(ePub);
assert.deepStrictEqual(new Contents(doc).locationOf('epubcfi(/6/2!/4/2/1:49)'), { left: PAGE, top: 0 });

console.log('steady: ok');
