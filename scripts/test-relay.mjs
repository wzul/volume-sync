#!/usr/bin/env node
/**
 * Ujian hujung-ke-hujung relay Rust (Node 22+ ada WebSocket binaan sendiri).
 *
 *   node scripts/test-relay.mjs [ws://127.0.0.1:8799/]
 *
 * Jika URL tidak diberi, relay dibina/dijalankan sendiri di port 8799.
 */
import { spawn } from 'node:child_process';
import assert from 'node:assert';
import { fileURLToPath } from 'node:url';
import path from 'node:path';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '..');
const PORT = 8799;
const explicit = process.argv[2];
const URL = explicit || `ws://127.0.0.1:${PORT}/`;

let child = null;
if (!explicit) {
  child = spawn(path.join(root, 'relay/target/release/volume-sync-relay'), [], {
    env: { ...process.env, PORT: String(PORT) },
    stdio: ['ignore', 'ignore', 'inherit'],
  });
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function client(name) {
  const ws = new WebSocket(URL);
  const messages = [];
  let opened = false;
  ws.addEventListener('open', () => (opened = true));
  ws.addEventListener('message', (e) => {
    try {
      messages.push(JSON.parse(String(e.data)));
    } catch {
      /* ignore */
    }
  });
  const api = {
    name,
    ws,
    messages,
    open: () =>
      new Promise((resolve, reject) => {
        const t = setInterval(() => {
          if (opened) {
            clearInterval(t);
            resolve();
          }
        }, 20);
        setTimeout(() => {
          clearInterval(t);
          reject(new Error(`${name}: gagal buka WebSocket`));
        }, 4000);
      }),
    send: (obj) => ws.send(JSON.stringify(obj)),
    waitFor: (type, ms = 3000) =>
      new Promise((resolve, reject) => {
        const started = Date.now();
        const tick = () => {
          const found = messages.find((m) => m.type === type);
          if (found) return resolve(found);
          if (Date.now() - started > ms) {
            return reject(new Error(`${name}: tamat masa tunggu "${type}"`));
          }
          setTimeout(tick, 20);
        };
        tick();
      }),
    count: (type) => messages.filter((m) => m.type === type).length,
    close: () => ws.close(),
  };
  return api;
}

try {
  await sleep(child ? 700 : 100);

  // Health check plain HTTP (hanya jika relay setempat)
  if (!explicit) {
    const res = await fetch(`http://127.0.0.1:${PORT}/`);
    assert.equal(res.status, 200, 'health check patut 200');
    const health = await res.json();
    assert.equal(health.service, 'volume-sync-relay');
    console.log('✔ health:', JSON.stringify(health));
  }

  const a = client('A');
  const b = client('B');
  const c = client('C');
  await Promise.all([a.open(), b.open(), c.open()]);

  a.send({ type: 'join', room: 'test1', name: 'Peranti A' });
  b.send({ type: 'join', room: 'TEST1', name: 'Peranti B' });
  c.send({ type: 'join', room: 'LAIN', name: 'Peranti C' });
  await sleep(300);

  assert.equal((await a.waitFor('joined')).peers, 1, 'A patut lihat 1 peer');
  const bJoined = await b.waitFor('joined');
  assert.equal(bJoined.room, 'TEST1', 'bilik dinormalkan ke huruf besar');
  assert.equal(bJoined.peers, 2, 'B patut lihat 2 peranti');
  assert.equal(c.count('peers'), 0, 'bilik berasingan tidak bercampur');

  b.messages.length = 0;
  a.send({ type: 'volume', pct: 37.4 });
  const got = await b.waitFor('volume');
  assert.equal(got.pct, 37, 'B terima pct yang dibundarkan');
  assert.equal(got.from, 'Peranti A');

  await sleep(300);
  assert.equal(a.count('volume'), 0, 'penghantar tidak terima gema');
  assert.equal(c.count('volume'), 0, 'bilik lain tidak terima');

  a.messages.length = 0;
  a.send({ type: 'volume', pct: 140 });
  assert.match((await a.waitFor('error')).message, /tidak sah/);

  a.messages.length = 0;
  a.send({ type: 'join', room: 'salah!!', name: 'A' });
  assert.match((await a.waitFor('error', 3000)).message, /Kod bilik/);

  b.close();
  const peers = await a.waitFor('peers');
  assert.ok(peers.count <= 1, 'kiraan peer dikemas kini');

  console.log('✔ Semua ujian relay lulus');
  process.exitCode = 0;
} catch (err) {
  console.error('✘ Ujian gagal:', err.message);
  process.exitCode = 1;
} finally {
  if (child) child.kill('SIGTERM');
  setTimeout(() => process.exit(process.exitCode || 0), 300);
}
