'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const crypto = require('crypto');
const { EventEmitter } = require('events');
const netpolicy = require('../netpolicy');
const tailscale = require('../tailscale');
const server = require('../server');

test('netpolicy: loopback and private networks always pass, Tailscale only when remote is on, the rest never', () => {
  for (const a of ['127.0.0.1', '::ffff:127.0.0.1', '::1', '192.168.1.5', '10.0.0.2', '172.16.0.9', '172.31.255.1', '172.28.214.214', '::ffff:192.168.137.2'])
    assert.equal(netpolicy.allow(a, { remoteOn: false }).ok, true, a);
  for (const a of ['100.64.0.1', '100.77.13.66', '100.127.255.254', '::ffff:100.100.1.1']) {
    assert.equal(netpolicy.allow(a, { remoteOn: false }).ok, false, a);
    assert.equal(netpolicy.allow(a, { remoteOn: true }).ok, true, a);
    assert.equal(netpolicy.allow(a, { remoteOn: true }).kind, 'tailscale');
  }
  for (const a of ['8.8.8.8', '100.63.0.1', '100.128.0.1', '172.15.0.1', '172.32.0.1', '169.254.1.1', '1.2.3.4', '', undefined, 'fe80::1', '999.1.1.1']) {
    assert.equal(netpolicy.allow(a, { remoteOn: true }).ok, false, String(a));
  }
});

// fake `tailscale` command line: answers `status --json` and `whois --json <ip>`
function fakeExec(self, peers) {
  const f = (cli, args, opts, cb) => {
    if (args[0] === 'status') return cb(null, JSON.stringify(self));
    if (args[0] === 'whois') { const p = peers[args[2]]; return p ? cb(null, JSON.stringify(p)) : cb(new Error('no match')); }
    cb(new Error('?'));
  };
  f.fake = true;
  return f;
}
const SELF = { BackendState: 'Running', Self: { UserID: 7, DNSName: 'pc.example.ts.net.', TailscaleIPs: ['100.77.13.66', 'fd7a::1'] } };
const PHONE = { Node: { StableID: 'nPHONE', ID: 5, User: 7, Name: 'a36.example.ts.net.' } };

test('tailscale: status and verifyPeer', async () => {
  tailscale._setCli('tailscale-fake'); tailscale.reset();
  const ex = fakeExec(SELF, { '100.100.1.1': PHONE, '100.100.1.2': { Node: { StableID: 'nOTHER', User: 9 } }, '100.100.1.3': { Node: { StableID: 'nTAG', User: null } } });
  const st = await tailscale.status(ex);
  assert.deepEqual([st.running, st.dns, st.ips], [true, 'pc.example.ts.net', ['100.77.13.66']]);
  assert.deepEqual(await tailscale.verifyPeer('100.100.1.1', { exec: ex }), { ok: true, stableId: 'nPHONE' });
  assert.equal((await tailscale.verifyPeer('100.100.1.1', { exec: ex, pinned: 'nPHONE' })).ok, true);
  assert.equal((await tailscale.verifyPeer('100.100.1.1', { exec: ex, pinned: 'nELSE' })).reason, 'other-device');
  assert.equal((await tailscale.verifyPeer('100.100.1.2', { exec: ex })).reason, 'other-user'); // another user's device
  assert.equal((await tailscale.verifyPeer('100.100.1.3', { exec: ex })).reason, 'other-user'); // tagged device
  assert.equal((await tailscale.verifyPeer('100.100.9.9', { exec: ex })).reason, 'unknown-peer');
  assert.equal((await tailscale.verifyPeer('not-an-ip', { exec: ex })).reason, 'unknown-peer');
});

test('tailscale: stopped and missing CLI refuse', async () => {
  tailscale._setCli('tailscale-fake'); tailscale.reset();
  const stopped = fakeExec({ ...SELF, BackendState: 'Stopped' }, { '100.100.1.1': PHONE });
  const st = await tailscale.status(stopped);
  assert.deepEqual([st.installed, st.running, st.state], [true, false, 'Stopped']);
  assert.equal((await tailscale.verifyPeer('100.100.1.1', { exec: stopped })).reason, 'not-running');
  tailscale._setCli(''); tailscale.reset();
  assert.equal((await tailscale.status(fakeExec(SELF, {}))).installed, false);
  assert.equal((await tailscale.verifyPeer('100.100.1.1', { exec: fakeExec(SELF, {}) })).reason, 'not-installed');
  tailscale._setCli('tailscale-fake'); tailscale.reset();
});

// drive the request handler with a fake request so the source address can be chosen
function send(ip, key, msg) {
  return new Promise((resolve) => {
    const req = new EventEmitter(); req.method = 'POST'; req.url = '/phoneix/v1'; req.socket = { remoteAddress: ip }; req.destroy = () => {};
    const res = new EventEmitter(); res.statusCode = 200; res.writableEnded = false; res.setHeader = () => {};
    res.end = (body) => { res.writableEnded = true; resolve({ status: res.statusCode, body: body || '' }); };
    server._handle(req, res);
    req.emit('data', server._seal(key, { t: Date.now(), ...msg })); req.emit('end');
  });
}

test('server: source and peer checks in the request path', async () => {
  const key = crypto.randomBytes(32), seen = [];
  let remoteOn = false, verdict = { ok: true, stableId: 'nPHONE' };
  server.init({
    getKey: () => key.toString('base64'), setKey: () => {}, onMessage: async (m) => { seen.push(m.type); return {}; }, log: () => {},
    remoteOn: () => remoteOn, verifyPeer: async () => verdict
  });
  const ok = (r) => r.status === 200;
  assert.ok(ok(await send('192.168.1.20', key, { type: 'ping' })), 'lan');
  assert.ok(ok(await send('::ffff:172.28.214.214', key, { type: 'ping' })), 'hotspot, mapped form');
  assert.ok(!ok(await send('8.8.8.8', key, { type: 'ping' })), 'public address refused');
  assert.ok(!ok(await send('100.100.1.1', key, { type: 'ping' })), 'tailscale refused while remote is off');
  remoteOn = true;
  assert.ok(ok(await send('100.100.1.1', key, { type: 'ping' })), 'tailscale accepted when on and the peer checks out');
  verdict = { ok: false, reason: 'other-user' };
  assert.ok(!ok(await send('100.100.1.1', key, { type: 'ping' })), 'tailscale refused when the peer is not ours');
  assert.ok(ok(await send('192.168.1.20', key, { type: 'ping' })), 'lan unaffected by the peer check');
  assert.equal(seen.length, 4);
  assert.ok(!ok(await send('192.168.1.20', crypto.randomBytes(32), { type: 'ping' })), 'wrong key still gets the bare 404');
  server.destroy();
});
