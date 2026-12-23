// Dosya aktarımı. Telefondan gelen: `put` parçaları klasöre yazılır. Bilgisayardan giden: dosyalar bir kuyrukta bekler,
// telefon `poll` ile sorar, `get` ile parça parça indirir, bitince `done` der. Her şey şifreli protokolün içinden geçer (PROTOCOL.md).
const fs = require('fs'), fsp = fs.promises, path = require('path'), crypto = require('crypto');

const CHUNK = 1024 * 1024, MAX_FILES = 50, MAX_SIZE = 8 * 1024 ** 3, POLL_HOLD = 25000, KEEP_OUT = 24 * 3600 * 1000, KEEP_PART = 7 * 24 * 3600 * 1000;
let ctx, sweepTimer = null;
const incoming = new Map(); // id -> {name, folder, dir, tmp, size, next, bytes, t}
const outbox = new Map();   // dosya id -> {id, job, name, path, size, sent, done, t}
const jobs = new Map();     // iş id -> {id, ids:[], state, error}
let waiters = [], recent = [];

const init = (c) => { ctx = c; if (!sweepTimer) { sweepTimer = setInterval(sweep, 30000); sweepTimer.unref(); } };
const dir = () => ctx.getDir();
const rid = () => crypto.randomBytes(8).toString('hex');
const safeName = (n) => {
  let s = String(n || '').replace(/[\\/]/g, '_').replace(/[<>:"|?*\u0000-\u001f]/g, '_').replace(/^\.+/, '').replace(/[ .]+$/, '').slice(0, 150);
  if (/^(con|prn|aux|nul|com\d|lpt\d)(\..*)?$/i.test(s)) s = '_' + s;
  return s || 'dosya';
};
const safeFolder = (f) => {
  if (typeof f !== 'string') return '';
  if (/[\\/]/.test(f) || f.includes('..')) return '';
  const s = f.replace(/[^A-Za-z0-9 _.-]/g, '').replace(/^[ .]+|[ .]+$/g, '').slice(0, 40).replace(/[ .]+$/g, '');
  if (!s || /^(con|prn|aux|nul|com\d|lpt\d)(\..*)?$/i.test(s)) return '';
  return s;
};
const targetDir = (folder) => {
  const sf = safeFolder(folder);
  return sf ? path.join(dir(), sf) : dir();
};
function alignedHave(partSize, fileSize) {
  if (!Number.isFinite(partSize) || partSize <= 0) return 0;
  if (fileSize === 0) return 0;
  let have = Math.floor(partSize / CHUNK) * CHUNK;
  if (Number.isFinite(fileSize) && fileSize > 0 && have >= fileSize) have = Math.floor((fileSize - 1) / CHUNK) * CHUNK;
  return Math.max(0, have);
}
async function uniqueIn(d, name) {
  const ext = path.extname(name), base = path.basename(name, ext);
  for (let i = 1; ; i++) {
    const cand = i === 1 ? name : `${base} (${i})${ext}`;
    try { await fsp.access(path.join(d, cand)); } catch { return cand; }
  }
}
function note(rec) { recent = [rec, ...recent.filter((r) => r.id !== rec.id)].slice(0, 8); ctx.changed && ctx.changed(); }

// ---------- telefon -> bilgisayar ----------
async function onPutStat(m) {
  const id = String(m.id || '');
  if (!/^[0-9a-f]{8,32}$/.test(id)) return { ok: false, error: 'bad' };
  const size = Number.isFinite(m.size) && m.size >= 0 ? Math.trunc(m.size) : -1;
  if (size < 0) return { ok: false, error: 'bad' };
  if (size > MAX_SIZE) return { ok: false, error: 'big' };
  const folder = safeFolder(m.folder);
  const d = folder ? path.join(dir(), folder) : dir();
  const name = safeName(m.name);
  const tmp = path.join(d, `.phoneix-${id}.part`);
  try {
    const st = await fsp.stat(path.join(d, name));
    if (st.isFile() && st.size === size) {
      incoming.delete(id);
      fsp.unlink(tmp).catch(() => {});
      return { ok: true, have: 0, exists: true };
    }
  } catch {}
  let have = 0;
  try {
    const st = await fsp.stat(tmp);
    if (st.isFile()) {
      have = alignedHave(st.size, size);
      if (st.size !== have) await fsp.truncate(tmp, have).catch(() => {});
    }
  } catch {}
  const e = incoming.get(id);
  if (e) {
    if (e.tmp === tmp) { e.bytes = have; e.next = have / CHUNK; e.t = Date.now(); }
    else incoming.delete(id);
  }
  return { ok: true, have, exists: false };
}

async function onPut(m) {
  const id = String(m.id || '');
  if (!/^[0-9a-f]{8,32}$/.test(id) || !Number.isInteger(m.seq) || m.seq < 0 || typeof m.data !== 'string') return { ok: false, error: 'bad' };
  let e = incoming.get(id);
  if (!e) {
    const size = Number.isFinite(m.size) && m.size >= 0 ? Math.trunc(m.size) : 0;
    if (size > MAX_SIZE) return { ok: false, error: 'big' };
    const folder = safeFolder(m.folder);
    const d = folder ? path.join(dir(), folder) : dir();
    const tmp = path.join(d, `.phoneix-${id}.part`);
    let diskSize = -1;
    try { const st = await fsp.stat(tmp); if (st.isFile()) diskSize = st.size; } catch {}
    const have = diskSize >= 0 ? alignedHave(diskSize, size) : 0;
    const expect = have / CHUNK;
    if (m.seq !== expect) return { ok: false, error: 'seq', expect };
    if (incoming.size >= 8) {
      let oldestId = null, oldestT = Infinity;
      for (const [k, v] of incoming) if (v.t < oldestT) { oldestT = v.t; oldestId = k; }
      if (oldestId && Date.now() - oldestT > 30000) incoming.delete(oldestId);
      else return { ok: false, error: 'bad' };
    }
    await fsp.mkdir(d, { recursive: true });
    if (have === 0) await fsp.writeFile(tmp, '');
    else if (diskSize !== have) await fsp.truncate(tmp, have);
    e = { name: safeName(m.name), folder, dir: d, tmp, size, next: expect, bytes: have, t: Date.now() };
    incoming.set(id, e);
  }
  if (m.seq !== e.next) return { ok: false, error: 'seq', expect: e.next };
  const buf = Buffer.from(m.data, 'base64');
  if (e.bytes + buf.length > MAX_SIZE || (e.size && e.bytes + buf.length > e.size + CHUNK)) { drop(id); return { ok: false, error: 'big' }; }
  await fsp.appendFile(e.tmp, buf);
  e.bytes += buf.length;
  e.next++; e.t = Date.now();
  const display = e.folder ? `${e.folder}/${e.name}` : e.name;
  if (!m.last) { note({ id, dir: 'in', name: display, size: e.size, done: e.bytes, state: 'active', t: Date.now() }); return { ok: true }; }
  incoming.delete(id);
  const final = await uniqueIn(e.dir, e.name);
  await fsp.rename(e.tmp, path.join(e.dir, final));
  const finalDisplay = e.folder ? `${e.folder}/${final}` : final;
  note({ id, dir: 'in', name: finalDisplay, size: e.bytes, done: e.bytes, state: 'done', t: Date.now() });
  ctx.arrived && ctx.arrived(finalDisplay, e.bytes, e.folder);
  return { ok: true };
}
function drop(id) { const e = incoming.get(id); if (e) { incoming.delete(id); fsp.unlink(e.tmp).catch(() => {}); } }

// ---------- bilgisayar -> telefon ----------
async function enqueue(paths) {
  const list = [], job = { id: rid(), ids: [], state: 'queued', error: '' };
  for (const p of (Array.isArray(paths) ? paths : []).slice(0, MAX_FILES)) {
    if (typeof p !== 'string' || !path.isAbsolute(p)) continue;
    try {
      const st = await fsp.stat(p);
      if (!st.isFile() || st.size > MAX_SIZE) continue;
      list.push({ id: rid(), job: job.id, name: safeName(path.basename(p)), path: p, size: st.size, sent: 0, done: false, t: Date.now() });
    } catch {}
  }
  if (!list.length) return null;
  for (const f of list) { outbox.set(f.id, f); job.ids.push(f.id); note({ id: f.id, dir: 'out', name: f.name, size: f.size, done: 0, state: 'queued', t: Date.now() }); }
  jobs.set(job.id, job);
  wake();
  return { job: job.id, files: list.length };
}
const pending = () => [...outbox.values()].filter((f) => !f.done);
function wake() { const w = waiters; waiters = []; w.forEach((r) => r()); }

// Telefon: "gönderecek bir şey var mı?" Varsa hemen, yoksa en çok POLL_HOLD ms bekleyip döner.
async function onPoll(isGone, hold = []) {
  // `hold`: dosyalar ki telefon şimdilik almak istemiyor (mobil veride onay bekliyor); sürekli yeniden önerilmesin
  const held = new Set(hold), avail = () => pending().filter((f) => !held.has(f.id));
  if (!avail().length && !ctx.cmds.pending() && !(ctx.bridgePending && ctx.bridgePending())) await new Promise((res) => { const t = setTimeout(res, POLL_HOLD); waiters.push(() => { clearTimeout(t); res(); }); });
  if (isGone && isGone()) return null;
  return { files: avail().slice(0, 20).map((f) => ({ id: f.id, name: f.name, size: f.size })), cmds: ctx.cmds.take() };
}
async function onGet(m) {
  const f = outbox.get(String(m.id || ''));
  if (!f || f.done || !Number.isInteger(m.seq) || m.seq < 0) return { ok: false, error: 'none' };
  let fh;
  try {
    fh = await fsp.open(f.path, 'r');
    const buf = Buffer.alloc(CHUNK), { bytesRead } = await fh.read(buf, 0, CHUNK, m.seq * CHUNK);
    const last = m.seq * CHUNK + bytesRead >= f.size;
    f.sent = Math.min(f.size, m.seq * CHUNK + bytesRead); f.t = Date.now();
    const job = jobs.get(f.job); if (job && job.state === 'queued') job.state = 'sending';
    note({ id: f.id, dir: 'out', name: f.name, size: f.size, done: f.sent, state: 'active', t: Date.now() });
    return { ok: true, data: buf.subarray(0, bytesRead).toString('base64'), last, size: f.size };
  } catch (err) {
    fail(f, 'Dosya okunamadı');
    return { ok: false, error: 'read' };
  } finally { if (fh) await fh.close().catch(() => {}); }
}
function onDone(m) {
  const f = outbox.get(String(m.id || ''));
  if (!f) return { ok: true };
  f.done = true; f.sent = f.size;
  const job = jobs.get(f.job);
  if (job && job.ids.every((i) => outbox.get(i) && outbox.get(i).done)) job.state = 'done';
  note({ id: f.id, dir: 'out', name: f.name, size: f.size, done: f.size, state: 'done', t: Date.now() });
  return { ok: true };
}
function fail(f, why) {
  f.done = true;
  const job = jobs.get(f.job); if (job) { job.state = 'error'; job.error = why; }
  note({ id: f.id, dir: 'out', name: f.name, size: f.size, done: f.sent, state: 'error', t: Date.now() });
}
function jobStatus(id) {
  const job = jobs.get(String(id)); if (!job) return null;
  const fs_ = job.ids.map((i) => outbox.get(i)).filter(Boolean);
  return { state: job.state, error: job.error, sent: fs_.reduce((a, f) => a + f.sent, 0), total: fs_.reduce((a, f) => a + f.size, 0), files: fs_.length };
}
function sweep() {
  const n = Date.now();
  // Bellekteki pasif girişleri çıkar ama .part dosyasını diskte tut (sonradan putstat ile devam edilebilsin)
  for (const [id, e] of incoming) if (n - e.t > 120000) incoming.delete(id);
  for (const [id, f] of outbox) if (n - f.t > KEEP_OUT) outbox.delete(id);
  for (const [id, j] of jobs) if (!j.ids.some((i) => outbox.has(i))) jobs.delete(id);
  sweepOldParts(n).catch(() => {});
}
async function sweepOldParts(now) {
  if (!ctx || !ctx.getDir) return;
  const root = dir();
  const scan = async (d, depth) => {
    let ents = [];
    try { ents = await fsp.readdir(d, { withFileTypes: true }); } catch { return; }
    for (const ent of ents) {
      const p = path.join(d, ent.name);
      if (ent.isDirectory() && depth === 0) await scan(p, 1);
      else if (ent.isFile() && /^\.phoneix-[0-9a-f]{8,32}\.part$/.test(ent.name)) {
        try {
          const st = await fsp.stat(p);
          if (now - st.mtimeMs > KEEP_PART) await fsp.unlink(p);
        } catch {}
      }
    }
  };
  await scan(root, 0);
}
// Eşleştirme kaldırılınca bekleyen her şey düşer
function reset() { for (const id of [...incoming.keys()]) drop(id); outbox.clear(); jobs.clear(); recent = []; wake(); ctx && ctx.changed && ctx.changed(); }

module.exports = {
  init, onPut, onPutStat, onPoll, onGet, onDone, enqueue, jobStatus, reset, wake,
  safeFolder, safeName, targetDir, alignedHave, CHUNK,
  list: () => recent, pendingCount: () => pending().length
};
