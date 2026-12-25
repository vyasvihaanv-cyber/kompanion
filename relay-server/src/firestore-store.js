import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { initializeApp, getApps } from 'firebase-admin/app';
import { getAuth } from 'firebase-admin/auth';
import { getFirestore } from 'firebase-admin/firestore';
import {
  generatePairCode,
  generateSyncKey,
  hashPairCode,
  hashSyncKey,
  isValidPairCodeFormat,
  normalizePairCode,
} from './store.js';

function loadFirebaseConfig(configPath) {
  try {
    if (fs.existsSync(configPath)) {
      return JSON.parse(fs.readFileSync(configPath, 'utf8'));
    }
  } catch (err) {
    console.warn('[kompanion-relay] Failed to read firebase-applet-config.json:', err.message);
  }
  return {};
}

function serializeQueueDoc(data) {
  if (!data) return null;
  return {
    queue_id: data.queue_id,
    ownerId: data.ownerId,
    device_id: data.device_id || 'default',
    source: data.source,
    book_id: data.book_id,
    title: data.title,
    author: data.author || '',
    format: data.format || 'epub',
    cover_url: data.cover_url || null,
    catalog_id: data.catalog_id || null,
    acquisition_path: data.acquisition_path || null,
    status: data.status || 'pending',
    saved_path: data.saved_path || null,
    error_message: data.error_message || null,
    created_at: data.created_at || '',
    updated_at: data.updated_at || '',
  };
}

function serializeCatalogDoc(data) {
  return {
    id: data.id,
    name: data.name,
    base_url: data.base_url,
    search_url: data.search_url || null,
    username: data.username || null,
    password: data.password || null,
  };
}

function makeCatalogDocId(ownerId, deviceId, catalogId) {
  const hash = crypto
    .createHash('sha256')
    .update(`${ownerId}::${deviceId}::${catalogId}`)
    .digest('hex')
    .slice(0, 32);
  return `cat_${hash}`;
}

export class FirestoreStore {
  constructor({ configPath = path.resolve('./firebase-applet-config.json') } = {}) {
    this.backend = 'firestore';
    const fileCfg = loadFirebaseConfig(configPath);
    this.projectId = fileCfg.projectId || process.env.GOOGLE_CLOUD_PROJECT || 'manifest-yarn-j4flp';
    this.databaseId = fileCfg.firestoreDatabaseId || process.env.FIRESTORE_DATABASE_ID || 'kompanion-db';

    this.app = getApps().length > 0 ? getApps()[0] : initializeApp({ projectId: this.projectId });
    this.db = getFirestore(this.app, this.databaseId);
    this.auth = getAuth(this.app);

    this.queueCol = this.db.collection('queue_items');
    this.catalogsCol = this.db.collection('opds_catalogs');
    this.syncKeysCol = this.db.collection('sync_keys');
    this.pairCodesCol = this.db.collection('pair_codes');
  }

  async verifyBearer(token) {
    if (!token || typeof token !== 'string') return null;
    if (token.startsWith('kmp_')) {
      const ownerId = await this.resolveSyncKeyOwner(token);
      if (!ownerId) return null;
      return { ownerId, authType: 'sync_key' };
    }
    try {
      const decoded = await this.auth.verifyIdToken(token);
      if (!decoded?.uid) return null;
      return { ownerId: decoded.uid, authType: 'firebase_id_token' };
    } catch {
      return null;
    }
  }

  async listItems({ ownerId, deviceId = 'default', status = null } = {}) {
    const snap = await this.queueCol.where('ownerId', '==', ownerId).get();
    const items = [];
    snap.forEach((doc) => {
      const d = doc.data();
      if (d.device_id !== deviceId) return;
      if (status && d.status !== status) return;
      items.push(serializeQueueDoc(d));
    });
    items.sort((a, b) => (b.created_at || '').localeCompare(a.created_at || ''));
    return items;
  }

