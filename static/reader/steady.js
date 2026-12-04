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
    rendition.on('relocated', (location) => {
      if ((moving || !anchor) && location && location.start) anchor = location.start.cfi;
      moving = false;
    });

    let manager = null;
    const single = () => {
      const m = manager;
      const views = m && m.views ? m.views.all() : [];
      return m && m.layout && m.layout.name !== 'pre-paginated' && views.length === 1 && views[0].contents ? views[0] : null;
    };
    // Shows the page with the anchor in it, at once (rendition.display would
    // only do it in the next frame, after one with another page). False when
    // the anchor is not in the chapter on screen
    const keep = (report) => {
      const view = single();
      if (!view || moving || rendition.displaying || !exact(anchor)) return false;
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
        view.setLayout(manager.layout);
        keep(true);
      },
    };
  }

  window.ReaderSteady = { steady };
})();
