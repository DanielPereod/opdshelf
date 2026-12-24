// Highlights, notes, text matching, and navigation helpers for the PDF reader.
// Shares the toolbar, Markdown note dialog, and side panel with the EPUB reader
// through ReaderHighlights.mountUI (static/reader/highlights.js) and Notes.store
// (static/app/notes.js).
(function () {
  const squeeze = (s) => (s || '').replace(/\s+/g, ' ').trim();
  const strip = (s) => (s || '').replace(/\s+/g, '');
  const CONTEXT_LEN = 64;

  // Builds a single string from pdf.js getTextContent() along with a per-char
  // [itemIndex, charOffset] map so any [start, end) slice can be turned into boxes.
  function extractPageText(content) {
    let text = '';
    const at = [];
    const items = ((content && content.items) || []).filter((item) => typeof item.str === 'string');
    items.forEach((item, i) => {
      for (let c = 0; c < item.str.length; c++) {
        text += item.str[c];
        at.push([i, c]);
      }
      const next = items[i + 1] && items[i + 1].str;
      const gap = item.hasEOL
        ? '\n'
        : (item.str && next && !/\s$/.test(item.str) && !/^[\s.,;:!?)\]»”’]/.test(next) ? ' ' : '');
      if (gap) {
        text += gap;
        at.push([i, item.str.length]);
      }
    });
    return { text, at, items, content };
  }

  // Compacts a string by removing whitespace (and optionally soft/line-break hyphens)
  // while keeping a map back to the original string indices.
  function compactWithMap(source, opts = {}) {
    const map = [];
    let out = '';
    for (let i = 0; i < source.length; i++) {
      const ch = source[i];
      if (/\s/.test(ch) || ch === '\u00ad') continue;
      if (opts.dehyphenate && ch === '-' && i + 1 < source.length && source[i + 1] === '\n') continue;
      out += opts.fold ? ch.toLowerCase() : ch;
      map.push(i);
    }
    return { compact: out, map };
  }

  function commonSuffixLen(a, b) {
    let n = 0;
    const max = Math.min(a.length, b.length);
    while (n < max && a[a.length - 1 - n] === b[b.length - 1 - n]) n++;
    return n;
  }

  function commonPrefixLen(a, b) {
    let n = 0;
    const max = Math.min(a.length, b.length);
    while (n < max && a[n] === b[n]) n++;
    return n;
  }

  // Finds `targetText` in `pageTextStr`, returning { start, end } indices in `pageTextStr`
  // or null. When multiple matches exist, uses `context.before` / `context.after` to pick
  // the exact occurrence. Falls back to case-insensitive and dehyphenated matching for
  // highlights synced from KOReader.
  function findMatch(pageTextStr, targetText, context) {
    const rawTarget = squeeze(targetText);
    if (!pageTextStr || !rawTarget) return null;
    const before = strip((context && context.before) || '');
    const after = strip((context && context.after) || '');
    const modes = [
      { fold: false, dehyphenate: false },
      { fold: true, dehyphenate: false },
      { fold: true, dehyphenate: true },
    ];
    for (const mode of modes) {
      const { compact, map } = compactWithMap(pageTextStr, mode);
      const needle = compactWithMap(rawTarget, mode).compact;
      if (!needle) return null;
      const hits = [];
      let from = 0;
      while (from <= compact.length - needle.length) {
        const at = compact.indexOf(needle, from);
        if (at < 0) break;
        hits.push(at);
        from = at + 1;
      }
      if (!hits.length) continue;
      let best = hits[0];
      if (hits.length > 1 && (before || after)) {
        const cmpBefore = mode.fold ? before.toLowerCase() : before;
        const cmpAfter = mode.fold ? after.toLowerCase() : after;
        let bestScore = -1;
        hits.forEach((pos) => {
          const score = commonSuffixLen(compact.slice(Math.max(0, pos - cmpBefore.length - 8), pos), cmpBefore)
            + commonPrefixLen(compact.slice(pos + needle.length, pos + needle.length + cmpAfter.length + 8), cmpAfter);
          if (score > bestScore) {
            bestScore = score;
            best = pos;
          }
        });
      }
      return { start: map[best], end: map[best + needle.length - 1] + 1 };
    }
    return null;
  }

  // Converts a [start, end) range in `extracted` (from extractPageText) into
  // scaled bounding boxes in viewport pixel coordinates.
  function boxesForRange(range, extracted, viewport, pdfjsUtil, measure) {
    const { at, items } = extracted;
    const boxes = [];
    const parts = new Map();
    const end = Math.min(range.end, at.length);
    for (let k = Math.max(0, range.start); k < end; k++) {
      const [i, c] = at[k];
      const item = items[i];
      if (!item || c >= item.str.length) continue;
      const p = parts.get(i) || { from: c, to: c };
      p.from = Math.min(p.from, c);
      p.to = Math.max(p.to, c + 1);
      parts.set(i, p);
    }
    parts.forEach((p, i) => {
      const item = items[i];
      if (!item || !item.str) return;
      const tx = pdfjsUtil.transform(viewport.transform, item.transform);
      const height = Math.hypot(tx[2], tx[3]);
      const width = item.width * viewport.scale;
      measure.font = '100px sans-serif';
      const all = measure.measureText(item.str).width || 1;
      const x0 = (measure.measureText(item.str.slice(0, p.from)).width / all) * width;
      const x1 = (measure.measureText(item.str.slice(0, p.to)).width / all) * width;
      boxes.push({
        left: tx[4] + x0,
        top: tx[5] - height,
        width: Math.max(2, x1 - x0),
        height: height * 1.15,
      });
    });
    return boxes;
  }

  // Extracts { text, before, after } for a DOM Range inside a PDF.js .textLayer element.
  function rangeContext(textLayer, range) {
    const selected = squeeze(range.toString());
    if (!selected) return null;
    const doc = textLayer.ownerDocument;
    const beforeRange = doc.createRange();
    beforeRange.setStart(textLayer, 0);
    beforeRange.setEnd(range.startContainer, range.startOffset);
    const afterRange = doc.createRange();
    afterRange.setStart(range.endContainer, range.endOffset);
    afterRange.setEnd(textLayer, textLayer.childNodes.length);
    const before = squeeze(beforeRange.toString()).slice(-CONTEXT_LEN);
    const after = squeeze(afterRange.toString()).slice(0, CONTEXT_LEN);
    return { text: selected.slice(0, 8000), before, after };
  }

  // Clamps a user-entered 1-based page number to [1, totalPages], or null if invalid.
  function clampPage(value, totalPages) {
    if (!totalPages || totalPages < 1) return null;
    const parsed = typeof value === 'number' ? Math.trunc(value) : parseInt(String(value).trim(), 10);
    if (!Number.isFinite(parsed)) return null;
    return Math.min(totalPages, Math.max(1, parsed));
  }

  // Returns the index of the active outline entry for `page` (1-based), or -1.
  function activeOutlineIndex(entries, page) {
    let best = -1;
    for (let i = 0; i < entries.length; i++) {
      const p = entries[i].page;
      if (p && p <= page) best = i;
    }
    return best;
  }

  // Page number (1-based) of a PDF annotation.
  function pageOf(a, numPages) {
    const direct = Number(a.page || a.pos0);
    if (Number.isFinite(direct) && direct >= 1) return Math.min(numPages, Math.trunc(direct));
    if (a.percentage) return Math.min(numPages, Math.max(1, Math.round(a.percentage * numPages)));
    return 1;
  }

  // Mounts highlights and notes on the PDF reader.
  function mount(o) {
    const {
      container, notes, numPages, getPageText, getBoxes,
      chapterOf, ensurePage, onJump, onResize,
    } = o;
    const FILL = ReaderHighlights.FILL;
    let selection = null;
    let flashId = null;

    function clearSelection() {
      try {
        const s = window.getSelection();
        if (s && !s.isCollapsed && container.contains(s.anchorNode)) s.removeAllRanges();
      } catch { }
      selection = null;
      ui.hideBar();
    }

    function describeSelection() {
      if (!selection) return null;
      const { page, text, before, after, fraction } = selection;
      const pct = Math.min(1, Math.max(0, (page - 1 + (fraction || 0.5)) / Math.max(1, numPages())));
      return {
        text,
        page,
        pos0: String(page),
        pos1: String(page),
        context: { before, after },
        chapter: chapterOf ? (chapterOf(page) || '') : '',
        percentage: pct,
      };
    }

    async function goTo(a) {
      const total = numPages();
      const page = pageOf(a, total);
      const wrapper = container.querySelector(`[data-page="${page}"]`);
      if (!wrapper) return;
      if (onJump) onJump(page);
      container.scrollTop = Math.max(0, wrapper.offsetTop - 16);
      if (ensurePage) await ensurePage(wrapper);
      flashId = a.id;
      const boxes = await paintPage(wrapper, a.id);
      if (boxes && boxes.length) {
        container.scrollTop = Math.max(0, wrapper.offsetTop + boxes[0].top - container.clientHeight / 3);
      }
      setTimeout(() => {
        if (flashId === a.id) {
          flashId = null;
          wrapper.querySelectorAll('.pdf-hl.flash').forEach((el) => el.classList.remove('flash'));
        }
      }, 1400);
    }

    const ui = ReaderHighlights.mountUI({
      notes,
      goTo,
      describeSelection,
      getSelectionText: () => (selection ? selection.text : ''),
      clearSelection,
      captureSelection: () => selection,
      restoreSelection: (sel) => { selection = sel; },
      onResize,
    });

    // Paints all saved highlights/notes belonging to `wrapper`'s page.
    // Returns the boxes of `targetId` if requested.
    async function paintPage(wrapper, targetId) {
      if (!wrapper || !wrapper.isConnected) return null;
      const page = Number(wrapper.dataset.page);
      let layer = wrapper.querySelector('.pdf-marks');
      if (!layer) {
        layer = document.createElement('div');
        layer.className = 'pdf-marks';
        const textLayer = wrapper.querySelector('.textLayer');
        if (textLayer) wrapper.insertBefore(layer, textLayer);
        else wrapper.append(layer);
      }
      layer.replaceChildren();
      const total = numPages();
      const list = notes.list().filter((a) => pageOf(a, total) === page);
      if (!list.length) return null;
      const extracted = await getPageText(page);
      if (!wrapper.isConnected) return null;
      let targetBoxes = null;
      const frag = document.createDocumentFragment();
      for (const a of list) {
        const range = findMatch(extracted.text, a.text, a.context);
        if (!range) continue;
        const boxes = await getBoxes(page, range);
        if (!wrapper.isConnected) return null;
        if (targetId && a.id === targetId) targetBoxes = boxes;
        const noteOnly = a.kind === 'note';
        const fill = FILL[a.color] || FILL.yellow;
        boxes.forEach((b) => {
          const mark = document.createElement('span');
          mark.className = 'pdf-hl';
          if (noteOnly) mark.classList.add('is-note');
          else if (a.style === 'underscore') mark.classList.add('is-underline');
          else if (a.style === 'strikeout') mark.classList.add('is-strike');
          if (flashId === a.id) mark.classList.add('flash');
          mark.dataset.id = a.id;
          mark.dataset.color = a.color || 'yellow';
          mark.style.setProperty('--hl-fill', fill);
          mark.style.left = b.left + 'px';
          mark.style.top = b.top + 'px';
          mark.style.width = b.width + 'px';
          mark.style.height = b.height + 'px';
          frag.append(mark);
        });
      }
      layer.replaceChildren(frag);
      return targetBoxes;
    }

    function refresh() {
      ui.updateCount();
      container.querySelectorAll('.pdf-page').forEach((wrapper) => {
        if (wrapper.querySelector('canvas')) paintPage(wrapper);
      });
    }

    notes.onChange(() => refresh());
    document.addEventListener('paperchange', () => refresh());

    // ------------------------------------------------------------ text selection

    async function readSelection() {
      const sel = window.getSelection();
      if (!sel || sel.isCollapsed || !sel.rangeCount) {
        if (!ui.dialog.open) { selection = null; ui.hideBar(); }
        return;
      }
      const range = sel.getRangeAt(0);
      const startEl = range.startContainer.nodeType === 1 ? range.startContainer : range.startContainer.parentElement;
      const textLayer = startEl && startEl.closest('.textLayer');
      if (!textLayer || !container.contains(textLayer)) {
        if (!ui.dialog.open) { selection = null; ui.hideBar(); }
        return;
      }
      const wrapper = textLayer.closest('.pdf-page');
      if (!wrapper) return;
      // If a drag crossed into another page, clamp it to the starting page's text layer
      const clamped = range.cloneRange();
      if (!textLayer.contains(clamped.endContainer)) {
        clamped.setEnd(textLayer, textLayer.childNodes.length);
      }
      const ctx = rangeContext(textLayer, clamped);
      if (!ctx) {
        if (!ui.dialog.open) { selection = null; ui.hideBar(); }
        return;
      }
      const page = Number(wrapper.dataset.page);
      let fraction = 0.5;
      try {
        const extracted = await getPageText(page);
        const match = findMatch(extracted.text, ctx.text, { before: ctx.before, after: ctx.after });
        if (match && extracted.text.length) fraction = match.start / extracted.text.length;
      } catch { }
      selection = { page, text: ctx.text, before: ctx.before, after: ctx.after, fraction };
      ui.showBar();
    }

    let selTimer = null;
    const scheduleRead = () => {
      clearTimeout(selTimer);
      selTimer = setTimeout(readSelection, 20);
    };
    container.addEventListener('pointerup', scheduleRead);
    container.addEventListener('keyup', (e) => {
      if (e.shiftKey || e.key === 'Shift') scheduleRead();
    });
    document.addEventListener('selectionchange', () => {
      const sel = window.getSelection();
      if ((!sel || sel.isCollapsed) && selection && !ui.dialog.open) {
        selection = null;
        ui.hideBar();
      }
    });

    // Clicking a painted highlight (without dragging a selection) opens the note dialog
    container.addEventListener('click', (e) => {
      const sel = window.getSelection();
      if (sel && !sel.isCollapsed && squeeze(sel.toString())) return;
      const wrapper = e.target && e.target.closest && e.target.closest('.pdf-page');
      if (!wrapper) return;
      const marks = wrapper.querySelectorAll('.pdf-hl');
      for (const mark of marks) {
        const r = mark.getBoundingClientRect();
        if (e.clientX >= r.left - 2 && e.clientX <= r.right + 2 && e.clientY >= r.top - 2 && e.clientY <= r.bottom + 2) {
          const a = notes.get(mark.dataset.id);
          if (a) { ui.edit(a); return; }
        }
      }
    });

    document.addEventListener('keydown', (e) => {
      if (e.key !== 'Escape' || !selection || ui.dialog.open) return;
      if (e.target && e.target.closest && e.target.closest('input, textarea')) return;
      clearSelection();
      e.stopImmediatePropagation();
    }, true);

    refresh();
    return {
      paintPage,
      refresh,
      goTo,
      clearSelection,
      openFromHash: ui.openFromHash,
    };
  }

  window.PdfHighlights = {
    mount,
    extractPageText,
    findMatch,
    boxesForRange,
    rangeContext,
    clampPage,
    activeOutlineIndex,
    pageOf,
  };
})();
