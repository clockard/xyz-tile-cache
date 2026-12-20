'use strict';
// Sign-in: OIDC (PKCE, silent SSO, refresh), the static admin token, authFetch.
// Classic script: shares top-level declarations with the other js/*.js files.

// ── Auth ──────────────────────────────────────────────────────────────────────

const PKCE_STORAGE_KEY = 'xyz-pkce';
const TOKEN_STORAGE_KEY = 'xyz-tokens';
const ADMIN_TOKEN_STORAGE_KEY = 'xyz-admin-token';
const SSO_SILENT_CHECK_KEY = 'xyz-sso-silent';

let loginBtn, logoutBtn, userDisplay;

/** The session is the static admin token (token mode, or next to Keycloak), not an OIDC login. */
let adminTokenSession = false;

/** Binds the login and logout buttons and the token-mode login dialog. */
function initLogin() {
  loginBtn = document.getElementById('login-btn');
  logoutBtn = document.getElementById('logout-btn');
  userDisplay = document.getElementById('user-display');
  loginBtn.addEventListener('click', login);
  logoutBtn.addEventListener('click', logout);
  document.getElementById('login-keycloak-btn').addEventListener('click', keycloakLogin);
  document.getElementById('submit-login').addEventListener('click', submitLogin);
  document.getElementById('cancel-login').addEventListener('click', hideLoginModal);
  document.getElementById('login-overlay').addEventListener('click', (e) => {
    if (e.target.id === 'login-overlay') hideLoginModal();
  });
  document.getElementById('login-token-input').addEventListener('keydown', (e) => {
    if (e.key === 'Enter') submitLogin();
  });
}

/** Reads the server's auth mode and restores or completes a sign-in. */
async function initAuth() {
  try {
    const resp = await fetch(apiPath('/auth/config'));
    if (resp.ok) {
      auth.config = await resp.json();
    }
  } catch (e) {
    // No auth config available — run anonymously.
  }

  if (acceptsAdminToken()) {
    const stored = localStorage.getItem(ADMIN_TOKEN_STORAGE_KEY);
    if (stored) {
      startAdminTokenSession(stored);
      return;
    }
  }
  if (isTokenMode()) return;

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

function isTokenMode() {
  return !!(auth.config && auth.config.mode === 'token');
}

/** The server takes the static admin token: token mode, or jwt mode with xyz.auth.adminToken. */
function acceptsAdminToken() {
  return isTokenMode() || !!(auth.config && auth.config.adminToken);
}

function startAdminTokenSession(token) {
  adminTokenSession = true;
  auth.accessToken = token;
  auth.user = tokenModeUser();
}

function login() {
  if (acceptsAdminToken()) {
    showLoginModal();
    return;
  }
  return keycloakLogin();
}

async function keycloakLogin() {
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
  if (adminTokenSession) {
    adminTokenSession = false;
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
  // Next to Keycloak the dialog offers both; in token mode only the token.
  const both = !isTokenMode();
  document.getElementById('login-keycloak-row').classList.toggle('hidden', !both);
  document.getElementById('login-title').textContent = both ? 'Login' : 'Admin Login';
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
  startAdminTokenSession(token);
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
 * Synthetic user for an admin-token session. There is no identity in a static token — the server grants it the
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
  geocoderOnAuthChange();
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
