import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { createRelayServer } from '../src/server.js';
import { RelayStore } from '../src/store.js';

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

async function req(baseUrl, pathname, { method = 'GET', token = null, body } = {}) {
  const headers = {};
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

test('health endpoint is unauthenticated and reports service metadata', async () => {
  const tmp = makeTempStore();
  const srv = await startTestServer(tmp.file);
  try {
    const { status, json } = await req(srv.baseUrl, '/health');
    assert.equal(status, 200);
    assert.equal(json.ok, true);
    assert.equal(json.service, 'kompanion-relay');
    assert.equal(json.version, '1.1.0');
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

test('firebase token issues sync key, sync key cannot rotate itself, and users are isolated', async () => {
  const tmp = makeTempStore();
  const srv = await startTestServer(tmp.file);
  try {
    const aliceKeyRes = await req(srv.baseUrl, '/api/v1/sync-keys', {
      method: 'POST',
      token: 'fb-token-alice',
      body: { label: 'kindle-alice' },
    });
    assert.equal(aliceKeyRes.status, 201);
    assert.ok(aliceKeyRes.json.sync_key.startsWith('kmp_'));
    const aliceKey = aliceKeyRes.json.sync_key;

    const bobKeyRes = await req(srv.baseUrl, '/api/v1/sync-keys', {
      method: 'POST',
      token: 'fb-token-bob',
      body: { label: 'kindle-bob' },
    });
    const bobKey = bobKeyRes.json.sync_key;

    // Sync key cannot mint another sync key
    const forbidden = await req(srv.baseUrl, '/api/v1/sync-keys', {
      method: 'POST',
      token: aliceKey,
      body: {},
    });
    assert.equal(forbidden.status, 403);

    // Alice queues a Gutenberg book ID
    const created = await req(srv.baseUrl, '/api/v1/queue', {
      method: 'POST',
      token: aliceKey,
      body: { source: 'gutenberg', book_id: '1342', title: 'Pride and Prejudice', author: 'Jane Austen' },
    });
    assert.equal(created.status, 201);
    const aliceItemId = created.json.item.queue_id;

    // Bob cannot list, patch, or delete Alice's book
    const bobList = await req(srv.baseUrl, '/api/v1/queue', { token: bobKey });
    assert.equal(bobList.json.items.length, 0);

    const bobPatch = await req(srv.baseUrl, `/api/v1/queue/${aliceItemId}`, {
      method: 'PATCH',
      token: bobKey,
      body: { status: 'downloaded' },
    });
    assert.equal(bobPatch.status, 404);

    const bobDelete = await req(srv.baseUrl, `/api/v1/queue/${aliceItemId}`, {
      method: 'DELETE',
      token: bobKey,
    });
    assert.equal(bobDelete.status, 404);

    // Rotating Alice's key revokes the old one
    const rotated = await req(srv.baseUrl, '/api/v1/sync-keys', {
      method: 'POST',
      token: 'fb-token-alice',
      body: {},
    });
    assert.equal(rotated.status, 201);
    const oldRejected = await req(srv.baseUrl, '/api/v1/queue', { token: aliceKey });
    assert.equal(oldRejected.status, 401);
    const newAccepted = await req(srv.baseUrl, '/api/v1/queue', { token: rotated.json.sync_key });
    assert.equal(newAccepted.status, 200);
    assert.equal(newAccepted.json.items.length, 1);
  } finally {
    await srv.close();
    fs.rmSync(tmp.dir, { recursive: true, force: true });
  }
});

test('queues all four legal/self-hosted sources, deduplicates, and rejects invalid/binary payloads', async () => {
  const tmp = makeTempStore();
  const srv = await startTestServer(tmp.file);
  try {
    const inputs = [
      { source: 'gutenberg', book_id: '1342', title: 'Pride and Prejudice', author: 'Jane Austen', format: 'epub' },
      { source: 'standard_ebooks', book_id: 'jane-austen/pride-and-prejudice', title: 'Pride and Prejudice', author: 'Jane Austen' },
      { source: 'internet_archive', book_id: 'mobydickorwhale01melv', title: 'Moby-Dick', author: 'Herman Melville', format: 'pdf' },
      { source: 'opds', catalog_id: 'home-calibre', book_id: 'urn:uuid:1234', acquisition_path: '/get/epub/42', title: 'My Notes', author: 'Me' },
    ];
    for (const input of inputs) {
      const res = await req(srv.baseUrl, '/api/v1/queue', { method: 'POST', token: 'fb-token-alice', body: input });
      assert.equal(res.status, 201);
      assert.equal(res.json.deduplicated, false);
    }

    const dup = await req(srv.baseUrl, '/api/v1/queue', { method: 'POST', token: 'fb-token-alice', body: inputs[0] });
    assert.equal(dup.status, 200);
    assert.equal(dup.json.deduplicated, true);

    const badCases = [
      { source: 'unknown_source', book_id: '1', title: 'Bad Source' },
      { source: 'gutenberg', book_id: 'abc', title: 'Bad PG' },
      { source: 'standard_ebooks', book_id: 'badslug', title: 'Bad SE' },
      { source: 'internet_archive', book_id: '../etc/passwd', title: 'Traversal IA' },
      { source: 'opds', book_id: 'id-1', title: 'Missing catalog' },
      { source: 'opds', catalog_id: 'calibre', book_id: 'id-1', acquisition_path: '/books/../../secret', title: 'Traversal OPDS' },
      { source: 'gutenberg', book_id: '1342', title: 'Binary Reject', base64: 'UEsDBAo=' },
    ];
    for (const payload of badCases) {
      const res = await req(srv.baseUrl, '/api/v1/queue', { method: 'POST', token: 'fb-token-alice', body: payload });
      assert.equal(res.status, 400);
    }
  } finally {
    await srv.close();
    fs.rmSync(tmp.dir, { recursive: true, force: true });
  }
});

test('handles status transitions, deletes, and OPDS catalog sync', async () => {
  const tmp = makeTempStore();
  const srv = await startTestServer(tmp.file);
  try {
    const created = await req(srv.baseUrl, '/api/v1/queue', {
      method: 'POST',
      token: 'fb-token-alice',
      body: { source: 'gutenberg', book_id: '84', title: 'Frankenstein', author: 'Mary Shelley' },
    });
    const qid = created.json.item.queue_id;

    const dl = await req(srv.baseUrl, `/api/v1/queue/${qid}`, {
      method: 'PATCH',
      token: 'fb-token-alice',
      body: { status: 'downloaded', saved_path: '/mnt/us/documents/Kompanion/Frankenstein.epub' },
    });
    assert.equal(dl.status, 200);
    assert.equal(dl.json.item.status, 'downloaded');

    const bulk = await req(srv.baseUrl, '/api/v1/queue?device_id=default&status=downloaded', {
      method: 'DELETE',
      token: 'fb-token-alice',
    });
    assert.equal(bulk.json.deleted_count, 1);

    const putCat = await req(srv.baseUrl, '/api/v1/catalogs?device_id=default', {
      method: 'PUT',
      token: 'fb-token-alice',
      body: { catalogs: [{ id: 'calibre', name: 'Home Calibre', base_url: 'http://192.168.1.50:8080/opds' }] },
    });
    assert.equal(putCat.status, 200);
    const getCat = await req(srv.baseUrl, '/api/v1/catalogs?device_id=default', { token: 'fb-token-alice' });
    assert.equal(getCat.json.catalogs[0].id, 'calibre');
  } finally {
    await srv.close();
    fs.rmSync(tmp.dir, { recursive: true, force: true });
  }
});
