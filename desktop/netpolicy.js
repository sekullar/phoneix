'use strict';
// Which source addresses may talk to Phoneix. The server listens on every interface, so the check is made per request:
// loopback and private networks always, the Tailscale range (100.64.0.0/10) only while remote access is on, anything else
// (a public address reaching a forwarded port, for example) never.

const norm = (addr) => String(addr || '').replace(/^::ffff:/i, '');

const octets = (ip) => {
  const m = /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/.exec(ip);
  if (!m) return null;
  const o = m.slice(1).map(Number);
  return o.every((n) => n <= 255) ? o : null;
};

const isLoopback = (ip) => ip === '::1' || (octets(ip) || [])[0] === 127;
const isTailscale = (ip) => { const o = octets(ip); return !!o && o[0] === 100 && o[1] >= 64 && o[1] <= 127; };
const isLan = (ip) => {
  const o = octets(ip);
  return !!o && (o[0] === 10 || (o[0] === 192 && o[1] === 168) || (o[0] === 172 && o[1] >= 16 && o[1] <= 31));
};

function classify(addr) {
  const ip = norm(addr);
  if (isLoopback(ip)) return 'loopback';
  if (isTailscale(ip)) return 'tailscale';
  if (isLan(ip)) return 'lan';
  return 'other';
}

// -> { ok, kind, reason }
function allow(addr, opts = {}) {
  const kind = classify(addr);
  if (kind === 'loopback' || kind === 'lan') return { ok: true, kind };
  if (kind === 'tailscale') return opts.remoteOn ? { ok: true, kind } : { ok: false, kind, reason: 'remote-off' };
  return { ok: false, kind, reason: 'source' };
}

module.exports = { classify, allow, norm, isTailscale, isLan, isLoopback };
