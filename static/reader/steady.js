// Keeps the EPUB reader (epub.js) on its page when the page changes size or
// its text moves: a side panel opened or closed, the window resized, the
// phone turned, a larger text size, a picture or a font that loads late.
//
// epub.js answers every change of size by taking the chapter off the screen
// and showing it again: for a frame the page is blank, then the text and its
// marks are painted where they were and move to their place. It then goes back
// to the first word it saw on screen, which after a few changes is pages before
// the one being read; and when only the text moves (a larger size) it stays
// where it was and shows other words. Here a reflowable chapter is laid out
// again where it is, and the reader is taken at once, before the next frame is
// painted, to the page with the place it asked for.
(function () {
  // Where a point of the text is on the page, to show the page it is on.
  // epub.js measures the whole range from the point to the next space: a page
  // often starts at the space after the last word of the one before, and that
  // space sits at the end of the previous page's last line, so opening a panel,
  // resizing the window or going to a bookmark showed the page before. Here
  // what counts is the first character from the point on that is not a space,
  // and only its first box (a word cut by the end of a column has two)
  function placeOf(doc, range) {
    let node = range.startContainer;
    let offset = range.startOffset;
    if (node.nodeType !== 3) {
      node = node.childNodes[offset] || node;
      offset = 0;
      // A picture or another element without text: where it starts
      if (node.nodeType === 1 && !/\S/.test(node.textContent)) return node.getClientRects()[0] || null;
    }
    const walker = doc.createTreeWalker(doc.body || doc.documentElement, 4);
    walker.currentNode = node;
    let text = node.nodeType === 3 ? node : walker.nextNode();
    for (let seen = 0; text && seen < 10000; seen += text.data.length, text = walker.nextNode(), offset = 0) {
      const at = text.data.slice(offset).search(/\S/);
      if (at < 0) continue;
      const one = doc.createRange();
      one.setStart(text, offset + at);
      one.setEnd(text, offset + at + 1);
      const box = one.getClientRects()[0];
      if (box) return box;
    }
    return null;
  }
  const onPage = (box, from, to) => Boolean(box) && box.left >= from - 1 && box.left < to - 1;
  // The first thing on the page that goes from "from" to "to" (across the
  // chapter's columns): a collapsed range before its first character, or a
  // picture. Null when there is nothing on it
  function firstOnPage(doc, from, to) {
    const walker = doc.createTreeWalker(doc.body || doc.documentElement, 1 | 4);
    for (let node = walker.nextNode(); node; node = walker.nextNode()) {
      if (node.nodeType === 1) {
        // A picture: where it starts
        if (!node.childNodes.length && !/\S/.test(node.textContent) && onPage(node.getClientRects()[0], from, to)) return node;
        continue;
      }
      const all = doc.createRange();
      all.selectNodeContents(node);
      if (![...all.getClientRects()].some((box) => box.right > from && box.left < to)) continue;
      // Characters go on from page to page: the first one at the page or after
      let lo = 0;
      let hi = node.data.length;
      while (lo < hi) {
        const mid = (lo + hi) >> 1;
        const one = doc.createRange();
        one.setStart(node, mid);
        one.setEnd(node, mid + 1);
        const box = one.getClientRects()[0];
        if (box && box.left >= from - 1) hi = mid; else lo = mid + 1;
      }
      const at = node.data.slice(lo).search(/\S/);
      if (at < 0) continue;
      const start = doc.createRange();
      start.setStart(node, lo + at);
      start.setEnd(node, lo + at + 1);
      if (!onPage(start.getClientRects()[0], from, to)) continue;
      start.collapse(true);
      return start;
    }
    return null;
  }
  function placeCfis(Contents) {
    if (!Contents || Contents.prototype.locationOf.steady) return;
    const original = Contents.prototype.locationOf;
    Contents.prototype.locationOf = function (target, ignoreClass) {
      if (this.document && typeof target === 'string' && /^epubcfi\(/.test(target)) {
        try {
          const range = new ePub.CFI(target).toRange(this.document, ignoreClass);
          const box = range && placeOf(this.document, range);
          if (box) return { left: box.left, top: box.top };
        } catch {
          // As epub.js does it
        }
      }
      return original.call(this, target, ignoreClass);
    };
    Contents.prototype.locationOf.steady = true;
  }
  if (typeof ePub !== 'undefined') placeCfis(ePub.Contents);

  function steady(rendition) {
    // Where the reader asked to be: a bookmark, note or search hit exactly, or
    // the start of the page it turned to. Following a change of size or of the
    // text does not change it
    let anchor = null;
    // A page turn or a chapter is on its way: its first word becomes the anchor
    let moving = false;
    const display = rendition.display.bind(rendition);
    const exact = (target) => typeof target === 'string' && /^epubcfi\(/.test(target);
    rendition.display = (target) => {
      anchor = exact(target) ? target : null;
      moving = !anchor;
      return display(target);
    };
    ['next', 'prev'].forEach((name) => {
      const turn = rendition[name].bind(rendition);
      rendition[name] = () => { moving = true; return turn(); };
    });
    let manager = null;
    const single = () => {
      const m = manager;
      const views = m && m.views ? m.views.all() : [];
      return m && m.layout && m.layout.name !== 'pre-paginated' && views.length === 1 && views[0].contents ? views[0] : null;
    };
    // The first word of the page on screen. epub.js sometimes names one of a
    // later page (after a picture or a heading that starts the page), and the
    // reader would be taken there at the next change of size
    const pageStart = (cfi) => {
      const view = single();
      if (!view || !manager.isPaginated || !manager.layout.delta) return cfi;
      try {
        const doc = view.contents.document;
        const from = manager.container.scrollLeft;
        const to = from + manager.layout.delta;
        const range = new ePub.CFI(cfi).toRange(doc, view.settings.ignoreClass);
        if (!range || onPage(placeOf(doc, range), from, to)) return cfi;
        const first = firstOnPage(doc, from, to);
        if (first && first.nodeType === 1) return view.contents.cfiFromNode(first, view.settings.ignoreClass);
        if (first) return view.contents.cfiFromRange(first, view.settings.ignoreClass);
      } catch {
        // epub.js's own then
      }
      return cfi;
    };
    rendition.on('relocated', (location) => {
      if (location && location.start) {
        if (manager && !manager.isPaginated) {
          anchor = location.start.cfi;
        } else if (moving || !anchor) {
          anchor = pageStart(location.start.cfi);
        }
      }
      moving = false;
    });
    const restoreScroll = (scroller, savedTop, savedMax) => {
      const newMax = Math.max(0, scroller.scrollHeight - scroller.clientHeight);
      scroller.scrollTop = savedMax > 0 && newMax > 0
        ? Math.min(newMax, Math.round((savedTop / savedMax) * newMax))
        : Math.min(newMax, savedTop);
    };
    // Shows the page with the anchor in it, at once (rendition.display would
    // only do it in the next frame, after one with another page). False when
    // the anchor is not in the chapter on screen
    const keep = (report) => {
      const view = single();
      if (!view || moving || rendition.displaying) return false;
      if (!manager.isPaginated) return true;
      if (!exact(anchor)) return false;
      try {
        if (new ePub.CFI(anchor).spinePos !== view.section.index) return false;
        const scroller = manager.container;
        const before = scroller.scrollLeft + ',' + scroller.scrollTop;
        manager.moveTo(view.locationOf(anchor), view.width());
        if (report || before !== scroller.scrollLeft + ',' + scroller.scrollTop) rendition.reportLocation();
        return true;
      } catch {
        return false;
      }
    };

    rendition.started.then(() => {
      const m = rendition.manager;
      if (!m) return;
      manager = m;
      // The chapter's own layout changed (a picture or a font loaded): the
      // words moved to other pages, the reader stays with its own
      m.on('resize', () => keep(false));

      const original = m.resize.bind(m);
      m.resize = function (width, height, epubcfi) {
        if (!single()) return original(width, height, epubcfi);
        const size = this.stage.size(width, height);
        if (!size.width || !size.height) return undefined;
        if (this._stageSize && this._stageSize.width === size.width && this._stageSize.height === size.height) return undefined;
        const scroller = this.container;
        const savedTop = scroller ? scroller.scrollTop : 0;
        const savedMax = scroller ? Math.max(0, scroller.scrollHeight - scroller.clientHeight) : 0;
        const w = window.innerWidth;
        const h = window.innerHeight;
        this.winBounds = { top: 0, left: 0, right: w, bottom: h, width: w, height: h };
        this._stageSize = size;
        this._bounds = this.bounds();
        this.viewSettings.width = size.width;
        this.viewSettings.height = size.height;
        // Lays the chapter out again at the new size, in its frame
        this.updateLayout();
        rendition.emit('resized', { width: size.width, height: size.height }, epubcfi);
        if (exact(epubcfi)) anchor = epubcfi;
        if (!this.isPaginated && !exact(epubcfi) && scroller) {
          restoreScroll(scroller, savedTop, savedMax);
          rendition.reportLocation();
          return undefined;
        }
        if (keep(true)) return undefined;
        const goal = anchor || (rendition.location && rendition.location.start && rendition.location.start.cfi);
        if (goal && !moving) display(goal).catch(() => { });
        return undefined;
      };
    });

    return {
      // After a change to the text inside the page (its size, font or
      // spacing): lays the chapter out again and goes back to the anchor
      relayout() {
        const view = single();
        if (!view) return;
        if (!manager.isPaginated) {
          const scroller = manager.container;
          const savedTop = scroller.scrollTop;
          const savedMax = Math.max(0, scroller.scrollHeight - scroller.clientHeight);
          view.setLayout(manager.layout);
          restoreScroll(scroller, savedTop, savedMax);
          rendition.reportLocation();
          return;
        }
        view.setLayout(manager.layout);
        keep(true);
      },
      anchor() {
        return anchor;
      },
    };
  }

  window.ReaderSteady = { steady, placeOf, firstOnPage, placeCfis };
})();
