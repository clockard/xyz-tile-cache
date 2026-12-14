'use strict';

// ── State ─────────────────────────────────────────────────────────────────────

let map;
let activeLayer = null;
let drawInteraction = null;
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
let exportDrawInteraction = null;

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

// ── Init ──────────────────────────────────────────────────────────────────────

document.addEventListener('DOMContentLoaded', async () => {
  layerSelect      = document.getElementById('layer-select');
  styleSelect      = document.getElementById('style-select');
  styleSelectLabel = document.getElementById('style-select-label');
  elevationSelect      = document.getElementById('elevation-select');
  elevationSelectLabel = document.getElementById('elevation-select-label');
  elevationReadout     = document.getElementById('elevation-readout');
  drawBtn          = document.getElementById('draw-btn');
  downloadsBtn     = document.getElementById('downloads-btn');
  uploadGeoTiffBtn = document.getElementById('upload-geotiff-btn');
  manageLayersBtn  = document.getElementById('manage-layers-btn');
  cacheStatsEl     = document.getElementById('cache-stats');
  downloadsPanel  = document.getElementById('downloads-panel');
  downloadsList   = document.getElementById('downloads-list');
  exportsSection  = document.getElementById('exports-section');
  exportsList     = document.getElementById('exports-list');
  preloadOverlay = document.getElementById('preload-overlay');
  bboxDisplay    = document.getElementById('bbox-display');
  zoomSlider     = document.getElementById('zoom-slider');
  zoomValue      = document.getElementById('zoom-value');
  preloadNameInput = document.getElementById('preload-name-input');
  preloadLayersContainer = document.getElementById('preload-layers');
  preloadWarningRow = document.getElementById('preload-warning-row');
  preloadAllowedUsers = document.getElementById('preload-allowed-users');
  preloadAllowedGroups = document.getElementById('preload-allowed-groups');
  zoomIndicator  = document.getElementById('zoom-indicator');
  attributionEl  = document.getElementById('attribution');
  geoTiffOverlay = document.getElementById('geotiff-overlay');
  geoTiffNameInput = document.getElementById('geotiff-name-input');
  geoTiffFileInput = document.getElementById('geotiff-file-input');
  geoTiffStatus = document.getElementById('geotiff-status');
  geoTiffAllowedUsers = document.getElementById('geotiff-allowed-users');
  geoTiffAllowedGroups = document.getElementById('geotiff-allowed-groups');
  geoTiffKind = document.getElementById('geotiff-kind');
  geoTiffEncoding = document.getElementById('geotiff-encoding');
  geoTiffEncodingRow = document.getElementById('geotiff-encoding-row');
  exportOverlay = document.getElementById('export-overlay');
  exportLayersContainer = document.getElementById('export-layers');
  exportBboxDisplay = document.getElementById('export-bbox-display');
  exportMaxZoom = document.getElementById('export-max-zoom');
  exportFormat = document.getElementById('export-format');
  exportStatus = document.getElementById('export-status');
  exportDrawBtn = document.getElementById('export-draw-btn');
  exportClearBboxBtn = document.getElementById('export-clear-bbox-btn');
  importOverlay = document.getElementById('import-overlay');
  importFileInput = document.getElementById('import-file-input');
  importStatus = document.getElementById('import-status');
  loginBtn = document.getElementById('login-btn');
  logoutBtn = document.getElementById('logout-btn');
  offlineToggleBtn = document.getElementById('offline-toggle-btn');
  userDisplay = document.getElementById('user-display');

  layerManagerOverlay = document.getElementById('layer-manager-overlay');
  layerManagerTitle   = document.getElementById('layer-manager-title');
  lmListView          = document.getElementById('lm-list-view');
  lmLayerList         = document.getElementById('lm-layer-list');
  lmFormView          = document.getElementById('lm-form-view');
  lfId                = document.getElementById('lf-id');
  lfName              = document.getElementById('lf-name');
  lfSourceType        = document.getElementById('lf-source-type');
  lfUrl               = document.getElementById('lf-url');
  lfUrlRow            = document.getElementById('lf-url-row');
  lfWmtsSection       = document.getElementById('lf-wmts-section');
  lfWmtsLayer         = document.getElementById('lf-wmts-layer');
  lfWmtsMatrix        = document.getElementById('lf-wmts-matrix');
  lfWmtsStyle         = document.getElementById('lf-wmts-style');
  lfWmtsFormat        = document.getElementById('lf-wmts-format');
  lfWmtsTime          = document.getElementById('lf-wmts-time');
  lfPmtilesSection    = document.getElementById('lf-pmtiles-section');
  lfPmtilesFiles      = document.getElementById('lf-pmtiles-files');
  lfPmtilesHint       = document.getElementById('lf-pmtiles-hint');
  lfWmsSection        = document.getElementById('lf-wms-section');
  lfWmsLayers         = document.getElementById('lf-wms-layers');
  lfWmsStyles         = document.getElementById('lf-wms-styles');
  lfWmsFormat         = document.getElementById('lf-wms-format');
  lfWmsVersion        = document.getElementById('lf-wms-version');
  lfWmsTileSize       = document.getElementById('lf-wms-tile-size');
  lfWmsTransparent    = document.getElementById('lf-wms-transparent');
  lfWmsTime           = document.getElementById('lf-wms-time');
  lfAttribution       = document.getElementById('lf-attribution');
  lfMaxZoom           = document.getElementById('lf-max-zoom');
  lfEncoding          = document.getElementById('lf-encoding');
  lfEncodingRow       = document.getElementById('lf-encoding-row');
  lfSourceResRow      = document.getElementById('lf-source-res-row');
  lfSourceResMin      = document.getElementById('lf-source-res-min');
  lfSourceResMax      = document.getElementById('lf-source-res-max');
  lfEncoding.addEventListener('change', updateSourceResolutionRow);
  lfExpiration        = document.getElementById('lf-expiration');
  lfPolicySection     = document.getElementById('lf-policy-section');
  lfMaxRps            = document.getElementById('lf-max-rps');
  lfMaxConcurrent     = document.getElementById('lf-max-concurrent');
  lfCacheQuota        = document.getElementById('lf-cache-quota');
  lfPreloadAllowed    = document.getElementById('lf-preload-allowed');
  lfAllowedUsers      = document.getElementById('lf-allowed-users');
  lfAllowedGroups     = document.getElementById('lf-allowed-groups');
  lfStyleSection      = document.getElementById('lf-style-section');
  lfFormat            = document.getElementById('lf-format');
  lfTileSize          = document.getElementById('lf-tile-size');
  lfHidpi             = document.getElementById('lf-hidpi');
  lfStyleSources      = document.getElementById('lf-style-sources');
  lfStyles            = document.getElementById('lf-styles');
  lfStyleLayersRow    = document.getElementById('lf-style-layers-row');
  lfStyleLayers       = document.getElementById('lf-style-layers');
  lfStyleLayerFilter  = document.getElementById('lf-style-layer-filter');

  zoomSlider.addEventListener('input', () => {
    zoomValue.textContent = zoomSlider.value;
    updatePreloadEstimates();
  });

  layerSelect.addEventListener('change', () => switchLayer(layerSelect.value));
  styleSelect.addEventListener('change', () => {
    saveStyleChoice(layerSelect.value, styleSelect.value);
    switchLayer(layerSelect.value);
  });
  elevationSelect.addEventListener('change', () => {
    localStorage.setItem(ELEVATION_CHOICE_STORAGE_KEY, elevationSelect.value);
    hideElevationReadout();
  });
  // The encoding only matters for elevation; with auto-detect it applies if the file is a DEM.
  geoTiffKind.addEventListener('change', () => {
    geoTiffEncodingRow.classList.toggle('hidden', geoTiffKind.value === 'false');
  });
  drawBtn.addEventListener('click', toggleDraw);
  downloadsBtn.addEventListener('click', toggleDownloadsPanel);
  uploadGeoTiffBtn.addEventListener('click', showGeoTiffModal);
  manageLayersBtn.addEventListener('click', showLayerManager);
  document.getElementById('close-layer-manager').addEventListener('click', hideLayerManager);
  document.getElementById('lm-add-btn').addEventListener('click', showAddLayerForm);
  document.getElementById('lm-done-btn').addEventListener('click', hideLayerManager);
  document.getElementById('lm-save-btn').addEventListener('click', saveLayer);
  document.getElementById('lm-back-btn').addEventListener('click', () => showLayerManagerView('list'));
  lfSourceType.addEventListener('change', onSourceTypeChange);
  // A STYLE layer's sources are listed as soon as its style URL is known.
  lfUrl.addEventListener('input', () => scheduleStylePreview());
  lfUrl.addEventListener('change', () => scheduleStylePreview(0));
  // Unticking a source greys out its style layers (they go with it).
  lfStyleSources.addEventListener('change', () => {
    if (stylePreview) renderStyleLayers(new Set(currentlyExcludedLayers()));
  });
  lfStyleLayerFilter.addEventListener('input', applyStyleLayerFilter);
  lfStyleLayers.addEventListener('click', onStyleLayerGroupAction);
  layerManagerOverlay.addEventListener('click', (e) => {
    if (e.target === layerManagerOverlay) hideLayerManager();
  });
  document.getElementById('close-downloads').addEventListener('click', closeDownloadsPanel);
  document.getElementById('submit-preload').addEventListener('click', submitPreload);
  document.getElementById('cancel-preload').addEventListener('click', hidePreloadModal);
  document.getElementById('submit-geotiff').addEventListener('click', submitGeoTiff);
  document.getElementById('cancel-geotiff').addEventListener('click', hideGeoTiffModal);
  document.getElementById('export-btn').addEventListener('click', showExportModal);
  document.getElementById('import-btn').addEventListener('click', showImportModal);
  document.getElementById('tokens-btn').addEventListener('click', showTokensModal);
  document.getElementById('sync-btn').addEventListener('click', showSyncModal);
  document.getElementById('close-sync').addEventListener('click', hideSyncModal);
  document.getElementById('sync-all-btn').addEventListener('click', () => runSync(null));
  document.getElementById('sync-overlay').addEventListener('click', (e) => {
    if (e.target.id === 'sync-overlay') hideSyncModal();
  });
  document.getElementById('close-tokens').addEventListener('click', hideTokensModal);
  document.getElementById('create-token-btn').addEventListener('click', createApiToken);
  document.getElementById('copy-token-btn').addEventListener('click', () =>
    copyToClipboard(document.getElementById('token-secret').textContent, 'Token copied'));
  document.getElementById('tokens-overlay').addEventListener('click', (e) => {
    if (e.target.id === 'tokens-overlay') hideTokensModal();
  });
  document.getElementById('submit-export').addEventListener('click', submitExport);
  document.getElementById('cancel-export').addEventListener('click', hideExportModal);
  document.getElementById('submit-import').addEventListener('click', submitImport);
  document.getElementById('cancel-import').addEventListener('click', hideImportModal);
  exportDrawBtn.addEventListener('click', startExportDraw);
  exportClearBboxBtn.addEventListener('click', clearExportBbox);
  exportOverlay.addEventListener('click', (e) => {
    if (e.target === exportOverlay) hideExportModal();
  });
  importOverlay.addEventListener('click', (e) => {
    if (e.target === importOverlay) hideImportModal();
  });
  document.getElementById('submit-login').addEventListener('click', submitLogin);
  document.getElementById('cancel-login').addEventListener('click', hideLoginModal);
  document.getElementById('login-overlay').addEventListener('click', (e) => {
    if (e.target.id === 'login-overlay') hideLoginModal();
  });
  document.getElementById('login-token-input').addEventListener('keydown', (e) => {
    if (e.key === 'Enter') submitLogin();
  });
  loginBtn.addEventListener('click', login);
  logoutBtn.addEventListener('click', logout);
  offlineToggleBtn.addEventListener('click', toggleOfflineMode);

  downloadsList.addEventListener('click', (e) => {
    const item = e.target.closest('.download-item');
    if (!item) return;

    // The delete controls live inside the clickable item, so claim the click before it falls
    // through to the select/show-on-map behaviour.
    if (e.target.closest('.download-delete-btn')) {
      preloadDeleteConfirm = item.dataset.id;
      renderDownloads(currentDownloads);
      return;
    }
    if (e.target.closest('.download-cancel-del')) {
      preloadDeleteConfirm = null;
      renderDownloads(currentDownloads);
      return;
    }
    if (e.target.closest('.download-confirm-del')) {
      executeDeletePreload(item.dataset.id);
      return;
    }

    const idx = parseInt(item.dataset.index, 10);
    const d = currentDownloads[idx];
    document.querySelectorAll('.download-item').forEach(el => el.classList.remove('selected'));
    item.classList.add('selected');
    if (d && Array.isArray(d.bounds) && d.bounds.length === 4) {
      showDownloadBbox(d.bounds);
    }
  });

  exportsList.addEventListener('click', (e) => {
    const btn = e.target.closest('.export-download-btn');
    if (!btn) return;
    downloadExportJob(btn.dataset.jobId, btn.dataset.filename);
  });

  preloadOverlay.addEventListener('click', (e) => {
    if (e.target === preloadOverlay) hidePreloadModal();
  });

  geoTiffOverlay.addEventListener('click', (e) => {
    if (e.target === geoTiffOverlay) hideGeoTiffModal();
  });

  initMap();

  await initAuth();
  applyAuthUiState();
  await loadLayers();
  await loadOfflineMode();
  await loadStats();
});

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

// ── Auth ──────────────────────────────────────────────────────────────────────

async function initAuth() {
  try {
    const resp = await fetch(apiPath('/auth/config'));
    if (resp.ok) {
      auth.config = await resp.json();
    }
  } catch (e) {
    // No auth config available — run anonymously.
  }

  if (auth.config && auth.config.mode === 'token') {
    const stored = localStorage.getItem(ADMIN_TOKEN_STORAGE_KEY);
    if (stored) {
      auth.accessToken = stored;
      auth.user = tokenModeUser();
    }
    return;
  }

  if (await maybeCompleteAuthRedirect()) return;
  loadStoredTokens();

  if (!auth.accessToken) {
    await trySilentSsoCheck();
  }
}

async function maybeCompleteAuthRedirect() {
  const params = new URLSearchParams(window.location.search);
  const code = params.get('code');
  const state = params.get('state');
  if (!code || !state) return false;

  const stored = sessionStorage.getItem(PKCE_STORAGE_KEY);
  sessionStorage.removeItem(PKCE_STORAGE_KEY);
  cleanUrlParams();

  if (!stored || !auth.config) return false;
  const pkce = JSON.parse(stored);
  if (pkce.state !== state) {
    showToast('Login failed: state mismatch', 'error');
    return false;
  }

  try {
    const tokens = await exchangeCodeForTokens(code, pkce.codeVerifier, pkce.redirectUri);
    setTokens(tokens);
    return true;
  } catch (e) {
    showToast('Login failed', 'error');
    return false;
  }
}

function cleanUrlParams(extra = []) {
  const url = new URL(window.location.href);
  ['code', 'state', 'session_state', 'iss', ...extra].forEach((p) => url.searchParams.delete(p));
  window.history.replaceState({}, '', url.pathname + (url.search || '') + url.hash);
}

function loadStoredTokens() {
  const raw = localStorage.getItem(TOKEN_STORAGE_KEY);
  if (!raw) return;
  try {
    const t = JSON.parse(raw);
    if (!t.refreshToken) return;
    if (t.expiresAt > Date.now() + 5000) {
      setTokensFromState(t);
    } else {
      refreshTokens().catch(() => clearTokens());
    }
  } catch (e) {
    localStorage.removeItem(TOKEN_STORAGE_KEY);
  }
}

async function trySilentSsoCheck() {
  if (!auth.config || !auth.config.issuerUri) return;

  const params = new URLSearchParams(window.location.search);

  if (sessionStorage.getItem(SSO_SILENT_CHECK_KEY)) {
    // Returning from a silent check — clean up and don't redirect again
    sessionStorage.removeItem(SSO_SILENT_CHECK_KEY);
    sessionStorage.removeItem(PKCE_STORAGE_KEY);
    if (params.has('error')) cleanUrlParams(['error', 'error_description']);
    return;
  }

  const codeVerifier = randomString(64);
  const codeChallenge = await sha256Base64Url(codeVerifier);
  const state = randomString(32);
  const redirectUri = appBaseUrl();

  sessionStorage.setItem(SSO_SILENT_CHECK_KEY, '1');
  sessionStorage.setItem(PKCE_STORAGE_KEY, JSON.stringify({ codeVerifier, state, redirectUri }));

  const authParams = new URLSearchParams({
    client_id: auth.config.clientId,
    redirect_uri: redirectUri,
    response_type: 'code',
    scope: 'openid profile',
    code_challenge: codeChallenge,
    code_challenge_method: 'S256',
    state,
    prompt: 'none'
  });
  window.location.href = `${auth.config.issuerUri}/protocol/openid-connect/auth?${authParams}`;
}

async function login() {
  if (auth.config && auth.config.mode === 'token') {
    showLoginModal();
    return;
  }
  if (!auth.config || !auth.config.issuerUri) {
    showToast('Auth is not configured on this server', 'error');
    return;
  }
  const codeVerifier = randomString(64);
  const codeChallenge = await sha256Base64Url(codeVerifier);
  const state = randomString(32);
  const redirectUri = appBaseUrl();

  sessionStorage.setItem(PKCE_STORAGE_KEY, JSON.stringify({
    codeVerifier, state, redirectUri
  }));

  const params = new URLSearchParams({
    client_id: auth.config.clientId,
    redirect_uri: redirectUri,
    response_type: 'code',
    scope: 'openid profile',
    code_challenge: codeChallenge,
    code_challenge_method: 'S256',
    state
  });
  window.location.href = `${auth.config.issuerUri}/protocol/openid-connect/auth?${params}`;
}

