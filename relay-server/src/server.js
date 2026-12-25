import http from 'node:http';
import crypto from 'node:crypto';
import { pathToFileURL } from 'node:url';
import {
  RelayStore,
  ALLOWED_STATUSES,
  normalizeDeviceId,
  validateQueueInput,
  validatePatchInput,
  validateCatalogsInput,
} from './store.js';

const DEFAULT_TOKEN = 'changeme-kompanion-token';
const MAX_BODY_BYTES = 1024 * 1024; // 1 MiB — IDs & metadata only

function sendJson(res, statusCode, payload) {
  const body = JSON.stringify(payload);
  res.writeHead(statusCode, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(body),
    'Cache-Control': 'no-store',
  });
  res.end(body);
}

function constantTimeTokenMatch(provided, expected) {
  if (typeof provided !== 'string' || typeof expected !== 'string') return false;
  const a = Buffer.from(provided, 'utf8');
  const b = Buffer.from(expected, 'utf8');
  if (a.length !== b.length) {
    // Perform a dummy compare to avoid short-circuit timing leaks on length mismatch
    crypto.timingSafeEqual(a, a);
    return false;
  }
  return crypto.timingSafeEqual(a, b);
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
  apiToken = process.env.API_TOKEN || DEFAULT_TOKEN,
  dataFile = process.env.DATA_FILE || './data/store.json',
} = {}) {
  const store = new RelayStore(dataFile);

  const server = http.createServer(async (req, res) => {
    try {
      const method = (req.method || 'GET').toUpperCase();
      const parsedUrl = new URL(req.url || '/', 'http://localhost');
      const pathname = parsedUrl.pathname;

      if (method === 'GET' && pathname === '/health') {
        return sendJson(res, 200, {
          ok: true,
          service: 'kompanion-relay',
          version: '1.0.0',
        });
      }

      if (!pathname.startsWith('/api/v1/')) {
        return sendJson(res, 404, { error: 'Not found.' });
      }

      const authHeader = req.headers.authorization || '';
      const bearerPrefix = 'Bearer ';
      const providedToken = authHeader.startsWith(bearerPrefix)
        ? authHeader.slice(bearerPrefix.length).trim()
        : '';

      if (!providedToken || !constantTimeTokenMatch(providedToken, apiToken)) {
        return sendJson(res, 401, { error: 'Unauthorized: invalid or missing Bearer token.' });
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

          const items = store.listItems({ deviceId: deviceRes.value, status });
          return sendJson(res, 200, { items });
        }

        if (method === 'POST') {
          const body = await readJsonBody(req);
          const validated = validateQueueInput(body);
          if (validated.error) return sendJson(res, 400, { error: validated.error });

          const result = store.enqueue(validated.value);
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

          const deletedCount = store.bulkDelete({ deviceId: deviceRes.value, status });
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

          const updated = store.updateItem(queueId, validated.value);
          if (!updated) return sendJson(res, 404, { error: 'Queue item not found.' });
          return sendJson(res, 200, { item: updated });
        }

        if (method === 'DELETE') {
          const deleted = store.deleteItem(queueId);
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
          return sendJson(res, 200, { catalogs: store.getCatalogs(deviceRes.value) });
        }

        if (method === 'PUT') {
          const body = await readJsonBody(req);
          const validated = validateCatalogsInput(body);
          if (validated.error) return sendJson(res, 400, { error: validated.error });

          const saved = store.setCatalogs(deviceRes.value, validated.value);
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
  const port = Number.parseInt(process.env.PORT || '8787', 10);
  const host = process.env.HOST || '0.0.0.0';
  const apiToken = process.env.API_TOKEN || DEFAULT_TOKEN;
  const dataFile = process.env.DATA_FILE || './data/store.json';

  if (apiToken === DEFAULT_TOKEN) {
    console.warn(
      '[kompanion-relay] WARNING: Using default API_TOKEN ("changeme-kompanion-token"). Set API_TOKEN in production!'
    );
  }

  const server = createRelayServer({ apiToken, dataFile });
  server.listen(port, host, () => {
    console.log(`[kompanion-relay] Listening on http://${host}:${port} (data: ${dataFile})`);
  });
}
