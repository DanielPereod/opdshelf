// Notes in Markdown (static/app/markdown.js): what the notes show, and that the
// editor's formatted text gives back the same Markdown. Run: node tests/web/markdown_test.js
const fs = require('fs');
const path = require('path');
const assert = require('assert');
const source = fs.readFileSync(path.join(__dirname, '../../static/app/markdown.js'), 'utf8');

const window = {};
new Function('window', source)(window);
const { toHtml, fromDom, plain } = window.Markdown;

// A small DOM of the HTML the module writes, enough for `fromDom`
function parse(html) {
  const root = { nodeType: 1, nodeName: 'DIV', childNodes: [], attrs: {} };
  const stack = [root];
  const decode = (s) => s.replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&quot;/g, '"').replace(/&amp;/g, '&');
  const re = /<\/?([a-zA-Z0-9]+)([^>]*)>|([^<]+)/g;
  let m;
  while ((m = re.exec(html))) {
    const top = stack[stack.length - 1];
    if (m[3]) { top.childNodes.push({ nodeType: 3, data: decode(m[3]), get textContent() { return this.data; } }); continue; }
    if (m[0][1] === '/') { stack.pop(); continue; }
    const attrs = {};
    m[2].replace(/([\w-]+)="([^"]*)"/g, (_, k, v) => { attrs[k] = decode(v); });
    const node = {
      nodeType: 1, nodeName: m[1].toUpperCase(), childNodes: [], attrs,
      getAttribute(k) { return k in this.attrs ? this.attrs[k] : null; },
      get textContent() { return this.childNodes.map((c) => c.textContent).join(''); },
    };
    top.childNodes.push(node);
    if (!/^(br|hr|input)$/i.test(m[1])) stack.push(node);
  }
  return root;
}
const roundTrip = (md) => fromDom(parse(toHtml(md)));

// What a note shows
assert.strictEqual(toHtml('Hola **mundo** y *tú*'), '<p>Hola <strong>mundo</strong> y <em>tú</em></p>');
assert.strictEqual(toHtml('# Título\n\nTexto'), '<h1>Título</h1><p>Texto</p>');
assert.strictEqual(toHtml('line one\nline two'), '<p>line one<br>line two</p>', 'line breaks of plain notes stay');
assert.strictEqual(toHtml('- a\n- b'), '<ul><li>a</li><li>b</li></ul>');
assert.strictEqual(toHtml('3. a\n4. b'), '<ol start="3"><li>a</li><li>b</li></ol>');
assert.strictEqual(toHtml('- [ ] buy\n- [x] read'),
  '<ul class="md-tasks"><li class="md-task" data-checked="false">buy</li><li class="md-task" data-checked="true">read</li></ul>');
assert.strictEqual(toHtml('- a\n  - b\n- c'), '<ul><li>a<ul><li>b</li></ul></li><li>c</li></ul>');
assert.strictEqual(toHtml('> quoted\n> more'), '<blockquote><p>quoted<br>more</p></blockquote>');
assert.strictEqual(toHtml('```\nlet x = 1 < 2;\n```'), '<pre><code>let x = 1 &lt; 2;</code></pre>');
assert.strictEqual(toHtml('---'), '<hr>');
assert.strictEqual(toHtml('`a*b*`'), '<p><code>a*b*</code></p>');
assert.strictEqual(toHtml('snake_case_name'), '<p>snake_case_name</p>');
assert.strictEqual(toHtml('~~no~~'), '<p><s>no</s></p>');
assert.strictEqual(toHtml('**bold *both***'), '<p><strong>bold <em>both</em></strong></p>');
assert.strictEqual(toHtml('***both***'), '<p><strong><em>both</em></strong></p>');

// Nothing from a note runs in the page
assert.strictEqual(toHtml('<img src=x onerror=alert(1)>'), '<p>&lt;img src=x onerror=alert(1)&gt;</p>');
assert.strictEqual(toHtml('[x](javascript:alert(1))'), '<p>[x](javascript:alert(1))</p>');
assert.strictEqual(toHtml('[site](https://a.org/?q=1&b=2)'),
  '<p><a href="https://a.org/?q=1&amp;b=2" target="_blank" rel="noopener noreferrer">site</a></p>');
assert.ok(!toHtml('[a"onmouseover="x](https://a.org)').includes('"onmouseover'));

// The editor's text gives back the same Markdown
[
  'Plain note',
  'Two lines\nof a plain note',
  '# Idea\n\nSome **bold**, *italics*, ~~struck~~ and `code`.',
  '## Sub\n\n### Third',
  '- one\n- two\n   - nested\n- three',
  '1. first\n2. second',
  '- [ ] to do\n- [x] done',
  '- cards\n- string\n\n- [ ] find the lamp',
  '> a quote\n>\n> two paragraphs',
  '```\nfn main() {}\n```',
  'Before\n\n---\n\nAfter',
  'A [link](https://example.org) here',
  'Both ***at once*** here',
  'Stars \\* and \\[brackets\\] stay as they are',
].forEach((md) => assert.strictEqual(roundTrip(md), md, md));

// Text that only looks like Markdown stays text
assert.strictEqual(toHtml(roundTrip('\\# not a heading')), '<p># not a heading</p>');
assert.strictEqual(fromDom(parse('<p>2*3*4 = 24</p>')), '2\\*3\\*4 = 24');
assert.strictEqual(toHtml(fromDom(parse('<p>2*3*4 = 24</p>'))), '<p>2*3*4 = 24</p>');
assert.strictEqual(fromDom(parse('<p>- not a list</p>')), '\\- not a list');
assert.strictEqual(toHtml(fromDom(parse('<p>- not a list</p>'))), '<p>- not a list</p>');
// What browsers write while editing
assert.strictEqual(fromDom(parse('<div>one</div><div><b>two </b>three</div>')), 'one\n\n**two** three');
assert.strictEqual(fromDom(parse('<p>text​</p>')), 'text');
assert.strictEqual(fromDom(parse('<p><br></p>')), '');

// Plain text for searching
assert.strictEqual(plain('# Title\n\n- **bold** and [link](https://a.org)\n- [x] done'), 'Title\nbold and link\ndone');

console.log('markdown: ok');