async function logout() {
  if (auth.config && auth.config.mode === 'token') {
    localStorage.removeItem(ADMIN_TOKEN_STORAGE_KEY);
    auth.accessToken = null;
    auth.user = null;
    applyAuthUiState();
    await loadLayers();
    await loadStats();
    await refreshDownloadsIfOpen();
    return;
  }

  const idToken = auth.idToken;
  clearTokens();
  applyAuthUiState();
  await loadLayers();
  await loadStats();
  await refreshDownloadsIfOpen();

  if (auth.config && auth.config.issuerUri) {
    const params = new URLSearchParams({
      post_logout_redirect_uri: appBaseUrl(),
      client_id: auth.config.clientId
    });
    if (idToken) params.set('id_token_hint', idToken);
    window.location.href =
      `${auth.config.issuerUri}/protocol/openid-connect/logout?${params}`;
  }
}

function showLoginModal() {
  const overlay = document.getElementById('login-overlay');
  const input = document.getElementById('login-token-input');
  const status = document.getElementById('login-status');
  input.value = '';
  status.textContent = '';
  overlay.classList.remove('hidden');
  setTimeout(() => input.focus(), 0);
}

function hideLoginModal() {
  document.getElementById('login-overlay').classList.add('hidden');
}

async function submitLogin() {
  const input = document.getElementById('login-token-input');
  const status = document.getElementById('login-status');
  const token = input.value.trim();
  if (!token) {
    status.textContent = 'Token required.';
    return;
  }
  status.textContent = 'Verifying…';
  try {
    const probe = await fetch(apiPath('/preloads'), {
      headers: { Authorization: `Bearer ${token}` }
    });
    if (probe.status === 401 || probe.status === 403) {
      status.textContent = 'Invalid token.';
      return;
    }
  } catch (e) {
    status.textContent = 'Network error.';
    return;
  }
  localStorage.setItem(ADMIN_TOKEN_STORAGE_KEY, token);
  auth.accessToken = token;
  auth.user = tokenModeUser();
  hideLoginModal();
  applyAuthUiState();
  await loadLayers();
  await loadStats();
  await refreshDownloadsIfOpen();
}

async function exchangeCodeForTokens(code, codeVerifier, redirectUri) {
  const body = new URLSearchParams({
    grant_type: 'authorization_code',
    client_id: auth.config.clientId,
    code,
    redirect_uri: redirectUri,
    code_verifier: codeVerifier
  });
  const resp = await fetch(`${auth.config.issuerUri}/protocol/openid-connect/token`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body
  });
  if (!resp.ok) throw new Error(`Token exchange failed: ${resp.status}`);
  return resp.json();
}

async function refreshTokens() {
  if (!auth.refreshToken || !auth.config) throw new Error('No refresh token');
  const body = new URLSearchParams({
    grant_type: 'refresh_token',
    client_id: auth.config.clientId,
    refresh_token: auth.refreshToken
  });
  const resp = await fetch(`${auth.config.issuerUri}/protocol/openid-connect/token`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body
  });
  if (!resp.ok) throw new Error(`Refresh failed: ${resp.status}`);
  setTokens(await resp.json());
}

function setTokens(tokenResponse) {
  const expiresAt = Date.now() + (tokenResponse.expires_in || 60) * 1000;
  setTokensFromState({
    accessToken: tokenResponse.access_token,
    refreshToken: tokenResponse.refresh_token,
    idToken: tokenResponse.id_token,
    expiresAt
  });
}

function setTokensFromState(t) {
  auth.accessToken = t.accessToken;
  auth.refreshToken = t.refreshToken;
  auth.idToken = t.idToken;
  auth.expiresAt = t.expiresAt;
  auth.user = decodeUser(t.accessToken);
  localStorage.setItem(TOKEN_STORAGE_KEY, JSON.stringify(t));
  scheduleRefresh();
}

function clearTokens() {
  auth.accessToken = null;
  auth.refreshToken = null;
  auth.idToken = null;
  auth.expiresAt = 0;
  auth.user = null;
  localStorage.removeItem(TOKEN_STORAGE_KEY);
  if (auth.refreshTimer) {
    clearTimeout(auth.refreshTimer);
    auth.refreshTimer = null;
  }
}

function scheduleRefresh() {
  if (auth.refreshTimer) clearTimeout(auth.refreshTimer);
  const delay = Math.max(5_000, auth.expiresAt - Date.now() - 30_000);
  auth.refreshTimer = setTimeout(() => {
    refreshTokens().catch(() => {
      clearTokens();
      applyAuthUiState();
      loadLayers();
    });
  }, delay);
}

function decodeBase64Url(segment) {
  // atob yields a binary string; decode the bytes as UTF-8 so non-ASCII usernames survive.
  const binary = atob(segment.replace(/-/g, '+').replace(/_/g, '/'));
  const bytes = Uint8Array.from(binary, (c) => c.charCodeAt(0));
  return new TextDecoder().decode(bytes);
}

/**
 * The realm role the server treats as admin, from /auth/config (xyz.adminRole). Falls back to the
 * server's own default when the config call failed. Compared case-insensitively because Spring maps
 * the claim to an uppercased ROLE_ authority, so 'Admin' and 'admin' authorize identically.
 */
function adminRoleName() {
  const configured = auth.config && auth.config.adminRole;
  return String(configured || 'admin').toLowerCase();
}

function hasAdminRole(roles) {
  const target = adminRoleName();
  return roles.some((r) => String(r).toLowerCase() === target);
}

/**
 * Synthetic user for token mode. There is no identity in a static token — the server grants it the
 * admin authority outright — so report the configured role rather than a hardcoded 'admin'.
 */
function tokenModeUser() {
  return { username: 'admin', isAdmin: true, roles: [adminRoleName()], groups: [] };
}

function decodeUser(accessToken) {
  if (!accessToken) return null;
  try {
    const payload = JSON.parse(decodeBase64Url(accessToken.split('.')[1]));
    const roles = (payload.realm_access && payload.realm_access.roles) || [];
    const groups = payload.groups || [];
    return {
      username: payload.preferred_username || payload.sub,
      roles,
      groups,
      isAdmin: hasAdminRole(roles)
    };
  } catch (e) {
    return null;
  }
}

function isLoggedIn() {
  return !!auth.accessToken;
}

function isAdmin() {
  return !!(auth.user && auth.user.isAdmin);
}

function applyAuthUiState() {
  const loggedIn = isLoggedIn();
  loginBtn.classList.toggle('hidden', loggedIn);
  logoutBtn.classList.toggle('hidden', !loggedIn);
  if (loggedIn) {
    const tag = isAdmin() ? '<span class="role-tag">Admin</span>' : '';
    userDisplay.innerHTML = `${escapeHtml(auth.user.username)}${tag}`;
    userDisplay.classList.remove('hidden');
  } else {
    userDisplay.classList.add('hidden');
    userDisplay.textContent = '';
  }
  document.querySelectorAll('.admin-only').forEach((el) => {
    el.classList.toggle('hidden', !isAdmin());
  });
  document.querySelectorAll('.auth-only').forEach((el) => {
    el.classList.toggle('hidden', !loggedIn);
  });
}

async function authFetch(input, init = {}) {
  const headers = new Headers(init.headers || {});
  if (auth.accessToken) {
    if (auth.expiresAt - Date.now() < 5_000 && auth.refreshToken) {
      try { await refreshTokens(); } catch (e) { clearTokens(); applyAuthUiState(); }
    }
    if (auth.accessToken) headers.set('Authorization', `Bearer ${auth.accessToken}`);
  }
  return fetch(input, { ...init, headers });
}

// ── PKCE helpers ──────────────────────────────────────────────────────────────

function randomString(len) {
  const bytes = new Uint8Array(len);
  crypto.getRandomValues(bytes);
  return Array.from(bytes, (b) => ('0' + (b & 0xff).toString(16)).slice(-2)).join('').slice(0, len);
}

async function sha256Base64Url(str) {
  const buf = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(str));
  const bytes = new Uint8Array(buf);
  let bin = '';
  for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
  return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

// ── Map ───────────────────────────────────────────────────────────────────────

function initMap() {
  drawSource = new ol.source.Vector();
  highlightSource = new ol.source.Vector();

  const highlightLayer = new ol.layer.Vector({
    source: highlightSource,
    style: new ol.style.Style({
      stroke: new ol.style.Stroke({ color: '#4a6fa5', width: 2, lineDash: [6, 3] }),
      fill: new ol.style.Fill({ color: 'rgba(74, 111, 165, 0.12)' })
    }),
    zIndex: 40
  });

  const drawOverlay = new ol.layer.Vector({
    source: drawSource,
    style: new ol.style.Style({
      stroke: new ol.style.Stroke({ color: '#f90', width: 2 }),
      fill: new ol.style.Fill({ color: 'rgba(255, 153, 0, 0.1)' })
    }),
    zIndex: 50
  });

  map = new ol.Map({
    target: 'map',
    controls: [
      new ol.control.Zoom(),
      // Rendered into #map-bottom-left so the scale bar and the cache-stats chip are stacked by
      // flexbox instead of both pinning themselves to the same corner.
      new ol.control.ScaleLine({ units: 'metric', target: document.getElementById('scale-line') })
    ],
    layers: [highlightLayer, drawOverlay],
    view: new ol.View({
      center: ol.proj.fromLonLat([0, 20]),
      zoom: 2
    })
  });

  map.getView().on('change:resolution', updateZoomIndicator);
  updateZoomIndicator();
  map.on('pointermove', onElevationPointer);
  map.getViewport().addEventListener('mouseleave', hideElevationReadout);
}

function updateZoomIndicator() {
  const z = map.getView().getZoom();
  if (zoomIndicator) zoomIndicator.textContent = `Z ${z != null ? z.toFixed(1) : '–'}`;
}

function setMapTileLayer(newLayer) {
  const layers = map.getLayers();
  if (activeLayer) {
    const idx = layers.getArray().indexOf(activeLayer);
    if (idx >= 0) {
      layers.setAt(idx, newLayer);
    } else {
      layers.insertAt(0, newLayer);
    }
  } else {
    layers.insertAt(0, newLayer);
  }
  activeLayer = newLayer;
}

function updateAttribution(html) {
  if (!attributionEl) return;
  attributionEl.replaceChildren(sanitizeAttribution(html || ''));
}

// Attributions are admin-set but rendered in every viewer's session, so treat the value as
// untrusted markup. Parse it inertly and keep only text, <br>, and http(s) <a> links; anything
// else (scripts, event handlers, javascript: hrefs) is dropped, its text content preserved.
function sanitizeAttribution(html) {
  const out = document.createDocumentFragment();
  const parsed = new DOMParser().parseFromString(String(html), 'text/html');
  const appendChildren = (source, target) => {
    source.childNodes.forEach((node) => {
      if (node.nodeType === Node.TEXT_NODE) {
        target.appendChild(document.createTextNode(node.textContent));
        return;
      }
      if (node.nodeType !== Node.ELEMENT_NODE) return;
      const tag = node.tagName.toLowerCase();
      if (tag === 'br') {
        target.appendChild(document.createElement('br'));
        return;
      }
      if (tag === 'a') {
        const href = node.getAttribute('href') || '';
        const safe = /^https?:\/\//i.test(href);
        const anchor = safe ? document.createElement('a') : document.createDocumentFragment();
        if (safe) {
          anchor.href = href;
          anchor.target = '_blank';
          anchor.rel = 'noopener noreferrer';
        }
        appendChildren(node, anchor);
        target.appendChild(anchor);
        return;
      }
      // Unknown element: drop the tag, keep its (recursively sanitized) contents.
      appendChildren(node, target);
    });
  };
  appendChildren(parsed.body, out);
  return out;
}

function showDownloadBbox(bounds) {
  if (!highlightSource) return;
  highlightSource.clear();
  const [minLon, minLat, maxLon, maxLat] = bounds;
  const ring = [
    ol.proj.fromLonLat([minLon, minLat]),
    ol.proj.fromLonLat([maxLon, minLat]),
    ol.proj.fromLonLat([maxLon, maxLat]),
    ol.proj.fromLonLat([minLon, maxLat]),
    ol.proj.fromLonLat([minLon, minLat])
  ];
  const feature = new ol.Feature(new ol.geom.Polygon([ring]));
  highlightSource.addFeature(feature);
  map.getView().fit(feature.getGeometry(), { padding: [60, 60, 60, 60], duration: 400, maxZoom: 12 });
}

// ── Tile loaders that pass auth tokens ────────────────────────────────────────

function authTileLoadFunction(imageTile, src) {
  if (!auth.accessToken) {
    imageTile.getImage().src = src;
    return;
  }
  fetch(src, { headers: { Authorization: `Bearer ${auth.accessToken}` } })
    .then((r) => r.ok ? r.blob() : Promise.reject(new Error(`HTTP ${r.status}`)))
    .then((blob) => {
      const url = URL.createObjectURL(blob);
      const img = imageTile.getImage();
      img.onload = img.onerror = () => URL.revokeObjectURL(url);
      img.src = url;
    })
    .catch(() => imageTile.getImage().src = '');
}

function authVectorTileLoader(tile, url) {
  tile.setLoader(async (extent, resolution, projection) => {
    try {
      const headers = auth.accessToken
        ? { Authorization: `Bearer ${auth.accessToken}` }
        : {};
      const resp = await fetch(url, { headers });
      if (!resp.ok) {
        tile.setFeatures([]);
        return;
      }
      const buf = await resp.arrayBuffer();
      const format = tile.getFormat();
      tile.setFeatures(format.readFeatures(buf, { extent, featureProjection: projection }));
    } catch (e) {
      tile.setFeatures([]);
    }
  });
}

// ── Layer loading ─────────────────────────────────────────────────────────────

async function loadLayers() {
  const previous = layerSelect.value;
  layerSelect.innerHTML = '';
  layerMap = {};

  let layers = [];
  try {
    const resp = await authFetch(apiPath('/layers'));
    if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
    layers = await resp.json();
  } catch (e) {
    showToast('Failed to load layers', 'error');
  }

  // Alphabetical by display name, so a newly added layer is easy to find.
  layers.sort((a, b) =>
    (a.name || a.id || '').localeCompare(b.name || b.id || '', undefined, { sensitivity: 'base' })
  );
  layers.forEach((layer) => {
    const key = layer.id || layer.name;
    layerMap[key] = layer;
    // Raw vector (MVT) or elevation layers are data for a style, not pictures: they have nothing
    // to show as a base map.
    if (isRawDataLayer(layer)) return;
    const opt = document.createElement('option');
    opt.value = key;
    opt.textContent = layer.name || key;
    layerSelect.appendChild(opt);
  });

  refreshElevationSelect();
  await Promise.all(layers.filter(isPmtilesLayer).map(resolvePmtilesFormat));

  const selectable = layers.filter((l) => !isRawDataLayer(l));
  if (previous && layerMap[previous] && !isRawDataLayer(layerMap[previous])) {
    layerSelect.value = previous;
    switchLayer(previous);
  } else if (selectable.length > 0) {
    // Nothing chosen yet (page load): the default layer if this user can see it, else the first.
    const fallback = selectable[0].id || selectable[0].name;
    const initial = selectable.some((l) => (l.id || l.name) === DEFAULT_LAYER_ID)
      ? DEFAULT_LAYER_ID
      : fallback;
    layerSelect.value = initial;
    switchLayer(initial);
  }
}

/** Base layer shown when the page loads (falls back to the first layer when it is absent). */
const DEFAULT_LAYER_ID = 'imagery-wmts';

/**
 * Learns what a PMTiles layer holds. A PMTiles archive can carry vector or raster tiles, and only
 * the archive's header says which; the server reports it as the TileJSON `format`. Without this the
 * map would hand raster tiles to the MVT parser and draw nothing.
 */
async function resolvePmtilesFormat(layer) {
  const id = layer.id || layer.name;
  try {
    const resp = await authFetch(apiPath(`/layers/${encodeURIComponent(id)}/tilejson`));
    if (resp.ok) {
      const doc = await resp.json();
      layer.tileFormat = doc.format || 'pbf';
      return;
    }
  } catch (e) {
    // fall through
  }
  // Unreadable TileJSON (no archive open yet, or a permission problem): assume vector, which is
  // what every PMTiles layer was before raster archives were supported.
  layer.tileFormat = 'pbf';
}

// ── Named styles (?style=) ────────────────────────────────────────────────────

const STYLE_CHOICE_STORAGE_KEY = 'xyz-tile-cache.style-choice';

function loadStyleChoices() {
  try {
    return JSON.parse(localStorage.getItem(STYLE_CHOICE_STORAGE_KEY) || '{}') || {};
  } catch (e) {
    return {};
  }
}

function saveStyleChoice(layerId, style) {
  const choices = loadStyleChoices();
  choices[layerId] = style;
  localStorage.setItem(STYLE_CHOICE_STORAGE_KEY, JSON.stringify(choices));
}

/**
 * The styles a layer's tiles can be rendered in: a STYLE layer's variants, or the Protomaps
 * flavors of a PMTiles basemap. Fetched once per layer; `{ default, styles: [] }` for none.
 */
