'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const fsp = fs.promises;
const os = require('os');
const path = require('path');
const files = require('../files');

const CHUNK = files.CHUNK;

async function withTempDir(fn) {
  const tmp = await fsp.mkdtemp(path.join(os.tmpdir(), 'phoneix-files-'));
  const arrived = [];
  files.init({
    cmds: { pending: () => false, take: () => [] },
    bridgePending: () => 0,
    getDir: () => tmp,
    changed: () => {},
    arrived: (name, size, folder) => arrived.push({ name, size, folder })
  });
  files.reset();
  try {
    await fn(tmp, arrived);
  } finally {
    files.reset();
    await fsp.rm(tmp, { recursive: true, force: true });
  }
}

test('safeFolder: geçerli karakterleri korur, 40 karaktere kırpar, .. ve ayırıcıları yok sayar', () => {
  assert.equal(files.safeFolder('Viola'), 'Viola');
  assert.equal(files.safeFolder('Viola_2026-01.mix 1'), 'Viola_2026-01.mix 1');
  assert.equal(files.safeFolder('  Viola  '), 'Viola');
  assert.equal(files.safeFolder('a'.repeat(55)), 'a'.repeat(40));
  assert.equal(files.safeFolder('..'), '');
  assert.equal(files.safeFolder('../Viola'), '');
  assert.equal(files.safeFolder('Viola/Sub'), '');
  assert.equal(files.safeFolder('Viola\\Sub'), '');
  assert.equal(files.safeFolder('Viola..Music'), '');
  assert.equal(files.safeFolder('.'), '');
  assert.equal(files.safeFolder('CON'), '');
  assert.equal(files.safeFolder('Viola!@#$%'), 'Viola');
  assert.equal(files.safeFolder(''), '');
  assert.equal(files.safeFolder(null), '');
});

test('putstat: olmayan dosya have:0 exists:false, aynı ad+boyut exists:true, farklı boyut exists:false', async () => {
  await withTempDir(async (dir) => {
    const sub = path.join(dir, 'Viola');
    await fsp.mkdir(sub, { recursive: true });
    await fsp.writeFile(path.join(sub, 'song.mp3'), Buffer.alloc(12345, 7));

    const miss = await files.onPutStat({ id: '0123456789abcdef', name: 'other.mp3', size: 12345, folder: 'Viola' });
    assert.deepEqual(miss, { ok: true, have: 0, exists: false });

    const hit = await files.onPutStat({ id: '0123456789abcdef', name: 'song.mp3', size: 12345, folder: 'Viola' });
    assert.deepEqual(hit, { ok: true, have: 0, exists: true });

    const diffSize = await files.onPutStat({ id: '0123456789abcdef', name: 'song.mp3', size: 99999, folder: 'Viola' });
    assert.deepEqual(diffSize, { ok: true, have: 0, exists: false });
  });
});

test('putstat: yarıda kalmış .part dosyasını 1 MiB sınırına hizalar ve diskten devam eder', async () => {
  await withTempDir(async (dir) => {
    const id = 'aabbccddeeff0011';
    const sub = path.join(dir, 'Viola');
    await fsp.mkdir(sub, { recursive: true });
    const partPath = path.join(sub, `.phoneix-${id}.part`);

    // 1 MiB + 300 KB yarı yazılmış dosya
    const chunk0 = Buffer.alloc(CHUNK, 0x41);
    const junk = Buffer.alloc(300_000, 0x99);
    const chunk1 = Buffer.alloc(500_000, 0x42);
    await fsp.writeFile(partPath, Buffer.concat([chunk0, junk]));

    const stat = await files.onPutStat({ id, name: 'track.flac', size: CHUNK + chunk1.length, folder: 'Viola' });
    assert.deepEqual(stat, { ok: true, have: CHUNK, exists: false });
    assert.equal(stat.have % CHUNK, 0);
    assert.equal((await fsp.stat(partPath)).size, CHUNK);

    // PC yeniden başlamış gibi bellek boş; seq=1 ile doğrudan devam
    const res = await files.onPut({
      id, name: 'track.flac', size: CHUNK + chunk1.length, folder: 'Viola',
      seq: 1, last: true, data: chunk1.toString('base64')
    });
    assert.deepEqual(res, { ok: true });

    const finalBuf = await fsp.readFile(path.join(sub, 'track.flac'));
    assert.equal(finalBuf.length, CHUNK + chunk1.length);
    assert.ok(finalBuf.subarray(0, CHUNK).equals(chunk0));
    assert.ok(finalBuf.subarray(CHUNK).equals(chunk1));
    await assert.rejects(fsp.stat(partPath));
  });
});

