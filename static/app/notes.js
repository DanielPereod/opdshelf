// Highlights and notes of a book, shared with the other devices through
// /api/annotations, and the list that shows them in the panel and the reader.
//
// Each entry is a highlight (`kind` "highlight"), which may carry a note, or a
// note on some words that are not highlighted (`kind` "note"). Notes are
// Markdown, shown formatted and written with Markdown.editor (markdown.js).
//
// Changes are kept in this browser first and sent a moment later, so nothing
// is lost while offline. Every highlight has an id made where it was created;
// the server keeps the newest change of each one and tells the other devices.
(function () {
  const COLORS = ['yellow', 'orange', 'red', 'purple', 'blue', 'cyan', 'green', 'olive', 'gray'];
  // The colours offered when highlighting; the others come from KOReader
  const PICK = ['yellow', 'green', 'blue', 'red', 'purple'];
  const NAMES = {
    yellow: 'Yellow', orange: 'Orange', red: 'Red', purple: 'Purple', blue: 'Blue',
    cyan: 'Cyan', green: 'Green', olive: 'Olive', gray: 'Gray',
  };

  // Times are kept in the server's clock, as the server's answers give them, so a browser whose
  // clock is minutes off still compares its changes with the others' correctly. `window.serverOffset`
  // (seconds to add to this browser's clock) is learnt from the server's answers.
  const now = () => Math.floor(Date.now() / 1000);
  const offset = () => Math.round(window.serverOffset || 0);
  const serverNow = () => now() + offset();
  const learn = (body) => {
    if (body && typeof body.server_time === 'number') window.serverOffset = body.server_time - Date.now() / 1000;
  };
  const newId = () => 'w' + (crypto.randomUUID ? crypto.randomUUID() : String(Math.random()).slice(2) + Date.now()).replace(/-/g, '').slice(0, 24);
  const squeeze = (s) => (s || '').replace(/\s+/g, ' ').trim();

  function byPosition(a, b) {
    return (a.percentage || 0) - (b.percentage || 0) || (a.created || 0) - (b.created || 0) || (a.id < b.id ? -1 : 1);
  }

  // ------------------------------------------------------------------ store

  // `opts.kind` "bookmarks" keeps the bookmarks of the web readers instead,
  // in /api/bookmarks, merged on the server the same way
  function store(documentId, opts = {}) {
    const kind = opts.kind === 'bookmarks' ? 'bookmarks' : 'annotations';
    const key = (kind === 'bookmarks' ? 'opdshelf:bookmarks:' : 'opdshelf:notes:') + documentId;
    const me = opdshelfDevice();
    const listeners = [];
    let timer = null;
    let sending = null;
    let state;
    try { state = documentId ? JSON.parse(storeGet(key)) || null : null; } catch { state = null; }
    if (!state || !Array.isArray(state.list)) state = { list: [], pending: {} };
    // Changes this tab already sent (id → `updated`), so they are not taken back from storage
    const done = {};
    const drop = (id) => { done[id] = state.pending[id].updated; delete state.pending[id]; };
    const write = () => {
      // Another tab with the same book may have queued changes (offline): keep them, as
      // writing this tab's copy over the key would erase them
      try {
        const other = documentId ? JSON.parse(storeGet(key)) : null;
        Object.values((other && other.pending) || {}).forEach((a) => {
          const mine = state.pending[a.id];
          if ((done[a.id] || 0) >= a.updated) return;
          if (!mine || mine.updated < a.updated) state.pending[a.id] = a;
        });
      } catch { }
      if (documentId) storeSet(key, JSON.stringify(state));
    };
    const emit = (changed) => listeners.forEach((fn) => fn(changed || null));

    // The server's copy with the changes not sent yet on top
    function merged() {
      const map = new Map(state.list.map((a) => [a.id, a]));
      Object.values(state.pending).forEach((a) => map.set(a.id, a));
      return Array.from(map.values());
    }
    const list = () => merged().filter((a) => !a.deleted).sort(byPosition);
    const get = (id) => merged().find((a) => a.id === id) || null;

    async function request(method, body, keepalive) {
      const response = await fetch('/api/' + kind + '/' + documentId, {
        method,
        headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
        body: body ? JSON.stringify(body) : undefined,
        credentials: 'same-origin',
        keepalive: Boolean(keepalive),
      });
      if (!response.ok) throw new Error(response.status + ' ' + response.statusText);
      const answer = await response.json();
      learn(answer);
      return answer;
    }

    // Takes the server's list, keeping local changes it does not have yet
    function adopt(serverList) {
      state.list = serverList;
      const server = new Map(serverList.map((a) => [a.id, a]));
      Object.values(state.pending).forEach((a) => {
        const s = server.get(a.id);
        // A version from this device is one it sent earlier (the server counts the time a request took
        // as clock difference, so it can look newer): the change made since still has to go
        if (s && s.updated > a.updated && s.device_id !== me.id) drop(a.id);
      });
      write();
    }

    async function load() {
      if (!documentId) return list();
      try {
        const body = await request('GET');
        adopt(body[kind] || []);
        emit();
        flush();
      } catch {
        // Offline: what this browser has
      }
      return list();
    }

    async function flush(keepalive) {
      clearTimeout(timer);
      if (!documentId) return;
      // On leaving the page everything waiting goes now, even if another sending is under way
      if (sending && !keepalive) return sending;
      const batch = Object.values(state.pending);
      if (!batch.length) return;
      const run = (async () => {
        try {
          // Sent in this browser's clock, with the time it was sent: the server corrects the difference
          const shift = offset();
          const sendable = batch.map((a) => ({ ...a, updated: a.updated - shift, created: (a.created || a.updated) - shift }));
          const body = await request('PUT', { device: me.name, device_id: me.id, sent_at: now(), [kind]: sendable }, keepalive);
          // Changed again while sending: those stay queued
          batch.forEach((a) => {
            const p = state.pending[a.id];
            if (p && p.updated === a.updated && p.note === a.note && p.color === a.color && p.kind === a.kind && p.deleted === a.deleted) drop(a.id);
          });
          adopt(body[kind] || []);
          emit();
          // Saved while sending: those need their own sending, nothing else would start it
          if (Object.keys(state.pending).length) {
            clearTimeout(timer);
            timer = setTimeout(flush, 300);
          }
        } catch {
          timer = setTimeout(flush, 15000);
        } finally {
          if (!keepalive) sending = null;
        }
      })();
      if (!keepalive) sending = run;
      return run;
    }

    // Saves a new or changed highlight
    function save(annotation) {
      const before = get(annotation.id);
      const a = {
        color: 'yellow', style: 'lighten', kind: 'highlight', text: '', note: '', pos0: '', pos1: '', chapter: '', percentage: 0,
        ...before, ...annotation,
        id: annotation.id || newId(),
        // Bringing back a deleted one must be newer than the deletion, even within the same second
        updated: Math.max(serverNow(), ((before && before.updated) || 0) + (before && before.deleted && !annotation.deleted ? 1 : 0)),
        device: me.name,
        device_id: me.id,
      };
      if (!a.created) a.created = a.updated;
      if (a.kind !== 'note') a.kind = 'highlight';
      // How KOReader shows a note: underlined
      if (a.kind === 'note') a.style = 'underscore';
      state.pending[a.id] = a;
      write();
      emit([a]);
      clearTimeout(timer);
      timer = setTimeout(flush, 800);
      return a;
    }

    function remove(id) {
      const a = get(id);
      if (!a) return null;
      save({ ...a, deleted: true });
      return a;
    }

    // Brings back a highlight that was just deleted
    function restore(a) {
      return save({ ...a, deleted: false });
    }

    // Highlights changed on another device, as announced live
    function applyRemote(changed) {
      let touched = false;
      changed.forEach((a) => {
        const i = state.list.findIndex((x) => x.id === a.id);
        if (i >= 0 && state.list[i].updated > a.updated) return;
        if (i >= 0) state.list[i] = a; else state.list.push(a);
        const p = state.pending[a.id];
        if (p && p.updated <= a.updated && a.device_id !== me.id) drop(a.id);
        touched = true;
      });
      if (touched) {
        write();
        emit(changed);
      }
    }

    const onChange = (fn) => listeners.push(fn);
    window.addEventListener('online', () => flush());
    window.addEventListener('pagehide', () => flush(true));
    document.addEventListener('visibilitychange', () => {
      if (document.visibilityState === 'hidden') flush(true);
    });

    return { load, list, get, save, remove, restore, applyRemote, onChange, flush, documentId };
  }

  // ------------------------------------------------------------------ list view

  function el(tag, className, text) {
    const e = document.createElement(tag);
    if (className) e.className = className;
    if (text !== undefined && text !== null) e.textContent = text;
    return e;
  }

  function icon(name) {
    const i = el('i', name);
    i.setAttribute('aria-hidden', 'true');
    return i;
  }

  function button(className, iconName, label, onClick, title) {
    const b = el('button', className);
    b.type = 'button';
    if (iconName) b.append(icon(iconName));
    if (label) b.append(document.createTextNode(label));
    if (title) { b.title = title; b.setAttribute('aria-label', title); }
    b.addEventListener('click', onClick);
    return b;
  }

  function swatches(current, onPick, colors) {
    const row = el('div', 'hl-swatches');
    row.setAttribute('role', 'group');
    row.setAttribute('aria-label', t('Colour'));
    (colors || PICK).forEach((c) => {
      const b = button('hl-swatch', null, null, () => onPick(c), t(NAMES[c]));
      b.dataset.color = c;
      b.setAttribute('aria-pressed', c === current);
      row.append(b);
    });
    return row;
  }

  function download(text, name, type) {
    const blob = new Blob([text], { type });
    const a = document.createElement('a');
    a.href = URL.createObjectURL(blob);
    a.download = name;
    document.body.append(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(a.href), 1000);
  }

  const isNote = (a) => a && a.kind === 'note';
  const hasNote = (a) => Boolean(a.note && a.note.trim());

  // A note, formatted
  function noteBody(md, className) {
    const box = el('div', className);
    if (window.Markdown) Markdown.render(box, md.trim()); else box.textContent = md.trim();
    return box;
  }

  // Markdown of what the list shows, for copying
  function markdown(items) {
    let out = '';
    let chapter = null;
    items.forEach((a) => {
      if (a.chapter !== chapter) {
        chapter = a.chapter;
        out += `\n## ${chapter || t('No chapter')}\n`;
      }
      if (isNote(a)) {
        out += '\n' + (a.note || '').trim() + '\n';
        if (squeeze(a.text)) out += '\n> *' + t('On') + ':* ' + squeeze(a.text) + '\n';
      } else {
        out += '\n' + squeeze(a.text).split('\n').map((l) => '> ' + l).join('\n') + '\n';
        if (a.note && a.note.trim()) out += '\n' + a.note.trim() + '\n';
      }
    });
    return out.trim() + '\n';
  }

  // "3 highlights · 1 with a note · 2 notes"
  function counts(all) {
    if (!all.length) return '';
    const lone = all.filter(isNote).length;
    const marks = all.length - lone;
    const withNotes = all.filter((a) => !isNote(a) && hasNote(a)).length;
    const parts = [];
    if (marks) parts.push(marks === 1 ? t('1 highlight') : t('{n} highlights', { n: marks }));
    if (withNotes) parts.push(t('{m} with a note', { m: withNotes }));
    if (lone) parts.push(lone === 1 ? t('1 note') : t('{n} notes', { n: lone }));
    return parts.join(' · ');
  }

  /*
   * Shows the highlights of a store in `root`, with search, filters and export.
   * opts.open(a): go to a highlight (a button is shown when given)
   * opts.toast(message, action): shows a message, with an undo button
   * opts.compact: for the reader's side panel
   */
  function view(root, notes, opts = {}) {
    const ui = { query: '', color: null, show: null, sort: 'position', editing: null };
    root.classList.add('hl-view');
    if (opts.compact) root.classList.add('compact');
    root.replaceChildren();

    const head = el('div', 'hl-head');
    const stats = el('p', 'hl-stats');
    const tools = el('div', 'hl-tools');
    const search = el('input', 'input hl-search');
    search.type = 'search';
    search.placeholder = t('Search highlights and notes');
    search.setAttribute('aria-label', t('Search highlights and notes'));
    search.addEventListener('input', () => { ui.query = search.value; paint(); });
    const sort = el('select', 'input hl-sort');
    sort.setAttribute('aria-label', t('Order'));
    [['position', t('In book order')], ['newest', t('Newest first')]].forEach(([value, label]) => {
      const o = el('option', null, label);
      o.value = value;
      sort.append(o);
    });
    sort.addEventListener('change', () => { ui.sort = sort.value; paint(); });
    const exportBtn = button('btn btn-small', 'fas fa-arrow-up-from-bracket', t('Export'), () => {
      menu.hidden = !menu.hidden;
      exportBtn.setAttribute('aria-expanded', !menu.hidden);
    });
    exportBtn.setAttribute('aria-haspopup', 'true');
    exportBtn.setAttribute('aria-expanded', 'false');
    const menu = el('div', 'hl-menu');
    menu.hidden = true;
    const base = '/api/annotations/' + notes.documentId + '/export';
    const link = (href, iconName, label) => {
      const a = el('a', null);
      a.href = href;
      a.append(icon(iconName), document.createTextNode(label));
      a.addEventListener('click', () => { menu.hidden = true; });
      return a;
    };
    menu.append(
      link(base + '?format=markdown', 'fab fa-markdown', t('Markdown file')),
      link(base + '?format=json', 'fas fa-code', t('JSON file')),
      button(null, 'far fa-copy', t('Copy as text'), async () => {
        menu.hidden = true;
        const text = markdown(filtered());
        try {
          await navigator.clipboard.writeText(text);
          say(t('Copied'));
        } catch {
          download(text, 'highlights.md', 'text/markdown');
        }
      }),
    );
    const exportBox = el('div', 'hl-export');
    exportBox.append(exportBtn, menu);
    document.addEventListener('click', (e) => {
      if (!exportBox.contains(e.target)) { menu.hidden = true; exportBtn.setAttribute('aria-expanded', 'false'); }
    });
    tools.append(search, exportBox);

    const filters = el('div', 'hl-filters');
    const statsRow = el('div', 'hl-statsrow');
    statsRow.append(stats, sort);
    head.append(statsRow, tools, filters);
    const body = el('div', 'hl-list');
    body.setAttribute('aria-live', 'polite');
    root.append(head, body);

    const say = (message, action) => (opts.toast ? opts.toast(message, action) : null);

    function filtered() {
      const q = searchable(squeeze(ui.query));
      let items = notes.list().filter((a) => (!ui.color || (a.color === ui.color && !isNote(a)))
        && (!ui.show || (ui.show === 'notes' ? isNote(a) : ui.show === 'highlights' ? !isNote(a) : hasNote(a)))
        && (!q || searchable(a.text + ' ' + (a.note || '') + ' ' + (a.chapter || '')).includes(q)));
      if (ui.sort === 'newest') items = items.slice().sort((a, b) => b.updated - a.updated);
      return items;
    }

    function paintFilters(all) {
      filters.replaceChildren();
      const used = COLORS.filter((c) => all.some((a) => a.color === c && !isNote(a)));
      const chip = (label, pressed, onClick, color) => {
        const b = button('hl-chip', null, null, onClick);
        if (color) {
          const dot = el('span', 'hl-dot');
          dot.dataset.color = color;
          b.append(dot);
        }
        b.append(document.createTextNode(label));
        b.setAttribute('aria-pressed', pressed);
        filters.append(b);
      };
      const pick = (show) => () => { ui.show = ui.show === show ? null : show; paint(); };
      chip(t('All'), !ui.color && !ui.show, () => { ui.color = null; ui.show = null; paint(); });
      const lone = all.filter(isNote).length;
      if (lone && lone < all.length) {
        chip(t('Highlights'), ui.show === 'highlights', pick('highlights'));
        chip(t('Notes'), ui.show === 'notes', pick('notes'));
      }
      if (all.some((a) => !isNote(a) && hasNote(a))) chip(t('With a note'), ui.show === 'with-note', pick('with-note'));
      if (used.length > 1) {
        used.forEach((c) => chip(t(NAMES[c]), ui.color === c, () => { ui.color = ui.color === c ? null : c; paint(); }, c));
      }
      filters.hidden = all.length === 0;
    }

    function item(a) {
      const li = el('li', 'hl-item');
      li.dataset.color = a.color;
      li.dataset.id = a.id;
      const lone = isNote(a);
      if (lone) li.classList.add('is-note');
      const quote = el('blockquote', 'hl-text', squeeze(a.text) || t('(no text)'));
      if (lone) quote.classList.add('note-on');
      else if (a.style === 'underscore') quote.classList.add('underline');
      else if (a.style === 'strikeout') quote.classList.add('strike');
      // A note goes first, with the words it is about below; a highlight the other way round
      if (!lone) li.append(quote);
      if (ui.editing === a.id) {
        const form = el('form', 'hl-edit');
        const box = el('div');
        const row = el('div', 'hl-edit-row');
        let color = a.color;
        const kind = el('label', 'note-kind');
        const marked = el('input');
        marked.type = 'checkbox';
        marked.checked = !lone;
        kind.append(marked, document.createTextNode(' ' + t('Highlight the words')));
        const colors = swatches(color, (c) => {
          color = c;
          colors.querySelectorAll('button').forEach((b) => b.setAttribute('aria-pressed', b.dataset.color === c));
        }, PICK.includes(a.color) ? PICK : PICK.concat(a.color));
        colors.hidden = lone;
        marked.addEventListener('change', () => { colors.hidden = !marked.checked; });
        const cancel = button('btn btn-small', null, t('Cancel'), () => { stop(); paint(); });
        const ok = el('button', 'btn btn-small btn-primary', t('Save'));
        ok.type = 'submit';
        row.append(kind, colors, cancel, ok);
        form.append(box, row);
        const editor = Markdown.editor(box, {
          value: a.note || '',
          placeholder: t('Write a note… Type / for headings, lists and more'),
          label: t('Note'),
          onSubmit: () => form.requestSubmit(),
        });
        const stop = () => { ui.editing = null; editor.destroy(); };
        form.addEventListener('submit', (e) => {
          e.preventDefault();
          const note = editor.value().trim();
          const k = marked.checked ? 'highlight' : 'note';
          if (k === 'note' && !note) {
            say(t('Write the note, or tick "Highlight the words"'));
            editor.focus();
            return;
          }
          stop();
          notes.save({ ...a, note, color, kind: k, style: k === 'note' ? 'underscore' : (lone ? 'lighten' : a.style) });
          paint();
        });
        form.addEventListener('keydown', (e) => {
          if (e.key === 'Escape') { e.stopPropagation(); stop(); paint(); }
        });
        li.append(form);
        setTimeout(() => editor.focus(), 0);
      } else if (hasNote(a)) {
        li.append(noteBody(a.note, lone ? 'hl-note hl-note-alone' : 'hl-note'));
      }
      if (lone) li.append(quote);
      const foot = el('div', 'hl-foot');
      const meta = [];
      if (lone) meta.push(t('Note'));
      if (a.page) meta.push(t('p. {n}', { n: a.page }));
      meta.push(Math.round((a.percentage || 0) * 100) + '%');
      if (a.device) meta.push(a.device);
      meta.push(timeAgo(a.updated));
      const info = el('small', 'hl-meta', meta.filter(Boolean).join(' · '));
      info.title = new Date(a.created * 1000).toLocaleString(document.documentElement.lang || undefined);
      const actions = el('div', 'hl-actions');
      if (opts.open) actions.append(button('icon-btn', 'fas fa-arrow-right-to-bracket', null, () => opts.open(a), lone ? t('Go to the note') : t('Go to the highlight')));
      if (ui.editing !== a.id) {
        actions.append(button('icon-btn', hasNote(a) ? 'fas fa-pen' : 'far fa-note-sticky', null, () => { ui.editing = a.id; paint(); },
          hasNote(a) ? t('Edit note') : t('Add a note')));
      }
      actions.append(button('icon-btn', 'far fa-copy', null, async () => {
        const text = lone ? (a.note || '').trim() + (squeeze(a.text) ? '\n\n> ' + squeeze(a.text) : '')
          : squeeze(a.text) + (hasNote(a) ? '\n\n' + a.note.trim() : '');
        try {
          await navigator.clipboard.writeText(text);
          say(t('Copied'));
        } catch { }
      }, t('Copy')));
      actions.append(button('icon-btn', 'far fa-trash-can', null, () => {
        const gone = notes.remove(a.id);
        say(lone ? t('Note deleted') : t('Highlight deleted'), { label: t('Undo'), run: () => notes.restore(gone) });
      }, t('Delete')));
      foot.append(info, actions);
      li.append(foot);
      return li;
    }

    function paint() {
      const all = notes.list();
      const items = filtered();
      stats.textContent = counts(all);
      tools.hidden = all.length === 0;
      sort.hidden = all.length < 2;
      paintFilters(all);
      body.replaceChildren();
      if (!all.length) {
        const empty = el('div', 'empty small hl-empty');
        empty.append(icon('fas fa-highlighter'), el('strong', null, t('No highlights yet')),
          el('p', null, t('Select text while reading, on the web, in the app or in KOReader, to highlight it or add a note. They show up here on every device.')));
        body.append(empty);
        return;
      }
      if (!items.length) {
        body.append(el('p', 'muted hl-none', t('Nothing matches.')));
        return;
      }
      let group = null;
      let ul = null;
      items.forEach((a) => {
        const name = ui.sort === 'position' ? (a.chapter || t('No chapter')) : '';
        if (!ul || name !== group) {
          group = name;
          const section = el('section', 'hl-group');
          if (name) section.append(el('h4', null, name));
          ul = el('ul', null);
          section.append(ul);
          body.append(section);
        }
        ul.append(item(a));
      });
    }

    notes.onChange(() => { if (!ui.editing) paint(); });
    paint();
    return { paint, focusSearch: () => search.focus(), scrollTo: (id) => {
      const target = body.querySelector(`[data-id="${CSS.escape(id)}"]`);
      if (target) { target.scrollIntoView({ block: 'center' }); target.classList.add('flash'); }
    } };
  }

  window.Notes = { store, view, swatches, counts, noteBody, isNote, COLORS, PICK, NAMES, newId };
})();
