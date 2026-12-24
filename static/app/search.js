// Client-side tokenized search for the library: whitespace tokens, quoted
// phrases, leading `-` negation, `field:value` prefixes and precomputed
// accent-folded book indexes.
(function (root) {
  function fold(text) {
    if (typeof root.searchable === 'function') return root.searchable(text);
    return String(text || '').normalize('NFD').replace(/\p{M}/gu, '').toLowerCase();
  }

  const FIELD_ALIASES = {
    title: 'title',
    author: 'author',
    authors: 'author',
    series: 'series',
    subject: 'subject',
    subjects: 'subject',
    tag: 'subject',
    tags: 'subject',
    lang: 'lang',
    language: 'lang',
    publisher: 'publisher',
    format: 'format',
    folder: 'folder',
    status: 'status',
  };

  const STATUS_ALIASES = {
    reading: 'reading',
    'in-progress': 'reading',
    inprogress: 'reading',
    leyendo: 'reading',
    finished: 'finished',
    done: 'finished',
    read: 'finished',
    completed: 'finished',
    terminado: 'finished',
    leido: 'finished',
    notstarted: 'notstarted',
    'not-started': 'notstarted',
    'not started': 'notstarted',
    unread: 'notstarted',
    'sin empezar': 'notstarted',
    'no leido': 'notstarted',
  };

  function subjectsOf(d) {
    if (!d || !d.subjects) return [];
    if (Array.isArray(d.subjects)) return d.subjects.filter(Boolean);
    if (typeof d.subjects === 'string') return d.subjects.split('\n').filter(Boolean);
    return [];
  }

  // Parses a raw search string into `{ field, value, negated }` tokens.
  // Supports quoted phrases, `-` negation (e.g. `-pdf`, `-"exact phrase"`,
  // `-lang:es`, `-subject:"sci fi"`), and `field:value` prefixes.
  function parseQuery(raw) {
    const input = String(raw || '');
    const tokens = [];
    let i = 0;
    const len = input.length;

    function readQuoted() {
      // Assumes input[i] === '"'
      i++;
      let out = '';
      while (i < len) {
        const ch = input[i];
        if (ch === '\\' && i + 1 < len && (input[i + 1] === '"' || input[i + 1] === '\\')) {
          out += input[i + 1];
          i += 2;
        } else if (ch === '"') {
          i++;
          break;
        } else {
          out += ch;
          i++;
        }
      }
      return out;
    }

    function readWord() {
      let out = '';
      while (i < len && !/\s/.test(input[i])) {
        if (input[i] === '"') {
          out += readQuoted();
        } else {
          out += input[i];
          i++;
        }
      }
      return out;
    }

    while (i < len) {
      while (i < len && /\s/.test(input[i])) i++;
      if (i >= len) break;

      let negated = false;
      if (input[i] === '-') {
        if (i + 1 >= len || /\s/.test(input[i + 1])) {
          i++;
          continue;
        }
        negated = true;
        i++;
      }

      if (input[i] === '"') {
        const phrase = fold(readQuoted()).trim();
        if (phrase) tokens.push({ field: null, value: phrase, negated });
        continue;
      }

      // Check for a `field:` prefix before whitespace or quote
      const start = i;
      while (i < len && /[a-zA-Z]/.test(input[i])) i++;
      const maybeField = i > start && i < len && input[i] === ':' ? FIELD_ALIASES[input.slice(start, i).toLowerCase()] : null;

      if (maybeField) {
        i++; // skip ':'
        let rawVal = '';
        if (i < len && input[i] === '"') rawVal = readQuoted();
        else if (i < len && !/\s/.test(input[i])) rawVal = readWord();
        const value = fold(rawVal).trim();
        if (value) tokens.push({ field: maybeField, value, negated });
      } else {
        i = start;
        const word = fold(readWord()).trim();
        if (word) tokens.push({ field: null, value: word, negated });
      }
    }

    return tokens;
  }

  // Precomputes normalized searchable fields for a book row dataset so
  // keystroke filtering does zero string normalization.
  function indexBook(d, languageNameFn) {
    const title = fold(d.title);
    const author = fold((d.authors || '') + (d.authorList ? '\n' + d.authorList : ''));
    const series = fold(d.series);
    const subjects = subjectsOf(d).map(fold).filter(Boolean);
    const lang = fold((d.language || '').trim());
    const langName = d.language && typeof languageNameFn === 'function' ? fold(languageNameFn(d.language)) : '';
    const publisher = fold(d.publisher);
    const format = fold(d.format);
    const folder = fold(d.folder);
    const path = fold(d.path);
    // Joined with `\n` so a quoted phrase cannot accidentally span two fields.
    const all = [
      title,
      author,
      series,
      subjects.join('\n'),
      publisher,
      lang,
      langName,
      format,
      path,
    ].filter(Boolean).join('\n');

    return { title, author, series, subjects, lang, langName, publisher, format, folder, path, all };
  }

  function matchToken(index, token, status) {
    const v = token.value;
    switch (token.field) {
      case 'title': return index.title.includes(v);
      case 'author': return index.author.includes(v);
      case 'series': return index.series.includes(v);
      case 'subject': return index.subjects.some((s) => s.includes(v));
      case 'lang':
        if (!index.lang) return false;
        return index.lang === v
          || index.lang.startsWith(v + '-')
          || index.lang.startsWith(v + '_')
          || (Boolean(index.langName) && index.langName.includes(v));
      case 'publisher': return index.publisher.includes(v);
      case 'format': return index.format.startsWith(v);
      case 'folder': return index.folder.includes(v);
      case 'status': {
        const expected = STATUS_ALIASES[v];
        if (!expected) return false;
        return status === expected;
      }
      default:
        return index.all.includes(v);
    }
  }

  function matchesQuery(index, tokens, status) {
    if (!tokens || !tokens.length) return true;
    for (let i = 0; i < tokens.length; i++) {
      const tok = tokens[i];
      const hit = matchToken(index, tok, status);
      if (tok.negated ? hit : !hit) return false;
    }
    return true;
  }

  root.BookSearch = { parseQuery, indexBook, matchesQuery, subjectsOf };
})(typeof window !== 'undefined' ? window : globalThis);
