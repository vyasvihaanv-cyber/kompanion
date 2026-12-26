import { initializeApp } from 'https://www.gstatic.com/firebasejs/11.1.0/firebase-app.js';
import {
  getAuth,
  GoogleAuthProvider,
  onAuthStateChanged,
  signInWithPopup,
  signOut,
} from 'https://www.gstatic.com/firebasejs/11.1.0/firebase-auth.js';
import {
  collection,
  deleteDoc,
  doc,
  getFirestore,
  onSnapshot,
  query,
  setDoc,
  updateDoc,
  where,
} from 'https://www.gstatic.com/firebasejs/11.1.0/firebase-firestore.js';

const OperationType = {
  CREATE: 'create',
  UPDATE: 'update',
  DELETE: 'delete',
  LIST: 'list',
  GET: 'get',
  WRITE: 'write',
};

const bannerEl = document.getElementById('banner');
const signInBtn = document.getElementById('sign-in-btn');
const signOutBtn = document.getElementById('sign-out-btn');
const userPill = document.getElementById('user-pill');
const getCodeBtn = document.getElementById('get-code-btn');
const pairCodeOutput = document.getElementById('pair-code-output');
const pairCodeValue = document.getElementById('pair-code-value');
const pairCodeExpiry = document.getElementById('pair-code-expiry');
const copyCodeBtn = document.getElementById('copy-code-btn');
const generateKeyBtn = document.getElementById('generate-key-btn');
const revokeKeysBtn = document.getElementById('revoke-keys-btn');
const syncKeyOutput = document.getElementById('sync-key-output');
const syncKeyValue = document.getElementById('sync-key-value');
const luaSnippet = document.getElementById('lua-snippet');
const copyKeyBtn = document.getElementById('copy-key-btn');
const copyLuaBtn = document.getElementById('copy-lua-btn');
const queueForm = document.getElementById('queue-form');
const sourceSelect = document.getElementById('source-select');
const bookIdInput = document.getElementById('book-id-input');
const titleInput = document.getElementById('title-input');
const authorInput = document.getElementById('author-input');
const formatSelect = document.getElementById('format-select');
const deviceIdInput = document.getElementById('device-id-input');
const catalogIdInput = document.getElementById('catalog-id-input');
const acqPathInput = document.getElementById('acq-path-input');
const queueListEl = document.getElementById('queue-list');
const queueEmptyEl = document.getElementById('queue-empty');
const queueCountEl = document.getElementById('queue-count');

let auth = null;
let db = null;
let unsubQueue = null;
let latestSyncKey = '';
let latestPairCode = '';
let pairTimer = null;

function showBanner(text, isInfo = false, showBrowserLink = false) {
  bannerEl.className = isInfo ? 'banner info' : 'banner';
  bannerEl.textContent = text;
  if (showBrowserLink) {
    const standalone = new URL(window.location.href);
    const link = document.createElement('a');
    link.href = standalone.toString();
    link.target = '_blank';
    link.rel = 'noopener noreferrer';
    link.textContent = ' Open in Browser to Sign In';
    bannerEl.appendChild(link);
  }
}

function clearBanner() {
  bannerEl.className = 'banner hidden';
  bannerEl.textContent = '';
}

function formatPairCode(code) {
  const clean = String(code || '').replace(/\D/g, '');
  if (clean.length === 6) {
    return `${clean.slice(0, 3)} ${clean.slice(3)}`;
  }
  return clean;
}

function startPairCountdown(expiresAtIso) {
  if (pairTimer) {
    clearInterval(pairTimer);
    pairTimer = null;
  }
  const expiresMs = Date.parse(expiresAtIso);
  const tick = () => {
    const remaining = Math.max(0, Math.floor((expiresMs - Date.now()) / 1000));
    if (remaining <= 0) {
      pairCodeExpiry.textContent = 'Code expired — click "Get 6-Digit Link Code" for a new one.';
      clearInterval(pairTimer);
      pairTimer = null;
      return;
    }
    const mins = Math.floor(remaining / 60);
    const secs = String(remaining % 60).padStart(2, '0');
    pairCodeExpiry.textContent = `Expires in ${mins}:${secs} · Single-use code`;
  };
  tick();
  pairTimer = setInterval(tick, 1000);
}

