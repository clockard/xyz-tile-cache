'use strict';
// The import modal.
// Classic script: shares top-level declarations with the other js/*.js files.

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
      const text = await serverMessage(resp);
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