async function layerStyles(layer) {
  if (layer.styleInfo) return layer.styleInfo;
  const id = layer.id || layer.name;
  let info = { default: layer.sourceType === 'STYLE' ? 'default' : 'vector', styles: [] };
  if (layer.sourceType === 'STYLE' || isPmtilesLayer(layer)) {
    try {
      const resp = await authFetch(apiPath(`/layers/${encodeURIComponent(id)}/styles`));
      if (resp.ok) info = await resp.json();
    } catch (e) {
      // no picker
    }
  }
  layer.styleInfo = info;
  return info;
}

/** The style the map shows for a layer: the stored choice if the layer still has it. */
function currentStyle(name, layer) {
  const info = layer.styleInfo;
  if (!info) return null;
  const chosen = loadStyleChoices()[name];
  return chosen && chosen !== info.default && info.styles.includes(chosen) ? chosen : null;
}

/** Fills the style picker for the selected layer; hidden when it has nothing to pick. */
async function updateStylePicker(name, layer) {
  const info = await layerStyles(layer);
  if (layerSelect.value !== name) return; // switched away meanwhile
  const options = info.default === 'vector' && info.styles.length
    ? ['vector', ...info.styles]
    : info.styles;
  const show = options.length > 1;
  styleSelect.classList.toggle('hidden', !show);
  styleSelectLabel.classList.toggle('hidden', !show);
  styleSelect.replaceChildren(
    ...options.map((s) => {
      const opt = document.createElement('option');
      opt.value = s;
      opt.textContent = s === 'vector' ? 'Vector' : s.charAt(0).toUpperCase() + s.slice(1);
      return opt;
    })
  );
  styleSelect.value = currentStyle(name, layer) || info.default;
}

function switchLayer(name) {
  const layer = layerMap[name] || {};
  if (!layer.styleInfo) {
    // Learn the layer's styles first, then draw it in the stored choice.
    styleSelect.classList.add('hidden');
    styleSelectLabel.classList.add('hidden');
    layerStyles(layer).then(() => {
      if (layerSelect.value === name) switchLayer(name);
    });
  } else {
    updateStylePicker(name, layer);
  }
  const style = currentStyle(name, layer);
  if (style) {
    switchToRenderedStyle(name, layer, style);
  } else if (isPmtilesLayer(layer)) {
    if ((layer.tileFormat || 'pbf') === 'pbf') {
      switchToVectorPmtiles(name, layer);
    } else {
      switchToRasterPmtiles(name, layer);
    }
  } else if (layer.sourceType === 'STYLE') {
    // Drawn on demand by the renderer from the layer's style. tileSize is in CSS pixels; @2x
    // tiles carry twice the pixels for high-DPI screens.
    setMapTileLayer(
      new ol.layer.Tile({
        source: new ol.source.XYZ({
          url: apiPath(`/tilesZYX/${encodeURIComponent(name)}/{z}/{y}/{x}.${layer.format || 'png'}`),
          crossOrigin: 'anonymous',
          tileSize: layer.tileSize || 256,
          tilePixelRatio: layer.scale > 1 ? layer.scale : 1,
          maxZoom: layer.maxZoom || 22,
          tileLoadFunction: authTileLoadFunction
        })
      })
    );
  } else {
    setMapTileLayer(
      new ol.layer.Tile({
        source: new ol.source.XYZ({
          url: apiPath(`/tilesZYX/${encodeURIComponent(name)}/{z}/{y}/{x}.png`),
          crossOrigin: 'anonymous',
          tileLoadFunction: authTileLoadFunction
        })
      })
    );
  }
  updateAttribution(layer.attribution || '');
}

/** A STYLE variant or a PMTiles flavor: raster tiles drawn by the server's renderer. */
function switchToRenderedStyle(name, layer, style) {
  const isStyleLayer = layer.sourceType === 'STYLE';
  const ext = isStyleLayer ? (layer.format || 'png') : 'png';
  setMapTileLayer(
    new ol.layer.Tile({
      source: new ol.source.XYZ({
        url: apiPath(
          `/tilesZYX/${encodeURIComponent(name)}/{z}/{y}/{x}.${ext}?style=${encodeURIComponent(style)}`
        ),
        crossOrigin: 'anonymous',
        tileSize: isStyleLayer ? (layer.tileSize || 256) : 256,
        tilePixelRatio: isStyleLayer && layer.scale > 1 ? layer.scale : 1,
        maxZoom: isStyleLayer ? (layer.maxZoom || 22) : 22,
        tileLoadFunction: authTileLoadFunction
      })
    })
  );
}

/** A PMTiles layer whose archive holds raster tiles is drawn like any other raster source. */
function switchToRasterPmtiles(name, layer) {
  const ext = layer.tileFormat || 'png';
  setMapTileLayer(
    new ol.layer.Tile({
      source: new ol.source.XYZ({
        url: apiPath(`/tilesZYX/${encodeURIComponent(name)}/{z}/{y}/{x}.${ext}`),
        crossOrigin: 'anonymous',
        maxZoom: layer.maxZoom || 15,
        tileLoadFunction: authTileLoadFunction
      })
    })
  );
}

function switchToVectorPmtiles(name, layer) {
  const source = new ol.source.VectorTile({
    url: apiPath('/tilesZYX/' + encodeURIComponent(name) + '/{z}/{y}/{x}.mvt'),
    format: new ol.format.MVT(),
    maxZoom: layer.maxZoom || 14
  });
  source.setTileLoadFunction(authVectorTileLoader);
  setMapTileLayer(
    new ol.layer.VectorTile({
      declutter: true,
      source,
      style: vectorStyleFn
    })
  );
}

// ── Vector tile style (Protomaps LIGHT theme) ─────────────────────────────────

const EARTH_STYLE = new ol.style.Style({ fill: new ol.style.Fill({ color: '#e2dfda' }), zIndex: 1 });

const WATER_STYLE = new ol.style.Style({
  fill: new ol.style.Fill({ color: '#80deea' }),
  zIndex: 3
});

const TRANSIT_RAIL = new ol.style.Style({
  stroke: new ol.style.Stroke({ color: '#a7b1b3', width: 1.5 }),
  zIndex: 6
});
const TRANSIT_OTHER = new ol.style.Style({
  stroke: new ol.style.Stroke({ color: '#a7b1b3', width: 1, lineDash: [6, 4] }),
  zIndex: 6
});

const BOUNDARY_COUNTRY = new ol.style.Style({
  stroke: new ol.style.Stroke({ color: '#adadad', width: 1.5, lineDash: [8, 4] }),
  zIndex: 7
});
const BOUNDARY_REGION = new ol.style.Style({
  stroke: new ol.style.Stroke({ color: '#adadad', width: 1, lineDash: [8, 6] }),
  zIndex: 7
});

const LANDUSE_COLORS = {
  park: '#9cd3b4',            grass: '#9cd3b4',            meadow: '#9cd3b4',
  village_green: '#9cd3b4',   recreation_ground: '#9cd3b4', garden: '#9cd3b4',
  national_park: '#9cd3b4',   protected_area: '#9cd3b4',   nature_reserve: '#9cd3b4',
  golf_course: '#9cd3b4',     cemetery: '#cfddd5',
  forest: '#a0d9a0',          wood: '#a0d9a0',
  scrub: '#99d2bb',
  farmland: '#e2dfda',        farm: '#e2dfda',             allotments: '#cfddd5',
  farmyard: '#e2dfda',
  industrial: '#d1dde1',      commercial: '#e2dfda',       retail: '#e2dfda',
  residential: '#e3e0d4',     pedestrian: '#e3e0d4',
  school: '#e4ded7',          college: '#e4ded7',          university: '#e4ded7',
  hospital: '#e4dad9',        clinic: '#e4dad9',
  beach: '#e8e4d0',           sand: '#e8e4d0',
  wetland: '#9cd3b4',         marsh: '#9cd3b4',
  parking: '#e0e0e0',         aerodrome: '#dadbdf',        military: '#dcdcdc',
  zoo: '#c6dcdc'
};

// Colors match OSM Carto standard stylesheet
const ROAD_SPECS = {
  highway:       { fill: '#e892a2', case_: '#c0516b', base: 6 },
  motorway:      { fill: '#e892a2', case_: '#c0516b', base: 6 },
  motorway_link: { fill: '#e892a2', case_: '#c0516b', base: 4 },
  trunk:         { fill: '#f9b29c', case_: '#c84816', base: 5 },
  trunk_link:    { fill: '#f9b29c', case_: '#c84816', base: 3.5 },
  primary:       { fill: '#fcd966', case_: '#a06b00', base: 4.5 },
  primary_link:  { fill: '#fcd966', case_: '#a06b00', base: 3 },
  major_road:    { fill: '#fcd966', case_: '#a06b00', base: 4.5 },
  secondary:     { fill: '#f7fabf', case_: '#707d05', base: 3.5 },
  secondary_link:{ fill: '#f7fabf', case_: '#707d05', base: 2.5 },
  tertiary:      { fill: '#ffffff', case_: '#8f8f8f', base: 3 },
  tertiary_link: { fill: '#ffffff', case_: '#8f8f8f', base: 2 },
  minor_road:    { fill: '#ffffff', case_: '#c0c0c0', base: 2 },
  residential:   { fill: '#ffffff', case_: '#c0c0c0', base: 2 },
  service:       { fill: '#f5f5f5', case_: '#d0d0d0', base: 1 },
  track:         { fill: '#a0a0a0', case_: null, base: 1.5, dash: [6, 3] },
  path:          { fill: '#a0a0a0', case_: null, base: 1,   dash: [4, 3] },
  footway:       { fill: '#a0a0a0', case_: null, base: 1,   dash: [4, 2] },
  cycleway:      { fill: '#6699cc', case_: null, base: 1,   dash: [4, 4] },
  ferry:         { fill: '#80deea', case_: null, base: 1.5, dash: [12, 6] }
};

const MAIN_ROAD_KINDS = new Set(['highway', 'motorway', 'trunk', 'major_road', 'primary']);
const HIGH_ZOOM_KINDS = new Set(['path', 'footway', 'cycleway', 'service', 'residential']);

// zIndex bands: cases 10-17, fills 20-27, labels 30-37
const ROAD_IMPORTANCE = {
  highway: 7, motorway: 7,
  trunk: 6,   major_road: 6,
  motorway_link: 5, trunk_link: 5, primary: 5,
  primary_link: 4,
  secondary: 3, secondary_link: 3,
  tertiary: 2, tertiary_link: 2,
  minor_road: 1, residential: 1,
  service: 0, track: 0, path: 0, footway: 0, cycleway: 0, ferry: 0
};

function roadStyles(kind, z) {
  if (z < 5 && !MAIN_ROAD_KINDS.has(kind)) return null;
  if (z < 7 && !MAIN_ROAD_KINDS.has(kind) && kind !== 'secondary') return null;
  if (z < 10 && HIGH_ZOOM_KINDS.has(kind)) return null;

  const spec = ROAD_SPECS[kind] || ROAD_SPECS['minor_road'];
  const scale = z >= 15 ? 2.0 : z >= 14 ? 1.4 : z >= 12 ? 0.9 : z >= 10 ? 0.55 : z >= 8 ? 0.4 : z >= 6 ? 0.3 : 0.2;
  const fillWidth = spec.base * scale;
  const importance = ROAD_IMPORTANCE[kind] ?? 0;

  if (spec.dash) {
    return new ol.style.Style({
      stroke: new ol.style.Stroke({ color: spec.fill, width: fillWidth, lineDash: spec.dash }),
      zIndex: 20 + importance
    });
  }

  const caseWidth = fillWidth + (z >= 12 ? 2.5 : 1.5);
  return [
    new ol.style.Style({ stroke: new ol.style.Stroke({ color: spec.case_, width: caseWidth }), zIndex: 10 + importance }),
    new ol.style.Style({ stroke: new ol.style.Stroke({ color: spec.fill, width: fillWidth }), zIndex: 20 + importance })
  ];
}

function getLabel(feature) {
  return feature.get('name:en') || feature.get('name');
}

// Protomaps provides kind (broad: 'highway','major_road','minor_road') and
// kind_detail (specific: 'motorway','trunk','primary'...). Check both so the
// thresholds work regardless of which field carries the road classification.
function roadLabelMinZoom(kind, kindDetail) {
  if (HIGH_ZOOM_KINDS.has(kind) || HIGH_ZOOM_KINDS.has(kindDetail)) return 14;
  if (MAIN_ROAD_KINDS.has(kind) || MAIN_ROAD_KINDS.has(kindDetail)) return 8;
  if (kind === 'secondary' || kindDetail === 'secondary' ||
      kind === 'secondary_link' || kindDetail === 'secondary_link') return 10;
  return 12;
}

function roadNameStyle(feature, z) {
  const name = getLabel(feature);
  if (!name) return null;
  const kind = feature.get('kind') || '';
  const kindDetail = feature.get('kind_detail') || '';
  if (z < roadLabelMinZoom(kind, kindDetail)) return null;
  const importance = ROAD_IMPORTANCE[kind] ?? ROAD_IMPORTANCE[kindDetail] ?? 0;
  const fontSize = z >= 14 ? 11 : 10;
  return new ol.style.Style({
    text: new ol.style.Text({
      text: name,
      font: `${fontSize}px Arial, sans-serif`,
      fill: new ol.style.Fill({ color: '#555' }),
      stroke: new ol.style.Stroke({ color: '#ffffff', width: 3 }),
      placement: 'line',
      overflow: false
    }),
    zIndex: 30 + importance
  });
}

// Route number shields (ref property). Protomaps includes ref on highway features
// at low zoom levels, so shields can appear from z6 for major roads.
// Uses backgroundFill/backgroundStroke to create a badge appearance.
function roadShieldStyle(feature, z, kind, kindDetail) {
  const ref = feature.get('ref');
  if (!ref) return null;
  const isMain = MAIN_ROAD_KINDS.has(kind) || MAIN_ROAD_KINDS.has(kindDetail);
  const isTrunkish = kind === 'trunk' || kindDetail === 'trunk' ||
                     kind === 'highway' || kindDetail === 'motorway';
  if (isMain && z < 6) return null;
  if (!isMain && z < 10) return null;

  const spec = ROAD_SPECS[kindDetail] || ROAD_SPECS[kind] || ROAD_SPECS['minor_road'];
  // Pick text color: dark on light fills (yellow/white), light on dark fills
  const textColor = (spec.fill === '#e892a2' || spec.fill === '#f9b29c') ? '#ffffff' : '#333333';

  return new ol.style.Style({
    text: new ol.style.Text({
      text: String(ref),
      font: `bold ${z >= 10 ? 10 : 9}px Arial, sans-serif`,
      fill: new ol.style.Fill({ color: textColor }),
      backgroundFill: new ol.style.Fill({ color: spec.fill }),
      backgroundStroke: new ol.style.Stroke({ color: spec.case_ || '#999', width: 1 }),
      padding: [1, 3, 1, 3],
      placement: 'point',
      overflow: true
    }),
    zIndex: 38 + (ROAD_IMPORTANCE[kind] ?? ROAD_IMPORTANCE[kindDetail] ?? 0)
  });
}

const PLACE_SPECS = {
  continent:     { minZ: 0,  maxSize: 16, minSize: 13, weight: '700', color: '#a3a3a3', upper: true },
  macroregion:   { minZ: 2,  maxSize: 14, minSize: 12, weight: '600', color: '#b3b3b3', upper: true },
  country:       { minZ: 1,  maxSize: 18, minSize: 13, weight: '700', color: '#a3a3a3', upper: true },
  region:        { minZ: 4,  maxSize: 15, minSize: 12, weight: '600', color: '#b3b3b3', upper: true },
  state:         { minZ: 4,  maxSize: 15, minSize: 12, weight: '600', color: '#b3b3b3', upper: true },
  province:      { minZ: 4,  maxSize: 15, minSize: 12, weight: '600', color: '#b3b3b3', upper: true },
  county:        { minZ: 7,  maxSize: 13, minSize: 11, weight: '500', color: '#999999', upper: true },
  macrocounty:   { minZ: 6,  maxSize: 13, minSize: 11, weight: '500', color: '#b3b3b3', upper: true },
  city:          { minZ: 3,  maxSize: 18, minSize: 14, weight: '700', color: '#5c5c5c' },
  town:          { minZ: 8,  maxSize: 14, minSize: 12, weight: '500', color: '#5c5c5c' },
  village:       { minZ: 11, maxSize: 12, minSize: 11, weight: '400', color: '#5c5c5c' },
  hamlet:        { minZ: 12, maxSize: 11, minSize: 10, weight: '400', color: '#7c7c7c' },
  suburb:        { minZ: 12, maxSize: 12, minSize: 11, weight: '400', color: '#8f8f8f' },
  neighborhood:  { minZ: 13, maxSize: 11, minSize: 10, weight: '400', color: '#8f8f8f' },
  neighbourhood: { minZ: 13, maxSize: 11, minSize: 10, weight: '400', color: '#8f8f8f' },
  locality:      { minZ: 3,  maxSize: 16, minSize: 10, weight: '400', color: '#5c5c5c' }
};

