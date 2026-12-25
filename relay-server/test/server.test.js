import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { createRelayServer } from '../src/server.js';

const TOKEN = 'test-secret-token-12345';

async function startTestServer(dataFile) {
  const server = createRelayServer({ apiToken: TOKEN, dataFile });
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

async function req(baseUrl, pathname, { method = 'GET', token = TOKEN, body } = {}) {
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
    const { status, json } = await req(srv.baseUrl, '/health', { token: null });
    assert.equal(status, 200);
    assert.equal(json.ok, true);
    assert.equal(json.service, 'kompanion-relay');
  } finally {
    await srv.close();
    fs.rmSync(tmp.dir, { recursive: true, force: true });
  }
});

test('api routes reject missing or wrong bearer token with 401', async () => {
  const tmp = makeTempStore();
  const srv = await startTestServer(tmp.file);
  try {
    const missing = await req(srv.baseUrl, '/api/v1/queue', { token: null });
    assert.equal(missing.status, 401);

    const wrong = await req(srv.baseUrl, '/api/v1/queue', { token: 'wrong-token' });
    assert.equal(wrong.status, 401);
  } finally {
    await srv.close();
    fs.rmSync(tmp.dir, { recursive: true, force: true });
  }
});

test('queues all four legal/self-hosted sources and deduplicates active items', async () => {
  const tmp = makeTempStore();
  const srv = await startTestServer(tmp.file);
  try {
    const inputs = [
      {
        source: 'gutenberg',
        book_id: '1342',
        title: 'Pride and Prejudice',
        author: 'Jane Austen',
        format: 'epub',
      },
      {
        source: 'standard_ebooks',
        book_id: 'jane-austen/pride-and-prejudice',
        title: 'Pride and Prejudice',
        author: 'Jane Austen',
      },
      {
        source: 'internet_archive',
        book_id: 'mobydickorwhale01melv',
        title: 'Moby-Dick',
        author: 'Herman Melville',
        format: 'pdf',
      },
      {
        source: 'opds',
        catalog_id: 'home-calibre',
        book_id: 'urn:uuid:1234-5678',
        acquisition_path: '/get/epub/42/Calibre_Library',
        title: 'My Notes',
        author: 'Me',
      },
    ];

    for (const input of inputs) {
      const res = await req(srv.baseUrl, '/api/v1/queue', { method: 'POST', body: input });
      assert.equal(res.status, 201);
      assert.equal(res.json.deduplicated, false);
      assert.equal(res.json.item.status, 'pending');
      assert.equal(res.json.item.book_id, input.book_id);
    }

    // Duplicate of active Gutenberg entry
    const dup = await req(srv.baseUrl, '/api/v1/queue', { method: 'POST', body: inputs[0] });
    assert.equal(dup.status, 200);
    assert.equal(dup.json.deduplicated, true);

    const list = await req(srv.baseUrl, '/api/v1/queue?device_id=default&status=pending');
    assert.equal(list.status, 200);
    assert.equal(list.json.items.length, 4);
  } finally {
    await srv.close();
    fs.rmSync(tmp.dir, { recursive: true, force: true });
  }
});

test('rejects invalid book IDs, disallowed sources, traversal, and binary payloads', async () => {
  const tmp = makeTempStore();
  const srv = await startTestServer(tmp.file);
  try {
    const badCases = [
      { source: 'unknown_source', book_id: '1', title: 'Bad Source' },
      { source: 'gutenberg', book_id: 'not-numeric', title: 'Bad PG' },
      { source: 'standard_ebooks', book_id: 'badslug', title: 'Bad SE' },
      { source: 'internet_archive', book_id: '../etc/passwd', title: 'Traversal IA' },
      { source: 'opds', book_id: 'id-1', title: 'Missing catalog' },
      {
        source: 'opds',
        catalog_id: 'calibre',
        book_id: 'id-1',
        acquisition_path: '/books/../../secret',
        title: 'Traversal OPDS',
      },
      { source: 'gutenberg', book_id: '1342', title: 'Binary Reject', base64: 'UEsDBAo=' },
      { source: 'gutenberg', book_id: '1342', title: 'File Reject', file: 'abc' },
    ];

    for (const payload of badCases) {
      const res = await req(srv.baseUrl, '/api/v1/queue', { method: 'POST', body: payload });
      assert.equal(res.status, 400, `Expected 400 for ${JSON.stringify(payload)}`);
    }
  } finally {
    await srv.close();
    fs.rmSync(tmp.dir, { recursive: true, force: true });
  }
});

