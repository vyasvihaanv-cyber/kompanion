import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import {
  RelayStore,
  ALLOWED_STATUSES,
  normalizeDeviceId,
  validateQueueInput,
  validatePatchInput,
  validateCatalogsInput,
} from './store.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const ROOT_DIR = path.resolve(__dirname, '..');
const PUBLIC_DIR = path.join(ROOT_DIR, 'public');
const FIREBASE_CONFIG_PATH = path.join(ROOT_DIR, 'firebase-applet-config.json');

const MAX_BODY_BYTES = 1024 * 1024; // 1 MiB — IDs & metadata only

const MIME_TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
};

function sendJson(res, statusCode, payload) {
  const body = JSON.stringify(payload);
  res.writeHead(statusCode, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(body),
    'Cache-Control': 'no-store',
  });
  res.end(body);
}

function sendFile(res, filePath) {
  if (!fs.existsSync(filePath)) {
    return sendJson(res, 404, { error: 'Not found.' });
  }
  const ext = path.extname(filePath).toLowerCase();
  const content = fs.readFileSync(filePath);
  res.writeHead(200, {
    'Content-Type': MIME_TYPES[ext] || 'application/octet-stream',
    'Content-Length': content.length,
    'Cache-Control': ext === '.html' ? 'no-cache' : 'public, max-age=300',
  });
  res.end(content);
}

function readPublicFirebaseConfig() {
  try {
    if (!fs.existsSync(FIREBASE_CONFIG_PATH)) return null;
    const raw = JSON.parse(fs.readFileSync(FIREBASE_CONFIG_PATH, 'utf8'));
    return {
      apiKey: raw.apiKey,
      authDomain: raw.authDomain,
      projectId: raw.projectId,
      storageBucket: raw.storageBucket,
      messagingSenderId: raw.messagingSenderId,
      appId: raw.appId,
      firestoreDatabaseId: raw.firestoreDatabaseId || 'kompanion-db',
    };
  } catch {
    return null;
  }
}

function readJsonBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    req.on('data', (chunk) => {
      total += chunk.length;
      if (total > MAX_BODY_BYTES) {
        const err = new Error('Request body exceeds 1 MiB limit (Kompanion queues IDs only, not files).');
        err.statusCode = 413;
        reject(err);
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => {
      const raw = Buffer.concat(chunks).toString('utf8').trim();
      if (!raw) {
        resolve({});
        return;
      }
      try {
        resolve(JSON.parse(raw));
      } catch {
        const err = new Error('Invalid JSON body.');
        err.statusCode = 400;
        reject(err);
      }
    });
    req.on('error', reject);
  });
}