// Protomaps encodes all settlements (cities, towns, villages) as kind=locality and
// uses pmap:min_zoom per-feature to distinguish importance (2=major city, 12=hamlet).
// Tiles are already filtered by zoom, so defaulting to 2 is safe — at z5 only major
// cities are present in the tile data at all.
function localityStyle(feature, z, name) {
  const featureMinZ = feature.get('pmap:min_zoom') ?? feature.get('min_zoom') ?? 2;
  if (z < featureMinZ) return null;
  const importance = Math.max(0, 12 - featureMinZ);
  const fontSize = Math.round(10 + importance * 0.55 + Math.min(1, (z - featureMinZ) / 4) * 3);
  const weight = featureMinZ <= 4 ? '700' : featureMinZ <= 7 ? '600' : featureMinZ <= 9 ? '500' : '400';
  const color = featureMinZ <= 7 ? '#4a4a4a' : '#5c5c5c';
  return new ol.style.Style({
    text: new ol.style.Text({
      text: name,
      font: `${weight} ${fontSize}px Arial, sans-serif`,
      fill: new ol.style.Fill({ color }),
      stroke: new ol.style.Stroke({ color: '#e0e0e0', width: 3 }),
      overflow: true,
      placement: 'point'
    })
  });
}

function placeStyle(feature, z) {
  const name = getLabel(feature);
  if (!name) return null;
  const kind = feature.get('kind') || '';

  // Protomaps uses locality for all settlements; delegate to per-feature zoom
  if (kind === 'locality' || kind === 'neighbourhood' || kind === 'neighborhood') {
    return localityStyle(feature, z, name);
  }

  const spec = PLACE_SPECS[kind];
  if (!spec) return null;
  if (z < spec.minZ) return null;

  const t = Math.min(1, (z - spec.minZ) / 4);
  const fontSize = Math.round(spec.minSize + t * (spec.maxSize - spec.minSize));

  return new ol.style.Style({
    text: new ol.style.Text({
      text: spec.upper ? name.toUpperCase() : name,
      font: `${spec.weight} ${fontSize}px Arial, sans-serif`,
      fill: new ol.style.Fill({ color: spec.color }),
      stroke: new ol.style.Stroke({ color: '#e0e0e0', width: 3 }),
      overflow: true,
      placement: 'point'
    })
  });
}

function buildingStyle(feature, z) {
  if (z < 13) return null;
  const alpha = Math.min(1, 0.55 + (z - 13) * 0.25).toFixed(2);
  const styles = [
    new ol.style.Style({
      fill: new ol.style.Fill({ color: `rgba(210,200,185,${alpha})` }),
      stroke: new ol.style.Stroke({ color: `rgba(120,105,90,${alpha})`, width: 1 }),
      zIndex: 8
    })
  ];
  if (z >= 15) {
    const name = getLabel(feature);
    if (name) {
      styles.push(new ol.style.Style({
        text: new ol.style.Text({
          text: name,
          font: '10px Arial, sans-serif',
          fill: new ol.style.Fill({ color: '#555' }),
          stroke: new ol.style.Stroke({ color: 'rgba(255,255,255,0.85)', width: 2 }),
          overflow: true
        })
      }));
    }
  }
  if (z >= 17) {
    const hnum = feature.get('housenumber') || feature.get('addr:housenumber');
    if (hnum) {
      styles.push(new ol.style.Style({
        text: new ol.style.Text({
          text: String(hnum),
          font: '9px Arial, sans-serif',
          fill: new ol.style.Fill({ color: '#888' }),
          stroke: new ol.style.Stroke({ color: 'rgba(255,255,255,0.9)', width: 2 }),
          overflow: true
        })
      }));
    }
  }
  return styles;
}

function vectorStyleFn(feature, resolution) {
  const z = Math.log2(156543.03392804103 / resolution);
  const layerName = feature.get('layer');
  const kind = feature.get('kind') || '';

  switch (layerName) {
    case 'earth':     return EARTH_STYLE;
    case 'landuse': {
      const color = LANDUSE_COLORS[kind];
      return color ? new ol.style.Style({ fill: new ol.style.Fill({ color }), zIndex: 2 }) : null;
    }
    case 'water': {
      const wname = getLabel(feature);
      if (!wname || z < 6) return WATER_STYLE;
      return [
        WATER_STYLE,
        new ol.style.Style({
          text: new ol.style.Text({
            text: wname,
            font: `italic ${z >= 10 ? 11 : 10}px Arial, sans-serif`,
            fill: new ol.style.Fill({ color: '#728dd4' }),
            stroke: new ol.style.Stroke({ color: 'rgba(255,255,255,0.85)', width: 2 }),
            overflow: true
          })
        })
      ];
    }
    case 'roads': {
      const kindDetail = feature.get('kind_detail') || '';
      const geomStyle = roadStyles(kind, z);
      const nameStyle = roadNameStyle(feature, z);
      const shieldStyle = roadShieldStyle(feature, z, kind, kindDetail);
      if (!geomStyle && !nameStyle && !shieldStyle) return null;
      const arr = Array.isArray(geomStyle) ? [...geomStyle] : (geomStyle ? [geomStyle] : []);
      if (nameStyle) arr.push(nameStyle);
      if (shieldStyle) arr.push(shieldStyle);
      return arr.length === 1 ? arr[0] : arr;
    }
    case 'buildings': return buildingStyle(feature, z);
    case 'places':    return placeStyle(feature, z);
    case 'pois': {
      if (z < 14) return null;
      const hnum = feature.get('housenumber');
      if (hnum && z >= 17) {
        return new ol.style.Style({
          text: new ol.style.Text({
            text: String(hnum),
            font: '9px Arial, sans-serif',
            fill: new ol.style.Fill({ color: '#888' }),
            stroke: new ol.style.Stroke({ color: 'rgba(255,255,255,0.9)', width: 2 }),
            overflow: true
          })
        });
      }
      const pname = getLabel(feature);
      if (!pname) return null;
      return new ol.style.Style({
        text: new ol.style.Text({
          text: pname,
          font: '10px Arial, sans-serif',
          fill: new ol.style.Fill({ color: '#5c5c5c' }),
          stroke: new ol.style.Stroke({ color: '#e0e0e0', width: 2.5 }),
          overflow: true
        })
      });
    }
    case 'addresses': {
      if (z < 17) return null;
      const hnum = feature.get('housenumber');
      if (!hnum) return null;
      return new ol.style.Style({
        text: new ol.style.Text({
          text: String(hnum),
          font: '9px Arial, sans-serif',
          fill: new ol.style.Fill({ color: '#888' }),
          stroke: new ol.style.Stroke({ color: 'rgba(255,255,255,0.9)', width: 2 }),
          overflow: true
        })
      });
    }
    case 'transit':
      return (kind === 'rail' || kind === 'subway') ? TRANSIT_RAIL : TRANSIT_OTHER;
    case 'boundaries':
      if (z < 3) return null;
      return kind === 'country' ? BOUNDARY_COUNTRY : BOUNDARY_REGION;
    default:          return null;
  }
}

// ── Draw interaction ──────────────────────────────────────────────────────────

function toggleDraw() {
  if (drawActive) {
    cancelDraw();
  } else {
    startDraw();
  }
}

function startDraw() {
  drawSource.clear();

  drawInteraction = new ol.interaction.Draw({
    source: drawSource,
    type: 'Circle',
    geometryFunction: ol.interaction.Draw.createBox()
  });

  drawInteraction.on('drawend', onDrawEnd);
  map.addInteraction(drawInteraction);
  drawActive = true;
  drawBtn.textContent = 'Cancel Draw';
  drawBtn.classList.add('active');
}

function cancelDraw() {
  if (drawInteraction) {
    map.removeInteraction(drawInteraction);
    drawInteraction = null;
  }
  drawSource.clear();
  drawActive = false;
  drawBtn.textContent = 'Draw Preload';
  drawBtn.classList.remove('active');
}

function onDrawEnd(event) {
  map.removeInteraction(drawInteraction);
  drawInteraction = null;
  drawActive = false;
  drawBtn.textContent = 'Draw Preload';
  drawBtn.classList.remove('active');

  const extent = event.feature.getGeometry().getExtent();
  const [west, south] = ol.proj.toLonLat([extent[0], extent[1]]);
  const [east, north] = ol.proj.toLonLat([extent[2], extent[3]]);

  pendingBbox = { north, south, east, west };
  showPreloadModal();
}

// ── Preload modal ─────────────────────────────────────────────────────────────

function showPreloadModal() {
  const { north, south, east, west } = pendingBbox;
  bboxDisplay.textContent =
    `N ${north.toFixed(4)}  S ${south.toFixed(4)}\nE ${east.toFixed(4)}  W ${west.toFixed(4)}`;
  zoomSlider.value = 15;
  zoomValue.textContent = '15';
  buildPreloadLayerCheckboxes();
  updatePreloadEstimates();
  preloadOverlay.classList.remove('hidden');
}

function hidePreloadModal() {
  preloadOverlay.classList.add('hidden');
  drawSource.clear();
  pendingBbox = null;
  preloadNameInput.value = '';
  preloadAllowedUsers.value = '';
  preloadAllowedGroups.value = '';
}

/**
 * True when a layer has an upstream to fetch more tiles from.
 *
 * <p>A layer with no source URL is already complete: an uploaded PMTiles archive holds what it
 * holds, and a tiled GeoTIFF has nowhere to go for more. Offering either for preload asks the
 * server for something it will refuse.
 */
function canPreload(layer) {
  // A STYLE layer's urlTemplate is its style; preloading it fills the tile sources the style uses.
  return !!(layer && typeof layer.urlTemplate === 'string' && layer.urlTemplate.trim());
}

/**
 * True for a layer holding raw data rather than images: MVT vector tiles (.pbf) in an XYZ layer, or
 * a raster-dem (encoded elevation) of any type. Mirrors XyzLayer.isVectorTiles() and
 * Layer.demEncoding() on the server.
 */
function isRawDataLayer(layer) {
  if (isDemLayer(layer)) return true;
  if (!layer || (layer.sourceType && layer.sourceType !== 'XYZ')) return false;
  const info = layer.sourceInfo || {};
  if (info.format === 'pbf') return true;
  const url = (layer.urlTemplate || '').toLowerCase().split('?')[0];
  return url.endsWith('.pbf') || url.endsWith('.mvt');
}

/** The elevation encoding of a DEM layer (`terrarium` / `mapbox`), or null for other layers. */
function demEncodingOf(layer) {
  if (!layer) return null;
  return layer.encoding || (layer.sourceInfo && layer.sourceInfo.encoding) || null;
}

function isDemLayer(layer) {
  return !!demEncodingOf(layer);
}

/** `{min, max}` metres of the data behind an elevation layer, or null when not recorded. */
function sourceResolutionOf(layer) {
  if (!layer) return null;
  return layer.sourceResolution || (layer.sourceInfo && layer.sourceInfo.sourceResolution) || null;
}

function formatResolutionRange(r) {
  const fmt = (v) => (v >= 10 ? Math.round(v) : Math.round(v * 10) / 10).toString();
  return r.min === r.max ? `${fmt(r.min)} m` : `${fmt(r.min)}\u2013${fmt(r.max)} m`;
}

/** The source-resolution fields only apply to elevation layers. */
function updateSourceResolutionRow() {
  const show = !lfEncodingRow.classList.contains('hidden') && !!lfEncoding.value;
  lfSourceResRow.classList.toggle('hidden', !show);
}

/**
 * The form's source resolution: `{min, max}`, null when both fields are empty, or undefined (after a
 * toast) when invalid. One value alone means uniform data (min = max).
 */
function readSourceResolution() {
  const min = lfSourceResMin.value.trim() === '' ? null : Number(lfSourceResMin.value);
  const max = lfSourceResMax.value.trim() === '' ? null : Number(lfSourceResMax.value);
  if (min === null && max === null) return null;
  const range = { min: min ?? max, max: max ?? min };
  if (!(range.min > 0) || !(range.max >= range.min)) {
    showToast('Source resolution needs 0 < min \u2264 max (metres)', 'error');
    return undefined;
  }
  return range;
}

// ── Elevation under the cursor ────────────────────────────────────────────────

const ELEVATION_CHOICE_STORAGE_KEY = 'xyz-tile-cache.elevation-layer';
let elevationTimer = null;
let elevationAbort = null;
let elevationSeq = 0;

/** Lists the DEM layers in the toolbar's Elevation picker; hidden when there are none. */
function refreshElevationSelect() {
  const dems = Object.values(layerMap)
    .filter(isDemLayer)
    .sort((a, b) => (a.name || a.id || '').localeCompare(b.name || b.id || '', undefined, { sensitivity: 'base' }));
  const show = dems.length > 0;
  elevationSelect.classList.toggle('hidden', !show);
  elevationSelectLabel.classList.toggle('hidden', !show);
  const saved = localStorage.getItem(ELEVATION_CHOICE_STORAGE_KEY) || '';
  elevationSelect.replaceChildren(
    new Option('Off', ''),
    ...dems.map((l) => new Option(l.name || l.id, l.id || l.name))
  );
  elevationSelect.value = dems.some((l) => (l.id || l.name) === saved) ? saved : '';
  if (!elevationSelect.value) hideElevationReadout();
}

function onElevationPointer(evt) {
  if (evt.dragging) return;
  const [lng, lat] = ol.proj.toLonLat(evt.coordinate);
  scheduleElevationLookup(lat, lng);
}

/**
 * Shows the Elevation picker's height at lat/lng once the pointer settles. `extra` is appended to
 * the readout (the 3D view passes the height its renderer drew there, for comparison).
 */
function scheduleElevationLookup(lat, lng, extra = '') {
  const id = elevationSelect && elevationSelect.value;
  if (!id) return;
  clearTimeout(elevationTimer);
  // Ask once the pointer settles rather than on every pixel of movement.
  elevationTimer = setTimeout(() => fetchElevation(id, lat, wrapLongitude(lng), extra), 120);
}

function wrapLongitude(lng) {
  return ((((lng + 180) % 360) + 360) % 360) - 180;
}

async function fetchElevation(id, lat, lng, extra = '') {
  if (elevationAbort) elevationAbort.abort();
  elevationAbort = new AbortController();
  const seq = ++elevationSeq;
  const clampedLat = Math.max(-85.05, Math.min(85.05, lat));
  const location = `${clampedLat.toFixed(6)},${lng.toFixed(6)}`;
  try {
    const resp = await authFetch(
      apiPath(`/v1/${encodeURIComponent(id)}?locations=${encodeURIComponent(location)}`),
      { signal: elevationAbort.signal }
    );
    if (seq !== elevationSeq) return;
    if (!resp.ok) {
      showElevationReadout('Elevation unavailable', clampedLat, lng);
      return;
    }
    const doc = await resp.json();
    if (seq !== elevationSeq) return;
    const result = doc.results && doc.results[0];
    const h = result ? result.elevation : null;
    showElevationReadout((h == null ? 'No data' : formatHeight(h)) + extra, clampedLat, lng);
  } catch (e) {
    if (e.name !== 'AbortError' && seq === elevationSeq) {
      showElevationReadout('Elevation unavailable', clampedLat, lng);
    }
  }
}

function formatHeight(h) {
  return `${h.toLocaleString(undefined, { minimumFractionDigits: 1, maximumFractionDigits: 1 })} m`;
}

function showElevationReadout(text, lat, lng) {
  if (!elevationReadout || !elevationSelect.value) return;
  elevationReadout.textContent = `${text} \u00b7 ${lat.toFixed(5)}, ${lng.toFixed(5)}`;
  elevationReadout.classList.remove('hidden');
}

function hideElevationReadout() {
  clearTimeout(elevationTimer);
  if (elevationAbort) elevationAbort.abort();
  elevationSeq++;
  if (elevationReadout) elevationReadout.classList.add('hidden');
}

function buildPreloadLayerCheckboxes() {
  preloadLayersContainer.innerHTML = '';
  const vectorIds = Object.keys(layerMap).filter(
    (id) => isPmtilesLayer(layerMap[id]) && canPreload(layerMap[id])
  );
  vectorIds.forEach((id) => {
    appendPreloadLayerRow(id, layerMap[id].name || id, { recommended: true, checked: vectorIds.length === 1 });
  });
  Object.keys(layerMap).forEach((id) => {
    const layer = layerMap[id];
    if (isPmtilesLayer(layer)) return;
    // Covers LOCAL, whose urlTemplate is always null, as well as any other source-less layer.
    if (!canPreload(layer)) return;
    if (layerHasTimeComponent(layer)) return;
    // Shown but not selectable, so the user learns why a layer they expect is missing.
    const forbidden = !preloadAllowed(layer);
    appendPreloadLayerRow(id, layer.name || id, {
      recommended: false,
      checked: false,
      disabledReason: forbidden
        ? "This source's terms forbid bulk downloads (policy.preloadAllowed: false). " +
          'Tiles you view on the map are still cached.'
        : null,
    });
  });
}

/** Mirrors LayerPolicy.isPreloadAllowed() on the server. */
function preloadAllowed(layer) {
  return !(layer && layer.policy && layer.policy.preloadAllowed === false);
}

/**
 * True for a PMTiles-backed layer. The source type was renamed from VECTOR_PMTILES to PMTILES when
 * raster archives became supported; both are accepted so a layer list served by an older instance,
 * or read from a layers.json not yet rewritten, still classifies correctly.
 */
function isPmtilesLayer(layer) {
  const type = layer && layer.sourceType;
  return type === 'PMTILES' || type === 'VECTOR_PMTILES';
}

function layerHasTimeComponent(layer) {
  if (!layer) return false;
  // Mirrors Layer.doesUrlHaveTime() on the server: a dimension flag, or a {time} placeholder.
  if (layer.wmtsTime === true || layer.wmsTime === true) return true;
  return typeof layer.urlTemplate === 'string' && layer.urlTemplate.includes('{time}');
}

