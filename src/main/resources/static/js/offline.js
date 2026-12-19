'use strict';
// The offline-mode toggle.
// Classic script: shares top-level declarations with the other js/*.js files.

// ── Offline mode ──────────────────────────────────────────────────────────────

let offlineToggleBtn;

/** Binds the Go Offline / Go Online button. */
function initOffline() {
  offlineToggleBtn = document.getElementById('offline-toggle-btn');
  offlineToggleBtn.addEventListener('click', toggleOfflineMode);
}

async function loadOfflineMode() {
  try {
    updateOfflineModeBtn((await apiJson('/config/offline')).offline);
  } catch (e) {
    // Shown as online; the toggle reports any real problem.
  }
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
    const data = await apiJson('/config/offline', {
      method: 'PUT',
      json: { offline: newOffline },
      what: 'Toggling offline mode'
    });
    updateOfflineModeBtn(data.offline);
    showToast(`Offline mode ${data.offline ? 'enabled' : 'disabled'}`, 'success');
  } catch (e) {
    showToast(e.message, 'error');
  }
}