  async enqueue(ownerId, input) {
    const snap = await this.queueCol.where('ownerId', '==', ownerId).get();
    let existing = null;
    snap.forEach((doc) => {
      if (existing) return;
      const d = doc.data();
      if (
        (d.status === 'pending' || d.status === 'downloading') &&
        d.device_id === input.device_id &&
        d.source === input.source &&
        d.book_id === input.book_id &&
        d.format === input.format &&
        (d.catalog_id || null) === (input.catalog_id || null)
      ) {
        existing = serializeQueueDoc(d);
      }
    });

    if (existing) {
      return { item: existing, deduplicated: true };
    }

    const now = new Date().toISOString();
    const queueId = crypto.randomUUID();
    const docData = {
      queue_id: queueId,
      ownerId,
      device_id: input.device_id,
      source: input.source,
      book_id: input.book_id,
      title: input.title,
      author: input.author || '',
      format: input.format || 'epub',
      cover_url: input.cover_url || '',
      catalog_id: input.catalog_id || '',
      acquisition_path: input.acquisition_path || '',
      status: 'pending',
      saved_path: '',
      error_message: '',
      created_at: now,
      updated_at: now,
    };

    await this.queueCol.doc(queueId).set(docData);
    return { item: serializeQueueDoc(docData), deduplicated: false };
  }

  async updateItem(ownerId, queueId, patch) {
    const ref = this.queueCol.doc(queueId);
    const snap = await ref.get();
    if (!snap.exists) return null;
    const current = snap.data();
    if (current.ownerId !== ownerId) return null;

    const update = {
      updated_at: new Date().toISOString(),
    };
    if (patch.status !== undefined) update.status = patch.status;
    if (patch.saved_path !== undefined) update.saved_path = patch.saved_path || '';
    if (patch.error_message !== undefined) {
      update.error_message = patch.error_message || '';
    } else if (patch.status === 'pending') {
      update.error_message = '';
    }

    await ref.update(update);
    return serializeQueueDoc({ ...current, ...update });
  }

  async deleteItem(ownerId, queueId) {
    const ref = this.queueCol.doc(queueId);
    const snap = await ref.get();
    if (!snap.exists) return false;
    if (snap.data().ownerId !== ownerId) return false;
    await ref.delete();
    return true;
  }

  async bulkDelete({ ownerId, deviceId = 'default', status = null } = {}) {
    const snap = await this.queueCol.where('ownerId', '==', ownerId).get();
    const batch = this.db.batch();
    let count = 0;
    snap.forEach((doc) => {
      const d = doc.data();
      if (d.device_id !== deviceId) return;
      if (status && d.status !== status) return;
      batch.delete(doc.ref);
      count += 1;
    });
    if (count > 0) {
      await batch.commit();
    }
    return count;
  }

  async getCatalogs(ownerId, deviceId = 'default') {
    const snap = await this.catalogsCol.where('ownerId', '==', ownerId).get();
    const out = [];
    snap.forEach((doc) => {
      const d = doc.data();
      if (d.device_id === deviceId) {
        out.push(serializeCatalogDoc(d));
      }
    });
    out.sort((a, b) => a.name.localeCompare(b.name));
    return out;
  }

  async setCatalogs(ownerId, deviceId = 'default', catalogs = []) {
    const snap = await this.catalogsCol.where('ownerId', '==', ownerId).get();
    const batch = this.db.batch();
    snap.forEach((doc) => {
      if (doc.data().device_id === deviceId) {
        batch.delete(doc.ref);
      }
    });
    const now = new Date().toISOString();
    for (const cat of catalogs) {
      const docId = makeCatalogDocId(ownerId, deviceId, cat.id);
      batch.set(this.catalogsCol.doc(docId), {
        ownerId,
        device_id: deviceId,
        id: cat.id,
        name: cat.name,
        base_url: cat.base_url,
        search_url: cat.search_url || '',
        username: cat.username || '',
        password: cat.password || '',
        updated_at: now,
      });
    }
    await batch.commit();
    return catalogs;
  }

