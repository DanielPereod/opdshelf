// Unit tests for PDF text extraction, highlight matching, page clamping, and outline tracking
// (static/reader/pdf_highlights.js). Run: node tests/web/pdf_highlights_test.js
const assert = require('assert');
const fs = require('fs');
const path = require('path');

const source = fs.readFileSync(path.join(__dirname, '../../static/reader/pdf_highlights.js'), 'utf8');
const sandbox = { window: {} };
new Function('window', source)(sandbox.window);
const pdfHl = sandbox.window.PdfHighlights;

// extractPageText joins items with spaces/newlines and tracks [itemIdx, charOffset]
{
  const extracted = pdfHl.extractPageText({
    items: [
      { str: 'Hello', hasEOL: false },
      { str: 'world.', hasEOL: true },
      { str: 'Second line', hasEOL: false },
    ],
  });
  assert.strictEqual(extracted.text, 'Hello world.\nSecond line');
  assert.strictEqual(extracted.at.length, extracted.text.length);
  assert.deepStrictEqual(extracted.at[0], [0, 0]);
  assert.deepStrictEqual(extracted.at[6], [1, 0]);
}

// findMatch locates exact text and disambiguates duplicates using before/after context
{
  const pageText = 'Alpha beta gamma. Later, alpha beta delta. Finally, alpha beta epsilon.';
  const first = pdfHl.findMatch(pageText, 'alpha beta', { before: 'Later, ', after: ' delta.' });
  assert.ok(first, 'expected match for second occurrence');
  assert.strictEqual(pageText.slice(first.start, first.end), 'alpha beta');
  assert.strictEqual(first.start, pageText.indexOf('alpha beta delta'));

  const third = pdfHl.findMatch(pageText, 'alpha beta', { before: 'Finally, ', after: ' epsilon.' });
  assert.ok(third, 'expected match for third occurrence');
  assert.strictEqual(third.start, pageText.indexOf('alpha beta epsilon'));
}

// findMatch works without context (e.g. highlights synced from KOReader) and across line breaks / hyphens
{
  const pageText = 'Distributed sys-\ntems require careful design.';
  const m = pdfHl.findMatch(pageText, 'Distributed systems require', null);
  assert.ok(m, 'expected dehyphenated match across line break');
  assert.strictEqual(pageText.slice(m.start, m.end), 'Distributed sys-\ntems require');

  const ci = pdfHl.findMatch('Chapter One: Introduction', 'chapter one: introduction', null);
  assert.ok(ci, 'expected case-insensitive fallback match');
  assert.strictEqual('Chapter One: Introduction'.slice(ci.start, ci.end), 'Chapter One: Introduction');

  assert.strictEqual(pdfHl.findMatch('Some text', 'missing phrase', null), null);
  assert.strictEqual(pdfHl.findMatch('', 'anything', null), null);
}

// clampPage validates and clamps 1-based page numbers
{
  assert.strictEqual(pdfHl.clampPage('1', 20), 1);
  assert.strictEqual(pdfHl.clampPage('15', 20), 15);
  assert.strictEqual(pdfHl.clampPage('0', 20), 1);
  assert.strictEqual(pdfHl.clampPage('-5', 20), 1);
  assert.strictEqual(pdfHl.clampPage('999', 20), 20);
  assert.strictEqual(pdfHl.clampPage('abc', 20), null);
  assert.strictEqual(pdfHl.clampPage('', 20), null);
}

// activeOutlineIndex tracks the latest outline entry at or before the current page
{
  const outline = [
    { title: 'Cover', page: 1 },
    { title: 'Chapter 1', page: 3 },
    { title: 'Section 1.1', page: 3 },
    { title: 'Chapter 2', page: 10 },
  ];
  assert.strictEqual(pdfHl.activeOutlineIndex(outline, 1), 0);
  assert.strictEqual(pdfHl.activeOutlineIndex(outline, 2), 0);
  assert.strictEqual(pdfHl.activeOutlineIndex(outline, 3), 2);
  assert.strictEqual(pdfHl.activeOutlineIndex(outline, 9), 2);
  assert.strictEqual(pdfHl.activeOutlineIndex(outline, 10), 3);
  assert.strictEqual(pdfHl.activeOutlineIndex([], 5), -1);
}

// pageOf resolves page from page, pos0, or percentage
{
  assert.strictEqual(pdfHl.pageOf({ page: 4, pos0: '2' }, 10), 4);
  assert.strictEqual(pdfHl.pageOf({ pos0: '7' }, 10), 7);
  assert.strictEqual(pdfHl.pageOf({ percentage: 0.5 }, 10), 5);
  assert.strictEqual(pdfHl.pageOf({ page: 99 }, 10), 10);
}

console.log('pdf_highlights: ok');