function appendPreloadLayerRow(key, label, { recommended, checked, disabledReason = null }) {
  const row = document.createElement('div');
  row.className = 'preload-layer-row' + (disabledReason ? ' preload-layer-disabled' : '');
  row.dataset.key = key;
  const id = `preload-layer-${cssEscape(key)}`;
  row.innerHTML =
    `<input type="checkbox" id="${id}" ${checked && !disabledReason ? 'checked' : ''} ` +
    `${disabledReason ? 'disabled' : ''}>` +
    `<label for="${id}">${escapeHtml(label)}</label>` +
    (recommended ? '<span class="recommended-tag">Recommended</span>' : '') +
    (disabledReason ? '<span class="recommended-tag not-allowed-tag">Preload not allowed</span>' : '') +
    '<span class="tile-estimate"></span>';
  if (disabledReason) row.title = disabledReason;
  row.querySelector('input').addEventListener('change', updatePreloadEstimates);
  preloadLayersContainer.appendChild(row);
}

function getSelectedPreloadLayerKeys() {
  return Array.from(preloadLayersContainer.querySelectorAll('input[type="checkbox"]:checked'))
    .map((el) => el.parentElement.dataset.key);
}

function updatePreloadEstimates() {
  if (!pendingBbox) return;
  const maxZoom = parseInt(zoomSlider.value, 10);
  let xyzSelected = false;

  preloadLayersContainer.querySelectorAll('.preload-layer-row').forEach((row) => {
    const key = row.dataset.key;
    const checked = row.querySelector('input').checked;
    const estimateEl = row.querySelector('.tile-estimate');

    if (isPmtilesLayer(layerMap[key])) {
      estimateEl.textContent = '';
      return;
    }

    if (!checked) {
      estimateEl.textContent = '';
      estimateEl.classList.remove('high');
      return;
    }

    xyzSelected = true;
    const layer = layerMap[key];
    const cap = layer && Number.isFinite(layer.maxZoom) ? Math.min(maxZoom, layer.maxZoom) : maxZoom;
    const count = countTilesInBbox(pendingBbox, cap);
    estimateEl.textContent = `~${formatTileCount(count)} tiles`;
    estimateEl.classList.toggle('high', count >= 100000);
  });

  preloadWarningRow.classList.toggle('hidden', !xyzSelected);
}

function countTilesInBbox(bbox, maxZoom) {
  let total = 0;
  for (let z = 0; z <= maxZoom; z++) {
    const n = Math.pow(2, z);
    const xMin = clampTile(Math.floor((bbox.west + 180) / 360 * n), n);
    const xMax = clampTile(Math.floor((bbox.east + 180) / 360 * n), n);
    const yMin = clampTile(latToTileY(bbox.north, n), n);
    const yMax = clampTile(latToTileY(bbox.south, n), n);
    total += (xMax - xMin + 1) * (yMax - yMin + 1);
  }
  return total;
}

function latToTileY(lat, n) {
  const rad = lat * Math.PI / 180;
  return Math.floor((1 - Math.log(Math.tan(rad) + 1 / Math.cos(rad)) / Math.PI) / 2 * n);
}

function clampTile(v, n) {
  if (v < 0) return 0;
  if (v >= n) return n - 1;
  return v;
}

function formatTileCount(n) {
  if (n < 1000) return String(n);
  if (n < 1_000_000) return `${(n / 1000).toFixed(n < 10_000 ? 1 : 0)}K`;
  return `${(n / 1_000_000).toFixed(n < 10_000_000 ? 1 : 0)}M`;
}

function cssEscape(s) {
  return String(s).replace(/[^a-zA-Z0-9_-]/g, '_');
}

async function submitPreload() {
  if (!pendingBbox) return;
  if (!isAdmin()) {
    showToast('Admin role required', 'error');
    return;
  }

  const selected = getSelectedPreloadLayerKeys();
  if (selected.length === 0) {
    showToast('Select at least one layer', 'warning');
    return;
  }

  const maxZoomRaw = parseInt(zoomSlider.value, 10);
  const bbox = { ...pendingBbox };
  const name = preloadNameInput.value.trim() || null;

  const vectorKeys = selected.filter((k) => isPmtilesLayer(layerMap[k]));
  const xyzLayers = selected.filter((k) => !isPmtilesLayer(layerMap[k]));
  const vectorLayerId = vectorKeys.length > 0 ? vectorKeys[0] : null;
  const vectorMaxZoom = vectorLayerId && layerMap[vectorLayerId]
    ? (layerMap[vectorLayerId].maxZoom || VECTOR_MAX_ZOOM)
    : VECTOR_MAX_ZOOM;
  // A vector-only job can honestly report the vector cap. When raster layers are also selected,
  // send the raw slider so they preload to full zoom; the server caps the vector extract to the
  // vector layer's own maxZoom independently.
  const maxZoom = xyzLayers.length === 0 ? Math.min(maxZoomRaw, vectorMaxZoom) : maxZoomRaw;
  const allowedUsers = splitList(preloadAllowedUsers.value);
  const allowedGroups = splitList(preloadAllowedGroups.value);

  hidePreloadModal();

  try {
    const body = { name, boundingBox: bbox, maxZoom, layers: selected, allowedUsers, allowedGroups };
    const resp = await authFetch(apiPath('/preloads'), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body)
    });

    if (resp.status === 202) {
      showToast('Preload started', 'success');
      openDownloadsPanel();
      return;
    }
    if (resp.status === 409) showToast('A preload is already in progress', 'warning');
    else if (resp.status === 401 || resp.status === 403) showToast('Login required (admin role)', 'error');
    else if (resp.status === 503) showToast('Download directory not configured on server', 'error');
    else showToast(`Preload failed (${resp.status})`, 'error');
  } catch (e) {
    showToast('Network error submitting preload', 'error');
  }
}

// ── Downloads panel ───────────────────────────────────────────────────────────

function toggleDownloadsPanel() {
  if (downloadsPanel.classList.contains('open')) {
    closeDownloadsPanel();
  } else {
    openDownloadsPanel();
  }
}

function openDownloadsPanel() {
  downloadsPanel.classList.add('open');
  downloadsBtn.classList.add('active');
  loadDownloads();
  startDownloadPolling();
}

function closeDownloadsPanel() {
  downloadsPanel.classList.remove('open');
  downloadsBtn.classList.remove('active');
  preloadDeleteConfirm = null;
  if (highlightSource) highlightSource.clear();
  stopDownloadPolling();
}

function startDownloadPolling() {
  stopDownloadPolling();
  downloadsPollInterval = setInterval(loadDownloads, 5000);
}

function stopDownloadPolling() {
  if (downloadsPollInterval !== null) {
    clearInterval(downloadsPollInterval);
    downloadsPollInterval = null;
  }
}

async function loadDownloads() {
  // Stats ride along with the poll: a running preload is the main thing that moves the totals.
  await Promise.all([loadPreloads(), loadExportJobs(), loadStats()]);
}

/**
 * Re-fetch after a login/logout so the admin-only delete buttons appear or disappear immediately
 * instead of on the next 5s poll. The poll only runs while the panel is open, so neither does this.
 */
async function refreshDownloadsIfOpen() {
  preloadDeleteConfirm = null;
  if (downloadsPanel.classList.contains('open')) await loadDownloads();
}

async function loadPreloads() {
  try {
    const resp = await authFetch(apiPath('/preloads'));
    if (!resp.ok) {
      downloadsList.innerHTML = '<li class="empty-state">Preloads unavailable</li>';
      return;
    }
    renderDownloads(await resp.json());
  } catch (e) {
    downloadsList.innerHTML = '<li class="empty-state">Failed to load preloads</li>';
  }
}

async function loadExportJobs() {
  if (!isLoggedIn()) {
    exportsSection.classList.add('hidden');
    exportsList.innerHTML = '';
    return;
  }
  try {
    const resp = await authFetch(apiPath('/exports'));
    if (!resp.ok) {
      exportsSection.classList.add('hidden');
      return;
    }
    renderExportJobs(await resp.json());
  } catch (e) {
    exportsSection.classList.add('hidden');
  }
}

function renderExportJobs(jobs) {
  if (!jobs || jobs.length === 0) {
    exportsSection.classList.add('hidden');
    exportsList.innerHTML = '';
    return;
  }
  exportsSection.classList.remove('hidden');
  const statusLabels = { PENDING: 'Pending', RUNNING: 'Building…', DONE: 'Ready', FAILED: 'Failed' };
  exportsList.innerHTML = jobs.map((job) => {
    const statusLabel = statusLabels[job.status] || job.status;
    const statusClass = job.status.toLowerCase();
    const actionHtml = job.status === 'DONE'
      ? `<button class="export-download-btn" data-job-id="${escapeHtml(job.id)}" data-filename="${escapeHtml(job.filename || '')}">Download</button>`
      : job.status === 'FAILED' && job.error
        ? `<div class="export-error">${escapeHtml(job.error)}</div>`
        : '';
    return `<li class="export-item">
      <div class="export-item-header">
        <span class="export-filename">${escapeHtml(job.filename || job.id)}</span>
        <span class="export-status-badge ${statusClass}">${escapeHtml(statusLabel)}</span>
      </div>
      ${actionHtml}
    </li>`;
  }).join('');
}

// Exports run past 100 MB. Reading one into a Blob puts the whole archive in the page before any
// of it reaches disk, and past a certain size the browser abandons the response -- a 200 in the
// network log followed by ERR_FAILED. The bytes themselves arrive fine, so piping the body to a
// file handle instead keeps the page's memory flat whatever the size. Browsers without the File
// System Access API still take the Blob path, which holds up at the sizes it can manage.
/** The save-picker file type for an export's file name. */
function saveTypeFor(name) {
  if (name.endsWith('.mbtiles')) {
    return { description: 'MBTiles', accept: { 'application/vnd.sqlite3': ['.mbtiles'] } };
  }
  if (name.endsWith('.pmtiles')) {
    return { description: 'PMTiles', accept: { 'application/vnd.pmtiles': ['.pmtiles'] } };
  }
  return { description: 'Zip archive', accept: { 'application/zip': ['.zip'] } };
}

async function downloadExportJob(jobId, filename) {
  const name = filename || ('tile-export-' + Date.now() + '.zip');
  let handle = null;
  if (window.showSaveFilePicker) {
    try {
      // Asked for before the fetch: the picker needs the click's user activation, and an awaited
      // request would have outlived it by the time it returned.
      handle = await window.showSaveFilePicker({
        suggestedName: name,
        types: [saveTypeFor(name)]
      });
    } catch (e) {
      if (e.name === 'AbortError') return;
      handle = null;
    }
  }
  try {
    const dlResp = await authFetch(apiPath('/exports/' + jobId + '/download'));
    if (!dlResp.ok) {
      showToast(`Download failed (${dlResp.status})`, 'error');
      return;
    }
    if (handle) {
      await dlResp.body.pipeTo(await handle.createWritable());
    } else {
      const blob = await dlResp.blob();
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url;
      a.download = name;
      document.body.appendChild(a);
      a.click();
      a.remove();
      // Revoked on a later tick: browsers start reading the object URL asynchronously after the
      // click, and tearing it down in the same tick can cancel the save.
      setTimeout(() => URL.revokeObjectURL(url), 60_000);
    }
    loadDownloads();
  } catch (e) {
    showToast('Download failed', 'error');
  }
}

function renderDownloads(preloads) {
  if (!preloads || preloads.length === 0) {
    currentDownloads = [];
    downloadsList.innerHTML = '<li class="empty-state">No preloads yet</li>';
    return;
  }

  currentDownloads = preloads.map((p) => ({
    ...p,
    bounds: bboxToBounds(p.boundingBox)
  }));

  downloadsList.innerHTML = currentDownloads.map((p, i) => {
    const date = p.createdAt ? new Date(p.createdAt).toLocaleString() : 'Unknown date';
    const sizeLine = p.sizeBytes != null ? `${formatBytes(p.sizeBytes)} &bull; ` : '';
    const hasBbox = Array.isArray(p.bounds) && p.bounds.length === 4;
    const boundsLine = hasBbox
      ? `W ${p.bounds[0].toFixed(2)} S ${p.bounds[1].toFixed(2)} ` +
        `E ${p.bounds[2].toFixed(2)} N ${p.bounds[3].toFixed(2)}<br>`
      : '';
    const hint = hasBbox ? ' title="Click to show on map"' : '';
    const layerLabels = buildLayerLabels(p);
    const layersLine = layerLabels.length
      ? `<div class="download-layers">${layerLabels.map((l) => `<span class="layer-chip">${escapeHtml(l)}</span>`).join('')}</div>`
      : '';
    const isPublic =
      (!p.allowedUsers || p.allowedUsers.length === 0) &&
      (!p.allowedGroups || p.allowedGroups.length === 0);
    const accessLine = isAdmin() && !isPublic
      ? `<div class="download-access">Restricted</div>`
      : '';

    return `<li class="download-item" data-index="${i}" data-id="${escapeHtml(p.id || '')}"${hint}>
      <div class="download-item-header">
        <div class="download-name">${escapeHtml(p.name || '(unnamed)')}${accessLine}</div>
        ${preloadStatusBadge(p)}
      </div>
      ${layersLine}
      ${preloadProgressHtml(p)}
      <div class="download-meta">
        ${sizeLine}Zoom &le; ${p.maxZoom}<br>
        ${boundsLine}${date}
      </div>
      ${preloadErrorHtml(p)}
      ${preloadActionsHtml(p)}
    </li>`;
  }).join('');
  // Widths go through the CSSOM rather than inline style attributes, which a strict CSP blocks.
  downloadsList.querySelectorAll('[data-percent]').forEach((bar) => {
    bar.style.width = `${bar.dataset.percent}%`;
  });
}

const PRELOAD_STATUS_LABELS = {
  PENDING: 'Queued',
  RUNNING: 'Running',
  DONE: 'Done',
  FAILED: 'Failed'
};

function preloadStatusBadge(p) {
  if (!p.status) return '';
  const label = PRELOAD_STATUS_LABELS[p.status] || p.status;
  return `<span class="status-badge ${escapeHtml(p.status.toLowerCase())}">${escapeHtml(label)}</span>`;
}

/**
 * Tile progress bar. Only raster preloads report counts — a vector extract has no intermediate
 * progress, so `progress` is null there and the status badge carries the whole story. A finished
 * job shows its tile tally as text rather than a permanently full bar.
 */
function preloadProgressHtml(p) {
  const progress = p.progress;
  if (!progress || !progress.totalTiles) return '';
  const failedNote = progress.failedTiles
    ? ` &bull; ${formatCount(progress.failedTiles)} failed`
    : '';
  if (p.status === 'DONE') {
    return `<div class="preload-progress-text">${formatCount(progress.completedTiles)} tiles cached${failedNote}</div>`;
  }
  const percent = Math.max(0, Math.min(100, progress.percentComplete || 0));
  const barClass = p.status === 'FAILED' ? 'preload-progress-bar failed' : 'preload-progress-bar';
  return `<div class="preload-progress">
      <div class="preload-progress-track"><div class="${barClass}" data-percent="${percent}"></div></div>
      <div class="preload-progress-text">
        ${percent}% &bull; ${formatCount(progress.completedTiles)} / ${formatCount(progress.totalTiles)} tiles${failedNote}
      </div>
    </div>`;
}

function preloadErrorHtml(p) {
  if (p.status !== 'FAILED' || !p.errorMessage) return '';
  return `<div class="preload-error">${escapeHtml(p.errorMessage)}</div>`;
}

/**
 * Delete affordance for a preload. DELETE /preloads/{id} is gated on the admin role server-side,
 * so non-admins get no button rather than one that always fails 401.
 */
function preloadActionsHtml(p) {
  if (!isAdmin() || !p.id) return '';
  if (preloadDeleteConfirm !== p.id) {
    return `<div class="download-actions">
      <button class="download-delete-btn" title="Remove this preload from the list">Delete</button>
    </div>`;
  }
  // Deleting cancels a running job, but only stops further work: tiles already written stay in
  // the cache. Say so rather than implying this frees disk.
  const runningNote =
    p.status === 'RUNNING' || p.status === 'PENDING'
      ? 'This stops the download in progress. '
      : '';
  return `<div class="download-confirm">
    <div class="download-confirm-text">Remove from the list? ${runningNote}Cached tiles are kept.</div>
    <div class="download-actions">
      <button class="btn-danger download-confirm-del">Remove</button>
      <button class="download-cancel-del">Cancel</button>
    </div>
  </div>`;
}

async function executeDeletePreload(id) {
  try {
    const resp = await authFetch(apiPath(`/preloads/${encodeURIComponent(id)}`), {
      method: 'DELETE'
    });
    if (resp.status === 204) {
      preloadDeleteConfirm = null;
      showToast('Preload removed', 'success');
      await loadDownloads();
      return;
    }
    if (resp.status === 401 || resp.status === 403) showToast('Admin role required', 'error');
    else if (resp.status === 404) {
      // Someone else removed it, or the poll is showing a stale list — resync either way.
      showToast('Preload not found', 'error');
      preloadDeleteConfirm = null;
      await loadDownloads();
    } else showToast(`Delete failed (${resp.status})`, 'error');
  } catch (e) {
    showToast('Network error deleting preload', 'error');
  }
}

function formatCount(n) {
  return Number(n || 0).toLocaleString();
}

function buildLayerLabels(p) {
  if (!Array.isArray(p.layers)) return [];
  return p.layers.map((id) => {
    const l = layerMap[id];
    return l ? (l.name || id) : id;
  });
}

function bboxToBounds(bbox) {
  if (!bbox) return null;
  return [bbox.west, bbox.south, bbox.east, bbox.north];
}

