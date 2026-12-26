import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';

export const ALLOWED_SOURCES = new Set([
  'gutenberg',
  'standard_ebooks',
  'internet_archive',
  'wikisource',
  'oapen',
  'url',
  'opds',
]);

export const ALLOWED_FORMATS = new Set(['epub', 'pdf']);

export const ALLOWED_STATUSES = new Set([
  'pending',
  'downloading',
  'downloaded',
  'failed',
]);

const FORBIDDEN_BINARY_FIELDS = ['file', 'content', 'data', 'base64', 'bytes', 'blob', 'epub', 'pdf'];

const GUTENBERG_ID_RE = /^\d+$/;
const STANDARD_EBOOKS_ID_RE = /^[a-z0-9-]+(\/[a-z0-9-]+)+$/;
const INTERNET_ARCHIVE_ID_RE = /^[A-Za-z0-9._-]+$/;
// Wikisource: "<lang>:<Page_title>", e.g. "en:Pride_and_Prejudice_(1817)"
const WIKISOURCE_ID_RE = /^[a-z][a-z-]{1,11}:[^\s#<>[\]{}|]+$/;
// OAPEN: DSpace bitstream UUID of the open-access PDF/EPUB file
const OAPEN_ID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const CONTROL_CHAR_RE = /[\x00-\x1f\x7f]/;
// Direct download links: plain http(s) URLs only, no embedded credentials.
export const MAX_URL_BOOK_ID = 2048;

// Must stay in sync with the book_id regex in firestore.rules.
const RULES_URL_RE = /^https?:\/\/[^\s/@]+(\/[^\s]*)?$/;

// Returns the normalized URL string, or null if the link is not acceptable.
export function validateDirectUrl(raw) {
  if (typeof raw !== 'string' || !raw || raw.length > MAX_URL_BOOK_ID || /\s/.test(raw) || CONTROL_CHAR_RE.test(raw)) {
    return null;
  }
  let parsed;
  try {
    parsed = new URL(raw);
  } catch {
    return null;
  }
  if (parsed.protocol !== 'https:' && parsed.protocol !== 'http:') return null;
  if (!parsed.hostname || parsed.username || parsed.password) return null;
  const href = parsed.href;
  if (href.length > MAX_URL_BOOK_ID || /\s/.test(href) || CONTROL_CHAR_RE.test(href) || !RULES_URL_RE.test(href)) {
    return null;
  }
  return href;
}
const DEVICE_ID_RE = /^[A-Za-z0-9._-]{1,64}$/;
const PAIR_CODE_RE = /^\d{6}$/;

export function hashSyncKey(rawKey) {
  return crypto.createHash('sha256').update(String(rawKey)).digest('hex');
}

export function generateSyncKey() {
  return `kmp_${crypto.randomBytes(16).toString('hex')}`;
}

export function generatePairCode() {
  return String(crypto.randomInt(100000, 1000000));
}

export function normalizePairCode(raw) {
  return String(raw || '').replace(/[\s-]+/g, '').trim();
}

export function hashPairCode(code) {
  const normalized = normalizePairCode(code);
  return crypto.createHash('sha256').update(`pair:${normalized}`).digest('hex');
}

export function isValidPairCodeFormat(raw) {
  return PAIR_CODE_RE.test(normalizePairCode(raw));
}

export function normalizeDeviceId(raw) {
  const value = typeof raw === 'string' && raw.trim() ? raw.trim() : 'default';
  if (!DEVICE_ID_RE.test(value)) {
    return { error: 'device_id must match /^[A-Za-z0-9._-]{1,64}$/' };
  }
  return { value };
}

function hasDotDotSegment(rawPath) {
  let decoded = rawPath;
  try {
    decoded = decodeURIComponent(rawPath);
  } catch {
    return true;
  }
  const segments = decoded.split(/[\\/]/);
  return segments.some((seg) => seg === '..');
}

export function validateQueueInput(body) {
  if (!body || typeof body !== 'object' || Array.isArray(body)) {
    return { error: 'Request body must be a JSON object.' };
  }

  for (const field of FORBIDDEN_BINARY_FIELDS) {
    if (Object.prototype.hasOwnProperty.call(body, field) && body[field] !== undefined && body[field] !== null) {
      return { error: `ID-only queue rejects binary/content field "${field}".` };
    }
  }

  const deviceRes = normalizeDeviceId(body.device_id);
  if (deviceRes.error) return { error: deviceRes.error };

  const source = typeof body.source === 'string' ? body.source.trim() : '';
  if (!ALLOWED_SOURCES.has(source)) {
    return { error: `Unsupported source "${source}". Allowed: ${Array.from(ALLOWED_SOURCES).join(', ')}.` };
  }

  let bookId = typeof body.book_id === 'string' ? body.book_id.trim() : '';
  if (source === 'url') {
    const normalized = validateDirectUrl(bookId);
    if (!normalized) {
      return { error: `Direct link must be an http(s) URL up to ${MAX_URL_BOOK_ID} characters without spaces or credentials.` };
    }
    bookId = normalized;
  } else {
    if (!bookId || bookId.length > 256) {
      return { error: 'book_id must be a non-empty string up to 256 characters.' };
    }
    if (CONTROL_CHAR_RE.test(bookId) || hasDotDotSegment(bookId)) {
      return { error: 'book_id contains invalid characters or path traversal.' };
    }
  }

  if (source === 'gutenberg' && !GUTENBERG_ID_RE.test(bookId)) {
    return { error: 'Project Gutenberg book_id must be numeric.' };
  }
  if (source === 'standard_ebooks' && !STANDARD_EBOOKS_ID_RE.test(bookId)) {
    return { error: 'Standard Ebooks book_id must be a slug like "author/title".' };
  }
  if (source === 'internet_archive' && !INTERNET_ARCHIVE_ID_RE.test(bookId)) {
    return { error: 'Internet Archive book_id may only contain letters, digits, dots, underscores, and hyphens.' };
  }
  if (source === 'wikisource' && !WIKISOURCE_ID_RE.test(bookId)) {
    return { error: 'Wikisource book_id must look like "en:Page_title".' };
  }
  if (source === 'oapen' && !OAPEN_ID_RE.test(bookId)) {
    return { error: 'OAPEN book_id must be a lowercase bitstream UUID.' };
  }

  const title = typeof body.title === 'string' ? body.title.trim() : '';
  if (!title || title.length > 300) {
    return { error: 'title must be a non-empty string up to 300 characters.' };
  }

  const author = typeof body.author === 'string' ? body.author.trim().slice(0, 300) : '';
  const coverUrl = typeof body.cover_url === 'string' ? body.cover_url.trim().slice(0, 1024) : '';
  if (coverUrl && !/^https?:\/\//i.test(coverUrl)) {
    return { error: 'cover_url must start with http:// or https://.' };
  }

  const format = typeof body.format === 'string' && body.format.trim() ? body.format.trim().toLowerCase() : 'epub';
  if (!ALLOWED_FORMATS.has(format)) {
    return { error: `format must be one of: ${Array.from(ALLOWED_FORMATS).join(', ')}.` };
  }

  let catalogId = null;
  let acquisitionPath = null;

  if (source === 'opds') {
    catalogId = typeof body.catalog_id === 'string' ? body.catalog_id.trim() : '';
    if (!catalogId || catalogId.length > 128 || CONTROL_CHAR_RE.test(catalogId)) {
      return { error: 'opds source requires a valid catalog_id.' };
    }
    if (body.acquisition_path !== undefined && body.acquisition_path !== null && String(body.acquisition_path).trim() !== '') {
      const acq = String(body.acquisition_path).trim();
      if (acq.length > 1024 || CONTROL_CHAR_RE.test(acq) || hasDotDotSegment(acq)) {
        return { error: 'acquisition_path is invalid or contains path traversal.' };
      }
      acquisitionPath = acq;
    }
  }

  return {
    value: {
      device_id: deviceRes.value,
      source,
      book_id: bookId,
      title,
      author,
      format,
      cover_url: coverUrl || null,
      catalog_id: catalogId,
      acquisition_path: acquisitionPath,
    },
  };
}

export function validatePatchInput(body) {
  if (!body || typeof body !== 'object' || Array.isArray(body)) {
    return { error: 'Request body must be a JSON object.' };
  }
  const patch = {};
  if (body.status !== undefined) {
    const status = typeof body.status === 'string' ? body.status.trim().toLowerCase() : '';
    if (!ALLOWED_STATUSES.has(status)) {
      return { error: `status must be one of: ${Array.from(ALLOWED_STATUSES).join(', ')}.` };
    }
    patch.status = status;
  }
  if (body.saved_path !== undefined) {
    if (body.saved_path === null) {
      patch.saved_path = null;
    } else if (typeof body.saved_path === 'string' && body.saved_path.length <= 1024 && !CONTROL_CHAR_RE.test(body.saved_path)) {
      patch.saved_path = body.saved_path.trim() || null;
    } else {
      return { error: 'saved_path must be a string up to 1024 characters or null.' };
    }
  }
  if (body.error_message !== undefined) {
    if (body.error_message === null) {
      patch.error_message = null;
    } else if (typeof body.error_message === 'string' && body.error_message.length <= 1024) {
      patch.error_message = body.error_message.trim() || null;
    } else {
      return { error: 'error_message must be a string up to 1024 characters or null.' };
    }
  }
  if (Object.keys(patch).length === 0) {
    return { error: 'No valid fields provided to update.' };
  }
  return { value: patch };
}

export function validateCatalogsInput(body) {
  const list = Array.isArray(body) ? body : body?.catalogs;
  if (!Array.isArray(list)) {
    return { error: 'Request body must be a JSON array or { catalogs: [...] }.' };
  }
  if (list.length > 50) {
    return { error: 'A maximum of 50 OPDS catalogs per device is allowed.' };
  }

  const seenIds = new Set();
  const normalized = [];
  for (let i = 0; i < list.length; i++) {
    const raw = list[i];
    if (!raw || typeof raw !== 'object' || Array.isArray(raw)) {
      return { error: `catalogs[${i}] must be an object.` };
    }
    const id = typeof raw.id === 'string' ? raw.id.trim() : '';
    const name = typeof raw.name === 'string' ? raw.name.trim() : '';
    const baseUrl = typeof raw.base_url === 'string' ? raw.base_url.trim() : '';
    const searchUrl = typeof raw.search_url === 'string' ? raw.search_url.trim() : '';
    const username = typeof raw.username === 'string' ? raw.username : '';
    const password = typeof raw.password === 'string' ? raw.password : '';

    if (!id || id.length > 128 || CONTROL_CHAR_RE.test(id)) {
      return { error: `catalogs[${i}].id must be a non-empty string up to 128 characters.` };
    }
    if (seenIds.has(id)) {
      return { error: `Duplicate catalog id "${id}".` };
    }
    seenIds.add(id);

    if (!name || name.length > 128) {
      return { error: `catalogs[${i}].name must be a non-empty string up to 128 characters.` };
    }
    if (!/^https?:\/\/.+/i.test(baseUrl) || baseUrl.length > 1024) {
      return { error: `catalogs[${i}].base_url must start with http:// or https://.` };
    }
    if (searchUrl && (!/^https?:\/\/.+/i.test(searchUrl) || searchUrl.length > 1024)) {
      return { error: `catalogs[${i}].search_url must start with http:// or https://.` };
    }

    normalized.push({
      id,
      name,
      base_url: baseUrl,
      search_url: searchUrl || null,
      username: username || null,
      password: password || null,
    });
  }
  return { value: normalized };
}

export class RelayStore {
  constructor(dataFile) {
    this.backend = 'file';
    this.dataFile = path.resolve(dataFile || './data/store.json');
    this.state = { items: [], catalogsByOwner: {}, syncKeys: {}, pairCodes: {} };
    this._load();
  }

  _load() {
    try {
      if (fs.existsSync(this.dataFile)) {
        const raw = fs.readFileSync(this.dataFile, 'utf8');
        const parsed = JSON.parse(raw);
        this.state = {
          items: Array.isArray(parsed.items) ? parsed.items : [],
          catalogsByOwner:
            parsed.catalogsByOwner && typeof parsed.catalogsByOwner === 'object'
              ? parsed.catalogsByOwner
              : {},
          syncKeys:
            parsed.syncKeys && typeof parsed.syncKeys === 'object'
              ? parsed.syncKeys
              : {},
          pairCodes:
            parsed.pairCodes && typeof parsed.pairCodes === 'object'
              ? parsed.pairCodes
              : {},
        };
      }
    } catch (err) {
      console.warn(`[kompanion-relay] Failed to load ${this.dataFile}, starting empty:`, err.message);
      this.state = { items: [], catalogsByOwner: {}, syncKeys: {}, pairCodes: {} };
    }
  }

  _persist() {
    const dir = path.dirname(this.dataFile);
    fs.mkdirSync(dir, { recursive: true });
    const tmpPath = `${this.dataFile}.${process.pid}.${crypto.randomBytes(4).toString('hex')}.tmp`;
    fs.writeFileSync(tmpPath, JSON.stringify(this.state, null, 2), 'utf8');
    fs.renameSync(tmpPath, this.dataFile);
  }

  _catalogKey(ownerId, deviceId) {
    return `${ownerId}::${deviceId}`;
  }

  async listItems({ ownerId = 'default-owner', deviceId = 'default', status = null } = {}) {
    return this.state.items
      .filter((item) => {
        if ((item.ownerId || 'default-owner') !== ownerId) return false;
        if (item.device_id !== deviceId) return false;
        if (status && item.status !== status) return false;
        return true;
      })
      .sort((a, b) => {
        const cmp = (b.created_at || '').localeCompare(a.created_at || '');
        if (cmp !== 0) return cmp;
        return (b.seq || 0) - (a.seq || 0);
      });
  }

  async enqueue(ownerId, input) {
    const existing = this.state.items.find(
      (item) =>
        (item.ownerId || 'default-owner') === ownerId &&
        (item.status === 'pending' || item.status === 'downloading') &&
        item.device_id === input.device_id &&
        item.source === input.source &&
        item.book_id === input.book_id &&
        item.format === input.format &&
        (item.catalog_id || null) === (input.catalog_id || null)
    );

    if (existing) {
      return { item: existing, deduplicated: true };
    }

    const now = new Date().toISOString();
    const maxSeq = this.state.items.reduce((acc, it) => Math.max(acc, it.seq || 0), 0);
    const item = {
      queue_id: crypto.randomUUID(),
      ownerId,
      seq: maxSeq + 1,
      device_id: input.device_id,
      source: input.source,
      book_id: input.book_id,
      title: input.title,
      author: input.author,
      format: input.format,
      cover_url: input.cover_url,
      catalog_id: input.catalog_id,
      acquisition_path: input.acquisition_path,
      status: 'pending',
      saved_path: null,
      error_message: null,
      created_at: now,
      updated_at: now,
    };

    this.state.items.push(item);
    this._persist();
    return { item, deduplicated: false };
  }

  async updateItem(ownerId, queueId, patch) {
    const idx = this.state.items.findIndex(
      (item) => item.queue_id === queueId && (item.ownerId || 'default-owner') === ownerId
    );
    if (idx === -1) return null;

    const current = this.state.items[idx];
    const updated = {
      ...current,
      ...patch,
      updated_at: new Date().toISOString(),
    };
    if (patch.status === 'pending' && patch.error_message === undefined) {
      updated.error_message = null;
    }
    this.state.items[idx] = updated;
    this._persist();
    return updated;
  }

  async deleteItem(ownerId, queueId) {
    const idx = this.state.items.findIndex(
      (item) => item.queue_id === queueId && (item.ownerId || 'default-owner') === ownerId
    );
    if (idx === -1) return false;
    this.state.items.splice(idx, 1);
    this._persist();
    return true;
  }

  async bulkDelete({ ownerId = 'default-owner', deviceId = 'default', status = null } = {}) {
    const before = this.state.items.length;
    this.state.items = this.state.items.filter((item) => {
      if ((item.ownerId || 'default-owner') !== ownerId) return true;
      if (item.device_id !== deviceId) return true;
      if (status && item.status !== status) return true;
      return false;
    });
    const deletedCount = before - this.state.items.length;
    if (deletedCount > 0) {
      this._persist();
    }
    return deletedCount;
  }

  async getCatalogs(ownerId = 'default-owner', deviceId = 'default') {
    const list = this.state.catalogsByOwner[this._catalogKey(ownerId, deviceId)];
    return Array.isArray(list) ? list : [];
  }

  async setCatalogs(ownerId = 'default-owner', deviceId = 'default', catalogs = []) {
    this.state.catalogsByOwner[this._catalogKey(ownerId, deviceId)] = catalogs;
    this._persist();
    return catalogs;
  }

  async issueDeviceSyncKey(ownerId, label = 'default') {
    const syncKey = generateSyncKey();
    const createdAt = new Date().toISOString();
    this.state.syncKeys[hashSyncKey(syncKey)] = {
      ownerId,
      label: String(label || 'default').slice(0, 64),
      created_at: createdAt,
    };
    this._persist();
    return { sync_key: syncKey, created_at: createdAt };
  }

  async createOrRotateSyncKey(ownerId, label = 'default', { rotate = false } = {}) {
    if (rotate) {
      for (const [keyHash, rec] of Object.entries(this.state.syncKeys)) {
        if (rec.ownerId === ownerId) {
          delete this.state.syncKeys[keyHash];
        }
      }
    }
    return this.issueDeviceSyncKey(ownerId, label);
  }

  async revokeAllSyncKeys(ownerId) {
    let count = 0;
    for (const [keyHash, rec] of Object.entries(this.state.syncKeys)) {
      if (rec.ownerId === ownerId) {
        delete this.state.syncKeys[keyHash];
        count += 1;
      }
    }
    if (count > 0) {
      this._persist();
    }
    return count;
  }

  async resolveSyncKeyOwner(rawKey) {
    if (typeof rawKey !== 'string' || !rawKey.startsWith('kmp_')) return null;
    const rec = this.state.syncKeys[hashSyncKey(rawKey)];
    return rec ? rec.ownerId : null;
  }

  async createPairCode(ownerId, deviceId = 'default', ttlSeconds = 600) {
    const nowMs = Date.now();
    // Prune expired codes lazily
    for (const [k, v] of Object.entries(this.state.pairCodes)) {
      if (nowMs > Date.parse(v.expires_at)) {
        delete this.state.pairCodes[k];
      }
    }

    let code = generatePairCode();
    let codeHash = hashPairCode(code);
    for (let i = 0; i < 5 && this.state.pairCodes[codeHash]; i++) {
      code = generatePairCode();
      codeHash = hashPairCode(code);
    }

    const createdAt = new Date(nowMs).toISOString();
    const expiresAt = new Date(nowMs + ttlSeconds * 1000).toISOString();
    this.state.pairCodes[codeHash] = {
      ownerId,
      device_id: deviceId,
      created_at: createdAt,
      expires_at: expiresAt,
    };
    this._persist();
    return {
      code,
      device_id: deviceId,
      created_at: createdAt,
      expires_at: expiresAt,
      ttl_seconds: ttlSeconds,
    };
  }

  async claimPairCode(rawCode, deviceLabel = 'device') {
    const normalized = normalizePairCode(rawCode);
    if (!PAIR_CODE_RE.test(normalized)) return null;
    const codeHash = hashPairCode(normalized);
    const rec = this.state.pairCodes[codeHash];
    if (!rec) return null;

    delete this.state.pairCodes[codeHash];
    this._persist();

    if (Date.now() > Date.parse(rec.expires_at)) {
      return null;
    }

    const issued = await this.issueDeviceSyncKey(rec.ownerId, deviceLabel);
    return {
      sync_key: issued.sync_key,
      device_id: rec.device_id || 'default',
      created_at: issued.created_at,
    };
  }
}