function handleFirestoreError(error, operationType, path) {
  const u = auth ? auth.currentUser : null;
  const errInfo = {
    error: error instanceof Error ? error.message : String(error),
    operationType,
    path,
    authInfo: {
      userId: u ? u.uid : null,
      email: u ? u.email : null,
      emailVerified: u ? u.emailVerified : null,
      isAnonymous: u ? u.isAnonymous : null,
      tenantId: u ? u.tenantId : null,
      providerInfo: u
        ? u.providerData.map((p) => ({ providerId: p.providerId, email: p.email }))
        : [],
    },
  };
  console.error('Firestore Error: ', JSON.stringify(errInfo));
  showBanner(`Firestore error: ${errInfo.error}`);
  throw new Error(JSON.stringify(errInfo));
}

function updateLuaSnippet(syncKey, deviceId = 'default') {
  const origin = window.location.origin;
  luaSnippet.textContent = `-- /mnt/us/koreader/settings/kompanion.lua
return {
    ["relay_url"] = "${origin}",
    ["api_token"] = "${syncKey}",
    ["device_id"] = "${deviceId || 'default'}",
    ["download_dir"] = "/mnt/us/documents/Kompanion",
    ["auto_sync_wifi"] = true,
}`;
}

async function ensureSignedIn() {
  if (!auth) throw new Error('Firebase is still initializing.');
  if (auth.currentUser) return auth.currentUser;

  const standaloneUrl = new URL(window.location.href);
  if (standaloneUrl.hostname === '127.0.0.1') {
    standaloneUrl.hostname = 'localhost';
    window.location.replace(standaloneUrl.toString());
    return null;
  }

  try {
    const result = await signInWithPopup(auth, new GoogleAuthProvider());
    clearBanner();
    return result.user;
  } catch (err) {
    const code = err && err.code ? err.code : '';
    const needBrowser =
      window.self !== window.top ||
      code === 'auth/popup-blocked' ||
      code === 'auth/popup-closed-by-user' ||
      code === 'auth/cancelled-popup-request' ||
      code === 'auth/unauthorized-domain';
    showBanner(`Sign-in failed (${code || err.message}).`, false, needBrowser);
    throw err;
  }
}

function renderQueue(items) {
  queueListEl.textContent = '';
  queueCountEl.textContent = `${items.length} item${items.length === 1 ? '' : 's'}`;

  if (!auth || !auth.currentUser) {
    queueEmptyEl.textContent =
      'Sign in with Google to view and manage your private Kindle queue in real time.';
    queueEmptyEl.classList.remove('hidden');
    return;
  }

  if (items.length === 0) {
    queueEmptyEl.textContent =
      'Your queue is empty. Add a book ID above or from the Kompanion Android app.';
    queueEmptyEl.classList.remove('hidden');
    return;
  }

  queueEmptyEl.classList.add('hidden');
  for (const item of items) {
    const row = document.createElement('div');
    row.className = 'queue-item';

    const meta = document.createElement('div');
    meta.className = 'queue-meta';

    const title = document.createElement('div');
    title.className = 'queue-title';
    title.textContent = item.title || 'Untitled';
    meta.appendChild(title);

    const sub = document.createElement('div');
    sub.className = 'queue-sub';
    const parts = [
      item.author || '',
      `${item.source}:${item.book_id}`,
      (item.format || 'epub').toUpperCase(),
      `device: ${item.device_id || 'default'}`,
    ].filter(Boolean);
    sub.textContent = parts.join(' · ');
    meta.appendChild(sub);

    if (item.saved_path) {
      const saved = document.createElement('div');
      saved.className = 'queue-sub';
      saved.textContent = `Saved on Kindle: ${item.saved_path}`;
      meta.appendChild(saved);
    }
    if (item.error_message) {
      const errEl = document.createElement('div');
      errEl.className = 'queue-sub';
      errEl.style.color = '#a63232';
      errEl.textContent = `Error: ${item.error_message}`;
      meta.appendChild(errEl);
    }

    const actions = document.createElement('div');
    actions.className = 'queue-actions';

    const badge = document.createElement('span');
    badge.className = `badge badge-${item.status || 'pending'}`;
    badge.textContent = (item.status || 'pending').toUpperCase();
    actions.appendChild(badge);

    if (item.status === 'failed' || item.status === 'downloaded') {
      const retryBtn = document.createElement('button');
      retryBtn.className = 'btn btn-secondary';
      retryBtn.type = 'button';
      retryBtn.textContent = 'Re-queue';
      retryBtn.addEventListener('click', async () => {
        const ref = doc(db, 'queue_items', item.queue_id);
        try {
          await updateDoc(ref, {
            status: 'pending',
            error_message: '',
            updated_at: new Date().toISOString(),
          });
        } catch (err) {
          handleFirestoreError(err, OperationType.UPDATE, `queue_items/${item.queue_id}`);
        }
      });
      actions.appendChild(retryBtn);
    }

    const delBtn = document.createElement('button');
    delBtn.className = 'btn btn-danger';
    delBtn.type = 'button';
    delBtn.textContent = 'Delete';
    delBtn.addEventListener('click', async () => {
      const ref = doc(db, 'queue_items', item.queue_id);
      try {
        await deleteDoc(ref);
      } catch (err) {
        handleFirestoreError(err, OperationType.DELETE, `queue_items/${item.queue_id}`);
      }
    });
    actions.appendChild(delBtn);

    row.appendChild(meta);
    row.appendChild(actions);
    queueListEl.appendChild(row);
  }
}