  async issueDeviceSyncKey(ownerId, label = 'default') {
    const syncKey = generateSyncKey();
    const createdAt = new Date().toISOString();
    await this.syncKeysCol.doc(hashSyncKey(syncKey)).set({
      ownerId,
      label: String(label || 'default').slice(0, 64),
      created_at: createdAt,
    });
    return { sync_key: syncKey, created_at: createdAt };
  }

  async createOrRotateSyncKey(ownerId, label = 'default', { rotate = false } = {}) {
    if (rotate) {
      const existing = await this.syncKeysCol.where('ownerId', '==', ownerId).get();
      const batch = this.db.batch();
      existing.forEach((doc) => batch.delete(doc.ref));
      const syncKey = generateSyncKey();
      const createdAt = new Date().toISOString();
      batch.set(this.syncKeysCol.doc(hashSyncKey(syncKey)), {
        ownerId,
        label: String(label || 'default').slice(0, 64),
        created_at: createdAt,
      });
      await batch.commit();
      return { sync_key: syncKey, created_at: createdAt };
    }
    return this.issueDeviceSyncKey(ownerId, label);
  }

  async revokeAllSyncKeys(ownerId) {
    const existing = await this.syncKeysCol.where('ownerId', '==', ownerId).get();
    const batch = this.db.batch();
    let count = 0;
    existing.forEach((doc) => {
      batch.delete(doc.ref);
      count += 1;
    });
    if (count > 0) {
      await batch.commit();
    }
    return count;
  }

  async resolveSyncKeyOwner(rawKey) {
    if (typeof rawKey !== 'string' || !rawKey.startsWith('kmp_')) return null;
    const snap = await this.syncKeysCol.doc(hashSyncKey(rawKey)).get();
    if (!snap.exists) return null;
    return snap.data().ownerId || null;
  }

  async createPairCode(ownerId, deviceId = 'default', ttlSeconds = 600) {
    const nowMs = Date.now();
    const createdAt = new Date(nowMs).toISOString();
    const expiresAt = new Date(nowMs + ttlSeconds * 1000).toISOString();

    for (let attempt = 0; attempt < 5; attempt++) {
      const code = generatePairCode();
      const ref = this.pairCodesCol.doc(hashPairCode(code));
      const created = await this.db.runTransaction(async (tx) => {
        const snap = await tx.get(ref);
        if (snap.exists && Date.now() <= Date.parse(snap.data().expires_at || '')) {
          return false;
        }
        tx.set(ref, {
          ownerId,
          device_id: deviceId,
          created_at: createdAt,
          expires_at: expiresAt,
        });
        return true;
      });
      if (created) {
        return {
          code,
          device_id: deviceId,
          created_at: createdAt,
          expires_at: expiresAt,
          ttl_seconds: ttlSeconds,
        };
      }
    }
    throw new Error('Could not allocate a unique pairing code; please try again.');
  }

  async claimPairCode(rawCode, deviceLabel = 'device') {
    const normalized = normalizePairCode(rawCode);
    if (!isValidPairCodeFormat(normalized)) return null;

    const ref = this.pairCodesCol.doc(hashPairCode(normalized));
    const claimed = await this.db.runTransaction(async (tx) => {
      const snap = await tx.get(ref);
      if (!snap.exists) return null;
      const data = snap.data();
      tx.delete(ref);
      if (Date.now() > Date.parse(data.expires_at || '')) {
        return null;
      }
      return {
        ownerId: data.ownerId,
        device_id: data.device_id || 'default',
      };
    });

    if (!claimed || !claimed.ownerId) return null;
    const issued = await this.issueDeviceSyncKey(claimed.ownerId, deviceLabel);
    return {
      sync_key: issued.sync_key,
      device_id: claimed.device_id,
      created_at: issued.created_at,
    };
  }
}