test('handles status transitions, single delete, bulk delete, and catalog sync', async () => {
  const tmp = makeTempStore();
  const srv = await startTestServer(tmp.file);
  try {
    const created1 = await req(srv.baseUrl, '/api/v1/queue', {
      method: 'POST',
      body: { source: 'gutenberg', book_id: '84', title: 'Frankenstein', author: 'Mary Shelley' },
    });
    const id1 = created1.json.item.queue_id;

    const created2 = await req(srv.baseUrl, '/api/v1/queue', {
      method: 'POST',
      body: { source: 'gutenberg', book_id: '11', title: 'Alice', author: 'Lewis Carroll' },
    });
    const id2 = created2.json.item.queue_id;

    // pending -> downloading -> downloaded
    const downloading = await req(srv.baseUrl, `/api/v1/queue/${id1}`, {
      method: 'PATCH',
      body: { status: 'downloading' },
    });
    assert.equal(downloading.status, 200);
    assert.equal(downloading.json.item.status, 'downloading');

    const downloaded = await req(srv.baseUrl, `/api/v1/queue/${id1}`, {
      method: 'PATCH',
      body: { status: 'downloaded', saved_path: '/mnt/us/documents/Kompanion/Frankenstein.epub' },
    });
    assert.equal(downloaded.status, 200);
    assert.equal(downloaded.json.item.saved_path, '/mnt/us/documents/Kompanion/Frankenstein.epub');

    // failed -> pending retry clears error_message
    const failed = await req(srv.baseUrl, `/api/v1/queue/${id2}`, {
      method: 'PATCH',
      body: { status: 'failed', error_message: 'timeout' },
    });
    assert.equal(failed.json.item.error_message, 'timeout');

    const retried = await req(srv.baseUrl, `/api/v1/queue/${id2}`, {
      method: 'PATCH',
      body: { status: 'pending' },
    });
    assert.equal(retried.json.item.status, 'pending');
    assert.equal(retried.json.item.error_message, null);

    // Bulk delete downloaded
    const bulk = await req(srv.baseUrl, '/api/v1/queue?device_id=default&status=downloaded', {
      method: 'DELETE',
    });
    assert.equal(bulk.status, 200);
    assert.equal(bulk.json.deleted_count, 1);

    // Single delete remaining
    const del = await req(srv.baseUrl, `/api/v1/queue/${id2}`, { method: 'DELETE' });
    assert.equal(del.status, 200);
    assert.equal(del.json.deleted, true);

    // OPDS catalogs PUT/GET
    const putCat = await req(srv.baseUrl, '/api/v1/catalogs?device_id=default', {
      method: 'PUT',
      body: {
        catalogs: [
          {
            id: 'home-calibre',
            name: 'Home Calibre',
            base_url: 'http://192.168.1.50:8080/opds',
            username: 'reader',
            password: 'secret',
          },
        ],
      },
    });
    assert.equal(putCat.status, 200);
    assert.equal(putCat.json.catalogs.length, 1);

    const getCat = await req(srv.baseUrl, '/api/v1/catalogs?device_id=default');
    assert.equal(getCat.status, 200);
    assert.equal(getCat.json.catalogs[0].id, 'home-calibre');
  } finally {
    await srv.close();
    fs.rmSync(tmp.dir, { recursive: true, force: true });
  }
});

test('persists queued items and catalogs across server restarts', async () => {
  const tmp = makeTempStore();
  let srv = await startTestServer(tmp.file);
  try {
    await req(srv.baseUrl, '/api/v1/queue', {
      method: 'POST',
      body: { source: 'gutenberg', book_id: '2701', title: 'Moby Dick', author: 'Herman Melville' },
    });
    await req(srv.baseUrl, '/api/v1/catalogs?device_id=kindle-1', {
      method: 'PUT',
      body: [{ id: 'kavita', name: 'Kavita', base_url: 'https://books.example.com/api/opds/abc' }],
    });
  } finally {
    await srv.close();
  }

  srv = await startTestServer(tmp.file);
  try {
    const queue = await req(srv.baseUrl, '/api/v1/queue?device_id=default');
    assert.equal(queue.json.items.length, 1);
    assert.equal(queue.json.items[0].book_id, '2701');

    const catalogs = await req(srv.baseUrl, '/api/v1/catalogs?device_id=kindle-1');
    assert.equal(catalogs.json.catalogs.length, 1);
    assert.equal(catalogs.json.catalogs[0].name, 'Kavita');
  } finally {
    await srv.close();
    fs.rmSync(tmp.dir, { recursive: true, force: true });
  }
});
