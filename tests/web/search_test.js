// Tokenized search, field prefixes, quoted phrases, negation and accent folding
// (static/app/search.js). Run: node tests/web/search_test.js
const fs = require('fs');
const path = require('path');
const assert = require('assert');

const commonSrc = fs.readFileSync(path.join(__dirname, '../../static/app/common.js'), 'utf8');
const searchSrc = fs.readFileSync(path.join(__dirname, '../../static/app/search.js'), 'utf8');

// Extract searchable() from common.js so tests exercise the exact same normalizer
const searchableMatch = commonSrc.match(/function searchable\([\s\S]*?\n\}/);
assert.ok(searchableMatch, 'searchable() found in common.js');

const window = {};
new Function('window', searchableMatch[0] + '\nwindow.searchable = searchable;\n' + searchSrc)(window);
const { parseQuery, indexBook, matchesQuery } = window.BookSearch;

const langNames = { en: 'English', 'en-GB': 'British English', es: 'Spanish', fr: 'French' };
const langName = (code) => langNames[code] || code;

const books = [
  {
    id: 'hobbit',
    status: 'notstarted',
    data: {
      path: 'Fantasy/The Hobbit.epub',
      folder: 'Fantasy',
      title: 'The Hobbit',
      authors: 'J.R.R. Tolkien',
      authorList: 'J.R.R. Tolkien',
      series: 'Middle-earth',
      format: 'EPUB',
      language: 'en',
      publisher: 'Allen & Unwin',
      subjects: ['Fantasy', 'Adventure'],
    },
  },
  {
    id: 'lotr-epub',
    status: 'reading',
    data: {
      path: 'Fantasy/Lord of the Rings.epub',
      folder: 'Fantasy',
      title: 'The Lord of the Rings',
      authors: 'J.R.R. Tolkien',
      authorList: 'J.R.R. Tolkien',
      series: 'Middle-earth',
      format: 'EPUB',
      language: 'en-GB',
      publisher: 'HarperCollins',
      subjects: ['Fantasy', 'Epic Fiction'],
    },
  },
  {
    id: 'lotr-pdf',
    status: 'finished',
    data: {
      path: 'Fantasy/Lord of the Rings.pdf',
      folder: 'Fantasy',
      title: 'The Lord of the Rings',
      authors: 'J.R.R. Tolkien',
      authorList: 'J.R.R. Tolkien',
      series: 'Middle-earth',
      format: 'PDF',
      language: 'en',
      publisher: 'HarperCollins',
      subjects: ['Fantasy'],
    },
  },
  {
    id: 'fundacion',
    status: 'finished',
    data: {
      path: 'Ciencia Ficción/Fundación.epub',
      folder: 'Ciencia Ficción',
      title: 'Fundación',
      authors: 'Isaac Asimov',
      authorList: 'Isaac Asimov',
      series: 'Trilogía de la Fundación',
      format: 'EPUB',
      language: 'es',
      publisher: 'Debolsillo',
      subjects: ['Ciencia ficción', 'Clásicos'],
    },
  },
].map((b) => ({ ...b, index: indexBook(b.data, langName) }));

const find = (q) => {
  const tokens = parseQuery(q);
  return books.filter((b) => matchesQuery(b.index, tokens, b.status)).map((b) => b.id);
};

// Multi-word non-contiguous search
assert.deepStrictEqual(find('tolkien hobbit'), ['hobbit']);
assert.deepStrictEqual(find('hobbit tolkien'), ['hobbit']);

// Accent-folded matching across title, folder, series, and subjects
assert.deepStrictEqual(find('fundacion'), ['fundacion']);
assert.deepStrictEqual(find('clasicos asimov'), ['fundacion']);
assert.deepStrictEqual(find('subject:clasicos'), ['fundacion']);
assert.deepStrictEqual(find('folder:"ciencia ficcion"'), ['fundacion']);

// Quoted phrase + field prefix + negation
assert.deepStrictEqual(find('"lord of the rings" lang:en -pdf'), ['lotr-epub']);
assert.deepStrictEqual(find('"lord of the rings" lang:en'), ['lotr-epub', 'lotr-pdf']);
assert.deepStrictEqual(find('-"lord of the rings" tolkien'), ['hobbit']);

// Phrase does not accidentally cross field boundaries (end of title + start of author)
assert.deepStrictEqual(find('"hobbit j.r.r."'), []);

// All field prefixes and aliases
assert.deepStrictEqual(find('title:hobbit'), ['hobbit']);
assert.deepStrictEqual(find('author:asimov'), ['fundacion']);
assert.deepStrictEqual(find('series:middle-earth'), ['hobbit', 'lotr-epub', 'lotr-pdf']);
assert.deepStrictEqual(find('subject:adventure'), ['hobbit']);
assert.deepStrictEqual(find('tag:"epic fiction"'), ['lotr-epub']);
assert.deepStrictEqual(find('lang:es'), ['fundacion']);
assert.deepStrictEqual(find('lang:en'), ['hobbit', 'lotr-epub', 'lotr-pdf']);
assert.deepStrictEqual(find('lang:spanish'), ['fundacion']);
assert.deepStrictEqual(find('publisher:debolsillo'), ['fundacion']);
assert.deepStrictEqual(find('format:pdf'), ['lotr-pdf']);
assert.deepStrictEqual(find('format:epub -lang:es'), ['hobbit', 'lotr-epub']);
assert.deepStrictEqual(find('folder:fantasy'), ['hobbit', 'lotr-epub', 'lotr-pdf']);
assert.deepStrictEqual(find('status:reading'), ['lotr-epub']);
assert.deepStrictEqual(find('status:finished'), ['lotr-pdf', 'fundacion']);
assert.deepStrictEqual(find('status:notstarted'), ['hobbit']);
assert.deepStrictEqual(find('status:unread'), ['hobbit']);
assert.deepStrictEqual(find('-status:finished'), ['hobbit', 'lotr-epub']);

// Negated field prefix
assert.deepStrictEqual(find('-lang:en'), ['fundacion']);
assert.deepStrictEqual(find('tolkien -format:pdf'), ['hobbit', 'lotr-epub']);

// Unknown prefix treated as plain text; incomplete prefix/negation ignored gracefully
assert.deepStrictEqual(parseQuery('lang: -'), []);
assert.deepStrictEqual(parseQuery('re:zero'), [{ field: null, value: 're:zero', negated: false }]);
assert.deepStrictEqual(find('"lord of the rings'), ['lotr-epub', 'lotr-pdf']);

console.log('search: ok');