export function createRelayServer({
  store,
  verifyBearer,
  dataFile = process.env.DATA_FILE || './data/store.json',
} = {}) {
  const activeStore = store || new RelayStore(dataFile);
  const activeVerifier =
    verifyBearer ||
    (async (token) => {
      if (typeof activeStore.verifyBearer === 'function') {
        return activeStore.verifyBearer(token);
      }
      if (token && token.startsWith('kmp_')) {
        const ownerId = await activeStore.resolveSyncKeyOwner(token);
        if (ownerId) return { ownerId, authType: 'sync_key' };
      }
      return null;
    });

  const server = http.createServer(async (req, res) => {
    try {
      const method = (req.method || 'GET').toUpperCase();
      const parsedUrl = new URL(req.url || '/', 'http://localhost');
      const pathname = parsedUrl.pathname;

      if (method === 'GET' && pathname === '/health') {
        return sendJson(res, 200, {
          ok: true,
          service: 'kompanion-relay',
          version: '1.1.0',
          backend: activeStore.backend || 'file',
        });
      }

      // Static web portal routes
      if (method === 'GET' && pathname === '/') {
        return sendFile(res, path.join(PUBLIC_DIR, 'index.html'));
      }
      if (method === 'GET' && pathname === '/app.js') {
        return sendFile(res, path.join(PUBLIC_DIR, 'app.js'));
      }
      if (method === 'GET' && pathname === '/styles.css') {
        return sendFile(res, path.join(PUBLIC_DIR, 'styles.css'));
      }
      if (method === 'GET' && pathname === '/firebase-config.json') {
        const cfg = readPublicFirebaseConfig();
        if (!cfg) return sendJson(res, 404, { error: 'Firebase config not available.' });
        return sendJson(res, 200, cfg);
      }

      if (!pathname.startsWith('/api/v1/')) {
        return sendJson(res, 404, { error: 'Not found.' });
      }

      const authHeader = req.headers.authorization || '';
      const bearerPrefix = 'Bearer ';
      const providedToken = authHeader.startsWith(bearerPrefix)
        ? authHeader.slice(bearerPrefix.length).trim()
        : '';

      const principal = providedToken ? await activeVerifier(providedToken) : null;
      if (!principal || !principal.ownerId) {
        return sendJson(res, 401, {
          error: 'Unauthorized: sign in with Google or provide a valid Kompanion Sync Key.',
        });
      }

      const { ownerId, authType } = principal;

      // POST /api/v1/sync-keys (Firebase Auth ID token only)
      if (pathname === '/api/v1/sync-keys') {
        if (method === 'POST') {
          if (authType !== 'firebase_id_token') {
            return sendJson(res, 403, {
              error: 'Generating or rotating a Sync Key requires a Google Sign-In session.',
            });
          }
          const body = await readJsonBody(req);
          const issued = await activeStore.createOrRotateSyncKey(ownerId, body?.label || 'default');
          return sendJson(res, 201, issued);
        }
        return sendJson(res, 405, { error: 'Method not allowed.' });
      }

      // /api/v1/queue
      if (pathname === '/api/v1/queue') {
        if (method === 'GET') {
          const deviceRes = normalizeDeviceId(parsedUrl.searchParams.get('device_id'));
          if (deviceRes.error) return sendJson(res, 400, { error: deviceRes.error });

          const rawStatus = parsedUrl.searchParams.get('status');
          const status = rawStatus ? rawStatus.trim().toLowerCase() : null;
          if (status && !ALLOWED_STATUSES.has(status)) {
            return sendJson(res, 400, {
              error: `Invalid status filter. Allowed: ${Array.from(ALLOWED_STATUSES).join(', ')}.`,
            });
          }

          const items = await activeStore.listItems({
            ownerId,
            deviceId: deviceRes.value,
            status,
          });
          return sendJson(res, 200, { items });
        }

        if (method === 'POST') {
          const body = await readJsonBody(req);
          const validated = validateQueueInput(body);
          if (validated.error) return sendJson(res, 400, { error: validated.error });

          const result = await activeStore.enqueue(ownerId, validated.value);
          return sendJson(res, result.deduplicated ? 200 : 201, result);
        }

        if (method === 'DELETE') {
          const deviceRes = normalizeDeviceId(parsedUrl.searchParams.get('device_id'));
          if (deviceRes.error) return sendJson(res, 400, { error: deviceRes.error });

          const rawStatus = parsedUrl.searchParams.get('status');
          const status = rawStatus ? rawStatus.trim().toLowerCase() : null;
          if (status && !ALLOWED_STATUSES.has(status)) {
            return sendJson(res, 400, {
              error: `Invalid status filter. Allowed: ${Array.from(ALLOWED_STATUSES).join(', ')}.`,
            });
          }

          const deletedCount = await activeStore.bulkDelete({
            ownerId,
            deviceId: deviceRes.value,
            status,
          });
          return sendJson(res, 200, { deleted_count: deletedCount });
        }

        return sendJson(res, 405, { error: 'Method not allowed.' });
      }

      // /api/v1/queue/:queue_id
      if (pathname.startsWith('/api/v1/queue/')) {
        const queueId = decodeURIComponent(pathname.slice('/api/v1/queue/'.length));
        if (!queueId || queueId.includes('/')) {
          return sendJson(res, 400, { error: 'Invalid queue_id.' });
        }

        if (method === 'PATCH') {
          const body = await readJsonBody(req);
          const validated = validatePatchInput(body);
          if (validated.error) return sendJson(res, 400, { error: validated.error });

          const updated = await activeStore.updateItem(ownerId, queueId, validated.value);
          if (!updated) return sendJson(res, 404, { error: 'Queue item not found.' });
          return sendJson(res, 200, { item: updated });
        }

        if (method === 'DELETE') {
          const deleted = await activeStore.deleteItem(ownerId, queueId);
          if (!deleted) return sendJson(res, 404, { error: 'Queue item not found.' });
          return sendJson(res, 200, { deleted: true, queue_id: queueId });
        }

        return sendJson(res, 405, { error: 'Method not allowed.' });
      }

      // /api/v1/catalogs
      if (pathname === '/api/v1/catalogs') {
        const deviceRes = normalizeDeviceId(parsedUrl.searchParams.get('device_id'));
        if (deviceRes.error) return sendJson(res, 400, { error: deviceRes.error });

        if (method === 'GET') {
          const catalogs = await activeStore.getCatalogs(ownerId, deviceRes.value);
          return sendJson(res, 200, { catalogs });
        }

        if (method === 'PUT') {
          const body = await readJsonBody(req);
          const validated = validateCatalogsInput(body);
          if (validated.error) return sendJson(res, 400, { error: validated.error });

          const saved = await activeStore.setCatalogs(ownerId, deviceRes.value, validated.value);
          return sendJson(res, 200, { catalogs: saved });
        }

        return sendJson(res, 405, { error: 'Method not allowed.' });
      }

      return sendJson(res, 404, { error: 'Not found.' });
    } catch (err) {
      const code = err?.statusCode || 500;
      if (code >= 500) {
        console.error('[kompanion-relay] Internal error:', err);
      }
      return sendJson(res, code, { error: err?.message || 'Internal server error.' });
    }
  });

  return server;
}

const isDirectRun =
  process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href;

if (isDirectRun) {
  const port = Number.parseInt(process.env.PORT || '8080', 10);
  const host = process.env.HOST || '0.0.0.0';

  let store;
  if (fs.existsSync(FIREBASE_CONFIG_PATH)) {
    const { FirestoreStore } = await import('./firestore-store.js');
    store = new FirestoreStore({ configPath: FIREBASE_CONFIG_PATH });
    console.log(
      `[kompanion-relay] Using Firestore Enterprise (${store.projectId}/${store.databaseId})`
    );
  } else {
    store = new RelayStore(process.env.DATA_FILE || './data/store.json');
    console.log('[kompanion-relay] Using local JSON RelayStore');
  }

  const server = createRelayServer({ store });
  server.listen(port, host, () => {
    console.log(`[kompanion-relay] Listening on http://${host}:${port}`);
  });
}
