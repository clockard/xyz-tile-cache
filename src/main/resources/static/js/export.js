'use strict';
// The export modal.
// Classic script: shares top-level declarations with the other js/*.js files.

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