sourceSelect.addEventListener('change', () => {
  const isOpds = sourceSelect.value === 'opds';
  for (const el of document.querySelectorAll('.opds-only')) {
    el.classList.toggle('hidden', !isOpds);
  }
  const placeholders = {
    gutenberg: 'e.g. 1342',
    standard_ebooks: 'e.g. jane-austen/pride-and-prejudice',
    internet_archive: 'e.g. mobydickorwhale01melv',
    wikisource: 'e.g. en:Pride_and_Prejudice_(1817)',
    oapen: 'e.g. 3f1c2a9e-1b2c-4d5e-8f90-a1b2c3d4e5f6',
    url: 'https://example.org/books/my-book.epub',
    opds: 'OPDS entry <id>',
  };
  bookIdInput.placeholder = placeholders[sourceSelect.value] || '';
});

signInBtn.addEventListener('click', () => {
  ensureSignedIn().catch(() => {});
});

signOutBtn.addEventListener('click', async () => {
  if (auth) await signOut(auth);
  latestSyncKey = '';
  latestPairCode = '';
  if (pairTimer) {
    clearInterval(pairTimer);
    pairTimer = null;
  }
  pairCodeOutput.classList.add('hidden');
  syncKeyOutput.classList.add('hidden');
});

getCodeBtn.addEventListener('click', async () => {
  try {
    const user = await ensureSignedIn();
    if (!user) return;
    getCodeBtn.disabled = true;
    const idToken = await user.getIdToken();
    const res = await fetch('/api/v1/pair/code', {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${idToken}`,
        'Content-Type': 'application/json',
      },
      body: JSON.stringify({ device_id: deviceIdInput.value.trim() || 'default' }),
    });
    const data = await res.json();
    if (!res.ok) {
      throw new Error(data.error || `HTTP ${res.status}`);
    }
    latestPairCode = data.code;
    pairCodeValue.textContent = formatPairCode(data.code);
    pairCodeOutput.classList.remove('hidden');
    startPairCountdown(data.expires_at);
    showBanner('6-digit link code ready! Enter it on your Android app or Kindle KOReader.', true);
  } catch (err) {
    showBanner(`Could not create link code: ${err.message}`);
  } finally {
    getCodeBtn.disabled = false;
  }
});

copyCodeBtn.addEventListener('click', async () => {
  if (!latestPairCode) return;
  await navigator.clipboard.writeText(latestPairCode);
  showBanner('6-digit link code copied to clipboard.', true);
});

generateKeyBtn.addEventListener('click', async () => {
  try {
    const user = await ensureSignedIn();
    if (!user) return;
    generateKeyBtn.disabled = true;
    const idToken = await user.getIdToken();
    const res = await fetch('/api/v1/sync-keys', {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${idToken}`,
        'Content-Type': 'application/json',
      },
      body: JSON.stringify({ label: deviceIdInput.value.trim() || 'default', rotate: false }),
    });
    const data = await res.json();
    if (!res.ok) {
      throw new Error(data.error || `HTTP ${res.status}`);
    }
    latestSyncKey = data.sync_key;
    syncKeyValue.textContent = latestSyncKey;
    updateLuaSnippet(latestSyncKey, deviceIdInput.value.trim() || 'default');
    syncKeyOutput.classList.remove('hidden');
    showBanner('New manual Sync Key created.', true);
  } catch (err) {
    showBanner(`Could not generate Sync Key: ${err.message}`);
  } finally {
    generateKeyBtn.disabled = false;
  }
});