// ── Cache stats ───────────────────────────────────────────────────────────────

/**
 * Loads GET /stats and repaints anything showing cache figures. Sent with credentials so a
 * logged-in user sees their restricted layers; the response is already filtered by read access,
 * so whatever comes back is what this caller is allowed to know about.
 */
async function loadStats() {
  try {
    const resp = await authFetch(apiPath('/stats'));
    if (!resp.ok) return;
    const stats = await resp.json();
    cacheStats = {
      totals: {
        cachedTiles: stats.cachedTiles,
        cachedBytes: stats.cachedBytes,
        tilesServed: stats.tilesServedByInstance,
      },
      layers: Object.fromEntries((stats.layers || []).map((l) => [l.name, l])),
    };
  } catch (e) {
    return; // Stats are decoration; a failure must not disturb the map.
  }
  renderCacheStats();
  // Keep the manage-layers list in step, but never yank the user out of the edit form.
  if (layerManagerOverlay && !layerManagerOverlay.classList.contains('hidden')
      && lmListView && !lmListView.classList.contains('hidden')) {
    renderLayerManagerList();
  }
}

function renderCacheStats() {
  if (!cacheStatsEl) return;
  const totals = cacheStats.totals;
  if (!totals) {
    cacheStatsEl.classList.add('hidden');
    return;
  }
  cacheStatsEl.innerHTML = [
    ['Cached', `${formatCount(totals.cachedTiles)} tiles`],
    ['Size', formatBytes(totals.cachedBytes)],
    ['Served', formatCount(totals.tilesServed)],
  ]
    .map(
      ([label, value]) =>
        `<span><span class="cache-stat-label">${label}</span>` +
        `<span class="cache-stat-value">${escapeHtml(value)}</span></span>`
    )
    .join('');
  cacheStatsEl.classList.remove('hidden');
}

/** Cached tiles/bytes for one layer, or null when /stats did not report it. */
function layerStats(layerId) {
  return cacheStats.layers[layerId] || null;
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

function escapeHtml(str) {
  return String(str)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

// ── GeoTIFF upload ────────────────────────────────────────────────────────────

function showGeoTiffModal() {
  geoTiffNameInput.value = '';
  geoTiffFileInput.value = '';
  geoTiffStatus.textContent = '';
  geoTiffAllowedUsers.value = '';
  geoTiffAllowedGroups.value = '';
  geoTiffKind.value = 'auto';
  geoTiffEncoding.value = 'terrarium';
  geoTiffEncodingRow.classList.remove('hidden');
  geoTiffOverlay.classList.remove('hidden');
}

function hideGeoTiffModal() {
  geoTiffOverlay.classList.add('hidden');
}

async function submitGeoTiff() {
  if (!isLoggedIn()) {
    geoTiffStatus.textContent = 'Login required.';
    return;
  }
  const name = geoTiffNameInput.value.trim();
  const file = geoTiffFileInput.files[0];

  if (!name) {
    geoTiffStatus.textContent = 'Layer name is required.';
    return;
  }
  if (!file) {
    geoTiffStatus.textContent = 'Choose a GeoTIFF file.';
    return;
  }

  const fd = new FormData();
  fd.append('name', name);
  fd.append('file', file);
  const users = geoTiffAllowedUsers.value.trim();
  const groups = geoTiffAllowedGroups.value.trim();
  if (users) fd.append('allowedUsers', users);
  if (groups) fd.append('allowedGroups', groups);
  // auto: the server decides from the file (one band of heights = DEM); see DemDetector.
  fd.append('elevation', geoTiffKind.value);
  if (geoTiffKind.value !== 'false') fd.append('encoding', geoTiffEncoding.value);

  geoTiffStatus.textContent = 'Uploading and tiling — this may take a while…';
  const submitBtn = document.getElementById('submit-geotiff');
  submitBtn.disabled = true;

  try {
    const resp = await authFetch(apiPath('/layers/geotiff'), {
      method: 'POST',
      body: fd
    });
    if (resp.status === 201) {
      const layer = await resp.json();
      const layerKey = layer.id || layer.name;
      hideGeoTiffModal();
      // "elevation; single-band Float32, ~788 to 1501" -> say what it became and why.
      const detected = (resp.headers.get('X-GeoTIFF-Detected') || '').split('; ');
      const kind = isDemLayer(layer) ? 'elevation' : 'imagery';
      const why = detected[1] && detected[1] !== 'requested' ? ` \u2014 detected: ${detected[1]}` : '';
      showToast(`Layer '${layer.name || layerKey}' created as ${kind}, max zoom ${layer.maxZoom}${why}`, 'success');
      if (isDemLayer(layer)) {
        // Elevation is data, not a picture: offer it in the Elevation picker, not as a base map.
        layerMap[layerKey] = layer;
        localStorage.setItem(ELEVATION_CHOICE_STORAGE_KEY, layerKey);
        refreshElevationSelect();
      } else {
        addLayerToSelect(layer);
        switchLayer(layerKey);
        layerSelect.value = layerKey;
      }
      await loadStats();
      return;
    }
    const text = await resp.text();
    if (resp.status === 401 || resp.status === 403) {
      geoTiffStatus.textContent = 'Login required.';
    } else if (resp.status === 409) {
      geoTiffStatus.textContent = text || 'Layer already exists.';
    } else if (resp.status === 422) {
      geoTiffStatus.textContent = text || 'Tiling failed.';
    } else {
      geoTiffStatus.textContent = `Upload failed (${resp.status}): ${text}`;
    }
  } catch (e) {
    geoTiffStatus.textContent = 'Network error during upload.';
  } finally {
    submitBtn.disabled = false;
  }
}

function addLayerToSelect(layer) {
  const key = layer.id || layer.name;
  layerMap[key] = layer;
  const opt = document.createElement('option');
  opt.value = key;
  opt.textContent = layer.name || key;
  layerSelect.appendChild(opt);
}

// ── Layer manager ─────────────────────────────────────────────────────────────

function showLayerManager() {
  lmDeleteConfirm = null;
  renderLayerManagerList();
  layerManagerOverlay.classList.remove('hidden');
  // Paint with what we have, then repaint when fresh figures land rather than blocking the open.
  loadStats();
}

function hideLayerManager() {
  layerManagerOverlay.classList.add('hidden');
  editingLayerName = null;
  lmDeleteConfirm = null;
  lmClearConfirm = null;
}

function showLayerManagerView(view) {
  lmListView.classList.toggle('hidden', view !== 'list');
  lmFormView.classList.toggle('hidden', view !== 'form');
  layerManagerTitle.textContent =
    view === 'list' ? 'Manage Layers' : (editingLayerName ? 'Edit Layer' : 'Add Layer');
}

function renderLayerManagerList() {
  showLayerManagerView('list');
  const layers = Object.values(layerMap);
  if (layers.length === 0) {
    lmLayerList.innerHTML = '<div class="empty-state">No layers configured</div>';
    return;
  }
  lmLayerList.innerHTML = layers.map((layer) => {
    const layerId = layer.id || layer.name;
    const displayName = layer.name || layerId;
    const isPublic =
      (!layer.allowedUsers || layer.allowedUsers.length === 0) &&
      (!layer.allowedGroups || layer.allowedGroups.length === 0);
    const access = isPublic ? 'Public' : 'Restricted';
    if (lmDeleteConfirm === layerId) {
      return `<div class="lm-layer-row" data-name="${escapeHtml(layerId)}">
        <span class="lm-confirm-text">Delete &ldquo;${escapeHtml(displayName)}&rdquo;?</span>
        <div class="lm-row-actions">
          <button class="btn-danger lm-confirm-del">Delete</button>
          <button class="lm-cancel-del">Cancel</button>
        </div>
      </div>`;
    }
    if (lmClearConfirm === layerId) {
      return `<div class="lm-layer-row" data-name="${escapeHtml(layerId)}">
        <span class="lm-confirm-text">Clear cached tiles of &ldquo;${escapeHtml(displayName)}&rdquo;?</span>
        <div class="lm-row-actions">
          <button class="btn-danger lm-confirm-clear" data-scope="all" title="Delete every cached tile of this layer">All</button>
          <button class="btn-danger lm-confirm-clear" data-scope="view" title="Delete the cached tiles in the current map view">In view</button>
          <button class="lm-cancel-clear">Cancel</button>
        </div>
      </div>`;
    }
    const encoding = demEncodingOf(layer);
    const sourceRes = sourceResolutionOf(layer);
    const resText = sourceRes ? ` ${escapeHtml(formatResolutionRange(sourceRes))}` : '';
    const demMeta = encoding ? ` &bull; <span class="lm-dem-badge">DEM ${escapeHtml(encoding)}${resText}</span>` : '';
    const demLinks = encoding ? demUrlButtons(layerId) : '';
    const stats = layerStats(layerId);
    const quota = stats && stats.maxCacheBytes > 0 ? ` of ${escapeHtml(formatBytes(stats.maxCacheBytes))}` : '';
    const cached = stats
      ? `${formatCount(stats.cachedTiles)} tiles cached &bull; ${escapeHtml(formatBytes(stats.cachedBytes))}${quota} &bull; ${formatCount(stats.tilesServedByInstance)} served`
      : '<span class="lm-stat-empty">Cache size unavailable</span>';
    const clearable = !['LOCAL', 'PMTILES', 'VECTOR_PMTILES'].includes(layer.sourceType);
    return `<div class="lm-layer-row" data-name="${escapeHtml(layerId)}">
      <div class="lm-row-info">
        <span class="lm-row-name">${escapeHtml(displayName)}</span>
        <span class="lm-row-meta">${escapeHtml(layerId)} &bull; ${escapeHtml(layer.sourceType || 'XYZ')} &bull; ${access}${demMeta}</span>
        <span class="lm-row-stats">${cached}</span>${demLinks}
      </div>
      <div class="lm-row-actions">
        <button class="lm-edit-btn">Edit</button>
        ${clearable ? '<button class="lm-clear-btn" title="Delete cached tiles; they are fetched again when needed">Clear cache</button>' : ''}
        <button class="lm-delete-btn">Delete</button>
      </div>
    </div>`;
  }).join('');

  lmLayerList.querySelectorAll('.lm-clear-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      lmClearConfirm = btn.closest('.lm-layer-row').dataset.name;
      lmDeleteConfirm = null;
      renderLayerManagerList();
    });
  });
  lmLayerList.querySelectorAll('.lm-confirm-clear').forEach((btn) => {
    btn.addEventListener('click', () =>
      executeClearCache(btn.closest('.lm-layer-row').dataset.name, btn.dataset.scope));
  });
  lmLayerList.querySelectorAll('.lm-cancel-clear').forEach((btn) => {
    btn.addEventListener('click', () => {
      lmClearConfirm = null;
      renderLayerManagerList();
    });
  });

  lmLayerList.querySelectorAll('.lm-copy-url').forEach((btn) => {
    btn.addEventListener('click', () => copyToClipboard(btn.dataset.url, `${btn.textContent} URL copied`));
  });
  lmLayerList.querySelectorAll('.lm-edit-btn').forEach((btn) => {
    btn.addEventListener('click', () => showEditLayerForm(btn.closest('.lm-layer-row').dataset.name));
  });
  lmLayerList.querySelectorAll('.lm-delete-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      lmDeleteConfirm = btn.closest('.lm-layer-row').dataset.name;
      lmClearConfirm = null;
      renderLayerManagerList();
    });
  });
  lmLayerList.querySelectorAll('.lm-confirm-del').forEach((btn) => {
    btn.addEventListener('click', () => executeDeleteLayer(btn.closest('.lm-layer-row').dataset.name));
  });
  lmLayerList.querySelectorAll('.lm-cancel-del').forEach((btn) => {
    btn.addEventListener('click', () => {
      lmDeleteConfirm = null;
      renderLayerManagerList();
    });
  });
}

/** Copy buttons for the URLs 3D and elevation clients need from a DEM layer. */
function demUrlButtons(layerId) {
  const id = encodeURIComponent(layerId);
  const base = window.location.origin + appBasePath();
  const urls = [
    ['TileJSON (MapLibre raster-dem)', `${base}/layers/${id}/tilejson`],
    ['Cesium terrain', `${base}/layers/${id}/terrain/`],
    ['Elevation API', `${base}/v1/${id}?locations=`]
  ];
  return `<span class="lm-row-urls">${urls
    .map(([label, url]) =>
      `<button type="button" class="lm-copy-url" data-url="${escapeHtml(url)}" title="Copy ${escapeHtml(url)}">${escapeHtml(label)}</button>`)
    .join('')}</span>`;
}

async function copyToClipboard(text, message) {
  try {
    await navigator.clipboard.writeText(text);
    showToast(message, 'success');
  } catch (e) {
    window.prompt('Copy this URL:', text);
  }
}

function showAddLayerForm() {
  editingLayerName = null;
  populateLayerForm(null);
  showLayerManagerView('form');
}

function showEditLayerForm(name) {
  editingLayerName = name;
  populateLayerForm(layerMap[name]);
  showLayerManagerView('form');
}

function populateLayerForm(layer) {
  const layerId = layer ? (layer.id || layer.name) : '';
  lfId.value = layerId;
  lfId.readOnly = !!layer;
  lfName.value = layer ? (layer.name || layerId) : '';
  lfSourceType.value = layer ? (layer.sourceType || 'XYZ') : 'XYZ';
  lfUrl.value = layer ? (layer.urlTemplate || '') : '';
  lfAttribution.value = layer ? (layer.attribution || '') : '';
  lfMaxZoom.value = layer != null && layer.maxZoom != null ? layer.maxZoom : 22;
  lfEncoding.value = demEncodingOf(layer) || '';
  const sourceRes = sourceResolutionOf(layer);
  lfSourceResMin.value = sourceRes ? sourceRes.min : '';
  lfSourceResMax.value = sourceRes ? sourceRes.max : '';
  lfExpiration.value = layer ? (layer.tileExpirationMinutes || 0) : 0;
  const policy = (layer && layer.policy) || {};
  lfMaxRps.value = policy.maxRequestsPerSecond ?? '';
  lfMaxConcurrent.value = policy.maxConcurrentRequests ?? '';
  lfCacheQuota.value =
    policy.maxCacheBytes == null ? '' : Math.round(policy.maxCacheBytes / (1024 * 1024));
  lfPreloadAllowed.checked = policy.preloadAllowed !== false;
  lfAllowedUsers.value = layer ? (layer.allowedUsers || []).join(', ') : '';
  lfAllowedGroups.value = layer ? (layer.allowedGroups || []).join(', ') : '';
  lfWmtsLayer.value = layer ? (layer.wmtsLayerName || '') : '';
  lfWmtsMatrix.value = layer ? (layer.wmtsTileMatrixSet || 'EPSG:3857') : 'EPSG:3857';
  lfWmtsStyle.value = layer ? (layer.wmtsStyle || 'default') : 'default';
  lfWmtsFormat.value = layer ? (layer.wmtsFormat || 'image/png') : 'image/png';
  lfWmtsTime.checked = layer ? (layer.wmtsTime || false) : false;
  lfWmsLayers.value = layer ? (layer.wmsLayers || '') : '';
  lfWmsStyles.value = layer ? (layer.wmsStyles || '') : '';
  lfWmsFormat.value = layer ? (layer.wmsFormat || 'image/png') : 'image/png';
  lfWmsVersion.value = layer ? (layer.wmsVersion || '1.3.0') : '1.3.0';
  lfWmsTileSize.value = layer && layer.wmsTileSize ? layer.wmsTileSize : 256;
  // Transparency defaults on: a WMS layer is most often an overlay.
  lfWmsTransparent.checked = layer ? layer.wmsTransparent !== false : true;
  lfWmsTime.checked = layer ? (layer.wmsTime || false) : false;
  lfFormat.value = layer && layer.format ? layer.format : 'png';
  lfTileSize.value = layer && layer.tileSize ? String(layer.tileSize) : '256';
  lfHidpi.checked = !!(layer && layer.scale > 1);
  lfStyles.value = layer && layer.styles
    ? Object.entries(layer.styles).map(([k, v]) => `${k} = ${v}`).join('\n')
    : '';
  stylePreview = null;
  stylePreviewPendingUrl = null;
  stylePreviewExcluded = [];
  stylePreviewExcludedLayers = [];
  lfStyleLayerFilter.value = '';
  if (layer && layer.sourceType === 'STYLE' && layer.urlTemplate) {
    loadStylePreview(layer.urlTemplate, layer.excludedSources || [], layer.excludedLayers || []);
  } else {
    renderStyleSourcesHint('Enter the style URL to list its sources.');
  }
  // A file input keeps its selection across form opens; clearing it stops the previous layer's
  // archive being uploaded again to the next one.
  lfPmtilesFiles.value = '';
  onSourceTypeChange();
}

