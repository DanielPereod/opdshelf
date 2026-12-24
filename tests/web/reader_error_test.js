// Inline reader error recovery helper (ReaderSync.showError in static/reader/sync.js).
// Run: node tests/web/reader_error_test.js
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const assert = require('assert');

const source = fs.readFileSync(path.join(__dirname, '../../static/reader/sync.js'), 'utf8');

function makeElement(tag) {
  const classes = new Set();
  const attrs = new Map();
  const el = {
    tagName: tag.toUpperCase(),
    childNodes: [],
    hidden: false,
    className: '',
    href: '',
    type: '',
    onclick: null,
    classList: {
      add: (c) => classes.add(c),
      remove: (c) => classes.delete(c),
      contains: (c) => classes.has(c),
    },
    setAttribute: (k, v) => attrs.set(k, String(v)),
    getAttribute: (k) => (attrs.has(k) ? attrs.get(k) : null),
    append: (...nodes) => el.childNodes.push(...nodes),
  };
  let text = '';
  Object.defineProperty(el, 'textContent', {
    get: () => {
      if (el.childNodes.length === 0) return text;
      return el.childNodes.map((n) => n.textContent).join('');
    },
    set: (v) => {
      text = String(v);
      el.childNodes = [];
    },
  });
  return el;
}

const sandbox = {
  window: {},
  document: {
    createElement: makeElement,
    createTextNode: (data) => ({ nodeType: 3, textContent: String(data) }),
  },
  t: (key) => key,
};
sandbox.window = sandbox;
vm.runInNewContext(source, sandbox);

const { ReaderSync } = sandbox.window;
assert.strictEqual(typeof ReaderSync.showError, 'function');

const status = makeElement('div');
status.hidden = true;
status.append(makeElement('span'));

let retried = 0;
ReaderSync.showError(status, 'Cannot open this book: <img src=x onerror=alert(1)>', {
  downloadUrl: '/download/dir/book.epub',
  onRetry: () => { retried += 1; },
});

assert.strictEqual(status.hidden, false, 'error overlay must be visible');
assert.strictEqual(status.classList.contains('loading-error'), true, 'must add interactive error class');
assert.strictEqual(status.getAttribute('role'), 'alert', 'must set role=alert');
assert.strictEqual(status.childNodes.length, 1, 'old spinner cleared and replaced by error box');

const box = status.childNodes[0];
assert.strictEqual(box.className, 'reader-error');
const message = box.childNodes[0];
assert.strictEqual(message.tagName, 'P');
assert.strictEqual(message.textContent, 'Cannot open this book: <img src=x onerror=alert(1)>');
assert.strictEqual(message.childNodes.length, 0, 'message must be set via textContent, not parsed HTML');

const actions = box.childNodes[1];
assert.strictEqual(actions.className, 'reader-error-actions');
assert.strictEqual(actions.childNodes.length, 2);

const retryBtn = actions.childNodes[0];
assert.strictEqual(retryBtn.tagName, 'BUTTON');
assert.strictEqual(retryBtn.type, 'button');
assert.ok(retryBtn.textContent.includes('Retry'));
retryBtn.onclick();
assert.strictEqual(retried, 1, 'Retry button must invoke onRetry');

const downloadLink = actions.childNodes[1];
assert.strictEqual(downloadLink.tagName, 'A');
assert.strictEqual(downloadLink.href, '/download/dir/book.epub');
assert.ok(downloadLink.textContent.includes('Download'));

console.log('reader_error_test.js: ok');
