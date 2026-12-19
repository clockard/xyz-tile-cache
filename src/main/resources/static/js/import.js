'use strict';
// The import modal.
// Classic script: shares top-level declarations with the other js/*.js files.

// ── Import modal ──────────────────────────────────────────────────────────────

let importOverlay, importFileInput, importStatus;

/** Binds the Import button and its dialog. */
function initImport() {
  importOverlay = document.getElementById('import-overlay');
  importFileInput = document.getElementById('import-file-input');
  importStatus = document.getElementById('import-status');
  document.getElementById('import-btn').addEventListener('click', showImportModal);
  document.getElementById('submit-import').addEventListener('click', submitImport);
  document.getElementById('cancel-import').addEventListener('click', hideImportModal);
  importOverlay.addEventListener('click', (e) => {
    if (e.target === importOverlay) hideImportModal();
  });
}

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
    const summary = await apiJson('/import', { method: 'POST', body: fd, what: 'Import' });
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
    importStatus.textContent = e.message;
  } finally {
    submitBtn.disabled = false;
  }
}
