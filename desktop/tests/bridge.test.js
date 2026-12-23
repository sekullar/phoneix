'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const { createBridge } = require('../bridge');

function fakeClock() {
  let time = 1000, next = 1;
  const timers = new Map();
  return {
    now: () => time,
    setTimeout(fn, ms) { const id = next++; timers.set(id, { at: time + ms, fn }); return id; },
    clearTimeout(id) { timers.delete(id); },
    advance(ms) {
      time += ms;
      let changed = true;
      while (changed) {
        changed = false;
        for (const [id, timer] of timers) if (timer.at <= time) { timers.delete(id); timer.fn(); changed = true; break; }
      }
    },
  };
}

function setup() {
  const clock = fakeClock();
  let serial = 0;
  const bridge = createBridge({ ...clock, makeId: () => (++serial).toString(16).padStart(24, '0') });
  bridge.setPhoneState(true);
  bridge.onPollFromPhone({ bridge: 1, apps: [] });
  return { bridge, clock };
}

async function registerAllowed(bridge, app = 'demo') {
  const result = await bridge.route('POST', '/bridge/register', { app, name: 'Demo' });
  assert.equal(result.status, 200);
  assert.equal(result.json.allowed, null);
  assert.equal(result.json.phoneBridge, true);
  const permission = bridge.takeForPoll().find((command) => command.type === 'appperm');
  assert.ok(permission);
  assert.deepEqual(bridge.onPhoneMessage({ type: 'appperm', app, allowed: true }), { ok: true });
}

function phoneChunks(app, id, kind, text, ref) {
  const raw = Buffer.from(text, 'utf8'), parts = [];
  for (let offset = 0, seq = 0; offset < raw.length || seq === 0; offset += 40 * 1024, seq++) {
    const chunk = raw.subarray(offset, Math.min(offset + 40 * 1024, raw.length));
    const m = { type: 'app', app, id, kind, seq, last: offset + chunk.length >= raw.length, data: chunk.toString('base64') };
    if (ref) m.ref = ref;
    parts.push(m);
    if (!raw.length) break;
  }
  return parts;
}

test('register bekleyen izni bildirir, telefon kararı true olarak saklanır', async () => {
  const { bridge } = setup();
  await registerAllowed(bridge);
  const status = await bridge.route('GET', '/bridge/status');
  assert.equal(status.json.apps.demo.allowed, true);
  assert.deepEqual(status.json.phone, { paired: true, online: true, bridge: true });
});

test('request komutu parçalanır, rep yanıtı bekleyen isteği çözer', async () => {
  const { bridge } = setup();
  await registerAllowed(bridge);
  let result;
  const waiting = bridge.route('POST', '/bridge/request', { app: 'demo', data: 'hello' }).then((value) => { result = value; });
  const cmds = bridge.takeForPoll().filter((command) => command.type === 'app');
  assert.equal(cmds.length, 1);
  assert.equal(cmds[0].kind, 'req');
  assert.equal(Buffer.from(cmds[0].data, 'base64').toString(), 'hello');
  assert.deepEqual(bridge.onPhoneMessage({ type: 'app', app: 'demo', id: 'phone-response', kind: 'rep', ref: cmds[0].id, seq: 0, last: true, data: Buffer.from('world').toString('base64') }), { ok: true });
  await waiting;
  assert.deepEqual(result, { status: 200, json: { ok: true, data: 'world' } });
});

test('ack gelene kadar bütün parçalar sırayla yeniden verilir; 2 dakika sonra TTL düşürür', async () => {
  const { bridge, clock } = setup();
  await registerAllowed(bridge);
  const data = 'x'.repeat(45 * 1024);
  const sent = await bridge.route('POST', '/bridge/send', { app: 'demo', data });
  assert.equal(sent.json.ok, true);
  const first = bridge.takeForPoll().filter((command) => command.type === 'app');
  const second = bridge.takeForPoll().filter((command) => command.type === 'app');
  assert.deepEqual(first.map((c) => c.seq), [0, 1]);
  assert.deepEqual(second.map((c) => c.seq), [0, 1]);
  assert.equal(first[0].last, false);
  assert.equal(first[1].last, true);
  assert.deepEqual(bridge.onPhoneMessage({ type: 'app', app: 'demo', id: 'ack-id', kind: 'ack', ids: [sent.json.id] }), { ok: true });
  assert.equal(bridge.pending(), 0);
  const next = await bridge.route('POST', '/bridge/send', { app: 'demo', data: 'expire' });
  assert.equal(next.json.ok, true);
  clock.advance(120000);
  assert.equal(bridge.pending(), 0);
});

test('telefondan req gelir, uygulama poll ile alır ve reply telefona rep olur', async () => {
  const { bridge } = setup();
  await registerAllowed(bridge);
  for (const msg of phoneChunks('demo', 'phone-request', 'req', 'question')) assert.deepEqual(bridge.onPhoneMessage(msg), { ok: true });
  const polled = await bridge.route('GET', '/bridge/poll?app=demo&wait=100');
  assert.deepEqual(polled.json.msgs, [{ id: 'phone-request', data: 'question', reply: true }]);
  const reply = await bridge.route('POST', '/bridge/reply', { id: 'phone-request', data: 'answer' });
  assert.equal(reply.json.ok, true);
  const cmd = bridge.takeForPoll().find((command) => command.type === 'app');
  assert.equal(cmd.kind, 'rep');
  assert.equal(cmd.ref, 'phone-request');
  assert.equal(Buffer.from(cmd.data, 'base64').toString(), 'answer');
});

