'use strict';
// Personal API tokens.
// Classic script: shares top-level declarations with the other js/*.js files.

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
    if (!resp.ok) { status.textContent = await errorMessage(resp, 'Creating the token'); return; }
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
