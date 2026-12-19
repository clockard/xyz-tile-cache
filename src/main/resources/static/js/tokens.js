'use strict';
// Personal API tokens.
// Classic script: shares top-level declarations with the other js/*.js files.

// ── API tokens ────────────────────────────────────────────────────────────────

/** Binds the API Tokens button and its dialog. */
function initTokens() {
  document.getElementById('tokens-btn').addEventListener('click', showTokensModal);
  document.getElementById('close-tokens').addEventListener('click', hideTokensModal);
  document.getElementById('create-token-btn').addEventListener('click', createApiToken);
  document.getElementById('copy-token-btn').addEventListener('click', () =>
    copyToClipboard(document.getElementById('token-secret').textContent, 'Token copied'));
  document.getElementById('tokens-overlay').addEventListener('click', (e) => {
    if (e.target.id === 'tokens-overlay') hideTokensModal();
  });
}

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
    const tokens = await apiJson('/api-tokens', { what: 'Loading tokens' });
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
    list.textContent = e.message;
  }
}

async function createApiToken() {
  const status = document.getElementById('tokens-status');
  const name = document.getElementById('token-name-input').value.trim();
  const days = parseInt(document.getElementById('token-days-input').value, 10);
  if (!name) { status.textContent = 'Give the token a name.'; return; }
  try {
    const created = await apiJson('/api-tokens', {
      json: { name, lifetimeDays: Number.isFinite(days) ? days : null },
      what: 'Creating the token'
    });
    document.getElementById('token-secret').textContent = created.token;
    document.getElementById('token-created').classList.remove('hidden');
    document.getElementById('token-name-input').value = '';
    status.textContent = '';
    loadApiTokens();
  } catch (e) {
    status.textContent = e.message;
  }
}

async function revokeApiToken(id) {
  try {
    await api(`/api-tokens/${encodeURIComponent(id)}`, { method: 'DELETE', what: 'Revoke' });
    showToast('Token revoked', 'success');
  } catch (e) {
    showToast(e.message, 'error');
  }
  loadApiTokens();
}