test('put: seq uyuşmazlığında {ok:false,error:"seq",expect:n} döner, putstat ile hizalanıp tamamlanır', async () => {
  await withTempDir(async (dir, arrived) => {
    const id = '1122334455667788';
    const c0 = Buffer.alloc(CHUNK, 1);
    const c1 = Buffer.alloc(CHUNK, 2);
    const c2 = Buffer.alloc(1234, 3);
    const total = c0.length + c1.length + c2.length;

    // İlk parça
    assert.deepEqual(await files.onPut({
      id, name: 'mix.mp3', size: total, folder: 'Viola', seq: 0, last: false, data: c0.toString('base64')
    }), { ok: true });

    // Yanlış seq: 0 tekrar geldi (yanıt kaybolmuş gibi)
    assert.deepEqual(await files.onPut({
      id, name: 'mix.mp3', size: total, folder: 'Viola', seq: 0, last: false, data: c0.toString('base64')
    }), { ok: false, error: 'seq', expect: 1 });

    // Yanlış seq: 2 atlandı
    assert.deepEqual(await files.onPut({
      id, name: 'mix.mp3', size: total, folder: 'Viola', seq: 2, last: true, data: c2.toString('base64')
    }), { ok: false, error: 'seq', expect: 1 });

    // putstat ile yeniden hizala
    const st = await files.onPutStat({ id, name: 'mix.mp3', size: total, folder: 'Viola' });
    assert.deepEqual(st, { ok: true, have: CHUNK, exists: false });

    // Kalan parçaları sırayla gönder (son parçada folder tekrarlanmasa da aynı klasöre gider)
    assert.deepEqual(await files.onPut({
      id, name: 'mix.mp3', size: total, folder: 'Viola', seq: 1, last: false, data: c1.toString('base64')
    }), { ok: true });
    assert.deepEqual(await files.onPut({
      id, name: 'mix.mp3', size: total, seq: 2, last: true, data: c2.toString('base64')
    }), { ok: true });

    const out = await fsp.readFile(path.join(dir, 'Viola', 'mix.mp3'));
    assert.ok(out.equals(Buffer.concat([c0, c1, c2])));
    assert.equal(arrived.length, 1);
    assert.equal(arrived[0].folder, 'Viola');
  });
});

test('put: aynı ad ama farklı boyutta dosya varsa (2) ekiyle kaydeder', async () => {
  await withTempDir(async (dir) => {
    const sub = path.join(dir, 'Viola');
    await fsp.mkdir(sub, { recursive: true });
    await fsp.writeFile(path.join(sub, 'demo.mp3'), Buffer.from('eski'));

    const payload = Buffer.from('yeni daha uzun icerik');
    const st = await files.onPutStat({ id: 'fedcba9876543210', name: 'demo.mp3', size: payload.length, folder: 'Viola' });
    assert.deepEqual(st, { ok: true, have: 0, exists: false });

    assert.deepEqual(await files.onPut({
      id: 'fedcba9876543210', name: 'demo.mp3', size: payload.length, folder: 'Viola',
      seq: 0, last: true, data: payload.toString('base64')
    }), { ok: true });

    assert.equal(await fsp.readFile(path.join(sub, 'demo.mp3'), 'utf8'), 'eski');
    assert.ok((await fsp.readFile(path.join(sub, 'demo (2).mp3'))).equals(payload));
  });
});

test('putstat: tam parça katı boyutta yarı .part dosyası son parçayı yeniden ister', async () => {
  await withTempDir(async (dir) => {
    const id = '0011223344556677';
    const sub = path.join(dir, 'Viola');
    await fsp.mkdir(sub, { recursive: true });
    const partPath = path.join(sub, `.phoneix-${id}.part`);
    await fsp.writeFile(partPath, Buffer.alloc(2 * CHUNK, 5));

    const st = await files.onPutStat({ id, name: 'exact.wav', size: 2 * CHUNK, folder: 'Viola' });
    assert.deepEqual(st, { ok: true, have: CHUNK, exists: false });
    assert.equal((await fsp.stat(partPath)).size, CHUNK);
  });
});
