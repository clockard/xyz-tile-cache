'use strict';
// The export modal.
// Classic script: shares top-level declarations with the other js/*.js files.

// ── Export modal ──────────────────────────────────────────────────────────────

/** The export area drawn on the map, or null for all cached tiles. */
let pendingExportBbox = null;
let exportOverlay, exportLayersContainer, exportBboxDisplay, exportMaxZoom, exportStatus;
let exportFormat, exportClearBboxBtn;

/** Binds the Export button and the export dialog. */
function initExport() {
  exportOverlay = document.getElementById('export-overlay');
  exportLayersContainer = document.getElementById('export-layers');
  exportBboxDisplay = document.getElementById('export-bbox-display');
  exportMaxZoom = document.getElementById('export-max-zoom');
  exportFormat = document.getElementById('export-format');
  exportStatus = document.getElementById('export-status');
  exportClearBboxBtn = document.getElementById('export-clear-bbox-btn');

  document.getElementById('export-btn').addEventListener('click', showExportModal);
  document.getElementById('submit-export').addEventListener('click', submitExport);
  document.getElementById('cancel-export').addEventListener('click', hideExportModal);
  document.getElementById('export-draw-btn').addEventListener('click', startExportDraw);
  exportClearBboxBtn.addEventListener('click', clearExportBbox);
  exportOverlay.addEventListener('click', (e) => {
    if (e.target === exportOverlay) hideExportModal();
  });
}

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
  // Clear the drawn box from the map and reset the pending selection so the
  // export bbox doesn't linger after the dialog closes.
  pendingExportBbox = null;
  clearDrawnBox();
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
  clearDrawnBox();
  renderExportBbox();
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
    await api('/export', { json: body, what: 'Export' });
    hideExportModal();
    showToast('Export started — check Downloads for progress', 'success');
    openDownloadsPanel();
  } catch (e) {
    // Any signed-in user may export; a 403 is about the layers chosen, not the admin role.
    exportStatus.textContent = e.status === 403
      ? `Access denied: ${e.serverText || 'a selected layer is not readable'}`
      : e.message;
  } finally {
    submitBtn.disabled = false;
  }
}

function startExportDraw() {
  exportOverlay.classList.add('hidden');
  drawBox((bbox) => {
    pendingExportBbox = bbox;
    renderExportBbox();
    exportOverlay.classList.remove('hidden');
  });
}
