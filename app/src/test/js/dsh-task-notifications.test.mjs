import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import test from 'node:test';
import vm from 'node:vm';

const script = await readFile(new URL('../../main/res/raw/dsh_task_notifications.js', import.meta.url), 'utf8');

function harness(boot = true) {
  const handlers = new Map();
  const timers = new Map();
  const sockets = [];
  const requests = [];
  const received = [];
  let nextTimer = 0;
  const port = {postMessage: value => received.push(JSON.parse(value)), close() { this.closed = true; }};
  class Socket {
    static OPEN = 1;
    constructor(url) { this.url = url.href; this.sent = []; sockets.push(this); }
    open() { this.readyState = 1; this.onopen(); }
    send(value) { this.sent.push(JSON.parse(value)); }
    deliver(streamId, value) { this.onmessage({data: JSON.stringify({type: 'item', streamId, value})}); }
    close() { this.readyState = 3; this.onclose(); }
  }
  const context = {
    window: {__DSH_BOOT__: boot, addEventListener: (event, handler) => handlers.set(event, handler)},
    location: {pathname: '/', search: '', origin: 'https://example.test', protocol: 'https:'},
    URL, AbortController, WebSocket: Socket,
    addEventListener: (event, handler) => handlers.set(event, handler),
    removeEventListener: event => handlers.delete(event),
    setTimeout: (handler, delay) => { timers.set(++nextTimer, {handler, delay}); return nextTimer; },
    clearTimeout: id => timers.delete(id),
    fetch: async (url, options) => {
      requests.push({url, options});
      const {rpcId} = JSON.parse(options.body);
      return {ok: true, json: async () => ({type: 'server-response', rpcId, result: {ok: true, value: {items: [
        {sessionId: 'working', running: true}, {sessionId: 'idle', running: false},
      ]}}})};
    },
  };
  return {started: vm.runInNewContext(script, context), sockets, requests, received, timers, port,
    connect: () => handlers.get('message')?.({data: '__DALAPP_TASK_PORT__', ports: [port]}),
    exit: () => handlers.get('pagehide')?.(),
  };
}

const settle = () => new Promise(resolve => setImmediate(resolve));

test('paired DSH document uses only same-origin passive interfaces and only observes running sessions', async () => {
  const h = harness();
  assert.equal(h.sockets.length, 0);
  h.connect();
  const s = h.sockets[0];
  s.open();
  await settle();
  assert.equal(s.url, 'wss://example.test/api/remote.mux');
  assert.equal(h.requests[0].url, '/api/session/list');
  assert.equal(h.requests[0].options.mode, 'same-origin');
  assert.equal(h.requests[0].options.redirect, 'error');
  assert.deepEqual(s.sent.map(f => f.endpoint), ['sessionStatus/follow', 'session/observeState']);
  const observation = s.sent[1];
  assert.equal(observation.payload.args.request.sessionId, 'working');
  s.deliver(observation.streamId, {cursor: 6, running: true, pendingInput: ['approval', 'other'], queue: [{content: 'private'}]});
  s.deliver(observation.streamId, {cursor: 7, running: false, pendingInput: []});
  assert.deepEqual(h.received, [
    {type: 'pending', sessionId: 'working', cursor: 6, pending: ['approval']},
    {type: 'pending', sessionId: 'working', cursor: 7, pending: []},
  ]);
  assert.deepEqual(s.sent.at(-1), {type: 'cancel', streamId: observation.streamId});
});

test('baseline and live completion remain distinct, and page exit stops reconnects', async () => {
  const h = harness();
  h.connect();
  const s = h.sockets[0];
  s.open();
  const state = {sessionId: 'working', completedTurn: 12, failed: true, manualUnread: false};
  s.deliver('completion', {type: 'baseline', items: [state]});
  s.deliver('completion', {type: 'changed', state: {...state, completedTurn: 13}});
  assert.deepEqual(h.received, [
    {type: 'baseline'}, {type: 'baseline-record', sessionId: 'working', turn: 12, failed: true},
    {type: 'changed', sessionId: 'working', turn: 13, failed: true},
  ]);
  h.exit();
  await settle();
  assert.equal(s.readyState, 3);
  assert.equal(h.port.closed, true);
  assert.equal([...h.timers.values()].some(timer => timer.delay === 1000 || timer.delay === 8000), false);
  assert.equal(harness(false).started, false);
});

test('native disable closes the stream before discovery can restart', async () => {
  const h = harness();
  h.connect();
  h.sockets[0].open();
  h.port.onmessage();
  await settle();
  assert.equal(h.sockets[0].readyState, 3);
  assert.equal(h.requests[0].options.signal.aborted, true);
  assert.equal(h.sockets[0].sent.length, 1);
});
