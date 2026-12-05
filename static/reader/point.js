// The last point set by hand ("Set as last position"), shown in the EPUB
// reader as a pin in the margin and a bar before its first word, so it stands
// apart from the highlights. It stays until another point replaces it, on
// this or any other device.
//
// The pin lives over the book's frame, not inside it: adding anything to the
// book's pages would move the pointers that highlights and positions use.
(function () {
  // Where the pin goes, from the first box of the point's text (in the
  // frame's coordinates), the frame's box and the viewer's box, both on the
  // screen, relative to `origin` (the box the pin is placed in). Null when the
  // point is not on the page being shown.
  function layout(line, frame, viewer, origin = viewer) {
    if (!line || (!line.height && !line.width)) return null;
    const x = frame.left + line.left;
    const y = frame.top + line.top;
    if (x < viewer.left - 1 || x > viewer.right + 1 || y + line.height < viewer.top || y > viewer.bottom) return null;
    return {
      left: x - origin.left,
      top: y - origin.top,
      height: line.height,
      // The pin sits in the gap before the text; on narrow pages it may go out of the
      // viewer, into the stage's side, but never out of the box it is placed in
      pin: Math.max(origin.left + 2, x - 30) - origin.left,
    };
  }

  function mount(o) {
    const { rendition, viewer, resolve } = o;
    const el = document.createElement('div');
    el.className = 'read-point';
    el.hidden = true;
    const bar = document.createElement('span');
    bar.className = 'read-point-bar';
    const pin = document.createElement('button');
    pin.type = 'button';
    pin.className = 'read-point-pin';
    pin.innerHTML = '<i class="fas fa-location-dot" aria-hidden="true"></i>';
    el.append(bar, pin);
    viewer.parentNode.append(el);

    let record = null;
    let cfi = null;
    let frame = 0;

    function describe() {
      const when = new Date((record.timestamp || 0) * 1000).toLocaleString(document.documentElement.lang || undefined, {
        day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit',
      });
      const label = t('Your last point, set on {device} ({when})', { device: record.device || '?', when });
      pin.title = label;
      pin.setAttribute('aria-label', label);
    }
    pin.onclick = () => ReaderSync.toast(pin.title);

    function place() {
      cancelAnimationFrame(frame);
      frame = requestAnimationFrame(() => {
        let spot = null;
        let spine = -1;
        try { spine = new ePub.CFI(cfi).spinePos; } catch { }
        // Only in the chapter of the point: a pointer can also lead somewhere in another one
        const contents = cfi && rendition.getContents().find((c) => c.sectionIndex === spine);
        if (contents) {
          try {
            const range = contents.range(cfi);
            // A bare position: the box of its first letter
            if (range.collapsed && range.startContainer.nodeType === 3 && range.startOffset < range.startContainer.length) {
              range.setEnd(range.startContainer, range.startOffset + 1);
            }
            const iframe = contents.document.defaultView.frameElement;
            const rects = range.getClientRects();
            const line = rects.length ? rects[0] : range.getBoundingClientRect();
            spot = layout(line, iframe.getBoundingClientRect(), viewer.getBoundingClientRect(), el.parentNode.getBoundingClientRect());
          } catch { }
        }
        el.hidden = !spot;
        if (!spot) return;
        bar.style.left = spot.left - 5 + 'px';
        bar.style.top = spot.top + 'px';
        bar.style.height = spot.height + 'px';
        pin.style.left = spot.pin + 'px';
        pin.style.top = spot.top + spot.height / 2 - 11 + 'px';
      });
    }

    // Shows a point: a saved position with `manual` set. Other positions are ignored
    async function set(next) {
      if (!next || !next.manual) return;
      record = next;
      describe();
      const goal = await resolve(next).catch(() => null);
      if (record !== next) return;
      cfi = goal ? goal.highlight || goal.cfi : null;
      place();
    }

    rendition.on('relocated', place);
    rendition.on('rendered', place);
    rendition.on('resized', place);
    window.addEventListener('resize', place);
    // Scrolled books, and the frame sliding to another page
    viewer.addEventListener('scroll', place, true);
    return { set, place };
  }

  window.ReaderPoint = { mount, layout };
})();