function onSourceTypeChange() {
  const type = lfSourceType.value;
  lfWmtsSection.classList.toggle('hidden', type !== 'WMTS_KVP');
  lfWmsSection.classList.toggle('hidden', type !== 'WMS');
  lfPmtilesSection.classList.toggle('hidden', type !== 'PMTILES');
  lfStyleSection.classList.toggle('hidden', type !== 'STYLE');
  if (type === 'STYLE' && !stylePreview) scheduleStylePreview(0);
  lfUrlRow.classList.toggle('hidden', type === 'LOCAL');
  lfEncodingRow.classList.toggle('hidden', !['XYZ', 'PMTILES', 'LOCAL'].includes(type));
  lfPolicySection.classList.toggle('hidden', !POLICY_TYPES.includes(type));
  updateSourceResolutionRow();
  document.getElementById('lf-url-label').textContent =
    type === 'STYLE' ? 'Style URL (style.json) *' : 'URL Template *';
  lfUrl.placeholder = type === 'PMTILES'
    ? '/path/to/tiles.pmtiles or https://example.com/tiles.pmtiles'
    : type === 'STYLE'
      ? 'https://tiles.openwaters.io/seascape/style.json'
      : 'https://tile.openstreetmap.org/{z}/{x}/{y}.png';
  if (type === 'PMTILES') {
    lfPmtilesHint.textContent = editingLayerName
      ? 'Archives you select are added to this layer. They must hold the same kind of tile as the'
        + ' ones already in it \u2014 put a raster archive in its own layer. MBTiles are converted'
        + ' to PMTiles on upload.'
      : 'Upload archives, or leave empty and point the URL Template at a file path or HTTPS URL.'
        + ' MBTiles are converted to PMTiles on upload. Max Zoom is taken from the archive.'
        + ' All archives in a layer must hold the same kind of tile \u2014 put a raster archive in'
        + ' its own layer.';
  }
}

/** Source types that carry a LayerPolicy (they fetch tiles from an upstream). */
const POLICY_TYPES = ['XYZ', 'WMTS_REST', 'WMTS_KVP', 'WMS', 'STYLE'];

/** The policy fields of the layer form; null when none is set (the server's default). */
function readPolicy() {
  const num = (el) => (el.value.trim() === '' ? null : Number(el.value));
  const quotaMb = num(lfCacheQuota);
  const policy = {
    preloadAllowed: lfPreloadAllowed.checked ? null : false,
    maxRequestsPerSecond: num(lfMaxRps) || null,
    maxConcurrentRequests: num(lfMaxConcurrent) || null,
    maxCacheBytes: quotaMb == null ? null : Math.round(quotaMb * 1024 * 1024),
  };
  return Object.values(policy).some((v) => v !== null) ? policy : null;
}

/** Files chosen in the PMTiles section, if any. */
function selectedPmtilesFiles() {
  if (lfSourceType.value !== 'PMTILES' || !lfPmtilesFiles || !lfPmtilesFiles.files) return [];
  return Array.from(lfPmtilesFiles.files);
}

function readLayerForm() {
  const id = lfId.value.trim();
  if (!id) {
    showToast('Layer ID is required', 'error');
    return null;
  }
  const name = lfName.value.trim() || id;
  const sourceType = lfSourceType.value;
  const urlTemplate = lfUrl.value.trim();
  // A PMTiles layer can be served entirely from uploaded archives, so it needs no source URL.
  const servedByUpload = sourceType === 'PMTILES' && selectedPmtilesFiles().length > 0;
  if (sourceType !== 'LOCAL' && !urlTemplate && !servedByUpload) {
    showToast(
      sourceType === 'PMTILES'
        ? 'Choose an archive to upload, or enter a URL Template'
        : 'URL Template is required',
      'error'
    );
    return null;
  }
  const layer = {
    id,
    name,
    sourceType,
    urlTemplate,
    attribution: lfAttribution.value.trim() || null,
    maxZoom: parseInt(lfMaxZoom.value, 10) || 22,
    tileExpirationMinutes: parseInt(lfExpiration.value, 10) || 0,
    allowedUsers: splitList(lfAllowedUsers.value),
    allowedGroups: splitList(lfAllowedGroups.value)
  };
  if (POLICY_TYPES.includes(sourceType)) {
    layer.policy = readPolicy();
  }
  // Keep TileJSON metadata the form does not edit (vector format, zoom range, DEM encoding):
  // dropping it would change how the layer's cached tiles are read.
  const existing = editingLayerName ? layerMap[editingLayerName] : null;
  if (sourceType === 'XYZ' && existing && existing.sourceInfo) {
    layer.sourceInfo = existing.sourceInfo;
  }
  // Elevation encoding: XYZ keeps it in sourceInfo (TileJSON metadata), LOCAL/PMTILES as a field.
  // The source resolution range goes alongside it (only meaningful for elevation layers).
  const encoding = lfEncoding.value || null;
  const sourceResolution = encoding ? readSourceResolution() : null;
  if (sourceResolution === undefined) return null;
  if (sourceType === 'XYZ') {
    const info = { ...(layer.sourceInfo || {}) };
    if (encoding) info.encoding = encoding; else delete info.encoding;
    if (sourceResolution) info.sourceResolution = sourceResolution; else delete info.sourceResolution;
    layer.sourceInfo = Object.keys(info).length ? info : null;
  } else if (sourceType === 'PMTILES' || sourceType === 'LOCAL') {
    layer.encoding = encoding;
    layer.sourceResolution = sourceResolution;
  }
  if (sourceType === 'STYLE') {
    layer.excludedSources = selectedExcludedSources(existing);
    layer.excludedLayers = selectedExcludedLayers(existing);
    layer.format = lfFormat.value;
    layer.tileSize = parseInt(lfTileSize.value, 10) || 256;
    layer.scale = lfHidpi.checked ? 2 : 1;
    const styles = parseNamedStyles(lfStyles.value);
    if (styles === null) return null;
    layer.styles = styles;
  }
  if (sourceType === 'WMTS_KVP') {
    layer.wmtsLayerName = lfWmtsLayer.value.trim();
    layer.wmtsTileMatrixSet = lfWmtsMatrix.value.trim() || 'EPSG:3857';
    layer.wmtsStyle = lfWmtsStyle.value.trim() || 'default';
    layer.wmtsFormat = lfWmtsFormat.value.trim() || 'image/png';
    layer.wmtsTime = lfWmtsTime.checked;
  }
  if (sourceType === 'WMS') {
    const wmsLayers = lfWmsLayers.value.trim();
    if (!wmsLayers) {
      showToast('WMS Layers is required', 'error');
      return null;
    }
    layer.wmsLayers = wmsLayers;
    // Sent as typed, including empty: a blank STYLES means "server default" to a WMS server.
    layer.wmsStyles = lfWmsStyles.value.trim();
    layer.wmsFormat = lfWmsFormat.value.trim() || 'image/png';
    layer.wmsVersion = lfWmsVersion.value;
    layer.wmsTileSize = parseInt(lfWmsTileSize.value, 10) || 256;
    layer.wmsTransparent = lfWmsTransparent.checked;
    layer.wmsTime = lfWmsTime.checked;
  }
  return layer;
}

/** `name = URL` lines → { name: URL }; null (after a toast) when a line is malformed. */
function parseNamedStyles(text) {
  const styles = {};
  for (const raw of text.split('\n')) {
    const line = raw.trim();
    if (!line) continue;
    const eq = line.indexOf('=');
    const name = eq > 0 ? line.slice(0, eq).trim() : '';
    const url = eq > 0 ? line.slice(eq + 1).trim() : '';
    if (!/^[a-z0-9][a-z0-9_-]{0,31}$/.test(name) || name === 'default' || !url) {
      showToast(`Named style "${line}": use name = URL (lowercase name, not "default")`, 'error');
      return null;
    }
    styles[name] = url;
  }
  return styles;
}

/** Uploads archives to /layers/{id}/pmtiles. Returns an error message, or null on success. */
async function uploadPmtilesArchives(layerId, files) {
  const form = new FormData();
  files.forEach((f) => form.append('files', f));
  const resp = await authFetch(apiPath(`/layers/${encodeURIComponent(layerId)}/pmtiles`), {
    method: 'POST',
    body: form
  });
  if (resp.ok) return null;
  if (resp.status === 401 || resp.status === 403) return 'Admin role required';
  return (await resp.text()) || `Upload failed (${resp.status})`;
}

/** Creates a PMTiles layer and its archives in one multipart request. */
async function createLayerFromUpload(layer, files) {
  const form = new FormData();
  files.forEach((f) => form.append('files', f));
  form.append('id', layer.id);
  form.append('name', layer.name);
  // maxZoom is deliberately not sent: the server reads how deep the archive actually goes from
  // its header, which beats the form's generic default. It stays editable afterwards.
  if (layer.attribution) form.append('attribution', layer.attribution);
  if (layer.allowedUsers.length) form.append('allowedUsers', layer.allowedUsers.join(','));
  if (layer.allowedGroups.length) form.append('allowedGroups', layer.allowedGroups.join(','));
  return authFetch(apiPath('/layers/pmtiles'), { method: 'POST', body: form });
}

async function saveLayer() {
  const layer = readLayerForm();
  if (!layer) return;
  const files = selectedPmtilesFiles();
  const saveBtn = document.getElementById('lm-save-btn');
  saveBtn.disabled = true;
  // A STYLE layer downloads its style, fonts and sprites before it is created.
  const busyLabel = files.length
    ? 'Uploading\u2026'
    : layer.sourceType === 'STYLE'
      ? 'Importing style\u2026'
      : saveBtn.textContent;
  const originalLabel = saveBtn.textContent;
  saveBtn.textContent = busyLabel;
  try {
    let resp;
    if (editingLayerName) {
      resp = await authFetch(apiPath(`/layers/${encodeURIComponent(editingLayerName)}`), {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(layer)
      });
      // Archives are a separate endpoint: the layer's own fields are saved first so a rejected
      // upload does not discard the edits made alongside it.
      if (resp.status === 200 && files.length) {
        const error = await uploadPmtilesArchives(editingLayerName, files);
        if (error) {
          showToast(error, 'error');
          await loadLayers();
          await loadStats();
          return;
        }
        showToast(`Added ${files.length} archive(s) to '${layer.name || layer.id}'`, 'success');
      }
    } else if (files.length) {
      resp = await createLayerFromUpload(layer, files);
    } else {
      resp = await authFetch(apiPath('/layers'), {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(layer)
      });
    }
    if (resp.status === 200 || resp.status === 201) {
      const display = layer.name || layer.id;
      showToast(editingLayerName ? `Layer '${display}' updated` : `Layer '${display}' added`, 'success');
      await loadLayers();
      await loadStats();
      lmDeleteConfirm = null;
      renderLayerManagerList();
      return;
    }
    const text = await resp.text();
    if (resp.status === 401 || resp.status === 403) showToast('Admin role required', 'error');
    else if (resp.status === 409) showToast(text || 'Layer already exists', 'error');
    else if (resp.status === 400) showToast(text || 'Invalid layer data', 'error');
    else showToast(`Save failed (${resp.status})`, 'error');
  } catch (e) {
    showToast('Network error saving layer', 'error');
  } finally {
    saveBtn.disabled = false;
    saveBtn.textContent = originalLabel;
  }
}

/** Purges a layer's cached tiles (all, or those in the current map view) and waits for it. */
async function executeClearCache(name, scope) {
  const params = new URLSearchParams();
  if (scope === 'view') {
    const extent = map.getView().calculateExtent(map.getSize());
    const [west, south] = ol.proj.toLonLat([extent[0], extent[1]]);
    const [east, north] = ol.proj.toLonLat([extent[2], extent[3]]);
    const clamp = (v, lo, hi) => Math.min(hi, Math.max(lo, v));
    params.set('bbox', [clamp(west, -180, 180), clamp(south, -85, 85),
      clamp(east, -180, 180), clamp(north, -85, 85)].map((v) => v.toFixed(6)).join(','));
  }
  lmClearConfirm = null;
  renderLayerManagerList();
  try {
    const base = `/layers/${encodeURIComponent(name)}/tiles`;
    const query = params.toString() ? `?${params}` : '';
    const resp = await authFetch(apiPath(base + query), { method: 'DELETE' });
    if (resp.status === 401 || resp.status === 403) { showToast('Admin role required', 'error'); return; }
    if (resp.status !== 202) { showToast(`Clear failed: ${await resp.text()}`, 'error'); return; }
    let job = await resp.json();
    for (let i = 0; i < 120 && (job.status === 'PENDING' || job.status === 'RUNNING'); i++) {
      await new Promise((r) => setTimeout(r, 500));
      const poll = await authFetch(apiPath(`${base}/purges/${encodeURIComponent(job.id)}`));
      if (!poll.ok) break;
      job = await poll.json();
    }
    if (job.status === 'FAILED') {
      showToast(`Clear failed: ${job.error || 'unknown error'}`, 'error');
    } else {
      showToast(`Cleared ${formatCount(job.deletedTiles)} tile(s), ${formatBytes(job.deletedBytes)}`, 'success');
    }
    await loadStats();
    renderLayerManagerList();
  } catch (e) {
    showToast('Network error clearing cache', 'error');
  }
}

async function executeDeleteLayer(name) {
  try {
    const resp = await authFetch(apiPath(`/layers/${encodeURIComponent(name)}`), { method: 'DELETE' });
    if (resp.status === 204) {
      showToast(`Layer '${name}' deleted`, 'success');
      await loadLayers();
      await loadStats();
      lmDeleteConfirm = null;
      renderLayerManagerList();
      return;
    }
    if (resp.status === 401 || resp.status === 403) showToast('Admin role required', 'error');
    else if (resp.status === 404) showToast('Layer not found', 'error');
    else showToast(`Delete failed (${resp.status})`, 'error');
  } catch (e) {
    showToast('Network error deleting layer', 'error');
  }
}

// ── Export modal ──────────────────────────────────────────────────────────────

function showExportModal() {
  if (!isLoggedIn()) { showToast('Login required', 'error'); return; }
  exportStatus.textContent = '';
  exportMaxZoom.value = '';
  buildExportLayerCheckboxes();
  renderExportBbox();
  exportOverlay.classList.remove('hidden');
}

function hideExportModal() {
  exportOverlay.classList.add('hidden');
  cancelExportDrawInteraction();
  // Clear the drawn box from the map and reset the pending selection so the
  // export bbox doesn't linger after the dialog closes.
  pendingExportBbox = null;
  drawSource.clear();
}

function buildExportLayerCheckboxes() {
  exportLayersContainer.innerHTML = '';
  Object.keys(layerMap).forEach((id) => {
    const layer = layerMap[id];
    const row = document.createElement('div');
    row.className = 'preload-layer-row';
    row.dataset.key = id;
    const cbid = `export-layer-${cssEscape(id)}`;
    row.innerHTML =
      `<input type="checkbox" id="${cbid}">` +
      `<label for="${cbid}">${escapeHtml(layer.name || id)}</label>`;
    exportLayersContainer.appendChild(row);
  });
}

function getSelectedExportLayerKeys() {
  return Array.from(exportLayersContainer.querySelectorAll('input[type="checkbox"]:checked'))
    .map((el) => el.parentElement.dataset.key);
}

function renderExportBbox() {
  if (pendingExportBbox) {
    const { north, south, east, west } = pendingExportBbox;
    exportBboxDisplay.textContent =
      `N ${north.toFixed(4)}  S ${south.toFixed(4)}\nE ${east.toFixed(4)}  W ${west.toFixed(4)}`;
    exportClearBboxBtn.disabled = false;
  } else {
    exportBboxDisplay.textContent =
      'No bounding box — exporting all cached tiles for the selected layers.';
    exportClearBboxBtn.disabled = true;
  }
}

function clearExportBbox() {
  pendingExportBbox = null;
  drawSource.clear();
  renderExportBbox();
}

function startExportDraw() {
  cancelExportDrawInteraction();
  drawSource.clear();
  exportOverlay.classList.add('hidden');
  exportDrawInteraction = new ol.interaction.Draw({
    source: drawSource,
    type: 'Circle',
    geometryFunction: ol.interaction.Draw.createBox()
  });
  exportDrawInteraction.on('drawend', onExportDrawEnd);
  map.addInteraction(exportDrawInteraction);
}

function cancelExportDrawInteraction() {
  if (exportDrawInteraction) {
    map.removeInteraction(exportDrawInteraction);
    exportDrawInteraction = null;
  }
}

function onExportDrawEnd(event) {
  cancelExportDrawInteraction();
  const extent = event.feature.getGeometry().getExtent();
  const [west, south] = ol.proj.toLonLat([extent[0], extent[1]]);
  const [east, north] = ol.proj.toLonLat([extent[2], extent[3]]);
  pendingExportBbox = { north, south, east, west };
  renderExportBbox();
  exportOverlay.classList.remove('hidden');
}

async function submitExport() {
  if (!isLoggedIn()) {
    exportStatus.textContent = 'Login required.';
    return;
  }
  const layers = getSelectedExportLayerKeys();
  if (layers.length === 0) {
    exportStatus.textContent = 'Select at least one layer.';
    return;
  }
  const body = { layers, format: exportFormat.value };
  if (pendingExportBbox) {
    body.boundingBox = { ...pendingExportBbox, maxZoom: 22 };
  }
  const maxZoomRaw = exportMaxZoom.value.trim();
  if (maxZoomRaw) {
    const mz = parseInt(maxZoomRaw, 10);
    if (Number.isFinite(mz) && mz >= 0) body.maxZoom = mz;
  }

  const submitBtn = document.getElementById('submit-export');
  submitBtn.disabled = true;
  exportStatus.textContent = 'Submitting export job…';
  try {
    const resp = await authFetch(apiPath('/export'), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body)
    });
    if (!resp.ok) {
      const text = await resp.text();
      if (resp.status === 401 || resp.status === 403) {
        exportStatus.textContent = 'Access denied: ' + (text || resp.status);
      } else if (resp.status === 404) {
        exportStatus.textContent = text || 'Layer not found.';
      } else {
        exportStatus.textContent = `Export failed (${resp.status}): ${text}`;
      }
      return;
    }
    await resp.json();
    hideExportModal();
    showToast('Export started — check Downloads for progress', 'success');
    openDownloadsPanel();
  } catch (e) {
    exportStatus.textContent = 'Network error during export.';
  } finally {
    submitBtn.disabled = false;
  }
}

