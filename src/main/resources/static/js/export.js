'use strict';
// The export modal.
// Classic script: shares top-level declarations with the other js/*.js files.

// ── Export modal ──────────────────────────────────────────────────────────────

/** The export area drawn on the map, or null for all cached tiles. */
let pendingExportBbox = null;
let exportOverlay, exportLayersContainer, exportBboxDisplay, exportMaxZoom, exportStatus;
let exportFormat, exportClearBboxBtn, exportAreasRow, exportAreasContainer;
/** Built geocoder areas the user may read, or null when they could not be listed. */
let exportAreas = null;

/** Binds the Export button and the export dialog. */
function initExport() {
  exportOverlay = document.getElementById('export-overlay');
  exportLayersContainer = document.getElementById('export-layers');
  exportBboxDisplay = document.getElementById('export-bbox-display');
  exportMaxZoom = document.getElementById('export-max-zoom');
  exportFormat = document.getElementById('export-format');
  exportStatus = document.getElementById('export-status');
  exportClearBboxBtn = document.getElementById('export-clear-bbox-btn');
  exportAreasRow = document.getElementById('export-areas-row');
  exportAreasContainer = document.getElementById('export-areas');

  exportFormat.addEventListener('change', renderExportAreas);
  exportAreasContainer.addEventListener('change', (e) => {
    // A box the user set stays as set when the bounding box changes.
    e.target.closest('.preload-layer-row').dataset.touched = 'true';
  });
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
  exportAreas = null;
  exportAreasContainer.innerHTML = '';
  renderExportBbox();
  exportOverlay.classList.remove('hidden');
  loadExportAreas();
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
      `<label for="${cbid}">${escapeHtml(layer.name || id)}</label>` +
      '<span class="recommended-tag export-layer-areas"></span>';
    exportLayersContainer.appendChild(row);
  });
}

/** Lists the geocoder areas a zip export can carry. Not listed → the server chooses, as before. */
async function loadExportAreas() {
  try {
    const areas = await apiJson('/geocoder/areas');
    exportAreas = areas.filter((a) => a.builtAt);
  } catch (e) {
    exportAreas = null;
  }
  exportAreasContainer.innerHTML = '';
  (exportAreas || []).filter((a) => !exportAreaFollowsLayer(a)).forEach((area) => {
    const row = document.createElement('div');
    row.className = 'preload-layer-row';
    row.dataset.key = area.id;
    const cbid = `export-area-${cssEscape(area.id)}`;
    row.innerHTML =
      `<input type="checkbox" id="${cbid}">` +
      `<label for="${cbid}">${escapeHtml(area.name || area.id)}</label>` +
      '<span class="not-allowed-tag"></span>';
    exportAreasContainer.appendChild(row);
  });
  renderExportAreas();
}

/**
 * An area built from a vector layer goes with that layer: it is not listed, and is exported when
 * its layer is (the layer's row says so).
 */
function exportAreaFollowsLayer(area) {
  return !!area.vectorLayerId && !!layerMap[area.vectorLayerId];
}

/** True when the area lies inside the export's bounding box (always, without one). */
function exportBboxCovers(area) {
  const box = pendingExportBbox;
  if (!box) return true;
  const a = area.bbox;
  return !!a && a.west >= box.west && a.east <= box.east && a.south >= box.south && a.north <= box.north;
}

/**
 * Shows the areas for the zip format and preselects the ones inside the bounding box; an area
 * that reaches outside it is left unchecked and says so. Boxes the user set are kept.
 */
function renderExportAreas() {
  const zip = exportFormat.value === 'zip';
  const all = exportAreas || [];
  const areas = all.filter((a) => !exportAreaFollowsLayer(a));
  exportAreasRow.classList.toggle('hidden', !zip || areas.length === 0);
  exportLayersContainer.querySelectorAll('.preload-layer-row').forEach((row) => {
    const n = zip ? exportAreasOfLayers([row.dataset.key]).length : 0;
    row.querySelector('.export-layer-areas').textContent =
      n === 0 ? '' : n === 1 ? '+ place search' : `+ place search (${n} areas)`;
  });
  const byId = Object.fromEntries(areas.map((a) => [a.id, a]));
  exportAreasContainer.querySelectorAll('.preload-layer-row').forEach((row) => {
    const area = byId[row.dataset.key];
    const inside = exportBboxCovers(area);
    if (!row.dataset.touched) row.querySelector('input').checked = inside;
    row.querySelector('.not-allowed-tag').textContent = inside ? '' : 'reaches outside the box';
  });
}

/** The areas that go with the given layers: built from one of them and inside the bounding box. */
function exportAreasOfLayers(layerIds) {
  return (exportAreas || [])
    .filter((a) => exportAreaFollowsLayer(a) && layerIds.includes(a.vectorLayerId) && exportBboxCovers(a))
    .map((a) => a.id);
}

function getSelectedExportAreaIds(layerIds) {
  const checked = Array.from(exportAreasContainer.querySelectorAll('input[type="checkbox"]:checked'))
    .map((el) => el.parentElement.dataset.key);
  return [...exportAreasOfLayers(layerIds), ...checked];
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
  renderExportAreas();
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
  // Named explicitly, so the package holds exactly the areas the dialog shows as checked.
  if (exportAreas && body.format === 'zip') body.geocoderAreas = getSelectedExportAreaIds(layers);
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
