// Text settings panel (static/reader/typography.js): EPUB layout switcher is
// only shown when layout options are enabled, persists in localStorage, and
// leaves the TXT reader unaffected.
// Run: node tests/web/typography_test.js
const fs = require('fs');
const path = require('path');
const assert = require('assert');
const source = fs.readFileSync(path.join(__dirname, '../../static/reader/typography.js'), 'utf8');

function makeElement(tag) {
  const el = {
    tagName: tag.toUpperCase(),
    className: '',
    id: '',
    hidden: false,
    textContent: '',
    style: { cssText: '' },
    attrs: {},
    children: [],
    listeners: {},
    checked: false,
    setAttribute(k, v) { this.attrs[k] = String(v); },
    getAttribute(k) { return this.attrs[k]; },
    append(...nodes) { this.children.push(...nodes); },
    addEventListener(ev, fn) { (this.listeners[ev] ||= []).push(fn); },
    click() { (this.listeners.click || []).forEach((fn) => fn({ target: this })); },
    contains(other) { return other === this || this.children.some((c) => c.contains && c.contains(other)); },
    focus() {},
    querySelector(sel) { return this.querySelectorAll(sel)[0] || null; },
    querySelectorAll(sel) {
      const out = [];
      const walk = (n) => {
        for (const c of n.children || []) {
          if (sel === 'button' && c.tagName === 'BUTTON') out.push(c);
          else if (sel === 'input' && c.tagName === 'INPUT') out.push(c);
          else if (sel === '.typo-label' && c.className === 'typo-label') out.push(c);
          walk(c);
        }
      };
      walk(this);
      return out;
    },
  };
  Object.defineProperty(el, 'innerHTML', {
    get() { return this._html || ''; },
    set(val) {
      this._html = val;
      this.children = [];
      if (val.includes('data-step="-1"')) {
        const lbl = makeElement('span'); lbl.className = 'typo-label';
        const opts = makeElement('div'); opts.className = 'typo-options';
        opts.append(makeElement('button'), makeElement('button'));
        this.append(lbl, opts);
      } else if (val.includes('type="checkbox"')) {
        const lbl = makeElement('span'); lbl.className = 'typo-label';
        const inp = makeElement('input');
        this.append(lbl, inp);
      }
    },
  });
  return el;
}

function runEnv(initialStore = {}) {
  const store = { ...initialStore };
  const controls = makeElement('div'); controls.id = 'controls';
  const reader = makeElement('div'); reader.id = 'reader';
  const smaller = makeElement('button'); smaller.id = 'smaller';
  const larger = makeElement('button'); larger.id = 'larger';
  const byId = { controls, reader, smaller, larger };
  const document = {
    createElement: makeElement,
    getElementById: (id) => byId[id] || null,
    addEventListener() {},
  };
  const window = {};
  const storeGet = (k) => (k in store ? store[k] : null);
  const storeSet = (k, v) => { store[k] = String(v); };
  const t = (s) => s;
  new Function('window', 'document', 'storeGet', 'storeSet', 't', source)(window, document, storeGet, storeSet, t);
  return { typography: window.ReaderTypography, reader, store };
}

// 1. TXT reader (no layout option): no Layout row rendered
{
  const { typography, reader } = runEnv();
  let applied = null;
  typography.mount((s) => { applied = s; });
  const panel = reader.children[0];
  const labels = panel.querySelectorAll('.typo-label').map((el) => el.textContent);
  assert.ok(!labels.includes('Layout'), 'TXT reader must not render Layout row');
  assert.strictEqual(applied.layout, 'double');
}

// 2. EPUB reader (layout: true): renders Layout row with Scroll, 1-Column, 2-Column and persists choice
{
  const { typography, reader, store } = runEnv();
  const applied = [];
  typography.mount((s) => { applied.push(s); }, { layout: true });
  const panel = reader.children[0];
  const labels = panel.querySelectorAll('.typo-label').map((el) => el.textContent);
  assert.ok(labels.includes('Layout'), 'EPUB reader renders Layout row');

  const buttons = panel.querySelectorAll('button');
  const scrollBtn = buttons.find((b) => b.textContent === 'Scroll');
  const singleBtn = buttons.find((b) => b.textContent === '1-Column');
  const doubleBtn = buttons.find((b) => b.textContent === '2-Column');
  assert.ok(scrollBtn && singleBtn && doubleBtn, 'all three layout buttons exist');
  assert.strictEqual(doubleBtn.getAttribute('aria-pressed'), 'true');

  singleBtn.click();
  assert.strictEqual(applied[applied.length - 1].layout, 'single');
  assert.strictEqual(JSON.parse(store['opdshelf:typography']).layout, 'single');

  scrollBtn.click();
  assert.strictEqual(applied[applied.length - 1].layout, 'scroll');
  assert.strictEqual(typography.read().layout, 'scroll');
}

// 3. Reloading restores saved layout and rejects invalid values
{
  const { typography } = runEnv({ 'opdshelf:typography': JSON.stringify({ layout: 'single' }) });
  assert.strictEqual(typography.read().layout, 'single');

  const invalid = runEnv({ 'opdshelf:typography': JSON.stringify({ layout: 'bogus' }) });
  assert.strictEqual(invalid.typography.read().layout, 'double');
}

console.log('typography: ok');
