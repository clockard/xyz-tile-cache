'use strict';
// The offline-mode toggle.
// Classic script: shares top-level declarations with the other js/*.js files.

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
