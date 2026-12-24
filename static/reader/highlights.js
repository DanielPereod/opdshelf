// Highlights and notes in the EPUB reader (epub.js), shared with KOReader and
// the Android app through Notes.store (static/app/notes.js).
//
// A highlight colours its words and may carry a note. A note (`kind` "note")
// is written on some words without highlighting them: a thin dotted line goes
// under them instead, in the colour of the text. Notes are written in Markdown.
//
// A highlight is saved with KOReader's xpointers of its start and end, the
// CFI of the range and the text around it. Highlights made elsewhere carry
// only xpointers: they are placed when their chapter is shown, by following
// the xpointers and, if those lead to other words, by finding the text.
(function () {
  const FILL = {
    yellow: '#f5c400', orange: '#ff9800', red: '#ef5350', purple: '#ab47bc', blue: '#42a5f5',
    cyan: '#26c6da', green: '#66bb6a', olive: '#9e9d24', gray: '#9e9e9e',
  };
  const squeeze = (s) => (s || '').replace(/\s+/g, ' ').trim();
  const strip = (s) => (s || '').replace(/\s+/g, '');

  const isNote = (a) => a && a.kind === 'note';

  // Shared UI for the selection bar (#selBar), Markdown note dialog (#noteDialog),
  // side panel (#notesPanel), badge count (#notesCount) and #note=<id> deep links.
  // Used by both the EPUB reader (ReaderHighlights.mount) and the PDF reader (PdfHighlights.mount).
  function mountUI(o) {
    const { notes, goTo } = o;
    const bar = document.getElementById('selBar');
    const panel = document.getElementById('notesPanel');
    const notesBtn = document.getElementById('notesBtn');
    const count = document.getElementById('notesCount');
    const dialog = document.getElementById('noteDialog');

    function updateCount() {
      const n = notes.list().length;
      count.textContent = n ? String(n) : '';
      count.hidden = !n;
    }

    function saveSelection(color, note, kind = 'highlight') {
      const draft = o.describeSelection();
      if (!draft) return null;
      const a = notes.save({ ...draft, color, note: note || '', kind });
      o.clearSelection();
      return a;
    }

    const colors = Notes.swatches(storeGet('opdshelf:hl-color') || 'yellow', (c) => {
      storeSet('opdshelf:hl-color', c);
      saveSelection(c);
    });
    bar.prepend(colors);

    function showBar() {
      const current = storeGet('opdshelf:hl-color') || 'yellow';
      colors.querySelectorAll('button').forEach((b) => b.setAttribute('aria-pressed', b.dataset.color === current));
      bar.hidden = false;
    }
    function hideBar() {
      bar.hidden = true;
    }

    document.getElementById('selNote').onclick = () => {
      const draft = o.describeSelection();
      if (!draft) return;
      const saved = o.captureSelection ? o.captureSelection() : null;
      // A note on the words, not highlighted unless chosen in the dialog
      edit(
        { ...draft, color: storeGet('opdshelf:hl-color') || 'yellow', note: '', kind: 'note' },
        true,
        saved !== null && o.restoreSelection ? () => o.restoreSelection(saved) : null,
      );
    };
    document.getElementById('selCopy').onclick = async () => {
      const text = o.getSelectionText ? o.getSelectionText() : (o.describeSelection() || {}).text;
      if (!text) return;
      try { await navigator.clipboard.writeText(text); ReaderSync.toast(t('Copied')); } catch { }
      o.clearSelection();
    };

    // ------------------------------------------------------------ note dialog

    const quote = document.getElementById('noteQuote');
    const del = document.getElementById('noteDelete');
    const marked = document.getElementById('noteHighlighted');
    const colorRow = document.getElementById('noteColors');
    let editing = null;
    let editColor = 'yellow';
    let onSaveDraft = null;
    let dialogColors = null;
    const text = Markdown.editor(document.getElementById('noteText'), {
      placeholder: t('Write a note… Type / for headings, lists and more'),
      label: t('Note'),
      onSubmit: () => document.getElementById('noteForm').requestSubmit(),
    });
    function showKind() {
      const highlighted = marked.checked;
      colorRow.hidden = !highlighted;
      quote.classList.toggle('is-note', !highlighted);
      quote.dataset.color = editColor;
      document.getElementById('noteTitle').textContent = editing && editing.isNew
        ? (highlighted ? t('New highlight') : t('New note'))
        : (highlighted ? (editing && editing.note ? t('Edit note') : t('Highlight')) : t('Edit note'));
    }
    marked.addEventListener('change', showKind);
    function edit(a, isNew, beforeSave) {
      if (!a) return;
      editing = { ...a, isNew: Boolean(isNew) };
      onSaveDraft = beforeSave || null;
      editColor = a.color || 'yellow';
      quote.textContent = squeeze(a.text);
      quote.classList.remove('open');
      text.set(a.note || '');
      marked.checked = !isNote(a);
      del.hidden = Boolean(isNew);
      del.title = isNote(a) ? t('Delete note') : t('Delete highlight');
      del.setAttribute('aria-label', del.title);
      const picks = Notes.PICK.includes(editColor) ? Notes.PICK : Notes.PICK.concat(editColor);
      const fresh = Notes.swatches(editColor, (c) => {
        editColor = c;
        fresh.querySelectorAll('button').forEach((b) => b.setAttribute('aria-pressed', b.dataset.color === c));
        showKind();
      }, picks);
      if (dialogColors) dialogColors.replaceWith(fresh); else colorRow.append(fresh);
      dialogColors = fresh;
      showKind();
      dialog.showModal();
      setTimeout(() => text.focus(), 0);
    }
    document.getElementById('noteForm').addEventListener('submit', (e) => {
      e.preventDefault();
      if (!editing) return;
      const { isNew, ...a } = editing;
      const kind = marked.checked ? 'highlight' : 'note';
      const note = text.value().trim();
      if (kind === 'note' && !note) {
        // A note needs words: an empty one is a plain highlight, or nothing
        ReaderSync.toast(t('Write the note, or tick "Highlight the words"'));
        text.focus();
        return;
      }
      if (isNew) {
        if (onSaveDraft) onSaveDraft();
        if (!saveSelection(editColor, note, kind)) {
          notes.save({ ...a, color: editColor, note, kind });
          o.clearSelection();
        }
      } else {
        notes.save({ ...a, color: editColor, note, kind, style: kind === 'note' ? 'underscore' : (isNote(a) ? 'lighten' : a.style) });
      }
      editing = null;
      dialog.close();
    });
    document.getElementById('noteCancel').onclick = () => { editing = null; dialog.close(); };
    document.getElementById('noteClose').onclick = () => { editing = null; dialog.close(); };
    // Long passages show three lines; a click shows them all
    quote.addEventListener('click', () => quote.classList.toggle('open'));
    if (/Mac|iPhone|iPad/.test(navigator.platform || '')) document.querySelector('.note-tip').textContent = t('⌘+Enter to save');
    // A click on the dimmed page closes the dialog, unless a note was written
    // in it (a click that started inside, selecting its text, does not count)
    let pressedOutside = false;
    dialog.addEventListener('pointerdown', (e) => { pressedOutside = e.target === dialog; });
    dialog.addEventListener('click', (e) => {
      if (e.target !== dialog || !pressedOutside || !editing) return;
      if (text.value().trim() !== (editing.note || '').trim()) return;
      editing = null;
      dialog.close();
    });
    del.onclick = () => {
      if (!editing) return;
      const gone = notes.remove(editing.id);
      editing = null;
      dialog.close();
      if (gone) ReaderSync.toast(isNote(gone) ? t('Note deleted') : t('Highlight deleted'), { label: t('Undo'), run: () => notes.restore(gone) });
    };

    // ------------------------------------------------------------ side panel

    const wide = window.matchMedia('(min-width: 761px)');
    const list = Notes.view(document.getElementById('notesList'), notes, {
      compact: true,
      open: (a) => { if (!wide.matches) showPanel(false); goTo(a); },
      toast: (message, action) => ReaderSync.toast(message, action),
    });
    function showPanel(open) {
      if (open) document.dispatchEvent(new CustomEvent('readerpanel', { detail: { name: 'notes' } }));
      panel.hidden = !open;
      notesBtn.setAttribute('aria-pressed', open);
      if (open) list.paint();
      if (o.onResize) requestAnimationFrame(o.onResize);
    }
    notesBtn.onclick = () => showPanel(panel.hidden);
    document.getElementById('notesClose').onclick = () => showPanel(false);
    document.addEventListener('readerpanel', (e) => { if (e.detail.name !== 'notes' && !panel.hidden) showPanel(false); });
    document.addEventListener('keydown', (e) => {
      if (e.key === 'Escape' && !panel.hidden && !dialog.open) showPanel(false);
    });

    function openFromHash() {
      const m = /(?:^|[#&])note=([\w-]+)/.exec(location.hash);
      if (!m) return false;
      const a = notes.get(m[1]);
      history.replaceState(history.state, '', location.pathname + location.search);
      if (!a || a.deleted) return false;
      goTo(a);
      return true;
    }

    updateCount();
    return { bar, panel, dialog, showBar, hideBar, edit, updateCount, showPanel, openFromHash };
  }

  function mount(o) {
    const { book, rendition, notes, chapterOf, percentageOf } = o;
    const placed = new Map(); // id -> { cfi, look }
    let selection = null;
    let ui = null;

    // ------------------------------------------------------------ placing

    const spineOf = (a) => {
      if (a.cfi) {
        try { return new ePub.CFI(a.cfi).spinePos; } catch { }
      }
      return XPointer.spineIndex(a.pos0);
    };

    // The DOM range of a highlight in a chapter's document, or null
    function rangeIn(doc, a) {
      const range = doc.createRange();
      if (a.cfi) {
        try {
          const r = new ePub.CFI(a.cfi).toRange(doc);
          if (r && !r.collapsed) return r;
        } catch { }
      }
      let start = XPointer.resolve(a.pos0, doc);
      let end = XPointer.resolve(a.pos1, doc);
      const want = strip(a.text);
      const fits = () => {
        if (!start || !end) return false;
        try {
          range.setStart(start.node, start.offset);
          range.setEnd(end.node, end.offset);
        } catch { return false; }
        if (range.collapsed) return false;
        const got = strip(range.toString());
        return !want || got === want || (got.startsWith(want.slice(0, 16)) && Math.abs(got.length - want.length) < 4);
      };
      if (fits()) return range;
      // Find the words again, near where the xpointer led
      const ctx = a.context || {};
      start = XPointer.find(doc, { before: ctx.before || '', after: a.text }, start) || XPointer.find(doc, { after: a.text }, start);
      if (!start) return null;
      end = null;
      const chars = want.length;
      const walker = doc.createTreeWalker(doc.body, 4);
      walker.currentNode = start.node;
      let seen = 0;
      for (let t = start.node.nodeType === 3 ? start.node : walker.nextNode(); t && !end; t = walker.nextNode()) {
        for (let i = t === start.node ? start.offset : 0; i < t.data.length; i++) {
          if (!/\s/.test(t.data[i])) seen++;
          if (seen >= chars) { end = { node: t, offset: i + 1 }; break; }
        }
      }
      return fits() ? range : null;
    }

    function look(a) {
      return [a.kind, a.color, a.style, document.getElementById('reader').dataset.paper].join(':');
    }

    function draw(a, cfi) {
      const paper = document.getElementById('reader').dataset.paper;
      const fill = FILL[a.color] || FILL.yellow;
      const onClick = (e) => { if (e && e.preventDefault) e.preventDefault(); ui.edit(notes.get(a.id)); };
      const cls = 'hl-mark';
      if (isNote(a)) {
        rendition.annotations.underline(cfi, { id: a.id }, onClick, 'hl-note-mark', { 'stroke-opacity': 1 });
        placed.set(a.id, { cfi, look: look(a), type: 'underline' });
        return;
      }
      if (a.style === 'underscore' || a.style === 'strikeout') {
        rendition.annotations.underline(cfi, { id: a.id }, onClick, cls, { stroke: fill, 'stroke-opacity': 0.9, 'stroke-width': 2 });
      } else {
        rendition.annotations.highlight(cfi, { id: a.id }, onClick, cls, {
          fill, 'fill-opacity': paper === 'dark' ? 0.35 : 0.4, 'mix-blend-mode': paper === 'dark' ? 'normal' : 'multiply',
        });
      }
      placed.set(a.id, { cfi, look: look(a), type: a.style === 'underscore' || a.style === 'strikeout' ? 'underline' : 'highlight' });
    }

    function unplace(id) {
      const p = placed.get(id);
      if (!p) return;
      try { rendition.annotations.remove(p.cfi, p.type); } catch { }
      placed.delete(id);
    }

    // Documents of the chapters on screen now, by spine index
    function shown() {
      const map = new Map();
      (rendition.views ? rendition.views() : []).forEach((v) => {
        if (v && v.contents && v.section) map.set(v.section.index, v.contents);
      });
      return map;
    }

    function cfiFor(a, contents) {
      const range = rangeIn(contents.document, a);
      return range ? contents.cfiFromRange(range) : null;
    }

    // Brings what is drawn in line with the list of highlights
    function refresh() {
      const list = notes.list();
      const ids = new Set(list.map((a) => a.id));
      Array.from(placed.keys()).forEach((id) => { if (!ids.has(id)) unplace(id); });
      const docs = shown();
      list.forEach((a) => {
        const p = placed.get(a.id);
        if (p && p.look === look(a)) return;
        let cfi = p ? p.cfi : a.cfi;
        const contents = docs.get(spineOf(a));
        if (!cfi && contents) cfi = cfiFor(a, contents);
        if (!cfi) return; // placed when its chapter is shown
        unplace(a.id);
        draw(a, cfi);
      });
      if (ui) ui.updateCount();
    }

    // epub.js draws the marks when a chapter is put on screen, before the page's
    // own style sheets (paper, typography, text size) are added, and only again
    // if the page's width changes. Pictures and fonts that load later move the
    // words too. Draw them again as soon as the layout changes: a ResizeObserver
    // runs after the layout and before the next frame is painted, so the marks
    // never show where the words were
    function follow(view, contents) {
      const doc = contents.document;
      const again = () => { if (view.pane && view.contents) view.pane.render(); };
      doc.addEventListener('load', again, true);
      if (doc.fonts) doc.fonts.addEventListener('loadingdone', again);
      const Watch = contents.window && contents.window.ResizeObserver;
      if (Watch && doc.body) {
        const watch = new Watch(again);
        watch.observe(doc.body);
        doc.body.querySelectorAll('img, svg, video, object, iframe').forEach((el) => watch.observe(el));
      }
      again();
    }

    rendition.on('rendered', (section, view) => {
      const contents = view && view.contents;
      if (!contents) return;
      follow(view, contents);
      notes.list().forEach((a) => {
        if (placed.has(a.id) || spineOf(a) !== section.index) return;
        const cfi = a.cfi || cfiFor(a, contents);
        if (cfi) draw(a, cfi);
      });
    });
    document.addEventListener('paperchange', () => setTimeout(refresh, 0));
    notes.onChange(() => refresh());

    // Where a highlight is, as a CFI the reader can open
    async function locate(a) {
      const p = placed.get(a.id);
      if (p) return p.cfi;
      if (a.cfi) return a.cfi;
      const section = book.spine.get(spineOf(a));
      if (!section) return null;
      await section.load(book.load.bind(book));
      const range = rangeIn(section.document, a);
      if (range) return section.cfiFromRange(range);
      if (a.percentage) return book.locations.cfiFromPercentage(a.percentage);
      return section.href;
    }

    async function goTo(a) {
      const cfi = await locate(a);
      if (!cfi) return;
      if (o.onJump) o.onJump();
      await rendition.display(cfi);
      setTimeout(refresh, 50);
    }

    // ------------------------------------------------------------ selecting

    function describe(cfiRange, contents) {
      const range = contents.range(cfiRange);
      const index = contents.sectionIndex;
      const doc = contents.document;
      const section = book.spine.get(index);
      const before = XPointer.contextAt(doc, range.startContainer, range.startOffset).before;
      const after = XPointer.contextAt(doc, range.endContainer, range.endOffset).after;
      return {
        text: squeeze(range.toString()).slice(0, 8000),
        pos0: XPointer.fromNode(range.startContainer, range.startOffset, index) || '',
        pos1: XPointer.fromNode(range.endContainer, range.endOffset, index) || '',
        cfi: cfiRange,
        context: { before, after },
        chapter: chapterOf(section && section.href) || '',
        percentage: percentageOf(cfiRange, index),
      };
    }

    function clearSelection() {
      if (selection) {
        try { selection.contents.window.getSelection().removeAllRanges(); } catch { }
      }
      selection = null;
      ui.hideBar();
    }

    ui = mountUI({
      notes,
      goTo,
      describeSelection: () => (selection ? describe(selection.cfiRange, selection.contents) : null),
      getSelectionText: () => (selection ? squeeze(selection.contents.range(selection.cfiRange).toString()) : ''),
      clearSelection,
      captureSelection: () => selection,
      restoreSelection: (sel) => { selection = sel; },
      onResize: () => { if (rendition.manager) rendition.resize(); },
    });

    function showBar(cfiRange, contents) {
      selection = { cfiRange, contents };
      ui.showBar();
    }
    rendition.on('selected', (cfiRange, contents) => { if (!extending) showBar(cfiRange, contents); });

    // ------------------------------------------------------------ across pages
    // As in KOReader: select where the highlight starts, choose "Continue on another
    // page", turn pages and tap the word where it ends. The whole passage is then
    // selected, with the usual bar to highlight it, add a note or copy it.

    const extendBar = document.getElementById('extendBar');
    let extending = null; // { cfi, index }: the selection it starts from

    function stopExtending() {
      extending = null;
      extendBar.hidden = true;
    }

    document.getElementById('selExtend').onclick = () => {
      if (!selection) return;
      const started = { cfi: selection.cfiRange, index: selection.contents.sectionIndex };
      clearSelection();
      extending = started;
      extendBar.hidden = false;
    };
    document.getElementById('extendCancel').onclick = stopExtending;
    const escape = (e) => { if (e.key === 'Escape' && extending) stopExtending(); };
    document.addEventListener('keydown', escape);
    rendition.on('keydown', escape);

    function extendTo(e, contents) {
      if (contents.sectionIndex !== extending.index) {
        ReaderSync.toast(t('A highlight cannot go on into another chapter'));
        return;
      }
      let from = null;
      try { from = contents.range(extending.cfi); } catch { }
      const point = XPointer.caretAt(contents.document, e.clientX, e.clientY);
      const ends = from && XPointer.span(contents.document, {
        start: { node: from.startContainer, offset: from.startOffset },
        end: { node: from.endContainer, offset: from.endOffset },
      }, point);
      if (!ends) return;
      stopExtending();
      const range = contents.document.createRange();
      range.setStart(ends.start.node, ends.start.offset);
      range.setEnd(ends.end.node, ends.end.offset);
      // Selected like any other text, so what is on this page shows as selected
      const s = contents.window.getSelection();
      s.removeAllRanges();
      s.addRange(range);
      showBar(contents.cfiFromRange(range), contents);
    }

    rendition.on('click', (e, contents) => {
      if (extending && e && contents) {
        extendTo(e, contents);
        return;
      }
      if (!selection) return;
      setTimeout(() => {
        const s = selection && selection.contents.window.getSelection();
        if (!s || s.isCollapsed) { selection = null; ui.hideBar(); }
      }, 300);
    });
    rendition.on('relocated', () => { if (!ui.dialog.open) clearSelection(); });
    // Escape lets go of the selected words
    const onEscape = (e) => {
      if (e.key !== 'Escape' || !selection || ui.dialog.open) return;
      if (e.target && e.target.closest && e.target.closest('input, textarea')) return;
      clearSelection();
      e.stopImmediatePropagation();
    };
    document.addEventListener('keydown', onEscape, true);
    rendition.on('keydown', onEscape);

    refresh();
    return {
      refresh,
      goTo,
      selection: () => selection,
      clearSelection,
      openFromHash: ui.openFromHash,
    };
  }

  window.ReaderHighlights = { mount, mountUI, FILL };
})();
