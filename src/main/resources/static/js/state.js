'use strict';
// What several features share: the map, the layers, sign-in state, API, path and format helpers.
// Classic script: shares top-level declarations with the other js/*.js files.


// ── State ─────────────────────────────────────────────────────────────────────

/** The OpenLayers map (js/map.js builds it). */
let map;
/** GET /layers entries by id. */
let layerMap = {};

// ── Auth state ────────────────────────────────────────────────────────────────

const auth = {
  config: null,             // { mode, issuerUri?, clientId?, adminToken? } from /auth/config
  accessToken: null,
  refreshToken: null,
  expiresAt: 0,
  refreshTimer: null,
  user: null                // { username, isAdmin, roles, groups }
};

// ── Path helper ───────────────────────────────────────────────────────────────

function appBasePath() {
  const path = window.location.pathname;
  const lastSegment = path.replace(/.*\//, '');
  if (lastSegment.includes('.')) {
    // Last segment is a file (e.g. index.html) — strip it
    return path.replace(/\/[^/]*$/, '');
  }
  // Last segment is a bare directory or empty — strip only a trailing slash
  return path.replace(/\/$/, '');
}

function apiPath(path) {
  return appBasePath() + path;
}

function appBaseUrl() {
  return window.location.origin + appBasePath() + '/';
}

// ── Utilities ─────────────────────────────────────────────────────────────────

function splitList(s) {
  return s.split(',').map((x) => x.trim()).filter(Boolean);
}

function formatCount(n) {
  if (n == null) return '–';
  return Number(n).toLocaleString();
}

function formatBytes(bytes) {
  if (bytes == null) return 'Unknown size';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
  return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`;
}

/** A string made safe for an element id. */
function cssEscape(s) {
  return String(s).replace(/[^a-zA-Z0-9_-]/g, '_');
}

function escapeHtml(str) {
  return String(str)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

function showToast(message, type) {
  const toast = document.createElement('div');
  toast.className = `toast ${type || 'success'}`;
  toast.textContent = message;
  document.body.appendChild(toast);
  setTimeout(() => {
    toast.classList.add('fade-out');
    setTimeout(() => toast.remove(), 300);
  }, 2700);
}

/** Copies text to the clipboard and confirms with a toast; offers it in a prompt where copying is refused. */
async function copyToClipboard(text, message) {
  try {
    await navigator.clipboard.writeText(text);
    showToast(message, 'success');
  } catch (e) {
    window.prompt('Copy this:', text);
  }
}


/** The server's message in an error response ({"error": "..."}), or '' when there is none. */
async function serverMessage(resp) {
  try {
    const body = await resp.json();
    return (body && typeof body.error === 'string') ? body.error : '';
  } catch (e) {
    return '';
  }
}

/**
 * What to tell the user about a failed response: 401 and 403 by meaning, otherwise the server's
 * own message (`text`), else "<what> failed (<status>)".
 */
function failureMessage(status, text, what = 'Request') {
  if (status === 401) return 'Sign in required';
  if (status === 403) return 'Admin role required';
  return text || `${what} failed (${status})`;
}

/**
 * A failed API call: `message` is what to tell the user (failureMessage), `status` the HTTP status
 * (0: no answer), `serverText` the server's own message ('' when it gave none).
 */
class ApiError extends Error {
  constructor(message, status, serverText = '') {
    super(message);
    this.name = 'ApiError';
    this.status = status;
    this.serverText = serverText;
  }
}

/**
 * Calls this server's API (`path` from the app root, e.g. '/layers') as the signed-in user and
 * returns the response. Throws an ApiError for a status outside 2xx or when the server cannot be
 * reached; an aborted request rethrows the AbortError. `options` are fetch's, plus `json` (sent as
 * a JSON body; the method defaults to POST) and `what` (names the request in messages:
 * "<what> failed (500)").
 */
async function api(path, options = {}) {
  const { json, what = 'Request', ...init } = options;
  if (json !== undefined) {
    init.method = init.method || 'POST';
    init.headers = { 'Content-Type': 'application/json', ...(init.headers || {}) };
    init.body = JSON.stringify(json);
  }
  let resp;
  try {
    resp = await authFetch(apiPath(path), init);
  } catch (e) {
    if (e.name === 'AbortError') throw e;
    throw new ApiError(`${what} failed: the server could not be reached`, 0);
  }
  if (!resp.ok) {
    const text = await serverMessage(resp);
    throw new ApiError(failureMessage(resp.status, text, what), resp.status, text);
  }
  return resp;
}

/** api(), then the response body as JSON. */
async function apiJson(path, options) {
  return (await api(path, options)).json();
}