test('512 KB üstü reddedilir, izin reddi denied döner', async () => {
  const { bridge } = setup();
  await registerAllowed(bridge);
  const tooLarge = await bridge.route('POST', '/bridge/send', { app: 'demo', data: 'x'.repeat(512 * 1024 + 1) });
  assert.deepEqual(tooLarge, { status: 413, json: { ok: false, error: 'toolarge' } });
  let incomingResult;
  const hugePhoneMessage = phoneChunks('demo', 'phone-too-large', 'send', 'y'.repeat(512 * 1024 + 1));
  for (const message of hugePhoneMessage) incomingResult = bridge.onPhoneMessage(message);
  assert.deepEqual(incomingResult, { ok: false, error: 'toolarge' });
  bridge.onPhoneMessage({ type: 'appperm', app: 'demo', allowed: false });
  const denied = await bridge.route('POST', '/bridge/send', { app: 'demo', data: 'no' });
  assert.deepEqual(denied, { status: 403, json: { ok: false, error: 'denied' } });
});

test('bridge alanı olmayan eski telefon register yanıtında phoneBridge:false verir', async () => {
  const bridge = createBridge();
  bridge.setPhoneState(true);
  bridge.onPollFromPhone({ apps: [] });
  const result = await bridge.route('POST', '/bridge/register', { app: 'demo', name: 'Demo' });
  assert.deepEqual(result.json, { ok: true, allowed: null, phoneBridge: false });
});

test('hatalı JSON biçimli gövde, sırası bozuk/kısa parça ve yinelenen id güvenle ele alınır', async () => {
  const { bridge } = setup();
  await registerAllowed(bridge);
  const malformed = await bridge.route('POST', '/bridge/register', '{bad json');
  assert.deepEqual(malformed, { status: 400, json: { ok: false, error: 'bad json' } });
  const gap = bridge.onPhoneMessage({ type: 'app', app: 'demo', id: 'phone-gap', kind: 'send', seq: 1, last: true, data: Buffer.from('x').toString('base64') });
  assert.deepEqual(gap, { ok: false, error: 'order' });
  for (const msg of phoneChunks('demo', 'same-phone-id', 'send', 'once')) bridge.onPhoneMessage(msg);
  for (const msg of phoneChunks('demo', 'same-phone-id', 'send', 'twice')) bridge.onPhoneMessage(msg);
  const polled = await bridge.route('GET', '/bridge/poll?app=demo');
  assert.deepEqual(polled.json.msgs, [{ id: 'same-phone-id', data: 'once', reply: false }]);
});

test('v2/v3: status bildirir bağlantı türünü (lan/tailscale/offline) ve saveDir, eski phone alanı değişmez', async () => {
  const { bridge, clock } = setup();
  bridge.setSaveDir(() => 'C:\\Users\\demo\\Downloads\\Phoneix');
  let status = await bridge.route('GET', '/bridge/status');
  assert.equal(status.json.bridgeVersion, 3);
  assert.equal(status.json.saveDir, 'C:\\Users\\demo\\Downloads\\Phoneix');
  assert.deepEqual(status.json.link, { via: 'lan', rttMs: -1, metered: false }); // eski telefon via bildirmez: yerel sayılır
  bridge.setLink({ via: 'tailscale', rttMs: 42, metered: true });
  status = await bridge.route('GET', '/bridge/status');
  assert.deepEqual(status.json.link, { via: 'tailscale', rttMs: 42, metered: true });
  assert.deepEqual(status.json.phone, { paired: true, online: true, bridge: true });
  clock.advance(121000);
  status = await bridge.route('GET', '/bridge/status');
  assert.deepEqual(status.json.link, { via: 'offline', rttMs: -1, metered: false });
});

test('v2: send ttlMs iletinin ömrünü uzatır (en çok 10 dk), varsayılan 2 dk', async () => {
  const { bridge, clock } = setup();
  await registerAllowed(bridge);
  await bridge.route('POST', '/bridge/send', { app: 'demo', data: 'short' });
  await bridge.route('POST', '/bridge/send', { app: 'demo', data: 'long', ttlMs: 5 * 60 * 1000 });
  await bridge.route('POST', '/bridge/send', { app: 'demo', data: 'capped', ttlMs: 99 * 60 * 1000 });
  assert.equal(bridge.pending(), 3);
  clock.advance(121000);
  assert.equal(bridge.pending(), 2); // the default one expired
  clock.advance(5 * 60 * 1000 - 121000 + 1000);
  assert.equal(bridge.pending(), 1); // 5 minutes passed: only the capped one (10 min) is left
  clock.advance(5 * 60 * 1000);
  assert.equal(bridge.pending(), 0);
});

test('v2: request zaman aşımı sınırı yerelde 30 sn, Tailscale üzerinde 90 sn', async () => {
  const { bridge, clock } = setup();
  await registerAllowed(bridge);
  let local;
  const a = bridge.route('POST', '/bridge/request', { app: 'demo', data: 'q', timeoutMs: 80000 }).then((v) => { local = v; });
  clock.advance(30000);
  await a;
  assert.deepEqual(local, { status: 200, json: { ok: false, error: 'timeout' } }); // capped at 30 s
  bridge.setLink({ via: 'tailscale', rttMs: 40, metered: true });
  let remote = null;
  const b = bridge.route('POST', '/bridge/request', { app: 'demo', data: 'q', timeoutMs: 80000 }).then((v) => { remote = v; });
  clock.advance(60000);
  await Promise.resolve();
  assert.equal(remote, null); // still waiting after 60 s
  clock.advance(20000);
  await b;
  assert.deepEqual(remote, { status: 200, json: { ok: false, error: 'timeout' } });
});