// ── Sync ──────────────────────────────────────────────────────────────────────

let syncPoll = null;

function showSyncModal() {
  document.getElementById('sync-overlay').classList.remove('hidden');
  loadSyncStatus();
  syncPoll = setInterval(loadSyncStatus, 3000);
}

function hideSyncModal() {
  document.getElementById('sync-overlay').classList.add('hidden');
  clearInterval(syncPoll);
  syncPoll = null;
}

async function loadSyncStatus() {
  const list = document.getElementById('sync-list');
  try {
    const resp = await authFetch(apiPath('/sync/status'));
    if (!resp.ok) { list.textContent = `Could not load sync status (${resp.status})`; return; }
    const sources = await resp.json();
    if (sources.length === 0) {
      list.innerHTML = '<div class="empty-state">No sync sources configured</div>';
      return;
    }
    const when = (t) => (t ? new Date(t).toLocaleString() : 'never');
    list.innerHTML = sources.map((s) => {
      const layers = Object.entries(s.layers || {})
        .map(([id, r]) => `${escapeHtml(id)}: ${escapeHtml(r)}`).join('<br>');
      return `<div class="sync-source" data-name="${escapeHtml(s.name)}">
        <div class="sync-head">
          <span class="sync-name">${escapeHtml(s.name)}</span>
          <span>${escapeHtml(s.state)}</span>
          <button class="sync-run" ${s.state === 'RUNNING' ? 'disabled' : ''}>Sync now</button>
        </div>
        <div class="sync-detail">${escapeHtml(s.url)} &bull; last run ${escapeHtml(when(s.lastRunAt))}
          &bull; last success ${escapeHtml(when(s.lastSuccessAt))}
          &bull; ${formatCount(s.tilesPulled)} tiles, ${escapeHtml(formatBytes(s.bytesPulled))}
          ${s.error ? `<br>${escapeHtml(s.error)}` : ''}${layers ? `<br>${layers}` : ''}</div>
      </div>`;
    }).join('');
    list.querySelectorAll('.sync-run').forEach((btn) =>
      btn.addEventListener('click', () => runSync(btn.closest('.sync-source').dataset.name)));
  } catch (e) {
    list.textContent = 'Network error loading sync status.';
  }
}

async function runSync(name) {
  const query = name ? `?source=${encodeURIComponent(name)}` : '';
  try {
    const resp = await authFetch(apiPath('/sync/run' + query), { method: 'POST' });
    if (resp.status !== 202) showToast(`Sync failed to start (${resp.status})`, 'error');
  } catch (e) {
    showToast('Network error starting sync', 'error');
  }
  loadSyncStatus();
}

// ── API tokens ────────────────────────────────────────────────────────────────

function showTokensModal() {
  if (!isLoggedIn()) { showToast('Login required', 'error'); return; }
  document.getElementById('token-created').classList.add('hidden');
  document.getElementById('token-secret').textContent = '';
  document.getElementById('tokens-status').textContent = '';
  document.getElementById('tokens-overlay').classList.remove('hidden');
  loadApiTokens();
}

function hideTokensModal() {
  document.getElementById('tokens-overlay').classList.add('hidden');
  // The secret must not linger in the page once the dialog is closed.
  document.getElementById('token-secret').textContent = '';
}

async function loadApiTokens() {
  const list = document.getElementById('tokens-list');
  try {
    const resp = await authFetch(apiPath('/api-tokens'));
    if (!resp.ok) { list.textContent = `Could not load tokens (${resp.status})`; return; }
    const tokens = await resp.json();
    if (tokens.length === 0) {
      list.innerHTML = '<div class="empty-state">No tokens yet</div>';
      return;
    }
    const day = (t) => (t ? new Date(t).toLocaleDateString() : 'never');
    list.innerHTML = tokens.map((t) => `<div class="token-row" data-id="${escapeHtml(t.id)}">
        <span class="token-info">${escapeHtml(t.name)}
          <span class="token-meta">xyz_${escapeHtml(t.id)}_… &bull; expires ${escapeHtml(day(t.expiresAt))}
            &bull; last used ${escapeHtml(t.lastUsedAt ? day(t.lastUsedAt) : 'never')}</span></span>
        <button class="btn-danger token-revoke">Revoke</button>
      </div>`).join('');
    list.querySelectorAll('.token-revoke').forEach((btn) =>
      btn.addEventListener('click', () => revokeApiToken(btn.closest('.token-row').dataset.id)));
  } catch (e) {
    list.textContent = 'Network error loading tokens.';
  }
}

async function createApiToken() {
  const status = document.getElementById('tokens-status');
  const name = document.getElementById('token-name-input').value.trim();
  const days = parseInt(document.getElementById('token-days-input').value, 10);
  if (!name) { status.textContent = 'Give the token a name.'; return; }
  try {
    const resp = await authFetch(apiPath('/api-tokens'), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name, lifetimeDays: Number.isFinite(days) ? days : null }),
    });
    if (!resp.ok) { status.textContent = await resp.text(); return; }
    const created = await resp.json();
    document.getElementById('token-secret').textContent = created.token;
    document.getElementById('token-created').classList.remove('hidden');
    document.getElementById('token-name-input').value = '';
    status.textContent = '';
    loadApiTokens();
  } catch (e) {
    status.textContent = 'Network error creating token.';
  }
}

async function revokeApiToken(id) {
  try {
    const resp = await authFetch(apiPath(`/api-tokens/${encodeURIComponent(id)}`), { method: 'DELETE' });
    if (resp.status === 204) {
      showToast('Token revoked', 'success');
    } else {
      showToast(`Revoke failed (${resp.status})`, 'error');
    }
  } catch (e) {
    showToast('Network error revoking token', 'error');
  }
  loadApiTokens();
}

// ── Import modal ──────────────────────────────────────────────────────────────

function showImportModal() {
  if (!isAdmin()) { showToast('Admin role required', 'error'); return; }
  importFileInput.value = '';
  importStatus.textContent = '';
  importOverlay.classList.remove('hidden');
}

function hideImportModal() {
  importOverlay.classList.add('hidden');
}

async function submitImport() {
  if (!isAdmin()) {
    importStatus.textContent = 'Admin role required.';
    return;
  }
  const file = importFileInput.files[0];
  if (!file) {
    importStatus.textContent = 'Choose a zip file.';
    return;
  }
  const fd = new FormData();
  fd.append('file', file);
  const submitBtn = document.getElementById('submit-import');
  submitBtn.disabled = true;
  importStatus.textContent = 'Uploading and ingesting — this may take a while…';
  try {
    const resp = await authFetch(apiPath('/import'), { method: 'POST', body: fd });
    if (!resp.ok) {
      const text = await resp.text();
      if (resp.status === 401 || resp.status === 403) {
        importStatus.textContent = 'Login required.';
      } else {
        importStatus.textContent = `Import failed (${resp.status}): ${text}`;
      }
      return;
    }
    const summary = await resp.json();
    hideImportModal();
    const added = (summary.layersAdded || []).length;
    const skipped = (summary.layersSkipped || []).length;
    showToast(
      `Imported ${summary.tilesWritten} tiles · ${added} layer(s) added, ${skipped} skipped`,
      'success'
    );
    await loadLayers();
    await loadStats();
  } catch (e) {
    importStatus.textContent = 'Network error during import.';
  } finally {
    submitBtn.disabled = false;
  }
}

// ── Offline mode ──────────────────────────────────────────────────────────────

async function loadOfflineMode() {
  try {
    const resp = await fetch(apiPath('/config/offline'));
    if (resp.ok) {
      const data = await resp.json();
      updateOfflineModeBtn(data.offline);
    }
  } catch (e) {}
}

function updateOfflineModeBtn(offline) {
  offlineToggleBtn.classList.toggle('active', offline);
  offlineToggleBtn.title = offline
    ? 'System is offline — click to go online'
    : 'System is online — click to go offline';
  offlineToggleBtn.querySelector('.btn-label').textContent = offline ? 'Go Online' : 'Go Offline';
}

async function toggleOfflineMode() {
  if (!isAdmin()) { showToast('Admin role required', 'error'); return; }
  const newOffline = !offlineToggleBtn.classList.contains('active');
  try {
    const resp = await authFetch(apiPath('/config/offline'), {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ offline: newOffline }),
    });
    if (resp.ok) {
      const data = await resp.json();
      updateOfflineModeBtn(data.offline);
      showToast(`Offline mode ${data.offline ? 'enabled' : 'disabled'}`, 'success');
    } else {
      showToast(`Failed to toggle offline mode (${resp.status})`, 'error');
    }
  } catch (e) {
    showToast('Network error toggling offline mode', 'error');
  }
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

// ── MapLibre style sources (layer form) ───────────────────────────────────────

/** Lists the style's sources after the URL stops changing (or now, with delay 0). */
function scheduleStylePreview(delay = 600) {
  if (lfSourceType.value !== 'STYLE') return;
  clearTimeout(stylePreviewTimer);
  stylePreviewTimer = setTimeout(() => {
    const url = lfUrl.value.trim();
    if (stylePreview && stylePreview.url === url) return;
    if (stylePreviewPendingUrl === url) return; // already being read
    // Keep what the user already unticked when the same sources come back.
    loadStylePreview(url, currentlyExcluded(), currentlyExcludedLayers());
  }, delay);
}

async function loadStylePreview(url, excluded, excludedLayers) {
  stylePreviewExcluded = excluded || [];
  stylePreviewExcludedLayers = excludedLayers || [];
  if (!/^https?:\/\/.+/i.test(url)) {
    stylePreview = null;
    stylePreviewPendingUrl = null;
    renderStyleSourcesHint('Enter the style URL to list its sources.');
    return;
  }
  const seq = ++stylePreviewSeq;
  stylePreviewPendingUrl = url;
  renderStyleSourcesHint('Reading the style\u2026');
  let resp;
  try {
    resp = await authFetch(apiPath('/layers/style-preview'), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ url })
    });
  } catch (e) {
    resp = null;
  }
  if (seq !== stylePreviewSeq) return; // a newer URL is being read
  stylePreviewPendingUrl = null;
  if (!resp || !resp.ok) {
    stylePreview = null;
    const msg = !resp
      ? 'Could not reach the server.'
      : resp.status === 401 || resp.status === 403
        ? 'Sign in as an admin to list the style\u2019s sources.'
        : (await resp.text()) || `Could not read the style (${resp.status}).`;
    renderStyleSourcesHint(msg);
    return;
  }
  const preview = await resp.json();
  stylePreview = { url, sources: preview.sources || [], layers: preview.layers || [] };
  if (!lfName.value.trim() && preview.name) lfName.value = preview.name;
  renderStyleSources(new Set(stylePreviewExcluded));
  renderStyleLayers(new Set(stylePreviewExcludedLayers));
}

function renderStyleSourcesHint(text) {
  lfStyleSources.innerHTML = `<div class="field-hint">${escapeHtml(text)}</div>`;
  lfStyleLayers.innerHTML = '';
  lfStyleLayersRow.classList.add('hidden');
}

function renderStyleSources(excluded) {
  if (!stylePreview || stylePreview.sources.length === 0) {
    renderStyleSourcesHint('This style has no sources.');
    return;
  }
  lfStyleSources.innerHTML = stylePreview.sources.map((src) => {
    const layers = `${src.layers} style layer${src.layers === 1 ? '' : 's'}`;
    const meta = src.available
      ? `${escapeHtml(src.type)} \u2022 ${layers}`
      : `${escapeHtml(src.type)} \u2022 always left out: ${escapeHtml(src.reason || '')}`;
    const checked = src.available && !excluded.has(src.name) ? 'checked' : '';
    const disabled = src.available ? '' : 'disabled';
    return `<label class="lf-style-source checkbox-label ${src.available ? '' : 'unavailable'}"
        title="${escapeHtml(src.url || '')}">
      <input type="checkbox" data-source="${escapeHtml(src.name)}" ${checked} ${disabled}>
      <span>${escapeHtml(src.name)}</span>
      <span class="lf-source-meta">${meta}</span>
    </label>`;
  }).join('');
}

/** Sources the user unticked in the current list (or, while it loads, the ones to untick). */
function currentlyExcluded() {
  const boxes = lfStyleSources.querySelectorAll('input[data-source]:not(:disabled)');
  if (boxes.length === 0) return stylePreviewExcluded;
  return Array.from(boxes)
    .filter((cb) => !cb.checked)
    .map((cb) => cb.dataset.source);
}

/**
 * excludedSources to save. Without a loaded list (style unreachable from here) an edited layer
 * keeps what it had, rather than silently including everything again.
 */
function selectedExcludedSources(existing) {
  if (stylePreview && stylePreview.url === lfUrl.value.trim()) return currentlyExcluded();
  return existing && existing.excludedSources ? existing.excludedSources : [];
}

// ── MapLibre style layers (layer form) ────────────────────────────────────────

/**
 * Style layers grouped by the source they draw from, in source order (layers without a source,
 * such as a background, first). A group whose source is unticked is disabled: its layers go with it.
 */
function renderStyleLayers(excluded) {
  const layers = (stylePreview && stylePreview.layers) || [];
  if (layers.length === 0) {
    lfStyleLayers.innerHTML = '';
    lfStyleLayersRow.classList.add('hidden');
    return;
  }
  lfStyleLayersRow.classList.remove('hidden');
  const openGroups = new Set(
    Array.from(lfStyleLayers.querySelectorAll('details[open]')).map((d) => d.dataset.group)
  );
  const droppedSources = new Set(currentlyExcluded());
  stylePreview.sources.filter((s) => !s.available).forEach((s) => droppedSources.add(s.name));
  const groups = new Map([['', []]]);
  stylePreview.sources.forEach((s) => groups.set(s.name, []));
  layers.forEach((l) => {
    const key = l.source || '';
    if (!groups.has(key)) groups.set(key, []);
    groups.get(key).push(l);
  });
  lfStyleLayers.innerHTML = Array.from(groups.entries())
    .filter(([, list]) => list.length > 0)
    .map(([source, list]) => {
      const disabled = source && droppedSources.has(source);
      const off = list.filter((l) => excluded.has(l.id)).length;
      const title = source ? escapeHtml(source) : '<em>no source</em>';
      const counts = disabled
        ? 'source left out'
        : `${list.length} layer${list.length === 1 ? '' : 's'}${off ? `, ${off} left out` : ''}`;
      const rows = list.map((l) => {
        const meta = [l.type, l.sourceLayer].filter(Boolean).map(escapeHtml).join(' \u2022 ');
        return `<label class="lf-style-source checkbox-label" data-layer="${escapeHtml(l.id)}">
          <input type="checkbox" data-style-layer="${escapeHtml(l.id)}"
            ${excluded.has(l.id) ? '' : 'checked'} ${disabled ? 'disabled' : ''}>
          <span>${escapeHtml(l.id)}</span>
          <span class="lf-source-meta">${meta}</span>
        </label>`;
      }).join('');
      const actions = disabled
        ? ''
        : `<span class="lf-group-actions">
            <a data-group-action="all">all</a><a data-group-action="none">none</a></span>`;
      return `<details class="lf-layer-group ${disabled ? 'disabled' : ''}"
          data-group="${escapeHtml(source)}" ${openGroups.has(source) ? 'open' : ''}>
        <summary>${title} <span class="lf-source-meta">(${counts})</span>${actions}</summary>
        ${rows}
      </details>`;
    }).join('');
  applyStyleLayerFilter();
}

/** "all" / "none" in a group's summary tick or untick its layers. */
function onStyleLayerGroupAction(e) {
  const action = e.target.dataset && e.target.dataset.groupAction;
  if (!action) return;
  e.preventDefault();
  const group = e.target.closest('details');
  group.querySelectorAll('input[data-style-layer]:not(:disabled)').forEach((cb) => {
    cb.checked = action === 'all';
  });
  renderStyleLayers(new Set(currentlyExcludedLayers()));
}

/** Shows only layers whose id, type or source-layer matches the filter; opens matching groups. */
function applyStyleLayerFilter() {
  const q = lfStyleLayerFilter.value.trim().toLowerCase();
  lfStyleLayers.querySelectorAll('details').forEach((group) => {
    let matches = 0;
    group.querySelectorAll('label[data-layer]').forEach((row) => {
      const hit = !q || row.textContent.toLowerCase().includes(q);
      row.classList.toggle('hidden', !hit);
      if (hit) matches++;
    });
    group.classList.toggle('hidden', q !== '' && matches === 0);
    if (q) group.open = matches > 0;
  });
}

/** Style layers the user unticked (or, while the list loads, the ones to untick). */
function currentlyExcludedLayers() {
  const boxes = lfStyleLayers.querySelectorAll('input[data-style-layer]');
  if (boxes.length === 0) return stylePreviewExcludedLayers;
  return Array.from(boxes)
    .filter((cb) => !cb.checked && !cb.disabled)
    .map((cb) => cb.dataset.styleLayer)
    .concat(
      // Keep earlier choices for layers whose source is now left out, so re-including the source
      // restores them as they were.
      Array.from(boxes)
        .filter((cb) => cb.disabled && stylePreviewExcludedLayers.includes(cb.dataset.styleLayer))
        .map((cb) => cb.dataset.styleLayer)
    );
}

function selectedExcludedLayers(existing) {
  if (stylePreview && stylePreview.url === lfUrl.value.trim()) return currentlyExcludedLayers();
  return existing && existing.excludedLayers ? existing.excludedLayers : [];
}
