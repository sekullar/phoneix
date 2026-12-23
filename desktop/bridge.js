'use strict';

const crypto = require('crypto');

const APP_RE = /^[a-z0-9-]{1,24}$/;
const ID_RE = /^[A-Za-z0-9_-]{1,64}$/;
const CHUNK_BYTES = 40 * 1024;
const MAX_BYTES = 512 * 1024;
const MESSAGE_TTL = 2 * 60 * 1000;
const REQUEST_TTL = 30 * 1000;
const REMOTE_REQUEST_TTL = 90 * 1000; // over Tailscale a request may wait longer
const MAX_MESSAGE_TTL = 10 * 60 * 1000; // `ttlMs` of /bridge/send, for links that drop for a while
const BRIDGE_VERSION = 3;

function createBridge(options = {}) {
  const now = options.now || Date.now;
  const schedule = options.setTimeout || setTimeout;
  const unschedule = options.clearTimeout || clearTimeout;
  const makeId = options.makeId || (() => crypto.randomBytes(12).toString('hex'));
  let getSaveDir = typeof options.getSaveDir === 'function' ? options.getSaveDir : () => '';
  const apps = new Map();
  const outbound = new Map();
  const permissions = new Map();
  const assemblies = new Map();
  const seen = new Map();
  const inbox = new Map();
  const phoneRequests = new Map();
  const waiters = new Map();
  const requests = new Map();
  let paired = false;
  let onlineAt = 0;
  let phoneBridge = false;
  let link = { via: '', rttMs: -1, metered: false };
  let wakeFn = () => {};

  const validApp = (app) => typeof app === 'string' && APP_RE.test(app);
  const ok = (status, json) => ({ status, json });
  const error = (status, error) => ok(status, { ok: false, error });
  const appError = (error) => ({ ok: false, error });
  const isOnline = () => paired && onlineAt > 0 && now() - onlineAt < 120000;
  const wake = () => { try { wakeFn(); } catch {} };

  function prune() {
    const t = now();
    for (const [id, item] of outbound) if (t - item.created >= (item.ttl || MESSAGE_TTL)) {
      outbound.delete(id);
      const pending = requests.get(id);
      if (pending) { requests.delete(id); unschedule(pending.timer); pending.resolve(appError('timeout')); }
    }
    for (const [id, t0] of seen) if (t - t0 >= MESSAGE_TTL) seen.delete(id);
    for (const [key, a] of assemblies) if (t - a.created >= MESSAGE_TTL) assemblies.delete(key);
    for (const [id, request] of phoneRequests) if (t - request.created >= MESSAGE_TTL) phoneRequests.delete(id);
  }

  function queueMessage(app, kind, data, ref, ttl) {
    const id = makeId();
    const bytes = Buffer.from(data, 'utf8');
    const parts = [];
    for (let offset = 0, seq = 0; offset < bytes.length || (!bytes.length && seq === 0); offset += CHUNK_BYTES, seq++) {
      const part = bytes.subarray(offset, Math.min(offset + CHUNK_BYTES, bytes.length));
      const cmd = { type: 'app', app, id, kind, seq, last: offset + part.length >= bytes.length, data: part.toString('base64') };
      if (ref) cmd.ref = ref;
      parts.push(cmd);
      if (!bytes.length) break;
    }
    outbound.set(id, { id, app, kind, parts, created: now(), ttl: ttl || MESSAGE_TTL });
    wake();
    return id;
  }

  function queuePermission(app) {
    const entry = apps.get(app);
    if (!entry || entry.allowed !== null || !phoneBridge) return;
    permissions.set(app, { type: 'appperm', app, name: entry.name });
    wake();
  }

  function takeForPoll() {
    prune();
    const cmds = [];
    for (const entry of outbound.values()) cmds.push(...entry.parts);
    for (const command of permissions.values()) cmds.push({ ...command });
    return cmds;
  }

  function pending() {
    prune();
    let count = permissions.size;
    for (const entry of outbound.values()) count += entry.parts.length;
    return count;
  }

  function deliver(app) {
    const queue = inbox.get(app) || [];
    inbox.set(app, []);
    return queue;
  }

  function wakeApp(app) {
    const list = waiters.get(app);
    if (!list) return;
    waiters.delete(app);
    for (const waiter of list) { unschedule(waiter.timer); waiter.resolve(); }
  }

  function waitForApp(app, ms) {
    return new Promise((resolve) => {
      const waiter = { resolve: () => resolve(), timer: null };
      waiter.timer = schedule(() => {
        const list = waiters.get(app) || [];
        const at = list.indexOf(waiter);
        if (at >= 0) list.splice(at, 1);
        if (!list.length) waiters.delete(app);
        resolve();
      }, ms);
      const list = waiters.get(app) || [];
      list.push(waiter);
      waiters.set(app, list);
    });
  }

  function validData(data) {
    if (typeof data !== 'string') return null;
    const bytes = Buffer.from(data, 'utf8');
    return bytes.length <= MAX_BYTES ? bytes : null;
  }

  function onPhoneMessage(m) {
    prune();
    if (!m || typeof m !== 'object' || Array.isArray(m)) return appError('bad');
    if (m.type === 'appperm') {
      if (!validApp(m.app) || typeof m.allowed !== 'boolean') return appError('bad');
      const entry = apps.get(m.app);
      if (entry) entry.allowed = m.allowed;
      permissions.delete(m.app);
      return { ok: true };
    }
    if (m.type !== 'app') return appError('bad');
    if (!validApp(m.app) || typeof m.id !== 'string' || !ID_RE.test(m.id) || !['req', 'send', 'rep', 'ack'].includes(m.kind)) return appError('bad');
    if (m.kind === 'ack') {
      if (!Array.isArray(m.ids) || m.ids.length > 100 || m.ids.some((id) => typeof id !== 'string' || !ID_RE.test(id))) return appError('bad');
      for (const id of m.ids) if (outbound.get(id)?.app === m.app) outbound.delete(id);
      return { ok: true };
    }
    if (!Number.isInteger(m.seq) || m.seq < 0 || typeof m.last !== 'boolean' || typeof m.data !== 'string') return appError('bad');
    const encoded = m.data;
    if (!/^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/.test(encoded)) return appError('bad');
    const bytes = Buffer.from(encoded, 'base64');
    if (bytes.length > CHUNK_BYTES) return appError('toolarge');
    const key = `${m.app}:${m.id}`;
    if (seen.has(key)) return { ok: true };
    const entry = apps.get(m.app);
    if (!entry || entry.allowed !== true) return appError(entry && entry.allowed === false ? 'denied' : 'pending');
    let assembly = assemblies.get(key);
    if (!assembly) {
      if (m.seq !== 0) return appError('order');
      assembly = { app: m.app, id: m.id, kind: m.kind, next: 0, chunks: [], bytes: 0, created: now() };
      assemblies.set(key, assembly);
    }
    if (assembly.kind !== m.kind || assembly.next !== m.seq) return appError('order');
    assembly.bytes += bytes.length;
    if (assembly.bytes > MAX_BYTES) { assemblies.delete(key); return appError('toolarge'); }
    assembly.chunks.push(bytes);
    assembly.next++;
    if (!m.last) return { ok: true };
    assemblies.delete(key);
    const data = Buffer.concat(assembly.chunks).toString('utf8');
    if (m.kind === 'rep') {
      if (typeof m.ref !== 'string' || !ID_RE.test(m.ref)) return appError('bad');
      seen.set(key, now());
      const pending = requests.get(m.ref);
      if (pending) {
        requests.delete(m.ref);
        outbound.delete(m.ref);
        unschedule(pending.timer);
        pending.resolve({ ok: true, data });
      }
      return { ok: true };
    }
    if (m.kind === 'req' && (typeof m.ref !== 'undefined')) return appError('bad');
    seen.set(key, now());
    const queue = inbox.get(m.app) || [];
    queue.push({ id: m.id, data, reply: m.kind === 'req' });
    if (m.kind === 'req') phoneRequests.set(m.id, { app: m.app, created: now() });
    inbox.set(m.app, queue);
    wakeApp(m.app);
    wake();
    return { ok: true };
  }

  function onPollFromPhone(m) {
    if (!m || typeof m !== 'object') return;
    paired = true;
    onlineAt = now();
    phoneBridge = m.bridge === 1;
    if (!phoneBridge) { permissions.clear(); return; }
    const allowed = new Set(Array.isArray(m.apps) ? m.apps.filter(validApp) : []);
    for (const app of allowed) {
      const entry = apps.get(app);
      if (entry) { entry.allowed = true; permissions.delete(app); }
    }
    for (const [app, entry] of apps) if (!allowed.has(app)) {
      if (entry.allowed === true) {
        entry.allowed = false;
        permissions.delete(app);
        for (const [id, item] of outbound) if (item.app === app) {
          outbound.delete(id);
          const pendingRequest = requests.get(id);
          if (pendingRequest) { requests.delete(id); unschedule(pendingRequest.timer); pendingRequest.resolve(appError('denied')); }
        }
      } else if (entry.allowed === null) queuePermission(app);
    }
    wake();
  }

  async function route(method, url, bodyObj) {
    prune();
    let parsed;
    try { parsed = new URL(url, 'http://127.0.0.1'); } catch { return error(400, 'bad url'); }
    const routePath = parsed.pathname;
    let body = {};
    if (typeof bodyObj === 'string') { try { body = JSON.parse(bodyObj); } catch { return error(400, 'bad json'); } }
    else if (bodyObj && typeof bodyObj === 'object' && !Array.isArray(bodyObj)) body = bodyObj;
    if (method === 'GET' && routePath === '/bridge/status') {
      const state = {};
      for (const [app, entry] of apps) state[app] = { allowed: entry.allowed };
      // link: how the phone is reached right now (v2). via: lan | tailscale | offline; metered: counts against the phone's mobile data
      // saveDir: PC'deki dosya alma klasörünün tam yolu (v3)
      const saveDir = (() => { try { return String(getSaveDir() || ''); } catch { return ''; } })();
      return ok(200, { ok: true, bridgeVersion: BRIDGE_VERSION, saveDir, phone: { paired, online: isOnline(), bridge: phoneBridge }, link: { via: isOnline() ? (link.via || 'lan') : 'offline', rttMs: isOnline() ? link.rttMs : -1, metered: isOnline() && link.metered }, apps: state });
    }
    if (method === 'POST' && routePath === '/bridge/register') {
      if (!validApp(body.app) || typeof body.name !== 'string' || !body.name.trim() || body.name.length > 80) return error(400, 'bad');
      let entry = apps.get(body.app);
      if (!entry) { entry = { name: body.name.trim(), allowed: null }; apps.set(body.app, entry); }
      else entry.name = body.name.trim();
      if (phoneBridge && entry.allowed === null) queuePermission(body.app);
      return ok(200, { ok: true, allowed: entry.allowed, phoneBridge });
    }
    if (method === 'POST' && (routePath === '/bridge/request' || routePath === '/bridge/send')) {
      if (!validApp(body.app)) return error(400, 'bad');
      const entry = apps.get(body.app);
      if (!entry) return error(409, 'pending');
      if (!isOnline()) return error(409, 'offline');
      if (!phoneBridge) return error(409, 'nobridge');
      if (entry.allowed === false) return error(403, 'denied');
      if (entry.allowed !== true) { queuePermission(body.app); return error(409, 'pending'); }
      const bytes = validData(body.data);
      if (!bytes) return error(413, 'toolarge');
      const data = bytes.toString('utf8');
      if (routePath === '/bridge/send') {
        const ttl = Number.isFinite(body.ttlMs) ? Math.max(1000, Math.min(MAX_MESSAGE_TTL, Math.trunc(body.ttlMs))) : MESSAGE_TTL;
        return ok(200, { ok: true, id: queueMessage(body.app, 'send', data, undefined, ttl) });
      }
      const cap = link.via === 'tailscale' ? REMOTE_REQUEST_TTL : REQUEST_TTL;
      const timeout = Number.isFinite(body.timeoutMs) ? Math.max(1, Math.min(cap, Math.trunc(body.timeoutMs))) : REQUEST_TTL;
      return new Promise((resolve) => {
        const id = queueMessage(body.app, 'req', data, undefined, Math.max(MESSAGE_TTL, timeout + 1000));
        const timer = schedule(() => {
          requests.delete(id); outbound.delete(id); resolve(ok(200, appError('timeout')));
        }, timeout);
        requests.set(id, { resolve: (result) => resolve(ok(200, result)), timer });
      });
    }
    if (method === 'GET' && routePath === '/bridge/poll') {
      const app = parsed.searchParams.get('app');
      if (!validApp(app)) return error(400, 'bad');
      if (!apps.has(app)) return error(409, 'pending');
      if (apps.get(app).allowed === false) return error(403, 'denied');
      let wait = Number(parsed.searchParams.get('wait') || 0);
      if (!Number.isFinite(wait)) return error(400, 'bad');
      wait = Math.max(0, Math.min(25000, Math.trunc(wait)));
      if (!(inbox.get(app) || []).length && wait) await waitForApp(app, wait);
      return ok(200, { ok: true, msgs: deliver(app) });
    }
    if (method === 'POST' && routePath === '/bridge/reply') {
      if (typeof body.id !== 'string' || !ID_RE.test(body.id)) return error(400, 'bad');
      const bytes = validData(body.data);
      if (!bytes) return error(413, 'toolarge');
      const request = phoneRequests.get(body.id);
      if (!request) return error(404, 'none');
      const app = request.app;
      queueMessage(app, 'rep', bytes.toString('utf8'), body.id);
      for (const [key, items] of inbox) inbox.set(key, items.filter((item) => item.id !== body.id));
      phoneRequests.delete(body.id);
      return ok(200, { ok: true });
    }
    return error(404, 'not found');
  }

  function reset() {
    for (const pending of requests.values()) { unschedule(pending.timer); pending.resolve(appError('offline')); }
    for (const list of waiters.values()) for (const waiter of list) { unschedule(waiter.timer); waiter.resolve(); }
    apps.clear(); outbound.clear(); permissions.clear(); assemblies.clear(); seen.clear(); inbox.clear(); phoneRequests.clear(); requests.clear(); waiters.clear();
    paired = false; onlineAt = 0; phoneBridge = false;
    wake();
  }

  return {
    route, onPhoneMessage, onPollFromPhone, takeForPoll, pending,
    onWake(fn) { wakeFn = typeof fn === 'function' ? fn : () => {}; },
    reset,
    setLink(l) { link = { via: l && l.via === 'tailscale' ? 'tailscale' : l && l.via === 'lan' ? 'lan' : '', rttMs: l && Number.isInteger(l.rttMs) ? l.rttMs : -1, metered: !!(l && l.metered) }; },
    setSaveDir(fn) { getSaveDir = typeof fn === 'function' ? fn : () => String(fn || ''); },
    setPhoneState(value) { paired = !!value; if (!paired) { onlineAt = 0; phoneBridge = false; permissions.clear(); } },
  };
}

const bridge = createBridge();
module.exports = Object.assign(bridge, { createBridge });
