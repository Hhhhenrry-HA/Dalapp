(() => {
  if (!window.__DSH_BOOT__ || location.pathname !== '/' || location.search) return false;
  const handshake = '__DALAPP_TASK_PORT__';
  function receive(message) {
    if (message.data !== handshake || !message.ports[0]) return;
    removeEventListener('message', receive);
    const port = message.ports[0];
    let stopped = false;
    let socket;
    let reconnect;
    let discovery;
    let request;
    let retry = 1000;
    let streamSerial = 0;
    const sessions = new Map();
    const observers = new Map();
    function send(packet) { port.postMessage(JSON.stringify(packet)); }
    function stop() {
      stopped = true;
      clearTimeout(reconnect);
      clearTimeout(discovery);
      request?.abort();
      socket?.close();
      port.close();
    }
    function control(carrier, type, streamId, endpoint, args) {
      if (carrier.readyState !== WebSocket.OPEN) return;
      carrier.send(JSON.stringify(type === 'open'
        ? {type, streamId, endpoint, payload: {args}}
        : {type, streamId}));
    }
    function observe(carrier, sessionId) {
      const streamId = 'session-' + ++streamSerial;
      sessions.set(sessionId, streamId);
      observers.set(streamId, sessionId);
      control(carrier, 'open', streamId, 'session/observeState', {request: {sessionId}});
    }
    function forget(streamId) {
      const sessionId = observers.get(streamId);
      observers.delete(streamId);
      sessions.delete(sessionId);
    }
    // This RPC discovers running sessions without joining the approval waterfall.
    async function discover(carrier) {
      if (stopped || carrier.readyState !== WebSocket.OPEN) return;
      request = new AbortController();
      try {
        const rpcId = 'dalapp-task-list';
        const method = 'session/list';
        const response = await fetch('/api/' + method, {
          method: 'POST', mode: 'same-origin', redirect: 'error', signal: request.signal,
          headers: {'content-type': 'application/json'},
          body: JSON.stringify({type: 'client-request', rpcId, method, payload: {args: {_request: {}}}}),
        });
        if (!response.ok) return;
        const frame = await response.json();
        if (stopped || carrier !== socket || carrier.readyState !== WebSocket.OPEN ||
            frame.type !== 'server-response' || frame.rpcId !== rpcId || frame.result?.ok !== true ||
            !Array.isArray(frame.result.value?.items)) return;
        for (const item of frame.result.value.items) {
          if (item?.running === true && typeof item.sessionId === 'string' && !sessions.has(item.sessionId)) {
            observe(carrier, item.sessionId);
          }
        }
      } catch {
        // The next discovery attempts a fresh read only.
      } finally {
        if (!stopped && carrier === socket && carrier.readyState === WebSocket.OPEN) {
          discovery = setTimeout(() => discover(carrier), 8000);
        }
      }
    }
    port.onmessage = stop;
    window.addEventListener('pagehide', stop, {once: true});
    function connect() {
      if (stopped) return;
      const endpoint = new URL('/api/remote.mux', location.origin);
      endpoint.protocol = location.protocol === 'https:' ? 'wss:' : 'ws:';
      const carrier = socket = new WebSocket(endpoint);
      carrier.onopen = () => {
        control(carrier, 'open', 'completion', 'sessionStatus/follow', {});
        discover(carrier);
      };
      carrier.onmessage = message => {
        if (stopped || typeof message.data !== 'string') return;
        let frame;
        try { frame = JSON.parse(message.data); } catch { return; }
        if (!frame) return;
        const {streamId, value: item} = frame;
        const sessionId = observers.get(streamId);
        if (sessionId !== undefined) {
          if (frame.type === 'end' || frame.type === 'error') forget(streamId);
          if (frame.type === 'item' && Array.isArray(item?.pendingInput) && Number.isSafeInteger(item.cursor)) {
            const pending = item.pendingInput.filter(kind => kind === 'approval' || kind === 'question');
            send({type: 'pending', sessionId, cursor: item.cursor, pending});
            if (item.running === false && pending.length === 0) {
              control(carrier, 'cancel', streamId);
              forget(streamId);
            }
          }
          return;
        }
        if (streamId !== 'completion' || frame.type !== 'item' || !item) return;
        if (item.type === 'baseline' && Array.isArray(item.items)) {
          retry = 1000;
          send({type: 'baseline'});
          for (const state of item.items) sendCompletion('baseline-record', state);
        } else if (item.type === 'changed') sendCompletion('changed', item.state);
      };
      carrier.onclose = () => {
        clearTimeout(discovery);
        request?.abort();
        sessions.clear();
        observers.clear();
        if (stopped) return;
        reconnect = setTimeout(connect, retry);
        retry = Math.min(retry * 2, 30000);
      };
    }
    function sendCompletion(type, state) {
      if (state && typeof state.sessionId === 'string' && Number.isSafeInteger(state.completedTurn)
          && typeof state.failed === 'boolean') {
        send({type, sessionId: state.sessionId, turn: state.completedTurn, failed: state.failed});
      }
    }
    connect();
  }
  addEventListener('message', receive);
  setTimeout(() => removeEventListener('message', receive), 5000);
  return true;
})()
