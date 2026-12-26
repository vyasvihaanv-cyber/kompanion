import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import {
  RelayStore,
  ALLOWED_STATUSES,
  normalizeDeviceId,
  isValidPairCodeFormat,
  validateQueueInput,
  validatePatchInput,
  validateCatalogsInput,
} from './store.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const ROOT_DIR = path.resolve(__dirname, '..');
const PUBLIC_DIR = path.join(ROOT_DIR, 'public');
const FIREBASE_CONFIG_PATH = path.join(ROOT_DIR, 'firebase-applet-config.json');

const MAX_BODY_BYTES = 1024 * 1024; // 1 MiB — IDs & metadata only
const PAIR_RATE_WINDOW_MS = 10 * 60 * 1000;
const PAIR_MAX_FAILURES = 10;

const MIME_TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
};

const SKIP_PROXY_RESPONSE_HEADERS = new Set([
  'content-encoding',
  'content-length',
  'transfer-encoding',
  'connection',
]);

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

function readRawBody(req) {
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
    req.on('end', () => resolve(Buffer.concat(chunks)));
    req.on('error', reject);
  });
}

async function readJsonBody(req) {
  const buf = await readRawBody(req);
  const raw = buf.toString('utf8').trim();
  if (!raw) return {};
  try {
    return JSON.parse(raw);
  } catch {
    const err = new Error('Invalid JSON body.');
    err.statusCode = 400;
    throw err;
  }
}