revokeKeysBtn.addEventListener('click', async () => {
  try {
    const user = await ensureSignedIn();
    if (!user) return;
    revokeKeysBtn.disabled = true;
    const idToken = await user.getIdToken();
    const res = await fetch('/api/v1/sync-keys', {
      method: 'DELETE',
      headers: { Authorization: `Bearer ${idToken}` },
    });
    const data = await res.json();
    if (!res.ok) {
      throw new Error(data.error || `HTTP ${res.status}`);
    }
    latestSyncKey = '';
    syncKeyOutput.classList.add('hidden');
    showBanner(`Revoked ${data.revoked_count} linked device key(s). Re-link with a new 6-digit code.`, true);
  } catch (err) {
    showBanner(`Could not revoke devices: ${err.message}`);
  } finally {
    revokeKeysBtn.disabled = false;
  }
});

copyKeyBtn.addEventListener('click', async () => {
  if (!latestSyncKey) return;
  await navigator.clipboard.writeText(latestSyncKey);
  showBanner('Sync Key copied to clipboard.', true);
});

copyLuaBtn.addEventListener('click', async () => {
  await navigator.clipboard.writeText(luaSnippet.textContent);
  showBanner('KOReader Lua config snippet copied to clipboard.', true);
});

queueForm.addEventListener('submit', async (ev) => {
  ev.preventDefault();
  try {
    const user = await ensureSignedIn();
    if (!user) return;
    const queueId = crypto.randomUUID();
    const now = new Date().toISOString();
    const docData = {
      queue_id: queueId,
      ownerId: user.uid,
      device_id: deviceIdInput.value.trim() || 'default',
      source: sourceSelect.value,
      book_id: bookIdInput.value.trim(),
      title: titleInput.value.trim(),
      author: authorInput.value.trim(),
      format: formatSelect.value,
      cover_url: '',
      catalog_id: sourceSelect.value === 'opds' ? catalogIdInput.value.trim() : '',
      acquisition_path: sourceSelect.value === 'opds' ? acqPathInput.value.trim() : '',
      status: 'pending',
      saved_path: '',
      error_message: '',
      created_at: now,
      updated_at: now,
    };
    await setDoc(doc(db, 'queue_items', queueId), docData);
    bookIdInput.value = '';
    titleInput.value = '';
    authorInput.value = '';
    acqPathInput.value = '';
    showBanner(`Queued book ID "${docData.book_id}" for your Kindle!`, true);
  } catch (err) {
    if (String(err.message || '').includes('Missing or insufficient permissions')) {
      handleFirestoreError(err, OperationType.CREATE, 'queue_items');
    } else if (!bannerEl.textContent) {
      showBanner(`Could not queue book ID: ${err.message}`);
    }
  }
});

async function init() {
  try {
    const res = await fetch('/firebase-config.json');
    if (!res.ok) throw new Error('Could not load Firebase config from server.');
    const firebaseConfig = await res.json();
    const app = initializeApp(firebaseConfig);
    auth = getAuth(app);
    db = getFirestore(app, firebaseConfig.firestoreDatabaseId || 'kompanion-db');

    if (window.self !== window.top) {
      showBanner('Embedded preview detected — for Google Sign-In,', true, true);
    }

    onAuthStateChanged(auth, (user) => {
      if (unsubQueue) {
        unsubQueue();
        unsubQueue = null;
      }
      if (!user) {
        signInBtn.classList.remove('hidden');
        signOutBtn.classList.add('hidden');
        userPill.classList.add('hidden');
        renderQueue([]);
        return;
      }

      signInBtn.classList.add('hidden');
      signOutBtn.classList.remove('hidden');
      userPill.textContent = user.email || user.displayName || 'Signed in';
      userPill.classList.remove('hidden');

      const q = query(collection(db, 'queue_items'), where('ownerId', '==', user.uid));
      unsubQueue = onSnapshot(
        q,
        (snap) => {
          const items = [];
          snap.forEach((d) => items.push(d.data()));
          items.sort((a, b) => (b.created_at || '').localeCompare(a.created_at || ''));
          renderQueue(items);
        },
        (err) => handleFirestoreError(err, OperationType.LIST, 'queue_items')
      );
    });
  } catch (err) {
    showBanner(`Initialization error: ${err.message}`);
  }
}

init();
