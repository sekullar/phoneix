'use strict';
// Tailscale from the desktop side: is it installed and running, what are this PC's addresses, and who is the peer behind an
// address (`tailscale whois`). The command line tool is the only interface used; nothing is changed on the Tailscale side.
const fs = require('fs');
const path = require('path');
const { execFile } = require('child_process');

const WHOIS_TTL = 5 * 60 * 1000, STATUS_TTL = 15 * 1000;
let cliPath, statusCache = null, whoisCache = new Map();

function findCli(env = process.env, exists = fs.existsSync) {
  const dirs = [env.ProgramFiles, env['ProgramFiles(x86)'], env.LOCALAPPDATA && path.join(env.LOCALAPPDATA, 'Programs')].filter(Boolean);
  for (const d of dirs) { const p = path.join(d, 'Tailscale', 'tailscale.exe'); if (exists(p)) return p; }
  for (const d of String(env.PATH || '').split(path.delimiter)) { if (!d) continue; const p = path.join(d, 'tailscale.exe'); if (exists(p)) return p; }
  return '';
}

function run(args, exec = execFile, timeout = 4000) {
  const cli = cliPath === undefined ? (cliPath = findCli()) : cliPath;
  if (!cli) return Promise.reject(Object.assign(new Error('Tailscale yüklü değil'), { code: 'NOCLI' }));
  return new Promise((resolve, reject) => {
    exec(cli, args, { windowsHide: true, timeout, maxBuffer: 1 << 20 }, (err, out) => (err ? reject(err) : resolve(String(out))));
  });
}

// -> { installed, running, state, ips[], dns, userId }
async function status(exec = execFile, now = Date.now()) {
  if (statusCache && now - statusCache.t < STATUS_TTL && !exec.fake) return statusCache.v;
  let v;
  try {
    const j = JSON.parse(await run(['status', '--json'], exec));
    const self = j.Self || {};
    v = {
      installed: true, state: String(j.BackendState || ''), running: j.BackendState === 'Running',
      ips: (self.TailscaleIPs || []).filter((a) => /^\d+\.\d+\.\d+\.\d+$/.test(a)),
      dns: String(self.DNSName || '').replace(/\.$/, ''), userId: self.UserID == null ? null : String(self.UserID)
    };
  } catch (e) {
    v = { installed: e.code !== 'NOCLI' && cliPath !== '', state: e.code === 'NOCLI' ? 'NotInstalled' : 'Error', running: false, ips: [], dns: '', userId: null };
  }
  statusCache = { t: now, v };
  return v;
}

// -> { ok, stableId, userId, name }; ok false when the address is unknown to this tailnet
async function whois(ip, exec = execFile, now = Date.now()) {
  if (!/^\d+\.\d+\.\d+\.\d+$/.test(ip)) return { ok: false };
  const hit = whoisCache.get(ip);
  if (hit && now - hit.t < WHOIS_TTL && !exec.fake) return hit.v;
  let v;
  try {
    const j = JSON.parse(await run(['whois', '--json', ip], exec));
    const n = j.Node || {};
    v = { ok: !!(n.StableID || n.ID), stableId: String(n.StableID || n.ID || ''), userId: n.User == null ? null : String(n.User), name: String(n.Name || '').replace(/\.$/, '') };
  } catch { v = { ok: false }; }
  if (whoisCache.size > 50) whoisCache.clear();
  whoisCache.set(ip, { t: now, v });
  return v;
}

// The peer must belong to the same Tailscale user as this PC (tagged or foreign devices have another user) and, once a phone was
// seen, must be that same device (pinned by its stable id). -> { ok, reason, stableId }
async function verifyPeer(ip, { pinned = '', exec = execFile } = {}) {
  const me = await status(exec), who = await whois(ip, exec);
  if (!me.installed) return { ok: false, reason: 'not-installed' };
  if (!me.running) return { ok: false, reason: 'not-running' };
  if (!who.ok) return { ok: false, reason: 'unknown-peer' };
  if (!me.userId || !who.userId || me.userId !== who.userId) return { ok: false, reason: 'other-user' };
  if (pinned && pinned !== who.stableId) return { ok: false, reason: 'other-device', stableId: who.stableId };
  return { ok: true, stableId: who.stableId };
}

const reset = () => { statusCache = null; whoisCache = new Map(); };
const _setCli = (p) => { cliPath = p; };
module.exports = { findCli, status, whois, verifyPeer, reset, _setCli };