function readPublicFirebaseConfig(req) {
  try {
    if (!fs.existsSync(FIREBASE_CONFIG_PATH)) return null;
    const raw = JSON.parse(fs.readFileSync(FIREBASE_CONFIG_PATH, 'utf8'));
    const proto = String(req?.headers?.['x-forwarded-proto'] || '').split(',')[0].trim().toLowerCase();
    const host = String(req?.headers?.host || '').trim();
    const isLocalHost = /^localhost(?::|$)|^127\.0\.0\.1(?::|$)/i.test(host);
    const useCustomAuthDomain = proto === 'https' && host && !isLocalHost;

    return {
      apiKey: raw.apiKey,
      authDomain: useCustomAuthDomain ? host : raw.authDomain,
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

function readFirebaseHostingHost() {
  try {
    if (!fs.existsSync(FIREBASE_CONFIG_PATH)) return null;
    const raw = JSON.parse(fs.readFileSync(FIREBASE_CONFIG_PATH, 'utf8'));
    return raw.authDomain || null;
  } catch {
    return null;
  }
}

async function proxyFirebaseAuth(req, res, hostingHost) {
  if (!hostingHost) {
    return sendJson(res, 502, { error: 'Firebase Hosting auth domain not configured.' });
  }
  const targetUrl = `https://${hostingHost}${req.url}`;
  const fwdHeaders = {};
  for (const name of ['accept', 'accept-language', 'content-type', 'cookie', 'user-agent']) {
    if (req.headers[name]) {
      fwdHeaders[name] = req.headers[name];
    }
  }
  const method = (req.method || 'GET').toUpperCase();
  const body = method === 'GET' || method === 'HEAD' ? undefined : await readRawBody(req);

  const upstream = await fetch(targetUrl, {
    method,
    headers: fwdHeaders,
    body,
    redirect: 'manual',
  });

  const outHeaders = {};
  upstream.headers.forEach((value, key) => {
    if (SKIP_PROXY_RESPONSE_HEADERS.has(key.toLowerCase())) return;
    if (key.toLowerCase() === 'set-cookie') return;
    outHeaders[key] = value;
  });
  const setCookies = typeof upstream.headers.getSetCookie === 'function'
    ? upstream.headers.getSetCookie()
    : [];
  if (setCookies.length > 0) {
    outHeaders['set-cookie'] = setCookies;
  }

  const respBuf = Buffer.from(await upstream.arrayBuffer());
  outHeaders['content-length'] = String(respBuf.length);
  res.writeHead(upstream.status, outHeaders);
  res.end(respBuf);
}

function getClientIp(req) {
  const fwd = String(req.headers['x-forwarded-for'] || '').split(',')[0].trim();
  return fwd || req.socket?.remoteAddress || 'unknown';
}

export function createRelayServer({
  store,
  verifyBearer,
  dataFile = process.env.DATA_FILE || './data/store.json',
} = {}) {
  const activeStore = store || new RelayStore(dataFile);
  const firebaseHostingHost = readFirebaseHostingHost();
  const pairFailuresByIp = new Map();

  const isRateLimited = (ip) => {
    const now = Date.now();
    const rec = pairFailuresByIp.get(ip);
    if (!rec || now > rec.resetAt) return false;
    return rec.count >= PAIR_MAX_FAILURES;
  };

  const recordPairFailure = (ip) => {
    const now = Date.now();
    const rec = pairFailuresByIp.get(ip);
    if (!rec || now > rec.resetAt) {
      pairFailuresByIp.set(ip, { count: 1, resetAt: now + PAIR_RATE_WINDOW_MS });
    } else {
      rec.count += 1;
    }
  };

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
          version: '1.4.0',
          backend: activeStore.backend || 'file',
        });
      }

      // Reverse-proxy Firebase Auth handler assets so Google Sign-In stays on Kompanion's host
      if (pathname.startsWith('/__/auth/') || pathname.startsWith('/__/firebase/')) {
        return await proxyFirebaseAuth(req, res, firebaseHostingHost);
      }

      // Static web portal & PWA routes
      if (method === 'GET' && pathname === '/') {
        return sendFile(res, path.join(PUBLIC_DIR, 'index.html'));
      }
      if (method === 'GET' && pathname === '/app.js') {
        return sendFile(res, path.join(PUBLIC_DIR, 'app.js'));
      }
      if (method === 'GET' && pathname === '/styles.css') {
        return sendFile(res, path.join(PUBLIC_DIR, 'styles.css'));
      }
      if (method === 'GET' && pathname === '/manifest.json') {
        return sendFile(res, path.join(PUBLIC_DIR, 'manifest.json'));
      }
      if (method === 'GET' && pathname === '/icon.svg') {
        return sendFile(res, path.join(PUBLIC_DIR, 'icon.svg'));
      }
      if (method === 'GET' && pathname === '/firebase-config.json') {
        const cfg = readPublicFirebaseConfig(req);
        if (!cfg) return sendJson(res, 404, { error: 'Firebase config not available.' });
        return sendJson(res, 200, cfg);
      }

      if (!pathname.startsWith('/api/v1/')) {
        return sendJson(res, 404, { error: 'Not found.' });
      }

      // Unauthenticated, rate-limited 6-digit pair code claim
      if (pathname === '/api/v1/pair/claim') {
        if (method !== 'POST') {
          return sendJson(res, 405, { error: 'Method not allowed.' });
        }
        const ip = getClientIp(req);
        if (isRateLimited(ip)) {
          return sendJson(res, 429, { error: 'Too many failed pairing attempts. Please try again later.' });
        }
        const body = await readJsonBody(req);
        const code = typeof body?.code === 'string' ? body.code : String(body?.code || '');
        if (!isValidPairCodeFormat(code)) {
          recordPairFailure(ip);
          return sendJson(res, 400, { error: 'Pairing code must be 6 digits.' });
        }
        const deviceLabel = typeof body?.device_label === 'string' && body.device_label.trim()
          ? body.device_label.trim().slice(0, 64)
          : 'device';
        const claimed = await activeStore.claimPairCode(code, deviceLabel);
        if (!claimed) {
          recordPairFailure(ip);
          return sendJson(res, 400, { error: 'Invalid, expired, or already-used pairing code.' });
        }
        return sendJson(res, 200, claimed);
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

      // POST /api/v1/pair/code (Firebase ID token OR linked kmp_ Sync Key)
      if (pathname === '/api/v1/pair/code') {
        if (method !== 'POST') {
          return sendJson(res, 405, { error: 'Method not allowed.' });
        }
        const body = await readJsonBody(req);
        const deviceRes = normalizeDeviceId(body?.device_id);
        if (deviceRes.error) return sendJson(res, 400, { error: deviceRes.error });

        const created = await activeStore.createPairCode(ownerId, deviceRes.value, 600);
        return sendJson(res, 201, created);
      }

      // /api/v1/sync-keys (Firebase Auth ID token only)
      if (pathname === '/api/v1/sync-keys') {
        if (authType !== 'firebase_id_token') {
          return sendJson(res, 403, {
            error: 'Managing Sync Keys directly requires a Google Sign-In session.',
          });
        }
        if (method === 'POST') {
          const body = await readJsonBody(req);
          const issued = await activeStore.createOrRotateSyncKey(ownerId, body?.label || 'default', {
            rotate: Boolean(body?.rotate),
          });
          return sendJson(res, 201, issued);
        }
        if (method === 'DELETE') {
          const revokedCount = await activeStore.revokeAllSyncKeys(ownerId);
          return sendJson(res, 200, { revoked_count: revokedCount });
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
