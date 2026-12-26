import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { createRelayServer } from '../src/server.js';
import { RelayStore, validateQueueInput } from '../src/store.js';

async function startTestServer(dataFile) {
  const store = new RelayStore(dataFile);
  const server = createRelayServer({
    store,
    verifyBearer: async (token) => {
      if (token === 'fb-token-alice') return { ownerId: 'uid-alice', authType: 'firebase_id_token' };
      if (token === 'fb-token-bob') return { ownerId: 'uid-bob', authType: 'firebase_id_token' };
      if (token.startsWith('kmp_')) {
        const ownerId = await store.resolveSyncKeyOwner(token);
        if (ownerId) return { ownerId, authType: 'sync_key' };
      }
      return null;
    },
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  return {
    server,
    baseUrl: `http://127.0.0.1:${port}`,
    close: () => new Promise((resolve) => server.close(resolve)),
  };
}

function makeTempStore() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'kompanion-relay-test-'));
  return { dir, file: path.join(dir, 'store.json') };
}

async function req(baseUrl, pathname, { method = 'GET', token = null, body, headers: extraHeaders = {} } = {}) {
  const headers = { ...extraHeaders };
  if (token) headers.Authorization = `Bearer ${token}`;
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  const res = await fetch(`${baseUrl}${pathname}`, {
    method,
    headers,
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  const json = await res.json();
  return { status: res.status, json };
}

test('health endpoint is unauthenticated and reports v1.4.0 metadata', async () => {
  const tmp = makeTempStore();
  const srv = await startTestServer(tmp.file);
  try {
    const { status, json } = await req(srv.baseUrl, '/health');
    assert.equal(status, 200);
    assert.equal(json.ok, true);
    assert.equal(json.service, 'kompanion-relay');
    assert.equal(json.version, '1.4.0');
  } finally {
    await srv.close();
    fs.rmSync(tmp.dir, { recursive: true, force: true });
  }
});

test('api routes reject missing or invalid bearer token with 401', async () => {
  const tmp = makeTempStore();
  const srv = await startTestServer(tmp.file);
  try {
    const missing = await req(srv.baseUrl, '/api/v1/queue');
    assert.equal(missing.status, 401);

    const wrong = await req(srv.baseUrl, '/api/v1/queue', { token: 'kmp_invalidkey' });
    assert.equal(wrong.status, 401);
  } finally {
    await srv.close();
    fs.rmSync(tmp.dir, { recursive: true, force: true });
  }
});

test('6-digit pair codes support phone->kindle linking, single-use claim, coexistence, and revoke-all', async () => {
  const tmp = makeTempStore();
  const srv = await startTestServer(tmp.file);
  try {
    // 1. Web (Firebase token) creates a 6-digit code for the Android phone
    const phoneCodeRes = await req(srv.baseUrl, '/api/v1/pair/code', {
      method: 'POST',
      token: 'fb-token-alice',
      body: { device_id: 'default' },
    });
    assert.equal(phoneCodeRes.status, 201);
    assert.match(phoneCodeRes.json.code, /^\d{6}$/);

    // 2. Android claims code (with space formatting allowed)
    const spaced = `${phoneCodeRes.json.code.slice(0, 3)} ${phoneCodeRes.json.code.slice(3)}`;
    const phoneClaim = await req(srv.baseUrl, '/api/v1/pair/claim', {
      method: 'POST',
      body: { code: spaced, device_label: 'android' },
    });
    assert.equal(phoneClaim.status, 200);
    assert.ok(phoneClaim.json.sync_key.startsWith('kmp_'));
    const androidKey = phoneClaim.json.sync_key;

    // 3. Re-claiming the same code fails (single-use)
    const reuse = await req(srv.baseUrl, '/api/v1/pair/claim', {
      method: 'POST',
      body: { code: phoneCodeRes.json.code, device_label: 'intruder' },
    });
    assert.equal(reuse.status, 400);

    // 4. Already-linked Android phone generates a 6-digit code for Kindle
    const kindleCodeRes = await req(srv.baseUrl, '/api/v1/pair/code', {
      method: 'POST',
      token: androidKey,
      body: { device_id: 'default' },
    });
    assert.equal(kindleCodeRes.status, 201);
    assert.match(kindleCodeRes.json.code, /^\d{6}$/);

    const kindleClaim = await req(srv.baseUrl, '/api/v1/pair/claim', {
      method: 'POST',
      body: { code: kindleCodeRes.json.code, device_label: 'kindle' },
    });
    assert.equal(kindleClaim.status, 200);
    const kindleKey = kindleClaim.json.sync_key;

    // 5. Both Android and Kindle keys work simultaneously (non-destructive)
    const created = await req(srv.baseUrl, '/api/v1/queue', {
      method: 'POST',
      token: androidKey,
      body: { source: 'gutenberg', book_id: '1342', title: 'Pride and Prejudice', author: 'Jane Austen' },
    });
    assert.equal(created.status, 201);

    const kindleList = await req(srv.baseUrl, '/api/v1/queue', { token: kindleKey });
    assert.equal(kindleList.status, 200);
    assert.equal(kindleList.json.items.length, 1);

    // 6. Revoke all keys (Firebase ID token only)
    const revokeForbidden = await req(srv.baseUrl, '/api/v1/sync-keys', {
      method: 'DELETE',
      token: androidKey,
    });
    assert.equal(revokeForbidden.status, 403);

    const revokeRes = await req(srv.baseUrl, '/api/v1/sync-keys', {
      method: 'DELETE',
      token: 'fb-token-alice',
    });
    assert.equal(revokeRes.status, 200);
    assert.equal(revokeRes.json.revoked_count, 2);

    assert.equal((await req(srv.baseUrl, '/api/v1/queue', { token: androidKey })).status, 401);
    assert.equal((await req(srv.baseUrl, '/api/v1/queue', { token: kindleKey })).status, 401);
  } finally {
    await srv.close();
    fs.rmSync(tmp.dir, { recursive: true, force: true });
  }
});

test('sync key rotation, isolation, and validation rules remain intact', async () => {
  const tmp = makeTempStore();
  const srv = await startTestServer(tmp.file);
  try {
    const aliceKey = (await req(srv.baseUrl, '/api/v1/sync-keys', {
      method: 'POST',
      token: 'fb-token-alice',
      body: { label: 'kindle-alice', rotate: true },
    })).json.sync_key;
    const bobKey = (await req(srv.baseUrl, '/api/v1/sync-keys', {
      method: 'POST',
      token: 'fb-token-bob',
      body: { label: 'kindle-bob', rotate: true },
    })).json.sync_key;

    const created = await req(srv.baseUrl, '/api/v1/queue', {
      method: 'POST',
      token: aliceKey,
      body: { source: 'standard_ebooks', book_id: 'jane-austen/pride-and-prejudice', title: 'Pride and Prejudice' },
    });
    assert.equal(created.status, 201);
    assert.equal((await req(srv.baseUrl, '/api/v1/queue', { token: bobKey })).json.items.length, 0);

    const rotated = (await req(srv.baseUrl, '/api/v1/sync-keys', {
      method: 'POST',
      token: 'fb-token-alice',
      body: { rotate: true },
    })).json.sync_key;
    assert.equal((await req(srv.baseUrl, '/api/v1/queue', { token: aliceKey })).status, 401);
    assert.equal((await req(srv.baseUrl, '/api/v1/queue', { token: rotated })).status, 200);
  } finally {
    await srv.close();
    fs.rmSync(tmp.dir, { recursive: true, force: true });
  }
});

test('firebase-config overrides authDomain when accessed over HTTPS on custom host', async () => {
  const { default: http } = await import('node:http');
  const tmp = makeTempStore();
  const srv = await startTestServer(tmp.file);
  try {
    const port = srv.server.address().port;
    const json = await new Promise((resolve, reject) => {
      const r = http.get(
        {
          hostname: '127.0.0.1',
          port,
          path: '/firebase-config.json',
          headers: {
            Host: 'kompanion-relay-aqc3hxahnq-as.a.run.app',
            'X-Forwarded-Proto': 'https',
          },
        },
        (res) => {
          const chunks = [];
          res.on('data', (c) => chunks.push(c));
          res.on('end', () => resolve({ status: res.statusCode, body: JSON.parse(Buffer.concat(chunks).toString('utf8')) }));
        }
      );
      r.on('error', reject);
    });
    assert.equal(json.status, 200);
    assert.equal(json.body.authDomain, 'kompanion-relay-aqc3hxahnq-as.a.run.app');
  } finally {
    await srv.close();
    fs.rmSync(tmp.dir, { recursive: true, force: true });
  }
});

test('wikisource and oapen sources validate strict ID formats', () => {
  const ok1 = validateQueueInput({ source: 'wikisource', book_id: 'en:Pride_and_Prejudice_(1817)', title: 'Pride and Prejudice' });
  assert.equal(ok1.error, undefined);
  const ok2 = validateQueueInput({ source: 'oapen', book_id: '3f1c2a9e-1b2c-4d5e-8f90-a1b2c3d4e5f6', title: 'Open Book', format: 'pdf' });
  assert.equal(ok2.error, undefined);

  assert.match(validateQueueInput({ source: 'wikisource', book_id: 'Pride and Prejudice', title: 'x' }).error, /Wikisource/);
  assert.match(validateQueueInput({ source: 'wikisource', book_id: 'en:A/../B', title: 'x' }).error, /traversal/);
  assert.match(validateQueueInput({ source: 'oapen', book_id: '../etc/passwd', title: 'x' }).error, /traversal|OAPEN/);
  assert.match(validateQueueInput({ source: 'oapen', book_id: '12345', title: 'x' }).error, /OAPEN/);
  assert.match(validateQueueInput({ source: 'zlib', book_id: '1', title: 'x' }).error, /Unsupported source/);
});

test('url source accepts direct http(s) links and rejects unsafe ones', () => {
  const long = 'https://books.example.org/files/' + 'a'.repeat(900) + '.epub?token=abc%20def';
  const ok = validateQueueInput({ source: 'url', book_id: long, title: 'Linked Book', format: 'epub' });
  assert.equal(ok.error, undefined);
  assert.equal(ok.value.book_id, long);
  assert.equal(validateQueueInput({ source: 'url', book_id: 'http://192.168.1.5:8080/a.pdf', title: 'x', format: 'pdf' }).error, undefined);

  assert.match(validateQueueInput({ source: 'url', book_id: 'ftp://example.org/a.epub', title: 'x' }).error, /Direct link/);
  assert.match(validateQueueInput({ source: 'url', book_id: 'file:///etc/passwd', title: 'x' }).error, /Direct link/);
  assert.match(validateQueueInput({ source: 'url', book_id: 'https://user:pw@example.org/a.epub', title: 'x' }).error, /Direct link/);
  assert.match(validateQueueInput({ source: 'url', book_id: 'https://example.org/a b.epub', title: 'x' }).error, /Direct link/);
  assert.match(validateQueueInput({ source: 'url', book_id: 'https://example.org/' + 'a'.repeat(2100), title: 'x' }).error, /Direct link/);
  assert.match(validateQueueInput({ source: 'url', book_id: 'not a url', title: 'x' }).error, /Direct link/);

  // Normalized so the stored doc also passes firestore.rules (portal Re-queue).
  assert.equal(validateQueueInput({ source: 'url', book_id: 'HTTPS://Example.ORG/A.epub', title: 'x' }).value.book_id, 'https://example.org/A.epub');
  assert.equal(validateQueueInput({ source: 'url', book_id: 'http://@example.org/a.pdf', title: 'x' }).value.book_id, 'http://example.org/a.pdf');
  assert.equal(validateQueueInput({ source: 'url', book_id: 'https://example.org?x=1', title: 'x' }).value.book_id, 'https://example.org/?x=1');
  assert.equal(validateQueueInput({ source: 'url', book_id: 'https://example.org/a.epub', title: 'x', catalog_id: 'abc' }).value.catalog_id, null);
});
