// Reading position shared with other devices through /api/progress.
//
// The position is also kept in this browser, so books open where they were
// left while offline. Positions saved offline are sent when the connection is
// back, with the time they were read at, so they do not replace newer reading
// done meanwhile on another device. While a book is open, positions saved on
// other devices arrive live through /api/progress/events.
(function () {
  function toast(message, action) {
    document.querySelectorAll('.reader-toast').forEach((t) => t.remove());
    const el = document.createElement('div');
    el.className = 'reader-toast';
    el.setAttribute('role', 'status');
    const text = document.createElement('span');
    text.textContent = message;
    el.append(text);
    if (action) {
      const button = document.createElement('button');
      button.type = 'button';
      button.textContent = action.label;
      button.onclick = () => { el.remove(); action.run(); };
      el.append(button);
    }
    document.getElementById('reader').append(el);
    setTimeout(() => el.remove(), action ? 10000 : 4000);
    return el;
  }

  // The sync icon in the reader's bar: saved, waiting to be sent, offline or live
  const labels = {
    saved: () => t('Position saved on the server'),
    pending: () => t('Saving the position…'),
    offline: () => t('Offline: the position is kept here and sent when the connection is back'),
    live: () => t('Synced and following other devices live'),
    off: () => t('Not synced: this book has no id'),
  };
  const icons = {
    saved: 'fas fa-cloud', pending: 'fas fa-cloud-arrow-up', offline: 'fas fa-cloud-bolt',
    live: 'fas fa-cloud', off: 'fas fa-cloud',
  };
  function showState(state) {
    const el = document.getElementById('syncState');
    if (!el) return;
    el.dataset.state = state;
    el.title = labels[state]();
    el.setAttribute('aria-label', labels[state]());
    el.querySelector('i').className = icons[state];
  }

  function create(documentId) {
    const { id: me, name: device } = opdshelfDevice();
    const localKey = 'opdshelf:position:' + documentId;
    let timer = null;
    let following = false;
    const settled = () => (navigator.onLine === false ? 'offline' : following ? 'live' : 'saved');
    if (!documentId) showState('off');

    // What is waiting to be sent lives in memory; storage (which may be blocked or full)
    // is only a copy that lets the next page of this browser, or a reload, find it
    let memory = null;
    let seq = 0;
    let retryDelay = 5000;
    const readLocal = () => {
      if (memory || !documentId) return memory;
      try { return JSON.parse(storeGet(localKey)) || null; } catch { return null; }
    };
    const writeLocal = (entry) => {
      memory = { ...entry, seq: ++seq };
      // A book without an id has no place of its own in storage: it would share one with every other
      if (documentId) storeSet(localKey, JSON.stringify(memory));
    };

    async function request(method, body, keepalive) {
      if (!documentId) throw new Error('no document id');
      const response = await fetch('/api/progress/' + documentId, {
        method,
        headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
        body: body ? JSON.stringify(body) : undefined,
        credentials: 'same-origin',
        keepalive: Boolean(keepalive),
      });
      if (!response.ok) throw new Error(response.status + ' ' + response.statusText);
      const answer = await response.json();
      // The difference between this browser's clock and the server's, to compare their times
      if (answer && typeof answer.server_time === 'number') window.serverOffset = answer.server_time - Date.now() / 1000;
      return answer;
    }
    // This browser's time on the server's clock
    const inServerTime = (t) => t + Math.round(window.serverOffset || 0);

    async function flush(keepalive) {
      clearTimeout(timer);
      const local = readLocal();
      if (!local || !local.pending) return;
      try {
        // With the time it was sent, the server corrects a wrong clock
        await request('PUT', { ...local.record, sent_at: Math.floor(Date.now() / 1000) }, keepalive);
        retryDelay = 5000;
        const now = readLocal();
        // Something newer may have been saved while sending (even in the same second)
        if (now && now.seq === local.seq) {
          writeLocal({ record: now.record, pending: false });
          showState(settled());
        }
      } catch {
        // Offline: kept, and tried again until it gets through
        showState('offline');
        if (!keepalive) {
          timer = setTimeout(flush, retryDelay);
          retryDelay = Math.min(60000, retryDelay * 2);
        }
      }
    }

    // Where to open the book: { record, from } where `from` names the other
    // device the position comes from, when it is not where this browser was.
    // `point` is the last point set by hand, which the reader marks in the text.
    async function load() {
      const local = readLocal();
      let server;
      try {
        const answer = await request('GET');
        server = answer.current;
        // Not over a point set here offline that is still to be sent
        if (!(local && local.pending && local.record.manual)) keepPoint(answer.point);
        showState(settled());
      } catch {
        if (documentId) showState('offline');
        return { record: local ? local.record : null, from: null, point: point() };
      }
      if (local && local.pending) {
        flush();
        if (!server || inServerTime(local.record.timestamp) >= server.timestamp) return { record: local.record, from: null, point: point() };
      }
      if (!server) return { record: local ? local.record : null, from: null, point: point() };
      writeLocal({ record: server, pending: false });
      const moved = !local || local.record.progress !== server.progress || local.record.cfi !== server.cfi;
      return { record: server, from: server.device_id !== me && moved ? server.device : null, point: point() };
    }

    // The last point set by hand, also kept in this browser to show it offline
    const pointKey = 'opdshelf:point:' + documentId;
    let pointMemory = null;
    function point() {
      if (pointMemory || !documentId) return pointMemory;
      try { return JSON.parse(storeGet(pointKey)) || null; } catch { return null; }
    }
    function keepPoint(record) {
      if (!record || !record.manual) return;
      pointMemory = record;
      if (documentId) storeSet(pointKey, JSON.stringify(record));
    }

    // Saves a position: { progress, percentage, cfi?, context?, manual? }
    function save(position) {
      const record = {
        progress: position.progress || '',
        percentage: Math.min(1, Math.max(0, position.percentage || 0)),
        device,
        device_id: me,
        timestamp: Math.floor(Date.now() / 1000),
      };
      if (position.cfi) record.cfi = position.cfi;
      if (position.context) record.context = position.context;
      if (position.manual) record.manual = true;
      writeLocal({ record, pending: true });
      if (position.manual) keepPoint(record);
      if (documentId) showState('pending');
      clearTimeout(timer);
      if (position.manual) return flush();
      timer = setTimeout(flush, 2000);
      return Promise.resolve();
    }

    // Calls `onRemote(record)` when another device moves this book on, and
    // `extra.annotations(list)` when highlights of the book change elsewhere.
    function follow(onRemote, extra = {}) {
      if (!documentId || !window.EventSource) return;
      let retry = 2000;
      let reconnecting = false;
      const query = new URLSearchParams({ documents: documentId, device_id: me, device });
      const catchUp = async () => {
        if (extra.resync) extra.resync();
        // The bookmarks and anything else of the page that follows the book
        document.dispatchEvent(new CustomEvent('readerresync'));
        try {
          const record = (await request('GET')).current;
          if (record && record.device_id !== me) onRemote(record);
        } catch { }
      };
      const connect = () => {
        const source = new EventSource('/api/progress/events?' + query);
        source.addEventListener('hello', () => {
          retry = 2000;
          following = true;
          if (!(readLocal() || {}).pending) showState('live');
          // Catch up with what changed while disconnected, and send what was kept meanwhile
          if (reconnecting) {
            flush();
            catchUp();
          }
          reconnecting = true;
        });
        source.addEventListener('progress', (e) => {
          const change = JSON.parse(e.data);
          const record = change.current;
          if (!record || record.device_id === me) return;
          // Not over a position of this browser that is waiting to be sent and is newer
          const local = readLocal();
          if (!(local && local.pending && inServerTime(local.record.timestamp) >= record.timestamp)) writeLocal({ record, pending: false });
          keepPoint(record);
          onRemote(record);
        });
        source.addEventListener('annotations', (e) => {
          const change = JSON.parse(e.data);
          if (extra.annotations && change.document === documentId) extra.annotations(change.annotations || []);
        });
        source.addEventListener('bookmarks', (e) => {
          const change = JSON.parse(e.data);
          if (change.document !== documentId) return;
          document.dispatchEvent(new CustomEvent('readerbookmarks', { detail: change.annotations || [] }));
        });
        source.addEventListener('resync', catchUp);
        source.onerror = () => {
          source.close();
          following = false;
          showState(navigator.onLine === false ? 'offline' : 'saved');
          setTimeout(connect, retry);
          retry = Math.min(60000, retry * 2);
        };
      };
      connect();
    }

    window.addEventListener('offline', () => showState('offline'));
    window.addEventListener('online', () => flush());
    window.addEventListener('pagehide', () => flush(true));
    document.addEventListener('visibilitychange', () => {
      if (document.visibilityState === 'hidden') flush(true);
    });

    return { load, save, flush, follow, point };
  }

  // The message shown when another device moved on, with a button to go there
  function remoteToast(record, go) {
    const pct = Math.round((record.percentage || 0) * 100);
    const from = record.device || t('another device');
    toast(record.manual ? t('{device} set a point here', { device: from })
      : t('{device} is at {pct}%', { device: from, pct }), { label: t('Go there'), run: go });
  }

  // Replaces the loading overlay with an interactive error message and recovery actions
  function showError(statusEl, message, options = {}) {
    if (!statusEl) return;
    statusEl.hidden = false;
    statusEl.textContent = '';
    statusEl.classList.add('loading-error');
    statusEl.setAttribute('role', 'alert');

    const box = document.createElement('div');
    box.className = 'reader-error';

    const text = document.createElement('p');
    text.className = 'reader-error-message';
    text.textContent = message;
    box.append(text);

    const actions = document.createElement('div');
    actions.className = 'reader-error-actions';

    if (typeof options.onRetry === 'function') {
      const retry = document.createElement('button');
      retry.type = 'button';
      retry.className = 'btn btn-primary';
      const icon = document.createElement('i');
      icon.className = 'fas fa-rotate-right';
      icon.setAttribute('aria-hidden', 'true');
      retry.append(icon, document.createTextNode(t('Retry')));
      retry.onclick = () => options.onRetry();
      actions.append(retry);
    }

    if (options.downloadUrl) {
      const link = document.createElement('a');
      link.className = 'btn';
      link.href = options.downloadUrl;
      const icon = document.createElement('i');
      icon.className = 'fas fa-download';
      icon.setAttribute('aria-hidden', 'true');
      link.append(icon, document.createTextNode(t('Download')));
      actions.append(link);
    }

    if (actions.childNodes.length > 0) box.append(actions);
    statusEl.append(box);
  }

  window.ReaderSync = { create, toast, remoteToast, showError };
})();
