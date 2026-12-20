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
  const items = [{sessionId: 'working', running: true}, {sessionId: 'idle', running: false}];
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
      return {ok: true, json: async () => ({type: 'server-response', rpcId, result: {ok: true, value: {items}}})};
    },
  };
  return {started: vm.runInNewContext(script, context), sockets, requests, received, timers, port, items,
    fire(delay) {
      const timer = [...timers.entries()].find(([, entry]) => entry.delay === delay);
      assert.ok(timer);
      timers.delete(timer[0]);
      timer[1].handler();
    },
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

test('only changes in pending kinds cross the port, including the initial empty state and re-arming', async () => {
  const h = harness();
  h.connect();
  const s = h.sockets[0];
  s.open();
  await settle();
  const {streamId} = s.sent[1];
  const states = [[], ['other'], ['approval', 'question'], ['question', 'approval'], [], ['question'], []];
  states.forEach((pendingInput, cursor) => s.deliver(streamId, {cursor, pendingInput, running: true}));
  s.deliver(streamId, {cursor: states.length, pendingInput: [], running: false});
  assert.deepEqual(h.received.map(p => p.cursor), [0, 2, 4, 5, 6]);
  assert.deepEqual(s.sent.at(-1), {type: 'cancel', streamId});
  h.exit();
});

test('reconnect rechecks an outstanding session even after it goes idle, without replaying the old request', async () => {
  const h = harness();
  h.connect();
  const old = h.sockets[0];
  old.open();
  await settle();
  const stream = old.sent[1].streamId;
  old.deliver(stream, {cursor: 1, running: true, pendingInput: ['approval']});
  old.deliver(stream, {cursor: 2, running: true, pendingInput: [null]});
  old.close();
  assert.deepEqual(h.received, [
    {type: 'pending', sessionId: 'working', cursor: 1, pending: ['approval']},
    {type: 'disconnected'},
  ]);
  h.items[0].running = false;
  h.fire(1000);
  const fresh = h.sockets[1];
  fresh.open();
  await settle();
  assert.deepEqual(fresh.sent.map(f => f.endpoint), ['sessionStatus/follow', 'session/observeState']);
  assert.equal(fresh.sent[1].payload.args.request.sessionId, 'working');
  old.deliver('completion', {type: 'changed', state: {sessionId: 'working', completedTurn: 2, failed: false}});
  assert.equal(h.received.length, 2);
  fresh.deliver(fresh.sent[1].streamId, {cursor: 3, running: false, pendingInput: []});
  assert.deepEqual(h.received.at(-1), {type: 'pending', sessionId: 'working', cursor: 3, pending: []});
  h.fire(8000);
  await settle();
  assert.equal(fresh.sent.filter(f => f.endpoint === 'session/observeState').length, 1);
  h.exit();
});

test('an interrupted observer needs a new snapshot even if its pending kind is unchanged', async () => {
  const h = harness();
  h.connect();
  const socket = h.sockets[0];
  socket.open();
  await settle();
  const first = socket.sent[1].streamId;
  const state = {cursor: 7, running: true, pendingInput: ['question']};
  socket.deliver(first, state);
  socket.onmessage({data: JSON.stringify({type: 'error', streamId: first})});
  socket.deliver(first, {cursor: 8, running: false, pendingInput: []});
  h.fire(8000);
  await settle();
  socket.deliver(socket.sent.at(-1).streamId, state);
  assert.deepEqual(h.received.map(event => event.type), ['pending', 'unobserved', 'pending']);
  assert.deepEqual(h.received[0], h.received[2]);
  h.exit();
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
