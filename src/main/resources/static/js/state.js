'use strict';
// Shared UI state, DOM references, path and formatting helpers, toasts.
// Classic script: shares top-level declarations with the other js/*.js files.


// ── State ─────────────────────────────────────────────────────────────────────

let map;
let activeLayer = null;
let drawSource = null;
let highlightSource = null;
let drawActive = false;
let downloadsPollInterval = null;
let pendingBbox = null;
let layerMap = {};
let currentDownloads = [];
// Id of the preload showing an inline "are you sure?" row. Keyed by id rather than list position
// so the 5s downloads poll can re-render underneath a pending confirmation without losing it.
let preloadDeleteConfirm = null;
let pendingExportBbox = null;

// ── Auth state ────────────────────────────────────────────────────────────────

const auth = {
  config: null,             // { mode, issuerUri?, clientId? } from /auth/config
  accessToken: null,
  refreshToken: null,
  expiresAt: 0,
  refreshTimer: null,
  user: null                // { username, isAdmin, roles, groups }
};

const PKCE_STORAGE_KEY = 'xyz-pkce';
const TOKEN_STORAGE_KEY = 'xyz-tokens';
const ADMIN_TOKEN_STORAGE_KEY = 'xyz-admin-token';
const SSO_SILENT_CHECK_KEY = 'xyz-sso-silent';

// ── DOM refs ──────────────────────────────────────────────────────────────────

let layerSelect, drawBtn, downloadsBtn, uploadGeoTiffBtn, manageLayersBtn;
let styleSelect, styleSelectLabel;
let elevationSelect, elevationSelectLabel, elevationReadout;
let geoTiffKind, geoTiffEncoding, geoTiffEncodingRow;
let lfEncoding, lfEncodingRow, lfSourceResRow, lfSourceResMin, lfSourceResMax;
let downloadsPanel, downloadsList;
let preloadOverlay, bboxDisplay, zoomSlider, zoomValue, preloadNameInput;
let preloadLayersContainer, preloadWarningRow;
let preloadAllowedUsers, preloadAllowedGroups;
let zoomIndicator, attributionEl, cacheStatsEl;
let geoTiffOverlay, geoTiffNameInput, geoTiffFileInput, geoTiffStatus;
let geoTiffAllowedUsers, geoTiffAllowedGroups;
let exportOverlay, exportLayersContainer, exportBboxDisplay, exportMaxZoom, exportStatus;
let exportFormat;
let exportDrawBtn, exportClearBboxBtn;
let exportsSection, exportsList;
let importOverlay, importFileInput, importStatus;
let loginBtn, logoutBtn, userDisplay;
let offlineToggleBtn;
let layerManagerOverlay, layerManagerTitle, lmListView, lmLayerList, lmFormView;
let lfId, lfName, lfSourceType, lfUrl, lfUrlRow, lfWmtsSection;
let lfWmtsLayer, lfWmtsMatrix, lfWmtsStyle, lfWmtsFormat, lfWmtsTime;
let lfPmtilesSection, lfPmtilesFiles, lfPmtilesHint;
let lfWmsSection, lfWmsLayers, lfWmsStyles, lfWmsFormat, lfWmsVersion;
let lfWmsTileSize, lfWmsTransparent, lfWmsTime;
let lfAttribution, lfMaxZoom, lfExpiration, lfAllowedUsers, lfAllowedGroups;
let lfPolicySection, lfMaxRps, lfMaxConcurrent, lfCacheQuota, lfPreloadAllowed;
let lfStyleSection, lfFormat, lfTileSize, lfHidpi, lfStyleSources, lfStyles;
let lfStyleLayersRow, lfStyleLayers, lfStyleLayerFilter;
// The style whose sources the form lists: { url, sources } once loaded, null otherwise.
let stylePreview = null;
let stylePreviewTimer = null;
let stylePreviewSeq = 0;
// URL being read and the sources to show unticked once it arrives (survives re-renders).
let stylePreviewPendingUrl = null;
let stylePreviewExcluded = [];
let stylePreviewExcludedLayers = [];

let editingLayerName = null;
let lmDeleteConfirm = null;
// Layer id showing the inline "clear cached tiles?" row.
let lmClearConfirm = null;

/** Latest GET /stats payload; per-layer figures are keyed by layer id. */
let cacheStats = { totals: null, layers: {} };

const VECTOR_MAX_ZOOM = 15;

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
 * own message, else "<what> failed (<status>)".
 */
async function errorMessage(resp, what = 'Request') {
  if (resp.status === 401) return 'Sign in required';
  if (resp.status === 403) return 'Admin role required';
  return (await serverMessage(resp)) || `${what} failed (${resp.status})`;
}
